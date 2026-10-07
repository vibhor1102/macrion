/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdvancedSettingInputTest {
    @Test
    fun `formatting and reopening retains integers beyond floating point precision`() {
        for (number in listOf(Long.MIN_VALUE, -9_007_199_254_740_993L, 9_007_199_254_740_993L, Long.MAX_VALUE)) {
            val value = AdvancedSettingValue.IntegerValue(number)
            val input = advancedSettingInputText(value)
            assertEquals(number.toString(), input)
            assertEquals(value, parseAdvancedSettingInput(value, input))
        }
    }

    @Test
    fun `signed integer drafts are exact and do not inherit a positive default's range`() {
        val default = AdvancedSettingValue.IntegerValue(10)
        assertEquals(AdvancedSettingValue.IntegerValue(-42), parseAdvancedSettingInput(default, " -42 "))
        assertEquals(AdvancedSettingValue.IntegerValue(42), parseAdvancedSettingInput(default, "+42"))
        assertEquals(AdvancedSettingValue.IntegerValue(0), parseAdvancedSettingInput(default, "0"))

        for (input in listOf("9223372036854775808", "-9223372036854775809", "42.0", "42.5", "1e3", "0x2a", "true")) {
            assertNull(input, parseAdvancedSettingInput(default, input))
        }
    }

    @Test
    fun `decimal drafts accept signed fractions and scientific notation`() {
        val default = AdvancedSettingValue.DecimalValue(0.5)
        for ((input, expected) in listOf(" -1.25 " to -1.25, "+.5" to 0.5, "3." to 3.0, "2.5e+3" to 2500.0, "-2E-3" to -0.002)) {
            assertEquals(AdvancedSettingValue.DecimalValue(expected), parseAdvancedSettingInput(default, input))
        }
        val smallest = AdvancedSettingValue.DecimalValue(Double.MIN_VALUE)
        assertEquals(smallest, parseAdvancedSettingInput(default, advancedSettingInputText(smallest)))
        val largest = AdvancedSettingValue.DecimalValue(Double.MAX_VALUE)
        assertEquals(largest, parseAdvancedSettingInput(default, advancedSettingInputText(largest)))
    }

    @Test
    fun `nonfinite and nondecimal number forms cannot enter saved values`() {
        val default = AdvancedSettingValue.DecimalValue(0.5)
        for (input in listOf("NaN", "Infinity", "+Infinity", "-Infinity", "1e309", "-1e309", "0x1.0p2", "1.5f", "1,5", "true")) {
            assertNull(input, parseAdvancedSettingInput(default, input))
        }
    }

    @Test
    fun `incomplete numeric drafts remain invalid instead of silently becoming zero`() {
        for (default in listOf(AdvancedSettingValue.IntegerValue(0), AdvancedSettingValue.DecimalValue(0.0))) {
            for (input in listOf("", " ", "+", "-", ".", "1e", "--1")) {
                assertNull(input, parseAdvancedSettingInput(default, input))
            }
        }
    }

    @Test
    fun `text drafts preserve empty whitespace multiline and number-like values`() {
        val default = AdvancedSettingValue.TextValue("original")
        for (input in listOf("", "  ", "  café 🍃\r\nline\n ", "true", "42", "NaN")) {
            val parsed = parseAdvancedSettingInput(default, input)
            assertEquals(AdvancedSettingValue.TextValue(input), parsed)
            assertEquals(input, advancedSettingInputText(parsed!!))
        }
    }

    @Test
    fun `Boolean forms accept explicit true or false without truthiness coercion`() {
        val default = AdvancedSettingValue.BooleanValue(false)
        assertEquals(AdvancedSettingValue.BooleanValue(true), parseAdvancedSettingInput(default, " true "))
        assertEquals(default, parseAdvancedSettingInput(default, advancedSettingInputText(default)))
        for (input in listOf("", "1", "0", "yes", "True", "FALSE", "text")) {
            assertNull(input, parseAdvancedSettingInput(default, input))
        }
    }

    @Test
    fun `a form patch omits unchanged keys and retains unrelated selected values`() {
        val count = AdvancedSettingDeclaration("count", "Count", AdvancedSettingValue.IntegerValue(1))
        val text = AdvancedSettingDeclaration("message", "Message", AdvancedSettingValue.TextValue("Original"))
        val values = mapOf("count" to AdvancedSettingValue.IntegerValue(2), "message" to AdvancedSettingValue.TextValue("Saved"))
        assertEquals(mapOf("message" to AdvancedSettingValue.TextValue("  Updated\n")),
            advancedSettingInputChanges(listOf(count, text), values, mapOf("count" to "02", "message" to "  Updated\n")))
        assertEquals(emptyMap<String, AdvancedSettingValue>(), advancedSettingInputChanges(listOf(count, text), values, emptyMap()))
        assertEquals(AdvancedSettingValue.IntegerValue(2), values["count"])
        assertEquals(AdvancedSettingValue.TextValue("Saved"), values["message"])
    }

    @Test
    fun `invalid typed fields reject the whole patch without losing the input draft`() {
        val count = AdvancedSettingDeclaration("count", "Count", AdvancedSettingValue.IntegerValue(1))
        val text = AdvancedSettingDeclaration("message", "Message", AdvancedSettingValue.TextValue("Original"))
        val inputs = mapOf("count" to "2.5", "message" to "Updated")
        assertNull(advancedSettingInputChanges(listOf(count, text), emptyMap(), inputs))
        assertEquals("2.5", inputs["count"])
        assertEquals("Updated", inputs["message"])
        assertNull(advancedSettingInputChanges(listOf(count, text), emptyMap(), mapOf("unknown" to "value")))
        // A chosen value from another declaration type cannot replace the current default.
        assertEquals(emptyMap<String, AdvancedSettingValue>(), advancedSettingInputChanges(listOf(count),
            mapOf("count" to AdvancedSettingValue.TextValue("old declaration")), mapOf("count" to "1")))
    }
}
