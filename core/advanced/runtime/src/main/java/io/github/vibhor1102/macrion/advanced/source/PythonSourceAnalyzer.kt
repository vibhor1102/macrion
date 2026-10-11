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

/** One fully recognized expression, replaced only at its parser-owned source span. */
data class PythonSourceExpression(
    val id: String,
    val span: PythonSourceSpan,
    val sourceText: String,
    val value: PythonSourceValue,
    val entryResults: List<PythonSourceEntryResult> = emptyList(),
)

/** One recognized function's parameter interior; its name and body remain authored source. */
data class PythonSourceFunctionParameters(
    val id: String,
    val span: PythonSourceSpan,
    val sourceText: String,
    val parameters: List<PythonSourceParameter>,
    val entryResults: List<PythonSourceEntryResult> = emptyList(),
)

/** Literal options of one recognized execution-group call; its body remains authored source. */
data class PythonSourceExecutionGroup(
    val name: String,
    val policy: String,
    val span: PythonSourceSpan,
    val sourceText: String,
)

/** One tap whose coordinates use the same guaranteed fresh execution-group result. */
data class PythonSourceMatchedTap(
    val binding: String,
    val alias: String?,
    val span: PythonSourceSpan,
    val sourceText: String,
)

data class PythonSourceBlock(
    val label: String,
    val statements: List<PythonSourceStatement>,
    val id: String = "",
    val canInsert: Boolean = false,
    val insertRejection: String? = null,
    val imageResults: List<PythonSourceImageResult> = emptyList(),
    val canReturn: Boolean = false,
    val canBreak: Boolean = false,
    val canContinue: Boolean = false,
    val entryResults: List<PythonSourceEntryResult> = emptyList(),
)

/** The raw fresh observation of an execution group, available only under its allowed branch. */
data class PythonSourceEntryResult(val binding: String, val label: String? = null)

/** A recognized group's fresh entry match, available only under its allowed branch. */
data class PythonSourceImageResult(
    val binding: String,
    val targetId: String,
    val label: String? = null,
    val alias: String? = null,
)

data class PythonSourceStatement(
    val id: String,
    val kind: String,
    val title: String,
    val span: PythonSourceSpan,
    val fields: List<PythonSourceLiteral>,
    val blocks: List<PythonSourceBlock>,
    val canDelete: Boolean = false,
    val deleteRejection: String? = null,
    val canInsertBefore: Boolean = false,
    val insertBeforeRejection: String? = null,
    val expressions: List<PythonSourceExpression> = emptyList(),
    val functionParameters: PythonSourceFunctionParameters? = null,
    val executionGroup: PythonSourceExecutionGroup? = null,
    val matchedTap: PythonSourceMatchedTap? = null,
    val gesture: PythonSourceGesture? = null,
    val flowLabel: String? = null,
    val name: String? = null,
    val canRename: Boolean = false,
)

data class PythonSourceGesture(val strokes: String, val span: PythonSourceSpan, val resourceId: String? = null)

/** The complete source remains authoritative, including invalid drafts. */
data class PythonSourceAnalysis(
    val source: String,
    val revision: String,
    val valid: Boolean,
    val diagnostics: List<PythonSourceDiagnostic>,
    val statements: List<PythonSourceStatement>,
    val rootBlock: PythonSourceBlock? = null,
)

/** Captured-screen pixel bounds; validated against the actual frame by the host. */
data class PythonSourceRegion(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    init {
        require(left >= 0 && top >= 0 && right > left && bottom > top) {
            "Enter nonnegative whole pixel bounds with Right after Left and Bottom after Top."
        }
    }
}

