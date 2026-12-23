package com.example.skipad

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 抖音短剧播放器内「推广卡片」全屏广告页：顶部出现「全剧免广告>」会员入口，
 * 但没有「第N集/选集」等锚点，也没有 PromotionCardTemplate 依赖的版本化控件 id。
 * 模拟真实截图节点树，验证新增的「广告提示 + 返回并退出 + 底部短剧条」分支能检出，
 * 且正常看剧页不会被误判。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [QueryNodeShadow::class])
class DouyinPromoVipAdTest {
    private val pkg = "com.ss.android.ugc.aweme"
    private val vipRuleId = "builtin_vip_promo"
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private data class Page(val root: AccessibilityNodeInfo, val vip: AccessibilityNodeInfo,
        val exit: AccessibilityNodeInfo, val footer: AccessibilityNodeInfo,
        val badge: AccessibilityNodeInfo)

    private fun page(frame: Rect = Rect(0, 0, 1080, 2392)): Page {
        fun rect(l: Int, t: Int, r: Int, b: Int) = Rect(frame.left + l * frame.width() / 1080,
            frame.top + t * frame.height() / 2392, frame.left + r * frame.width() / 1080,
            frame.top + b * frame.height() / 2392)
        fun node(text: String, bounds: Rect, id: String? = null, desc: String? = null) =
            AccessibilityNodeInfo.obtain().apply {
                packageName = pkg; this.text = text; contentDescription = desc; isVisibleToUser = true
                isEnabled = true; className = "android.view.ViewGroup"
                setBoundsInScreen(bounds); viewIdResourceName = id?.let { "$pkg:id/$it" }
            }
        val root = node("", frame)
        // 顶部左：返回并退出（genericExitFound）
        val exit = node("返回并退出", rect(162, 147, 402, 213), "byh")
        // 顶部右：全剧免广告>（命中 PROMPT 规则，广告提示）。
        // 注意：节点 id 不能含 "vip"，否则会被 excludedIds 当成 VIP 面板排除出扫描。
        val vip = node("全剧免广告>", rect(720, 147, 1000, 213))
        // 中部介绍栏旁的小「广告」字样：不贴左右边缘，badgeFound 应为 false，
        // 用来证明新分支不依赖边缘角标。
        val badge = node("广告", rect(600, 1700, 660, 1740))
        // 底部：当前正在看的剧名条（dramaFooterFound）
        val footer = node("短剧 · 我靠现代美食在古…158集全 免费", rect(138, 2168, 940, 2220), "clp")
        // 推广 CTA「免费观看」（命中 PROMOTION，但无 q3m/2f 模板，promotionRule 为 null）
        val cta = node("", rect(336, 1947, 516, 2010), desc = "免费观看")
        shadowOf(root).addChild(exit); shadowOf(root).addChild(vip)
        shadowOf(root).addChild(badge); shadowOf(root).addChild(footer); shadowOf(root).addChild(cta)
        return Page(root, vip, exit, footer, badge)
    }

    @Test fun vipPromoEntryWithExitAndFooterIsDetectedAsAd() {
        val page = page()
        for (result in listOf(AdDetector.inspectFocused(page.root, pkg), AdDetector.inspect(page.root, pkg))) {
            assertTrue("推广广告页应被识别为广告", result?.isAd == true)
            assertEquals("命中广告提示应为 HIGH 置信度", AdConfidence.HIGH, result!!.confidence)
            assertEquals(vipRuleId, result.ruleId)
        }
    }

    @Test fun removingVipPromptMakesPageUnrecognized() {
        val page = page()
        page.vip.text = "" // 去掉「全剧免广告」后，promptFound 不再成立
        val result = AdDetector.inspectFocused(page.root, pkg)!!
        assertFalse("缺少广告提示时不应判为广告", result.isAd)
    }

    @Test fun normalPlayerPageIsNotFalsePositive() {
        // 正常看剧页：有「第1集」「选集」「返回并退出」「底部剧名」，但没有「全剧免广告」。
        val frame = Rect(0, 0, 1080, 2392)
        fun rect(l: Int, t: Int, r: Int, b: Int) = Rect(l, t, r, b)
        fun node(text: String, bounds: Rect, id: String? = null) =
            AccessibilityNodeInfo.obtain().apply {
                packageName = pkg; this.text = text; isVisibleToUser = true; isEnabled = true
                className = "android.view.ViewGroup"; setBoundsInScreen(bounds)
                viewIdResourceName = id?.let { "$pkg:id/$it" }
            }
        val root = node("", frame)
        shadowOf(root).addChild(node("返回并退出", rect(162, 147, 402, 213), "byh"))
        shadowOf(root).addChild(node("第 1 集", rect(480, 120, 600, 180)))
        shadowOf(root).addChild(node("选集", rect(900, 120, 1020, 180)))
        shadowOf(root).addChild(node("短剧 · 我靠现代美食在古…158集全 免费", rect(138, 2168, 940, 2220), "clp"))
        val result = AdDetector.inspectFocused(root, pkg)!!
        assertTrue("正常页应仍被识别为播放器上下文", result.inPlayer)
        assertFalse("正常看剧页不得误判为广告", result.isAd)
    }

    @Test fun missingExitOrFooterCannotConfirmAd() {
        val noExit = page(); noExit.exit.text = "返回"
        assertFalse("缺少返回并退出不应判为广告", AdDetector.inspectFocused(noExit.root, pkg)!!.isAd)
        val noFooter = page(); noFooter.footer.text = "普通视频标题"
        assertFalse("缺少底部剧名条不应判为广告", AdDetector.inspectFocused(noFooter.root, pkg)!!.isAd)
    }

    @Test fun legacyRulesGetVipPromoRuleMigrated() {
        val legacy = AdRuleSet.defaultRules.filterNot { it.id == vipRuleId }
        context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE).edit()
            .putString("ad_rules_v1", AdRuleStore.encode(legacy)).commit()
        val migrated = AdRuleStore(context).snapshot().rules
        assertEquals(legacy, migrated.filterNot { it.id == vipRuleId })
        assertTrue("旧安装应迁移补上全剧免广告规则", migrated.any { it.id == vipRuleId })
    }

    @Test fun migrationKeepsVipPromoDisabledWhenAllLegacyRulesDisabled() {
        val legacy = AdRuleSet.defaultRules.filterNot { it.id == vipRuleId }.map { it.copy(enabled = false) }
        context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE).edit()
            .putString("ad_rules_v1", AdRuleStore.encode(legacy)).commit()
        val migrated = AdRuleStore(context).snapshot().rules
        assertTrue(migrated.any { it.id == vipRuleId })
        assertTrue("全部旧规则关闭时，迁移的新规则也应关闭", migrated.none { it.enabled })
    }
}
