/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import android.util.Log
import androidx.room.withTransaction
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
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
        onCommitted()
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

    fun openRuntimePlan(scenarioId: Long): CompiledRuntimePlan? =
        store.loadSnapshot(scenarioId)?.let(CompiledRuntimePlan::fromSnapshot)

    fun copyScenario(sourceScenarioId: Long, newScenarioId: Long, newName: String): Long? =
        store.copyScenario(sourceScenarioId, newScenarioId, newName).also { if (it != null) notifyChanged() }

    fun deleteScenario(scenarioId: Long): Boolean =
        store.deleteScenario(scenarioId).also { if (it) notifyChanged() }

    fun recordUsage(scenarioId: Long, timestampMs: Long = System.currentTimeMillis()): DeltaCommitResult =
        store.recordUsage(scenarioId, timestampMs).also { notifyChanged() }

    /** Capture Room content and usage together. Inserting a second CSG copy under the same ID fails. */
    suspend fun importScenarioFromRoom(
        scenarioId: Long,
        verifyRoundTrip: Boolean = true,
    ): BackendImportResult? {
        if (store.openLazy(scenarioId) != null) throw CsgEditConflictException("CSG scenario $scenarioId already exists")
        val original = database.withTransaction { database.readRoomScenario(scenarioId) } ?: return null
        original.complete.requireLocalChildIds()
        val anchor = original.fingerprint()
        val isolated = images.isolate(original.complete)
        val compiled = ClickDatabaseBridge.compileFromCompleteScenario(isolated, original.stats)
        val encoded = compiled.encode()
        if (verifyRoundTrip) {
            val decoded = CompiledScenarioSnapshot.decode(encoded)
            check(ClickDatabaseBridge.materializeCompleteScenario(decoded) == isolated) {
                "CSG round-trip verification failed for scenario $scenarioId"
            }
        }
        store.insertSnapshot(compiled, anchor, System.currentTimeMillis())
        notifyChanged()
        return BackendImportResult(
            scenarioId, compiled.events.size, compiled.conditions.size, compiled.actions.size, encoded.size, verifyRoundTrip,
        )
    }

    /** In-place export checks the last observed Room state. New copies get fresh Room IDs and files. */
    suspend fun exportScenarioToRoom(scenarioId: Long, assignNewScenarioId: Boolean = false): Long? {
        val graph = store.loadForExport(scenarioId) ?: return null
        if (assignNewScenarioId) {
            val complete = images.forNewRoomScenario(ClickDatabaseBridge.materializeCompleteScenario(graph.snapshot))
            return ClickDatabaseBridge.insertIntoRoom(database, complete, graph.snapshot.roomUsage(), assignNewScenarioId = true)
        }

        val anchor = graph.roomAnchor
            ?: throw CsgEditConflictException("CSG scenario $scenarioId has no Room origin. Export as a new scenario.")
        val updated = database.updateFromCompiledScenario(graph.snapshot, anchor, images)
        // A process death between commits leaves the prior anchor. Re-exporting the same graph is
        // idempotent because Room checks for the desired state before checking that prior anchor.
        withContext(NonCancellable) {
            store.updateRoomAnchor(scenarioId, graph.revision, anchor, updated)
        }
        return scenarioId
    }

    fun rollbackScenarioToRoom(scenarioId: Long): Boolean = deleteScenario(scenarioId)
}
