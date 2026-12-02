/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.intent.extras

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IntentExtraTextTest {

    @Test
    fun `numeric input accepts transient and in-range values`() {
        assertEquals(ParsedIntentExtraText("-", 0.toByte()), parseIntentExtraText(0.toByte(), "-"))
        assertEquals(ParsedIntentExtraText("127", 127.toByte()), parseIntentExtraText(0.toByte(), "127"))
        assertNull(parseIntentExtraText(0.toByte(), "128"))
        assertEquals(ParsedIntentExtraText("-1.25", -1.25), parseIntentExtraText(0.0, "-1.25"))
        assertNull(parseIntentExtraText(0.0, "not a number"))
    }

    @Test
    fun `character input remains one character`() {
        assertEquals(ParsedIntentExtraText("a", 'a'), parseIntentExtraText('x', "abc"))
        assertEquals(ParsedIntentExtraText("", ' '), parseIntentExtraText('x', ""))
    }

    @Test
    fun floatValuesStayFiniteAndRetainTheirType() {
        assertEquals(ParsedIntentExtraText("0.1", 0.1f), parseIntentExtraText(0f, "0.1"))
        assertNull(parseIntentExtraText(0f, "1e39"))
        assertNull(parseIntentExtraText(0.0, "NaN"))
    }
}
