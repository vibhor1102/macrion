/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package com.buzbuz.gradle.obfuscation.tasks

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import javax.inject.Inject

@CacheableTask
abstract class GenerateAndroidComponentsTask @Inject constructor(
    private val fileSystem: FileSystemOperations,
) : DefaultTask() {
    @get:Input
    abstract val sources: MapProperty<String, String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val output = outputDirectory.get().asFile
        // A new randomized identity can change every generated filename.
        fileSystem.delete { delete(output) }
        for ((path, content) in sources.get()) {
            val source = output.resolve(path)
            source.parentFile.mkdirs()
            source.writeText(content)
        }
    }
}
