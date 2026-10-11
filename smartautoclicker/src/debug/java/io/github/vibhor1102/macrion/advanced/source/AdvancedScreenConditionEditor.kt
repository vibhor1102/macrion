/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceGroup
import io.github.vibhor1102.macrion.core.ui.compose.EditorGroupedItem
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** A shared-frame condition is a working draft until the containing form applies it. */
@Composable
internal fun AdvancedScreenConditionEditorScreen(
    initialCondition: PythonSourceImageCondition?,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    onApply: (PythonSourceImageCondition) -> Boolean,
    onDismiss: () -> Unit,
    onOpenPython: () -> Unit,
    busy: Boolean = false,
    error: String? = null,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    uiState: AdvancedFormDraftState? = null,
    reservedAliases: Set<String> = emptySet(),
    canApplyCondition: (PythonSourceImageCondition) -> Boolean = { true },
) = AdvancedScreenConditionForm(
    initialCondition, imageTargets, colorTargets, textTargets, settings,
    onApply, onDismiss, onOpenPython, busy, error, registerBackHandler, uiState,
    reservedAliases, canApplyCondition, onDelete = null,
)

@Composable
private fun AdvancedScreenConditionForm(
    initialCondition: PythonSourceImageCondition?,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    settings: List<Pair<String, String>>,
    onApply: (PythonSourceImageCondition) -> Boolean,
    onDismiss: () -> Unit,
    onOpenPython: () -> Unit,
    busy: Boolean,
    error: String?,
    registerBackHandler: ((() -> Unit)?) -> Unit,
    uiState: AdvancedFormDraftState?,
    reservedAliases: Set<String>,
    canApplyCondition: (PythonSourceImageCondition) -> Boolean,
    onDelete: (() -> Unit)?,
) {
    val retained = uiState ?: remember(initialCondition) { AdvancedFormDraftState() }
    var draft by retained.state<PythonSourceImageCondition?>("condition") { initialCondition }
    var choosingKind by retained.state("choosingKind", tracksEdits = false) { false }
    var editingLeaf by retained.state("editingLeaf", tracksEdits = false) { false }
    var childIndex by retained.state<Int?>("childIndex", tracksEdits = false) { null }
    var newNotChild by retained.state("newNotChild", tracksEdits = false) { false }
    var rejectedChange by retained.state("rejectedChange", tracksEdits = false) { false }
    val condition = draft

    fun accepts(candidate: PythonSourceImageCondition): Boolean =
        candidate.advancedConditionIssue() == null &&
            candidate.advancedConditionAliases().none { it in reservedAliases } &&
            canApplyCondition(candidate)

    if (editingLeaf && condition != null) {
        val leafValue = condition.advancedConditionLeafValue()
        if (leafValue != null) {
            AdvancedValueEditorScreen(
                title = stringResource(R.string.advanced_screen_condition_target),
                initialValue = leafValue,
                imageTargets, colorTargets, textTargets, settings,
                onApply = { value ->
                    val alias = condition.advancedConditionAliases().single()
                    val candidate = advancedConditionFromValue(alias, value)
                    if (candidate != null && accepts(candidate)) {
                        draft = candidate
                        rejectedChange = false
                        true
                    } else {
                        rejectedChange = true
                        false
                    }
                },
                onDismiss = { editingLeaf = false; rejectedChange = false },
                onOpenPython = onOpenPython,
                busy = busy,
                error = error ?: if (rejectedChange)
                    stringResource(R.string.advanced_screen_condition_parent_limit) else null,
                registerBackHandler = registerBackHandler,
                uiState = retained.child("leaf"),
                purpose = AdvancedValueEditorPurpose.SCREEN_LEAF,
            )
            return
        }
    }

    childIndex?.let { index ->
        if (condition != null) {
            val children = condition.advancedConditionChildren()
            val existingChild = children.getOrNull(index).takeUnless { newNotChild }
            val siblingAliases = children.filterIndexed { i, _ -> i != index }
                .flatMap { it.advancedConditionAliases() }.toSet()
            fun compose(child: PythonSourceImageCondition): PythonSourceImageCondition =
                condition.withAdvancedChild(index, child)
            key(index) {
                AdvancedScreenConditionForm(
                    initialCondition = existingChild,
                    imageTargets, colorTargets, textTargets, settings,
                    onApply = { child ->
                        val candidate = compose(child)
                        if (accepts(candidate)) {
                            draft = candidate
                            newNotChild = false
                            rejectedChange = false
                            true
                        } else {
                            rejectedChange = true
                            false
                        }
                    },
                    onDismiss = {
                        if (newNotChild) draft = null
                        newNotChild = false
                        childIndex = null
                        rejectedChange = false
                    },
                    onOpenPython = onOpenPython,
                    busy = busy,
                    error = error ?: if (rejectedChange)
                        stringResource(R.string.advanced_screen_condition_parent_limit) else null,
                    registerBackHandler = registerBackHandler,
                    uiState = retained.child("child"),
                    reservedAliases = reservedAliases + siblingAliases,
                    canApplyCondition = { child -> accepts(compose(child)) },
                    onDelete = if (existingChild != null && condition !is PythonSourceImageCondition.Not) ({
                        draft = condition.withAdvancedChildren(children.filterIndexed { i, _ -> i != index })
                        childIndex = null
                        rejectedChange = false
                    }) else null,
                )
            }
            return
        }
    }

    if (condition == null || choosingKind) {
        val kinds = if (condition != null && condition.advancedConditionLeafValue() == null)
            listOf(AdvancedScreenConditionKind.ALL, AdvancedScreenConditionKind.ANY, AdvancedScreenConditionKind.NOT)
        else AdvancedScreenConditionKind.entries
        AdvancedScreenConditionPanel(
            title = stringResource(R.string.advanced_screen_condition_type),
            onDismiss = { if (condition == null) onDismiss() else choosingKind = false },
            busy = busy,
            error = error,
            registerBackHandler = registerBackHandler,
        ) {
            Column(Modifier.selectableGroup()) {
                EditorChoiceGroup(kinds) { kind ->
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = { Text(stringResource(kind.conditionLabel())) },
                        leadingContent = { Icon(painterResource(kind.conditionIcon()), null) },
                        trailingContent = if (condition?.advancedConditionKind() == kind)
                            ({ Icon(painterResource(UiR.drawable.ic_check), null) }) else null,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                            selected = condition?.advancedConditionKind() == kind,
                            enabled = !busy,
                            role = Role.RadioButton,
                            onClick = {
                                draft = condition.toAdvancedKind(kind, reservedAliases)
                                choosingKind = false
                                rejectedChange = false
                                if (condition == null && kind == AdvancedScreenConditionKind.NOT) {
                                    retained.resetChild("child")
                                    newNotChild = true
                                    childIndex = 0
                                } else if (draft?.advancedConditionLeafValue() != null &&
                                    condition?.advancedConditionKind() != kind) {
                                    retained.resetChild("leaf")
                                    editingLeaf = true
                                }
                            },
                        ),
                    )
                }
            }
        }
        return
    }

    val issue = condition.advancedConditionIssue()
    val aliasConflict = condition.advancedConditionAliases().any { it in reservedAliases }
    val valid = issue == null && !aliasConflict && canApplyCondition(condition)
    val validationError = when {
        issue != null -> stringResource(issue.conditionMessage())
        aliasConflict -> stringResource(R.string.advanced_screen_condition_duplicate)
        !valid || rejectedChange -> stringResource(R.string.advanced_screen_condition_parent_limit)
        else -> null
    }
    AdvancedScreenConditionPanel(
        title = stringResource(R.string.advanced_screen_condition_title),
        onDismiss = onDismiss,
        busy = busy,
        error = error ?: validationError,
        registerBackHandler = registerBackHandler,
        onApply = { if (valid && onApply(condition)) onDismiss() else rejectedChange = true },
        applyEnabled = valid,
        onDelete = onDelete,
    ) {
        AdvancedStepValueRow(
            label = stringResource(R.string.advanced_screen_condition_type),
            summary = stringResource(condition.advancedConditionKind().conditionLabel()),
            enabled = !busy,
            onClick = { choosingKind = true },
        )
        HorizontalDivider()
        if (condition.advancedConditionLeafValue() != null) {
            AdvancedScreenConditionRow(
                label = advancedScreenConditionSummary(condition, imageTargets, colorTargets, textTargets),
                icon = condition.advancedConditionKind().conditionIcon(),
                enabled = !busy,
                onClick = { retained.resetChild("leaf"); editingLeaf = true },
            )
        } else {
            val children = condition.advancedConditionChildren()
            EditorChoiceGroup(children.indices.toList() + if (condition is PythonSourceImageCondition.Not) emptyList() else listOf(children.size)) { index ->
                val child = children.getOrNull(index)
                if (child != null) AdvancedScreenConditionRow(
                    label = advancedScreenConditionSummary(child, imageTargets, colorTargets, textTargets),
                    icon = child.advancedConditionKind().conditionIcon(),
                    enabled = !busy,
                    onClick = { retained.resetChild("child"); childIndex = index },
                )
                else AdvancedScreenConditionRow(
                    label = stringResource(R.string.advanced_screen_condition_add),
                    icon = UiR.drawable.ic_add,
                    enabled = !busy,
                    onClick = {
                        retained.resetChild("child")
                        childIndex = condition.advancedConditionChildren().size
                    },
                )
            }
        }
    }
}

