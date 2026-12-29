/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import android.os.Build
import android.system.Os
import android.system.OsConstants
import io.github.vibhor1102.macrion.core.bitmaps.CONDITION_FILE_EXTENSION
import io.github.vibhor1102.macrion.core.bitmaps.CONDITION_FILE_PREFIX
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** CSG and Room publish independent originals before committing graph references. */
internal class CompiledImageFiles(private val filesDir: File) {
    suspend fun isolate(complete: CompleteScenario, folderId: String): CompleteScenario = withContext(Dispatchers.IO) {
        val coroutine = currentCoroutineContext()
        isolateForMigration(complete, folderId) { coroutine.ensureActive() }
    }

    /** SQLiteOpenHelper runs its schema migration synchronously inside the schema transaction. */
    fun isolateForMigration(complete: CompleteScenario, folderId: String, checkActive: () -> Unit = {}): CompleteScenario {
        val sources = complete.imagePathsByCondition()
        if (sources.isEmpty()) return complete

        val root = File(filesDir, DIRECTORY)
        check(root.canonicalFile == File(filesDir.canonicalFile, DIRECTORY))
        if (!root.isDirectory && !root.mkdir() && !root.isDirectory) {
            throw IOException("Could not create CSG image directory")
        }
        val folder = File(root, folderId)
        if (!folder.mkdir()) throw IOException("Could not reserve CSG image directory")
        val mirrors = HashMap<String, String>()
        for (path in sources.values) {
            checkActive()
            if (path in mirrors) continue
            val source = checkedPng(path, isolated = false)
            val destination = File(folder, "${mirrors.size}$CONDITION_FILE_EXTENSION")
            copyDurably(source, destination, checkActive)
            mirrors[path] = destination.relativeTo(filesDir).invariantSeparatorsPath
        }
        syncDirectory(folder)
        syncDirectory(root)
        syncDirectory(filesDir)
        return complete.withImagePaths(sources.mapValues { mirrors.getValue(it.value) })
    }

    suspend fun forNewRoomScenario(complete: CompleteScenario, register: (String) -> Unit): CompleteScenario = withContext(Dispatchers.IO) {
        val sources = complete.imagePathsByCondition()
        val coroutine = currentCoroutineContext()
        val copies = HashMap<String, String>()
        for (path in sources.values) {
            currentCoroutineContext().ensureActive()
            if (path in copies) continue
            val source = checkedPng(path, isolated = true)
            val target = reserveRoomImage()
            register(target.name)
            copyDurably(source, target) { coroutine.ensureActive() }
            copies[path] = target.name
        }
        if (copies.isNotEmpty()) syncDirectory(filesDir)
        complete.withImagePaths(sources.mapValues { copies.getValue(it.value) })
    }

    /** Bind even images that the proposed edit would remove to the imported Room state. */
    fun anchor(fingerprint: String, complete: CompleteScenario, isolated: Boolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(fingerprint.toByteArray())
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        val seen = hashSetOf<String>()
        for ((_, path) in complete.imagePathsByCondition().toSortedMap()) {
            if (!seen.add(path)) continue
            val image = MessageDigest.getInstance("SHA-256")
            checkedPng(path, isolated).inputStream().use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    image.update(buffer, 0, count)
                }
            }
            digest.update(image.digest())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Current deltas cannot add or replace image assets. The Room reference for each surviving
     * condition therefore stays local to Room. Refuse to publish references to missing files.
     */
    suspend fun forExistingRoomScenario(
        desired: CompleteScenario,
        current: CompleteScenario,
    ): CompleteScenario = withContext(Dispatchers.IO) {
        val old = current.imagePathsByCondition()
        val paths = desired.imagePathsByCondition().mapValues { (id, mirror) ->
            val path = old[id] ?: throw CsgEditConflictException("Room image condition $id is missing")
            val source = checkedPng(mirror, isolated = true)
            val roomFile = checkedPng(path, isolated = false)
            if (!source.contentEquals(roomFile)) {
                throw CsgEditConflictException("Room image bytes changed for condition $id")
            }
            path
        }
        desired.withImagePaths(paths)
    }

    private fun File.contentEquals(other: File): Boolean {
        if (length() != other.length()) return false
        return inputStream().buffered().use { a ->
            other.inputStream().buffered().use { b ->
                val left = ByteArray(DEFAULT_BUFFER_SIZE)
                val right = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val n = readChunk(a, left)
                    if (n != readChunk(b, right) || !left.contentEquals(right)) return false
                    if (n < left.size) return true
                }
                @Suppress("UNREACHABLE_CODE")
                false
            }
        }
    }

    private fun readChunk(stream: java.io.InputStream, buffer: ByteArray): Int {
        var count = 0
        buffer.fill(0)
        while (count < buffer.size) {
            val read = stream.read(buffer, count, buffer.size - count)
            if (read < 0) break
            count += read
        }
        return count
    }

    private fun checkedPng(path: String, isolated: Boolean): File {
        val base = filesDir.canonicalFile
        val privateRoot = File(base, DIRECTORY)
        val file = File(base, path).canonicalFile
        val isPrivate = file.path.startsWith(privateRoot.path + File.separator)
        if (file != File(base, path) || !file.isFile || !file.path.startsWith(base.path + File.separator) ||
            isPrivate != isolated || !file.name.endsWith(CONDITION_FILE_EXTENSION)
        ) throw IOException("Missing or unsupported ${if (isolated) "CSG" else "Room"} image: $path")
        return file
    }

    private fun reserveRoomImage(): File {
        repeat(32) {
            val file = File(filesDir, "$CONDITION_FILE_PREFIX${Random.nextLong()}$CONDITION_FILE_EXTENSION")
            if (file.createNewFile()) return file
        }
        throw IOException("Could not reserve a fresh Room image file")
    }

    private fun copyDurably(source: File, target: File, checkActive: () -> Unit) {
        source.inputStream().use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    checkActive()
                    val size = input.read(buffer)
                    if (size < 0) break
                    output.write(buffer, 0, size)
                }
                output.fd.sync()
            }
        }
    }

    private fun syncDirectory(dir: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } else {
            val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        }
    }

    private fun CompleteScenario.imagePathsByCondition(): Map<Long, String> = buildMap {
        for (event in events) for (condition in event.conditions) {
            if (condition.type == ConditionType.ON_IMAGE_DETECTED) {
                put(condition.id, requireNotNull(condition.path) { "Image condition ${condition.id} has no path" })
            }
        }
    }

    private fun CompleteScenario.withImagePaths(paths: Map<Long, String>): CompleteScenario =
        copy(events = events.map { event ->
            event.copy(conditions = event.conditions.map { condition ->
                paths[condition.id]?.let { condition.copy(path = it) } ?: condition
            })
        })

    /** Delete only numbered originals from a directory reserved by this store. Never follow links. */
    fun sweepFolder(id: String, retained: Set<String>): Boolean {
        require(UUID.fromString(id).toString() == id)
        val root = File(filesDir.canonicalFile, DIRECTORY)
        val folder = File(root, id)
        check(root.canonicalFile == root && folder.canonicalFile == folder)
        if (!folder.exists()) return true
        val files = folder.listFiles() ?: throw IOException("Cannot list CSG images")
        for (file in files) {
            if (!file.isFile || file.canonicalFile != file || !file.name.matches(Regex("[0-9]+[.]png"))) continue
            val path = "$DIRECTORY/$id/${file.name}"
            if (path !in retained && !file.delete()) throw IOException("Cannot delete $path")
        }
        return folder.delete()
    }

    private companion object {
        const val DIRECTORY = "csg-assets"
    }
}
