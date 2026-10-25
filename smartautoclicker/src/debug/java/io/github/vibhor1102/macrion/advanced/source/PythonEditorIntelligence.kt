/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.util.Log
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.lang.completion.CompletionItem
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticDetail
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticRegion
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticsContainer
import io.github.rosemoe.sora.widget.CodeEditor
import java.io.File
import java.util.UUID
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

internal enum class PythonAnalysisStatus { STARTING, READY, UNAVAILABLE }
internal data class PythonCallHint(val signature: String?, val documentation: String?)
private data class PythonEditorProject(val path: String, val otherFiles: Map<String, String>)
private data class PythonEditorSnapshot(val source: String, val line: Int, val column: Int,
    val project: PythonEditorProject = PythonEditorProject("program.py", emptyMap())) {
    fun files() = project.otherFiles + (project.path to source)
}

/** Owns one editor's private analysis workspace and native process; never executes its Python. */
internal class PythonEditorIntelligence(private val editor: CodeEditor, private val api: AdvancedPythonApi) : AutoCloseable {
    val semantic = PythonSemanticStyles()
    var onHint: (PythonCallHint) -> Unit = {}
    var onStatus: (PythonAnalysisStatus) -> Unit = {}
    @Volatile var lastAppliedSource: String? = null
        private set
    @Volatile var lastAppliedFile: String? = null
        private set
    @Volatile var lastHint = PythonCallHint(null, null)
        private set
    @Volatile var status = PythonAnalysisStatus.STARTING
        private set
    private val closed = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val current = AtomicReference(PythonEditorSnapshot("", 0, 0))
    private val worker = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val context = editor.context.applicationContext
    private val directory = File(context.cacheDir, "python-editor-${UUID.randomUUID()}")
    @Volatile private var server: TyLanguageServer? = null
    private var analysis: ScheduledFuture<*>? = null
    private var hints: ScheduledFuture<*>? = null
    private var project = PythonEditorProject("program.py", emptyMap())
    private var started = false

    /** Called on the UI thread; active typing is read directly from Sora, not a delayed Flow. */
    fun setProject(path: String, files: Map<String, String>) {
        val others = files.filterKeys { it != path }.let {
            if (path != "program.py" && "program.py" !in it) it + ("program.py" to "") else it
        }
        val next = PythonEditorProject(path, others)
        if (next == project) return
        project = next
        if (started) {
            lastHint = PythonCallHint(null, null)
            onHint(lastHint)
            update(force = true)
        }
    }

    fun start() {
        started = true
        editor.subscribeEvent(ContentChangeEvent::class.java) { _, _ -> update() }
        editor.subscribeEvent(SelectionChangeEvent::class.java) { _, _ -> update() }
        update(force = true)
    }

    private fun update(force: Boolean = false) {
        if (closed.get()) return
        val next = PythonEditorSnapshot(editor.text.toString(), editor.cursor.leftLine, editor.cursor.leftColumn, project)
        val previous = current.getAndSet(next)
        if (force || previous.source != next.source || previous.project != next.project) {
            semantic.clear()
            editor.setDiagnostics(null)
            lastAppliedSource = null
            lastAppliedFile = null
            analysis?.cancel(false)
            analysis = worker.schedule({ guarded {
                if (!sameDocument(current.get(), next)) return@guarded
                val client = client()
                client.project(next.files(), next.project.path)
                val diagnostics = client.request("textDocument/diagnostic", client.documentParams()).optJSONArray("items") ?: JSONArray()
                val tokens = client.request("textDocument/semanticTokens/full", client.documentParams()).optJSONArray("data") ?: JSONArray()
                editor.postInLifecycle {
                    if (!closed.get() && sameDocument(current.get(), next)) {
                        semantic.update(tokens, client.semanticTypes)
                        editor.setDiagnostics(pythonDiagnostics(next.source, diagnostics))
                        editor.styles?.let(editor::setStyles)
                        lastAppliedSource = next.source
                        lastAppliedFile = next.project.path
                    }
                }
            } }, 220, TimeUnit.MILLISECONDS)
        }
        if (force || previous != next) {
            hints?.cancel(false)
            hints = worker.schedule({ guarded {
                if (current.get() != next) return@guarded
                val client = client()
                client.project(next.files(), next.project.path)
                val result = client.request("textDocument/signatureHelp", client.position(next.line, next.column))
                val signatures = result.optJSONArray("signatures") ?: JSONArray()
                val selected = signatures.optJSONObject(result.optInt("activeSignature", 0))
                val signature = selected?.optString("label")?.takeIf(String::isNotBlank)
                val doc = selected?.opt("documentation").let(::pythonDocumentation)
                editor.postInLifecycle {
                    if (!closed.get() && current.get() == next) {
                        lastHint = PythonCallHint(signature, doc)
                        onHint(lastHint)
                    }
                }
            } }, 100, TimeUnit.MILLISECONDS)
        }
    }

    /** Called only on Sora's completion thread, never its UI/input thread. */
    fun resourceArgument(source: String, candidate: PythonResourceCursor): PythonResourceCursor? {
        if (closed.get() || failed.get()) return null
        val snapshot = current.get()
        val future = try { worker.submit<PythonResourceCursor?> {
            if (closed.get() || snapshot.source != source || !sameDocument(current.get(), snapshot)) return@submit null
            try {
                val client = client()
                client.project(snapshot.files(), snapshot.project.path)
                val result = client.resourceArgument(api, source, candidate)
                if (sameDocument(current.get(), snapshot)) result else null
            } catch (error: Exception) {
                unavailable(error)
                null
            }
        } } catch (_: RejectedExecutionException) { return null }
        return try { future.get(3, TimeUnit.SECONDS) }
        catch (_: InterruptedException) { future.cancel(false); Thread.currentThread().interrupt(); null }
        catch (_: Exception) { future.cancel(false); null }
    }

