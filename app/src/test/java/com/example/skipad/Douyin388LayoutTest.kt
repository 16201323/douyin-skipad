package com.example.skipad

import android.content.Context
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Geometry and ancestry from the vivo / Douyin 38.8.0 capture, with anonymized title. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [QueryNodeShadow::class])
class Douyin388LayoutTest {
    private val pkg = "com.ss.android.ugc.aweme"
    private val ruleId = "builtin_promotion_card"
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun reset() {
        context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun accessibilityConfigurationIncludesStructuralViewsUsedByPromotionCards() {
        val flags = context.resources.getXml(R.xml.accessibility_service_config).use { parser ->
            while (parser.eventType != org.xmlpull.v1.XmlPullParser.START_TAG) parser.next()
            parser.getAttributeIntValue("http://schemas.android.com/apk/res/android", "accessibilityFlags", 0)
        }
        assertEquals(0, flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS)
        assertTrue("Runtime services must see the same structural views as diagnostic captures",
            flags and AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS != 0)
    }

    private data class Page(val root: AccessibilityNodeInfo, val exit: AccessibilityNodeInfo,
        val footer: AccessibilityNodeInfo, val pager: AccessibilityNodeInfo,
        val outer: AccessibilityNodeInfo, val host: AccessibilityNodeInfo,
        val card: AccessibilityNodeInfo, val submit: AccessibilityNodeInfo, val cta: AccessibilityNodeInfo)

    private fun page(frame: Rect = Rect(0, 0, 1080, 2392), target: String = pkg, capturedDepth: Boolean = false): Page {
        fun rect(l: Int, t: Int, r: Int, b: Int) = Rect(frame.left + l * frame.width() / 1080,
            frame.top + t * frame.height() / 2392, frame.left + r * frame.width() / 1080,
            frame.top + b * frame.height() / 2392)
        fun node(text: String, bounds: Rect, id: String? = null, desc: String? = null) =
            AccessibilityNodeInfo.obtain().apply {
                packageName = target; this.text = text; contentDescription = desc; isVisibleToUser = true
                isEnabled = true; className = "android.view.ViewGroup"
                setBoundsInScreen(bounds); viewIdResourceName = id?.let { "$target:id/$it" }
            }
        val root = node("", frame)
        val exit = node("返回并退出", rect(162, 147, 402, 213), "byh")
        val footer = node("短剧 · 示例剧名", rect(138, 2168, 453, 2220), "clp")
        val pager = node("", rect(0, 0, 1080, 2266), "viewpager").apply { isScrollable = true }
        val outer = node("", rect(0, 0, 1080, 2119), "2f")
        val host = node("", rect(0, 0, 1080, 2119), "q3m")
        val card = node("", rect(36, 1576, 816, 2068))
        val submit = node("", rect(72, 1924, 780, 2032), desc = "提交,按钮,变暗,不可点击")
        val cta = node("", rect(336, 1947, 516, 2010), desc = "免费观看")
        shadowOf(root).addChild(exit); shadowOf(root).addChild(footer)
        var pagerParent = root
        if (capturedDepth) {
            repeat(6) { val wrapper = node("", rect(0, 0, 1080, 2266)); shadowOf(pagerParent).addChild(wrapper); pagerParent = wrapper }
            val outerPager = node("", rect(0, 0, 1080, 2266), "viewpager").apply { isScrollable = true }
            shadowOf(pagerParent).addChild(outerPager); pagerParent = outerPager
            repeat(7) { val wrapper = node("", rect(0, 0, 1080, 2266)); shadowOf(pagerParent).addChild(wrapper); pagerParent = wrapper }
        }
        shadowOf(pagerParent).addChild(pager)
        var hostParent = pager
        if (capturedDepth) repeat(4) { val wrapper = node("", rect(0, 0, 1080, 2119)); shadowOf(hostParent).addChild(wrapper); hostParent = wrapper }
        shadowOf(hostParent).addChild(outer); shadowOf(outer).addChild(host)
        // Actual tree contains anonymous wrappers between host and card and between card and submit.
        var parent = host
        repeat(3) { val wrapper = node("", rect(36, 1576, 816, 2068)); shadowOf(parent).addChild(wrapper); parent = wrapper }
        shadowOf(parent).addChild(card)
        val actionCard = node("", rect(36, 1720, 816, 2068))
        shadowOf(card).addChild(actionCard); shadowOf(actionCard).addChild(submit); shadowOf(submit).addChild(cta)
        return Page(root, exit, footer, pager, outer, host, card, submit, cta)
    }

    @Test fun capturedDescriptionOnlyCardIsRecognizedByFocusedAndFullScans() {
        for (target in listOf(pkg, "$pkg.lite")) {
            val page = page(target = target)
            for (result in listOf(AdDetector.inspectFocused(page.root, target), AdDetector.inspect(page.root, target))) {
                assertTrue("Captured promotion should be detected", result?.isAd == true)
                assertEquals(AdConfidence.MEDIUM, result!!.confidence)
                assertEquals(ruleId, result.ruleId)
            }
        }
    }

    @Test fun scaledOffsetWindowAndTextInsteadOfDescriptionRemainSupported() {
        val page = page(Rect(440, 600, 980, 1796))
        page.cta.text = "免费观看"; page.cta.contentDescription = null
        assertTrue(AdDetector.inspectFocused(page.root, pkg)!!.isAd)
    }

    @Test fun actual28AncestorDepthIsSupportedWithoutFallingBackToFullTreeTraversal() {
        val page = page(capturedDepth = true)
        assertTrue("Actual captured CTA has 28 ancestors", AdDetector.inspectFocused(page.root, pkg)?.isAd == true)
    }

    @Test fun everyRequiredPieceMustBePresentAndInTheCorrectRegion() {
        // 校验真正的结构约束，而不是抖音易变的混淆资源 ID：换 ID 不应破坏识别；
        // 但缺少提交按钮角色、可滚动播放器、低位卡片几何等任一关键条件都必须阻止跳过。
        val mutations: List<(Page) -> Unit> = listOf(
            { it.exit.text = "返回" }, { it.exit.setBoundsInScreen(Rect(162, 1200, 402, 1266)) },
            { it.footer.text = "普通视频" }, { it.pager.isScrollable = false },
            { it.pager.setBoundsInScreen(Rect(0, 0, 1080, 200)) },
            { it.submit.contentDescription = "提交,变暗" }, { it.submit.contentDescription = "普通按钮" },
            { it.cta.contentDescription = "免费" },
            { it.cta.setBoundsInScreen(Rect(336, 400, 516, 460)) },
            { it.card.setBoundsInScreen(Rect(0, 0, 1080, 2392)) },
            { it.host.isVisibleToUser = false }, { it.cta.isVisibleToUser = false },
            { it.cta.packageName = "other.package" }, { it.host.packageName = "other.package" }
        )
        mutations.forEachIndexed { index, mutate ->
            val page = page(); mutate(page)
            assertFalse("Missing/invalid condition $index must prevent a skip", AdDetector.inspectFocused(page.root, pkg)?.isAd == true)
        }
    }

    @Test fun ordinaryPlayerCanBeObservedWithoutTreatingFreeMembershipOrBrandAsAds() {
        val page = page()
        page.cta.contentDescription = "免广告"
        val result = AdDetector.inspectFocused(page.root, pkg)!!
        assertTrue("New exit alias plus footer and pager establish context", result.inPlayer)
        assertFalse(result.isAd)
        page.cta.contentDescription = "红果免费短剧"
        assertFalse(AdDetector.inspectFocused(page.root, pkg)!!.isAd)
        page.cta.contentDescription = "免费观看"
        page.submit.contentDescription = "普通按钮"
        assertFalse("A generic CTA must not be sufficient without verified structure", AdDetector.inspectFocused(page.root, pkg)!!.isAd)
    }

    @Test fun genericExitWithoutFooterAndPagerCannotEnableOtherAdRules() {
        val page = page()
        page.footer.text = "普通视频"; page.cta.contentDescription = "广告"
        page.cta.setBoundsInScreen(Rect(20, 1900, 100, 1950))
        assertFalse(AdDetector.inspectFocused(page.root, pkg)!!.inPlayer)
    }

    @Test fun commentsSearchAndInputPanelsPreventPromotionActions() {
        for (panel in listOf("评论列表", "搜索结果", "会员权益")) {
            val page = page()
            page.outer.contentDescription = panel
            assertFalse(AdDetector.inspectFocused(page.root, pkg)!!.isAd)
        }
        val page = page()
        page.submit.isEditable = true; page.submit.isFocused = true
        assertFalse(AdDetector.inspectFocused(page.root, pkg)!!.isAd)
    }

    @Test fun resourceNamesHaveNoEffectOnCardOrPanel() {
        val page = page(capturedDepth = true)
        val reference = AdDetector.inspectFocused(page.root, pkg)!!
        assertTrue(reference.isAd)
        fun rename(node: AccessibilityNodeInfo, prefix: String?) {
            node.viewIdResourceName = prefix?.let { "$pkg:id/$it" + kotlin.random.Random.nextInt(99999) }
            repeat(node.childCount) { rename(node.getChild(it), prefix) }
        }
        for (prefix in listOf(null, "comment_list", "vip", "random")) {
            rename(page.root, prefix)
            assertEquals(reference, AdDetector.inspectFocused(page.root, pkg))
            page.outer.contentDescription = "搜索结果"
            assertFalse(AdDetector.inspectFocused(page.root, pkg)!!.isAd)
            page.outer.contentDescription = null
        }
    }

    @Test fun crossWindowCardIsRejected() {
        val page = page()
        val anotherWindow = AccessibilityWindowInfo.obtain()
        shadowOf(anotherWindow).setId(42)
        shadowOf(page.host).setAccessibilityWindowInfo(anotherWindow)
        assertFalse(AdDetector.inspectFocused(page.root, pkg)?.isAd == true)
    }

    @Test fun unknownPromotionStructureCannotConfirmAdDisappearanceOrUnlockRepeatedSkipping() {
        val page = page()
        val observed = AdDetector.inspectFocused(page.root, pkg)!!
        val gate = AdSkipGate()
        gate.markSent(observed, 0)
        // 结构不再成立（提交按钮失去提交角色）但播放器上下文仍在 → 保持 WEAK 不确定，
        // 不能确认广告消失、不能解锁重复跳过。
        page.submit.contentDescription = "普通按钮"
        val unknown = AdDetector.inspectFocused(page.root, pkg)!!
        assertEquals("Broken promotion structure must stay uncertain", AdConfidence.WEAK, unknown.confidence)
        gate.evaluate(unknown, 400); gate.evaluate(unknown, 1500)
        page.submit.contentDescription = "提交,按钮,变暗,不可点击"
        assertFalse(gate.evaluate(AdDetector.inspectFocused(page.root, pkg), 2000).send)
        assertFalse(gate.evaluate(AdDetector.inspectFocused(page.root, pkg), 2400).send)
    }

    @Test fun ruleSwitchAndDeletionAreHonoredAndNewEvidenceUsesExistingConfirmationGate() {
        val page = page()
        val rules = AdRuleSet.defaults
        assertTrue("New combination rule must be available", rules.rules.any { it.id == ruleId })
        for (disabled in listOf(rules.rules.map { if (it.id == ruleId) it.copy(enabled = false) else it },
            rules.rules.filterNot { it.id == ruleId })) {
            assertFalse(AdDetector.inspectFocused(page.root, pkg, AdRuleSet.create(disabled))!!.isAd)
        }
        val observed = AdDetector.inspectFocused(page.root, pkg)!!
        val gate = AdSkipGate()
        assertFalse(gate.evaluate(observed, 0).send)
        assertFalse(gate.evaluate(observed, 299).send)
        assertTrue(gate.evaluate(observed, 300).send)
        gate.markSent(observed, 300)
        assertFalse("Persistent card may not be skipped repeatedly", gate.evaluate(observed, 5000).send)
    }

    @Test fun legacyRulesUpgradeOnceWithoutOverwritingEditsOrResurrectingDeletedRules() {
        val prefs = context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE)
        val legacy = AdRuleSet.defaultRules.filterNot { it.id == ruleId }.mapIndexed { index, rule ->
            if (index == 0) rule.copy(enabled = false, name = "已编辑") else rule
        }
        prefs.edit().putString("ad_rules_v1", AdRuleStore.encode(legacy)).commit()
        val store = AdRuleStore(context)
        val migrated = store.snapshot().rules
        assertEquals(legacy, migrated.filterNot { it.id == ruleId })
        assertTrue("Migration should append promotion rule", migrated.any { it.id == ruleId })
        store.save(migrated.map { if (it.id == ruleId) it.copy(enabled = false) else it })
        assertFalse(AdRuleStore(context).snapshot().rules.single { it.id == ruleId }.enabled)
        store.save(legacy)
        assertEquals(legacy, AdRuleStore(context).snapshot().rules)
        store.reset()
        assertEquals(AdRuleSet.defaultRules, store.snapshot().rules)
    }

