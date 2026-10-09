/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingType
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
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
class AdvancedOverlayEditorSessionTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun `invalid source saves exactly without replacing chosen input values`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft(), mapOf("count" to AdvancedSettingValue.IntegerValue(9)))
        val notifications = mutableListOf<AdvancedMacroDocument>()
        val session = AdvancedOverlayEditorSession(store, original.id, AnalysisService(), this,
            { notifications.add(it) }, StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            val source = "# café 🍃\r\nif unfinished(\n    # keep this draft\r\n"
            session.state.value.editor!!.setSource(source)
            runCurrent()
            assertFalse(session.state.value.sourceState!!.analysis!!.valid)
            assertTrue(session.state.value.dirty)

            session.save()
            runCurrent()
            val saved = store.load(original.id)
            assertEquals(source, saved.draft.source)
            assertEquals(AdvancedSettingValue.IntegerValue(9), saved.chosenValues["count"])
            assertEquals(1, notifications.size)
            assertDocumentEquals(saved, notifications.single())
            assertFalse(session.state.value.dirty)
            assertNull(session.state.value.error)
        } finally { session.stopAndDrain() }
    }

    @Test
    fun `external revision conflicts preserve local source until explicit reload`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft())
        val session = AdvancedOverlayEditorSession(store, original.id, AnalysisService(), this, {},
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            val editor = session.state.value.editor!!
            editor.setSource("if local unfinished(\r\n")
            runCurrent()
            val external = store.save(original.id, original.draft.copy(source = "external = 8\n"), original.revision)

            session.save()
            runCurrent()
            assertEquals("if local unfinished(\r\n", editor.state.value.source)
            assertEquals(original.revision, session.state.value.document!!.revision)
            assertDocumentEquals(external, store.load(original.id))
            assertTrue(session.state.value.revisionConflict)
            assertTrue(session.state.value.error!!.contains("Your draft was kept"))

            session.reloadDiscardingDraft()
            runCurrent()
            assertDocumentEquals(external, session.state.value.document!!)
            assertEquals(external.draft.source, session.state.value.editor!!.state.value.source)
            assertFalse(session.state.value.revisionConflict)
            assertFalse(session.state.value.dirty)
        } finally { session.stopAndDrain() }
    }

    @Test
    fun `metadata saves atomically include the current unfinished source and stable assets`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft(), mapOf("count" to AdvancedSettingValue.IntegerValue(9)))
        val session = AdvancedOverlayEditorSession(store, original.id, AnalysisService(), this, {},
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            val source = "if unfinished(\n# exact invalid draft\n"
            session.state.value.editor!!.setSource(source)
            runCurrent()
            var successfulForms = 0
            session.updateSetting(original.revision, "count", "count", "Rounds", AdvancedSettingType.INTEGER, "4") {
                successfulForms++
            }
            runCurrent()
            var saved = store.load(original.id)
            assertEquals(source, saved.draft.source)
            assertEquals("Rounds", saved.draft.settings.single().name)
            assertEquals(AdvancedSettingValue.IntegerValue(9), saved.chosenValues["count"])
            assertEquals(1, successfulForms)

            session.updateImageTarget(saved.revision, "image", "Boss", "7", saved.draft.imageTargets.single().geometry)
            runCurrent()
            saved = store.load(original.id)
            assertArrayEquals(original.draft.imageTargets.single().encodedImage, saved.draft.imageTargets.single().encodedImage)
            assertEquals(7, saved.draft.imageTargets.single().threshold)
            session.updateColorTarget(saved.revision, "color", saved.draft.colorTargets.single().copy(name = "Health", threshold = 8))
            runCurrent()
            saved = store.load(original.id)
            session.putTextTarget(saved.revision, "text", saved.draft.textTargets.single().copy(name = "Start", text = "PLAY"))
            runCurrent()
            saved = store.load(original.id)
            session.putTextTarget(saved.revision, null, saved.draft.textTargets.single().copy(id = "other", name = "Other"))
            runCurrent()
            saved = store.load(original.id)
            session.updateSetting(saved.revision, null, "enabled", "Enabled", AdvancedSettingType.BOOLEAN, "true")
            runCurrent()
            saved = store.load(original.id)
            session.removeSetting(saved.revision, "enabled")
            runCurrent()
            saved = store.load(original.id)
            assertEquals(source, saved.draft.source)
            assertEquals(listOf("text", "other"), saved.draft.textTargets.map { it.id })
            assertEquals("Health", saved.draft.colorTargets.single().name)
            assertEquals(AdvancedSettingValue.IntegerValue(9), saved.chosenValues["count"])
            assertNull(session.state.value.error)

            session.updateSetting(original.revision, "count", "count", "Stale", AdvancedSettingType.INTEGER, "1") {
                successfulForms++
            }
            runCurrent()
            assertDocumentEquals(saved, store.load(original.id))
            assertEquals(1, successfulForms)
            assertTrue(session.state.value.revisionConflict)
        } finally { session.stopAndDrain() }
    }

    @Test
    fun `invalid metadata and conflicting target keys keep the form open and draft intact`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val original = store.create(draft())
        val session = AdvancedOverlayEditorSession(store, original.id, AnalysisService(), this, {},
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            session.state.value.editor!!.setSource("new draft\r\n")
            runCurrent()
            var completed = false
            session.updateImageTarget(original.revision, "image", "Boss", "99", original.draft.imageTargets.single().geometry) {
                completed = true
            }
            assertFalse(completed)
            assertNotNull(session.state.value.error)
            assertDocumentEquals(original, store.load(original.id))
            session.clearMessage()
            session.putTextTarget(original.revision, null, original.draft.textTargets.single().copy(id = "image")) {
                completed = true
            }
            assertFalse(completed)
            assertEquals("new draft\r\n", session.state.value.editor!!.state.value.source)
            assertTrue(session.state.value.dirty)
            assertDocumentEquals(original, store.load(original.id))
            session.clearMessage()
            session.updateColorTarget(original.revision, "color", original.draft.colorTargets.single().copy(id = "renamed")) {
                completed = true
            }
            assertFalse(completed)
            assertNotNull(session.state.value.error)
            assertDocumentEquals(original, store.load(original.id))
        } finally { session.stopAndDrain() }
    }

    @Test
    fun `typing during a commit remains dirty and is not replaced by the saved snapshot`() = runTest {
        val root = temporaryFolder.newFolder()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val block = AtomicBoolean(false)
        val store = AdvancedMacroStore(root) {
            if (block.get()) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "Test commit was not released" }
            }
        }
        val original = store.create(draft())
        val analysis = AnalysisService()
        val saved = CompletableDeferred<Unit>()
        val session = AdvancedOverlayEditorSession(store, original.id, analysis, this, { saved.complete(Unit) })
        try {
            runCurrent()
            withContext(Dispatchers.IO) { withTimeout(5_000) { analysis.firstAnalysis.await() } }
            val editor = session.state.value.editor!!
            editor.setSource("saved = 1\n")
            runCurrent()
            block.set(true)
            session.save()
            runCurrent()
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            editor.setSource("later unfinished(\r\n")
            runCurrent()
            assertTrue(session.state.value.saving)
            release.countDown()
            withContext(Dispatchers.IO) { withTimeout(5_000) { saved.await() } }
            runCurrent()
            assertEquals("saved = 1\n", store.load(original.id).draft.source)
            assertEquals("later unfinished(\r\n", editor.state.value.source)
            assertTrue(session.state.value.dirty)
        } finally {
            release.countDown()
            session.stopAndDrain()
        }
    }

    @Test
    fun `closing drains the committed save and suppresses callbacks and later writes`() = runTest {
        val root = temporaryFolder.newFolder()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val block = AtomicBoolean(false)
        val store = AdvancedMacroStore(root) {
            if (block.get()) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "Test commit was not released" }
            }
        }
        val original = store.create(draft())
        val analysis = AnalysisService()
        var notifications = 0
        var formCompleted = false
        val session = AdvancedOverlayEditorSession(store, original.id, analysis, this, { notifications++ })
        try {
            runCurrent()
            withContext(Dispatchers.IO) { withTimeout(5_000) { analysis.firstAnalysis.await() } }
            session.state.value.editor!!.setSource("if unfinished(\n# committed before closing\n")
            runCurrent()
            block.set(true)
            session.save { formCompleted = true }
            runCurrent()
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            val draining = launch { session.stopAndDrain() }
            runCurrent()
            assertTrue(session.state.value.closed)
            assertFalse(draining.isCompleted)
            session.state.value.editor!!.setSource("must not replace the committed draft")
            session.save()
            release.countDown()
            withContext(Dispatchers.IO) { withTimeout(5_000) { draining.join() } }
            val reopened = store.load(original.id)
            assertEquals("if unfinished(\n# committed before closing\n", reopened.draft.source)
            assertEquals(original.revision + 1, reopened.revision)
            assertEquals(0, notifications)
            assertFalse(formCompleted)
            assertFalse(session.state.value.saving)
            assertEquals(reopened.revision, store.load(original.id).revision)
        } finally {
            release.countDown()
            session.stopAndDrain()
        }
    }

    @Test
    fun `missing macro does not load or create a fallback`() = runTest {
        val store = AdvancedMacroStore(temporaryFolder.newFolder())
        val session = AdvancedOverlayEditorSession(store, "missing", AnalysisService(), this, {},
            StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            assertNull(session.state.value.document)
            assertNull(session.state.value.editor)
            assertNotNull(session.state.value.error)
            assertTrue(store.list().isEmpty())
        } finally { session.stopAndDrain() }
    }

    private fun assertDocumentEquals(expected: AdvancedMacroDocument, actual: AdvancedMacroDocument) {
        assertEquals(expected.id, actual.id)
        assertEquals(expected.revision, actual.revision)
        assertEquals(expected.chosenValues, actual.chosenValues)
        assertEquals(expected.draft.copy(imageTargets = emptyList()), actual.draft.copy(imageTargets = emptyList()))
        assertEquals(expected.draft.imageTargets.size, actual.draft.imageTargets.size)
        expected.draft.imageTargets.zip(actual.draft.imageTargets).forEach { (left, right) ->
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

    private class AnalysisService : PythonSourceAnalysisService {
        val firstAnalysis = CompletableDeferred<Unit>()
        override suspend fun analyze(source: String): PythonSourceAnalysis {
            firstAnalysis.complete(Unit)
            return PythonSourceAnalysis(source = source, revision = "revision:$source",
                valid = "unfinished(" !in source, diagnostics = emptyList(), statements = emptyList())
        }
        override suspend fun applyPatch(source: String, patch: PythonSourcePatch): PythonSourcePatchResult =
            error("Not used by these storage-lifetime tests")
    }
}
