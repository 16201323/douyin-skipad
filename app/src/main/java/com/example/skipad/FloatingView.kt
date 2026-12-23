package com.example.skipad

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.text.TextPaint
import android.util.Log
import android.view.View
import java.io.File

/** Settings preview and floating overlay share the same bounded bitmap decoder. */
internal fun decodeButtonBitmap(path: String, width: Int, height: Int = width): Bitmap? = try {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, options)
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (options.outWidth / options.inSampleSize > width.coerceAtLeast(1) * 2 ||
        options.outHeight / options.inSampleSize > height.coerceAtLeast(1) * 2) {
        options.inSampleSize *= 2
    }
    BitmapFactory.decodeFile(path, options)
} catch (e: Exception) {
    Log.e("SkipAd_FloatingView", "加载图片失败", e)
    null
}

class FloatingView(context: Context) : View(context) {

    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val collapsedPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val drawingBounds = RectF()
    private var image: BitmapShader? = null
    private var cachedPath: String? = null
    private var cachedLastModified = 0L
    private var pathShape = -1
    private var shapePath: Path? = null
    private var collapsed = false

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        drawingBounds.set(0f, 0f, w.toFloat(), h.toFloat())
        pathShape = -1
        cachedPath = null
        image = null
    }

    fun updateConfig() {
        val path = ConfigManager.get(context).imagePath
        if (path != cachedPath || (path != null && File(path).lastModified() != cachedLastModified)) {
            cachedPath = null
            image = null
        }
        invalidate()
    }

    fun setCollapsed(collapsed: Boolean) {
        this.collapsed = collapsed
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val config = ConfigManager.get(context)
        val shape = config.buttonShape
        val density = resources.displayMetrics.density
        val w = width.toFloat()
        val h = height.toFloat()

        // 收起态：直接画半透明圆角小长方形，不绘制文字/图片（贴边隐藏用）
        if (collapsed) {
            val paint = collapsedPaint.apply {
                color = config.buttonColor
                alpha = 153   // 0.6 透明度，提示这是收起状态
            }
            canvas.drawRoundRect(drawingBounds, 3f * density, 3f * density, paint)
            return
        }

        val path = config.imagePath.takeIf { config.contentMode == ConfigManager.CONTENT_IMAGE && !it.isNullOrEmpty() }
        if (path != cachedPath) {
            cachedPath = path
            cachedLastModified = path?.let { File(it).lastModified() } ?: 0L
            image = path?.let { decodeButtonBitmap(it, width, height) }?.let { bitmap ->
                BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                    setLocalMatrix(buildCenterCropMatrix(bitmap, w, h))
                }
            }
        }
        backgroundPaint.shader = image
        backgroundPaint.color = config.buttonColor
        backgroundPaint.alpha = config.buttonAlpha
        drawShape(canvas, backgroundPaint, shape, w, h, density)

        // 2. 绘制上层文字：文字非空时叠加在背景/图片之上（文字清空即纯图片）
        val text = config.buttonText
        if (text.isNotEmpty()) {
            textPaint.apply {
                color = Color.BLACK
                alpha = config.buttonAlpha
                // config.textSize 单位为 sp，Canvas 的 textSize 单位为 px，乘以 density 转换
                textSize = config.textSize * density
                textAlign = Paint.Align.CENTER
            }
            val baseline = h / 2 - (textPaint.descent() + textPaint.ascent()) / 2
            canvas.drawText(text, w / 2, baseline, textPaint)
        }
    }

    private fun drawShape(canvas: Canvas, paint: Paint, shape: Int, w: Float, h: Float, density: Float) {
        if (shape != pathShape) {
            shapePath = ShapePainter.buildPath(shape, w, h)
            pathShape = shape
        }
        when (shape) {
            ConfigManager.SHAPE_CIRCLE -> canvas.drawCircle(w / 2, h / 2, minOf(w, h) / 2, paint)
            ConfigManager.SHAPE_ROUND_RECT -> canvas.drawRoundRect(drawingBounds, 16 * density, 16 * density, paint)
            else -> shapePath?.let { canvas.drawPath(it, paint) } ?: canvas.drawRect(drawingBounds, paint)
        }
    }

    private fun buildCenterCropMatrix(bitmap: Bitmap, viewW: Float, viewH: Float): Matrix {
        val bmpW = bitmap.width.toFloat()
        val bmpH = bitmap.height.toFloat()
        val scale = maxOf(viewW / bmpW, viewH / bmpH)
        val dx = (viewW - bmpW * scale) / 2f
        val dy = (viewH - bmpH * scale) / 2f
        return Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
    }
}
