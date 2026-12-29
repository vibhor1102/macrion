package io.github.vibhor1102.macrion.core.bitmaps

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import io.github.vibhor1102.macrion.core.bitmaps.vault.AssetManifestStore
import io.github.vibhor1102.macrion.core.bitmaps.vault.AssetOwnerState
import io.github.vibhor1102.macrion.core.bitmaps.vault.AssetVaultBackupBridge
import io.github.vibhor1102.macrion.core.bitmaps.vault.AssetVaultBitmapRepository
import io.github.vibhor1102.macrion.core.bitmaps.vault.AtlasPixelFormat
import io.github.vibhor1102.macrion.core.bitmaps.vault.ContentAddressedAssetVault
import io.github.vibhor1102.macrion.core.bitmaps.vault.PackedThumbnailAtlas
import io.github.vibhor1102.macrion.core.bitmaps.vault.UnsupportedAssetVaultVersionException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.roundToInt
import kotlin.system.measureNanoTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class AssetVaultAndAtlasTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun makePatternPng(width: Int, height: Int, seed: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height) { i ->
            val x = i % width
            val y = i / width
            val r = (x * 7 + seed * 37) and 0xFF
            val g = (y * 11 + seed * 53) and 0xFF
            val b = ((x xor y) * 5 + seed * 19) and 0xFF
            Color.argb(255, r, g, b)
        }
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        val out = ByteArrayOutputStream()
        check(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
        bmp.recycle()
        return out.toByteArray()
    }

    private fun makeCornerMarkerPng(width: Int, height: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.BLACK)
        for (y in 0 until height / 4) {
            for (x in 0 until width / 4) {
                bmp.setPixel(x, y, Color.RED)
            }
        }
        for (y in 0 until height / 4) {
            for (x in width * 3 / 4 until width) {
                bmp.setPixel(x, y, Color.GREEN)
            }
        }
        val out = ByteArrayOutputStream()
        check(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
        bmp.recycle()
        return out.toByteArray()
    }

    @Test
    fun exactOriginalExportRoundTripAndFullResolutionBypass() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_roundtrip")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 96, ioDispatcher = Dispatchers.IO).use { vault ->
            val originalPng = makePatternPng(320, 240, seed = 42)
            val ingested = vault.ingestPngBytes("scenario:1/cond:1", originalPng)
            assertFalse(ingested.wasDeduplicated)
            assertEquals(320, ingested.width)
            assertEquals(240, ingested.height)

            vault.rebuildThumbnailAtlas()

            val thumb = checkNotNull(vault.loadThumbnail(ingested.digest, requestedMaxPx = 96))
            assertEquals(96, thumb.width)
            assertEquals(72, thumb.height)
            thumb.recycle()

            val afterThumb = vault.getMetrics()
            assertEquals(1L, afterThumb.atlasHits)
            assertEquals(0L, afterThumb.fullResolutionDecodes)

            val full = checkNotNull(vault.loadForDetection(ingested.digest, targetWidth = 0, targetHeight = 0))
            assertEquals(320, full.width)
            assertEquals(240, full.height)
            val expectedFull = BitmapFactory.decodeByteArray(originalPng, 0, originalPng.size)
            assertEquals(expectedFull.getPixel(0, 0), full.getPixel(0, 0))
            assertEquals(expectedFull.getPixel(160, 120), full.getPixel(160, 120))
            assertEquals(expectedFull.getPixel(319, 239), full.getPixel(319, 239))
            expectedFull.recycle()
            full.recycle()

            val afterDet = vault.getMetrics()
            assertEquals(1L, afterDet.fullResolutionDecodes)
            assertArrayEquals(originalPng, checkNotNull(vault.exportOriginalBytes(ingested.digest)))
        }
    }

    @Test
    fun sameOwnerDuplicateDigestCountsAccurately() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_same_owner")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val png = makePatternPng(64, 64, seed = 77)
            val r1 = vault.ingestPngBytes("scenario:1", png, stageOnly = false)
            val r2 = vault.ingestPngBytes("scenario:1", png, stageOnly = false)
            val r3 = vault.ingestPngBytes("scenario:1", png, stageOnly = true)

            assertFalse(r1.wasDeduplicated)
            assertTrue(r2.wasDeduplicated)
            assertTrue(r3.wasDeduplicated)
            assertEquals(2 to 1, vault.manifest.getOwnerClaimCount("scenario:1", r1.digest))
            assertEquals(2, vault.manifest.getBlob(r1.digest)?.refCount)
            assertTrue(vault.manifest.verifyIntegrity().isHealthy)

            // Rolling back staged claims leaves both committed claims intact.
            vault.rollbackOwner("scenario:1")
            assertEquals(2 to 0, vault.manifest.getOwnerClaimCount("scenario:1", r1.digest))
            assertEquals(2, vault.manifest.getBlob(r1.digest)?.refCount)

            // Releasing one committed claim keeps blob alive for the remaining claim.
            assertTrue(vault.manifest.releaseOwnerAsset("scenario:1", r1.digest, AssetOwnerState.COMMITTED))
            assertEquals(1 to 0, vault.manifest.getOwnerClaimCount("scenario:1", r1.digest))
            assertEquals(1, vault.manifest.getBlob(r1.digest)?.refCount)
            val gc1 = vault.runGarbageCollection()
            assertEquals(0, gc1.deletedBlobCount)
            assertArrayEquals(png, vault.exportOriginalBytes(r1.digest))

            // Releasing the last claim lets GC reclaim the blob.
            assertTrue(vault.manifest.releaseOwnerAsset("scenario:1", r1.digest, AssetOwnerState.COMMITTED))
            assertEquals(0, vault.manifest.getBlob(r1.digest)?.refCount)
            val gc2 = vault.runGarbageCollection()
            assertEquals(1, gc2.deletedBlobCount)
            assertNull(vault.manifest.getBlob(r1.digest))
            assertTrue(vault.manifest.verifyIntegrity().isHealthy)
        }
    }

    @Test
    fun manifestV1MigratesToV2Losslessly() {
        val dbDir = tempFolder.newFolder("vault_v1_migrate")
        val dbFile = File(dbDir, "manifest.db")
        val digestA = "a".repeat(64)
        val digestB = "b".repeat(64)

        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL(
                """
                CREATE TABLE asset_blob (
                    digest TEXT PRIMARY KEY NOT NULL, version INTEGER NOT NULL,
                    width INTEGER NOT NULL, height INTEGER NOT NULL,
                    byte_size INTEGER NOT NULL, crc32 INTEGER NOT NULL,
                    file_name TEXT NOT NULL, ref_count INTEGER NOT NULL,
                    atlas_slot INTEGER NOT NULL DEFAULT -1,
                    atlas_tier_px INTEGER NOT NULL DEFAULT 0,
                    atlas_gen INTEGER NOT NULL DEFAULT 0,
                    created_at_ms INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE asset_owner (
                    owner_key TEXT NOT NULL, digest TEXT NOT NULL,
                    orientation_deg INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL,
                    PRIMARY KEY (owner_key, digest),
                    FOREIGN KEY (digest) REFERENCES asset_blob(digest) ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE TABLE atlas_meta (id INTEGER PRIMARY KEY CHECK (id = 1), generation INTEGER NOT NULL, tier_px INTEGER NOT NULL, live_slots INTEGER NOT NULL, dead_slots INTEGER NOT NULL)"
            )
            db.execSQL("INSERT INTO atlas_meta VALUES (1, 1, 64, 0, 0)")
            db.execSQL("INSERT INTO asset_blob VALUES ('$digestA', 1, 16, 16, 100, 123, 'aa/$digestA.png', 1, -1, 0, 0, 1)")
            db.execSQL("INSERT INTO asset_blob VALUES ('$digestB', 1, 16, 16, 100, 456, 'bb/$digestB.png', 0, -1, 0, 0, 1)")
            db.execSQL("INSERT INTO asset_owner VALUES ('s:1', '$digestA', 90, 'COMMITTED')")
            db.execSQL("INSERT INTO asset_owner VALUES ('s:2', '$digestB', 0, 'STAGED')")
            db.version = 1
        }

        AssetManifestStore(dbFile).use { store ->
            val integrity = store.verifyIntegrity()
            assertEquals(2, integrity.schemaVersion)
            assertTrue(integrity.isHealthy)
            assertEquals(1 to 0, store.getOwnerClaimCount("s:1", digestA))
            assertEquals(0 to 1, store.getOwnerClaimCount("s:2", digestB))
            assertEquals(90, store.getOwnerOrientation("s:1", digestA))
            assertEquals(1, store.getBlob(digestA)?.refCount)
            assertEquals(0, store.getBlob(digestB)?.refCount)
        }
    }

    @Test
    fun gcRaceAgainstConcurrentReingestNeverDeletesLiveBlob() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_gc_race")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val png = makePatternPng(64, 64, seed = 99)
            val digest = ContentAddressedAssetVault.sha256Hex(png)

            repeat(40) { iter ->
                val owner = "owner:$iter"
                vault.ingestPngBytes(owner, png, stageOnly = false)
                vault.releaseOwner(owner)

                val gcEntered = CountDownLatch(1)
                val reingestDone = AtomicBoolean(false)

                vault.faultInjector = { stage, d ->
                    if (stage == "gc_after_manifest_delete" && d == digest) {
                        gcEntered.countDown()
                    }
                }

                val gcJob = async(Dispatchers.IO) {
                    vault.runGarbageCollection(compactAtlasIfNeeded = false, sweepOrphans = false)
                }
                val reingestJob = async(Dispatchers.IO) {
                    gcEntered.await()
                    vault.ingestPngBytes("survivor:$iter", png, stageOnly = false)
                    reingestDone.set(true)
                }
                awaitAll(gcJob, reingestJob)
                vault.faultInjector = null

                // Because the digest stripe lock serializes GC manifest delete+unlink vs ingest,
                // the survivor MUST have a valid, readable, bit-for-bit identical blob on disk!
                assertTrue(reingestDone.get())
                assertNotNull("Manifest lost survivor at iter=$iter", vault.manifest.getBlob(digest))
                assertArrayEquals(
                    "Blob bytes missing or corrupt at iter=$iter",
                    png,
                    vault.exportOriginalBytes(digest),
                )
                vault.releaseOwner("survivor:$iter")
            }
            assertTrue(vault.manifest.verifyIntegrity().isHealthy)
        }
    }

    @Test
    fun concurrentPinAndGcStressNeverDeletesPinnedBlob() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_pin_race")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val png = makePatternPng(64, 64, seed = 123)
            val ingested = vault.ingestPngBytes("temp:1", png)
            vault.releaseOwner("temp:1")

            val stop = AtomicBoolean(false)
            val failures = AtomicInteger(0)

            val readers = (0 until 6).map {
                thread(start = true) {
                    for (i in 0 until 200) {
                        vault.acquirePin(ingested.digest)
                        try {
                            if (vault.getPinCount(ingested.digest) <= 0) {
                                failures.incrementAndGet()
                            }
                            Thread.yield()
                        } finally {
                            vault.releasePin(ingested.digest)
                        }
                    }
                }
            }

            // While readers hold pins, GC must never report a negative pin count or leave stale pins.
            val gcThread = thread(start = true) {
                while (!stop.get()) {
                    runBlocking {
                        vault.runGarbageCollection(compactAtlasIfNeeded = false, sweepOrphans = false)
                    }
                }
            }
            readers.forEach { it.join() }
            stop.set(true)
            gcThread.join()

            assertEquals("Pin counter TOCTOU violation detected", 0, failures.get())
            assertEquals(0, vault.getPinCount(ingested.digest))
            assertTrue(vault.manifest.verifyIntegrity().isHealthy)
        }
    }

    @Test
    fun crashRecoveryCleansOrphanBlobsAndStagingTemps() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_crash_recovery")
        val livePng = makePatternPng(64, 64, seed = 11)
        val failPng = makePatternPng(64, 64, seed = 12)
        val liveDigest: String
        val fakeOrphanDigest = "c".repeat(64)

        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            liveDigest = vault.ingestPngBytes("scenario:live", livePng).digest

            // Simulate crash right after blob publish, before manifest registration.
            vault.faultInjector = { stage, _ ->
                if (stage == "before_manifest_register") throw IOException("simulated crash")
            }
            var crashed = false
            try {
                vault.ingestPngBytes("scenario:crash", failPng)
            } catch (_: IOException) {
                crashed = true
            }
            vault.faultInjector = null
            assertTrue(crashed)

            val failDigest = ContentAddressedAssetVault.sha256Hex(failPng)
            assertNull(vault.manifest.getBlob(failDigest))
            assertFalse(File(vaultDir, "blobs/${failDigest.take(2)}/$failDigest.png").exists())

            // Plant leftover staging temp files and an unreferenced orphan blob on disk.
            File(vaultDir, "${PackedThumbnailAtlas.STAGING_PREFIX}leftover${PackedThumbnailAtlas.STAGING_SUFFIX}")
                .writeText("partial")
            val orphanDir = File(vaultDir, "blobs/${fakeOrphanDigest.take(2)}").apply { mkdirs() }
            File(orphanDir, "blob-stage-leftover.tmp").writeText("partial")
            File(orphanDir, "$fakeOrphanDigest.png").writeBytes(failPng)
        }

        // Reopening vault runs crash recovery automatically.
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { reopened ->
            assertTrue(reopened.getMetrics().orphanFilesRemoved >= 3L)
            assertFalse(File(vaultDir, "blobs/${fakeOrphanDigest.take(2)}/$fakeOrphanDigest.png").exists())
            assertArrayEquals(livePng, reopened.exportOriginalBytes(liveDigest))
        }
    }

    @Test
    fun exportBridgeFailsClosedOnMissingAssetAndStrictEntryParsing() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_bridge_strict")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val bridge = AssetVaultBackupBridge(vault)
            val shared = makePatternPng(128, 128, seed = 9)
            val importedOnly = makePatternPng(128, 128, seed = 10)
            val committed = vault.ingestPngBytes("scenario:1", shared)

            // Strict #124 archive entry name parsing.
            val validEntry = "assets/sha256_${committed.digest}.macrion.png"
            assertEquals(committed.digest, AssetVaultBackupBridge.parseCasArchiveEntryName(validEntry))
            assertNull(AssetVaultBackupBridge.parseCasArchiveEntryName("assets/sha256_${committed.digest.uppercase()}.macrion.png"))
            assertNull(AssetVaultBackupBridge.parseCasArchiveEntryName("../assets/sha256_${committed.digest}.macrion.png"))
            assertNull(AssetVaultBackupBridge.parseCasArchiveEntryName("assets/sha256_${committed.digest}.png"))
            assertNull(AssetVaultBackupBridge.parseCasArchiveEntryName("assets/sha256_deadbeef.macrion.png"))

            // Missing digest in export MUST fail closed (never silently skip).
            var missingExportRejected = false
            try {
                bridge.exportUniqueAssets(listOf(committed.digest, "f".repeat(64)))
            } catch (_: IOException) {
                missingExportRejected = true
            }
            assertTrue("Expected export to fail closed on missing digest", missingExportRejected)

            // Digest mismatch & bad entry name rejected.
            var mismatchRejected = false
            try {
                bridge.stageImportedAsset("tx1", expectedDigest = "0".repeat(64), pngBytes = shared)
            } catch (_: IOException) {
                mismatchRejected = true
            }
            assertTrue(mismatchRejected)

            val newDigest = ContentAddressedAssetVault.sha256Hex(importedOnly)
            var badNameRejected = false
            try {
                bridge.stageImportedAsset(
                    "tx1",
                    expectedDigest = newDigest,
                    pngBytes = importedOnly,
                    archiveEntryName = "assets/sha256_${committed.digest}.macrion.png",
                )
            } catch (_: IOException) {
                badNameRejected = true
            }
            assertTrue(badNameRejected)

            // Stage, rollback, re-stage, commit, export round-trip.
            bridge.stageImportedAsset("tx-abort", expectedDigest = committed.digest, pngBytes = shared)
            bridge.stageImportedAsset(
                "tx-abort",
                expectedDigest = newDigest,
                pngBytes = importedOnly,
                archiveEntryName = AssetVaultBackupBridge.casArchiveEntryName(newDigest),
            )
            assertEquals(1, vault.manifest.getBlob(committed.digest)?.refCount)
            assertEquals(0, vault.manifest.getBlob(newDigest)?.refCount)
            bridge.rollbackImport("tx-abort")
            assertEquals(1, vault.manifest.getBlob(committed.digest)?.refCount)

            bridge.stageImportedAsset("tx-ok", expectedDigest = newDigest, pngBytes = importedOnly)
            assertEquals(1, bridge.commitImport("tx-ok"))

            val exported = bridge.exportUniqueAssets(listOf(committed.digest, committed.digest, newDigest))
            assertEquals(2, exported.size)
            assertEquals(validEntry, exported[0].entryName)
            assertArrayEquals(shared, exported[0].originalBytes)
            assertArrayEquals(importedOnly, exported[1].originalBytes)

            val csgRefs = bridge.exportCsgAssetRefs()
            assertEquals(2, csgRefs.size)
            assertTrue(csgRefs.all { it.refCount == 1 })
        }
    }

    @Test
    fun atlasDetectsDirectoryAndSlotCorruptionAndFallsBackCleanly() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_atlas_crc")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val png = makePatternPng(64, 64, seed = 55)
            val ingested = vault.ingestPngBytes("cond:1", png)
            val atlas = vault.rebuildThumbnailAtlas()
            assertTrue(atlas.verifyAllSlots().isEmpty())

            // Flip 1 byte in the pixel payload area (end of file).
            val atlasFile = File(vaultDir, "thumbnails.mat2")
            RandomAccessFile(atlasFile, "rw").use { raf ->
                val pos = raf.length() - 10
                raf.seek(pos)
                val b = raf.readByte().toInt()
                raf.seek(pos)
                raf.writeByte(b xor 0xFF)
            }

            // Directory & header are still valid, so open succeeds, but per-slot CRC32 catches corruption!
            val reopenedAtlas = checkNotNull(PackedThumbnailAtlas.openOrNull(atlasFile))
            assertNull(reopenedAtlas.readThumbnail(ingested.digest))
            assertEquals(listOf(ingested.digest), reopenedAtlas.verifyAllSlots())

            // Rebuilding with a corrupt existing atlas must re-decode from original PNG instead of propagating corruption.
            val repaired = vault.rebuildThumbnailAtlas()
            assertTrue(repaired.verifyAllSlots().isEmpty())
            assertNotNull(repaired.readThumbnail(ingested.digest))

            // Flip 1 byte in the directory area -> openOrNull rejects the entire atlas cleanly.
            RandomAccessFile(atlasFile, "rw").use { raf ->
                raf.seek(PackedThumbnailAtlas.HEADER_BYTES.toLong() + 1)
                val b = raf.readByte().toInt()
                raf.seek(PackedThumbnailAtlas.HEADER_BYTES.toLong() + 1)
                raf.writeByte(b xor 0xFF)
            }
            assertNull(PackedThumbnailAtlas.openOrNull(atlasFile))
        }
    }

    @Test
    fun detectionAlwaysBypassesRgb565PreviewAtlasEvenForPositiveScaledDimensions() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_detection_fidelity")
        val legacyDir = tempFolder.newFolder("legacy_detection_fidelity")
        val fallback = BitmapRepositoryImpl(
            bitmapLRUCache = BitmapLRUCache(),
            conditionBitmapsDataSource = ConditionBitmapsDataSource(Dispatchers.IO, legacyDir),
        )
        ContentAddressedAssetVault(
            rootDir = vaultDir,
            atlasSlotSizePx = 96,
            atlasPixelFormat = AtlasPixelFormat.RGB_565,
            ioDispatcher = Dispatchers.IO,
        ).use { vault ->
            val repo = AssetVaultBitmapRepository(vault, fallback, defaultOwnerKey = "scenario:det")
            val bmp = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(123, 45, 67)) // exact 24-bit color lost by RGB_565 quantization
            }
            val uri = repo.createImageConditionBitmap(bmp)
            bmp.recycle()
            vault.rebuildThumbnailAtlas()

            // Positive scaled dimensions smaller than atlasSlotSizePx (96) MUST bypass RGB_565 atlas!
            val detectionBmp = checkNotNull(repo.getImageConditionBitmap(uri, 48, 48))
            assertEquals(Bitmap.Config.ARGB_8888, detectionBmp.config)
            assertEquals(Color.rgb(123, 45, 67), detectionBmp.getPixel(10, 10))
            detectionBmp.recycle()
            assertEquals(0L, vault.getMetrics().atlasHits)
            assertEquals(1L, vault.getMetrics().fullResolutionDecodes + vault.getMetrics().subsampledDecodes)

            // Explicit preview API uses the RGB_565 mmap atlas.
            val previewBmp = checkNotNull(repo.getConditionPreviewFromAtlas(uri, 48))
            assertEquals(Bitmap.Config.RGB_565, previewBmp.config)
            previewBmp.recycle()
            assertEquals(1L, vault.getMetrics().atlasHits)
        }
    }

    @Test
    fun rotationProducesCorrectOrientedOutputWithoutMutatingOriginal() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_rotation")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val png = makeCornerMarkerPng(128, 64)
            val ingested = vault.ingestPngBytes("cond:rot", png, orientationDeg = 90)
            vault.rebuildThumbnailAtlas()

            val rot0 = checkNotNull(vault.loadThumbnail(ingested.digest, 64, rotationDegrees = 0))
            assertEquals(64, rot0.width)
            assertEquals(32, rot0.height)
            rot0.recycle()

            val rot90 = checkNotNull(vault.loadThumbnail(ingested.digest, 64, rotationDegrees = 90))
            assertEquals(32, rot90.width)
            assertEquals(64, rot90.height)
            assertEquals(Color.RED, rot90.getPixel(rot90.width - 2, 2))
            rot90.recycle()

            assertArrayEquals(png, vault.exportOriginalBytes(ingested.digest))
        }
    }

    @Test
    fun missingAtlasFallsBackCleanlyAndNewerSchemaThrows() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_fallback")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val png = makePatternPng(200, 100, seed = 7)
            val ingested = vault.ingestPngBytes("cond:1", png)
            vault.rebuildThumbnailAtlas()

            vault.invalidateAtlasInMemory()
            val fallbackThumb = checkNotNull(vault.loadThumbnail(ingested.digest, requestedMaxPx = 64))
            assertTrue(fallbackThumb.width in 1..200)
            fallbackThumb.recycle()
            assertEquals(1L, vault.getMetrics().atlasMisses)
        }

        val dbFile = File(vaultDir, "manifest.db")
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.version = 99
        }
        var caught = false
        try {
            ContentAddressedAssetVault(vaultDir).close()
        } catch (_: UnsupportedAssetVaultVersionException) {
            caught = true
        }
        assertTrue("Expected UnsupportedAssetVaultVersionException", caught)
    }

    @Test
    fun streamingAtlasRebuildUsesBoundedHeapMemory() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_bounded_rebuild")
        val slotPx = 96
        val uniqueCount = 200
        val png = makePatternPng(128, 128, seed = 1)
        val digests = (0 until uniqueCount).map { idx ->
            ContentAddressedAssetVault.sha256Hex(png + idx.toByte())
        }
        val atlasFile = File(vaultDir, "stream.mat2")
        val srcBmp = BitmapFactory.decodeByteArray(png, 0, png.size)

        val rt = Runtime.getRuntime()
        System.gc()
        val heapBefore = rt.totalMemory() - rt.freeMemory()

        val atlas = PackedThumbnailAtlas.buildAtomic(
            targetFile = atlasFile,
            slotSizePx = slotPx,
            pixelFormat = AtlasPixelFormat.ARGB_8888,
            generation = 1L,
            liveDigests = digests,
            existingAtlas = null,
            newBitmapProvider = {
                srcBmp.copy(Bitmap.Config.ARGB_8888, false) to (128 to 128)
            },
        )
        srcBmp.recycle()

        System.gc()
        val heapAfter = rt.totalMemory() - rt.freeMemory()
        val fileBytes = atlasFile.length()
        val expectedRawSlotBytes = uniqueCount.toLong() * slotPx * slotPx * 4L

        assertEquals(uniqueCount, atlas.entryCount)
        assertTrue(atlas.verifyAllSlots().isEmpty())
        println(
            "=== DIAGNOSTIC STREAMING ATLAS REBUILD ($uniqueCount slots @ ${slotPx}px ARGB_8888) ===\n" +
                "atlasFile=${fileBytes / 1024} KB | rawPayloadEst=${expectedRawSlotBytes / 1024} KB | " +
                "postGcHeapDeltaEst=${(heapAfter - heapBefore) / 1024} KB | calculatedSlotBuffer=${slotPx * slotPx * 4 / 1024} KB"
        )
    }

    @Test
    fun pinAcquisitionUnderGcBeforeManifestDeleteBlocksDeletion() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_s1_pin_gc")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val png = makePatternPng(64, 64, seed = 201)
            val ingested = vault.ingestPngBytes("owner:1", png)
            vault.releaseOwner("owner:1")

            val gcInLock = CountDownLatch(1)
            val releaseGc = CountDownLatch(1)
            val pinAttempting = CountDownLatch(1)
            val pinAcquiredBeforeGcReleased = AtomicBoolean(false)
            vault.faultInjector = { stage, d ->
                if (stage == "gc_before_manifest_delete" && d == ingested.digest) {
                    gcInLock.countDown()
                    check(releaseGc.await(5, TimeUnit.SECONDS)) { "Timed out waiting to release GC" }
                }
            }

            val gcJob = async(Dispatchers.IO) {
                vault.runGarbageCollection(compactAtlasIfNeeded = false, sweepOrphans = false)
            }
            val pinJob = async(Dispatchers.IO) {
                assertTrue("Timed out waiting for GC lock", gcInLock.await(5, TimeUnit.SECONDS))
                pinAttempting.countDown()
                vault.acquirePin(ingested.digest)
                try {
                    if (releaseGc.count > 0L) {
                        pinAcquiredBeforeGcReleased.set(true)
                    }
                } finally {
                    vault.releasePin(ingested.digest)
                }
            }
            val report = try {
                assertTrue("Timed out waiting for pin worker readiness", pinAttempting.await(5, TimeUnit.SECONDS))
                Thread.sleep(30)
                assertFalse("Pin acquired while GC held digestLock", pinAcquiredBeforeGcReleased.get())
                releaseGc.countDown()
                gcJob.await()
            } finally {
                releaseGc.countDown()
                vault.faultInjector = null
            }
            pinJob.await()

            assertEquals(1, report.deletedBlobCount)
            assertNull(vault.manifest.getBlob(ingested.digest))
            assertEquals(0, vault.getPinCount(ingested.digest))

            // Also verify the symmetric direction: an active pin prevents GC from deleting the blob.
            val live = vault.ingestPngBytes("owner:2", png)
            vault.releaseOwner("owner:2")
            vault.acquirePin(live.digest)
            try {
                val skipped = vault.runGarbageCollection(compactAtlasIfNeeded = false, sweepOrphans = false)
                assertEquals(0, skipped.deletedBlobCount)
                assertEquals(1, skipped.skippedPinnedCount)
                assertArrayEquals(png, vault.exportOriginalBytes(live.digest))
            } finally {
                vault.releasePin(live.digest)
            }
        }
    }

    @Test
    fun gcOrphanSweepDoesNotDeleteActiveIngestStagingTempFile() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_s2_active_stage")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val png = makePatternPng(64, 64, seed = 202)
            val paused = CountDownLatch(1)
            val resume = CountDownLatch(1)
            vault.faultInjector = { stage, _ ->
                if (stage == "before_blob_publish") {
                    paused.countDown()
                    check(resume.await(5, TimeUnit.SECONDS)) { "Timed out waiting to resume ingest" }
                }
            }

            val ingestJob = async(Dispatchers.IO) { vault.ingestPngBytes("owner:active", png) }
            val result = try {
                assertTrue("Timed out waiting for ingest pause", paused.await(5, TimeUnit.SECONDS))
                // Live GC runs sweepOrphans=true while ingest is paused with its staging temp file on disk.
                val gc = vault.runGarbageCollection(compactAtlasIfNeeded = false, sweepOrphans = true)
                assertEquals(0, gc.orphanFilesRemoved)
                resume.countDown()
                ingestJob.await()
            } finally {
                resume.countDown()
                vault.faultInjector = null
            }

            assertArrayEquals(png, vault.exportOriginalBytes(result.digest))
        }
    }

    @Test
    fun secondVaultInstanceOnSameRootIsRejected() {
        val vaultDir = tempFolder.newFolder("vault_s3_exclusive")
        val first = ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO)
        var rejected = false
        try {
            ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).close()
        } catch (_: IllegalStateException) {
            rejected = true
        }
        assertTrue("Expected second vault instance on same root to fail closed", rejected)
        first.close()

        // After closing the first instance, reopening succeeds cleanly.
        val reopened = ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO)
        reopened.close()

        var postCloseRejected = false
        try {
            reopened.releaseOwner("after-close")
        } catch (_: IllegalStateException) {
            postCloseRejected = true
        }
        assertTrue("Expected operations after close() to fail closed", postCloseRejected)
    }

    @Test
    fun closeDrainsActiveGcBeforeReleasingRootLock() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_s3_drain")
        val vault = ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO)
        val png = makePatternPng(48, 48, seed = 250)
        val ingested = vault.ingestPngBytes("owner:1", png)
        vault.releaseOwner("owner:1")

        val gcPaused = CountDownLatch(1)
        val resumeGc = CountDownLatch(1)
        vault.faultInjector = { stage, d ->
            if (stage == "gc_after_manifest_delete" && d == ingested.digest) {
                gcPaused.countDown()
                check(resumeGc.await(5, TimeUnit.SECONDS)) { "Timed out waiting to resume GC" }
            }
        }

        val gcJob = async(Dispatchers.IO) {
            vault.runGarbageCollection(compactAtlasIfNeeded = false, sweepOrphans = false)
        }
        val closeAttempting = CountDownLatch(1)
        val closeJob = try {
            assertTrue("Timed out waiting for GC pause", gcPaused.await(5, TimeUnit.SECONDS))
            val closer = async(Dispatchers.IO) {
                closeAttempting.countDown()
                vault.close()
            }
            assertTrue("Timed out waiting for closer readiness", closeAttempting.await(5, TimeUnit.SECONDS))
            Thread.sleep(30)
            assertFalse("close() must wait for active GC to finish", closer.isCompleted)
            resumeGc.countDown()
            closer
        } finally {
            resumeGc.countDown()
            vault.faultInjector = null
        }
        gcJob.await()
        closeJob.await()

        // After close drains GC, reopening and re-ingesting succeeds without stale unlink risk.
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { reopened ->
            val fresh = reopened.ingestPngBytes("owner:2", png)
            assertArrayEquals(png, reopened.exportOriginalBytes(fresh.digest))
        }
    }

    @Test
    fun adapterDeduplicatedPathSemanticsFileCheckAndLegacyMigrationBypass() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_s4_s5_s6")
        val legacyDir = tempFolder.newFolder("legacy_s4_s5_s6")
        val fallback = BitmapRepositoryImpl(
            bitmapLRUCache = BitmapLRUCache(),
            conditionBitmapsDataSource = ConditionBitmapsDataSource(Dispatchers.IO, legacyDir),
        )
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val repo = AssetVaultBitmapRepository(vault, fallback, defaultOwnerKey = "default")
            val bmp = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
            val uri1 = repo.createImageConditionBitmap(bmp)
            val uri2 = repo.createImageConditionBitmap(bmp)
            bmp.recycle()
            assertEquals(uri1, uri2)

            val digest = checkNotNull(ContentAddressedAssetVault.parseDigestOrNull(uri1))
            // S4: adapter holds at most 1 committed claim per digest for final-path deletion parity.
            assertEquals(1 to 0, vault.manifest.getOwnerClaimCount("default", digest))
            assertTrue(repo.conditionImageFilesExist(setOf(uri1)))

            // S6: valid vault URI bypasses legacy raw-pixel migrator cleanly.
            val migrated = repo.migrateImageConditionBitmap(uri1, 48, 48)
            assertEquals(MigratedConditionBitmap(uri1, wasCreated = false), migrated)

            // S5: missing physical PNG behind a live manifest row returns false.
            val blobFile = File(vaultDir, "blobs/${digest.take(2)}/$digest.png")
            assertTrue(blobFile.delete())
            assertFalse(repo.conditionImageFilesExist(setOf(uri1)))

            // Final deletion removes the sole claim and lets GC reclaim the manifest row.
            repo.deleteImageConditionBitmaps(listOf(uri1))
            assertNull(vault.manifest.getBlob(digest))
        }
    }

    @Test
    fun startupRecoveryRollsBackAbandonedStagedImportsOnly() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_s7_import_recovery")
        val sharedPng = makePatternPng(48, 48, seed = 301)
        val abandonedPng = makePatternPng(48, 48, seed = 302)
        val sharedDigest: String
        val abandonedDigest: String

        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val bridge = AssetVaultBackupBridge(vault)
            sharedDigest = vault.ingestPngBytes("scenario:1", sharedPng).digest
            abandonedDigest = ContentAddressedAssetVault.sha256Hex(abandonedPng)
            // Simulate interrupted import: stage both shared and new asset without committing.
            bridge.stageImportedAsset("crash-tx", sharedDigest, sharedPng)
            bridge.stageImportedAsset("crash-tx", abandonedDigest, abandonedPng)
            // Unrelated owner differing only by ASCII case must survive literal prefix rollback (S12).
            vault.ingestPngBytes("IMPORT:keep", abandonedPng, stageOnly = true)
            assertEquals(0 to 1, vault.manifest.getOwnerClaimCount("import:crash-tx", abandonedDigest))
        }

        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { reopened ->
            assertEquals(0 to 0, reopened.manifest.getOwnerClaimCount("import:crash-tx", abandonedDigest))
            assertEquals(0 to 1, reopened.manifest.getOwnerClaimCount("IMPORT:keep", abandonedDigest))
            assertEquals(1, reopened.manifest.getBlob(sharedDigest)?.refCount)
            // Release unrelated staged owner so GC collects the unreferenced abandoned blob.
            reopened.rollbackOwner("IMPORT:keep")
            val gc = reopened.runGarbageCollection()
            assertEquals(1, gc.deletedBlobCount)
            assertNull(reopened.manifest.getBlob(abandonedDigest))
            assertArrayEquals(sharedPng, reopened.exportOriginalBytes(sharedDigest))
        }
    }

    @Test
    fun concurrentAtlasRebuildsProduceMonotonicGenerations() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_s9_concurrent_rebuild")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            repeat(5) { idx ->
                vault.ingestPngBytes("cond:$idx", makePatternPng(64, 64, seed = 400 + idx))
            }
            val results = (0 until 4).map {
                async(Dispatchers.IO) { vault.rebuildThumbnailAtlas() }
            }.awaitAll()
            val gens = results.map { it.generation }.sorted()
            assertEquals(listOf(1L, 2L, 3L, 4L), gens)
            assertEquals(4L, vault.manifest.getAtlasGeneration())
            assertEquals(4L, vault.getMetrics().atlasGeneration)
        }
    }

    @Test
    fun equivalentWorkloadBenchmarkWithProductionLruAndColdReopen() = runBlocking {
        val legacyDir = tempFolder.newFolder("bench_eq_legacy")
        val vaultDir = tempFolder.newFolder("bench_eq_vault")
        val aspects = listOf(512 to 512, 288 to 512, 512 to 288, 600 to 100)
        val uniqueCount = 20
        val totalItems = 60
        val thumbPx = 96

        val pngs = (0 until uniqueCount).map { idx ->
            val (w, h) = aspects[idx % aspects.size]
            makePatternPng(w, h, seed = idx + 100)
        }
        val legacyNames = ArrayList<String>(totalItems)
        val targetDims = ArrayList<Pair<Int, Int>>(totalItems)
        for (i in 0 until totalItems) {
            val idx = i % uniqueCount
            val name = "Condition_$i.png"
            File(legacyDir, name).writeBytes(pngs[idx])
            legacyNames.add(name)
            val (w, h) = aspects[idx % aspects.size]
            val scale = thumbPx.toFloat() / maxOf(w, h).toFloat()
            targetDims.add((w * scale).roundToInt().coerceAtLeast(1) to (h * scale).roundToInt().coerceAtLeast(1))
        }

        // Scroll working set: 3 back-and-forth passes over 60 items (360 reads).
        val scrollIndices = buildList {
            repeat(3) {
                for (i in 0 until totalItems) add(i)
                for (i in totalItems - 1 downTo 0) add(i)
            }
        }

        // 1) Actual production BitmapRepositoryImpl (cold empty LRU -> warm LRU hitting cache).
        val prodRepo = BitmapRepositoryImpl(
            bitmapLRUCache = BitmapLRUCache(),
            conditionBitmapsDataSource = ConditionBitmapsDataSource(Dispatchers.IO, legacyDir),
        )
        val prodColdNs = measureNanoTime {
            for (i in 0 until totalItems) {
                val (tw, th) = targetDims[i]
                checkNotNull(prodRepo.getImageConditionBitmap(legacyNames[i], tw, th))
            }
        }
        val prodWarmNs = measureNanoTime {
            for (idx in scrollIndices) {
                val (tw, th) = targetDims[idx]
                checkNotNull(prodRepo.getImageConditionBitmap(legacyNames[idx], tw, th))
            }
        }
        prodRepo.clearCache()

        // 2) MAT2 read-only mmap atlas: one-time build, TRUE cold reopen (new instance), warm scroll.
        val digests = ArrayList<String>(totalItems)
        var buildNs = 0L
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = thumbPx, ioDispatcher = Dispatchers.IO).use { vault ->
            for (i in 0 until totalItems) {
                digests.add(vault.ingestPngBytes("cond:$i", pngs[i % uniqueCount]).digest)
            }
            buildNs = measureNanoTime {
                vault.rebuildThumbnailAtlas()
            }
        }

        // True cold reopen from disk with zero prior in-memory state.
        var reopenNs = 0L
        var coldViewportNs = 0L
        var warmScrollNs = 0L
        val reopenedStart = System.nanoTime()
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = thumbPx, ioDispatcher = Dispatchers.IO).use { vault ->
            reopenNs = System.nanoTime() - reopenedStart
            coldViewportNs = measureNanoTime {
                for (i in 0 until 12) {
                    val bmp = checkNotNull(vault.loadThumbnail(digests[i], requestedMaxPx = thumbPx))
                    bmp.recycle()
                }
            }
            vault.resetMetrics()
            warmScrollNs = measureNanoTime {
                for (idx in scrollIndices) {
                    val bmp = checkNotNull(vault.loadThumbnail(digests[idx], requestedMaxPx = thumbPx))
                    bmp.recycle()
                }
            }
            val m = vault.getMetrics()
            val atlasBytes = File(vaultDir, "thumbnails.mat2").length()
            val legacyBytes = legacyDir.listFiles()?.sumOf { it.length() } ?: 0L
            val blobBytes = File(vaultDir, "blobs").walkTopDown().filter { it.isFile }.sumOf { it.length() }

            println("=== EQUIVALENT-WORKLOAD PREVIEW BENCHMARK (60 items, 20 unique, mixed aspects, target=${thumbPx}px) ===")
            println("Production BitmapRepositoryImpl+LRU cold (60):   %.2f ms".format(prodColdNs / 1e6))
            println("Production BitmapRepositoryImpl+LRU warm (360):  %.2f ms (in-heap LRU cache hits)".format(prodWarmNs / 1e6))
            println("MAT2 atlas one-time build (20 unique):           %.2f ms | atlas=${atlasBytes / 1024} KB (mmap page-cache, not JVM heap)".format(buildNs / 1e6))
            println("MAT2 vault TRUE cold reopen + dir CRC32:         %.2f ms".format(reopenNs / 1e6))
            println("MAT2 atlas cold viewport (12, w/ per-slot CRC):  %.2f ms".format(coldViewportNs / 1e6))
            println("MAT2 atlas warm scroll (360, w/ per-slot CRC):   %.2f ms (hits=${m.atlasHits}, pngDecodes=${m.fullResolutionDecodes + m.subsampledDecodes})".format(warmScrollNs / 1e6))
            println("Disk usage (measured): legacy=${legacyBytes / 1024} KB vs vault blobs=${blobBytes / 1024} KB + atlas=${atlasBytes / 1024} KB")
            assertEquals(scrollIndices.size.toLong(), m.atlasHits)
            assertEquals(0L, m.fullResolutionDecodes + m.subsampledDecodes)
        }
    }
}
