package io.github.vibhor1102.macrion.core.database.migrations

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.CONDITION_TABLE
import io.github.vibhor1102.macrion.core.database.EVENT_TABLE
import io.github.vibhor1102.macrion.core.database.SCENARIO_TABLE
import io.github.vibhor1102.macrion.core.database.SCENARIO_USAGE_TABLE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Tests AutoMigration v35 -> v36: graph_revision column, path index, triggers, and usage isolation. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class Migration35to36Tests {

    private companion object {
        const val TEST_DB = "migration-35-36-test"
    }

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        ClickDatabase::class.java,
    )

    @Before
    fun deleteOldDb() {
        ApplicationProvider.getApplicationContext<Context>().deleteDatabase(TEST_DB)
    }

    private fun readRevision(db: SupportSQLiteDatabase, scenarioId: Long): Long =
        db.query("SELECT graph_revision FROM $SCENARIO_TABLE WHERE id = ?", arrayOf(scenarioId)).use {
            assertTrue(it.moveToFirst())
            it.getLong(0)
        }

    @Test
    fun migratesPreservingRowsInstallsTriggersAndIsolatesUsage() {
        helper.createDatabase(TEST_DB, 35).apply {
            insert(
                SCENARIO_TABLE,
                SQLiteDatabase.CONFLICT_ABORT,
                ContentValues().apply {
                    put("id", 1L)
                    put("name", "Legacy")
                    put("detection_quality", 1200)
                },
            )
            insert(
                EVENT_TABLE,
                SQLiteDatabase.CONFLICT_ABORT,
                ContentValues().apply {
                    put("id", 10L)
                    put("scenario_id", 1L)
                    put("name", "E1")
                    put("operator", 1)
                    put("priority", 0)
                    put("enabled_on_start", 1)
                    put("type", "IMAGE_EVENT")
                },
            )
            insert(
                CONDITION_TABLE,
                SQLiteDatabase.CONFLICT_ABORT,
                ContentValues().apply {
                    put("id", 100L)
                    put("eventId", 10L)
                    put("name", "C1")
                    put("type", "ON_IMAGE_DETECTED")
                    put("priority", 0)
                    put("path", "Condition_1.png")
                },
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(TEST_DB, 36, true)
        assertEquals(0L, readRevision(migrated, 1L))

        // Usage table insert MUST NOT bump graph_revision.
        migrated.insert(
            SCENARIO_USAGE_TABLE,
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("scenario_id", 1L)
                put("last_start_timestamp_ms", 1234L)
                put("start_count", 1)
            },
        )
        assertEquals(0L, readRevision(migrated, 1L))

        // Mutating a condition MUST bump graph_revision via trigger.
        migrated.execSQL("UPDATE $CONDITION_TABLE SET name = 'C1 edited' WHERE id = 100")
        assertTrue(readRevision(migrated, 1L) > 0L)

        // Verify condition_table(path) index exists.
        val hasPathIndex = migrated.query("PRAGMA index_list($CONDITION_TABLE)").use { cursor ->
            var found = false
            while (cursor.moveToNext()) {
                if (cursor.getString(cursor.getColumnIndexOrThrow("name")) == "index_condition_table_path") {
                    found = true
                }
            }
            found
        }
        assertTrue("Expected index_condition_table_path after migration 35->36", hasPathIndex)

        // Sentinel row (graph_revision = -1) skips trigger bumps during bulk insert while
        // existing scenarios (>= 0) continue advancing on every mutation.
        val beforeExisting = readRevision(migrated, 1L)
        migrated.insert(
            SCENARIO_TABLE,
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("id", 2L)
                put("name", "Sentinel")
                put("detection_quality", 1200)
                put("graph_revision", -1L)
            },
        )
        migrated.insert(
            EVENT_TABLE,
            SQLiteDatabase.CONFLICT_ABORT,
            ContentValues().apply {
                put("id", 20L)
                put("scenario_id", 2L)
                put("name", "E2")
                put("operator", 1)
                put("priority", 0)
                put("enabled_on_start", 1)
                put("type", "IMAGE_EVENT")
            },
        )
        migrated.execSQL("UPDATE $SCENARIO_TABLE SET name = 'Sentinel Renamed' WHERE id = 2")
        assertEquals(-1L, readRevision(migrated, 2L))
        // Finalize sentinel -> 1, then verify ordinary trigger advances it.
        migrated.execSQL("UPDATE $SCENARIO_TABLE SET graph_revision = 1 WHERE id = 2 AND graph_revision = -1")
        assertEquals(1L, readRevision(migrated, 2L))
        migrated.execSQL("UPDATE $EVENT_TABLE SET name = 'E2 Edited' WHERE id = 20")
        assertEquals(2L, readRevision(migrated, 2L))

        // Existing scenario remained untouched by sentinel writes.
        assertEquals(beforeExisting, readRevision(migrated, 1L))

        // Failed transaction rolls back sentinel row completely (never persists -1).
        migrated.beginTransaction()
        try {
            migrated.insert(
                SCENARIO_TABLE,
                SQLiteDatabase.CONFLICT_ABORT,
                ContentValues().apply {
                    put("id", 3L)
                    put("name", "RolledBack")
                    put("detection_quality", 1200)
                    put("graph_revision", -1L)
                },
            )
        } finally {
            migrated.endTransaction()
        }
        migrated.query("SELECT COUNT(*) FROM $SCENARIO_TABLE WHERE graph_revision < 0").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
        migrated.close()
    }
}
