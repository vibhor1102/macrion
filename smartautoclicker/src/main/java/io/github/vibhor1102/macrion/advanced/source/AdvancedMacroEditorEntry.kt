/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

/** Ordinary authoring selects a saved macro; only diagnostics may choose or create a sample. */
internal data class AdvancedMacroEditorEntry(
    val authoring: Boolean,
    val initialMacroId: String?,
) {
    fun selectedMacroId(restoredId: String?, explicitId: String? = null): String? {
        val selected = explicitId ?: restoredId ?: initialMacroId
        require(!authoring || !selected.isNullOrBlank()) { "No Advanced macro was selected." }
        return selected
    }

    companion object {
        const val EXTRA_AUTHORING = "advanced.alpha.authoring"
        const val EXTRA_MACRO_ID = "advanced.alpha.macroId"
    }
}
