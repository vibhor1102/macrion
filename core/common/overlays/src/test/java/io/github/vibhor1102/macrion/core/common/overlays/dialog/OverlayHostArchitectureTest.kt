package io.github.vibhor1102.macrion.core.common.overlays.dialog

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentDialog
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sun.management.ThreadMXBean
import io.github.vibhor1102.macrion.core.common.overlays.ComposeFrameRule
import io.github.vibhor1102.macrion.core.common.overlays.base.BaseOverlay
import io.github.vibhor1102.macrion.core.common.overlays.base.Overlay
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.NavBarDialog
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.NavBarDialogContent
import io.github.vibhor1102.macrion.core.common.overlays.manager.KeyguardStateDataSource
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.common.OverlayMenuPositionDataSource
import io.github.vibhor1102.macrion.core.common.overlays.testutils.anyNotNull
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.lang.management.ManagementFactory

@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
@LooperMode(LooperMode.Mode.PAUSED)
class OverlayHostArchitectureTest {

    @get:Rule
    val frameRule = ComposeFrameRule()

    private lateinit var baseContext: Context
    private lateinit var trackingContext: Context
    private lateinit var windowManager: WindowManager
    private lateinit var overlayManager: OverlayManager
    private lateinit var displayConfigManager: DisplayConfigManager

    private var hostCreations = 0
    private var hostShowAttempts = 0
    private var hostHideCalls = 0
    private var hostDismissCalls = 0
    private var failNextHostShow = false

    @Before
    fun setUp() {
        OverlayHostOptimizations.sharedDialogWindowEnabled = false
        OverlayHostOptimizations.retainNavBarTabCompositionsEnabled = false
        hostCreations = 0
        hostShowAttempts = 0
        hostHideCalls = 0
        hostDismissCalls = 0
        failNextHostShow = false

        baseContext = ApplicationProvider.getApplicationContext<Application>()
        windowManager = baseContext.getSystemService(WindowManager::class.java)
        trackingContext = baseContext

        val mockDisplayManager = Mockito.mock(DisplayManager::class.java)
        val mockDisplay = Mockito.mock(Display::class.java)
        val mockPrefs = Mockito.mock(SharedPreferences::class.java)
        val mockEditor = Mockito.mock(SharedPreferences.Editor::class.java)
        val mockContext = Mockito.mock(Context::class.java)
        val keyguardSource = Mockito.mock(KeyguardStateDataSource::class.java)
        val settings = Mockito.mock(SettingsRepository::class.java)

        Mockito.`when`(mockContext.getSystemService(DisplayManager::class.java)).thenReturn(mockDisplayManager)
        Mockito.`when`(mockContext.getSharedPreferences(anyNotNull(), Mockito.anyInt())).thenReturn(mockPrefs)
        Mockito.`when`(mockPrefs.edit()).thenReturn(mockEditor)
        Mockito.`when`(mockEditor.putInt(Mockito.anyString(), Mockito.anyInt())).thenReturn(mockEditor)
        Mockito.`when`(mockDisplayManager.getDisplay(0)).thenReturn(mockDisplay)
        Mockito.`when`(keyguardSource.isKeyguardVisibleFlow).thenReturn(MutableStateFlow(false))
        Mockito.`when`(keyguardSource.isKeyguardVisible()).thenReturn(false)
        Mockito.`when`(settings.showOverlaysOnLockScreenFlow).thenReturn(MutableStateFlow(false))
        Mockito.`when`(settings.showOverlaysOnLockScreen()).thenReturn(false)

        displayConfigManager = DisplayConfigManager(mockContext)
        overlayManager = OverlayManager(
            displayConfigManager = displayConfigManager,
            menuPositionDataSource = OverlayMenuPositionDataSource(mockContext),
            keyguardStateDataSource = keyguardSource,
            settingsRepository = settings,
            mainDispatcher = Dispatchers.Unconfined,
        )
        overlayManager.setDialogHostFactoryForTesting { ctx, theme ->
            hostCreations++
            OverlayDialogHost(
                context = ctx,
                dialogTheme = theme,
                createDialog = { dCtx, dTheme ->
                    object : ComponentDialog(dCtx, dTheme) {
                        override fun hide() {
                            hostHideCalls++
                            super.hide()
                        }

                        override fun dismiss() {
                            hostDismissCalls++
                            super.dismiss()
                        }
                    }
                },
                showOverlay = { dialog ->
                    hostShowAttempts++
                    if (failNextHostShow) {
                        failNextHostShow = false
                        false
                    } else {
                        with(OverlayManager) { dialog.tryShowAsOverlay() }
                    }
                },
            )
        }
    }

