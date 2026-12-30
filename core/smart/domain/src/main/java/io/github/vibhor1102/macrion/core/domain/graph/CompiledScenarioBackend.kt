/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import android.util.Log
import androidx.room.withTransaction
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Explicit opt-in mode selection. The app currently constructs neither this setting nor the CSG gateway. */
enum class ScenarioBackendMode {
    ROOM_DEFAULT,
    CSG_OPT_IN,
}

/** A revision-pinned draft. Conflicts leave staged edits available for inspection and discard. */
class EditorGraphSession internal constructor(
    val scenarioId: Long,
    private val store: CompiledScenarioStore,
    private var handle: LazyScenarioHandle,
    private val onCommitted: () -> Unit,
) {
    private val stagedDeltas = ArrayList<ScenarioDelta>()
    private var preview: CompiledScenarioSnapshot? = null

    @get:Synchronized val summary: ScenarioSummaryHeader get() = handle.summary
    @get:Synchronized val revision: ScenarioRevision get() = handle.revision
    @get:Synchronized val isMaterialized: Boolean get() = handle.isMaterialized
    @get:Synchronized val pendingEditCount: Int get() = stagedDeltas.size

    @Synchronized
    fun event(eventIndex: Int): CompleteEventEntity {
        val graph = if (stagedDeltas.isEmpty()) handle.snapshot()
        else preview ?: stagedDeltas.fold(handle.snapshot(), ::applyJournalDelta).also { preview = it }
        return ClickDatabaseBridge.materializeEvent(graph, eventIndex)
    }

    @Synchronized
    fun stage(delta: ScenarioDelta) {
        // The caller may reuse a mutable list or array after staging it.
        stagedDeltas.add(ScenarioDelta.decode(delta.encode()))
        preview = null
    }

    @Synchronized
    fun discard() {
        stagedDeltas.clear()
        preview = null
    }

    fun commit(): DeltaCommitResult? {
        val result = synchronized(this) {
            if (stagedDeltas.isEmpty()) return null
            val (committed, updatedHandle) = store.commitEditor(scenarioId, stagedDeltas, handle.revision)
            handle = updatedHandle
            discard()
            committed
        }
        if (result.changed) onCommitted()
        return result
    }
}

data class BackendImportResult(
    val scenarioId: Long,
    val eventCount: Int,
    val conditionCount: Int,
    val actionCount: Int,
    val blobBytes: Int,
    val verifiedRoundTrip: Boolean,
)

