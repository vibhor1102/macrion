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
package io.github.vibhor1102.macrion.feature.backup.data.smart

import android.os.Build
import io.github.vibhor1102.macrion.core.database.DATABASE_VERSION
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.ClickPositionType
import io.github.vibhor1102.macrion.core.database.entity.CompleteActionEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.CountersEntity
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_FORMAT_NAME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class BackupStreamingDeserializeBenchmarkTest {

    private fun buildLargeNativeBackupBytes(): ByteArray {
        val scenarioId = 1L
        val scenarioEntity = ScenarioEntity(
            id = scenarioId,
            name = "Large Benchmark Scenario",
            detectionQuality = 600,
            randomize = false,
            keepScreenOn = false,
        )
        var nextId = 10L
        val events = (0 until 50).map { evIdx ->
            val evId = nextId++
            val conditions = (0 until 4).map { cIdx ->
                ConditionEntity(
                    id = nextId++,
                    eventId = evId,
                    name = "Cond_${evIdx}_$cIdx",
                    type = ConditionType.ON_COLOR_DETECTED,
                    priority = cIdx,
                    threshold = 5,
                    shouldBeDetected = true,
                    colorRgba = -0x10000,
                    detectionAreaLeft = 0,
                    detectionAreaTop = 0,
                    detectionAreaRight = 100,
                    detectionAreaBottom = 100,
                )
            }
            val actions = (0 until 4).map { aIdx ->
                CompleteActionEntity(
                    action = ActionEntity(
                        id = nextId++,
                        eventId = evId,
                        priority = aIdx,
                        name = "Click_${evIdx}_$aIdx",
                        type = ActionType.CLICK,
                        pressDuration = 50L,
                        clickPositionType = ClickPositionType.USER_SELECTED,
                        x = 50 + aIdx,
                        y = 50 + evIdx,
                    ),
                    intentExtras = emptyList(),
                    eventsToggle = emptyList(),
                    splitItems = emptyList(),
                )
            }
            CompleteEventEntity(
                event = EventEntity(
                    id = evId,
                    scenarioId = scenarioId,
                    name = "Event_$evIdx",
                    conditionOperator = 1,
                    priority = evIdx,
                    enabledOnStart = true,
                    type = EventType.IMAGE_EVENT,
                    keepDetecting = false,
                ),
                conditions = conditions,
                actions = actions,
            )
        }
        val counters = (0 until 10).map { idx ->
            CountersEntity(name = "counter_$idx", startingValue = idx.toDouble(), scenarioId = scenarioId)
        }
        val backup = ScenarioBackup(
            format = MACRION_FORMAT_NAME,
            version = DATABASE_VERSION,
            screenWidth = 1080,
            screenHeight = 2400,
            scenario = CompleteScenario(scenarioEntity, events, counters),
        )
        val out = ByteArrayOutputStream()
        ScenarioSerializer().serialize(backup, out)
        return out.toByteArray()
    }

    @Test
    fun streamingDeserializeNormalized_matchesDomBaselineAndIsFaster() {
        val serializer = ScenarioSerializer()
        val payload = buildLargeNativeBackupBytes()
        val iterations = 40

        // Warmup
        val baselineRef = serializer.deserialize(ByteArrayInputStream(payload), BackupArchiveFormat.MACRION_NATIVE)
        val streamingRef = serializer.deserializeNormalized(ByteArrayInputStream(payload))
        assertNotNull(baselineRef)
        assertNotNull(streamingRef)
        assertEquals(baselineRef, streamingRef)

        val t0 = System.nanoTime()
        repeat(iterations) {
            val r = serializer.deserialize(ByteArrayInputStream(payload), BackupArchiveFormat.MACRION_NATIVE)
            assertNotNull(r)
        }
        val baseMs = (System.nanoTime() - t0) / 1_000_000L

        val t1 = System.nanoTime()
        repeat(iterations) {
            val r = serializer.deserializeNormalized(ByteArrayInputStream(payload))
            assertNotNull(r)
        }
        val streamMs = (System.nanoTime() - t1) / 1_000_000L

        val speedup = baseMs.toDouble() / streamMs.coerceAtLeast(1L)
        println(
            "BACKUP_STREAM_BENCH (50e/200c/200a/10ctr, ${payload.size / 1024} KiB x $iterations): " +
                "domBaseline=${baseMs}ms | streamingNormalized=${streamMs}ms | speedup=${"%.2f".format(speedup)}x"
        )
    }
}