    fun completionGuard(source: String): () -> Boolean {
        val snapshot = current.get()
        return { !closed.get() && snapshot.source == source && sameDocument(current.get(), snapshot) }
    }

    /** Called only on Sora's completion thread, never its UI/input thread. */
    fun complete(source: String, line: Int, column: Int): List<CompletionItem>? {
        if (closed.get() || failed.get()) return null
        val snapshot = current.get()
        val future = try { worker.submit<List<CompletionItem>?> {
            if (closed.get() || snapshot.source != source || !sameDocument(current.get(), snapshot)) return@submit emptyList()
            try {
                val client = client()
                client.project(snapshot.files(), snapshot.project.path)
                val result = client.requestValue("textDocument/completion", client.position(line, column))
                val items = if (result is JSONArray) result else (result as? JSONObject)?.optJSONArray("items") ?: JSONArray()
                if (!sameDocument(current.get(), snapshot)) emptyList()
                else {
                    val macroMember = api.cursor(source, pythonOffset(source,
                        JSONObject().put("line", line).put("character", column))).prefix != null
                    (0 until items.length()).map { PythonLanguageCompletion(source, items.getJSONObject(it), line, column, api,
                        macroMember, isCurrent = { !closed.get() && sameDocument(current.get(), snapshot) }) }
                }
            } catch (error: Exception) {
                unavailable(error)
                null
            }
        } } catch (_: RejectedExecutionException) { return null }
        return try { future.get(3, TimeUnit.SECONDS) }
        catch (_: InterruptedException) { future.cancel(false); Thread.currentThread().interrupt(); null }
        catch (_: Exception) { future.cancel(false); null }
    }

    private fun client(): TyLanguageServer {
        server?.let { return it }
        check(!closed.get() && !failed.get()) { "Python analysis is closed" }
        check(directory.mkdirs()) { "Cannot prepare the Python analysis workspace" }
        prepareTyWorkspace(context, directory)
        val binary = File(context.applicationInfo.nativeLibraryDir, "libmacrion_ty.so")
        check(binary.isFile) { "This build has no bundled Python analysis engine" }
        val created = TyLanguageServer(binary, directory)
        if (closed.get()) { created.close(); directory.deleteRecursively(); error("Python analysis closed during startup") }
        server = created
        created.initialize()
        status = PythonAnalysisStatus.READY
        editor.postInLifecycle { if (!closed.get()) onStatus(status) }
        return created
    }

    private fun sameDocument(left: PythonEditorSnapshot, right: PythonEditorSnapshot) =
        left.source == right.source && left.project == right.project

    private inline fun guarded(action: () -> Unit) {
        if (!closed.get() && !failed.get()) try { action() } catch (error: Exception) { unavailable(error) }
    }

    private fun unavailable(error: Exception) {
        if (closed.get() || !failed.compareAndSet(false, true)) return
        status = PythonAnalysisStatus.UNAVAILABLE
        Log.w("MacrionPythonEditor", "Python analysis unavailable", error)
        runCatching { server?.close() }
        server = null
        editor.postInLifecycle {
            if (!closed.get()) { onStatus(status); onHint(PythonCallHint(null, null)) }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        analysis?.cancel(false)
        hints?.cancel(false)
        worker.shutdownNow()
        Thread({
            runCatching { server?.close() }
            server = null
            // Allow a startup already in progress to observe cancellation before cleanup.
            worker.awaitTermination(10, TimeUnit.SECONDS)
            directory.deleteRecursively()
        }, "MacrionPythonClose").start()
    }
}

internal fun TyLanguageServer.position(line: Int, column: Int) = documentParams()
    .put("position", JSONObject().put("line", line).put("character", column))

internal fun pythonDocumentation(value: Any?): String? = when (value) {
    is String -> value
    is JSONObject -> value.optString("value")
    else -> null
}?.takeIf(String::isNotBlank)

/** LSP positions count UTF-16 code units, the same units used by Sora's indexer. */
internal fun pythonOffset(source: String, position: JSONObject): Int {
    val line = position.getInt("line")
    val column = position.getInt("character")
    require(line >= 0 && column >= 0)
    var start = 0
    repeat(line) { start = source.indexOf('\n', start).takeIf { it >= 0 }?.plus(1) ?: error("Invalid Python result line") }
    val end = source.indexOf('\n', start).let { if (it < 0) source.length else it }
    require(start + column <= end) { "Invalid Python result column" }
    return start + column
}

internal fun pythonDiagnostics(source: String, items: JSONArray) = DiagnosticsContainer().apply {
    for (index in 0 until items.length()) {
        val item = items.getJSONObject(index)
        val range = item.getJSONObject("range")
        val start = pythonOffset(source, range.getJSONObject("start"))
        val end = pythonOffset(source, range.getJSONObject("end"))
        val severity = when (item.optInt("severity", 1)) {
            1 -> DiagnosticRegion.SEVERITY_ERROR
            2 -> DiagnosticRegion.SEVERITY_WARNING
            else -> DiagnosticRegion.SEVERITY_TYPO
        }
        addDiagnostic(DiagnosticRegion(start, maxOf(start, end), severity, index.toLong(),
            DiagnosticDetail(item.getString("message"))))
    }
}
