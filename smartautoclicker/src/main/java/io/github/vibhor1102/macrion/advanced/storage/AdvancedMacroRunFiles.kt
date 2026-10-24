/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.storage

import androidx.core.util.AtomicFile
import java.io.File
import org.json.JSONObject

/** Mutable runtime files never live inside a published source revision. Call on I/O. */
class AdvancedMacroRunFiles internal constructor(
    val macroId: String,
    val revision: Long,
    val runId: String,
    val dataDirectory: File,
    val logDirectory: File,
    private val startedAtMs: Long,
) {
    private var finished = false

    internal fun start() = write("starting", null)

    fun finish(status: String, finishedAtMs: Long = System.currentTimeMillis()) {
        require(status in setOf("completed", "stopped", "error")) { "Invalid macro run outcome" }
        require(finishedAtMs >= 0) { "Invalid run finish timestamp" }
        if (finished) return
        write(status, finishedAtMs)
        finished = true
    }

    private fun write(status: String, finishedAtMs: Long?) {
        val bytes = JSONObject().put("macroId", macroId).put("revision", revision).put("runId", runId)
            .put("startedAtMs", startedAtMs).put("status", status)
            .also { json -> finishedAtMs?.let { json.put("finishedAtMs", it) } }.toString().toByteArray(Charsets.UTF_8)
        val atomic = AtomicFile(File(logDirectory, "run.json"))
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
            atomic.finishWrite(output)
            check(atomic.openRead().use { AdvancedMacroFormat.readBounded(it, 4096) }.contentEquals(bytes)) {
                "Unable to save the run record"
            }
        } catch (failure: Exception) {
            atomic.failWrite(output)
            throw failure
        }
    }
}
