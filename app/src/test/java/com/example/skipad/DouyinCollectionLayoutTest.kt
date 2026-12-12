package com.example.skipad

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 抖音把短剧播放器改版为“合集”后的布局回归（依据用户 2026-12 截图构造，已匿名化）。
 * 顶部入口从“退出短剧”变成“退出合集”，底部提示从“上滑继续观看短剧”变成“上滑继续观看合集”，
 * 且不再有“短剧·剧名”底栏；缺任一适配都会让播放器上下文不成立、整页漏识别。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [QueryNodeShadow::class])
class DouyinCollectionLayoutTest {
    private val packages = listOf("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite")
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val frame = Rect(0, 0, 1240, 2772)

    @Before fun reset() {
        context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun node(pkg: String, text: String, bounds: Rect, id: String? = null,
                     desc: String? = null) = AccessibilityNodeInfo.obtain().apply {
        packageName = pkg; this.text = text; contentDescription = desc; isVisibleToUser = true
        isEnabled = true; className = "android.view.ViewGroup"
        viewIdResourceName = id?.let { "$pkg:id/$it" }; setBoundsInScreen(bounds)
    }

    /** 合集播放器公共骨架：左上“退出合集”，无“短剧·剧名”底栏。 */
    private fun collectionPlayer(pkg: String): AccessibilityNodeInfo {
        val root = node(pkg, "", frame)
        shadowOf(root).addChild(node(pkg, "退出合集", Rect(160, 150, 420, 230)))
        return root
    }

    @Test fun collectionLiveAdWithBottomPromptIsRecognizedByBothScans() {
        for (pkg in packages) {
            val root = collectionPlayer(pkg)
            shadowOf(root).addChild(node(pkg, "直播中", Rect(40, 2280, 260, 2360)))
            shadowOf(root).addChild(node(pkg, "点击进入直播间", Rect(330, 1840, 910, 2000)))
            shadowOf(root).addChild(node(pkg, "上滑继续观看合集", Rect(420, 2680, 840, 2745)))
            for (result in listOf(AdDetector.inspectFocused(root, pkg), AdDetector.inspect(root, pkg))) {
                assertTrue("$pkg collection live ad should be detected", result?.isAd == true)
                assertEquals("$pkg prompt evidence should win", AdConfidence.HIGH, result!!.confidence)
                assertEquals("builtin_continue_collection", result.ruleId)
            }
        }
    }

    @Test fun decoratedCollectionPromptIsRecognizedAndDisabledRuleSuppressesIt() {
        for (pkg in packages) {
            val root = collectionPlayer(pkg)
            shadowOf(root).addChild(node(pkg, "▥ 点击进入直播间 按钮", Rect(330, 1840, 910, 2000)))
            shadowOf(root).addChild(node(pkg, "⌃ 上滑继续观看合集 按钮", Rect(420, 2680, 840, 2745)))
            assertTrue(AdDetector.inspectFocused(root, pkg)!!.isAd)
            val disabled = AdRuleSet.create(AdRuleSet.defaultRules.map { it.copy(enabled = false) })
            assertFalse("关闭规则后合集提示不应触发", AdDetector.inspectFocused(root, pkg, disabled)!!.isAd)
        }
    }

    @Test fun collectionCountdownLockIsRecognized() {
        for (pkg in packages) {
            for (label in listOf("倒计时结束后可继续滑动", "🔒 倒计时结束后可继续滑动")) {
                val root = collectionPlayer(pkg)
                shadowOf(root).addChild(node(pkg, label, Rect(380, 1200, 860, 1290)))
                val result = AdDetector.inspectFocused(root, pkg)!!
                assertTrue("$pkg / $label", result.isAd)
                assertEquals(AdConfidence.HIGH, result.confidence)
                assertEquals("builtin_wait_continue", result.ruleId)
            }
        }
    }

    @Test fun collectionPromotionCardWithAdBadgeIsRecognizedWithoutBottomPrompt() {
        // 截图里的直播间同款卡：左上“广告”小角标 + “查看详情”行动按钮。底部没有“上滑继续观看合集”时，
        // 修复“退出合集”锚点后应能走边缘角标路径命中；缺锚点则必须漏识别。
        for (pkg in packages) {
            val root = collectionPlayer(pkg)
            shadowOf(root).addChild(node(pkg, "广告", Rect(40, 2500, 110, 2545)))
            shadowOf(root).addChild(node(pkg, "直播间内同款", Rect(300, 2480, 760, 2540)))
            shadowOf(root).addChild(node(pkg, "查看详情", Rect(900, 2490, 1180, 2550)))
            val result = AdDetector.inspectFocused(root, pkg)!!
            assertTrue("$pkg promotion badge should be detected", result.isAd)
            assertEquals(AdConfidence.MEDIUM, result.confidence)
            assertEquals("builtin_badge", result.ruleId)

            val noAnchor = node(pkg, "", frame)
            shadowOf(noAnchor).addChild(node(pkg, "广告", Rect(40, 2500, 110, 2545)))
            shadowOf(noAnchor).addChild(node(pkg, "查看详情", Rect(900, 2490, 1180, 2550)))
            assertFalse("缺退出合集锚点不能只凭角标判广告", AdDetector.inspectFocused(noAnchor, pkg)!!.isAd)
        }
    }

    @Test fun ordinaryCollectionEpisodeIsContextWithoutBeingAnAd() {
        for (pkg in packages) {
            val root = collectionPlayer(pkg)
            shadowOf(root).addChild(node(pkg, "普通剧集标题", Rect(60, 2640, 900, 2720)))
            val result = AdDetector.inspectFocused(root, pkg)!!
            assertTrue("正常合集剧集应能建立播放器上下文", result.inPlayer)
            assertFalse("没有广告证据不能跳过", result.isAd)
        }
    }

    @Test fun collectionPromptAloneWithoutAnchorCannotSkip() {
        for (pkg in packages) {
            val root = node(pkg, "", frame)
            shadowOf(root).addChild(node(pkg, "上滑继续观看合集", Rect(420, 2680, 840, 2745)))
            assertFalse("正文里的合集提示不能脱离播放器锚点触发", AdDetector.inspectFocused(root, pkg)!!.isAd)
        }
    }

    @Test fun exitWordsInBodyOrCommentsDoNotCreateACollectionAnchor() {
        val pkg = packages.first()
        val root = node(pkg, "", frame)
        shadowOf(root).addChild(node(pkg, "退出合集", Rect(100, 1400, 500, 1500), "comment_list"))
        shadowOf(root).addChild(node(pkg, "上滑继续观看合集", Rect(420, 2680, 840, 2745)))
        assertFalse("评论区/正文里的退出合集不能建立锚点", AdDetector.inspectFocused(root, pkg)!!.isAd)
    }

    @Test fun collectionRulesMigrateOnceWithoutOverwritingEditsOrResurrectingDeleted() {
        val prefs = context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE)
        val legacy = AdRuleSet.defaultRules.filterNot { it.id in setOf("builtin_continue_collection", "builtin_wait_continue") }
            .mapIndexed { index, rule -> if (index == 0) rule.copy(enabled = false, name = "已编辑") else rule }
        prefs.edit().putString("ad_rules_v1", AdRuleStore.encode(legacy)).commit()
        val store = AdRuleStore(context)
        val migrated = store.snapshot().rules
        assertEquals("既有编辑与删除必须保留", legacy, migrated.filterNot { it.id in setOf("builtin_continue_collection", "builtin_wait_continue") })
        assertTrue(migrated.any { it.id == "builtin_continue_collection" })
        assertTrue(migrated.any { it.id == "builtin_wait_continue" })
        // 二次读取不重复追加、不改变内容。
        assertEquals(migrated, AdRuleStore(context).snapshot().rules)
        // 用户关闭新规则后保存，再次读取不能复活。
        store.save(migrated.map { if (it.id == "builtin_continue_collection") it.copy(enabled = false) else it })
        assertFalse(AdRuleStore(context).snapshot().rules.single { it.id == "builtin_continue_collection" }.enabled)
        store.reset()
        assertEquals(AdRuleSet.defaultRules, store.snapshot().rules)
    }

