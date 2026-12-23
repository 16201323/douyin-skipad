package com.example.skipad

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

internal enum class AdConfidence(val confirmMs: Long) {
    NONE(0), WEAK(0), MEDIUM(300), HIGH(120)
}

internal data class AdObservation(
    val packageName: String,
    val windowId: Int,
    val inPlayer: Boolean,
    val confidence: AdConfidence,
    val reason: String,
    val ruleId: String? = null,
    val ruleName: String? = null,
    val rulesVersion: String = "",
    // 极速模式下由检测器按证据强度覆盖确认窗口；null 表示沿用 confidence 默认值（兼容旧测试与保守模式）。
    val confirmMs: Long? = null
) {
    val scope: String get() = "$packageName:$windowId"
    val isAd: Boolean get() = inPlayer && confidence >= AdConfidence.MEDIUM
    val ruleKey: String get() = "$rulesVersion:$ruleId"
    val effectiveConfirmMs: Long get() = confirmMs ?: confidence.confirmMs
}

/** 一次有界扫描。根据窗口内的可见语义与布局判定。 */
internal object AdDetector {
    // Android 13+ can return the first batch with the root rather than racing each child request.
    const val PREFETCH = AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID or
        AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE

    private val episode = Regex("^(?:正在播放)?第\\s*\\d+\\s*集(?:[ /·].*)?$")
    private val exits = setOf("退出短剧", "退出合集", "返回并退出")
    private val panels = setOf("评论区", "评论列表", "全部评论", "搜索结果", "会员中心", "会员权益", "个人主页", "回复列表")

    fun isPanel(node: AccessibilityNodeInfo): Boolean {
        if (node.isEditable && node.isFocused) return true
        if (node.childCount == 0 && !node.isScrollable) return false
        return node.contentDescription?.toString() in panels || node.text?.toString() in panels
    }
    private val dramaTitle = Regex("^短剧\\s*[·•]\\s*\\S+")
    private val negativeCaption = Regex("(?:不是|没有|免|无|去)广告$")
    private val hongguoTimer = Regex("(?:倒计时|\\p{Nd}+秒后|^[\\p{Nd}]+(?:秒|[sS])$)")
    private val hongguoUnlock = Regex("(?:看完|观看|看完本条).*广告.*(?:解锁|继续)")
    private val hongguoSwipePrompts = setOf("上滑继续观看短剧", "上滑继续看短剧")

    fun inspect(root: AccessibilityNodeInfo, target: String, rules: AdRuleSet = AdRuleSet.defaults,
        fastConfirm: Boolean = false): AdObservation? = inspectSnapshot(root, target, rules, fastConfirm = fastConfirm)

    fun inspectFocused(root: AccessibilityNodeInfo, target: String, rules: AdRuleSet = AdRuleSet.defaults,
        fastConfirm: Boolean = false, hongguo: Boolean = ConfigManager.isKnownHongguo(target)) =
        inspectSnapshot(root, target, rules, fastConfirm, hongguo)

    // 大页面只查询可见锚点与规则词。每轮重新查询，不跨轮持有节点或判定结果。
    internal fun inspectByText(root: AccessibilityNodeInfo, target: String, rules: AdRuleSet,
        fastConfirm: Boolean): AdObservation? {
        if (root.packageName?.toString() != target) return null
        val nodes = linkedSetOf<AccessibilityNodeInfo>()
        for (word in rules.searchTerms) {
            val hits = root.findAccessibilityNodeInfosByText(word) ?: return null
            if (hits.size > 100) return null
            hits.filterTo(nodes) { it.isVisibleToUser && it.windowId == root.windowId && it.packageName == root.packageName }
            if (nodes.size > 160) return null
        }
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { if (it.isEditable) nodes.add(it) }
        if (nodes.isEmpty()) return null
        val checked = mutableSetOf<AccessibilityNodeInfo>()
        for (node in nodes.toList()) {
            if (listOf(node.text, node.contentDescription).none { it != null && rules.matching(it.toString()).isNotEmpty() }) continue
            var parent = node.parent
            var depth = 0
            while (parent != null && parent != root && checked.add(parent)) {
                if (++depth > 60 || parent.windowId != root.windowId || parent.packageName != root.packageName) return null
                if (isPanel(parent)) return null
                if (parent.isScrollable) nodes.add(parent)
                parent = parent.parent
            }
        }
        return inspectSnapshot(root, target, rules, fastConfirm, false, nodes)
    }

