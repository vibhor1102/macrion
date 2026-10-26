/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Exercises the real Java response table without initializing Chaquopy. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PythonWorkerCapabilitiesTest {
    private lateinit var worker: ExecutorService
    private val bridges = mutableListOf<PythonWorkerCapabilities>()

    @Before
    fun setUp() {
        worker = Executors.newSingleThreadExecutor()
    }

    @After
    fun tearDown() {
        bridges.forEach(::close)
        worker.shutdownNow()
        assertTrue("Capability test thread did not finish", worker.awaitTermination(3, TimeUnit.SECONDS))
    }

    @Test
    fun `recorded gestures use the real capability transport`() {
        val bridge = bridge()
        val id = offMain { bridge.submit("gesture", "{\"strokes\":[]}") }
        complete(bridge, id, "ok", "{\"completed\":true}")
        assertEquals("ok", JSONObject(offMain { bridge.poll(id, 0) }!!).getString("status"))
    }

    @Test
    fun `number detection crosses the worker boundary with numeric zero intact`() {
        val submitted = ConcurrentLinkedQueue<Triple<Long, String, String>>()
        val bridge = bridge(submitRequest = { id, operation, payload -> submitted.add(Triple(id, operation, payload)) })
        val payload = "{\"target\":\"balance\"}"
        val id = offMain { bridge.submit("detect_number", payload) }
        assertEquals(listOf(Triple(id, "detect_number", payload)), submitted.toList())

        val result = "{\"match\":{\"x\":12,\"y\":34,\"frameWidth\":100,\"frameHeight\":200,\"number\":0,\"confidence\":90}}"
        complete(bridge, id, "ok", result)
        val reply = JSONObject(offMain { bridge.poll(id, 0) }!!)
        assertEquals("ok", reply.getString("status"))
        assertEquals(result, reply.getString("message"))
        offMain { bridge.forget(id) }
    }

    @Test
    fun `retained frame operations cross the worker boundary with exact ownership and pixel values`() {
        val submitted = ConcurrentLinkedQueue<Triple<Long, String, String>>()
        val bridge = bridge(submitRequest = { id, operation, payload -> submitted.add(Triple(id, operation, payload)) })
        val frame = "1".repeat(32)
        val operations = listOf(
            Triple("screen_info", "{}", "{\"width\":100,\"height\":200}"),
            Triple("screen_details", "{}", "{\"width\":100,\"height\":200,\"rotation\":90,\"densityDpi\":420,\"cutoutInsets\":null}"),
            Triple("screen_pixels", "{\"points\":[[12,34],[0,0]]}", "{\"width\":100,\"height\":200,\"colors\":[16711680,0]}"),
            Triple("capture_frame", "{\"frame\":\"$frame\"}", "{\"frame\":\"$frame\",\"width\":100,\"height\":200}"),
            Triple("capture_template", "{\"frame\":\"$frame\",\"target\":\"opponent\"}", "{\"target\":\"opponent\",\"width\":100,\"height\":200,\"frameWidth\":100,\"frameHeight\":200,\"captureGeneration\":1,\"capturedNames\":[\"opponent\"]}"),
            Triple("clear_template", "{\"target\":\"opponent\"}", "{\"cleared\":true,\"captureGeneration\":2,\"capturedNames\":[]}"),
            Triple("template_catalog", "{}", "{\"captureGeneration\":2,\"capturedNames\":[]}"),
            Triple("toast", "{\"message\":\"Battle complete\"}", "{\"completed\":true}"),
            Triple("frame_pixels", "{\"frame\":\"$frame\",\"points\":[[12,34]]}", "{\"colors\":[16711680]}"),
            Triple("template_size", "{\"frame\":\"$frame\",\"target\":\"button\",\"scale\":1.0}", "{\"width\":10,\"height\":8,\"frameWidth\":100,\"frameHeight\":200}"),
            Triple("timed_swipe", "{\"paths\":[[{\"x\":10,\"y\":20,\"holdMs\":80,\"speed\":20},{\"x\":30,\"y\":40,\"holdMs\":70,\"speed\":20}]]}", "{\"completed\":true}"),
            Triple("find_images", "{\"frame\":\"$frame\",\"target\":\"button\",\"similarity\":0.8}", "{\"width\":100,\"height\":200,\"matches\":[]}"),
            Triple("release_frame", "{\"frame\":\"$frame\"}", "{\"released\":true}"),
        )
        operations.forEach { (operation, payload, result) ->
            val id = offMain { bridge.submit(operation, payload) }
            assertEquals(Triple(id, operation, payload), submitted.last())
            complete(bridge, id, "ok", result)
            val reply = JSONObject(offMain { bridge.poll(id, 0) }!!)
            assertEquals("ok", reply.getString("status"))
            assertEquals(result, reply.getString("message"))
            offMain { bridge.forget(id) }
        }
    }

    @Test
    fun `all device action payloads cross the actual worker boundary and return their outcomes`() {
        val submitted = ConcurrentLinkedQueue<Triple<Long, String, String>>()
        val bridge = bridge(submitRequest = { id, operation, payload -> submitted.add(Triple(id, operation, payload)) })
        val payloads = linkedMapOf(
            "write_text" to "{\"text\":\"Hello\",\"validate\":true}",
            "system_action" to "{\"action\":\"back\"}",
            "external_action" to "{\"name\":\"Collect\"}",
            "notify" to "{\"title\":\"Done\",\"message\":\"Complete\",\"importance\":3}",
            "play_sound" to "{\"uri\":\"content://settings/system/notification_sound\"}",
            "capture_screenshot" to "{\"folder_uri\":null,\"folder_name\":null}",
            "send_intent" to "{\"action\":\"example.ACTION\",\"broadcast\":true,\"extras\":{\"round\":3}}",
            "clipboard_copy" to "{\"text\":\"Report\"}",
            "clipboard_clear" to "{}",
            "clipboard_paste" to "{\"text\":null}",
        )
        assertEquals(payloads.keys, AdvancedDeviceActions.operations)
        payloads.forEach { (operation, payload) ->
            val id = offMain { bridge.submit(operation, payload) }
            assertEquals(Triple(id, operation, payload), submitted.last())
            val result = "{\"completed\":${operation != "capture_screenshot"}}"
            complete(bridge, id, "ok", result)
            val reply = JSONObject(offMain { bridge.poll(id, 0) }!!)
            assertEquals("ok", reply.getString("status"))
            assertEquals(result, reply.getString("message"))
            offMain { bridge.forget(id) }
        }
        assertEquals(payloads.toList(), submitted.map { it.second to it.third })
    }

    @Test
    fun `replies belong to their request IDs and the first terminal reply wins`() {
        val bridge = bridge()
        val first = offMain { bridge.submit("detect_image", "{\"target\":\"ready\"}") }
        val second = offMain { bridge.submit("tap", "{\"x\":12,\"y\":34}") }

        complete(bridge, second, "ok", "{\"completed\":true}")
        assertNull(offMain { bridge.poll(first, 0) })
        val secondResult = JSONObject(offMain { bridge.poll(second, 0) }!!)
        assertEquals("ok", secondResult.getString("status"))
        assertEquals("{\"completed\":true}", secondResult.getString("message"))

        complete(bridge, first, "error", "capture revoked")
        complete(bridge, first, "ok", "{\"match\":null}")
        val firstResult = JSONObject(offMain { bridge.poll(first, 0) }!!)
        assertEquals("error", firstResult.getString("status"))
        assertEquals("capture revoked", firstResult.getString("message"))
    }

    @Test
    fun `cancelling sends once and keeps the request pending until the host acknowledges drain`() {
        val cancellations = ConcurrentLinkedQueue<Long>()
        val bridge = bridge(cancelRequest = { cancellations.add(it) })
        val id = offMain { bridge.submit("tap", "{}") }

        offMain {
            bridge.cancel(id)
            bridge.cancel(id)
        }
        assertEquals(listOf(id), cancellations.toList())
        assertNull("Request cancellation is not the Android terminal callback", offMain { bridge.poll(id, 0) })

        val waiting = worker.submit(Callable { bridge.poll(id, 2_000) })
        complete(bridge, id, "cancelled", "Android gesture callback finished")
        val reply = JSONObject(waiting.get(3, TimeUnit.SECONDS)!!)
        assertEquals("cancelled", reply.getString("status"))
        offMain { bridge.cancel(id) }
        assertEquals(listOf(id), cancellations.toList())
    }

    @Test
    fun `forgotten replies and old run replies cannot populate a new run table`() {
        val old = bridge()
        val oldId = offMain { old.submit("detect_image", "{}") }
        offMain { old.forget(oldId) }
        complete(old, oldId, "ok", "{\"match\":null}")
        offMain {
            assertThrows(IllegalArgumentException::class.java) { old.poll(oldId, 0) }
        }

        val fresh = bridge()
        val freshId = offMain { fresh.submit("detect_image", "{}") }
        assertEquals("Each run owns a separate request ID table", oldId, freshId)
        complete(old, oldId, "error", "stale old capture")
        assertNull(offMain { fresh.poll(freshId, 0) })
        complete(fresh, freshId, "ok", "{\"match\":null}")
        assertEquals("ok", JSONObject(offMain { fresh.poll(freshId, 0) }!!).getString("status"))
    }

    @Test
    fun `closing wakes pending calls and rejects future submissions without altering completed replies`() {
        val submitted = ConcurrentLinkedQueue<Long>()
        val bridge = bridge(submitRequest = { id, _, _ -> submitted.add(id) })
        val completedId = offMain { bridge.submit("detect_image", "{}") }
        val pendingId = offMain { bridge.submit("tap", "{}") }
        complete(bridge, completedId, "ok", "{\"match\":null}")
        val waiting = worker.submit(Callable { bridge.poll(pendingId, 2_000) })
        close(bridge)

        val pendingReply = JSONObject(waiting.get(3, TimeUnit.SECONDS)!!)
        assertEquals("cancelled", pendingReply.getString("status"))
        assertEquals("The Python run ended", pendingReply.getString("message"))
        assertEquals("ok", JSONObject(offMain { bridge.poll(completedId, 0) }!!).getString("status"))
        offMain {
            assertThrows(IllegalStateException::class.java) { bridge.submit("tap", "{}") }
        }
        assertEquals(listOf(completedId, pendingId), submitted.toList())
    }

    @Test
    fun `invalid host status is normalized to a capability error`() {
        val bridge = bridge()
        val id = offMain { bridge.submit("detect_image", "{}") }
        complete(bridge, id, "not-a-status", "{\"match\":null}")

        val reply = JSONObject(offMain { bridge.poll(id, 0) }!!)
        assertEquals("error", reply.getString("status"))
        assertEquals("Invalid host capability status: not-a-status", reply.getString("message"))
    }

    @Test
    fun `combined image checks cross the bridge as one ordinary request`() {
        val operations = ConcurrentLinkedQueue<Pair<String, String>>()
        val bridge = bridge(submitRequest = { _, operation, payload -> operations.add(operation to payload) })
        val payload = "{\"images\":{\"ready\":{\"target\":\"ready\"},\"done\":{\"target\":\"done\"}}}"
        val id = offMain { bridge.submit("detect_images", payload) }

        assertEquals(listOf("detect_images" to payload), operations.toList())
        val result = "{\"matches\":{\"ready\":{\"x\":12,\"y\":34},\"done\":null}}"
        complete(bridge, id, "ok", result)
        assertEquals(result, JSONObject(offMain { bridge.poll(id, 0) }!!).getString("message"))
    }

    @Test
    fun `color and mixed screen checks forward exact payloads and release completed requests`() {
        val submitted = ConcurrentLinkedQueue<Triple<Long, String, String>>()
        val bridge = bridge(submitRequest = { id, operation, payload -> submitted.add(Triple(id, operation, payload)) })
        val requests = listOf(
            Triple(
                "detect_color",
                "{\"target\":\"alert\",\"threshold\":8,\"region\":{\"left\":0,\"top\":0,\"right\":80,\"bottom\":100}}",
                "{\"match\":null}",
            ),
            Triple(
                "detect_screen",
                "{\"checks\":{\"ready\":{\"kind\":\"image\",\"target\":\"ready\"},\"alert\":{\"kind\":\"color\",\"target\":\"alert\",\"threshold\":1}}}",
                "{\"matches\":{\"ready\":null,\"alert\":null}}",
            ),
        )
        requests.forEachIndexed { index, (operation, payload, result) ->
            val id = offMain { bridge.submit(operation, payload) }
            assertEquals(index + 1L, id)
            assertEquals(Triple(id, operation, payload), submitted.last())

            complete(bridge, id, "ok", result)
            val reply = JSONObject(offMain { bridge.poll(id, 0) }!!)
            assertEquals("ok", reply.getString("status"))
            assertEquals(result, reply.getString("message"))
            offMain {
                bridge.forget(id)
                assertThrows(IllegalArgumentException::class.java) { bridge.poll(id, 0) }
            }
        }
        assertEquals(requests.map { it.first to it.second }, submitted.map { it.second to it.third })
    }

    @Test
    fun `color and mixed screen cancellation waits for host acknowledgement before release`() {
        val cancellations = ConcurrentLinkedQueue<Long>()
        val bridge = bridge(cancelRequest = { cancellations.add(it) })
        listOf("detect_color", "detect_screen").forEach { operation ->
            val id = offMain { bridge.submit(operation, "{}") }
            offMain {
                bridge.cancel(id)
                bridge.cancel(id)
            }
            assertEquals(1, cancellations.count { it == id })
            assertNull(offMain { bridge.poll(id, 0) })

            complete(bridge, id, "cancelled", "Capture completed after cancellation")
            val reply = JSONObject(offMain { bridge.poll(id, 0) }!!)
            assertEquals("cancelled", reply.getString("status"))
            assertEquals("Capture completed after cancellation", reply.getString("message"))
            offMain {
                bridge.cancel(id)
                bridge.forget(id)
                assertThrows(IllegalArgumentException::class.java) { bridge.poll(id, 0) }
            }
            assertEquals(1, cancellations.count { it == id })
        }
        assertEquals(listOf(1L, 2L), cancellations.toList())
    }

    @Test
    fun `text detection forwards exact payload and match metadata then releases the request`() {
        val submitted = ConcurrentLinkedQueue<Triple<Long, String, String>>()
        val bridge = bridge(submitRequest = { id, operation, payload -> submitted.add(Triple(id, operation, payload)) })
        val payload = "{\"target\":\"status\",\"min_similarity\":95,\"region\":{\"left\":0,\"top\":0,\"right\":100,\"bottom\":80}}"
        val id = offMain { bridge.submit("detect_text", payload) }
        assertEquals(listOf(Triple(id, "detect_text", payload)), submitted.toList())

        val result = "{\"match\":{\"x\":12,\"y\":34,\"frameWidth\":100,\"frameHeight\":200,\"minSimilarity\":95,\"similarity\":97}}"
        complete(bridge, id, "ok", result)
        val reply = JSONObject(offMain { bridge.poll(id, 0) }!!)
        assertEquals("ok", reply.getString("status"))
        assertEquals(result, reply.getString("message"))
        offMain {
            bridge.forget(id)
            assertThrows(IllegalArgumentException::class.java) { bridge.poll(id, 0) }
        }
    }

    @Test
    fun `text cancellation remains pending until the host acknowledges recognition drain`() {
        val cancellations = ConcurrentLinkedQueue<Long>()
        val bridge = bridge(cancelRequest = { cancellations.add(it) })
        val id = offMain { bridge.submit("detect_text", "{\"target\":\"status\"}") }
        offMain {
            bridge.cancel(id)
            bridge.cancel(id)
        }
        assertEquals(listOf(id), cancellations.toList())
        assertNull(offMain { bridge.poll(id, 0) })

        val waiting = worker.submit(Callable { bridge.poll(id, 2_000) })
        complete(bridge, id, "cancelled", "Recognition completed after cancellation")
        val reply = JSONObject(waiting.get(3, TimeUnit.SECONDS)!!)
        assertEquals("cancelled", reply.getString("status"))
        assertEquals("Recognition completed after cancellation", reply.getString("message"))
        offMain {
            bridge.cancel(id)
            bridge.forget(id)
            assertThrows(IllegalArgumentException::class.java) { bridge.poll(id, 0) }
        }
        assertEquals(listOf(id), cancellations.toList())
    }

    @Test
    fun `unknown operations are rejected before submission without consuming a request ID`() {
        val operations = ConcurrentLinkedQueue<Pair<Long, String>>()
        val bridge = bridge(submitRequest = { id, operation, _ -> operations.add(id to operation) })
        offMain {
            assertThrows(IllegalArgumentException::class.java) { bridge.submit("unknown", "{}") }
            assertThrows(IllegalArgumentException::class.java) { bridge.submit("", "{}") }
        }
        assertTrue(operations.isEmpty())

        val id = offMain { bridge.submit("swipe", "{}") }
        assertEquals(listOf(1L to "swipe"), operations.toList())
        complete(bridge, id, "error", "Missing swipe coordinates")
        val reply = JSONObject(offMain { bridge.poll(id, 0) }!!)
        assertEquals("error", reply.getString("status"))
        assertEquals("Missing swipe coordinates", reply.getString("message"))
    }

    @Test
    fun `parallel Python submissions assign unique IDs in the same order as outgoing requests`() {
        val posted = ConcurrentLinkedQueue<Long>()
        val bridge = bridge(submitRequest = { id, _, _ -> posted.add(id) })
        val routines = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..24).map {
                routines.submit(Callable { bridge.submit("detect_image", "{}") })
            }
            val ids = futures.map { it.get(3, TimeUnit.SECONDS) }
            assertEquals((1L..24L).toList(), posted.toList())
            assertEquals(24, ids.toSet().size)
            ids.forEach { complete(bridge, it, "ok", "{\"match\":null}") }
            offMain { ids.forEach { assertEquals("ok", JSONObject(bridge.poll(it, 0)!!).getString("status")) } }
        } finally {
            routines.shutdownNow()
            assertTrue(routines.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `Python bridge calls reject the main looper so capture replies and Stop stay responsive`() {
        val bridge = bridge()
        assertThrows(IllegalStateException::class.java) { bridge.submit("tap", "{}") }
        assertThrows(IllegalStateException::class.java) { bridge.poll(1, 20) }
        assertThrows(IllegalStateException::class.java) { bridge.cancel(1) }
        assertThrows(IllegalStateException::class.java) { bridge.forget(1) }
    }

    private fun <T> offMain(operation: () -> T): T = worker.submit(Callable(operation)).get(3, TimeUnit.SECONDS)

    private fun bridge(
        submitRequest: (Long, String, String) -> Unit = { _, _, _ -> },
        cancelRequest: (Long) -> Unit = {},
    ): PythonWorkerCapabilities {
        // These Kotlin-internal entry points are in the runtime dependency,
        // outside this test module's friend path. Reflection keeps them internal
        // rather than widening production API just for the app test harness.
        val constructor = PythonWorkerCapabilities::class.java.declaredConstructors.single { it.parameterCount == 2 }
        constructor.isAccessible = true
        return (constructor.newInstance(submitRequest, cancelRequest) as PythonWorkerCapabilities).also(bridges::add)
    }

    private fun complete(bridge: PythonWorkerCapabilities, id: Long, status: String, message: String) {
        val method = PythonWorkerCapabilities::class.java.declaredMethods.single {
            it.name.startsWith("complete") && it.parameterCount == 3
        }
        method.isAccessible = true
        method.invoke(bridge, id, status, message)
    }

    private fun close(bridge: PythonWorkerCapabilities) {
        val method = PythonWorkerCapabilities::class.java.declaredMethods.single {
            it.name.startsWith("close") && it.parameterCount == 0
        }
        method.isAccessible = true
        method.invoke(bridge)
    }
}
