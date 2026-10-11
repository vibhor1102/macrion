/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceGroup
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceGroupPosition
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.core.ui.R as UiR
import io.github.vibhor1102.macrion.R
import java.text.Normalizer

/** Small retained form tree. It stores no parser authority and survives screen recreation only. */
internal class AdvancedFormDraftState {
    private data class Field(val initial: Any?, val value: MutableState<Any?>, val tracksEdits: Boolean)
    private val values = mutableMapOf<String, Field>()
    private val children = mutableMapOf<String, AdvancedFormDraftState>()

    @Suppress("UNCHECKED_CAST")
    fun <T> state(name: String, tracksEdits: Boolean = true, initial: () -> T): MutableState<T> =
        values.getOrPut(name) {
            val value = initial()
            Field(value, mutableStateOf<Any?>(value), tracksEdits)
        }.value as MutableState<T>

    fun child(name: String): AdvancedFormDraftState = children.getOrPut(name) { AdvancedFormDraftState() }
    fun resetChild(name: String) { children.remove(name) }
    fun hasChildEdits(name: String): Boolean = children[name]?.hasEdits() == true
    private fun hasEdits(): Boolean = values.values.any { it.tracksEdits && it.value.value != it.initial } ||
        children.values.any { it.hasEdits() }
}

/** Entry admission uses an immediate predicate; waiting belongs before the group's execution turn. */
internal enum class AdvancedValueEditorPurpose { VALUE, TEXT, ENTRY_CONDITION, OPTIONAL_ENTRY_CONDITION, HELPER_CALLBACK, SCREEN_LEAF }

