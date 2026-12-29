/*
 * Copyright (C) 2024 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.bitmaps

import android.graphics.Bitmap
import android.util.Log
import androidx.core.graphics.createBitmap
import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

internal class BitmapRepositoryImpl(
    private val bitmapLRUCache: BitmapLRUCache,
    private val conditionBitmapsDataSource: ConditionBitmapsDataSource,
    private val maxConcurrentDecodes: Int = defaultMaxConcurrentDecodes(),
    private val decodeLoader: suspend (path: String, width: Int, height: Int) -> Bitmap? =
        conditionBitmapsDataSource::loadBitmap,
) : BitmapRepository {

    @Inject
    constructor(
        bitmapLRUCache: BitmapLRUCache,
        conditionBitmapsDataSource: ConditionBitmapsDataSource,
    ) : this(
        bitmapLRUCache = bitmapLRUCache,
        conditionBitmapsDataSource = conditionBitmapsDataSource,
        maxConcurrentDecodes = defaultMaxConcurrentDecodes(),
        decodeLoader = conditionBitmapsDataSource::loadBitmap,
    )

    init {
        require(maxConcurrentDecodes >= 1) { "maxConcurrentDecodes must be >= 1, got $maxConcurrentDecodes" }
    }

    private class InFlightDecode(
        val key: BitmapCacheKey.Condition,
        val startedEpoch: Long,
        val clearEpoch: Long,
        val estimatedBytes: Long,
        val deferred: CompletableDeferred<Bitmap?> = CompletableDeferred(),
        var waiters: Int = 1,
        var job: Job? = null,
    )

    // Metadata mutex is held only for in-memory map/epoch updates, never across disk IO or PNG decode.
    private val stateMutex = Mutex()
    private val decodeSemaphore = Semaphore(maxConcurrentDecodes)
    private val decodeScope = CoroutineScope(SupervisorJob() + conditionBitmapsDataSource.dispatcher)
    private val inFlight = mutableMapOf<BitmapCacheKey.Condition, InFlightDecode>()
    private val deletingPaths = mutableSetOf<String>()
    private val deleteSignals = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val pathDeletedEpoch = mutableMapOf<String, Long>()
    private val epochCounter = AtomicLong(0L)
    private val cacheClearEpoch = AtomicLong(0L)
    private val activeDecodeBytes = AtomicLong(0L)

    /** Estimated ARGB_8888 pixel bytes currently allocated inside active (permit-holding) decodes. */
    internal val activeInFlightDecodeBytes: Long get() = activeDecodeBytes.get()

    override suspend fun createImageConditionBitmap(bitmap: Bitmap): String =
        conditionBitmapsDataSource.createConditionBitmap(bitmap)

    override suspend fun conditionImageFilesExist(paths: Set<String>): Boolean =
        conditionBitmapsDataSource.filesExist(paths)

    override suspend fun getImageConditionBitmap(path: String, width: Int, height: Int): Bitmap? {
        bitmapLRUCache.getImageConditionBitmap(path, width, height)?.let { return it }

        val key = BitmapCacheKey.Condition(path, width, height)
        while (true) {
            var deleteSignal: CompletableDeferred<Unit>? = null
            var entry: InFlightDecode? = null

            stateMutex.withLock {
                bitmapLRUCache.getImageConditionBitmap(path, width, height)?.let { return it }

                if (path in deletingPaths) {
                    deleteSignal = deleteSignals.getOrPut(path) { CompletableDeferred() }
                } else {
                    val existing = inFlight[key]
                    if (existing != null) {
                        existing.waiters += 1
                        entry = existing
                    } else {
                        val estimated = if (width > 0 && height > 0) width.toLong() * height * 4L else 0L
                        val created = InFlightDecode(
                            key = key,
                            startedEpoch = epochCounter.incrementAndGet(),
                            clearEpoch = cacheClearEpoch.get(),
                            estimatedBytes = estimated,
                        )
                        inFlight[key] = created
                        created.job = launchDecode(created)
                        entry = created
                    }
                }
            }

            if (deleteSignal != null) {
                deleteSignal!!.await()
                continue
            }

            val activeEntry = entry!!
            try {
                return activeEntry.deferred.await()
            } catch (cancelled: CancellationException) {
                stateMutex.withLock {
                    activeEntry.waiters -= 1
                    if (activeEntry.waiters <= 0 && inFlight[key] === activeEntry) {
                        inFlight.remove(key)
                        activeEntry.job?.cancel(cancelled)
                    }
                }
                throw cancelled
            }
        }
    }

    private fun launchDecode(entry: InFlightDecode): Job = decodeScope.launch {
        var decoded: Bitmap? = null
        var failure: Throwable? = null
        try {
            decodeSemaphore.withPermit {
                activeDecodeBytes.addAndGet(entry.estimatedBytes)
                try {
                    decoded = decodeLoader(entry.key.path, entry.key.width, entry.key.height)
                } finally {
                    activeDecodeBytes.addAndGet(-entry.estimatedBytes)
                }
            }
        } catch (cancelled: CancellationException) {
            failure = cancelled
        } catch (error: Throwable) {
            failure = error
        }

        stateMutex.withLock {
            if (inFlight[entry.key] === entry) {
                inFlight.remove(entry.key)
            }
            val invalidatedByDelete = entry.key.path in deletingPaths ||
                (pathDeletedEpoch[entry.key.path] ?: 0L) > entry.startedEpoch
            val invalidatedByClear = cacheClearEpoch.get() != entry.clearEpoch

            if (inFlight.isEmpty() && deletingPaths.isEmpty()) {
                pathDeletedEpoch.clear()
            }

            if (failure != null) {
                entry.deferred.completeExceptionally(failure)
            } else if (invalidatedByDelete) {
                entry.deferred.complete(null)
            } else {
                val result = decoded
                if (!invalidatedByClear && result != null) {
                    bitmapLRUCache.putImageConditionBitmap(
                        entry.key.path,
                        entry.key.width,
                        entry.key.height,
                        result,
                    )
                }
                entry.deferred.complete(result)
            }
        }
    }

    override fun getDisplayRecorderBitmap(width: Int, height: Int): Bitmap =
        bitmapLRUCache.getDisplayRecorderBitmapOrDefault(width, height) {
            createBitmap(width, height)
        } ?: throw IllegalStateException("Can't create display recorder bitmap with size $width/$height")

    override suspend fun deleteImageConditionBitmaps(paths: List<String>) {
        if (paths.isEmpty()) return
        val distinctPaths = paths.distinct()
        val targetJobs: List<Job>

        stateMutex.withLock {
            val epoch = epochCounter.incrementAndGet()
            for (path in distinctPaths) {
                pathDeletedEpoch[path] = epoch
                deletingPaths.add(path)
                deleteSignals.getOrPut(path) { CompletableDeferred() }
            }
            bitmapLRUCache.removeImageConditionBitmaps(distinctPaths)
            targetJobs = inFlight.values
                .filter { it.key.path in distinctPaths }
                .mapNotNull { it.job }
        }

        try {
            // Wait only for decodes of the deleted paths; unrelated paths stay fully concurrent.
            targetJobs.forEach { it.join() }
            conditionBitmapsDataSource.deleteBitmaps(distinctPaths)
        } finally {
            stateMutex.withLock {
                bitmapLRUCache.removeImageConditionBitmaps(distinctPaths)
                for (path in distinctPaths) {
                    deletingPaths.remove(path)
                    deleteSignals.remove(path)?.complete(Unit)
                }
            }
        }
    }

    override suspend fun migrateImageConditionBitmap(path: String, width: Int, height: Int): MigratedConditionBitmap? =
        conditionBitmapsDataSource.migrateLegacyBitmap(path, width, height)

    override fun clearCache() {
        cacheClearEpoch.incrementAndGet()
        bitmapLRUCache.evictAll()
    }

    override fun resizeCacheForDetection(requiredBytes: Long) {
        bitmapLRUCache.resizeForWorkingSet(requiredBytes)
        Log.i(TAG, "Cache resized for detection: required=${requiredBytes / 1024}kB, max=${bitmapLRUCache.maxSize()}kB")
    }

    override fun resizeCacheForDetection(requiredBytes: Long, maxCacheBytes: Long) {
        bitmapLRUCache.resizeForWorkingSet(requiredBytes, maxCacheBytes)
        Log.i(
            TAG,
            "Cache resized for detection: required=${requiredBytes / 1024}kB, " +
                "cap=${maxCacheBytes / 1024}kB, max=${bitmapLRUCache.maxSize()}kB",
        )
    }

    override fun resetCacheSize() {
        bitmapLRUCache.resetSize()
    }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        val contentPrefix = prefix.addDumpTabulationLvl()

        writer.apply {
            append(prefix).println("* BitmapManager:")
            append(contentPrefix)
                .append("- cacheSize=[${bitmapLRUCache.size()}/${bitmapLRUCache.maxSize()}]; ")
                .append("hit/miss=[${bitmapLRUCache.hitCount()}/${bitmapLRUCache.missCount()}]; ")
                .append("maxConcurrentDecodes=$maxConcurrentDecodes; ")
                .append("inFlightBytes=${activeDecodeBytes.get()}")
                .println()
        }
    }
}

internal fun defaultMaxConcurrentDecodes(): Int =
    Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

private const val TAG = "BitmapRepository"
