/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package com.buzbuz.gradle.obfuscation.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComponentConfigSourceTest {
    private val appId = "example.app"
    private val activity = ObfuscatedComponent(
        originalComponentName = "example.app.ui.ScenarioActivity",
        originalFlattenComponentName = "example.app/.ui.ScenarioActivity",
        randomizedFlattenComponentName = "example.random/.RandomActivity",
        manifestPlaceholderKey = "scenarioActivity",
        manifestPlaceholderValue = "example.random.RandomActivity",
    )

    @Test
    fun normalBuildUsesTheDeclaredComponent() {
        val source = buildComponentConfigSource(appId, listOf(activity), randomized = false)

        assertTrue(source.contains("package example.app"))
        assertTrue(source.contains("const val ORIGINAL_APP_ID = \"example.app\""))
        assertTrue(source.contains("val scenarioActivity = ComponentName.unflattenFromString(\"example.app/.ui.ScenarioActivity\")"))
        assertFalse(source.contains("example.random"))
    }

    @Test
    fun randomizedBuildKeepsTheOriginalAppIdAndUsesTheManifestComponent() {
        val source = buildComponentConfigSource(appId, listOf(activity), randomized = true)

        assertTrue(source.contains("const val ORIGINAL_APP_ID = \"example.app\""))
        assertTrue(source.contains("val scenarioActivity = ComponentName.unflattenFromString(\"example.random/.RandomActivity\")"))
        assertFalse(source.contains(".ui.ScenarioActivity"))
    }

    @Test
    fun renamingAnEntryPointKeepsItsImportsAndOtherIdentifiers() {
        val original = """
            package example.app.ui

            import example.app.GeneratedComponentConfig

            class ScenarioActivity {
                fun newActivity() = ScenarioActivity()
                fun describe() = "ScenarioActivityResult"
            }
        """.trimIndent()
        val expected = """
            package example.random

            import example.app.GeneratedComponentConfig

            class RandomActivity {
                fun newActivity() = RandomActivity()
                fun describe() = "ScenarioActivityResult"
            }
        """.trimIndent()

        assertEquals(expected, relocateComponentSource(original, "example.app.ui.ScenarioActivity", "example.random.RandomActivity"))
    }
}
