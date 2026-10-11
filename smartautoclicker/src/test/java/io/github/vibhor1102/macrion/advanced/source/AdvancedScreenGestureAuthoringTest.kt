/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
import android.graphics.PointF
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureResource
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedScreenGestureAuthoringTest {
    @Test fun `named gestures retain screen controls and resolve only owned resources`() {
        val json = """[{"path":{"nodes":[{"position":{"x":10,"y":20}}]},"duration":0.08,"start":0.2}]"""
        val statement = PythonSourceStatement("statement/0", "Expr", "macro.gesture('reward')", PythonSourceSpan(0, 23),
            emptyList(), emptyList(), gesture = PythonSourceGesture("", PythonSourceSpan(0, 23), "reward"))
        val draft = AdvancedMacroDraft("Macro", "", gestures = listOf(AdvancedGestureResource("reward", "Reward", json)))
        val rawControl = statement.screenGesture(draft) as ClickDescription
        val resolvedControl = statement.withGestureResource(draft).screenGesture() as ClickDescription
        assertEquals(PointF(10f, 20f), rawControl.position)
        assertEquals(rawControl.position, resolvedControl.position)
        assertEquals(80L, rawControl.pressDurationMs)
        assertEquals(200L, rawControl.startOffsetMs)
        assertNull(statement.screenGesture(draft.copy(gestures = emptyList())))
        assertNull(statement.withGestureResource(draft.copy(gestures = emptyList())).gesture)
    }

    @Test fun `moving a tap preserves its timing keyword and name`() {
        val source = "macro.tap(x=10, y=20, duration=.5)  # macrion-name: \"Collect\"\n"
        fun field(key: String, text: String, value: Long): PythonSourceExpression {
            val start = source.indexOf("$key=$text") + key.length + 1
            return PythonSourceExpression("statement/0/expression/keyword/$key", PythonSourceSpan(start, start + text.length),
                text, PythonSourceValue.IntegerLiteral(value))
        }
        val statement = PythonSourceStatement("statement/0", "Expr", source.substringBefore("  #"),
            PythonSourceSpan(0, source.indexOf("  #")), emptyList(), emptyList(),
            expressions = listOf(field("x", "10", 10), field("y", "20", 20)))
        assertEquals("macro.tap(x=30, y=40, duration=.5)  # macrion-name: \"Collect\"\n",
            movedScreenGestureSource(source, statement, ClickDescription(500, PointF(30f, 40f))))
    }

    @Test fun `moving a recorded gesture retains the dispatch call and trailing name`() {
        val old = recordedGestureJson(ClickDescription(500, PointF(10f, 20f), startOffsetMs = 100))
        val call = "macro.gesture(${recordedGesturePythonLiteral(old)})"
        val source = "$call  # macrion-name: \"Collect\"\n"
        val statement = PythonSourceStatement("statement/0", "Expr", call, PythonSourceSpan(0, call.length),
            emptyList(), emptyList(), gesture = PythonSourceGesture(old, PythonSourceSpan(0, call.length)))
        val moved = ClickDescription(500, PointF(30f, 40f), startOffsetMs = 100)
        assertEquals("macro.gesture(${recordedGesturePythonLiteral(recordedGestureJson(moved))})  # macrion-name: \"Collect\"\n",
            movedScreenGestureSource(source, statement, moved))
    }

    @Test fun `incomplete coordinate projection cannot replace surrounding Python`() {
        val source = "macro.tap(x=10, y=coordinate())\n"
        val statement = PythonSourceStatement("statement/0", "Expr", source.trim(), PythonSourceSpan(0, source.length - 1),
            emptyList(), emptyList())
        assertNull(movedScreenGestureSource(source, statement, ClickDescription(500, PointF(30f, 40f))))
    }
}
