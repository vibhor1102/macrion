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
package io.github.vibhor1102.macrion.core.common.overlays.menu

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Point
import android.os.Build
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.annotation.IdRes
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlaysEntryPoint
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.common.OverlayMenuPositionDataSource
import io.github.vibhor1102.macrion.core.common.overlays.testutils.captureWindowManagerAddedMenuView
import io.github.vibhor1102.macrion.core.common.overlays.testutils.captureWindowManagerAddedViews
import io.github.vibhor1102.macrion.core.common.overlays.testutils.mockSystemService
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.di.DisplayEntryPoint
import io.github.vibhor1102.macrion.core.common.overlays.R
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import dagger.hilt.EntryPoints
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import io.mockk.every
import io.mockk.mockkStatic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any as anyNonNull
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mock
import org.mockito.Mockito.*
import org.mockito.MockitoAnnotations
import org.mockito.kotlin.argumentCaptor
import org.robolectric.annotation.Config
import org.mockito.Mockito.`when` as mockWhen


/** Test the [OverlayMenu] class. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q], application = HiltTestApplication::class)
@HiltAndroidTest
class OverlayMenuTests {

    private companion object {
        private const val TEST_DATA_DISABLED_ALPHA = 0.4f
        private const val TEST_DATA_DISPLAY_WIDTH = 800
        private const val TEST_DATA_DISPLAY_HEIGHT = 600

        private val DEFAULT_DISPLAY_CONFIG = DisplayConfig(
            sizePx = Point(TEST_DATA_DISPLAY_WIDTH, TEST_DATA_DISPLAY_HEIGHT),
            orientation = 0,
            safeInsetTopPx = 0,
            roundedCorners = emptyMap(),
        )
    }

    /**
     * Tested class implementation redirecting the abstract method calls to the provided mock interface.
     * @param impl the mock called for each abstract method calls.
     */
    class OverlayMenuTestImpl(
        private val impl: OverlayMenuControllerImpl,
        recreateOverlayViewOnRotation: Boolean = false,
        private val animatePreview: Boolean = true,
    ) : OverlayMenu(recreateOverlayViewOnRotation = recreateOverlayViewOnRotation) {
        override fun onCreateMenu(): ComposeOverlayMenuHost = impl.onCreateMenu()
        override fun onCreateOverlayView(): View? = impl.onCreateOverlayView()
        override fun animateOverlayView(): Boolean = animatePreview
        fun requestPreviewVisibility(visible: Boolean) = setOverlayViewVisibility(visible)
        override fun onMenuItemClicked(viewId: Int) {
            impl.onMenuItemClicked(viewId)
        }
        override fun onStart() {
            super.onStart()
            impl.onShow()
        }
        fun publicSetMenuItemViewEnabled(view: View, enabled: Boolean, clickable: Boolean = false) {
            setMenuItemViewEnabled(view, enabled, clickable)
        }
        fun isUserOverlayVisibleForTest(): Boolean = isUserOverlayVisible
        fun dispatchDisplaySizeChangedForTest() = onDisplaySizeChanged()
        fun finishShowAnimationForTest() {
            lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        }
    }

    /**
     * Interface to be mocked in order to instantiates an [OverlayMenuTestImpl].
     * Calls on abstract members of [OverlayMenu] can be verified on this mock.
     */
    interface OverlayMenuControllerImpl {
        fun onCreateMenu(): ComposeOverlayMenuHost
        fun onCreateOverlayView(): View? = null
        fun onShow()
        fun onMenuItemClicked(@IdRes viewId: Int): Unit? = null
    }

    @Mock private lateinit var mockContext: Context
    @Mock private lateinit var mockResources: Resources
    @Mock private lateinit var mockSharedPrefs: SharedPreferences
    @Mock private lateinit var mockSharedPrefsEditor: SharedPreferences.Editor
    @Mock private lateinit var mockWindowManager: WindowManager

    @Mock private lateinit var mockDisplayEntryPoint: DisplayEntryPoint
    @Mock private lateinit var mockDisplayConfigManager: DisplayConfigManager

    @Mock private lateinit var mockUiEntryPoint: OverlaysEntryPoint
    @Mock private lateinit var mockOverlayMenuPositionDataSource: OverlayMenuPositionDataSource

    @Mock private lateinit var overlayMenuControllerImpl: OverlayMenuControllerImpl

    @dagger.Module
    @dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
    object TestOverlayScaleModule {
        @dagger.Provides
        fun provideOverlayScaleProvider(): io.github.vibhor1102.macrion.core.common.overlays.scale.OverlayScaleProvider =
            object : io.github.vibhor1102.macrion.core.common.overlays.scale.OverlayScaleProvider {
                override val scaleFlow = kotlinx.coroutines.flow.flowOf(1f)
                override fun getScale(): Float = 1f
            }
    }

    @get:Rule
    var hiltAndroidRule: HiltAndroidRule = HiltAndroidRule(this)

    /** The object under tests. */
    private lateinit var overlayMenuController: OverlayMenuTestImpl

    /**
     * Create a mock for the menu view.
     *
     * @param items the menu items
     */
    private fun createMockMenuView(items: Sequence<View>): ComposeOverlayMenuHost {
        val menuView = mock(ComposeOverlayMenuHost::class.java)

        mockWhen(menuView.childCount).thenReturn(items.count())
        items.forEachIndexed { index, item ->
            mockWhen(menuView.findViewById<View>(item.id)).thenReturn(item)
            mockWhen(menuView.getChildAt(index)).thenReturn(item)
        }

        return menuView
    }

    /**
     * Create a mock for a menu item.
     *
     * @param viewId the view identifier for the menu item.
     */
    private fun createMockMenuItemView(@IdRes viewId: Int = 0): OverlayMenuButtonView = mock(OverlayMenuButtonView::class.java).also {
        mockWhen(it.id).thenReturn(viewId)
    }

    /**
     * Mock the views provided by the tested object implementation.
     *
     * @param mockMenu the view for the overlay menu.
     * @param mockOverlay the overlay view.
     */
    private fun mockViewsFromImpl(mockMenu: ComposeOverlayMenuHost = mock(ComposeOverlayMenuHost::class.java), mockOverlay: View? = null) {
        val buttons = (0 until mockMenu.childCount).map { mockMenu.getChildAt(it) as OverlayMenuButtonView }.toMutableList()
        mockWhen(mockMenu.buttons).thenReturn(buttons)
        mockWhen(mockMenu.anchors).thenReturn(mutableMapOf())
        mockWhen(mockMenu.findViewById<ViewGroup>(R.id.menu_items)).thenReturn(mockMenu)
        mockWhen(mockMenu.findViewById<ViewGroup>(R.id.menu_background)).thenReturn(mockMenu)
        mockWhen(mockMenu.context).thenReturn(mockContext)
        mockWhen(mockMenu.isAttachedToWindow).thenReturn(true)
        mockWhen(mockMenu.viewTreeObserver).thenReturn(mock(ViewTreeObserver::class.java))
        mockWhen(overlayMenuControllerImpl.onCreateMenu()).thenReturn(mockMenu)
        mockWhen(overlayMenuControllerImpl.onCreateOverlayView()).thenReturn(mockOverlay)
    }

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)

        // Mock hilt entry points
        mockkStatic(EntryPoints::class)
        every { EntryPoints.get(mockContext, DisplayEntryPoint::class.java) } returns mockDisplayEntryPoint
        every { EntryPoints.get(mockContext, OverlaysEntryPoint::class.java) } returns mockUiEntryPoint

        // Mock Android managers
        mockWhen(mockContext.applicationContext).thenReturn(mockContext)
        mockWhen(mockContext.resources).thenReturn(mockResources)
        mockContext.mockSystemService(WindowManager::class.java, Context.WINDOW_SERVICE, mockWindowManager)
        mockWhen(mockContext.getSharedPreferences(OverlayMenuPositionDataSource.PREFERENCE_NAME, Context.MODE_PRIVATE))
            .thenReturn(mockSharedPrefs)

        // Mock display metrics
        mockWhen(mockDisplayEntryPoint.displayMetrics()).thenReturn(mockDisplayConfigManager)
        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(DEFAULT_DISPLAY_CONFIG)

        // Mock position data source
        mockWhen(mockUiEntryPoint.overlayMenuPositionDataSource()).thenReturn(mockOverlayMenuPositionDataSource)

        // Mock config
        mockWhen(mockResources.getFraction(io.github.vibhor1102.macrion.core.ui.R.dimen.alpha_menu_item_disabled, 1, 1))
            .thenReturn(TEST_DATA_DISABLED_ALPHA)

        // Mock shared prefs editor to verify insertions
        mockWhen(mockSharedPrefs.edit()).thenReturn(mockSharedPrefsEditor)
        mockWhen(mockSharedPrefsEditor.putInt(anyString(), anyInt())).thenReturn(mockSharedPrefsEditor)
    }

    @org.junit.After
    fun tearDown() {
        io.mockk.unmockkStatic(EntryPoints::class)
    }

    @Test
    fun createLifecycle() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        mockViewsFromImpl()

        overlayMenuController.create(mockContext)

        inOrder(overlayMenuControllerImpl).apply {
            verify(overlayMenuControllerImpl).onCreateMenu()
            verify(overlayMenuControllerImpl).onCreateOverlayView()
        }
    }

    @Test
    fun createAddMenuView() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        mockViewsFromImpl(menuView)

        overlayMenuController.create(mockContext)
        overlayMenuController.start()

        val wmAddedView = captureWindowManagerAddedMenuView(mockWindowManager)
        assertEquals(menuView, wmAddedView.view)
    }

    @Test
    fun createAddViews() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        val overlayView = mock(View::class.java)
        mockViewsFromImpl(menuView, overlayView)

        overlayMenuController.create(mockContext)
        overlayMenuController.start()

        val wmAddedView = captureWindowManagerAddedViews(mockWindowManager)
        assertEquals(overlayView, wmAddedView.first.view)
        assertEquals(menuView, wmAddedView.second.view)
    }

    @Test
    fun aMenuDestroyedDuringStartDoesNotShowItsOldWindow() {
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        mockViewsFromImpl(menuView)
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        menu.create(mockContext)
        clearInvocations(menuView)
        doAnswer {
            menu.destroy()
            null
        }.`when`(overlayMenuControllerImpl).onShow()

        menu.start()

        assertEquals(Lifecycle.State.DESTROYED, menu.lifecycle.currentState)
        verify(menuView, never()).visibility = View.VISIBLE
    }

    @Test
    fun getInitialMenuPositionFirstTime() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        mockViewsFromImpl()

        overlayMenuController.create(mockContext)
        overlayMenuController.start()

        val wmAddedView = captureWindowManagerAddedMenuView(mockWindowManager)
        assertEquals("X position should be 0", 0, wmAddedView.params.x)
        assertEquals("Y position should be 0", 0, wmAddedView.params.y)
    }

    @Test
    fun defaultPositionWaitsForBothDimensionsAndIsAppliedOnlyOnce() {
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        mockViewsFromImpl(menuView)
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        menu.create(mockContext)
        val params = captureWindowManagerAddedMenuView(mockWindowManager).params
        val listener = ArgumentCaptor.forClass(View.OnLayoutChangeListener::class.java)
        verify(menuView).addOnLayoutChangeListener(listener.capture())

        mockWhen(menuView.width).thenReturn(100)
        listener.value.onLayoutChange(menuView, 0, 0, 100, 0, 0, 0, 0, 0)
        assertEquals(Point(0, 0), Point(params.x, params.y))

        mockWhen(menuView.height).thenReturn(60)
        listener.value.onLayoutChange(menuView, 0, 0, 100, 60, 0, 0, 100, 0)
        val default = expandedMenuPosition(DEFAULT_DISPLAY_CONFIG.sizePx, Point(100, 60), savedPosition = null)
        assertEquals(default, Point(params.x, params.y))

        mockWhen(menuView.width).thenReturn(150)
        listener.value.onLayoutChange(menuView, 0, 0, 150, 60, 0, 0, 100, 60)
        assertEquals(default, Point(params.x, params.y))
    }

    @Test
    fun hidingAnUnmeasuredToolbarDoesNotSaveThePlaceholderPosition() {
        mockViewsFromImpl()
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        menu.create(mockContext)
        menu.resume()
        menu.finishShowAnimationForTest()

        menu.hide()

        verify(mockOverlayMenuPositionDataSource, never()).saveMenuPosition(anyNonNull(), anyInt())
    }

    @Test
    fun visibleRotationAndTemporaryHideSaveTheirOwnOrientation() {
        val portrait = DEFAULT_DISPLAY_CONFIG.copy(orientation = Configuration.ORIENTATION_PORTRAIT)
        val landscape = portrait.copy(
            orientation = Configuration.ORIENTATION_LANDSCAPE,
            sizePx = Point(600, 800),
            rotation = Surface.ROTATION_90,
        )
        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(portrait)
        mockWhen(mockOverlayMenuPositionDataSource.loadMenuPosition(portrait.orientation)).thenReturn(Point(80, 140))
        mockWhen(mockOverlayMenuPositionDataSource.loadMenuPosition(landscape.orientation)).thenReturn(Point(160, 70))
        mockViewsFromImpl()
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        menu.create(mockContext)
        menu.resume()
        menu.finishShowAnimationForTest()

        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(landscape)
        menu.changeOrientation()
        menu.hide()

        verify(mockOverlayMenuPositionDataSource).saveMenuPosition(Point(80, 140), portrait.orientation)
        verify(mockOverlayMenuPositionDataSource).saveMenuPosition(Point(160, 70), landscape.orientation)
    }

    @Test
    fun aLandscapeNativeDisplayKeepsItsStoredToolbarPositions() {
        val natural = DEFAULT_DISPLAY_CONFIG.copy(
            orientation = Configuration.ORIENTATION_LANDSCAPE,
            sizePx = Point(800, 600),
            rotation = Surface.ROTATION_0,
        )
        val rotated = natural.copy(
            orientation = Configuration.ORIENTATION_PORTRAIT,
            sizePx = Point(600, 800),
            rotation = Surface.ROTATION_90,
        )
        val naturalSlot = Configuration.ORIENTATION_PORTRAIT
        val rotatedSlot = Configuration.ORIENTATION_LANDSCAPE
        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(natural)
        mockWhen(mockOverlayMenuPositionDataSource.loadMenuPosition(naturalSlot)).thenReturn(Point(80, 140))
        mockWhen(mockOverlayMenuPositionDataSource.loadMenuPosition(rotatedSlot)).thenReturn(Point(160, 70))
        mockViewsFromImpl()
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        menu.create(mockContext)
        menu.resume()
        menu.finishShowAnimationForTest()

        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(rotated)
        menu.changeOrientation()
        menu.hide()

        verify(mockOverlayMenuPositionDataSource).saveMenuPosition(Point(80, 140), naturalSlot)
        verify(mockOverlayMenuPositionDataSource).saveMenuPosition(Point(160, 70), rotatedSlot)
    }

    @Test
    fun aHiddenToolbarCannotOverwriteSharedPositionsDuringRotationAndDestruction() {
        val portrait = DEFAULT_DISPLAY_CONFIG.copy(orientation = Configuration.ORIENTATION_PORTRAIT)
        val landscape = portrait.copy(
            orientation = Configuration.ORIENTATION_LANDSCAPE,
            sizePx = Point(600, 800),
            rotation = Surface.ROTATION_90,
        )
        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(portrait)
        mockWhen(mockOverlayMenuPositionDataSource.loadMenuPosition(portrait.orientation)).thenReturn(Point(80, 140))
        mockWhen(mockOverlayMenuPositionDataSource.loadMenuPosition(landscape.orientation)).thenReturn(Point(160, 70))
        mockViewsFromImpl()
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        menu.create(mockContext)

        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(landscape)
        menu.changeOrientation()
        menu.destroy()

        verify(mockOverlayMenuPositionDataSource, never()).saveMenuPosition(anyNonNull(), anyInt())
    }

    @Test
    fun restoreMenuPositionOnLeftEdge() {
        mockWhen(mockOverlayMenuPositionDataSource.loadMenuPosition(anyInt()))
            .thenReturn(Point(0, 42))
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        mockViewsFromImpl()

        overlayMenuController.create(mockContext)
        overlayMenuController.start()

        val wmAddedView = captureWindowManagerAddedMenuView(mockWindowManager)
        assertEquals("X position should remain on the left edge", 0, wmAddedView.params.x)
        assertEquals("Y position should be restored", 42, wmAddedView.params.y)
    }

    @Test
    fun restoreMenuPositionOnTopEdge() {
        mockWhen(mockOverlayMenuPositionDataSource.loadMenuPosition(anyInt()))
            .thenReturn(Point(84, 0))
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        mockViewsFromImpl()

        overlayMenuController.create(mockContext)
        overlayMenuController.start()

        val wmAddedView = captureWindowManagerAddedMenuView(mockWindowManager)
        assertEquals("X position should be restored", 84, wmAddedView.params.x)
        assertEquals("Y position should remain on the top edge", 0, wmAddedView.params.y)
    }

    @Test
    fun hideCancelsPendingResumeAndPreservesTheStateToRestore() {
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        mockViewsFromImpl(menuView)
        mockWhen(menuView.isAttachedToWindow).thenReturn(false)
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        menu.create(mockContext)
        menu.resume()

        val posted = ArgumentCaptor.forClass(Runnable::class.java)
        verify(menuView).post(posted.capture())
        assertEquals(Lifecycle.State.RESUMED, menu.stateToRestoreAfterHide)

        menu.hide()
        verify(menuView).removeCallbacks(posted.value)
        mockWhen(menuView.isAttachedToWindow).thenReturn(true)
        posted.value.run()

        assertEquals(Lifecycle.State.CREATED, menu.lifecycle.currentState)
        verify(overlayMenuControllerImpl, never()).onShow()

        menu.resume()
        verify(overlayMenuControllerImpl).onShow()
    }

    @Test
    fun temporaryHideOfExpandedToolbarCommitsBeforeRestore() {
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        mockViewsFromImpl(menuView)
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        menu.create(mockContext)
        menu.resume()
        menu.finishShowAnimationForTest()

        menu.hide()
        assertEquals(Lifecycle.State.CREATED, menu.lifecycle.currentState)
        verify(menuView, atLeastOnce()).visibility = View.GONE

        menu.resume()
        assertEquals(Lifecycle.State.STARTED, menu.lifecycle.currentState)
        verify(overlayMenuControllerImpl, times(2)).onShow()
    }

    @Test
    fun resumeReversesThePendingNavigationHide() {
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        mockViewsFromImpl(menuView)
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        menu.create(mockContext)
        menu.resume()
        menu.finishShowAnimationForTest()
        menu.stop()
        assertEquals(Lifecycle.State.CREATED, menu.stateToRestoreAfterHide)
        clearInvocations(menuView)

        menu.resume()

        verify(menuView, atLeastOnce()).visibility = View.VISIBLE
        assertEquals(Lifecycle.State.RESUMED, menu.stateToRestoreAfterHide)
    }

    @Test
    fun temporaryHideRestoresTuckedTabAtTheSamePosition() {
        mockWhen(mockResources.displayMetrics).thenReturn(DisplayMetrics().apply { density = 1f })
        mockWhen(mockOverlayMenuPositionDataSource.loadMenuPosition(anyInt()))
            .thenReturn(Point(600, 42))
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        mockViewsFromImpl(menuView)
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)

        menu.create(mockContext)
        menu.start()
        menu.tuckMenu()
        val params = captureWindowManagerAddedMenuView(mockWindowManager).params
        val tuckedPosition = Point(params.x, params.y)
        assertEquals(Point(TEST_DATA_DISPLAY_WIDTH - 24, 42), tuckedPosition)

        clearInvocations(menuView, mockOverlayMenuPositionDataSource)
        menu.hide()
        assertEquals(Lifecycle.State.CREATED, menu.lifecycle.currentState)
        verify(menuView, atLeastOnce()).visibility = View.GONE
        menu.resume()

        assertEquals(true, menu.isMenuTucked)
        assertEquals(tuckedPosition, Point(params.x, params.y))
        verify(menuView, never()).isTucked = false
        verify(menuView, atLeastOnce()).visibility = View.VISIBLE
        verifyNoInteractions(mockOverlayMenuPositionDataSource)
    }

    @Test
    fun tuckedTabIgnoresTouchReleaseAfterDisplaySizeChanges() {
        mockWhen(mockResources.displayMetrics).thenReturn(DisplayMetrics().apply { density = 1f })
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        mockViewsFromImpl(menuView)
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        menu.create(mockContext)
        menu.start()
        menu.tuckMenu()

        val touchCaptor = argumentCaptor<(MotionEvent) -> Boolean>()
        verify(menuView).onTuckedTouch = touchCaptor.capture()
        val touch = touchCaptor.firstValue
        val down = mock(MotionEvent::class.java)
        val up = mock(MotionEvent::class.java)
        mockWhen(down.actionMasked).thenReturn(MotionEvent.ACTION_DOWN)
        mockWhen(up.actionMasked).thenReturn(MotionEvent.ACTION_UP)

        touch(down)
        menu.dispatchDisplaySizeChangedForTest()
        touch(up)
        verify(menuView, never()).performClick()

        touch(down)
        touch(up)
        verify(menuView).performClick()
    }

    @Test
    fun secondFingerCancelsATuckedTabGestureUntilTheNextTouch() {
        mockWhen(mockResources.displayMetrics).thenReturn(DisplayMetrics().apply { density = 1f })
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        mockViewsFromImpl(menuView)
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        menu.create(mockContext)
        menu.start()
        menu.tuckMenu()

        val touchCaptor = argumentCaptor<(MotionEvent) -> Boolean>()
        verify(menuView).onTuckedTouch = touchCaptor.capture()
        val handleTouch = touchCaptor.firstValue
        fun touch(action: Int) {
            val event = mock(MotionEvent::class.java)
            mockWhen(event.actionMasked).thenReturn(action)
            assertTrue(handleTouch(event))
        }

        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_POINTER_DOWN)
        touch(MotionEvent.ACTION_MOVE)
        touch(MotionEvent.ACTION_POINTER_UP)
        touch(MotionEvent.ACTION_UP)
        verify(menuView, never()).performClick()

        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_UP)
        verify(menuView).performClick()
    }

    @Test
    fun tuckedTabStaysWithinDisplayAndPullsTowardEnabledDismissTarget() {
        val geometry = TuckedMenuGeometry(Point(800, 600), density = 1f)
        val atEdge = geometry.drag(rawX = 400f, rawY = 530f, y = 590f, dismissTargetDensity = null)
        assertEquals(TuckedMenuGeometry.DragPosition(776, 544, false, false), atEdge)

        val atTarget = geometry.drag(rawX = 400f, rawY = 530f, y = 590f, dismissTargetDensity = 1f)
        assertEquals(TuckedMenuGeometry.DragPosition(388, 502, false, true), atTarget)

        val outsideTarget = geometry.drag(rawX = 100f, rawY = 100f, y = -4f, dismissTargetDensity = 1f)
        assertEquals(TuckedMenuGeometry.DragPosition(0, 0, true, false), outsideTarget)
    }

    @Test
    fun expandedPositionUsesScaledButtonSizeAndKeepsSavedPositionInBounds() {
        val display = Point(800, 600)
        val menu = estimatedExpandedMenuSize(measuredWidth = 60, visibleButtons = 3, density = 1.5f)

        assertEquals(Point(84, 228), menu)
        assertEquals(Point(358, 72), expandedMenuPosition(display, menu, savedPosition = null))
        assertEquals(Point(716, 372), expandedMenuPosition(display, menu, savedPosition = Point(900, 500)))
        assertEquals(Point(0, 0), expandedMenuPosition(Point(80, 100), menu, savedPosition = Point(40, 40)))
    }

    @Test
    fun dismissalAttractionKeepsTheTabOnScreenWhenTheDisplayIsNarrowerThanTheTab() {
        val geometry = TuckedMenuGeometry(Point(20, 600), density = 1f)

        val atTarget = geometry.drag(rawX = 10f, rawY = 530f, y = 590f, dismissTargetDensity = 1f)

        assertEquals(0, atTarget.x)
        assertTrue(atTarget.hoveringDismiss)
    }

    @Test
    fun setupViewClickListeners() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val menuItems = sequenceOf(
            createMockMenuItemView(),
            createMockMenuItemView(),
            createMockMenuItemView()
        )
        mockViewsFromImpl(createMockMenuView(menuItems))

        overlayMenuController.create(mockContext)

        menuItems.forEach { verify(it).setOnClickListener(any()) }
    }

    @Test
    fun setupMoveItemTouchListener() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val moveItem = createMockMenuItemView(R.id.btn_move)
        val menuItems = sequenceOf(
            createMockMenuItemView(),
            moveItem,
            createMockMenuItemView()
        )
        mockViewsFromImpl(createMockMenuView(menuItems))

        overlayMenuController.create(mockContext)

        verify(moveItem).setOnTouchListener(any())
    }

    @Test
    fun setupHideItemTouchListener() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val hideItem = createMockMenuItemView(R.id.btn_hide_overlay)
        val menuItems = sequenceOf(
            createMockMenuItemView(),
            hideItem,
            createMockMenuItemView()
        )
        mockViewsFromImpl(createMockMenuView(menuItems))

        overlayMenuController.create(mockContext)

        verify(hideItem).setOnClickListener(any())
    }

    @Test
    fun hideOverlay_persistsAcrossOrientationChange() {
        val testController = OverlayMenuTestImpl(overlayMenuControllerImpl, recreateOverlayViewOnRotation = true)
        val hideItem = createMockMenuItemView(R.id.btn_hide_overlay)
        val menuItems = sequenceOf(
            createMockMenuItemView(),
            hideItem,
            createMockMenuItemView()
        )
        val overlayView1 = mock(View::class.java)
        val overlayView2 = mock(View::class.java)
        mockViewsFromImpl(createMockMenuView(menuItems), overlayView1)
        mockWhen(overlayMenuControllerImpl.onCreateOverlayView())
            .thenReturn(overlayView1)
            .thenReturn(overlayView2)

        val clickCaptor = org.mockito.ArgumentCaptor.forClass(View.OnClickListener::class.java)
        testController.create(mockContext)
        testController.start()
        testController.resume()
        // Compose's animation clock is not advanced by Robolectric; model its completed lifecycle.
        testController.finishShowAnimationForTest()

        verify(hideItem).setOnClickListener(clickCaptor.capture())
        // Click to toggle overlay visibility off
        clickCaptor.value.onClick(hideItem)
        assertEquals(false, testController.isUserOverlayVisibleForTest())
        verify(hideItem).setImageResource(io.github.vibhor1102.macrion.core.ui.R.drawable.ic_visible_off)

        // Rotate
        testController.changeOrientation()

        // User overlay visibility remains false
        assertEquals(false, testController.isUserOverlayVisibleForTest())
        verify(overlayView2, atLeastOnce()).visibility = View.GONE
    }

    @Test
    fun restoringTheToolbarKeepsAPreviewHiddenByTheUser() {
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val hideItem = createMockMenuItemView(R.id.btn_hide_overlay)
        val preview = mock(View::class.java)
        mockViewsFromImpl(createMockMenuView(sequenceOf(hideItem)), preview)
        menu.create(mockContext)
        menu.resume()
        menu.finishShowAnimationForTest()

        val listener = argumentCaptor<View.OnClickListener>()
        verify(hideItem).setOnClickListener(listener.capture())
        listener.firstValue.onClick(hideItem)

        clearInvocations(preview)
        menu.hide()
        menu.resume()
        menu.finishShowAnimationForTest()

        verify(preview, never()).visibility = View.VISIBLE
        listener.firstValue.onClick(hideItem)
        verify(preview).visibility = View.VISIBLE
    }

    @Test
    fun rotatingKeepsAPreviewHiddenByTheEditor() {
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl, recreateOverlayViewOnRotation = true)
        val preview = mock(View::class.java)
        val rotatedPreview = mock(View::class.java)
        mockViewsFromImpl(mockOverlay = preview)
        mockWhen(overlayMenuControllerImpl.onCreateOverlayView()).thenReturn(preview, rotatedPreview)
        menu.create(mockContext)
        menu.start()
        menu.requestPreviewVisibility(false)

        menu.changeOrientation()

        verify(rotatedPreview, atLeastOnce()).visibility = View.GONE
        verify(rotatedPreview, never()).visibility = View.VISIBLE
    }

    @Test
    fun restoringTheToolbarShowsANonAnimatedPreviewAgain() {
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl, animatePreview = false)
        val preview = mock(View::class.java)
        mockViewsFromImpl(mockOverlay = preview)
        menu.create(mockContext)
        menu.start()
        menu.hide()

        clearInvocations(preview)
        menu.start()

        verify(preview).visibility = View.VISIBLE
    }

    @Test
    fun rotatingThePreviewDisposesThePreviousCompositionWithTheToolbarStillAlive() {
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl, recreateOverlayViewOnRotation = true)
        val toolbar = mock(ComposeOverlayMenuHost::class.java)
        val previousPreview = mock(ComposeView::class.java)
        val rotatedPreview = mock(ComposeView::class.java)
        mockViewsFromImpl(toolbar, previousPreview)
        mockWhen(overlayMenuControllerImpl.onCreateOverlayView()).thenReturn(previousPreview, rotatedPreview)
        menu.create(mockContext)
        menu.start()

        clearInvocations(mockWindowManager, previousPreview)
        menu.changeOrientation()

        inOrder(mockWindowManager, previousPreview).apply {
            verify(mockWindowManager).removeView(previousPreview)
            verify(previousPreview).disposeComposition()
            verify(mockWindowManager).removeView(toolbar)
            verify(mockWindowManager).addView(eq(rotatedPreview), any(WindowManager.LayoutParams::class.java))
            verify(mockWindowManager).addView(eq(toolbar), any(WindowManager.LayoutParams::class.java))
        }
        verify(rotatedPreview, never()).disposeComposition()
        assertEquals(Lifecycle.State.STARTED, menu.lifecycle.currentState)
    }

    @Test
    fun toolbarRejectionAfterRotationClosesTheReplacementPreview() {
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl, recreateOverlayViewOnRotation = true)
        val toolbar = mock(ComposeOverlayMenuHost::class.java)
        val previousPreview = mock(ComposeView::class.java)
        val rotatedPreview = mock(ComposeView::class.java)
        mockViewsFromImpl(toolbar, previousPreview)
        mockWhen(overlayMenuControllerImpl.onCreateOverlayView()).thenReturn(previousPreview, rotatedPreview)
        menu.create(mockContext)
        menu.start()

        doThrow(WindowManager.BadTokenException("expired overlay token"))
            .`when`(mockWindowManager).addView(eq(toolbar), any(WindowManager.LayoutParams::class.java))
        menu.changeOrientation()

        verify(previousPreview).disposeComposition()
        verify(mockWindowManager).removeViewImmediate(rotatedPreview)
        assertEquals(Lifecycle.State.DESTROYED, menu.lifecycle.currentState)
    }

    @Test
    fun sameOrientationResizeDoesNotSaveRotationPositionOrRecreateOverlay() {
        val testController = OverlayMenuTestImpl(overlayMenuControllerImpl, recreateOverlayViewOnRotation = true)
        mockViewsFromImpl(mock(ComposeOverlayMenuHost::class.java), mock(View::class.java))
        testController.create(mockContext)
        clearInvocations(mockSharedPrefs)

        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(
            DEFAULT_DISPLAY_CONFIG.copy(sizePx = Point(400, 600)),
        )
        testController.changeDisplaySize()

        verify(mockSharedPrefs, never()).edit()
        verify(overlayMenuControllerImpl, times(1)).onCreateOverlayView()
    }

    @Test
    fun changeOrientation_whenStopped_isDeferredUntilStart() {
        val testController = OverlayMenuTestImpl(overlayMenuControllerImpl, recreateOverlayViewOnRotation = true)
        val overlayView1 = mock(View::class.java)
        val overlayView2 = mock(View::class.java)
        mockViewsFromImpl(mock(ComposeOverlayMenuHost::class.java), overlayView1)
        mockWhen(overlayMenuControllerImpl.onCreateOverlayView())
            .thenReturn(overlayView1)
            .thenReturn(overlayView2)

        testController.create(mockContext)

        // Simulate display rotation to landscape
        val landscapeDisplayConfig = DisplayConfig(
            sizePx = Point(TEST_DATA_DISPLAY_HEIGHT, TEST_DATA_DISPLAY_WIDTH),
            orientation = 1,
            safeInsetTopPx = 0,
            roundedCorners = emptyMap(),
        )
        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(landscapeDisplayConfig)

        // Rotation occurs while stopped in background
        testController.changeOrientation()

        // overlayView2 should NOT be created yet while stopped
        verify(overlayMenuControllerImpl, times(1)).onCreateOverlayView()

        // Now restarted/brought back to foreground
        testController.start()

        // overlayView2 should now be created upon start()
        verify(overlayMenuControllerImpl, times(2)).onCreateOverlayView()
    }

    @Test
    fun restoringAfterRotationWaitsForTheMenuWindowToReattach() {
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl, recreateOverlayViewOnRotation = true)
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        mockViewsFromImpl(menuView, mock(View::class.java))
        menu.create(mockContext)

        var attached = true
        mockWhen(menuView.isAttachedToWindow).thenAnswer { attached }
        doAnswer {
            attached = false
            null
        }.`when`(mockWindowManager).addView(eq(menuView), any(WindowManager.LayoutParams::class.java))
        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(
            DEFAULT_DISPLAY_CONFIG.copy(sizePx = Point(600, 800), orientation = Configuration.ORIENTATION_LANDSCAPE),
        )
        menu.changeOrientation()
        menu.resume()

        verify(overlayMenuControllerImpl, never()).onShow()
        assertEquals(Lifecycle.State.CREATED, menu.lifecycle.currentState)
        assertEquals(Lifecycle.State.RESUMED, menu.stateToRestoreAfterHide)

        val posted = ArgumentCaptor.forClass(Runnable::class.java)
        verify(menuView).post(posted.capture())
        attached = true
        posted.value.run()

        verify(overlayMenuControllerImpl).onShow()
        assertEquals(Lifecycle.State.STARTED, menu.lifecycle.currentState)
        assertEquals(Lifecycle.State.RESUMED, menu.stateToRestoreAfterHide)
    }

    @Test
    fun destroy_removeView() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        mockViewsFromImpl(menuView)
        overlayMenuController.create(mockContext)

        overlayMenuController.destroy()

        verify(mockWindowManager).removeView(menuView)
    }

    @Test
    fun rejectedToolbarRemovesTheWindowItAlreadyAdded() {
        val menu = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        val overlayView = mock(View::class.java)
        mockViewsFromImpl(menuView, overlayView)
        doThrow(WindowManager.BadTokenException("expired overlay token"))
            .`when`(mockWindowManager).addView(eq(menuView), any(WindowManager.LayoutParams::class.java))

        menu.create(mockContext)

        verify(mockWindowManager).removeViewImmediate(overlayView)
        assertEquals(Lifecycle.State.DESTROYED, menu.lifecycle.currentState)
    }

    @Test
    fun destroy_removesPendingWindowsBeforeDestroyingLifecycle() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        val overlayView = mock(View::class.java)
        mockViewsFromImpl(menuView, overlayView)
        mockWhen(menuView.isAttachedToWindow).thenReturn(false)
        overlayMenuController.create(mockContext)

        doAnswer {
            assertEquals(Lifecycle.State.CREATED, overlayMenuController.lifecycle.currentState)
            null
        }.`when`(mockWindowManager).removeViewImmediate(any(View::class.java))

        overlayMenuController.destroy()

        verify(mockWindowManager).removeViewImmediate(menuView)
        verify(mockWindowManager).removeViewImmediate(overlayView)
        assertEquals(Lifecycle.State.DESTROYED, overlayMenuController.lifecycle.currentState)
    }

    @Test
    fun destroy_removeAllViews() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val menuView = mock(ComposeOverlayMenuHost::class.java)
        val overlayView = mock(View::class.java)
        mockViewsFromImpl(menuView, overlayView)
        mockWhen(overlayView.isAttachedToWindow).thenReturn(true)
        overlayMenuController.create(mockContext)

        overlayMenuController.destroy()

        verify(mockWindowManager).removeView(menuView)
        verify(mockWindowManager).removeView(overlayView)
    }

    @Test
    fun setMenuItemDisabledNotClickable() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val item = createMockMenuItemView(42)
        mockViewsFromImpl(createMockMenuView(sequenceOf(
            createMockMenuItemView(),
            item,
        )))
        overlayMenuController.create(mockContext)

        overlayMenuController.publicSetMenuItemViewEnabled(item, false, false)

        verify(item).isEnabled = false
        verify(item).alpha = TEST_DATA_DISABLED_ALPHA
    }

    @Test
    fun setMenuItemDisabledClickable() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val item = createMockMenuItemView(42)
        mockViewsFromImpl(createMockMenuView(sequenceOf(
            createMockMenuItemView(),
            item,
        )))
        overlayMenuController.create(mockContext)

        overlayMenuController.publicSetMenuItemViewEnabled(item, false, true)

        verify(item).isEnabled = true
        verify(item).alpha = TEST_DATA_DISABLED_ALPHA
    }

    @Test
    fun setMenuItemEnabled() {
        overlayMenuController = OverlayMenuTestImpl(overlayMenuControllerImpl)
        val item = createMockMenuItemView(51)
        mockViewsFromImpl(createMockMenuView(sequenceOf(
            createMockMenuItemView(),
            item,
        )))
        overlayMenuController.create(mockContext)

        overlayMenuController.publicSetMenuItemViewEnabled(item, true)

        verify(item).isEnabled = true
        verify(item).alpha = 1f
    }
}
