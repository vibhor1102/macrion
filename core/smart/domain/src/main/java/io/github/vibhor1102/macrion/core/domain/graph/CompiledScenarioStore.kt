/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import java.io.Closeable
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class CsgUnsupportedVersionException(message: String) : RuntimeException(message)

data class AssetReconciliationReport(
    val scenariosScanned: Int,
    val expectedUniqueAssets: Int,
    val repairedEntries: Int,
    val removedStaleEntries: Int,
)

data class StoreHealthReport(
    val sqliteIntegrityOk: Boolean,
    val scenarioCount: Int,
    val corruptBaseScenarios: List<Long>,
    val scenariosWithCorruptDeltas: List<Long>,
    val driftedAssetRefCount: Int,
    val staleSummaries: List<Long>,
)

/** Application-level statement and payload counters. SQLite paging, indexes, and WAL I/O are excluded. */
data class StoreMetrics(
    val sqlStatements: Long,
    val bytesWritten: Long,
    val bytesRead: Long,
    val compactions: Long,
    val deltasAppended: Long,
)

data class DeltaCommitResult(
    val scenarioId: Long,
    val seq: Long,
    val baseVersion: Long,
    val deltaBytes: Int,
    val compacted: Boolean,
    val revision: ScenarioRevision,
)

data class RecoveryReport(
    val scenarioId: Long,
    val batchesScanned: Int,
    val validBatchesRetained: Int,
    val discardedOrMissingBatches: Long,
    val baseSnapshotValid: Boolean,
)

