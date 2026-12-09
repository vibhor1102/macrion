/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.advanced.project

import android.app.Application
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.N], application = Application::class)
class AdvancedProjectPathsCompatTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `isSymbolicLink and moveReplacing work on API 24 without java nio`() {
        val regular = File(tempFolder.root, "regular.txt").apply { writeText("old") }
        val link = File(tempFolder.root, "link.txt")
        Files.createSymbolicLink(link.toPath(), regular.toPath())

        assertFalse(AdvancedProjectPaths.isSymbolicLink(regular))
        assertTrue(AdvancedProjectPaths.isSymbolicLink(link))

        val replacement = File(tempFolder.root, "replacement.tmp").apply { writeText("new") }
        AdvancedProjectPaths.moveReplacing(replacement, regular)

        assertFalse(replacement.exists())
        assertEquals("new", regular.readText())
    }
}