    @After
    fun tearDown() {
        overlayManager.closeAll(trackingContext)
        OverlayHostOptimizations.sharedDialogWindowEnabled = false
        OverlayHostOptimizations.retainNavBarTabCompositionsEnabled = false
    }

    @Test
    fun sharedDialogHostReusesOneWindowForDeepStackAndRoutesBackToTop() {
        OverlayHostOptimizations.sharedDialogWindowEnabled = true
        val dialogs = (1..5).map { TestOverlayDialog("D$it", overlayManager) }

        dialogs.forEachIndexed { idx, dlg ->
            overlayManager.navigateTo(trackingContext, dlg, hideCurrent = idx > 0)
        }
        frameRule.pumpFrames()

        assertEquals("Five contiguous dialogs should create exactly 1 host window", 1, hostCreations)
        assertEquals("Host window should be shown only once", 1, hostShowAttempts)
        assertEquals("Host window should never be hidden on push", 0, hostHideCalls)
        assertEquals("Host window should not be dismissed while stack is live", 0, hostDismissCalls)

        val sharedHost = dialogs.first().hostedDialogHost
        assertNotNull(sharedHost)
        dialogs.forEach { assertSame(sharedHost, it.hostedDialogHost) }
        assertEquals(Lifecycle.State.RESUMED, dialogs.last().lifecycle.currentState)
        dialogs.dropLast(1).forEach {
            assertEquals(Lifecycle.State.CREATED, it.lifecycle.currentState)
        }

        // Pressing back on the shared host dialog must target the TOP dialog (D5), not D1.
        sharedHost!!.dialog.onBackPressedDispatcher.onBackPressed()
        assertEquals(Lifecycle.State.DESTROYED, dialogs.last().lifecycle.currentState)
        assertEquals(Lifecycle.State.RESUMED, dialogs[3].lifecycle.currentState)
        assertEquals("Host window must stay alive after popping D5", 0, hostDismissCalls)

        // Pop remaining dialogs cleanly.
        repeat(4) {
            overlayManager.navigateUp(trackingContext)
        }
        assertTrue(overlayManager.isEmpty())
        assertEquals("Host window must dismiss once last dialog pops", 1, hostDismissCalls)
    }

    @Test
    fun sharedDialogHostPreservesZOrderSegmentAcrossNonDialogOverlay() {
        OverlayHostOptimizations.sharedDialogWindowEnabled = true

        val parentDialog = TestOverlayDialog("Parent")
        val menuOverlay = TestNonDialogOverlay()
        val childDialog = TestOverlayDialog("Child")

        overlayManager.navigateTo(trackingContext, parentDialog, hideCurrent = false)
        overlayManager.navigateTo(trackingContext, menuOverlay, hideCurrent = false)
        overlayManager.navigateTo(trackingContext, childDialog, hideCurrent = false)

        assertEquals(
            "Interleaving a non-dialog overlay must create a second host segment for exact OS z-order",
            2,
            hostCreations,
        )
        assertTrue(parentDialog.hostedDialogHost !== childDialog.hostedDialogHost)

        overlayManager.closeAll(trackingContext)
        assertEquals(2, hostDismissCalls)
    }

    @Test
    fun sharedDialogHostHandlesRejectedWindowTokenSafely() {
        OverlayHostOptimizations.sharedDialogWindowEnabled = true
        failNextHostShow = true

        val dlg = TestOverlayDialog("Rejected")
        overlayManager.navigateTo(trackingContext, dlg, hideCurrent = false)

        assertEquals(Lifecycle.State.DESTROYED, dlg.lifecycle.currentState)
        assertTrue(overlayManager.isEmpty())
        assertEquals(1, hostCreations)
        assertEquals(1, hostShowAttempts)
        assertEquals(1, hostDismissCalls)
    }

