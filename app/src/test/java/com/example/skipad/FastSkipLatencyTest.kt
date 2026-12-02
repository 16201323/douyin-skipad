package com.example.skipad

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowTransportControls
import java.time.Duration

@Implements(MediaController.TransportControls::class)
class FastCountingTransportShadow : ShadowTransportControls() {
    @Implementation override fun skipToNext() { super.skipToNext(); count++ }
    companion object { var count = 0 }
}

/** 验证极速模式（fastSkip）能把端到端跳过压到 200ms 内，同时保留确认窗口防瞬间误判。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [RootWindowShadow::class, QueryNodeShadow::class, FastCountingTransportShadow::class])
class FastSkipLatencyTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val pkg = "com.ss.android.ugc.aweme"
    private lateinit var reader: SkipAdAccessibilityService
    private var media: MediaController? = null
    private var scrolls = 0
    private lateinit var pager: AccessibilityNodeInfo

    private fun node(text: String = "", id: String? = null, bounds: Rect = Rect(10, 600, 100, 630)) =
        AccessibilityNodeInfo.obtain().apply {
            this.text = text; packageName = pkg; isVisibleToUser = true
            viewIdResourceName = id; setBoundsInScreen(bounds)
        }

    private fun player(ad: String? = null): AccessibilityNodeInfo {
        val root = node(bounds = Rect(0, 0, 1080, 1920))
        shadowOf(root).addChild(node("第12集"))
        shadowOf(root).addChild(node("选集"))
        if (ad != null) shadowOf(root).addChild(node(ad))
        return root
    }

    /** 仍在抖音包内但播放器锚点消失（广告→正片切换的过渡瞬态），inPlayer=false。 */
    private fun transitionRoot(): AccessibilityNodeInfo {
        val root = node(bounds = Rect(0, 0, 1080, 1920))
        shadowOf(root).addChild(node("加载中"))
        return root
    }

    private fun otherAppRoot(): AccessibilityNodeInfo =
        node("其他应用", bounds = Rect(0, 0, 1080, 1920)).apply { packageName = "other.app" }

    private fun pagerPlayer(ad: Boolean): AccessibilityNodeInfo {
        val root = node("", bounds = Rect(0, 0, 1240, 2772))
        pager = node("", bounds = Rect(0, 138, 1240, 2772)).apply {
            className = "androidx.recyclerview.widget.RecyclerView"
            isScrollable = true
            isEnabled = true
            collectionInfo = AccessibilityNodeInfo.CollectionInfo.obtain(10, 1, false)
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
        }
        shadowOf(pager).setOnPerformActionListener { action, _ ->
            if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id || action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) { scrolls++; true } else false
        }
        shadowOf(root).addChild(pager)
        shadowOf(pager).addChild(node("退出短剧", bounds = Rect(189, 185, 413, 262)))
        shadowOf(pager).addChild(node("短剧 · 示例剧名", bounds = Rect(35, 2630, 1010, 2750)))
        if (ad) shadowOf(pager).addChild(node("上滑继续观看短剧", bounds = Rect(405, 2665, 850, 2730)))
        return root
    }

    @Before fun setup() {
        FastCountingTransportShadow.count = 0
        ConfigManager::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE).edit().clear().commit()
        ConfigManager.get(context).fastSkip = true
        shadowOf(context.getSystemService(Context.POWER_SERVICE) as PowerManager).setIsInteractive(true)
        shadowOf(context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setKeyguardLocked(false)
        ShadowSettings.setCanDrawOverlays(true)
        RootWindowShadow.root = player()
        reader = Robolectric.buildService(SkipAdAccessibilityService::class.java).create().get()
        reader.javaClass.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(reader)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6))
    }

    @After fun cleanup() {
        stopLeakedFloatingService()
        RootWindowShadow.onRead = null; RootWindowShadow.root = null
        media = null
        SkipAdAccessibilityService::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    private fun startService() {
        ConfigManager.get(context).apply { autoSkip = true; detectIntervalMs = 2000 }
        media = MediaSession(context, "test").controller.also {
            shadowOf(it).setPackageName(pkg)
            shadowOf(context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager).addController(it)
        }
        floatingServiceOnTestLooper().get().onStartCommand(
            Intent(context, FloatingButtonService::class.java).setAction(FloatingButtonService.ACTION_START), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun contentChanged() {
        reader.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = pkg
        })
    }

    @Test fun highConfidenceAdIsSkippedWithin200msInFastMode() {
        startService()
        RootWindowShadow.root = player("5秒后可继续看下一集")
        contentChanged()
        // 首次观测靠事件（极速模式节流 ~40ms）+ HIGH 确认窗口 50ms + 动作执行，应在 200ms 内完成。
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(190))
        assertEquals("极速模式下 HIGH 证据应在 200ms 内触发 skipToNext",
            PlaybackState.ACTION_SKIP_TO_NEXT, shadowOf(media!!.transportControls).lastPerformedAction)
    }

    @Test fun fastModeDoesNotSkipInstantlyConfirmationWindowStillHolds() {
        startService()
        RootWindowShadow.root = player("5秒后可继续看下一集")
        contentChanged()
        // 30ms 内 HIGH 确认窗口（50ms）还没到，不应跳过——保留确认窗口防止单帧瞬态误判。
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30))
        assertNotEquals(PlaybackState.ACTION_SKIP_TO_NEXT, shadowOf(media!!.transportControls).lastPerformedAction)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(170))
        assertEquals(PlaybackState.ACTION_SKIP_TO_NEXT, shadowOf(media!!.transportControls).lastPerformedAction)
    }

    @Test fun fastModeDoesNotAbortConfirmationOnInPlayerTransition() {
        RecognitionHistory.clear(context)
        startService()
        RootWindowShadow.root = player("5秒后可继续看下一集")
        contentChanged()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(190))
        // 请求已发出；模拟广告→正片切换的过渡瞬态：仍在抖音，但播放器锚点短暂消失（inPlayer=false）。
        RootWindowShadow.root = transitionRoot()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertFalse("极速模式过渡宽限期内不应记录确认中止",
            RecognitionHistory.load(context).any { it.kind == "确认中止" })
        assertEquals("过渡期间不应计成功", 0, ConfigManager.get(context).getTodaySkipCount())
        // 恢复正片播放器：广告消失，应在稳定后计为已确认跳过。
        RootWindowShadow.root = player()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1200))
        assertEquals("恢复正片后应计一次成功跳过", 1, ConfigManager.get(context).getTodaySkipCount())
        assertTrue("应记录已确认跳过",
            RecognitionHistory.load(context).any { it.kind == "已确认跳过" })
    }

    @Test fun fastModeFallbackTriggersAt600MsInsteadOf2000Ms() {
        scrolls = 0
        RecognitionHistory.clear(context)
        startService()
        RootWindowShadow.root = pagerPlayer(true)
        contentChanged()
        // 保守模式兜底要等 2000ms；极速模式应在 600ms 触发翻页兜底。
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(450))
        assertEquals("600ms 之前不应触发兜底翻页", 0, scrolls)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(450))
        assertEquals("极速模式应在 600ms 左右触发兜底翻页", 1, scrolls)
    }

    @Test fun leavingTargetAppStillAbortsConfirmationInFastMode() {
        RecognitionHistory.clear(context)
        startService()
        RootWindowShadow.root = player("5秒后可继续看下一集")
        contentChanged()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(190))
        // 真切出目标应用：根窗口包名变为 other.app，宽限期不能豁免切出 App 的安全中止。
        RootWindowShadow.root = otherAppRoot()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertTrue("切出目标应用必须立即确认中止，不能在其他 App 上操作",
            RecognitionHistory.load(context).any { it.kind == "确认中止" })
        assertEquals(0, ConfigManager.get(context).getTodaySkipCount())
    }
}
