/*
 * Copyright (C) 2024 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.brief

import io.github.vibhor1102.macrion.core.common.overlays.menu.findOverlayView

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle

import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.MoveToDialog
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.ItemBrief
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.ItemBriefMenu
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredViewType
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.compose.tutorialAnchor
import io.github.vibhor1102.macrion.feature.smart.config.ui.createScreenConditionsOverlayToolbar
import io.github.vibhor1102.macrion.feature.smart.config.di.ScenarioConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.dialogs.showDeleteConditionsWithAssociatedActionsDialog
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.condition.UiScreenCondition
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.OnConditionConfigCompleteListener
import io.github.vibhor1102.macrion.feature.smart.config.ui.copy.condition.ConditionCopyDialog
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selection.ScreenConditionTypeChoice
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selection.allScreenConditionChoices
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.color.ColorConditionDialog
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.color.capture.ColorCaptureMenu
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.image.CaptureMenu
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.image.ImageConditionDialog
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.number.NumberConditionDialog
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selection.ScreenConditionTypeSelectionDialog
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.text.TextConditionDialog
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.conditiontry.TryImageConditionOverlayMenu

import kotlinx.coroutines.launch
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredOverlayType

import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.reorder.ItemsReorderDialog
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.reorder.ReorderItemDescriptor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp

class ScreenConditionsBriefMenu(
    initialFocusedIndex: Int,
) : ItemBriefMenu(
    theme = R.style.AppTheme,
    noItemText = R.string.brief_empty_image_conditions,
    initialItemIndex = initialFocusedIndex,
) {

    override fun tutorialMonitoringTag(): String = MonitoredOverlayType.SCREEN_CONDITIONS_BRIEF_MENU.name

    /** The view model for this dialog. */
    private val viewModel: ScreenConditionsBriefViewModel by viewModels(
        entryPoint = ScenarioConfigViewModelsEntryPoint::class.java,
        creator = { screenConditionsBriefViewModel() }
    )

    private lateinit var menuView: ViewGroup

    override fun onCreate() {
        super.onCreate()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.conditionBriefList.collect(::updateItemList) }
                launch { viewModel.conditionVisualization.collect(::updateActionVisualisation) }
                launch { viewModel.isTutorialModeEnabled.collect(::updateTutorialModeState) }
            }
        }
    }

    override fun onCreateMenu(layoutInflater: LayoutInflater): ViewGroup {
        menuView = createScreenConditionsOverlayToolbar(
            context = context,
            buttonModifier = { button, performClick ->
                when (button.id) {
                    R.id.btn_add -> Modifier.tutorialAnchor(
                        MonitoredViewType.CONDITIONS_BRIEF_MENU_BUTTON_CREATE,
                        onClick = performClick,
                    )
                    R.id.btn_save -> Modifier.tutorialAnchor(
                        MonitoredViewType.CONDITIONS_BRIEF_MENU_BUTTON_SAVE,
                        onClick = performClick,
                    )
                    else -> Modifier
                }
            },
        )
        return menuView
    }

    @androidx.compose.runtime.Composable
    override fun ItemBriefContent(item: ItemBrief, orientation: Int, onClick: () -> Unit) {
        ScreenConditionBriefItem(item.data as UiScreenCondition, orientation, onClick)
    }

    @Suppress("ModifierFactoryExtensionFunction")
    @Composable
    override fun firstBriefItemModifier(): Modifier =
        Modifier.tutorialAnchor(MonitoredViewType.CONDITIONS_BRIEF_FIRST_ITEM)

    override fun onMenuItemClicked(viewId: Int) {
        when (viewId) {
            R.id.btn_save -> back()
            R.id.btn_add -> showScreenConditionTypeSelectionDialog()
            R.id.btn_copy -> showScreenConditionCopyDialog()
        }
    }

    override fun onReorderClicked() {
        val draft = viewModel.currentEventDraft ?: return
        overlayManager.navigateTo(
            context = context,
            newOverlay = ItemsReorderDialog(
                theme = R.style.ScenarioConfigTheme,
                titleRes = R.string.menu_item_title_conditions,
                itemsFlow = viewModel.conditionBriefList,
                itemDescriptor = { brief ->
                    val cond = brief.data as UiScreenCondition
                    ReorderItemDescriptor(
                        title = cond.name,
                        subtitle = cond.thresholdText,
                        trailingContent = {
                            Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                                ConditionIcon(cond)
                                if (cond.haveError) {
                                    Box(
                                        Modifier
                                            .align(Alignment.TopEnd)
                                            .size(8.dp)
                                            .background(MaterialTheme.colorScheme.error, CircleShape),
                                    )
                                }
                            }
                        },
                    )
                },
                onSaveOrder = { viewModel.updateConditionsOrder(draft, it) },
            ),
            hideCurrent = true,
        )
    }

    override fun onItemPositionCardClicked(index: Int, itemCount: Int) {
        if (itemCount < 2) return
        overlayManager.navigateTo(
            context = context,
            newOverlay = MoveToDialog(
                theme = R.style.ScenarioConfigTheme,
                defaultValue = index + 1,
                itemCount = itemCount,
                titleRes = io.github.vibhor1102.macrion.core.common.overlays.R.string.dialog_jump_to_title,
                onValueSelected = { value ->
                    val targetIndex = (value - 1).coerceIn(0, itemCount - 1)
                    briefViewBinding.scrollToItem(targetIndex)
                },
            ),
        )
    }

    override fun onItemBriefClicked(item: ItemBrief) {
        viewModel.findCurrentCondition((item.data as UiScreenCondition).condition)?.let(::showScreenConditionConfigDialog)
    }

    override fun onDeleteItemClicked(item: ItemBrief) {
        val draft = viewModel.currentEventDraft ?: return
        val condition = (item.data as UiScreenCondition).condition
        if (viewModel.deleteScreenCondition(draft, condition) == ConditionDeletionResult.REQUIRES_CONFIRMATION) {
            context.showDeleteConditionsWithAssociatedActionsDialog {
                if (overlayManager.isCurrentOverlay(this)) viewModel.deleteScreenCondition(draft, condition, force = true)
            }
        }
    }

    override fun onPlayItemClicked(item: ItemBrief) {
        viewModel.findCurrentCondition((item.data as UiScreenCondition).condition)?.let(::showTryConditionOverlay)
    }

    override fun onFocusedItemChanged(index: Int) {
        super.onFocusedItemChanged(index)
        viewModel.setFocusedItemIndex(index)
    }

    private fun updateActionVisualisation(visualization: ItemBriefDescription?) {
        briefViewBinding.viewBrief.setDescription(visualization, true)
    }

    private fun updateTutorialModeState(isTutorialEnabled: Boolean) {
        setBriefPanelAutoHide(!isTutorialEnabled)
    }

    private fun showTryConditionOverlay(condition: ScreenCondition) {
        val draft = viewModel.currentEventDraft ?: return
        viewModel.getEditedScenario()?.let { scenario ->
            overlayManager.navigateTo(
                context = context,
                newOverlay = TryImageConditionOverlayMenu(
                    scenario = scenario,
                    imageCondition = condition,
                    onNewThresholdSelected = { threshold ->
                        viewModel.updateConditionThreshold(draft, condition, threshold)
                    }
                ),
                hideCurrent = true,
            )
        }
    }

    private fun showScreenConditionCopyDialog() {
        overlayManager.navigateTo(
            context = context,
            newOverlay = ConditionCopyDialog(
                onConditionsCopied = { conditionsSelected ->
                    if (conditionsSelected.size != 1) return@ConditionCopyDialog
                    (conditionsSelected[0] as? ScreenCondition)?.let { condition ->
                        showScreenConditionConfigDialog(condition)
                    }
                },
                requestTriggerConditions = false,
            ),
        )
    }

    private fun showScreenConditionTypeSelectionDialog() {
        overlayManager.navigateTo(
            context = context,
            newOverlay = ScreenConditionTypeSelectionDialog(
                choices = allScreenConditionChoices(),
                onChoiceSelectedListener = { choice ->
                    when (choice) {
                        ScreenConditionTypeChoice.OnColorDetected -> showNewColorCaptureOverlay()
                        ScreenConditionTypeChoice.OnImageDetected -> showNewImageCaptureOverlay()
                        ScreenConditionTypeChoice.OnNumberDetected ->
                            viewModel.createNumberCondition(context)?.let(::showScreenConditionConfigDialog)
                        ScreenConditionTypeChoice.OnTextDetected ->
                            viewModel.createTextCondition(context)?.let(::showScreenConditionConfigDialog)
                    }
                },
                onCancelledListener = {},
            ),
            hideCurrent = false,
        )
    }

    private fun showNewColorCaptureOverlay() {
        val draft = viewModel.currentEventDraft ?: return
        overlayManager.navigateTo(
            context = context,
            newOverlay = ColorCaptureMenu { position, color ->
                if (viewModel.currentEventDraft === draft) {
                    viewModel.createColorCondition(context, position, color)?.let(::showScreenConditionConfigDialog)
                }
            },
            hideCurrent = true,
        )
    }

    private fun showNewImageCaptureOverlay() {
        val draft = viewModel.currentEventDraft ?: return
        overlayManager.navigateTo(
            context = context,
            newOverlay = CaptureMenu(draft) { capturedCondition ->
                if (viewModel.currentEventDraft === draft) showScreenConditionConfigDialog(capturedCondition)
            },
            hideCurrent = true,
        )
    }

    private fun showScreenConditionConfigDialog(condition: ScreenCondition) {
        if (!viewModel.startConditionEdition(condition)) return

        val conditionConfigDialogListener: OnConditionConfigCompleteListener by lazy {
            object : OnConditionConfigCompleteListener {
                override fun onConfirmClicked() { viewModel.upsertEditedCondition() }
                override fun onDeleteClicked() { viewModel.removeEditedCondition() }
                override fun onDismissClicked() { viewModel.dismissEditedCondition() }
            }
        }

        overlayManager.navigateTo(
            context = context,
            newOverlay = when (condition) {
                is ScreenCondition.Color -> ColorConditionDialog(conditionConfigDialogListener)
                is ScreenCondition.Image -> ImageConditionDialog(conditionConfigDialogListener)
                is ScreenCondition.Number -> NumberConditionDialog(conditionConfigDialogListener)
                is ScreenCondition.Text -> TextConditionDialog(conditionConfigDialogListener)
            },
            hideCurrent = true,
        )
    }

}
