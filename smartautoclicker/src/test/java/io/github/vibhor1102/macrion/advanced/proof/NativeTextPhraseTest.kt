/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import io.github.vibhor1102.macrion.resources.ResourceTestUtils
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Compiles the actual portable production helpers without Android, OpenCV, or model inference. */
class NativeTextPhraseTest {

    @Test
    fun `native phrases preserve OCR crops and geometry and CTC labels and input padding`() {
        val repository = ResourceTestUtils.findRepositoryRoot()
        val suite = File(repository, "core/smart/detection/src/test/cpp/text_phrase_tests.cpp")
        val includes = File(repository, "core/smart/detection/src/main/cpp")
        val modelDirectory = File(repository, "core/smart/detection-models/src/main/assets/models/text/recognize/latin")
        val dictionary = File(modelDirectory, "dict.txt")
        val parameters = File(modelDirectory, "rec.ncnn.param")
        val numericGrammar = File(repository, "core/smart/detection/src/test/fixtures/number_formats.tsv")
        assertTrue("The trusted native OCR suite is missing: $suite", suite.isFile)
        assertTrue("The bundled Latin dictionary is missing: $dictionary", dictionary.isFile)
        assertTrue("The bundled Latin model parameters are missing: $parameters", parameters.isFile)
        assertTrue("The shared numeric grammar is missing: $numericGrammar", numericGrammar.isFile)

        val temporaryDirectory = Files.createTempDirectory("macrion-native-text-").toFile()
        try {
            val executable = File(temporaryDirectory, "native-text-phrase")
            runPhase(
                repository = repository,
                command = listOf("c++", "-std=c++17", "-O0", "-Wall", "-Wextra", "-Werror", "-pedantic",
                    "-I", includes.absolutePath, suite.absolutePath, "-o", executable.absolutePath),
                output = File(temporaryDirectory, "compile.log"),
                timeoutSeconds = 45,
                description = "Compile production OCR helpers",
            )
            val output = runPhase(
                repository = repository,
                command = listOf(executable.absolutePath, dictionary.absolutePath, parameters.absolutePath, numericGrammar.absolutePath),
                output = File(temporaryDirectory, "contracts.log"),
                timeoutSeconds = 10,
                description = "Run production OCR helper contracts",
            )
            val summary = Regex("^Native OCR contracts passed: ([0-9]+) checks$", RegexOption.MULTILINE).find(output)
            assertTrue("The complete native OCR contract suite did not report success:\n$output", summary != null)
            val reported = requireNotNull(summary).groupValues[1].toInt()
            assertEquals("Every reported contract must have passed", reported, output.lineSequence().count { it.startsWith("PASS ") })
            assertTrue("The existing native OCR contract coverage was reduced", reported >= 37)
            for (name in listOf("number parsing shared grammar", "number parsing failures and locale",
                "CTC decode repeat and blank alignment", "CTC decode UTF-8 RTL and duplicate dictionary entries",
                "CTC decode absence versus invalid output")) {
                assertTrue("Missing native OCR contract: $name\n$output", output.lineSequence().any { it == "PASS $name" })
            }
        } finally {
            temporaryDirectory.deleteRecursively()
        }
    }

    private fun runPhase(
        repository: File,
        command: List<String>,
        output: File,
        timeoutSeconds: Long,
        description: String,
    ): String {
        // Redirecting into a file prevents stdout/stderr pipes filling while waitFor is active.
        val process = ProcessBuilder(command)
            .directory(repository)
            .redirectErrorStream(true)
            .redirectOutput(output)
            .start()
        val completed = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!completed) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        val transcript = output.readText()
        assertTrue("$description exceeded $timeoutSeconds seconds:\n$transcript", completed)
        assertEquals("$description failed:\n$transcript", 0, process.exitValue())
        return transcript
    }
}
