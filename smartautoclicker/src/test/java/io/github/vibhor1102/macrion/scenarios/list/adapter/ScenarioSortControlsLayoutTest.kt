/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.list.adapter

import android.app.Application
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper

/** Exercise actual Material intrinsic measurement in the same lazy-list host as home. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-mdpi")
class ScenarioSortControlsLayoutTest {
    @Test
    fun compactHomeMeasuresSortAndAllThreeFilters() = measureHome(360)

    @Test
    fun wideHomeMeasuresSortWithIconsAndAllThreeFilters() = measureHome(600)

    private fun measureHome(width: Int) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        var controlsHeight = 0
        try {
            activity.setContentView(view)
            view.setContent {
                MaterialTheme {
                    LazyColumn {
                        item {
                            ScenarioSortControls(
                                state = ScenarioListUiState.Item.SortItem(
                                    sortType = ScenarioSortType.NAME, smartVisible = true, dumbVisible = true,
                                    changeOrderChecked = false, advancedVisible = true, advancedAvailable = true,
                                ),
                                onSortTypeClicked = {}, onSmartChipClicked = {}, onDumbChipClicked = {},
                                onSortOrderClicked = {}, onAdvancedChipClicked = {},
                                modifier = Modifier.onGloballyPositioned { controlsHeight = it.size.height },
                            )
                        }
                    }
                }
            }
            shadowOf(Looper.getMainLooper()).idle()
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, 800)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("The real sort controls must be composed and measured", controlsHeight > 0)
        } finally {
            view.disposeComposition()
            controller.pause().stop().destroy()
        }
    }
}
