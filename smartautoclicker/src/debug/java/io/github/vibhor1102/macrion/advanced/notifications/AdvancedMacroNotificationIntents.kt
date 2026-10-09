/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.notifications

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.github.vibhor1102.macrion.advanced.navigation.AdvancedAlphaNavigation
import io.github.vibhor1102.macrion.advanced.overlay.GeneralMacroOverlayActivity
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofHostService
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofPhase
import io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofState
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorEntry

/** Explicit internal intents cannot accidentally reuse an earlier loaded session's controls. */
internal object AdvancedMacroNotificationIntents {
    const val EXTRA_SESSION_TOKEN = "advanced.overlay.notification.session"
    private const val EXTRA_ACTION = "advanced.overlay.notification.action"
    private const val SERVICE_ACTION = "io.github.vibhor1102.macrion.advanced.NOTIFICATION_ACTION"

    fun contentIntent(context: Context, macroId: String, sessionToken: String): Intent =
        Intent(context, GeneralMacroOverlayActivity::class.java)
            .setData(sessionUri(sessionToken, "open"))
            .putExtra(AdvancedAlphaNavigation.EXTRA_MACRO_ID, macroId)
            .putExtra(AdvancedMacroEditorEntry.EXTRA_AUTHORING, true)
            .putExtra(EXTRA_SESSION_TOKEN, sessionToken)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun actionIntent(
        context: Context,
        macroId: String,
        sessionToken: String,
        action: AdvancedMacroNotificationAction,
    ): Intent = Intent(context, OverlayMacroProofHostService::class.java)
        .setAction(SERVICE_ACTION)
        .setData(sessionUri(sessionToken, action.name))
        .putExtra(AdvancedAlphaNavigation.EXTRA_MACRO_ID, macroId)
        .putExtra(EXTRA_SESSION_TOKEN, sessionToken)
        .putExtra(EXTRA_ACTION, action.name)

    fun contentPendingIntent(context: Context, macroId: String, sessionToken: String): PendingIntent =
        PendingIntent.getActivity(context, 0, contentIntent(context, macroId, sessionToken), FLAGS)

    fun actionPendingIntent(
        context: Context,
        macroId: String,
        sessionToken: String,
        action: AdvancedMacroNotificationAction,
    ): PendingIntent = PendingIntent.getService(context, 0, actionIntent(context, macroId, sessionToken, action), FLAGS)

    /** Re-read capability and identity when Android delivers the intent, never only when building it. */
    fun readAuthorizedAction(
        intent: Intent?,
        currentState: OverlayMacroProofState,
        currentSessionToken: String?,
    ): AdvancedMacroNotificationAction? {
        if (intent?.action != SERVICE_ACTION) return null
        val action = AdvancedMacroNotificationAction.entries.firstOrNull {
            it.name == intent.getStringExtra(EXTRA_ACTION)
        } ?: return null
        val token = intent.getStringExtra(EXTRA_SESSION_TOKEN)
        if (token.isNullOrBlank() || intent.data != sessionUri(token, action.name)) return null
        return AdvancedMacroNotificationAuthority.authorize(
            AdvancedMacroNotificationRequest(intent.getStringExtra(AdvancedAlphaNavigation.EXTRA_MACRO_ID), token, action),
            currentState.toNotificationState(),
            currentSessionToken,
        )
    }

    private fun sessionUri(sessionToken: String, action: String): Uri = Uri.Builder()
        .scheme("macrion-advanced").authority("loaded-session")
        .appendPath(sessionToken).appendPath(action).build()

    private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
}

internal fun OverlayMacroProofState.toNotificationState(): AdvancedMacroNotificationState =
    AdvancedMacroNotificationState(
        macroId = macroId,
        macroName = macroName,
        phase = when (phase) {
            OverlayMacroProofPhase.EMPTY, OverlayMacroProofPhase.ERROR -> AdvancedMacroNotificationPhase.UNLOADED
            OverlayMacroProofPhase.LOADING -> AdvancedMacroNotificationPhase.LOADING
            OverlayMacroProofPhase.CLOSING -> AdvancedMacroNotificationPhase.CLOSING
            OverlayMacroProofPhase.LOADED -> when {
                run.status == PythonWorkerProofStatus.STOPPING -> AdvancedMacroNotificationPhase.STOPPING
                isRunning -> AdvancedMacroNotificationPhase.RUNNING
                else -> AdvancedMacroNotificationPhase.READY
            }
        },
        canPlay = canPlay,
    )
