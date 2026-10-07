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

/** Exercises checked-in runtime code and simulated capabilities, without operating a device. */
class PythonRoutineRuntimeTest {

    @Test
    fun `CPython routines coordinate groups and recover without ending independent peers`() {
        val repository = ResourceTestUtils.findRepositoryRoot()
        val suite = File(repository, "core/advanced/runtime/src/test/python/test_macrion_runtime.py")
        assertTrue("The trusted runtime test suite is missing: $suite", suite.isFile)

        // Redirect to a file so a failed or noisy concurrent test cannot fill a subprocess pipe.
        // Isolated mode excludes user customizations; -B leaves no bytecode in the source tree.
        val outputFile = File.createTempFile("macrion-routine-runtime-", ".log")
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
            assertTrue("Trusted runtime tests exceeded 45 seconds:\n$output", completed)
            assertEquals("CPython runtime tests failed:\n$output", 0, process.exitValue())
            assertTrue("Tests must use the shipped Python 3.14 runtime:\n$output", output.contains("CPython 3.14"))
            val testCount = Regex("Ran (\\d+) tests?").find(output)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            assertTrue("Expected the full runtime contract suite, found $testCount tests:\n$output", testCount >= 24)
            assertTrue("CPython test suite did not report success:\n$output", Regex("(?m)^OK$").containsMatchIn(output))
        } finally {
            outputFile.delete()
        }
    }
}