/** Short labels let the parent list expose the structure without exposing generated result names. */
@Composable
internal fun advancedScreenConditionSummary(
    condition: PythonSourceImageCondition,
    imageTargets: List<Pair<String, String>> = emptyList(),
    colorTargets: List<Pair<String, String>> = emptyList(),
    textTargets: List<Pair<String, String>> = emptyList(),
): String = when (condition) {
    is PythonSourceImageCondition.All, is PythonSourceImageCondition.Any -> stringResource(
        R.string.advanced_screen_condition_group_summary,
        stringResource(condition.advancedConditionKind().conditionLabel()),
        condition.advancedConditionChildren().size,
    )
    is PythonSourceImageCondition.Not -> stringResource(R.string.advanced_screen_condition_not_summary,
        advancedScreenConditionSummary(condition.child, imageTargets, colorTargets, textTargets))
    else -> {
        val targetId = when (condition) {
            is PythonSourceImageCondition.Image -> condition.targetId
            is PythonSourceImageCondition.Color -> condition.targetId
            is PythonSourceImageCondition.Text -> condition.targetId
            is PythonSourceImageCondition.Number -> condition.targetId
            else -> error("Expected a screen condition leaf")
        }
        val targets = when (condition) {
            is PythonSourceImageCondition.Image -> imageTargets
            is PythonSourceImageCondition.Color -> colorTargets
            is PythonSourceImageCondition.Number -> LocalAdvancedResourceDraft.current?.read()?.numberTargets.orEmpty().map { it.id to it.name }
            else -> textTargets
        }
        val target = targets.firstOrNull { it.first == targetId }?.second
            ?: stringResource(if (targetId.isEmpty()) R.string.advanced_screen_condition_choose_target
                else R.string.advanced_screen_condition_missing_target)
        stringResource(R.string.advanced_screen_condition_leaf_summary,
            stringResource(condition.advancedConditionKind().conditionLabel()), target)
    }
}

