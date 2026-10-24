/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureResource
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedReferenceLayout
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedMacroEditorSessionTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private val recordedStrokes = """[
        {"start": 0.0, "duration": 0.08, "path": {"nodes": [{"position": {"y": 20.0, "x": 10.0}}]}}
    ]"""

    @Test fun `reference only edits are dirty and save as a clean fixed revision`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft())
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), this,
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            val reference = AdvancedReferenceLayout(100, 100, "fit", "bottom")
            assertTrue(session.updateDraft(session.state.value.generation) { it.copy(referenceLayout = reference) })
            assertTrue(session.dirty)
            session.save()
            runCurrent()
            assertFalse(session.dirty)
            assertEquals(reference, store.load(original.id).draft.referenceLayout)
            assertEquals(original.revision + 1, store.load(original.id).revision)
        } finally { session.closeAndDrain() }
    }

    @Test fun `helper-only edits are dirty and save with the complete draft`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft())
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), this,
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            val helpers = mutableMapOf("army.py" to "def unfinished(\r\n")
            assertTrue(session.updateDraft(session.state.value.generation) { it.copy(modules = helpers) })
            helpers["army.py"] = "external change"
            assertTrue(session.dirty)
            session.save()
            runCurrent()
            assertFalse(session.dirty)
            val saved = store.load(original.id)
            assertEquals(mapOf("army.py" to "def unfinished(\r\n"), saved.draft.modules)
            assertEquals(original.draft.source, saved.draft.source)
        } finally { session.closeAndDrain() }
    }

    @Test fun `phone file edits save synchronously alongside the entry point and keep renamed imports explicit`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft())
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), this,
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            assertTrue(session.addPythonFile("helpers/army.py"))
            assertTrue(session.setPythonFileSource("helpers/army.py", "def unfinished(\r\n"))
            assertTrue(session.setPythonFileSource("program.py", "import helpers.army\n"))
            assertTrue(session.dirty)
            session.save()
            runCurrent()
            assertFalse(session.dirty)
            assertEquals("def unfinished(\r\n", store.load(original.id).draft.modules["helpers/army.py"])
            assertEquals("import helpers.army\n", store.load(original.id).draft.source)
            assertTrue(session.renamePythonFile("helpers/army.py", "army.py"))
            assertFalse(session.setPythonFileSource("helpers/army.py", "late edit"))
            assertEquals("import helpers.army\n", session.state.value.draft?.source)
            assertEquals(mapOf("army.py" to "def unfinished(\r\n"), session.state.value.draft?.modules)
            assertTrue(session.deletePythonFile("army.py"))
            assertTrue(session.state.value.draft!!.modules.isEmpty())
            assertFalse(session.deletePythonFile("program.py"))
            assertFalse(session.renamePythonFile("program.py", "other.py"))
        } finally { session.closeAndDrain() }
    }

    @Test fun `invalid file operations and discard preserve the saved project`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft().copy(modules = mapOf("army.py" to "saved")))
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), this,
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            assertFalse(session.addPythonFile("../other.py"))
            assertFalse(session.addPythonFile("army.py"))
            assertFalse(session.renamePythonFile("army.py", "program.py"))
            assertEquals(mapOf("army.py" to "saved"), session.state.value.draft?.modules)
            assertTrue(session.setPythonFileSource("army.py", "unsaved"))
            session.reloadDiscardingDraft()
            runCurrent()
            assertEquals(mapOf("army.py" to "saved"), session.state.value.draft?.modules)
            assertFalse(session.dirty)
        } finally { session.closeAndDrain() }
    }

    @Test
    fun `gesture reference-only changes are dirty and survive save`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val gesture = AdvancedGestureResource("reward", "Reward", recordedStrokes)
        val original = store.create(draft().copy(gestures = listOf(gesture)))
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), this,
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            val reference = io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureGeometry(100, 200)
            assertTrue(session.updateDraft(session.state.value.generation) {
                it.copy(gestures = listOf(gesture.copy(geometry = reference)))
            })
            assertTrue(session.dirty)
            session.save()
            runCurrent()
            assertFalse(session.dirty)
            assertEquals(reference, store.load(original.id).draft.gestures.single().geometry)
        } finally { session.closeAndDrain() }
    }

    @Test
    fun `save completion is clean and idle despite gesture JSON serialization`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft())
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), this,
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            val gesture = AdvancedGestureResource("reward", "Reward", recordedStrokes)
            assertTrue(session.updateDraft(session.state.value.generation) {
                it.copy(gestures = listOf(gesture), source = "macro.gesture('reward')\n")
            })
            var closed = false
            session.save {
                assertFalse(session.state.value.busy)
                assertFalse(session.dirty)
                closed = true // Same clean-state gate used by the root Save and Close buttons.
            }
            runCurrent()
            assertTrue(closed)
            assertFalse(session.dirty)
            assertEquals("macro.gesture('reward')\n", store.load(original.id).draft.source)
            // Reordered keys and integer/decimal spelling are also the same gesture.
            val reordered = """[{"duration":0.08,"path":{"nodes":[{"position":{"x":10,"y":20}}]},"start":0}]"""
            assertTrue(session.updateDraft(session.state.value.generation) {
                it.copy(gestures = listOf(gesture.copy(strokes = reordered)))
            })
            assertFalse(session.dirty)
            assertTrue(session.updateDraft(session.state.value.generation) {
                it.copy(gestures = listOf(gesture.copy(strokes = reordered.replace("\"x\":10", "\"x\":30"))))
            })
            assertTrue(session.dirty)
        } finally { session.closeAndDrain() }
    }

    @Test
    fun `saving inline gesture extracts a resource and leaves both editors clean`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft())
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(recordedStrokes), this,
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            session.state.value.editor!!.setSource("macro.gesture($recordedStrokes)\n")
            runCurrent()
            var closed = false
            session.save {
                assertFalse(session.dirty)
                assertFalse(session.state.value.busy)
                assertEquals("macro.gesture(\"gesture_1\")\n", session.state.value.editor!!.state.value.source)
                closed = true
            }
            runCurrent()
            assertTrue(closed)
            assertEquals(1, store.load(original.id).draft.gestures.size)
            assertFalse(session.dirty)
            val revision = store.load(original.id).revision
            session.save()
            runCurrent()
            assertEquals(revision, store.load(original.id).revision)
        } finally { session.closeAndDrain() }
    }

    @Test
    fun `parent cancellation releases desktop editing lease after child drain`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft())
        val owner = kotlinx.coroutines.SupervisorJob()
        val scope = kotlinx.coroutines.CoroutineScope(StandardTestDispatcher(testScheduler) + owner)
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), scope,
            StandardTestDispatcher(testScheduler))
        runCurrent()
        org.junit.Assert.assertThrows(io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroEditorOpenException::class.java) {
            store.saveFromComputer(original.id, original.draft, original.revision)
        }
        owner.cancel()
        runCurrent()
        owner.join()
        assertEquals(2L, store.saveFromComputer(original.id, original.draft, original.revision).revision)
        session.closeAndDrain()
    }

    @Test
    fun `child apply changes only the shared working draft and explicit discard restores all metadata`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft())
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), this,
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            val initial = session.state.value
            // A cancelled child has only its own form values, never an applied session mutation.
            val cancelledForm = initial.draft!!.copy(name = "Cancelled")
            assertEquals("Cancelled", cancelledForm.name)
            assertFalse(session.dirty)
            assertDocumentEquals(original, store.load(original.id))

            assertTrue(session.updateDraft(initial.generation) { current ->
                current.copy(name = "Edited",
                    imageTargets = current.imageTargets.map { it.copy(name = "Boss") },
                    colorTargets = current.colorTargets.map { it.copy(name = "Health") },
                    textTargets = current.textTargets.map { it.copy(text = "PLAY") },
                    settings = current.settings.map { it.copy(name = "Rounds") })
            })
            assertTrue(session.state.value.dirty)
            assertEquals(initial.generation + 1, session.state.value.generation)
            assertEquals("Rounds", session.state.value.draft!!.settings.single().name)
            assertDocumentEquals(original, store.load(original.id))

            assertFalse(session.updateDraft(initial.generation) { it.copy(name = "Stale") })
            assertEquals("Edited", session.state.value.draft!!.name)
            assertNotNull(session.state.value.error)

            session.reloadDiscardingDraft()
            runCurrent()
            assertDraftEquals(original.draft, session.state.value.draft!!)
            assertFalse(session.dirty)
            assertNull(session.state.value.error)
        } finally { session.closeAndDrain() }
    }

    @Test
    fun `generation tracks exact typing synchronously but not analysis or identical asset copies`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft())
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), this,
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            val initial = session.state.value.generation
            assertTrue(session.updateDraft(initial) { current ->
                current.copy(imageTargets = current.imageTargets.map { it.copy(encodedImage = it.encodedImage.copyOf()) })
            })
            assertEquals(initial, session.state.value.generation)
            assertFalse(session.dirty)

            val source = "# café 🍃\r\nif unfinished(\n"
            session.state.value.editor!!.setSource(source)
            assertEquals(source, session.state.value.draft!!.source)
            assertEquals(source, session.state.value.sourceState!!.source)
            assertEquals(initial + 1, session.state.value.generation)
            assertTrue(session.state.value.sourceState!!.isAnalyzing)
            runCurrent()
            assertEquals(initial + 1, session.state.value.generation)
            assertFalse(session.state.value.sourceState!!.analysis!!.valid)

            assertTrue(session.updateDraft(initial + 1) { it.copy(source = "changed = 2\n", name = "Native") })
            assertEquals(initial + 2, session.state.value.generation)
            assertEquals("changed = 2\n", session.state.value.editor!!.state.value.source)
            runCurrent()
            assertEquals(initial + 2, session.state.value.generation)
        } finally { session.closeAndDrain() }
    }

    @Test
    fun `root save atomically includes unfinished source metadata and current chosen values`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft(), mapOf("count" to AdvancedSettingValue.IntegerValue(9)))
        val notifications = mutableListOf<AdvancedMacroDocument>()
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), this,
            StandardTestDispatcher(testScheduler), { notifications.add(it) })
        try {
            runCurrent()
            val source = "# retain exact draft\r\nif unfinished(\n"
            session.state.value.editor!!.setSource(source)
            assertTrue(session.updateDraft(session.state.value.generation) { current ->
                current.copy(name = "Saved", settings = current.settings.map { it.copy(name = "Rounds") },
                    textTargets = current.textTargets.map { it.copy(text = "PLAY") })
            })
            store.updateChosenValues(original.id, mapOf("count" to AdvancedSettingValue.IntegerValue(12)))
            var completed = false
            session.save { completed = true }
            runCurrent()

            val saved = store.load(original.id)
            assertEquals(source, saved.draft.source)
            assertEquals("Saved", saved.draft.name)
            assertEquals("Rounds", saved.draft.settings.single().name)
            assertEquals("PLAY", saved.draft.textTargets.single().text)
            assertArrayEquals(original.draft.imageTargets.single().encodedImage, saved.draft.imageTargets.single().encodedImage)
            assertEquals(AdvancedSettingValue.IntegerValue(12), saved.chosenValues["count"])
            assertEquals(original.revision + 1, saved.revision)
            assertDocumentEquals(saved, notifications.single())
            assertTrue(completed)
            assertFalse(session.dirty)
            assertNull(session.state.value.error)

            session.save()
            runCurrent()
            assertEquals(saved.revision, store.load(original.id).revision)
            assertFalse(session.dirty)
        } finally { session.closeAndDrain() }
    }

    @Test
    fun `revision conflict keeps source and metadata until explicit discard`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft())
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), this,
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            session.state.value.editor!!.setSource("if local unfinished(\r\n")
            assertTrue(session.updateDraft(session.state.value.generation) { it.copy(name = "Local") })
            val external = store.save(original.id, original.draft.copy(name = "External", source = "external = 8\n"),
                original.revision)

            session.save()
            runCurrent()
            assertEquals("Local", session.state.value.draft!!.name)
            assertEquals("if local unfinished(\r\n", session.state.value.draft!!.source)
            assertEquals(original.revision, session.state.value.document!!.revision)
            assertTrue(session.state.value.revisionConflict)
            assertTrue(session.state.value.error!!.contains("Your draft was kept"))
            assertDocumentEquals(external, store.load(original.id))

            session.reloadDiscardingDraft()
            runCurrent()
            assertDocumentEquals(external, session.state.value.document!!)
            assertDraftEquals(external.draft, session.state.value.draft!!)
            assertFalse(session.state.value.revisionConflict)
            assertFalse(session.dirty)
        } finally { session.closeAndDrain() }
    }

    @Test
    fun `source and metadata edits during save remain dirty and belong to the next save`() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val block = AtomicBoolean(false)
        val store = AdvancedMacroStore(temporaryFolder.newFolder()) {
            if (block.get()) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "Test commit was not released" }
            }
        }
        val original = store.create(draft())
        val analysis = AnalysisService()
        val saved = CompletableDeferred<Unit>()
        val session = AdvancedMacroEditorSession(store, original.id, analysis, this, onSaved = { saved.complete(Unit) })
        try {
            runCurrent()
            withContext(Dispatchers.IO) { withTimeout(5_000) { analysis.firstAnalysis.await() } }
            session.state.value.editor!!.setSource("saved = 1\n")
            assertTrue(session.updateDraft(session.state.value.generation) { it.copy(name = "First") })
            block.set(true)
            session.save()
            runCurrent()
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })

            session.state.value.editor!!.setSource("later unfinished(\r\n")
            assertTrue(session.updateDraft(session.state.value.generation) { it.copy(name = "Later") })
            assertTrue(session.state.value.saving)
            release.countDown()
            withContext(Dispatchers.IO) { withTimeout(5_000) { saved.await() } }
            runCurrent()
            assertEquals("saved = 1\n", store.load(original.id).draft.source)
            assertEquals("First", session.state.value.document!!.draft.name)
            assertEquals("later unfinished(\r\n", session.state.value.draft!!.source)
            assertEquals("Later", session.state.value.draft!!.name)
            assertTrue(session.dirty)

            block.set(false)
            val nextSave = CompletableDeferred<Unit>()
            session.save { nextSave.complete(Unit) }
            runCurrent()
            withContext(Dispatchers.IO) { withTimeout(5_000) { nextSave.await() } }
            runCurrent()
            assertEquals("Later", store.load(original.id).draft.name)
            assertEquals("later unfinished(\r\n", store.load(original.id).draft.source)
            assertFalse(session.dirty)
        } finally {
            release.countDown()
            session.closeAndDrain()
        }
    }

    @Test
    fun `failed publication leaves the previous complete revision and retains the working draft`() = runTest {
        val reject = AtomicBoolean(false)
        val store = AdvancedMacroStore(temporaryFolder.newFolder()) {
            if (reject.get()) throw IOException("Cannot publish")
        }
        val original = store.create(draft())
        val session = AdvancedMacroEditorSession(store, original.id, AnalysisService(), this,
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            assertTrue(session.updateDraft(session.state.value.generation) { it.copy(name = "Local", source = "local = 7\n") })
            reject.set(true)
            session.save()
            runCurrent()
            assertDocumentEquals(original, store.load(original.id))
            assertEquals("Local", session.state.value.draft!!.name)
            assertEquals("local = 7\n", session.state.value.editor!!.state.value.source)
            assertTrue(session.dirty)
            assertNotNull(session.state.value.error)
            assertFalse(session.state.value.revisionConflict)
            assertFalse(session.state.value.saving)
        } finally { session.closeAndDrain() }
    }

    @Test
    fun `closing drains a started save and revokes callbacks and further editing`() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val block = AtomicBoolean(false)
        val store = AdvancedMacroStore(temporaryFolder.newFolder()) {
            if (block.get()) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "Test commit was not released" }
            }
        }
        val original = store.create(draft())
        val analysis = AnalysisService()
        var notifications = 0
        var completed = false
        val session = AdvancedMacroEditorSession(store, original.id, analysis, this, onSaved = { notifications++ })
        try {
            runCurrent()
            withContext(Dispatchers.IO) { withTimeout(5_000) { analysis.firstAnalysis.await() } }
            session.state.value.editor!!.setSource("committed = 1\n")
            block.set(true)
            session.save { completed = true }
            runCurrent()
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            val draining = launch { session.closeAndDrain() }
            runCurrent()
            assertTrue(session.state.value.closed)
            assertFalse(draining.isCompleted)
            session.state.value.editor!!.setSource("must not be saved\n")
            assertFalse(session.updateDraft(session.state.value.generation) { it.copy(name = "Closed") })
            session.save()
            release.countDown()
            withContext(Dispatchers.IO) { withTimeout(5_000) { draining.join() } }
            assertEquals("committed = 1\n", store.load(original.id).draft.source)
            assertEquals(original.revision + 1, store.load(original.id).revision)
            assertEquals(0, notifications)
            assertFalse(completed)
            assertFalse(session.state.value.saving)
        } finally {
            release.countDown()
            session.closeAndDrain()
        }
    }

    private fun assertDocumentEquals(expected: AdvancedMacroDocument, actual: AdvancedMacroDocument) {
        assertEquals(expected.id, actual.id)
        assertEquals(expected.revision, actual.revision)
        assertEquals(expected.chosenValues, actual.chosenValues)
        assertDraftEquals(expected.draft, actual.draft)
    }

    private fun assertDraftEquals(expected: AdvancedMacroDraft, actual: AdvancedMacroDraft) {
        assertEquals(expected.copy(imageTargets = emptyList()), actual.copy(imageTargets = emptyList()))
        assertEquals(expected.imageTargets.size, actual.imageTargets.size)
        expected.imageTargets.zip(actual.imageTargets).forEach { (left, right) ->
            assertEquals(left.id, right.id)
            assertEquals(left.name, right.name)
            assertEquals(left.threshold, right.threshold)
            assertEquals(left.geometry, right.geometry)
            assertArrayEquals(left.encodedImage, right.encodedImage)
        }
    }

    private fun draft(): AdvancedMacroDraft = AdvancedMacroDraft(
        name = "Battle", source = "count = 1\n",
        imageTargets = listOf(AdvancedImageTarget("image", "Image", byteArrayOf(1, 2, 3),
            geometry = AdvancedImageGeometry(100, 100, AdvancedScreenRect(0, 0, 10, 10)))),
        colorTargets = listOf(AdvancedColorTarget("color", "Color", 0x00FF00, 100, 100,
            AdvancedScreenRect(20, 20, 30, 30))),
        textTargets = listOf(AdvancedTextTarget("text", "Text", "START", 100, 100)),
        settings = listOf(AdvancedSettingDeclaration("count", "Count", AdvancedSettingValue.IntegerValue(3))),
    )

    private class AnalysisService(private val inlineGesture: String? = null) : PythonSourceAnalysisService {
        val firstAnalysis = CompletableDeferred<Unit>()
        override suspend fun analyze(source: String): PythonSourceAnalysis {
            firstAnalysis.complete(Unit)
            val statements = if (inlineGesture != null && source == "macro.gesture($inlineGesture)\n") {
                val span = PythonSourceSpan(0, source.length - 1)
                listOf(PythonSourceStatement("root/0", "action", "Gesture", span, emptyList(), emptyList(),
                    gesture = PythonSourceGesture(inlineGesture, span)))
            } else emptyList()
            return PythonSourceAnalysis(source = source, revision = "revision:$source",
                valid = "unfinished(" !in source, diagnostics = emptyList(), statements = statements)
        }
        override suspend fun applyPatch(source: String, patch: PythonSourcePatch): PythonSourcePatchResult =
            error("Not used by these draft-lifecycle tests")
    }
}
