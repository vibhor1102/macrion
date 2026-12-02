/*
 * Copyright (C) 2026 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.image

import android.graphics.Bitmap
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.computerate.ComputeRateLimitUiState

data class ImageConditionUiState(
    val id: Identifier,
    val name: String,
    val nameError: Boolean,
    val bitmap: Bitmap?,
    val shouldBeDetected: Boolean,
    val detectionType: DetectionTypeState,
    val threshold: Int,
    val computeRateState: ComputeRateLimitUiState,
    val canBeSaved: Boolean,
)
