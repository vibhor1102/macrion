/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowProcess
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Exercises real Messenger replies without starting a service or loading Python. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [DispatchingMessengerShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class PythonWorkerProofControllerTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var context: BindingContext
    private lateinit var controller: PythonWorkerProofController

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        ShadowProcess.setPid(HOST_PID)
        ShadowProcess.clearKilledProcesses()
        context = BindingContext(ApplicationProvider.getApplicationContext())
        controller = PythonWorkerProofController(context)
    }

    @After
    fun tearDown() {
        controller.close()
        drainMessages()
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun `Stop before binding completes prevents Python execution even when READY arrives late`() {
        controller.run(PythonWorkerProofProtocol.PROGRAM_STUCK)
        controller.stop()
        assertEquals(PythonWorkerProofStatus.STOPPING, controller.state.value.status)

        // Android may still complete a binding which was requested before Stop.
        val worker = connectWorker()
        worker.reply(PythonWorkerProofProtocol.READY, pid = WORKER_PID)
        drainMessages()
        dispatcher.scheduler.runCurrent()

        assertFalse(worker.commands.contains(PythonWorkerProofProtocol.RUN))
        assertTrue(worker.commands.contains(PythonWorkerProofProtocol.STOP))
        assertEquals(PythonWorkerProofStatus.STOPPED, controller.state.value.status)
        assertFalse(ShadowProcess.wasKilled(HOST_PID))

        controller.run(PythonWorkerProofProtocol.PROGRAM_COMPLETED)
        assertEquals(2, context.bindings.size)
        assertEquals(PythonWorkerProofStatus.STARTING, controller.state.value.status)
        connectWorker().finishWithoutRunning()
    }

    @Test
    fun `queued output completion error and READY from a stopped worker cannot affect its replacement`() {
        val oldWorker = startRunning(PythonWorkerProofProtocol.PROGRAM_STUCK, WORKER_PID)
        controller.stop()
        finishCleanup()
        assertEquals(PythonWorkerProofStatus.STOPPED, controller.state.value.status)
        assertTrue(ShadowProcess.wasKilled(WORKER_PID))

        val newWorker = startRunning(PythonWorkerProofProtocol.PROGRAM_STUCK, NEXT_WORKER_PID)
        assertNotEquals(oldWorker.sessionId, newWorker.sessionId)
        val freshState = controller.state.value

        oldWorker.reply(PythonWorkerProofProtocol.OUTPUT, text = "stale output")
        oldWorker.reply(PythonWorkerProofProtocol.COMPLETED, text = "stale completion")
        oldWorker.reply(PythonWorkerProofProtocol.RUN_STOPPED, text = "stale authored Stop")
        oldWorker.reply(PythonWorkerProofProtocol.ERROR, text = "stale error")
        oldWorker.reply(PythonWorkerProofProtocol.READY, pid = WORKER_PID)
        drainMessages()

        assertEquals(freshState, controller.state.value)
        assertEquals(listOf(PythonWorkerProofProtocol.HELLO, PythonWorkerProofProtocol.RUN), newWorker.commands)
        assertFalse(ShadowProcess.wasKilled(NEXT_WORKER_PID))
    }

    @Test
    fun `normal completion releases the worker and allows a fresh interpreter`() {
        assertTerminalReplyAllowsRestart(PythonWorkerProofProtocol.COMPLETED, PythonWorkerProofStatus.COMPLETED)
    }

    @Test
    fun `Python error is contained to the run and allows a fresh interpreter`() {
        assertTerminalReplyAllowsRestart(PythonWorkerProofProtocol.ERROR, PythonWorkerProofStatus.ERROR)
    }

    @Test
    fun `startup error before READY ends the run without executing Python and permits restart`() {
        controller.run(PythonWorkerProofProtocol.PROGRAM_COMPLETED)
        val worker = connectWorker()
        worker.reply(PythonWorkerProofProtocol.ERROR, text = "Python could not initialize")
        finishCleanup()

        assertEquals(PythonWorkerProofStatus.ERROR, controller.state.value.status)
        assertTrue(controller.state.value.events.contains("Python could not initialize"))
        assertFalse(worker.commands.contains(PythonWorkerProofProtocol.RUN))
        assertTrue(context.bindings.single().unbound)

        val replacement = startRunning(PythonWorkerProofProtocol.PROGRAM_STUCK, NEXT_WORKER_PID)
        assertNotEquals(worker.sessionId, replacement.sessionId)
        assertFalse(ShadowProcess.wasKilled(HOST_PID))
    }

    @Test
    fun `a worker claiming the host PID is rejected and can never terminate the app process`() {
        controller.run(PythonWorkerProofProtocol.PROGRAM_STUCK)
        val worker = connectWorker()
        worker.reply(PythonWorkerProofProtocol.READY, pid = Process.myPid())
        drainMessages()
        dispatcher.scheduler.runCurrent()

        assertFalse(worker.commands.contains(PythonWorkerProofProtocol.RUN))
        assertEquals(PythonWorkerProofStatus.ERROR, controller.state.value.status)
        assertFalse(ShadowProcess.wasKilled(HOST_PID))
        assertTrue(controller.state.value.events.any { it.contains("invalid process ID") })
    }

    @Test
    fun `host requests require READY RUN and matching PID and preserve out of order results`() {
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        val calls = mutableListOf<String>()
        controller.close()
        controller = PythonWorkerProofController(context, PythonWorkerCapabilityExecutor { _, payload ->
            calls += payload
            if (payload == "first") first.await() else second.await()
        })
        controller.run(PythonWorkerProofProtocol.PROGRAM_STUCK)
        val worker = connectWorker()
        worker.request(1, "premature")
        drainMessages()
        dispatcher.scheduler.runCurrent()
        assertTrue(calls.isEmpty())

        worker.reply(PythonWorkerProofProtocol.READY, pid = WORKER_PID)
        drainMessages()
        worker.request(1, "wrong PID", pid = NEXT_WORKER_PID)
        worker.request(1, "first")
        worker.request(2, "second")
        drainMessages()
        dispatcher.scheduler.runCurrent()
        assertEquals(listOf("first", "second"), calls)

        second.complete("second result")
        dispatcher.scheduler.runCurrent()
        drainMessages()
        first.complete("first result")
        dispatcher.scheduler.runCurrent()
        drainMessages()
        assertEquals(listOf(2L, 1L), worker.capabilityResults.map { it.getLong(PythonWorkerProofProtocol.REQUEST_ID) })
        assertEquals(listOf("second result", "first result"), worker.capabilityResults.map {
            it.getString(PythonWorkerProofProtocol.MESSAGE)
        })
    }

    @Test
    fun `queued host request cancellation does not execute its operation`() {
        var called = false
        controller.close()
        controller = PythonWorkerProofController(context, PythonWorkerCapabilityExecutor { _, _ ->
            called = true
            "{}"
        })
        val worker = startRunning(PythonWorkerProofProtocol.PROGRAM_STUCK, WORKER_PID)
        worker.request(1, "{}")
        worker.cancelRequest(1)
        drainMessages()
        dispatcher.scheduler.runCurrent()
        drainMessages()

        assertFalse(called)
        assertEquals("cancelled", worker.capabilityResults.single().getString(PythonWorkerProofProtocol.STATUS))
    }

    @Test
    fun `fresh Play waits for physical cancellation drain even after the worker exits`() {
        val physicalFinish = CompletableDeferred<Unit>()
        var callCount = 0
        controller.close()
        controller = PythonWorkerProofController(context, PythonWorkerCapabilityExecutor { _, _ ->
            callCount++
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { physicalFinish.await() }
            }
        })
        val oldWorker = startRunning(PythonWorkerProofProtocol.PROGRAM_STUCK, WORKER_PID)
        oldWorker.request(1, "{}")
        drainMessages()
        dispatcher.scheduler.runCurrent()
        controller.stop()
        finishCleanup()
        assertEquals(PythonWorkerProofStatus.STOPPING, controller.state.value.status)
        controller.run(PythonWorkerProofProtocol.PROGRAM_STUCK)
        assertEquals(1, context.bindings.size)

        oldWorker.request(2, "stopped session")
        drainMessages()
        dispatcher.scheduler.runCurrent()
        assertEquals(1, callCount)
        assertTrue(oldWorker.capabilityResults.isEmpty())
        physicalFinish.complete(Unit)
        dispatcher.scheduler.runCurrent()
        drainMessages()
        assertEquals(PythonWorkerProofStatus.STOPPED, controller.state.value.status)

        val newWorker = startRunning(PythonWorkerProofProtocol.PROGRAM_STUCK, NEXT_WORKER_PID)
        oldWorker.request(3, "old session after replacement")
        drainMessages()
        dispatcher.scheduler.runCurrent()
        assertEquals(1, callCount)
        assertTrue(newWorker.capabilityResults.isEmpty())
        assertEquals(PythonWorkerProofStatus.RUNNING, controller.state.value.status)
    }

    @Test
    fun `authored Stop drains host work releases the worker and cannot stop its replacement`() {
        val physicalFinish = CompletableDeferred<Unit>()
        var callCount = 0
        controller.close()
        controller = PythonWorkerProofController(context, PythonWorkerCapabilityExecutor { _, _ ->
            callCount++
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { physicalFinish.await() }
            }
        })
        controller.runAuthored("macro.stop_macro()\n", "{}")
        val oldWorker = connectWorker()
        oldWorker.reply(PythonWorkerProofProtocol.READY, pid = WORKER_PID)
        drainMessages()
        oldWorker.request(1, "pending physical action")
        drainMessages()
        dispatcher.scheduler.runCurrent()

        oldWorker.reply(PythonWorkerProofProtocol.RUN_STOPPED, text = "Python macro stopped")
        finishCleanup()
        assertEquals(PythonWorkerProofStatus.STOPPING, controller.state.value.status)
        assertTrue(context.bindings.single().unbound)
        assertTrue(oldWorker.commands.contains(PythonWorkerProofProtocol.STOP))
        assertFalse(ShadowProcess.wasKilled(HOST_PID))
        assertTrue(controller.state.value.events.contains("Python macro stopped"))

        controller.runAuthored("macro.stop_macro()\n", "{}")
        assertEquals(1, context.bindings.size)
        oldWorker.request(2, "request after authored Stop")
        oldWorker.reply(PythonWorkerProofProtocol.COMPLETED, text = "late completion")
        finishCleanup()
        assertEquals(1, callCount)
        assertTrue(oldWorker.capabilityResults.isEmpty())
        assertEquals(PythonWorkerProofStatus.STOPPING, controller.state.value.status)

        physicalFinish.complete(Unit)
        dispatcher.scheduler.runCurrent()
        finishCleanup()
        assertEquals(PythonWorkerProofStatus.STOPPED, controller.state.value.status)

        val replacement = startRunning(PythonWorkerProofProtocol.PROGRAM_STUCK, NEXT_WORKER_PID)
        assertNotEquals(oldWorker.sessionId, replacement.sessionId)
        val replacementState = controller.state.value
        oldWorker.reply(PythonWorkerProofProtocol.RUN_STOPPED, text = "old authored Stop")
        finishCleanup()
        assertEquals(replacementState, controller.state.value)
        assertFalse(ShadowProcess.wasKilled(NEXT_WORKER_PID))
    }

    @Test
    fun `authored Stop reply before READY and RUN cannot end the run`() {
        controller.runAuthored("macro.stop_macro()\n", "{}")
        val worker = connectWorker()
        val startingState = controller.state.value
        worker.reply(PythonWorkerProofProtocol.RUN_STOPPED, text = "premature authored Stop")
        finishCleanup()
        assertEquals(startingState, controller.state.value)
        assertFalse(context.bindings.single().unbound)

        worker.reply(PythonWorkerProofProtocol.READY, pid = WORKER_PID)
        drainMessages()
        assertEquals(PythonWorkerProofStatus.RUNNING, controller.state.value.status)
        assertTrue(worker.commands.contains(PythonWorkerProofProtocol.RUN))
        worker.reply(PythonWorkerProofProtocol.RUN_STOPPED)
        finishCleanup()
        assertEquals(PythonWorkerProofStatus.STOPPED, controller.state.value.status)
        assertTrue(context.bindings.single().unbound)
    }

    private fun assertTerminalReplyAllowsRestart(reply: Int, outcome: PythonWorkerProofStatus) {
        val worker = startRunning(PythonWorkerProofProtocol.PROGRAM_COMPLETED, WORKER_PID)
        worker.reply(PythonWorkerProofProtocol.OUTPUT, text = "ordinary Python output")
        worker.reply(reply, text = "terminal result")
        drainMessages()
        dispatcher.scheduler.runCurrent()

        assertEquals(outcome, controller.state.value.status)
        assertTrue(controller.state.value.events.contains("ordinary Python output"))
        assertTrue(controller.state.value.events.contains("terminal result"))
        assertTrue(context.bindings.single().unbound)
        assertFalse(ShadowProcess.wasKilled(HOST_PID))

        val replacement = startRunning(PythonWorkerProofProtocol.PROGRAM_STUCK, NEXT_WORKER_PID)
        assertNotEquals(worker.sessionId, replacement.sessionId)
        assertEquals(NEXT_WORKER_PID, controller.state.value.workerPid)
        assertEquals(PythonWorkerProofStatus.RUNNING, controller.state.value.status)
    }

    @Test
    fun `authored source and frozen metadata reach only the ready worker unchanged`() {
        val source = "# Preserve spacing and Unicode: 雪\nvalue  =  3\n"
        val snapshot = "{\"id\":\"owned\",\"revision\":7,\"targets\":[\"ready\"]}"
        controller.runAuthored(source, snapshot)
        val worker = connectWorker()
        assertTrue(worker.runRequests.isEmpty())

        worker.reply(PythonWorkerProofProtocol.READY, pid = WORKER_PID)
        drainMessages()

        val request = worker.runRequests.single()
        assertEquals(PythonWorkerProofProtocol.PROGRAM_AUTHORED, request.getString(PythonWorkerProofProtocol.PROGRAM))
        assertEquals(source, request.getString(PythonWorkerProofProtocol.SOURCE))
        assertEquals(snapshot, request.getString(PythonWorkerProofProtocol.SNAPSHOT))
    }

    @Test
    fun `authored project passes a snapshot directory rather than all sources in Binder`() {
        val directory = java.io.File(context.cacheDir, "advanced-python-runs/11111111-1111-1111-1111-111111111111")
        controller.runProject(directory, "{\"id\":\"project\"}")
        val worker = connectWorker()
        assertTrue(worker.runRequests.isEmpty())
        worker.reply(PythonWorkerProofProtocol.READY, pid = WORKER_PID)
        drainMessages()
        val request = worker.runRequests.single()
        assertEquals(directory.absolutePath, request.getString(PythonWorkerProofProtocol.PROJECT_DIRECTORY))
        assertEquals("{\"id\":\"project\"}", request.getString(PythonWorkerProofProtocol.SNAPSHOT))
        assertFalse(request.containsKey(PythonWorkerProofProtocol.SOURCE))
    }

    @Test
    fun `missing or oversized authored payload does not bind a worker`() {
        controller.run(PythonWorkerProofProtocol.PROGRAM_AUTHORED)
        assertEquals(PythonWorkerProofStatus.ERROR, controller.state.value.status)
        assertTrue(context.bindings.isEmpty())

        controller.runAuthored("x".repeat(PythonWorkerProofProtocol.MAX_SOURCE_LENGTH + 1), "{}")
        assertEquals(PythonWorkerProofStatus.ERROR, controller.state.value.status)
        assertTrue(context.bindings.isEmpty())
    }

    private fun startRunning(program: String, pid: Int): FakeWorker {
        controller.run(program)
        val worker = connectWorker()
        worker.reply(PythonWorkerProofProtocol.READY, pid = pid)
        drainMessages()
        assertEquals(PythonWorkerProofStatus.RUNNING, controller.state.value.status)
        assertTrue(worker.commands.contains(PythonWorkerProofProtocol.RUN))
        return worker
    }

    private fun connectWorker(): FakeWorker {
        val binding = context.bindings.last()
        val worker = FakeWorker()
        binding.connection.onServiceConnected(binding.component, worker.binder)
        drainMessages()
        assertTrue(worker.commands.contains(PythonWorkerProofProtocol.HELLO))
        return worker
    }

    private fun finishCleanup() {
        drainMessages()
        dispatcher.scheduler.runCurrent()
    }

    private fun drainMessages() = shadowOf(Looper.getMainLooper()).idle()

    private inner class FakeWorker {
        val commands = mutableListOf<Int>()
        val runRequests = mutableListOf<Bundle>()
        val capabilityResults = mutableListOf<Bundle>()
        var sessionId: Long = Long.MIN_VALUE
            private set
        private lateinit var replyTo: Messenger
        private val messenger: Messenger = Messenger(Handler(Looper.getMainLooper(), ::handleCommand))
        val binder: ControlledBinder = ControlledBinder(messenger.binder)

        private fun handleCommand(message: Message): Boolean {
            commands += message.what
            sessionId = message.data.getLong(PythonWorkerProofProtocol.SESSION_ID)
            replyTo = message.replyTo
            if (message.what == PythonWorkerProofProtocol.STOP) binder.alive = false
            if (message.what == PythonWorkerProofProtocol.RUN) runRequests += Bundle(message.data)
            if (message.what == PythonWorkerProofProtocol.CAPABILITY_RESULT) capabilityResults += Bundle(message.data)
            return true
        }

        fun reply(command: Int, pid: Int? = null, text: String? = null) {
            replyTo.send(Message.obtain(null, command).apply {
                data = Bundle().apply {
                    putLong(PythonWorkerProofProtocol.SESSION_ID, sessionId)
                    pid?.let { putInt(PythonWorkerProofProtocol.PID, it) }
                    text?.let { putString(PythonWorkerProofProtocol.MESSAGE, it) }
                }
            })
        }

        fun request(requestId: Long, payload: String, pid: Int = WORKER_PID) {
            capabilityMessage(PythonWorkerProofProtocol.CAPABILITY_REQUEST, requestId, payload, pid)
        }

        fun cancelRequest(requestId: Long) {
            capabilityMessage(PythonWorkerProofProtocol.CAPABILITY_CANCEL, requestId, "", WORKER_PID)
        }

        private fun capabilityMessage(command: Int, requestId: Long, payload: String, pid: Int) {
            replyTo.send(Message.obtain(null, command).apply {
                data = Bundle().apply {
                    putLong(PythonWorkerProofProtocol.SESSION_ID, sessionId)
                    putInt(PythonWorkerProofProtocol.PID, pid)
                    putLong(PythonWorkerProofProtocol.REQUEST_ID, requestId)
                    putString(PythonWorkerProofProtocol.OPERATION, "tap")
                    putString(PythonWorkerProofProtocol.PAYLOAD, payload)
                }
            })
        }

        fun finishWithoutRunning() {
            controller.stop()
            finishCleanup()
        }
    }

    private class ControlledBinder(delegate: IBinder) : IBinder by delegate {
        var alive = true
        private val deathRecipients = mutableSetOf<IBinder.DeathRecipient>()
        override fun isBinderAlive(): Boolean = alive
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            deathRecipients += recipient
        }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean =
            deathRecipients.remove(recipient)
    }

    private inner class BindingContext(base: Context) : ContextWrapper(base) {
        val bindings = mutableListOf<Binding>()
        override fun getApplicationContext(): Context = this
        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean {
            bindings += Binding(requireNotNull(service.component), connection)
            return true
        }
        override fun unbindService(connection: ServiceConnection) {
            bindings.single { it.connection === connection }.unbound = true
        }
    }

    private inner class Binding(val component: ComponentName, val connection: ServiceConnection) {
        var unbound = false
    }

    private companion object {
        const val HOST_PID = 100
        const val WORKER_PID = 200
        const val NEXT_WORKER_PID = 201
    }
}

/** The default Robolectric Messenger shadow only records messages; lifecycle tests need delivery. */
@Implements(Messenger::class)
class DispatchingMessengerShadow {
    @RealObject
    private lateinit var messenger: Messenger

    @Implementation
    protected fun send(message: Message) {
        Shadow.directlyOn<Any?, Messenger>(
            messenger,
            Messenger::class.java,
            "send",
            ClassParameter.from(Message::class.java, message),
        )
    }
}
