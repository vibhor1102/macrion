package io.github.vibhor1102.macrion.core.bitmaps

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import io.github.vibhor1102.macrion.core.bitmaps.vault.AssetVaultBitmapRepository
import io.github.vibhor1102.macrion.core.bitmaps.vault.AtlasPixelFormat
import io.github.vibhor1102.macrion.core.bitmaps.vault.ContentAddressedAssetVault
import io.github.vibhor1102.macrion.core.bitmaps.vault.UnsupportedAssetVaultVersionException
import kotlinx.coroutines.Dispatchers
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
                bmp.setPixel(x, y, Color.RED) // top-left corner marker
            }
        }
        for (y in 0 until height / 4) {
            for (x in width * 3 / 4 until width) {
                bmp.setPixel(x, y, Color.GREEN) // top-right corner marker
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

            // Thumbnail request hits mmap atlas with aspect-preserving dimensions (96x72).
            val thumb = checkNotNull(vault.loadThumbnail(ingested.digest, requestedMaxPx = 96))
            assertEquals(96, thumb.width)
            assertEquals(72, thumb.height)
            thumb.recycle()

            val afterThumb = vault.getMetrics()
            assertEquals(1L, afterThumb.atlasHits)
            assertEquals(0L, afterThumb.fullResolutionDecodes)

            // Detection request (0, 0) MUST bypass atlas and return exact full-resolution bitmap.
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

            // Export round-trip is bit-for-bit identical.
            val exported = checkNotNull(vault.exportOriginalBytes(ingested.digest))
            assertArrayEquals(originalPng, exported)
        }
    }

    @Test
    fun deduplicationRollbackAndMarkSweepGc() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_gc")
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 64, ioDispatcher = Dispatchers.IO).use { vault ->
            val sharedPng = makePatternPng(128, 128, seed = 1)
            val orphanPng = makePatternPng(128, 128, seed = 2)
            val stagedOnlyPng = makePatternPng(128, 128, seed = 3)

            // Commit shared image under scenario 1, deduplicate under scenario 2.
            val s1 = vault.ingestPngBytes("scenario:1", sharedPng, stageOnly = false)
            val s2 = vault.ingestPngBytes("scenario:2", sharedPng, stageOnly = false)
            assertFalse(s1.wasDeduplicated)
            assertTrue(s2.wasDeduplicated)
            assertEquals(s1.digest, s2.digest)
            assertEquals(2, vault.manifest.getBlob(s1.digest)?.refCount)

            // Stage same shared image under draft 3, plus a unique staged-only image.
            val dShared = vault.ingestPngBytes("draft:3", sharedPng, stageOnly = true)
            val dUnique = vault.ingestPngBytes("draft:3", stagedOnlyPng, stageOnly = true)
            assertTrue(dShared.wasDeduplicated)
            assertEquals(2, vault.manifest.getBlob(s1.digest)?.refCount) // staged does not inflate committed ref_count
            assertEquals(0, vault.manifest.getBlob(dUnique.digest)?.refCount)

            // Roll back draft:3 -> shared image stays alive & untouched; dUnique becomes GC candidate.
            val rolledBack = vault.rollbackOwner("draft:3")
            assertEquals(2, rolledBack.size)
            assertNotNull(vault.manifest.getBlob(s1.digest))
            assertEquals(2, vault.manifest.getBlob(s1.digest)?.refCount)

            // Ingest and release orphan.
            val orphan = vault.ingestPngBytes("scenario:99", orphanPng, stageOnly = false)
            vault.rebuildThumbnailAtlas()
            assertEquals(3, vault.getMetrics().atlasEntryCount)

            vault.releaseOwner("scenario:1")
            vault.releaseOwner("scenario:99")
            assertEquals(1, vault.manifest.getBlob(s1.digest)?.refCount) // scenario:2 still owns shared!

            val gc = vault.runGarbageCollection(compactAtlasIfNeeded = true)
            assertEquals(2, gc.deletedBlobCount) // orphan + rolled-back stagedUnique
            assertTrue(gc.atlasCompacted)
            assertEquals(1, vault.getMetrics().atlasEntryCount)
            assertNotNull(vault.manifest.getBlob(s1.digest))
            assertNull(vault.manifest.getBlob(orphan.digest))
            assertNull(vault.manifest.getBlob(dUnique.digest))
            assertTrue(vault.manifest.verifyIntegrity().isHealthy)

            // Export still returns exact original bytes for surviving shared asset.
            assertArrayEquals(sharedPng, vault.exportOriginalBytes(s1.digest))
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
            // After 90° clockwise rotation, top-left RED moves to top-right.
            assertEquals(Color.RED, rot90.getPixel(rot90.width - 2, 2))
            rot90.recycle()

            // Original exported bytes remain unchanged.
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

        // Bump manifest SQLite user_version to simulate downgrade from newer app version.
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
    fun assetVaultBitmapRepositoryRoutesThumbnailsVsDetection() = runBlocking {
        val vaultDir = tempFolder.newFolder("vault_facade")
        val legacyDir = tempFolder.newFolder("legacy_facade")
        val fallback = BitmapRepositoryImpl(
            bitmapLRUCache = BitmapLRUCache(),
            conditionBitmapsDataSource = ConditionBitmapsDataSource(Dispatchers.IO, legacyDir),
        )
        ContentAddressedAssetVault(vaultDir, atlasSlotSizePx = 96, ioDispatcher = Dispatchers.IO).use { vault ->
            val repo = AssetVaultBitmapRepository(vault, fallback, defaultOwnerKey = "scenario:facade")
            val bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
            val uri = repo.createImageConditionBitmap(bmp)
            bmp.recycle()
            vault.rebuildThumbnailAtlas()

            assertTrue(repo.conditionImageFilesExist(setOf(uri)))
            val thumb = checkNotNull(repo.getImageConditionBitmap(uri, 64, 64))
            assertEquals(96, thumb.width) // served directly from packed 96px atlas slot
            thumb.recycle()
            assertEquals(1L, vault.getMetrics().atlasHits)
            assertEquals(0L, vault.getMetrics().fullResolutionDecodes)

            val full = checkNotNull(repo.getImageConditionBitmap(uri, 0, 0))
            assertEquals(256, full.width)
            full.recycle()
            assertEquals(1L, vault.getMetrics().fullResolutionDecodes)
        }
    }

    @Test
    fun matchedBenchmarkLegacyFullDecodeVsPackedMmapAtlas() = runBlocking {
        val legacyDir = tempFolder.newFolder("bench_legacy")
        val vaultDir = tempFolder.newFolder("bench_vault")
        val uniqueCount = 20
        val refsPerAsset = 3 // 60 total condition references across scenario
        val sourceW = 512
        val sourceH = 512
        val thumbPx = 96

        val pngs = (0 until uniqueCount).map { makePatternPng(sourceW, sourceH, seed = it + 10) }
        val legacyPaths = ArrayList<String>(uniqueCount * refsPerAsset)
        var legacyDiskBytes = 0L
        for (i in 0 until uniqueCount * refsPerAsset) {
            val file = File(legacyDir, "Condition_$i.png")
            file.writeBytes(pngs[i % uniqueCount])
            legacyPaths.add(file.absolutePath)
            legacyDiskBytes += file.length()
        }

        // Baseline: current Macrion UI pattern — BitmapFactory.decodeFile at full resolution per condition.
        val legacyWallNs = measureNanoTime {
            for (path in legacyPaths) {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, opts)
                val fullOpts = BitmapFactory.Options().apply {
                    inSampleSize = 1
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bmp = checkNotNull(BitmapFactory.decodeFile(path, fullOpts))
                bmp.recycle()
            }
        }
        val legacyTotalDecodedBytes = legacyPaths.size.toLong() * sourceW * sourceH * 4L

        // Prototype: ContentAddressedAssetVault + read-only mmap MAT1 atlas.
        val digests = ArrayList<String>(uniqueCount * refsPerAsset)
        ContentAddressedAssetVault(
            rootDir = vaultDir,
            atlasSlotSizePx = thumbPx,
            atlasPixelFormat = AtlasPixelFormat.ARGB_8888,
            ioDispatcher = Dispatchers.IO,
        ).use { vault ->
            for (i in 0 until uniqueCount * refsPerAsset) {
                val res = vault.ingestPngBytes("cond:$i", pngs[i % uniqueCount])
                digests.add(res.digest)
            }
            vault.rebuildThumbnailAtlas()

            // Warm 1 lookup to fault mmap pages (steady browse).
            vault.loadThumbnail(digests[0], requestedMaxPx = thumbPx)?.recycle()
            vault.resetMetrics()

            val atlasWallNs = measureNanoTime {
                for (digest in digests) {
                    val thumb = checkNotNull(vault.loadThumbnail(digest, requestedMaxPx = thumbPx))
                    thumb.recycle()
                }
            }
            val metrics = vault.getMetrics()
            val vaultBlobBytes = File(vaultDir, "blobs").walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val atlasBytes = File(vaultDir, "thumbnails.mat1").length()
            val atlasTotalDecodedBytes = digests.size.toLong() * thumbPx * thumbPx * 4L

            println("=== ASSET VAULT + MMAP ATLAS BENCHMARK (60 refs, 20 unique, 512x512 PNG -> 96px preview) ===")
            println("Legacy full-res decode: %.2f ms | disk=%d KB | decoded=%.1f MB | decodes=%d".format(
                legacyWallNs / 1e6, legacyDiskBytes / 1024, legacyTotalDecodedBytes / (1024.0 * 1024.0), legacyPaths.size,
            ))
            println("MAT1 mmap atlas browse: %.2f ms | blobs=%d KB | atlas=%d KB | decoded=%.2f MB | pngDecodes=%d | atlasHits=%d | dedup=%d".format(
                atlasWallNs / 1e6, vaultBlobBytes / 1024, atlasBytes / 1024,
                atlasTotalDecodedBytes / (1024.0 * 1024.0), metrics.fullResolutionDecodes + metrics.subsampledDecodes,
                metrics.atlasHits, uniqueCount * (refsPerAsset - 1),
            ))
            println("Speedup: %.2fx | Disk dedup: %.2fx | Pixel memory reduction: %.1fx".format(
                legacyWallNs.toDouble() / atlasWallNs.coerceAtLeast(1L).toDouble(),
                legacyDiskBytes.toDouble() / (vaultBlobBytes + atlasBytes).coerceAtLeast(1L).toDouble(),
                legacyTotalDecodedBytes.toDouble() / atlasTotalDecodedBytes.toDouble(),
            ))

            assertEquals(digests.size.toLong(), metrics.atlasHits)
            assertEquals(0L, metrics.fullResolutionDecodes)
            assertEquals(0L, metrics.subsampledDecodes)
            assertEquals(uniqueCount, metrics.atlasEntryCount)
        }
    }
}
