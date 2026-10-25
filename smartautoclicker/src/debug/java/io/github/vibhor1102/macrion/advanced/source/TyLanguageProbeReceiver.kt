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
        completion("saved screenshot result type", "saved = macro.capture_screenshot()\nsaved.", setOf("bit_length"))
        completion("clipboard operations", "macro.clipboard.", setOf("copy", "clear", "paste"))
        completion("screen observation operations", "macro.screen.", setOf("template", "template_size", "capture", "pixel", "pixels"))
        completion("live pixel channels", "macro.screen.pixel(10, 20).", setOf("red", "green", "blue", "rgb"))
        completion("batched pixel result type", "macro.screen.pixels([(10, 20), (30, 40)])[0].", setOf("red", "green", "blue", "rgb"))
        completion("sampled color comparison operations", "macro.screen.pixel(10, 20).",
            setOf("alpha", "argb", "delta_e", "is_same", "is_exact", "compare", "compare_rgb"))
        completion("authored color parsing", "from macrion import PixelColor\nPixelColor.from_value('#66BB17').",
            setOf("red", "green", "blue", "alpha", "delta_e", "is_same"))
        completion("raw OCR word observations", "macro.screen.read_text()[0].words[0].", setOf("text", "confidence", "bounds", "center", "click"))
        completion("live text search operations", "macro.screen.", setOf("text_template", "find_text", "find_multi_text", "find_all_text", "find_any_text", "wait_text", "wait_all_text"))
        completion("reusable text template controls", "template = macro.screen.text_template('Continue')\ntemplate.",
            setOf("text", "similarity", "segment", "case_sensitive", "with_options"))
        completion("text search returns a scored Match", "match = macro.screen.find_text('Continue')\nif match is not None:\n    match.",
            setOf("score", "bounds", "center", "click"))
        completion("retained Frame text operations", "with macro.screen.capture() as frame:\n    frame.",
            setOf("find_text", "find_multi_text", "find_all_text", "find_any_text"))
        completion("live detection-click operations", "macro.screen.",
            setOf("click", "click_multi", "click_all", "click_any", "click_text", "click_multi_text", "click_all_text", "click_any_text"))
        completion("retained detection-click operations", "with macro.screen.capture() as frame:\n    frame.",
            setOf("click", "click_multi", "click_all", "click_any", "click_text", "click_multi_text", "click_all_text", "click_any_text"))
        completion("detection-click returns a typed observation", "match = macro.screen.click('ready')\nif match is not None:\n    match.",
            setOf("score", "bounds", "center", "click_point"))
        completion("typed template matching controls", "template = macro.screen.template('ready', method='sqdiff')\ntemplate.",
            setOf("method", "grayscale", "threshold", "rotation", "mask", "scale_x", "scale_y", "offset", "offset_in_pixels", "with_options"))
        completion("display metadata properties", "macro.screen.info().", setOf("width", "height", "bounds", "rotation", "density_dpi", "cutout_insets"))
        completion("template size yields integer pixels", "width, height = macro.screen.template_size('ready')\nwidth.", setOf("bit_length"))
        completion("authored class", "class Patrol:\n    def run(self, rounds: int) -> None:\n        pass\npatrol = Patrol()\npatrol.", setOf("run"))
        completion("owned helper module", "from helper import Unit\nunit = Unit()\nunit.", setOf("move"))
        completion("typed routine handle", "def worker(count: int) -> None:\n    pass\nhandle = macro.start_routine('Worker', worker, 2)\nhandle.",
            setOf("name", "status", "error", "done", "join"))
        completion("typed group child handle", "def child() -> None:\n    pass\nwith macro.execution_group('Battle'):\n    handle = macro.parallel('Child', child)\n    handle.",
            setOf("status", "error", "join"))
        completion("execution group properties", "with macro.execution_group('Battle') as group:\n    group.",
            setOf("name", "policy", "allowed", "entry_result"))
        val observation = "from macrion import Match\ndef observe() -> Match | None:\n    return macro.screen.find('ready')\n"
        completion("entry match retains predicate type", observation +
            "with macro.execution_group('Battle', entry_check=observe) as group:\n    match = group.entry_result\n    if match is not None:\n        match.",
            setOf("score", "bounds", "center", "click_point", "click"))
        completion("positional entry match retains predicate type", observation +
            "with macro.execution_group('Battle', 'wait', observe) as group:\n    match = group.entry_result\n    if match is not None:\n        match.",
            setOf("score", "bounds", "click"))
        completion("check retains predicate result type", "value = macro.check(lambda: 'ready')\nvalue.", setOf("upper", "strip"))
        completion("wait retains successful match type", observation +
            "match = macro.wait_for(observe, timeout=2)\nif match is not None:\n    match.", setOf("score", "bounds", "click"))

        val validWork = """
            from macrion import ExecutionGroup, Match, WorkHandle
            def worker(name: str, function: int) -> None:
                pass
            def observe() -> Match | None:
                return macro.screen.find('ready')
            handle: WorkHandle = macro.start_routine('Main', worker, name='Battle', function=2)
            with macro.execution_group('Observe', entry_check=observe) as group:
                typed: ExecutionGroup[Match | None] = group
                if group.entry_result is not None:
                    group.entry_result.click()
                child: WorkHandle = macro.parallel('Child', worker, name='Telemetry', function=1)
                finished: bool = child.join(timeout=1)
            with macro.execution_group('No condition') as unconditional:
                empty: None = unconditional.entry_result
            with macro.execution_group('Explicit None', entry_check=None) as explicit_none:
                also_empty: None = explicit_none.entry_result
            single: str = macro.check(lambda: 'ready')
            waited: str | None = macro.wait_for(lambda: 'ready', timeout=0)
            try:
                macro.sleep(0)
            except macro.GroupCancelled:
                pass
        """.trimIndent() + "\n"
        server.document(validWork)
        val workErrors = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        checks.put(JSONObject().put("name", "typed work accepts valid arguments and result annotations")
            .put("passed", (0 until workErrors.length()).none { workErrors.getJSONObject(it).optInt("severity") == 1 })
            .put("messages", JSONArray((0 until workErrors.length()).map { workErrors.getJSONObject(it).optString("message").take(240) })))

        val invalidWork = """
            def worker(count: int, *, label: str) -> None:
                pass
            macro.start_routine('Wrong type', worker, 'two', label='Battle')
            macro.parallel('Missing argument', worker, 2)
            macro.start_routine('Wrong keyword', worker, 2, label='Battle', unknown=True)
            macro.parallel('Wrong keyword type', worker, 2, label=3)
            macro.execution_group('Wrong policy', policy='pause')
            handle = macro.start_routine('Correct', worker, 2, label='Battle')
            handle.join(timeout='soon')
            checked: int = macro.check(lambda: 'ready')
            waited: int | None = macro.wait_for(lambda: 'ready', timeout=0)
        """.trimIndent() + "\n"
        server.document(invalidWork)
        val invalidWorkErrors = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        val workErrorLines = (0 until invalidWorkErrors.length()).mapNotNull { index ->
            invalidWorkErrors.getJSONObject(index).takeIf { it.optInt("severity") == 1 }
                ?.getJSONObject("range")?.getJSONObject("start")?.getInt("line")
        }.toSet()
        checks.put(JSONObject().put("name", "typed work rejects bad arguments and result assignments")
            .put("passed", workErrorLines.containsAll(setOf(2, 3, 4, 5, 6, 8, 9, 10)))
            .put("errorLines", JSONArray(workErrorLines.sorted()))
            .put("messages", JSONArray((0 until invalidWorkErrors.length()).map { invalidWorkErrors.getJSONObject(it).optString("message").take(240) })))

        val validMatching = """
            template = macro.screen.template('ready', method='sqdiff', grayscale=True)
            variant = template.with_options(method='ccorr', grayscale=False)
            masked = template.with_options(mask=macro.screen.template('mask', scale=0.5, grayscale=True))
            cleared = masked.with_options(mask=None)
            stretched = macro.screen.template('ready', scale=2, scale_x=3, scale_y=0.5)
            uniform = stretched.with_options(scale=2)
            axis_reset = stretched.with_options(scale_x=None)
            offset = template.with_options(offset=(4, -3))
            pixels = macro.screen.template('ready', offset=[2, -1], offset_in_pixels=True)
            cleared_offset = offset.with_options(offset=None)
            binary = macro.screen.template('ready', threshold=127.9)
            fractional_mask = binary.with_options(mask=macro.screen.template('mask', grayscale=True, threshold=0.5))
            original_pixels = binary.with_options(threshold=0)
            rotated = macro.screen.template('ready', rotation=1.5707963267948966)
            unrotated = rotated.with_options(rotation=0)
            rotated_width, rotated_height = macro.screen.template_size(rotated)
            observed = macro.screen.find(pixels)
            if observed is not None:
                macro.tap(observed.click_point)
            macro.screen.find('ready', method='ccoeff', grayscale=False)
            macro.screen.find_all([template, variant], method='sqdiff')
            with macro.screen.capture() as frame:
                frame.find_any(['ready'], method='ccorr', grayscale=True)
        """.trimIndent() + "\n"
        server.document(validMatching)
        val matchingErrors = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        checks.put(JSONObject().put("name", "matching controls accept valid literal options")
            .put("passed", (0 until matchingErrors.length()).none { matchingErrors.getJSONObject(it).optInt("severity") == 1 }))
        server.document("macro.screen.find('ready', method='unknown')\nmacro.screen.template('ready', grayscale=1)\nmacro.screen.template('ready', mask=12)\nmacro.screen.template('ready', scale_x='2')\nmacro.screen.template('ready').with_options(scale_y='2')\nmacro.screen.template('ready', offset=('far', 0))\nmacro.screen.template('ready', offset_in_pixels=1)\nmacro.screen.template('ready', threshold='bright')\nmacro.screen.template('ready', rotation='quarter turn')\n")
        val invalidMatching = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        val matchingErrorLines = (0 until invalidMatching.length()).mapNotNull { index ->
            invalidMatching.getJSONObject(index).takeIf { it.optInt("severity") == 1 }
                ?.getJSONObject("range")?.getJSONObject("start")?.getInt("line")
        }.toSet()
        checks.put(JSONObject().put("name", "matching controls reject invalid methods, preprocessing, masks, axes and offsets")
            .put("passed", matchingErrorLines.containsAll(setOf(0, 1, 2, 3, 4, 5, 6, 7, 8))))

        val validPixels = """
            from macrion import PixelColor, Point
            color: PixelColor = macro.screen.pixel(10, 20)
            green: int = color.green
            packed: int = color.rgb
            samples: list[PixelColor] = macro.screen.pixels([(10, 20), Point(30.5, 40.2)])
            point = macro.screen.layout().point(10, 20)
            portable: PixelColor = macro.screen.pixel(point)
            with macro.screen.capture() as frame:
                fixed: PixelColor = frame.pixel(point)
                fixed_samples: list[PixelColor] = frame.pixels([point, (10, 20)])
        """.trimIndent() + "\n"
        server.document(validPixels)
        val pixelErrors = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        checks.put(JSONObject().put("name", "live and retained pixel APIs accept typed coordinates and results")
            .put("passed", (0 until pixelErrors.length()).none { pixelErrors.getJSONObject(it).optInt("severity") == 1 }))
        server.document("macro.screen.pixel('ten', 20)\nmacro.screen.pixels([('ten', 20)])\n")
        val invalidPixels = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        val pixelErrorLines = (0 until invalidPixels.length()).mapNotNull { index ->
            invalidPixels.getJSONObject(index).takeIf { it.optInt("severity") == 1 }
                ?.getJSONObject("range")?.getJSONObject("start")?.getInt("line")
        }.toSet()
        checks.put(JSONObject().put("name", "pixel APIs reject nonnumeric coordinates")
            .put("passed", pixelErrorLines.containsAll(setOf(0, 1))))

        server.document("from macrion import TextTemplate\ntemplate = TextTemplate('Continue', segment='line')\n" +
            "match = macro.screen.find_text(template, timeout=2, whitelist='Continue ')\n" +
            "with macro.screen.capture() as frame:\n    matches = frame.find_all_text([template, 'Ready'])\n" +
            "    if matches is not None:\n        matches[0].click()\n")
        val textErrors = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        checks.put(JSONObject().put("name", "text search templates and result types have no false errors")
            .put("passed", (0 until textErrors.length()).none { textErrors.getJSONObject(it).optInt("severity") == 1 }))
        server.document("macro.screen.find_text('Continue', segment='unknown')\nmacro.screen.text_template('Continue', case_sensitive=1)\n")
        val invalidText = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        val textErrorLines = (0 until invalidText.length()).mapNotNull { index ->
            invalidText.getJSONObject(index).takeIf { it.optInt("severity") == 1 }
                ?.getJSONObject("range")?.getJSONObject("start")?.getInt("line")
        }.toSet()
        checks.put(JSONObject().put("name", "text search rejects invalid segment and case types")
            .put("passed", textErrorLines.containsAll(setOf(0, 1))))

        server.document("from macrion import TextTemplate\n" +
            "phrase = macro.screen.text_template('Start battle', segment='auto')\n" +
            "pattern = TextTemplate(r'\\d+', segment='regex')\n" +
            "macro.screen.find_multi_text(pattern)\nmacro.screen.wait_text(phrase)\n" +
            "with macro.screen.capture() as frame:\n    frame.find_all_text([phrase, pattern])\n")
        val specialistText = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        checks.put(JSONObject().put("name", "AUTO phrases and Python regex templates have no false errors")
            .put("passed", (0 until specialistText.length()).none { specialistText.getJSONObject(it).optInt("severity") == 1 }))

        server.document("template = macro.screen.text_template('Continue')\n" +
            "macro.screen.find_text(template, scale=2)\nmacro.screen.read_text(scale=.75)\n" +
            "with macro.screen.capture() as frame:\n    frame.read_number(scale=1.5)\n" +
            "    frame.find_all_text([template, 'Ready'], scale=.5)\n")
        val scaledText = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        checks.put(JSONObject().put("name", "OCR scaling accepts typed live and retained reads")
            .put("passed", (0 until scaledText.length()).none { scaledText.getJSONObject(it).optInt("severity") == 1 }))
        server.document("macro.screen.find_text('Continue', scale='large')\nmacro.screen.read_text(scale='large')\n")
        val invalidScale = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        val scaleErrorLines = (0 until invalidScale.length()).mapNotNull { index ->
            invalidScale.getJSONObject(index).takeIf { it.optInt("severity") == 1 }
                ?.getJSONObject("range")?.getJSONObject("start")?.getInt("line")
        }.toSet()
        checks.put(JSONObject().put("name", "OCR scaling rejects nonnumeric argument types")
            .put("passed", scaleErrorLines.containsAll(setOf(0, 1))))

        server.document("macro.screen.read_text(whitelist='0123456789')\n" +
            "macro.screen.read_string(blacklist='!')\n" +
            "with macro.screen.capture() as frame:\n" +
            "    frame.read_text(blacklist='!')\n    frame.read_string(whitelist='abc')\n" +
            "    reading = frame.read_number(whitelist='0123456789', scale=2)\n" +
            "    if reading is not None:\n        original: str = reading.blocks[0].text\n")
        val filteredOcr = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        checks.put(JSONObject().put("name", "raw OCR filters accept typed live and retained reads")
            .put("passed", (0 until filteredOcr.length()).none { filteredOcr.getJSONObject(it).optInt("severity") == 1 }))
        server.document("macro.screen.read_text(whitelist=1)\nmacro.screen.read_string(blacklist=['!'])\n" +
            "macro.screen.read_number(whitelist=True)\n")
        val invalidOcrFilters = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        val ocrFilterErrorLines = (0 until invalidOcrFilters.length()).mapNotNull { index ->
            invalidOcrFilters.getJSONObject(index).takeIf { it.optInt("severity") == 1 }
                ?.getJSONObject("range")?.getJSONObject("start")?.getInt("line")
        }.toSet()
        checks.put(JSONObject().put("name", "raw OCR filters reject non-string argument types")
            .put("passed", ocrFilterErrorLines.containsAll(setOf(0, 1, 2))))

        server.document("macro.screen.click('ready', timeout=2, repeat=2, duration=.02)\n" +
            "macro.screen.click_multi('ready', limit=10, method='sqdiff', delay_after=.2)\n" +
            "macro.screen.click_all(['ready', 'done'], grayscale=True)\nmacro.screen.click_any(['ready'])\n" +
            "macro.screen.click_text('Start battle', segment='auto', scale=2)\n" +
            "macro.screen.click_multi_text(r'\\d+', segment='regex', blacklist=',')\n" +
            "macro.screen.click_all_text(['Start', 'Ready'], timeout=2)\nmacro.screen.click_any_text(['Continue'])\n" +
            "with macro.screen.capture() as frame:\n    frame.click('ready', repeat=2)\n" +
            "    frame.click_all_text(['Start', 'Ready'], delay_after=0)\n")
        val searchClicks = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        checks.put(JSONObject().put("name", "search-click combinations accept image text and gesture controls")
            .put("passed", (0 until searchClicks.length()).none { searchClicks.getJSONObject(it).optInt("severity") == 1 }))
        server.document("macro.screen.click('ready', repeat='twice')\n" +
            "macro.screen.click_text('Start', segment='unknown')\n" +
            "with macro.screen.capture() as frame:\n    frame.click('ready', timeout=2)\n")
        val invalidClicks = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        val clickErrorLines = (0 until invalidClicks.length()).mapNotNull { index ->
            invalidClicks.getJSONObject(index).takeIf { it.optInt("severity") == 1 }
                ?.getJSONObject("range")?.getJSONObject("start")?.getInt("line")
        }.toSet()
        checks.put(JSONObject().put("name", "search-click controls reject invalid repeat segment and retained timeout")
            .put("passed", clickErrorLines.containsAll(setOf(0, 1, 3))))

        server.document("from macrion import PixelColor\n" +
            "expected = PixelColor.from_value('#66BB17')\nother = PixelColor(102, 187, 23, alpha=128)\n" +
            "sample = macro.screen.pixel(10, 20)\n" +
            "distance: float = sample.delta_e(expected)\nsame: bool = sample.is_same('#66BB17')\n" +
            "exact: bool = sample.is_exact(other, method='rgba')\n" +
            "similarity: float = sample.compare(expected)\nchannels: float = sample.compare_rgb(other)\n" +
            "packed: int = expected.argb\n")
        val colors = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        checks.put(JSONObject().put("name", "color comparisons and packed values accept authored and sampled inputs")
            .put("passed", (0 until colors.length()).none { colors.getJSONObject(it).optInt("severity") == 1 }))
        server.document("from macrion import PixelColor\n" +
            "PixelColor.from_value([])\nmacro.screen.pixel(1, 2).delta_e('#123456', method='cie2000')\n" +
            "macro.screen.pixel(1, 2).is_same([])\nPixelColor('red', 0, 0)\n")
        val invalidColors = server.request("textDocument/diagnostic", server.documentParams()).optJSONArray("items") ?: JSONArray()
        val colorErrorLines = (0 until invalidColors.length()).mapNotNull { index ->
            invalidColors.getJSONObject(index).takeIf { it.optInt("severity") == 1 }
                ?.getJSONObject("range")?.getJSONObject("start")?.getInt("line")
        }.toSet()
        checks.put(JSONObject().put("name", "color tooling rejects invalid values channels and unsupported metrics")
            .put("passed", colorErrorLines.containsAll(setOf(1, 2, 3, 4))))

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
