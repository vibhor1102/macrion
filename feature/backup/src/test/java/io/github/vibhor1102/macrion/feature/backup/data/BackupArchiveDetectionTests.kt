package io.github.vibhor1102.macrion.feature.backup.data

import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_MANIFEST_FILE_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.MalformedBackupArchiveException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupArchiveDetectionTests {

    @Test
    fun nativeZipIsDetected() {
        assertEquals(
            BackupArchiveFormat.MACRION_NATIVE,
            detectArchiveFormat(BackupZipFixtures.native),
        )
    }

    @Test
    fun streamsUnicodeJsonWithoutConsumingTheNextZipEntry() {
        val text = "猫🙂".repeat(8_192)
        val archive = BackupZipFixtures.zip(
            "12/12.json" to """{"version":23,"text":"$text"}""",
            "dumb-56/56.json" to """{"version":1}""",
        )
        val entries = mutableListOf<String>()

        val format = detectArchiveFormat(archive) { name, _, json ->
            entries += name
            if (name == "12/12.json") assertEquals(text, json?.get("text")?.jsonPrimitive?.content)
        }

        assertEquals(BackupArchiveFormat.KLICKR_COMPATIBLE, format)
        assertEquals(listOf("12/12.json", "dumb-56/56.json"), entries)
    }

    @Test(expected = MalformedBackupArchiveException::class)
    fun trailingJsonInAnEntryIsRejected() {
        detectArchiveFormat(BackupZipFixtures.zip("12/12.json" to """{"version":23} {}"""))
    }

    @Test
    fun aTruncatedZipEntryIsReportedAsMalformed() {
        val entryName = "12/12.json"
        val archive = BackupZipFixtures.zip(entryName to """{"version":23}""").readBytes()
        // The fixture has a 30-byte local header followed by the name and compressed data.
        val truncated = ByteArrayInputStream(archive, 0, 30 + entryName.length + 3)

        val error = assertThrows(MalformedBackupArchiveException::class.java) {
            detectArchiveFormat(truncated)
        }

        assertTrue(error.cause is EOFException)
    }

    @Test
    fun anInputReadFailureRemainsAnIoError() {
        val failure = IOException("Storage temporarily unavailable")
        val input = object : InputStream() {
            override fun read(): Int = throw failure
        }

        assertSame(failure, assertThrows(IOException::class.java) { detectArchiveFormat(input) })
    }

    @Test
    fun cancellationStopsReadingBeforeTheNextEntry() {
        val job = Job()
        val entries = mutableListOf<String>()

        assertThrows(CancellationException::class.java) {
            detectArchiveFormat(BackupZipFixtures.native, context = job) { name, _, _ ->
                entries += name
                job.cancel()
            }
        }

        assertEquals(listOf(MACRION_MANIFEST_FILE_NAME), entries)
    }

    @Test
    fun klickrCompatibleZipIsDetected() {
        assertEquals(
            BackupArchiveFormat.KLICKR_COMPATIBLE,
            detectArchiveFormat(BackupZipFixtures.klickrCompatible),
        )
    }

    @Test(expected = MalformedBackupArchiveException::class)
    fun mixedZipIsRejected() {
        detectArchiveFormat(BackupZipFixtures.mixed)
    }

    @Test(expected = MalformedBackupArchiveException::class)
    fun nativeZipWithoutManifestIsRejected() {
        detectArchiveFormat(BackupZipFixtures.nativeWithoutManifest)
    }

    @Test(expected = MalformedBackupArchiveException::class)
    fun nativeZipWithInvalidManifestIsRejected() {
        detectArchiveFormat(BackupZipFixtures.nativeWithInvalidManifest)
    }

    @Test(expected = MalformedBackupArchiveException::class)
    fun nativeFilenameWithLegacyScenarioJsonIsRejected() {
        detectArchiveFormat(BackupZipFixtures.nativeWithLegacyScenarioJson)
    }

    @Test(expected = MalformedBackupArchiveException::class)
    fun manifestWithoutScenariosIsRejected() {
        detectArchiveFormat(BackupZipFixtures.manifestOnly)
    }

    @Test(expected = MalformedBackupArchiveException::class)
    fun klickrFilenameWithNativeScenarioJsonIsRejected() {
        detectArchiveFormat(BackupZipFixtures.klickrFilenameWithNativeScenarioJson)
    }

    @Test(expected = MalformedBackupArchiveException::class)
    fun unrelatedZipIsRejected() {
        detectArchiveFormat(BackupZipFixtures.unrelated)
    }
}
