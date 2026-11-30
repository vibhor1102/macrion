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
package com.buzbuz.gradle.convention.plugins

import com.android.build.api.dsl.CommonExtension
import com.buzbuz.gradle.convention.extensions.androidApp
import com.buzbuz.gradle.convention.extensions.androidLib
import com.buzbuz.gradle.convention.model.MacrionDimension
import com.buzbuz.gradle.convention.model.MacrionFlavour
import org.gradle.api.Plugin
import org.gradle.api.Project

class FlavourConventionPlugin : Plugin<Project> {

    override fun apply(target: Project) = with(target) {
        androidApp { configureMacrionFlavours() }
        androidLib { configureMacrionFlavours() }
    }

    private fun CommonExtension.configureMacrionFlavours() {
        flavorDimensions.clear()
        flavorDimensions.addAll(MacrionDimension.entries.map { it.flavourDimensionName })

        MacrionFlavour.entries.forEach { flavour ->
            productFlavors.create(flavour.flavourName).dimension = flavour.dimension.flavourDimensionName
        }
    }
}
