/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package com.buzbuz.gradle.obfuscation.component

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComponentConfigSourceTest {
    private val appId = "example.app"
    private val activity = ObfuscatedComponent(
        originalComponentName = "example.app.ui.ScenarioActivity",
        originalPackageName = "example.app.ui",
        originalFlattenComponentName = "example.app/.ui.ScenarioActivity",
        originalClassName = "ScenarioActivity",
        originalFilePath = "src/main/java/example/app/ui/ScenarioActivity.kt",
        randomizedClassName = "RandomActivity",
        randomizedFlattenComponentName = "example.random/.RandomActivity",
        randomizedFileDirectoryPath = "src/main/java/example/random",
        randomizedFilePath = "src/main/java/example/random/RandomActivity.kt",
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
}
