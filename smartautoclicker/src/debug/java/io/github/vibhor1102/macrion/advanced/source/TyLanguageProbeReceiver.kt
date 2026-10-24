/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/** Shell/DUMP-permission-only diagnostic. Never opens or executes an authored macro. */
class TyLanguageProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra("run")?.takeIf { it.matches(Regex("[a-f0-9]{32}")) } ?: return
        if (!running.compareAndSet(false, true)) return
        val pending = goAsync()
        val app = context.applicationContext
        Thread({
            val directory = File(app.cacheDir, "ty-language-probe-$token")
            val report = JSONObject().put("version", "0.0.91").put("scope", "app UID; generated documents only")
            try {
                check(directory.mkdirs()) { "Cannot create the diagnostic workspace" }
                val binary = File(app.applicationInfo.nativeLibraryDir, "libmacrion_ty.so")
                check(binary.isFile) { "This APK has no ty binary; deploy with --ty-probe" }
                report.put("binaryBytes", binary.length())
                prepareWorkspace(app, directory)
                val versionStart = SystemClock.elapsedRealtimeNanos()
                val version = ProcessBuilder(binary.path, "--version").directory(directory).redirectErrorStream(true).start()
                try {
                    check(version.waitFor(5, TimeUnit.SECONDS)) { "ty --version timed out" }
                    val output = version.inputStream.bufferedReader().readText().trim()
                    check(version.exitValue() == 0 && output.startsWith("ty 0.0.91")) { "ty startup failed: $output" }
                    report.put("versionOutput", output).put("versionStartupMs", millisSince(versionStart))
                } finally { version.destroyForcibly() }
                runLanguageChecks(binary, directory, report)
            } catch (error: Exception) {
                report.put("passed", false).put("error", "${error.javaClass.simpleName}: ${error.message}")
                val stderr = File(directory, "server-stderr.log")
                if (stderr.isFile) report.put("stderr", stderr.readText().takeLast(2000))
            } finally {
                // Only this invocation's synthetic documents are removed.
                directory.deleteRecursively()
                Log.i(TAG, "SUMMARY $token $report")
                running.set(false)
                pending.finish()
            }
        }, "MacrionTyProbe").start()
    }

    companion object {
        private const val TAG = "MacrionTyProbe"
        private val running = AtomicBoolean(false)
    }
}

private fun prepareWorkspace(context: Context, directory: File) {
    File(directory, "ty.toml").writeText("[environment]\npython-version = \"3.14\"\npython-platform = \"android\"\n")
    for (asset in listOf("__builtins__.pyi", "macrion/__init__.pyi")) {
        val target = File(directory, asset)
        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
        context.assets.open(asset).use { source -> target.outputStream().use { output -> source.copyTo(output) } }
    }
    File(directory, "helper.py").writeText("class Unit:\n    def move(self, x: float, y: float) -> None:\n        pass\n")
    File(directory, "program.py").writeText("pass\n")
}

