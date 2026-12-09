/*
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
package io.github.vibhor1102.macrion.core.advanced.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.vibhor1102.macrion.core.advanced.runtime.ChaquopyPythonRuntime
import io.github.vibhor1102.macrion.core.advanced.runtime.PythonRuntime
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal abstract class AdvancedModule {

    @Binds
    @Singleton
    abstract fun bindPythonRuntime(impl: ChaquopyPythonRuntime): PythonRuntime
}
