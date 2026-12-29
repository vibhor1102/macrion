package io.github.vibhor1102.macrion.feature.backup.data.cas

import io.github.vibhor1102.macrion.core.bitmaps.CONDITION_FILE_PREFIX
import io.github.vibhor1102.macrion.feature.backup.data.BackupExportPlan
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.smart.exportedConditionImagePaths
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.CoroutineContext

/** Opt-in policy controlling whether native exports use CAS container v2 or legacy v1. */
internal enum class CasExportPolicy {
    /** Default: always emit legacy container v1 for maximum compatibility and zero SHA-256 overhead. */
    LEGACY_V1_DEFAULT,
    /** Use CAS v2 only when sharing is high enough to outweigh non-CAS hashing, or assets are already CAS. */
    AUTO_WHEN_SHARED,
    /** Explicitly force CAS container v2 for native exports (never used for Klick'r-compatible exports). */
    FORCE_CAS_V2,
}

/**
 * Decides whether to export [plan] as CAS container v2.
 *
 * Benchmark note: on small, mostly-distinct libraries stored as legacy non-CAS files, SHA-256
 * pre-hashing + copying is slower than v1 CRC32 (23.8ms -> 58.0ms on 30 unique 256x256 PNGs).
 * [CasExportPolicy.AUTO_WHEN_SHARED] avoids that regression by preferring v1 unless assets are
 * already content-addressed locally or repeated path references exceed the configured thresholds.
 */
internal fun shouldUseCasV2Export(
    plan: BackupExportPlan,
    policy: CasExportPolicy = CasExportPolicy.LEGACY_V1_DEFAULT,
    minDuplicateRefs: Int = 4,
    minShareRatio: Double = 0.25,
): Boolean {
    if (plan.format != BackupArchiveFormat.MACRION_NATIVE) return false
    return when (policy) {
        CasExportPolicy.LEGACY_V1_DEFAULT -> false
        CasExportPolicy.FORCE_CAS_V2 -> true
        CasExportPolicy.AUTO_WHEN_SHARED -> {
            var totalRefs = 0
            val uniquePaths = mutableSetOf<String>()
            var allCanonicalCas = true
            for (scenario in plan.smartScenarios) {
                for (path in scenario.exportedConditionImagePaths()) {
                    totalRefs++
                    uniquePaths.add(path)
                    if (allCanonicalCas && extractCasDigestFromLocalName(path) == null) {
                        allCanonicalCas = false
                    }
                }
            }
            if (totalRefs == 0) return false
            if (allCanonicalCas) return true
            val duplicateRefs = totalRefs - uniquePaths.size
            duplicateRefs >= minDuplicateRefs && (duplicateRefs.toDouble() / totalRefs) >= minShareRatio
        }
    }
}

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