/** A transactional value form. Child pages edit only this form's working value. */
@Composable
internal fun AdvancedValueEditorScreen(
    title: String,
    initialValue: PythonSourceValue,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    onApply: (PythonSourceValue) -> Boolean,
    onDismiss: () -> Unit,
    onOpenPython: () -> Unit,
    busy: Boolean = false,
    error: String? = null,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    uiState: AdvancedFormDraftState? = null,
    purpose: AdvancedValueEditorPurpose = AdvancedValueEditorPurpose.VALUE,
) {
    val captureTarget = LocalAdvancedTargetCapture.current
    val retained = uiState ?: remember(initialValue) { AdvancedFormDraftState() }
    val originalValue by retained.state("originalValue", tracksEdits = false) { initialValue }
    val originalDraft by retained.state("originalDraft", tracksEdits = false) { originalValue.toAdvancedValueDraft() }
    var draft by retained.state("draft") { originalDraft }
    var page by retained.state<ValuePage?>("page", tracksEdits = false) {
        if (originalDraft.kind in setOf(ValueKind.IMAGE, ValueKind.COLOR, ValueKind.OCR, ValueKind.NUMERIC_OCR) && originalDraft.text.isBlank())
            ValuePage.RESOURCE else null
    }
    var argumentIndex by retained.state<Int?>("argumentIndex", tracksEdits = false) { null }
    var editingNumberTargetId by retained.state<String?>("editingNumberTargetId", tracksEdits = false) { null }
    var editTimeout by retained.state("editTimeout", tracksEdits = false) { false }
    var editScreenConditions by retained.state("editScreenConditions", tracksEdits = false) { false }
    val resources = when (draft.kind) {
        ValueKind.IMAGE -> imageTargets
        ValueKind.COLOR -> colorTargets
        ValueKind.OCR -> textTargets
        ValueKind.NUMERIC_OCR -> LocalAdvancedResourceDraft.current?.read()?.numberTargets.orEmpty().map { it.id to it.name }
        else -> settings
    }

    if (editTimeout) {
        AdvancedValueEditorScreen(
            title = stringResource(R.string.advanced_value_timeout),
            initialValue = draft.timeout, imageTargets, colorTargets, textTargets, settings,
            onApply = { draft = draft.copy(timeout = it); true },
            onDismiss = { editTimeout = false }, onOpenPython = onOpenPython,
            busy = busy, error = error,
            registerBackHandler = registerBackHandler,
            uiState = retained.child("timeout"),
        )
        return
    }
    if (editScreenConditions) {
        AdvancedScreenConditionEditorScreen(
            initialCondition = draft.screenCondition,
            imageTargets = imageTargets, colorTargets = colorTargets, textTargets = textTargets, settings = settings,
            onApply = { draft = draft.copy(screenCondition = it); true },
            onDismiss = { editScreenConditions = false }, onOpenPython = onOpenPython,
            busy = busy, error = error, registerBackHandler = registerBackHandler,
            uiState = retained.child("screenConditions"),
        )
        return
    }
    argumentIndex?.let { index ->
        key(index) {
            AdvancedArgumentEditorScreen(
                title = stringResource(R.string.advanced_value_argument, index + 1),
                initial = draft.arguments.getOrNull(index) ?: PythonSourceArgument(PythonSourceValue.IntegerLiteral(0)),
                imageTargets, colorTargets, textTargets, settings,
                onApply = { argument ->
                    draft = draft.copy(arguments = draft.arguments.toMutableList().apply {
                        if (index < size) set(index, argument) else add(argument)
                    })
                    argumentIndex = null
                },
                onDelete = if (index < draft.arguments.size) ({
                    draft = draft.copy(arguments = draft.arguments.filterIndexed { i, _ -> i != index })
                    argumentIndex = null
                }) else null,
                onDismiss = { argumentIndex = null }, onOpenPython,
                registerBackHandler = registerBackHandler,
                uiState = retained.child("argument"),
                busy = busy,
            )
        }
        return
    }
    when (page) {
        ValuePage.SOURCE -> {
            ValuePageScaffold(stringResource(R.string.advanced_value_source), { page = null },
                busy = busy, registerBackHandler = registerBackHandler) {
                EditorChoiceGroup(ValueKind.entries.filter { it.allowedFor(purpose) }) { kind ->
                    ValueRow(stringResource(kind.label), icon = kind.icon, enabled = !busy) {
                        if (kind != draft.kind) draft = kind.defaultDraft()
                        page = null
                    }
                }
            }
            return
        }
        ValuePage.RESOURCE -> {
            ValuePageScaffold(stringResource(if (draft.kind == ValueKind.SETTING)
                R.string.advanced_value_setting else R.string.advanced_value_target), { page = null },
                busy = busy, registerBackHandler = registerBackHandler) {
                if (captureTarget != null && draft.kind in setOf(ValueKind.IMAGE, ValueKind.COLOR)) {
                    ValueRow(stringResource(if (draft.kind == ValueKind.COLOR) R.string.advanced_capture_color else R.string.advanced_capture_image),
                        icon = UiR.drawable.ic_capture, enabled = !busy) {
                        captureTarget(draft.kind == ValueKind.COLOR) { id -> draft = draft.copy(text = id); page = null }
                    }
                }
                if (draft.kind == ValueKind.NUMERIC_OCR && LocalAdvancedResourceDraft.current != null) {
                    ValueRow(stringResource(R.string.advanced_resource_add_number), icon = UiR.drawable.ic_add, enabled = !busy) {
                        editingNumberTargetId = null; retained.resetChild("numberTarget"); page = ValuePage.NUMBER_TARGET
                    }
                }
                if (resources.isEmpty()) Text(stringResource(R.string.advanced_value_empty_resources), Modifier.padding(16.dp))
                EditorChoiceGroup(resources) { (id, label) ->
                    ValueRow(label, icon = draft.kind.icon, enabled = !busy) { draft = draft.copy(text = id); page = null }
                }
            }
            return
        }
        ValuePage.NUMBER_TARGET -> {
            val access = LocalAdvancedResourceDraft.current
            if (access != null) {
                val numberUi by retained.child("numberTarget").state("ui", tracksEdits = false) { AdvancedResourceEditorUiState() }
                AdvancedResourceEditorScreen(AdvancedResourceRequest.Number(
                    access.read().numberTargets.firstOrNull { it.id == editingNumberTargetId }), access.read(), 0,
                    onApply = { _, transform ->
                        val updated = transform(access.read())
                        if (access.update(updated)) {
                            draft = draft.copy(text = editingNumberTargetId ?: updated.numberTargets.last().id)
                            true
                        } else false
                    }, onDismiss = { page = null }, registerBackHandler = registerBackHandler, uiState = numberUi)
            }
            return
        }
        ValuePage.OPTIONS -> {
            DetectionOptionsPage(draft.threshold, draft.region, draft.kind == ValueKind.OCR,
                onApply = { threshold, region -> draft = draft.copy(threshold = threshold, region = region); page = null },
                onDismiss = { page = null }, registerBackHandler = registerBackHandler,
                uiState = retained.child("options"), busy = busy)
            return
        }
        null -> Unit
    }

    // Applying an untouched form must retain its existing projected value, including the exact
    // literal/dynamic wait representation. Only deliberate edits render a replacement value.
    val rawValue = draft.toValue()?.let { if (draft == originalDraft) originalValue else it }
    val value = rawValue?.takeIf { it.allowedFor(purpose) }
    ValuePageScaffold(title, onDismiss, busy, value != null, onApply = {
        value?.let { if (onApply(it)) onDismiss() }
    }, error = error, registerBackHandler = registerBackHandler) {
        if (purpose != AdvancedValueEditorPurpose.TEXT && purpose != AdvancedValueEditorPurpose.HELPER_CALLBACK) {
            ValueRow(stringResource(R.string.advanced_value_source), stringResource(draft.kind.label), draft.kind.icon,
                enabled = !busy) { page = ValuePage.SOURCE }
            HorizontalDivider()
        }
        when (draft.kind) {
            ValueKind.NUMBER, ValueKind.TEXT, ValueKind.VARIABLE, ValueKind.FUNCTION -> {
                val label = when (draft.kind) {
                    ValueKind.NUMBER -> R.string.advanced_value_number
                    ValueKind.TEXT -> R.string.advanced_value_text
                    else -> R.string.advanced_value_name
                }
                val validation = when {
                    draft.kind == ValueKind.NUMBER && rawValue == null -> R.string.advanced_value_invalid_number
                    draft.kind in setOf(ValueKind.VARIABLE, ValueKind.FUNCTION) && !draft.text.validValueIdentifier() ->
                        R.string.advanced_value_invalid_name
                    else -> null
                }
                OutlinedTextField(
                    value = draft.text, onValueChange = { draft = draft.copy(text = it) },
                    label = { Text(stringResource(label)) }, enabled = !busy,
                    singleLine = draft.kind != ValueKind.TEXT, isError = validation != null,
                    supportingText = validation?.let { { Text(stringResource(it)) } },
                    keyboardOptions = KeyboardOptions(keyboardType = if (draft.kind == ValueKind.NUMBER)
                        KeyboardType.Decimal else KeyboardType.Text),
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                )
                if (draft.kind == ValueKind.FUNCTION) {
                    draft.arguments.forEachIndexed { index, argument ->
                        ValueRow(argument.name ?: stringResource(R.string.advanced_value_argument, index + 1),
                            advancedValueSummary(argument.value, imageTargets, colorTargets, textTargets, settings),
                            R.drawable.ic_write, enabled = !busy,
                            groupPosition = EditorChoiceGroupPosition.of(index, draft.arguments.size + 1)) {
                            retained.resetChild("argument"); argumentIndex = index
                        }
                    }
                    ValueRow(stringResource(R.string.advanced_value_add_argument), icon = R.drawable.ic_add,
                        enabled = !busy,
                        groupPosition = if (draft.arguments.isEmpty()) EditorChoiceGroupPosition.Single else EditorChoiceGroupPosition.Last) {
                        retained.resetChild("argument"); argumentIndex = draft.arguments.size
                    }
                }
            }
            ValueKind.BOOLEAN -> Column(Modifier.selectableGroup()) { EditorChoiceGroup(listOf(true, false)) { option ->
                val label = stringResource(if (option) R.string.advanced_value_true else R.string.advanced_value_false)
                ListItem(colors = ListItemDefaults.colors(containerColor = Color.Transparent), headlineContent = { Text(label) }, leadingContent = {
                    RadioButton(draft.boolean == option, null, enabled = !busy)
                }, modifier = Modifier.selectable(selected = draft.boolean == option, enabled = !busy,
                    role = Role.RadioButton, onClick = { draft = draft.copy(boolean = option) }))
            } }
            ValueKind.SETTING -> ValueRow(stringResource(R.string.advanced_value_setting),
                resources.firstOrNull { it.first == draft.text }?.second ?: draft.text.ifBlank {
                    stringResource(R.string.advanced_value_choose)
                }, R.drawable.ic_settings, enabled = !busy) { page = ValuePage.RESOURCE }
            ValueKind.IMAGE, ValueKind.COLOR, ValueKind.OCR, ValueKind.NUMERIC_OCR -> {
                val hasOptions = draft.kind != ValueKind.NUMERIC_OCR ||
                    resources.any { it.first == draft.text } && LocalAdvancedResourceDraft.current != null
                ValueRow(stringResource(R.string.advanced_value_target),
                    resources.firstOrNull { it.first == draft.text }?.second ?: draft.text.ifBlank {
                        stringResource(R.string.advanced_value_choose)
                    }, draft.kind.icon, enabled = !busy,
                    groupPosition = if (hasOptions) EditorChoiceGroupPosition.First else EditorChoiceGroupPosition.Single) { page = ValuePage.RESOURCE }
                if (draft.kind == ValueKind.NUMERIC_OCR && resources.any { it.first == draft.text } &&
                    LocalAdvancedResourceDraft.current != null) {
                    ValueRow(stringResource(R.string.advanced_value_options), icon = R.drawable.ic_settings, enabled = !busy,
                        groupPosition = EditorChoiceGroupPosition.Last) {
                        editingNumberTargetId = draft.text
                        retained.resetChild("numberTarget"); page = ValuePage.NUMBER_TARGET
                    }
                }
                if (draft.kind != ValueKind.NUMERIC_OCR) ValueRow(stringResource(R.string.advanced_value_options), stringResource(
                    if (draft.threshold == null && draft.region == null) R.string.advanced_value_defaults
                    else R.string.advanced_value_overrides), R.drawable.ic_settings, enabled = !busy,
                    groupPosition = EditorChoiceGroupPosition.Last) {
                    retained.resetChild("options"); page = ValuePage.OPTIONS
                }
            }
            ValueKind.SCREEN -> ValueRow(stringResource(R.string.advanced_value_screen_conditions),
                draft.screenCondition?.let { advancedScreenConditionSummary(it, imageTargets, colorTargets, textTargets) }
                    ?: stringResource(R.string.advanced_value_choose),
                R.drawable.ic_condition, enabled = !busy) {
                retained.resetChild("screenConditions"); editScreenConditions = true
            }
            ValueKind.PRESERVED -> {
                Text(stringResource(R.string.advanced_value_preserved), Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = onOpenPython, enabled = !busy, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text(stringResource(R.string.advanced_value_open_python))
                }
            }
            ValueKind.NONE -> Unit
        }
        if (draft.kind in setOf(ValueKind.IMAGE, ValueKind.COLOR, ValueKind.OCR, ValueKind.NUMERIC_OCR, ValueKind.SCREEN, ValueKind.FUNCTION)) {
            if (purpose == AdvancedValueEditorPurpose.VALUE || draft.wait) Column(Modifier.selectableGroup()) {
                EditorChoiceGroup(listOf(false, true)) { wait ->
                    ListItem(colors = ListItemDefaults.colors(containerColor = Color.Transparent), headlineContent = { Text(stringResource(if (wait) R.string.advanced_value_wait
                        else R.string.advanced_value_check_now)) }, leadingContent = {
                        RadioButton(draft.wait == wait, null, enabled = !busy)
                    }, modifier = Modifier.selectable(selected = draft.wait == wait, enabled = !busy,
                        role = Role.RadioButton, onClick = { draft = draft.copy(wait = wait) }))
                }
            }
            if (draft.wait) ValueRow(stringResource(R.string.advanced_value_timeout),
                advancedValueSummary(draft.timeout, imageTargets, colorTargets, textTargets, settings),
                R.drawable.ic_duration, enabled = !busy) { retained.resetChild("timeout"); editTimeout = true }
            if (draft.wait && !draft.timeout.validLiteralTimeout()) Text(
                stringResource(R.string.advanced_value_invalid_timeout),
                color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
        }
        if (rawValue != null && value == null) Text(
            stringResource(R.string.advanced_step_immediate_check),
            color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
    }
}

private fun PythonSourceValue.allowedFor(purpose: AdvancedValueEditorPurpose): Boolean = when (purpose) {
    AdvancedValueEditorPurpose.VALUE -> true
    AdvancedValueEditorPurpose.TEXT -> this is PythonSourceValue.TextLiteral
    AdvancedValueEditorPurpose.HELPER_CALLBACK -> this is PythonSourceValue.Reference
    AdvancedValueEditorPurpose.SCREEN_LEAF -> this is PythonSourceValue.ImageCheck ||
        this is PythonSourceValue.ColorCheck || this is PythonSourceValue.TextCheck || this is PythonSourceValue.NumberCheck
    AdvancedValueEditorPurpose.ENTRY_CONDITION -> isImmediateEntryCondition()
    AdvancedValueEditorPurpose.OPTIONAL_ENTRY_CONDITION -> this == PythonSourceValue.NoneLiteral || isImmediateEntryCondition()
}

internal fun PythonSourceValue.isImmediateEntryCondition(): Boolean = this is PythonSourceValue.ImageCheck ||
    this is PythonSourceValue.ColorCheck || this is PythonSourceValue.TextCheck || this is PythonSourceValue.NumberCheck ||
    this is PythonSourceValue.ImagesCheck || this is PythonSourceValue.FunctionCall

private fun ValueKind.allowedFor(purpose: AdvancedValueEditorPurpose): Boolean = when (purpose) {
    AdvancedValueEditorPurpose.VALUE -> this != ValueKind.PRESERVED
    AdvancedValueEditorPurpose.TEXT -> this == ValueKind.TEXT
    AdvancedValueEditorPurpose.HELPER_CALLBACK -> this == ValueKind.VARIABLE
    AdvancedValueEditorPurpose.SCREEN_LEAF -> this in setOf(ValueKind.IMAGE, ValueKind.COLOR, ValueKind.OCR, ValueKind.NUMERIC_OCR)
    AdvancedValueEditorPurpose.ENTRY_CONDITION -> this in setOf(ValueKind.IMAGE, ValueKind.COLOR, ValueKind.OCR, ValueKind.NUMERIC_OCR, ValueKind.SCREEN, ValueKind.FUNCTION)
    AdvancedValueEditorPurpose.OPTIONAL_ENTRY_CONDITION -> this in setOf(ValueKind.IMAGE, ValueKind.COLOR, ValueKind.OCR, ValueKind.NUMERIC_OCR,
        ValueKind.SCREEN, ValueKind.FUNCTION, ValueKind.NONE)
}

/** Summaries deliberately omit per-use details, which belong to the focused editor. */
@Composable
internal fun advancedValueSummary(
    value: PythonSourceValue,
    imageTargets: List<Pair<String, String>> = emptyList(),
    colorTargets: List<Pair<String, String>> = emptyList(),
    textTargets: List<Pair<String, String>> = emptyList(),
    settings: List<Pair<String, String>> = emptyList(),
): String = when (value) {
    PythonSourceValue.NoneLiteral -> stringResource(R.string.advanced_value_none)
    is PythonSourceValue.BooleanLiteral -> stringResource(if (value.value) R.string.advanced_value_true else R.string.advanced_value_false)
    is PythonSourceValue.IntegerLiteral -> value.value.toString()
    is PythonSourceValue.DecimalLiteral -> value.value.toString()
    is PythonSourceValue.TextLiteral -> "\"${value.value.replace('\n', ' ').take(48)}\""
    is PythonSourceValue.Reference -> value.name
    is PythonSourceValue.Setting -> settings.firstOrNull { it.first == value.key }?.second ?: value.key
    is PythonSourceValue.FunctionCall -> "${value.name}()"
    is PythonSourceValue.ImageCheck -> stringResource(R.string.advanced_value_detect_summary, imageTargets.targetLabel(value.targetId))
    is PythonSourceValue.ImageWait -> stringResource(R.string.advanced_value_wait_summary, imageTargets.targetLabel(value.targetId))
    is PythonSourceValue.ColorCheck -> stringResource(R.string.advanced_value_detect_summary, colorTargets.targetLabel(value.targetId))
    is PythonSourceValue.ColorWait -> stringResource(R.string.advanced_value_wait_summary, colorTargets.targetLabel(value.targetId))
    is PythonSourceValue.NumberCheck -> stringResource(R.string.advanced_value_detect_summary,
        LocalAdvancedResourceDraft.current?.read()?.numberTargets.orEmpty().map { it.id to it.name }.targetLabel(value.targetId))
    is PythonSourceValue.NumberWait -> stringResource(R.string.advanced_value_wait_summary,
        LocalAdvancedResourceDraft.current?.read()?.numberTargets.orEmpty().map { it.id to it.name }.targetLabel(value.targetId))
    is PythonSourceValue.TextCheck -> stringResource(R.string.advanced_value_detect_summary, textTargets.targetLabel(value.targetId))
    is PythonSourceValue.TextWait -> stringResource(R.string.advanced_value_wait_summary, textTargets.targetLabel(value.targetId))
    is PythonSourceValue.ImagesCheck -> advancedScreenConditionSummary(value.condition, imageTargets, colorTargets, textTargets)
    is PythonSourceValue.ImagesWait -> stringResource(R.string.advanced_value_wait_summary,
        advancedScreenConditionSummary(value.condition, imageTargets, colorTargets, textTargets))
    is PythonSourceValue.EntryResult -> value.binding
    is PythonSourceValue.WaitValue -> stringResource(R.string.advanced_value_wait_summary,
        advancedValueSummary(value.detection, imageTargets, colorTargets, textTargets, settings))
    else -> stringResource(R.string.advanced_value_expression)
}

private fun List<Pair<String, String>>.targetLabel(id: String) = firstOrNull { it.first == id }?.second ?: id

private enum class ValuePage { NUMBER_TARGET, SOURCE, RESOURCE, OPTIONS }

private enum class ValueKind(@StringRes val label: Int, @DrawableRes val icon: Int) {
    NUMBER(R.string.advanced_value_number, R.drawable.ic_numbers),
    TEXT(R.string.advanced_value_text, R.drawable.ic_write),
    BOOLEAN(R.string.advanced_value_boolean, R.drawable.ic_check),
    VARIABLE(R.string.advanced_value_variable, R.drawable.ic_change_counter),
    SETTING(R.string.advanced_value_setting, R.drawable.ic_settings),
    FUNCTION(R.string.advanced_value_function, R.drawable.ic_external_action),
    IMAGE(R.string.advanced_value_image, R.drawable.ic_image_condition),
    COLOR(R.string.advanced_value_color, R.drawable.ic_color_condition),
    NUMERIC_OCR(R.string.advanced_value_numeric_ocr, UiR.drawable.ic_numbers),
    OCR(R.string.advanced_value_ocr, R.drawable.ic_text_condition),
    SCREEN(R.string.advanced_value_screen_conditions, R.drawable.ic_condition),
    NONE(R.string.advanced_value_none, R.drawable.ic_cancel),
    PRESERVED(R.string.advanced_value_expression, R.drawable.ic_write),
}

private data class ValueDraft(
    val kind: ValueKind,
    val text: String = "",
    val boolean: Boolean = false,
    val wait: Boolean = false,
    val timeout: PythonSourceValue = PythonSourceValue.IntegerLiteral(5),
    val threshold: Int? = null,
    val region: PythonSourceRegion? = null,
    val arguments: List<PythonSourceArgument> = emptyList(),
    val original: PythonSourceValue = PythonSourceValue.NoneLiteral,
    val screenCondition: PythonSourceImageCondition? = null,
) {
    fun toValue(): PythonSourceValue? {
        val detection = when (kind) {
            ValueKind.IMAGE -> text.takeIf(String::isNotBlank)?.let { PythonSourceValue.ImageCheck(it, threshold, region) }
            ValueKind.COLOR -> text.takeIf(String::isNotBlank)?.let { PythonSourceValue.ColorCheck(it, threshold, region) }
            ValueKind.NUMERIC_OCR -> text.takeIf(String::isNotBlank)?.let(PythonSourceValue::NumberCheck)
            ValueKind.OCR -> text.takeIf(String::isNotBlank)?.let { PythonSourceValue.TextCheck(it, threshold, region) }
            ValueKind.SCREEN -> screenCondition?.takeIf { it.advancedConditionIssue() == null }?.let(PythonSourceValue::ImagesCheck)
            ValueKind.FUNCTION -> text.takeIf { it.validValueIdentifier() }?.let { PythonSourceValue.FunctionCall(it, arguments) }
            else -> null
        }
        if (kind in setOf(ValueKind.IMAGE, ValueKind.COLOR, ValueKind.OCR, ValueKind.NUMERIC_OCR, ValueKind.SCREEN, ValueKind.FUNCTION)) {
            if (detection == null || (wait && !timeout.validLiteralTimeout())) return null
            if (!wait) return detection
            // A literal wait keeps its familiar shorthand. Variable-valued timeouts remain ordinary wait_for.
            val seconds = when (timeout) {
                is PythonSourceValue.IntegerLiteral -> timeout.value.toDouble()
                is PythonSourceValue.DecimalLiteral -> timeout.value
                else -> null
            }
            return if (seconds == null) PythonSourceValue.WaitValue(detection, timeout) else when (detection) {
                is PythonSourceValue.ImageCheck -> PythonSourceValue.ImageWait(text, seconds, threshold, region)
                is PythonSourceValue.ColorCheck -> PythonSourceValue.ColorWait(text, seconds, threshold, region)
                is PythonSourceValue.NumberCheck -> PythonSourceValue.NumberWait(text, seconds)
                is PythonSourceValue.TextCheck -> PythonSourceValue.TextWait(text, seconds, threshold, region)
                is PythonSourceValue.ImagesCheck -> PythonSourceValue.ImagesWait(detection.condition, seconds)
                else -> PythonSourceValue.WaitValue(detection, timeout)
            }
        }
        return when (kind) {
            ValueKind.NUMBER -> if (integerInput.matches(text.trim())) {
                // Python integers are arbitrary precision; this adapter currently carries Long.
                // Never silently change an oversized integer into an inexact floating value.
                text.trim().toLongOrNull()?.let(PythonSourceValue::IntegerLiteral)
            } else text.toDoubleOrNull()?.takeIf(Double::isFinite)?.let(PythonSourceValue::DecimalLiteral)
            ValueKind.TEXT -> PythonSourceValue.TextLiteral(text)
            ValueKind.BOOLEAN -> PythonSourceValue.BooleanLiteral(boolean)
            ValueKind.VARIABLE -> text.takeIf { it.validValueIdentifier() }?.let(PythonSourceValue::Reference)
            ValueKind.SETTING -> text.takeIf(String::isNotBlank)?.let(PythonSourceValue::Setting)
            ValueKind.FUNCTION -> text.takeIf { it.validValueIdentifier() }?.let { PythonSourceValue.FunctionCall(it, arguments) }
            ValueKind.NONE -> PythonSourceValue.NoneLiteral
            ValueKind.PRESERVED -> original
            else -> null
        }
    }
}

private val integerInput = Regex("[+-]?[0-9]+")

private fun ValueKind.defaultDraft() = ValueDraft(this, text = if (this == ValueKind.NUMBER) "0" else "")

private fun PythonSourceValue.toAdvancedValueDraft(): ValueDraft = when (this) {
    PythonSourceValue.NoneLiteral -> ValueDraft(ValueKind.NONE)
    is PythonSourceValue.IntegerLiteral -> ValueDraft(ValueKind.NUMBER, text = value.toString())
    is PythonSourceValue.DecimalLiteral -> ValueDraft(ValueKind.NUMBER, text = value.toString())
    is PythonSourceValue.TextLiteral -> ValueDraft(ValueKind.TEXT, text = value)
    is PythonSourceValue.BooleanLiteral -> ValueDraft(ValueKind.BOOLEAN, boolean = value)
    is PythonSourceValue.Reference -> ValueDraft(ValueKind.VARIABLE, text = name)
    is PythonSourceValue.Setting -> ValueDraft(ValueKind.SETTING, text = key)
    is PythonSourceValue.FunctionCall -> ValueDraft(ValueKind.FUNCTION, text = name, arguments = arguments)
    is PythonSourceValue.ImageCheck -> ValueDraft(ValueKind.IMAGE, text = targetId, threshold = threshold, region = region)
    is PythonSourceValue.ImageWait -> ValueDraft(ValueKind.IMAGE, text = targetId, wait = true,
        timeout = PythonSourceValue.DecimalLiteral(timeoutSeconds), threshold = threshold, region = region)
    is PythonSourceValue.ColorCheck -> ValueDraft(ValueKind.COLOR, text = targetId, threshold = threshold, region = region)
    is PythonSourceValue.ColorWait -> ValueDraft(ValueKind.COLOR, text = targetId, wait = true,
        timeout = PythonSourceValue.DecimalLiteral(timeoutSeconds), threshold = threshold, region = region)
    is PythonSourceValue.NumberCheck -> ValueDraft(ValueKind.NUMERIC_OCR, text = targetId)
    is PythonSourceValue.NumberWait -> ValueDraft(ValueKind.NUMERIC_OCR, text = targetId, wait = true,
        timeout = PythonSourceValue.DecimalLiteral(timeoutSeconds))
    is PythonSourceValue.TextCheck -> ValueDraft(ValueKind.OCR, text = targetId, threshold = minSimilarity, region = region)
    is PythonSourceValue.TextWait -> ValueDraft(ValueKind.OCR, text = targetId, wait = true,
        timeout = PythonSourceValue.DecimalLiteral(timeoutSeconds), threshold = minSimilarity, region = region)
    is PythonSourceValue.ImagesCheck -> ValueDraft(ValueKind.SCREEN, screenCondition = condition)
    is PythonSourceValue.ImagesWait -> ValueDraft(ValueKind.SCREEN, screenCondition = condition, wait = true,
        timeout = PythonSourceValue.DecimalLiteral(timeoutSeconds))
    is PythonSourceValue.WaitValue -> if (detection is PythonSourceValue.ImageCheck || detection is PythonSourceValue.ColorCheck ||
        detection is PythonSourceValue.TextCheck || detection is PythonSourceValue.NumberCheck || detection is PythonSourceValue.ImagesCheck ||
        detection is PythonSourceValue.FunctionCall) detection.toAdvancedValueDraft().copy(wait = true, timeout = timeout)
        else ValueDraft(ValueKind.PRESERVED, original = this)
    else -> ValueDraft(ValueKind.PRESERVED, original = this)
}

/** Dynamic timeouts are validated by the Python source/runtime contract, rather than guessed here. */
internal fun PythonSourceValue.validLiteralTimeout() = when (this) {
    is PythonSourceValue.IntegerLiteral -> value >= 0
    is PythonSourceValue.DecimalLiteral -> value.isFinite() && value >= 0
    else -> true
}

@Composable
private fun ValuePageScaffold(
    title: String,
    onDismiss: () -> Unit,
    busy: Boolean = false,
    canApply: Boolean = false,
    onApply: (() -> Unit)? = null,
    error: String? = null,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    content: @Composable () -> Unit,
) {
    BackHandler { if (!busy) onDismiss() }
    val currentDismiss by rememberUpdatedState(onDismiss)
    val currentBusy by rememberUpdatedState(busy)
    val currentRegister by rememberUpdatedState(registerBackHandler)
    DisposableEffect(Unit) {
        currentRegister { if (!currentBusy) currentDismiss() }
        onDispose { currentRegister(null) }
    }
    AdvancedEditorChildPanel(
        title = title,
        onBack = onDismiss,
        busy = busy,
        error = error,
        applyEnabled = canApply,
        onApply = onApply,
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            content()
        }
    }
}

@Composable
private fun ValueRow(
    title: String,
    summary: String? = null,
    @DrawableRes icon: Int,
    enabled: Boolean = true,
    groupPosition: EditorChoiceGroupPosition = EditorChoiceGroupPosition.Single,
    onClick: () -> Unit,
) {
    io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceCard(
        title = title, description = summary, icon = icon, enabled = enabled,
        groupPosition = groupPosition, onClick = onClick)

}

@Composable
internal fun AdvancedArgumentEditorScreen(
    title: String,
    initial: PythonSourceArgument,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    onApply: (PythonSourceArgument) -> Unit,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
    onOpenPython: () -> Unit,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    uiState: AdvancedFormDraftState? = null,
    busy: Boolean = false,
) {
    val retained = uiState ?: remember { AdvancedFormDraftState() }
    var name by retained.state("name") { initial.name.orEmpty() }
    var value by retained.state("value") { initial.value }
    var editingValue by retained.state("editingValue", tracksEdits = false) { false }
    if (editingValue) {
        AdvancedValueEditorScreen(stringResource(R.string.advanced_value_argument_value), value,
            imageTargets, colorTargets, textTargets, settings,
            onApply = { value = it; true }, onDismiss = { editingValue = false }, onOpenPython,
            busy = busy, registerBackHandler = registerBackHandler, uiState = retained.child("value"))
        return
    }
    val valid = name.isBlank() || name.validValueIdentifier()
    ValuePageScaffold(title, onDismiss, busy = busy, canApply = valid, onApply = {
        onApply(PythonSourceArgument(value, name.takeIf(String::isNotBlank)))
    }, registerBackHandler = registerBackHandler) {
        OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.advanced_value_argument_name)) },
            singleLine = true, enabled = !busy, isError = !valid, modifier = Modifier.fillMaxWidth().padding(16.dp))
        ValueRow(stringResource(R.string.advanced_value_argument_value),
            advancedValueSummary(value, imageTargets, colorTargets, textTargets, settings), R.drawable.ic_write, enabled = !busy) {
            retained.resetChild("value"); editingValue = true
        }
        onDelete?.let { delete -> TextButton(onClick = delete, enabled = !busy, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(stringResource(R.string.advanced_value_delete_argument), color = MaterialTheme.colorScheme.error)
        } }
    }
}

