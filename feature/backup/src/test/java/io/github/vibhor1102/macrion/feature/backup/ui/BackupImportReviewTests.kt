package io.github.vibhor1102.macrion.feature.backup.ui

import android.content.Context
import android.graphics.Point
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.feature.backup.data.*
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.domain.Backup
import io.github.vibhor1102.macrion.feature.backup.domain.BackupRepository
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class BackupImportReviewTests {
    @Test fun partialRecoveryRequiresBothExplicitReviewAndConfirmation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val plan = plan(warning = true)
        try {
            val repository = repositoryWithCleanup()
            val display = mockk<DisplayConfigManager>()
            every { display.readCurrentDisplaySize() } returns Point(1080, 1920)
            coEvery { repository.prepareScenarioImport(any()) } returns plan
            every { repository.restorePreparedScenarioBackup(plan, any(), true) } returns flowOf(Backup.Completed(1, 0, false))
            val context = ApplicationProvider.getApplicationContext<Context>()
            val viewModel = BackupViewModel(repository, display)
            viewModel.openRequest(context, BackupRequest.Import)
            viewModel.startBackup(context, Uri.parse("content://backup/test"))
            runCurrent()
            assertEquals(BackupConfirmation.REVIEW_PARTIAL_IMPORT, viewModel.backupState.value?.confirmation)
            verify(exactly = 0) { repository.restorePreparedScenarioBackup(any(), any(), any()) }
            viewModel.reviewPartialImport(context)
            assertEquals(BackupConfirmation.RESTORE_PARTIAL_IMPORT, viewModel.backupState.value?.confirmation)
            verify(exactly = 0) { repository.restorePreparedScenarioBackup(any(), any(), any()) }
            viewModel.confirmPartialImport(context)
            viewModel.confirmPartialImport(context) // A double tap must not restore twice.
            runCurrent()
            verify(exactly = 1) { repository.restorePreparedScenarioBackup(plan, any(), true) }
            assertFalse(plan.directory.exists())
        } finally { plan.close(); Dispatchers.resetMain() }
    }

    @Test fun cancellingReviewDeletesThePrivateSnapshotWithoutRestoringAnything() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val plan = plan(warning = true)
        try {
            val repository = repositoryWithCleanup()
            coEvery { repository.prepareScenarioImport(any()) } returns plan
            val context = ApplicationProvider.getApplicationContext<Context>()
            val model = BackupViewModel(repository, mockk())
            model.openRequest(context, BackupRequest.Import)
            model.startBackup(context, Uri.parse("content://backup/test"))
            runCurrent()
            model.reset()
            assertFalse(plan.directory.exists())
            verify(exactly = 0) { repository.restorePreparedScenarioBackup(any(), any(), any()) }
        } finally { plan.close(); Dispatchers.resetMain() }
    }

    @Test fun fullyCompatibleDataUsesStrictImportWithoutOfferingFallback() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val plan = plan(warning = false)
        try {
            val repository = repositoryWithCleanup()
            val display = mockk<DisplayConfigManager>()
            every { display.readCurrentDisplaySize() } returns Point(1080, 1920)
            coEvery { repository.prepareScenarioImport(any()) } returns plan
            every { repository.restorePreparedScenarioBackup(plan, any(), false) } returns flowOf(Backup.Completed(1, 0, false))
            val context = ApplicationProvider.getApplicationContext<Context>()
            val model = BackupViewModel(repository, display)
            model.openRequest(context, BackupRequest.Import)
            model.startBackup(context, Uri.parse("content://backup/test"))
            runCurrent()
            verify(exactly = 1) { repository.restorePreparedScenarioBackup(plan, any(), false) }
            assertEquals(BackupConfirmation.CLOSE, model.backupState.value?.confirmation)
            assertFalse(plan.directory.exists())
        } finally { plan.close(); Dispatchers.resetMain() }
    }

    @Test fun cancellingAnActiveRestoreKeepsItsSnapshotUntilTheReaderStops() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val activePlan = plan(warning = false)
        val nextReview = plan(warning = true)
        val finishReader = CompletableDeferred<Unit>()
        try {
            val repository = repositoryWithCleanup()
            val display = mockk<DisplayConfigManager>()
            every { display.readCurrentDisplaySize() } returns Point(1080, 1920)
            coEvery { repository.prepareScenarioImport(any()) } returnsMany listOf(activePlan, nextReview)
            every { repository.restorePreparedScenarioBackup(activePlan, any(), false) } returns flow {
                emit(Backup.Loading())
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { finishReader.await() }
                }
            }
            val context = ApplicationProvider.getApplicationContext<Context>()
            val model = BackupViewModel(repository, display)
            model.openRequest(context, BackupRequest.Import)
            model.startBackup(context, Uri.parse("content://backup/active"))
            runCurrent()

            model.reset()
            assertTrue(activePlan.source.isFile)
            model.openRequest(context, BackupRequest.Import)
            model.startBackup(context, Uri.parse("content://backup/next"))
            runCurrent()
            assertEquals(BackupConfirmation.REVIEW_PARTIAL_IMPORT, model.backupState.value?.confirmation)

            finishReader.complete(Unit)
            runCurrent()
            assertFalse(activePlan.directory.exists())
            assertTrue(nextReview.source.isFile)
            model.reviewPartialImport(context)
            assertEquals(BackupConfirmation.RESTORE_PARTIAL_IMPORT, model.backupState.value?.confirmation)
            model.reset()
            assertFalse(nextReview.directory.exists())
        } finally {
            finishReader.complete(Unit)
            runCurrent()
            activePlan.close()
            nextReview.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun closingFromTheFirstRestoreUpdatePreventsImportAndReleasesThePlanOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val reviewed = plan(warning = true)
        try {
            val repository = repositoryWithCleanup()
            coEvery { repository.prepareScenarioImport(any()) } returns reviewed
            val context = ApplicationProvider.getApplicationContext<Context>()
            val model = BackupViewModel(repository, mockk())
            model.openRequest(context, BackupRequest.Import)
            model.startBackup(context, Uri.parse("content://backup/review"))
            runCurrent()
            model.reviewPartialImport(context)
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                model.backupState.collect { state -> if (state?.isLoading == true) model.reset() }
            }

            model.confirmPartialImport(context)
            runCurrent()

            assertNull(model.activeRequest)
            assertNull(model.backupState.value)
            verify(exactly = 0) { repository.restorePreparedScenarioBackup(any(), any(), any()) }
            verify(exactly = 1) { repository.releasePreparedImport(reviewed) }
            assertFalse(reviewed.directory.exists())
        } finally { reviewed.close(); Dispatchers.resetMain() }
    }

    @Test fun aSnapshotReturnedAfterCancellationIsDiscardedWithoutReplacingTheNewDialog() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val latePlan = plan(warning = true)
        val finishAnalysis = CompletableDeferred<Unit>()
        try {
            val repository = repositoryWithCleanup()
            coEvery { repository.prepareScenarioImport(any()) } coAnswers {
                withContext(NonCancellable) { finishAnalysis.await() }
                latePlan
            }
            val context = ApplicationProvider.getApplicationContext<Context>()
            val model = BackupViewModel(repository, mockk())
            model.openRequest(context, BackupRequest.Import)
            model.startBackup(context, Uri.parse("content://backup/old"))
            runCurrent()
            model.reset()
            val replacement = BackupRequest.Export(emptyList(), emptyList())
            model.openRequest(context, replacement)
            val replacementState = model.backupState.value

            finishAnalysis.complete(Unit)
            runCurrent()

            assertEquals(replacement, model.activeRequest)
            assertEquals(replacementState, model.backupState.value)
            verify(exactly = 1) { repository.releasePreparedImport(latePlan) }
            assertFalse(latePlan.directory.exists())
        } finally {
            finishAnalysis.complete(Unit)
            runCurrent()
            latePlan.close()
            Dispatchers.resetMain()
        }
    }

    private fun repositoryWithCleanup(): BackupRepository = mockk {
        every { releasePreparedImport(any()) } answers {
            firstArg<BackupImportPlan>().close()
            Job().apply { complete() }
        }
    }

    private fun plan(warning: Boolean): BackupImportPlan {
        val directory = Files.createTempDirectory("backup-review-test").toFile()
        val source = directory.resolve("source.zip").apply { writeText("private snapshot") }
        return BackupImportPlan(directory, source, BackupArchiveFormat.KLICKR_COMPATIBLE,
            mapOf("1/1.json" to directory.resolve("scenario.json").apply { writeText("{}") }),
            emptySet(),
            if (warning) listOf(ImportIssue("Scenario", "", ImportIssueKind.VERSION, "999")) else emptyList())
    }
}