    private fun inspectSnapshot(root: AccessibilityNodeInfo, target: String, rules: AdRuleSet,
        fastConfirm: Boolean = false, hongguo: Boolean = ConfigManager.isKnownHongguo(target),
        selected: Set<AccessibilityNodeInfo>? = null): AdObservation? {
        if (root.packageName?.toString() != target) return null
        val screen = Rect().also(root::getBoundsInScreen)
        if (screen.isEmpty) return null
        val landscape = screen.width() > screen.height()
        var episodeFound = false
        var selectionFound = false
        var dramaFound = false
        var exitDramaFound = false
        var genericExitFound = false
        var pagerFound = false
        var captionAdFound = false
        var vipRule: AdRule? = null
        var promptFound = false
        var landscapePromptFound = false
        var landscapeExitFound = false
        var feedbackFound = false
        var badgeFound = false
        var landscapeBadgeFound = false
        var weakBadgeFound = false
        var dramaFooterFound = false
        var liveBadgeFound = false
        var promptRule: AdRule? = null
        var hongguoSwipeRule: AdRule? = null
        var hongguoWaiting = false
        var badgeRule: AdRule? = null
        var captionRule: AdRule? = null
        var liveRule: AdRule? = null
        var promotionRule: AdRule? = null
        var promotionCtaFound = false
        val captionRegions = mutableListOf<Rect>()
        val captionMarkers = mutableListOf<Pair<Rect, AdRule>>()
        var blockingPanel = false
        var visited = 0
        var truncated = false

        fun visit(node: AccessibilityNodeInfo, excluded: Boolean, depth: Int) {
            if (++visited > 1200 || depth > 60) { truncated = true; return }
            val childCount = node.childCount
            if (childCount == 0 && !node.isEditable && !node.isScrollable &&
                node.text.isNullOrEmpty() && node.contentDescription.isNullOrEmpty()) return
            var outsidePlayer = excluded || isPanel(node)
            if (node.isVisibleToUser && node.packageName?.toString() == target) {
                val bounds = Rect().also(node::getBoundsInScreen)
                val visible = !bounds.isEmpty && Rect.intersects(screen, bounds)
                // 无文字的全宽底部面板可能覆盖播放器，即使应用不报告面板标题也要停止操作。
                if (visible && (node.isScrollable || childCount == 1) && bounds.top >= screen.top + screen.height() * .15f &&
                    bounds.width() >= screen.width() * .9f && bounds.bottom >= screen.bottom - screen.height() * .08f &&
                    bounds.height() > screen.height() * .35f) outsidePlayer = true
                if (visible && ((node.isEditable && node.isFocused) ||
                    (outsidePlayer && bounds.height() > screen.height() * 0.35f))) blockingPanel = true
                if (hongguo && visible && !hongguoWaiting) {
                    hongguoWaiting = listOf(node.text, node.contentDescription).any { label ->
                        val text = AdRule.normalize(label?.toString().orEmpty())
                        hongguoTimer.containsMatchIn(text) || hongguoUnlock.containsMatchIn(text)
                    }
                }
                if (visible && !outsidePlayer && node.windowId == root.windowId) {
                    if (!pagerFound && node.isScrollable && PromotionCardTemplate.isPlayerPager(node, root, screen)) pagerFound = true
                    for (index in 0..1) {
                        val label = if (index == 0) node.text else node.contentDescription
                        val text = label?.toString()?.trim() ?: continue
                        if (text.isEmpty()) continue
                        val contextLabel = AdRule.normalize(text).removeSuffix("按钮").trimEnd(',', '，')
                        val caption = text.length > 4 && !node.isEditable && !node.isScrollable &&
                            bounds.left <= screen.left + screen.width() * .2f &&
                            bounds.width() >= screen.width() * .25f &&
                            bounds.top >= screen.top + screen.height() * 0.55f &&
                            bounds.height() <= screen.height() * 0.16f &&
                            !negativeCaption.containsMatchIn(AdRule.captionLabel(text))
                        val title = text.startsWith("短剧") && text.length <= 120 && dramaTitle.containsMatchIn(text)
                        if (caption && !title) captionRegions.add(bounds)
                        if (text.length <= 160 && text.contains('集') && episode.matches(text)) episodeFound = true
                        if (text == "选集" || text == "全集") selectionFound = true
                        if (text == "短剧" || text == "短剧播放器" ||
                            title) dramaFound = true
                        // 抖音把短剧播放器改版为“合集”，顶部入口由“退出短剧”改成“退出合集”，
                        // 底部也不再有“短剧·剧名”栏，故“退出合集”与“退出短剧”同级直作为播放器锚点，
                        // 仍受同一套顶部几何约束，避免正文/评论里的同名文字建立伪上下文。
                        if (contextLabel in exits && bounds.top >= screen.top &&
                            bounds.bottom <= screen.top + screen.height() * 0.18f &&
                            bounds.left <= screen.left + screen.width() * 0.5f &&
                            bounds.width() <= screen.width() * 0.6f &&
                            bounds.height() <= screen.height() * 0.12f) {
                            if (contextLabel != "返回并退出") exitDramaFound = true else genericExitFound = true
                        }
                        // 横屏全屏播放器没有「退出短剧」字样，顶部只有「退出/返回」和右侧「反馈」。
                        // 两者同时成立才作为播放器上下文，不能只看其中任意一个。
                        if (landscape && (contextLabel == "退出" || contextLabel == "返回") && bounds.top >= screen.top &&
                            bounds.bottom <= screen.top + screen.height() * 0.18f &&
                            bounds.left <= screen.left + screen.width() * 0.4f &&
                            bounds.width() <= screen.width() * 0.3f &&
                            bounds.height() <= screen.height() * 0.12f) landscapeExitFound = true
                        if (landscape && contextLabel == "反馈" && bounds.top >= screen.top &&
                            bounds.bottom <= screen.top + screen.height() * 0.18f &&
                            bounds.right >= screen.right - screen.width() * 0.2f &&
                            bounds.width() <= screen.width() * 0.3f &&
                            bounds.height() <= screen.height() * 0.12f) feedbackFound = true
                        if (title &&
                            bounds.top >= screen.top + screen.height() * 0.8f) dramaFooterFound = true
                        val liveLabel = AdRule.normalize(text).trimStart { it in "▥·•" }
                        if (liveLabel.startsWith("直播中") && liveLabel.length <= 24 &&
                            bounds.top >= screen.top + screen.height() * 0.65f &&
                            bounds.left <= screen.left + screen.width() * 0.2f &&
                            bounds.width() <= screen.width() * 0.5f && bounds.height() <= screen.height() * 0.08f) liveBadgeFound = true
                        for (rule in rules.matching(text)) when (rule.evidence) {
                            RuleEvidence.PROMOTION -> {
                                promotionCtaFound = true
                                if (promotionRule == null && PromotionCardTemplate.matches(node, root, screen)) promotionRule = rule
                            }
                            RuleEvidence.CAPTION -> if (caption && bounds.height() <= screen.height() * 0.12f) { captionAdFound = true; if (captionRule == null) captionRule = rule }
                            RuleEvidence.PROMPT -> {
                                if (rule.id == "builtin_vip_promo") {
                                    if (bounds.left > screen.centerX() && bounds.bottom <= screen.top + screen.height() * .18f)
                                        vipRule = rule
                                    continue
                                }
                                promptFound = true
                                if (promptRule == null) promptRule = rule
                                // 横屏全屏播放时广告提示在顶部胶囊里（竖屏在底部），没有竖屏的剧名/集数锚点，
                                // 用「横屏 + 顶部小控件」作为播放器上下文，避免放宽到任意位置的提示文案。
                                if (landscape && bounds.top <= screen.top + screen.height() * 0.30f &&
                                    bounds.height() <= screen.height() * 0.15f &&
                                    bounds.width() <= screen.width() * 0.6f) landscapePromptFound = true
                                if (hongguo && contextLabel.trim { it in "⌃⌄↑⇧▥⏫»›‹·•。！!" } in hongguoSwipePrompts &&
                                    bounds.top >= screen.top + screen.height() * 0.55f &&
                                    bounds.height() <= screen.height() * 0.15f) hongguoSwipeRule = rule
                            }
                            RuleEvidence.LIVE -> if (bounds.top >= screen.top + screen.height() * 0.4f &&
                                bounds.bottom <= screen.top + screen.height() * 0.85f &&
                                bounds.height() <= screen.height() * 0.15f) { if (liveRule == null) liveRule = rule }
                            RuleEvidence.BADGE -> {
                                weakBadgeFound = true
                                // 角标必须是小控件：竖屏位于屏幕两侧；横屏广告卡在页面底部，允许卡片内的小角标。
                                val small = bounds.width() <= screen.width() * 0.30f &&
                                    bounds.height() <= screen.height() * 0.08f
                                val edge = bounds.left <= screen.left + screen.width() * 0.20f ||
                                    bounds.right >= screen.right - screen.width() * 0.20f
                                val landscapeCardBadge = landscape && bounds.top >= screen.top + screen.height() * 0.55f
                                if (small && (edge || landscapeCardBadge)) {
                                    badgeFound = true
                                    landscapeBadgeFound = landscape && !edge
                                    if (badgeRule == null) badgeRule = rule
                                }
                                if (bounds.top >= screen.top + screen.height() * 0.72f &&
                                    bounds.width() <= screen.width() * 0.15f && bounds.height() <= screen.height() * 0.05f) {
                                    captionMarkers.add(Rect(bounds) to rule)
                                }
                            }
                        }
                    }
                }
            }
            if (selected != null) return
            for (i in 0 until childCount) {
                if (truncated) return
                val child = if (android.os.Build.VERSION.SDK_INT >= 33)
                    node.getChild(i, PREFETCH or AccessibilityNodeInfo.FLAG_PREFETCH_SIBLINGS) ?: node.getChild(i)
                else node.getChild(i)
                if (child == null) {
                    truncated = true
                    return
                }
                visit(child, outsidePlayer, depth + 1)
            }
        }

        if (selected == null) visit(root, false, 0) else selected.forEach { visit(it, false, 0) }
        if (truncated) return null // 扫描不完整不能据此确认广告消失。
        if (hongguo) {
            val player = !blockingPanel && (exitDramaFound ||
                (episodeFound && (selectionFound || dramaFound)) ||
                (badgeFound && hongguoSwipeRule != null))
            val ready = player && !hongguoWaiting && hongguoSwipeRule != null
            val uncertain = hongguoWaiting || weakBadgeFound || promptFound
            val confidence = when {
                ready -> AdConfidence.HIGH
                uncertain -> AdConfidence.WEAK
                else -> AdConfidence.NONE
            }
            val reason = when {
                ready -> "红果广告可上滑"
                hongguoWaiting -> "红果广告仍在倒计时或要求看完解锁"
                uncertain -> "红果页面缺少可上滑证据"
                else -> "红果页面未发现广告提示"
            }
            return AdObservation(target, root.windowId, player, confidence, reason,
                hongguoSwipeRule?.id.takeIf { ready }, hongguoSwipeRule?.name.takeIf { ready }, rules.version)
        }
        // 会员入口本身不代表广告，必须同时有独立角标、推广按钮和上下剧集锚点。
        if (genericExitFound && dramaFooterFound && weakBadgeFound && promotionCtaFound && vipRule != null) {
            exitDramaFound = true
            promptFound = true
            if (promptRule == null) promptRule = vipRule
        }
        // Generic exit words need a same-window drama footer and a verified scrollable player.
        if (genericExitFound && dramaFooterFound && pagerFound) exitDramaFound = true
        // 独立广告标签常在介绍栏末尾居中，不能套用两侧角标的位置限制。
        val captionMarkerRule = captionMarkers.firstOrNull { (marker, _) ->
            captionRegions.any { caption ->
                val nearby = Rect(caption).apply { inset(-(screen.width() * 0.12f).toInt(), -(screen.height() * 0.025f).toInt()) }
                Rect.intersects(nearby, marker)
            }
        }?.second
        val landscapeChromeContext = landscape && landscapeExitFound && feedbackFound
        // 横屏短剧页常把「返回并退出」放在左上、底部剧名栏放在下方，没有竖屏的「退出短剧」锚点；
        // 两者同时出现即可认为处于短剧播放器，供直播引流/推广卡片等横屏广告证据共用上下文。
        val landscapeDramaContext = landscape && genericExitFound && dramaFooterFound
        // 横屏上下文与广告证据解耦：顶部提示，或「退出/返回 + 反馈」，或「返回并退出 + 底部剧名」，
        // 才认为处在播放器。
        val landscapePlayerContext = landscape && (landscapePromptFound || landscapeChromeContext || landscapeDramaContext)
        val inPlayer = !blockingPanel && (exitDramaFound || (selectionFound && (episodeFound || dramaFound)) ||
            (episodeFound && dramaFound) ||
            (episodeFound && promptFound) ||
            landscapePlayerContext)
        // 直播流插播的底卡是 WebView 容器，「广告/讲解中」标签对无障碍上报不可见，
        // 「直播中」角标也可能整体不进入无障碍树（实测 41.4.0 直播插播布局）。
        // 角标在场只作为更强证据（更短确认窗口），不再作为 liveAd 的必要条件。
        // 横屏没有「退出短剧 + 底部剧名」，改用已成立的横屏播放器上下文。
        val liveAd = liveRule != null && ((exitDramaFound && dramaFooterFound) || landscapePlayerContext)
        // 推广卡片广告（如豆包下载卡）常把底部剧名栏挤掉，故只要求短剧播放器入口成立 + 卡片结构模板命中，
        // 不再强依赖底部剧名与 viewpager 资源 ID；模板内部已校验可滚动播放器祖先与低位卡片几何。
        val promotionAd = promotionRule != null && (exitDramaFound || landscapePlayerContext)
        val matchedRule = when {
            !inPlayer -> null
            promptFound -> promptRule
            liveAd -> liveRule
            promotionAd -> promotionRule
            exitDramaFound && captionAdFound -> captionRule
            exitDramaFound && captionMarkerRule != null -> captionMarkerRule
            badgeFound -> badgeRule
            else -> null
        }
        val confidence = when {
            !inPlayer -> AdConfidence.NONE
            promptFound -> AdConfidence.HIGH
            badgeFound || (exitDramaFound && (captionAdFound || captionMarkerRule != null)) || liveAd || promotionAd -> AdConfidence.MEDIUM
            weakBadgeFound || promotionCtaFound -> AdConfidence.WEAK
            else -> AdConfidence.NONE
        }
        val reason = when (confidence) {
            AdConfidence.HIGH -> "播放器锚点+明确广告提示"
            AdConfidence.MEDIUM -> if (liveAd) when {
                landscapePlayerContext && !(exitDramaFound && dramaFooterFound) ->
                    if (liveBadgeFound) "横屏播放器+直播标记+直播提示" else "横屏播放器+直播入口提示"
                liveBadgeFound -> "短剧入口+底部剧名+直播标记+直播提示"
                else -> "短剧入口+底部剧名+直播入口提示"
            } else if (promotionAd) if (landscapePlayerContext && !exitDramaFound) "横屏播放器+推广卡片结构+行动按钮"
                else "短剧入口+推广卡片结构+行动按钮"
            else if (exitDramaFound && captionAdFound) "退出短剧控件+已验证底部介绍广告后缀"
            else if (exitDramaFound && captionMarkerRule != null) "退出短剧控件+介绍栏旁广告标签"
            else if (landscapeBadgeFound) "横屏播放器+卡片广告标签"
            else "播放器锚点+边缘小角标"
            AdConfidence.WEAK -> if (promotionCtaFound) "推广提示缺少已验证卡片结构" else "孤立角标缺少位置证据"
            AdConfidence.NONE -> if (inPlayer) "播放器内未发现广告" else "播放器上下文不足或面板遮挡"
        }
        // 极速模式：按证据强度缩短确认窗口。HIGH（显式跳过按钮）与已验证结构的 MEDIUM 用更短窗口，
        // 弱 MEDIUM（仅角标）仍保守以防误判；AdSkipGate 对缩短后的 MEDIUM 另要求连续两次稳定观测。
        val confirmMs = if (fastConfirm) when (confidence) {
            AdConfidence.HIGH -> 50L
            AdConfidence.MEDIUM -> if (promotionAd || (liveAd && liveBadgeFound) ||
                (exitDramaFound && (captionAdFound || captionMarkerRule != null))) 80L else 120L
            else -> null
        } else null
        return AdObservation(target, root.windowId, inPlayer, confidence,
            "$reason episode=$episodeFound selection=$selectionFound drama=$dramaFound exit=$exitDramaFound panel=$blockingPanel" +
                " pager=$pagerFound footer=$dramaFooterFound promotionCta=$promotionCtaFound card=${promotionRule != null}" +
                " landscape=$landscape topPrompt=$landscapePromptFound chrome=$landscapeChromeContext" +
                " exitL=$landscapeExitFound feedback=$feedbackFound landscapeBadge=$landscapeBadgeFound",
            matchedRule?.id, matchedRule?.name, rules.version, confirmMs)
    }
}
