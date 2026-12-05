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

    private fun landscapeRoot(prompt: String?, chrome: Boolean = true, card: Boolean = true): AccessibilityNodeInfo {
        val root = node("", Rect(0, 0, 2400, 1080))
        if (chrome) {
            shadowOf(root).addChild(node("退出", Rect(60, 40, 300, 120)))
            shadowOf(root).addChild(node("反馈", Rect(2050, 55, 2160, 110)))
        }
        if (prompt != null) shadowOf(root).addChild(node(prompt, Rect(1480, 50, 1960, 115)))
        if (card) {
            // 广告卡片与底部编辑工具条只是同一页面上的其他内容，不能单独成为广告证据。
            shadowOf(root).addChild(node("广告", Rect(1360, 745, 1420, 790)))
            shadowOf(root).addChild(node("后海有树", Rect(1430, 740, 1650, 800)))
            shadowOf(root).addChild(node("查看详情", Rect(1950, 745, 2100, 800)))
            shadowOf(root).addChild(node("一键出片", Rect(100, 800, 250, 860)))
            shadowOf(root).addChild(node("智能精修", Rect(280, 800, 430, 860)))
        }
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

    @Test fun landscapePromptOutsideTopRegionNeedsChromeContext() {
        val root = landscapeRoot(null, chrome = false)
        // 没有顶部提示，也没有「退出 + 反馈」播放器外壳：底部提示不能单独建立横屏上下文。
        shadowOf(root).addChild(node("上滑继续观看视频", Rect(950, 950, 1450, 1020)))
        val result = AdDetector.inspectFocused(root, pkg)!!
        assertFalse(result.inPlayer)
        assertFalse(result.isAd)
    }

    @Test fun portraitTopPromptDoesNotGainLandscapeContext() {
        val root = node("", Rect(0, 0, 1080, 2400))
        shadowOf(root).addChild(node("上滑继续观看视频", Rect(540, 40, 1040, 110)))
        shadowOf(root).addChild(node("退出", Rect(40, 120, 280, 200)))
        shadowOf(root).addChild(node("反馈", Rect(960, 120, 1060, 190)))
        val result = AdDetector.inspectFocused(root, pkg)!!
        assertFalse(result.inPlayer)
        assertFalse(result.isAd)
    }

    @Test fun landscapeCardBadgeWithPlayerChromeIsRecognized() {
        val result = AdDetector.inspectFocused(landscapeRoot(null), pkg)!!
        assertTrue("退出 + 反馈应建立横屏播放器上下文", result.inPlayer)
        assertTrue(result.isAd)
        assertEquals(AdConfidence.MEDIUM, result.confidence)
        assertEquals("builtin_badge", result.ruleId)
        assertTrue(result.reason.contains("landscapeBadge=true"))
    }

    @Test fun landscapeCardBadgeWithoutChromeIsIgnored() {
        val result = AdDetector.inspectFocused(landscapeRoot(null, chrome = false), pkg)!!
        assertFalse(result.inPlayer)
        assertFalse(result.isAd)
    }

    @Test fun landscapeMiddleBadgeKeepsTheBottomCardConstraint() {
        val root = node("", Rect(0, 0, 2400, 1080))
        shadowOf(root).addChild(node("退出", Rect(60, 40, 300, 120)))
        shadowOf(root).addChild(node("反馈", Rect(2050, 55, 2160, 110)))
        // 「广告」文案在页面中部，不在底部广告卡区域，不能当作卡片角标。
        shadowOf(root).addChild(node("广告", Rect(1360, 420, 1420, 465)))
        val result = AdDetector.inspectFocused(root, pkg)!!
        assertTrue(result.inPlayer)
        assertFalse(result.isAd)
        assertEquals(AdConfidence.WEAK, result.confidence)
    }

    @Test fun landscapeLiveEntryWithPlayerChromeIsRecognized() {
        val root = landscapeRoot(null)
        shadowOf(root).addChild(node("点击进入直播间", Rect(880, 550, 1520, 650)))
        val result = AdDetector.inspectFocused(root, pkg)!!
        assertTrue(result.inPlayer)
        assertTrue(result.isAd)
        assertEquals(AdConfidence.MEDIUM, result.confidence)
        assertEquals("builtin_live_entry", result.ruleId)
    }

    @Test fun disabledLandscapeRuleStopsDetection() {
        val root = landscapeRoot("⌃ 上滑继续观看视频", card = false)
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

    private fun liveWatchRoot(footer: Boolean = true, cta: String? = "点击观看直播"): AccessibilityNodeInfo {
        val root = node("", Rect(0, 0, 2400, 1080))
        // 左上「返回并退出」+ 底部剧名栏是横屏短剧播放器的稳定上下文（没有竖屏的「退出短剧」锚点）。
        shadowOf(root).addChild(node("返回并退出", Rect(60, 40, 300, 120)))
        if (footer) shadowOf(root).addChild(node("短剧 · 我靠现代美食在古代", Rect(200, 950, 1500, 1030)))
        if (cta != null) shadowOf(root).addChild(node(cta, Rect(760, 640, 1640, 740)))
        return root
    }

    @Test fun landscapeLiveWatchCtaWithDramaFooterIsRecognized() {
        val result = AdDetector.inspectFocused(liveWatchRoot(), pkg)!!
        assertTrue("返回并退出 + 底部剧名应建立横屏短剧播放器上下文", result.inPlayer)
        assertTrue(result.isAd)
        assertEquals(AdConfidence.MEDIUM, result.confidence)
        assertEquals("builtin_live_watch", result.ruleId)
    }

    @Test fun landscapeLiveWatchCtaWithoutDramaFooterIsIgnored() {
        // 缺少底部剧名栏，只剩孤立行动按钮，不能建立播放器上下文，避免普通横屏页面误判。
        val result = AdDetector.inspectFocused(liveWatchRoot(footer = false), pkg)!!
        assertFalse(result.inPlayer)
        assertFalse(result.isAd)
    }

    @Test fun landscapeDramaFooterWithoutCtaIsNotAnAd() {
        // 正常横屏短剧页有「返回并退出 + 底部剧名」但没有直播/广告行动按钮时，不应识别为广告。
        val result = AdDetector.inspectFocused(liveWatchRoot(cta = null), pkg)!!
        assertTrue(result.inPlayer)
        assertFalse(result.isAd)
        assertEquals(AdConfidence.NONE, result.confidence)
    }

    @Test fun liveWatchRuleMigratesOnceWithoutResurrectingDeletion() {
        val prefs = context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE)
        val legacy = AdRuleSet.defaultRules.filterNot { it.id == "builtin_live_watch" }
        prefs.edit().putString("ad_rules_v1", AdRuleStore.encode(legacy))
            .putBoolean("landscape_rules_migrated_v1", true).commit()

        val migrated = AdRuleStore(context).snapshot().rules
        assertTrue(migrated.any { it.id == "builtin_live_watch" })

        AdRuleStore(context).save(migrated.filterNot { it.id == "builtin_live_watch" })
        assertTrue(AdRuleStore(context).snapshot().rules.none { it.id == "builtin_live_watch" })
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
