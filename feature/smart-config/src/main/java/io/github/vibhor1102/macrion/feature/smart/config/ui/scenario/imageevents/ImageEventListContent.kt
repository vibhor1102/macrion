/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.imageevents

import android.content.Context
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle

import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.NavBarDialogContent
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.viewModels
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredViewType
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.ui.R as UiR
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.event.EventDialog
import io.github.vibhor1102.macrion.feature.smart.config.ui.copy.event.EventCopyDialog
import io.github.vibhor1102.macrion.feature.smart.config.di.ScenarioConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.compose.LocalMonitoredViewsManager
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.compose.tutorialAnchor
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.event.UiImageEvent
import io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.common.EventListRow
import io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.common.EventFolders
import io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.common.FolderEndBoundaryRow
import io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.common.FolderHeaderRow
import io.github.vibhor1102.macrion.core.ui.compose.toLazyListKey

import sh.calvin.reorderable.DragGestureDetector
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

import kotlinx.coroutines.launch

class ImageEventListContent(appContext: Context) : NavBarDialogContent(appContext) {

    /** View model for this content. */
    private val viewModel: ImageEventListViewModel by viewModels(
        entryPoint = ScenarioConfigViewModelsEntryPoint::class.java,
        creator = { imageEventListViewModel() },
    )

    override fun floatingActionButtonsAreAvailable(): Boolean = true