    @Test
    fun sharedDialogHostPreservesZOrderOnOutOfOrderRebuild() {
        OverlayHostOptimizations.sharedDialogWindowEnabled = true
        val a = TestOverlayDialog("A", overlayManager)
        val b = TestOverlayDialog("B", overlayManager)
        val c = TestOverlayDialog("C", overlayManager)

        overlayManager.navigateTo(trackingContext, a, hideCurrent = false)
        overlayManager.navigateTo(trackingContext, b, hideCurrent = false)
        overlayManager.navigateTo(trackingContext, c, hideCurrent = false)

        val host = a.hostedDialogHost!!
        assertEquals(3, host.rootChildCountForTesting)

        // Detach A and B for rebuild, then reattach B before A (out-of-order).
        host.detachEntry(a, forRebuild = true)
        host.detachEntry(b, forRebuild = true)

        val newB = FrameLayout(trackingContext)
        val newA = FrameLayout(trackingContext)
        val cView = host.rootChildAtForTesting(0)

        host.attachEntry(b, newB)
        host.attachEntry(a, newA)

        assertEquals(3, host.rootChildCountForTesting)
        assertSame("A must remain at bottom (index 0)", newA, host.rootChildAtForTesting(0))
        assertSame("B must remain in middle (index 1)", newB, host.rootChildAtForTesting(1))
        assertSame("C must remain on top (index 2)", cView, host.rootChildAtForTesting(2))

        overlayManager.closeAll(trackingContext)
        assertEquals(1, hostDismissCalls)
    }

    @Test
    fun sharedDialogHostDismissesOnEarlyFinishInOnCreateView() {
        OverlayHostOptimizations.sharedDialogWindowEnabled = true
        val earlyFinishDialog = object : OverlayDialog() {
            override fun onCreateView(): ViewGroup {
                finish()
                return FrameLayout(context)
            }
        }

        overlayManager.navigateTo(trackingContext, earlyFinishDialog, hideCurrent = false)

        assertEquals(Lifecycle.State.DESTROYED, earlyFinishDialog.lifecycle.currentState)
        assertTrue(overlayManager.isEmpty())
        assertEquals(1, hostCreations)
        assertEquals("Host window must be dismissed when first dialog finishes before attach", 1, hostDismissCalls)
    }

    @Test
    fun retainedNavBarTabDoesNotOverwriteActiveModalWhileStopped() {
        OverlayHostOptimizations.retainNavBarTabCompositionsEnabled = true
        val controller = TestNavBarDialog(trackingContext)
        val container = CountingFrameLayout(trackingContext)
        val tabA = CountingTabContent(baseContext, emptyList(), {}, {}, {})
        val tabB = CountingTabContent(baseContext, emptyList(), {}, {}, {})
        tabA.create(controller, container, 0)
        tabB.create(controller, container, 1)

        tabA.start()
        tabA.resume()
        val modalA: @androidx.compose.runtime.Composable () -> Unit = {}
        val modalB: @androidx.compose.runtime.Composable () -> Unit = {}
        tabA.activeModal = modalA
        assertSame(modalA, controller.activeModal)

        // Switch to tabB; tabA is now stopped (CREATED) and retained.
        tabA.pause()
        tabA.stop()
        tabB.start()
        tabB.resume()
        tabB.activeModal = modalB
        assertSame(modalB, controller.activeModal)

        // Stale callback from stopped tabA must NOT overwrite visible tabB's modal.
        tabA.activeModal = modalA
        assertSame(modalB, controller.activeModal)

        tabA.destroy()
        tabB.destroy()
    }

    @Test
    fun flagOffActiveModalSetterPreservesOriginalPreStartBehavior() {
        OverlayHostOptimizations.retainNavBarTabCompositionsEnabled = false
        val controller = TestNavBarDialog(trackingContext)
        val container = CountingFrameLayout(trackingContext)
        val tab = CountingTabContent(baseContext, emptyList(), {}, {}, {})
        tab.create(controller, container, 0)

        // Tab is only CREATED (not STARTED). Flag-off must preserve original direct write behavior.
        val modal: @androidx.compose.runtime.Composable () -> Unit = {}
        tab.activeModal = modal
        assertSame(modal, controller.activeModal)

        tab.destroy()
    }

