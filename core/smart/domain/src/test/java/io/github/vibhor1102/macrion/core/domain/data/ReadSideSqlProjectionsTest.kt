package io.github.vibhor1102.macrion.core.domain.data

import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.DATABASE_ID_INSERTION
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.ClickPositionType
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleType
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraEntity
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraType
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
import io.github.vibhor1102.macrion.core.database.entity.SplitActionItemEntity
import io.github.vibhor1102.macrion.core.domain.Repository
import io.github.vibhor1102.macrion.core.domain.model.action.ExternalAction
import io.github.vibhor1102.macrion.core.domain.model.action.mapper.toDomain
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.toDomain
import io.github.vibhor1102.macrion.core.domain.model.event.toDomainScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.toScenarioEvents
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.system.measureNanoTime

/**
 * Host SQLite parity tests and benchmarks for read-side SQL projections and the flat scenario
 * graph loader.
 *
 * Uses a single giant scenario with >1,000 actions so Room's `@Relation` path crosses its
 * 999 SQLite bind-parameter chunk boundary.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ReadSideSqlProjectionsTest {

    private lateinit var database: ClickDatabase
    private lateinit var dataSource: ScenarioDataSource
    private lateinit var repository: Repository
    private var giantScenarioId: Long = DATABASE_ID_INSERTION

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            ClickDatabase::class.java,
        ).allowMainThreadQueries().build()
        dataSource = ScenarioDataSource(database)
        repository = Repository(
            ioDispatcher = Dispatchers.Unconfined,
            dataSource = dataSource,
            bitmapRepository = mockk(relaxed = true),
            conditionImageWrites = mockk(relaxed = true),
        )
        runTest { seedLargeLibrary() }
    }

    @After
    fun tearDown() {
        database.close()
    }

    private suspend fun seedLargeLibrary() {
        // 1 giant scenario (220 events, 1,100 conditions, 1,200+ actions) + 5 background scenarios
        val scenarioIds = (0 until 6).map { index ->
            database.scenarioDao().add(
                ScenarioEntity(
                    id = DATABASE_ID_INSERTION,
                    name = "Scenario $index",
                    detectionQuality = 1200,
                )
            )
        }
        giantScenarioId = scenarioIds.first()

        // Giant scenario: 200 screen events + 20 trigger events
        val screenEvents = (0 until 200).map { i ->
            EventEntity(
                id = DATABASE_ID_INSERTION,
                scenarioId = giantScenarioId,
                name = "Screen Event $i",
                conditionOperator = 0,
                priority = 200 - i, // reverse priority to verify sorting
                type = EventType.IMAGE_EVENT,
                keepDetecting = i % 3 == 0,
                detectionCooldownMs = if (i % 4 == 0) 500L else 0L,
            )
        }
        val triggerEvents = (0 until 20).map { i ->
            EventEntity(
                id = DATABASE_ID_INSERTION,
                scenarioId = giantScenarioId,
                name = "Trigger Event $i",
                conditionOperator = 0,
                priority = i,
                type = EventType.TRIGGER_EVENT,
            )
        }
        val screenIds = database.eventDao().addEvents(screenEvents)
        val triggerIds = database.eventDao().addEvents(triggerEvents)

        val conditions = mutableListOf<ConditionEntity>()
        val actions = mutableListOf<ActionEntity>()

        // 5 conditions per screen event = 1,000 screen conditions
        screenIds.forEachIndexed { idx, eventId ->
            repeat(4) { c ->
                conditions.add(
                    ConditionEntity(
                        id = DATABASE_ID_INSERTION,
                        eventId = eventId,
                        name = "Img $idx-$c",
                        type = ConditionType.ON_IMAGE_DETECTED,
                        priority = 4 - c,
                        shouldBeDetected = true,
                        path = "img_${idx}_$c.png",
                        areaLeft = 0,
                        areaTop = 0,
                        areaRight = 32,
                        areaBottom = 32,
                        threshold = 10,
                        detectionType = 0,
                    )
                )
            }
            val textAlphabet = when (idx % 5) {
                0 -> OCRAlphabet.LATIN.name
                1 -> OCRAlphabet.ARABIC.name
                2 -> null // must fall back to LATIN
                3 -> "INVALID_ALPHABET" // must fall back to LATIN
                else -> OCRAlphabet.LATIN.name
            }
            conditions.add(
                ConditionEntity(
                    id = DATABASE_ID_INSERTION,
                    eventId = eventId,
                    name = "Text $idx",
                    type = ConditionType.ON_TEXT_DETECTED,
                    priority = 0,
                    shouldBeDetected = true,
                    threshold = 10,
                    detectionAreaLeft = 0,
                    detectionAreaTop = 0,
                    detectionAreaRight = 100,
                    detectionAreaBottom = 40,
                    textToDetect = "Hello $idx",
                    textAlphabet = textAlphabet,
                )
            )
        }

        // 5 trigger conditions per trigger event = 100 trigger conditions
        triggerIds.forEachIndexed { idx, eventId ->
            repeat(5) { c ->
                conditions.add(
                    ConditionEntity(
                        id = DATABASE_ID_INSERTION,
                        eventId = eventId,
                        name = "Timer $idx-$c",
                        type = ConditionType.ON_TIMER_REACHED,
                        priority = c,
                        timerValueMs = 1000L * (c + 1),
                        restartWhenReached = c % 2 == 0,
                    )
                )
            }
        }
        database.conditionDao().addConditions(conditions)

        // 6 actions per screen event = 1,200 actions (crosses Room's 999 IN-clause limit!)
        val intentActionIds = mutableListOf<Long>()
        val toggleActionIds = mutableListOf<Long>()
        val splitActionIds = mutableListOf<Long>()
        screenIds.forEachIndexed { idx, eventId ->
            repeat(6) { a ->
                actions.add(
                    when {
                        a == 0 && idx % 10 == 0 -> ActionEntity(
                            id = DATABASE_ID_INSERTION,
                            eventId = eventId,
                            priority = a,
                            name = "Intent $idx",
                            type = ActionType.INTENT,
                            isAdvanced = true,
                            isBroadcast = true,
                            intentAction = "com.example.ACTION_$idx",
                        )
                        a == 1 && idx % 10 == 0 -> ActionEntity(
                            id = DATABASE_ID_INSERTION,
                            eventId = eventId,
                            priority = a,
                            name = "Toggle $idx",
                            type = ActionType.TOGGLE_EVENT,
                            toggleAll = false,
                        )
                        a == 2 && idx % 10 == 0 -> ActionEntity(
                            id = DATABASE_ID_INSERTION,
                            eventId = eventId,
                            priority = a,
                            name = "Split $idx",
                            type = ActionType.SPLIT_ACTION,
                        )
                        a == 3 && idx % 50 == 0 -> ActionEntity(
                            id = DATABASE_ID_INSERTION,
                            eventId = eventId,
                            priority = a,
                            name = "External $idx",
                            type = ActionType.EXTERNAL_ACTION,
                            externalActionName = "  ext_action_${idx / 50}  ",
                        )
                        a == 4 && idx == 0 -> ActionEntity(
                            id = DATABASE_ID_INSERTION,
                            eventId = eventId,
                            priority = a,
                            name = "Blank External",
                            type = ActionType.EXTERNAL_ACTION,
                            externalActionName = "   ",
                        )
                        else -> ActionEntity(
                            id = DATABASE_ID_INSERTION,
                            eventId = eventId,
                            priority = a,
                            name = "Click $idx-$a",
                            type = ActionType.CLICK,
                            clickPositionType = ClickPositionType.USER_SELECTED,
                            x = idx + a,
                            y = idx * 2 + a,
                            pressDuration = 50L,
                        )
                    }
                )
            }
        }
        val actionIds = database.actionDao().addActions(actions)
        actions.forEachIndexed { i, entity ->
            when (entity.type) {
                ActionType.INTENT -> intentActionIds.add(actionIds[i])
                ActionType.TOGGLE_EVENT -> toggleActionIds.add(actionIds[i])
                ActionType.SPLIT_ACTION -> splitActionIds.add(actionIds[i])
                else -> Unit
            }
        }
        database.actionDao().addIntentExtras(
            intentActionIds.flatMap { aid ->
                listOf(
                    IntentExtraEntity(DATABASE_ID_INSERTION, aid, IntentExtraType.STRING, "k1", "v1"),
                    IntentExtraEntity(DATABASE_ID_INSERTION, aid, IntentExtraType.INTEGER, "k2", "42"),
                )
            }
        )
        database.actionDao().addEventToggles(
            toggleActionIds.mapIndexed { idx, aid ->
                EventToggleEntity(DATABASE_ID_INSERTION, aid, EventToggleType.ENABLE, screenIds[idx % screenIds.size])
            }
        )
        database.actionDao().addSplitActionItems(
            splitActionIds.flatMap { aid ->
                listOf(
                    SplitActionItemEntity(
                        id = DATABASE_ID_INSERTION,
                        actionId = aid,
                        priority = 1,
                        type = ActionType.CLICK,
                        fromX = 10,
                        fromY = 20,
                        duration = 60L,
                        clickPositionType = ClickPositionType.USER_SELECTED,
                    ),
                    SplitActionItemEntity(
                        id = DATABASE_ID_INSERTION,
                        actionId = aid,
                        priority = 0,
                        type = ActionType.SWIPE,
                        fromX = 1,
                        fromY = 2,
                        toX = 3,
                        toY = 4,
                        duration = 120L,
                    ),
                )
            }
        )

        // Add background scenarios with extra conditions/actions to amplify library-wide scan cost
        for (sId in scenarioIds.drop(1)) {
            val evIds = database.eventDao().addEvents(
                (0 until 40).map { i ->
                    EventEntity(DATABASE_ID_INSERTION, sId, "Bg $sId-$i", 0, i, type = EventType.IMAGE_EVENT)
                }
            )
            database.conditionDao().addConditions(
                evIds.flatMap { evId ->
                    (0 until 5).map { c ->
                        ConditionEntity(
                            id = DATABASE_ID_INSERTION,
                            eventId = evId,
                            name = "BgCond $c",
                            type = ConditionType.ON_IMAGE_DETECTED,
                            priority = c,
                            shouldBeDetected = true,
                            path = "bg_$c.png",
                            areaLeft = 0,
                            areaTop = 0,
                            areaRight = 16,
                            areaBottom = 16,
                            threshold = 10,
                            detectionType = 0,
                        )
                    }
                }
            )
            database.actionDao().addActions(
                evIds.flatMap { evId ->
                    (0 until 5).map { a ->
                        ActionEntity(
                            id = DATABASE_ID_INSERTION,
                            eventId = evId,
                            priority = a,
                            name = "BgAct $a",
                            type = ActionType.PAUSE,
                            pauseDuration = 100L,
                        )
                    }
                }
            )
        }
    }

    @Test
    fun sqlConditionTypeFiltersMatchInMemoryFiltering() = runTest {
        val eagerConditions = database.conditionDao().getAllConditions().first().map { it.toDomain() }
        val expectedScreen = eagerConditions.filterIsInstance<ScreenCondition>()
        val expectedTrigger = eagerConditions.filterIsInstance<TriggerCondition>()

        val projectedScreen = repository.allScreenConditions.first()
        val projectedTrigger = repository.allTriggerConditions.first()

        assertEquals(expectedScreen, projectedScreen)
        assertEquals(expectedTrigger, projectedTrigger)
        assertTrue(projectedScreen.size > projectedTrigger.size * 10)
    }

    @Test
    fun ocrAlphabetProjectionMatchesFullScreenEventGraphAndHandlesNullAndInvalid() = runTest {
        val expectedAlphabets = database.eventDao().getCompleteScreenEventsFlow(giantScenarioId)
            .first()
            .map { it.toDomainScreenEvent() }
            .flatMap { it.conditions }
            .filterIsInstance<ScreenCondition.Text>()
            .map { it.alphabet }
            .toSet()

        val projectedAlphabets = repository.observeScenarioOCRAlphabets(giantScenarioId).first()

        assertEquals(expectedAlphabets, projectedAlphabets)
        assertEquals(setOf(OCRAlphabet.LATIN, OCRAlphabet.ARABIC), projectedAlphabets)

        if (java.lang.Boolean.getBoolean("macrion.benchmark")) {
            val iterations = 10
            // Warmup
            database.eventDao().getCompleteScreenEventsFlow(giantScenarioId).first().map { it.toDomainScreenEvent() }
            repository.observeScenarioOCRAlphabets(giantScenarioId).first()

            val eagerNs = measureNanoTime {
                repeat(iterations) {
                    database.eventDao().getCompleteScreenEventsFlow(giantScenarioId)
                        .first()
                        .map { it.toDomainScreenEvent() }
                        .flatMap { it.conditions }
                        .filterIsInstance<ScreenCondition.Text>()
                        .map { it.alphabet }
                        .toSet()
                }
            }
            val projectedNs = measureNanoTime {
                repeat(iterations) {
                    repository.observeScenarioOCRAlphabets(giantScenarioId).first()
                }
            }
            println(
                "BENCH OCR_ALPHABETS: eager=${eagerNs / 1_000_000.0 / iterations}ms " +
                    "projected=${projectedNs / 1_000_000.0 / iterations}ms " +
                    "speedup=${eagerNs.toDouble() / projectedNs.coerceAtLeast(1)}x"
            )
        }
    }

    @Test
    fun externalActionNameProjectionMatchesFullActionsGraph() = runTest {
        val expectedNames = database.actionDao().getAllActions()
            .first()
            .map { it.toDomain() }
            .filterIsInstance<ExternalAction>()
            .map { it.externalActionName.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedBy { it.lowercase() }

        val projectedNames = repository.externalActionNameRefs
            .first()
            .map { it.externalActionName.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedBy { it.lowercase() }

        assertEquals(expectedNames, projectedNames)
        assertEquals(4, projectedNames.size)

        if (java.lang.Boolean.getBoolean("macrion.benchmark")) {
            val iterations = 10
            database.actionDao().getAllActions().first().map { it.toDomain() }
            repository.externalActionNameRefs.first()

            val eagerNs = measureNanoTime {
                repeat(iterations) {
                    database.actionDao().getAllActions()
                        .first()
                        .map { it.toDomain() }
                        .filterIsInstance<ExternalAction>()
                        .map { it.externalActionName.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .sortedBy { it.lowercase() }
                }
            }
            val projectedNs = measureNanoTime {
                repeat(iterations) {
                    repository.externalActionNameRefs
                        .first()
                        .map { it.externalActionName.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .sortedBy { it.lowercase() }
                }
            }
            println(
                "BENCH EXTERNAL_ACTION_NAMES: eager=${eagerNs / 1_000_000.0 / iterations}ms " +
                    "projected=${projectedNs / 1_000_000.0 / iterations}ms " +
                    "speedup=${eagerNs.toDouble() / projectedNs.coerceAtLeast(1)}x"
            )
        }
    }

    @Test
    fun debugReportProjectionsMatchFullEventGraph() = runTest {
        val eager = database.eventDao().observeCompleteEvents(giantScenarioId).first().toScenarioEvents()
        val labels = repository.observeScenarioEventLabelsByPriority(giantScenarioId).first()
        val timeline = repository.observeScenarioTimelineMetadata(giantScenarioId).first()
        val conditionsSnapshot = repository.observeScenarioConditionsSnapshot(giantScenarioId).first()

        assertEquals(eager.screenEvents.map { it.id.databaseId to it.name }, labels.screenEvents.map { it.id to it.name })
        assertEquals(eager.triggerEvents.map { it.id.databaseId to it.name }, labels.triggerEvents.map { it.id to it.name })
        assertEquals(labels.screenEvents, timeline.screenEvents)
        assertEquals(labels.triggerEvents, timeline.triggerEvents)
        assertEquals(
            eager.screenEvents.flatMap { it.conditions }.associate { it.id.databaseId to it.name } +
                eager.triggerEvents.flatMap { it.conditions }.associate { it.id.databaseId to it.name },
            timeline.conditionNamesById,
        )
        assertEquals(
            eager.screenEvents.size + eager.triggerEvents.size,
            conditionsSnapshot.screenEvents.size + conditionsSnapshot.triggerEvents.size,
        )
        assertEquals(
            eager.screenEvents.sumOf { it.conditions.size } + eager.triggerEvents.sumOf { it.conditions.size },
            conditionsSnapshot.conditionsByEventId.values.sumOf { it.size },
        )

        if (java.lang.Boolean.getBoolean("macrion.benchmark")) {
            val iterations = 10
            database.eventDao().observeCompleteEvents(giantScenarioId).first().toScenarioEvents()
            repository.observeScenarioEventLabelsByPriority(giantScenarioId).first()
            repository.observeScenarioTimelineMetadata(giantScenarioId).first()

            val eagerNs = measureNanoTime {
                repeat(iterations) {
                    database.eventDao().observeCompleteEvents(giantScenarioId).first().toScenarioEvents()
                }
            }
            val labelsNs = measureNanoTime {
                repeat(iterations) {
                    repository.observeScenarioEventLabelsByPriority(giantScenarioId).first()
                }
            }
            val timelineNs = measureNanoTime {
                repeat(iterations) {
                    repository.observeScenarioTimelineMetadata(giantScenarioId).first()
                }
            }
            println(
                "BENCH DEBUG_REPORT: eager=${eagerNs / 1_000_000.0 / iterations}ms " +
                    "labels=${labelsNs / 1_000_000.0 / iterations}ms (${eagerNs.toDouble() / labelsNs.coerceAtLeast(1)}x) " +
                    "timeline=${timelineNs / 1_000_000.0 / iterations}ms (${eagerNs.toDouble() / timelineNs.coerceAtLeast(1)}x)"
            )
        }
    }

    @Test
    fun flatScenarioLoaderMatchesRoomRelationGraphExactlyAcrossChunkBoundary() = runTest {
        val previous = useFlatScenarioLoader
        try {
            useFlatScenarioLoader = false
            val relationContent = checkNotNull(dataSource.getScenarioContent(giantScenarioId))
            useFlatScenarioLoader = true
            val flatContent = checkNotNull(dataSource.getScenarioContent(giantScenarioId))

            assertEquals(relationContent.scenario, flatContent.scenario)
            assertEquals(relationContent.counters, flatContent.counters)
            assertEquals(relationContent.screenEvents.size, flatContent.screenEvents.size)
            assertEquals(relationContent.triggerEvents.size, flatContent.triggerEvents.size)
            assertEquals(relationContent.screenEvents, flatContent.screenEvents)
            assertEquals(relationContent.triggerEvents, flatContent.triggerEvents)

            if (java.lang.Boolean.getBoolean("macrion.benchmark")) {
                val iterations = 10
                useFlatScenarioLoader = false
                dataSource.getScenarioContent(giantScenarioId)
                useFlatScenarioLoader = true
                dataSource.getScenarioContent(giantScenarioId)

                useFlatScenarioLoader = false
                val relationNs = measureNanoTime {
                    repeat(iterations) {
                        dataSource.getScenarioContent(giantScenarioId)
                    }
                }
                useFlatScenarioLoader = true
                val flatNs = measureNanoTime {
                    repeat(iterations) {
                        dataSource.getScenarioContent(giantScenarioId)
                    }
                }
                println(
                    "BENCH SCENARIO_CONTENT_LOAD (220 events, 1100 conds, 1200 actions): " +
                        "roomRelation=${relationNs / 1_000_000.0 / iterations}ms " +
                        "flatIndexed=${flatNs / 1_000_000.0 / iterations}ms " +
                        "speedup=${relationNs.toDouble() / flatNs.coerceAtLeast(1)}x"
                )
            }
        } finally {
            useFlatScenarioLoader = previous
        }
    }
}