/** Isolated sidecar. Image counts describe sidecar reachability and never authorize file deletion. */
class CompiledScenarioStore(
    context: Context,
    databaseName: String? = "macrion_csg_store.db",
    private val compactionDeltaThreshold: Int = 64,
    private val compactionByteRatio: Double = 0.5,
    synchronousMode: String = "FULL",
) : Closeable {
    internal val filesDir: File = context.filesDir
    private val syncMode = synchronousMode.uppercase().also {
        require(it == "FULL" || it == "NORMAL") { "Expected FULL or NORMAL synchronization" }
    }

    private val helper = object : SQLiteOpenHelper(context, databaseName, null, STORE_SCHEMA_VERSION, {
        throw CsgCorruptException("SQLite reported corruption in the CSG store $databaseName")
    }) {
        override fun onConfigure(db: SQLiteDatabase) {
            db.setForeignKeyConstraintsEnabled(true)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P && databaseName != null) {
                // The rollback journal keeps one connection on APIs without OpenParams.
                db.execSQL("PRAGMA synchronous=$syncMode")
            }
        }

        override fun onCreate(db: SQLiteDatabase) = createSchema(db)

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion != 1 || newVersion != STORE_SCHEMA_VERSION) {
                throw CsgUnsupportedVersionException("Unsupported CSG migration from $oldVersion to $newVersion")
            }
            migrateV1(db)
        }

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            throw CsgUnsupportedVersionException("CSG store schema v$oldVersion is newer than supported v$newVersion")
        }
    }.apply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && databaseName != null) {
            setOpenParams(SQLiteDatabase.OpenParams.Builder().setSynchronousMode(syncMode).build())
            setWriteAheadLoggingEnabled(true)
        }
    }

    private fun createSchema(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE csg_scenario (
                id INTEGER PRIMARY KEY,
                version INTEGER NOT NULL,
                name TEXT NOT NULL,
                summary_blob BLOB NOT NULL,
                snapshot_bytes INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                incarnation TEXT NOT NULL,
                head_revision INTEGER NOT NULL,
                graph_version INTEGER NOT NULL,
                head_seq INTEGER NOT NULL,
                journal_bytes INTEGER NOT NULL,
                room_anchor TEXT
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE csg_base (
                scenario_id INTEGER PRIMARY KEY REFERENCES csg_scenario(id) ON DELETE CASCADE,
                content_crc32 INTEGER NOT NULL,
                snapshot_blob BLOB NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE csg_delta (
                scenario_id INTEGER NOT NULL,
                seq INTEGER NOT NULL,
                base_version INTEGER NOT NULL,
                crc32 INTEGER NOT NULL,
                payload BLOB NOT NULL,
                PRIMARY KEY (scenario_id, seq),
                FOREIGN KEY (scenario_id) REFERENCES csg_scenario(id) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE TABLE csg_asset_ref (path TEXT PRIMARY KEY, ref_count INTEGER NOT NULL)")
        createScenarioAssets(db)
    }

    init {
        require(compactionDeltaThreshold > 0 && compactionByteRatio > 0.0)
    }

    private val db: SQLiteDatabase get() = helper.writableDatabase
    private val sqlCounter = AtomicLong()
    private val bytesWrittenCounter = AtomicLong()
    private val bytesReadCounter = AtomicLong()
    private val compactionCounter = AtomicLong()
    private val deltaCounter = AtomicLong()

    // Only writer operations use this private graph. Objects returned by read APIs come from disk.
    @Volatile private var appendCache: CachedGraph? = null
    @Volatile internal var afterBaseReadForTest: (() -> Unit)? = null
    @Volatile internal var beforeAppendCommitForTest: (() -> Unit)? = null

    private data class CachedGraph(
        val scenarioId: Long,
        val revision: ScenarioRevision,
        val baseVersion: Long,
        val headSeq: Long,
        val snapshot: CompiledScenarioSnapshot,
    )

    private data class CommittedEdit(
        val result: DeltaCommitResult,
        val summary: ScenarioSummaryHeader,
        val graph: CachedGraph,
    )

    private data class Head(
        val baseVersion: Long,
        val baseBytes: Int,
        val revision: ScenarioRevision,
        val graphVersion: Long,
        val seq: Long,
        val journalBytes: Long,
        val summaryBlob: ByteArray,
        val roomAnchor: String?,
    )

    internal data class ExportGraph(
        val revision: ScenarioRevision,
        val snapshot: CompiledScenarioSnapshot,
        val roomAnchor: String?,
    )

    fun metrics() = StoreMetrics(
        sqlCounter.get(), bytesWrittenCounter.get(), bytesReadCounter.get(),
        compactionCounter.get(), deltaCounter.get(),
    )

    fun resetMetrics() {
        sqlCounter.set(0)
        bytesWrittenCounter.set(0)
        bytesReadCounter.set(0)
        compactionCounter.set(0)
        deltaCounter.set(0)
    }

    /** Insert a new scenario. Explicit deletion followed by insertion always creates a new incarnation. */
    internal fun putSnapshot(snapshot: CompiledScenarioSnapshot, nowMs: Long = System.currentTimeMillis()): Long =
        insertSnapshot(snapshot, roomAnchor = null, nowMs)

    internal fun insertSnapshot(snapshot: CompiledScenarioSnapshot, roomAnchor: String?, nowMs: Long): Long =
        db.transaction {
            check(readHead(this, snapshot.scenarioId) == null) { "CSG scenario ${snapshot.scenarioId} already exists" }
            insertGraph(this, snapshot, roomAnchor, nowMs)
            snapshot.scenarioId
        }

    fun listOverviews(): List<ScenarioSummaryHeader> {
        sqlCounter.incrementAndGet()
        return db.rawQuery("SELECT id, graph_version, summary_blob FROM csg_scenario ORDER BY name ASC", null).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val blob = rows.getBlob(2)
                    bytesReadCounter.addAndGet(blob.size.toLong())
                    add(decodeSummary(rows.getLong(0), rows.getLong(1), blob))
                }
            }
        }
    }

    fun openLazy(scenarioId: Long): LazyScenarioHandle? {
        val head = readHead(db, scenarioId) ?: return null
        val summary = decodeSummary(scenarioId, head)
        return LazyScenarioHandle(summary, head.revision) {
            db.transaction(readOnly = true) {
                val current = requireHead(this, scenarioId, head.revision)
                readGraph(this, scenarioId, current)
            }
        }
    }

    fun loadSnapshot(scenarioId: Long): CompiledScenarioSnapshot? = db.transaction(readOnly = true) {
        val head = readHead(this, scenarioId) ?: return@transaction null
        readGraph(this, scenarioId, head)
    }

    internal fun loadForExport(scenarioId: Long): ExportGraph? = db.transaction(readOnly = true) {
        val head = readHead(this, scenarioId) ?: return@transaction null
        ExportGraph(head.revision, readGraph(this, scenarioId, head), head.roomAnchor)
    }

    internal fun updateRoomAnchor(
        scenarioId: Long,
        revision: ScenarioRevision,
        previous: String,
        next: String,
    ) = db.transaction {
        update(
            "csg_scenario",
            ContentValues().apply { put("room_anchor", next) },
            "id = ? AND incarnation = ? AND room_anchor = ?",
            arrayOf(scenarioId.toString(), revision.incarnation, previous),
        )
        Unit
    }

    fun appendDelta(scenarioId: Long, delta: ScenarioDelta, expectedRevision: ScenarioRevision): DeltaCommitResult =
        append(scenarioId, listOf(delta), expectedRevision).result

    internal fun recordUsage(scenarioId: Long, timestampMs: Long): DeltaCommitResult =
        append(scenarioId, listOf(ScenarioDelta.RecordUsage(timestampMs)), expectedRevision = null).result

    fun appendDeltasBatch(
        scenarioId: Long,
        deltas: List<ScenarioDelta>,
        expectedRevision: ScenarioRevision,
    ): DeltaCommitResult = append(scenarioId, deltas, expectedRevision).result

    internal fun commitEditor(
        scenarioId: Long,
        deltas: List<ScenarioDelta>,
        expectedRevision: ScenarioRevision,
    ): Pair<DeltaCommitResult, LazyScenarioHandle> {
        val edit = append(scenarioId, deltas, expectedRevision)
        return edit.result to LazyScenarioHandle(edit.summary, edit.result.revision) { edit.graph.snapshot }
    }

    private fun append(
        scenarioId: Long,
        deltas: List<ScenarioDelta>,
        expectedRevision: ScenarioRevision?,
    ): CommittedEdit {
        require(deltas.isNotEmpty()) { "Delta batch must not be empty" }
        val committed = db.transaction {
            val head = requireHead(this, scenarioId, expectedRevision)
            val nextSeq = head.seq + 1
            val batch = JournalBatch.encode(scenarioId, head.revision.incarnation, head.baseVersion, nextSeq, deltas)
            val cached = appendCache
            val current = if (cached?.scenarioId == scenarioId && cached.revision == head.revision &&
                cached.baseVersion == head.baseVersion && cached.headSeq == head.seq
            ) cached.snapshot else readGraph(this, scenarioId, head)
            // Validate the actual serialized transaction before acknowledging the save.
            val next = try {
                batch.replay(scenarioId, head.revision.incarnation, head.baseVersion, nextSeq, current)
            } catch (error: CsgCorruptException) {
                throw IllegalArgumentException("Cannot commit the CSG batch: ${error.message}", error)
            }
            val revision = head.revision.copy(number = head.revision.number + 1)
            val recordBytes = head.journalBytes + batch.payload.size
            val rebuildSummary = deltas.any {
                it is ScenarioDelta.UpdateScenarioMeta || it is ScenarioDelta.UpdateEventMeta ||
                    it is ScenarioDelta.ReorderEvents || it is ScenarioDelta.RemoveEvent ||
                    it is ScenarioDelta.RemoveAction || it is ScenarioDelta.RemoveCondition || it is ScenarioDelta.RecordUsage
            }
            val summary = if (rebuildSummary) next.buildSummaryHeader() else decodeSummary(scenarioId, head).copy(version = next.version)
            val compact = nextSeq >= compactionDeltaThreshold || recordBytes > head.baseBytes * compactionByteRatio
            val effective = if (compact) rewriteBase(this, next, summary, revision) else {
                writeJournalRow(this, scenarioId, batch)
                updateGraphRow(this, scenarioId, summaryValues(summary).apply {
                    put("head_revision", revision.number)
                    put("graph_version", next.version)
                    put("head_seq", nextSeq)
                    put("journal_bytes", recordBytes)
                })
                next
            }
            if (deltas.any { it is ScenarioDelta.RemoveEvent || it is ScenarioDelta.RemoveCondition }) {
                setScenarioAssets(this, scenarioId, effective.imagePathRefCounts())
            }
            val cachedGraph = CachedGraph(
                scenarioId, revision, if (compact) effective.version else head.baseVersion,
                if (compact) 0 else nextSeq, effective,
            )
            val result = DeltaCommitResult(scenarioId, nextSeq, head.baseVersion, batch.payload.size, compact, revision)
            beforeAppendCommitForTest?.invoke()
            CommittedEdit(result, summary, cachedGraph)
        }
        appendCache = committed.graph
        deltaCounter.addAndGet(deltas.size.toLong())
        return committed
    }

    /** Fold a complete, verified journal into a new base without changing the logical revision. */
    fun compact(scenarioId: Long): CompiledScenarioSnapshot? = db.transaction {
        val head = readHead(this, scenarioId) ?: return@transaction null
        val current = readGraph(this, scenarioId, head)
        rewriteBase(this, current, current.buildSummaryHeader(), head.revision)
    }

    /** Copies graph-local child IDs. A new Room export allocates fresh Room IDs for every child. */
    fun copyScenario(sourceScenarioId: Long, newScenarioId: Long, newName: String): Long? = db.transaction {
        if (readHead(this, newScenarioId) != null) return@transaction null
        val head = readHead(this, sourceScenarioId) ?: return@transaction null
        val source = readGraph(this, sourceScenarioId, head)
        val copy = source.withMetadata(
            newScenarioId = newScenarioId,
            newName = newName,
            newLastStartMs = 0L,
            newStartCount = 0L,
            nextVersion = 1L,
        )
        insertGraph(this, copy, roomAnchor = null, System.currentTimeMillis())
        newScenarioId
    }

    /** Removes the CSG graph and its index rows. Room and all physical image files keep their ownership. */
    fun deleteScenario(scenarioId: Long): Boolean = db.transaction {
        setScenarioAssets(this, scenarioId, emptyMap())
        delete("csg_delta", "scenario_id = ?", idArgs(scenarioId))
        delete("csg_scenario", "id = ?", idArgs(scenarioId)) == 1
    }

    fun getAssetRefCount(path: String): Int {
        sqlCounter.incrementAndGet()
        return db.rawQuery("SELECT ref_count FROM csg_asset_ref WHERE path = ?", arrayOf(path)).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    fun pendingDeltaCount(scenarioId: Long): Int =
        db.rawQuery("SELECT COUNT(*) FROM csg_delta WHERE scenario_id = ?", idArgs(scenarioId)).use {
            it.moveToFirst()
            it.getInt(0)
        }

    fun reconcileAssetRefs(): AssetReconciliationReport = db.transaction {
        val ids = scenarioIds(this)
        val old = indexedAssets(this)
        val expected = HashMap<String, Int>()
        for (id in ids) {
            val head = requireHead(this, id)
            val counts = readGraph(this, id, head).imagePathRefCounts()
            setScenarioAssets(this, id, counts)
            for ((path, count) in counts) expected.merge(path, count, Int::plus)
        }
        rebuildGlobalAssetIndex(this)
        AssetReconciliationReport(
            ids.size, expected.size, expected.count { old[it.key] != it.value },
            old.keys.count { it !in expected },
        )
    }

    fun healthCheck(): StoreHealthReport = db.transaction(readOnly = true) {
        val integrityOk = rawQuery("PRAGMA quick_check", null).use { rows ->
            rows.moveToFirst() && rows.getString(0).equals("ok", ignoreCase = true)
        }
        val ids = scenarioIds(this)
        val corruptBases = ArrayList<Long>()
        val corruptJournals = ArrayList<Long>()
        val staleSummaries = ArrayList<Long>()
        val expectedAssets = HashMap<String, Int>()
        for (id in ids) {
            val head = requireHead(this, id)
            val base = try {
                readBase(this, id, head)
            } catch (_: CsgCorruptException) {
                corruptBases += id
                continue
            }
            val graph = try {
                replayJournal(this, id, head, base)
            } catch (_: CsgCorruptException) {
                corruptJournals += id
                continue
            }
            try {
                if (decodeSummary(id, head) != graph.buildSummaryHeader()) staleSummaries += id
            } catch (_: CsgCorruptException) {
                staleSummaries += id
            }
            for ((path, count) in graph.imagePathRefCounts()) expectedAssets.merge(path, count, Int::plus)
        }
        val actual = indexedAssets(this)
        StoreHealthReport(
            integrityOk, ids.size, corruptBases, corruptJournals,
            (expectedAssets.keys + actual.keys).count { expectedAssets[it] != actual[it] },
            staleSummaries,
        )
    }

    /**
     * Recover the longest prefix of intact commits. A damaged base is left in place. A repaired
     * journal is compacted and its summary, image ownership, and revision are repaired atomically.
     */
    fun recoverScenario(scenarioId: Long): RecoveryReport = db.transaction {
        val head = readHead(this, scenarioId) ?: return@transaction RecoveryReport(scenarioId, 0, 0, 0, false)
        var graph = try {
            readBase(this, scenarioId, head)
        } catch (_: CsgCorruptException) {
            return@transaction RecoveryReport(scenarioId, 0, 0, 0, false)
        }
        val rows = readJournal(this, scenarioId)
        var retained = 0
        var bytes = 0L
        for (row in rows) {
            if (retained.toLong() >= head.seq) break
            val next = try {
                row.replay(scenarioId, head.revision.incarnation, head.baseVersion, retained.toLong() + 1, graph)
            } catch (_: CsgCorruptException) {
                break
            }
            graph = next
            retained++
            bytes += row.payload.size
        }
        val lost = maxOf(rows.size.toLong(), head.seq) - retained
        val summary = graph.buildSummaryHeader()
        val summaryNeedsRepair = try {
            decodeSummary(scenarioId, head) != summary
        } catch (_: CsgCorruptException) {
            true
        }
        if (lost != 0L || bytes != head.journalBytes || summaryNeedsRepair || graph.version != head.graphVersion) {
            val version = Math.addExact(maxOf(graph.version, head.graphVersion), 1)
            rewriteBase(this, graph, summary, head.revision.copy(number = head.revision.number + 1), version)
        }
        setScenarioAssets(this, scenarioId, graph.imagePathRefCounts())
        rebuildGlobalAssetIndex(this)
        appendCache = null
        RecoveryReport(scenarioId, rows.size, retained, lost, true)
    }

    private fun insertGraph(
        database: SQLiteDatabase,
        snapshot: CompiledScenarioSnapshot,
        roomAnchor: String?,
        nowMs: Long,
    ) {
        val blob = snapshot.encode()
        val values = summaryValues(snapshot.buildSummaryHeader()).apply {
            put("id", snapshot.scenarioId)
            put("version", snapshot.version)
            put("snapshot_bytes", blob.size)
            put("updated_at_ms", nowMs)
            put("incarnation", UUID.randomUUID().toString())
            put("head_revision", 0)
            put("graph_version", snapshot.version)
            put("head_seq", 0)
            put("journal_bytes", 0)
            put("room_anchor", roomAnchor)
        }
        database.insertOrThrow("csg_scenario", null, values)
        sqlCounter.incrementAndGet()
        writeBase(database, snapshot.scenarioId, blob, insert = true)
        setScenarioAssets(database, snapshot.scenarioId, snapshot.imagePathRefCounts())
    }

    private fun requireHead(database: SQLiteDatabase, id: Long, expected: ScenarioRevision? = null): Head {
        val head = readHead(database, id)
        if (head == null || (expected != null && head.revision != expected)) {
            throw CsgEditConflictException("CSG scenario $id changed or was removed. Reopen it before saving.")
        }
        return head
    }

    private fun readHead(database: SQLiteDatabase, id: Long): Head? {
        sqlCounter.incrementAndGet()
        return database.rawQuery(
            "SELECT version, snapshot_bytes, incarnation, head_revision, graph_version, head_seq, journal_bytes, summary_blob, room_anchor " +
                "FROM csg_scenario WHERE id = ?",
            idArgs(id),
        ).use { row ->
            if (!row.moveToFirst()) return null
            val summary = row.getBlob(7)
            bytesReadCounter.addAndGet(summary.size.toLong())
            Head(row.getLong(0), row.getInt(1), ScenarioRevision(row.getString(2), row.getLong(3)),
                row.getLong(4), row.getLong(5), row.getLong(6), summary, row.getString(8))
        }
    }

    private fun decodeSummary(id: Long, head: Head): ScenarioSummaryHeader =
        decodeSummary(id, head.graphVersion, head.summaryBlob)

    private fun decodeSummary(id: Long, graphVersion: Long, blob: ByteArray): ScenarioSummaryHeader =
        ScenarioSummaryHeader.decode(blob).also {
            if (it.scenarioId != id || it.version != graphVersion) {
                throw CsgCorruptException("CSG overview has the wrong scenario ID or revision")
            }
        }

    private fun readGraph(database: SQLiteDatabase, id: Long, head: Head): CompiledScenarioSnapshot {
        val base = readBase(database, id, head)
        afterBaseReadForTest?.invoke()
        return replayJournal(database, id, head, base)
    }

    private fun readBase(database: SQLiteDatabase, id: Long, head: Head): CompiledScenarioSnapshot =
        readBaseBlob(database, id, head.baseVersion, head.baseBytes, "csg_base", "scenario_id")

    private fun readBaseBlob(
        database: SQLiteDatabase,
        id: Long,
        baseVersion: Long,
        size: Int,
        table: String,
        key: String,
    ): CompiledScenarioSnapshot {
        if (size !in CSG_HEADER_SIZE..MAX_SNAPSHOT_BYTES) throw CsgCorruptException("Invalid CSG base size for $id")
        val assembled = if (size <= BASE_CHUNK_BYTES) null else ByteArray(size)
        var offset = 0
        var checksum = 0
        var blob = ByteArray(0)
        while (offset < size) {
            sqlCounter.incrementAndGet()
            database.rawQuery(
                "SELECT SUBSTR(snapshot_blob, ?, $BASE_CHUNK_BYTES), content_crc32 FROM $table WHERE $key = ?",
                arrayOf((offset + 1).toString(), id.toString()),
            ).use { row ->
                if (!row.moveToFirst()) throw CsgCorruptException("Missing CSG base for $id")
                blob = row.getBlob(0)
                checksum = row.getInt(1)
            }
            if (blob.size != minOf(BASE_CHUNK_BYTES, size - offset)) throw CsgCorruptException("Short CSG base for $id")
            bytesReadCounter.addAndGet(blob.size.toLong())
            assembled?.let { blob.copyInto(it, offset) }
            offset += blob.size
        }
        val bytes = assembled ?: blob
        if (computeCrc32(bytes) != checksum) throw CsgCorruptException("Bad CSG base checksum for $id")
        return CompiledScenarioSnapshot.decode(bytes, verifyCrc = false).also {
            if (it.scenarioId != id || it.version != baseVersion) {
                throw CsgCorruptException("CSG base has the wrong scenario ID or version for $id")
            }
        }
    }

    private fun replayJournal(
        database: SQLiteDatabase,
        id: Long,
        head: Head,
        base: CompiledScenarioSnapshot,
    ): CompiledScenarioSnapshot {
        var current = base
        val rows = readJournal(database, id)
        if (rows.size.toLong() != head.seq || rows.sumOf { it.payload.size.toLong() } != head.journalBytes) {
            throw CsgCorruptException("Incomplete or unexpected CSG journal for $id")
        }
        for ((index, row) in rows.withIndex()) {
            current = row.replay(id, head.revision.incarnation, head.baseVersion, index.toLong() + 1, current)
        }
        if (current.version != head.graphVersion) throw CsgCorruptException("CSG journal has the wrong graph revision for $id")
        return current
    }

    private fun readJournal(database: SQLiteDatabase, id: Long, table: String = "csg_delta"): List<JournalBatch> {
        sqlCounter.incrementAndGet()
        return database.rawQuery(
            "SELECT seq, base_version, crc32, payload FROM $table WHERE scenario_id = ? ORDER BY seq", idArgs(id),
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val payload = rows.getBlob(3)
                    bytesReadCounter.addAndGet(payload.size.toLong())
                    add(JournalBatch(rows.getLong(0), rows.getLong(1), rows.getInt(2), payload))
                }
            }
        }
    }

    private fun writeJournalRow(database: SQLiteDatabase, id: Long, batch: JournalBatch) {
        database.insertOrThrow("csg_delta", null, ContentValues().apply {
            put("scenario_id", id)
            put("seq", batch.seq)
            put("base_version", batch.baseVersion)
            put("crc32", batch.crc32)
            put("payload", batch.payload)
        })
        sqlCounter.incrementAndGet()
        bytesWrittenCounter.addAndGet(batch.payload.size.toLong())
    }

    private fun rewriteBase(
        database: SQLiteDatabase,
        current: CompiledScenarioSnapshot,
        summary: ScenarioSummaryHeader,
        revision: ScenarioRevision,
        version: Long = current.version,
    ): CompiledScenarioSnapshot {
        // Re-intern only live strings so interim rename values do not accumulate across compactions.
        val compacted = ClickDatabaseBridge.compileFromCompleteScenario(
            ClickDatabaseBridge.materializeCompleteScenario(current),
            version = version,
        ).withMetadata(
            newLastStartMs = current.lastStartTimestampMs,
            newStartCount = current.startCount,
            nextVersion = version,
        )
        val blob = compacted.encode()
        updateGraphRow(database, current.scenarioId, summaryValues(summary.copy(version = compacted.version)).apply {
            put("version", compacted.version)
            put("snapshot_bytes", blob.size)
            put("head_revision", revision.number)
            put("graph_version", version)
            put("head_seq", 0)
            put("journal_bytes", 0)
        })
        writeBase(database, current.scenarioId, blob, insert = false)
        database.delete("csg_delta", "scenario_id = ?", idArgs(current.scenarioId))
        sqlCounter.incrementAndGet()
        compactionCounter.incrementAndGet()
        return compacted
    }

    private fun writeBase(database: SQLiteDatabase, id: Long, blob: ByteArray, insert: Boolean) {
        require(blob.size <= MAX_SNAPSHOT_BYTES) { "CSG base exceeds $MAX_SNAPSHOT_BYTES bytes" }
        val values = ContentValues().apply {
            put("content_crc32", computeCrc32(blob))
            put("snapshot_blob", blob)
        }
        if (insert) {
            values.put("scenario_id", id)
            database.insertOrThrow("csg_base", null, values)
        } else {
            check(database.update("csg_base", values, "scenario_id = ?", idArgs(id)) == 1)
        }
        sqlCounter.incrementAndGet()
        bytesWrittenCounter.addAndGet(blob.size.toLong())
    }

    private fun updateGraphRow(database: SQLiteDatabase, id: Long, values: ContentValues) {
        check(database.update("csg_scenario", values, "id = ?", idArgs(id)) == 1)
        sqlCounter.incrementAndGet()
    }

    private fun summaryValues(summary: ScenarioSummaryHeader): ContentValues {
        val blob = summary.encode()
        bytesWrittenCounter.addAndGet(blob.size.toLong())
        return ContentValues().apply {
            put("name", summary.name)
            put("summary_blob", blob)
            put("updated_at_ms", System.currentTimeMillis())
        }
    }

    private fun createScenarioAssets(database: SQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE csg_scenario_asset (
                scenario_id INTEGER NOT NULL REFERENCES csg_scenario(id) ON DELETE CASCADE,
                path TEXT NOT NULL,
                ref_count INTEGER NOT NULL CHECK (ref_count > 0),
                PRIMARY KEY (scenario_id, path)
            )
            """.trimIndent(),
        )
        database.execSQL(
            """
            CREATE TRIGGER csg_asset_add AFTER INSERT ON csg_scenario_asset BEGIN
                INSERT OR IGNORE INTO csg_asset_ref (path, ref_count) VALUES (NEW.path, 0);
                UPDATE csg_asset_ref SET ref_count = ref_count + NEW.ref_count WHERE path = NEW.path;
            END
            """.trimIndent(),
        )
        database.execSQL(
            """
            CREATE TRIGGER csg_asset_remove AFTER DELETE ON csg_scenario_asset BEGIN
                UPDATE csg_asset_ref SET ref_count = ref_count - OLD.ref_count WHERE path = OLD.path;
                DELETE FROM csg_asset_ref WHERE path = OLD.path AND ref_count <= 0;
            END
            """.trimIndent(),
        )
    }

    private fun setScenarioAssets(database: SQLiteDatabase, id: Long, counts: Map<String, Int>) {
        database.delete("csg_scenario_asset", "scenario_id = ?", idArgs(id))
        sqlCounter.incrementAndGet()
        if (counts.isEmpty()) return
        database.compileStatement("INSERT INTO csg_scenario_asset VALUES (?, ?, ?)").use { stmt ->
            stmt.bindLong(1, id)
            for ((path, count) in counts) {
                stmt.bindString(2, path)
                stmt.bindLong(3, count.toLong())
                stmt.executeInsert()
                sqlCounter.incrementAndGet()
            }
        }
    }

    private fun rebuildGlobalAssetIndex(database: SQLiteDatabase) {
        database.delete("csg_asset_ref", null, null)
        database.execSQL(
            "INSERT INTO csg_asset_ref SELECT path, SUM(ref_count) FROM csg_scenario_asset GROUP BY path",
        )
        sqlCounter.addAndGet(2)
    }

    private fun indexedAssets(database: SQLiteDatabase): Map<String, Int> =
        database.rawQuery("SELECT path, ref_count FROM csg_asset_ref", null).use { rows ->
            buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getInt(1)) }
        }

    private fun scenarioIds(database: SQLiteDatabase): List<Long> =
        database.rawQuery("SELECT id FROM csg_scenario ORDER BY id", null).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getLong(0)) }
        }

    private fun migrateV1(database: SQLiteDatabase) {
        database.execSQL("ALTER TABLE csg_scenario RENAME TO csg_scenario_v1")
        database.execSQL("ALTER TABLE csg_delta RENAME TO csg_delta_v1")
        database.execSQL("ALTER TABLE csg_asset_ref RENAME TO csg_asset_ref_v1")
        database.rawQuery(
            "SELECT 1 FROM csg_delta_v1 d LEFT JOIN csg_scenario_v1 s ON s.id = d.scenario_id WHERE s.id IS NULL LIMIT 1",
            null,
        ).use { if (it.moveToFirst()) throw CsgCorruptException("The v1 journal contains edits with no base") }
        createSchema(database)
        val bases = database.rawQuery(
            "SELECT id, version, LENGTH(snapshot_blob) FROM csg_scenario_v1 ORDER BY id", null,
        ).use { rows ->
            buildList { while (rows.moveToNext()) add(Triple(rows.getLong(0), rows.getLong(1), rows.getInt(2))) }
        }
        for ((id, version, size) in bases) {
            val base = readBaseBlob(database, id, version, size, "csg_scenario_v1", "id")
            val rows = readJournal(database, id, "csg_delta_v1")
            val frames = rows.mapIndexed { index, row ->
                if (row.seq != index.toLong() + 1) throw CsgCorruptException("Incomplete v1 journal for $id")
                DeltaFrame(row.seq, row.baseVersion, row.crc32, row.payload)
            }
            // v1 had no stored batch boundaries. Migrate only intact logs as complete snapshots.
            val graph = applyDeltas(base, frames)
            val complete = ClickDatabaseBridge.materializeCompleteScenario(graph)
            complete.requireLocalChildIds()
            val safe = CompiledImageFiles(filesDir).isolateForMigration(complete)
            val snapshot = ClickDatabaseBridge.compileFromCompleteScenario(safe, version = graph.version).withMetadata(
                newLastStartMs = graph.lastStartTimestampMs,
                newStartCount = graph.startCount,
                nextVersion = graph.version,
            )
            insertGraph(database, snapshot, roomAnchor = null, System.currentTimeMillis())
        }
        database.execSQL("DROP TABLE csg_delta_v1")
        database.execSQL("DROP TABLE csg_scenario_v1")
        database.execSQL("DROP TABLE csg_asset_ref_v1")
    }

    internal fun corruptAssetRefForTest(path: String, refCount: Int?) {
        if (refCount == null) db.delete("csg_asset_ref", "path = ?", arrayOf(path))
        else db.insertWithOnConflict("csg_asset_ref", null, ContentValues().apply {
            put("path", path)
            put("ref_count", refCount)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    internal fun injectRawDeltaForTest(scenarioId: Long, seq: Long, baseVersion: Long, crc32: Int, payload: ByteArray) {
        db.transaction {
            writeJournalRow(this, scenarioId, JournalBatch(seq, baseVersion, crc32, payload))
            appendCache = null
        }
    }

    internal fun writerSynchronousModeForTest(): Int = db.transaction {
        rawQuery("PRAGMA synchronous", null).use { rows ->
            check(rows.moveToFirst())
            rows.getInt(0)
        }
    }

    private inline fun <T> SQLiteDatabase.transaction(readOnly: Boolean = false, block: SQLiteDatabase.() -> T): T {
        if (readOnly && Build.VERSION.SDK_INT >= 35) beginTransactionReadOnly()
        else beginTransactionNonExclusive()
        try {
            return block().also { setTransactionSuccessful() }
        } finally {
            endTransaction()
        }
    }

    override fun close() = helper.close()

    private companion object {
        const val STORE_SCHEMA_VERSION = 2
        const val BASE_CHUNK_BYTES = 512 * 1024
        const val MAX_SNAPSHOT_BYTES = 64 * 1024 * 1024
        fun idArgs(id: Long): Array<String> = arrayOf(id.toString())
    }
}
