/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.actions.GlobalActionRequest
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** Only adapts worker values; Android behavior, permissions and queues are shared with Smart. */
internal class AdvancedDeviceActions(private val executor: AndroidActionExecutor) {
    private val groupId = nextId.getAndDecrement()
    private val notificationIds = mutableMapOf<String, Long>()

    suspend fun execute(operation: String, args: JSONObject, checkpoint: () -> Unit): String =
        withContext(Dispatchers.Main.immediate) {
            currentCoroutineContext().ensureActive()
            checkpoint()
            val completed = when (operation) {
                "write_text" -> executor.writeTextOnFocusedItem(args.getString("text"), args.getBoolean("validate"))
                "clipboard_copy" -> executor.copyToClipboard(args.getString("text"))
                "clipboard_clear" -> executor.clearClipboard()
                "clipboard_paste" -> executor.pasteClipboard(args.optionalText("text"))
                "system_action" -> GlobalActionRequest.fromKey(args.getString("action")).perform(executor)
                "toast" -> {
                    require(args.keys().asSequence().toSet() == setOf("message")) { "A toast needs only its message." }
                    val message = requireNotNull(args.opt("message") as? String) { "A toast message must be text." }
                    require(message.length <= 64_000) { "The toast message is too large." }
                    executor.showToast(message)
                }
                "external_action" -> { executor.fireExternalAction(args.getString("name")); true }
                "notify" -> {
                    val title = args.getString("title")
                    val importance = args.getInt("importance")
                    require(importance in 2..4) { "Choose a supported notification importance" }
                    executor.postNotification(ActionNotificationRequest(
                        actionId = notificationIds.getOrPut(title) { nextId.getAndDecrement() },
                        eventId = groupId, title = title, message = args.getString("message"),
                        groupName = "Macrion", importance = importance,
                    )); true
                }
                "play_sound" -> { executor.playSound(args.getString("uri")); true }
                "capture_screenshot" -> executor.captureScreenshot(args.optionalText("folder_uri"), args.optionalText("folder_name")) == ScreenshotCaptureResult.SAVED
                "send_intent" -> {
                    val intent = Intent(args.getString("action")).apply {
                        flags = args.getInt("flags")
                        args.optionalText("component")?.takeIf(String::isNotBlank)?.let {
                            component = requireNotNull(ComponentName.unflattenFromString(it)) { "Use package/class for the component" }
                        }
                        args.optionalText("data")?.takeIf(String::isNotBlank)?.let { data = Uri.parse(it) }
                        val extras = args.getJSONObject("extras")
                        require(extras.length() <= 64) { "Too many intent extras" }
                        extras.keys().forEach { key ->
                            when (val value = extras.get(key)) {
                                is String -> putExtra(key, value)
                                is Boolean -> putExtra(key, value)
                                is Int -> putExtra(key, value)
                                is Long -> putExtra(key, value)
                                is Double -> { require(value.isFinite()); putExtra(key, value) }
                                else -> throw IllegalArgumentException("Unsupported intent extra: $key")
                            }
                        }
                    }
                    if (args.getBoolean("broadcast")) executor.sendBroadcast(intent)
                    else executor.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }
                else -> throw IllegalArgumentException("Unsupported device operation: $operation")
            }
            currentCoroutineContext().ensureActive()
            checkpoint()
            JSONObject().put("completed", completed).toString()
        }

    private fun JSONObject.optionalText(key: String): String? = if (isNull(key)) null else getString(key)

    companion object {
        val operations = PythonWorkerCapabilityOperations.deviceActions
        // Smart database IDs are positive; these keys use the shared notification ID allocator.
        private val nextId = AtomicLong(-1)
    }
}
