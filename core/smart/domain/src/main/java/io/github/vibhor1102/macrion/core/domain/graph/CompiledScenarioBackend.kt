/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import java.util.concurrent.CopyOnWriteArrayList

/** Explicit opt-in mode selection. Room remains the authoritative default. */
enum class ScenarioBackendMode {
    /** Authoritative default: Room / ClickDatabase v35. */
    ROOM_DEFAULT,
    /** Experimental opt-in CSG-v1 sidecar store with lazy handles, delta commits, and direct runtime plans. */
    CSG_OPT_IN,
}

/**
 * Isolated editor session backed by a [LazyScenarioHandle] and buffered [ScenarioDelta] queue.
 *
 * - Reads single events lazily via [event] without decoding untouched siblings.
 * - Stages incremental deltas in memory and commits them atomically in a single transaction on [commit].
 * - Discarding throws away staged deltas without touching disk or Room.
 */
class EditorGraphSession internal constructor(
    val scenarioId: Long,
    private val store: CompiledScenarioStore,
    private val handle: LazyScenarioHandle,
) {
    val summary: ScenarioSummaryHeader get() = handle.summary
    val isMaterialized: Boolean get() = handle.isMaterialized

    private val stagedDeltas = ArrayList<ScenarioDelta>()

    val pendingEditCount: Int get() = stagedDeltas.size

    /** Lazily materialize only one event slice for display/editing. */
    fun event(eventIndex: Int): CompleteEventEntity =
        ClickDatabaseBridge.materializeEvent(handle.snapshot(), eventIndex)

    /** Queue an incremental delta without touching disk until [commit]. */
    fun stage(delta: ScenarioDelta) {
        stagedDeltas.add(delta)
    }

    /** Discard all staged edits cleanly. */
    fun discard() {
        stagedDeltas.clear()
    }

    /** Commit all staged deltas atomically in one WAL transaction. */
    fun commit(): DeltaCommitResult? {
        if (stagedDeltas.isEmpty()) return null
        val batch = stagedDeltas.toList()
        val result = store.appendDeltasBatch(scenarioId, batch)
        stagedDeltas.clear()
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

/**
 * Genuine opt-in alternative backend gateway for repository, editor, and start-scenario paths.
 *
 * Safety contract (zero dual-writes that can diverge):
 * - Room (`ClickDatabase` v35) remains the authoritative default at all times.
 * - Moving a scenario into CSG-v1 is an **explicit isolated import** (`importScenarioFromRoom`),
 *   optionally verifying lossless round-trip equality before committing.
 * - Moving changes back to Room is an **explicit atomic export** (`exportScenarioToRoom`).
 * - Rolling back (`rollbackScenarioToRoom`) drops the CSG copy cleanly without touching Room.
 * - No dual-writes are performed automatically between Room and CSG-v1.
 */
class CompiledScenarioBackend(
    private val database: ClickDatabase,
    private val store: CompiledScenarioStore,
) {
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addChangeListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeChangeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        for (l in listeners) l()
    }

    // --- Repository Overview Path ---

    /** O(1) home-list overviews from `summary_blob` only (zero graph decoding). */
    fun listOverviews(): List<ScenarioSummaryHeader> = store.listOverviews()

    // --- Editor Path (Lazy Handle + Incremental Delta Session) ---

    /** Open a lazy editor session without decoding the full scenario graph upfront. */
    fun openEditorSession(scenarioId: Long): EditorGraphSession? {
        val handle = store.openLazy(scenarioId) ?: return null
        return EditorGraphSession(scenarioId, store, handle)
    }

    // --- Start-Scenario Runtime Path (Direct Compiled Graph, Zero Full Object Tree) ---

    /**
     * Load the dense SoA + CSR snapshot directly into a [CompiledRuntimePlan] with precomputed
     * reactive slot indices and reachability bitsets ready for #120/#130 ingestion.
     */
    fun openRuntimePlan(scenarioId: Long): CompiledRuntimePlan? {
        val snap = store.loadSnapshot(scenarioId) ?: return null
        return CompiledRuntimePlan.fromSnapshot(snap)
    }

    // --- Copy / Delete / Usage Paths ---

    fun copyScenario(sourceScenarioId: Long, newScenarioId: Long, newName: String): Long? {
        val id = store.copyScenario(sourceScenarioId, newScenarioId, newName)
        if (id != null) notifyChanged()
        return id
    }

    fun deleteScenario(scenarioId: Long): List<String> {
        val orphaned = store.deleteScenario(scenarioId)
        notifyChanged()
        return orphaned
    }

    fun recordUsage(scenarioId: Long, timestampMs: Long = System.currentTimeMillis()): DeltaCommitResult =
        store.appendDelta(scenarioId, ScenarioDelta.RecordUsage(timestampMs)).also { notifyChanged() }

    // --- Explicit Isolated Import / Export / Rollback Boundary (No Dual-Writes) ---

    /**
     * Compile a scenario from authoritative Room into the isolated CSG-v1 store.
     * When [verifyRoundTrip] is true, verifies exact `CompleteScenario` equality before persisting.
     */
    suspend fun importScenarioFromRoom(
        scenarioId: Long,
        verifyRoundTrip: Boolean = true,
    ): BackendImportResult? {
        val original: CompleteScenario = database.scenarioDao().getCompleteScenario(scenarioId) ?: return null
        val stats = database.scenarioDao().getScenarioStats(scenarioId).firstOrNull()
        val compiled = ClickDatabaseBridge.compileFromCompleteScenario(original, stats)
        val encoded = compiled.encode()
        if (verifyRoundTrip) {
            val decoded = CompiledScenarioSnapshot.decode(encoded, verifyCrc = true)
            val roundTripped = ClickDatabaseBridge.materializeCompleteScenario(decoded)
            check(original == roundTripped) {
                "CSG-v1 round-trip verification failed for scenario $scenarioId"
            }
        }
        store.putSnapshot(compiled)
        notifyChanged()
        return BackendImportResult(
            scenarioId = scenarioId,
            eventCount = compiled.events.size,
            conditionCount = compiled.conditions.size,
            actionCount = compiled.actions.size,
            blobBytes = encoded.size,
            verifiedRoundTrip = verifyRoundTrip,
        )
    }

    /** Atomically export a CSG-v1 scenario back into authoritative Room (`ClickDatabase`). */
    suspend fun exportScenarioToRoom(
        scenarioId: Long,
        assignNewScenarioId: Boolean = false,
    ): Long? {
        val snapshot = store.loadSnapshot(scenarioId) ?: return null
        return ClickDatabaseBridge.exportToClickDatabase(database, snapshot, assignNewScenarioId)
    }

    /**
     * Safely abandon the isolated CSG-v1 copy for [scenarioId] without touching Room.
     * Returns any image asset paths whose CSG ref count reached zero.
     */
    fun rollbackScenarioToRoom(scenarioId: Long): List<String> = deleteScenario(scenarioId)
}
