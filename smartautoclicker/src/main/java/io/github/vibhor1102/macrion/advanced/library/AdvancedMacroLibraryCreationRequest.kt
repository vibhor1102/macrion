/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import androidx.lifecycle.SavedStateHandle

/** The main creation sheet submits one request; recreation must not submit it a second time. */
internal class AdvancedMacroLibraryCreationRequest(private val savedState: SavedStateHandle) {
    val interruptedName: String? get() = savedState[PENDING_NAME]
    val createdId: String? get() = savedState[CREATED_ID]

    fun take(suppliedName: String?): String? {
        if (savedState.get<Boolean>(CONSUMED) == true) return null
        savedState[CONSUMED] = true
        return suppliedName
    }

    fun began(name: String) { savedState[PENDING_NAME] = name }

    fun completed(id: String) {
        savedState[CREATED_ID] = id
        savedState.remove<String>(PENDING_NAME)
    }

    fun failed() { savedState.remove<String>(PENDING_NAME) }

    private companion object {
        const val CONSUMED = "advanced.library.createIntentConsumed"
        const val PENDING_NAME = "advanced.library.createPendingName"
        const val CREATED_ID = "advanced.library.createdId"
    }
}
