/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.compose

import android.graphics.Path
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.PathParser
import io.github.vibhor1102.macrion.core.ui.R

/** Filled Rounded symbols; the owning native button supplies its changing accessible name. */
@Composable
fun AnimatedPlayStopIcon(isRunning: Boolean, modifier: Modifier = Modifier) {
    val progress by animateFloatAsState(if (isRunning) 1f else 0f, tween(200), label = "playStop")
    val tint = colorResource(R.color.overlayMenuButtons)
    val playData = stringResource(R.string.path_play)
    val stopData = stringResource(R.string.path_stop)
    val play = remember(playData) { PathParser.createNodesFromPathData(playData) }
    val stop = remember(stopData) { PathParser.createNodesFromPathData(stopData) }
    val interpolated = remember(play, stop) { PathParser.deepCopyNodes(play) }
    val nativePath = remember { Path() }
    val path = remember(nativePath) { nativePath.asComposePath() }

    Canvas(modifier.size(40.dp)) {
        // The static icons and animation share exactly the same rounded contours.
        // No collapsed polygon vertices, rotation, or independently chosen corner radii.
        PathParser.interpolatePathDataNodes(interpolated, progress, play, stop)
        nativePath.rewind()
        PathParser.nodesToPath(interpolated, nativePath)
        val edge = size.minDimension
        withTransform({
            translate((size.width - edge) / 2, (size.height - edge) / 2)
            scale(edge / 960f, edge / 960f, pivot = Offset.Zero)
        }) { drawPath(path, tint) }
    }
}
