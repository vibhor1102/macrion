/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import androidx.core.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * Small host-process store for the Advanced alpha. Call on an I/O dispatcher.
 *
 * A save writes a complete revision before atomically publishing its pointer. Readers therefore
 * see either the old source/assets/declarations or the new ones. Chosen values have their own
 * atomic file so later reads can observe configuration changes without changing authored content.
 * Workers receive detached snapshots; they never access these mutable host files directly.
 */
class AdvancedMacroStore internal constructor(
    private val rootDirectory: File,
    private val beforePublish: () -> Unit,
) {
    constructor(rootDirectory: File) : this(rootDirectory, {})

    private val lock = locks.computeIfAbsent(rootDirectory.canonicalPath) { Any() }

    fun create(
        draft: AdvancedMacroDraft,
        chosenValues: Map<String, AdvancedSettingValue> = emptyMap(),
    ): AdvancedMacroDocument = operation {
        val ownedDraft = detach(draft)
        val ownedValues = chosenValues.toMap()
        validateDraft(ownedDraft)
        validateChosenValues(ownedDraft, ownedValues)
        val id = UUID.randomUUID().toString()
        val directory = macroDirectory(id)
        ensureDirectory(directory)
        try {
            writeAtomic(File(directory, VALUES_FILE), encodeValues(ownedValues).toString())
            publish(directory, id, 1, ownedDraft)
            readDocument(id)
        } catch (failure: Exception) {
            directory.deleteRecursively()
            throw failure
        }
    }

    fun load(id: String): AdvancedMacroDocument = operation { readDocument(id) }

    /** The optimistic revision check prevents an older editor from overwriting a newer save. */
    fun save(id: String, draft: AdvancedMacroDraft, expectedRevision: Long): AdvancedMacroDocument = operation {
        val ownedDraft = detach(draft)
        validateDraft(ownedDraft)
        val directory = macroDirectory(id)
        val currentRevision = readRevision(directory)
        if (currentRevision != expectedRevision) {
            throw AdvancedMacroRevisionConflictException(expectedRevision, currentRevision)
        }
        check(currentRevision < Long.MAX_VALUE) { "The macro revision limit was reached" }
        publish(directory, id, currentRevision + 1, ownedDraft)
        readDocument(id)
    }

    /** Updates supplied keys, retaining the other chosen values and the authored revision. */
    fun updateChosenValues(id: String, values: Map<String, AdvancedSettingValue>) = operation {
        val ownedValues = values.toMap()
        val document = readDocument(id)
        validateChosenValues(document.draft, ownedValues)
        writeAtomic(
            File(macroDirectory(id), VALUES_FILE),
            encodeValues(document.chosenValues + ownedValues).toString(),
        )
    }

    /**
     * Use the declaration from the run snapshot, not from a possibly edited current revision.
     * Removing/changing a declaration while a run is active cannot change that run's default/type.
     */
    fun readSetting(id: String, declaration: AdvancedSettingDeclaration): AdvancedSettingValue = operation {
        readValues(macroDirectory(id))[declaration.key]
            ?.takeIf { it.matchesTypeOf(declaration.defaultValue) }
            ?: declaration.defaultValue
    }

    /** A separate disk read gives each Play its own source and byte arrays. */
    fun snapshot(id: String): AdvancedMacroDocument = operation { readDocument(id) }

    fun duplicate(id: String, name: String): AdvancedMacroDocument = operation {
        val original = readDocument(id)
        // Rewrites owned bytes into a new macro directory. No shared paths are retained.
        create(original.draft.copy(name = name), original.chosenValues.filterKeys { key ->
            original.draft.settings.any { it.key == key }
        }.filter { (key, value) ->
            value.matchesTypeOf(original.draft.settings.first { it.key == key }.defaultValue)
        })
    }

    fun list(): List<AdvancedMacroSummary> = operation {
        rootDirectory.listFiles().orEmpty()
            .filter { it.isDirectory && ID_PATTERN.matches(it.name) }
            .filter { File(it, POINTER_FILE).exists() || File(it, "$POINTER_FILE.bak").exists() }
            .map { directory ->
                val revision = readRevision(directory)
                val manifest = readManifest(directory, directory.name, revision)
                AdvancedMacroSummary(directory.name, manifest.getString("name"), revision)
            }
            .sortedBy { it.name.lowercase() }
    }

    private fun readDocument(id: String): AdvancedMacroDocument {
        val directory = macroDirectory(id)
        val revision = readRevision(directory)
        val manifest = readManifest(directory, id, revision)
        val revisionDirectory = revisionDirectory(directory, revision)
        val imageArray = manifest.getJSONArray("imageTargets")
        require(imageArray.length() <= 64) { "Too many image targets" }
        var totalImageBytes = 0L
        val images = (0 until imageArray.length()).map { index ->
            val target = imageArray.getJSONObject(index)
            val targetId = target.getString("id")
            validateKey(targetId)
            val imageFile = File(revisionDirectory, "images/$targetId.bin")
            totalImageBytes += imageFile.length()
            require(totalImageBytes <= MAX_TOTAL_IMAGE_BYTES) { "Macro image assets are too large" }
            AdvancedImageTarget(
                id = targetId,
                name = target.getString("name"),
                encodedImage = readBytes(imageFile, MAX_IMAGE_BYTES),
            )
        }
        val settingArray = manifest.getJSONArray("settings")
        require(settingArray.length() <= 128) { "Too many macro settings" }
        val settings = (0 until settingArray.length()).map { index ->
            val setting = settingArray.getJSONObject(index)
            AdvancedSettingDeclaration(
                key = setting.getString("key"),
                name = setting.getString("name"),
                defaultValue = decodeValue(setting.getJSONObject("defaultValue")),
            )
        }
        val draft = AdvancedMacroDraft(
            name = manifest.getString("name"),
            source = readBytes(File(revisionDirectory, SOURCE_FILE), MAX_SOURCE_BYTES).toString(Charsets.UTF_8),
            imageTargets = images,
            settings = settings,
        )
        validateDraft(draft)
        return AdvancedMacroDocument(id, revision, draft, readValues(directory))
    }

    private fun readManifest(directory: File, id: String, revision: Long): JSONObject {
        val manifest = JSONObject(
            readBytes(File(revisionDirectory(directory, revision), MANIFEST_FILE), MAX_METADATA_BYTES)
                .toString(Charsets.UTF_8),
        )
        require(manifest.getInt("formatVersion") == FORMAT_VERSION) { "Unsupported Advanced macro format" }
        require(manifest.getString("id") == id && manifest.getLong("revision") == revision) {
            "The macro manifest does not match its published revision"
        }
        return manifest
    }

    private fun publish(directory: File, id: String, revision: Long, draft: AdvancedMacroDraft) {
        val manifestBytes = encodeManifest(id, revision, draft).toString().toByteArray(Charsets.UTF_8)
        require(manifestBytes.size <= MAX_METADATA_BYTES) { "Macro metadata is too large" }
        val pending = File(directory, ".pending-${UUID.randomUUID()}")
        val destination = revisionDirectory(directory, revision)
        ensureDirectory(File(pending, "images"))
        try {
            writeSynced(File(pending, SOURCE_FILE), draft.source.toByteArray(Charsets.UTF_8))
            draft.imageTargets.forEach { target ->
                writeSynced(File(pending, "images/${target.id}.bin"), target.encodedImage.copyOf())
            }
            writeSynced(File(pending, MANIFEST_FILE), manifestBytes)
            // A process interrupted before publishing may have left this unreferenced revision.
            if (destination.exists() && !destination.deleteRecursively()) {
                throw IOException("Cannot remove an unpublished macro revision")
            }
            if (!pending.renameTo(destination)) throw IOException("Cannot finalize the macro revision")
            beforePublish()
            writeAtomic(
                File(directory, POINTER_FILE),
                JSONObject().put("formatVersion", FORMAT_VERSION).put("revision", revision).toString(),
            )
        } catch (failure: Exception) {
            pending.deleteRecursively()
            // Never delete a revision which the atomic pointer has already published.
            if (runCatching { readRevision(directory) }.getOrNull() != revision) destination.deleteRecursively()
            throw failure
        }
        // Previous snapshots already own their bytes. Cleanup failure can leave harmless old files.
        directory.listFiles().orEmpty().filter {
            it.isDirectory && (it.name.startsWith("revision-") || it.name.startsWith(".pending-")) && it != destination
        }.forEach { it.deleteRecursively() }
    }

    private fun encodeManifest(id: String, revision: Long, draft: AdvancedMacroDraft): JSONObject =
        JSONObject().put("formatVersion", FORMAT_VERSION).put("id", id).put("revision", revision)
            .put("name", draft.name)
            .put("imageTargets", JSONArray().also { images ->
                draft.imageTargets.forEach { target ->
                    images.put(JSONObject().put("id", target.id).put("name", target.name))
                }
            })
            .put("settings", JSONArray().also { settings ->
                draft.settings.forEach { setting ->
                    settings.put(JSONObject().put("key", setting.key).put("name", setting.name)
                        .put("defaultValue", encodeValue(setting.defaultValue)))
                }
            })

    private fun readRevision(directory: File): Long {
        val pointer = readAtomic(File(directory, POINTER_FILE))
        require(pointer.getInt("formatVersion") == FORMAT_VERSION) { "Unsupported Advanced macro pointer format" }
        return pointer.getLong("revision").also { require(it > 0) { "Invalid macro revision" } }
    }

    private fun readValues(directory: File): Map<String, AdvancedSettingValue> {
        val json = readAtomic(File(directory, VALUES_FILE))
        require(json.getInt("formatVersion") == FORMAT_VERSION) { "Unsupported macro settings format" }
        val values = json.getJSONObject("values")
        return values.keys().asSequence().associateWith { key ->
            validateKey(key)
            decodeValue(values.getJSONObject(key))
        }
    }

    private fun encodeValues(values: Map<String, AdvancedSettingValue>): JSONObject =
        JSONObject().put("formatVersion", FORMAT_VERSION).put("values", JSONObject().also { json ->
            values.forEach { (key, value) -> json.put(key, encodeValue(value)) }
        })

    private fun encodeValue(value: AdvancedSettingValue): JSONObject = JSONObject().apply {
        when (value) {
            is AdvancedSettingValue.BooleanValue -> put("type", "boolean").put("value", value.value)
            is AdvancedSettingValue.IntegerValue -> put("type", "integer").put("value", value.value)
            is AdvancedSettingValue.DecimalValue -> put("type", "decimal").put("value", value.value)
            is AdvancedSettingValue.TextValue -> put("type", "text").put("value", value.value)
        }
    }

    private fun decodeValue(json: JSONObject): AdvancedSettingValue = when (json.getString("type")) {
        "boolean" -> AdvancedSettingValue.BooleanValue(json.getBoolean("value"))
        "integer" -> AdvancedSettingValue.IntegerValue(json.getLong("value"))
        "decimal" -> AdvancedSettingValue.DecimalValue(json.getDouble("value"))
        "text" -> AdvancedSettingValue.TextValue(json.getString("value"))
        else -> throw AdvancedMacroStorageException("Unsupported macro setting type")
    }.also(::validateValue)

    private fun validateDraft(draft: AdvancedMacroDraft) {
        require(draft.name.isNotBlank() && draft.name.length <= 160) { "A macro needs a name of at most 160 characters" }
        require(draft.source.toByteArray(Charsets.UTF_8).size <= MAX_SOURCE_BYTES) { "Macro source is too large" }
        require(draft.imageTargets.size <= 64 && draft.settings.size <= 128) { "Too many macro targets or settings" }
        require(draft.imageTargets.map { it.id }.distinct().size == draft.imageTargets.size) { "Duplicate image target IDs" }
        require(draft.settings.map { it.key }.distinct().size == draft.settings.size) { "Duplicate setting keys" }
        var totalImageBytes = 0L
        draft.imageTargets.forEach { target ->
            validateKey(target.id)
            require(target.name.isNotBlank() && target.name.length <= 160) { "Invalid image target name" }
            require(target.encodedImage.isNotEmpty() && target.encodedImage.size <= MAX_IMAGE_BYTES) { "Invalid image asset size" }
            totalImageBytes += target.encodedImage.size
        }
        require(totalImageBytes <= MAX_TOTAL_IMAGE_BYTES) { "Macro image assets are too large" }
        draft.settings.forEach { setting ->
            validateKey(setting.key)
            require(setting.name.isNotBlank() && setting.name.length <= 160) { "Invalid setting name" }
            validateValue(setting.defaultValue)
        }
    }

    private fun detach(draft: AdvancedMacroDraft): AdvancedMacroDraft = draft.copy(
        imageTargets = draft.imageTargets.map { it.copy(encodedImage = it.encodedImage.copyOf()) },
        settings = draft.settings.toList(),
    )

    private fun validateChosenValues(draft: AdvancedMacroDraft, values: Map<String, AdvancedSettingValue>) {
        val declarations = draft.settings.associateBy { it.key }
        values.forEach { (key, value) ->
            val declaration = declarations[key] ?: throw IllegalArgumentException("Unknown macro setting: $key")
            validateValue(value)
            require(value.matchesTypeOf(declaration.defaultValue)) { "Wrong value type for macro setting: $key" }
        }
    }

    private fun validateValue(value: AdvancedSettingValue) {
        when (value) {
            is AdvancedSettingValue.DecimalValue -> require(value.value.isFinite()) { "A setting number must be finite" }
            is AdvancedSettingValue.TextValue -> require(value.value.toByteArray(Charsets.UTF_8).size <= 8 * 1024) { "Setting text is too large" }
            else -> Unit
        }
    }

    private fun macroDirectory(id: String): File {
        require(ID_PATTERN.matches(id)) { "Invalid macro ID" }
        return File(rootDirectory, id)
    }

    private fun validateKey(key: String) {
        require(KEY_PATTERN.matches(key)) { "Invalid target or setting key: $key" }
    }

    private fun revisionDirectory(directory: File, revision: Long) = File(directory, "revision-$revision")

    private fun ensureDirectory(directory: File) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create the macro directory")
    }

    private fun readAtomic(file: File): JSONObject = AtomicFile(file).openRead().use { input ->
        val bytes = readBounded(input, MAX_METADATA_BYTES)
        JSONObject(bytes.toString(Charsets.UTF_8))
    }

    private fun writeAtomic(file: File, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_METADATA_BYTES) { "Macro metadata is too large" }
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            output.fd.sync()
            atomic.finishWrite(output)
            // AtomicFile logs some final rename/sync failures instead of throwing them.
            // Confirm publication so a caller never mistakes an unchanged file for a saved edit.
            val published = atomic.openRead().use { readBounded(it, MAX_METADATA_BYTES) }
            if (!published.contentEquals(bytes)) throw IOException("Cannot publish the macro file")
        } catch (failure: Exception) {
            atomic.failWrite(output)
            throw failure
        }
    }

    private fun readBytes(file: File, limit: Int): ByteArray {
        require(file.length() <= limit) { "Macro file is too large" }
        return file.inputStream().use { input -> readBounded(input, limit) }
    }

    private fun readBounded(input: InputStream, limit: Int): ByteArray {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return result.toByteArray()
            require(result.size().toLong() + count <= limit) { "Macro file is too large" }
            result.write(buffer, 0, count)
        }
    }

    private fun writeSynced(file: File, bytes: ByteArray) {
        file.outputStream().use { output ->
            output.write(bytes)
            output.fd.sync()
        }
    }

    private fun <T> operation(block: () -> T): T = synchronized(lock) {
        try {
            block()
        } catch (failure: AdvancedMacroRevisionConflictException) {
            throw failure
        } catch (failure: AdvancedMacroStorageException) {
            throw failure
        } catch (failure: Exception) {
            throw AdvancedMacroStorageException(failure.message ?: "Cannot access the saved macro", failure)
        }
    }

    companion object {
        private const val FORMAT_VERSION = 1
        private const val POINTER_FILE = "current.json"
        private const val VALUES_FILE = "values.json"
        private const val MANIFEST_FILE = "manifest.json"
        private const val SOURCE_FILE = "program.py"
        private const val MAX_SOURCE_BYTES = 512 * 1024
        private const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
        private const val MAX_TOTAL_IMAGE_BYTES = 16L * 1024 * 1024
        private const val MAX_METADATA_BYTES = 256 * 1024
        private val ID_PATTERN = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        private val KEY_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")
        private val locks = ConcurrentHashMap<String, Any>()
    }
}
