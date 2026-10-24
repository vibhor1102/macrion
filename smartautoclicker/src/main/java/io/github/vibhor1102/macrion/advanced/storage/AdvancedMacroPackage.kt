/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import java.io.ByteArrayInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import io.github.vibhor1102.macrion.advanced.project.PythonProjectSources

/** A portable owned copy, deliberately without any saved macro ID or revision. */
internal object AdvancedMacroPackage {
    private const val PACKAGE_FORMAT = "macrion-advanced-macro"
    private const val PACKAGE_VERSION = 2
    private const val MAX_PACKAGE_BYTES = 20 * 1024 * 1024
    // The store has separate bounded files for declarations and chosen values. Both must fit here.
    private const val MAX_PACKAGE_METADATA_BYTES = 2 * AdvancedMacroFormat.MAX_METADATA_BYTES + 1024
    private const val MAX_ENTRIES = 1 + PythonProjectSources.MAX_FILES + AdvancedMacroFormat.MAX_SCREEN_TARGETS
    private val IMAGE_PATH = Regex("images/([A-Za-z0-9_-]{1,64})\\.bin")

    data class Content(val draft: AdvancedMacroDraft, val chosenValues: Map<String, AdvancedSettingValue>)

    fun write(document: AdvancedMacroDocument, output: OutputStream) {
        AdvancedMacroFormat.validateDraft(document.draft)
        AdvancedMacroFormat.validatePersistedValues(document.chosenValues)
        val manifest = AdvancedMacroFormat.encodeDraftMetadata(document.draft)
            .put("format", PACKAGE_FORMAT)
            .put("packageVersion", PACKAGE_VERSION)
            .put("chosenValues", AdvancedMacroFormat.encodeValues(document.chosenValues))
            .toString().toByteArray(Charsets.UTF_8)
        require(manifest.size <= MAX_PACKAGE_METADATA_BYTES) { "Macro package metadata is too large" }
        // Closing the ZIP releases its compressor and writes its footer, but Android owns the stream.
        ZipOutputStream(object : FilterOutputStream(output) {
            override fun write(bytes: ByteArray, offset: Int, length: Int) = out.write(bytes, offset, length)
            override fun close() = flush()
        }).use { zip ->
            writeEntry(zip, AdvancedMacroFormat.MANIFEST_FILE, manifest)
            writeEntry(zip, AdvancedMacroFormat.SOURCE_FILE, document.draft.source.toByteArray(Charsets.UTF_8))
            document.draft.modules.toSortedMap().forEach { (path, source) -> writeEntry(zip, path, source.toByteArray(Charsets.UTF_8)) }
            document.draft.imageTargets.forEach { target ->
                writeEntry(zip, "images/${target.id}.bin", target.encodedImage)
            }
        }
    }