    @Test
    fun sharedDialogHostSplitsSegmentsWhenDialogThemeDiffers() {
        OverlayHostOptimizations.sharedDialogWindowEnabled = true
        val appTheme = io.github.vibhor1102.macrion.core.ui.R.style.AppTheme
        val customTheme = android.R.style.Theme_Material_Light_Dialog
        val displayEntryPoint = Mockito.mock(io.github.vibhor1102.macrion.core.display.di.DisplayEntryPoint::class.java)
        Mockito.`when`(displayEntryPoint.displayMetrics()).thenReturn(displayConfigManager)

        Mockito.mockStatic(dagger.hilt.EntryPoints::class.java).use { mockedEntryPoints ->
            mockedEntryPoints.`when`<Any> {
                dagger.hilt.EntryPoints.get(
                    Mockito.any(),
                    Mockito.eq(io.github.vibhor1102.macrion.core.display.di.DisplayEntryPoint::class.java),
                )
            }.thenReturn(displayEntryPoint)

            val d1 = TestOverlayDialog("App1", overlayManager, customTheme = appTheme)
            val d2 = TestOverlayDialog("App2", overlayManager, customTheme = appTheme)
            val d3 = TestOverlayDialog("Custom1", overlayManager, customTheme = customTheme)
            val d4 = TestOverlayDialog("Custom2", overlayManager, customTheme = customTheme)

            overlayManager.navigateTo(trackingContext, d1, hideCurrent = true)
            overlayManager.navigateTo(trackingContext, d2, hideCurrent = true)
            overlayManager.navigateTo(trackingContext, d3, hideCurrent = true)
            overlayManager.navigateTo(trackingContext, d4, hideCurrent = true)

            assertEquals("Matching theme segments should share hosts (2 distinct themes = 2 hosts)", 2, hostCreations)
            assertSame(d1.hostedDialogHost, d2.hostedDialogHost)
            assertSame(d3.hostedDialogHost, d4.hostedDialogHost)
            assertTrue(d1.hostedDialogHost !== d3.hostedDialogHost)
            assertEquals(appTheme, d1.hostedDialogHost!!.dialogTheme)
            assertEquals(customTheme, d3.hostedDialogHost!!.dialogTheme)

            overlayManager.closeAll(trackingContext)
            assertEquals(2, hostDismissCalls)
        }
    }

    @Test
    fun sharedDialogHostRespectsSupportsSharedDialogHostOptOut() {
        OverlayHostOptimizations.sharedDialogWindowEnabled = true
        val sharedParent = TestOverlayDialog("SharedParent", overlayManager)
        val isolatedChild = object : OverlayDialog() {
            override val supportsSharedDialogHost: Boolean = false
            val dialogInstanceForTesting: android.app.Dialog? get() = dialog
            override fun onCreateView(): ViewGroup = FrameLayout(context)
        }

        overlayManager.navigateTo(trackingContext, sharedParent, hideCurrent = true)
        overlayManager.navigateTo(trackingContext, isolatedChild, hideCurrent = true)

        assertEquals(1, hostCreations)
        assertNotNull(sharedParent.hostedDialogHost)
        assertEquals(null, isolatedChild.hostedDialogHost)
        assertTrue(sharedParent.hostedDialogHost!!.dialog !== isolatedChild.dialogInstanceForTesting)

        overlayManager.closeAll(trackingContext)
        assertEquals(1, hostDismissCalls)
    }