/** Standalone experimental gateway. Import and export are explicit; no app entry point uses this backend. */
class CompiledScenarioBackend(
    private val database: ClickDatabase,
    private val store: CompiledScenarioStore,
    private val imageWrites: ConditionImageWrites,
    /** BitmapRepository.deleteImageConditionBitmaps. The caller must use the app's shared coordinator. */
    private val deleteRoomFiles: suspend (List<String>) -> Unit,
) {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val images = CompiledImageFiles(store.filesDir)

    fun addChangeListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeChangeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        for (listener in listeners) {
            try {
                listener()
            } catch (error: Exception) {
                Log.w("CompiledScenarioBackend", "CSG change listener failed after commit", error)
            }
        }
    }

    fun listOverviews(): List<ScenarioSummaryHeader> = store.listOverviews()

    fun openEditorSession(scenarioId: Long): EditorGraphSession? {
        val handle = store.openLazy(scenarioId) ?: return null
        return EditorGraphSession(scenarioId, store, handle, ::notifyChanged)
    }

    /** Keep originals alive for a run, including after its graph is deleted by another handle. */
    suspend fun <T> withRuntimePlan(
        scenarioId: Long,
        run: suspend (CompiledRuntimePlan, ScenarioRevision) -> T,
    ): T? = CsgPublication.exclusive(store.filesDir) {
        val (revision, graph) = store.loadRun(scenarioId) ?: return@exclusive null
        run(CompiledRuntimePlan.fromSnapshot(graph), revision)
    }

    fun copyScenario(sourceScenarioId: Long, newScenarioId: Long, newName: String): Long? =
        store.copyScenario(sourceScenarioId, newScenarioId, newName).also { if (it != null) notifyChanged() }

    fun deleteScenario(scenarioId: Long): Boolean =
        store.deleteScenario(scenarioId).also { if (it) notifyChanged() }

    fun recordUsage(scenarioId: Long, run: ScenarioRevision, timestampMs: Long = System.currentTimeMillis()): DeltaCommitResult =
        store.recordUsage(scenarioId, run, timestampMs).also { notifyChanged() }

    private fun requireTopLevel() {
        database.assertNotSuspendingTransaction()
        check(!database.inTransaction()) { "CSG publication must own the outer Room transaction" }
    }

    @Volatile internal var afterReservationForTest: (suspend () -> Unit)? = null
    @Volatile internal var afterRoomReadForTest: (suspend () -> Unit)? = null

    suspend fun importScenarioFromRoom(scenarioId: Long, verifyRoundTrip: Boolean = true): BackendImportResult? {
        requireTopLevel()
        val result = CsgPublication.exclusive(store.filesDir) {
            if (store.openLazy(scenarioId) != null) throw CsgEditConflictException("CSG scenario $scenarioId already exists")
            // Use the same lock order as Repository. Keep originals pinned through the independent copy.
            imageWrites.withLock {
                val original = database.withTransaction { database.readRoomScenario(scenarioId) } ?: return@withLock null
                afterRoomReadForTest?.invoke()
                original.complete.requireValidAutomation()
                val isolated = images.isolate(original.complete, store.reserveImageFolder())
                val anchor = images.anchor(original.fingerprint(), isolated, isolated = true)
                val compiled = ClickDatabaseBridge.compileFromCompleteScenario(isolated, original.stats)
                val encoded = compiled.encode()
                if (verifyRoundTrip) {
                    val decoded = CompiledScenarioSnapshot.decode(encoded)
                    check(ClickDatabaseBridge.materializeCompleteScenario(decoded) == isolated &&
                        decoded.startCount == (original.stats?.startCount ?: 0L) &&
                        decoded.lastStartTimestampMs == (original.stats?.lastStartTimestampMs ?: 0L))
                }
                store.insertSnapshot(compiled, anchor, System.currentTimeMillis())
                BackendImportResult(scenarioId, compiled.events.size, compiled.conditions.size, compiled.actions.size,
                    encoded.size, verifyRoundTrip)
            }
        }
        if (result != null) notifyChanged()
        return result
    }

    suspend fun exportScenarioToRoom(scenarioId: Long, assignNewScenarioId: Boolean = false): Long? {
        requireTopLevel()
        return CsgPublication.exclusive(store.filesDir) {
            val export = store.reserveExport(scenarioId, assignNewScenarioId) ?: return@exclusive null
            var nextAnchor = export.roomAnchor
            var uncertain = false
            try {
                afterReservationForTest?.invoke()
                val complete = ClickDatabaseBridge.materializeCompleteScenario(export.snapshot)
                complete.requireValidAutomation()
                imageWrites.withLock {
                    val result = if (assignNewScenarioId) {
                        val copy = images.forNewRoomScenario(complete, store::queueRoomCleanup)
                        ClickDatabaseBridge.insertIntoRoom(database, copy, export.snapshot.roomUsage(), assignNewScenarioId = true)
                    } else {
                        // Queue candidates before committing. Cleanup rechecks references after commit,
                        // including when cancellation leaves the commit outcome unknown.
                        for (path in database.scenarioDao().getImagePaths(scenarioId).distinct()) {
                            if (path.matches(Regex("Condition_-?[0-9]+[.]png"))) store.queueRoomCleanup(path)
                        }
                        uncertain = true
                        nextAnchor = database.updateFromCompiledScenario(export.snapshot, checkNotNull(export.roomAnchor), images)
                        uncertain = false
                        scenarioId
                    }
                    // A successful new export must not be reported as failed because reclamation
                    // failed. The persistent candidates remain available for a later retry.
                    try {
                        withContext(NonCancellable) { cleanupRoomFiles() }
                    } catch (failure: Exception) {
                        Log.w("CompiledScenarioBackend", "Room image cleanup deferred", failure)
                    }
                    result
                }
            } finally {
                withContext(NonCancellable) {
                    store.finishExport(export, if (uncertain) null else nextAnchor)
                }
            }
        }
    }

    /** After a crash the Room commit may have succeeded. Never retry or reauthorize it implicitly. */
    suspend fun abandonInterruptedExport(scenarioId: Long): Boolean {
        requireTopLevel()
        return CsgPublication.exclusive(store.filesDir) { store.abandonExport(scenarioId) }
    }

    suspend fun reclaimImages() {
        requireTopLevel()
        CsgPublication.exclusive(store.filesDir) {
            imageWrites.withLock { cleanupRoomFiles() }
            store.sweepPrivateImages(images)
        }
    }

    private suspend fun cleanupRoomFiles() {
        val paths = store.pendingRoomCleanup()
        if (paths.isEmpty()) return
        check(paths.all { it.matches(Regex("Condition_-?[0-9]+[.]png")) })
        val referenced = database.conditionDao().getReferencedImagePaths(paths)
        val unused = imageWrites.deferDeletionOfRetainedPaths(paths.filterNot { it in referenced })
        if (unused.isNotEmpty()) deleteRoomFiles(unused)
        // Bitmap deletion can log a failure and return normally. Retain both failed and deferred
        // candidates across process death. A referenced file belongs to Room again.
        val remaining = if (unused.isEmpty()) null else store.filesDir.list()?.toHashSet()
        val confirmedGone = if (remaining == null) emptyList() else unused.filterNot { it in remaining }
        store.completeRoomCleanup(referenced.toList() + confirmedGone)
    }

    fun rollbackScenarioToRoom(scenarioId: Long): Boolean = deleteScenario(scenarioId)
}