    override fun onCreateView(container: ViewGroup): ViewGroup {
        return ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { MacrionTheme { this@ImageEventListContent.Content() } }
        }
    }

    override fun onViewCreated() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.copyButtonIsVisible.collect(::updateCopyButtonVisibility) }
            }
        }
    }

    override fun onPrimaryFloatingActionButtonClicked() {
        debounceUserInteraction {
            showEventConfigDialog(viewModel.createNewEvent(context))
        }
    }

    override fun onSecondaryFloatingActionButtonClicked() {
        debounceUserInteraction {
            showEventCopyDialog()
        }
    }

    private fun onEventItemClicked(event: ScreenEvent) {
        debounceUserInteraction {
            showEventConfigDialog(event)
        }
    }



    @Composable private fun Content() {
        CompositionLocalProvider(LocalMonitoredViewsManager provides viewModel.monitoredViewsManager) {
            val draft by viewModel.listState.collectAsStateWithLifecycle(null)
            val sourceItems = draft?.events
            val folders = draft?.folders.orEmpty()
            val storedCollapsedFolders by viewModel.collapsedFolders.collectAsStateWithLifecycle()
            val collapsedFolders = storedCollapsedFolders ?: return@CompositionLocalProvider
            var folderDialog by remember { mutableStateOf<FolderDialog?>(null) }

            val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
            val accessibilityManager = remember(context) {
                context.getSystemService(AccessibilityManager::class.java)
            }
            var touchExplorationEnabled by remember(accessibilityManager) {
                mutableStateOf(accessibilityManager?.isTouchExplorationEnabled == true)
            }

            LifecycleStartEffect(accessibilityManager) {
                touchExplorationEnabled = accessibilityManager?.isTouchExplorationEnabled == true
                val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled ->
                    touchExplorationEnabled = enabled
                }
                accessibilityManager?.addTouchExplorationStateChangeListener(listener)
                onStopOrDispose {
                    accessibilityManager?.removeTouchExplorationStateChangeListener(listener)
                }
            }

            val reorder by rememberUpdatedState(remember(draft, collapsedFolders) {
                ScreenEventReorderState(
                    ScenarioFolderReorderHelper.buildVisibleItems(sourceItems.orEmpty(), folders, collapsedFolders),
                    viewModel::updateLayout,
                )
            })
            val lazyListState = rememberLazyListState()
            var pickup by remember { mutableStateOf<FolderPickup?>(null) }
            val anchor = pickup?.takeIf { it.owner === reorder }
            val folding = reorder.foldingRows
            val itemsToDisplay = remember(reorder.items, folding) { reorder.displayItems() }
            val foldModifier = if (folding.isEmpty()) null else {
                val progress = remember(reorder, folding) { Animatable(1f) }
                val owner = reorder
                LaunchedEffect(progress) {
                    progress.animateTo(0f, tween(210)) {
                        anchor?.pin(lazyListState, itemsToDisplay)
                    }
                    owner.endFold()
                    anchor?.pin(lazyListState, owner.items)
                }
                Modifier.foldIntoHeader { progress.value }
            }
            val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
                reorder.move(from.key, to.key)
            }
            fun detectorFor(folder: ScenarioListItem.FolderHeader? = null) =
                screenEventDragDetector(
                    current = { reorder },
                    folder = folder?.name,
                    visibleKeys = {
                        if (folder == null) emptySet()
                        else lazyListState.layoutInfo.visibleItemsInfo.mapTo(mutableSetOf()) { it.key }
                    },
                    keepHandleVisible = { rows, starting ->
                        if (folder != null) {
                            val handle = lazyListState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == folder.key }
                            val index = rows.indexOfFirst { it.key == folder.key }
                            pickup = if (starting && handle != null && index >= 0) {
                                FolderPickup(reorder, folder.key, handle.offset, lazyListState.layoutInfo.viewportSize.height)
                            } else null
                            if (handle != null && index >= 0) {
                                lazyListState.requestScrollToItem(index + if (starting) 1 else 0, -handle.offset)
                            }
                        }
                    },
                ) {
                    haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
                }
            val detector = remember { detectorFor() }
            val density = LocalDensity.current
            val allFolderNames = remember(itemsToDisplay) {
                itemsToDisplay.filterIsInstance<ScenarioListItem.FolderHeader>().map { it.name }
            }

            LifecycleStartEffect(Unit) {
                dialogController.topBarBinding.extraAction = {
                    IconButton(onClick = { folderDialog = FolderDialog.Create }) {
                        Icon(
                            painter = painterResource(UiR.drawable.ic_create_new_folder),
                            contentDescription = stringResource(R.string.folder_action_new),
                        )
                    }
                }
                onStopOrDispose {
                    dialogController.topBarBinding.extraAction = null
                }
            }

            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                when {
                    sourceItems == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    sourceItems.isEmpty() && folders.isEmpty() -> EmptyState(R.string.message_empty_screen_event_title, R.string.message_empty_screen_event_desc)
                    else -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        state = lazyListState,
                        // Let the last folder menu clear Add and Copy.
                        contentPadding = PaddingValues(bottom = 144.dp),
                    ) {
                        // Real list rows supply scroll room without changing the drag library's
                        // content coordinates. Neither spacer is a drop target.
                        if (anchor != null) item(key = "pickup-before") {
                            Spacer(Modifier.height(with(density) { anchor.before.toDp() }))
                        }
                        itemsIndexed(
                            items = itemsToDisplay,
                            key = { _, item -> item.key },
                            contentType = { _, item ->
                                when (item) {
                                    is ScenarioListItem.FolderHeader -> "folder_header_item"
                                    is ScenarioListItem.FolderEndBoundary -> "folder_end_item"
                                    is ScenarioListItem.EventItem -> "image_event_item"
                                }
                            },
                        ) { index, listItem ->
                            when (listItem) {
                                is ScenarioListItem.FolderHeader -> {
                                    val folderDetector = remember(listItem.name) { detectorFor(listItem) }
                                    ReorderableItem(
                                        state = reorderableState,
                                        key = listItem.key,
                                    ) { isBeingDragged ->
                                        val folderInteractionSource = remember { MutableInteractionSource() }
                                        val reorderHandleModifier = Modifier
                                            .draggableHandle(
                                                dragGestureDetector = folderDetector,
                                                interactionSource = folderInteractionSource,
                                            )
                                            .clearAndSetSemantics { }

                                        Column {
                                            FolderHeaderRow(
                                                name = listItem.name,
                                                isExpanded = listItem.isExpanded,
                                                onCollapseAll = { viewModel.setCollapsedFolders(allFolderNames.toSet()) },
                                                onExpandAll = { viewModel.setCollapsedFolders(emptySet()) },
                                                eventCount = listItem.totalCount,
                                                accessibilityActions = if (touchExplorationEnabled && folding.isEmpty()) buildList {
                                                    val next = ScenarioFolderReorderHelper.folderEnd(itemsToDisplay, index) + 1
                                                    if (index > 0) add(CustomAccessibilityAction(context.getString(R.string.folder_move_up)) {
                                                        reorder.moveOnce(index, index - 1)
                                                    })
                                                    if (next < itemsToDisplay.size) add(CustomAccessibilityAction(context.getString(R.string.folder_move_down)) {
                                                        reorder.moveOnce(index, next)
                                                    })
                                                } else emptyList(),
                                                onToggleExpand = {
                                                    viewModel.setCollapsedFolders(if (listItem.isExpanded) {
                                                        collapsedFolders + listItem.name
                                                    } else {
                                                        collapsedFolders - listItem.name
                                                    })
                                                },
                                                onRenameClick = { folderDialog = FolderDialog.Rename(listItem.name) },
                                                onDeleteClick = { folderDialog = FolderDialog.Delete(listItem.name) },
                                                onAddEventClick = {
                                                    showEventConfigDialog(
                                                        viewModel.createNewEventInFolder(context, listItem.name)
                                                    )
                                                },
                                                reorderHandleModifier = reorderHandleModifier,
                                                handleInteractionSource = folderInteractionSource,
                                                isBeingDragged = isBeingDragged,
                                            )
                                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                        }
                                    }
                                }
                                is ScenarioListItem.FolderEndBoundary -> {
                                    ReorderableItem(
                                        state = reorderableState,
                                        key = listItem.key,
                                        enabled = folding.isEmpty(),
                                        modifier = foldModifier ?: Modifier,
                                        animateItemModifier = if (folding.isEmpty()) Modifier.animateItem() else Modifier,
                                    ) { _ ->
                                        FolderEndBoundaryRow(folderName = listItem.folderName)
                                    }
                                }
                                is ScenarioListItem.EventItem -> {
                                    ImageEventListItem(
                                        item = listItem.item,
                                        index = index,
                                        isLastIndex = index == itemsToDisplay.lastIndex,
                                        touchExplorationEnabled = touchExplorationEnabled,
                                        reorderableState = reorderableState,
                                        currentFolderContext = listItem.folderName,
                                        foldingModifier = if (listItem.folderName != null) foldModifier else null,
                                        folderNames = allFolderNames,
                                        onEventClick = remember(listItem.item.event) { { onEventItemClicked(listItem.item.event) } },
                                        dragGestureDetector = detector,
                                        onMoveEvent = reorder::moveOnce,
                                        context = context,
                                    )
                                }
                            }
                        }
                        if (anchor != null) item(key = "pickup-after") {
                            Spacer(Modifier.height(with(density) { anchor.after.toDp() }))
                        }
                    }
                }
            }

            folderDialog?.let { dialog ->
                LifecycleStartEffect(Unit) {
                    onStopOrDispose {
                        activeModal = null
                        folderDialog = null
                    }
                }
                SideEffect {
                    activeModal = {
                        FolderDialogContent(
                            dialog = dialog,
                            existingNames = allFolderNames,
                            onDismiss = { folderDialog = null },
                            onCreate = viewModel::createFolder,
                            onRename = { oldName, newName ->
                                viewModel.renameFolder(oldName, newName)
                                if (oldName in collapsedFolders) {
                                    viewModel.setCollapsedFolders(collapsedFolders - oldName + newName)
                                }
                            },
                            onDelete = { name, deleteEvents ->
                                viewModel.deleteFolder(name, deleteEvents)
                                viewModel.setCollapsedFolders(collapsedFolders - name)
                            },
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun androidx.compose.foundation.lazy.LazyItemScope.ImageEventListItem(
        item: UiImageEvent,
        index: Int,
        isLastIndex: Boolean,
        touchExplorationEnabled: Boolean,
        reorderableState: sh.calvin.reorderable.ReorderableLazyListState,
        currentFolderContext: String?,
        foldingModifier: Modifier?,
        onEventClick: () -> Unit,
        dragGestureDetector: DragGestureDetector,
        onMoveEvent: (Int, Int) -> Boolean,
        folderNames: List<String>,
        context: Context,
    ) {
        val anchorType = when (index) {
            0 -> MonitoredViewType.SCENARIO_DIALOG_ITEM_FIRST_EVENT
            1 -> MonitoredViewType.SCENARIO_DIALOG_ITEM_SECOND_EVENT
            2 -> MonitoredViewType.SCENARIO_DIALOG_ITEM_THIRD_EVENT
            3 -> MonitoredViewType.SCENARIO_DIALOG_ITEM_FOURTH_EVENT
            else -> null
        }
        val anchorModifier = if (anchorType != null) {
            Modifier.tutorialAnchor(
                type = anchorType,
                onClick = onEventClick,
            )
        } else Modifier

        val accessibilityActions = if (touchExplorationEnabled) {
            remember(index, isLastIndex, onMoveEvent) {
                buildList {
                    if (index > 0) add(CustomAccessibilityAction(context.getString(R.string.action_move_event_up)) {
                        onMoveEvent(index, index - 1)
                    })
                    if (!isLastIndex) add(CustomAccessibilityAction(context.getString(R.string.action_move_event_down)) {
                        onMoveEvent(index, index + 1)
                    })
                }
            }
        } else emptyList()

        ReorderableItem(
            state = reorderableState,
            key = item.event.id.toLazyListKey(),
            modifier = foldingModifier ?: Modifier,
            enabled = foldingModifier == null,
            animateItemModifier = if (foldingModifier == null) Modifier.animateItem() else Modifier,
        ) { isBeingDragged ->
            val handleInteractionSource = remember { MutableInteractionSource() }
            val reorderHandleModifier = Modifier
                .draggableHandle(
                    dragGestureDetector = dragGestureDetector,
                    interactionSource = handleInteractionSource,
                )
                .clearAndSetSemantics { }

            Column(modifier = anchorModifier) {
                EventListRow(
                    event = item.event,
                    actionsFor = viewModel.actionsFor,
                    conditionsCount = item.conditionsCountText,
                    actionsCount = item.actionsCountText,
                    enabledTextRes = item.enabledOnStartTextRes,
                    enabledIconRes = item.enabledOnStartIconRes,
                    conditionIconRes = UiR.drawable.ic_condition,
                    actionsInError = item.haveError,
                    showReorderHandle = true,
                    onClick = onEventClick,
                    isBeingDragged = isBeingDragged,
                    dragFolderFeedback = if (isBeingDragged) currentFolderContext else null,
                    reorderHandleModifier = reorderHandleModifier,
                    handleInteractionSource = handleInteractionSource,
                    accessibilityActions = accessibilityActions,
                    isInFolder = currentFolderContext != null,
                    folders = if (folderNames.isEmpty()) null else EventFolders(folderNames, currentFolderContext) {
                        viewModel.moveToFolder(item.event.id, it)
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }


    @Composable private fun EmptyState(title: Int, description: Int) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(context.getString(title), style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            Text(context.getString(description), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    private fun updateCopyButtonVisibility(isVisible: Boolean) {
        dialogController.floatingActionButtons.setSecondaryVisible(isVisible)
    }

    /** Opens the dialog allowing the user to copy an event. */
    private fun showEventCopyDialog() {
        dialogController.overlayManager.navigateTo(
            context = context,
            newOverlay = EventCopyDialog(
                requestTriggerEvents = false,
                onEventsSelected = { events ->
                    if (events.size != 1) return@EventCopyDialog
                    (events[0] as? ScreenEvent)?.let { screenEvent ->  showEventConfigDialog(screenEvent) }
                },
            ),
        )
    }

    /** Opens the dialog allowing the user to add a new event. */
    private fun showEventConfigDialog(item: ScreenEvent) {
        if (!viewModel.startEventEdition(item)) return

        dialogController.overlayManager.navigateTo(
            context = context,
            newOverlay = EventDialog(
                onConfigComplete = viewModel::saveEventEdition,
                onDelete = viewModel::deleteEditedEvent,
                onDismiss = viewModel::dismissEditedEvent,
            ),
            hideCurrent = true,
        )
    }
}

// Clip the bottom of each child as the rows close up. The content keeps its natural
// size, so text stays legible and the drag handle never waits for the animation.
private fun Modifier.foldIntoHeader(fraction: () -> Float) = clipToBounds().layout { measurable, constraints ->
    val child = measurable.measure(constraints)
    val remaining = fraction()
    layout(child.width, (child.height * remaining).toInt()) {
        child.placeWithLayer(0, 0) { alpha = remaining }
    }
}

// Folding can make the entire list shorter than the viewport. Reserve space on both
// sides of the pickup until release, and stop pinning once reordering or scrolling starts.
private class FolderPickup(
    val owner: ScreenEventReorderState,
    private val key: Any,
    private val offset: Int,
    viewportHeight: Int,
) {
    val before = offset.coerceAtLeast(0)
    val after = (viewportHeight - before).coerceAtLeast(0)
    private val initial = owner.items
    private var scrolling = false

    fun pin(state: LazyListState, rows: List<ScenarioListItem>) {
        if (state.isScrollInProgress) scrolling = true
        if (scrolling || owner.items !== initial) return
        val index = rows.indexOfFirst { it.key == key }
        if (index >= 0) state.requestScrollToItem(index + 1, -offset)
    }
}
