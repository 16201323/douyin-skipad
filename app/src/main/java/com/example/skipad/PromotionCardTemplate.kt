package com.example.skipad

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/** Douyin 38.8.0 vivo capture. IDs describe a verified nested template, never standalone ad evidence. */
internal object PromotionCardTemplate {
    // The real capture has 28 ancestors; retain a hard bound for malformed/unexpected trees.
    private const val MAX_ANCESTORS = 40
    private const val HOST_ID = "q3m"
    private const val OUTER_ID = "2f"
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
        return frame.width() >= screen.width() * .65f && frame.height() >= screen.height() * .5f &&
            frame.contains(screen.centerX(), screen.centerY()) && chain(node, root, screen) != null
    }

    fun matches(cta: AccessibilityNodeInfo, root: AccessibilityNodeInfo, screen: Rect): Boolean {
        val nodes = chain(cta, root, screen) ?: return false
        val ctaBounds = bounds(cta)
        if (ctaBounds.top < screen.top + screen.height() * .6f ||
            ctaBounds.bottom > screen.top + screen.height() * .92f ||
            ctaBounds.height() > screen.height() * .08f || ctaBounds.width() > screen.width() * .6f) return false

        // The accessible submit role can include disabled/dimmed qualifiers. Do not click this control.
        val submit = nodes.getOrNull(1) ?: return false
        val roles = AdRule.normalize(submit.contentDescription?.toString().orEmpty()).split(',', '，')
        val submitBounds = bounds(submit)
        if ("提交" !in roles || "按钮" !in roles || !submitBounds.contains(ctaBounds) ||
            submitBounds.width() < screen.width() * .45f || submitBounds.width() > screen.width() * .85f ||
            submitBounds.height() < screen.height() * .025f || submitBounds.height() > screen.height() * .12f) return false

        val hostIndex = nodes.indexOfFirst { id(it) == HOST_ID }
        val outerIndex = nodes.indexOfFirst { id(it) == OUTER_ID }
        if (hostIndex < 3 || outerIndex != hostIndex + 1 ||
            !bounds(nodes[hostIndex]).contains(submitBounds) ||
            !bounds(nodes[outerIndex]).contains(bounds(nodes[hostIndex]))) return false
        val card = nodes.subList(2, hostIndex).any { node ->
            val frame = bounds(node)
            id(node).isEmpty() && frame.contains(submitBounds) &&
                frame.left >= screen.left && frame.left <= screen.left + screen.width() * .1f &&
                frame.right <= screen.left + screen.width() * .85f &&
                frame.width() >= screen.width() * .5f &&
                frame.top >= screen.top + screen.height() * .55f &&
                frame.bottom <= screen.top + screen.height() * .94f &&
                frame.height() >= screen.height() * .12f && frame.height() <= screen.height() * .30f
        }
        return card && nodes.drop(outerIndex + 1).any { isPlayerPager(it, root, screen) }
    }
}
