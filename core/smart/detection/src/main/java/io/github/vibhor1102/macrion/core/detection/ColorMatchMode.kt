/*
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.core.detection

/**
 * Opt-in backend modes for native color matching.
 *
 * [BASELINE] is the default and preserves the original OpenCV `cv::mean` path unchanged.
 * [EXACT_TILE_CACHE] uses exact integer RGB sums with `sum * (1.0 / area)` matching OpenCV 4.13's
 * `cv::mean` rounding while caching 16x16 tiles and repeated ROIs per frame.
 * [EXACT_BOUND_EARLY_EXIT] is a decision-only mode that combines the tile cache with exact
 * closed-interval lower-bound early rejection; on early rejection the reported `diff` is a valid
 * lower bound rather than the full-ROI mean difference.
 */
enum class ColorMatchMode(internal val nativeValue: Int) {
    BASELINE(0),
    EXACT_TILE_CACHE(1),
    EXACT_BOUND_EARLY_EXIT(2),
}
