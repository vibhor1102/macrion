/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.common.tutorial.navigation

import android.content.Context
import androidx.lifecycle.Lifecycle
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.Tip
import dagger.hilt.EntryPoints

/** Lets scenario overlays open tutorial screens without depending on their implementation. */
interface TutorialNavigator {

    fun startTutorialActivity(context: Context)

    fun showTipDialog(context: Context, lifecycle: Lifecycle, tip: Tip, onDismissed: (() -> Unit)? = null)

}

fun Context.getTutorialNavigator(): TutorialNavigator =
    EntryPoints
        .get(applicationContext, TutorialNavigationEntryPoint::class.java)
        .tutorialNavigator()
