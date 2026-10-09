/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import android.app.Application
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroSummary
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class AdvancedMacroCatalogRepositoryTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun `alpha off catalog never instantiates or reads its store`() = runTest {
        var createdStore = false
        val repository = AdvancedMacroCatalogRepository(false, {
            createdStore = true
            error("The public-build catalog must not access files")
        }, StandardTestDispatcher(testScheduler))
        repository.refresh()
        assertTrue(repository.catalog.first().isEmpty())
        assertFalse(createdStore)
        assertNull(repository.error.value)
    }

    @Test
    fun `an active catalog observes another store saving and deleting its macro`() = runTest {
        val root = temporaryFolder.newFolder("catalog")
        val store = AdvancedMacroStore(root)
        val created = store.create(AdvancedMacroDraft("Original", "pass\n"))
        val repository = AdvancedMacroCatalogRepository(true, { store }, StandardTestDispatcher(testScheduler))
        val snapshots = mutableListOf<List<AdvancedMacroSummary>>()
        val observation = launch { repository.catalog.take(3).toList(snapshots) }
        runCurrent()
        val anotherStore = AdvancedMacroStore(File(root, "."))
        anotherStore.save(created.id, created.draft.copy(name = "Renamed"), 1)
        runCurrent()
        anotherStore.delete(created.id)
        runCurrent()
        observation.join()

        assertEquals(listOf(
            listOf(AdvancedMacroSummary(created.id, "Original", 1)),
            listOf(AdvancedMacroSummary(created.id, "Renamed", 2)),
            emptyList(),
        ), snapshots)
        assertNull(repository.error.value)
    }

    @Test
    fun `catalog errors retain the last readable snapshot and refresh recovers`() = runTest {
        val root = temporaryFolder.newFolder("catalog")
        val store = AdvancedMacroStore(root)
        val created = store.create(AdvancedMacroDraft("Kept", "pass\n"))
        val repository = AdvancedMacroCatalogRepository(true, { store }, StandardTestDispatcher(testScheduler))
        val original = repository.catalog.first()
        val manifest = File(root, "${created.id}/revision-1/manifest.json")
        val validManifest = manifest.readText()
        manifest.writeText("unfinished")
        repository.refresh()
        assertEquals(original, repository.catalog.first())
        assertTrue(repository.error.value != null)
        manifest.writeText(validManifest)
        repository.refresh()
        assertEquals(original, repository.catalog.first())
        assertNull(repository.error.value)
    }
}
