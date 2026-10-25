/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import java.io.File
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
                check(binary.isFile) { "This APK has no ty binary; use the deployment helper" }
                report.put("binaryBytes", binary.length())
                prepareTyWorkspace(app, directory)
                File(directory, "helper.py").writeText("class Unit:\n    def move(self, x: float, y: float) -> None:\n        pass\n")
                val versionStart = SystemClock.elapsedRealtimeNanos()
                val version = ProcessBuilder(binary.path, "--version").directory(directory).redirectErrorStream(true).start()
                try {
                    check(version.waitFor(5, TimeUnit.SECONDS)) { "ty --version timed out" }
                    val output = version.inputStream.bufferedReader().readText().trim()
                    check(version.exitValue() == 0 && output.startsWith("ty 0.0.91")) { "ty startup failed: $output" }
                    report.put("versionOutput", output).put("versionStartupMs", millisSince(versionStart))
                } finally { version.destroyForcibly() }
                runLanguageChecks(binary, directory, report)
                runPythonEditorIntegrationProbe(app, report.getJSONArray("checks"))
                report.put("passed", (0 until report.getJSONArray("checks").length()).all {
                    report.getJSONArray("checks").getJSONObject(it).getBoolean("passed")
                } && report.optBoolean("cleanShutdown"))
            } catch (error: Exception) {
                report.put("passed", false).put("error", "${error.javaClass.simpleName}: ${error.message}")
                val stderr = File(directory, "server-stderr.log")
                if (stderr.isFile) report.put("stderr", stderr.readText().takeLast(2000))
            } finally {
                // Only this invocation's synthetic documents are removed.
                directory.deleteRecursively()
                val chunks = report.toString().chunked(1000)
                chunks.forEachIndexed { index, chunk -> Log.i(TAG, "REPORT $token $index/${chunks.size} $chunk") }
                Log.i(TAG, "SUMMARY $token ${report.optBoolean("passed")}")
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


private fun runLanguageChecks(binary: File, directory: File, report: JSONObject) {
    val checks = JSONArray()
    report.put("checks", checks)
    TyLanguageServer(binary, directory).use { server ->
        val start = SystemClock.elapsedRealtimeNanos()
        val capabilities = server.initialize()
        report.put("initializeMs", millisSince(start)).put("serverInfo", capabilities.optJSONObject("serverInfo"))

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
        completion("waypoint input operations", "macro.", setOf("swipe_path", "multi_swipe"))
        completion("typed waypoint fields", "from macrion import Point, SwipePoint\npoint = SwipePoint(Point(10, 20), hold=0.08)\npoint.",
            setOf("position", "hold", "speed"))
        completion("system action acceptance type", "accepted = macro.system_action('screenshot')\naccepted.", setOf("bit_length"))
        completion("clipboard operations", "macro.clipboard.", setOf("copy", "clear", "paste"))
        completion("screen template inspection", "macro.screen.", setOf("template", "template_size", "capture"))
        completion("display metadata properties", "macro.screen.info().", setOf("width", "height", "bounds", "rotation", "density_dpi", "cutout_insets"))
        completion("template size yields integer pixels", "width, height = macro.screen.template_size('ready')\nwidth.", setOf("bit_length"))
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


private fun millisSince(startNanos: Long) = (SystemClock.elapsedRealtimeNanos() - startNanos) / 1_000_000.0
