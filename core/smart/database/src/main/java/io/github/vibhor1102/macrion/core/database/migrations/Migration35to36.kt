package io.github.vibhor1102.macrion.core.database.migrations

import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Migration from database v35 to v36.
 *
 * Adds `scenario_table.graph_revision`, indexes `condition_table.path`, and installs per-scenario
 * graph-revision triggers (excluding `scenario_usage_table`).
 */
class Migration35to36 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        ScenarioGraphRevisionTriggers.install(db)
    }
}
