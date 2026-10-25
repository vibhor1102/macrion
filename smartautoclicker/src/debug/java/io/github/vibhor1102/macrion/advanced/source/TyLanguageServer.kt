/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

internal fun prepareTyWorkspace(context: Context, directory: File) {
    File(directory, "ty.toml").writeText("[environment]\npython-version = \"3.14\"\npython-platform = \"android\"\n")
    for (asset in listOf("__builtins__.pyi", "macrion/__init__.pyi")) {
        val target = File(directory, asset)
        check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
        context.assets.open(asset).use { source -> target.outputStream().use { output -> source.copyTo(output) } }
    }
    File(directory, "program.py").writeText("pass\n")
}


/** Bounded stdio LSP transport shared by authoring and its on-device regression check. */
internal class TyLanguageServer(binary: File, private val directory: File) : AutoCloseable {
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
    private data class OpenDocument(val source: String, val version: Int)
    private val documents = mutableMapOf<String, OpenDocument>()
    private val workspace = PythonAnalysisWorkspace(directory)
    private var activeFile = "program.py"
    private fun uri(path: String) = File(directory, path).toURI().toString()


    var semanticTypes: List<String> = emptyList()
        private set

    fun initialize(): JSONObject {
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
        val response = request("initialize", JSONObject()
            .put("processId", JSONObject.NULL).put("rootUri", directory.toURI().toString())
            .put("workspaceFolders", JSONArray().put(JSONObject().put("uri", directory.toURI().toString()).put("name", "fixture")))
            .put("capabilities", client))
        val legend = response.optJSONObject("capabilities")?.optJSONObject("semanticTokensProvider")
            ?.optJSONObject("legend")?.optJSONArray("tokenTypes") ?: JSONArray()
        semanticTypes = (0 until legend.length()).map(legend::getString)
        notify("initialized", JSONObject())
        return response
    }

    fun document(code: String, path: String = "program.py") {
        activeFile = path
        val previous = documents[path]
        if (code == previous?.source) return
        val version = (previous?.version ?: 0) + 1
        documents[path] = OpenDocument(code, version)
        if (previous == null) notify("textDocument/didOpen", JSONObject().put("textDocument", JSONObject()
            .put("uri", uri(path)).put("languageId", "python").put("version", version).put("text", code)))
        else notify("textDocument/didChange", JSONObject().put("textDocument", JSONObject().put("uri", uri(path)).put("version", version))
            .put("contentChanges", JSONArray().put(JSONObject().put("text", code))))
    }

    /** Open the complete unsaved project; imports see the phone draft, not older disk revisions. */
    fun project(files: Map<String, String>, selected: String) {
        require(selected in files) { "The selected Python file no longer exists" }
        val changes = workspace.synchronize(files)
        for (path in documents.keys.toList() - files.keys) {
            notify("textDocument/didClose", JSONObject().put("textDocument", JSONObject().put("uri", uri(path))))
            documents.remove(path)
        }
        if (changes.isNotEmpty()) notify("workspace/didChangeWatchedFiles", JSONObject().put("changes",
            JSONArray().also { events -> changes.forEach { (path, type) -> events.put(JSONObject().put("uri", uri(path)).put("type", type)) } }))
        for ((path, code) in files) document(code, path)
        activeFile = selected
    }

    fun documentParams() = JSONObject().put("textDocument", JSONObject().put("uri", uri(activeFile)))
    fun atCursor(code: String) = documentParams().put("position", JSONObject()
        .put("line", code.count { it == '\n' }).put("character", code.substringAfterLast('\n').length))

    /** Resolve a member in the already synchronized document, without running authored Python. */
    fun resourceArgument(api: AdvancedPythonApi, source: String, candidate: PythonResourceCursor): PythonResourceCursor? {
        val offset = candidate.definitionOffset ?: return candidate
        if (offset !in source.indices) return null
        val line = source.take(offset).count { it == '\n' }
        val column = offset - (source.lastIndexOf('\n', offset - 1) + 1)
        val definitions = requestValue("textDocument/definition", position(line, column))
        return resolvePythonResource(api, uri("macrion/__init__.pyi"), definitions, candidate)
    }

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
