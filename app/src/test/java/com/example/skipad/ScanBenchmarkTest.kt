package com.example.skipad

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadow.api.Shadow
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Config

// Reuse in-memory children. Robolectric normally clones and tracks every getChild call.
@Implements(AccessibilityNodeInfo::class)
class ReplayShadow : QueryNodeShadow() {
    val children = mutableListOf<AccessibilityNodeInfo>()
    @Implementation public override fun getChildCount() = children.size
    @Implementation public override fun getChild(index: Int) = children[index]
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [ReplayShadow::class])
class ScanBenchmarkTest {
    @Test fun replay() {
        val pkg = "com.ss.android.ugc.aweme"
        fun node(label: String, frame: Rect) = AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            text = label
            isVisibleToUser = true
            setBoundsInScreen(frame)
        }
        val pages = List(4) { scenario ->
            val x = if (scenario == 3) 1080 else 0
            val root = node("", Rect(x, 0, x + 1080, 1920))
            fun add(text: String, top: Int) = node(text, Rect(x+20, top, x+340, top+60))
                .also { Shadow.extract<ReplayShadow>(root).children.add(it) }
            add("退出短剧", 90)
            repeat(32) { add(if (it % 3 == 0) "普通文字" else "", 300 + it * 30) }
            if (scenario != 0) add("上滑继续观看短剧", 1700)
            if (scenario == 2) add("评论", 1400).apply { isEditable = true; isFocused = true }
            root
        }
        fun run(i: Int): Long {
            val start = System.nanoTime()
            val result = AdDetector.inspectFocused(pages[i % 4], pkg)
            val elapsed = System.nanoTime() - start
            check(result?.isAd == (i % 2 == 1))
            return elapsed
        }
        repeat(200) { run(it) }
        val times = List(1000, ::run)
        fun report(name: String, values: List<Long>) {
            val sorted = values.sorted()
            println("SCAN $name p50_ns=${sorted[sorted.size/2-1]} p95_ns=${sorted[sorted.size*95/100-1]}")
        }
        report("total", times)
        repeat(4) { scene -> report("scene$scene", times.filterIndexed { i, _ -> i % 4 == scene }) }
    }
}
