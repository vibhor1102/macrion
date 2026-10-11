/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.compose

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.core.ui.R

/** Filled Play ↔ Stop morph; the owning native button supplies its changing accessible name. */
@Composable
fun AnimatedPlayStopIcon(isRunning: Boolean, modifier: Modifier = Modifier) {
    val progress by animateFloatAsState(if (isRunning) 1f else 0f, tween(200), label = "playStop")
    val tint = colorResource(R.color.overlayMenuButtons)
    Canvas(modifier.size(40.dp)) {
        val edge = size.minDimension
        val origin = Offset((size.width - edge) / 2, (size.height - edge) / 2)
        fun point(px: Float, py: Float, sx: Float, sy: Float) = origin +
            Offset(px + (sx - px) * progress, py + (sy - py) * progress) * edge
        // Clockwise correspondence keeps the shape solid throughout the transition.
        val points = listOf(point(.23f, .17f, .195f, .195f), point(.23f, .83f, .195f, .805f),
            point(.80f, .50f, .805f, .805f), point(.80f, .50f, .805f, .195f))
        val path = Path()
        points.forEachIndexed { index, corner ->
            val before = points[(index + 3) % 4] - corner
            val after = points[(index + 1) % 4] - corner
            val radius = (edge * .055f).coerceAtMost(minOf(before.getDistance(), after.getDistance()) / 2)
            val start = corner + before * if (before.getDistance() == 0f) 0f else radius / before.getDistance()
            val end = corner + after * if (after.getDistance() == 0f) 0f else radius / after.getDistance()
            if (index == 0) path.moveTo(start.x, start.y) else path.lineTo(start.x, start.y)
            path.quadraticBezierTo(corner.x, corner.y, end.x, end.y)
        }
        path.close()
        drawPath(path, tint)
    }
}
