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
package io.github.vibhor1102.macrion.feature.smart.config.data.base

import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import com.sun.management.ThreadMXBean
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.interfaces.Completable
import io.github.vibhor1102.macrion.core.base.interfaces.Identifiable
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.feature.smart.config.data.CountersEditor
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger

private data class CountedItem(
    override val id: Identifier,
    val name: String,
    val payload: List<String>,
    val valid: Boolean = true,
    val equalsCounter: AtomicInteger? = null,
) : Identifiable, Completable {
    override fun isComplete(): Boolean = valid

    override fun equals(other: Any?): Boolean {
        equalsCounter?.incrementAndGet()
        if (this === other) return true
        if (other !is CountedItem) return false
        return id == other.id && name == other.name && valid == other.valid && payload == other.payload
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + payload.hashCode()
        result = 31 * result + valid.hashCode()
        return result
    }
}

private class CountingListEditor<Item, Parent>(
    canBeEmpty: Boolean = false,
    parentItem: MutableStateFlow<Parent?>,
    parentAffectsValidity: (Parent?, Parent?) -> Boolean = { old, new -> old != new },
) : ListEditor<Item, Parent>(
    canBeEmpty = canBeEmpty,
    parentItem = parentItem,
    parentAffectsValidity = parentAffectsValidity,
) where Item : Identifiable, Item : Completable {
    var validityChecks = 0

    override fun itemCanBeSaved(item: Item?, parent: Parent?): Boolean {
        validityChecks++
        return super.itemCanBeSaved(item, parent)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class IncrementalEditorStateBenchmarkTest {

    @After
    fun tearDown() {
        EditorReactiveOptimizations.incrementalEditorStateEnabled = false
    }

    // --- FUNCTIONAL PARITY ---

    @Test
    fun `list editor parity across edit revert invalid add delete reorder and replace`() = runBlocking {
        val baseline = runListLifecycle(enabled = false)
        val incremental = runListLifecycle(enabled = true)
        assertEquals(baseline, incremental)
    }

    @Test
    fun `action validity updates when parent conditionOperator or shouldBeDetected changes`() = runBlocking {
        for (enabled in listOf(false, true)) {
            EditorReactiveOptimizations.incrementalEditorStateEnabled = enabled
            val scenario = buildScenario()
            val condId = Identifier(databaseId = 10L)
            val cond = ScreenCondition.Color(
                id = condId,
                eventId = Identifier(databaseId = 1L),
                name = "Target",
                priority = 0,
                shouldBeDetected = true,
                color = Color.RED,
                detectionArea = Rect(0, 0, 100, 100),
                threshold = 10,
            )
            val clickOnCond = Click(
                id = Identifier(databaseId = 20L),
                eventId = Identifier(databaseId = 1L),
                name = "Click target",
                priority = 0,
                pressDuration = 50L,
                positionType = Click.PositionType.ON_DETECTED_CONDITION,
                clickOnConditionId = condId,
            )
            val event = ScreenEvent(
                id = Identifier(databaseId = 1L),
                scenarioId = scenario.id,
                name = "Event",
                conditionOperator = AND,
                priority = 0,
                enabledOnStart = true,
                conditions = listOf(cond),
                actions = listOf(clickOnCond),
                keepDetecting = false,
                cooldownMs = 0L,
            )

            val editor = ScenarioEditor()
            val state = EditionState(editor)
            editor.startEdition(scenario, listOf(event), emptyList(), emptyList())
            editor.startEventEdition(event)

            val actionsEditor = editor.currentEventEditor.value!!.actionsEditor
            assertTrue("mode=$enabled initial valid", actionsEditor.listState.first().canBeSaved)

            // Flip shouldBeDetected -> false: clickOnCond becomes invalid under AND!
            editor.updateEditedEvent(event.copy(conditions = listOf(cond.copy(shouldBeDetected = false))))
            assertFalse("mode=$enabled invalid after shouldBeDetected=false", actionsEditor.listState.first().canBeSaved)

            // Switch operator AND -> OR: clickOnCond becomes valid again!
            editor.updateEditedEvent(
                event.copy(
                    conditionOperator = OR,
                    conditions = listOf(cond.copy(shouldBeDetected = false)),
                ),
            )
            assertTrue("mode=$enabled valid under OR", actionsEditor.listState.first().canBeSaved)

            // Flip back OR -> AND: invalid again!
            editor.updateEditedEvent(
                event.copy(
                    conditionOperator = AND,
                    conditions = listOf(cond.copy(shouldBeDetected = false)),
                ),
            )
            assertFalse("mode=$enabled invalid after OR->AND", actionsEditor.listState.first().canBeSaved)

            // Restore shouldBeDetected = true: valid again!
            editor.updateEditedEvent(
                event.copy(
                    conditionOperator = AND,
                    conditions = listOf(cond.copy(shouldBeDetected = true)),
                ),
            )
            assertTrue("mode=$enabled valid restored", actionsEditor.listState.first().canBeSaved)

            // Also verify editedScreenEventsState returns sorted order.
            assertEquals(listOf(event.id), state.editedScreenEventsState.first().value?.map { it.id })
        }
    }

    @Test
    fun `screen condition deletion removes dependent actions and preserves normal edits`() = runBlocking {
        for (enabled in listOf(false, true)) {
            EditorReactiveOptimizations.incrementalEditorStateEnabled = enabled
            val scenario = buildScenario()
            val c1 = ScreenCondition.Color(
                id = Identifier(databaseId = 10L),
                eventId = Identifier(databaseId = 1L),
                name = "C1",
                priority = 0,
                shouldBeDetected = true,
                color = Color.RED,
                detectionArea = Rect(0, 0, 50, 50),
                threshold = 10,
            )
            val c2 = c1.copy(id = Identifier(databaseId = 11L), name = "C2", priority = 1)
            val clickOnC1 = Click(
                id = Identifier(databaseId = 20L),
                eventId = Identifier(databaseId = 1L),
                name = "Click C1",
                priority = 0,
                pressDuration = 50L,
                positionType = Click.PositionType.ON_DETECTED_CONDITION,
                clickOnConditionId = c1.id,
            )
            val event = ScreenEvent(
                id = Identifier(databaseId = 1L),
                scenarioId = scenario.id,
                name = "Event",
                conditionOperator = AND,
                priority = 0,
                enabledOnStart = true,
                conditions = listOf(c1, c2),
                actions = listOf(clickOnC1),
                keepDetecting = false,
                cooldownMs = 0L,
            )

            val editor = ScenarioEditor()
            editor.startEdition(scenario, listOf(event), emptyList(), emptyList())
            editor.startEventEdition(event)

            val evEditor = editor.currentEventEditor.value!!
            // Attribute edit keeps C1 and action intact.
            evEditor.conditionsEditor.updateList(listOf(c1.copy(threshold = 25), c2))
            assertEquals(1, evEditor.actionsEditor.editedList.value?.size)

            // Deleting C1 removes the dependent action.
            evEditor.conditionsEditor.updateList(listOf(c2))
            assertEquals(0, evEditor.actionsEditor.editedList.value?.size)
        }
    }

    @Test
    fun `counters editor parity across add update delete and save reference`() = runBlocking {
        val baseline = runCountersLifecycle(enabled = false)
        val incremental = runCountersLifecycle(enabled = true)
        assertEquals(baseline, incremental)
    }

    // --- OPERATION-COUNT PROOF ---

    @Test
    fun `incremental list editor cuts validity checks and equals calls by over 10x on 250-item edits`() = runBlocking {
        val listSize = 250
        val edits = 100
        val payload = List(12) { "payload_field_$it" }

        fun runOpCount(enabled: Boolean): Pair<Int, Int> = runBlocking {
            EditorReactiveOptimizations.incrementalEditorStateEnabled = enabled
            val equalsCounter = AtomicInteger(0)
            val refItems = List(listSize) { i ->
                CountedItem(Identifier(databaseId = i + 1L), "item_$i", payload, valid = true, equalsCounter = equalsCounter)
            }
            // Start with structurally equal distinct instances (mirrors reopen/priority-copy/deserialized edit lists).
            val initialEditItems = List(listSize) { i ->
                CountedItem(Identifier(databaseId = i + 1L), "item_$i", payload.toList(), valid = true, equalsCounter = equalsCounter)
            }
            val parent = MutableStateFlow<String?>("parent")
            val editor = CountingListEditor<CountedItem, String>(
                parentItem = parent,
                parentAffectsValidity = { _, _ -> false },
            )
            editor.startEdition(refItems)
            editor.updateList(initialEditItems)
            editor.listState.first()

            // Reset counters after initial open to measure steady-state single-item edits.
            editor.validityChecks = 0
            equalsCounter.set(0)

            var current = initialEditItems
            val targetIdx = listSize - 1
            for (step in 1..edits) {
                val next = ArrayList(current).apply {
                    this[targetIdx] = this[targetIdx].copy(name = "item_edited_$step")
                }
                current = next
                editor.updateList(next)
                val state = editor.listState.first()
                assertTrue(state.hasChanged)
                assertTrue(state.canBeSaved)
            }
            editor.validityChecks to equalsCounter.get()
        }

        val (baseValid, baseEq) = runOpCount(enabled = false)
        val (incValid, incEq) = runOpCount(enabled = true)
        println(
            "OPCOUNT list250_edits100: " +
                "base_validity=$baseValid inc_validity=$incValid speedup_validity=${"%.1f".format(baseValid.toDouble() / incValid)}x " +
                "base_equals=$baseEq inc_equals=$incEq speedup_equals=${"%.1f".format(baseEq.toDouble() / incEq)}x",
        )
        assertTrue("Expected >10x fewer validity checks: $baseValid vs $incValid", baseValid >= incValid * 10)
        assertTrue("Expected >10x fewer equals calls: $baseEq vs $incEq", baseEq >= incEq * 10)
    }

    // --- EQUAL-WORK BENCHMARKS ---

    @Test
    fun `equal work benchmark across scenario sizes and workloads`() = runBlocking {
        val sizes = listOf(50, 120, 250, 500)
        val runs = 5

        // Workload 1: Persistent collector (mirrors Android viewModelScope / Compose collectAsStateWithLifecycle).
        // Distinct structurally-equal initial edit list mirrors reopen/clone where ref[i] !== edit[i].
        println("=== WORKLOAD: Persistent-collector ListEditor single-item edits (200 edits, median of $runs) ===")
        for (n in sizes) {
            val base = measureMedian(runs) { runPersistentListEditBurst(n, 200, enabled = false) }
            val inc = measureMedian(runs) { runPersistentListEditBurst(n, 200, enabled = true) }
            printBench("persistent_list_edit_N$n", base, inc)
        }

        // Workload 2: Persistent-collector ScenarioEditor nested condition edits (200 edits).
        println("=== WORKLOAD: Persistent-collector ScenarioEditor condition edits (200 edits, median of $runs) ===")
        for (n in sizes) {
            val base = measureMedian(runs) { runPersistentConditionEditBurst(n, 200, enabled = false) }
            val inc = measureMedian(runs) { runPersistentConditionEditBurst(n, 200, enabled = true) }
            printBench("persistent_cond_edit_N$n", base, inc)
        }

        // Workload 3: Real ScenarioEditor + EditionState open -> edit event -> upsert burst (50 cycles).
        println("=== WORKLOAD: ScenarioEditor open+edit+upsert burst (50 cycles, median of $runs) ===")
        for (n in sizes) {
            val base = measureMedian(runs) { runScenarioUpsertBurst(n, 50, enabled = false) }
            val inc = measureMedian(runs) { runScenarioUpsertBurst(n, 50, enabled = true) }
            printBench("scenario_upsert_N$n", base, inc)
        }
    }

    private data class BenchSample(val durationMs: Double, val allocatedKb: Double)

    private fun printBench(name: String, base: BenchSample, inc: BenchSample) {
        val timeSpeedup = if (inc.durationMs > 0) base.durationMs / inc.durationMs else 0.0
        val allocReduction = if (inc.allocatedKb > 0) base.allocatedKb / inc.allocatedKb else 0.0
        println(
            "BENCH $name: base_ms=${"%.3f".format(base.durationMs)} inc_ms=${"%.3f".format(inc.durationMs)} " +
                "speedup=${"%.2f".format(timeSpeedup)}x | " +
                "base_kb=${"%.1f".format(base.allocatedKb)} inc_kb=${"%.1f".format(inc.allocatedKb)} " +
                "alloc_reduction=${"%.2f".format(allocReduction)}x",
        )
    }

    private inline fun measureMedian(runs: Int, block: () -> Unit): BenchSample {
        // Warmup
        block()
        val bean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        val tid = Thread.currentThread().id
        val times = DoubleArray(runs)
        val allocs = DoubleArray(runs)
        for (r in 0 until runs) {
            val a0 = bean?.getThreadAllocatedBytes(tid) ?: 0L
            val t0 = System.nanoTime()
            block()
            val t1 = System.nanoTime()
            val a1 = bean?.getThreadAllocatedBytes(tid) ?: 0L
            times[r] = (t1 - t0) / 1_000_000.0
            allocs[r] = (a1 - a0) / 1024.0
        }
        times.sort()
        allocs.sort()
        return BenchSample(times[runs / 2], allocs[runs / 2])
    }

    private fun runPersistentListEditBurst(size: Int, edits: Int, enabled: Boolean) = runBlocking {
        EditorReactiveOptimizations.incrementalEditorStateEnabled = enabled
        val refEvents = buildScreenEvents(size, conditionsPerEvent = 5, actionsPerEvent = 5)
        // Distinct structurally-equal instances so baseline List.equals cannot short-circuit on ===.
        val initialEdit = buildScreenEvents(size, conditionsPerEvent = 5, actionsPerEvent = 5)
        val parent = MutableStateFlow<Scenario?>(buildScenario())
        val editor = ListEditor<ScreenEvent, Scenario>(
            parentItem = parent,
            withPriority = { ev, idx -> if (ev.priority == idx) ev else ev.copy(priority = idx) },
            parentAffectsValidity = { _, _ -> false },
        )
        editor.startEdition(refEvents)
        editor.updateList(initialEdit)

        var lastStateHasChanged = false
        var lastStateCanBeSaved = false
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            editor.listState.collect { s ->
                lastStateHasChanged = s.hasChanged
                lastStateCanBeSaved = s.canBeSaved
            }
        }
        try {
            var current = initialEdit
            val target = size - 1
            for (step in 1..edits) {
                val updated = ArrayList(current).apply {
                    this[target] = this[target].copy(name = "Edited_$step")
                }
                current = updated
                editor.updateList(updated)
                yield()
            }
            yield()
            check(lastStateHasChanged && lastStateCanBeSaved)
        } finally {
            collector.cancel()
        }
    }

    private fun runPersistentConditionEditBurst(size: Int, edits: Int, enabled: Boolean) = runBlocking {
        EditorReactiveOptimizations.incrementalEditorStateEnabled = enabled
        val scenario = buildScenario()
        val refEvents = buildScreenEvents(size, conditionsPerEvent = 20, actionsPerEvent = 10)
        val initialEdit = buildScreenEvents(size, conditionsPerEvent = 20, actionsPerEvent = 10)
        val editor = ScenarioEditor()
        val state = EditionState(editor)
        editor.startEdition(scenario, refEvents, emptyList(), emptyList())
        val target = initialEdit[size - 1]
        editor.startEventEdition(target)
        val evEditor = editor.currentEventEditor.value!!

        @Suppress("UNCHECKED_CAST")
        val condEditor = evEditor.conditionsEditor as ListEditor<ScreenCondition, ScreenEvent>
        val initialConds = target.conditions.map { (it as ScreenCondition.Color).copy() }
        condEditor.updateList(initialConds)

        var condChanged = false
        var evChanged = false
        var eventCount = 0
        val j1 = launch(start = CoroutineStart.UNDISPATCHED) {
            state.editedEventScreenConditionsState.collect { condChanged = it.hasChanged }
        }
        val j2 = launch(start = CoroutineStart.UNDISPATCHED) {
            state.editedEventState.collect { evChanged = it.hasChanged }
        }
        val j3 = launch(start = CoroutineStart.UNDISPATCHED) {
            state.allEditedEventsFlow.collect { eventCount = it.size }
        }
        try {
            var currentConds: List<ScreenCondition> = initialConds
            val condTarget = initialConds.size - 1
            for (step in 1..edits) {
                val c = currentConds[condTarget] as ScreenCondition.Color
                val updated = ArrayList(currentConds).apply {
                    this[condTarget] = c.copy(threshold = 5 + (step % 40))
                }
                currentConds = updated
                condEditor.updateList(updated)
                yield()
            }
            yield()
            check(condChanged && evChanged && eventCount == size)
        } finally {
            j1.cancel()
            j2.cancel()
            j3.cancel()
        }
    }

    private fun runScenarioUpsertBurst(size: Int, cycles: Int, enabled: Boolean) = runBlocking {
        EditorReactiveOptimizations.incrementalEditorStateEnabled = enabled
        val scenario = buildScenario()
        val events = buildScreenEvents(size, conditionsPerEvent = 5, actionsPerEvent = 5)
        val editor = ScenarioEditor()
        val state = EditionState(editor)
        editor.startEdition(scenario, events, emptyList(), emptyList())

        var listHasChanged = false
        var completeCanSave = false
        var allCount = 0
        val j1 = launch(start = CoroutineStart.UNDISPATCHED) {
            state.editedScreenEventsState.collect { listHasChanged = it.hasChanged }
        }
        val j2 = launch(start = CoroutineStart.UNDISPATCHED) {
            state.scenarioCompleteState.collect { completeCanSave = it.canBeSaved }
        }
        val j3 = launch(start = CoroutineStart.UNDISPATCHED) {
            state.allEditedEventsFlow.collect { allCount = it.size }
        }
        try {
            for (step in 1..cycles) {
                val target = events[step % size]
                editor.startEventEdition(target)
                val draft = editor.currentEventEditor.value!!.editedItem.value as ScreenEvent
                editor.updateEditedEvent(draft.copy(name = "Upserted_$step"))
                editor.upsertEditedEvent()
                yield()
            }
            yield()
            check(listHasChanged && completeCanSave && allCount == size)
        } finally {
            j1.cancel()
            j2.cancel()
            j3.cancel()
        }
    }

    private suspend fun runListLifecycle(enabled: Boolean): List<Triple<Boolean, Boolean, List<Boolean>>> {
        EditorReactiveOptimizations.incrementalEditorStateEnabled = enabled
        val out = mutableListOf<Triple<Boolean, Boolean, List<Boolean>>>()
        val parent = MutableStateFlow<String?>("p")
        val editor = ListEditor<CountedItem, String>(
            canBeEmpty = false,
            parentItem = parent,
            parentAffectsValidity = { _, _ -> false },
        )

        val a = CountedItem(Identifier(databaseId = 1L), "A", listOf("x"))
        val b = CountedItem(Identifier(databaseId = 2L), "B", listOf("y"))
        val c = CountedItem(Identifier(databaseId = 3L), "C", listOf("z"))
        val d = CountedItem(Identifier(databaseId = 4L), "D", listOf("w"))

        suspend fun record() {
            val s = editor.listState.first()
            out.add(Triple(s.hasChanged, s.canBeSaved, s.itemValidity.toList()))
        }

        editor.startEdition(listOf(a, b, c))
        record()

        editor.updateList(listOf(a, b.copy(name = "B2"), c))
        record()

        editor.updateList(listOf(a, CountedItem(b.id, "B", listOf("y")), c))
        record()

        editor.updateList(listOf(a, b.copy(valid = false), c))
        record()

        editor.updateList(listOf(a, b.copy(valid = true), c))
        record()

        editor.updateList(listOf(a, b, c, d))
        record()

        editor.updateList(listOf(c, b, a))
        record()

        editor.replaceItems(listOf(c.copy()))
        record()

        editor.replaceItems(listOf(c.copy(valid = false)))
        record()

        editor.updateList(emptyList())
        record()

        editor.updateList(listOf(a, b, c))
        record()

        return out
    }

    private suspend fun runCountersLifecycle(enabled: Boolean): List<Triple<Boolean, Boolean, List<Boolean>>> {
        EditorReactiveOptimizations.incrementalEditorStateEnabled = enabled
        val out = mutableListOf<Triple<Boolean, Boolean, List<Boolean>>>()
        val editor = CountersEditor()
        val scenarioId = Identifier(databaseId = 100L)
        val c1 = Counter(counterName = "hits", defaultValue = 0.0, scenarioId = scenarioId)
        val c2 = Counter(counterName = "loops", defaultValue = 1.0, scenarioId = scenarioId)

        suspend fun record() {
            val s = editor.listState.first()
            out.add(Triple(s.hasChanged, s.canBeSaved, s.itemValidity.toList()))
        }

        editor.startEdition(listOf(c1))
        record()
        editor.addCounter(c2)
        record()
        editor.updateCounter(c2.copy(defaultValue = 99.0))
        record()
        editor.saveEditionAsReference()
        record()
        editor.deleteEditedCounter(c1)
        record()
        return out
    }

    private fun buildScenario(): Scenario = Scenario(
        id = Identifier(databaseId = 100L),
        name = "BenchScenario",
        detectionQuality = 1200,
        randomize = false,
    )

    private fun buildScreenEvents(
        count: Int,
        conditionsPerEvent: Int,
        actionsPerEvent: Int,
    ): List<ScreenEvent> {
        val scenarioId = Identifier(databaseId = 100L)
        return List(count) { eIdx ->
            val eventId = Identifier(databaseId = eIdx + 1L)
            val conditions = List(conditionsPerEvent) { cIdx ->
                val r = eIdx % 255
                val g = (cIdx * 10) % 255
                ScreenCondition.Color(
                    id = Identifier(databaseId = (eIdx + 1L) * 100L + cIdx),
                    eventId = eventId,
                    name = "Cond_${eIdx}_$cIdx",
                    priority = cIdx,
                    shouldBeDetected = true,
                    color = (0xFF shl 24) or (r shl 16) or (g shl 8) or 128,
                    detectionArea = Rect(0, 0, 100 + cIdx, 100 + cIdx),
                    threshold = 10,
                )
            }
            val actions = List(actionsPerEvent) { aIdx ->
                Click(
                    id = Identifier(databaseId = (eIdx + 1L) * 1000L + aIdx),
                    eventId = eventId,
                    name = "Act_${eIdx}_$aIdx",
                    priority = aIdx,
                    pressDuration = 50L,
                    positionType = Click.PositionType.USER_SELECTED,
                    position = Point(100 + aIdx, 200 + eIdx),
                )
            }
            ScreenEvent(
                id = eventId,
                scenarioId = scenarioId,
                name = "Event_$eIdx",
                conditionOperator = AND,
                priority = eIdx,
                enabledOnStart = true,
                conditions = conditions,
                actions = actions,
                keepDetecting = false,
                cooldownMs = 0L,
            )
        }
    }
}
