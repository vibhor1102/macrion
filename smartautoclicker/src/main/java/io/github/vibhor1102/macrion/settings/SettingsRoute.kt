/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.BuildConfig
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.common.quality.ui.AccessibilityTroubleshootingDialog
import io.github.vibhor1102.macrion.core.settings.domain.model.ToolbarAutoHideSettings
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme

@Composable
internal fun SettingsRoute(
    viewModel: SettingsViewModel,
    onNavigateBack: () -> Unit,
    onShowCrashReports: () -> Unit,
    onOpenGithub: () -> Unit,
    onJoinDiscord: () -> Unit,
    onReportBug: () -> Unit,
    failedUrl: String?,
    onDismissLinkError: () -> Unit,
) {
    val isScenarioFiltersEnabled by viewModel.isScenarioFiltersUiEnabled.collectAsStateWithLifecycle(false)
    val isScenarioSwitcherEnabled by viewModel.isScenarioSwitcherEnabled.collectAsStateWithLifecycle(false)
    val isHomeButtonEnabled by viewModel.isHomeButtonEnabled.collectAsStateWithLifecycle(false)
    val isStopConfirmationEnabled by viewModel.isStopConfirmationEnabled.collectAsStateWithLifecycle(false)
    val isLegacyNotificationUiEnabled by viewModel.isLegacyNotificationUiEnabled.collectAsStateWithLifecycle(false)
    val isEntireScreenCaptureForced by viewModel.isEntireScreenCaptureForced.collectAsStateWithLifecycle(false)
    val isInputWorkaroundEnabled by viewModel.isInputWorkaroundEnabled.collectAsStateWithLifecycle(false)
    val shouldShowEntireScreenCapture by viewModel.shouldShowEntireScreenCapture.collectAsStateWithLifecycle(false)
    val shouldShowInputBlockWorkaround by viewModel.shouldShowInputBlockWorkaround.collectAsStateWithLifecycle(false)
    val toolbarScalePercent by viewModel.toolbarScalePercent.collectAsStateWithLifecycle(100)
    val toolbarAutoHide by viewModel.toolbarAutoHideSettings.collectAsStateWithLifecycle(ToolbarAutoHideSettings())
    val allowPreviewHandleEditing by viewModel.allowPreviewHandleEditing.collectAsStateWithLifecycle(true)
    val areAdvancedSettingsEnabled by viewModel.areAdvancedSettingsEnabled.collectAsStateWithLifecycle(false)
    val showOverlaysOnLockScreen by viewModel.showOverlaysOnLockScreen.collectAsStateWithLifecycle(false)
    val hasSeenAdvancedWarning by viewModel.hasSeenAdvancedWarning.collectAsStateWithLifecycle(false)
    val maxToleratedDifference by viewModel.maxToleratedDifference.collectAsStateWithLifecycle(20)

    var displayedMaxDifference by remember { mutableIntStateOf(maxToleratedDifference) }
    LaunchedEffect(maxToleratedDifference, areAdvancedSettingsEnabled) {
        if (areAdvancedSettingsEnabled) {
            displayedMaxDifference = maxToleratedDifference
        }
    }

    val screenshotRateLimit by viewModel.screenshotRateLimitPerMinute.collectAsStateWithLifecycle(10)
    var displayedScreenshotRateLimit by remember { mutableIntStateOf(screenshotRateLimit) }
    LaunchedEffect(screenshotRateLimit, areAdvancedSettingsEnabled) {
        if (areAdvancedSettingsEnabled) {
            displayedScreenshotRateLimit = screenshotRateLimit
        }
    }

    var showTroubleshooting by rememberSaveable { mutableStateOf(false) }
    var showToolbarSizeDialog by rememberSaveable { mutableStateOf(false) }
    var showToolbarAutoHideDelayDialog by rememberSaveable { mutableStateOf(false) }
    var showAdvancedNoticeDialog by rememberSaveable { mutableStateOf(false) }
    var showMaxDifferenceDialog by rememberSaveable { mutableStateOf(false) }
    var showScreenshotRateLimitDialog by rememberSaveable { mutableStateOf(false) }

    val context = LocalContext.current
    val onCopyVersion = {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Macrion version", BuildConfig.VERSION_NAME))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, R.string.version_copied_to_clipboard, Toast.LENGTH_SHORT).show()
        }
    }
    val installationSource = remember { detectInstallationSource(context) }
    val aboutSection = SettingsSection(
        R.string.settings_section_about,
        listOf(
            SettingsItem.Info(
                title = R.string.settings_version_title,
                value = BuildConfig.VERSION_NAME,
                showCopyIcon = true,
                onClick = onCopyVersion,
            ),
            SettingsItem.Info(
                title = R.string.settings_install_source_title,
                value = installationSource.getLabel(context),
            ),
        ),
    )

    MacrionTheme {
        SettingsScreen(
            sections = buildList {
                add(
                    SettingsSection(
                        R.string.settings_section_scenario_list,
                        listOf(SettingsItem.Switch(R.string.field_show_scenario_filters_ui_title, R.string.field_show_scenario_filters_ui_desc, isScenarioFiltersEnabled, viewModel::toggleScenarioFiltersUi)),
                    ),
                )
                add(
                    SettingsSection(
                        R.string.settings_section_scenario_editing,
                        listOf(
                            SettingsItem.Switch(
                                title = R.string.settings_preview_handle_editing_title,
                                description = R.string.settings_preview_handle_editing_desc,
                                checked = allowPreviewHandleEditing,
                                onClick = viewModel::togglePreviewHandleEditing,
                            ),
                        ),
                    ),
                )
                val autoHideDelayLabel = formatAutoHideDelay(toolbarAutoHide.delaySeconds)
                add(
                    SettingsSection(
                        R.string.settings_section_overlay,
                        listOf(
                            SettingsItem.Action(
                                title = R.string.settings_toolbar_size_title,
                                value = "$toolbarScalePercent%",
                                onClick = { showToolbarSizeDialog = true },
                            ),
                            SettingsItem.Switch(
                                title = R.string.settings_toolbar_auto_hide_title,
                                description = R.string.settings_toolbar_auto_hide_desc,
                                checked = toolbarAutoHide.enabled,
                                childItem = SettingsItem.Action(
                                    title = R.string.settings_toolbar_auto_hide_delay_title,
                                    value = autoHideDelayLabel,
                                    onClick = { showToolbarAutoHideDelayDialog = true },
                                ),
                                isChildVisible = toolbarAutoHide.enabled,
                                onClick = viewModel::toggleToolbarAutoHide,
                            ),
                            SettingsItem.Switch(R.string.field_scenario_switcher_title, R.string.field_scenario_switcher_desc, isScenarioSwitcherEnabled, viewModel::toggleScenarioSwitcher),
                            SettingsItem.Switch(R.string.field_home_button_title, R.string.field_home_button_desc, isHomeButtonEnabled, viewModel::toggleHomeButton),
                            SettingsItem.Switch(R.string.field_stop_confirmation_title, R.string.field_stop_confirmation_desc, isStopConfirmationEnabled, viewModel::toggleStopConfirmation),
                        ),
                    ),
                )
                add(
                    SettingsSection(
                        R.string.settings_section_compatibility,
                        listOf(
                            SettingsItem.Switch(R.string.field_legacy_notification_ui_title, R.string.field_legacy_notification_ui_desc, isLegacyNotificationUiEnabled, viewModel::toggleLegacyNotificationUi),
                        ),
                    ),
                )
                buildList {
                    if (shouldShowEntireScreenCapture) add(SettingsItem.Switch(R.string.field_force_entire_screen_title, R.string.field_force_entire_screen_desc, isEntireScreenCaptureForced, viewModel::toggleForceEntireScreenCapture))
                    if (shouldShowInputBlockWorkaround) add(SettingsItem.Switch(R.string.field_input_block_workaround_title, R.string.field_input_block_workaround_desc, isInputWorkaroundEnabled, viewModel::toggleInputBlockWorkaround))
                }.takeIf { it.isNotEmpty() }?.let { add(SettingsSection(R.string.settings_section_device_compatibility, it)) }
                add(
                    SettingsSection(
                        R.string.settings_section_help,
                        listOf(
                            SettingsItem.Action(R.string.field_troubleshooting) { showTroubleshooting = true },
                            SettingsItem.Action(R.string.crash_reports_title, onShowCrashReports),
                        ),
                    ),
                )
                val maxDiffLabel = if (displayedMaxDifference == 20) {
                    stringResource(R.string.settings_max_difference_item_default, 20)
                } else {
                    stringResource(R.string.settings_max_difference_item, displayedMaxDifference)
                }
                val screenshotRateLimitLabel = formatScreenshotRateLimit(displayedScreenshotRateLimit)
                add(
                    SettingsSection(
                        R.string.settings_section_advanced,
                        listOf(
                            SettingsItem.Switch(
                                title = R.string.settings_enable_advanced_title,
                                description = R.string.settings_enable_advanced_desc,
                                checked = areAdvancedSettingsEnabled,
                                childItems = listOf(
                                    SettingsItem.Switch(
                                        title = R.string.settings_lock_screen_overlays_title,
                                        description = R.string.settings_lock_screen_overlays_desc,
                                        checked = showOverlaysOnLockScreen,
                                        onClick = { viewModel.setShowOverlaysOnLockScreen(!showOverlaysOnLockScreen) },
                                    ),
                                    SettingsItem.Action(
                                        title = R.string.settings_max_difference_title,
                                        value = maxDiffLabel,
                                        onClick = { showMaxDifferenceDialog = true },
                                    ),
                                    SettingsItem.Action(
                                        title = R.string.settings_screenshot_rate_limit_title,
                                        value = screenshotRateLimitLabel,
                                        onClick = { showScreenshotRateLimitDialog = true },
                                    ),
                                ),
                                isChildVisible = areAdvancedSettingsEnabled,
                                onClick = {
                                    if (!areAdvancedSettingsEnabled) {
                                        if (!hasSeenAdvancedWarning) {
                                            showAdvancedNoticeDialog = true
                                        } else {
                                            viewModel.enableAdvancedSettings()
                                        }
                                    } else {
                                        viewModel.disableAdvancedSettingsAndRestoreDefaults()
                                        Toast.makeText(context, R.string.toast_advanced_settings_restored_defaults, Toast.LENGTH_SHORT).show()
                                    }
                                },
                            ),
                        ),
                    ),
                )
            },
            aboutSection = aboutSection,
            onNavigateBack = onNavigateBack,
            onOpenGithub = onOpenGithub,
            onJoinDiscord = onJoinDiscord,
            onReportBug = onReportBug,
        )

        if (failedUrl != null) {
            AlertDialog(
                onDismissRequest = onDismissLinkError,
                title = { Text(stringResource(R.string.settings_link_error_title)) },
                text = { Text(stringResource(R.string.settings_link_error_message)) },
                confirmButton = {
                    TextButton(onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Macrion link", failedUrl))
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                            Toast.makeText(context, R.string.settings_link_copied, Toast.LENGTH_SHORT).show()
                        }
                        onDismissLinkError()
                    }) {
                        Text(stringResource(R.string.settings_copy_link))
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismissLinkError) {
                        Text(stringResource(R.string.menu_item_title_cancel))
                    }
                },
            )
        }

        if (showTroubleshooting) {
            AccessibilityTroubleshootingDialog(
                onDismiss = { showTroubleshooting = false },
            )
        }

        if (showToolbarSizeDialog) {
            ToolbarSizeDialog(
                currentPercent = toolbarScalePercent,
                onDismiss = { showToolbarSizeDialog = false },
                onConfirm = { percent ->
                    viewModel.setToolbarScalePercent(percent)
                    showToolbarSizeDialog = false
                },
            )
        }

        if (showToolbarAutoHideDelayDialog) {
            ToolbarAutoHideDelayDialog(
                currentDelaySeconds = toolbarAutoHide.delaySeconds,
                isAutoHideEnabled = toolbarAutoHide.enabled,
                onDismiss = { showToolbarAutoHideDelayDialog = false },
                onConfirm = { seconds ->
                    viewModel.configureToolbarAutoHide(seconds.takeUnless { it == AUTO_HIDE_DELAY_NEVER })
                    showToolbarAutoHideDelayDialog = false
                },
            )
        }

        if (showAdvancedNoticeDialog) {
            AlertDialog(
                onDismissRequest = { showAdvancedNoticeDialog = false },
                title = {
                    Text(stringResource(R.string.settings_advanced_dialog_title))
                },
                text = {
                    Text(stringResource(R.string.settings_advanced_dialog_message))
                },
                confirmButton = {
                    Button(
                        onClick = {
                            viewModel.enableAdvancedSettings()
                            showAdvancedNoticeDialog = false
                        },
                    ) {
                        Text(stringResource(R.string.settings_advanced_dialog_confirm))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showAdvancedNoticeDialog = false }) {
                        Text(stringResource(android.R.string.cancel))
                    }
                },
            )
        }

        if (showMaxDifferenceDialog) {
            MaxDifferenceDialog(
                currentDifference = maxToleratedDifference,
                onDismiss = { showMaxDifferenceDialog = false },
                onConfirm = { diff ->
                    viewModel.setMaxToleratedDifference(diff)
                    showMaxDifferenceDialog = false
                },
            )
        }

        if (showScreenshotRateLimitDialog) {
            ScreenshotRateLimitDialog(
                currentLimit = screenshotRateLimit,
                onDismiss = { showScreenshotRateLimitDialog = false },
                onConfirm = { limit ->
                    viewModel.setScreenshotRateLimit(limit)
                    showScreenshotRateLimitDialog = false
                },
            )
        }
    }
}
