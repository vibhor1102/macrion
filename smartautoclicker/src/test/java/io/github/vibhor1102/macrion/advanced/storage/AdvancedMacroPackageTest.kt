/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import android.app.Application
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedMacroPackageTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var root: File
    private lateinit var store: AdvancedMacroStore

    @Before
    fun setUp() {
        root = temporaryFolder.newFolder("advanced-macros")
        store = AdvancedMacroStore(root)
    }

    @Test
    fun `number targets roundtrip in independent packages with strict metadata validation`() {
        val target = AdvancedNumberTarget("balance", "Gold", 100, 200, AdvancedScreenRect(10, 20, 80, 90),
            ComparisonOperation.GREATER, 1234.5, NumberFormatType.DOT_DECIMAL, 90)
        val original = store.create(draft().copy(imageTargets = emptyList(), numberTargets = listOf(target)), chosenValues())
        val bytes = export(original.id)
        val imported = store.importPackage(ByteArrayInputStream(bytes))
        assertEquals(listOf(target), imported.draft.numberTargets)
        assertTrue(imported.id != original.id)
        val changed = target.copy(name = "Coins", value = 0.0)
        store.save(imported.id, imported.draft.copy(numberTargets = listOf(changed)), imported.revision)
        assertEquals(listOf(target), store.load(original.id).draft.numberTargets)
        val entries = unzip(bytes)
        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        for ((field, bad) in listOf("value" to true, "value" to "1234.5", "minConfidence" to 101,
            "numberFormat" to "OTHER", "comparison" to "OTHER", "frameWidth" to 0)) {
            val invalid = JSONObject(manifest.toString())
            invalid.getJSONArray("numberTargets").getJSONObject(0).put(field, bad)
            assertImportRejected("invalid number $field", zip(entries +
                ("manifest.json" to invalid.toString().toByteArray(Charsets.UTF_8))))
        }
        val legacy = JSONObject(manifest.toString()).apply { remove("numberTargets") }
        assertTrue(store.importPackage(ByteArrayInputStream(zip(entries +
            ("manifest.json" to legacy.toString().toByteArray(Charsets.UTF_8))))).draft.numberTargets.isEmpty())
    }

    @Test
    fun `inputs toolbar choice survives persistence and copying through portable packages`() {
        val original = store.create(draft().copy(showInputs = true), chosenValues())
        assertTrue(AdvancedMacroStore(root).load(original.id).draft.showInputs)
        val imported = store.importPackage(ByteArrayInputStream(export(original.id)))
        assertTrue(imported.draft.showInputs)
    }

    @Test
    fun `portable package retains exact drafts assets defaults and chosen values with fresh identity`() {
        val original = store.create(draft(), chosenValues())
        val saved = store.save(original.id, original.draft.copy(name = "Café battle 🍃"), 1)
        val packageBytes = export(saved.id)
        val entries = unzip(packageBytes)
        assertEquals(setOf("manifest.json", "program.py", "images/ready.bin", "images/reward.bin"), entries.keys)
        assertArrayEquals(saved.draft.source.toByteArray(Charsets.UTF_8), entries.getValue("program.py"))

        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        assertEquals("macrion-advanced-macro", manifest.getString("format"))
        assertEquals(2, manifest.getInt("packageVersion"))
        assertFalse(manifest.has("id"))
        assertFalse(manifest.has("revision"))
        assertEquals(chosenValues().keys, manifest.getJSONObject("chosenValues").keys().asSequence().toSet())

        val imported = store.importPackage(ByteArrayInputStream(packageBytes))
        assertNotEquals(saved.id, imported.id)
        assertEquals(1L, imported.revision)
        assertEquals(saved.draft.name, imported.draft.name)
        assertEquals(saved.draft.source, imported.draft.source)
        assertEquals(saved.draft.settings, imported.draft.settings)
        assertEquals(saved.chosenValues, imported.chosenValues)
        assertEquals(saved.settingValues(), imported.settingValues())
        saved.draft.imageTargets.zip(imported.draft.imageTargets).forEach { (expected, actual) ->
            assertEquals(expected.id, actual.id)
            assertEquals(expected.name, actual.name)
            assertEquals(expected.threshold, actual.threshold)
            assertEquals(expected.geometry, actual.geometry)
            assertArrayEquals(expected.encodedImage, actual.encodedImage)
        }
        val reopened = AdvancedMacroStore(root).load(imported.id)
        assertEquals(imported.draft.source, reopened.draft.source)
        assertEquals(imported.chosenValues, reopened.chosenValues)
        assertEquals(2L, store.load(saved.id).revision)
    }

    @Test
    fun `repeated imports are independent owned copies including mutable asset bytes`() {
        val original = store.create(draft(), chosenValues())
        val bytes = export(original.id)
        val first = store.importPackage(ByteArrayInputStream(bytes))
        val second = store.importPackage(ByteArrayInputStream(bytes))
        assertEquals(3, setOf(original.id, first.id, second.id).size)

        first.draft.imageTargets.first().encodedImage.fill(0)
        val editedTargets = updateAdvancedImageTarget(first.draft.imageTargets, "ready", "Changed image", "1")
        store.save(first.id, first.draft.copy(name = "Edited copy", source = "changed program", imageTargets = editedTargets), 1)
        store.updateChosenValues(first.id, mapOf("enabled" to AdvancedSettingValue.BooleanValue(true)))

        for (id in listOf(original.id, second.id)) {
            val unchanged = store.load(id)
            assertEquals(draft().name, unchanged.draft.name)
            assertEquals(draft().source, unchanged.draft.source)
            assertEquals(9, unchanged.draft.imageTargets.first().threshold)
            assertEquals("Ready", unchanged.draft.imageTargets.first().name)
            assertArrayEquals(draft().imageTargets.first().encodedImage, unchanged.draft.imageTargets.first().encodedImage)
            assertEquals(chosenValues(), unchanged.chosenValues)
            assertEquals(1L, unchanged.revision)
        }
    }

    @Test
    fun `legacy packages without image thresholds import the matcher default into independent copies`() {
        val original = store.create(draft(), chosenValues())
        val entries = unzip(export(original.id))
        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        val targets = manifest.getJSONArray("imageTargets")
        repeat(targets.length()) { targets.getJSONObject(it).remove("threshold") }
        val legacy = zip(entries + ("manifest.json" to manifest.toString().toByteArray(Charsets.UTF_8)))
        val imported = store.importPackage(ByteArrayInputStream(legacy))

        assertNotEquals(original.id, imported.id)
        assertEquals(listOf(5, 5), imported.draft.imageTargets.map { it.threshold })
        assertEquals(original.draft.source, imported.draft.source)
        assertEquals(original.chosenValues, imported.chosenValues)
        original.draft.imageTargets.zip(imported.draft.imageTargets).forEach { (expected, actual) ->
            assertEquals(expected.id, actual.id)
            assertEquals(expected.name, actual.name)
            assertArrayEquals(expected.encodedImage, actual.encodedImage)
        }
        val changed = updateAdvancedImageTarget(imported.draft.imageTargets, "ready", "Imported start", "13")
        store.save(imported.id, imported.draft.copy(imageTargets = changed), 1)
        assertEquals(9, store.load(original.id).draft.imageTargets.first().threshold)
        assertEquals(13, store.load(imported.id).draft.imageTargets.first().threshold)
    }

    @Test
    fun `malformed image thresholds in portable metadata cannot publish a partial copy`() {
        val entries = unzip(seedPackage())
        for (value in listOf("5", 5.5, true, JSONObject.NULL, 0, 21, Long.MAX_VALUE)) {
            val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
            manifest.getJSONArray("imageTargets").getJSONObject(0).put("threshold", value)
            assertImportRejected("image threshold $value",
                zip(entries + ("manifest.json" to manifest.toString().toByteArray(Charsets.UTF_8))))
        }
    }

    @Test
    fun `portable captures retain exact frame crop and optional search area in independent copies`() {
        val fullFrame = AdvancedImageGeometry(1080, 2400, AdvancedScreenRect(100, 200, 160, 240))
        val bounded = AdvancedImageGeometry(1080, 2400, AdvancedScreenRect(300, 500, 360, 550),
            AdvancedScreenRect(200, 400, 700, 1000))
        val authored = draft().copy(imageTargets = draft().imageTargets.mapIndexed { index, target ->
            target.copy(geometry = if (index == 0) fullFrame else bounded)
        })
        val original = store.create(authored, chosenValues())
        val bytes = export(original.id)
        val imported = store.importPackage(ByteArrayInputStream(bytes))
        assertEquals(listOf(fullFrame, bounded), imported.draft.imageTargets.map { it.geometry })
        val changed = updateAdvancedImageTarget(imported.draft.imageTargets, "ready", "Narrowed", "13",
            fullFrame.copy(searchArea = AdvancedScreenRect(0, 0, 200, 400)))
        store.save(imported.id, imported.draft.copy(imageTargets = changed), 1)
        assertEquals(fullFrame, store.load(original.id).draft.imageTargets.first().geometry)
        assertEquals(listOf(fullFrame, bounded), AdvancedMacroPackage.read(ByteArrayInputStream(bytes))
            .draft.imageTargets.map { it.geometry })
        assertArrayEquals(original.draft.imageTargets.first().encodedImage,
            store.load(imported.id).draft.imageTargets.first().encodedImage)
    }

    @Test
    fun `color only packages carry exact metadata source and choices with independently editable copies`() {
        val color = colorTarget().copy(threshold = 19)
        val authored = draft().copy(imageTargets = emptyList(), colorTargets = listOf(color))
        val original = store.create(authored, chosenValues())
        val bytes = export(original.id)
        val entries = unzip(bytes)
        assertEquals(setOf("manifest.json", "program.py"), entries.keys)
        assertArrayEquals(authored.source.toByteArray(Charsets.UTF_8), entries.getValue("program.py"))

        val imported = store.importPackage(ByteArrayInputStream(bytes))
        assertNotEquals(original.id, imported.id)
        assertEquals(1L, imported.revision)
        assertTrue(imported.draft.imageTargets.isEmpty())
        assertEquals(authored, imported.draft)
        assertEquals(chosenValues(), imported.chosenValues)
        assertEquals(chosenValues(), imported.settingValues())

        val changed = color.copy(rgb = 0, area = AdvancedScreenRect(0, 0, 100, 80), threshold = 1)
        store.save(imported.id, imported.draft.copy(colorTargets = putAdvancedColorTarget(imported.draft.colorTargets,
            changed)), 1)
        store.updateChosenValues(imported.id, mapOf("enabled" to AdvancedSettingValue.BooleanValue(true)))
        assertEquals(listOf(changed), store.load(imported.id).draft.colorTargets)
        assertEquals(listOf(color), store.load(original.id).draft.colorTargets)
        assertEquals(chosenValues(), store.load(original.id).chosenValues)
        assertEquals(listOf(color), AdvancedMacroPackage.read(ByteArrayInputStream(bytes)).draft.colorTargets)
    }

    @Test
    fun `portable colors reject malformed numeric metadata collisions and oversized target collections atomically`() {
        val original = store.create(draft().copy(colorTargets = listOf(colorTarget())), chosenValues())
        val entries = unzip(export(original.id))
        val originalManifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))

        // Old package versions have no colors, and remain readable without inventing definitions.
        val legacy = JSONObject(originalManifest.toString()).apply { remove("colorTargets") }
        val legacyCopy = store.importPackage(ByteArrayInputStream(zip(entries +
            ("manifest.json" to legacy.toString().toByteArray(Charsets.UTF_8)))))
        assertTrue(legacyCopy.draft.colorTargets.isEmpty())
        assertEquals(chosenValues(), legacyCopy.chosenValues)

        val changes = mutableListOf<Pair<String, (JSONObject) -> Unit>>(
            "null colors" to { it.put("colorTargets", JSONObject.NULL) },
            "object colors" to { it.put("colorTargets", JSONObject()) },
            "nonobject color" to { it.put("colorTargets", JSONArray().put("color")) },
            "image color key collision" to { it.getJSONArray("colorTargets").getJSONObject(0).put("id", "ready") },
            "duplicate color" to {
                val targets = it.getJSONArray("colorTargets")
                targets.put(JSONObject(targets.getJSONObject(0).toString()))
            },
            "combined target cap" to {
                val color = it.getJSONArray("colorTargets").getJSONObject(0)
                it.put("colorTargets", JSONArray().also { targets ->
                    repeat(63) { index -> targets.put(JSONObject(color.toString()).put("id", "color_$index")) }
                })
            },
            "missing rgb" to { it.getJSONArray("colorTargets").getJSONObject(0).remove("rgb") },
            "missing frame" to { it.getJSONArray("colorTargets").getJSONObject(0).remove("frameHeight") },
            "null area" to { it.getJSONArray("colorTargets").getJSONObject(0).put("area", JSONObject.NULL) },
            "missing area coordinate" to {
                it.getJSONArray("colorTargets").getJSONObject(0).getJSONObject("area").remove("bottom")
            },
            "empty area" to { it.getJSONArray("colorTargets").getJSONObject(0).getJSONObject("area").put("right", 10) },
            "area outside frame" to {
                it.getJSONArray("colorTargets").getJSONObject(0).getJSONObject("area").put("bottom", 81)
            },
        )
        for (value in listOf("1122867", 1122867.5, true, JSONObject.NULL, -1, 0x1000000, Long.MAX_VALUE)) {
            changes.add("rgb $value" to { it.getJSONArray("colorTargets").getJSONObject(0).put("rgb", value) })
        }
        for (value in listOf("100", 100.5, true, JSONObject.NULL, 0, -1, Long.MAX_VALUE)) {
            changes.add("frame width $value" to { it.getJSONArray("colorTargets").getJSONObject(0).put("frameWidth", value) })
        }
        for (value in listOf("10", 10.5, true, JSONObject.NULL, -1, Long.MAX_VALUE)) {
            changes.add("area left $value" to {
                it.getJSONArray("colorTargets").getJSONObject(0).getJSONObject("area").put("left", value)
            })
        }
        for (value in listOf("5", 5.5, true, JSONObject.NULL, 0, 21, Long.MAX_VALUE)) {
            changes.add("color threshold $value" to { it.getJSONArray("colorTargets").getJSONObject(0).put("threshold", value) })
        }
        changes.forEach { (description, change) ->
            val manifest = JSONObject(originalManifest.toString())
            change(manifest)
            assertImportRejected(description,
                zip(entries + ("manifest.json" to manifest.toString().toByteArray(Charsets.UTF_8))))
        }
        // Serialize first: JSONObject.toString would normalize an authored 5.0 back to 5.
        val manifestText = originalManifest.toString()
        for ((field, integer) in listOf("rgb" to colorTarget().rgb, "frameWidth" to 100,
            "threshold" to 5, "left" to 10)) {
            val encodedInteger = "\"$field\":$integer"
            assertTrue("Missing serialized $field", manifestText.contains(encodedInteger))
            val malformed = manifestText.replace(encodedInteger, "$encodedInteger.0")
            assertImportRejected("float integer color $field",
                zip(entries + ("manifest.json" to malformed.toByteArray(Charsets.UTF_8))))
        }
    }

    @Test
    fun `text only packages retain exact text areas alphabets defaults and choices in independent copies`() {
        val bounded = textTarget().copy(text = "पुनः प्रयास", alphabet = OCRAlphabet.DEVANAGARI, minSimilarity = 80)
        val fullFrame = textTarget("full_text").copy(area = null, minSimilarity = 95)
        val authored = draft().copy(imageTargets = emptyList(), textTargets = listOf(bounded, fullFrame))
        val original = store.create(authored, chosenValues())
        val bytes = export(original.id)
        val entries = unzip(bytes)
        assertEquals(setOf("manifest.json", "program.py"), entries.keys)
        assertArrayEquals(authored.source.toByteArray(Charsets.UTF_8), entries.getValue("program.py"))
        val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        val texts = manifest.getJSONArray("textTargets")
        assertEquals("DEVANAGARI", texts.getJSONObject(0).getString("alphabet"))
        assertEquals(80, texts.getJSONObject(0).getInt("minSimilarity"))
        assertFalse(texts.getJSONObject(1).has("area"))

        val imported = store.importPackage(ByteArrayInputStream(bytes))
        val second = store.importPackage(ByteArrayInputStream(bytes))
        val oldRun = store.snapshot(imported.id)
        assertEquals(3, setOf(original.id, imported.id, second.id).size)
        assertEquals(1L, imported.revision)
        assertEquals(authored, imported.draft)
        assertEquals(chosenValues(), imported.chosenValues)
        assertEquals(chosenValues(), imported.settingValues())

        val changed = bounded.copy(name = "Edited text", text = "Start", area = null,
            alphabet = OCRAlphabet.LATIN, minSimilarity = 90)
        val settings = imported.draft.settings.map { declaration ->
            if (declaration.key == "text") declaration.copy(defaultValue = AdvancedSettingValue.TextValue("edited default"))
            else declaration
        }
        store.save(imported.id, imported.draft.copy(source = "edited program", settings = settings,
            textTargets = putAdvancedTextTarget(imported.draft.textTargets, changed)), 1)
        store.updateChosenValues(imported.id, mapOf("text" to AdvancedSettingValue.TextValue("edited choice")))
        assertEquals(listOf(changed, fullFrame), store.load(imported.id).draft.textTargets)
        assertEquals(authored, oldRun.draft)
        assertEquals(chosenValues(), oldRun.chosenValues)
        for (id in listOf(original.id, second.id)) {
            val unchanged = AdvancedMacroStore(root).load(id)
            assertEquals(1L, unchanged.revision)
            assertEquals(authored, unchanged.draft)
            assertEquals(chosenValues(), unchanged.chosenValues)
        }
        val portableSnapshot = AdvancedMacroPackage.read(ByteArrayInputStream(bytes))
        assertEquals(authored, portableSnapshot.draft)
        assertEquals(chosenValues(), portableSnapshot.chosenValues)
    }

    @Test
    fun `legacy packages without text targets and optional text fields preserve defaults and chosen values`() {
        val target = textTarget().copy(alphabet = OCRAlphabet.DEVANAGARI, minSimilarity = 80)
        val original = store.create(draft().copy(textTargets = listOf(target)), chosenValues())
        val entries = unzip(export(original.id))
        val originalManifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        val legacy = JSONObject(originalManifest.toString()).apply { remove("textTargets") }
        val legacyCopy = store.importPackage(ByteArrayInputStream(zip(entries +
            ("manifest.json" to legacy.toString().toByteArray(Charsets.UTF_8)))))
        assertTrue(legacyCopy.draft.textTargets.isEmpty())
        assertEquals(original.draft.source, legacyCopy.draft.source)
        assertEquals(original.draft.settings, legacyCopy.draft.settings)
        assertEquals(chosenValues(), legacyCopy.chosenValues)

        val defaults = JSONObject(originalManifest.toString())
        defaults.getJSONArray("textTargets").getJSONObject(0).apply {
            remove("area")
            remove("alphabet")
            remove("minSimilarity")
        }
        val defaultCopy = store.importPackage(ByteArrayInputStream(zip(entries +
            ("manifest.json" to defaults.toString().toByteArray(Charsets.UTF_8)))))
        assertEquals(listOf(target.copy(area = null, alphabet = OCRAlphabet.LATIN, minSimilarity = 90)),
            defaultCopy.draft.textTargets)
        assertEquals(chosenValues(), defaultCopy.chosenValues)
        assertEquals(listOf(target), store.load(original.id).draft.textTargets)
    }

    @Test
    fun `portable text rejects malformed fields collisions and oversized target collections atomically`() {
        val original = store.create(draft().copy(colorTargets = listOf(colorTarget()), textTargets = listOf(textTarget())),
            chosenValues())
        val entries = unzip(export(original.id))
        val originalManifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        val changes = mutableListOf<Pair<String, (JSONObject) -> Unit>>(
            "null texts" to { it.put("textTargets", JSONObject.NULL) },
            "object texts" to { it.put("textTargets", JSONObject()) },
            "nonobject text" to { it.put("textTargets", JSONArray().put("text")) },
            "image text key collision" to { it.getJSONArray("textTargets").getJSONObject(0).put("id", "ready") },
            "color text key collision" to { it.getJSONArray("textTargets").getJSONObject(0).put("id", "status_color") },
            "duplicate text" to {
                val targets = it.getJSONArray("textTargets")
                targets.put(JSONObject(targets.getJSONObject(0).toString()))
            },
            "combined target cap" to {
                val text = it.getJSONArray("textTargets").getJSONObject(0)
                it.put("textTargets", JSONArray().also { targets ->
                    repeat(62) { index -> targets.put(JSONObject(text.toString()).put("id", "text_$index")) }
                })
            },
            "text collection cap" to {
                val text = it.getJSONArray("textTargets").getJSONObject(0)
                it.put("textTargets", JSONArray().also { targets ->
                    repeat(65) { index -> targets.put(JSONObject(text.toString()).put("id", "text_$index")) }
                })
            },
            "null area" to { it.getJSONArray("textTargets").getJSONObject(0).put("area", JSONObject.NULL) },
            "missing area coordinate" to {
                it.getJSONArray("textTargets").getJSONObject(0).getJSONObject("area").remove("bottom")
            },
            "empty area" to { it.getJSONArray("textTargets").getJSONObject(0).getJSONObject("area").put("right", 10) },
            "area outside frame" to { it.getJSONArray("textTargets").getJSONObject(0).getJSONObject("area").put("bottom", 81) },
        )
        for (field in listOf("id", "name", "text", "frameWidth", "frameHeight")) {
            changes.add("missing $field" to { it.getJSONArray("textTargets").getJSONObject(0).remove(field) })
        }
        for (field in listOf("id", "name")) {
            for (value in listOf(JSONObject.NULL, 1, true, "", "  \n")) {
                changes.add("$field $value" to { it.getJSONArray("textTargets").getJSONObject(0).put(field, value) })
            }
        }
        for (value in listOf(JSONObject.NULL, 1, true, "", "  \n", "x".repeat(513), "Start\u0000Now")) {
            changes.add("text $value" to { it.getJSONArray("textTargets").getJSONObject(0).put("text", value) })
        }
        for (value in listOf("latin", "UNKNOWN", JSONObject.NULL, 1, true)) {
            changes.add("alphabet $value" to { it.getJSONArray("textTargets").getJSONObject(0).put("alphabet", value) })
        }
        for (field in listOf("frameWidth", "frameHeight", "minSimilarity")) {
            for (value in listOf("90", 90.5, true, JSONObject.NULL, -1, 0, Long.MAX_VALUE)) {
                changes.add("$field $value" to { it.getJSONArray("textTargets").getJSONObject(0).put(field, value) })
            }
        }
        for (value in listOf(79, 96, 100)) {
            changes.add("minSimilarity $value" to { it.getJSONArray("textTargets").getJSONObject(0).put("minSimilarity", value) })
        }
        for (value in listOf("10", 10.5, true, JSONObject.NULL, -1, Long.MAX_VALUE)) {
            changes.add("area left $value" to {
                it.getJSONArray("textTargets").getJSONObject(0).getJSONObject("area").put("left", value)
            })
        }
        changes.forEach { (description, change) ->
            val malformed = JSONObject(originalManifest.toString())
            change(malformed)
            assertImportRejected(description,
                zip(entries + ("manifest.json" to malformed.toString().toByteArray(Charsets.UTF_8))))
        }
        // Keep the decimal token in raw JSON: JSONObject serialization normalizes 90.0 to 90.
        val manifestText = originalManifest.toString()
        val textMetadata = originalManifest.getJSONArray("textTargets").getJSONObject(0).toString()
        assertTrue(manifestText.contains(textMetadata))
        for ((field, integer) in listOf("frameWidth" to 100, "frameHeight" to 80, "minSimilarity" to 90,
            "left" to 10, "top" to 20, "right" to 30, "bottom" to 40)) {
            val encodedInteger = "\"$field\":$integer"
            assertTrue("Missing serialized $field", textMetadata.contains(encodedInteger))
            val malformed = manifestText.replace(textMetadata, textMetadata.replace(encodedInteger, "$encodedInteger.0"))
            assertImportRejected("float integer text $field",
                zip(entries + ("manifest.json" to malformed.toByteArray(Charsets.UTF_8))))
        }
        assertEquals(listOf(textTarget()), store.load(original.id).draft.textTargets)
    }

    @Test
    fun `malformed portable capture geometry cannot publish an imported copy`() {
        val geometry = AdvancedImageGeometry(100, 80, AdvancedScreenRect(10, 20, 30, 40))
        val created = store.create(draft().copy(imageTargets = draft().imageTargets.map { it.copy(geometry = geometry) }))
        val entries = unzip(export(created.id))
        val changes = listOf<Pair<String, (JSONObject) -> Unit>>(
            "null geometry" to { it.put("geometry", JSONObject.NULL) },
            "missing crop" to { it.getJSONObject("geometry").remove("captureArea") },
            "string frame width" to { it.getJSONObject("geometry").put("frameWidth", "100") },
            "fractional frame width" to { it.getJSONObject("geometry").put("frameWidth", 100.5) },
            "boolean frame width" to { it.getJSONObject("geometry").put("frameWidth", true) },
            "null frame width" to { it.getJSONObject("geometry").put("frameWidth", JSONObject.NULL) },
            "overflow frame width" to { it.getJSONObject("geometry").put("frameWidth", Long.MAX_VALUE) },
            "empty crop" to { it.getJSONObject("geometry").getJSONObject("captureArea").put("right", 10) },
            "crop outside frame" to { it.getJSONObject("geometry").getJSONObject("captureArea").put("bottom", 81) },
            "fractional crop" to { it.getJSONObject("geometry").getJSONObject("captureArea").put("left", 10.5) },
            "null search area" to { it.getJSONObject("geometry").put("searchArea", JSONObject.NULL) },
            "search smaller than crop" to { it.getJSONObject("geometry").put("searchArea",
                JSONObject().put("left", 0).put("top", 0).put("right", 19).put("bottom", 20)) },
        )
        changes.forEach { (description, change) ->
            val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
            change(manifest.getJSONArray("imageTargets").getJSONObject(0))
            assertImportRejected(description,
                zip(entries + ("manifest.json" to manifest.toString().toByteArray(Charsets.UTF_8))))
        }
    }

    @Test
    fun `backup preserves historical chosen values after a declaration is removed or changes type`() {
        val original = store.create(draft(), chosenValues())
        val changedDeclarations = original.draft.settings
            .filterNot { it.key == "enabled" }
            .map { declaration ->
                if (declaration.key == "count") declaration.copy(defaultValue = AdvancedSettingValue.TextValue("many"))
                else declaration
            }
        store.save(original.id, original.draft.copy(settings = changedDeclarations), 1)

        val restored = store.importPackage(ByteArrayInputStream(export(original.id)))
        assertEquals(chosenValues(), restored.chosenValues)
        assertFalse(restored.settingValues().containsKey("enabled"))
        assertEquals(AdvancedSettingValue.TextValue("many"), restored.settingValues()["count"])

        // Restoring the old declaration makes its previously selected value available again.
        val restoredDeclarations = store.save(restored.id, restored.draft.copy(settings = draft().settings), 1)
        assertEquals(chosenValues(), restoredDeclarations.settingValues())
        assertEquals(AdvancedSettingValue.BooleanValue(false), restoredDeclarations.settingValues()["enabled"])
    }

    @Test
    fun `export and import leave caller owned streams open on success and failure`() {
        val original = store.create(draft(), chosenValues())
        val output = TrackingOutput()
        store.exportPackage(original.id, output)
        assertFalse(output.closed)
        val input = TrackingInput(output.toByteArray())
        store.importPackage(input)
        assertFalse(input.closed)

        val failedInput = TrackingInput(byteArrayOf(1, 2, 3))
        assertThrows(AdvancedMacroStorageException::class.java) { store.importPackage(failedInput) }
        assertFalse(failedInput.closed)
        val failedOutput = TrackingOutput()
        assertThrows(AdvancedMacroStorageException::class.java) { store.exportPackage("invalid", failedOutput) }
        assertFalse(failedOutput.closed)
    }

    @Test
    fun `malformed and truncated archives cannot publish partial macros`() {
        val bytes = seedPackage()
        val entries = unzip(bytes)
        val centralDirectory = findSignature(bytes, byteArrayOf(0x50, 0x4b, 0x01, 0x02))
        assertTrue(centralDirectory > 0)
        val endRecord = findSignature(bytes, byteArrayOf(0x50, 0x4b, 0x05, 0x06))
        assertTrue(endRecord > centralDirectory)
        listOf(
            "not a ZIP" to "not an archive".toByteArray(),
            "truncated payload" to bytes.copyOf(40),
            "missing central directory" to bytes.copyOf(centralDirectory),
            "missing end record" to bytes.copyOf(endRecord),
            "invalid JSON" to zip(entries + ("manifest.json" to "{".toByteArray())),
            "missing manifest" to zip(entries - "manifest.json"),
            "missing source" to zip(entries - "program.py"),
            "missing image" to zip(entries - "images/ready.bin"),
        ).forEach { (description, malformed) -> assertImportRejected(description, malformed) }
    }

    @Test
    fun `unsupported metadata and duplicate declarations are rejected without changing existing macros`() {
        val entries = unzip(seedPackage())
        listOf<Pair<String, (JSONObject) -> Unit>>(
            "wrong format" to { it.put("format", "another-application") },
            "unsupported version" to { it.put("packageVersion", 99) },
            "missing package version" to { it.remove("packageVersion") },
            "missing chosen values" to { it.remove("chosenValues") },
            "duplicate target" to {
                val targets = it.getJSONArray("imageTargets")
                targets.put(JSONObject(targets.getJSONObject(0).toString()))
            },
            "duplicate setting" to {
                val settings = it.getJSONArray("settings")
                settings.put(JSONObject(settings.getJSONObject(0).toString()))
            },
            "invalid target key" to { it.getJSONArray("imageTargets").getJSONObject(0).put("id", "../escape") },
            "unsupported value type" to { it.getJSONObject("chosenValues").getJSONObject("enabled").put("type", "function") },
        ).forEach { (description, change) ->
            val manifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
            change(manifest)
            assertImportRejected(description, zip(entries + ("manifest.json" to manifest.toString().toByteArray(Charsets.UTF_8))))
        }
    }

    @Test
    fun `duplicate unexpected and escaping ZIP paths are refused before touching storage`() {
        val entries = unzip(seedPackage())
        listOf("../escape", "/escape", "images/../escape", "images\\ready.bin", "unexpected.bin").forEach { path ->
            assertImportRejected(path, zip(entries + (path to byteArrayOf(9))))
        }
        val duplicate = replaceAscii(zip(entries + ("another.py" to byteArrayOf(9))), "another.py", "program.py")
        assertImportRejected("duplicate program entry", duplicate)
        assertFalse(File(root.parentFile, "escape").exists())
    }

    @Test
    fun `oversized compressed source assets and metadata are refused without storing a copy`() {
        val entries = unzip(seedPackage())
        assertImportRejected("source size", zip(entries + ("program.py" to ByteArray(512 * 1024 + 1) { 'x'.code.toByte() })))
        assertImportRejected("single image size", zip(entries + ("images/ready.bin" to ByteArray(4 * 1024 * 1024 + 1))))
        val metadata = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
            .put("padding", "x".repeat(514 * 1024))
        assertImportRejected("metadata size", zip(entries + ("manifest.json" to metadata.toString().toByteArray(Charsets.UTF_8))))

        val totalImageEntries = entries.filterKeys { !it.startsWith("images/") }.toMutableMap()
        val totalManifest = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
        val targets = JSONArray()
        repeat(5) { index ->
            val id = "image_$index"
            targets.put(JSONObject().put("id", id).put("name", "Image $index"))
            totalImageEntries["images/$id.bin"] = ByteArray(if (index < 4) 4 * 1024 * 1024 else 1)
        }
        totalManifest.put("imageTargets", targets)
        totalImageEntries["manifest.json"] = totalManifest.toString().toByteArray(Charsets.UTF_8)
        assertImportRejected("total image size", zip(totalImageEntries))
    }

    @Test
    fun `publication failure after a valid import preserves existing macros and removes partial copy`() {
        val bytes = seedPackage()
        val summaries = store.list()
        val files = storageTree()
        val failingStore = AdvancedMacroStore(root) { throw IOException("Simulated publication interruption") }
        assertThrows(AdvancedMacroStorageException::class.java) { failingStore.importPackage(ByteArrayInputStream(bytes)) }
        assertEquals(summaries, store.list())
        assertEquals(files, storageTree())
        assertEquals(1L, store.importPackage(ByteArrayInputStream(bytes)).revision)
    }

    private fun seedPackage(): ByteArray = export(store.create(draft(), chosenValues()).id)

    private fun export(id: String): ByteArray = ByteArrayOutputStream().also { store.exportPackage(id, it) }.toByteArray()

    private fun assertImportRejected(description: String, bytes: ByteArray) {
        val summaries = store.list()
        val files = storageTree()
        assertThrows(description, AdvancedMacroStorageException::class.java) {
            store.importPackage(ByteArrayInputStream(bytes))
        }
        assertEquals("$description changed the macro list", summaries, store.list())
        assertEquals("$description left changed or partial files", files, storageTree())
    }

    private fun storageTree(): Map<String, List<Byte>?> = root.walkTopDown().associate { file ->
        file.relativeTo(root).path to if (file.isFile) file.readBytes().toList() else null
    }

    private fun zip(entries: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { buffer ->
        ZipOutputStream(buffer).use { output ->
            entries.forEach { (name, bytes) ->
                output.putNextEntry(ZipEntry(name))
                output.write(bytes)
                output.closeEntry()
            }
        }
    }.toByteArray()

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> = linkedMapOf<String, ByteArray>().also { entries ->
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                entries[entry.name] = input.readBytes()
                input.closeEntry()
            }
        }
    }

    private fun findSignature(bytes: ByteArray, signature: ByteArray): Int =
        (0..bytes.size - signature.size).firstOrNull { offset ->
            signature.indices.all { bytes[offset + it] == signature[it] }
        } ?: -1

    private fun replaceAscii(bytes: ByteArray, from: String, to: String): ByteArray {
        require(from.length == to.length)
        val before = from.toByteArray(Charsets.US_ASCII)
        val after = to.toByteArray(Charsets.US_ASCII)
        val result = bytes.copyOf()
        var replacements = 0
        for (offset in 0..result.size - before.size) {
            if (before.indices.all { result[offset + it] == before[it] }) {
                after.copyInto(result, offset)
                replacements++
            }
        }
        assertEquals("Both ZIP filename headers must be changed", 2, replacements)
        return result
    }

    private fun draft() = AdvancedMacroDraft(
        name = "Battle",
        source = "# unchanged café 🍃\r\n\r\nif unfinished(\n    # draft\r\n",
        imageTargets = listOf(
            AdvancedImageTarget("ready", "Ready", byteArrayOf(0, 1, -1, 37), threshold = 9),
            AdvancedImageTarget("reward", "Récompense", byteArrayOf(9, 8, 7, 6), threshold = 20),
        ),
        settings = listOf(
            AdvancedSettingDeclaration("enabled", "Enabled", AdvancedSettingValue.BooleanValue(true)),
            AdvancedSettingDeclaration("count", "Battle count", AdvancedSettingValue.IntegerValue(10)),
            AdvancedSettingDeclaration("delay", "Delay", AdvancedSettingValue.DecimalValue(0.75)),
            AdvancedSettingDeclaration("text", "Reusable text", AdvancedSettingValue.TextValue("default café")),
        ),
    )

    private fun chosenValues(): Map<String, AdvancedSettingValue> = linkedMapOf(
        "enabled" to AdvancedSettingValue.BooleanValue(false),
        "count" to AdvancedSettingValue.IntegerValue(4_294_967_300),
        "delay" to AdvancedSettingValue.DecimalValue(1.25),
        "text" to AdvancedSettingValue.TextValue("chosen 🍃\r\nline"),
    )

    private fun colorTarget() = AdvancedColorTarget("status_color", "Status color", 0xAABBCC,
        100, 80, AdvancedScreenRect(10, 20, 30, 40))

    private fun textTarget(id: String = "status_text") = AdvancedTextTarget(id, "Status text", "Ready café 🍃",
        100, 80, AdvancedScreenRect(10, 20, 30, 40))

    private class TrackingOutput : ByteArrayOutputStream() {
        var closed = false
            private set

        override fun close() {
            closed = true
            super.close()
        }
    }

    private class TrackingInput(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed = false
            private set

        override fun close() {
            closed = true
            super.close()
        }
    }
}
