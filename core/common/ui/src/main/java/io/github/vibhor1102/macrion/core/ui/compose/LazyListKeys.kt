/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.compose

import io.github.vibhor1102.macrion.core.base.identifier.Identifier

/** Compose saves list item state in a Bundle. Strings keep persisted and draft IDs distinct. */
fun Identifier.toLazyListKey(): String =
    if (isInDatabase()) "saved:$databaseId" else "draft:${requireNotNull(tempId)}"
