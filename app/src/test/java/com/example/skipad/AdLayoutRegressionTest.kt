package com.example.skipad

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 根据用户截图构造的布局回归，不代替目标应用实际节点采样。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [QueryNodeShadow::class])
class AdLayoutRegressionTest {
    @Test fun captionAdBeforeExpandControlIsRecognizedWithoutMatchingNegativeCaptions() {
        val pkg = "com.ss.android.ugc.aweme"
        for ((caption, expected) in listOf("精彩剧情推荐 广告 展开" to true,
            "精彩剧情推荐 广告展开" to true, "这个视频不是广告 展开" to false,
            "免费观看免广告 展开" to false, "普通剧情介绍 展开" to false)) {
            val root = player(pkg)
            shadowOf(root).addChild(node(pkg, caption, Rect(42, 2249, 914, 2406), "desc"))
            assertEquals(caption, expected, AdDetector.inspectFocused(root, pkg)!!.isAd)
        }
    }
    private val packages = listOf("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite")
    private fun node(pkg: String, text: String, bounds: Rect, id: String? = null) = AccessibilityNodeInfo.obtain().apply {
        packageName = pkg; this.text = text; isVisibleToUser = true
        viewIdResourceName = id?.let { "$pkg:id/$it" }; setBoundsInScreen(bounds)
    }
    private fun player(pkg: String, frame: Rect = Rect(0, 0, 1240, 2772)) = node(pkg, "", frame).also { root ->
        fun scaled(x: Int, y: Int, r: Int, b: Int) = Rect(frame.left + x * frame.width() / 1240,
            frame.top + y * frame.height() / 2772, frame.left + r * frame.width() / 1240,
            frame.top + b * frame.height() / 2772)
        shadowOf(root).addChild(node(pkg, "退出短剧", scaled(189, 185, 413, 262)))
        shadowOf(root).addChild(node(pkg, "短剧 · 示例剧名 · 138集全 免费", scaled(35, 2630, 1010, 2750)))
    }

    @Test fun captionAndNegativeExamplesSurviveResourceNameChanges() {
        val pkg = packages.first()
        for (text in listOf("精彩剧情推荐 广告 展开", "这个视频不是广告", "普通介绍 展开")) {
            val root = player(pkg)
            val caption = node(pkg, text, Rect(42, 2249, 914, 2406))
            shadowOf(root).addChild(caption)
            val expected = AdDetector.inspectFocused(root, pkg)!!
            assertEquals(text.startsWith("精彩"), expected.isAd)
            for (name in listOf("vip", "comment_list", "desc", "j0f")) {
                caption.viewIdResourceName = "$pkg:id/$name"
                assertEquals(expected, AdDetector.inspectFocused(root, pkg))
            }
        }
    }

    @Test fun targetedQueriesPreserveAdEvidenceAndRejectPanelContent() {
        val pkg = packages.first()
        val rules = AdRuleSet.defaults
        for (label in listOf("上滑继续观看短剧", "5秒后可继续看下一集", "剧情介绍 广告 展开", "广告", "普通剧情介绍")) {
            val root = player(pkg)
            val bounds = if (label == "广告") Rect(30, 2150, 108, 2200) else Rect(42, 2249, 914, 2406)
            shadowOf(root).addChild(node(pkg, label, bounds))
            val full = AdDetector.inspect(root, pkg)!!
            val targeted = AdDetector.inspectByText(root, pkg, rules, false)!!
            assertEquals(label, full.confidence, targeted.confidence)
            assertEquals(label, full.ruleKey, targeted.ruleKey)
        }
        val root = player(pkg)
        val panel = node(pkg, "评论列表", Rect(0, 1000, 1240, 2772))
        shadowOf(root).addChild(panel)
        shadowOf(panel).addChild(node(pkg, "上滑继续观看短剧", Rect(100, 2050, 600, 2200)))
        assertFalse(AdDetector.inspectByText(root, pkg, rules, true)?.isAd == true)
    }

    @Test fun playerFooterIsNotACommentSheetBySizeAlone() {
        val pkg = packages.first()
        val root = player(pkg)
        val footer = node(pkg, "", Rect(0, 1000, 1240, 2772))
        shadowOf(root).addChild(footer)
        shadowOf(footer).addChild(node(pkg, "第15集", Rect(50, 2000, 200, 2140)))
        shadowOf(footer).addChild(node(pkg, "短剧 · 剧名", Rect(50, 2560, 800, 2700)))
        assertTrue(AdDetector.inspect(root, pkg)!!.inPlayer)
        assertTrue(AdDetector.inspectByText(root, pkg, AdRuleSet.defaults, false)!!.inPlayer)
    }

    @Test fun oversizedTreeCannotProveAnAdOrItsDisappearance() {
        val pkg = packages.first()
        val root = player(pkg)
        shadowOf(root).addChild(node(pkg, "上滑继续观看短剧", Rect(100, 2100, 500, 2200)))
        var parent = root
        repeat(62) {
            val child = node(pkg, "", Rect(0, 0, 1240, 2772))
            shadowOf(parent).addChild(child)
            parent = child
        }
        assertNull(AdDetector.inspectFocused(root, pkg))
    }