@Composable
private fun DetectionOptionsPage(
    initialThreshold: Int?,
    initialRegion: PythonSourceRegion?,
    textDetection: Boolean,
    onApply: (Int?, PythonSourceRegion?) -> Unit,
    onDismiss: () -> Unit,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    uiState: AdvancedFormDraftState? = null,
    busy: Boolean = false,
) {
    val retained = uiState ?: remember { AdvancedFormDraftState() }
    var threshold by retained.state("threshold") { initialThreshold?.toString().orEmpty() }
    var useRegion by retained.state("useRegion") { initialRegion != null }
    var left by retained.state("left") { initialRegion?.left?.toString().orEmpty() }
    var top by retained.state("top") { initialRegion?.top?.toString().orEmpty() }
    var right by retained.state("right") { initialRegion?.right?.toString().orEmpty() }
    var bottom by retained.state("bottom") { initialRegion?.bottom?.toString().orEmpty() }
    val allowedThresholds = if (textDetection) 80..95 else 1..20
    val thresholdValue = threshold.toIntOrNull()?.takeIf { it in allowedThresholds }
    val region = if (useRegion) {
        val bounds = listOf(left, top, right, bottom).map(String::toIntOrNull)
        if (bounds.all { it != null }) runCatching {
            PythonSourceRegion(bounds[0]!!, bounds[1]!!, bounds[2]!!, bounds[3]!!)
        }.getOrNull() else null
    } else null
    val valid = (threshold.isBlank() || thresholdValue != null) && (!useRegion || region != null)
    ValuePageScaffold(stringResource(R.string.advanced_value_options), onDismiss, busy = busy, canApply = valid,
        onApply = { onApply(thresholdValue, region) }, registerBackHandler = registerBackHandler) {
        OutlinedTextField(threshold, { threshold = it }, label = { Text(stringResource(
            if (textDetection) R.string.advanced_value_similarity else R.string.advanced_value_threshold)) },
            supportingText = { Text(stringResource(R.string.advanced_value_target_default_hint)) },
            singleLine = true, enabled = !busy, isError = threshold.isNotBlank() && thresholdValue == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth().padding(16.dp))
        Column(Modifier.selectableGroup()) { EditorChoiceGroup(listOf(false, true)) { regionSelected ->
            ListItem(colors = ListItemDefaults.colors(containerColor = Color.Transparent), headlineContent = { Text(stringResource(if (regionSelected) R.string.advanced_value_region
                else R.string.advanced_value_use_target_region)) }, leadingContent = {
                RadioButton(useRegion == regionSelected, null, enabled = !busy)
            }, modifier = Modifier.selectable(selected = useRegion == regionSelected, enabled = !busy, role = Role.RadioButton,
                onClick = { useRegion = regionSelected }))
        } }
        if (useRegion) Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RegionField(left, { left = it }, R.string.advanced_value_left, Modifier.weight(1f), enabled = !busy)
                RegionField(top, { top = it }, R.string.advanced_value_top, Modifier.weight(1f), enabled = !busy)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RegionField(right, { right = it }, R.string.advanced_value_right, Modifier.weight(1f), enabled = !busy)
                RegionField(bottom, { bottom = it }, R.string.advanced_value_bottom, Modifier.weight(1f), enabled = !busy)
            }
        }
        if (!valid) Text(stringResource(if (textDetection) R.string.advanced_value_invalid_text_options
            else R.string.advanced_value_invalid_options), color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp))
    }
}