private fun runLanguageChecks(binary: File, directory: File, report: JSONObject) {
    val checks = JSONArray()
    report.put("checks", checks)
    TyProbeSession(binary, directory).use { server ->
        val semantic = JSONObject().put("requests", JSONObject().put("full", true))
            .put("formats", JSONArray().put("relative"))
            .put("tokenTypes", JSONArray(listOf("namespace", "type", "class", "enum", "interface", "struct",
                "typeParameter", "parameter", "variable", "property", "enumMember", "event", "function",
                "method", "macro", "keyword", "modifier", "comment", "string", "number", "regexp", "operator", "decorator")))
            .put("tokenModifiers", JSONArray(listOf("declaration", "definition", "readonly", "static", "deprecated",
                "abstract", "async", "modification", "documentation", "defaultLibrary")))
        val client = JSONObject().put("general", JSONObject().put("positionEncodings", JSONArray().put("utf-16")))
            .put("textDocument", JSONObject()
                .put("completion", JSONObject().put("completionItem", JSONObject().put("snippetSupport", false)))
                .put("diagnostic", JSONObject().put("dynamicRegistration", false)).put("semanticTokens", semantic))
        val start = SystemClock.elapsedRealtimeNanos()
        val capabilities = server.request("initialize", JSONObject()
            .put("processId", JSONObject.NULL).put("rootUri", directory.toURI().toString())
            .put("workspaceFolders", JSONArray().put(JSONObject().put("uri", directory.toURI().toString()).put("name", "fixture")))
            .put("capabilities", client))
        report.put("initializeMs", millisSince(start)).put("serverInfo", capabilities.optJSONObject("serverInfo"))
        server.notify("initialized", JSONObject())

        fun completion(name: String, code: String, expected: Set<String>) {
            server.document(code)
            val requestStart = SystemClock.elapsedRealtimeNanos()
            val result = server.requestValue("textDocument/completion", server.atCursor(code))
            val items = if (result is JSONArray) result else (result as? JSONObject)?.optJSONArray("items") ?: JSONArray()
            val labels = (0 until items.length()).map { items.getJSONObject(it).getString("label").substringBefore('(') }.toSet()
            checks.put(JSONObject().put("name", name).put("passed", labels.containsAll(expected))
                .put("ms", millisSince(requestStart)).put("count", labels.size)
                .put("expected", JSONArray(expected.toList())).put("found", JSONArray(expected.filter { it in labels })))
        }
        completion("inferred string methods", "def label() -> str:\n    return 'ready'\nvalue = label()\nvalue.", setOf("upper", "strip"))
        completion("implicit Macrion builtins", "macro.", setOf("tap", "sleep", "detect_number"))
        completion("authored class", "class Patrol:\n    def run(self, rounds: int) -> None:\n        pass\npatrol = Patrol()\npatrol.", setOf("run"))
        completion("owned helper module", "from helper import Unit\nunit = Unit()\nunit.", setOf("move"))

        val call = "macro.tap("
        server.document(call)
        var requestStart = SystemClock.elapsedRealtimeNanos()
        val signatures = server.request("textDocument/signatureHelp", server.atCursor(call)).optJSONArray("signatures") ?: JSONArray()
        checks.put(JSONObject().put("name", "Macrion argument help").put("ms", millisSince(requestStart))
            .put("passed", signatures.length() > 0 && signatures.getJSONObject(0).optString("label").contains("duration")))

        server.document("count: int = 'wrong'\n")
        requestStart = SystemClock.elapsedRealtimeNanos()
        val errors = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        checks.put(JSONObject().put("name", "type error diagnostics").put("ms", millisSince(requestStart))
            .put("passed", (0 until errors.length()).any { errors.getJSONObject(it).optInt("severity") == 1 &&
                errors.getJSONObject(it).optString("message").contains("int") })
            .put("messages", JSONArray((0 until errors.length()).map { errors.getJSONObject(it).optString("message").take(240) })))

        server.document("macro.sleep(0.1)\n")
        val clean = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        checks.put(JSONObject().put("name", "implicit macro has no false errors")
            .put("passed", (0 until clean.length()).none { clean.getJSONObject(it).optInt("severity") == 1 }))

        requestStart = SystemClock.elapsedRealtimeNanos()
        val tokens = server.request("textDocument/semanticTokens/full", server.documentParams()).optJSONArray("data") ?: JSONArray()
        checks.put(JSONObject().put("name", "semantic highlighting").put("ms", millisSince(requestStart))
            .put("passed", tokens.length() > 0).put("tokens", tokens.length() / 5))

        val large = buildString {
            repeat(500) { append("def action_$it(value: str) -> str:\n    return value.upper()\n\n") }
            append("value = action_499('ready')\nvalue.")
        }
        completion("1500-line unsaved document", large, setOf("upper", "strip"))
        report.put("serverMemory", server.memory())
        val stopStart = SystemClock.elapsedRealtimeNanos()
        server.requestValue("shutdown", JSONObject.NULL)
        server.notify("exit", JSONObject.NULL)
        report.put("cleanShutdown", server.waitForExit()).put("shutdownMs", millisSince(stopStart))
    }
    report.put("passed", (0 until checks.length()).all { checks.getJSONObject(it).getBoolean("passed") } &&
        report.optBoolean("cleanShutdown"))
}

