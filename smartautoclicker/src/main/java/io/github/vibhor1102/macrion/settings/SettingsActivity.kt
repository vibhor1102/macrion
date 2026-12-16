/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import dagger.hilt.android.AndroidEntryPoint
import io.github.vibhor1102.macrion.BuildConfig
import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics
import io.github.vibhor1102.macrion.crash.CrashReportsActivity

@AndroidEntryPoint
class SettingsActivity : ComponentActivity() {

    private val viewModel: SettingsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        CrashDiagnostics.record(CrashDiagnostics.Event.SETTINGS_OPENED)
        setContent {
            var failedUrl by rememberSaveable { mutableStateOf<String?>(null) }

            fun openUrl(url: String) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
                    return
                } catch (error: ActivityNotFoundException) {
                    CrashDiagnostics.recordFailure(error)
                } catch (error: SecurityException) {
                    CrashDiagnostics.recordFailure(error)
                }
                failedUrl = url
            }

            SettingsRoute(
                failedUrl = failedUrl,
                onDismissLinkError = { failedUrl = null },
                viewModel = viewModel,
                onNavigateBack = ::finish,
                onShowCrashReports = { startActivity(Intent(this, CrashReportsActivity::class.java)) },
                onOpenGithub = { openUrl(GITHUB_URL) },
                onJoinDiscord = { openUrl(DISCORD_URL) },
                onReportBug = { openUrl(createBugReportUrl()) },
            )
        }
    }

    private fun createBugReportUrl(): String = BUG_REPORT_URL.toUri().buildUpon()
        .appendQueryParameter("template", BUG_REPORT_TEMPLATE)
        .appendQueryParameter("app-version", BuildConfig.VERSION_NAME)
        .apply {
            detectInstallationSource(this@SettingsActivity, allowSideloadGuess = false).displayName?.let { source ->
                appendQueryParameter("installation", source)
            }
        }
        .appendQueryParameter("device-type", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
        .appendQueryParameter("android-version", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        .build()
        .toString()

    private companion object {
        const val GITHUB_URL = "https://github.com/vibhor1102/macrion"
        const val DISCORD_URL = "https://discord.gg/g3RpJxtWFZ"
        const val BUG_REPORT_URL = "https://github.com/vibhor1102/macrion/issues/new"
        const val BUG_REPORT_TEMPLATE = "bug_report.yml"
    }
}
