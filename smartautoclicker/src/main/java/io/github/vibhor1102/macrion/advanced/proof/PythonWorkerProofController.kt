/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import androidx.annotation.MainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import java.io.File

internal enum class PythonWorkerProofStatus {
    IDLE, STARTING, RUNNING, STOPPING, COMPLETED, STOPPED, ERROR,
}

internal data class PythonWorkerProofState(
    val status: PythonWorkerProofStatus = PythonWorkerProofStatus.IDLE,
    val program: String? = null,
    val workerPid: Int? = null,
    val events: List<String> = emptyList(),
) {
    val isActive: Boolean
        get() = status == PythonWorkerProofStatus.STARTING ||
            status == PythonWorkerProofStatus.RUNNING || status == PythonWorkerProofStatus.STOPPING
}

/** Host-owned worker lifecycle; authored Python is sent as data and never executed in the host. */
internal class PythonWorkerProofController(
    context: Context,
    private val capabilityExecutor: PythonWorkerCapabilityExecutor? = null,
) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
        handleReply(message)
        true
    })
    private val mutableState = MutableStateFlow(PythonWorkerProofState())
    val state: StateFlow<PythonWorkerProofState> = mutableState.asStateFlow()

    private var active: Session? = null
    private var retiring: Session? = null
    private var terminalStatus = PythonWorkerProofStatus.STOPPED
    private var cleanupJob: Job? = null
    private var closed = false

    @MainThread
    fun run(program: String) = start(program, null, null)

    @MainThread
    fun runAuthored(source: String, snapshotJson: String) =
        start(PythonWorkerProofProtocol.PROGRAM_AUTHORED, source, snapshotJson)

    @MainThread
    fun runProject(directory: File, snapshotJson: String) =
        start(PythonWorkerProofProtocol.PROGRAM_AUTHORED, null, snapshotJson, directory)

    private fun start(program: String, source: String?, snapshotJson: String?, projectDirectory: File? = null) {
        if (closed || active != null || retiring != null) return
        if (program !in PythonWorkerProofProtocol.programs) {
            mutableState.value = mutableState.value.copy(status = PythonWorkerProofStatus.ERROR)
            record("Unknown proof program: $program")
            return
        }
        if (program == PythonWorkerProofProtocol.PROGRAM_AUTHORED &&
            ((source == null) == (projectDirectory == null) || snapshotJson == null ||
                source != null && source.length > PythonWorkerProofProtocol.MAX_SOURCE_LENGTH ||
                snapshotJson.length > PythonWorkerProofProtocol.MAX_SNAPSHOT_LENGTH)
        ) {
            mutableState.value = mutableState.value.copy(status = PythonWorkerProofStatus.ERROR)
            record("The authored program is missing or exceeds the alpha transport limit.")
            return
        }

        val session = Session(nextSessionId.incrementAndGet(), program, source, snapshotJson, projectDirectory)
        active = session
        mutableState.value = mutableState.value.copy(
            status = PythonWorkerProofStatus.STARTING,
            program = program,
            workerPid = null,
        )
        record("Starting $program in a separate Python worker.")
        try {
            session.bound = appContext.bindService(
                Intent().setComponent(ComponentName(appContext, PythonWorkerService::class.java)),
                session,
                Context.BIND_AUTO_CREATE,
            )
            if (!session.bound) {
                retire(session, PythonWorkerProofStatus.ERROR, "Android did not bind the Python worker.")
            }
        } catch (error: Exception) {
            retire(session, PythonWorkerProofStatus.ERROR, "Unable to bind worker: ${error.message}")
        }
    }

    @MainThread
    fun stop() {
        val session = active
        if (session != null) {
            retire(session, PythonWorkerProofStatus.STOPPED, "Stop requested; this run accepts no more output.")
        } else if (retiring != null && cleanupJob?.isActive != true) {
            record("Retrying worker shutdown.")
            startCleanup(retiring!!)
        }
    }

    /** Used by a capture owner before releasing resources which cancelled host work may still use. */
    @MainThread
    suspend fun stopAndDrainCapabilities() {
        val session = active ?: retiring
        stop()
        session?.capabilities?.awaitDrained()
    }

    @MainThread
    fun close() {
        if (closed) return
        closed = true
        stop()
        if (retiring == null) scope.cancel()
    }

    private fun handleReply(message: Message) {
        val sessionId = message.data.getLong(PythonWorkerProofProtocol.SESSION_ID, Long.MIN_VALUE)
        val session = active?.takeIf { it.id == sessionId }
            ?: retiring?.takeIf { it.id == sessionId }
            ?: return

        if (message.what == PythonWorkerProofProtocol.READY) {
            val pid = message.data.getInt(PythonWorkerProofProtocol.PID, 0)
            if (!isWorkerProofProcessIdSafe(pid, Process.myPid())) {
                if (active === session) {
                    retire(session, PythonWorkerProofStatus.ERROR, "Worker returned an invalid process ID.")
                }
                return
            }
            session.pid = pid
            mutableState.value = mutableState.value.copy(workerPid = pid)
            if (retiring === session) {
                requestTermination(session)
                return
            }
            if (session.runSent) return
            session.runSent = true
            mutableState.value = mutableState.value.copy(status = PythonWorkerProofStatus.RUNNING)
            record("Worker ready: PID $pid; app PID ${Process.myPid()}.")
            send(session, PythonWorkerProofProtocol.RUN, session.program)
            return
        }

        // In particular, completion/error/output already queued by a stopped run cannot change host state.
        if (active !== session) return
        val text = message.data.getString(PythonWorkerProofProtocol.MESSAGE).orEmpty()
        when (message.what) {
            PythonWorkerProofProtocol.CAPABILITY_REQUEST, PythonWorkerProofProtocol.CAPABILITY_CANCEL -> {
                // A session token alone is insufficient: no request can precede READY/RUN or arrive
                // from a different process. Ownership is checked again when its result is delivered.
                if (!session.runSent || message.data.getInt(PythonWorkerProofProtocol.PID) != session.pid) return
                val requestId = message.data.getLong(PythonWorkerProofProtocol.REQUEST_ID)
                if (requestId <= 0) return
                if (message.what == PythonWorkerProofProtocol.CAPABILITY_CANCEL) {
                    session.capabilities.cancel(requestId)
                } else {
                    session.capabilities.submit(
                        requestId,
                        message.data.getString(PythonWorkerProofProtocol.OPERATION).orEmpty(),
                        message.data.getString(PythonWorkerProofProtocol.PAYLOAD).orEmpty(),
                    )
                }
            }
            PythonWorkerProofProtocol.OUTPUT -> if (session.runSent) record(text)
            PythonWorkerProofProtocol.COMPLETED -> if (session.runSent) retire(
                session,
                PythonWorkerProofStatus.COMPLETED,
                text.ifBlank { "Python program completed." },
            )
            PythonWorkerProofProtocol.RUN_STOPPED -> if (session.runSent) retire(
                session,
                PythonWorkerProofStatus.STOPPED,
                text.ifBlank { "Python macro stopped." },
            )
            PythonWorkerProofProtocol.ERROR -> retire(
                session,
                PythonWorkerProofStatus.ERROR,
                text.ifBlank { "Python program reported an execution error." },
            )
        }
    }

    private fun send(session: Session, command: Int, program: String? = null) {
        try {
            session.messenger?.send(Message.obtain(null, command).apply {
                replyTo = replies
                data = Bundle().apply {
                    putLong(PythonWorkerProofProtocol.SESSION_ID, session.id)
                    if (program != null) putString(PythonWorkerProofProtocol.PROGRAM, program)
                    if (command == PythonWorkerProofProtocol.RUN) {
                        session.source?.let { putString(PythonWorkerProofProtocol.SOURCE, it) }
                        session.snapshotJson?.let { putString(PythonWorkerProofProtocol.SNAPSHOT, it) }
                        session.projectDirectory?.let { putString(PythonWorkerProofProtocol.PROJECT_DIRECTORY, it.absolutePath) }
                    }
                }
            })
        } catch (error: RemoteException) {
            if (active === session) {
                retire(session, PythonWorkerProofStatus.ERROR, "Worker connection lost: ${error.message}")
            }
        }
    }

    private fun sendCapabilityResult(session: Session, result: PythonWorkerCapabilityResult) {
        if (active !== session || !session.runSent) return
        try {
            session.messenger?.send(Message.obtain(null, PythonWorkerProofProtocol.CAPABILITY_RESULT).apply {
                replyTo = replies
                data = Bundle().apply {
                    putLong(PythonWorkerProofProtocol.SESSION_ID, session.id)
                    putLong(PythonWorkerProofProtocol.REQUEST_ID, result.requestId)
                    putString(PythonWorkerProofProtocol.STATUS, result.status)
                    putString(PythonWorkerProofProtocol.MESSAGE, result.message)
                }
            })
        } catch (error: RemoteException) {
            retire(session, PythonWorkerProofStatus.ERROR, "Worker connection lost: ${error.message}")
        }
    }

    /** Invalidate the run before requesting any cleanup or invoking remote code. */
    private fun retire(session: Session, outcome: PythonWorkerProofStatus, event: String) {
        if (active !== session) return
        active = null
        retiring = session
        terminalStatus = outcome
        // Invalidation comes first: queued work cannot begin and cancelled callbacks cannot deliver
        // a result after Stop. NonCancellable physical cleanup still belongs to this retiring run.
        session.capabilities.invalidate()
        mutableState.value = mutableState.value.copy(status = PythonWorkerProofStatus.STOPPING)
        record(event)
        if (!session.bound && session.binder == null) {
            finishCleanup(session)
            return
        }
        requestTermination(session)
        if (retiring === session) startCleanup(session)
    }

    private fun requestTermination(session: Session) {
        if (session.binder == null) return // A pending bind is retained long enough to identify/stop its worker.
        send(session, PythonWorkerProofProtocol.STOP)
        session.pid?.takeIf { session.binder?.isBinderAlive == true }?.let(::killWorker)
        unbind(session)
    }

    private fun killWorker(pid: Int) {
        if (!isWorkerProofProcessIdSafe(pid, Process.myPid())) return
        try {
            Process.killProcess(pid)
        } catch (error: SecurityException) {
            record("Unable to terminate worker: ${error.message}")
        }
    }

    private fun startCleanup(session: Session) {
        cleanupJob?.cancel()
        cleanupJob = scope.launch {
            val deadline = SystemClock.elapsedRealtime() + STOP_CONNECTION_TIMEOUT_MS
            while (retiring === session && SystemClock.elapsedRealtime() < deadline) {
                if (session.binder?.isBinderAlive == false) {
                    finishCleanup(session)
                    return@launch
                }
                delay(STOP_POLL_INTERVAL_MS)
            }
            if (retiring !== session) return@launch

            // Stop may precede onServiceConnected. Unbinding destroys the bound-only service; find only
            // this app's dedicated process if its PID could not arrive before the connection deadline.
            unbind(session)
            val lookup = findWorkerProcess()
            if (retiring !== session) return@launch
            if (!lookup.reliable) {
                record("Unable to confirm worker shutdown; another run remains blocked. Stop can retry cleanup.")
                return@launch
            }
            val pid = lookup.pid
            if (pid == null) {
                finishCleanup(session)
                return@launch
            }
            killWorker(pid)
            repeat(STOP_EXIT_POLL_COUNT) {
                delay(STOP_POLL_INTERVAL_MS)
                if (retiring !== session) return@launch
                val exited = findWorkerProcess()
                if (exited.reliable && exited.pid == null) {
                    finishCleanup(session)
                    return@launch
                }
            }
            // Keep Play blocked instead of attaching a new run to an interpreter which did not exit.
            record("Worker has not exited yet; another run remains blocked. Stop can retry cleanup.")
        }
    }

    private suspend fun findWorkerProcess(): ProcessLookup = withContext(Dispatchers.Default) {
        try {
            val processName = appContext.packageName + PythonWorkerProofProtocol.WORKER_PROCESS_SUFFIX
            val processes = appContext.getSystemService(ActivityManager::class.java)?.runningAppProcesses
                ?: return@withContext ProcessLookup(reliable = false)
            ProcessLookup(
                reliable = true,
                pid = processes.firstOrNull { it.processName == processName && it.uid == Process.myUid() }
                    ?.pid?.takeIf { isWorkerProofProcessIdSafe(it, Process.myPid()) },
            )
        } catch (_: Exception) {
            ProcessLookup(reliable = false)
        }
    }

    private fun finishCleanup(session: Session) {
        if (retiring !== session) return
        session.workerExited = true
        cleanupJob?.cancel()
        cleanupJob = null
        if (!session.capabilities.isDrained) return
        retiring = null
        unbind(session)
        session.binder?.let { binder ->
            try {
                binder.unlinkToDeath(session.deathRecipient, 0)
            } catch (_: NoSuchElementException) {
                // Death may already have removed the recipient.
            }
        }
        mutableState.value = mutableState.value.copy(status = terminalStatus)
        record("Worker released; the next run will start a fresh interpreter.")
        if (closed) scope.cancel()
    }

    private fun unbind(session: Session) {
        if (!session.bound) return
        session.bound = false
        try {
            appContext.unbindService(session)
        } catch (_: IllegalArgumentException) {
            // Android may already have removed a failed binding.
        }
    }

    private fun record(event: String) {
        if (event.isBlank()) return
        mutableState.value = mutableState.value.copy(
            events = (mutableState.value.events + event).takeLast(MAX_EVENTS),
        )
    }

    private fun connectionLost(session: Session, description: String) {
        if (active === session) retire(session, PythonWorkerProofStatus.ERROR, description)
        else if (retiring === session && session.binder?.isBinderAlive == false) finishCleanup(session)
    }

    private inner class Session(
        val id: Long,
        val program: String,
        val source: String?,
        val snapshotJson: String?,
        val projectDirectory: File?,
    ) : ServiceConnection {
        var bound = false
        var binder: IBinder? = null
        var messenger: Messenger? = null
        var pid: Int? = null
        var runSent = false
        var workerExited = false
        val capabilities = PythonWorkerCapabilityRequests(
            scope = scope,
            executor = capabilityExecutor,
            onResult = { result -> mainHandler.post { sendCapabilityResult(this, result) } },
            onDrained = {
                mainHandler.post { if (workerExited) finishCleanup(this) }
            },
        )
        val deathRecipient = IBinder.DeathRecipient {
            mainHandler.post { connectionLost(this, "Python worker exited unexpectedly.") }
        }

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (active !== this && retiring !== this) return
            binder = service
            messenger = Messenger(service)
            try {
                service.linkToDeath(deathRecipient, 0)
                send(this, PythonWorkerProofProtocol.HELLO)
                if (retiring === this) requestTermination(this)
            } catch (error: RemoteException) {
                connectionLost(this, "Unable to connect to Python worker: ${error.message}")
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            connectionLost(this, "Python worker disconnected unexpectedly.")
        }

        override fun onBindingDied(name: ComponentName) {
            connectionLost(this, "Python worker binding died unexpectedly.")
        }

        override fun onNullBinding(name: ComponentName) {
            connectionLost(this, "Python worker did not provide a service connection.")
        }
    }

    private data class ProcessLookup(val reliable: Boolean, val pid: Int? = null)

    private companion object {
        val nextSessionId = AtomicLong(SystemClock.elapsedRealtimeNanos())
        const val MAX_EVENTS = 60
        const val STOP_CONNECTION_TIMEOUT_MS = 2_000L
        const val STOP_POLL_INTERVAL_MS = 50L
        const val STOP_EXIT_POLL_COUNT = 20
    }
}

/** Do not allow malformed replies or failed process lookup to target the app's own process. */
internal fun isWorkerProofProcessIdSafe(workerPid: Int, hostPid: Int): Boolean =
    workerPid > 0 && workerPid != hostPid
