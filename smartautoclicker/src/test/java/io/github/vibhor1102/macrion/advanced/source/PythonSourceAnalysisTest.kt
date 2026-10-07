/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import io.github.vibhor1102.macrion.resources.ResourceTestUtils
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs trusted parser tests against CPython, without executing any authored macro source. */
class PythonSourceAnalysisTest {

    @Test
    fun `CPython analysis and literal patches preserve authored source and reject unsafe edits`() {
        val repository = ResourceTestUtils.findRepositoryRoot()
        val suite = File(repository, "core/advanced/runtime/src/test/python/test_macrion_source_analysis.py")
        assertTrue("The trusted CPython test suite is missing: $suite", suite.isFile)

        // A file avoids filling a subprocess pipe before waitFor completes. Isolated mode prevents
        // user PYTHONPATH/site customizations from changing which trusted parser is under test.
        val outputFile = File.createTempFile("macrion-source-analysis-", ".log")
        try {
            val process = ProcessBuilder("python3.14", "-I", suite.absolutePath)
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
            assertTrue("Trusted source-analysis tests exceeded 45 seconds:\n$output", completed)
            assertEquals("CPython source-analysis tests failed:\n$output", 0, process.exitValue())
            assertTrue("Tests must use the shipped Python 3.14 grammar:\n$output", output.contains("CPython 3.14"))
            val testCount = Regex("Ran (\\d+) tests?").find(output)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            assertTrue("Expected the full source-analysis risk suite, found $testCount tests:\n$output", testCount >= 17)
            assertTrue("CPython test suite did not report success:\n$output", Regex("(?m)^OK$").containsMatchIn(output))
        } finally {
            outputFile.delete()
        }
    }
}
