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
package io.github.vibhor1102.macrion.core.common.actions.text

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class TextExecutor internal constructor(
    private val recycleNodesEnabled: Boolean = false,
    private val maxVisitedNodes: Int = DEFAULT_MAX_VISITED_NODES,
) {

    @Inject constructor() : this(recycleNodesEnabled = false, maxVisitedNodes = DEFAULT_MAX_VISITED_NODES)

    fun writeText(service: AccessibilityService, text: String, validateInput: Boolean): Boolean =
        try {
            if (recycleNodesEnabled) {
                writeToFocusedInputBounded(service, text, validateInput)
            } else {
                writeToFocusedInput(service, text, validateInput)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: RuntimeException) {
            Log.w(TAG, "Android could not write to focused input", error)
            false
        }

    private fun writeToFocusedInput(service: AccessibilityService, text: String, validateInput: Boolean): Boolean {
        // Find the view to write on
        val focusedItem = service.findTextInputNode() ?: let {
            Log.d(TAG, "Cannot write text, no focused item found")
            return false
        }

        // Write the text, if not successful, try to paste it
        if (!focusedItem.writeText(text)) {
            if (!focusedItem.pasteText(service, text)) {
                Log.d(TAG, "Cannot write text, focused item can't be written on")
                return false
            }
        }

        // Nothing to validate? We can stop here
        if (validateInput && !focusedItem.validateInput()) {
            Log.d(TAG, "Cannot validate text input, focused item can't be validated")
            return false
        }
        return true
    }

    private fun writeToFocusedInputBounded(service: AccessibilityService, text: String, validateInput: Boolean): Boolean {
        val focusedItem = service.findTextInputNodeBounded(maxVisitedNodes) ?: let {
            Log.d(TAG, "Cannot write text, no focused item found")
            return false
        }

        try {
            if (!focusedItem.writeText(text)) {
                if (!focusedItem.pasteText(service, text)) {
                    Log.d(TAG, "Cannot write text, focused item can't be written on")
                    return false
                }
            }

            if (validateInput && !focusedItem.validateInput()) {
                Log.d(TAG, "Cannot validate text input, focused item can't be validated")
                return false
            }
            return true
        } finally {
            focusedItem.recycleIfNeeded()
        }
    }
}

private fun AccessibilityService.findTextInputNode(): AccessibilityNodeInfo? =
    findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.findTextInputNode()
        ?: return null

private fun AccessibilityNodeInfo.findTextInputNode(): AccessibilityNodeInfo? {
    val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
    stack.add(this to 0)

    while (stack.isNotEmpty()) {
        // Process next node in stack
        val (node, depth) = stack.removeLast()

        // Check if it is the focused node
        if (node.isFocused) return node
        if (depth >= FOCUS_FINDER_MAX_DEPTH) continue

        // Push children onto the stack
        for (i in node.childCount - 1 downTo 0) {
            node.getChild(i)?.let { child ->
                stack.add(child to (depth + 1))
            }
        }
    }

    Log.d(TAG, "Can't find focusable view for input within children.")
    return null
}

private fun AccessibilityService.findTextInputNodeBounded(maxVisitedNodes: Int): AccessibilityNodeInfo? {
    val root = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
    val budget = maxVisitedNodes.coerceAtLeast(1)
    val nodes = ArrayDeque<AccessibilityNodeInfo>()
    var depths = IntArray(minOf(budget, 16))
    var depthSize = 0
    var acquired = 1

    fun push(node: AccessibilityNodeInfo, depth: Int) {
        if (depthSize == depths.size) depths = depths.copyOf(depths.size * 2)
        nodes.addLast(node)
        depths[depthSize++] = depth
    }

    push(root, 0)
    try {
        while (nodes.isNotEmpty()) {
            val node = nodes.removeLast()
            val depth = depths[--depthSize]

            val isFocused = try {
                node.isFocused
            } catch (error: RuntimeException) {
                node.recycleIfNeeded()
                throw error
            }
            if (isFocused) return node

            if (depth < FOCUS_FINDER_MAX_DEPTH && acquired < budget) {
                val childCount = try {
                    node.childCount
                } catch (error: RuntimeException) {
                    node.recycleIfNeeded()
                    throw error
                }
                for (i in childCount - 1 downTo 0) {
                    if (acquired >= budget) break
                    val child = try {
                        node.getChild(i)
                    } catch (error: RuntimeException) {
                        node.recycleIfNeeded()
                        throw error
                    } ?: continue
                    acquired++
                    push(child, depth + 1)
                }
            }

            node.recycleIfNeeded()
        }
    } finally {
        while (nodes.isNotEmpty()) {
            nodes.removeLast().recycleIfNeeded()
        }
    }

    Log.d(TAG, "Can't find focusable view for input within children.")
    return null
}

@Suppress("DEPRECATION")
private fun AccessibilityNodeInfo.recycleIfNeeded() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        try {
            recycle()
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not recycle accessibility node", error)
        }
    }
}

private fun AccessibilityNodeInfo.writeText(textToWrite: String): Boolean =
    performAction(
        AccessibilityNodeInfo.ACTION_SET_TEXT,
        Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToWrite)
        }
    )

private fun AccessibilityNodeInfo.pasteText(service: AccessibilityService, text: String): Boolean {
    val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return false

    clipboard.setPrimaryClip(ClipData.newPlainText("text", text))

    return performAction(AccessibilityNodeInfo.ACTION_PASTE)
}

private fun AccessibilityNodeInfo.validateInput(): Boolean {
    // Recent API just need to request ENTER
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false

    // Check if validation is supported by the view
    val actionImeEnter = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER
    if (!actionList.contains(actionImeEnter)) return false

    return performAction(actionImeEnter.id)
}

private const val DEFAULT_MAX_VISITED_NODES = 64
private const val FOCUS_FINDER_MAX_DEPTH = 10
private const val TAG = "TextExecutor"
