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
package io.github.vibhor1102.macrion.feature.tutorial.data.items.root.basics.screenconditions

import io.github.vibhor1102.macrion.feature.tutorial.R
import io.github.vibhor1102.macrion.feature.tutorial.domain.model.TutorialCategory
import io.github.vibhor1102.macrion.feature.tutorial.domain.model.TutorialSlideshow
import io.github.vibhor1102.macrion.core.ui.R as UiR

internal fun getScreenConditionsCategory() =
    TutorialCategory(
        type = TutorialCategory.Type.SCREEN_CONDITIONS,
        nameRes = R.string.tutorial_category_screen_condition_name,
        shortDescriptionRes = R.string.tutorial_category_screen_condition_desc_short,
        longDescriptionRes = R.string.tutorial_category_screen_condition_desc_long,
        iconRes = UiR.drawable.ic_screen_event,
        content = listOf(
            TutorialCategory.Content.Divider,
            TutorialCategory.Content.Category(TutorialCategory.Type.IMAGE_CONDITION),
            TutorialCategory.Content.Category(TutorialCategory.Type.COLOR_CONDITION),
            TutorialCategory.Content.Category(TutorialCategory.Type.TEXT_CONDITION),
            TutorialCategory.Content.Category(TutorialCategory.Type.NUMBER_CONDITION),
            TutorialCategory.Content.Divider,
            TutorialCategory.Content.Slideshow(TutorialSlideshow.Type.SCREEN_CONDITIONS_TYPE),
            TutorialCategory.Content.Slideshow(TutorialSlideshow.Type.SCREEN_CONDITIONS_DETECTION_THRESHOLD),
        ),
    )