    fun read(input: InputStream): Content {
        // No archive entry is extracted to a path. Bound compressed input as well as decoded entries.
        val archive = AdvancedMacroFormat.readBounded(input, MAX_PACKAGE_BYTES)
        val directory = readDirectory(archive)
        val entries = LinkedHashMap<String, ByteArray>()
        var imageBytes = 0L
        var sourceBytes = 0L
        ZipInputStream(ByteArrayInputStream(archive)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val listed = directory[entry.name] ?: throw IllegalArgumentException("Unlisted macro package entry")
                require(!entry.isDirectory && !entries.containsKey(entry.name)) { "Duplicate macro package entry" }
                val bytes = AdvancedMacroFormat.readBounded(zip, entryLimit(entry.name))
                require(entry.size == listed.size && entry.crc == listed.crc && entry.method == listed.method) {
                    "Macro package directory does not match its content"
                }
                if (IMAGE_PATH.matches(entry.name)) {
                    imageBytes += bytes.size
                    require(imageBytes <= AdvancedMacroFormat.MAX_TOTAL_IMAGE_BYTES) { "Macro image assets are too large" }
                }
                if (entry.name.endsWith(".py")) {
                    sourceBytes += bytes.size
                    require(sourceBytes <= PythonProjectSources.MAX_PROJECT_BYTES) { "The Python project is too large" }
                }
                entries[entry.name] = bytes
                zip.closeEntry()
            }
        }
        require(entries.keys == directory.keys) { "Missing macro package entries" }
        val manifest = JSONObject(decodeUtf8(entries.getValue(AdvancedMacroFormat.MANIFEST_FILE)))
        require(manifest.get("format") == PACKAGE_FORMAT) { "Not a Macrion Advanced macro package" }
        val version = manifest.get("packageVersion")
        require(version == 1 || version == PACKAGE_VERSION) { "Unsupported Advanced macro package version" }
        val modulePaths = AdvancedMacroFormat.decodeModulePaths(manifest)
        require(version != 1 || modulePaths.isEmpty()) { "Legacy macro packages cannot declare Python helper files" }
        val imageMetadata = manifest.getJSONArray("imageTargets")
        val colors = AdvancedMacroFormat.decodeColorTargets(manifest)
        val texts = AdvancedMacroFormat.decodeTextTargets(manifest)
        val numbers = AdvancedMacroFormat.decodeNumberTargets(manifest)
        require(imageMetadata.length() + colors.size + texts.size + numbers.size <= AdvancedMacroFormat.MAX_SCREEN_TARGETS) {
            "Too many screen targets"
        }
        val images = (0 until imageMetadata.length()).map { index ->
            val target = imageMetadata.getJSONObject(index)
            val id = AdvancedMacroFormat.string(target, "id")
            AdvancedMacroFormat.validateKey(id)
            AdvancedImageTarget(
                id = id,
                name = AdvancedMacroFormat.string(target, "name"),
                encodedImage = entries["images/$id.bin"] ?: throw IllegalArgumentException("Missing owned image asset: $id"),
                threshold = AdvancedMacroFormat.decodeImageThreshold(target),
                geometry = AdvancedMacroFormat.decodeImageGeometry(target),
            )
        }
        val expected = setOf(AdvancedMacroFormat.MANIFEST_FILE, AdvancedMacroFormat.SOURCE_FILE) +
            images.map { "images/${it.id}.bin" } + modulePaths
        require(entries.keys == expected) { "Unexpected or missing macro assets" }
        val draft = AdvancedMacroDraft(
            name = AdvancedMacroFormat.string(manifest, "name"),
            source = decodeUtf8(entries.getValue(AdvancedMacroFormat.SOURCE_FILE)),
            imageTargets = images,
            settings = AdvancedMacroFormat.decodeSettings(manifest.getJSONArray("settings")),
            colorTargets = colors,
            textTargets = texts,
            numberTargets = numbers,
            gestures = AdvancedMacroFormat.decodeGestures(manifest),
            showInputs = AdvancedMacroFormat.decodeShowInputs(manifest),
            referenceLayout = AdvancedMacroFormat.decodeReferenceLayout(manifest),
            modules = modulePaths.associateWith { decodeUtf8(entries.getValue(it)) },
        )
        AdvancedMacroFormat.validateDraft(draft)
        val values = AdvancedMacroFormat.decodeValues(manifest.getJSONObject("chosenValues"))
        return Content(draft, values)
    }

    private fun writeEntry(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    private data class DirectoryEntry(val size: Long, val crc: Long, val method: Int)

    /**
     * ZipInputStream validates payloads/CRCs but accepts a missing archive footer. Check the bounded
     * central directory too, so truncated backups never appear to import successfully. ZIP64 and
     * split/encrypted archives are unnecessary for these small packages and are rejected.
     */
    private fun readDirectory(bytes: ByteArray): Map<String, DirectoryEntry> {
        require(bytes.size >= 22 && u32(bytes, 0) == 0x04034b50L) { "Invalid macro package archive" }
        val footer = (bytes.size - 22 downTo maxOf(0, bytes.size - 22 - 65535)).firstOrNull { offset ->
            u32(bytes, offset) == 0x06054b50L && offset + 22 + u16(bytes, offset + 20) == bytes.size
        } ?: throw IllegalArgumentException("Incomplete macro package archive")
        require(u16(bytes, footer + 4) == 0 && u16(bytes, footer + 6) == 0) { "Split macro packages are unsupported" }
        val count = u16(bytes, footer + 10)
        require(count in 2..MAX_ENTRIES && u16(bytes, footer + 8) == count) { "Invalid macro package entry count" }
        val directorySize = u32(bytes, footer + 12)
        val directoryOffset = u32(bytes, footer + 16)
        require(directoryOffset + directorySize == footer.toLong()) { "Incomplete macro package directory" }
        var offset = directoryOffset.toInt()
        val result = LinkedHashMap<String, DirectoryEntry>()
        var totalImages = 0L
        var totalSources = 0L
        repeat(count) {
            require(offset >= 0 && offset.toLong() + 46 <= footer && u32(bytes, offset) == 0x02014b50L) {
                "Invalid macro package directory"
            }
            val flags = u16(bytes, offset + 8)
            val method = u16(bytes, offset + 10)
            require(flags and 1 == 0 && method in listOf(ZipEntry.STORED, ZipEntry.DEFLATED)) {
                "Unsupported macro package compression"
            }
            val nameLength = u16(bytes, offset + 28)
            val recordEnd = offset.toLong() + 46 + nameLength + u16(bytes, offset + 30) + u16(bytes, offset + 32)
            require(recordEnd <= footer && u16(bytes, offset + 34) == 0) { "Invalid macro package directory entry" }
            val name = decodeUtf8(bytes.copyOfRange(offset + 46, offset + 46 + nameLength))
            val limit = entryLimit(name)
            val size = u32(bytes, offset + 24)
            require(size <= limit && !result.containsKey(name)) { "Duplicate or oversized macro package entry" }
            if (IMAGE_PATH.matches(name)) {
                totalImages += size
                require(totalImages <= AdvancedMacroFormat.MAX_TOTAL_IMAGE_BYTES) { "Macro image assets are too large" }
            }
            if (name.endsWith(".py")) {
                totalSources += size
                require(totalSources <= PythonProjectSources.MAX_PROJECT_BYTES) { "The Python project is too large" }
            }
            val localOffset = u32(bytes, offset + 42)
            require(localOffset + 30 <= directoryOffset) { "Invalid macro package local entry" }
            val local = localOffset.toInt()
            require(u32(bytes, local) == 0x04034b50L && u16(bytes, local + 6) == flags && u16(bytes, local + 8) == method) {
                "Macro package directory does not match its entry"
            }
            val localNameLength = u16(bytes, local + 26)
            require(localOffset + 30 + localNameLength + u16(bytes, local + 28) <= directoryOffset) {
                "Invalid macro package local entry"
            }
            require(decodeUtf8(bytes.copyOfRange(local + 30, local + 30 + localNameLength)) == name) {
                "Macro package directory does not match its entry name"
            }
            result[name] = DirectoryEntry(size, u32(bytes, offset + 16), method)
            offset = recordEnd.toInt()
        }
        require(offset == footer && result.containsKey(AdvancedMacroFormat.MANIFEST_FILE) &&
            result.containsKey(AdvancedMacroFormat.SOURCE_FILE)) { "Incomplete macro package content" }
        return result
    }

    private fun entryLimit(name: String): Int = when {
        name == AdvancedMacroFormat.MANIFEST_FILE -> MAX_PACKAGE_METADATA_BYTES
        name == AdvancedMacroFormat.SOURCE_FILE -> AdvancedMacroFormat.MAX_SOURCE_BYTES
        IMAGE_PATH.matches(name) -> AdvancedMacroFormat.MAX_IMAGE_BYTES
        name.endsWith(".py") -> { PythonProjectSources.validatePath(name); AdvancedMacroFormat.MAX_SOURCE_BYTES }
        else -> throw IllegalArgumentException("Unexpected macro package path: $name")
    }

    private fun decodeUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        (0..3).fold(0L) { value, index -> value or ((bytes[offset + index].toLong() and 0xff) shl (8 * index)) }
}
