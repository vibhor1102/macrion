/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import androidx.lifecycle.SavedStateHandle

/** A document-picker result belongs to the operation started before the picker opened. */
internal class AdvancedMacroLibraryTransfers(private val savedState: SavedStateHandle) {
    val pending: Boolean get() = savedState.get<String>(KIND) != null

    fun beginExport(macroId: String): Boolean {
        if (pending || macroId.isBlank()) return false
        savedState[ID] = macroId
        savedState[KIND] = EXPORT
        return true
    }

    fun beginImport(): Boolean {
        if (pending) return false
        savedState.remove<String>(ID)
        savedState[KIND] = IMPORT
        return true
    }

    /** Consuming once also handles a cancelled picker without leaving the library blocked. */
    fun takeExport(): String? {
        if (savedState.get<String>(KIND) != EXPORT) return null
        val id = savedState.get<String>(ID)
        cancel()
        return id
    }

    fun takeImport(): Boolean {
        if (savedState.get<String>(KIND) != IMPORT) return false
        cancel()
        return true
    }

    fun cancel() {
        savedState.remove<String>(KIND)
        savedState.remove<String>(ID)
    }

    private companion object {
        const val KIND = "advanced.library.transfer.kind"
        const val ID = "advanced.library.transfer.id"
        const val EXPORT = "export"
        const val IMPORT = "import"
    }
}