/** Minimal bounded LSP test client, intentionally separate from the production editor. */
private class TyProbeSession(binary: File, private val directory: File) : AutoCloseable {
    private val pidFile = File(directory, "server.pid")
    private val process = ProcessBuilder("/system/bin/sh", "-c", "echo \$\$ > \"\$1\"; exec \"\$2\" server",
        "macrion-ty-probe", pidFile.path, binary.path).directory(directory)
        .redirectError(File(directory, "server-stderr.log")).apply {
            environment()["RAYON_NUM_THREADS"] = "2"
            environment()["TMPDIR"] = directory.path
            environment()["XDG_CACHE_HOME"] = File(directory, "cache").path
        }.start()
    private val reader = process.inputStream.buffered()
    private val executor = Executors.newSingleThreadExecutor()
    private var sequence = 0
    private var version = 0
    private val uri = File(directory, "program.py").toURI().toString()

    fun document(code: String) {
        version++
        if (version == 1) notify("textDocument/didOpen", JSONObject().put("textDocument", JSONObject()
            .put("uri", uri).put("languageId", "python").put("version", version).put("text", code)))
        else notify("textDocument/didChange", JSONObject().put("textDocument", JSONObject().put("uri", uri).put("version", version))
            .put("contentChanges", JSONArray().put(JSONObject().put("text", code))))
    }

    fun documentParams() = JSONObject().put("textDocument", JSONObject().put("uri", uri))
    fun atCursor(code: String) = documentParams().put("position", JSONObject()
        .put("line", code.count { it == '\n' }).put("character", code.substringAfterLast('\n').length))

    fun notify(method: String, params: Any) = send(JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params))
    fun request(method: String, params: Any): JSONObject = requestValue(method, params) as? JSONObject ?: JSONObject()
    fun requestValue(method: String, params: Any): Any {
        val id = ++sequence
        send(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params))
        return executor.submit<Any> {
            while (true) {
                val message = readMessage(reader)
                if (message.has("method") && message.has("id")) {
                    val result = if (message.getString("method") == "workspace/configuration") {
                        val items = message.optJSONObject("params")?.optJSONArray("items") ?: JSONArray()
                        JSONArray(List(items.length()) { JSONObject.NULL })
                    } else JSONObject.NULL
                    send(JSONObject().put("jsonrpc", "2.0").put("id", message.get("id")).put("result", result))
                } else if (message.optInt("id", -1) == id) {
                    check(!message.has("error")) { "$method: ${message.get("error")}" }
                    return@submit message.opt("result") ?: JSONObject.NULL
                }
            }
            @Suppress("UNREACHABLE_CODE") JSONObject.NULL
        }.get(8, TimeUnit.SECONDS)
    }

    fun memory(): JSONObject {
        val result = JSONObject().put("rayonThreads", 2)
        val pid = pidFile.readText().trim().takeIf { it.matches(Regex("[0-9]+")) } ?: return result
        runCatching {
            File("/proc/$pid/status").readLines().filter { it.startsWith("VmRSS:") || it.startsWith("VmHWM:") }
                .forEach { result.put(it.substringBefore(':'), it.substringAfter(':').trim()) }
        }.onFailure { result.put("unavailable", it.javaClass.simpleName) }
        return result
    }

    fun waitForExit() = process.waitFor(3, TimeUnit.SECONDS) && process.exitValue() == 0
    override fun close() {
        process.destroyForcibly()
        reader.close()
        process.outputStream.close()
        executor.shutdownNow()
    }

    @Synchronized private fun send(message: JSONObject) {
        val bytes = message.toString().toByteArray(Charsets.UTF_8)
        process.outputStream.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
        process.outputStream.write(bytes)
        process.outputStream.flush()
    }
}

private fun readMessage(input: InputStream): JSONObject {
    val header = StringBuilder()
    while (!header.endsWith("\r\n\r\n")) {
        val byte = input.read()
        check(byte >= 0 && header.length < 8192) { "ty ended its output or sent an invalid LSP header" }
        header.append(byte.toChar())
    }
    val length = Regex("(?im)^Content-Length: ([0-9]+)").find(header)?.groupValues?.get(1)?.toInt()
    check(length != null && length in 1..8_388_608) { "Invalid LSP message length" }
    val bytes = ByteArray(length)
    var read = 0
    while (read < length) {
        val count = input.read(bytes, read, length - read)
        check(count > 0) { "ty ended a partial LSP response" }
        read += count
    }
    return JSONObject(String(bytes, Charsets.UTF_8))
}

private fun millisSince(startNanos: Long) = (SystemClock.elapsedRealtimeNanos() - startNanos) / 1_000_000.0
