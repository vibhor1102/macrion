/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.base

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class SafeBroadcastReceiverTests {
    private class TestReceiver : SafeBroadcastReceiver(IntentFilter("io.github.vibhor1102.macrion.test.ACTION")) {
        val registered get() = isRegistered
        var unregisteredCount = 0
            private set

        override fun onReceive(context: Context?, intent: Intent?) = Unit

        override fun onUnregistered() {
            unregisteredCount++
        }
    }

    @Test
    fun rejectedRegistrationDoesNotLeaveTheReceiverMarkedAsRegistered() {
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
            override fun registerReceiver(
                receiver: BroadcastReceiver?,
                filter: IntentFilter?,
                broadcastPermission: String?,
                scheduler: Handler?,
                flags: Int,
            ): Intent? = throw SecurityException("Registration denied")
        }
        val receiver = TestReceiver()

        assertThrows(SecurityException::class.java) { receiver.register(context) }
        assertFalse(receiver.registered)
    }

    @Test
    fun platformUnregistrationStillClearsLocalStateAndRunsCleanup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val receiver = TestReceiver()
        receiver.register(context)
        assertTrue(receiver.registered)

        context.unregisterReceiver(receiver)
        receiver.unregister()

        assertFalse(receiver.registered)
        assertEquals(1, receiver.unregisteredCount)
    }
    @Test
    fun reRegisteringUnregistersTheOriginalContextBeforeTakingOwnershipOfTheNewOne() {
        val events = mutableListOf<String>()
        val first = RecordingContext("first", events)
        val second = RecordingContext("second", events)
        val receiver = TestReceiver()

        receiver.register(first)
        receiver.register(second)
        receiver.unregister()

        assertEquals(
            listOf("register first", "unregister first", "register second", "unregister second"),
            events,
        )
        assertFalse(receiver.registered)
    }

    private class RecordingContext(
        private val name: String,
        private val events: MutableList<String>,
    ) : ContextWrapper(ApplicationProvider.getApplicationContext()) {
        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            broadcastPermission: String?,
            scheduler: Handler?,
            flags: Int,
        ): Intent? {
            events.add("register $name")
            return null
        }

        override fun unregisterReceiver(receiver: BroadcastReceiver?) {
            events.add("unregister $name")
        }
    }

}
