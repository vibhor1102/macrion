package io.github.vibhor1102.macrion.feature.backup.ui

import android.content.Context
import android.graphics.Point
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.feature.backup.R
import io.github.vibhor1102.macrion.feature.backup.domain.Backup
import io.github.vibhor1102.macrion.feature.backup.domain.BackupRepository
import io.github.vibhor1102.macrion.feature.backup.data.KlickrCompatibilityProjector
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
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
        every { display.readCurrentDisplaySize() } returns Point(1080, 1920)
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
            model.openRequest(context, BackupRequest.Export(emptyList(), emptyList()))
            model.setKlickrCompatibleExport(context, enabled = true)
            model.prepareKlickrCompatibleExport(context)
            runCurrent()
            model.startBackup(context, Uri.parse("content://backup/export"))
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
    fun openingAnotherRequestKeepsTheActiveRequestAndExportFormat() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val viewModel = BackupViewModel(
            repository = mockk<BackupRepository>(),
            displayConfigManager = mockk<DisplayConfigManager>(),
        )
        val request = BackupRequest.Export(dumbScenarioIds = listOf(3), smartScenarioIds = listOf(7))
        viewModel.openRequest(context, request)
        viewModel.setKlickrCompatibleExport(context, enabled = true)

        viewModel.openRequest(context, BackupRequest.Import)

        assertEquals(request, viewModel.activeRequest)
        assertTrue(viewModel.backupState.value?.klickrCompatibleChecked == true)
    }

    @Test
    fun compatibleExportWithoutAReviewedPlanNeverFallsBackToNative() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = mockk<BackupRepository>()
        val model = BackupViewModel(repository, mockk())
        try {
            model.openRequest(context, BackupRequest.Export(listOf(3), listOf(7)))
            model.setKlickrCompatibleExport(context, enabled = true)

            model.startBackup(context, Uri.parse("content://backup/export"))
            runCurrent()

            verify(exactly = 0) { repository.createNativeScenarioBackup(any(), any(), any(), any()) }
            assertEquals(
                context.getString(R.string.message_backup_create_error),
                model.backupState.value?.textStatusText,
            )
        } finally {
            model.reset()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aPickerResultFromAClosedRequestDoesNotStartAnExportForItsReplacement() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = mockk<BackupRepository>()
        val model = BackupViewModel(repository, mockk())
        try {
            model.openRequest(context, BackupRequest.Import)
            assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, model.beginDocumentSelection()?.action)
            assertNull(model.beginDocumentSelection())
            model.reset()
            val next = BackupRequest.Export(listOf(3), listOf(7))
            model.openRequest(context, next)
            assertNull(model.beginDocumentSelection())

            model.completeDocumentSelection(context, Uri.parse("content://backup/late"))
            runCurrent()

            verify(exactly = 0) { repository.createNativeScenarioBackup(any(), any(), any(), any()) }
            assertEquals(next, model.activeRequest)
            assertEquals(android.content.Intent.ACTION_CREATE_DOCUMENT, model.beginDocumentSelection()?.action)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun reopeningImportDoesNotReuseTheClosedImportsPickerResult() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = mockk<BackupRepository>()
        val model = BackupViewModel(repository, mockk())
        try {
            model.openRequest(context, BackupRequest.Import)
            assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, model.beginDocumentSelection()?.action)
            model.reset()
            model.openRequest(context, BackupRequest.Import)

            assertNull(model.beginDocumentSelection())
            model.completeDocumentSelection(context, Uri.parse("content://backup/late"))
            runCurrent()

            coVerify(exactly = 0) { repository.prepareScenarioImport(any()) }
            assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, model.beginDocumentSelection()?.action)
        } finally {
            model.reset()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedExportPreparationShowsAnErrorAndAllowsClosing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = mockk<BackupRepository>()
        val display = mockk<DisplayConfigManager>()
        every { display.readCurrentDisplaySize() } returns Point(1080, 1920)
        every { repository.createNativeScenarioBackup(any(), any(), any(), any()) } returns
            flow { throw IOException("Backup could not be opened") }
        val model = BackupViewModel(repository, display)
        try {
            model.openRequest(context, BackupRequest.Export(emptyList(), emptyList()))
            model.startBackup(context, Uri.parse("content://backup/export"))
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

    @Test
    fun delayedExportProgressCannotReplaceTheNextRequestsState() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = mockk<BackupRepository>()
        val display = mockk<DisplayConfigManager>()
        every { display.readCurrentDisplaySize() } returns Point(1080, 1920)
        every { repository.createNativeScenarioBackup(any(), any(), any(), any()) } returns object : Flow<Backup> {
            override suspend fun collect(collector: FlowCollector<Backup>) {
                try {
                    awaitCancellation()
                } finally {
                    collector.emit(Backup.Completed(successCount = 1, failureCount = 0, compatWarning = false))
                }
            }
        }
        val model = BackupViewModel(repository, display)
        try {
            model.openRequest(context, BackupRequest.Export(emptyList(), emptyList()))
            model.startBackup(context, Uri.parse("content://backup/export"))
            runCurrent()

            model.reset()
            model.openRequest(context, BackupRequest.Import)
            val importState = model.backupState.value
            runCurrent()

            assertEquals(BackupRequest.Import, model.activeRequest)
            assertEquals(importState, model.backupState.value)
        } finally {
            model.reset()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun missingExportPickerOffersExplicitDownloadsFallbackWithoutAutoSaving() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = mockk<BackupRepository>()
        val display = mockk<DisplayConfigManager>()
        every { repository.isDownloadsExportSupported() } returns true
        every { display.readCurrentDisplaySize() } returns Point(1080, 1920)
        every {
            repository.createNativeScenarioBackupToDownloads("Macrion-Backup.macrion.zip", listOf(3), listOf(7), any())
        } returns flow {
            emit(
                Backup.Completed(
                    successCount = 2,
                    failureCount = 0,
                    compatWarning = false,
                    savedToDownloadsFileName = "Macrion-Backup.macrion (1).zip",
                ),
            )
        }

        val model = BackupViewModel(repository, display)
        try {
            model.openRequest(context, BackupRequest.Export(listOf(3), listOf(7)))
            assertEquals(android.content.Intent.ACTION_CREATE_DOCUMENT, model.beginDocumentSelection()?.action)

            model.onExportPickerUnavailable(context)

            val fallbackState = checkNotNull(model.backupState.value)
            assertEquals(BackupConfirmation.SAVE_TO_DOWNLOADS, fallbackState.confirmation)
            assertEquals(context.getString(R.string.button_backup_save_to_downloads), fallbackState.confirmButtonText)
            assertEquals(
                context.getString(R.string.message_backup_export_no_picker_downloads, "Macrion-Backup.macrion.zip"),
                fallbackState.textStatusText,
            )
            assertTrue(fallbackState.cancelEnabled)
            verify(exactly = 0) { repository.createNativeScenarioBackupToDownloads(any(), any(), any(), any()) }

            model.startDownloadsExport(context)
            runCurrent()

            val completedState = checkNotNull(model.backupState.value)
            assertEquals(BackupConfirmation.CLOSE, completedState.confirmation)
            assertTrue(
                completedState.textStatusText.orEmpty().contains("Macrion-Backup.macrion (1).zip"),
            )
            verify(exactly = 1) {
                repository.createNativeScenarioBackupToDownloads("Macrion-Backup.macrion.zip", listOf(3), listOf(7), any())
            }
        } finally {
            model.reset()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun missingExportPickerOnCompatibleExportPreservesReviewedPlan() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = mockk<BackupRepository>()
        val display = mockk<DisplayConfigManager>()
        val prepared = ConditionImageWrites().retainForRead(paths = { emptyList() }) {
            KlickrCompatibilityProjector.createPlan(emptyList(), emptyList())
        }
        every { repository.isDownloadsExportSupported() } returns true
        every { display.readCurrentDisplaySize() } returns Point(1080, 1920)
        coEvery { repository.prepareScenarioBackup(emptyList(), emptyList(), true) } returns prepared
        every {
            repository.createPreparedScenarioBackupToDownloads("Klickr-Compatible-Backup.zip", prepared, any())
        } returns flow {
            emit(
                Backup.Completed(
                    successCount = 0,
                    failureCount = 0,
                    compatWarning = false,
                    klickrCompatibleExport = true,
                    savedToDownloadsFileName = "Klickr-Compatible-Backup.zip",
                ),
            )
        }
        every { repository.releasePreparedExport(prepared) } returns Unit

        val model = BackupViewModel(repository, display)
        try {
            model.openRequest(context, BackupRequest.Export(emptyList(), emptyList()))
            model.setKlickrCompatibleExport(context, enabled = true)
            model.prepareKlickrCompatibleExport(context)
            runCurrent()
            assertEquals(android.content.Intent.ACTION_CREATE_DOCUMENT, model.beginDocumentSelection()?.action)

            model.onExportPickerUnavailable(context)
            val fallbackState = checkNotNull(model.backupState.value)
            assertEquals(BackupConfirmation.SAVE_TO_DOWNLOADS, fallbackState.confirmation)
            assertTrue(fallbackState.warnOnExportLoss)

            model.startDownloadsExport(context)
            runCurrent()

            verify(exactly = 1) {
                repository.createPreparedScenarioBackupToDownloads("Klickr-Compatible-Backup.zip", prepared, any())
            }
            verify(exactly = 0) { repository.createNativeScenarioBackupToDownloads(any(), any(), any(), any()) }
            verify(exactly = 1) { repository.releasePreparedExport(prepared) }
        } finally {
            model.reset()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun missingExportPickerOnUnsupportedAndroidShowsImprovedErrorWithoutFallbackButton() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = mockk<BackupRepository>()
        every { repository.isDownloadsExportSupported() } returns false
        val model = BackupViewModel(repository, mockk())

        model.openRequest(context, BackupRequest.Export(listOf(3), listOf(7)))
        assertEquals(android.content.Intent.ACTION_CREATE_DOCUMENT, model.beginDocumentSelection()?.action)

        model.onExportPickerUnavailable(context)

        val state = checkNotNull(model.backupState.value)
        assertEquals(context.getString(R.string.message_backup_export_no_picker_unsupported), state.textStatusText)
        assertEquals(BackupConfirmation.CLOSE, state.confirmation)
    }

    @Test
    fun userCancellingExportPickerOrMissingImportPickerDoesNotOfferDownloadsFallback() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = mockk<BackupRepository>()
        every { repository.isDownloadsExportSupported() } returns true
        val model = BackupViewModel(repository, mockk())

        // User cancels export picker: stays on initial state, no fallback.
        model.openRequest(context, BackupRequest.Export(listOf(3), listOf(7)))
        val initialState = model.backupState.value
        assertEquals(android.content.Intent.ACTION_CREATE_DOCUMENT, model.beginDocumentSelection()?.action)
        model.completeDocumentSelection(context, uri = null)
        assertEquals(initialState, model.backupState.value)

        // Import picker unavailable: ignored by export fallback handler.
        model.reset()
        model.openRequest(context, BackupRequest.Import)
        val importInitial = model.backupState.value
        assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, model.beginDocumentSelection()?.action)
        model.onExportPickerUnavailable(context)
        assertEquals(importInitial, model.backupState.value)
    }
}
