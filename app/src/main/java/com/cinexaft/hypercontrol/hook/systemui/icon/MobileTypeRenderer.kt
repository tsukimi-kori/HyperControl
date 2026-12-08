package com.cinexaft.hypercontrol.hook.systemui.icon

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.text.TextPaint
import android.util.LruCache
import kotlin.math.ceil

/** Renders cellular network-type labels into cached ARGB_8888 bitmaps with typography and small 5GA styling. */
object MobileTypeRenderer {
    private const val MAX_CACHE_ENTRIES = 32
    private const val DOUBLE_PLUS_SUFFIX_SCALE = 0.7f

    private val cache = LruCache<List<Any?>, Bitmap>(MAX_CACHE_ENTRIES)

    fun render(
        text: String,
        basePaint: TextPaint,
        color: Int,
        typography: MobileTypeTypography,
        small5Ga: Boolean,
    ): Bitmap? {
        if (text.isBlank()) return null
        val baseSize = basePaint.textSize
        if (!baseSize.isFinite() || baseSize <= 0f) return null

        val key = listOf(
            text,
            color,
            typography,
            small5Ga,
            baseSize,
            basePaint.typeface,
            basePaint.fontVariationSettings,
            basePaint.textScaleX,
            basePaint.letterSpacing,
        )
        synchronized(cache) { cache.get(key)?.let { return it } }

        val paint = TextPaint(basePaint).apply {
            isAntiAlias = true
            this.color = color
            textSize = baseSize.coerceIn(1f, 256f)
            textAlign = Paint.Align.LEFT
        }
        typography.applyTo(paint)

        val small5GaParts = if (small5Ga) MobileTypeLabelStyle.small5GaParts(text) else null
        val hasDoublePlus = small5GaParts == null && text.endsWith("++")
        val baseText = when {
            small5GaParts != null -> small5GaParts.baseText
            hasDoublePlus -> text.dropLast(2)
            else -> text
        }
        val suffixText = when {
            small5GaParts != null -> small5GaParts.suffixText
            hasDoublePlus -> "++"
            else -> ""
        }
        val suffixPaint = if (suffixText.isNotEmpty()) {
            TextPaint(paint).apply {
                val suffixScale = if (small5GaParts != null) {
                    MobileTypeLabelStyle.SMALL_5GA_SUFFIX_SCALE
                } else {
                    DOUBLE_PLUS_SUFFIX_SCALE
                }
                textSize = paint.textSize * suffixScale
            }
        } else {
            null
        }

        val metrics = paint.fontMetrics
        val height = ceil((metrics.descent - metrics.ascent).toDouble()).toInt().coerceIn(1, 512)
        val baseWidth = paint.measureText(baseText)
        val suffixWidth = suffixPaint?.measureText(suffixText) ?: 0f
        val width = ceil((baseWidth + suffixWidth).toDouble()).toInt().coerceIn(1, 2048)

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val baseline = height / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(baseText, 0f, baseline, paint)
        if (suffixText.isNotEmpty() && suffixPaint != null) {
            canvas.drawText(suffixText, baseWidth, baseline, suffixPaint)
        }

        synchronized(cache) { cache.put(key, bitmap) }
        return bitmap
    }

    fun clearCache() {
        synchronized(cache) { cache.evictAll() }
    }
}
