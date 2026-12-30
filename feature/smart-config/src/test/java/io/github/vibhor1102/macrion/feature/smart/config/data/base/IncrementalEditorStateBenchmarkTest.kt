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
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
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

    @Test
    fun `duplicate IDs are replaced consistently in replaceItems and buildAllItemList`() = runBlocking {
        val dupId = Identifier(databaseId = 7L)
        val otherId = Identifier(databaseId = 8L)

        fun runDupScenario(enabled: Boolean): Pair<List<String>, List<String>> = runBlocking {
            EditorReactiveOptimizations.incrementalEditorStateEnabled = enabled
            val first = CountedItem(dupId, "orig_1", emptyList())
            val other = CountedItem(otherId, "other", emptyList())
            val second = CountedItem(dupId, "orig_2", emptyList())
            val editor = ListEditor<CountedItem, String>(parentItem = MutableStateFlow("p"))
            editor.startEdition(listOf(first, other, second))

            editor.replaceItems(listOf(first.copy(name = "replaced")))
            val afterReplace = editor.editedList.value!!.map { it.name }

            editor.startItemEdition(first)
            editor.updateEditedItem(first.copy(name = "draft_all"))
            val allAfterDraft = editor.getAllEditedItems().map { it.name }
            afterReplace to allAfterDraft
        }

        assertEquals(runDupScenario(enabled = false), runDupScenario(enabled = true))
    }

    @Test
    fun `helpers ReplacingListView mapIndexedIfChanged and isSortedByPriority behave identically`() {
        val backing = listOf("a", "b", "c")
        val view = ReplacingListView(backing, replaceIndex = 1, replacement = "B")
        assertEquals(3, view.size)
        assertEquals("a", view[0])
        assertEquals("B", view[1])
        assertEquals("c", view[2])
        assertEquals(listOf("a", "B", "c"), view)
        assertEquals(listOf("a", "B", "c").hashCode(), view.hashCode())
        assertEquals(listOf("a", "B", "c"), view.iterator().asSequence().toList())

        val outOfBoundsLow = runCatching { view[-1] }
        val outOfBoundsHigh = runCatching { view[3] }
        assertTrue(outOfBoundsLow.exceptionOrNull() is IndexOutOfBoundsException)
        assertTrue(outOfBoundsHigh.exceptionOrNull() is IndexOutOfBoundsException)

        val unchanged = backing.mapIndexedIfChanged { _, item -> item }
        assertTrue("Expected identity reuse when unchanged", unchanged === backing)
        val changed = backing.mapIndexedIfChanged { index, item -> if (index == 1) "B" else item }
        assertEquals(listOf("a", "B", "c"), changed)
        assertEquals(listOf("a", "b", "c"), backing)

        val scenarioId = Identifier(databaseId = 100L)
        fun ev(id: Long, priority: Int) = ScreenEvent(
            id = Identifier(databaseId = id),
            scenarioId = scenarioId,
            name = "E$id",
            conditionOperator = AND,
            priority = priority,
            enabledOnStart = true,
            conditions = emptyList(),
            actions = emptyList(),
            keepDetecting = false,
            cooldownMs = 0L,
        )
        assertTrue(emptyList<ScreenEvent>().isSortedByPriority())
        assertTrue(listOf(ev(1L, 0)).isSortedByPriority())
        assertTrue(listOf(ev(1L, 0), ev(2L, 0), ev(3L, 2)).isSortedByPriority())
        assertFalse(listOf(ev(1L, 2), ev(2L, 1)).isSortedByPriority())
    }

    @Test
    fun `tracker preserves earlier validity snapshot immutability and handles null and flag toggles`() = runBlocking {
        val a = CountedItem(Identifier(databaseId = 1L), "A", emptyList(), valid = true)
        val b = CountedItem(Identifier(databaseId = 2L), "B", emptyList(), valid = true)
        val tracker = IncrementalListStateTracker<CountedItem, Unit>(
            canBeEmpty = false,
            itemCanBeSaved = { item, _ -> item?.isComplete() ?: false },
            parentAffectsValidity = { _, _ -> false },
        )

        val refNullEmpty = tracker.compute(ref = null, edit = emptyList(), parent = Unit)
        assertFalse(refNullEmpty.hasChanged)
        assertFalse(refNullEmpty.canBeSaved)

        val refNullNonEmpty = tracker.compute(ref = null, edit = listOf(a), parent = Unit)
        assertFalse(refNullNonEmpty.hasChanged)
        assertTrue(refNullNonEmpty.canBeSaved)

        val editNull = tracker.compute(ref = listOf(a), edit = null, parent = Unit)
        assertFalse(editNull.hasChanged)
        assertFalse(editNull.canBeSaved)

        val s1 = tracker.compute(ref = listOf(a, b), edit = listOf(a, b), parent = Unit)
        val snapshot1 = s1.itemValidity
        assertEquals(listOf(true, true), snapshot1)

        val s2 = tracker.compute(ref = listOf(a, b), edit = listOf(a, b.copy(valid = false)), parent = Unit)
        assertEquals(listOf(true, false), s2.itemValidity)
        // Copy-on-write invariant: earlier emitted snapshot must not mutate.
        assertEquals(listOf(true, true), snapshot1)

        // Toggle mid-session false -> true -> false and verify stopEdition parity.
        val editor = ListEditor<CountedItem, String>(parentItem = MutableStateFlow("p"))
        EditorReactiveOptimizations.incrementalEditorStateEnabled = false
        editor.startEdition(listOf(a, b))
        assertFalse(editor.listState.first().hasChanged)
        EditorReactiveOptimizations.incrementalEditorStateEnabled = true
        editor.updateList(listOf(a, b.copy(name = "B2")))
        assertTrue(editor.listState.first().hasChanged)
        EditorReactiveOptimizations.incrementalEditorStateEnabled = false
        assertTrue(editor.listState.first().hasChanged)
        editor.stopEdition()
        assertFalse(editor.listState.first().hasChanged)
        assertFalse(editor.listState.first().canBeSaved)
    }

    @Test
    fun `action validity detects condition ID replacement changeCounter conditionPosition and splitAction`() = runBlocking {
        for (enabled in listOf(false, true)) {
            EditorReactiveOptimizations.incrementalEditorStateEnabled = enabled
            val scenario = buildScenario()
            val c1Id = Identifier(databaseId = 10L)
            val c2Id = Identifier(databaseId = 11L)
            val eventId = Identifier(databaseId = 1L)
            val c1 = ScreenCondition.Color(
                id = c1Id,
                eventId = eventId,
                name = "C1",
                priority = 0,
                shouldBeDetected = true,
                color = Color.RED,
                detectionArea = Rect(0, 0, 50, 50),
                threshold = 10,
            )
            val c2 = c1.copy(id = c2Id, name = "C2")
            val counterCondPos = ChangeCounter(
                id = Identifier(databaseId = 30L),
                eventId = eventId,
                name = "Store pos",
                priority = 0,
                counterName = "x",
                operation = ChangeCounter.OperationType.SET,
                operationValue = CounterOperationValue.ConditionPosition(
                    conditionId = c1Id,
                    coordinate = io.github.vibhor1102.macrion.core.domain.model.counter.ConditionCoordinate.CENTER_X,
                ),
            )
            val splitClick = SplitAction(
                id = Identifier(databaseId = 31L),
                eventId = eventId,
                name = "Split",
                priority = 1,
                subActions = listOf(
                    Click(
                        id = Identifier(databaseId = 32L),
                        eventId = eventId,
                        name = "Sub1",
                        priority = 0,
                        pressDuration = 50L,
                        positionType = Click.PositionType.ON_DETECTED_CONDITION,
                        clickOnConditionId = c1Id,
                    ),
                    Click(
                        id = Identifier(databaseId = 33L),
                        eventId = eventId,
                        name = "Sub2",
                        priority = 1,
                        pressDuration = 50L,
                        positionType = Click.PositionType.USER_SELECTED,
                        position = Point(10, 10),
                    ),
                ),
            )
            val event = ScreenEvent(
                id = eventId,
                scenarioId = scenario.id,
                name = "E",
                conditionOperator = AND,
                priority = 0,
                enabledOnStart = true,
                conditions = listOf(c1),
                actions = listOf(counterCondPos, splitClick),
                keepDetecting = false,
                cooldownMs = 0L,
            )
            val editor = ScenarioEditor()
            editor.startEdition(scenario, listOf(event), emptyList(), emptyList())
            editor.startEventEdition(event)
            val actionsEditor = editor.currentEventEditor.value!!.actionsEditor
            assertTrue("mode=$enabled initial valid", actionsEditor.listState.first().canBeSaved)

            // Replace condition at same index with different ID: both ChangeCounter and SplitAction become invalid.
            editor.updateEditedEvent(event.copy(conditions = listOf(c2)))
            assertEquals("mode=$enabled", listOf(false, false), actionsEditor.listState.first().itemValidity)

            // Restore c1: both become valid again.
            editor.updateEditedEvent(event.copy(conditions = listOf(c1)))
            assertEquals("mode=$enabled", listOf(true, true), actionsEditor.listState.first().itemValidity)
        }
    }

    @Test
    fun `concurrent collectors observe consistent state and empty-side allEditedEvents works`() = runBlocking {
        EditorReactiveOptimizations.incrementalEditorStateEnabled = true
        val scenario = buildScenario()
        val events = buildScreenEvents(20, conditionsPerEvent = 2, actionsPerEvent = 2)
        val editor = ScenarioEditor()
        val state = EditionState(editor)
        editor.startEdition(scenario, events, emptyList(), emptyList())
        assertEquals(20, state.allEditedEventsFlow.first().size)

        val trigger = TriggerEvent(
            id = Identifier(databaseId = 999L),
            scenarioId = scenario.id,
            name = "T",
            conditionOperator = AND,
            enabledOnStart = true,
            conditions = emptyList(),
            actions = emptyList(),
        )
        editor.startEdition(scenario, emptyList(), listOf(trigger), emptyList())
        assertEquals(1, state.allEditedEventsFlow.first().size)

        val listEditor = ListEditor<CountedItem, String>(parentItem = MutableStateFlow("p"))
        val items = List(10) { i -> CountedItem(Identifier(databaseId = i + 1L), "I$i", emptyList()) }
        listEditor.startEdition(items)
        var c1 = false
        var c2 = false
        val j1 = launch(start = CoroutineStart.UNDISPATCHED) { listEditor.listState.collect { c1 = it.hasChanged } }
        val j2 = launch(start = CoroutineStart.UNDISPATCHED) { listEditor.listState.collect { c2 = it.hasChanged } }
        try {
            listEditor.updateList(ArrayList(items).apply { this[0] = this[0].copy(name = "Changed") })
            repeat(3) { yield() }
            assertTrue("c1=$c1 c2=$c2", c1 && c2)
        } finally {
            j1.cancel()
            j2.cancel()
        }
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
            "OPCOUNT worstcase_distinct_refs_list250_edits100: " +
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

        // Workload 1A: Realistic production startEdition() shared-reference ListEditor single-item edits (200 edits).
        // Untouched slots satisfy ref[i] === edit[i] just like real editing after opening a scenario.
        println("=== WORKLOAD: Realistic shared-refs ListEditor single-item edits (200 edits, median of $runs) ===")
        for (n in sizes) {
            val base = measureMedian(runs) { runPersistentListEditBurst(n, 200, enabled = false, distinctInitialRefs = false) }
            val inc = measureMedian(runs) { runPersistentListEditBurst(n, 200, enabled = true, distinctInitialRefs = false) }
            printBench("shared_refs_list_edit_N$n", base, inc)
        }

        // Workload 1B: Worst-case deserialized/distinct-refs ListEditor single-item edits (200 edits).
        // Ref and edit contain distinct structurally-equal instances so baseline List.equals cannot short-circuit on ===.
        println("=== WORKLOAD: Worst-case distinct-refs ListEditor single-item edits (200 edits, median of $runs) ===")
        for (n in sizes) {
            val base = measureMedian(runs) { runPersistentListEditBurst(n, 200, enabled = false, distinctInitialRefs = true) }
            val inc = measureMedian(runs) { runPersistentListEditBurst(n, 200, enabled = true, distinctInitialRefs = true) }
            printBench("worstcase_distinct_refs_list_edit_N$n", base, inc)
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
        // Two warmups stabilize JIT/coroutine paths before sampling.
        block()
        block()
        val bean = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        val tid = Thread.currentThread().id
        val samples = MutableList(runs) {
            val a0 = bean?.getThreadAllocatedBytes(tid) ?: 0L
            val t0 = System.nanoTime()
            block()
            val t1 = System.nanoTime()
            val a1 = bean?.getThreadAllocatedBytes(tid) ?: 0L
            BenchSample((t1 - t0) / 1_000_000.0, (a1 - a0) / 1024.0)
        }
        samples.sortBy { it.durationMs }
        return samples[runs / 2]
    }

    private fun runPersistentListEditBurst(
        size: Int,
        edits: Int,
        enabled: Boolean,
        distinctInitialRefs: Boolean,
    ) = runBlocking {
        EditorReactiveOptimizations.incrementalEditorStateEnabled = enabled
        val refEvents = buildScreenEvents(size, conditionsPerEvent = 5, actionsPerEvent = 5)
        val initialEdit = if (distinctInitialRefs) {
            buildScreenEvents(size, conditionsPerEvent = 5, actionsPerEvent = 5)
        } else {
            refEvents
        }
        val parent = MutableStateFlow<Scenario?>(buildScenario())
        val editor = ListEditor<ScreenEvent, Scenario>(
            parentItem = parent,
            withPriority = { ev, idx -> if (ev.priority == idx) ev else ev.copy(priority = idx) },
            parentAffectsValidity = { _, _ -> false },
        )
        editor.startEdition(refEvents)
        if (distinctInitialRefs) editor.updateList(initialEdit)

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
