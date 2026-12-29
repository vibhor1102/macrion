package io.github.vibhor1102.macrion.core.database.migrations

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Installs per-scenario SQLite triggers that advance `scenario_table.graph_revision` on every
 * graph mutation (including raw DAO calls, legacy migrations, and foreign-key cascades).
 *
 * `scenario_usage_table` is intentionally excluded so runtime usage tracking never conflicts with
 * an open editor draft.
 */
object ScenarioGraphRevisionTriggers {

    fun install(db: SupportSQLiteDatabase) {
        // Guard scenario_table updates so our CAS queries (which already increment graph_revision)
        // do not double-bump, while legacy @Update calls that leave graph_revision unchanged do.
        // Rows with graph_revision < 0 are uncommitted newly inserted graphs initialized inside a
        // single transaction (e.g. copyScenarioBulk / addCompleteScenario) that finalize to 1
        // before commit; skipping them avoids thousands of redundant scenario_table writes.
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS rev_scenario_update
            AFTER UPDATE OF name, detection_quality, compute_rate, randomize, keep_screen_on, folders ON scenario_table
            WHEN NEW.graph_revision = OLD.graph_revision AND NEW.graph_revision >= 0
            BEGIN
                UPDATE scenario_table SET graph_revision = graph_revision + 1 WHERE id = NEW.id AND graph_revision >= 0;
            END
            """.trimIndent(),
        )

        // event_table
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS rev_event_insert
            AFTER INSERT ON event_table
            BEGIN
                UPDATE scenario_table SET graph_revision = graph_revision + 1 WHERE id = NEW.scenario_id AND graph_revision >= 0;
            END
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS rev_event_update
            AFTER UPDATE ON event_table
            BEGIN
                UPDATE scenario_table SET graph_revision = graph_revision + 1 WHERE id = NEW.scenario_id AND graph_revision >= 0;
                UPDATE scenario_table SET graph_revision = graph_revision + 1
                WHERE id = OLD.scenario_id AND OLD.scenario_id != NEW.scenario_id AND graph_revision >= 0;
            END
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS rev_event_delete
            AFTER DELETE ON event_table
            BEGIN
                UPDATE scenario_table SET graph_revision = graph_revision + 1 WHERE id = OLD.scenario_id AND graph_revision >= 0;
            END
            """.trimIndent(),
        )

        // condition_table
        db.execSQL(eventChildTrigger("rev_condition_insert", "INSERT", "condition_table", "NEW.eventId"))
        db.execSQL(eventChildUpdateTrigger("rev_condition_update", "condition_table"))
        db.execSQL(eventChildTrigger("rev_condition_delete", "DELETE", "condition_table", "OLD.eventId"))

        // action_table
        db.execSQL(eventChildTrigger("rev_action_insert", "INSERT", "action_table", "NEW.eventId"))
        db.execSQL(eventChildUpdateTrigger("rev_action_update", "action_table"))
        db.execSQL(eventChildTrigger("rev_action_delete", "DELETE", "action_table", "OLD.eventId"))

        // intent_extra_table
        db.execSQL(actionChildTrigger("rev_intent_extra_insert", "INSERT", "intent_extra_table", "NEW.action_id"))
        db.execSQL(actionChildUpdateTrigger("rev_intent_extra_update", "intent_extra_table"))
        db.execSQL(actionChildTrigger("rev_intent_extra_delete", "DELETE", "intent_extra_table", "OLD.action_id"))

        // event_toggle_table
        db.execSQL(actionChildTrigger("rev_event_toggle_insert", "INSERT", "event_toggle_table", "NEW.action_id"))
        db.execSQL(actionChildUpdateTrigger("rev_event_toggle_update", "event_toggle_table"))
        db.execSQL(actionChildTrigger("rev_event_toggle_delete", "DELETE", "event_toggle_table", "OLD.action_id"))

        // split_action_item_table
        db.execSQL(actionChildTrigger("rev_split_item_insert", "INSERT", "split_action_item_table", "NEW.action_id"))
        db.execSQL(actionChildUpdateTrigger("rev_split_item_update", "split_action_item_table"))
        db.execSQL(actionChildTrigger("rev_split_item_delete", "DELETE", "split_action_item_table", "OLD.action_id"))

        // counters_table
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS rev_counters_insert
            AFTER INSERT ON counters_table
            BEGIN
                UPDATE scenario_table SET graph_revision = graph_revision + 1 WHERE id = NEW.scenarioId AND graph_revision >= 0;
            END
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS rev_counters_update
            AFTER UPDATE ON counters_table
            BEGIN
                UPDATE scenario_table SET graph_revision = graph_revision + 1 WHERE id = NEW.scenarioId AND graph_revision >= 0;
                UPDATE scenario_table SET graph_revision = graph_revision + 1
                WHERE id = OLD.scenarioId AND OLD.scenarioId != NEW.scenarioId AND graph_revision >= 0;
            END
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS rev_counters_delete
            AFTER DELETE ON counters_table
            BEGIN
                UPDATE scenario_table SET graph_revision = graph_revision + 1 WHERE id = OLD.scenarioId AND graph_revision >= 0;
            END
            """.trimIndent(),
        )
    }

    private fun eventChildTrigger(name: String, op: String, table: String, eventIdExpr: String): String =
        """
        CREATE TRIGGER IF NOT EXISTS $name
        AFTER $op ON $table
        BEGIN
            UPDATE scenario_table SET graph_revision = graph_revision + 1
            WHERE id = (SELECT scenario_id FROM event_table WHERE id = $eventIdExpr)
              AND graph_revision >= 0;
        END
        """.trimIndent()

    private fun eventChildUpdateTrigger(name: String, table: String): String =
        """
        CREATE TRIGGER IF NOT EXISTS $name
        AFTER UPDATE ON $table
        BEGIN
            UPDATE scenario_table SET graph_revision = graph_revision + 1
            WHERE id = (SELECT scenario_id FROM event_table WHERE id = NEW.eventId)
              AND graph_revision >= 0;
            UPDATE scenario_table SET graph_revision = graph_revision + 1
            WHERE OLD.eventId != NEW.eventId
              AND id = (SELECT scenario_id FROM event_table WHERE id = OLD.eventId)
              AND graph_revision >= 0;
        END
        """.trimIndent()

    private fun actionChildTrigger(name: String, op: String, table: String, actionIdExpr: String): String =
        """
        CREATE TRIGGER IF NOT EXISTS $name
        AFTER $op ON $table
        BEGIN
            UPDATE scenario_table SET graph_revision = graph_revision + 1
            WHERE id = (
                SELECT e.scenario_id FROM action_table a
                INNER JOIN event_table e ON a.eventId = e.id
                WHERE a.id = $actionIdExpr
            )
              AND graph_revision >= 0;
        END
        """.trimIndent()

    private fun actionChildUpdateTrigger(name: String, table: String): String =
        """
        CREATE TRIGGER IF NOT EXISTS $name
        AFTER UPDATE ON $table
        BEGIN
            UPDATE scenario_table SET graph_revision = graph_revision + 1
            WHERE id = (
                SELECT e.scenario_id FROM action_table a
                INNER JOIN event_table e ON a.eventId = e.id
                WHERE a.id = NEW.action_id
            )
              AND graph_revision >= 0;
            UPDATE scenario_table SET graph_revision = graph_revision + 1
            WHERE OLD.action_id != NEW.action_id
              AND id = (
                SELECT e.scenario_id FROM action_table a
                INNER JOIN event_table e ON a.eventId = e.id
                WHERE a.id = OLD.action_id
            )
              AND graph_revision >= 0;
        END
        """.trimIndent()
}
