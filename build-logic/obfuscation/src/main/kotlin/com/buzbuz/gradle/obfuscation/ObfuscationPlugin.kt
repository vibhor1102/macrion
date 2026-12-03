/*
 * Copyright (C) 2025 Kevin Buzeau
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
package com.buzbuz.gradle.obfuscation

import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.buzbuz.gradle.obfuscation.application.ObfuscatedApplication
import com.buzbuz.gradle.obfuscation.application.toDomain
import com.buzbuz.gradle.obfuscation.component.buildComponentConfigSource
import com.buzbuz.gradle.obfuscation.component.ObfuscatedComponent
import com.buzbuz.gradle.obfuscation.component.relocateComponentSource
import com.buzbuz.gradle.obfuscation.component.toDomain
import com.buzbuz.gradle.obfuscation.extensions.ObfuscationConfigPluginExtension
import com.buzbuz.gradle.obfuscation.tasks.GenerateAndroidComponentsTask

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.compile.JavaCompile
import kotlin.random.Random

class ObfuscationPlugin : Plugin<Project> {

    private val random: Random = Random(System.currentTimeMillis())

    private lateinit var target: Project

    private lateinit var configPluginExtension: ObfuscationConfigPluginExtension
    private val obfuscatedApplication: ObfuscatedApplication by lazy {
        configPluginExtension.obfuscatedApplication.first().toDomain(target, random)
    }
    private val obfuscatedComponents: List<ObfuscatedComponent> by lazy {
        configPluginExtension.obfuscatedComponents.map { namedObject ->
            namedObject.toDomain(target, random)
        }
    }


    override fun apply(target: Project) {
        this.target = target
        configPluginExtension = ObfuscationConfigPluginExtension.create(
            target = target,
            onSetup = ::onConfigure,
        )

        // Create values for the manifests
        registerManifestPlaceholders(target)
    }

    private fun onConfigure() {
        val actualAppId = generateApplicationId(
            shouldRandomize = configPluginExtension.randomize,
            regularApplicationId = configPluginExtension.originalApplicationId,
        )
        target.setExtraOriginalApplicationId(configPluginExtension.originalApplicationId)
        target.setExtraActualApplicationId(actualAppId)

        registerComponentSources(target, configPluginExtension.originalApplicationId)
    }

    private fun generateApplicationId(shouldRandomize: Boolean, regularApplicationId: String): String =
        if (shouldRandomize) random.nextApplicationId()
        else regularApplicationId

    private fun registerComponentSources(target: Project, originalAppId: String) {
        val randomized = configPluginExtension.randomize
        val config = buildComponentConfigSource(originalAppId, obfuscatedComponents, randomized)
        val applicationSourceName = obfuscatedApplication.originalFullClassName
        val applicationClass = if (randomized) obfuscatedApplication.manifestPlaceholderValue else applicationSourceName
        val applicationSource = target.readComponentSource("src/componentTemplates/kotlin", applicationSourceName, applicationClass)
        val componentSources = if (randomized) {
            obfuscatedComponents.associate { component ->
                val className = component.manifestPlaceholderValue
                className.kotlinPath() to target.readComponentSource("src/main/java", component.originalComponentName, className)
            }
        } else {
            emptyMap()
        }

        val androidComponents = target.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
        androidComponents.onVariants { variant ->
            val kotlin = variant.sources.kotlin ?: return@onVariants
            val variantName = variant.name.replaceFirstChar { it.uppercaseChar() }
            // Hilt's incremental Java compilation can retain generated sources for the old Application name.
            target.tasks.withType(JavaCompile::class.java).configureEach {
                if (name == "hiltJavaCompile$variantName") options.isIncremental = false
            }
            val generate = target.tasks.register(
                "generate${variantName}AndroidComponents",
                GenerateAndroidComponentsTask::class.java,
            ) {
                sources.put("$originalAppId.GeneratedComponentConfig".kotlinPath(), config)
                sources.put(applicationClass.kotlinPath(), applicationSource)
                componentSources.forEach { (path, content) -> sources.put(path, content) }
            }
            kotlin.addGeneratedSourceDirectory(generate, GenerateAndroidComponentsTask::outputDirectory)
        }
    }

    private fun Project.readComponentSource(
        sourceDirectory: String,
        sourceClass: String,
        generatedClass: String,
    ): Provider<String> {
        val file = layout.projectDirectory.file("$sourceDirectory/${sourceClass.kotlinPath()}")
        val content = providers.fileContents(file).asText
        if (sourceClass == generatedClass) return content
        return content.map { relocateComponentSource(it, sourceClass, generatedClass) }
    }

    private fun String.kotlinPath(): String = replace('.', '/') + ".kt"

    private fun registerManifestPlaceholders(target: Project) {
        target.extensions.getByType(ApplicationAndroidComponentsExtension::class.java).finalizeDsl { android ->
            // Both the app and unit-test manifests need these placeholders.
            android.defaultConfig.manifestPlaceholders.apply {
                this[MANIFEST_PLACEHOLDER_APP_NAME] =
                    if (configPluginExtension.randomize) random.nextString(10)
                    else configPluginExtension.appNameRes
                this[obfuscatedApplication.manifestPlaceholderKey] =
                    if (configPluginExtension.randomize) obfuscatedApplication.manifestPlaceholderValue
                    else obfuscatedApplication.originalFullClassName
                obfuscatedComponents.forEach { component ->
                    this[component.manifestPlaceholderKey] =
                        if (configPluginExtension.randomize) component.manifestPlaceholderValue
                        else component.originalComponentName
                }
            }
        }
    }

    private companion object {
        private const val MANIFEST_PLACEHOLDER_APP_NAME = "appName"
    }
}