@Composable
private fun RegionField(value: String, onChange: (String) -> Unit, @StringRes label: Int, modifier: Modifier, enabled: Boolean = true) {
    OutlinedTextField(value, onChange, label = { Text(stringResource(label)) }, singleLine = true, enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = modifier)
}

/** A convenience check only. Source validation remains authoritative for identifiers and keywords. */
internal fun String.validValueIdentifier(): Boolean {
    val normalized = Normalizer.normalize(this, Normalizer.Form.NFKC)
    if (normalized.isEmpty() || normalized == "macro" || normalized in valuePythonKeywords) return false
    val points = normalized.codePoints().toArray()
    fun starts(point: Int) = point == '_'.code || Character.isUnicodeIdentifierStart(point) ||
        point in setOf(0x2118, 0x212E, 0x309B, 0x309C)
    fun continues(point: Int) = starts(point) ||
        (Character.isUnicodeIdentifierPart(point) && !Character.isIdentifierIgnorable(point)) ||
        point == 0x00B7 || point == 0x0387 || point in 0x1369..0x1371 || point == 0x19DA
    return starts(points.first()) && points.drop(1).all(::continues)
}

private val valuePythonKeywords = setOf("False", "None", "True", "and", "as", "assert", "async", "await", "break",
    "class", "continue", "def", "del", "elif", "else", "except", "finally", "for", "from", "global", "if", "import",
    "in", "is", "lambda", "nonlocal", "not", "or", "pass", "raise", "return", "try", "while", "with", "yield")
