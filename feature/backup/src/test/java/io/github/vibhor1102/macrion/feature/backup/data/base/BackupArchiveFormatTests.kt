package io.github.vibhor1102.macrion.feature.backup.data.base

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackupArchiveFormatTests {

    @Test
    fun nativeEntriesAreDetected() {
        assertEquals(BackupArchiveEntry.MANIFEST, BackupArchiveEntry.recognize(MACRION_MANIFEST_FILE_NAME))
        assertEquals(BackupArchiveEntry.NATIVE_SMART, BackupArchiveEntry.recognize("12/12.macrion.json"))
        assertEquals(BackupArchiveEntry.NATIVE_IMAGE, BackupArchiveEntry.recognize("12/Condition_-34.macrion.png"))
        assertEquals(BackupArchiveEntry.NATIVE_SIMPLE, BackupArchiveEntry.recognize("dumb-56/56.macrion.json"))
    }

    @Test
    fun klickrEntriesAreDetected() {
        assertEquals(BackupArchiveEntry.KLICKR_SMART, BackupArchiveEntry.recognize("12/12.json"))
        assertEquals(BackupArchiveEntry.KLICKR_IMAGE, BackupArchiveEntry.recognize("12/Condition_-34.png"))
        assertEquals(BackupArchiveEntry.KLICKR_RAW_IMAGE, BackupArchiveEntry.recognize("12/Condition_-34"))
        assertEquals(BackupArchiveEntry.KLICKR_SIMPLE, BackupArchiveEntry.recognize("dumb-56/56.json"))
    }

    @Test
    fun unrelatedEntriesAreIgnored() {
        assertNull(BackupArchiveEntry.recognize("notes.txt"))
        assertNull(BackupArchiveEntry.recognize("12/12xjson"))
        assertNull(BackupArchiveEntry.recognize("dumb-56/56.macrionxjson"))
        assertNull(BackupArchiveEntry.recognize("12/Condition_-34xpng"))
        assertNull(BackupArchiveEntry.recognize("12/Condition_-34.macrionxpng"))
    }

    @Test(expected = MalformedBackupArchiveException::class)
    fun mixedFormatsAreRejected() {
        mergeDetectedFormat(
            BackupArchiveFormat.MACRION_NATIVE,
            BackupArchiveFormat.KLICKR_COMPATIBLE,
        )
    }

    @Test
    fun macrionSubExtensionRoundTrips() {
        assertEquals(
            "Condition_-34.png",
            "Condition_-34.png".withMacrionSubExtension().withoutMacrionSubExtension(),
        )
    }
}
