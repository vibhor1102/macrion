/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Broadcasts enter this queue on the main thread in delivery order. Keep verification and
 * admission together, but release the queue before scenario loading or waiting for an Activity.
 */
@Singleton
internal class LocalePluginCommandAdmission @Inject constructor() {
    private val queue = Mutex()

    suspend fun <T> inArrivalOrder(admit: suspend () -> T): T = queue.withLock { admit() }
}
