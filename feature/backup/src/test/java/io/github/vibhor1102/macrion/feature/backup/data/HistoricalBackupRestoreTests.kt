/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.backup.data

import android.content.Context
import android.graphics.Point
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** These original exports stay outside the checkout's tracked test resources. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HistoricalBackupRestoreTests {

    @get:Rule
    val scratch = TemporaryFolder()

    @Test
    fun schema18RestoresItsScenarioAndImages() = runTest {
        verifyRestore("schema-18.zip", scenarioCount = 1, screenSize = Point(2400, 1080))
    }

    @Test
    fun schema21RestoresItsScenariosAndImages() = runTest {
        verifyRestore("schema-21.zip", scenarioCount = 9, screenSize = Point(1080, 2400))
    }

    @Test
    fun nativeDebugBuildExportRestoresItsScenarioAndImage() = runTest {
        verifyRestore(
            "macrion-debug.zip", scenarioCount = 1, screenSize = Point(1080, 1920),
            format = BackupArchiveFormat.MACRION_NATIVE,
        )
    }

    private suspend fun verifyRestore(
        name: String,
        scenarioCount: Int,
        screenSize: Point,
        format: BackupArchiveFormat = BackupArchiveFormat.KLICKR_COMPATIBLE,
    ) {
        val fixtureDirectory = System.getenv("MACRION_HISTORICAL_BACKUP_DIR")
        assumeTrue("Set MACRION_HISTORICAL_BACKUP_DIR to enable historical archive tests", fixtureDirectory != null)
        val archive = File(checkNotNull(fixtureDirectory), name)
        assertTrue("Missing historical fixture $name", archive.isFile)
        val archivedImageChecksums = ZipFile(archive).use { zip ->
            zip.entries().asSequence().filter { it.name.endsWith(".png") }.map { it.crc }.toSet()
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appFiles = scratch.newFolder("app-files")
        val preparer = BackupImportPreparer(scratch.root, context.contentResolver)
        val restorer = BackupArchiveRestorer(appFiles, ConditionImageWrites()) {}

        preparer.prepare(Uri.fromFile(archive)).use { plan ->
            assertEquals(format, plan.format)
            val issueCounts = plan.issues.groupingBy { it.kind to it.detail }.eachCount()
            assertEquals("Review findings: $issueCounts", scenarioCount, plan.recoverableCount)
            assertEquals(0, plan.excludedCount)
            var restoredCount = 0
            restorer.restore(
                prepared = plan,
                screenSize = screenSize,
                callbacks = BackupRestoreCallbacks(
                    onProgressChanged = {},
                    onError = { fail("Unexpected restore error: $it") },
                    onVerified = { scenarios ->
                        assertEquals(0, scenarios.failureCount)
                        restoredCount = scenarios.smartScenarios.size
                        val imagePaths = scenarios.smartScenarios
                            .flatMap { scenario -> scenario.events.flatMap { it.conditions } }
                            .mapNotNull { it.path }
                            .toSet()
                        assertTrue(imagePaths.isNotEmpty())
                        imagePaths.forEach { path ->
                            val bytes = appFiles.resolve(path).readBytes()
                            val checksum = CRC32().apply { update(bytes) }.value
                            assertTrue("A restored image differs from the archive", checksum in archivedImageChecksums)
                        }
                    },
                ),
                allowPartial = plan.requiresReview,
            )
            assertEquals(scenarioCount, restoredCount)
        }
    }
}
