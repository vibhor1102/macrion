/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.list.model

internal data class ScenarioDeletion(
    val id: Long,
    val isSmart: Boolean,
    val name: String,
    val status: Status = Status.Ready,
) {
    enum class Status { Ready, Deleting, Failed, Deleted }
}
