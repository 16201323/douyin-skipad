package com.example.skipad

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatDialog

class ColorPickerDialog(context: Context, private val initialColor: Int, private val onColorSelected: (Int) -> Unit) :
    AppCompatDialog(context) {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ui = AppUi(context)
        val hsv = FloatArray(3).also { Color.colorToHSV(initialColor, it) }
        val preview = View(context)
        val bars = List(3) { View(context) }
        fun gradient(colors: IntArray) = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors)
        fun color(s: Float = hsv[1], v: Float = hsv[2]) = Color.HSVToColor(floatArrayOf(hsv[0], s, v))
        fun refresh() {
            preview.background = ui.rounded(Color.HSVToColor(Color.alpha(initialColor), hsv), 16)
            bars[1].background = gradient(intArrayOf(color(s = 0f), color(s = 1f)))
            bars[2].background = gradient(intArrayOf(Color.BLACK, color(v = 1f)))
        }
        bars[0].background = gradient(IntArray(7) { Color.HSVToColor(floatArrayOf(it * 60f, 1f, 1f)) })
        val layout = ui.column().apply {
            val pad = ui.dp(24)
            setPadding(pad, pad, pad, pad)
            background = ui.rounded(ui.surface, 24)
            addView(ui.label("自定义颜色", 21f, medium = true))
            addView(ui.space(16))
            addView(preview, LinearLayout.LayoutParams(-1, ui.dp(72)))
        }
        listOf("色相", "饱和度", "明度").forEachIndexed { i, name ->
            val scale = if (i == 0) 1 else 100
            layout.addView(ui.label(name, 12f, ui.secondary).apply { setPadding(0, ui.dp(12), 0, ui.dp(6)) })
            layout.addView(bars[i], LinearLayout.LayoutParams(-1, ui.dp(6)))
            layout.addView(ui.slider((hsv[i] * scale).toInt(), if (i == 0) 360 else 100) {
                hsv[i] = it.toFloat() / scale
                refresh()
            }.apply {
                contentDescription = name
                minimumHeight = ui.dp(48)
            })
        }
        layout.addView(ui.button("应用颜色", true) {
            onColorSelected(Color.HSVToColor(Color.alpha(initialColor), hsv))
            dismiss()
        }, LinearLayout.LayoutParams(-1, -2))
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setContentView(android.widget.ScrollView(context).apply { addView(layout) })
        refresh()
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout((context.resources.displayMetrics.widthPixels * .9f).toInt(), -2)
    }
}
