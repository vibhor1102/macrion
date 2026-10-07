/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.proof

import io.github.vibhor1102.macrion.resources.ResourceTestUtils
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs trusted saved Python through the real worker-side compiler and routine facade. */
class PythonAuthoredProgramTest {

    @Test
    fun `saved Python executes explicit peers and contains clear macro errors`() {
        val repository = ResourceTestUtils.findRepositoryRoot()
        val suite = File(repository, "core/advanced/runtime/src/test/python/test_macrion_authored_program.py")
        assertTrue("The trusted authored-program suite is missing: $suite", suite.isFile)

        val outputFile = File.createTempFile("macrion-python-authored-", ".log")
        try {
            val process = ProcessBuilder("python3.14", "-I", "-B", suite.absolutePath)
                .directory(repository)
                .redirectErrorStream(true)
                .redirectOutput(outputFile)
                .start()
            val completed = process.waitFor(45, TimeUnit.SECONDS)
            if (!completed) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }

            val output = outputFile.readText()
            assertTrue("Trusted authored-program tests exceeded 45 seconds:\n$output", completed)
            assertEquals("CPython authored-program tests failed:\n$output", 0, process.exitValue())
            assertTrue("Tests must use the shipped Python 3.14 runtime:\n$output", output.contains("CPython 3.14"))
            val count = Regex("Ran (\\d+) tests?").find(output)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            assertTrue("Expected the authored-program contract suite, found $count tests:\n$output", count >= 18)
            assertTrue("CPython test suite did not report success:\n$output", Regex("(?m)^OK$").containsMatchIn(output))
        } finally {
            outputFile.delete()
        }
    }
}
