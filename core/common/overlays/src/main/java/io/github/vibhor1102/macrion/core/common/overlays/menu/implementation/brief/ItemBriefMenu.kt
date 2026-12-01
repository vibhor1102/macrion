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
package io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.view.LayoutInflater
import android.view.View

import androidx.annotation.CallSuper
import androidx.annotation.StringRes
import androidx.annotation.StyleRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.overlays.R
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenu
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlaysEntryPoint
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription
import io.github.vibhor1102.macrion.core.ui.views.gesturerecord.toActionDescription
import dagger.hilt.EntryPoints
import kotlinx.coroutines.launch

abstract class ItemBriefMenu(
    @StyleRes theme: Int? = null,
    @field:StringRes private val noItemText: Int,
    private val initialItemIndex: Int = 0,
) : OverlayMenu(theme = theme, recreateOverlayViewOnRotation = false) {


    /** The view binding for the position selector. */
    protected lateinit var briefViewBinding: ItemBriefOverlayView
    /** Items currently displayed by the Compose carousel. */
    private var briefItems: List<ItemBrief> = emptyList()
    /** No item is focused until the list is populated, matching the former snap helper. */
    private var focusedItemIndex: Int = -1
    private val settingsRepository: SettingsRepository by lazy {
        EntryPoints.get(context.applicationContext, OverlaysEntryPoint::class.java).settingsRepository()
    }

    protected open fun onOverlayViewCreated(binding: ItemBriefOverlayView): Unit = Unit

    @androidx.compose.runtime.Composable
    protected abstract fun ItemBriefContent(item: ItemBrief, orientation: Int, onClick: () -> Unit)
    @Composable
    @Suppress("ModifierFactoryExtensionFunction")
    protected open fun firstBriefItemModifier(): Modifier = Modifier

    protected open fun onItemBriefClicked(item: ItemBrief): Unit = Unit
    protected open fun onItemPositionCardClicked(index: Int, itemCount: Int): Unit = Unit
    /** Returns an undo operation when a handle move was accepted. */
    protected open fun onHandleMoved(move: BriefHandleMove): (() -> Boolean)? = null
    protected open fun onReorderClicked(): Unit = Unit
    protected open fun onMoveItemClicked(from: Int, to: Int) = Unit
    protected abstract fun onPlayItemClicked(item: ItemBrief)
    protected abstract fun onDeleteItemClicked(item: ItemBrief)

    override fun onCreateOverlayView(): View {
        briefViewBinding = ItemBriefOverlayView.inflate(
            inflater = context.getSystemService(LayoutInflater::class.java),
            orientation = displayConfigManager.displayConfig.orientation,
            displayConfig = displayConfigManager.displayConfig,
        )
        // Keep preview dragging unavailable until the persisted preference has been read.
        briefViewBinding.setHandleEditingEnabled(false)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                settingsRepository.allowPreviewHandleEditingFlow.collect(
                    briefViewBinding::setHandleEditingEnabled,
                )
            }
        }

        briefViewBinding.apply {
            setHandleMoveCallback(::onHandleMoved)

            setBriefItemsContent(
                initialItemIndex = initialItemIndex,
                itemContent = { item, orientation, onClick -> ItemBriefContent(item, orientation, onClick) },
                onItemClicked = { id ->
                    debounceUserInteraction { openBriefItem(id) }
                },
                onFocusedItemChanged = { index ->
                    focusedItemIndex = index
                    onFocusedItemChanged(index)
                    showOrResetPanelTimer()
                },
                firstItemModifier = { firstBriefItemModifier() },
            )

            setEmptyText(noItemText)

            setControlCallbacks(
                onDelete = {
                    getFocusedItemBrief()?.let { item ->
                        debounceUserInteraction {
                            showOrResetPanelTimer()
                            onDeleteItemClicked(item)
                        }
                    }
                },
                onPosition = { debounceUserInteraction {
                    onItemPositionCardClicked(getFocusedItemIndex(), briefItems.size)
                } },
                onPlay = {
                    getFocusedItemBrief()?.let { item ->
                        debounceUserInteraction { onPlayItemClicked(item) }
                    }
                },
                onReorder = { debounceUserInteraction {
                    showOrResetPanelTimer()
                    onReorderClicked()
                } },
            )
        }

        updateBriefButtons(0)
        onOverlayViewCreated(briefViewBinding)
        return briefViewBinding.root
    }

    override fun onResume() {
        super.onResume()
        briefViewBinding.showOrResetPanelTimer()
    }

    override fun onDestroy() {
        briefViewBinding.dispose()
        super.onDestroy()
    }

    override fun onScreenOverlayVisibilityChanged(isVisible: Boolean) {
        if (isVisible) briefViewBinding.showOrResetPanelTimer()
    }

    override fun onOrientationChanged() {
        super.onOrientationChanged()
        if (this::briefViewBinding.isInitialized) {
            briefViewBinding.updateDisplayConfig(displayConfigManager.displayConfig)
            updateBriefButtons(briefItems.size)
        }
    }

    override fun onDisplaySizeChanged() {
        super.onDisplaySizeChanged()
        if (this::briefViewBinding.isInitialized) briefViewBinding.updateDisplayConfig(displayConfigManager.displayConfig)
    }

    @CallSuper
    protected open fun onFocusedItemChanged(index: Int) {
        updateBriefButtons(briefItems.size)
    }

    protected fun setBriefPanelAutoHide(isEnabled: Boolean) {
        briefViewBinding.setPanelAutoHideEnabled(isEnabled)
    }

    protected fun getFocusedItemIndex(): Int =
        focusedItemIndex

    protected fun getFocusedItemBrief(): ItemBrief? {
        if (briefItems.isEmpty()) return null
        return briefItems.getOrNull(getFocusedItemIndex().coerceIn(0, briefItems.lastIndex))
    }

    internal fun openBriefItem(id: Identifier) {
        briefItems.firstOrNull { it.id == id }?.let(::onItemBriefClicked)
    }

    protected fun hidePanel(): Unit =
        briefViewBinding.hidePanel()

    protected fun updateItemList(actions: List<ItemBrief>) {
        val previousItems = briefItems
        val previouslyFocusedId = previousItems.getOrNull(focusedItemIndex)?.id
        briefItems = actions

        val targetIndex = when {
            actions.isEmpty() -> -1
            previousItems.isEmpty() -> initialItemIndex.coerceIn(0, actions.lastIndex)
            actions.size > previousItems.size -> actions.indexOfLast { item -> previousItems.none { it.id == item.id } }
                .takeIf { it >= 0 } ?: focusedItemIndex.coerceIn(0, actions.lastIndex)
            actions.size == previousItems.size && actions.map { it.id } != previousItems.map { it.id } ->
                focusedItemIndex.coerceIn(0, actions.lastIndex)
            else -> actions.indexOfFirst { it.id == previouslyFocusedId }
                .takeIf { it >= 0 } ?: focusedItemIndex.coerceIn(0, actions.lastIndex)
        }
        val focusChanged = focusedItemIndex != targetIndex
        focusedItemIndex = targetIndex
        briefViewBinding.updateBriefItems(actions, targetIndex)

        // The pager does not exist while the panel is hidden or recording a gesture.
        // Keep previews and recording state in sync without waiting for its callback.
        if (focusChanged) onFocusedItemChanged(targetIndex)

        updateBriefButtons(actions.size)
    }

    @SuppressLint("ClickableViewAccessibility")
    protected fun startGestureCapture(onFinished: (ItemBriefDescription?) -> Unit) {
        briefViewBinding.setGestureRecording(true)
        briefViewBinding.showOrResetInstructionsTimer()
        briefViewBinding.viewBrief.setDescription(null)

        briefViewBinding.viewRecorder.apply {
            isVisible = true

            var isCaptureStarted = false
            gestureCaptureListener = { gesture, isFinished ->
                if (gesture != null && !isCaptureStarted) {
                    isCaptureStarted = true
                    briefViewBinding.hideInstructions()
                }
                val description = gesture?.toActionDescription()
                briefViewBinding.viewBrief.setDescription(description, animate = isFinished)

                if (isFinished) {
                    stopGestureCapture()
                    onFinished(description)
                }
            }
        }
    }

    protected fun stopGestureCapture() {
        briefViewBinding.viewRecorder.clearAndHide()
        briefViewBinding.setGestureRecording(false)
        briefViewBinding.hideInstructions()
    }

    protected fun isGestureCaptureStarted(): Boolean =
        briefViewBinding.viewRecorder.isVisible

    private fun updateBriefButtons(itemCount: Int) {
        val index = focusedItemIndex.coerceIn(0, (itemCount - 1).coerceAtLeast(0))
        val hasItems = itemCount != 0
        briefViewBinding.updateControls(
            ItemBriefControlsState(
                indexText = getIndexText(currentIndex = if (hasItems) index + 1 else 0, itemCount = itemCount),
                canDelete = hasItems,
                canReorder = hasItems && itemCount >= 2,
                canSelectPosition = hasItems && itemCount >= 2,
                canPlay = hasItems,
            )
        )
    }

    private fun getIndexText(currentIndex: Int, itemCount: Int): String =
        if (displayConfigManager.displayConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
            context.getString(R.string.item_brief_items_count_land, currentIndex, itemCount)
        else context.getString(R.string.item_brief_items_count_port, currentIndex, itemCount)
}
