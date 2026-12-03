/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.core.common.overlays.menu

import android.content.Context
import android.graphics.Outline
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import androidx.annotation.DrawableRes
import androidx.annotation.IdRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateIntSizeAsState
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import dagger.hilt.EntryPoints
import io.github.vibhor1102.macrion.core.common.overlays.R
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlaysEntryPoint
import io.github.vibhor1102.macrion.core.ui.R as UiR
import kotlinx.coroutines.flow.flowOf

data class OverlayMenuButton(
    @IdRes val id: Int,
    @DrawableRes val icon: Int,
    @StringRes val contentDescription: Int? = null,
)

fun createOverlayMenuLayout(
    context: Context,
    buttons: List<OverlayMenuButton>,
    content: (@Composable () -> Unit)? = null,
    contentWidthDp: Int = 0,
    contentHeightDp: Int = 0,
    contentInitiallyVisible: Boolean = true,
    @IdRes contentId: Int? = null,
    buttonModifier: (@Composable (OverlayMenuButton, performClick: () -> Unit) -> Modifier)? = null,
    buttonContent: (@Composable (OverlayMenuButton) -> Unit)? = null,
): ComposeOverlayMenuHost {
    val root = ComposeOverlayMenuHost(context)
    buttons.forEach { button ->
        val anchor = OverlayMenuButtonView(context, button.icon).apply {
            id = button.id
            button.contentDescription?.let { contentDescription = context.getString(it) }
        }
        root.buttons += anchor
        root.anchors[button.id] = anchor
    }

    val itemsAnchor = FrameLayout(context).apply {
        id = R.id.menu_items
    }
    root.anchors[R.id.menu_items] = itemsAnchor

    val contentAnchor = content?.let {
        OverlayMenuContentAnchor(context, contentInitiallyVisible).apply {
            id = contentId ?: View.generateViewId()
        }
    }
    contentAnchor?.let { root.anchors[it.id] = it }

    val scaleProvider = try {
        EntryPoints.get(context.applicationContext, OverlaysEntryPoint::class.java).overlayScaleProvider()
    } catch (_: Exception) {
        null
    }

    var cornerRadius = 10 * context.resources.displayMetrics.density
    val background = ComposeView(context).apply {
        id = R.id.menu_background
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerRadius)
            }
        }
        clipToOutline = true
        addOnLayoutChangeListener { view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                view.invalidateOutline()
            }
        }
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent {
            val scale by (scaleProvider?.scaleFlow ?: flowOf(1f))
                .collectAsState(initial = scaleProvider?.getScale() ?: 1f)
            val baseDensity = LocalDensity.current
            val scaledDensity = remember(baseDensity, scale) {
                Density(
                    density = baseDensity.density * scale,
                    fontScale = baseDensity.fontScale * scale,
                )
            }

            LaunchedEffect(scaledDensity.density) {
                cornerRadius = 10 * scaledDensity.density
                invalidateOutline()
            }

            CompositionLocalProvider(LocalDensity provides scaledDensity) {
                val panelVisible = contentAnchor != null && contentAnchor.composeVisibility != View.GONE
                OverlayMenuContent(
                    root = root,
                    itemsAnchor = itemsAnchor,
                    buttonSpecs = buttons,
                    buttonModifier = buttonModifier,
                    buttonContent = buttonContent,
                    panel = content.takeIf { panelVisible },
                    panelWidthDp = contentWidthDp,
                    panelHeightDp = contentHeightDp,
                )
            }
        }
    }

    root.anchors[R.id.menu_background] = background
    root.addView(background, FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
    ))
    return root
}