    @Test fun mergedLiveBadgesKeepTheCombinedContextRequirement() {
        for (pkg in packages) for (badge in listOf("直播中", "直播中 你的关注", "直播中 有某地可用门店")) {
            val root = player(pkg)
            val right = if (badge == "直播中") 260 else 610
            shadowOf(root).addChild(node(pkg, badge, Rect(42, 2280, right, 2360)))
            shadowOf(root).addChild(node(pkg, "点击进入直播间", Rect(320, 1850, 920, 2010)))
            assertTrue("$pkg / $badge", AdDetector.inspectFocused(root, pkg)!!.isAd)
            val noFooter = node(pkg, "", Rect(0, 0, 1240, 2772))
            shadowOf(noFooter).addChild(node(pkg, "退出短剧", Rect(189, 185, 413, 262)))
            shadowOf(noFooter).addChild(node(pkg, badge, Rect(42, 2280, 610, 2360)))
            shadowOf(noFooter).addChild(node(pkg, "点击进入直播间", Rect(320, 1850, 920, 2010)))
            assertFalse("缺剧名不能只凭直播文字判断广告", AdDetector.inspectFocused(noFooter, pkg)!!.isAd)
        }
    }

    @Test fun liveStreamInsertWithoutAccessibilityBadgeIsStillRecognized() {
        for (pkg in packages) {
            // 实测 41.4.0 直播流插播：「直播中」角标与 WebView 底卡（广告/讲解中）都不进入无障碍树，
            // 可用信号只剩直播入口 CTA + 退出短剧 + 底部剧名，不得因缺角标而漏识别。
            val root = player(pkg)
            shadowOf(root).addChild(node(pkg, "点击进入直播间", Rect(320, 1850, 920, 2010)))
            val observation = AdDetector.inspectFocused(root, pkg)!!
            assertTrue("$pkg", observation.isAd)
            assertEquals("builtin_live_entry", observation.ruleId)
        }
    }

    @Test fun liveInsertStillRequiresTheDramaExitAnchor() {
        val pkg = packages.first()
        val root = node(pkg, "", Rect(0, 0, 1240, 2772))
        shadowOf(root).addChild(node(pkg, "短剧 · 示例剧名 · 138集全 免费", Rect(35, 2630, 1010, 2750)))
        shadowOf(root).addChild(node(pkg, "点击进入直播间", Rect(320, 1850, 920, 2010)))
        assertFalse("缺少退出短剧锚点不能凭直播入口判广告", AdDetector.inspectFocused(root, pkg)!!.isAd)
    }

    @Test fun decoratedLiveEntryIsRecognizedInsideTheSameCombinedContext() {
        val pkg = packages.first()
        val root = player(pkg)
        shadowOf(root).addChild(node(pkg, "直播中", Rect(42, 2280, 260, 2360)))
        shadowOf(root).addChild(node(pkg, "▥ 点击进入直播间 按钮", Rect(320, 1850, 920, 2010)))
        assertTrue(AdDetector.inspectFocused(root, pkg)!!.isAd)
    }

    @Test fun separateAdLabelBesideDescriptionCanBeCentered() {
        for (pkg in packages) {
            val root = player(pkg)
            shadowOf(root).addChild(node(pkg, "在天地间感受山河万里 展开", Rect(42, 2420, 760, 2565), "desc"))
            shadowOf(root).addChild(node(pkg, "广告", Rect(792, 2524, 860, 2569)))
            assertTrue(AdDetector.inspectFocused(root, pkg)!!.isAd)
        }
    }

    @Test fun decoratedContinuePromptStillHonorsDisabledRule() {
        for (pkg in packages) {
            val root = player(pkg)
            shadowOf(root).addChild(node(pkg, "⌃ 上滑继续观看短剧", Rect(405, 2665, 850, 2730)))
            assertTrue(AdDetector.inspectFocused(root, pkg)!!.isAd)
            val disabled = AdRuleSet.create(AdRuleSet.defaultRules.map { it.copy(enabled = false) })
            assertFalse(AdDetector.inspectFocused(root, pkg, disabled)!!.isAd)
        }
    }

    @Test fun unrelatedCenteredAdWordsAndNegativeCaptionRemainIgnored() {
        for (text in listOf("广告", "免广告", "不是广告")) {
            val root = player(packages.first())
            shadowOf(root).addChild(node(packages.first(), text, Rect(700, 1900, 800, 1940)))
            assertFalse(AdDetector.inspectFocused(root, packages.first())!!.isAd)
        }
        val root = player(packages.first())
        shadowOf(root).addChild(node(packages.first(), "这个视频不是广告", Rect(42, 2420, 760, 2565), "desc"))
        assertFalse(AdDetector.inspectFocused(root, packages.first())!!.isAd)
    }

    @Test fun centeredAdLabelNeedsNearbyCaptionAndExitAnchor() {
        val pkg = packages.first()
        val root = player(pkg)
        shadowOf(root).addChild(node(pkg, "广告", Rect(792, 2524, 860, 2569)))
        assertFalse("没有介绍栏时不能把居中文案当成广告角标", AdDetector.inspectFocused(root, pkg)!!.isAd)
        val ordinary = node(pkg, "", Rect(0, 0, 1240, 2772))
        shadowOf(ordinary).addChild(node(pkg, "这是一段普通视频介绍", Rect(42, 2420, 760, 2565), "desc"))
        shadowOf(ordinary).addChild(node(pkg, "广告", Rect(792, 2524, 860, 2569)))
        assertFalse("缺少短剧退出锚点不能启用介绍栏旁标签规则", AdDetector.inspectFocused(ordinary, pkg)!!.isAd)
    }
}
