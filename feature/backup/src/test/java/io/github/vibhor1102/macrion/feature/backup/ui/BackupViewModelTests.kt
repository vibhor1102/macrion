/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.feature.backup.ui

import android.content.Context
import android.graphics.Point
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.feature.backup.R
import io.github.vibhor1102.macrion.feature.backup.domain.BackupRepository
import io.github.vibhor1102.macrion.feature.backup.data.KlickrCompatibilityProjector
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class BackupViewModelTests {

    @Test
    fun resettingADialogWaitsForTheActiveExportBeforeReleasingItsImages() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = mockk<BackupRepository>()
        val display = mockk<DisplayConfigManager>()
        val prepared = ConditionImageWrites().retainForRead(paths = { emptyList() }) {
            KlickrCompatibilityProjector.createPlan(emptyList(), emptyList())
        }
        var writerExited = false
        every { display.displayConfig.sizePx } returns Point(1080, 1920)
        coEvery { repository.prepareScenarioBackup(emptyList(), emptyList(), true) } returns prepared
        every { repository.createPreparedScenarioBackup(any(), prepared, any()) } returns flow {
            try {
                awaitCancellation()
            } finally {
                writerExited = true
            }
        }
        every { repository.releasePreparedExport(prepared) } answers { assertTrue(writerExited) }

        val model = BackupViewModel(repository, display)
        try {
            model.initialize(context, isImport = false)
            model.setKlickrCompatibleExport(context, enabled = true)
            model.prepareKlickrCompatibleExport(context, emptyList(), emptyList())
            runCurrent()
            model.startBackup(context, Uri.parse("content://backup/export"), isImport = false)
            runCurrent()

            model.reset()
            verify(exactly = 0) { repository.releasePreparedExport(prepared) }
            runCurrent()

            verify(exactly = 1) { repository.releasePreparedExport(prepared) }
        } finally {
            model.reset()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun initialize_whenAlreadyInitialized_preservesCurrentState() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val viewModel = BackupViewModel(
            repository = mockk<BackupRepository>(),
            displayConfigManager = mockk<DisplayConfigManager>(),
        )
        viewModel.initialize(context, isImport = false)
        viewModel.setKlickrCompatibleExport(context, enabled = true)

        viewModel.initialize(context, isImport = false)

        assertTrue(viewModel.backupState.value?.klickrCompatibleChecked == true)
    }

    @Test
    fun failedExportPreparationShowsAnErrorAndAllowsClosing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = mockk<BackupRepository>()
        val display = mockk<DisplayConfigManager>()
        every { display.displayConfig.sizePx } returns Point(1080, 1920)
        every { repository.createNativeScenarioBackup(any(), any(), any(), any()) } returns
            flow { throw IOException("Backup could not be opened") }
        val model = BackupViewModel(repository, display)
        try {
            model.initialize(context, isImport = false)
            model.startBackup(context, Uri.parse("content://backup/export"), isImport = false)
            runCurrent()

            val state = checkNotNull(model.backupState.value)
            assertEquals(context.getString(R.string.message_backup_create_error), state.textStatusText)
            assertTrue(state.cancelEnabled)
            assertNull(state.confirmation)
        } finally {
            model.reset()
            Dispatchers.resetMain()
        }
    }
}
