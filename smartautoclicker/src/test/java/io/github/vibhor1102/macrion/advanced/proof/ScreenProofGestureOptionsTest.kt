/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Rect
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenProofGestureOptionsTest {
    private val bounds = Rect(10, 20, 100, 200)
    private val maximumDuration = 1_000L

    @Test
    fun `tap keeps the existing short default and a single coordinate`() {
        assertEquals(
            ScreenProofGestureOptions(10, 20, 10, 20, 80L, false),
            resolve("tap", tap()),
        )
    }

    @Test
    fun `swipe has distinct endpoints and its own default duration`() {
        assertEquals(
            ScreenProofGestureOptions(10, 20, 99, 199, 300L, true),
            resolve("swipe", swipe()),
        )
    }

    @Test
    fun `long press and swipe accept positive integral durations through the platform limit`() {
        assertEquals(500L, resolve("tap", tap().put("durationMs", 500)).durationMs)
        assertEquals(1L, resolve("swipe", swipe().put("durationMs", 1L)).durationMs)
        for ((operation, request) in listOf("tap" to tap(), "swipe" to swipe())) {
            assertEquals(
                maximumDuration,
                resolve(operation, request.put("durationMs", maximumDuration)).durationMs,
            )
            assertRejected(operation, request.put("durationMs", maximumDuration + 1))
        }
    }

    @Test
    fun `integral doubles preserve old tap coordinate compatibility`() {
        assertEquals(
            ScreenProofGestureOptions(10, 20, 10, 20, 80L, false),
            resolve("tap", JSONObject().put("x", 10.0).put("y", 20.0)),
        )
        assertEquals(
            ScreenProofGestureOptions(10, 20, 99, 199, 300L, true),
            resolve(
                "swipe",
                JSONObject().put("startX", 10.0).put("startY", 20L)
                    .put("endX", 99L).put("endY", 199.0),
            ),
        )
    }

    @Test
    fun `each coordinate is required and must be an integer number inside Int range`() {
        val invalidValues = listOf(JSONObject.NULL, true, "10", 10.5, Long.MAX_VALUE, 1e30)
        for ((operation, coordinates) in listOf(
            "tap" to listOf("x", "y"),
            "swipe" to listOf("startX", "startY", "endX", "endY"),
        )) {
            for (coordinate in coordinates) {
                assertRejected(operation, request(operation).apply { remove(coordinate) })
                for (invalidValue in invalidValues) {
                    assertRejected(operation, request(operation).put(coordinate, invalidValue))
                }
            }
        }
    }

    @Test
    fun `both swipe endpoints and taps obey exclusive right and bottom edges`() {
        for ((coordinate, invalidValue) in listOf("x" to 9, "y" to 19, "x" to 100, "y" to 200)) {
            assertRejected("tap", tap().put(coordinate, invalidValue))
        }
        for ((coordinate, invalidValue) in listOf(
            "startX" to 9, "startY" to 19, "startX" to 100, "startY" to 200,
            "endX" to 9, "endY" to 19, "endX" to 100, "endY" to 200,
        )) {
            assertRejected("swipe", swipe().put(coordinate, invalidValue))
        }
    }

    @Test
    fun `coincident swipe endpoints are rejected rather than interpreted as a tap`() {
        assertRejected("swipe", swipe().put("endX", 10).put("endY", 20))
    }

    @Test
    fun `gesture requests reject unknown keys and another operations coordinate schema`() {
        assertRejected("tap", tap().put("extra", true))
        assertRejected("swipe", swipe().put("extra", true))
        assertRejected("tap", tap().put("startX", 10))
        assertRejected("swipe", swipe().put("x", 10))
        assertRejected("tap", swipe())
        assertRejected("swipe", tap())
        assertRejected("drag", swipe())
    }

    @Test
    fun `duration does not coerce null boolean text or floating point numbers`() {
        for (invalidDuration in listOf(JSONObject.NULL, true, "300", 300.0, 300.5, 0, -1, Long.MAX_VALUE)) {
            for (operation in listOf("tap", "swipe")) {
                assertRejected(operation, request(operation).put("durationMs", invalidDuration))
            }
        }
    }

    @Test
    fun `raw JSON decimal and exponent durations stay invalid even when mathematically integral`() {
        for (duration in listOf("300.0", "3e2", "300.5")) {
            assertRejected("tap", JSONObject("{\"x\":10,\"y\":20,\"durationMs\":$duration}"))
            assertRejected(
                "swipe",
                JSONObject("{\"startX\":10,\"startY\":20,\"endX\":99,\"endY\":199,\"durationMs\":$duration}"),
            )
        }
    }

    private fun tap() = JSONObject().put("x", 10).put("y", 20)

    private fun swipe() = JSONObject().put("startX", 10).put("startY", 20).put("endX", 99).put("endY", 199)

    private fun request(operation: String) = if (operation == "tap") tap() else swipe()

    private fun resolve(operation: String, request: JSONObject) =
        resolveScreenProofGestureOptions(operation, request, bounds, maximumDuration)

    private fun assertRejected(operation: String, request: JSONObject) {
        assertThrows(IllegalArgumentException::class.java) { resolve(operation, request) }
    }
}