    @Test fun legacyFullOrEmptyListsStayWithinUserIntentAndCapacity() {
        val prefs = context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE)
        val full = (0 until AdRuleStore.MAX_RULES).map { AdRule("custom_$it", "自定义$it", "自定义提示$it") }
        prefs.edit().putString("ad_rules_v1", AdRuleStore.encode(full)).commit()
        assertEquals(full, AdRuleStore(context).snapshot().rules)
        // A full list is considered handled: removing a custom rule later must not unexpectedly insert a built-in.
        AdRuleStore(context).save(full.dropLast(1))
        assertEquals(full.dropLast(1), AdRuleStore(context).snapshot().rules)
        prefs.edit().clear().putString("ad_rules_v1", "[]").commit()
        assertTrue("Deliberately empty legacy lists remain empty", AdRuleStore(context).snapshot().rules.isEmpty())
    }

    @Test fun migrationDoesNotEnableDetectionWhenEveryLegacyRuleWasDisabled() {
        val legacy = AdRuleSet.defaultRules.filterNot { it.id == ruleId }.map { it.copy(enabled = false) }
        context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE).edit()
            .putString("ad_rules_v1", AdRuleStore.encode(legacy)).commit()
        val migrated = AdRuleStore(context).snapshot().rules
        assertTrue(migrated.any { it.id == ruleId })
        assertTrue(migrated.none { it.enabled })
    }

    @Test fun editedPromotionTextStillRequiresTheVerifiedTemplate() {
        val page = page()
        page.cta.contentDescription = "点击观看按钮"
        val custom = AdRuleSet.defaultRules.single { it.id == ruleId }.copy(pattern = "点击观看")
        val rules = AdRuleSet.create(listOf(custom))
        assertTrue(AdDetector.inspectFocused(page.root, pkg, rules)!!.isAd)
        page.submit.contentDescription = "普通按钮"
        assertFalse("Edited CTA text still requires the verified structure", AdDetector.inspectFocused(page.root, pkg, rules)!!.isAd)
    }
}
