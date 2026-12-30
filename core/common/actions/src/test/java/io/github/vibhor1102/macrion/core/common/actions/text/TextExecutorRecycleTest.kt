/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.text

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class TextExecutorRecycleTest {

    @Test
    fun defaultOffFlagDoesNotRecycleNodes() {
        val service = mock<AccessibilityService>()
        val root = mock<AccessibilityNodeInfo>()
        whenever(service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(root)
        whenever(root.isFocused).thenReturn(true)
        whenever(root.performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())).thenReturn(true)

        val executor = TextExecutor(recycleNodesEnabled = false)
        assertTrue(executor.writeText(service, "hello", false))
        verify(root, never()).recycle()
    }

    @Test
    fun fastPathRecyclesFocusedRootExactlyOnceOnApi29() {
        val service = mock<AccessibilityService>()
        val root = mock<AccessibilityNodeInfo>()
        whenever(service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(root)
        whenever(root.isFocused).thenReturn(true)
        whenever(root.performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())).thenReturn(true)

        val executor = TextExecutor(recycleNodesEnabled = true)
        assertTrue(executor.writeText(service, "hello", false))
        verify(root, times(1)).recycle()
    }

    @Test
    fun nestedFocusFallbackRecyclesRootTargetAndUnvisitedSiblings() {
        val service = mock<AccessibilityService>()
        val root = mock<AccessibilityNodeInfo>()
        val target = mock<AccessibilityNodeInfo>()
        val sibling1 = mock<AccessibilityNodeInfo>()
        val sibling2 = mock<AccessibilityNodeInfo>()

        whenever(service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(root)
        whenever(root.isFocused).thenReturn(false)
        whenever(root.childCount).thenReturn(3)
        whenever(root.getChild(0)).thenReturn(target)
        whenever(root.getChild(1)).thenReturn(sibling1)
        whenever(root.getChild(2)).thenReturn(sibling2)

        whenever(target.isFocused).thenReturn(true)
        whenever(target.performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())).thenReturn(true)

        val executor = TextExecutor(recycleNodesEnabled = true)
        assertTrue(executor.writeText(service, "macro", false))

        verify(root, times(1)).recycle()
        verify(target, times(1)).recycle()
        verify(sibling1, times(1)).recycle()
        verify(sibling2, times(1)).recycle()
    }

    @Test
    fun nestedFocusFallbackStopsAtVisitedNodeBudgetAndRecyclesAllAcquiredNodes() {
        val service = mock<AccessibilityService>()
        val root = mock<AccessibilityNodeInfo>()
        val children = List(12) { mock<AccessibilityNodeInfo>() }
        whenever(service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(root)
        whenever(root.isFocused).thenReturn(false)
        whenever(root.childCount).thenReturn(children.size)
        for (i in children.indices) {
            whenever(root.getChild(i)).thenReturn(children[i])
            whenever(children[i].isFocused).thenReturn(false)
            whenever(children[i].childCount).thenReturn(0)
        }

        val executor = TextExecutor(recycleNodesEnabled = true, maxVisitedNodes = 5)
        assertFalse(executor.writeText(service, "macro", false))

        // Budget is 5 total nodes including root -> only 4 children acquired (indices 11, 10, 9, 8).
        verify(root, times(1)).recycle()
        for (i in 8..11) {
            verify(children[i], times(1)).recycle()
        }
        for (i in 0..7) {
            verify(root, never()).getChild(i)
            verify(children[i], never()).recycle()
        }
    }

    @Test
    fun staleNodeExceptionDuringTraversalStillRecyclesRemainingNodes() {
        val service = mock<AccessibilityService>()
        val root = mock<AccessibilityNodeInfo>()
        val failingChild = mock<AccessibilityNodeInfo>()
        val untouchedSibling = mock<AccessibilityNodeInfo>()

        whenever(service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(root)
        whenever(root.isFocused).thenReturn(false)
        whenever(root.childCount).thenReturn(2)
        whenever(root.getChild(0)).thenReturn(failingChild)
        whenever(root.getChild(1)).thenReturn(untouchedSibling)
        whenever(failingChild.isFocused).thenThrow(IllegalStateException("detached"))

        val executor = TextExecutor(recycleNodesEnabled = true)
        assertFalse(executor.writeText(service, "macro", false))

        verify(root, times(1)).recycle()
        verify(failingChild, times(1)).recycle()
        verify(untouchedSibling, times(1)).recycle()
    }

    @Test
    fun hostComparison20NestedFocusActionsEliminatesNodeLeaks() {
        val legacyLeaks = runNestedBatch(recycleEnabled = false, actions = 20, siblingCount = 10)
        val boundedLeaks = runNestedBatch(recycleEnabled = true, actions = 20, siblingCount = 10)
        println(
            "TEXT_NODE_LIFECYCLE_COMPARISON actions=20 treeSize=11 " +
                "legacyUnrecycled=$legacyLeaks boundedUnrecycled=$boundedLeaks",
        )
        assertEquals(220, legacyLeaks)
        assertEquals(0, boundedLeaks)
    }

    private fun runNestedBatch(recycleEnabled: Boolean, actions: Int, siblingCount: Int): Int {
        var acquired = 0
        var recycled = 0
        val executor = TextExecutor(recycleNodesEnabled = recycleEnabled, maxVisitedNodes = 64)
        repeat(actions) {
            val service = mock<AccessibilityService>()
            val root = mock<AccessibilityNodeInfo>()
            acquired++
            whenever(root.recycle()).thenAnswer { recycled++; Unit }
            whenever(service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(root)
            whenever(root.isFocused).thenReturn(false)
            whenever(root.childCount).thenReturn(siblingCount)
            for (i in 0 until siblingCount) {
                val child = mock<AccessibilityNodeInfo>()
                whenever(child.recycle()).thenAnswer { recycled++; Unit }
                whenever(child.isFocused).thenReturn(i == 0)
                if (i == 0) {
                    whenever(child.performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())).thenReturn(true)
                }
                whenever(root.getChild(i)).thenAnswer { acquired++; child }
            }
            assertTrue(executor.writeText(service, "msg", false))
        }
        return acquired - recycled
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class TextExecutorApi33RecycleTest {

    @Test
    fun api33DoesNotCallDeprecatedRecycle() {
        val service = mock<AccessibilityService>()
        val root = mock<AccessibilityNodeInfo>()
        whenever(service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).thenReturn(root)
        whenever(root.isFocused).thenReturn(true)
        whenever(root.performAction(eq(AccessibilityNodeInfo.ACTION_SET_TEXT), any())).thenReturn(true)

        val executor = TextExecutor(recycleNodesEnabled = true)
        assertTrue(executor.writeText(service, "hello", false))
        verify(root, never()).recycle()
    }
}