@Composable
private fun OverlayMenuContent(
    root: ComposeOverlayMenuHost,
    itemsAnchor: FrameLayout,
    buttonSpecs: List<OverlayMenuButton>,
    buttonModifier: (@Composable (OverlayMenuButton, performClick: () -> Unit) -> Modifier)?,
    buttonContent: (@Composable (OverlayMenuButton) -> Unit)?,
    panel: (@Composable () -> Unit)?,
    panelWidthDp: Int,
    panelHeightDp: Int,
) {
    val density = LocalDensity.current
    val tucked = root.isTucked
    val dockedOnLeft = root.isDockedOnLeft
    val panelSize = if (tucked || panel == null) IntSize.Zero else with(density) {
        IntSize(panelWidthDp.dp.roundToPx(), panelHeightDp.dp.roundToPx())
    }
    val targetSize = with(density) {
        if (tucked) {
            IntSize(TUCKED_TAB_WIDTH_DP.dp.roundToPx(), TUCKED_TAB_HEIGHT_DP.dp.roundToPx())
        } else {
            val visibleButtons = root.buttons.count { it.composeVisibility != View.GONE }
            IntSize(
                width = MENU_BUTTON_COLUMN_WIDTH_DP.dp.roundToPx() + panelSize.width,
                height = maxOf(menuButtonColumnHeightDp(visibleButtons).dp.roundToPx(), panelSize.height),
            )
        }
    }
    val animatedSize by animateIntSizeAsState(
        targetSize,
        tween(300, easing = OverlayMenuResizeEasing),
        label = "overlayMenuSize",
    )

    val shape = when {
        !tucked -> RoundedCornerShape(10.dp)
        dockedOnLeft -> RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp)
        else -> RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp)
    }
    val background = colorResource(R.color.overlayMenuBackground)
    Box(
        Modifier.requiredSize(
            with(density) { animatedSize.width.toDp() },
            with(density) { animatedSize.height.toDp() },
        ).clip(shape).background(if (tucked) background.copy(alpha = 0.6f) else background),
    ) {
        if (tucked) {
            TuckedMenuTab(dockedOnLeft)
        } else {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.wrapContentSize()) {
                    AndroidView(factory = { itemsAnchor }, modifier = Modifier.matchParentSize())
                    Column(Modifier.padding(MENU_PADDING_DP.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        root.buttons.forEachIndexed { index, anchor ->
                            key(anchor.id) {
                                AnimatedMenuButton(
                                    anchor, buttonSpecs[index], buttonModifier, buttonContent,
                                )
                            }
                        }
                    }
                }
                if (panel != null) {
                    Box(Modifier.size(
                        with(density) { panelSize.width.toDp() },
                        with(density) { panelSize.height.toDp() },
                    )) {
                        panel()
                    }
                }
            }
        }
    }
}

@Composable
private fun TuckedMenuTab(dockedOnLeft: Boolean) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Icon(
            painter = painterResource(
                if (dockedOnLeft) UiR.drawable.ic_chevron_right else UiR.drawable.ic_chevron_left,
            ),
            contentDescription = stringResource(R.string.content_desc_expand_toolbar),
            tint = colorResource(R.color.overlayMenuButtons),
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun ColumnScope.AnimatedMenuButton(
    anchor: OverlayMenuButtonView,
    button: OverlayMenuButton,
    buttonModifier: (@Composable (OverlayMenuButton, performClick: () -> Unit) -> Modifier)?,
    buttonContent: (@Composable (OverlayMenuButton) -> Unit)?,
) {
    val visible = anchor.composeVisibility != View.GONE
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(animationSpec = tween(300, easing = OverlayMenuResizeEasing)) +
            fadeIn(animationSpec = tween(300)),
        exit = shrinkVertically(animationSpec = tween(300, easing = OverlayMenuResizeEasing)) +
            fadeOut(animationSpec = tween(300)),
    ) {
        Box(
            Modifier.size(MENU_BUTTON_SIZE_DP.dp)
                .then(buttonModifier?.invoke(button) { anchor.performClick() } ?: Modifier),
        ) {
            Box(Modifier.fillMaxSize().alpha(anchor.composeAlpha), contentAlignment = Alignment.Center) {
                if (buttonContent != null) {
                    buttonContent(button)
                } else {
                    Icon(
                        painterResource(anchor.currentIconResource),
                        contentDescription = null,
                        modifier = Modifier.size(40.dp),
                        tint = colorResource(R.color.overlayMenuButtons),
                    )
                }
            }
            // Keep the exit animation visible after removing the Android touch view.
            if (visible) AndroidView(factory = { anchor }, modifier = Modifier.fillMaxSize())
        }
    }
}

private val OverlayMenuResizeEasing = Easing { fraction ->
    1f - (1f - fraction) * (1f - fraction)
}
