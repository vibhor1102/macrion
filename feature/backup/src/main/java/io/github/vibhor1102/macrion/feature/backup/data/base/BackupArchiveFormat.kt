package io.github.vibhor1102.macrion.feature.backup.data.base

internal enum class BackupArchiveFormat {
    MACRION_NATIVE,
    KLICKR_COMPATIBLE,
}

internal const val MACRION_MANIFEST_FILE_NAME = "macrion-manifest.macrion.json"
internal const val MACRION_FORMAT_NAME = "macrion"

internal enum class BackupEntryKind { MANIFEST, SMART_SCENARIO, SIMPLE_SCENARIO, CONDITION_IMAGE }

internal enum class BackupArchiveEntry(
    val format: BackupArchiveFormat,
    val kind: BackupEntryKind,
    private val pattern: Regex,
) {
    MANIFEST(
        BackupArchiveFormat.MACRION_NATIVE,
        BackupEntryKind.MANIFEST,
        Regex.fromLiteral(MACRION_MANIFEST_FILE_NAME),
    ),
    NATIVE_SMART(
        BackupArchiveFormat.MACRION_NATIVE,
        BackupEntryKind.SMART_SCENARIO,
        MACRION_SMART_SCENARIO_BACKUP_MATCH_REGEX.toRegex(),
    ),
    NATIVE_SIMPLE(
        BackupArchiveFormat.MACRION_NATIVE,
        BackupEntryKind.SIMPLE_SCENARIO,
        MACRION_DUMB_SCENARIO_BACKUP_MATCH_REGEX.toRegex(),
    ),
    NATIVE_IMAGE(
        BackupArchiveFormat.MACRION_NATIVE,
        BackupEntryKind.CONDITION_IMAGE,
        MACRION_CONDITION_BACKUP_MATCH_REGEX.toRegex(),
    ),
    NATIVE_RAW_IMAGE(
        BackupArchiveFormat.MACRION_NATIVE,
        BackupEntryKind.CONDITION_IMAGE,
        MACRION_RAW_CONDITION_BACKUP_MATCH_REGEX.toRegex(),
    ),
    KLICKR_SMART(
        BackupArchiveFormat.KLICKR_COMPATIBLE,
        BackupEntryKind.SMART_SCENARIO,
        SMART_SCENARIO_BACKUP_MATCH_REGEX.toRegex(),
    ),
    KLICKR_SIMPLE(
        BackupArchiveFormat.KLICKR_COMPATIBLE,
        BackupEntryKind.SIMPLE_SCENARIO,
        DUMB_SCENARIO_BACKUP_MATCH_REGEX.toRegex(),
    ),
    KLICKR_IMAGE(
        BackupArchiveFormat.KLICKR_COMPATIBLE,
        BackupEntryKind.CONDITION_IMAGE,
        CONDITION_BACKUP_MATCH_REGEX.toRegex(),
    ),
    KLICKR_RAW_IMAGE(
        BackupArchiveFormat.KLICKR_COMPATIBLE,
        BackupEntryKind.CONDITION_IMAGE,
        LEGACY_CONDITION_BACKUP_MATCH_REGEX.toRegex(),
    ),
    ;

    companion object {
        fun recognize(name: String): BackupArchiveEntry? = entries.firstOrNull { it.pattern.matches(name) }
    }
}

internal fun mergeDetectedFormat(
    current: BackupArchiveFormat?,
    detected: BackupArchiveFormat?,
): BackupArchiveFormat? {
    if (current != null && detected != null && current != detected) {
        throw MalformedBackupArchiveException()
    }
    return detected ?: current
}

internal class MalformedBackupArchiveException : IllegalArgumentException()

internal fun String.withMacrionSubExtension(): String {
    val extensionIndex = lastIndexOf('.')
    return if (extensionIndex > 0) {
        substring(0, extensionIndex) + ".macrion" + substring(extensionIndex)
    } else {
        "$this.macrion"
    }
}

internal fun String.withoutMacrionSubExtension(): String =
    replace(Regex("\\.macrion(?=\\.[^./]+$|$)"), "")
