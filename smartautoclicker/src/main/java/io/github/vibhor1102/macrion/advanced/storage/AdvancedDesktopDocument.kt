/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.storage

import android.util.Base64
import org.json.JSONObject

/** Versioned wire document, independent of VS Code and of the runner. Settings values stay live. */
internal object AdvancedDesktopDocument {
    const val MAX_WIRE_BYTES = 24 * 1024 * 1024
    fun encode(document: AdvancedMacroDocument): JSONObject = JSONObject()
        .put("protocol", 1).put("id", document.id).put("revision", document.revision)
        .put("source", document.draft.source).put("resources", AdvancedMacroFormat.encodeDraftMetadata(document.draft))
        .put("modules", JSONObject(document.draft.modules))
        .put("images", JSONObject().also { images ->
            document.draft.imageTargets.forEach { images.put(it.id, Base64.encodeToString(it.encodedImage, Base64.NO_WRAP)) }
        })

    fun decode(payload: JSONObject): AdvancedMacroDraft {
        require(payload.get("protocol") == 1) { "Unsupported desktop protocol" }
        val resources = payload.getJSONObject("resources")
        val imageMetadata = resources.getJSONArray("imageTargets")
        val images = payload.getJSONObject("images")
        val modulePaths = AdvancedMacroFormat.decodeModulePaths(resources)
        val modules = if (!payload.has("modules")) JSONObject() else
            payload.get("modules") as? JSONObject ?: error("Invalid Python modules")
        require(modules.keys().asSequence().toSet() == modulePaths.toSet()) { "Missing or unexpected Python modules" }
        require(imageMetadata.length() <= AdvancedMacroFormat.MAX_SCREEN_TARGETS) { "Too many image targets" }
        val targets = (0 until imageMetadata.length()).map { i ->
            val target = imageMetadata.getJSONObject(i)
            val id = AdvancedMacroFormat.string(target, "id").also(AdvancedMacroFormat::validateKey)
            val encoded = AdvancedMacroFormat.string(images, id)
            require(encoded.length <= (AdvancedMacroFormat.MAX_IMAGE_BYTES + 2) / 3 * 4) { "Image is too large" }
            AdvancedImageTarget(id, AdvancedMacroFormat.string(target, "name"), Base64.decode(encoded, Base64.DEFAULT),
                AdvancedMacroFormat.decodeImageThreshold(target), AdvancedMacroFormat.decodeImageGeometry(target))
        }
        require(images.keys().asSequence().toSet() == targets.map { it.id }.toSet()) { "Missing or unexpected image assets" }
        return AdvancedMacroDraft(
            name = AdvancedMacroFormat.string(resources, "name"), source = AdvancedMacroFormat.string(payload, "source"),
            imageTargets = targets, settings = AdvancedMacroFormat.decodeSettings(resources.getJSONArray("settings")),
            colorTargets = AdvancedMacroFormat.decodeColorTargets(resources), textTargets = AdvancedMacroFormat.decodeTextTargets(resources),
            numberTargets = AdvancedMacroFormat.decodeNumberTargets(resources), gestures = AdvancedMacroFormat.decodeGestures(resources),
            showInputs = AdvancedMacroFormat.decodeShowInputs(resources),
            referenceLayout = AdvancedMacroFormat.decodeReferenceLayout(resources),
            modules = modulePaths.associateWith { AdvancedMacroFormat.string(modules, it) },
        ).also(AdvancedMacroFormat::validateDraft)
    }
}
