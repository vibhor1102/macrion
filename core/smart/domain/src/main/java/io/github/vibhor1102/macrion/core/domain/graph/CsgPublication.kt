/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * A durable reservation freezes one graph. The short-lived OS lock distinguishes a dead publisher
 * from a slow one. Never wait on it while holding a database transaction. Keep one descriptor per
 * process so another local close cannot drop a POSIX lock. Contenders fail instead of deadlocking.
 */
internal object CsgPublication {
    private val local = Mutex()

    suspend fun <T> exclusive(dir: File, block: suspend () -> T): T = withContext(Dispatchers.IO) {
        if (!local.tryLock()) throw CsgEditConflictException("CSG publication or image read in progress")
        try {
            RandomAccessFile(File(dir, "csg-publication.lock"), "rw").use { file ->
                val lock = file.channel.tryLock() ?: throw CsgEditConflictException("Another CSG publisher is active")
                try {
                    block()
                } finally {
                    lock.release()
                }
            }
        } finally {
            local.unlock()
        }
    }
}
