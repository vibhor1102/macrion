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
package io.github.vibhor1102.macrion.feature.backup.data.smart

import android.graphics.Point
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.gesture.SwipeNode
import io.github.vibhor1102.macrion.core.base.gesture.SwipePath
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import io.github.vibhor1102.macrion.core.database.DATABASE_VERSION
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionType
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class SmartBackupDataSourceTests {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun restoreResolvesEqualFilenamesUsingTheirArchiveFolders() {
        val staging = temporaryFolder.newFolder("staging")
        val destination = temporaryFolder.newFolder("restored")
        destination.resolve("Condition_1.png").writeBytes(byteArrayOf(4))
        val dataSource = SmartBackupDataSource(staging)
        val format = BackupArchiveFormat.MACRION_NATIVE
        val archive = ByteArrayOutputStream()
        val assetName = "Condition_1.macrion.png"
        val assetByScenario = mapOf(1L to byteArrayOf(1), 2L to byteArrayOf(2), 3L to byteArrayOf(1))
        val stagedScenarios = mutableMapOf<Long, File>()

        ZipOutputStream(archive).use { zip ->
            assetByScenario.forEach { (id, bytes) ->
                val backup = ScenarioBackup(
                    format = MACRION_FORMAT_NAME,
                    version = DATABASE_VERSION,
                    screenWidth = 1080,
                    screenHeight = 1920,
                    scenario = CompleteScenario(
                        scenario = ScenarioEntity(id, "Scenario $id", 600, 0.0, false),
                        counters = emptyList(),
                        events = listOf(CompleteEventEntity(
                            event = EventEntity(id, id, "Event", 1, 0, true, EventType.IMAGE_EVENT),
                            conditions = listOf(ConditionEntity(
                                id, id, "Image", ConditionType.ON_IMAGE_DETECTED, 0,
                                shouldBeDetected = true, path = assetName,
                                areaLeft = 0, areaTop = 0, areaRight = 20, areaBottom = 20,
                                threshold = 4, detectionType = 1,
                            )),
                            actions = listOf(CompleteActionEntity(
                                action = ActionEntity(id = id, eventId = id, name = "Wait", type = ActionType.PAUSE, pauseDuration = 200),
                                intentExtras = emptyList(), eventsToggle = emptyList(),
                            )),
                        )),
                    ),
                )
                val json = temporaryFolder.newFile().apply {
                    outputStream().use { ScenarioSerializer().serialize(backup, it) }
                }
                zip.putNextEntry(ZipEntry("$id/$id.macrion.json"))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("$id/$assetName"))
                zip.write(bytes)
                zip.closeEntry()
                stagedScenarios[id] = json
            }
        }

        ZipInputStream(archive.toByteArray().inputStream()).use { zip ->
            generateSequence { zip.nextEntry }.forEach { entry ->
                val id = entry.name.substringBefore('/').toLong()
                if (entry.name.endsWith(".json")) {
                    assertTrue(dataSource.loadNormalizedScenario(stagedScenarios.getValue(id), entry.name))
                } else {
                    dataSource.stageConditionImage(zip, entry.name, format)
                }
            }
        }
        dataSource.verifyExtractedScenarios(Point(1080, 1920))
        val restored = dataSource.publishVerifiedImages(destination)
        val paths = restored.scenarios.associate { scenario ->
            scenario.scenario.id to requireNotNull(scenario.events.single().conditions.single().path)
        }
        assertEquals(assetByScenario.keys, paths.keys)
        assertEquals(paths.values.toSet(), restored.createdImagePaths.toSet())
        assertNotEquals(paths[1], paths[2])
        assertEquals(paths[1], paths[3])
        assertArrayEquals(byteArrayOf(4), destination.resolve("Condition_1.png").readBytes())
        paths.forEach { (id, path) ->
            assertArrayEquals(assetByScenario.getValue(id), destination.resolve(path).readBytes())
        }
    }

    @Test
    fun cancellingDuringImageExtractionRemovesThePartialCopy() {
        val staging = temporaryFolder.newFolder("staging")
        val original = staging.resolve("Condition_1.png").apply { writeBytes(byteArrayOf(1)) }
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            zip.putNextEntry(ZipEntry("1/Condition_1.macrion.png"))
            zip.write(ByteArray(DEFAULT_BUFFER_SIZE * 2) { 5 })
        }
        val extracting = Job()
        val zip = object : ZipInputStream(archive.toByteArray().inputStream()) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val read = super.read(buffer, offset, length)
                if (read > 0) extracting.cancel()
                return read
            }
        }

        zip.use {
            val entry = zip.nextEntry
            assertThrows(CancellationException::class.java) {
                SmartBackupDataSource(staging).stageConditionImage(
                    zip, entry.name, BackupArchiveFormat.MACRION_NATIVE, extracting,
                )
            }
        }

        assertEquals(listOf(original), staging.listFiles().orEmpty().toList())
        assertArrayEquals(byteArrayOf(1), original.readBytes())
    }

    @Test
    fun assetExtractionRejectsDestinationOutsideStagingDirectory() {
        val staging = temporaryFolder.newFolder("staging")
        val sibling = temporaryFolder.newFolder("staging-sibling")
        val target = sibling.resolve("existing.png").apply { writeBytes(byteArrayOf(1)) }
        Files.createSymbolicLink(staging.resolve("Condition_1.png").toPath(), target.toPath())

        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            zip.putNextEntry(ZipEntry("1/Condition_1.macrion.png"))
            zip.write(byteArrayOf(2))
        }

        ZipInputStream(archive.toByteArray().inputStream()).use { zip ->
            val entry = zip.nextEntry
            assertThrows(IOException::class.java) {
                SmartBackupDataSource(staging).stageConditionImage(zip, entry.name, BackupArchiveFormat.MACRION_NATIVE)
            }
        }
    }

    @Test
    fun nativeBackupRetainsCurvedSwipeGeometry() {
        val path = SwipePath(listOf(
            SwipeNode(SwipePoint(10f, 20f), controlOut = SwipePoint(20f, 20f)),
            SwipeNode(SwipePoint(50f, 60f), controlIn = SwipePoint(40f, 60f)),
        ))
        val source = ScenarioBackup(
            format = MACRION_FORMAT_NAME,
            version = DATABASE_VERSION,
            screenWidth = 1080,
            screenHeight = 2400,
            scenario = CompleteScenario(
                scenario = ScenarioEntity(1, "Scenario", 600, 0.0, false),
                counters = emptyList(),
                events = listOf(CompleteEventEntity(
                    event = EventEntity(1, 1, "Event", 1, 0, true, EventType.TRIGGER_EVENT),
                    conditions = emptyList(),
                    actions = listOf(CompleteActionEntity(
                        action = ActionEntity(
                            id = 1, eventId = 1, name = "Swipe", type = ActionType.SWIPE,
                            fromX = 10, fromY = 20, toX = 50, toY = 60, swipeDuration = 500,
                            swipePath = path,
                        ),
                        intentExtras = emptyList(), eventsToggle = emptyList(),
                    )),
                )),
            ),
        )
        val bytes = ByteArrayOutputStream().also { ScenarioSerializer().serialize(source, it) }.toByteArray()

        val restored = ScenarioSerializer().deserialize(
            ByteArrayInputStream(bytes), BackupArchiveFormat.MACRION_NATIVE,
        )!!

        assertEquals(path, restored.scenario.events.single().actions.single().action.swipePath)
    }

    @Test
    fun deserialize_normalizesNamesAndCounterReferences_withoutTrimmingPayload() {
        val serializer = ScenarioSerializer()
        val source = ScenarioBackup(
            format = MACRION_FORMAT_NAME,
            version = DATABASE_VERSION,
            screenWidth = 1080,
            screenHeight = 2400,
            scenario = CompleteScenario(
                scenario = ScenarioEntity(1, " Scenario ", 600, 0.0, false),
                counters = listOf(
                    CountersEntity("Score", 1, 1.0),
                    CountersEntity(" Score ", 1, 2.0),
                ),
                events = listOf(CompleteEventEntity(
                    event = EventEntity(1, 1, " Event ", 1, 0, true, EventType.TRIGGER_EVENT),
                    conditions = listOf(ConditionEntity(
                        id = 1, eventId = 1, name = " Condition ", type = ConditionType.ON_COUNTER_REACHED,
                        priority = 0, counterName = " Score ", counterOperationCounterName = "Score",
                        numberCounterOperationCounterName = " Score ",
                    )),
                    actions = listOf(
                        CompleteActionEntity(
                        action = ActionEntity(
                            id = 1, eventId = 1, name = " Notify ", type = ActionType.NOTIFICATION,
                            notificationMessageText = "  value={ Score }  ", notificationImportance = 3,
                        ),
                        intentExtras = emptyList(), eventsToggle = emptyList(),
                    ),
                        CompleteActionEntity(
                            action = ActionEntity(
                                id = 2, eventId = 1, name = " Text ", type = ActionType.TEXT,
                                textValue = "first={ Score }, unknown={Missing}, empty={}",
                            ),
                            intentExtras = emptyList(), eventsToggle = emptyList(),
                        ),
                        CompleteActionEntity(
                            action = ActionEntity(
                                id = 3, eventId = 1, name = " Change ", type = ActionType.CHANGE_COUNTER,
                                counterName = " Score ", counterOperationCounterName = "Score",
                            ),
                            intentExtras = emptyList(), eventsToggle = emptyList(),
                        ),
                        CompleteActionEntity(
                            action = ActionEntity(
                                id = 4, eventId = 1, name = " External ", type = ActionType.EXTERNAL_ACTION,
                                externalActionName = " External action ",
                            ),
                            intentExtras = emptyList(), eventsToggle = emptyList(),
                        ),
                    ),
                )),
            ),
        )
        val bytes = ByteArrayOutputStream().also { serializer.serialize(source, it) }.toByteArray()

        val restored = serializer.deserialize(
            ByteArrayInputStream(bytes), BackupArchiveFormat.MACRION_NATIVE,
        )!!.scenario

        assertEquals("Scenario", restored.scenario.name)
        assertEquals("Event", restored.events.single().event.name)
        assertEquals("Notify", restored.events.single().actions.first().action.name)
        assertEquals(listOf("Score", "Score (2)"), restored.counters.map { it.name }.sorted())
        val restoredEvent = restored.events.single()
        assertEquals("Condition", restoredEvent.conditions.single().name)
        assertEquals("Score (2)", restoredEvent.conditions.single().counterName)
        assertEquals("Score", restoredEvent.conditions.single().counterOperationCounterName)
        assertEquals("Score (2)", restoredEvent.conditions.single().numberCounterOperationCounterName)
        assertEquals("  value={Score (2)}  ", restoredEvent.actions[0].action.notificationMessageText)
        assertEquals("first={Score (2)}, unknown={Missing}, empty={}", restoredEvent.actions[1].action.textValue)
        assertEquals("Score (2)", restoredEvent.actions[2].action.counterName)
        assertEquals("Score", restoredEvent.actions[2].action.counterOperationCounterName)
        assertEquals("External", restoredEvent.actions[3].action.name)
        assertEquals("External action", restoredEvent.actions[3].action.externalActionName)
    }

    @Test
    fun sameScreenSize_sameOrientation_noWarning() {
        assertFalse(hasDifferentScreenSize(1080, 2400, 1080, 2400))
    }

    @Test
    fun sameScreenSize_differentOrientation_noWarning() {
        assertFalse(hasDifferentScreenSize(1080, 2400, 2400, 1080))
    }

    @Test
    fun differentScreenSize_warning() {
        assertTrue(hasDifferentScreenSize(1080, 2400, 1440, 3200))
    }
}
