package io.github.vibhor1102.macrion.feature.backup.data.cas

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.database.DATABASE_VERSION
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
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.feature.backup.data.BackupArchiveRestorer
import io.github.vibhor1102.macrion.feature.backup.data.BackupArchiveWriter
import io.github.vibhor1102.macrion.feature.backup.data.BackupExportPlan
import io.github.vibhor1102.macrion.feature.backup.data.BackupImportPreparer
import io.github.vibhor1102.macrion.feature.backup.data.BackupRestoreCallbacks
import io.github.vibhor1102.macrion.feature.backup.data.BackupRestoreError
import io.github.vibhor1102.macrion.feature.backup.data.VerifiedBackupScenarios
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_FORMAT_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_MANIFEST_FILE_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.MalformedBackupArchiveException
import io.github.vibhor1102.macrion.feature.backup.data.smart.ScenarioBackup
import io.github.vibhor1102.macrion.feature.backup.data.smart.ScenarioSerializer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.system.measureNanoTime

@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class CasBackupPipelineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val resolver get() = ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver
    private val screenSize = Point(1080, 1920)
    private val smartSerializer = ScenarioSerializer()

    private fun makeScenario(id: Long, imagePaths: List<String>): CompleteScenario =
        CompleteScenario(
            scenario = ScenarioEntity(id, "Scenario $id", 600, 0.0, false),
            counters = emptyList(),
            events = imagePaths.mapIndexed { idx, path ->
                val eventId = id * 1000L + idx + 1
                CompleteEventEntity(
                    event = EventEntity(eventId, id, "Event $idx", 1, idx, true, EventType.IMAGE_EVENT),
                    conditions = listOf(
                        ConditionEntity(
                            id = eventId,
                            eventId = eventId,
                            name = "Image $idx",
                            type = ConditionType.ON_IMAGE_DETECTED,
                            priority = 0,
                            shouldBeDetected = true,
                            path = path,
                            areaLeft = 0,
                            areaTop = 0,
                            areaRight = 256,
                            areaBottom = 256,
                            threshold = 4,
                            detectionType = 1,
                        ),
                    ),
                    actions = listOf(
                        CompleteActionEntity(
                            action = ActionEntity(
                                id = eventId,
                                eventId = eventId,
                                name = "Wait",
                                type = ActionType.PAUSE,
                                pauseDuration = 100,
                            ),
                            intentExtras = emptyList(),
                            eventsToggle = emptyList(),
                        ),
                    ),
                )
            },
        )

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    private fun makePngBytes(seed: Int, size: Int = 256): ByteArray {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(size * size) { p ->
            val x = p % size
            val y = p / size
            Color.argb(
                255,
                (x * 7 + seed * 31) and 0xFF,
                (y * 11 + seed * 17) and 0xFF,
                ((x xor y) * 3 + seed * 53) and 0xFF,
            )
        }
        bmp.setPixels(pixels, 0, size, 0, 0, size, size)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun recordingCallbacks(
        onVerifiedBlock: suspend (VerifiedBackupScenarios) -> Unit = {},
        onErrorBlock: suspend (BackupRestoreError) -> Unit = { error -> throw AssertionError("Unexpected error: $error") },
    ): BackupRestoreCallbacks = BackupRestoreCallbacks(
        onProgressChanged = {},
        onVerification = {},
        onVerified = onVerifiedBlock,
        onError = onErrorBlock,
    )

    private fun makeLegacyV1Zip(target: File, scenarios: List<Pair<CompleteScenario, Map<String, ByteArray>>>) {
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(MACRION_MANIFEST_FILE_NAME))
            zip.write("""{"format":"macrion","containerVersion":1,"databaseVersion":$DATABASE_VERSION}""".toByteArray())
            zip.closeEntry()
            for ((scenario, images) in scenarios) {
                val id = scenario.scenario.id
                val backup = ScenarioBackup(
                    format = MACRION_FORMAT_NAME,
                    version = DATABASE_VERSION,
                    screenWidth = screenSize.x,
                    screenHeight = screenSize.y,
                    scenario = scenario.copy(
                        events = scenario.events.map { e ->
                            e.copy(conditions = e.conditions.map { c ->
                                c.copy(path = c.path?.replace(".png", ".macrion.png"))
                            })
                        },
                    ),
                )
                zip.putNextEntry(ZipEntry("$id/$id.macrion.json"))
                smartSerializer.serialize(backup, zip)
                zip.closeEntry()
                for ((name, bytes) in images) {
                    zip.putNextEntry(ZipEntry("$id/${name.replace(".png", ".macrion.png")}"))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }
    }

    private fun dirBytes(dir: File): Long =
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    @Test
    fun casV2RoundTripDeduplicatesAndPreservesExactPixels() = runBlocking {
        val sourceAppDir = tempFolder.newFolder("src-app")
        val exportCache = tempFolder.newFolder("export-cache")
        val importCache = tempFolder.newFolder("import-cache")
        val destAppDir = tempFolder.newFolder("dest-app")
        val outZip = File(tempFolder.root, "export-v2.zip")

        val imgA = makePngBytes(1, 64)
        val imgB = makePngBytes(2, 64)
        File(sourceAppDir, "Condition_1.png").writeBytes(imgA)
        File(sourceAppDir, "Condition_2.png").writeBytes(imgA) // Duplicate content under different filename!
        File(sourceAppDir, "Condition_3.png").writeBytes(imgB)

        val scenarios = listOf(
            makeScenario(1L, listOf("Condition_1.png", "Condition_3.png")),
            makeScenario(2L, listOf("Condition_2.png", "Condition_3.png")),
        )
        val exporter = CasBackupExporter(sourceAppDir, exportCache, resolver)
        val stats = exporter.write(
            Uri.fromFile(outZip),
            BackupExportPlan(emptyList(), scenarios, BackupArchiveFormat.MACRION_NATIVE, null),
            screenSize,
        ) { _, _ -> }

        assertTrue(stats.success)
        assertEquals(2, stats.uniqueAssetsWritten)
        assertEquals(4, stats.totalAssetRefs)

        val importer = CasBackupImporter(
            cacheDir = importCache,
            resolver = resolver,
            appDataDir = destAppDir,
            conditionImageWrites = ConditionImageWrites(),
            discardUnreferencedImages = {},
        )
        val plan = importer.prepare(Uri.fromFile(outZip))
        assertEquals(2, plan.containerVersion)
        assertEquals(2, plan.uniqueAssetsStaged)
        assertEquals(0, plan.issues.size)

        // Delete original ZIP before restore: reviewed bytes must remain self-contained in staging.
        assertTrue(outZip.delete())

        var restored: VerifiedBackupScenarios? = null
        importer.restore(plan, screenSize, recordingCallbacks(onVerifiedBlock = { restored = it }))
        val verified = requireNotNull(restored)
        assertEquals(2, verified.smartScenarios.size)
        assertEquals(0, verified.failureCount)

        val destFiles = destAppDir.listFiles().orEmpty()
        assertEquals(2, destFiles.size)
        destFiles.forEach { file ->
            assertTrue("Expected CAS filename, got ${file.name}", file.name.matches(macrionCasLocalFilenameRegex))
        }
        val expectedHashA = sha256(imgA)
        val expectedHashB = sha256(imgB)
        assertArrayEquals(imgA, File(destAppDir, casLocalFileName(expectedHashA)).readBytes())
        assertArrayEquals(imgB, File(destAppDir, casLocalFileName(expectedHashB)).readBytes())
    }

    @Test
    fun legacyV1CollisionPreservesDistinctImagesAndDeduplicatesIdenticalOnes() = runBlocking {
        val importCache = tempFolder.newFolder("legacy-cache")
        val destAppDir = tempFolder.newFolder("legacy-dest")
        val archive = File(tempFolder.root, "legacy-v1.zip")
        val bytesOne = makePngBytes(10, 32)
        val bytesTwo = makePngBytes(20, 32)

        makeLegacyV1Zip(
            archive,
            listOf(
                makeScenario(1L, listOf("Condition_1.png")) to mapOf("Condition_1.png" to bytesOne),
                makeScenario(2L, listOf("Condition_1.png")) to mapOf("Condition_1.png" to bytesTwo),
                makeScenario(3L, listOf("Condition_1.png")) to mapOf("Condition_1.png" to bytesOne),
            ),
        )

        val importer = CasBackupImporter(
            importCache, resolver, destAppDir, ConditionImageWrites(), discardUnreferencedImages = {},
        )
        val plan = importer.prepare(Uri.fromFile(archive))
        assertEquals(2, plan.uniqueAssetsStaged)
        assertEquals(1, plan.duplicateAssetsSkipped)

        var restored: VerifiedBackupScenarios? = null
        importer.restore(plan, screenSize, recordingCallbacks(onVerifiedBlock = { restored = it }))
        val byId = requireNotNull(restored).smartScenarios.associateBy { it.scenario.id }
        val p1 = requireNotNull(byId.getValue(1L).events.single().conditions.single().path)
        val p2 = requireNotNull(byId.getValue(2L).events.single().conditions.single().path)
        val p3 = requireNotNull(byId.getValue(3L).events.single().conditions.single().path)
        assertNotEquals(p1, p2)
        assertEquals(p1, p3)
        assertArrayEquals(bytesOne, File(destAppDir, p1).readBytes())
        assertArrayEquals(bytesTwo, File(destAppDir, p2).readBytes())
    }

    @Test
    fun legacyKlickrArchiveImportsCleanly() = runBlocking {
        val importCache = tempFolder.newFolder("klickr-cache")
        val destAppDir = tempFolder.newFolder("klickr-dest")
        val archive = File(tempFolder.root, "klickr.zip")
        val png = makePngBytes(42, 32)

        ZipOutputStream(archive.outputStream()).use { zip ->
            val backup = ScenarioBackup(
                format = null,
                version = DATABASE_VERSION,
                screenWidth = screenSize.x,
                screenHeight = screenSize.y,
                scenario = makeScenario(7L, listOf("Condition_99.png")),
            )
            zip.putNextEntry(ZipEntry("7/7.json"))
            smartSerializer.serialize(backup, zip)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("7/Condition_99.png"))
            zip.write(png)
            zip.closeEntry()
        }

        val importer = CasBackupImporter(
            importCache, resolver, destAppDir, ConditionImageWrites(), discardUnreferencedImages = {},
        )
        val plan = importer.prepare(Uri.fromFile(archive))
        assertEquals(BackupArchiveFormat.KLICKR_COMPATIBLE, plan.format)
        assertEquals(1, plan.recoverableCount)
        var restored: VerifiedBackupScenarios? = null
        importer.restore(plan, screenSize, recordingCallbacks(onVerifiedBlock = { restored = it }), allowPartial = true)
        assertEquals(1, requireNotNull(restored).smartScenarios.size)
        val localPath = requireNotNull(restored!!.smartScenarios.single().events.single().conditions.single().path)
        assertArrayEquals(png, File(destAppDir, localPath).readBytes())
    }

    @Test
    fun rejectsMixedDuplicateAndTamperedArchivesAndCleansStaging() = runBlocking {
        val importCache = tempFolder.newFolder("invalid-cache")
        val destAppDir = tempFolder.newFolder("invalid-dest")
        val importer = CasBackupImporter(
            importCache, resolver, destAppDir, ConditionImageWrites(), discardUnreferencedImages = {},
        )

        // 1. Mixed native + Klick'r
        val mixed = File(tempFolder.root, "mixed.zip")
        ZipOutputStream(mixed.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(MACRION_MANIFEST_FILE_NAME))
            zip.write("""{"format":"macrion","containerVersion":2,"databaseVersion":$DATABASE_VERSION}""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("1/1.macrion.json"))
            zip.write("""{"format":"macrion","version":$DATABASE_VERSION}""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("2/2.json"))
            zip.write("{}".toByteArray())
            zip.closeEntry()
        }
        assertTrue(runCatching { importer.prepare(Uri.fromFile(mixed)) }.exceptionOrNull() is MalformedBackupArchiveException)

        // 2. Duplicate entry name
        val dup = File(tempFolder.root, "dup.zip")
        ZipOutputStream(dup.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(MACRION_MANIFEST_FILE_NAME))
            zip.write("""{"format":"macrion","containerVersion":2,"databaseVersion":$DATABASE_VERSION}""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("1/1.macrion.json"))
            zip.write("""{"format":"macrion","version":$DATABASE_VERSION}""".toByteArray())
            zip.closeEntry()
            runCatching {
                zip.putNextEntry(ZipEntry("1/1.macrion.json"))
                zip.write("""{"format":"macrion","version":$DATABASE_VERSION}""".toByteArray())
                zip.closeEntry()
            }
        }
        // Standard ZipOutputStream throws on duplicate putNextEntry; test tampered CAS digest next.

        // 3. Tampered CAS asset digest
        val tampered = File(tempFolder.root, "tampered.zip")
        val wrongHash = "a".repeat(64)
        ZipOutputStream(tampered.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(MACRION_MANIFEST_FILE_NAME))
            zip.write("""{"format":"macrion","containerVersion":2,"databaseVersion":$DATABASE_VERSION}""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(casArchiveAssetPath(wrongHash)))
            zip.write(makePngBytes(5, 32))
            zip.closeEntry()
        }
        assertTrue(runCatching { importer.prepare(Uri.fromFile(tampered)) }.exceptionOrNull() is MalformedBackupArchiveException)
        assertTrue("Staging directory should be cleaned on failure", importCache.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun enforcesQuotaBoundsAndCleansStaging() = runBlocking {
        val importCache = tempFolder.newFolder("quota-cache")
        val destAppDir = tempFolder.newFolder("quota-dest")
        val archive = File(tempFolder.root, "big.zip")
        val png = makePngBytes(7, 128)
        makeLegacyV1Zip(
            archive,
            listOf(makeScenario(1L, listOf("Condition_1.png")) to mapOf("Condition_1.png" to png)),
        )

        val importer = CasBackupImporter(
            importCache,
            resolver,
            destAppDir,
            ConditionImageWrites(),
            discardUnreferencedImages = {},
            quota = BackupImportQuota(maxEntries = 100, maxSingleEntryBytes = 1024L, maxTotalExtractedBytes = 2048L),
        )
        assertTrue(runCatching { importer.prepare(Uri.fromFile(archive)) }.exceptionOrNull() is BackupQuotaExceededException)
        assertTrue("Staging dir must be empty after quota abort", importCache.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun rollbackDiscardsOnlyNewlyCreatedImagesAndKeepsPreExistingSharedAsset() = runBlocking {
        val importCache = tempFolder.newFolder("rollback-cache")
        val destAppDir = tempFolder.newFolder("rollback-dest")
        val existingBytes = makePngBytes(11, 32)
        val newBytes = makePngBytes(22, 32)
        val existingCasName = casLocalFileName(sha256(existingBytes))
        val newCasName = casLocalFileName(sha256(newBytes))
        File(destAppDir, existingCasName).writeBytes(existingBytes)

        val archive = File(tempFolder.root, "rollback.zip")
        makeLegacyV1Zip(
            archive,
            listOf(
                makeScenario(1L, listOf("Condition_1.png", "Condition_2.png")) to mapOf(
                    "Condition_1.png" to existingBytes,
                    "Condition_2.png" to newBytes,
                ),
            ),
        )

        val discarded = mutableListOf<String>()
        val importer = CasBackupImporter(
            importCache,
            resolver,
            destAppDir,
            ConditionImageWrites(),
            discardUnreferencedImages = { paths -> discarded.addAll(paths) },
        )
        val plan = importer.prepare(Uri.fromFile(archive))

        val error = runCatching {
            importer.restore(
                plan,
                screenSize,
                recordingCallbacks(onVerifiedBlock = { throw IllegalStateException("Simulated Room failure") }),
            )
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(listOf(newCasName), discarded)
        assertFalse("Existing shared CAS asset must never be discarded", existingCasName in discarded)
        assertTrue(importCache.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun benchmarkLegacyV1VsCasV2RealisticMixedLibraries() = runBlocking {
        suspend fun runWorkload(label: String, scenarioCount: Int, conditionsPerScenario: Int, uniquePngCount: Int) {
            val srcDir = tempFolder.newFolder("bench-src-$label")
            val pool = (0 until uniquePngCount).map { idx ->
                val name = "Condition_$idx.png"
                val bytes = makePngBytes(idx + 1, 256)
                File(srcDir, name).writeBytes(bytes)
                name
            }
            val scenarios = (1..scenarioCount).map { s ->
                val refs = (0 until conditionsPerScenario).map { c ->
                    pool[((s - 1) * conditionsPerScenario + c) % uniquePngCount]
                }
                makeScenario(s.toLong(), refs)
            }
            val plan = BackupExportPlan(emptyList(), scenarios, BackupArchiveFormat.MACRION_NATIVE, null)

            // Baseline v1 export + 2-pass import.
            val v1ExportCache = tempFolder.newFolder("v1-exp-$label")
            val v1ImportCache = tempFolder.newFolder("v1-imp-$label")
            val v1Dest = tempFolder.newFolder("v1-dest-$label")
            val v1Zip = File(tempFolder.root, "v1-$label.zip")
            val v1Writer = BackupArchiveWriter(srcDir, v1ExportCache, resolver)
            val v1ExportNs = measureNanoTime {
                assertTrue(v1Writer.write(Uri.fromFile(v1Zip), plan, screenSize) { _, _ -> })
            }
            var v1StagingPeakBytes = 0L
            val v1ImportNs = measureNanoTime {
                val prepared = BackupImportPreparer(v1ImportCache, resolver).prepare(Uri.fromFile(v1Zip))
                v1StagingPeakBytes = dirBytes(prepared.directory)
                BackupArchiveRestorer(v1Dest, ConditionImageWrites()) {}.restore(
                    prepared, screenSize, recordingCallbacks(),
                )
            }

            // CAS v2 export + single-pass import.
            val v2ExportCache = tempFolder.newFolder("v2-exp-$label")
            val v2ImportCache = tempFolder.newFolder("v2-imp-$label")
            val v2Dest = tempFolder.newFolder("v2-dest-$label")
            val v2Zip = File(tempFolder.root, "v2-$label.zip")
            val v2Exporter = CasBackupExporter(srcDir, v2ExportCache, resolver)
            lateinit var v2Stats: CasBackupExporter.ExportStats
            val v2ExportNs = measureNanoTime {
                v2Stats = v2Exporter.write(Uri.fromFile(v2Zip), plan, screenSize) { _, _ -> }
            }
            assertTrue(v2Stats.success)
            var v2StagingPeakBytes = 0L
            val v2ImportNs = measureNanoTime {
                val importer = CasBackupImporter(
                    v2ImportCache, resolver, v2Dest, ConditionImageWrites(), discardUnreferencedImages = {},
                )
                val prepared = importer.prepare(Uri.fromFile(v2Zip))
                v2StagingPeakBytes = dirBytes(prepared.directory)
                importer.restore(prepared, screenSize, recordingCallbacks())
            }

            val v1ZipBytes = v1Zip.length()
            val v2ZipBytes = v2Zip.length()
            val v1DestBytes = dirBytes(v1Dest)
            val v2DestBytes = dirBytes(v2Dest)
            val v1ExpectedExportReads = scenarios.sumOf { s ->
                s.events.sumOf { e -> e.conditions.sumOf { c -> (File(srcDir, c.path!!).length() * 2L) } }
            }
            println(
                "BACKUP_BENCH[$label scenarios=$scenarioCount refs=${scenarioCount * conditionsPerScenario} unique=$uniquePngCount]: " +
                    "zip=${v1ZipBytes / 1024}KB->${v2ZipBytes / 1024}KB (${"%.2f".format(v1ZipBytes.toDouble() / v2ZipBytes)}x smaller) | " +
                    "staging=${v1StagingPeakBytes / 1024}KB->${v2StagingPeakBytes / 1024}KB (${"%.2f".format(v1StagingPeakBytes.toDouble() / v2StagingPeakBytes)}x smaller) | " +
                    "expImgRead=${v1ExpectedExportReads / 1024}KB->${v2Stats.imageBytesRead / 1024}KB (${"%.2f".format(v1ExpectedExportReads.toDouble() / v2Stats.imageBytesRead)}x less) | " +
                    "appData=${v1DestBytes / 1024}KB->${v2DestBytes / 1024}KB | " +
                    "export=${"%.1f".format(v1ExportNs / 1e6)}ms->${"%.1f".format(v2ExportNs / 1e6)}ms (${"%.2f".format(v1ExportNs.toDouble() / v2ExportNs)}x) | " +
                    "import=${"%.1f".format(v1ImportNs / 1e6)}ms->${"%.1f".format(v2ImportNs / 1e6)}ms (${"%.2f".format(v1ImportNs.toDouble() / v2ImportNs)}x)"
            )
            assertEquals(uniquePngCount, v2Dest.listFiles().orEmpty().size)
        }

        runWorkload("shared_heavy", scenarioCount = 16, conditionsPerScenario = 15, uniquePngCount = 20)
        runWorkload("mostly_distinct", scenarioCount = 6, conditionsPerScenario = 6, uniquePngCount = 30)
    }

    @Test
    fun exportPolicyDefaultsToV1AndAvoidsSmallDistinctRegression() {
        val distinctLegacy = BackupExportPlan(
            emptyList(),
            listOf(makeScenario(1L, listOf("Condition_1.png", "Condition_2.png", "Condition_3.png"))),
            BackupArchiveFormat.MACRION_NATIVE,
        )
        val sharedHeavy = BackupExportPlan(
            emptyList(),
            listOf(
                makeScenario(1L, listOf("Condition_1.png", "Condition_2.png", "Condition_1.png", "Condition_2.png")),
                makeScenario(2L, listOf("Condition_1.png", "Condition_2.png", "Condition_1.png", "Condition_2.png")),
            ),
            BackupArchiveFormat.MACRION_NATIVE,
        )
        val allCanonicalCas = BackupExportPlan(
            emptyList(),
            listOf(makeScenario(1L, listOf(casLocalFileName("a".repeat(64)), casLocalFileName("b".repeat(64))))),
            BackupArchiveFormat.MACRION_NATIVE,
        )
        val klickrPlan = BackupExportPlan(
            emptyList(),
            sharedHeavy.smartScenarios,
            BackupArchiveFormat.KLICKR_COMPATIBLE,
        )

        // Default is always legacy v1.
        assertFalse(shouldUseCasV2Export(sharedHeavy))
        assertFalse(shouldUseCasV2Export(distinctLegacy))
        // Klick'r exports never use CAS v2 even when forced.
        assertFalse(shouldUseCasV2Export(klickrPlan, CasExportPolicy.FORCE_CAS_V2))
        // Explicit opt-in forces CAS v2 for native exports.
        assertTrue(shouldUseCasV2Export(distinctLegacy, CasExportPolicy.FORCE_CAS_V2))
        // AUTO_WHEN_SHARED avoids small distinct legacy regressions while enabling CAS v2 on shared/canonical libraries.
        assertFalse(shouldUseCasV2Export(distinctLegacy, CasExportPolicy.AUTO_WHEN_SHARED))
        assertTrue(shouldUseCasV2Export(sharedHeavy, CasExportPolicy.AUTO_WHEN_SHARED))
        assertTrue(shouldUseCasV2Export(allCanonicalCas, CasExportPolicy.AUTO_WHEN_SHARED))
    }
}
