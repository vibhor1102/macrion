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
package io.github.vibhor1102.macrion.feature.tutorial.data.items.root.combineconditions

import io.github.vibhor1102.macrion.feature.tutorial.R
import io.github.vibhor1102.macrion.feature.tutorial.domain.model.TutorialCategory
import io.github.vibhor1102.macrion.feature.tutorial.domain.model.TutorialItem
import io.github.vibhor1102.macrion.feature.tutorial.domain.model.TutorialSlideshow
import io.github.vibhor1102.macrion.core.ui.R as UiR


internal fun getCombineConditionsCategory() =
    TutorialCategory(
        type = TutorialCategory.Type.COMBINE_CONDITIONS,
        nameRes = R.string.tutorial_category_combine_conditions_name,
        shortDescriptionRes = R.string.tutorial_category_combine_conditions_desc_short,
        longDescriptionRes = R.string.tutorial_category_combine_conditions_desc_long,
        iconRes = UiR.drawable.ic_condition,
        content = listOf(
            TutorialCategory.Content.Divider,
            TutorialCategory.Content.Tutorial(TutorialItem.Type.COMBINE_CONDITIONS_OPERATOR_AND),
            TutorialCategory.Content.Tutorial(TutorialItem.Type.COMBINE_CONDITIONS_OPERATOR_OR),
            TutorialCategory.Content.Tutorial(TutorialItem.Type.COMBINE_CONDITIONS_NOT_VISIBLE),
            TutorialCategory.Content.Divider,
            TutorialCategory.Content.Slideshow(TutorialSlideshow.Type.COMBINE_CONDITIONS_ORDERING),
        ),
    )