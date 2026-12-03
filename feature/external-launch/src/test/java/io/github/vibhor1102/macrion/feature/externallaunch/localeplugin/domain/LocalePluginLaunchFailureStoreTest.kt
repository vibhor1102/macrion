package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LocalePluginLaunchFailureStoreTest {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun anOlderTimeoutCannotReplaceTheCurrentStoredLaunch() = runTest {
        val store = failureStore()
        store.markLaunchPending("first") { true }
        store.markLaunchPending("second") { true }
        store.markLaunchPending("first") { false }
        store.replacePendingLaunchWithFallback("first", failed = true) { true }

        assertFalse(store.consumeFallbackPending("first"))
        assertNull(store.pendingDirectLaunchFailure())
        assertTrue(store.consumeLaunchPending("second"))
        assertFalse(store.consumeLaunchPending("second"))
    }

    @Test
    fun supersededLaunchCannotPersistAFallbackBeforeTheNewLaunchIsStored() = runTest {
        val store = failureStore()
        store.markLaunchPending("first") { true }
        store.replacePendingLaunchWithFallback("first", failed = true) { false }

        assertFalse(store.consumeFallbackPending("first"))
        assertNull(store.pendingDirectLaunchFailure())
    }

    @Test
    fun convertingTheCurrentLaunchPersistsOneFallbackAndFailure() = runTest {
        val store = failureStore()
        store.markLaunchPending("current") { true }
        store.replacePendingLaunchWithFallback("current", failed = true) { true }

        assertFalse(store.consumeLaunchPending("current"))
        assertTrue(store.consumeFallbackPending("current"))
        assertFalse(store.consumeFallbackPending("current"))
        assertEquals("current", store.pendingDirectLaunchFailure())
        assertEquals("current", store.pendingDirectLaunchFailure())
        store.clearDirectLaunchFailure("current")
        assertNull(store.pendingDirectLaunchFailure())
    }

    @Test
    fun dismissingAnOlderExplanationKeepsTheNewerFailurePending() = runTest {
        val store = failureStore()
        store.markProjectionLaunchFailed("first") { true }
        val displayed = requireNotNull(store.pendingDirectLaunchFailure())

        store.markProjectionLaunchFailed("second") { true }
        store.clearDirectLaunchFailure(displayed)

        assertEquals("second", store.pendingDirectLaunchFailure())
    }

    @Test
    fun stopClearsPendingRecoveryWithoutClearingANewerLaunch() = runTest {
        val store = failureStore()
        store.markLaunchPending("stopped") { true }
        store.replacePendingLaunchWithFallback("stopped", failed = false) { true }
        store.clearPendingLaunches { true }
        assertFalse(store.consumeFallbackPending("stopped"))

        store.markLaunchPending("new") { true }
        store.clearPendingLaunches { false }
        assertTrue(store.consumeLaunchPending("new"))
    }

    private fun TestScope.failureStore(): LocalePluginLaunchFailureStore {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val context = object : ContextWrapper(app) {
            override fun getFilesDir(): File = directory.root
        }
        return LocalePluginLaunchFailureStore(context, StandardTestDispatcher(testScheduler))
    }
}
