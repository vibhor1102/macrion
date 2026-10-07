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

/** Runs the trusted Python adapter against bounded, simulated Android replies. */
class PythonCapabilityAdapterTest {

    @Test
    fun `CPython capabilities drain cancelled host work before groups release execution`() {
        val repository = ResourceTestUtils.findRepositoryRoot()
        val suite = File(repository, "core/advanced/runtime/src/test/python/test_macrion_capabilities.py")
        assertTrue("The trusted capability test suite is missing: $suite", suite.isFile)

        val outputFile = File.createTempFile("macrion-python-capabilities-", ".log")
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
            assertTrue("Trusted capability tests exceeded 45 seconds:\n$output", completed)
            assertEquals("CPython capability tests failed:\n$output", 0, process.exitValue())
            assertTrue("Tests must use the shipped Python 3.14 runtime:\n$output", output.contains("CPython 3.14"))
            val testCount = Regex("Ran (\\d+) tests?").find(output)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            assertTrue("Expected the full capability contract suite, found $testCount tests:\n$output", testCount >= 17)
            assertTrue("CPython test suite did not report success:\n$output", Regex("(?m)^OK$").containsMatchIn(output))
        } finally {
            outputFile.delete()
        }
    }
}
