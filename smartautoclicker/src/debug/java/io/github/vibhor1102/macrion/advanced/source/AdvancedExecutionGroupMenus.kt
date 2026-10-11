/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceGroup
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Selection only updates the parent's working draft; its Apply publishes the change. */
@Composable
internal fun AdvancedExecutionPolicyScreen(
    current: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    error: String? = null,
    busy: Boolean = false,
) {
    AdvancedExecutionSelectionPanel(
        title = stringResource(R.string.advanced_execution_policy_title),
        busy = busy,
        onDismiss = onDismiss,
        registerBackHandler = registerBackHandler,
        error = error,
    ) {
        EditorChoiceGroup(AdvancedExecutionPolicy.entries) { policy ->
            AdvancedExecutionSelectionRow(
                label = stringResource(policy.label),
                icon = policy.icon,
                selected = current == policy.value,
                enabled = enabled && !busy,
                onSelect = { onSelect(policy.value) },
            )
        }
    }
}

/** The caller supplies only matches that the analyzer makes available at this insertion point. */
@Composable
internal fun AdvancedFreshMatchScreen(
    results: List<PythonSourceImageResult>,
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
    currentBinding: String?,
    currentAlias: String?,
    enabled: Boolean,
    onSelect: (PythonSourceImageResult) -> Unit,
    onDismiss: () -> Unit,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    error: String? = null,
    busy: Boolean = false,
) {
    val names = results.map { it.targetName(imageTargets, colorTargets, textTargets) }
    val repeatedNames = names.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    AdvancedExecutionSelectionPanel(
        title = stringResource(R.string.advanced_fresh_match_title),
        busy = busy,
        onDismiss = onDismiss,
        registerBackHandler = registerBackHandler,
        error = error,
    ) {
        if (results.isEmpty()) {
            Text(stringResource(R.string.advanced_fresh_match_empty), Modifier.padding(16.dp))
        }
        EditorChoiceGroup(results.indices.toList()) { index ->
            val result = results[index]
            AdvancedExecutionSelectionRow(
                label = names[index],
                supporting = if (names[index] in repeatedNames) result.groupDescription() else null,
                icon = when {
                    imageTargets.any { it.first == result.targetId } -> UiR.drawable.ic_image_condition
                    colorTargets.any { it.first == result.targetId } -> UiR.drawable.ic_color_condition
                    textTargets.any { it.first == result.targetId } -> UiR.drawable.ic_text_condition
                    else -> UiR.drawable.ic_condition
                },
                selected = result.binding == currentBinding && result.alias == currentAlias,
                enabled = enabled && !busy,
                onSelect = { onSelect(result) },
            )
        }
    }
}

@Composable
internal fun advancedExecutionPolicyLabel(policy: String): String =
    AdvancedExecutionPolicy.entries.firstOrNull { it.value == policy }?.let { stringResource(it.label) } ?: policy

/** Short enough for the parent detail row; the picker disambiguates duplicate target names. */
@Composable
internal fun advancedFreshMatchSummary(
    result: PythonSourceImageResult?,
    imageTargets: List<Pair<String, String>> = emptyList(),
    colorTargets: List<Pair<String, String>> = emptyList(),
    textTargets: List<Pair<String, String>> = emptyList(),
): String = result?.targetName(imageTargets, colorTargets, textTargets)
    ?: stringResource(R.string.advanced_fresh_match_choose)

private enum class AdvancedExecutionPolicy(
    val value: String,
    @StringRes val label: Int,
    @DrawableRes val icon: Int,
) {
    WAIT("wait", R.string.advanced_execution_policy_wait, UiR.drawable.ic_wait),
    CANCEL("cancel", R.string.advanced_execution_policy_cancel, UiR.drawable.ic_stop),
    CONCURRENT("concurrent", R.string.advanced_execution_policy_concurrent, UiR.drawable.ic_toggle_event),
}

private fun PythonSourceImageResult.targetName(
    imageTargets: List<Pair<String, String>>,
    colorTargets: List<Pair<String, String>>,
    textTargets: List<Pair<String, String>>,
): String = (imageTargets + colorTargets + textTargets)
    .filter { it.first == targetId }.map { it.second }.distinct().singleOrNull() ?: targetId

private fun PythonSourceImageResult.groupDescription(): String =
    (label?.takeIf { it.isNotBlank() } ?: binding).let { group ->
        alias?.takeIf { it.isNotBlank() }?.let { "$group · $it" } ?: group
    }

@Composable
private fun AdvancedExecutionSelectionPanel(
    title: String,
    busy: Boolean,
    onDismiss: () -> Unit,
    registerBackHandler: ((() -> Unit)?) -> Unit,
    error: String?,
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
    AdvancedEditorChildPanel(title = title, onBack = onDismiss, busy = busy, error = error) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup()) { content() }
    }
}

@Composable
private fun AdvancedExecutionSelectionRow(
    label: String,
    @DrawableRes icon: Int,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    supporting: String? = null,
) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(label) },
        supportingContent = supporting?.let { { Text(it) } },
        leadingContent = { Icon(painterResource(icon), contentDescription = null) },
        trailingContent = if (selected) ({ Icon(painterResource(UiR.drawable.ic_check), contentDescription = null) }) else null,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect),
    )
}
