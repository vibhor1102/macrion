package io.github.vibhor1102.macrion.feature.backup.data

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Point
import android.net.Uri
import android.os.Build
import androidx.room.Room
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.DATABASE_VERSION
import io.github.vibhor1102.macrion.core.database.dao.ScenarioDao
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.CompleteActionEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbDatabase
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.feature.backup.domain.BackupRepository
import io.github.vibhor1102.macrion.feature.backup.domain.Backup
import io.mockk.*
import kotlinx.coroutines.flow.toList
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_FORMAT_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_MANIFEST_FILE_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.MalformedBackupArchiveException
import io.github.vibhor1102.macrion.feature.backup.data.smart.ScenarioBackup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class BackupImportPreparationTests {
    @Test
    fun aProviderThatCannotOpenTheDocumentLeavesNoReviewAndReportsAStorageFailure() = runTest {
        val resolver = mockk<ContentResolver>()
        val cache = Files.createTempDirectory("backup-unavailable-document").toFile()
        val uri = Uri.parse("content://backup.test/source")
        every { resolver.openInputStream(uri) } returns null
        try {
            val failure = runCatching { BackupImportPreparer(cache, resolver).prepare(uri) }.exceptionOrNull()

            assertTrue(failure is IOException)
            assertFalse(failure is MalformedBackupArchiveException)
            assertTrue(cache.listFiles().orEmpty().isEmpty())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun nativeRoundTripRestoresOneRawFileSharedByTwoConditions() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory("native-raw-image").toFile()
        val path = "Condition_15"
        val pixels = ByteArray(20 * 20 * 4) { it.toByte() }
        val screenSize = Point(1080, 1920)
        try {
            val sourceImages = directory.resolve("source-images").apply { mkdir() }
            sourceImages.resolve(path).writeBytes(pixels)
            val archive = directory.resolve("legacy-image.zip")
            val written = BackupArchiveWriter(sourceImages, directory, context.contentResolver).write(
                Uri.fromFile(archive),
                BackupExportPlan(emptyList(), listOf(smartScenario(path, path)), BackupArchiveFormat.MACRION_NATIVE),
                screenSize,
                onProgressChanged = { _, _ -> },
            )
            assertTrue(written)
            ZipFile(archive).use { zip ->
                val images = zip.entries().asSequence().filter { it.name.contains("Condition_") }.toList()
                assertEquals(listOf("1/$path.macrion"), images.map { it.name })
                assertArrayEquals(pixels, zip.getInputStream(images.single()).use { it.readBytes() })
            }

            val appFiles = directory.resolve("app-files").apply { mkdir() }
            val plan = BackupImportPreparer(directory, context.contentResolver).prepare(Uri.fromFile(archive))
            try {
                assertFalse(plan.issues.toString(), plan.requiresReview)
                var restoredPaths = emptyList<String?>()
                BackupArchiveRestorer(appFiles, ConditionImageWrites()) {}.restore(
                    plan, screenSize,
                    BackupRestoreCallbacks(
                        onProgressChanged = {},
                        onError = { fail("Unexpected restore error: $it") },
                        onVerified = { verified ->
                            assertEquals(0, verified.failureCount)
                            restoredPaths = verified.smartScenarios.single().events.single().conditions.map { it.path }
                        },
                    ),
                )
                assertEquals(listOf(path, path), restoredPaths)
                assertEquals(listOf(path), appFiles.list().orEmpty().toList())
                assertArrayEquals(pixels, appFiles.resolve(path).readBytes())
            } finally {
                plan.close()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun missingImagesAreReviewedBeforeASeparateScenarioCanBeRestored() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory("backup-review-missing-image").toFile()
        try {
            val archive = directory.resolve("source.zip")
            val simpleEntry = "dumb-44/44.macrion.json"
            val missingEntry = "1/1.macrion.json"
            val fileName = "Condition_17.png"
            zip(
                archive,
                MACRION_MANIFEST_FILE_NAME to nativeManifest(),
                missingEntry to nativeSmartJson("Condition_17.macrion.png"),
                simpleEntry to checkNotNull(javaClass.getResource("/smoke-toggle-repair/$simpleEntry")).readText(),
            )

            BackupImportPreparer(directory, context.contentResolver).prepare(Uri.fromFile(archive)).use { plan ->
                assertTrue(plan.requiresReview)
                assertEquals(1, plan.recoverableCount)
                assertEquals(1, plan.excludedCount)
                assertNull(plan.scenarios.getValue(missingEntry))
                assertEquals(ImportIssue("Fixture", "", ImportIssueKind.REFERENCE, fileName), plan.issues.single())
                val progress = BackupRestoreCallbacks(
                    onProgressChanged = {},
                    onError = { fail("Unexpected archive error: $it") },
                    onVerified = { verified ->
                        assertEquals("Smoke Simple Wait", verified.simpleScenarios.single().scenario.name)
                        assertTrue(verified.smartScenarios.isEmpty())
                    },
                )
                val appFiles = directory.resolve("files").apply { mkdir() }
                val restorer = BackupArchiveRestorer(appFiles, ConditionImageWrites()) { fail("No image was published") }
                assertTrue(runCatching { restorer.restore(plan, Point(1080, 1920), progress) }.isFailure)
                restorer.restore(plan, Point(1080, 1920), progress, allowPartial = true)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun reviewPreservesLegacyImageSharingAcrossArchiveFolders() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory("backup-shared-image-review").toFile()
        try {
            val archive = directory.resolve("source.zip")
            zip(
                archive,
                MACRION_MANIFEST_FILE_NAME to nativeManifest(),
                "1/1.macrion.json" to nativeSmartJson("Condition_17.macrion"),
                "2/Condition_17.macrion" to "shared raw image",
                "3/Condition_18.macrion" to "unreferenced raw image",
            )

            BackupImportPreparer(directory, context.contentResolver).prepare(Uri.fromFile(archive)).use { plan ->
                assertFalse(plan.issues.toString(), plan.requiresReview)
                assertEquals(1, plan.recoverableCount)
                val appFiles = directory.resolve("files").apply { mkdir() }
                val restorer = BackupArchiveRestorer(appFiles, ConditionImageWrites()) {}
                restorer.restore(
                    plan, Point(1080, 1920),
                    BackupRestoreCallbacks(
                        onProgressChanged = {},
                        onVerification = {
                            val stage = plan.directory.listFiles().orEmpty().single { it.name.startsWith("restore-") }
                            assertEquals(setOf("Condition_17"), stage.list().orEmpty().toSet())
                        },
                        onError = { fail("Unexpected archive error: $it") },
                        onVerified = { verified ->
                            val condition = verified.smartScenarios.single().events.single().conditions.single()
                            assertEquals("Condition_17", condition.path)
                            assertEquals("shared raw image", appFiles.resolve("Condition_17").readText())
                        },
                    ),
                )
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun nativeManifest() =
        """{"format":"macrion","containerVersion":1,"databaseVersion":$DATABASE_VERSION}"""

    private fun nativeSmartJson(archiveImageName: String) = Json.encodeToString(
        ScenarioBackup(MACRION_FORMAT_NAME, DATABASE_VERSION, 1080, 1920, smartScenario(archiveImageName)),
    )

    @Test fun nativeExportLeavesTheDocumentUntouchedWhenASelectedScenarioDisappears() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val scenarioDao = mockk<ScenarioDao>()
        coEvery { scenarioDao.getCompleteScenario(1) } returns mockk<CompleteScenario>()
        coEvery { scenarioDao.getCompleteScenario(2) } returns null
        val smartDatabase = mockk<ClickDatabase> { every { scenarioDao() } returns scenarioDao }
        val repository = BackupRepository(context, mockk(), mockk(), smartDatabase, mockk(), ConditionImageWrites(), Dispatchers.IO)
        val destination = File.createTempFile("backup-selection", ".zip", context.cacheDir)
        try {
            destination.writeText("original contents")
            val failure = runCatching {
                repository.createNativeScenarioBackup(Uri.fromFile(destination), emptyList(), listOf(1, 2), Point(600, 800))
                    .toList()
            }.exceptionOrNull()

            assertEquals("Selected Smart scenario 2 is no longer available for export", failure?.message)
            assertEquals("original contents", destination.readText())
        } finally {
            destination.delete()
        }
    }

    @Test fun exportCancellationIsNotReportedAsAnArchiveError() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory("backup-export-cancel").toFile()
        try {
            val exporter = BackupArchiveWriter(directory, directory, context.contentResolver)
            val destination = File(directory, "cancelled.zip").apply { writeText("original contents") }
            val cancellation = CancellationException("Export screen closed")
            val failure = runCatching {
                exporter.write(
                    Uri.fromFile(destination),
                    BackupExportPlan(emptyList(), emptyList(), BackupArchiveFormat.MACRION_NATIVE),
                    Point(1080, 1920),
                    onProgressChanged = { _, _ -> throw cancellation },
                )
            }.exceptionOrNull()

            assertTrue(failure is CancellationException)
            assertEquals(cancellation.message, failure?.message)
            assertEquals("original contents", destination.readText())
            assertEquals(listOf(destination), directory.listFiles().orEmpty().toList())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun cancellingDuringPublicationStillFinishesTheDocument() = runTest {
        val resolver = mockk<ContentResolver>()
        val cache = Files.createTempDirectory("backup-publication").toFile()
        val uri = Uri.parse("content://backup.test/destination")
        try {
            val image = cache.resolve("Condition_3").apply { writeBytes(Random(42).nextBytes(48_000)) }
            val destination = cache.resolve("cancelled.zip")
            lateinit var exportJob: Job
            var chunks = 0
            every { resolver.openOutputStream(uri, "wt") } answers {
                val destinationStream = destination.outputStream()
                object : OutputStream() {
                    override fun write(value: Int) = destinationStream.write(value)
                    override fun write(bytes: ByteArray, offset: Int, count: Int) {
                        destinationStream.write(bytes, offset, count)
                        if (++chunks == 1) exportJob.cancel()
                    }
                    override fun close() = destinationStream.close()
                }
            }
            val exporter = BackupArchiveWriter(cache, cache, resolver)
            exportJob = launch(start = CoroutineStart.LAZY) {
                exporter.write(
                    uri,
                    BackupExportPlan(
                        emptyList(), listOf(smartScenario(image.name)), BackupArchiveFormat.MACRION_NATIVE,
                    ),
                    Point(1080, 1920),
                    onProgressChanged = { _, _ -> },
                )
                fail("Cancelled dialog received a completion")
            }
            exportJob.join()

            assertTrue(exportJob.isCancelled)
            assertTrue(chunks > 1)
            ZipFile(destination).use { zip ->
                val entry = zip.getEntry("1/Condition_3.macrion")
                assertArrayEquals(image.readBytes(), zip.getInputStream(entry).use { it.readBytes() })
            }
            assertEquals(setOf(image, destination), cache.listFiles().orEmpty().toSet())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun missingExportImageLeavesTheDestinationUnopenedAndRemovesTheStagedZip() = runTest {
        val resolver = mockk<ContentResolver>()
        val cache = Files.createTempDirectory("backup-export-staging").toFile()
        try {
            val exporter = BackupArchiveWriter(cache, cache, resolver)
            val plan = BackupExportPlan(
                emptyList(), listOf(smartScenario("Condition_1.png")), BackupArchiveFormat.MACRION_NATIVE,
            )
            val written = exporter.write(
                Uri.parse("content://backup.test/destination"),
                plan,
                Point(1080, 1920),
                onProgressChanged = { _, _ -> },
            )

            verify(exactly = 0) { resolver.openOutputStream(any(), any()) }
            assertFalse(written)
            assertTrue(cache.listFiles().orEmpty().isEmpty())
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test fun futureRecoveryUsesTheReviewedSnapshotAndNeedsExplicitConsent() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory("backup-recovery-test").toFile()
        val source = directory.resolve("original.zip")
        zip(source, "dumb-42/42.json" to simple(999))
        val plan = BackupImportPreparer(directory, context.contentResolver).prepare(Uri.fromFile(source))
        try {
            assertTrue(plan.requiresReview)
            assertEquals(1, plan.recoverableCount)
            val bytes = plan.source.readBytes()
            source.writeText("provider changed the original file")
            assertArrayEquals(bytes, plan.source.readBytes())
            val appFiles = directory.resolve("app-files").apply { mkdirs() }
            val engine = BackupArchiveRestorer(appFiles, ConditionImageWrites()) { fail("No Smart images were published") }
            var restoredCount = 0
            val progress = BackupRestoreCallbacks(
                onProgressChanged = {},
                onVerified = { restoredCount += it.simpleScenarios.size },
                onError = { fail("Unexpected import error: $it") },
                onVerification = {
                    assertTrue(appFiles.listFiles().orEmpty().isEmpty())
                    assertEquals(1, plan.directory.listFiles().orEmpty().count(File::isDirectory))
                },
            )
            try {
                engine.restore(plan, Point(1080, 1920), progress)
                fail("Unreviewed future formats must not import")
            } catch (_: IllegalArgumentException) { }
            assertEquals(0, restoredCount)
            assertTrue(appFiles.listFiles().orEmpty().isEmpty())
            engine.restore(plan, Point(1080, 1920), progress, allowPartial = true)
            assertEquals(1, restoredCount)
            assertFalse(plan.directory.listFiles().orEmpty().any(File::isDirectory))
        } finally { plan.close(); directory.deleteRecursively() }
    }

    @Test fun futureNativeContainersAndSchemasRequireReview() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory("backup-future-native").toFile()
        try {
            val source = directory.resolve("source.zip")
            zip(source,
                "macrion-manifest.macrion.json" to """{"format":"macrion","containerVersion":2,"databaseVersion":999}""",
                "dumb-42/42.macrion.json" to simple(999).replace("\"version\":999", "\"format\":\"macrion\",\"version\":999"),
            )
            val plan = BackupImportPreparer(directory, context.contentResolver).prepare(Uri.fromFile(source))
            try {
                assertTrue(plan.requiresReview)
                assertEquals(1, plan.recoverableCount)
                assertTrue(plan.issues.count { it.kind == ImportIssueKind.VERSION } >= 3)
            } finally { plan.close() }
        } finally { directory.deleteRecursively() }
    }

    @Test fun malformedAndMixedArchivesDoNotGetARecoveryBypass() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory("backup-mixed").toFile()
        try {
            val source = directory.resolve("source.zip")
            zip(source, "dumb-42/42.json" to simple(999), "43/43.macrion.json" to """{"format":"macrion","version":34}""")
            try {
                BackupImportPreparer(directory, context.contentResolver).prepare(Uri.fromFile(source))
                fail("Mixed archive must be rejected")
            } catch (_: MalformedBackupArchiveException) { }
            assertEquals(listOf("source.zip"), directory.listFiles().orEmpty().map { it.name })
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun cancellingAfterPublicationChecksNewImagesForCleanupAndKeepsReusedFiles() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory("backup-import-image-cancel").toFile()
        val sharedPath = "Condition_1.png"
        val newPath = "Condition_2.png"
        val sharedBytes = byteArrayOf(1, 2, 3)
        val newBytes = byteArrayOf(4, 5, 6)
        val screenSize = Point(1080, 1920)
        try {
            val backupFiles = directory.resolve("source-images").apply { mkdir() }
            backupFiles.resolve(sharedPath).writeBytes(sharedBytes)
            backupFiles.resolve(newPath).writeBytes(newBytes)
            val smart = smartScenario(sharedPath, newPath)
            val source = directory.resolve("source.zip").apply { createNewFile() }
            val exporter = BackupArchiveWriter(backupFiles, directory, context.contentResolver)
            val written = exporter.write(
                Uri.fromFile(source),
                BackupExportPlan(emptyList(), listOf(smart), BackupArchiveFormat.MACRION_NATIVE),
                screenSize,
                onProgressChanged = { _, _ -> },
            )
            assertTrue(written)
            val appFiles = directory.resolve("app-files").apply { mkdir() }
            appFiles.resolve(sharedPath).writeBytes(sharedBytes)
            val imageWrites = ConditionImageWrites()
            var cleanedPaths = emptyList<String>()
            val engine = BackupArchiveRestorer(appFiles, imageWrites) { paths ->
                withTimeout(5_000) {
                    imageWrites.withLock {
                        cleanedPaths = paths
                        paths.forEach { appFiles.resolve(it).delete() }
                    }
                }
            }
            val plan = BackupImportPreparer(directory, context.contentResolver).prepare(Uri.fromFile(source))
            try {
                assertFalse(plan.issues.toString(), plan.requiresReview)
                val progress = BackupRestoreCallbacks(
                    onProgressChanged = {},
                    onError = { fail("Unexpected archive error: $it") },
                    onVerified = { verified ->
                        assertEquals(1, verified.smartScenarios.size)
                        assertArrayEquals(newBytes, appFiles.resolve(newPath).readBytes())
                        currentCoroutineContext().cancel()
                        currentCoroutineContext().ensureActive()
                    },
                )
                val importing = launch { engine.restore(plan, screenSize, progress) }
                importing.join()
                assertTrue(importing.isCancelled)
                assertEquals(listOf(newPath), cleanedPaths)
                assertFalse(appFiles.resolve(newPath).exists())
                assertArrayEquals(sharedBytes, appFiles.resolve(sharedPath).readBytes())
            } finally {
                plan.close()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun releasingAReviewRemovesOnlyItsCacheSnapshot() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory("backup-review-cleanup").toFile()
        try {
            val source = directory.resolve("source.zip")
            zip(source, "dumb-42/42.json" to simple(1))
            val repository = BackupRepository(context, mockk(), mockk(), mockk(), mockk(), ConditionImageWrites(), Dispatchers.IO)
            val plan = repository.prepareScenarioImport(Uri.fromFile(source))
            try {
                assertTrue(plan.source.isFile)
                repository.releasePreparedImport(plan).join()
                assertFalse(plan.directory.exists())
                assertTrue(source.isFile)
            } finally {
                plan.close()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun firstBackupUseReclaimsOnlyAbandonedBackupCacheFiles() = runTest {
        val directory = Files.createTempDirectory("backup-cache-restart").toFile()
        try {
            val cache = directory.resolve("cache").apply { mkdir() }
            val appContext = ApplicationProvider.getApplicationContext<Context>()
            val context = object : ContextWrapper(appContext) {
                override fun getCacheDir(): File = cache
            }
            val abandonedReview = cache.resolve("backup-review-cc3e9cbb-8f50-48cb-812a-6f34eb128a62").apply { mkdir() }
            abandonedReview.resolve("source.zip").writeText("interrupted import")
            val abandonedExport = cache.resolve("backup-export-7641729384.zip").apply { writeText("interrupted export") }
            val unrelated = cache.resolve("backup-export-not-a-staged-archive.zip").apply { writeText("other cache contents") }
            val source = directory.resolve("source.zip")
            zip(source, "dumb-42/42.json" to simple(1))

            val repository = BackupRepository(context, mockk(), mockk(), mockk(), mockk(), ConditionImageWrites(), Dispatchers.IO)
            repository.prepareScenarioImport(Uri.fromFile(source)).use { first ->
                assertFalse(abandonedReview.exists())
                assertFalse(abandonedExport.exists())
                assertEquals("other cache contents", unrelated.readText())

                repository.prepareScenarioImport(Uri.fromFile(source)).use { second ->
                    assertTrue(first.source.isFile)
                    assertTrue(second.source.isFile)
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun androidSmokeFixtureRestoresTheSourceToggleAndItsReplacementTarget() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory("backup-android-smoke").toFile()
        try {
            val archive = directory.resolve("smoke-toggle-repair.macrion.zip")
            val paths = listOf(
                "macrion-manifest.macrion.json", "42/42.macrion.json", "43/43.macrion.json", "dumb-44/44.macrion.json",
            )
            val entries = paths.map { path ->
                path to checkNotNull(javaClass.getResource("/smoke-toggle-repair/$path")).readText()
            }
            zip(archive, *entries.toTypedArray())

            BackupImportPreparer(directory, context.contentResolver).prepare(Uri.fromFile(archive)).use { plan ->
                assertFalse(plan.issues.toString(), plan.requiresReview)
                assertEquals(3, plan.recoverableCount)

                val files = directory.resolve("files").apply { mkdir() }
                val restorer = BackupArchiveRestorer(files, ConditionImageWrites()) { fail("The fixture has no images") }
                var verified = false
                restorer.restore(
                    plan, Point(1080, 1920), BackupRestoreCallbacks(
                        onProgressChanged = {},
                        onError = { fail("Could not restore the smoke fixture: $it") },
                        onVerified = { scenarios ->
                            val simple = scenarios.simpleScenarios
                            val smart = scenarios.smartScenarios
                            assertEquals(0, scenarios.failureCount)
                            assertEquals("Smoke Simple Wait", simple.single().scenario.name)
                            assertEquals(2000L, simple.single().dumbActions.single().pauseDuration)
                            val source = smart.single { it.scenario.name == "Smoke Toggle Source" }
                            val targets = source.events.associate { it.event.id to it.event.name }
                            val toggle = source.events.single { it.event.name == "Source toggles" }.actions.single()
                            assertEquals(ActionType.TOGGLE_EVENT, toggle.action.type)
                            assertEquals("Source target", targets[toggle.eventsToggle.single().toggleEventId])
                            val destination = smart.single { it.scenario.name == "Smoke Toggle Destination" }
                            assertEquals("Destination target", destination.events.single().event.name)
                            verified = true
                        },
                    ),
                )
                assertTrue(verified)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun failedScenarioCopyRollsBackEvenIfRepositoryAlreadyInsertedItsParent() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory("backup-rollback").toFile()
        val database = Room.inMemoryDatabaseBuilder(context, DumbDatabase::class.java).allowMainThreadQueries().build()
        val dumbRepository = mockk<IDumbRepository>()
        coEvery { dumbRepository.addDumbScenarioCopy(any()) } coAnswers {
            val scenario = firstArg<io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioWithActions>()
            database.dumbScenarioDao().addDumbScenario(scenario.scenario)
            null
        }
        try {
            val source = directory.resolve("source.zip")
            zip(source, "dumb-42/42.json" to simple(1))
            val repository = BackupRepository(context, database, dumbRepository, mockk(), mockk(), ConditionImageWrites(), Dispatchers.IO)
            val plan = repository.prepareScenarioImport(Uri.fromFile(source))
            try {
                val completed = repository.restorePreparedScenarioBackup(plan, Point(1080, 1920)).toList().filterIsInstance<Backup.Completed>().single()
                assertEquals(0, completed.successCount)
                assertEquals(1, completed.failureCount)
                database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM dumb_scenario_table").use { cursor ->
                    cursor.moveToFirst(); assertEquals(0, cursor.getInt(0))
                }
            } finally { plan.close() }
        } finally { database.close(); directory.deleteRecursively() }
    }

    private fun smartScenario(vararg imagePaths: String) = CompleteScenario(
        scenario = ScenarioEntity(1, "Fixture", 600, 0.0, false),
        counters = emptyList(),
        events = listOf(CompleteEventEntity(
            event = EventEntity(1, 1, "Event", 1, 0, true, EventType.IMAGE_EVENT),
            conditions = imagePaths.mapIndexed { index, path ->
                ConditionEntity(
                    id = index + 1L, eventId = 1, name = "Image ${index + 1}",
                    type = ConditionType.ON_IMAGE_DETECTED, priority = index, path = path,
                    shouldBeDetected = true, threshold = 4, detectionType = 1,
                    areaLeft = 0, areaTop = 0, areaRight = 20, areaBottom = 20,
                )
            },
            actions = listOf(CompleteActionEntity(
                action = ActionEntity(id = 1, eventId = 1, name = "Wait", type = ActionType.PAUSE, pauseDuration = 200),
                intentExtras = emptyList(), eventsToggle = emptyList(),
            )),
        )),
    )

    private fun simple(version: Int) = """{"version":$version,"screenWidth":1080,"screenHeight":1920,"dumbScenario":{"scenario":{"id":42,"name":"Fixture","repeatCount":1,"isRepeatInfinite":false,"maxDurationMin":1,"isDurationInfinite":true,"randomize":false},"dumbActions":[{"id":1,"dumbScenarioId":42,"name":"Pause","type":"PAUSE","pauseDuration":100}],"stats":null}}"""
    private fun zip(file: File, vararg entries: Pair<String, String>) = ZipOutputStream(file.outputStream()).use { zip ->
        entries.forEach { (name, contents) -> zip.putNextEntry(ZipEntry(name)); zip.write(contents.toByteArray()); zip.closeEntry() }
    }
}
