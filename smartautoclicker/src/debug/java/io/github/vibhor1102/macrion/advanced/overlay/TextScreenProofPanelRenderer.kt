/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Typeface

/** One renderer for the visible fixture and the independently generated native OCR probe. */
internal class TextScreenProofPanelRenderer(dimensions: Point) {
    val panel = textScreenProofRegion(dimensions)
    val defaultTextSize = minOf(dimensions.x / 9f, dimensions.y / 20f).coerceAtLeast(1f)
    private val backgroundPaint = Paint().apply { color = Color.WHITE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }

    /** Returns the fitted pixel text size; callers own their renderer's mutable Paint objects. */
    fun draw(canvas: Canvas, label: String, requestedTextSize: Float = defaultTextSize): Float {
        require(requestedTextSize.isFinite() && requestedTextSize > 0f)
        canvas.drawRect(panel.left.toFloat(), panel.top.toFloat(), panel.right.toFloat(), panel.bottom.toFloat(), backgroundPaint)
        textPaint.textSize = requestedTextSize
        val availableWidth = panel.width * 0.9f
        val measuredWidth = textPaint.measureText(label)
        if (measuredWidth > availableWidth) textPaint.textSize *= availableWidth / measuredWidth
        val metrics = textPaint.fontMetrics
        val baseline = panel.top + panel.height / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(label, panel.left + panel.width / 2f, baseline, textPaint)
        return textPaint.textSize
    }
}
