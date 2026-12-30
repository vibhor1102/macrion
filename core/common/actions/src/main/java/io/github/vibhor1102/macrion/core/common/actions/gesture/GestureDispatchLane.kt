package io.github.vibhor1102.macrion.core.common.actions.gesture

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/**
 * Execution lane used to submit accessibility gestures and receive platform completion callbacks.
 *
 * Separating gesture submission and callbacks from the main looper avoids stalling touch automation
 * behind Compose recompositions, overlay layout passes, or dialog animations.
 */
interface GestureDispatchLane {
    val dispatcher: CoroutineDispatcher

    /** Handler passed to [android.accessibilityservice.AccessibilityService.dispatchGesture]. */
    fun callbackHandler(): Handler?
}

/**
 * Default lane for unit tests and direct constructor callers that control [Dispatchers.Main].
 */
internal object MainGestureDispatchLane : GestureDispatchLane {
    override val dispatcher: CoroutineDispatcher
        get() = Dispatchers.Main.immediate

    override fun callbackHandler(): Handler? = null
}

/**
 * Production lane backed by a dedicated lazily started [HandlerThread] for both submission and
 * completion callbacks.
 */
@Singleton
internal class HandlerThreadGestureDispatchLane @Inject constructor() : GestureDispatchLane {

    private class StartedLane {
        val thread = HandlerThread(THREAD_NAME, Process.THREAD_PRIORITY_DEFAULT).apply {
            isDaemon = true
            start()
        }
        val looper: Looper = thread.looper
        val handler = Handler(looper)
        val dispatcher = HandlerCoroutineDispatcher(handler, looper)
    }

    private val lane: StartedLane by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { StartedLane() }

    override val dispatcher: CoroutineDispatcher
        get() = lane.dispatcher

    override fun callbackHandler(): Handler = lane.handler

    internal fun shutdown() {
        lane.thread.quitSafely()
    }

    private companion object {
        const val THREAD_NAME = "MacrionGesture"
    }
}

private class HandlerCoroutineDispatcher(
    private val handler: Handler,
    private val looper: Looper,
) : CoroutineDispatcher() {
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = Looper.myLooper() !== looper

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        handler.post(block)
    }
}