@Composable
private fun AdvancedScreenConditionPanel(
    title: String,
    onDismiss: () -> Unit,
    busy: Boolean,
    error: String?,
    registerBackHandler: ((() -> Unit)?) -> Unit,
    onApply: (() -> Unit)? = null,
    applyEnabled: Boolean = true,
    onDelete: (() -> Unit)? = null,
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
        title, onDismiss, busy, error, applyEnabled, onApply, onDelete,
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) { content() }
    }
}

@Composable
private fun AdvancedScreenConditionRow(
    label: String,
    @DrawableRes icon: Int,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    EditorGroupedItem {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            headlineContent = { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            leadingContent = { Icon(painterResource(icon), null) },
            trailingContent = { Icon(painterResource(UiR.drawable.ic_chevron_right), null) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, onClick = onClick),
        )
    }
}

private fun PythonSourceImageCondition.withAdvancedChild(
    index: Int,
    child: PythonSourceImageCondition,
): PythonSourceImageCondition = withAdvancedChildren(advancedConditionChildren().toMutableList().apply {
    if (index < size) set(index, child) else add(child)
})

private fun PythonSourceImageCondition.withAdvancedChildren(
    children: List<PythonSourceImageCondition>,
): PythonSourceImageCondition = when (this) {
    is PythonSourceImageCondition.All -> copy(children = children)
    is PythonSourceImageCondition.Any -> copy(children = children)
    is PythonSourceImageCondition.Not -> copy(child = children.single())
    else -> this
}

