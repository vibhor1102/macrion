/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import java.net.URI
import org.json.JSONArray
import org.json.JSONObject

/** A familiar method name alone cannot turn arbitrary authored calls into SDK resource fields. */
internal fun resolvePythonResource(
    api: AdvancedPythonApi,
    sdkUri: String,
    definitions: Any,
    candidate: PythonResourceCursor,
): PythonResourceCursor? {
    if (candidate.definitionOffset == null) return candidate
    val locations = when (definitions) {
        is JSONObject -> listOf(definitions)
        is JSONArray -> (0 until definitions.length()).map { definitions.optJSONObject(it) ?: return null }
        else -> return null
    }
    if (locations.isEmpty()) return null
    val expected = runCatching { URI(sdkUri).normalize() }.getOrNull() ?: return null
    for (location in locations) {
        val target = location.optString("targetUri", location.optString("uri"))
        val uri = runCatching { URI(target).normalize() }.getOrNull() ?: return null
        if (uri != expected) return null
        val range = location.optJSONObject("targetSelectionRange") ?: location.optJSONObject("range") ?: return null
        val start = range.optJSONObject("start") ?: return null
        if (start.optInt("character", -1) < 0 || api.resourceAtDefinition(start.optInt("line", -1)) != candidate.kind) return null
    }
    return candidate.copy(definitionOffset = null)
}
