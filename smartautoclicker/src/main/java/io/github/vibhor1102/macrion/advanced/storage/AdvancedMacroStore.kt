/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import androidx.core.util.AtomicFile
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat.FORMAT_VERSION
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat.MANIFEST_FILE
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat.MAX_IMAGE_BYTES
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat.MAX_METADATA_BYTES
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat.MAX_SOURCE_BYTES
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat.MAX_TOTAL_IMAGE_BYTES
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat.SOURCE_FILE
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat.readBounded
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat.validateChosenValues
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat.validateDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat.validateKey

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

    private val sharedState = states.computeIfAbsent(rootDirectory.canonicalPath) { CatalogState() }
    private val lock = sharedState.lock

    /** Successful catalog mutations are visible across store instances in the host process. */
    val catalogChanges: StateFlow<Long> = sharedState.changes.asStateFlow()

    fun create(
        draft: AdvancedMacroDraft,
        chosenValues: Map<String, AdvancedSettingValue> = emptyMap(),
    ): AdvancedMacroDocument = operation {
        val ownedDraft = detach(draft)
        val ownedValues = chosenValues.toMap()
        validateDraft(ownedDraft)
        validateChosenValues(ownedDraft, ownedValues)
        createOwned(ownedDraft, ownedValues)
    }

    private fun createOwned(
        ownedDraft: AdvancedMacroDraft,
        ownedValues: Map<String, AdvancedSettingValue>,
    ): AdvancedMacroDocument {
        val id = UUID.randomUUID().toString()
        val directory = macroDirectory(id)
        ensureDirectory(directory)
        try {
            writeAtomic(File(directory, VALUES_FILE), encodeValues(ownedValues).toString())
            publish(directory, id, 1, ownedDraft)
            return readDocument(id).also { catalogChanged() }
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
        readDocument(id).also { catalogChanged() }
    }

    /** A remote writer never replaces the saved base underneath an open phone transaction. */
    fun saveFromComputer(id: String, draft: AdvancedMacroDraft, expectedRevision: Long): AdvancedMacroDocument = operation {
        if (sharedState.editors.getOrDefault(id, 0) > 0) throw AdvancedMacroEditorOpenException()
        save(id, draft, expectedRevision)
    }

    internal fun acquireEditor(id: String): AutoCloseable = synchronized(lock) {
        sharedState.editors[id] = sharedState.editors.getOrDefault(id, 0) + 1
        var released = false
        AutoCloseable {
            synchronized(lock) {
                if (!released) {
                    released = true
                    val remaining = sharedState.editors.getOrDefault(id, 1) - 1
                    if (remaining == 0) sharedState.editors.remove(id) else sharedState.editors[id] = remaining
                }
            }
        }
    }

    /**
     * Updates supplied keys, retaining the other chosen values and the authored revision.
     * A loaded overlay may retain an older declaration list until its next Play. Its live inputs
     * are validated against that list, while ordinary edits use the latest saved declarations.
     */
    fun updateChosenValues(
        id: String,
        values: Map<String, AdvancedSettingValue>,
        declarations: List<AdvancedSettingDeclaration>? = null,
    ) = operation {
        val ownedValues = values.toMap()
        val document = readDocument(id)
        val validationDraft = if (declarations == null) document.draft else {
            val capturedDeclarations = declarations.toList()
            AdvancedMacroFormat.validateSettingDeclarations(capturedDeclarations)
            document.draft.copy(settings = capturedDeclarations)
        }
        validateChosenValues(validationDraft, ownedValues)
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

    /** Stable macro data plus a new diagnostic directory, independent of revision saves. */
    fun prepareRunFiles(id: String, revision: Long, startedAtMs: Long = System.currentTimeMillis()): AdvancedMacroRunFiles = operation {
        require(revision > 0 && startedAtMs >= 0) { "Invalid run metadata" }
        val directory = macroDirectory(id).canonicalFile
        require(directory.parentFile == rootDirectory.canonicalFile && directory.name == id) { "Invalid macro runtime directory" }
        readRevision(directory) // Do not recreate runtime files for a deleted macro.
        fun ownedDirectory(parent: File, name: String): File {
            val child = File(parent, name)
            require(child.canonicalFile == child.absoluteFile) { "Runtime directories cannot be symbolic links" }
            ensureDirectory(child)
            return child
        }
        val data = ownedDirectory(directory, "data")
        val logs = ownedDirectory(directory, "logs")
        val runId = UUID.randomUUID().toString()
        val runDirectory = ownedDirectory(logs, runId)
        try {
            AdvancedMacroRunFiles(id, revision, runId, data, runDirectory, startedAtMs).also { it.start() }
        } catch (failure: Exception) {
            runDirectory.deleteRecursively()
            throw failure
        }
    }

    fun duplicate(id: String, name: String): AdvancedMacroDocument = operation {
        val original = readDocument(id)
        // Rewrites owned bytes into a new macro directory. No shared paths are retained.
        val draft = original.draft.copy(name = name)
        validateDraft(draft)
        AdvancedMacroFormat.validatePersistedValues(original.chosenValues)
        createOwned(draft, original.chosenValues)
    }

    /**
     * Remove one macro from the catalog atomically before cleaning up its owned files.
     * Callers must first ensure that no loaded session still needs its live setting values.
     */
    fun delete(id: String) = operation {
        val directory = macroDirectory(id)
        if (!directory.isDirectory) throw IOException("This macro no longer exists")
        val removed = File(rootDirectory, ".deleted-$id-${UUID.randomUUID()}")
        if (!directory.renameTo(removed)) throw IOException("Cannot remove the macro")
        // Failed cleanup must not expose a half-deleted macro or report deletion as unsuccessful.
        // Hidden remnants have no catalog identity and cannot be loaded by a macro ID.
        removed.deleteRecursively()
        catalogChanged()
        Unit
    }

    /** Exports the exact saved source, owned assets and chosen values; leaves [output] open. */
    fun exportPackage(id: String, output: OutputStream) = checked {
        // Load one detached revision under the lock, then let a document provider stream freely.
        AdvancedMacroPackage.write(load(id), output)
    }

    /**
     * Validates the entire package before publishing a new independently owned macro at revision 1.
     * Historical chosen values are retained exactly, including inactive keys/types. Leaves [input]
     * open, and never executes or normalizes the imported Python source.
     */
    fun importPackage(input: InputStream): AdvancedMacroDocument = checked {
        val imported = AdvancedMacroPackage.read(input)
        operation { createOwned(imported.draft, imported.chosenValues) }
    }

    fun list(): List<AdvancedMacroSummary> = operation {
        rootDirectory.listFiles().orEmpty()
            .filter { it.isDirectory && ID_PATTERN.matches(it.name) }
            .filter { File(it, POINTER_FILE).exists() || File(it, "$POINTER_FILE.bak").exists() }
            .map { directory ->
                val revision = readRevision(directory)
                val manifest = readManifest(directory, directory.name, revision)
                val usage = readUsage(directory)
                AdvancedMacroSummary(directory.name, manifest.getString("name"), revision,
                    usage.lastStartTimestamp, usage.startCount)
            }
            .sortedBy { it.name.lowercase() }
    }

    /** Usage belongs to this local catalog entry, not to the authored revision or shared package. */
    fun recordStart(id: String, timestampMs: Long) = operation {
        require(timestampMs >= 0) { "Invalid macro start time" }
        val directory = macroDirectory(id)
        readRevision(directory) // Never create usage for a missing or unpublished macro.
        val previous = readUsage(directory)
        val count = if (previous.startCount == Long.MAX_VALUE) Long.MAX_VALUE else previous.startCount + 1
        writeAtomic(File(directory, USAGE_FILE), JSONObject()
            .put("formatVersion", FORMAT_VERSION)
            .put("lastStartTimestamp", timestampMs)
            .put("startCount", count)
            .toString())
        catalogChanged()
    }

    private fun readUsage(directory: File): Usage {
        val file = File(directory, USAGE_FILE)
        if (!file.exists() && !File(directory, "$USAGE_FILE.bak").exists()) return Usage(0, 0)
        val json = readAtomic(file)
        require(json.getInt("formatVersion") == FORMAT_VERSION) { "Unsupported macro usage format" }
        fun nonnegativeLong(key: String): Long {
            val raw = json.get(key)
            require(raw is Int || raw is Long) { "Invalid macro usage value: $key" }
            return (raw as Number).toLong().also { require(it >= 0) { "Invalid macro usage value: $key" } }
        }
        return Usage(nonnegativeLong("lastStartTimestamp"), nonnegativeLong("startCount"))
    }

    private fun catalogChanged() {
        sharedState.changes.value += 1
    }

    private fun readDocument(id: String): AdvancedMacroDocument {
        val directory = macroDirectory(id)
        val revision = readRevision(directory)
        val manifest = readManifest(directory, id, revision)
        val revisionDirectory = revisionDirectory(directory, revision)
        val imageArray = manifest.getJSONArray("imageTargets")
        val colors = AdvancedMacroFormat.decodeColorTargets(manifest)
        val texts = AdvancedMacroFormat.decodeTextTargets(manifest)
        val numbers = AdvancedMacroFormat.decodeNumberTargets(manifest)
        require(imageArray.length() + colors.size + texts.size + numbers.size <= AdvancedMacroFormat.MAX_SCREEN_TARGETS) {
            "Too many screen targets"
        }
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
                threshold = AdvancedMacroFormat.decodeImageThreshold(target),
                geometry = AdvancedMacroFormat.decodeImageGeometry(target),
            )
        }
        val modulePaths = AdvancedMacroFormat.decodeModulePaths(manifest)
        var sourceBytes = 0L
        fun source(path: String): String {
            val file = File(revisionDirectory, path)
            sourceBytes += file.length()
            require(sourceBytes <= io.github.vibhor1102.macrion.advanced.project.PythonProjectSources.MAX_PROJECT_BYTES) {
                "The Python project is too large"
            }
            return readBytes(file, MAX_SOURCE_BYTES).toString(Charsets.UTF_8)
        }
        val draft = AdvancedMacroDraft(
            name = manifest.getString("name"),
            source = source(SOURCE_FILE),
            imageTargets = images,
            settings = AdvancedMacroFormat.decodeSettings(manifest.getJSONArray("settings")),
            colorTargets = colors,
            textTargets = texts,
            numberTargets = numbers,
            gestures = AdvancedMacroFormat.decodeGestures(manifest),
            showInputs = AdvancedMacroFormat.decodeShowInputs(manifest),
            referenceLayout = AdvancedMacroFormat.decodeReferenceLayout(manifest),
            modules = modulePaths.associateWith(::source),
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
            draft.modules.forEach { (path, source) ->
                val file = File(pending, path)
                ensureDirectory(file.parentFile!!)
                writeSynced(file, source.toByteArray(Charsets.UTF_8))
            }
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
        AdvancedMacroFormat.encodeDraftMetadata(draft)
            .put("formatVersion", FORMAT_VERSION).put("id", id).put("revision", revision)

    private fun readRevision(directory: File): Long {
        val pointer = readAtomic(File(directory, POINTER_FILE))
        require(pointer.getInt("formatVersion") == FORMAT_VERSION) { "Unsupported Advanced macro pointer format" }
        return pointer.getLong("revision").also { require(it > 0) { "Invalid macro revision" } }
    }

    private fun readValues(directory: File): Map<String, AdvancedSettingValue> {
        val json = readAtomic(File(directory, VALUES_FILE))
        require(json.getInt("formatVersion") == FORMAT_VERSION) { "Unsupported macro settings format" }
        return AdvancedMacroFormat.decodeValues(json.getJSONObject("values"))
    }

    private fun encodeValues(values: Map<String, AdvancedSettingValue>): JSONObject =
        JSONObject().put("formatVersion", FORMAT_VERSION).put("values", AdvancedMacroFormat.encodeValues(values))

    private fun detach(draft: AdvancedMacroDraft): AdvancedMacroDraft = draft.copy(
        imageTargets = draft.imageTargets.map { it.copy(encodedImage = it.encodedImage.copyOf()) },
        settings = draft.settings.toList(),
        colorTargets = draft.colorTargets.toList(),
        textTargets = draft.textTargets.toList(),
        numberTargets = draft.numberTargets.toList(),
        gestures = draft.gestures.toList(),
        modules = draft.modules.toMap(),
    )

    private fun macroDirectory(id: String): File {
        require(ID_PATTERN.matches(id)) { "Invalid macro ID" }
        return File(rootDirectory, id)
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

    private fun writeSynced(file: File, bytes: ByteArray) {
        file.outputStream().use { output ->
            output.write(bytes)
            output.fd.sync()
        }
    }

    private fun <T> operation(block: () -> T): T = synchronized(lock) { checked(block) }

    private fun <T> checked(block: () -> T): T = try {
        block()
    } catch (failure: AdvancedMacroRevisionConflictException) {
        throw failure
    } catch (failure: AdvancedMacroEditorOpenException) {
        throw failure
    } catch (failure: AdvancedMacroStorageException) {
        throw failure
    } catch (failure: Exception) {
        throw AdvancedMacroStorageException(failure.message ?: "Cannot access the saved macro", failure)
    }

    companion object {
        private const val POINTER_FILE = "current.json"
        private const val VALUES_FILE = "values.json"
        private const val USAGE_FILE = "usage.json"
        private val ID_PATTERN = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        private val states = ConcurrentHashMap<String, CatalogState>()
    }

    private data class Usage(val lastStartTimestamp: Long, val startCount: Long)

    private class CatalogState {
        val editors = mutableMapOf<String, Int>()
        val lock = Any()
        val changes = MutableStateFlow(0L)
    }
}
