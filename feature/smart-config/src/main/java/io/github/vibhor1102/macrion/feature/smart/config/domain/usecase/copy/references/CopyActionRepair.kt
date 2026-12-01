/*
 * Copyright (C) 2026 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.references

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.event.Event

/** Find the item in the current draft, since the picker may hold an earlier version of it. */
internal fun Event.updateCopiedAction(actionId: Identifier, update: (Action) -> Action): Event {
    val index = actions.indexOfFirst { it.id == actionId }
    if (index < 0) return this

    val current = actions[index]
    val updated = update(current)
    if (updated == current) return this
    return copyBase(actions = actions.toMutableList().apply { set(index, updated) })
}
