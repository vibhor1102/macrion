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
package io.github.vibhor1102.macrion.core.advanced

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class ChaquopyBuildAssetsTest {

    @Test
    fun chaquopyBuildJsonHasSortedDeterministicKeysAndExpectedMetadata() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rawJson = context.assets.open("chaquopy/build.json").bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }

        val parsed = JSONObject(rawJson)
        val topKeys = parsed.keys().asSequence().toList()
        assertEquals(listOf("assets", "extract_packages", "python_version"), topKeys)
        assertEquals("3.11", parsed.getString("python_version"))
        assertEquals(0, parsed.getJSONArray("extract_packages").length())

        val assetsJson = parsed.getJSONObject("assets")
        val assetKeys = assetsJson.keys().asSequence().toList()
        assertEquals(assetKeys.sorted(), assetKeys)
        assertTrue(assetKeys.contains("app.imy"))
        assertTrue(assetKeys.contains("bootstrap.imy"))
        assertTrue(assetKeys.contains("cacert.pem"))
        assertTrue(assetKeys.contains("stdlib-common.imy"))

        val rawAssetKeys = Regex("""^\s{8}"([^"]+)":\s""", RegexOption.MULTILINE)
            .findAll(rawJson)
            .map { it.groupValues[1] }
            .toList()
        assertEquals(assetKeys, rawAssetKeys)
        assertEquals(rawAssetKeys.sorted(), rawAssetKeys)
    }
}
