/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import android.content.Context
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Exact Kotlin String offsets: [start] inclusive, [end] exclusive, in UTF-16. */
data class PythonSourceSpan(val start: Int, val end: Int)

data class PythonSourceDiagnostic(
    val message: String,
    val line: Int?,
    val column: Int?,
    val span: PythonSourceSpan?,
)

data class PythonSourceLiteral(
    val id: String,
    val kind: String,
    val span: PythonSourceSpan,
    val sourceText: String,
    val displayValue: String,
)

data class PythonSourceBlock(val label: String, val statements: List<PythonSourceStatement>)

data class PythonSourceStatement(
    val id: String,
    val kind: String,
    val title: String,
    val span: PythonSourceSpan,
    val fields: List<PythonSourceLiteral>,
    val blocks: List<PythonSourceBlock>,
)

/** The complete source remains authoritative, including invalid drafts. */
data class PythonSourceAnalysis(
    val source: String,
    val revision: String,
    val valid: Boolean,
    val diagnostics: List<PythonSourceDiagnostic>,
    val statements: List<PythonSourceStatement>,
)

data class PythonSourcePatch(
    val revision: String,
    val fieldId: String,
    val span: PythonSourceSpan,
    val expectedText: String,
    val replacementText: String,
)

data class PythonSourcePatchResult(
    val applied: Boolean,
    val analysis: PythonSourceAnalysis,
    val rejection: String?,
)

/** Small seam for the editor controller; analysis never executes authored code. */
interface PythonSourceAnalysisService {
    suspend fun analyze(source: String): PythonSourceAnalysis
    suspend fun applyPatch(source: String, patch: PythonSourcePatch): PythonSourcePatchResult
}

/** A replaceable JSON transport, also usable without Android/Python in controller tests. */
fun interface PythonSourceJsonBackend {
    fun call(function: String, arguments: List<String>): String
}

/**
 * Trusted CPython parsing runs in the host process, independently of the disposable
 * execution worker. Only this bundled analysis module is imported. Authored source
 * is passed as data and is never executed, imported, or evaluated.
 */
class PythonSourceAnalyzer(
    private val backend: PythonSourceJsonBackend,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : PythonSourceAnalysisService {

    constructor(context: Context, dispatcher: CoroutineDispatcher = Dispatchers.Default) :
        this(ChaquopySourceJsonBackend(context.applicationContext), dispatcher)

    override suspend fun analyze(source: String): PythonSourceAnalysis = withContext(dispatcher) {
        JSONObject(backend.call("analyze_source", listOf(source))).toAnalysis()
    }

    override suspend fun applyPatch(source: String, patch: PythonSourcePatch): PythonSourcePatchResult =
        withContext(dispatcher) {
            val request = JSONObject().apply {
                put("revision", patch.revision)
                put("field_id", patch.fieldId)
                put("span", JSONObject().put("start", patch.span.start).put("end", patch.span.end))
                put("expected_text", patch.expectedText)
                put("replacement_text", patch.replacementText)
            }
            val result = JSONObject(backend.call("apply_patch", listOf(source, request.toString())))
            PythonSourcePatchResult(
                applied = result.getBoolean("applied"),
                analysis = result.getJSONObject("analysis").toAnalysis(),
                rejection = result.nullableString("rejection"),
            )
        }
}

private class ChaquopySourceJsonBackend(private val context: Context) : PythonSourceJsonBackend {
    override fun call(function: String, arguments: List<String>): String {
        // Each process owns an interpreter. This lock protects host callers that
        // start the analysis interpreter concurrently; it doesn't involve the worker.
        synchronized(startLock) {
            if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        }
        return Python.getInstance()
            .getModule("macrion_source_analysis")
            .callAttr(function, *arguments.toTypedArray())
            .toString()
    }

    private companion object {
        val startLock = Any()
    }
}

private fun JSONObject.toAnalysis(): PythonSourceAnalysis = PythonSourceAnalysis(
    source = getString("source"),
    revision = getString("revision"),
    valid = getBoolean("valid"),
    diagnostics = getJSONArray("diagnostics").mapObjects {
        PythonSourceDiagnostic(
            message = it.getString("message"),
            line = it.nullableInt("line"),
            column = it.nullableInt("column"),
            span = if (it.isNull("span")) null else it.getJSONObject("span").toSpan(),
        )
    },
    statements = getJSONArray("statements").mapObjects { it.toStatement() },
)

private fun JSONObject.toStatement(): PythonSourceStatement = PythonSourceStatement(
    id = getString("id"),
    kind = getString("kind"),
    title = getString("title"),
    span = getJSONObject("span").toSpan(),
    fields = getJSONArray("fields").mapObjects {
        PythonSourceLiteral(
            id = it.getString("id"),
            kind = it.getString("kind"),
            span = it.getJSONObject("span").toSpan(),
            sourceText = it.getString("source_text"),
            displayValue = it.getString("display_value"),
        )
    },
    blocks = getJSONArray("blocks").mapObjects {
        PythonSourceBlock(
            label = it.getString("label"),
            statements = it.getJSONArray("statements").mapObjects { child -> child.toStatement() },
        )
    },
)

private fun JSONObject.toSpan() = PythonSourceSpan(getInt("start"), getInt("end"))

private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)

private fun JSONObject.nullableInt(key: String): Int? = if (isNull(key)) null else getInt(key)

private fun <T> JSONArray.mapObjects(transform: (JSONObject) -> T): List<T> =
    List(length()) { transform(getJSONObject(it)) }
