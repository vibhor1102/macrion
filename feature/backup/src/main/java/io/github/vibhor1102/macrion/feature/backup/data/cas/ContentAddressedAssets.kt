package io.github.vibhor1102.macrion.feature.backup.data.cas

import io.github.vibhor1102.macrion.core.bitmaps.CONDITION_FILE_PREFIX
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.CoroutineContext

internal const val CAS_CONTAINER_VERSION = 2
internal const val CAS_ARCHIVE_ASSETS_DIR = "assets/"
internal const val CAS_LOCAL_PREFIX = "${CONDITION_FILE_PREFIX}sha256_"
internal const val CAS_ARCHIVE_PREFIX = "${CAS_ARCHIVE_ASSETS_DIR}sha256_"

private val HEX_CHARS = "0123456789abcdef".toCharArray()
private val SHA256_REGEX = Regex("[0-9a-f]{64}")

internal val macrionCasAssetArchiveRegex =
    Regex("""^assets/sha256_([0-9a-f]{64})\.macrion\.png$""")

internal val macrionCasLocalFilenameRegex =
    Regex("""^Condition_sha256_([0-9a-f]{64})\.png$""")

/** Quota bounds enforced during single-pass import streaming to prevent zip-bomb exhaustion. */
internal data class BackupImportQuota(
    val maxEntries: Int = 10_000,
    val maxTotalExtractedBytes: Long = 512L * 1024L * 1024L,
    val maxSingleEntryBytes: Long = 64L * 1024L * 1024L,
)

internal class BackupQuotaExceededException(message: String) : IOException(message)

internal fun casLocalFileName(sha256Hex: String, extension: String = "png"): String {
    require(SHA256_REGEX.matches(sha256Hex)) { "Invalid SHA-256 digest: $sha256Hex" }
    val ext = extension.lowercase(Locale.ROOT)
    val suffix = if (ext.isEmpty()) "" else ".$ext"
    return "$CAS_LOCAL_PREFIX$sha256Hex$suffix"
}

internal fun casArchiveAssetPath(sha256Hex: String): String {
    require(SHA256_REGEX.matches(sha256Hex)) { "Invalid SHA-256 digest: $sha256Hex" }
    return "$CAS_ARCHIVE_PREFIX$sha256Hex.macrion.png"
}

internal fun extractCasDigestFromArchivePath(archiveName: String): String? =
    macrionCasAssetArchiveRegex.matchEntire(archiveName)?.groupValues?.get(1)

internal fun extractCasDigestFromLocalName(localName: String): String? =
    macrionCasLocalFilenameRegex.matchEntire(localName)?.groupValues?.get(1)

internal fun ByteArray.toLowerHex(): String {
    val chars = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        chars[i * 2] = HEX_CHARS[v ushr 4]
        chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(chars)
}

internal data class StreamDigestResult(
    val sha256Hex: String,
    val bytesCopied: Long,
)

/**
 * Copies [input] to [output] in a single streaming pass while computing SHA-256 and enforcing
 * per-entry and cumulative byte quotas.
 */
internal fun copyAndDigestWithQuota(
    input: InputStream,
    output: OutputStream,
    entryName: String,
    quota: BackupImportQuota,
    alreadyExtractedBytes: Long,
    context: CoroutineContext,
    buffer: ByteArray = ByteArray(64 * 1024),
): StreamDigestResult {
    val digest = MessageDigest.getInstance("SHA-256")
    var entryBytes = 0L
    while (true) {
        context.ensureActive()
        val read = input.read(buffer)
        if (read == -1) break
        entryBytes += read
        if (entryBytes > quota.maxSingleEntryBytes) {
            throw BackupQuotaExceededException(
                "Entry '$entryName' exceeds single-entry quota (${quota.maxSingleEntryBytes} bytes)",
            )
        }
        val total = alreadyExtractedBytes + entryBytes
        if (total > quota.maxTotalExtractedBytes) {
            throw BackupQuotaExceededException(
                "Archive exceeds total extracted quota (${quota.maxTotalExtractedBytes} bytes)",
            )
        }
        digest.update(buffer, 0, read)
        output.write(buffer, 0, read)
    }
    return StreamDigestResult(digest.digest().toLowerHex(), entryBytes)
}

internal fun sha256File(file: File, context: CoroutineContext): StreamDigestResult {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    file.inputStream().use { input ->
        while (true) {
            context.ensureActive()
            val read = input.read(buffer)
            if (read == -1) break
            digest.update(buffer, 0, read)
            total += read
        }
    }
    return StreamDigestResult(digest.digest().toLowerHex(), total)
}

/** Moves [source] onto [target], falling back to a streaming copy if across filesystems. */
internal fun moveOrCopyFile(source: File, target: File) {
    if (source.renameTo(target)) return
    source.inputStream().use { input ->
        target.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
    }
}
