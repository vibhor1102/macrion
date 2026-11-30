/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.common.tutorial.impl.engine.subject

import android.util.Log

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialSubjectController
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.tutorial.subject.TutorialSubject
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.tutorial.subject.quickclickgame.QuickClickGameTargetType
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.state.TutorialSubjectState

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds


internal class QuickClickGameEngine (
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    private val game: TutorialSubject.QuickClickGame,
) : TutorialSubjectController.QuickClickGame {

    private val coroutineScopeIo: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private var gameJob: Job? = null
    private val onGameCompleted = AtomicReference<((isWon: Boolean) -> Boolean)?>(null)


    private val _state: MutableStateFlow<TutorialSubjectState.QuickClickGame> = MutableStateFlow(defaultState())
    override val state: StateFlow<TutorialSubjectState.QuickClickGame> = _state


    override fun start() {
        val round = synchronized(this) {
            if (gameJob != null) return
            coroutineScopeIo.launch(start = CoroutineStart.LAZY) {
                playRound(currentCoroutineContext().job)
            }.also { gameJob = it }
        }
        round.start()
    }

    private suspend fun playRound(round: Job) {
        try {
            synchronized(this) {
                if (gameJob !== round) return
                Log.d(TAG, "Start game")
                _state.value = defaultState().copy(
                    timeLeft = game.durationSeconds,
                    targets = game.rules.onStart(),
                )
            }

            for (secondsLeft in game.durationSeconds - 1 downTo 0) {
                delay(1.seconds)
                synchronized(this) {
                    if (gameJob !== round) return
                    val current = _state.value
                    val targets = game.rules.onTimerTick(current.targets, secondsLeft)
                    _state.value = current.copy(
                        timeLeft = secondsLeft,
                        targets = targets,
                        score = game.rules.getScore(),
                    )
                }
            }

            val (listener, isWon) = synchronized(this) {
                if (gameJob !== round) return
                val won = game.rules.getScore() > game.scoreToReach
                val completionListener = onGameCompleted.get()
                Log.d(TAG, "Game over, victory=$won")
                _state.value = _state.value.copy(
                    isFinished = true,
                    isWon = won,
                    timeLeft = 0,
                    targets = emptyMap(),
                )
                completionListener to won
            }

            if (round.isActive && listener?.invoke(isWon) == true) {
                onGameCompleted.compareAndSet(listener, null)
            }
        } finally {
            synchronized(this) {
                if (gameJob === round) gameJob = null
            }
        }
    }

    @Synchronized
    override fun stop() {
        Log.d(TAG, "Stop game")
        onGameCompleted.set(null)
        val stoppedRound = gameJob
        gameJob = null
        stoppedRound?.cancel()
        _state.value = defaultState()
    }

    @Synchronized
    override fun onGameTargetHit(target: QuickClickGameTargetType) {
        val current = _state.value
        if (gameJob == null || current.timeLeft <= 0) return
        val targets = game.rules.onTargetHit(current.targets, target)
        _state.value = current.copy(targets = targets, score = game.rules.getScore())
    }

    fun monitorNextCompletion(listener: ((isWon: Boolean) -> Boolean)?) {
        onGameCompleted.set(listener)
    }

    private fun defaultState(): TutorialSubjectState.QuickClickGame =
        TutorialSubjectState.QuickClickGame(
            subject = game,
            isFinished = false,
            isWon = null,
            timeLeft = 0,
            score = 0,
            targets = emptyMap(),
        )
}



private const val TAG = "TutorialGameEngine"