/** Insert-time screen conditions, discarded after producing ordinary Python. */
sealed interface PythonSourceImageCondition {
    data class Image(
        val alias: String,
        val targetId: String,
        val threshold: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceImageCondition
    data class Color(
        val alias: String,
        val targetId: String,
        val threshold: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceImageCondition
    data class Text(
        val alias: String,
        val targetId: String,
        val minSimilarity: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceImageCondition
    data class Number(val alias: String, val targetId: String) : PythonSourceImageCondition
    data class All(val children: List<PythonSourceImageCondition>) : PythonSourceImageCondition
    data class Any(val children: List<PythonSourceImageCondition>) : PythonSourceImageCondition
    data class Not(val child: PythonSourceImageCondition) : PythonSourceImageCondition
}

/** Insert-time values that produce ordinary Python expressions, never a second saved program. */
sealed interface PythonSourceValue {
    data object NoneLiteral : PythonSourceValue
    data class BooleanLiteral(val value: Boolean) : PythonSourceValue
    data class IntegerLiteral(val value: Long) : PythonSourceValue
    data class DecimalLiteral(val value: Double) : PythonSourceValue
    data class TextLiteral(val value: String) : PythonSourceValue
    data class Reference(val name: String) : PythonSourceValue
    data class Setting(val key: String) : PythonSourceValue
    data class ImageCheck(
        val targetId: String,
        val threshold: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceValue
    data class ImageWait(
        val targetId: String,
        val timeoutSeconds: Double,
        val threshold: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceValue
    data class ColorCheck(
        val targetId: String,
        val threshold: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceValue
    data class ColorWait(
        val targetId: String,
        val timeoutSeconds: Double,
        val threshold: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceValue
    data class TextCheck(
        val targetId: String,
        val minSimilarity: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceValue
    data class TextWait(
        val targetId: String,
        val timeoutSeconds: Double,
        val minSimilarity: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceValue
    data class NumberCheck(val targetId: String) : PythonSourceValue
    data class NumberWait(val targetId: String, val timeoutSeconds: Double) : PythonSourceValue
    data class ImagesCheck(val condition: PythonSourceImageCondition) : PythonSourceValue
    data class ImagesWait(val condition: PythonSourceImageCondition, val timeoutSeconds: Double) : PythonSourceValue
    data class FunctionCall(val name: String, val arguments: List<PythonSourceArgument> = emptyList()) : PythonSourceValue
    data class MethodCall(
        val receiver: PythonSourceValue,
        val method: String,
        val arguments: List<PythonSourceArgument> = emptyList(),
    ) : PythonSourceValue
    data class Binary(val left: PythonSourceValue, val operator: String, val right: PythonSourceValue) : PythonSourceValue
    data class Unary(val operator: String, val operand: PythonSourceValue) : PythonSourceValue
    data class ListLiteral(val items: List<PythonSourceValue>) : PythonSourceValue
    data class TupleLiteral(val items: List<PythonSourceValue>) : PythonSourceValue
    data class DictionaryLiteral(val entries: List<PythonSourceDictionaryEntry>) : PythonSourceValue
    data class ItemAccess(val collection: PythonSourceValue, val key: PythonSourceValue) : PythonSourceValue
    data class EntryResult(val binding: String) : PythonSourceValue
    data class WaitValue(val detection: PythonSourceValue, val timeout: PythonSourceValue) : PythonSourceValue
    data class HelperWait(val name: String, val timeout: PythonSourceValue) : PythonSourceValue
}

/** Ordered dictionary entries preserve ordinary Python key/value evaluation and duplicate keys. */
data class PythonSourceDictionaryEntry(val key: PythonSourceValue, val value: PythonSourceValue)

data class PythonSourceParameter(val name: String, val defaultValue: PythonSourceValue? = null)

/** Ordered arguments: a null name is positional, otherwise it is a Python keyword. */
data class PythonSourceArgument(val value: PythonSourceValue, val name: String? = null)

/** Values for bundled templates, never arbitrary generated source or evaluated expressions. */
sealed interface PythonSourceTemplate {
    data class DeviceAction(val method: String, val arguments: List<PythonSourceArgument>) : PythonSourceTemplate
    data class Gesture(val strokes: String) : PythonSourceTemplate
    data class GestureResource(val id: String) : PythonSourceTemplate
    data class Report(val text: String) : PythonSourceTemplate
    data class ReportValue(val value: PythonSourceValue) : PythonSourceTemplate
    data class Assign(val name: String, val value: PythonSourceValue) : PythonSourceTemplate
    data class SetItem(
        val collection: PythonSourceValue,
        val key: PythonSourceValue,
        val value: PythonSourceValue,
    ) : PythonSourceTemplate
    data class Update(
        val target: PythonSourceValue,
        val operator: String,
        val value: PythonSourceValue,
    ) : PythonSourceTemplate
    data class ValueIf(val value: PythonSourceValue, val includeElse: Boolean = true) : PythonSourceTemplate
    data class Tap(
        val x: PythonSourceValue,
        val y: PythonSourceValue,
        val duration: PythonSourceValue? = null,
    ) : PythonSourceTemplate
    data class Swipe(
        val startX: PythonSourceValue,
        val startY: PythonSourceValue,
        val endX: PythonSourceValue,
        val endY: PythonSourceValue,
        val duration: PythonSourceValue? = null,
    ) : PythonSourceTemplate
    data class TapObservedResult(val name: String, val duration: PythonSourceValue? = null) : PythonSourceTemplate
    data class Delay(val seconds: Double) : PythonSourceTemplate
    data class DelayValue(val value: PythonSourceValue) : PythonSourceTemplate
    data class WaitForValue(val detection: PythonSourceValue, val timeout: PythonSourceValue) : PythonSourceTemplate
    data class HelperWait(val name: String, val timeout: PythonSourceValue) : PythonSourceTemplate
    data class If(val condition: Boolean, val includeElse: Boolean = true) : PythonSourceTemplate
    data class ImageIf(
        val targetId: String,
        val timeoutSeconds: Double,
        val includeElse: Boolean = true,
        val threshold: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceTemplate
    data class ImageExecutionGroup(
        val label: String,
        val policy: String,
        val targetId: String,
        val threshold: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceTemplate
    data class ColorIf(
        val targetId: String,
        val timeoutSeconds: Double,
        val includeElse: Boolean = true,
        val threshold: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceTemplate
    data class ColorExecutionGroup(
        val label: String,
        val policy: String,
        val targetId: String,
        val threshold: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceTemplate
    data class TextIf(
        val targetId: String,
        val timeoutSeconds: Double,
        val includeElse: Boolean = true,
        val minSimilarity: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceTemplate
    data class TextExecutionGroup(
        val label: String,
        val policy: String,
        val targetId: String,
        val minSimilarity: Int? = null,
        val region: PythonSourceRegion? = null,
    ) : PythonSourceTemplate
    data class ImagesIf(
        val condition: PythonSourceImageCondition,
        val timeoutSeconds: Double,
        val includeElse: Boolean = true,
    ) : PythonSourceTemplate
    data class ImagesExecutionGroup(
        val label: String,
        val policy: String,
        val condition: PythonSourceImageCondition,
    ) : PythonSourceTemplate
    data class ExecutionGroup(val label: String, val policy: String) : PythonSourceTemplate
    data class HelperExecutionGroup(val label: String, val policy: String, val name: String) : PythonSourceTemplate
    data class ValueExecutionGroup(
        val label: String,
        val policy: String,
        val condition: PythonSourceValue? = null,
    ) : PythonSourceTemplate
    data object CancellationHandler : PythonSourceTemplate
    data class Parallel(val name: String, val label: String, val arguments: List<PythonSourceArgument> = emptyList()) : PythonSourceTemplate
    data object StopMacro : PythonSourceTemplate
    data class TapGroupResult(
        val binding: String,
        val alias: String? = null,
        val duration: PythonSourceValue? = null,
    ) : PythonSourceTemplate
    data class Repeat(val count: Int) : PythonSourceTemplate
    data class RepeatValue(val count: PythonSourceValue) : PythonSourceTemplate
    data class ForEach(val name: String, val iterable: PythonSourceValue) : PythonSourceTemplate
    data class While(val value: PythonSourceValue) : PythonSourceTemplate
    data object Break : PythonSourceTemplate
    data object Continue : PythonSourceTemplate
    data class Function(val name: String, val parameters: List<PythonSourceParameter> = emptyList()) : PythonSourceTemplate
    data class Call(val name: String, val arguments: List<PythonSourceArgument> = emptyList()) : PythonSourceTemplate
    data class MethodCall(
        val receiver: PythonSourceValue,
        val method: String,
        val arguments: List<PythonSourceArgument> = emptyList(),
    ) : PythonSourceTemplate
    data class Return(val value: PythonSourceValue? = null) : PythonSourceTemplate
    data class StartRoutine(val name: String, val label: String, val arguments: List<PythonSourceArgument> = emptyList()) : PythonSourceTemplate
}

sealed interface PythonSourceStructureRequest {
    val revision: String

    data class Insert(
        override val revision: String,
        val blockId: String,
        val beforeStatementId: String?,
        val template: PythonSourceTemplate,
    ) : PythonSourceStructureRequest

    data class Delete(
        override val revision: String,
        val statementId: String,
    ) : PythonSourceStructureRequest

    /** Move one complete statement past its immediately adjacent sibling in the same body. */
    data class Move(
        override val revision: String,
        val statementId: String,
        val direction: Int,
    ) : PythonSourceStructureRequest {
        init {
            require(direction == -1 || direction == 1) { "Choose the previous or next sibling." }
        }
    }

    data class Rename(override val revision: String, val statementId: String, val name: String) : PythonSourceStructureRequest

    data class ReplaceExpression(
        override val revision: String,
        val fieldId: String,
        val value: PythonSourceValue,
    ) : PythonSourceStructureRequest

    data class ReplaceParameters(
        override val revision: String,
        val fieldId: String,
        val parameters: List<PythonSourceParameter>,
    ) : PythonSourceStructureRequest

    data class ReplaceExecutionGroupOptions(
        override val revision: String,
        val statementId: String,
        val name: String,
        val policy: String,
    ) : PythonSourceStructureRequest

    data class ReplaceTapGroupResult(
        override val revision: String,
        val statementId: String,
        val binding: String,
        val alias: String? = null,
    ) : PythonSourceStructureRequest
}

/** The one exact source range the trusted structural operation proposes replacing. */
data class PythonSourceTextPatch(
    val span: PythonSourceSpan,
    val expectedText: String,
    val replacementText: String,
)

data class PythonSourceStructureResult(
    val applied: Boolean,
    val analysis: PythonSourceAnalysis,
    val rejection: String?,
    val sourcePatch: PythonSourceTextPatch?,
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
    suspend fun applyStructure(source: String, request: PythonSourceStructureRequest): PythonSourceStructureResult =
        throw UnsupportedOperationException("Structural editing is not supported by this analysis service.")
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

    override suspend fun applyStructure(
        source: String,
        request: PythonSourceStructureRequest,
    ): PythonSourceStructureResult = withContext(dispatcher) {
        val serialized = JSONObject().put("revision", request.revision).apply {
            when (request) {
                is PythonSourceStructureRequest.Insert -> {
                    put("operation", "insert")
                    put("block_id", request.blockId)
                    put("before_statement_id", request.beforeStatementId ?: JSONObject.NULL)
                    put("template", request.template.toJson())
                }
                is PythonSourceStructureRequest.Delete -> {
                    put("operation", "delete")
                    put("statement_id", request.statementId)
                }
                is PythonSourceStructureRequest.Rename -> {
                    put("operation", "rename")
                    put("statement_id", request.statementId)
                    put("name", request.name)
                }
                is PythonSourceStructureRequest.Move -> {
                    put("operation", "move")
                    put("statement_id", request.statementId)
                    put("direction", request.direction)
                }
                is PythonSourceStructureRequest.ReplaceExpression -> {
                    put("operation", "replace_expression")
                    put("field_id", request.fieldId)
                    put("value", request.value.toJson())
                }
                is PythonSourceStructureRequest.ReplaceParameters -> {
                    put("operation", "replace_parameters")
                    put("field_id", request.fieldId)
                    put("parameters", request.parameters.toParametersJson())
                }
                is PythonSourceStructureRequest.ReplaceExecutionGroupOptions -> {
                    put("operation", "replace_execution_group_options")
                    put("statement_id", request.statementId)
                    put("name", request.name)
                    put("policy", request.policy)
                }
                is PythonSourceStructureRequest.ReplaceTapGroupResult -> {
                    put("operation", "replace_tap_group_result")
                    put("statement_id", request.statementId)
                    put("binding", request.binding)
                    put("alias", request.alias ?: JSONObject.NULL)
                }
            }
        }
        val result = JSONObject(backend.call("apply_structure", listOf(source, serialized.toString())))
        PythonSourceStructureResult(
            applied = result.getBoolean("applied"),
            analysis = result.getJSONObject("analysis").toAnalysis(),
            rejection = result.nullableString("rejection"),
            sourcePatch = if (result.isNull("source_patch")) null else result.getJSONObject("source_patch").let {
                PythonSourceTextPatch(
                    it.getJSONObject("span").toSpan(),
                    it.getString("expected_text"),
                    it.getString("replacement_text"),
                )
            },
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

private fun JSONObject.toAnalysis(): PythonSourceAnalysis {
    val statements = getJSONArray("statements").mapObjects { it.toStatement() }
    return PythonSourceAnalysis(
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
        statements = statements,
        rootBlock = if (isNull("root_block")) null else getJSONObject("root_block").toBlock(statements),
    )
}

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
        it.toBlock(it.getJSONArray("statements").mapObjects { child -> child.toStatement() })
    },
    canDelete = optBoolean("can_delete", false),
    deleteRejection = nullableString("delete_rejection"),
    canInsertBefore = optBoolean("can_insert_before", false),
    insertBeforeRejection = nullableString("insert_before_rejection"),
    expressions = optJSONArray("expressions")?.mapObjects {
        PythonSourceExpression(it.getString("id"), it.getJSONObject("span").toSpan(),
            it.getString("source_text"), PythonSourceValueParser().parse(it.getJSONObject("value")),
            it.toEntryResults())
    } ?: emptyList(),
    functionParameters = if (isNull("function_parameters")) null else getJSONObject("function_parameters").let { field ->
        val values = PythonSourceValueParser()
        PythonSourceFunctionParameters(
            id = field.getString("id"),
            span = field.getJSONObject("span").toSpan(),
            sourceText = field.getString("source_text"),
            parameters = field.getJSONArray("parameters").also {
                require(it.length() <= 64) { "A visual function accepts at most 64 parameters." }
            }.mapObjects {
                PythonSourceParameter(it.getString("name"),
                    if (it.isNull("default")) null else values.parse(it.getJSONObject("default")))
            },
            entryResults = field.toEntryResults(),
        )
    },
    executionGroup = optJSONObject("execution_group")?.let { group ->
        PythonSourceExecutionGroup(group.getString("name"), group.getString("policy"),
            group.getJSONObject("span").toSpan(), group.getString("source_text"))
    },
    flowLabel = nullableString("flow_label"),
    name = nullableString("name"),
    canRename = optBoolean("can_rename", false),
    gesture = optJSONObject("gesture")?.let { PythonSourceGesture(it.getString("strokes"), it.getJSONObject("span").toSpan(), it.optString("resourceId").takeIf(String::isNotEmpty)) },
    matchedTap = optJSONObject("matched_tap")?.let { tap ->
        PythonSourceMatchedTap(tap.getString("binding"), tap.nullableString("alias"),
            tap.getJSONObject("span").toSpan(), tap.getString("source_text"))
    },
)

private fun JSONObject.toBlock(statements: List<PythonSourceStatement>) = PythonSourceBlock(
    label = getString("label"),
    statements = statements,
    id = optString("id", ""),
    canInsert = optBoolean("can_insert", false),
    insertRejection = nullableString("insert_rejection"),
    imageResults = optJSONArray("image_results")?.mapObjects {
        PythonSourceImageResult(it.getString("binding"), it.getString("target_id"), it.nullableString("label"),
            it.nullableString("alias"))
    } ?: emptyList(),
    canReturn = optBoolean("can_return", false),
    canBreak = optBoolean("can_break", false),
    canContinue = optBoolean("can_continue", false),
    entryResults = toEntryResults(),
)

private fun JSONObject.toEntryResults(): List<PythonSourceEntryResult> = optJSONArray("entry_results")?.mapObjects {
    PythonSourceEntryResult(it.getString("binding"), it.nullableString("label"))
} ?: emptyList()

private fun PythonSourceTemplate.toJson(): JSONObject = JSONObject().apply {
    when (val template = this@toJson) {
        is PythonSourceTemplate.GestureResource -> put("kind", "gesture_resource").put("id", template.id)
        is PythonSourceTemplate.Gesture -> put("kind", "gesture").put("strokes", template.strokes)
        is PythonSourceTemplate.Report -> put("kind", "report").put("text", template.text)
        is PythonSourceTemplate.ReportValue -> put("kind", "report_value").put("value", template.value.toJson())
        is PythonSourceTemplate.Assign -> put("kind", "assign").put("name", template.name).put("value", template.value.toJson())
        is PythonSourceTemplate.SetItem -> {
            val values = PythonSourceValueSerializer()
            put("kind", "set_item").put("collection", values.serialize(template.collection))
                .put("key", values.serialize(template.key)).put("value", values.serialize(template.value))
        }
        is PythonSourceTemplate.Update -> {
            require(template.target is PythonSourceValue.Reference || template.target is PythonSourceValue.ItemAccess) {
                "An update needs a variable or item target."
            }
            require(template.operator in arithmeticValueOperators) { "Choose a supported Python arithmetic update." }
            val values = PythonSourceValueSerializer()
            put("kind", "update").put("target", values.serialize(template.target))
                .put("operator", template.operator).put("value", values.serialize(template.value))
        }
        is PythonSourceTemplate.ValueIf -> put("kind", "value_if").put("value", template.value.toJson())
            .put("include_else", template.includeElse)
        is PythonSourceTemplate.Tap -> {
            val values = PythonSourceValueSerializer()
            put("kind", "tap").put("x", values.serialize(template.x)).put("y", values.serialize(template.y))
            template.duration?.let { put("duration", values.serialize(it)) }
        }
        is PythonSourceTemplate.Swipe -> {
            val values = PythonSourceValueSerializer()
            put("kind", "swipe")
                .put("start_x", values.serialize(template.startX)).put("start_y", values.serialize(template.startY))
                .put("end_x", values.serialize(template.endX)).put("end_y", values.serialize(template.endY))
            template.duration?.let { put("duration", values.serialize(it)) }
        }
        is PythonSourceTemplate.TapObservedResult -> put("kind", "tap_observed_result").put("name", template.name)
            .apply { template.duration?.let { put("duration", it.toJson()) } }
        is PythonSourceTemplate.Delay -> put("kind", "delay").put("seconds", template.seconds)
        is PythonSourceTemplate.DelayValue -> put("kind", "delay_value").put("value", template.value.toJson())
        is PythonSourceTemplate.WaitForValue -> {
            val serialized = PythonSourceValue.WaitValue(template.detection, template.timeout).toJson()
            serialized.keys().forEach { key -> put(key, serialized.get(key)) }
            put("kind", "wait_for_value")
        }
        is PythonSourceTemplate.HelperWait -> {
            val serialized = PythonSourceValue.HelperWait(template.name, template.timeout).toJson()
            serialized.keys().forEach { key -> put(key, serialized.get(key)) }
        }
        is PythonSourceTemplate.If -> put("kind", "if")
            .put("condition", JSONObject().put("kind", "boolean").put("value", template.condition))
            .put("include_else", template.includeElse)
        is PythonSourceTemplate.ImageIf -> put("kind", "image_if")
            .put("target_id", template.targetId).put("timeout_seconds", template.timeoutSeconds.timeoutJsonValue())
            .put("include_else", template.includeElse)
            .apply { template.threshold?.let { put("threshold", it) } }
            .apply { template.region?.let { put("region", it.toJson()) } }
        is PythonSourceTemplate.ImageExecutionGroup -> put("kind", "image_execution_group")
            .put("label", template.label).put("policy", template.policy).put("target_id", template.targetId)
            .apply { template.threshold?.let { put("threshold", it) } }
            .apply { template.region?.let { put("region", it.toJson()) } }
        is PythonSourceTemplate.ColorIf -> put("kind", "color_if")
            .put("target_id", template.targetId).put("timeout_seconds", template.timeoutSeconds.timeoutJsonValue())
            .put("include_else", template.includeElse)
            .apply { template.threshold?.let { put("threshold", it) } }
            .apply { template.region?.let { put("region", it.toJson()) } }
        is PythonSourceTemplate.ColorExecutionGroup -> put("kind", "color_execution_group")
            .put("label", template.label).put("policy", template.policy).put("target_id", template.targetId)
            .apply { template.threshold?.let { put("threshold", it) } }
            .apply { template.region?.let { put("region", it.toJson()) } }
        is PythonSourceTemplate.TextIf -> put("kind", "text_if")
            .put("target_id", template.targetId).put("timeout_seconds", template.timeoutSeconds.timeoutJsonValue())
            .put("include_else", template.includeElse)
            .apply { template.minSimilarity?.let { put("min_similarity", it) } }
            .apply { template.region?.let { put("region", it.toJson()) } }
        is PythonSourceTemplate.TextExecutionGroup -> put("kind", "text_execution_group")
            .put("label", template.label).put("policy", template.policy).put("target_id", template.targetId)
            .apply { template.minSimilarity?.let { put("min_similarity", it) } }
            .apply { template.region?.let { put("region", it.toJson()) } }
        is PythonSourceTemplate.ImagesIf -> put("kind", "images_if")
            .put("condition", template.condition.toJson()).put("timeout_seconds", template.timeoutSeconds.timeoutJsonValue())
            .put("include_else", template.includeElse)
        is PythonSourceTemplate.ImagesExecutionGroup -> put("kind", "images_execution_group")
            .put("label", template.label).put("policy", template.policy).put("condition", template.condition.toJson())
        is PythonSourceTemplate.ExecutionGroup -> put("kind", "execution_group")
            .put("label", template.label).put("policy", template.policy)
        is PythonSourceTemplate.HelperExecutionGroup -> put("kind", "helper_execution_group")
            .put("label", template.label).put("policy", template.policy).put("name", template.name)
        is PythonSourceTemplate.ValueExecutionGroup -> put("kind", "value_execution_group")
            .put("label", template.label).put("policy", template.policy)
            .put("condition", template.condition?.toJson() ?: JSONObject.NULL)
        PythonSourceTemplate.CancellationHandler -> put("kind", "cancellation_handler")
        is PythonSourceTemplate.Parallel -> put("kind", "parallel")
            .put("name", template.name).put("label", template.label)
            .apply { if (template.arguments.isNotEmpty()) put("arguments", PythonSourceValueSerializer().arguments(template.arguments)) }
        PythonSourceTemplate.StopMacro -> put("kind", "stop_macro")
        is PythonSourceTemplate.TapGroupResult -> put("kind", "tap_group_result").put("binding", template.binding)
            .apply { template.alias?.let { put("alias", it) } }
            .apply { template.duration?.let { put("duration", it.toJson()) } }
        is PythonSourceTemplate.Repeat -> put("kind", "repeat").put("count", template.count)
        is PythonSourceTemplate.RepeatValue -> put("kind", "repeat_value").put("count", template.count.toJson())
        is PythonSourceTemplate.ForEach -> put("kind", "for_each").put("name", template.name)
            .put("iterable", template.iterable.toJson())
        is PythonSourceTemplate.While -> put("kind", "while").put("value", template.value.toJson())
        PythonSourceTemplate.Break -> put("kind", "break")
        PythonSourceTemplate.Continue -> put("kind", "continue")
        is PythonSourceTemplate.Function -> put("kind", "function").put("name", template.name)
            .apply {
                if (template.parameters.isNotEmpty()) put("parameters", template.parameters.toParametersJson())
            }
        is PythonSourceTemplate.Call -> put("kind", "call").put("name", template.name)
            .apply { if (template.arguments.isNotEmpty()) put("arguments", PythonSourceValueSerializer(63).arguments(template.arguments, 2)) }
        is PythonSourceTemplate.DeviceAction -> put("kind", "device_action").put("method", template.method)
            .put("arguments", PythonSourceValueSerializer(62).arguments(template.arguments, 2))
        is PythonSourceTemplate.MethodCall -> {
            val expression = PythonSourceValue.MethodCall(template.receiver, template.method, template.arguments)
            val serialized = PythonSourceValueSerializer().serialize(expression)
            serialized.keys().forEach { key -> put(key, serialized.get(key)) }
        }
        is PythonSourceTemplate.Return -> put("kind", "return")
            .apply { template.value?.let { put("value", it.toJson()) } }
        is PythonSourceTemplate.StartRoutine -> put("kind", "start_routine")
            .put("name", template.name).put("label", template.label)
            .apply { if (template.arguments.isNotEmpty()) put("arguments", PythonSourceValueSerializer().arguments(template.arguments)) }
    }
}

private fun List<PythonSourceParameter>.toParametersJson(): JSONArray {
    require(size <= 64) { "A visual function accepts at most 64 parameters." }
    val values = PythonSourceValueSerializer()
    return JSONArray(map { parameter ->
        JSONObject().put("name", parameter.name).apply {
            parameter.defaultValue?.let { put("default", values.serialize(it)) }
        }
    })
}

private fun PythonSourceValue.toJson(): JSONObject = PythonSourceValueSerializer().serialize(this)

/** Retain the one numeric spelling JSONObject otherwise reduces to integer zero. */
private fun Double.timeoutJsonValue(): Any = if (toRawBits() == Long.MIN_VALUE) "-0.0" else this

private val arithmeticValueOperators = setOf("+", "-", "*", "/", "//", "%", "**")
private val binaryValueOperators = arithmeticValueOperators + setOf("and", "or",
    "==", "!=", "<", "<=", ">", ">=", "is", "is not", "in", "not in")
private val unaryValueOperators = setOf("not", "+", "-")

/** The parser projects the same bounded transient values accepted by visual insertion. */
private class PythonSourceValueParser(private var remainingNodes: Int = 64) {
    fun parse(value: JSONObject, depth: Int = 1): PythonSourceValue {
        require(depth <= 8 && remainingNodes-- > 0) { "The projected visual value is too deeply nested or large." }
        val threshold = value.nullableInt("threshold")
        val similarity = value.nullableInt("min_similarity")
        val region = if (value.isNull("region")) null else value.getJSONObject("region").let {
            PythonSourceRegion(it.getInt("left"), it.getInt("top"), it.getInt("right"), it.getInt("bottom"))
        }
        return when (value.getString("kind")) {
            "none" -> PythonSourceValue.NoneLiteral
            "bool" -> PythonSourceValue.BooleanLiteral(value.getBoolean("value"))
            "int" -> PythonSourceValue.IntegerLiteral(value.getLong("value"))
            "decimal" -> PythonSourceValue.DecimalLiteral(value.getDouble("value").also {
                require(it.isFinite()) { "The projected decimal must be finite." }
            })
            "text" -> PythonSourceValue.TextLiteral(value.getString("value"))
            "reference" -> PythonSourceValue.Reference(value.getString("name"))
            "setting" -> PythonSourceValue.Setting(value.getString("key"))
            "image_check" -> PythonSourceValue.ImageCheck(value.getString("target_id"), threshold, region)
            "image_wait" -> PythonSourceValue.ImageWait(value.getString("target_id"), value.getDouble("timeout_seconds"), threshold, region)
            "color_check" -> PythonSourceValue.ColorCheck(value.getString("target_id"), threshold, region)
            "color_wait" -> PythonSourceValue.ColorWait(value.getString("target_id"), value.getDouble("timeout_seconds"), threshold, region)
            "number_check" -> PythonSourceValue.NumberCheck(value.getString("target_id"))
            "number_wait" -> PythonSourceValue.NumberWait(value.getString("target_id"), value.getDouble("timeout_seconds"))
            "text_check" -> PythonSourceValue.TextCheck(value.getString("target_id"), similarity, region)
            "text_wait" -> PythonSourceValue.TextWait(value.getString("target_id"), value.getDouble("timeout_seconds"), similarity, region)
            "images_check" -> PythonSourceValue.ImagesCheck(value.getJSONObject("condition").toImageCondition())
            "images_wait" -> PythonSourceValue.ImagesWait(value.getJSONObject("condition").toImageCondition(), value.getDouble("timeout_seconds"))
            "function_call" -> PythonSourceValue.FunctionCall(value.getString("name"),
                value.optJSONArray("arguments")?.mapObjects {
                    PythonSourceArgument(parse(it.getJSONObject("value"), depth + 1), it.nullableString("name"))
                } ?: emptyList())
            "method_call" -> PythonSourceValue.MethodCall(parse(value.getJSONObject("receiver"), depth + 1),
                value.getString("method"), value.optJSONArray("arguments")?.also {
                    require(it.length() <= 64) { "A visual call accepts at most 64 arguments." }
                }?.mapObjects {
                    PythonSourceArgument(parse(it.getJSONObject("value"), depth + 1), it.nullableString("name"))
                } ?: emptyList())
            "binary" -> PythonSourceValue.Binary(parse(value.getJSONObject("left"), depth + 1),
                value.getString("operator").also { require(it in binaryValueOperators) },
                parse(value.getJSONObject("right"), depth + 1))
            "unary" -> PythonSourceValue.Unary(value.getString("operator").also { require(it in unaryValueOperators) },
                parse(value.getJSONObject("operand"), depth + 1))
            "list" -> PythonSourceValue.ListLiteral(value.getJSONArray("items").mapObjects { parse(it, depth + 1) })
            "tuple" -> PythonSourceValue.TupleLiteral(value.getJSONArray("items").mapObjects { parse(it, depth + 1) })
            "dictionary" -> PythonSourceValue.DictionaryLiteral(value.getJSONArray("entries").mapObjects {
                PythonSourceDictionaryEntry(parse(it.getJSONObject("key"), depth + 1),
                    parse(it.getJSONObject("value"), depth + 1))
            })
            "item_access" -> PythonSourceValue.ItemAccess(parse(value.getJSONObject("collection"), depth + 1),
                parse(value.getJSONObject("key"), depth + 1))
            "entry_result" -> PythonSourceValue.EntryResult(value.getString("binding"))
            "wait_value" -> PythonSourceValue.WaitValue(parse(value.getJSONObject("detection"), depth + 1).also {
                require(it.isWaitPredicate()) { "A wait needs a supported detection check or helper call." }
            }, parse(value.getJSONObject("timeout"), depth + 1))
            "helper_wait" -> PythonSourceValue.HelperWait(value.getString("name"), parse(value.getJSONObject("timeout"), depth + 1))
            else -> throw IllegalArgumentException("Unsupported projected visual value.")
        }
    }
}

private fun JSONObject.toImageCondition(): PythonSourceImageCondition {
    var remainingNodes = 64
    fun visit(value: JSONObject, depth: Int): PythonSourceImageCondition {
        require(depth <= 8 && remainingNodes-- > 0) { "The projected screen condition is too deeply nested or large." }
        val region = if (value.isNull("region")) null else value.getJSONObject("region").let {
            PythonSourceRegion(it.getInt("left"), it.getInt("top"), it.getInt("right"), it.getInt("bottom"))
        }
        return when (value.getString("kind")) {
            "image" -> PythonSourceImageCondition.Image(value.getString("alias"), value.getString("target_id"), value.nullableInt("threshold"), region)
            "color" -> PythonSourceImageCondition.Color(value.getString("alias"), value.getString("target_id"), value.nullableInt("threshold"), region)
            "number" -> PythonSourceImageCondition.Number(value.getString("alias"), value.getString("target_id"))
            "text" -> PythonSourceImageCondition.Text(value.getString("alias"), value.getString("target_id"), value.nullableInt("min_similarity"), region)
            "all" -> PythonSourceImageCondition.All(value.getJSONArray("children").mapObjects { visit(it, depth + 1) })
            "any" -> PythonSourceImageCondition.Any(value.getJSONArray("children").mapObjects { visit(it, depth + 1) })
            "not" -> PythonSourceImageCondition.Not(visit(value.getJSONObject("child"), depth + 1))
            else -> throw IllegalArgumentException("Unsupported projected screen condition.")
        }
    }
    return visit(this, 1)
}

/** Only typed insert-time expressions are bounded; authored Python is never restricted here. */
private class PythonSourceValueSerializer(private var remainingNodes: Int = 64) {
    fun arguments(arguments: List<PythonSourceArgument>, depth: Int = 1): JSONArray {
        require(arguments.size <= 64) { "A visual call accepts at most 64 arguments." }
        return JSONArray(arguments.map { argument ->
            JSONObject().put("value", serialize(argument.value, depth)).apply {
                argument.name?.let { put("name", it) }
            }
        })
    }

    fun serialize(value: PythonSourceValue, depth: Int = 1): JSONObject = JSONObject().apply {
        require(depth <= 8 && remainingNodes-- > 0) { "The visual value is too deeply nested or large." }
        when (value) {
            PythonSourceValue.NoneLiteral -> put("kind", "none")
            is PythonSourceValue.BooleanLiteral -> put("kind", "bool").put("value", value.value)
            is PythonSourceValue.IntegerLiteral -> put("kind", "int").put("value", value.value)
            is PythonSourceValue.DecimalLiteral -> {
                // JSONObject can write -0.0 as -0, which Python would decode as
                // integer zero. This one exact decimal spelling retains its sign
                // without adding a value node or changing the public value model.
                put("kind", "decimal").put("value", if (value.value.toRawBits() == Long.MIN_VALUE) "-0.0" else value.value)
            }
            is PythonSourceValue.TextLiteral -> put("kind", "text").put("value", value.value)
            is PythonSourceValue.Reference -> put("kind", "reference").put("name", value.name)
            is PythonSourceValue.Setting -> put("kind", "setting").put("key", value.key)
            is PythonSourceValue.ImageCheck -> put("kind", "image_check").put("target_id", value.targetId)
                .apply { value.threshold?.let { put("threshold", it) } }
                .apply { value.region?.let { put("region", it.toJson()) } }
            is PythonSourceValue.ImageWait -> put("kind", "image_wait").put("target_id", value.targetId)
                .put("timeout_seconds", value.timeoutSeconds.timeoutJsonValue())
                .apply { value.threshold?.let { put("threshold", it) } }
                .apply { value.region?.let { put("region", it.toJson()) } }
            is PythonSourceValue.ColorCheck -> put("kind", "color_check").put("target_id", value.targetId)
                .apply { value.threshold?.let { put("threshold", it) } }
                .apply { value.region?.let { put("region", it.toJson()) } }
            is PythonSourceValue.ColorWait -> put("kind", "color_wait").put("target_id", value.targetId)
                .put("timeout_seconds", value.timeoutSeconds.timeoutJsonValue())
                .apply { value.threshold?.let { put("threshold", it) } }
                .apply { value.region?.let { put("region", it.toJson()) } }
            is PythonSourceValue.NumberCheck -> put("kind", "number_check").put("target_id", value.targetId)
            is PythonSourceValue.NumberWait -> put("kind", "number_wait").put("target_id", value.targetId).put("timeout_seconds", value.timeoutSeconds.timeoutJsonValue())
            is PythonSourceValue.TextCheck -> put("kind", "text_check").put("target_id", value.targetId)
                .apply { value.minSimilarity?.let { put("min_similarity", it) } }
                .apply { value.region?.let { put("region", it.toJson()) } }
            is PythonSourceValue.TextWait -> put("kind", "text_wait").put("target_id", value.targetId)
                .put("timeout_seconds", value.timeoutSeconds.timeoutJsonValue())
                .apply { value.minSimilarity?.let { put("min_similarity", it) } }
                .apply { value.region?.let { put("region", it.toJson()) } }
            is PythonSourceValue.ImagesCheck -> put("kind", "images_check").put("condition", value.condition.toJson())
            is PythonSourceValue.ImagesWait -> put("kind", "images_wait").put("condition", value.condition.toJson())
                .put("timeout_seconds", value.timeoutSeconds.timeoutJsonValue())
            is PythonSourceValue.FunctionCall -> put("kind", "function_call").put("name", value.name)
                .apply { if (value.arguments.isNotEmpty()) put("arguments", arguments(value.arguments, depth + 1)) }
            is PythonSourceValue.MethodCall -> put("kind", "method_call").put("method", value.method)
                .put("receiver", serialize(value.receiver, depth + 1))
                .apply { if (value.arguments.isNotEmpty()) put("arguments", arguments(value.arguments, depth + 1)) }
            is PythonSourceValue.Binary -> {
                require(value.operator in binaryValueOperators) { "Choose a supported Python binary operator." }
                put("kind", "binary").put("operator", value.operator)
                    .put("left", serialize(value.left, depth + 1)).put("right", serialize(value.right, depth + 1))
            }
            is PythonSourceValue.Unary -> {
                require(value.operator in unaryValueOperators) { "Choose a supported Python unary operator." }
                put("kind", "unary").put("operator", value.operator).put("operand", serialize(value.operand, depth + 1))
            }
            is PythonSourceValue.ListLiteral -> put("kind", "list")
                .put("items", JSONArray(value.items.map { serialize(it, depth + 1) }))
            is PythonSourceValue.TupleLiteral -> put("kind", "tuple")
                .put("items", JSONArray(value.items.map { serialize(it, depth + 1) }))
            is PythonSourceValue.DictionaryLiteral -> put("kind", "dictionary")
                .put("entries", JSONArray(value.entries.map {
                    JSONObject().put("key", serialize(it.key, depth + 1)).put("value", serialize(it.value, depth + 1))
                }))
            is PythonSourceValue.ItemAccess -> put("kind", "item_access")
                .put("collection", serialize(value.collection, depth + 1)).put("key", serialize(value.key, depth + 1))
            is PythonSourceValue.EntryResult -> put("kind", "entry_result").put("binding", value.binding)
            is PythonSourceValue.WaitValue -> {
                require(value.detection.isWaitPredicate()) { "A wait needs a supported detection check or helper call." }
                put("kind", "wait_value").put("detection", serialize(value.detection, depth + 1))
                    .put("timeout", serialize(value.timeout, depth + 1))
            }
            is PythonSourceValue.HelperWait -> put("kind", "helper_wait").put("name", value.name)
                .put("timeout", serialize(value.timeout, depth + 1))
        }
    }
}

private fun PythonSourceValue.isWaitPredicate(): Boolean = this is PythonSourceValue.ImageCheck ||
    this is PythonSourceValue.ColorCheck || this is PythonSourceValue.TextCheck || this is PythonSourceValue.NumberCheck || this is PythonSourceValue.ImagesCheck ||
    this is PythonSourceValue.FunctionCall

private fun PythonSourceImageCondition.toJson(): JSONObject {
    var remainingNodes = 64
    val aliases = mutableSetOf<String>()
    fun visit(condition: PythonSourceImageCondition, depth: Int): JSONObject {
        require(depth <= 8 && remainingNodes-- > 0) { "The visual condition is too deeply nested or large." }
        return JSONObject().apply {
            when (condition) {
                is PythonSourceImageCondition.Image -> {
                    require(condition.alias.isNotEmpty() && condition.targetId.isNotEmpty() && aliases.add(condition.alias)) {
                        "Each image condition needs a unique name and an owned target."
                    }
                    put("kind", "image").put("alias", condition.alias).put("target_id", condition.targetId)
                    condition.threshold?.let {
                        require(it in 1..20) { "An image threshold must be from 1 to 20 percent." }
                        put("threshold", it)
                    }
                    condition.region?.let { put("region", it.toJson()) }
                }
                is PythonSourceImageCondition.Color -> {
                    require(condition.alias.isNotEmpty() && condition.targetId.isNotEmpty() && aliases.add(condition.alias)) {
                        "Each screen condition needs a unique name and an owned target."
                    }
                    put("kind", "color").put("alias", condition.alias).put("target_id", condition.targetId)
                    condition.threshold?.let {
                        require(it in 1..20) { "A color threshold must be from 1 to 20 percent." }
                        put("threshold", it)
                    }
                    condition.region?.let { put("region", it.toJson()) }
                }
                is PythonSourceImageCondition.Number -> {
                    require(condition.alias.isNotEmpty() && condition.targetId.isNotEmpty() && aliases.add(condition.alias)) {
                        "Each screen condition needs a unique name and an owned target."
                    }
                    put("kind", "number").put("alias", condition.alias).put("target_id", condition.targetId)
                }
                is PythonSourceImageCondition.Text -> {
                    require(condition.alias.isNotEmpty() && condition.targetId.isNotEmpty() && aliases.add(condition.alias)) {
                        "Each screen condition needs a unique name and an owned target."
                    }
                    put("kind", "text").put("alias", condition.alias).put("target_id", condition.targetId)
                    condition.minSimilarity?.let {
                        require(it in 80..95) { "Minimum text similarity must be from 80 to 95 percent." }
                        put("min_similarity", it)
                    }
                    condition.region?.let { put("region", it.toJson()) }
                }
                is PythonSourceImageCondition.All -> {
                    require(condition.children.isNotEmpty()) { "All conditions needs at least one child." }
                    put("kind", "all").put("children", JSONArray(condition.children.map { visit(it, depth + 1) }))
                }
                is PythonSourceImageCondition.Any -> {
                    require(condition.children.isNotEmpty()) { "Any condition needs at least one child." }
                    put("kind", "any").put("children", JSONArray(condition.children.map { visit(it, depth + 1) }))
                }
                is PythonSourceImageCondition.Not -> put("kind", "not").put("child", visit(condition.child, depth + 1))
            }
        }
    }
    return visit(this, 1)
}

private fun PythonSourceRegion.toJson() = JSONObject()
    .put("left", left).put("top", top).put("right", right).put("bottom", bottom)

private fun JSONObject.toSpan() = PythonSourceSpan(getInt("start"), getInt("end"))

private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)

private fun JSONObject.nullableInt(key: String): Int? = if (isNull(key)) null else getInt(key)

private fun <T> JSONArray.mapObjects(transform: (JSONObject) -> T): List<T> =
    List(length()) { transform(getJSONObject(it)) }
