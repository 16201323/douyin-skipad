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
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** 横屏全屏播放时，倒计时与结束提示位于顶部右侧胶囊，页面没有竖屏的剧名/集数锚点。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [RootWindowShadow::class, QueryNodeShadow::class])
class LandscapeAdTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val pkg = "com.ss.android.ugc.aweme"
    private var media: MediaController? = null
    private val landscapeRules = setOf("builtin_continue_video", "builtin_unlock_next")

    @Before fun setup() {
        ConfigManager::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE).edit().clear().commit()
        RecognitionHistory.clear(context)
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        RootWindowShadow.windowList = emptyList()
        RootWindowShadow.onRead = null
        RootWindowShadow.root = null
    }

    @After fun cleanup() {
        stopLeakedFloatingService()
        RootWindowShadow.onRead = null
        RootWindowShadow.root = null
        RootWindowShadow.windowList = emptyList()
        SkipAdAccessibilityService::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    private fun node(text: String, bounds: Rect, visible: Boolean = true) = AccessibilityNodeInfo.obtain().apply {
        packageName = pkg
        this.text = text
        isVisibleToUser = visible
        isEnabled = true
        setBoundsInScreen(bounds)
    }

    private fun landscapeRoot(prompt: String?): AccessibilityNodeInfo {
        val root = node("", Rect(0, 0, 2400, 1080))
        shadowOf(root).addChild(node("退出", Rect(60, 40, 300, 120)))
        shadowOf(root).addChild(node("反馈", Rect(2050, 55, 2160, 110)))
        if (prompt != null) shadowOf(root).addChild(node(prompt, Rect(1480, 50, 1960, 115)))
        // 广告卡片与底部编辑工具条只是同一页面上的其他内容，不能单独成为广告证据。
        shadowOf(root).addChild(node("广告", Rect(1360, 745, 1420, 790)))
        shadowOf(root).addChild(node("后海有树", Rect(1430, 740, 1650, 800)))
        shadowOf(root).addChild(node("查看详情", Rect(1950, 745, 2100, 800)))
        shadowOf(root).addChild(node("一键出片", Rect(100, 800, 250, 860)))
        shadowOf(root).addChild(node("智能精修", Rect(280, 800, 430, 860)))
        return root
    }

    @Test fun landscapeCountdownWithLockIconIsRecognized() {
        val result = AdDetector.inspectFocused(landscapeRoot("🔒 1秒后可上滑解锁下一集"), pkg)!!
        assertTrue(result.inPlayer)
        assertTrue(result.isAd)
        assertEquals(AdConfidence.HIGH, result.confidence)
        assertEquals("builtin_unlock_next", result.ruleId)
    }

    @Test fun landscapePostCountdownPromptIsRecognized() {
        val result = AdDetector.inspectFocused(landscapeRoot("⌃ 上滑继续观看视频"), pkg)!!
        assertTrue(result.inPlayer)
        assertTrue(result.isAd)
        assertEquals(AdConfidence.HIGH, result.confidence)
        assertEquals("builtin_continue_video", result.ruleId)
    }

    @Test fun landscapePromptOutsideTopRegionCannotEstablishPlayerContext() {
        val root = landscapeRoot(null)
        // 与竖屏一致的底部提示位置：横屏下没有顶部胶囊特征，不应放宽上下文。
        shadowOf(root).addChild(node("上滑继续观看视频", Rect(950, 950, 1450, 1020)))
        val result = AdDetector.inspectFocused(root, pkg)!!
        assertFalse(result.inPlayer)
        assertFalse(result.isAd)
    }

    @Test fun portraitTopPromptDoesNotGainLandscapeContext() {
        val root = node("", Rect(0, 0, 1080, 2400))
        shadowOf(root).addChild(node("上滑继续观看视频", Rect(540, 40, 1040, 110)))
        shadowOf(root).addChild(node("退出", Rect(40, 120, 280, 200)))
        val result = AdDetector.inspectFocused(root, pkg)!!
        assertFalse(result.inPlayer)
        assertFalse(result.isAd)
    }

    @Test fun landscapeAdCardWithoutPromptIsNotAnAd() {
        val result = AdDetector.inspectFocused(landscapeRoot(null), pkg)!!
        assertFalse(result.inPlayer)
        assertFalse(result.isAd)
    }

    @Test fun disabledLandscapeRuleStopsDetection() {
        val root = landscapeRoot("⌃ 上滑继续观看视频")
        val disabled = AdRuleSet.create(AdRuleSet.defaultRules.map {
            if (it.id == "builtin_continue_video") it.copy(enabled = false) else it
        })
        assertFalse(AdDetector.inspectFocused(root, pkg, disabled)!!.isAd)
    }

    @Test fun landscapeRulesAreAppendedOnceWithoutResurrectingDeletions() {
        val prefs = context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE)
        val legacy = AdRuleSet.defaultRules.filterNot { it.id in landscapeRules }
        prefs.edit().putString("ad_rules_v1", AdRuleStore.encode(legacy)).commit()

        val store = AdRuleStore(context)
        val migrated = store.snapshot().rules
        assertEquals(legacy, migrated.filterNot { it.id in landscapeRules })
        assertTrue(migrated.any { it.id == "builtin_continue_video" })
        assertTrue(migrated.any { it.id == "builtin_unlock_next" })

        store.save(migrated.filterNot { it.id in landscapeRules })
        assertTrue(AdRuleStore(context).snapshot().rules.none { it.id in landscapeRules })
    }

    @Test fun landscapeRulesFollowDisabledStateOfExistingList() {
        val prefs = context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE)
        val legacy = AdRuleSet.defaultRules.filterNot { it.id in landscapeRules }.map { it.copy(enabled = false) }
        prefs.edit().putString("ad_rules_v1", AdRuleStore.encode(legacy)).commit()
        val migrated = AdRuleStore(context).snapshot().rules
        assertTrue(migrated.any { it.id in landscapeRules })
        assertTrue(migrated.none { it.enabled })
    }

    @Test fun landscapePromptTriggersAutomaticMediaSkipInFastMode() {
        val reader = Robolectric.buildService(SkipAdAccessibilityService::class.java).create().get()
        reader.javaClass.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(reader)
        RootWindowShadow.root = landscapeRoot("🔒 1秒后可上滑解锁下一集")
        ConfigManager.get(context).apply { autoSkip = true; fastSkip = true; detectIntervalMs = 2000 }
        media = MediaSession(context, "test").controller.also {
            shadowOf(it).setPackageName(pkg)
            shadowOf(context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager).addController(it)
        }
        floatingServiceOnTestLooper().get().onStartCommand(
            Intent(context, FloatingButtonService::class.java).setAction(FloatingButtonService.ACTION_START), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        reader.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED).apply {
            packageName = pkg
        })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(190))
        assertEquals("横屏顶部倒计时提示应在极速确认窗口内触发 skipToNext",
            PlaybackState.ACTION_SKIP_TO_NEXT, shadowOf(media!!.transportControls).lastPerformedAction)
    }
}
