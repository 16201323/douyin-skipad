package com.example.skipad

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ServiceController
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [RootWindowShadow::class, QueryNodeShadow::class])
class PlayerScrollFallbackTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private var pkg = "com.ss.android.ugc.aweme"
    private var controller: ServiceController<FloatingButtonService>? = null
    private var scrolls = 0
    private lateinit var pager: AccessibilityNodeInfo

    @Before fun setup() {
        ConfigManager::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE).edit().clear().commit()
        ConfigManager.get(context).apply { autoSkip = true; floatingEnabled = false; detectIntervalMs = 500; fastSkip = false }
        RecognitionHistory.clear(context)
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        RootWindowShadow.windowList = emptyList(); RootWindowShadow.onRead = null
        RootWindowShadow.root = player(false)
        val reader = Robolectric.buildService(SkipAdAccessibilityService::class.java).create().get()
        reader.javaClass.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(reader)
    }
    @After fun cleanup() {
        controller?.destroy()
        RootWindowShadow.root = null; RootWindowShadow.onRead = null; RootWindowShadow.windowList = emptyList()
        SkipAdAccessibilityService::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }
    private fun node(text: String, bounds: Rect) = AccessibilityNodeInfo.obtain().apply {
        packageName = pkg; this.text = text; isVisibleToUser = true; isEnabled = true
        setBoundsInScreen(bounds)
    }
    private fun player(ad: Boolean, vertical: Boolean = true): AccessibilityNodeInfo {
        val root = node("", Rect(0, 0, 1240, 2772))
        pager = node("", Rect(0, 138, 1240, 2772)).apply {
            className = "androidx.recyclerview.widget.RecyclerView"
            isScrollable = true
            collectionInfo = AccessibilityNodeInfo.CollectionInfo.obtain(if (vertical) 10 else 1, if (vertical) 1 else 10, false)
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            if (vertical) addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN)
        }
        shadowOf(pager).setOnPerformActionListener { action, _ ->
            if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id || action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
                scrolls++; true
            } else false
        }
        shadowOf(root).addChild(pager)
        shadowOf(pager).addChild(node("退出短剧", Rect(189, 185, 413, 262)))
        shadowOf(pager).addChild(node("短剧 · 示例剧名", Rect(35, 2630, 1010, 2750)))
        if (ad) shadowOf(pager).addChild(node("上滑继续观看短剧", Rect(405, 2665, 850, 2730)))
        return root
    }
    private fun start(media: Boolean = false) {
        if (media) {
            val session = MediaSession(context, "ignored-command")
            shadowOf(session.controller).setPackageName(pkg)
            shadowOf(context.getSystemService(MediaSessionManager::class.java)).addController(session.controller)
        }
        controller = floatingServiceOnTestLooper()
        controller!!.get().onStartCommand(Intent(context, FloatingButtonService::class.java).setAction(FloatingButtonService.ACTION_START), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun waitMs(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test fun hongguoScrollsOnceOnlyAfterCountdownEndsEvenWithActiveMediaSession() {
        pkg = "com.phoenix.read"
        RootWindowShadow.root = player(true)
        shadowOf(pager).addChild(node("3秒后可继续上滑看剧", Rect(405, 2470, 850, 2540)))
        start(media = true)
        waitMs(1600)
        assertEquals(0, scrolls)
        RootWindowShadow.root = player(true)
        waitMs(1600)
        assertEquals(1, scrolls)
        waitMs(6500)
        assertEquals(1, scrolls)
    }

    @Test fun missingMediaSessionUsesPlayerActionOnceAndWaitsForConfirmation() {
        RootWindowShadow.root = player(true)
        start()
        waitMs(1600)
        assertEquals("没有媒体会话也应使用播放器提供的纵向翻页动作", 1, scrolls)
        assertEquals(0, ConfigManager.get(context).getTodaySkipCount())
        waitMs(6500)
        assertEquals("同一广告未消失时不能反复翻页", 1, scrolls)
        RootWindowShadow.root = player(false)
        waitMs(1500)
        RootWindowShadow.root = player(true)
        waitMs(1500)
        assertEquals("恢复正片后下一条广告应可跳过", 2, scrolls)
    }

    @Test fun ignoredMediaCommandFallsBackOnceAndLogsTheAction() {
        RootWindowShadow.root = player(true)
        start(media = true)
        waitMs(1500)
        assertEquals(0, scrolls)
        waitMs(1800)
        assertEquals("媒体指令被忽略后应使用播放器动作", 1, scrolls)
        assertTrue(RecognitionHistory.load(context).any { it.kind == "兜底跳过" && it.message.contains("翻页") })
        waitMs(5000)
        assertEquals(1, scrolls)
        assertEquals(0, ConfigManager.get(context).getTodaySkipCount())
    }

    @Test fun fallbackOnlyCountsSuccessAfterStableNormalPlayerReturns() {
        RootWindowShadow.root = player(true)
        start()
        waitMs(1500)
        assertEquals(1, scrolls)
        RootWindowShadow.root = player(false)
        waitMs(1500)
        assertEquals(1, ConfigManager.get(context).getTodaySkipCount())
    }

    @Test fun liveStreamInsertPagesHorizontalDramaPager() {
        // 直播流插播嵌在横向短剧 pager 页里；直播引流规则应允许 FORWARD 翻页。
        val root = node("", Rect(0, 0, 1240, 2772))
        pager = node("", Rect(0, 138, 1240, 2772)).apply {
            className = "androidx.viewpager.widget.ViewPager"
            isScrollable = true
            collectionInfo = AccessibilityNodeInfo.CollectionInfo.obtain(1, 10, false)
            addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        }
        shadowOf(pager).setOnPerformActionListener { action, _ ->
            if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) { scrolls++; true } else false
        }
        shadowOf(root).addChild(pager)
        shadowOf(pager).addChild(node("退出短剧", Rect(189, 185, 413, 262)))
        shadowOf(pager).addChild(node("短剧 · 示例剧名", Rect(35, 2630, 1010, 2750)))
        shadowOf(pager).addChild(node("点击进入直播间", Rect(320, 1850, 920, 2010)))
        RootWindowShadow.root = root
        start()
        waitMs(1500)
        waitMs(2500)
        assertEquals("直播插播应使用横向 pager 翻页动作", 1, scrolls)
        assertTrue(RecognitionHistory.load(context).any { it.kind == "兜底跳过" && it.message.contains("翻页") })
        RootWindowShadow.root = player(false)
        waitMs(1500)
        assertEquals(1, ConfigManager.get(context).getTodaySkipCount())
    }

    @Test fun normalVideoAndHorizontalContainersDoNotScroll() {
        start()
        waitMs(3000)
        assertEquals(0, scrolls)
        RootWindowShadow.root = player(true, vertical = false)
        waitMs(3000)
        assertEquals(0, scrolls)
    }

    @Test fun disablingAutomaticSkipBeforeFallbackPreventsAction() {
        RootWindowShadow.root = player(true)
        start(media = true)
        waitMs(1500)
        controller!!.get().onStartCommand(Intent(context, FloatingButtonService::class.java)
            .setAction(FloatingButtonService.ACTION_PAUSE_AUTO), 0, 2)
        waitMs(3000)
        assertEquals(0, scrolls)
    }

    @Test fun differentOrUnreadableWindowDoesNotTriggerFallback() {
        RootWindowShadow.root = player(true)
        start(media = true)
        waitMs(1500)
        RootWindowShadow.root = node("其他应用", Rect(0, 0, 1240, 2772)).apply { packageName = "other.app" }
        waitMs(3000)
        assertEquals(0, scrolls)
        assertEquals(0, ConfigManager.get(context).getTodaySkipCount())
    }

    @Test fun commentPanelPreventsPlayerFallback() {
        RootWindowShadow.root = player(true)
        val panel = node("", Rect(0, 1000, 1240, 2772)).apply { viewIdResourceName = "$pkg:id/comment_list" }
        shadowOf(panel).addChild(node("广告", Rect(20, 1800, 100, 1850)))
        shadowOf(pager).addChild(panel)
        start()
        waitMs(3000)
        assertEquals(0, scrolls)
    }

    @Test fun editingRulesAfterMediaRequestCancelsFallback() {
        RootWindowShadow.root = player(true)
        start(media = true)
        waitMs(1500)
        val store = ConfigManager.get(context).adRules
        store.save(store.snapshot().rules.map { it.copy(enabled = false) })
        waitMs(3000)
        assertEquals(0, scrolls)
    }

    @Test fun leavingTargetDuringFinalReadCannotScrollOldNodes() {
        RootWindowShadow.root = player(true)
        val evidence = SkipAdAccessibilityService.observeEvidence(pkg)!!
        var reads = 0
        RootWindowShadow.onRead = {
            if (++reads == 2) RootWindowShadow.root = node("其他应用", Rect(0, 0, 1240, 2772)).apply { packageName = "other.app" }
        }
        assertFalse(SkipAdAccessibilityService.trySkipByScroll(pkg, evidence) { true })
        assertTrue(reads >= 2)
        assertEquals(0, scrolls)
    }
}
