/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.notifications

/** Notification controls describe the loaded overlay, which outlives individual Python runs. */
internal enum class AdvancedMacroNotificationPhase { UNLOADED, LOADING, READY, RUNNING, STOPPING, CLOSING }

internal enum class AdvancedMacroNotificationAction { PLAY, STOP_RUN, CLOSE_OVERLAY }

internal data class AdvancedMacroNotificationState(
    val macroId: String?,
    val macroName: String,
    val phase: AdvancedMacroNotificationPhase,
    val canPlay: Boolean = false,
) {
    val actions: List<AdvancedMacroNotificationAction>
        get() = when (phase) {
            AdvancedMacroNotificationPhase.UNLOADED -> emptyList()
            AdvancedMacroNotificationPhase.LOADING, AdvancedMacroNotificationPhase.STOPPING,
            AdvancedMacroNotificationPhase.CLOSING ->
                listOf(AdvancedMacroNotificationAction.CLOSE_OVERLAY)
            AdvancedMacroNotificationPhase.READY -> buildList {
                if (canPlay) add(AdvancedMacroNotificationAction.PLAY)
                add(AdvancedMacroNotificationAction.CLOSE_OVERLAY)
            }
            AdvancedMacroNotificationPhase.RUNNING -> listOf(
                AdvancedMacroNotificationAction.STOP_RUN,
                AdvancedMacroNotificationAction.CLOSE_OVERLAY,
            )
        }
}

internal data class AdvancedMacroNotificationRequest(
    val macroId: String?,
    val sessionToken: String?,
    val action: AdvancedMacroNotificationAction,
)

/** A UUID identifies a document; a fresh token identifies this particular loaded session. */
internal object AdvancedMacroNotificationAuthority {
    fun isCurrentSession(
        requestedMacroId: String?,
        requestedSessionToken: String?,
        currentMacroId: String?,
        currentSessionToken: String?,
    ): Boolean = !requestedMacroId.isNullOrBlank() && !requestedSessionToken.isNullOrBlank() &&
        requestedMacroId == currentMacroId && requestedSessionToken == currentSessionToken

    fun authorize(
        request: AdvancedMacroNotificationRequest,
        state: AdvancedMacroNotificationState,
        currentSessionToken: String?,
    ): AdvancedMacroNotificationAction? = request.action.takeIf {
        isCurrentSession(request.macroId, request.sessionToken, state.macroId, currentSessionToken) &&
            it in state.actions
    }
}
