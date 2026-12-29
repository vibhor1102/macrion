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
package io.github.vibhor1102.macrion.feature.tutorial.impl.monitoring

import android.graphics.Rect

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.common.tutorial.domain.MonitoredViewsManager
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredViewType
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class MonitoredViewsManagerImpl @Inject constructor(
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    private val displayConfigManager: DisplayConfigManager,
) : MonitoredViewsManager {

    private val coroutineScopeIo: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val monitoredClicks: MutableMap<MonitoredViewType, () -> Unit> = mutableMapOf()
    private val composePositions: MutableMap<MonitoredViewType, MutableStateFlow<Rect>> = mutableMapOf()
    private val composeTexts: MutableMap<MonitoredViewType, MutableStateFlow<String?>> = mutableMapOf()
    private val composeClickHandlers: MutableMap<MonitoredViewType, () -> Unit> = mutableMapOf()

    private val textMonitoringJobs: MutableMap<MonitoredViewType, Job> = mutableMapOf()

    private val isViewMonitoringEnabled = MutableStateFlow(false)

    internal fun setViewMonitoringState(isEnabled: Boolean) {
        isViewMonitoringEnabled.value = isEnabled
    }

    override fun isViewMonitoringEnabled(): StateFlow<Boolean> = isViewMonitoringEnabled

    @Synchronized
    override fun updatePosition(type: MonitoredViewType, position: Rect) {
        val safeInset = displayConfigManager.displayConfig.safeInsetTopPx
        val adjusted = if (position.isEmpty) Rect(position) else Rect(
            position.left,
            position.top - safeInset,
            position.right,
            position.bottom - safeInset,
        )
        val flow = composePositions.getOrPut(type) { MutableStateFlow(Rect()) }
        flow.value = adjusted
    }

    @Synchronized
    override fun setClickHandler(type: MonitoredViewType, onClick: () -> Unit) {
        composeClickHandlers[type] = onClick
    }

    @Synchronized
    override fun updateText(type: MonitoredViewType, text: String?) {
        val flow = composeTexts.getOrPut(type) { MutableStateFlow(null) }
        flow.value = text
    }

    @Synchronized
    override fun detach(type: MonitoredViewType) {
        composeClickHandlers.remove(type)
        composePositions[type]?.value = Rect()
        composeTexts[type]?.value = null
    }

    override fun notifyClick(type: MonitoredViewType) {
        val listener = synchronized(this) { monitoredClicks.remove(type) }
        listener?.invoke()
    }

    @Synchronized
    override fun getViewPosition(type: MonitoredViewType): StateFlow<Rect> =
        composePositions.getOrPut(type) { MutableStateFlow(Rect()) }

    override fun performClick(type: MonitoredViewType): Boolean {
        notifyClick(type)
        synchronized(this) { composeClickHandlers[type] }?.let { handler ->
            handler.invoke()
            return true
        }
        return false
    }

    @Synchronized
    fun setExpectedViews(types: Set<MonitoredViewType>) {
        types.forEach { type ->
            composePositions.getOrPut(type) { MutableStateFlow(Rect()) }
        }
    }

    @Synchronized
    fun clearExpectedViews() {
        monitoredClicks.clear()
        textMonitoringJobs.values.forEach { it.cancel() }
        textMonitoringJobs.clear()
        composePositions.clear()
        composeTexts.clear()
        composeClickHandlers.clear()
    }

    @Synchronized
    fun monitorNextClick(type: MonitoredViewType, listener: () -> Unit) {
        monitoredClicks[type] = listener
    }

    @Synchronized
    fun stopNextClickMonitoring(type: MonitoredViewType) {
        monitoredClicks.remove(type)
    }

    fun monitorText(type: MonitoredViewType, text: String, listener: () -> Unit) =
        monitorValue(type, matches = { it == text }, listener)

    fun monitorNumber(type: MonitoredViewType, number: Double, listener: () -> Unit) =
        monitorValue(type, matches = { it?.toDoubleOrNull() == number }, listener)

    private fun monitorValue(type: MonitoredViewType, matches: (String?) -> Boolean, listener: () -> Unit) {
        val monitor = synchronized(this) {
            textMonitoringJobs.remove(type)?.cancel()
            val flow = composeTexts.getOrPut(type) { MutableStateFlow(null) }
            coroutineScopeIo.launch(start = CoroutineStart.LAZY) {
                flow.first(matches)
                listener()
            }.also { textMonitoringJobs[type] = it }
        }
        monitor.start()
    }

    @Synchronized
    fun stopMonitoring(type: MonitoredViewType) {
        monitoredClicks.remove(type)
        textMonitoringJobs.remove(type)?.cancel()
    }
}