    @Test fun fullOrEmptyLegacyListsStayWithinUserIntentAndCapacity() {
        val prefs = context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE)
        val full = (0 until AdRuleStore.MAX_RULES).map { AdRule("custom_$it", "自定义$it", "自定义提示$it") }
        prefs.edit().putString("ad_rules_v1", AdRuleStore.encode(full)).commit()
        assertEquals("满列表不应插入内置合集规则", full, AdRuleStore(context).snapshot().rules)
        prefs.edit().clear().putString("ad_rules_v1", "[]").commit()
        assertTrue("刻意清空的列表保持为空", AdRuleStore(context).snapshot().rules.isEmpty())
    }

    @Test fun migrationDoesNotEnableDetectionWhenEveryLegacyRuleWasDisabled() {
        val legacy = AdRuleSet.defaultRules.filterNot { it.id in setOf("builtin_continue_collection", "builtin_wait_continue") }
            .map { it.copy(enabled = false) }
        context.getSharedPreferences("skip_ad_config", Context.MODE_PRIVATE).edit()
            .putString("ad_rules_v1", AdRuleStore.encode(legacy)).commit()
        val migrated = AdRuleStore(context).snapshot().rules
        assertTrue(migrated.any { it.id == "builtin_continue_collection" })
        assertTrue(migrated.any { it.id == "builtin_wait_continue" })
        assertTrue("全关状态迁移后仍应全关", migrated.none { it.enabled })
    }
}
