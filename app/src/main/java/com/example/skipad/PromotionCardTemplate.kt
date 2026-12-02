package com.example.skipad

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 短剧播放器内的推广卡片结构模板。靠「提交按钮角色 + 低位卡片几何 + 可滚动大幅播放器祖先」
 * 匹配，不依赖抖音易变的混淆资源 ID（如 q3m/2f/viewpager），避免版本升级后失效。
 * 单独的行动按钮文案永远不是广告证据，必须整套结构成立才会被 [com.example.skipad.AdDetector] 采纳。
 */
internal object PromotionCardTemplate {
    // 真实抓取有 28 层祖先；给异常/未知树留一个硬上限。
    private const val MAX_ANCESTORS = 40
    private val excluded = Regex("comment|reply|search|member|vip|profile")

    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)
    private fun id(node: AccessibilityNodeInfo) = node.viewIdResourceName.orEmpty().substringAfter(":id/")

    private fun valid(node: AccessibilityNodeInfo, root: AccessibilityNodeInfo, screen: Rect): Boolean =
        node.isVisibleToUser && node.packageName == root.packageName && node.windowId == root.windowId &&
            !excluded.containsMatchIn(id(node).lowercase(java.util.Locale.ROOT)) &&
            !(node.isEditable && node.isFocused) && bounds(node).let { !it.isEmpty && Rect.intersects(screen, it) }

    /** A bounded chain must terminate at this root; stale or foreign window nodes are unusable. */
    private fun chain(node: AccessibilityNodeInfo, root: AccessibilityNodeInfo, screen: Rect): List<AccessibilityNodeInfo>? {
        val result = mutableListOf<AccessibilityNodeInfo>()
        var current: AccessibilityNodeInfo? = node
        repeat(MAX_ANCESTORS) {
            val next = current ?: return null
            if (!valid(next, root, screen)) return null
            if (result.isNotEmpty() && !bounds(next).contains(bounds(result.last()))) return null
            result.add(next)
            if (next == root) return result
            current = next.parent
        }
        return null
    }

    fun isPlayerPager(node: AccessibilityNodeInfo, root: AccessibilityNodeInfo, screen: Rect): Boolean {
        if (id(node) != "viewpager" || !node.isScrollable) return false
        val frame = bounds(node)
        return isLargePlayerFrame(frame, screen) && chain(node, root, screen) != null
    }

    private fun isLargePlayerFrame(frame: Rect, screen: Rect): Boolean =
        frame.width() >= screen.width() * .65f && frame.height() >= screen.height() * .5f &&
            frame.contains(screen.centerX(), screen.centerY())

    fun matches(cta: AccessibilityNodeInfo, root: AccessibilityNodeInfo, screen: Rect): Boolean {
        val nodes = chain(cta, root, screen) ?: return false
        val ctaBounds = bounds(cta)
        if (ctaBounds.top < screen.top + screen.height() * .6f ||
            ctaBounds.bottom > screen.top + screen.height() * .92f ||
            ctaBounds.height() > screen.height() * .08f || ctaBounds.width() > screen.width() * .6f) return false

        // 可访问的提交按钮角色可能带禁用/置灰等修饰。此处绝不点击该控件，只做结构判定。
        val submit = nodes.getOrNull(1) ?: return false
        val roles = AdRule.normalize(submit.contentDescription?.toString().orEmpty()).split(',', '，')
        val submitBounds = bounds(submit)
        if ("提交" !in roles || "按钮" !in roles || !submitBounds.contains(ctaBounds) ||
            submitBounds.width() < screen.width() * .45f || submitBounds.width() > screen.width() * .85f ||
            submitBounds.height() < screen.height() * .025f || submitBounds.height() > screen.height() * .12f) return false

        // 播放器容器：承载卡片、可滚动且覆盖屏幕中心的大幅画面。不依赖易变的混淆资源 ID，
        // 抖音换版本重命名 viewpager/q3m/2f 时仍可命中；角色与几何约束负责防误判。
        val pagerIndex = nodes.indexOfFirst { it.isScrollable && isLargePlayerFrame(bounds(it), screen) }
        if (pagerIndex < 2) return false

        // 卡片：提交按钮与播放器之间的匿名低位容器，承载行动按钮。
        return nodes.subList(2, pagerIndex).any { node ->
            val frame = bounds(node)
            id(node).isEmpty() && frame.contains(submitBounds) &&
                frame.left >= screen.left && frame.left <= screen.left + screen.width() * .1f &&
                frame.right <= screen.left + screen.width() * .85f &&
                frame.width() >= screen.width() * .5f &&
                frame.top >= screen.top + screen.height() * .55f &&
                frame.bottom <= screen.top + screen.height() * .94f &&
                frame.height() >= screen.height() * .12f && frame.height() <= screen.height() * .30f
        }
    }
}
