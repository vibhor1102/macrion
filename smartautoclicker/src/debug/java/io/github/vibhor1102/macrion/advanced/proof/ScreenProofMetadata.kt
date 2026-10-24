/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroRunFiles
import io.github.vibhor1102.macrion.advanced.storage.effectiveReferenceLayout
import org.json.JSONArray
import org.json.JSONObject

/** Chosen values are intentionally absent: the worker reads them live through host capabilities. */
internal fun AdvancedMacroDocument.screenProofWorkerMetadataJson(runFiles: AdvancedMacroRunFiles? = null): String = JSONObject()
    .put("id", id).put("revision", revision).put("name", draft.name)
    .also { metadata -> runFiles?.let {
        require(it.macroId == id && it.revision == revision) { "Runtime files belong to another saved program" }
        metadata.put("runtimeFiles", JSONObject().put("dataDir", it.dataDirectory.path).put("logDir", it.logDirectory.path))
    } }
    .also { metadata -> draft.effectiveReferenceLayout()?.let { metadata.put("referenceLayout", AdvancedMacroFormat.encodeReferenceLayout(it)) } }
    .put("targets", JSONArray(
        draft.imageTargets.map { it.id } + draft.colorTargets.map { it.id } + draft.textTargets.map { it.id } + draft.numberTargets.map { it.id },
    ))
    .put("settings", JSONObject().also { values ->
        draft.settings.forEach { declaration ->
            values.put(declaration.key, declaration.defaultValue.asScreenProofJsonValue())
        }
    }).toString()
