/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import android.app.Application
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.advanced.storage.*
import java.io.*
import java.util.zip.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedScenarioBackupTest {
    @get:Rule val folder = TemporaryFolder()
    private fun backup(root: File) = AdvancedScenarioBackup(object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
        override fun getFilesDir() = root
    })

    @Test
    fun `nested export leaves container usable and imports exact independently owned copies`() = runTest {
        val root = folder.newFolder()
        val store = AdvancedMacroStore(File(root, "advanced-macros-alpha"))
        val original = store.create(AdvancedMacroDraft("Battle", "# exact source\n", showInputs = true))
        val handler = backup(root)
        val entry = handler.export(listOf(original.id, original.id)).single()
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry(entry.path)); entry.write(zip); zip.closeEntry()
            zip.putNextEntry(ZipEntry("after.txt")); zip.write("still open".toByteArray()); zip.closeEntry()
        }
        ZipInputStream(ByteArrayInputStream(bytes.toByteArray())).use { zip ->
            assertEquals(entry.path, zip.nextEntry.name)
            assertEquals(true, handler.restore(entry.path, zip))
            assertEquals("after.txt", zip.nextEntry.name)
            assertEquals("still open", zip.readBytes().toString(Charsets.UTF_8))
        }
        val copied = store.list().single { it.id != original.id }
        assertEquals(original.draft, store.load(copied.id).draft)
        assertEquals(1L, copied.revision)
    }

    @Test
    fun `normal picker recognizes standalone advanced package and ignores general backup`() = runTest {
        val root = folder.newFolder()
        val store = AdvancedMacroStore(File(root, "advanced-macros-alpha"))
        val original = store.create(AdvancedMacroDraft("Original", "pass\n"))
        val handler = backup(root)
        val bytes = ByteArrayOutputStream().also { store.exportPackage(original.id, it) }.toByteArray()
        assertEquals(1, handler.restoreStandalone { ByteArrayInputStream(bytes) })
        val legacy = ByteArrayOutputStream().also { out -> ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry("macrion-manifest.macrion.json")); it.write("{}".toByteArray())
        } }.toByteArray()
        assertNull(handler.restoreStandalone { ByteArrayInputStream(legacy) })
        assertNull(handler.restore("other.bin", ByteArrayInputStream(bytes)))
        assertEquals(2, store.list().size)
    }
}
