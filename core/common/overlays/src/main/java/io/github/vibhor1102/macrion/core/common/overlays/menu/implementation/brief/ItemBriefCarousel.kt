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

import android.content.res.Configuration
import android.view.ViewConfiguration
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerSnapDistance
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Immutable
internal data class CarouselNavigationRequest(val index: Int, val version: Int)

@Composable
internal fun EmptyBriefCard(emptyTextRes: Int, modifier: Modifier) {
    ElevatedCard(modifier) {
        Box(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
            if (emptyTextRes != 0) Text(
                text = stringResource(emptyTextRes),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                fontStyle = FontStyle.Italic,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
internal fun BriefItemsCarousel(
    modifier: Modifier,
    items: List<ItemBrief>,
    orientation: Int,
    navigationRequest: CarouselNavigationRequest,
    emptyTextRes: Int,
    itemContent: @Composable (ItemBrief, Int, () -> Unit) -> Unit,
    onItemClicked: (Int, ItemBrief) -> Unit,
    onFocusedItemChanged: (Int) -> Unit,
    firstItemModifier: Modifier,
    onScrollInProgressChanged: (Boolean) -> Unit,
    onDeleteAnimationChanged: (Boolean) -> Unit,
) {
    var displayedItems by remember { mutableStateOf(items) }
    var deletingItemId by remember { mutableStateOf<Identifier?>(null) }
    var appliedNavigationVersion by remember { mutableIntStateOf(-1) }
    val displayedIds = displayedItems.map { it.id }
    val incomingIds = items.map { it.id }

    val initialPage = if (displayedItems.isEmpty()) 0 else navigationRequest.index.coerceIn(0, displayedItems.lastIndex)
    val pagerState = rememberPagerState(initialPage = initialPage) { displayedItems.size }
    val context = LocalContext.current
    val maximumFlingVelocity = remember(context) {
        ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()
    }
    val pagerSnapDistance = remember(maximumFlingVelocity) {
        object : PagerSnapDistance {
            override fun calculateTargetPage(
                startPage: Int,
                suggestedTargetPage: Int,
                velocity: Float,
                pageSize: Int,
                pageSpacing: Int,
            ): Int {
                if (maximumFlingVelocity == 0f) return suggestedTargetPage
                val normalizedVelocity = abs(velocity) / maximumFlingVelocity
                val maxAdditionalPages = (FLING_LINEAR_FACTOR * normalizedVelocity +
                    FLING_QUADRATIC_FACTOR * normalizedVelocity * normalizedVelocity).roundToInt().coerceAtLeast(1)
                return suggestedTargetPage.coerceIn(startPage - maxAdditionalPages, startPage + maxAdditionalPages)
            }
        }
    }
    val flingBehavior = PagerDefaults.flingBehavior(
        state = pagerState,
        pagerSnapDistance = pagerSnapDistance,
        snapAnimationSpec = spring(
            dampingRatio = EXPRESSIVE_SNAP_DAMPING_RATIO,
            stiffness = EXPRESSIVE_SNAP_STIFFNESS,
        ),
    )

    LaunchedEffect(items) {
        if (items == displayedItems) return@LaunchedEffect

        val deletedItem = if (items.size < displayedItems.size) {
            displayedItems.firstOrNull { old -> items.none { it.id == old.id } }
        } else null

        val deletedIndex = if (deletedItem != null) {
            displayedItems.indexOfFirst { it.id == deletedItem.id }
        } else -1

        val shouldAnimate = deletedItem != null && (deletedIndex == pagerState.currentPage || displayedItems.size == 1)

        if (shouldAnimate) {
            deletingItemId = deletedItem.id
            onDeleteAnimationChanged(true)
            try {
                // Phase 1: current card vanishes in place in the center
                delay(180)

                // Phase 2: neighboring card glides into center to occupy the position
                if (displayedItems.size > 1) {
                    val targetPage = if (deletedIndex < displayedItems.lastIndex) deletedIndex + 1 else deletedIndex - 1
                    pagerState.animateScrollToPage(
                        page = targetPage,
                        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                    )
                    val newIndex = if (deletedIndex < items.size) deletedIndex else (items.size - 1).coerceAtLeast(0)
                    displayedItems = items
                    deletingItemId = null
                    pagerState.scrollToPage(newIndex)
                } else {
                    displayedItems = items
                    deletingItemId = null
                }
            } finally {
                displayedItems = items
                deletingItemId = null
                onDeleteAnimationChanged(false)
            }
        } else {
            displayedItems = items
            deletingItemId = null
            onDeleteAnimationChanged(false)
        }
    }

    LaunchedEffect(navigationRequest.version, displayedIds, incomingIds, deletingItemId) {
        // The menu can request a page before the new list reaches the pager. Wait for the
        // matching list, then apply that request before reporting any pager position back.
        if (deletingItemId != null || displayedIds != incomingIds || displayedItems.isEmpty()) return@LaunchedEffect
        val target = navigationRequest.index.coerceIn(0, displayedItems.lastIndex)
        try {
            if (pagerState.currentPage != target) {
                if (appliedNavigationVersion < 0) pagerState.scrollToPage(target)
                else pagerState.animateScrollToPage(target)
            }
        } finally {
            // A direct swipe may interrupt a programmatic animation. In that case the
            // user's reached page becomes the focus instead of leaving reporting paused.
            appliedNavigationVersion = navigationRequest.version
        }
    }

    LaunchedEffect(pagerState, appliedNavigationVersion, navigationRequest.version, displayedIds, incomingIds, deletingItemId) {
        if (appliedNavigationVersion != navigationRequest.version ||
            deletingItemId != null || displayedIds != incomingIds || displayedItems.isEmpty()
        ) return@LaunchedEffect
        snapshotFlow { pagerState.currentPage }
            .collect { page ->
                if (page in displayedItems.indices) onFocusedItemChanged(page)
            }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.isScrollInProgress }
            .collect(onScrollInProgressChanged)
    }

    if (displayedItems.isEmpty()) {
        AnimatedVisibility(
            visible = true,
            enter = fadeIn(animationSpec = tween(200)),
            modifier = modifier,
        ) {
            if (orientation == Configuration.ORIENTATION_PORTRAIT) {
                EmptyBriefCard(
                    emptyTextRes = emptyTextRes,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(80.dp)
                        .padding(horizontal = 32.dp),
                )
            } else {
                EmptyBriefCard(
                    emptyTextRes = emptyTextRes,
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(124.dp)
                        .padding(vertical = 64.dp),
                )
            }
        }
        return
    }

    BoxWithConstraints(modifier = modifier) {
        if (orientation == Configuration.ORIENTATION_PORTRAIT) {
            val cardFraction = 0.84f
            val horizontalPadding = (maxWidth * (1f - cardFraction)) / 2
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = horizontalPadding),
                pageSpacing = 8.dp,
                flingBehavior = flingBehavior,
                userScrollEnabled = deletingItemId == null,
            ) { page ->
                val brief = displayedItems[page]
                val isDeleting = brief.id == deletingItemId
                BriefItemContainer(
                    modifier = Modifier.fillMaxSize(),
                    firstItemModifier = firstItemModifier,
                    isFirstItem = page == 0,
                    isDeleting = isDeleting,
                    orientation = orientation,
                ) {
                    itemContent(brief, orientation) { if (!isDeleting) onItemClicked(page, brief) }
                }
            }
        } else {
            val cardFraction = 0.72f
            val verticalPadding = (maxHeight * (1f - cardFraction)) / 2
            VerticalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = verticalPadding),
                pageSpacing = 8.dp,
                flingBehavior = flingBehavior,
                userScrollEnabled = deletingItemId == null,
            ) { page ->
                val brief = displayedItems[page]
                val isDeleting = brief.id == deletingItemId
                BriefItemContainer(
                    modifier = Modifier.fillMaxSize(),
                    firstItemModifier = firstItemModifier,
                    isFirstItem = page == 0,
                    isDeleting = isDeleting,
                    orientation = orientation,
                ) {
                    itemContent(brief, orientation) { if (!isDeleting) onItemClicked(page, brief) }
                }
            }
        }
    }
}

@Composable
private fun BriefItemContainer(
    modifier: Modifier,
    firstItemModifier: Modifier,
    isFirstItem: Boolean,
    isDeleting: Boolean,
    orientation: Int,
    content: @Composable () -> Unit,
) {
    val deleteProgress by animateFloatAsState(
        targetValue = if (isDeleting) 1f else 0f,
        animationSpec = tween(durationMillis = 180, easing = FastOutLinearInEasing),
        label = "deleteProgress",
    )

    Box(
        modifier
            .then(if (isFirstItem) firstItemModifier else Modifier)
            .graphicsLayer {
                val progress = deleteProgress
                alpha = 1f - progress
                scaleX = 1f - 0.25f * progress
                scaleY = 1f - 0.25f * progress
                if (orientation == Configuration.ORIENTATION_PORTRAIT) {
                    translationY = 28.dp.toPx() * progress
                } else {
                    translationX = -28.dp.toPx() * progress
                }
            },
    ) {
        content()
    }
}

private const val FLING_LINEAR_FACTOR = 2f
private const val FLING_QUADRATIC_FACTOR = 2f
private const val EXPRESSIVE_SNAP_DAMPING_RATIO = 0.8f
private const val EXPRESSIVE_SNAP_STIFFNESS = 380f
