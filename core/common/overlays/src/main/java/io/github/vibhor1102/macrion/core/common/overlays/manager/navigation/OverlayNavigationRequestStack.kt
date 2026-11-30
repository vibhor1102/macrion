/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.common.overlays.manager.navigation

import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl
import io.github.vibhor1102.macrion.core.common.overlays.manager.LifoStack
import java.io.PrintWriter

internal class OverlayNavigationRequestStack : LifoStack<OverlayNavigationRequest>(), Dumpable {

    override fun push(element: OverlayNavigationRequest) {
        when (element) {
            is OverlayNavigationRequest.NavigateUp -> pushNavigateUp(element)
            is OverlayNavigationRequest.NavigateTo,
            is OverlayNavigationRequest.BackFrom -> if (!contains(element)) super.push(element)
        }
    }

    private fun pushNavigateUp(request: OverlayNavigationRequest.NavigateUp) {
        when {
            isNotEmpty() && top is OverlayNavigationRequest.NavigateTo -> pop()
            else -> super.push(request)
        }
    }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        val contentPrefix = prefix.addDumpTabulationLvl()

        writer.apply {
            append(prefix).append("- Navigation Request Stack:")
            if (isEmpty()) {
                append(" empty").println()
                return
            }
            println()

            forEach { request -> append(contentPrefix).println(request) }
        }
    }
}