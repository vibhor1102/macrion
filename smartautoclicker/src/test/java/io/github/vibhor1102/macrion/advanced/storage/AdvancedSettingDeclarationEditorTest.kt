/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedSettingDeclarationEditorTest {
    @Test
    fun `new declarations retain exact integer precision and unnormalized text`() {
        val original = listOf(toggle("enabled"))
        val withCount = updateAdvancedSettingDeclarations(original, null, "count", "Count",
            AdvancedSettingType.INTEGER, "9007199254740993")
        val text = "  café 🍃\r\nline\n "
        val withMessage = updateAdvancedSettingDeclarations(withCount, null, "message", "Message",
            AdvancedSettingType.TEXT, text)

        assertEquals(listOf("enabled", "count", "message"), withMessage.map { it.key })
        assertEquals(AdvancedSettingValue.IntegerValue(9_007_199_254_740_993L), withMessage[1].defaultValue)
        assertEquals(AdvancedSettingValue.TextValue(text), withMessage[2].defaultValue)
        assertEquals(listOf(toggle("enabled")), original)
        assertEquals(2, withCount.size)
    }

    @Test
    fun `editing changes type and default in place without changing unrelated declarations`() {
        val original = listOf(toggle("first"), toggle("editable"), toggle("last"))
        val updated = updateAdvancedSettingDeclarations(original, "editable", "editable", "New name",
            AdvancedSettingType.DECIMAL, "-2.5e-3")

        assertEquals(listOf("first", "editable", "last"), updated.map { it.key })
        assertSame(original[0], updated[0])
        assertSame(original[2], updated[2])
        assertEquals("New name", updated[1].name)
        assertEquals(AdvancedSettingValue.DecimalValue(-0.0025), updated[1].defaultValue)
        assertEquals(AdvancedSettingType.DECIMAL, advancedSettingType(updated[1].defaultValue))
        assertEquals(AdvancedSettingValue.BooleanValue(false), original[1].defaultValue)
    }

    @Test
    fun `an edit cannot rename its Python key or recreate a removed setting`() {
        val declarations = listOf(toggle("enabled"))
        val rename = assertThrows(IllegalArgumentException::class.java) {
            updateAdvancedSettingDeclarations(declarations, "enabled", "renamed", "Enabled",
                AdvancedSettingType.BOOLEAN, "true")
        }
        assertTrue(rename.message.orEmpty().contains("cannot be renamed"))
        val missing = assertThrows(IllegalArgumentException::class.java) {
            updateAdvancedSettingDeclarations(declarations, "missing", "missing", "Missing",
                AdvancedSettingType.BOOLEAN, "true")
        }
        assertTrue(missing.message.orEmpty().contains("no longer exists"))
        assertEquals(listOf(toggle("enabled")), declarations)
    }

    @Test
    fun `duplicate invalid keys and empty or oversized names cannot change the list`() {
        val declarations = listOf(toggle("enabled"))
        for (key in listOf("enabled", "", "has spaces", "../path", "x".repeat(65))) {
            assertThrows(IllegalArgumentException::class.java) {
                updateAdvancedSettingDeclarations(declarations, null, key, "Name",
                    AdvancedSettingType.INTEGER, "1")
            }
        }
        for (name in listOf("", " \n ", "n".repeat(161))) {
            assertThrows(IllegalArgumentException::class.java) {
                updateAdvancedSettingDeclarations(declarations, null, "new", name,
                    AdvancedSettingType.INTEGER, "1")
            }
        }
        assertEquals(listOf(toggle("enabled")), declarations)
    }

    @Test
    fun `invalid typed defaults are rejected without silently using zero`() {
        for ((type, input) in listOf(
            AdvancedSettingType.BOOLEAN to "1",
            AdvancedSettingType.INTEGER to "",
            AdvancedSettingType.INTEGER to "1.5",
            AdvancedSettingType.INTEGER to "9223372036854775808",
            AdvancedSettingType.DECIMAL to "NaN",
            AdvancedSettingType.DECIMAL to "1e309",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                updateAdvancedSettingDeclarations(emptyList(), null, "value", "Value", type, input)
            }
        }
        val emptyText = updateAdvancedSettingDeclarations(emptyList(), null, "text", "Text",
            AdvancedSettingType.TEXT, "")
        assertEquals(AdvancedSettingValue.TextValue(""), emptyText.single().defaultValue)
    }

    @Test
    fun `text default limit uses UTF-8 bytes rather than character count`() {
        val atLimit = "é".repeat(4096)
        val declarations = updateAdvancedSettingDeclarations(emptyList(), null, "text", "Text",
            AdvancedSettingType.TEXT, atLimit)
        assertEquals(AdvancedSettingValue.TextValue(atLimit), declarations.single().defaultValue)
        assertThrows(IllegalArgumentException::class.java) {
            updateAdvancedSettingDeclarations(declarations, "text", "text", "Text",
                AdvancedSettingType.TEXT, atLimit + "é")
        }
        assertEquals(AdvancedSettingValue.TextValue(atLimit), declarations.single().defaultValue)
    }

    @Test
    fun `count limit permits editing the last setting but rejects adding another`() {
        val declarations = List(128) { toggle("setting_$it") }
        val updated = updateAdvancedSettingDeclarations(declarations, "setting_127", "setting_127", "Last",
            AdvancedSettingType.BOOLEAN, "true")
        assertEquals(128, updated.size)
        assertEquals(AdvancedSettingValue.BooleanValue(true), updated.last().defaultValue)
        assertThrows(IllegalArgumentException::class.java) {
            updateAdvancedSettingDeclarations(declarations, null, "extra", "Extra",
                AdvancedSettingType.BOOLEAN, "false")
        }
        assertEquals(AdvancedSettingValue.BooleanValue(false), declarations.last().defaultValue)
    }

    @Test
    fun `individually valid defaults cannot exceed the shared metadata limit together`() {
        val defaultText = "x".repeat(8 * 1024)
        val declarations = List(31) {
            AdvancedSettingDeclaration("text_$it", "Text $it", AdvancedSettingValue.TextValue(defaultText))
        }
        AdvancedMacroFormat.validateSettingDeclarations(declarations)
        assertThrows(IllegalArgumentException::class.java) {
            updateAdvancedSettingDeclarations(declarations, null, "extra", "Extra",
                AdvancedSettingType.TEXT, defaultText)
        }
        assertEquals(31, declarations.size)
    }

    @Test
    fun `removal retains order and leaves the original list intact`() {
        val declarations = listOf(toggle("first"), toggle("removed"), toggle("last"))
        val remaining = removeAdvancedSettingDeclaration(declarations, "removed")
        assertEquals(listOf("first", "last"), remaining.map { it.key })
        assertSame(declarations[0], remaining[0])
        assertSame(declarations[2], remaining[1])
        assertEquals(listOf("first", "removed", "last"), declarations.map { it.key })
        assertThrows(IllegalArgumentException::class.java) {
            removeAdvancedSettingDeclaration(remaining, "removed")
        }
    }

    private fun toggle(key: String) =
        AdvancedSettingDeclaration(key, key, AdvancedSettingValue.BooleanValue(false))
}
