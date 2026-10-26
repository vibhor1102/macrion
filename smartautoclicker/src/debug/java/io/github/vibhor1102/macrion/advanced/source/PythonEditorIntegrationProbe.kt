/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.content.Context
import android.graphics.Canvas
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.lang.completion.CompletionItem
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticRegion
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** Exercise the same Sora language installation used by the Python AndroidView. */
internal fun runPythonEditorIntegrationProbe(context: Context, checks: JSONArray) {
    val api = AdvancedPythonApi(context.assets.open("macrion/__init__.pyi").bufferedReader().use { it.readText() },
        context.assets.open("resource-parameters.json").bufferedReader().use { it.readText() })
    val editor = onEditorThread {
        AdvancedPythonCodeEditor(context).apply {
            setText("pass\n")
            measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
            layout(0, 0, 800, 600)
            attachPythonIntelligence(this, api, { listOf(PythonResource("imageTargets", "image_1", "Start battle")) }, true)
        }
    }
    val intelligence = checkNotNull(editor.intelligence)
    fun source(code: String, file: String = "program.py") {
        onEditorThread {
            editor.setText(code)
        }
        awaitEditor { onEditorThread { editor.isEditable } }
        onEditorThread {
            val point = editor.text.indexer.getCharPosition(code.length)
            editor.setSelection(point.line, point.column)
            editor.draw(Canvas())
        }
        awaitEditor { intelligence.lastAppliedSource == code && intelligence.lastAppliedFile == file &&
            onEditorThread { editor.isEditable && editor.styles != null } }
    }
    fun completions(): List<CompletionItem> {
        val publisher = CompletionPublisher(Handler(Looper.getMainLooper()), {}, Language.INTERRUPTION_LEVEL_NONE)
        val point = onEditorThread { editor.cursor.left().fromThis() }
        editor.editorLanguage.requireAutoComplete(ContentReference(editor.text), point, publisher, Bundle())
        publisher.updateList(true)
        return onEditorThread { publisher.items.toList() }
    }
    fun record(name: String, success: Boolean) { checks.put(JSONObject().put("name", name).put("passed", success)) }
    try {
        val original = "value = 'ready'\nvalue.up"
        source(original)
        val upper = completions().firstOrNull { it.label.toString() == "upper" }
        record("Sora inferred completion", upper != null)
        onEditorThread { upper?.performCompletion(editor, editor.text, editor.cursor.leftLine, editor.cursor.leftColumn) }
        record("Sora completion edits source", onEditorThread { editor.text.toString() == "value = 'ready'\nvalue.upper()" })
        onEditorThread { editor.undo() }
        record("Sora completion is undoable", onEditorThread { editor.text.toString() == original })

        source("macro.")
        record("Sora implicit macro completion", completions().any { it.label.toString() == "tap" })
        source("macro.Cap")
        record("Sora authored capability error completion", completions().any { it.label.toString() == "CapabilityError" })
        source("from macrion import CapabilityError\n" +
            "try:\n    macro.screen.find('image_1')\nexcept macro.CapabilityError as error:\n    macro.report(str(error))\n" +
            "try:\n    macro.screen.read_number()\nexcept CapabilityError:\n    macro.report('Read failed')\n")
        record("Sora public capability error handlers have no false errors", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("macro.data_dir.")
        record("Sora persistent Path completion", completions().map { it.label.toString() }
            .containsAll(listOf("read_text", "write_text", "mkdir", "exists")))
        source("import json, logging\nstate = macro.data_dir / 'state.json'\n" +
            "state.write_text(json.dumps({'count': 1}))\n" +
            "logging.basicConfig(filename=macro.log_dir / 'custom.log', level=logging.INFO)\n")
        record("Sora runtime paths work with standard JSON and logging types", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        val helperCode = "def fight(rounds: int) -> str:\n    return str(rounds)\n"
        val programCode = "from army import fight\nvalue = fight(1)\nvalue."
        onEditorThread { intelligence.setProject("program.py", mapOf("program.py" to programCode, "army.py" to helperCode)) }
        source(programCode)
        record("Sora unsaved helper return-type completion", completions().any { it.label.toString() == "upper" })
        source("from army import fight\nfight(")
        awaitEditor { intelligence.lastHint.signature?.contains("rounds") == true }
        record("Sora imported helper argument help", intelligence.lastHint.signature?.contains("rounds") == true)
        val changedHelper = "def fight(rounds: int) -> int:\n    return rounds\n"
        onEditorThread { intelligence.setProject("program.py", mapOf("program.py" to programCode, "army.py" to changedHelper)) }
        source(programCode)
        record("Sora changed helper invalidates importing-file inference", completions().any { it.label.toString() == "bit_length" })
        onEditorThread { intelligence.setProject("army.py", mapOf("program.py" to "import army\n", "army.py" to changedHelper)) }
        source("macro.", "army.py")
        record("Sora helper-file built-in completion", completions().any { it.label.toString() == "tap" })
        source("macro.report('helper')\n", "army.py")
        record("Sora helper-file built-in has no false errors", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        val packageFiles = mapOf("program.py" to "from recovery import Patrol\npatrol = Patrol()\npatrol.",
            "recovery/__init__.py" to "from .logic import Patrol\n",
            "recovery/logic.py" to "class Patrol:\n    def restart(self) -> None:\n        macro.report('restart')\n")
        onEditorThread { intelligence.setProject("program.py", packageFiles) }
        source(packageFiles.getValue("program.py"))
        record("Sora package relative imports infer helper classes", completions().any { it.label.toString() == "restart" })
        onEditorThread { intelligence.setProject("recovery/logic.py", packageFiles) }
        source("macro.report('nested helper')\n", "recovery/logic.py")
        record("Sora nested helper inherits built-in types", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        onEditorThread { intelligence.setProject("program.py", emptyMap()) }
        source("import recovery\n")
        record("Sora deleted helper no longer resolves", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.any { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("macro.screen.")
        val screenMembers = completions().map { it.label.toString() }
        record("Sora typed Screen completion", screenMembers.containsAll(listOf(
            "capture", "find", "find_multi", "find_all", "find_any", "wait", "wait_all", "layout")))
        source("with macro.screen.capture() as frame:\n    frame.")
        val frameMembers = completions().map { it.label.toString() }
        record("Sora typed Frame image-set completion", frameMembers.containsAll(listOf("find_all", "find_any")) &&
            "wait_all" !in frameMembers)
        source("matches = macro.screen.find_all(['image_1'])\nif matches is not None:\n    matches[0].")
        record("Sora typed image-set results", completions().map { it.label.toString() }
            .containsAll(listOf("score", "bounds", "center", "click")))
        source("matches = macro.screen.find_any(['image_1'])\nif matches is not None:\n" +
            "    for match in matches:\n        if match is not None:\n            match.click()\n" +
            "macro.screen.wait_all(['image_1'], timeout=5)\n")
        record("Sora image-set null checks have no false errors", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("layout = macro.screen.layout(100, 200)\nlayout.")
        record("Sora typed coordinate layout completion", completions().map { it.label.toString() }
            .containsAll(listOf("point", "bounds", "with_options", "scale")))
        source("with macro.screen.capture() as frame:\n    frame.layout(100, 200).")
        record("Sora Frame coordinate mapping completion", completions().any { it.label.toString() == "point" })
        source("macro.screen.layout(100, 200, anchor=")
        awaitEditor { intelligence.lastHint.signature?.contains("viewport") == true }
        record("Sora layout policy and anchor help", intelligence.lastHint.signature?.contains("policy") == true &&
            intelligence.lastHint.signature?.contains("anchor") == true)
        source("layout = macro.screen.layout(100, 200)\nmacro.tap(layout.point(10, 20))\n" +
            "macro.swipe(layout.point(10, 20), layout.point(30, 40), duration=0.3)\n")
        record("Sora typed mapped input has no false errors", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("macro.screen.template('image_1', layout=")
        awaitEditor { intelligence.lastHint.signature?.contains("layout") == true }
        record("Sora template mapping argument help", intelligence.lastHint.signature?.contains("layout") == true)
        source("layout = macro.screen.layout()\n" +
            "template = macro.screen.template('image_1', layout=layout.with_options(anchor='bottom'))\n" +
            "macro.screen.find(template)\nwith macro.screen.capture() as frame:\n    frame.find(template, region=frame.layout().bounds(0, 0, 50, 50))\n")
        record("Sora saved default layouts and template mapping have no false errors", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("panel = macro.screen.layout().with_options(anchor='bottom')\n" +
            "area = panel.bounds(0, 0, 50, 50)\nmacro.detect_color('color_1', region=area, layout=panel)\n" +
            "macro.detect_text('text_1', region=area, layout=panel)\nmacro.detect_number('number_1', region=area, layout=panel)\n")
        record("Sora portable color text and number checks have no false errors", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("macro.detect_number('number_1', layout=")
        awaitEditor { intelligence.lastHint.signature?.contains("layout") == true }
        record("Sora number region and layout argument help", intelligence.lastHint.signature?.contains("region") == true &&
            intelligence.lastHint.signature?.contains("layout") == true)
        source("macro.gesture('collect_reward', layout=macro.screen.layout().with_options(anchor='bottom'))\n")
        record("Sora portable recorded gesture has no false errors", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("macro.gesture('collect_reward', layout=")
        awaitEditor { intelligence.lastHint.signature?.contains("layout") == true }
        record("Sora recorded gesture layout argument help", intelligence.lastHint.signature?.contains("layout") == true)
        source("reading = macro.screen.read_number('number_1')\nif reading is not None:\n    reading.")
        record("Sora raw NumberReading properties", completions().map { it.label.toString() }
            .containsAll(listOf("value", "text", "confidence", "bounds", "blocks")))
        source("with macro.screen.capture() as frame:\n    for text in frame.read_text():\n        text.")
        record("Sora raw TextMatch properties and input", completions().map { it.label.toString() }
            .containsAll(listOf("text", "confidence", "bounds", "center", "click")))
        source("with macro.screen.capture() as frame:\n    word = frame.read_text()[0].words[0]\n    word.")
        record("Sora aligned word observation properties and input", completions().map { it.label.toString() }
            .containsAll(listOf("text", "confidence", "bounds", "center", "click")))
        for ((name, code) in listOf(
            "live capture" to "learned = macro.screen.capture_template('opponent')\nlearned.",
            "retained capture" to "with macro.screen.capture() as frame:\n    learned = frame.capture_template('opponent')\n    learned.",
        )) {
            source(code)
            record("Sora $name returns a typed Template", completions().map { it.label.toString() }
                .containsAll(listOf("resource", "with_options", "scale", "mask")))
        }
        source("macro.screen.capture_template('opponent', region=")
        awaitEditor { intelligence.lastHint.signature?.contains("region") == true }
        record("Sora run-local capture region help", intelligence.lastHint.signature?.contains("name") == true)
        source("macro.screen.clear_template(")
        awaitEditor { intelligence.lastHint.signature?.let { "name" in it && "bool" in it } == true }
        record("Sora learned-image cleanup help", intelligence.lastHint.signature?.let { "name" in it && "bool" in it } == true)
        source("template = macro.screen.text_template('Continue')\ntemplate.")
        record("Sora reusable text template completion", completions().map { it.label.toString() }
            .containsAll(listOf("text", "similarity", "segment", "case_sensitive", "with_options")))
        source("match = macro.screen.find_text('Continue')\nif match is not None:\n    match.")
        record("Sora text search exposes scored matches", completions().map { it.label.toString() }
            .containsAll(listOf("score", "bounds", "center", "click")))
        source("macro.screen.find_text('Continue', segment=")
        awaitEditor { intelligence.lastHint.signature?.contains("case_sensitive") == true }
        record("Sora text search comparison and filter help", intelligence.lastHint.signature?.contains("whitelist") == true &&
            intelligence.lastHint.signature?.contains("timeout") == true)
        source("macro.screen.find_text('Continue', segment=")
        record("Sora text segment literal suggestions", completions().map {
            it.label.toString().removeSurrounding("\"").removeSurrounding("'")
        }.containsAll(listOf("word", "line", "paragraph", "auto", "regex")))
        source("phrase = macro.screen.text_template('Start battle', segment='auto')\n" +
            "pattern = macro.screen.text_template(r'\\d+', segment='regex')\n" +
            "with macro.screen.capture() as frame:\n    frame.find_all_text([phrase, pattern])\n")
        record("Sora AUTO and REGEX templates have no false errors", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("macro.screen.find_text(\"Sta")
        record("Sora literal text does not suggest image resource keys", completions().none { it.label.toString() == "Start battle" })
        for (call in listOf("macro.screen.find_text('Continue', scale=", "macro.screen.read_text(scale=",
                "with macro.screen.capture() as frame:\n    frame.read_number(scale=")) {
            source(call)
            awaitEditor { intelligence.lastHint.signature?.contains("scale") == true }
            record("Sora OCR input scale help: $call", intelligence.lastHint.signature?.contains("scale") == true)
        }
        for (call in listOf("macro.screen.read_text(whitelist=", "macro.screen.read_string(blacklist=",
                "with macro.screen.capture() as frame:\n    frame.read_number(whitelist=")) {
            source(call)
            awaitEditor { intelligence.lastHint.signature?.contains("whitelist") == true }
            record("Sora raw OCR character filter help: $call", intelligence.lastHint.signature?.contains("blacklist") == true)
        }
        source("with macro.screen.capture() as frame:\n" +
            "    text = frame.read_string(whitelist='0123456789')\n" +
            "    reading = frame.read_number(blacklist='!', scale=2)\n" +
            "    if reading is not None:\n        original = reading.blocks[0].text\n")
        record("Sora raw OCR filters and original numeric observations have no false errors", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("macro.screen.read_number(number_format=")
        awaitEditor { intelligence.lastHint.signature?.contains("number_format") == true }
        record("Sora number reading format help", intelligence.lastHint.signature?.contains("number_format") == true)
        source("from macrion import NumberReading, TextMatch\n" +
            "with macro.screen.capture() as frame:\n    reading = frame.read_number(region=frame.layout().bounds(0, 0, 50, 50))\n" +
            "    if reading is not None and reading.value is not None:\n        amount = reading.value + 10\n")
        record("Sora typed raw OCR and numeric arithmetic have no false errors", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("with macro.screen.capture() as frame:\n    frame.pi")
        record("Sora context-managed Frame completion", completions().any { it.label.toString() == "pixel" })
        source("with macro.screen.capture() as frame:\n    color = frame.pixel(1, 2)\n    color.r")
        val colorMembers = completions().map { it.label.toString() }
        record("Sora typed pixel channel completion", colorMembers.containsAll(listOf("red", "rgb")))
        source("macro.screen.pixel(1, 2).")
        record("Sora sampled color comparison completion", completions().map { it.label.toString() }
            .containsAll(listOf("delta_e", "is_same", "is_exact", "compare", "compare_rgb", "alpha", "argb")))
        source("from macrion import PixelColor\nexpected = PixelColor.from_value('#66BB17')\nexpected.")
        record("Sora authored color value completion", completions().map { it.label.toString() }
            .containsAll(listOf("red", "alpha", "delta_e", "is_same")))
        source("macro.screen.pixel(1, 2).delta_e('#66BB17', method=")
        awaitEditor { intelligence.lastHint.signature?.contains("method") == true }
        record("Sora color metric literal suggestions", completions().map {
            it.label.toString().removeSurrounding("\"").removeSurrounding("'")
        }.containsAll(listOf("cie76", "rgba")))
        source("match = macro.screen.find('image_1')\nif match is not None:\n    match.")
        record("Sora rich image Match completion", completions().map { it.label.toString() }
            .containsAll(listOf("score", "bounds", "center", "click")))
        source("found = macro.detect_number('number_1')\nif found is not None:\n    found.")
        record("Sora saved numeric result completion", completions().map { it.label.toString() }
            .containsAll(listOf("value", "confidence", "center", "click")))
        source("found = macro.detect_text('text_1')\nif found is not None:\n    found.")
        record("Sora saved text result completion", completions().map { it.label.toString() }
            .containsAll(listOf("score", "minimum_score", "center", "click")))
        source("found = macro.wait_for(lambda: macro.detect_number('number_1'), timeout=1)\n" +
            "if found is not None:\n    amount = found.value + 10\n    position = found.center.offset(0, 5)\n" +
            "    old_value = found['number']\n    found.click()\n")
        record("Sora saved result types survive waits and legacy key reads", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("match = macro.screen.find('image_1')\nif match is not None:\n    match.center.")
        record("Sora actual Point offset completion", completions().any { it.label.toString() == "offset" })
        source("match = macro.screen.find('image_1')\nif match is not None:\n    match.bounds.")
        record("Sora actual Bounds offset and padding completion", completions().map { it.label.toString() }
            .containsAll(listOf("offset", "pad_pixels")))
        source("from macrion import Bounds\narea = Bounds(10, 20, 50, 60).offset(0, 40, width=20).pad_pixels(-2, 0, -2)\n" +
            "point = area.center.offset(-0.5, 1.5)\nmacro.tap(point)\n")
        record("Sora follow-up geometry has no false errors", onEditorThread {
            val diagnostics = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(diagnostics, 0, editor.text.length)
            diagnostics.none { it.severity == DiagnosticRegion.SEVERITY_ERROR }
        })
        source("from macrion import Bounds\nBounds(10, 20, 50, 60).offset(0, width=")
        awaitEditor { intelligence.lastHint.signature?.contains("width") == true }
        record("Sora offset rectangle size help", intelligence.lastHint.signature?.contains("width") == true)
        source("template = macro.screen.template('image_1')\ntemplate.")
        record("Sora immutable Template completion", completions().map { it.label.toString() }
            .containsAll(listOf("with_options", "similarity", "scale")))
        source("macro.screen.find(\"Sta")
        val image = completions().singleOrNull { it.label.toString() == "Start battle" }
        onEditorThread { image?.performCompletion(editor, editor.text, editor.cursor.leftLine, editor.cursor.leftColumn) }
        record("Sora nested Screen image resource suggestions", onEditorThread { editor.text.toString() == "macro.screen.find(\"image_1\"" })
        val frameSource = "with macro.screen.capture() as picture:\n    picture.find(\"Sta"
        source(frameSource)
        val frameImage = completions().singleOrNull { it.label.toString() == "Start battle" }
        onEditorThread { frameImage?.performCompletion(editor, editor.text, editor.cursor.leftLine, editor.cursor.leftColumn) }
        record("Sora typed Frame resource completion edits the key", onEditorThread {
            editor.text.toString() == "with macro.screen.capture() as picture:\n    picture.find(\"image_1\""
        })
        for ((name, code) in listOf(
            "aliased Screen" to "screen = macro.screen\nscreen.find(\"Sta",
            "typed Frame parameter" to "from macrion import Frame\ndef observe(picture: Frame):\n    picture.find(\"Sta",
            "Frame image list" to "with macro.screen.capture() as picture:\n    picture.find_any(['image_1', \"Sta",
        )) {
            source(code)
            record("Sora $name resource suggestions", completions().any { it.label.toString() == "Start battle" })
        }
        source("class Custom:\n    def find(self, image: str):\n        pass\npicture = Custom()\npicture.find(\"Sta")
        record("Sora authored find methods receive no SDK resource suggestions", completions().none { it.label.toString() == "Start battle" })
        val helperSource = "from macrion import Screen\ndef screen_source() -> Screen:\n    return macro.screen\n"
        val usingHelper = "from screens import screen_source\nscreen_source().find(\"Sta"
        onEditorThread { intelligence.setProject("program.py", mapOf("program.py" to usingHelper, "screens.py" to helperSource)) }
        source(usingHelper)
        record("Sora helper return types resolve SDK resources", completions().any { it.label.toString() == "Start battle" })
        onEditorThread { intelligence.setProject("program.py", emptyMap()) }
        source("macro.screen.find_any(['image_1', \"Sta")
        val setImage = completions().singleOrNull { it.label.toString() == "Start battle" }
        onEditorThread { setImage?.performCompletion(editor, editor.text, editor.cursor.leftLine, editor.cursor.leftColumn) }
        record("Sora image-list resource suggestions", onEditorThread {
            editor.text.toString() == "macro.screen.find_any(['image_1', \"image_1\""
        })
        source("macro.screen.find_all(['image_1'], timeout=")
        awaitEditor { intelligence.lastHint.signature?.contains("scan_rate") == true }
        record("Sora image-set shared timeout help", intelligence.lastHint.signature?.contains("timeout") == true &&
            intelligence.lastHint.signature?.contains("scan_rate") == true)
        source("macro.screen.find('image_1', timeout=")
        awaitEditor { intelligence.lastHint.signature?.contains("scan_rate") == true }
        record("Sora timed search argument help", intelligence.lastHint.signature?.contains("timeout") == true &&
            intelligence.lastHint.signature?.contains("scan_rate") == true)
        source("macro.screen.wait(\"Sta")
        record("Sora disappearance target suggestions", completions().any { it.label.toString() == "Start battle" })
        for ((name, code) in listOf(
            "live image click" to "macro.screen.click(\"Sta",
            "retained image click" to "with macro.screen.capture() as frame:\n    frame.click(\"Sta",
            "image click list" to "macro.screen.click_all(['image_1', \"Sta",
        )) {
            source(code)
            record("Sora $name resource suggestions", completions().any { it.label.toString() == "Start battle" })
        }
        source("macro.screen.click_text(\"Sta")
        record("Sora text click does not suggest image keys", completions().none { it.label.toString() == "Start battle" })
        source("macro.screen.click('image_1', repeat=")
        awaitEditor { intelligence.lastHint.signature?.contains("delay_after") == true }
        record("Sora search-click timing and scan help", intelligence.lastHint.signature?.contains("timeout") == true &&
            intelligence.lastHint.signature?.contains("scan_rate") == true)
        source("match = macro.screen.click_text('Continue', segment='auto', repeat=2)\n" +
            "if match is not None:\n    match.")
        record("Sora search-click returns typed matches", completions().map { it.label.toString() }
            .containsAll(listOf("bounds", "score", "center", "click_point")))
        for ((name, call) in listOf(
            "tap" to "macro.tap(1, 2, jitter=",
            "image click" to "macro.screen.click('image_1', jitter=",
            "text click" to "macro.screen.click_text('Continue', jitter=",
            "match click" to "match = macro.screen.find('image_1')\nif match is not None:\n    match.click(jitter=",
        )) {
            source(call)
            awaitEditor { intelligence.lastHint.signature?.contains("jitter") == true }
            record("Sora $name position variation help", intelligence.lastHint.signature?.contains("jitter") == true)
        }
        for ((name, call) in listOf(
            "tap" to "macro.tap(1, 2, delay_before=",
            "swipe" to "macro.swipe(1, 2, 3, 4, delay_before=",
            "recorded gesture" to "macro.gesture('collect_reward', delay_before=",
            "match click" to "match = macro.screen.find('image_1')\nif match is not None:\n    match.click(delay_before=",
        )) {
            source(call)
            awaitEditor { intelligence.lastHint.signature?.contains("delay_after") == true }
            val signature = intelligence.lastHint.signature.orEmpty()
            record("Sora $name repeat and timing help", listOf("repeat", "delay_before", "delay_after").all { it in signature })
        }
        source("macro.detect_image(\"Sta")
        val resource = completions().singleOrNull { it.label.toString() == "Start battle" }
        onEditorThread { resource?.performCompletion(editor, editor.text, editor.cursor.leftLine, editor.cursor.leftColumn) }
        record("Sora resource suggestions retained", onEditorThread { editor.text.toString() == "macro.detect_image(\"image_1\"" })

        source("def attack(rounds: int) -> None:\n    pass\nattack(")
        awaitEditor { intelligence.lastHint.signature?.contains("rounds") == true }
        record("Sora authored-function argument hint", intelligence.lastHint.signature?.contains("rounds") == true)

        source("count: int = 'wrong'\n")
        val regions = onEditorThread {
            mutableListOf<DiagnosticRegion>().also { editor.diagnostics?.queryInRegion(it, 0, editor.text.length) }
        }
        record("Sora error underline and detail", regions.any { it.severity == DiagnosticRegion.SEVERITY_ERROR &&
            it.detail?.briefMessage?.contains("int") == true })
        source("count: int = 2\n")
        record("Sora corrected errors clear", onEditorThread {
            val corrected = mutableListOf<DiagnosticRegion>()
            editor.diagnostics?.queryInRegion(corrected, 0, editor.text.length)
            corrected.isEmpty()
        })

        source("def attack(rounds: int) -> None:\n    pass\nattack(2)\n")
        record("Sora renderer receives semantic colors", onEditorThread {
            editor.styles?.spans?.read()?.getSpansOnLine(2)?.any {
                it.foregroundColorId == EditorColorScheme.FUNCTION_NAME
            } == true
        })
    } finally {
        onEditorThread { intelligence.close(); editor.release() }
    }
}

private fun awaitEditor(condition: () -> Boolean) {
    val deadline = SystemClock.elapsedRealtime() + 8000
    while (!condition()) {
        check(SystemClock.elapsedRealtime() < deadline) { "Python editor integration did not become ready" }
        Thread.sleep(10)
    }
}

private fun <T> onEditorThread(action: () -> T): T {
    val task = FutureTask<T> { action() }
    Handler(Looper.getMainLooper()).post(task)
    return task.get(4, TimeUnit.SECONDS)
}