    @Test
    fun sharedDialogHostIsolatesBackHandlerAcrossSimultaneouslyVisibleDialogs() {
        OverlayHostOptimizations.sharedDialogWindowEnabled = true
        val lower = TestOverlayDialog("Lower", overlayManager)
        val upper = TestOverlayDialog("Upper", overlayManager)

        overlayManager.navigateTo(trackingContext, lower, hideCurrent = false)
        overlayManager.navigateTo(trackingContext, upper, hideCurrent = false)

        val host = lower.hostedDialogHost!!
        assertSame(host, upper.hostedDialogHost)

        // Register a BackHandler on lower dialog's OWN dispatcher while lower is still STARTED.
        var lowerHandled = 0
        val lowerDispatcher = lower.rootViewForTesting!!.findViewTreeOnBackPressedDispatcherOwner()
            ?.onBackPressedDispatcher
        assertNotNull(lowerDispatcher)
        lowerDispatcher!!.addCallback(lower, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                lowerHandled++
            }
        })

        // Pressing Back on the shared host MUST route to upper (visible top), NOT lower's BackHandler.
        host.dialog.onBackPressedDispatcher.onBackPressed()
        assertEquals("Lower dialog's BackHandler must NOT intercept Back meant for upper dialog", 0, lowerHandled)
        assertEquals(Lifecycle.State.DESTROYED, upper.lifecycle.currentState)
        assertEquals(Lifecycle.State.RESUMED, lower.lifecycle.currentState)

        // Now that lower IS the visible top, pressing Back routes to lower's own BackHandler.
        host.dialog.onBackPressedDispatcher.onBackPressed()
        assertEquals(1, lowerHandled)

        overlayManager.closeAll(trackingContext)
        assertEquals(1, hostDismissCalls)
    }

    @Test
    fun sharedDialogHostSupportsHideAllAndRestoreVisibility() {
        OverlayHostOptimizations.sharedDialogWindowEnabled = true
        val d1 = TestOverlayDialog("H1", overlayManager)
        val d2 = TestOverlayDialog("H2", overlayManager)
        val d3 = TestOverlayDialog("H3", overlayManager)

        overlayManager.navigateTo(trackingContext, d1, hideCurrent = true)
        overlayManager.navigateTo(trackingContext, d2, hideCurrent = true)
        overlayManager.navigateTo(trackingContext, d3, hideCurrent = true)

        val host = d1.hostedDialogHost!!
        assertTrue(host.isShown)
        assertEquals(Lifecycle.State.RESUMED, d3.lifecycle.currentState)

        overlayManager.hideAll()
        assertFalse("Host window must hide when stack is hidden", host.isShown)
        assertEquals(1, hostHideCalls)
        assertEquals(Lifecycle.State.CREATED, d3.lifecycle.currentState)

        overlayManager.restoreVisibility()
        assertTrue("Host window must re-show on restoreVisibility", host.isShown)
        assertEquals(2, hostShowAttempts)
        assertEquals(Lifecycle.State.RESUMED, d3.lifecycle.currentState)
        assertEquals(Lifecycle.State.CREATED, d1.lifecycle.currentState)

        overlayManager.closeAll(trackingContext)
        assertEquals(1, hostDismissCalls)
    }

    @Test
    fun measureDialogStackWindowAndAllocationSavings() {
        val dialogCount = 10

        // Warmup both modes so class loading / JIT does not bias baseline.
        measureDialogStackRun(shared = false, dialogCount = 2)
        measureDialogStackRun(shared = true, dialogCount = 2)

        val baselineRuns = (1..3).map { measureDialogStackRun(shared = false, dialogCount = dialogCount) }
        val sharedRuns = (1..3).map { measureDialogStackRun(shared = true, dialogCount = dialogCount) }

        val baseline = baselineRuns.sortedBy { it.latencyMs }[1]
        val shared = sharedRuns.sortedBy { it.latencyMs }[1]

        println(
            "DIALOG_STACK_BENCH (depth=$dialogCount, median of 3 after warmup): " +
                "baseline[peakWindows=${baseline.peakWindows}, endWindows=${baseline.endWindows}, " +
                "dialogsCreated=${baseline.dialogsCreated}, hostCreations=${baseline.hostCreations}, " +
                "latencyMs=${baseline.latencyMs}, allocBytes=${baseline.allocBytes}] " +
                "shared[peakWindows=${shared.peakWindows}, endWindows=${shared.endWindows}, " +
                "dialogsCreated=${shared.dialogsCreated}, hostCreations=${shared.hostCreations}, " +
                "latencyMs=${shared.latencyMs}, allocBytes=${shared.allocBytes}]"
        )

        assertEquals("Baseline must hold $dialogCount distinct Dialog objects", dialogCount, baseline.dialogsCreated)
        assertEquals("Shared host must hold exactly 1 Dialog object", 1, shared.dialogsCreated)
        assertTrue(
            "Shared host must drastically reduce peak OS windows (baseline=${baseline.peakWindows}, shared=${shared.peakWindows})",
            shared.peakWindows < baseline.peakWindows,
        )
        assertEquals(0, baseline.endWindows)
        assertEquals(0, shared.endWindows)
    }

    @Test
    fun sharedDialogHostReusesSingleWindowAcrossRotationOfDialogStack() {
        OverlayHostOptimizations.sharedDialogWindowEnabled = true
        val dialogs = (1..3).map { TestOverlayDialog("Rot$it") }
        dialogs.forEachIndexed { idx, dlg ->
            overlayManager.navigateTo(trackingContext, dlg, hideCurrent = idx > 0)
        }
        val initialHost = dialogs.first().hostedDialogHost
        assertNotNull(initialHost)
        assertEquals(1, hostCreations)
        assertEquals(1, hostShowAttempts)

        // Simulate rotation of all dialogs in the stack.
        dialogs.forEach { it.changeOrientation() }

        assertEquals("Rotation must NOT create new host windows", 1, hostCreations)
        assertEquals("Rotation must NOT re-show host window", 1, hostShowAttempts)
        assertEquals("Rotation must NOT dismiss host window", 0, hostDismissCalls)
        dialogs.forEach { assertSame(initialHost, it.hostedDialogHost) }
        assertEquals(Lifecycle.State.RESUMED, dialogs.last().lifecycle.currentState)

        overlayManager.closeAll(trackingContext)
        assertEquals(1, hostDismissCalls)
    }

    @Test
    fun measureNavBarTabRetentionVsDetachOnFortySwitches() {
        // Warmup both modes so class loading / Compose JIT does not bias baseline.
        runNavBarTabBenchmark(retainTabs = false, switches = 4)
        runNavBarTabBenchmark(retainTabs = true, switches = 4)

        val baselineRuns = (1..3).map { runNavBarTabBenchmark(retainTabs = false, switches = 40) }
        val retainedRuns = (1..3).map { runNavBarTabBenchmark(retainTabs = true, switches = 40) }
        val baseline = baselineRuns.sortedBy { it.latencyMs }[1]
        val retained = retainedRuns.sortedBy { it.latencyMs }[1]

        println(
            "NAVBAR_TAB_BENCH (4 tabs, 40 switches, median of 3 after warmup): " +
                "baseline[containerAdd=${baseline.addViewCalls}, containerRemove=${baseline.removeViewCalls}, " +
                "composeEnters=${baseline.composeEnters}, composeDisposals=${baseline.composeDisposals}, " +
                "bodyCompositions=${baseline.bodyCompositions}, latencyMs=${baseline.latencyMs}, allocBytes=${baseline.allocBytes}] " +
                "retained[containerAdd=${retained.addViewCalls}, containerRemove=${retained.removeViewCalls}, " +
                "composeEnters=${retained.composeEnters}, composeDisposals=${retained.composeDisposals}, " +
                "bodyCompositions=${retained.bodyCompositions}, latencyMs=${retained.latencyMs}, allocBytes=${retained.allocBytes}]"
        )

        // Baseline tears down & recreates on every tab switch.
        assertEquals(40, baseline.addViewCalls)
        assertEquals(40, baseline.removeViewCalls)
        assertEquals(40, baseline.composeEnters)
        assertEquals(40, baseline.composeDisposals)

        // Retained mode attaches each of the 4 tabs once and disposes all 4 on dialog destroy.
        assertEquals(4, retained.addViewCalls)
        assertEquals(4, retained.removeViewCalls)
        assertEquals(4, retained.composeEnters)
        assertEquals(4, retained.composeDisposals)
        assertEquals(0, retained.remainingChildrenAfterDestroy)
    }

    @Test
    fun defaultFlagsPreserveExistingStandaloneDialogAndDetachTabBehavior() {
        assertFalse(OverlayHostOptimizations.sharedDialogWindowEnabled)
        assertFalse(OverlayHostOptimizations.retainNavBarTabCompositionsEnabled)

        val d1 = TestOverlayDialog("S1")
        val d2 = TestOverlayDialog("S2")
        overlayManager.navigateTo(trackingContext, d1, hideCurrent = true)
        overlayManager.navigateTo(trackingContext, d2, hideCurrent = true)

        assertEquals(0, hostCreations)
        assertEquals(null, d1.hostedDialogHost)
        assertEquals(null, d2.hostedDialogHost)
        overlayManager.closeAll(trackingContext)
    }

    private fun measureDialogStackRun(shared: Boolean, dialogCount: Int): DialogBenchMetrics {
        OverlayHostOptimizations.sharedDialogWindowEnabled = shared
        val wmShadow = org.robolectric.Shadows.shadowOf(windowManager) as ShadowWindowManagerImpl
        val baselineWindowCount = wmShadow.views.size
        hostCreations = 0
        hostShowAttempts = 0
        hostHideCalls = 0
        hostDismissCalls = 0

        val dialogs = (1..dialogCount).map { TestOverlayDialog("D$it") }
        val allocBefore = currentThreadAllocatedBytes()
        val startNs = System.nanoTime()

        dialogs.forEachIndexed { idx, dlg ->
            overlayManager.navigateTo(trackingContext, dlg, hideCurrent = idx > 0)
        }
        val peakWindows = (wmShadow.views.size - baselineWindowCount).coerceAtLeast(0)
        val distinctDialogObjects = dialogs.mapNotNull { it.dialogInstanceForTesting }.distinct().size
        repeat(dialogCount) {
            overlayManager.navigateUp(trackingContext)
        }

        val elapsedNs = System.nanoTime() - startNs
        val allocAfter = currentThreadAllocatedBytes()
        val endWindows = (wmShadow.views.size - baselineWindowCount).coerceAtLeast(0)

        return DialogBenchMetrics(
            peakWindows = peakWindows,
            endWindows = endWindows,
            dialogsCreated = distinctDialogObjects,
            hostCreations = hostCreations,
            latencyMs = elapsedNs / 1_000_000.0,
            allocBytes = (allocAfter - allocBefore).coerceAtLeast(0L),
        )
    }

    private fun runNavBarTabBenchmark(retainTabs: Boolean, switches: Int): TabBenchMetrics {
        OverlayHostOptimizations.retainNavBarTabCompositionsEnabled = retainTabs
        val container = CountingFrameLayout(trackingContext)
        val fakeDialog = ComponentDialog(trackingContext).apply {
            setContentView(container)
            create()
            show()
        }
        val controller = TestNavBarDialog(trackingContext)
        controller.lifecycleRegistry.currentState = Lifecycle.State.RESUMED

        var composeEnters = 0
        var composeDisposals = 0
        var bodyCompositions = 0

        val tabs = (0 until 4).map { tabIndex ->
            CountingTabContent(
                appContext = baseContext,
                items = (0 until 40).map { "Tab $tabIndex Row $it" },
                onEnter = { composeEnters++ },
                onDispose = { composeDisposals++ },
                onComposeBody = { bodyCompositions++ },
            ).also {
                it.create(controller, container, tabIndex)
            }
        }

        val allocBefore = currentThreadAllocatedBytes()
        val startNs = System.nanoTime()

        for (step in 0 until switches) {
            val prev = tabs[(step - 1 + tabs.size) % tabs.size]
            val next = tabs[step % tabs.size]
            if (step > 0) {
                prev.pause()
                prev.stop()
            }
            next.start()
            next.resume()
            frameRule.pumpFrames()
        }

        val elapsedNs = System.nanoTime() - startNs
        val allocAfter = currentThreadAllocatedBytes()

        // Destroy all tabs (simulating NavBarDialog.onDestroy) and confirm 100% disposal.
        tabs.forEach { it.destroy() }
        frameRule.pumpFrames()
        val remaining = container.childCount
        fakeDialog.dismiss()

        return TabBenchMetrics(
            addViewCalls = container.addViewCalls,
            removeViewCalls = container.removeViewCalls,
            composeEnters = composeEnters,
            composeDisposals = composeDisposals,
            bodyCompositions = bodyCompositions,
            remainingChildrenAfterDestroy = remaining,
            latencyMs = elapsedNs / 1_000_000.0,
            allocBytes = (allocAfter - allocBefore).coerceAtLeast(0L),
        )
    }

    private fun currentThreadAllocatedBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean() as? ThreadMXBean ?: return -1L
        return if (bean.isThreadAllocatedMemorySupported) {
            bean.getThreadAllocatedBytes(Thread.currentThread().threadId())
        } else {
            -1L
        }
    }

    private class TestOverlayDialog(
        val label: String,
        private val testOverlayManager: OverlayManager? = null,
        customTheme: Int? = null,
    ) : OverlayDialog(customTheme) {
        var rootViewForTesting: ViewGroup? = null
            private set

        val dialogInstanceForTesting: android.app.Dialog?
            get() = dialog

        override fun onCreateView(): ViewGroup = FrameLayout(context).also { rootViewForTesting = it }

        override fun back() {
            if (testOverlayManager != null) {
                if (!testOverlayManager.navigateBackFrom(context, this)) destroy()
            } else {
                super.back()
            }
        }
    }

    private class TestNavBarDialog(context: Context) : NavBarDialog(
        io.github.vibhor1102.macrion.core.ui.R.style.AppTheme,
    ) {
        init {
            this.context = context
        }

        override fun navigationItems() = emptyList<io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.DialogNavigationItem>()
        override fun onCreateContent(navItemId: Int): NavBarDialogContent = error("unused")
        override fun onDialogButtonPressed(buttonType: io.github.vibhor1102.macrion.core.ui.bindings.dialogs.DialogNavigationButton) = Unit
        override fun onCreateView(): ViewGroup = FrameLayout(context)
        override fun onDialogCreated(dialog: android.app.Dialog) = Unit
    }

    private class CountingTabContent(
        appContext: Context,
        private val items: List<String>,
        private val onEnter: () -> Unit,
        private val onDispose: () -> Unit,
        private val onComposeBody: () -> Unit,
    ) : NavBarDialogContent(appContext) {
        override fun onCreateView(container: ViewGroup): ViewGroup = ComposeView(context).apply {
            setViewTreeLifecycleOwner(this@CountingTabContent)
            setViewTreeViewModelStoreOwner(this@CountingTabContent)
            setContent {
                SideEffect { onComposeBody() }
                DisposableEffect(Unit) {
                    onEnter()
                    onDispose { this@CountingTabContent.onDispose() }
                }
                val rememberedList = remember { items }
                Column {
                    LazyColumn {
                        items(rememberedList) { label ->
                            Text(label)
                        }
                    }
                }
            }
        }

        override fun onViewCreated() = Unit
    }

    private class TestNonDialogOverlay : BaseOverlay() {
        override fun onCreate() = Unit
        override fun onStart() = Unit
        override fun onStop() = Unit
        override fun onDestroy() = Unit
    }

    private class CountingFrameLayout(context: Context) : FrameLayout(context) {
        var addViewCalls = 0
        var removeViewCalls = 0

        override fun addView(child: View?) {
            addViewCalls++
            super.addView(child)
        }

        override fun removeView(view: View?) {
            removeViewCalls++
            super.removeView(view)
        }
    }

    private data class DialogBenchMetrics(
        val peakWindows: Int,
        val endWindows: Int,
        val dialogsCreated: Int,
        val hostCreations: Int,
        val latencyMs: Double,
        val allocBytes: Long,
    )

    private data class TabBenchMetrics(
        val addViewCalls: Int,
        val removeViewCalls: Int,
        val composeEnters: Int,
        val composeDisposals: Int,
        val bodyCompositions: Int,
        val remainingChildrenAfterDestroy: Int,
        val latencyMs: Double,
        val allocBytes: Long,
    )
}
