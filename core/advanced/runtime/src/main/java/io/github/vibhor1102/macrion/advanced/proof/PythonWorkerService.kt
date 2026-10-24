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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.ActivityManager
import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.util.Log
import androidx.annotation.Keep
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.util.concurrent.Executors
import io.github.vibhor1102.macrion.advanced.project.PythonRunProject

/**
 * Dedicated, bound-only process for bundled samples and saved authored programs. The main looper never
 * enters Python, so STOP does not depend on Python releasing the GIL.
 */
class PythonWorkerService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper(), ::handleRequest)
    private val requestMessenger = Messenger(mainHandler)
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "MacrionPythonProof").apply { isDaemon = true }
    }

    // Owned by the main looper; background output is delivered back onto it.
    private var session: Session? = null
    private var activeRun: Run? = null
    private var destroyed = false
    private var isWorkerProcess = false

    override fun onCreate() {
        super.onCreate()
        isWorkerProcess = currentProcessName() == packageName + PythonWorkerProofProtocol.WORKER_PROCESS_SUFFIX
    }

    override fun onBind(intent: Intent): IBinder = requestMessenger.binder

    override fun onDestroy() {
        destroyed = true
        activeRun?.capabilities?.close()
        activeRun = null
        session = null
        executor.shutdownNow()
        super.onDestroy()
        // A Python CPU loop need not react to a Java interrupt. Never join it.
        // Releasing the binding must also dispose of this interpreter process.
        terminateWorkerProcess()
    }

    private fun handleRequest(request: Message): Boolean {
        if (destroyed) return true

        val sessionId = request.data.getLong(PythonWorkerProofProtocol.SESSION_ID)
        when (request.what) {
            PythonWorkerProofProtocol.HELLO -> handleHello(sessionId, request.replyTo)
            PythonWorkerProofProtocol.RUN -> handleRun(sessionId, request.data)
            PythonWorkerProofProtocol.CAPABILITY_RESULT -> {
                activeRun?.takeIf { it.session.id == sessionId }?.capabilities?.complete(
                    id = request.data.getLong(PythonWorkerProofProtocol.REQUEST_ID),
                    status = request.data.getString(PythonWorkerProofProtocol.STATUS).orEmpty(),
                    message = request.data.getString(PythonWorkerProofProtocol.MESSAGE).orEmpty(),
                )
            }
            PythonWorkerProofProtocol.STOP -> {
                if (session?.id == sessionId) {
                    // The host records intentional Stop before sending this request.
                    activeRun?.capabilities?.close()
                    activeRun = null
                    session = null
                    executor.shutdownNow()
                    terminateWorkerProcess()
                }
            }
            else -> session?.takeIf { it.id == sessionId }?.let {
                sendReply(it, PythonWorkerProofProtocol.ERROR, "Unknown proof request: ${request.what}")
            }
        }
        return true
    }

    private fun handleHello(sessionId: Long, replyTo: Messenger?) {
        if (sessionId <= 0L || replyTo == null) return
        val incomingSession = Session(sessionId, replyTo)
        if (!isWorkerProcess) {
            sendReply(incomingSession, PythonWorkerProofProtocol.ERROR, "Python worker is not in its dedicated process")
            return
        }
        if (activeRun != null) {
            sendReply(incomingSession, PythonWorkerProofProtocol.ERROR, "A proof sample is already running")
            return
        }
        session = incomingSession
        // No interpreter initialization on the main looper. READY gives the host
        // the worker PID before any Python startup or sample can become stuck.
        sendReply(incomingSession, PythonWorkerProofProtocol.READY, "Worker connected")
    }

    private fun handleRun(sessionId: Long, fields: Bundle) {
        val runSession = session?.takeIf { it.id == sessionId } ?: return
        val program = fields.getString(PythonWorkerProofProtocol.PROGRAM)
        if (activeRun != null) {
            sendReply(runSession, PythonWorkerProofProtocol.ERROR, "A proof sample is already running")
            return
        }
        if (program !in PythonWorkerProofProtocol.programs) {
            sendReply(runSession, PythonWorkerProofProtocol.ERROR, "Unknown proof sample: $program")
            return
        }
        val source = fields.getString(PythonWorkerProofProtocol.SOURCE)
        val snapshot = fields.getString(PythonWorkerProofProtocol.SNAPSHOT)
        val projectDirectory = fields.getString(PythonWorkerProofProtocol.PROJECT_DIRECTORY)
        if (program == PythonWorkerProofProtocol.PROGRAM_AUTHORED && (
                (source == null) == (projectDirectory == null) ||
                    source != null && source.length > PythonWorkerProofProtocol.MAX_SOURCE_LENGTH ||
                    projectDirectory != null && projectDirectory.length > 4096 ||
                    snapshot == null || snapshot.length > PythonWorkerProofProtocol.MAX_SNAPSHOT_LENGTH
                )) {
            sendReply(runSession, PythonWorkerProofProtocol.ERROR, "Missing or oversized saved-program payload")
            return
        }

        val run = Run(runSession)
        run.capabilities = PythonWorkerCapabilities(
            submitRequest = { id, operation, payload ->
                postCapability(run, PythonWorkerProofProtocol.CAPABILITY_REQUEST, id, operation, payload)
            },
            cancelRequest = { id ->
                postCapability(run, PythonWorkerProofProtocol.CAPABILITY_CANCEL, id)
            },
        )
        activeRun = run
        executor.execute {
            try {
                if (!Python.isStarted()) Python.start(AndroidPlatform(applicationContext))
                val output = PythonWorkerProofOutput(
                    emit = { text -> postReply(run, PythonWorkerProofProtocol.OUTPUT, text) },
                    fail = { text -> postReply(run, PythonWorkerProofProtocol.ERROR, text, terminal = true) },
                )
                val module = when {
                    program == PythonWorkerProofProtocol.PROGRAM_AUTHORED -> PythonWorkerProofProtocol.AUTHORED_PYTHON_MODULE
                    program == PythonWorkerProofProtocol.PROGRAM_SCREEN_ROUNDTRIP -> PythonWorkerProofProtocol.SCREEN_PYTHON_MODULE
                    program in PythonWorkerProofProtocol.routinePrograms -> PythonWorkerProofProtocol.ROUTINE_PYTHON_MODULE
                    else -> PythonWorkerProofProtocol.PYTHON_MODULE
                }
                val sample = Python.getInstance().getModule(module)
                val authoredStopped = if (program == PythonWorkerProofProtocol.PROGRAM_AUTHORED) {
                    val result = if (projectDirectory == null) sample.callAttr("run_source", source, snapshot, output, run.capabilities)
                        else sample.callAttr("run_project", PythonRunProject.resolve(filesDir, projectDirectory).path,
                            snapshot, output, run.capabilities)
                    result.callAttr("get", "status").toString() == "stopped"
                } else if (program == PythonWorkerProofProtocol.PROGRAM_SCREEN_ROUNDTRIP) {
                    sample.callAttr("run_sample", program, output, run.capabilities)
                    false
                } else {
                    sample.callAttr("run_sample", program, output)
                    false
                }
                postReply(
                    run,
                    if (authoredStopped) PythonWorkerProofProtocol.RUN_STOPPED else PythonWorkerProofProtocol.COMPLETED,
                    when {
                        authoredStopped -> "Python macro stopped"
                        program == PythonWorkerProofProtocol.PROGRAM_AUTHORED -> "Python macro completed"
                        else -> "Python sample completed"
                    },
                    terminal = true,
                )
            } catch (error: Exception) {
                // Python/source-staging errors are run diagnostics, not Android app crashes.
                // JVM Errors remain uncaught for the app's crash reporting path.
                val javaCause = error.cause
                if (javaCause is Error) throw javaCause
                postReply(run, PythonWorkerProofProtocol.ERROR, error.stackTraceToString(), terminal = true)
            }
        }
    }

    private fun postReply(run: Run, what: Int, text: String, terminal: Boolean = false) {
        mainHandler.post {
            // Object identity distinguishes runs even if a session is reused.
            if (destroyed || session !== run.session || activeRun !== run) return@post
            if (terminal) {
                run.capabilities.close()
                activeRun = null
            }
            sendReply(run.session, what, text)
        }
    }

    private fun postCapability(run: Run, what: Int, id: Long, operation: String? = null, payload: String? = null) {
        mainHandler.post {
            if (destroyed || session !== run.session || activeRun !== run) {
                run.capabilities.complete(id, PythonWorkerProofProtocol.STATUS_CANCELLED, "The Python run ended")
                return@post
            }
            sendReply(run.session, what, "", Bundle().apply {
                putLong(PythonWorkerProofProtocol.REQUEST_ID, id)
                if (operation != null) putString(PythonWorkerProofProtocol.OPERATION, operation)
                if (payload != null) putString(PythonWorkerProofProtocol.PAYLOAD, payload)
            })
        }
    }

    private fun sendReply(replySession: Session, what: Int, text: String, fields: Bundle? = null) {
        val response = Message.obtain(null, what).apply {
            data = Bundle().apply {
                if (fields != null) putAll(fields)
                putLong(PythonWorkerProofProtocol.SESSION_ID, replySession.id)
                putInt(PythonWorkerProofProtocol.PID, Process.myPid())
                putString(PythonWorkerProofProtocol.MESSAGE, text.take(MAX_MESSAGE_LENGTH))
            }
        }
        try {
            replySession.replyTo.send(response)
        } catch (error: RemoteException) {
            Log.i(TAG, "Proof host is no longer available", error)
            activeRun?.capabilities?.close()
            activeRun = null
            session = null
            executor.shutdownNow()
            terminateWorkerProcess()
        }
    }

    private fun terminateWorkerProcess() {
        // Guard against accidentally declaring this service in the app process.
        if (isWorkerProcess) {
            destroyed = true
            Process.killProcess(Process.myPid())
        }
    }

    private fun currentProcessName(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) Application.getProcessName()
        else getSystemService(ActivityManager::class.java)
            ?.runningAppProcesses
            ?.firstOrNull { it.pid == Process.myPid() }
            ?.processName

    private class Session(val id: Long, val replyTo: Messenger)
    private class Run(val session: Session) {
        lateinit var capabilities: PythonWorkerCapabilities
    }

    private companion object {
        const val TAG = "PythonWorkerProof"
        const val MAX_MESSAGE_LENGTH = 8_000
    }
}

/** Called reflectively by Python; retain its method name in performance builds. */
@Keep
class PythonWorkerProofOutput internal constructor(
    private val emit: (String) -> Unit,
    private val fail: (String) -> Unit = {},
) {
    @Keep
    fun write(message: String) = emit(message)

    /** A known run failure lets the host stop even if another Python peer is stuck. */
    @Keep
    fun error(message: String) = fail(message)
}
