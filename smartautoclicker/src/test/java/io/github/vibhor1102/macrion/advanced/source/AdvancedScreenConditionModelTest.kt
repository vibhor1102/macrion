/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AdvancedScreenConditionModelTest {
    @Test
    fun `all screen kinds and group children keep their exact structure`() {
        val image = PythonSourceImageCondition.Image("image", "image-target")
        val color = PythonSourceImageCondition.Color("color", "color-target")
        val text = PythonSourceImageCondition.Text("text", "text-target")
        val all = PythonSourceImageCondition.All(listOf(image, color))
        val any = PythonSourceImageCondition.Any(listOf(text, all))
        val not = PythonSourceImageCondition.Not(any)

        assertEquals(listOf(AdvancedScreenConditionKind.IMAGE, AdvancedScreenConditionKind.COLOR,
            AdvancedScreenConditionKind.TEXT, AdvancedScreenConditionKind.ALL, AdvancedScreenConditionKind.ANY,
            AdvancedScreenConditionKind.NOT), listOf(image, color, text, all, any, not).map { it.advancedConditionKind() })
        assertEquals(emptyList<PythonSourceImageCondition>(), image.advancedConditionChildren())
        assertEquals(listOf(image, color), all.advancedConditionChildren())
        assertEquals(listOf(text, all), any.advancedConditionChildren())
        assertEquals(listOf(any), not.advancedConditionChildren())
        assertNull(not.advancedConditionIssue())
    }

    @Test
    fun `aliases retain authored spelling and target reuse is valid`() {
        val condition = PythonSourceImageCondition.All(listOf(
            PythonSourceImageCondition.Image(" target ", "same-target"),
            PythonSourceImageCondition.Any(listOf(
                PythonSourceImageCondition.Image("TARGET", "same-target"),
                PythonSourceImageCondition.Not(PythonSourceImageCondition.Text(" ", "text-target")),
            )),
        ))

        assertEquals(setOf(" target ", "TARGET", " "), condition.advancedConditionAliases())
        assertNull(condition.advancedConditionIssue())
    }

    @Test
    fun `duplicate aliases are rejected across groups and negation regardless of target`() {
        val condition = PythonSourceImageCondition.All(listOf(
            PythonSourceImageCondition.Image("same", "first-target"),
            PythonSourceImageCondition.Any(listOf(
                PythonSourceImageCondition.Not(PythonSourceImageCondition.Color("same", "other-target")),
            )),
        ))

        assertEquals(setOf("same"), condition.advancedConditionAliases())
        assertEquals(AdvancedScreenConditionIssue.DUPLICATE_ALIAS, condition.advancedConditionIssue())
    }

    @Test
    fun `all and any need at least one child but may remain empty as a draft`() {
        assertEquals(AdvancedScreenConditionIssue.EMPTY_GROUP,
            PythonSourceImageCondition.All(emptyList()).advancedConditionIssue())
        assertEquals(AdvancedScreenConditionIssue.EMPTY_GROUP,
            PythonSourceImageCondition.Not(PythonSourceImageCondition.Any(emptyList())).advancedConditionIssue())
        assertNull(PythonSourceImageCondition.Any(listOf(leaf())).advancedConditionIssue())
    }

    @Test
    fun `empty target and alias fail while whitespace remains parser compatible`() {
        assertEquals(AdvancedScreenConditionIssue.INVALID_TARGET,
            PythonSourceImageCondition.Color("color", "").advancedConditionIssue())
        assertEquals(AdvancedScreenConditionIssue.INVALID_OPTIONS,
            PythonSourceImageCondition.Text("", "text-target").advancedConditionIssue())
        assertNull(PythonSourceImageCondition.Image(" ", " ").advancedConditionIssue())
    }

    @Test
    fun `root counts as depth one and whole parent composition must fit depth eight`() {
        fun nested(groups: Int): PythonSourceImageCondition {
            var condition: PythonSourceImageCondition = leaf()
            repeat(groups) { condition = PythonSourceImageCondition.Not(condition) }
            return condition
        }

        val validChild = nested(7)
        assertNull(validChild.advancedConditionIssue())
        assertEquals(AdvancedScreenConditionIssue.TOO_DEEP,
            PythonSourceImageCondition.All(listOf(validChild)).advancedConditionIssue())
        assertEquals(AdvancedScreenConditionIssue.TOO_DEEP, nested(8).advancedConditionIssue())
    }

    @Test
    fun `node budget includes all groups and negations as well as leaves`() {
        val atLimit = PythonSourceImageCondition.All((1..63).map { leaf("target_$it") })
        assertNull(atLimit.advancedConditionIssue())
        assertEquals(AdvancedScreenConditionIssue.TOO_LARGE,
            atLimit.copy(children = atLimit.children + leaf("extra")).advancedConditionIssue())
        assertEquals(AdvancedScreenConditionIssue.TOO_LARGE,
            PythonSourceImageCondition.Not(atLimit).advancedConditionIssue())
        assertNull(PythonSourceImageCondition.Not(atLimit.copy(children = atLimit.children.dropLast(1)))
            .advancedConditionIssue())
    }

    @Test
    fun `per use detection options match supported source ranges`() {
        listOf<Int?>(null, 1, 20).forEach { threshold ->
            assertNull(PythonSourceImageCondition.Image("image", "image-target", threshold).advancedConditionIssue())
            assertNull(PythonSourceImageCondition.Color("color", "color-target", threshold).advancedConditionIssue())
        }
        listOf(0, 21).forEach { threshold ->
            assertEquals(AdvancedScreenConditionIssue.INVALID_OPTIONS,
                PythonSourceImageCondition.Image("image", "image-target", threshold).advancedConditionIssue())
            assertEquals(AdvancedScreenConditionIssue.INVALID_OPTIONS,
                PythonSourceImageCondition.Color("color", "color-target", threshold).advancedConditionIssue())
        }
        listOf<Int?>(null, 80, 95).forEach { similarity ->
            assertNull(PythonSourceImageCondition.Text("text", "text-target", similarity).advancedConditionIssue())
        }
        listOf(79, 96).forEach { similarity ->
            assertEquals(AdvancedScreenConditionIssue.INVALID_OPTIONS,
                PythonSourceImageCondition.Text("text", "text-target", similarity).advancedConditionIssue())
        }
        val region = PythonSourceRegion(0, 0, Int.MAX_VALUE, Int.MAX_VALUE)
        assertNull(PythonSourceImageCondition.Image("image", "image-target", region = region)
            .advancedConditionIssue())
        assertThrows(IllegalArgumentException::class.java) { PythonSourceRegion(-1, 0, 10, 10) }
        assertThrows(IllegalArgumentException::class.java) { PythonSourceRegion(0, 0, 0, 10) }
    }

    @Test
    fun `a newly added leaf gets the first unused exact alias`() {
        assertEquals("target_1", nextAdvancedConditionAlias(emptySet()))
        assertEquals("target_2", nextAdvancedConditionAlias(setOf("target_1", "target_3", "Target_2", "target_2 ")))
        assertEquals("target_4", nextAdvancedConditionAlias(setOf("target_1", "target_2", "target_3")))
    }

    @Test
    fun `individual immediate checks round trip without changing aliases or options`() {
        val region = PythonSourceRegion(2, 3, 30, 40)
        val values = listOf(
            PythonSourceValue.ImageCheck("image-target", 9, region),
            PythonSourceValue.ColorCheck("color-target", 12, region),
            PythonSourceValue.TextCheck("text-target", 93, region),
            PythonSourceValue.ImageCheck("plain-target"),
        )
        values.forEach { value ->
            val condition = requireNotNull(advancedConditionFromValue(" exact alias ", value))
            assertEquals(value, condition.advancedConditionLeafValue())
            assertEquals(setOf(" exact alias "), condition.advancedConditionAliases())
            assertNull(condition.advancedConditionIssue())
        }
    }

    @Test
    fun `leaf conversion does not flatten groups or accept waits and other values`() {
        val condition = PythonSourceImageCondition.All(listOf(leaf()))
        val unsupported = listOf(
            PythonSourceValue.ImageWait("image", 5.0),
            PythonSourceValue.ColorWait("color", 5.0),
            PythonSourceValue.TextWait("text", 5.0),
            PythonSourceValue.ImagesCheck(condition),
            PythonSourceValue.ImagesWait(condition, 5.0),
            PythonSourceValue.WaitValue(PythonSourceValue.ImageCheck("image"), PythonSourceValue.IntegerLiteral(5)),
            PythonSourceValue.FunctionCall("condition"),
            PythonSourceValue.BooleanLiteral(true),
            PythonSourceValue.NoneLiteral,
        )
        unsupported.forEach { assertNull(advancedConditionFromValue("alias", it)) }
        assertNull(condition.advancedConditionLeafValue())
        assertNull(PythonSourceImageCondition.Any(listOf(leaf())).advancedConditionLeafValue())
        assertNull(PythonSourceImageCondition.Not(leaf()).advancedConditionLeafValue())
    }

    private fun leaf(alias: String = "target") = PythonSourceImageCondition.Image(alias, "image-target")
}
