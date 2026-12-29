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
package io.github.vibhor1102.macrion.feature.tutorial.data.items.root.basics.triggerconditions

import io.github.vibhor1102.macrion.feature.tutorial.R
import io.github.vibhor1102.macrion.feature.tutorial.domain.model.TutorialSlideshow
import io.github.vibhor1102.macrion.core.ui.R as UiR


internal fun getBroadcastReceivedSlideshow() =
    TutorialSlideshow(
        type = TutorialSlideshow.Type.BROADCAST_RECEIVED_CONDITION,
        nameRes = R.string.tutorial_slideshow_broadcast_received_title,
        shortDescriptionRes = R.string.tutorial_slideshow_broadcast_received_desc,
        slideshowItems = listOf(
            TutorialSlideshow.SlideshowItem(
                tutorialTextRes = R.string.tutorial_slideshow_broadcast_received_step_1_text,
                tutorialImage = UiR.drawable.ic_broadcast_received,
                tutorialImageFormat = TutorialSlideshow.ImageFormat.ICON,
            ),
        ),
    )