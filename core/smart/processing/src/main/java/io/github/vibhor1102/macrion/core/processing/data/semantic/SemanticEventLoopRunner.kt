package io.github.vibhor1102.macrion.core.processing.data.semantic

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds

/**
 * Event-driven loop for zero-capture native semantic scenarios.
 *
 * Wakes on:
 * - coalesced accessibility events (bounded by [SemanticTraversalBudget.minEventIntervalMs])
 * - immediate broadcast arrival signals
 * - earliest active timer deadline or cooldown expiry via [nextTimerDeadlineMs] / [nextCooldownDeadlineMs]
 * - display geometry / rotation changes
 *
 * Uses independent atomic pending flags plus a conflated wake signal so broadcast/geometry
 * notifications never starve or leak an accessibility-event coalescing flag under storms.
 */
class SemanticEventLoopRunner(
    private val treeProvider: SemanticTreeProvider,
    private val budget: SemanticTraversalBudget = SemanticTraversalBudget(),
    private val nextTimerDeadlineMs: () -> Long? = { null },
    private val nextCooldownDeadlineMs: () -> Long? = { null },
    private val elapsedRealtimeMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onEvaluate: suspend (reason: SemanticTriggerReason) -> SemanticLoopAction,
    private val onFallbackRequired: (SemanticFallbackReason) -> Unit,
) {
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)
    private val pendingGeometry = AtomicBoolean(false)
    private val pendingBroadcast = AtomicBoolean(false)
    private val pendingA11yEvent = AtomicBoolean(false)

    private val evaluations = AtomicLong()
    private val eventsReceived = AtomicLong()
    private val eventsCoalesced = AtomicLong()
    private val captureBypassedCount = AtomicLong()
    private val fallbackCount = AtomicLong()
    private val timerWakeups = AtomicLong()
    private val broadcastWakeups = AtomicLong()
    private val cooldownWakeups = AtomicLong()
    private val geometryWakeups = AtomicLong()

    fun snapshotMetrics(): SemanticEvaluationMetrics = SemanticEvaluationMetrics(
        evaluations = evaluations.get(),
        eventsReceived = eventsReceived.get(),
        eventsCoalesced = eventsCoalesced.get(),
        captureBypassedCount = captureBypassedCount.get(),
        fallbackCount = fallbackCount.get(),
        timerWakeups = timerWakeups.get(),
        broadcastWakeups = broadcastWakeups.get(),
        cooldownWakeups = cooldownWakeups.get(),
        geometryWakeups = geometryWakeups.get(),
    )

    fun signal(reason: SemanticTriggerReason) {
        when (reason) {
            SemanticTriggerReason.ACCESSIBILITY_EVENT -> {
                eventsReceived.incrementAndGet()
                if (!pendingA11yEvent.compareAndSet(false, true)) {
                    eventsCoalesced.incrementAndGet()
                    return
                }
            }
            SemanticTriggerReason.BROADCAST_RECEIVED -> {
                broadcastWakeups.incrementAndGet()
                pendingBroadcast.set(true)
            }
            SemanticTriggerReason.GEOMETRY_CHANGED -> {
                geometryWakeups.incrementAndGet()
                pendingGeometry.set(true)
            }
            SemanticTriggerReason.TIMER_DEADLINE -> {
                timerWakeups.incrementAndGet()
            }
            SemanticTriggerReason.COOLDOWN_EXPIRED -> {
                cooldownWakeups.incrementAndGet()
            }
            SemanticTriggerReason.INITIAL_EVALUATION -> Unit
        }
        wakeChannel.trySend(Unit)
    }

    private fun consumePendingReason(): SemanticTriggerReason? = when {
        pendingGeometry.compareAndSet(true, false) -> SemanticTriggerReason.GEOMETRY_CHANGED
        pendingBroadcast.compareAndSet(true, false) -> SemanticTriggerReason.BROADCAST_RECEIVED
        pendingA11yEvent.compareAndSet(true, false) -> SemanticTriggerReason.ACCESSIBILITY_EVENT
        else -> null
    }

    suspend fun run() = coroutineScope {
        val collector = launch {
            treeProvider.events.collect {
                signal(SemanticTriggerReason.ACCESSIBILITY_EVENT)
            }
        }
        var lastEventEvalMs = Long.MIN_VALUE
        try {
            var pendingReason: SemanticTriggerReason? = SemanticTriggerReason.INITIAL_EVALUATION
            while (currentCoroutineContext().isActive) {
                val reason = pendingReason ?: consumePendingReason() ?: awaitNextWakeup()
                pendingReason = null
                currentCoroutineContext().ensureActive()

                if (reason == SemanticTriggerReason.ACCESSIBILITY_EVENT && lastEventEvalMs != Long.MIN_VALUE) {
                    val elapsed = elapsedRealtimeMs() - lastEventEvalMs
                    val waitMs = budget.minEventIntervalMs - elapsed
                    if (waitMs > 0L) {
                        val preempted = withTimeoutOrNull(waitMs.milliseconds) {
                            wakeChannel.receive()
                            true
                        } == true
                        if (preempted && (pendingGeometry.get() || pendingBroadcast.get())) {
                            pendingReason = consumePendingReason()
                            pendingA11yEvent.set(true)
                            continue
                        }
                    }
                }

                if (treeProvider.isKeyguardLocked()) {
                    fallbackCount.incrementAndGet()
                    onFallbackRequired(SemanticFallbackReason.LOCKSCREEN_ACTIVE)
                    return@coroutineScope
                }

                evaluations.incrementAndGet()
                captureBypassedCount.incrementAndGet()
                if (reason == SemanticTriggerReason.ACCESSIBILITY_EVENT || reason == SemanticTriggerReason.INITIAL_EVALUATION) {
                    lastEventEvalMs = elapsedRealtimeMs()
                }

                when (val action = onEvaluate(reason)) {
                    SemanticLoopAction.Continue -> Unit
                    SemanticLoopAction.Stop -> return@coroutineScope
                    is SemanticLoopAction.Fallback -> {
                        fallbackCount.incrementAndGet()
                        onFallbackRequired(action.reason)
                        return@coroutineScope
                    }
                }
            }
        } finally {
            collector.cancel()
        }
    }

    private suspend fun awaitNextWakeup(): SemanticTriggerReason {
        val timerMs = nextTimerDeadlineMs()
        val cooldownMs = nextCooldownDeadlineMs()
        val nextReason: SemanticTriggerReason
        val deadlineMs: Long
        when {
            timerMs == null && cooldownMs == null -> {
                wakeChannel.receive()
                return consumePendingReason() ?: SemanticTriggerReason.ACCESSIBILITY_EVENT
            }
            timerMs != null && (cooldownMs == null || timerMs <= cooldownMs) -> {
                nextReason = SemanticTriggerReason.TIMER_DEADLINE
                deadlineMs = timerMs
            }
            else -> {
                nextReason = SemanticTriggerReason.COOLDOWN_EXPIRED
                deadlineMs = cooldownMs!!
            }
        }

        val delayMs = (deadlineMs - elapsedRealtimeMs()).coerceAtLeast(0L)
        if (delayMs == 0L) {
            return consumePendingReason() ?: nextReason.also(::recordDeadlineWakeup)
        }
        val woke = withTimeoutOrNull(delayMs.milliseconds) {
            wakeChannel.receive()
            true
        }
        return if (woke == true) {
            consumePendingReason() ?: nextReason
        } else {
            nextReason.also(::recordDeadlineWakeup)
        }
    }

    private fun recordDeadlineWakeup(reason: SemanticTriggerReason) {
        when (reason) {
            SemanticTriggerReason.TIMER_DEADLINE -> timerWakeups.incrementAndGet()
            SemanticTriggerReason.COOLDOWN_EXPIRED -> cooldownWakeups.incrementAndGet()
            else -> Unit
        }
    }
}

sealed interface SemanticLoopAction {
    data object Continue : SemanticLoopAction
    data object Stop : SemanticLoopAction
    data class Fallback(val reason: SemanticFallbackReason) : SemanticLoopAction
}
