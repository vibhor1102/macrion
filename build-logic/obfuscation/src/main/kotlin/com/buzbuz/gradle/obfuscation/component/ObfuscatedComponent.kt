/*
 * Copyright (C) 2025 Kevin Buzeau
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
package com.buzbuz.gradle.obfuscation.component

import com.buzbuz.gradle.obfuscation.extensions.ObfuscatedComponentNamedObject
import com.buzbuz.gradle.obfuscation.getExtraActualApplicationId
import com.buzbuz.gradle.obfuscation.getExtraOriginalApplicationId
import com.buzbuz.gradle.obfuscation.nextString
import org.gradle.api.Project
import org.gradle.kotlin.dsl.support.uppercaseFirstChar
import kotlin.random.Random


internal data class ObfuscatedComponent(
    val originalComponentName: String,
    val originalFlattenComponentName: String,
    val randomizedFlattenComponentName: String,
    val manifestPlaceholderKey: String,
    val manifestPlaceholderValue: String,
)

internal fun ObfuscatedComponentNamedObject.toDomain(target: Project, random: Random): ObfuscatedComponent {
    val originalAppId = target.getExtraOriginalApplicationId()
    val originalRelativeClassName = name.removePrefix(originalAppId)
    val originalClassName = name.substringAfterLast('.')
    val randomizedAppId = target.getExtraActualApplicationId()
    val randomizedClassName = random.nextString(10).uppercaseFirstChar()
    return ObfuscatedComponent(
        originalComponentName = name,
        originalFlattenComponentName = "$originalAppId/$originalRelativeClassName",
        randomizedFlattenComponentName = "$randomizedAppId/.$randomizedClassName",
        manifestPlaceholderKey = originalClassName.replaceFirstChar { it.lowercase() },
        manifestPlaceholderValue = "$randomizedAppId.$randomizedClassName",
    )
}
