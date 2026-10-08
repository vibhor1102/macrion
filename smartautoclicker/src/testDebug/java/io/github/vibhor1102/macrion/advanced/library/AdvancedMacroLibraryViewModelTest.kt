/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import android.app.Application
import android.content.res.Resources
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = LibraryFeedbackTestApplication::class)
class AdvancedMacroLibraryViewModelTest {
    private val models = ViewModelStore()
    @Before fun setUp() { Dispatchers.setMain(StandardTestDispatcher()) }
    @After fun tearDown() { models.clear(); Dispatchers.resetMain() }

    @Test
    fun `restored export result cannot be discarded behind an initial catalog refresh`() {
        val state = SavedStateHandle()
        assertTrue(AdvancedMacroLibraryTransfers(state).beginExport("original-id"))
        val viewModel = AdvancedMacroLibraryViewModel(ApplicationProvider.getApplicationContext(), state)
        models.put("library", viewModel)

        assertTrue(viewModel.pickingFile)
        assertFalse(viewModel.working)
        viewModel.refresh()
        assertFalse(viewModel.working)
        viewModel.export(null)
        assertFalse(viewModel.pickingFile)
        assertTrue(viewModel.working) // The formerly empty restored catalog is refreshed.
        assertEquals("Export cancelled.", viewModel.status)
    }

    @Test
    fun `restored import can finish its picker before starting the first refresh`() {
        val state = SavedStateHandle()
        assertTrue(AdvancedMacroLibraryTransfers(state).beginImport())
        val viewModel = AdvancedMacroLibraryViewModel(ApplicationProvider.getApplicationContext(), state)
        models.put("library", viewModel)

        assertTrue(viewModel.pickingFile)
        assertFalse(viewModel.working)
        viewModel.refresh()
        assertFalse(viewModel.working)
        viewModel.import(null)
        assertFalse(viewModel.pickingFile)
        assertTrue(viewModel.working) // Only the refresh explicitly started after cancellation.
        assertEquals("Import cancelled.", viewModel.status)
    }
}

/** These state-machine tests need two feedback labels, not a packaged Android resource table. */
class LibraryFeedbackTestApplication : Application() {
    private val feedbackResources by lazy {
        val platform = super.getResources()
        @Suppress("DEPRECATION")
        object : Resources(platform.assets, platform.displayMetrics, platform.configuration) {
            override fun getString(id: Int, vararg formatArgs: Any): String = when (id) {
                R.string.advanced_library_export_cancelled -> "Export cancelled."
                R.string.advanced_library_import_cancelled -> "Import cancelled."
                else -> platform.getString(id, *formatArgs)
            }
        }
    }

    override fun getResources(): Resources = feedbackResources
}
