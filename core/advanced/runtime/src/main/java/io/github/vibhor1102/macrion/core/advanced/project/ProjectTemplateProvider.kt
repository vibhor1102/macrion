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
package io.github.vibhor1102.macrion.core.advanced.project

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedTemplateProvider
import java.io.File

/**
 * Resolves project-relative image templates cleanly inside [projectDir].
 * Rejects malformed, absolute, or escaping paths and decodes valid raster assets via [BitmapFactory].
 */
class ProjectTemplateProvider(
    private val projectDir: File,
) : AdvancedTemplateProvider {

    override fun loadTemplate(name: String): Bitmap? {
        val candidatePaths = candidateRelativePaths(name) ?: return null
        for (relativePath in candidatePaths) {
            val file = try {
                AdvancedProjectPaths.resolveProjectFile(projectDir, relativePath, mustExist = true)
            } catch (_: IllegalArgumentException) {
                continue
            } catch (error: Exception) {
                Log.w(TAG, "Template lookup failed for '$relativePath'", error)
                return null
            }

            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, options)
            if (decoded != null) return decoded
        }
        return null
    }

    private fun candidateRelativePaths(rawName: String): List<String>? {
        val normalized = try {
            AdvancedProjectPaths.validateRelativePath(rawName)
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "Rejected invalid template path '$rawName': ${error.message}")
            return null
        }

        val lastSegment = normalized.substringAfterLast('/')
        if ('.' in lastSegment) {
            return listOf(normalized)
        }

        return buildList {
            for (ext in IMAGE_EXTENSIONS) {
                add("$normalized.$ext")
            }
            if (!normalized.startsWith("$DEFAULT_TEMPLATES_DIR/")) {
                for (ext in IMAGE_EXTENSIONS) {
                    add("$DEFAULT_TEMPLATES_DIR/$normalized.$ext")
                }
            }
        }
    }

    private companion object {
        const val TAG = "ProjectTemplateProvider"
        const val DEFAULT_TEMPLATES_DIR = "templates"
        val IMAGE_EXTENSIONS = listOf("png", "webp", "jpg", "jpeg")
    }
}
