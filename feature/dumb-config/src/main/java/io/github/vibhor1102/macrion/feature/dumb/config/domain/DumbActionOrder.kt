/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.dumb.config.domain

import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction

internal fun DumbAction.withPriority(priority: Int): DumbAction =
    when (this) {
        is DumbAction.DumbClick -> copy(priority = priority)
        is DumbAction.DumbPause -> copy(priority = priority)
        is DumbAction.DumbSwipe -> copy(priority = priority)
        is DumbAction.DumbSplitAction -> copy(priority = priority)
    }
