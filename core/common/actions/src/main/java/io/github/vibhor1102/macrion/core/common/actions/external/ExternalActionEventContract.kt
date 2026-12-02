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
package io.github.vibhor1102.macrion.core.common.actions.external

import android.content.Intent
import android.os.Bundle

object ExternalActionEventContract {

    const val ACTION_EDIT_EVENT = "net.dinglisch.android.tasker.ACTION_EDIT_EVENT"

    private const val EXTRA_REQUEST_QUERY_PASS_THROUGH_DATA =
        "net.dinglisch.android.tasker.extras.PASS_THROUGH_DATA"

    private const val EXTRA_FIRED_ACTION_NAME =
        "io.github.vibhor1102.macrion.extra.EXTERNAL_ACTION_NAME"

    const val EVENT_CONFIGURATION_ACTIVITY_CLASS_NAME =
        "io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.ui.ExternalActionEventConfigurationActivity"

    fun createRequestQueryIntent(externalActionName: String): Intent =
        LocalePluginProtocol.createRequestQueryIntent(EVENT_CONFIGURATION_ACTIVITY_CLASS_NAME)
            .putExtra(
                EXTRA_REQUEST_QUERY_PASS_THROUGH_DATA,
                Bundle().apply { putString(EXTRA_FIRED_ACTION_NAME, externalActionName.trim()) },
            )

    fun readFiredExternalActionName(intent: Intent?): String? =
        LocalePluginProtocol.readBundledString(intent, EXTRA_REQUEST_QUERY_PASS_THROUGH_DATA, EXTRA_FIRED_ACTION_NAME)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
}
