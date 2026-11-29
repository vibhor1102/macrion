/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Orders condition file publication and deletion with the Room writes that change their references. */
@Singleton
class ConditionImageWrites @Inject constructor() {
    private val mutex = Mutex()
    private val retentionLock = Any()
    private val readersByPath = mutableMapOf<String, Int>()
    private val deferredDeletions = mutableSetOf<String>()

    // Acquire this before starting a Room write transaction. Hold it until any related file work is done.
    suspend fun <T> withLock(action: suspend () -> T): T = mutex.withLock { action() }

    /** Hold the images from a snapshot before any writer can remove its saved references. */
    suspend fun <T> retainForRead(paths: (T) -> Iterable<String>, read: suspend () -> T): Retained<T> = withLock {
        val snapshot = read()
        val imagePaths = paths(snapshot).toSet()
        currentCoroutineContext().ensureActive()
        synchronized(retentionLock) {
            imagePaths.forEach { path -> readersByPath[path] = (readersByPath[path] ?: 0) + 1 }
        }
        Retained(snapshot) { releasePaths(imagePaths) }
    }

    /** Defer retained paths and return the ones that can be deleted now. Call under the write lock. */
    internal fun deferDeletionOfRetainedPaths(paths: List<String>): List<String> = synchronized(retentionLock) {
        paths.filterNot { path ->
            readersByPath.containsKey(path).also { retained -> if (retained) deferredDeletions.add(path) }
        }
    }

    private fun releasePaths(paths: Set<String>): List<String> = synchronized(retentionLock) {
        paths.filter { path ->
            val remaining = readersByPath.getValue(path) - 1
            if (remaining == 0) {
                readersByPath.remove(path)
                deferredDeletions.remove(path)
            } else {
                readersByPath[path] = remaining
                false
            }
        }
    }

    class Retained<T> internal constructor(val value: T, release: () -> List<String>) {
        private var releaseAction: (() -> List<String>)? = release

        /** Return deferred candidates for a fresh check of saved references and live readers. */
        @Synchronized fun release(): List<String> = releaseAction?.let { action ->
            releaseAction = null
            action()
        }.orEmpty()
    }
}