private fun PythonSourceImageCondition?.toAdvancedKind(
    kind: AdvancedScreenConditionKind,
    reservedAliases: Set<String>,
): PythonSourceImageCondition {
    if (this != null && advancedConditionKind() == kind) return this
    val children = when (this) {
        is PythonSourceImageCondition.All, is PythonSourceImageCondition.Any -> advancedConditionChildren()
        is PythonSourceImageCondition.Not -> listOf(child)
        null -> emptyList()
        else -> listOf(this)
    }
    val alias = this?.takeIf { it.advancedConditionLeafValue() != null }
        ?.advancedConditionAliases()?.single()
        ?: nextAdvancedConditionAlias(reservedAliases + (this?.advancedConditionAliases() ?: emptySet()))
    val region = when (this) {
        is PythonSourceImageCondition.Image -> region
        is PythonSourceImageCondition.Color -> region
        is PythonSourceImageCondition.Text -> region
        else -> null
    }
    val threshold = when (this) {
        is PythonSourceImageCondition.Image -> threshold
        is PythonSourceImageCondition.Color -> threshold
        else -> null
    }
    return when (kind) {
        AdvancedScreenConditionKind.IMAGE -> PythonSourceImageCondition.Image(alias, "", threshold, region)
        AdvancedScreenConditionKind.COLOR -> PythonSourceImageCondition.Color(alias, "", threshold, region)
        AdvancedScreenConditionKind.NUMBER -> PythonSourceImageCondition.Number(alias, "")
        AdvancedScreenConditionKind.TEXT -> PythonSourceImageCondition.Text(alias, "",
            (this as? PythonSourceImageCondition.Text)?.minSimilarity, region)
        AdvancedScreenConditionKind.ALL -> PythonSourceImageCondition.All(children)
        AdvancedScreenConditionKind.ANY -> PythonSourceImageCondition.Any(children)
        AdvancedScreenConditionKind.NOT -> PythonSourceImageCondition.Not(this ?: PythonSourceImageCondition.All(emptyList()))
    }
}

@StringRes
private fun AdvancedScreenConditionKind.conditionLabel(): Int = when (this) {
    AdvancedScreenConditionKind.IMAGE -> R.string.advanced_screen_condition_image
    AdvancedScreenConditionKind.COLOR -> R.string.advanced_screen_condition_color
    AdvancedScreenConditionKind.TEXT -> R.string.advanced_screen_condition_text
    AdvancedScreenConditionKind.NUMBER -> R.string.advanced_value_numeric_ocr
    AdvancedScreenConditionKind.ALL -> R.string.advanced_screen_condition_all
    AdvancedScreenConditionKind.ANY -> R.string.advanced_screen_condition_any
    AdvancedScreenConditionKind.NOT -> R.string.advanced_screen_condition_not
}

@DrawableRes
private fun AdvancedScreenConditionKind.conditionIcon(): Int = when (this) {
    AdvancedScreenConditionKind.IMAGE -> UiR.drawable.ic_image_condition
    AdvancedScreenConditionKind.COLOR -> UiR.drawable.ic_color_condition
    AdvancedScreenConditionKind.TEXT -> UiR.drawable.ic_text_condition
    AdvancedScreenConditionKind.NUMBER -> UiR.drawable.ic_numbers
    AdvancedScreenConditionKind.ALL, AdvancedScreenConditionKind.ANY -> UiR.drawable.ic_condition
    AdvancedScreenConditionKind.NOT -> UiR.drawable.ic_cancel
}

@StringRes
private fun AdvancedScreenConditionIssue.conditionMessage(): Int = when (this) {
    AdvancedScreenConditionIssue.EMPTY_GROUP -> R.string.advanced_screen_condition_empty
    AdvancedScreenConditionIssue.INVALID_TARGET -> R.string.advanced_screen_condition_choose_target
    AdvancedScreenConditionIssue.DUPLICATE_ALIAS -> R.string.advanced_screen_condition_duplicate
    AdvancedScreenConditionIssue.TOO_DEEP, AdvancedScreenConditionIssue.TOO_LARGE -> R.string.advanced_screen_condition_parent_limit
    AdvancedScreenConditionIssue.INVALID_OPTIONS -> R.string.advanced_screen_condition_invalid_options
}
