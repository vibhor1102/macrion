package io.github.vibhor1102.macrion.core.processing.data.semantic

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Abstraction over a live or mocked accessibility tree/event source. */
interface SemanticTreeProvider {
    val events: Flow<SemanticEvent>

    fun captureSnapshot(
        geometryRevision: Long,
        displayWidth: Int,
        displayHeight: Int,
        budget: SemanticTraversalBudget = SemanticTraversalBudget(),
    ): SemanticSnapshot

    fun isKeyguardLocked(): Boolean
}

/**
 * Production [SemanticTreeProvider] backed by Macrion's already-granted [AccessibilityService].
 *
 * Uses no extra permissions beyond `android:canRetrieveWindowContent="true"`. Performs bounded
 * iterative traversal, immediately drops platform node references after copying flat values, and
 * never logs sensitive text.
 */
class AndroidAccessibilitySemanticTreeProvider(
    private val serviceProvider: () -> AccessibilityService?,
    private val contextProvider: () -> Context?,
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val elapsedRealtimeNs: () -> Long = SystemClock::elapsedRealtimeNanos,
) : SemanticTreeProvider {

    private val _events = MutableSharedFlow<SemanticEvent>(extraBufferCapacity = 32)
    override val events: Flow<SemanticEvent> = _events.asSharedFlow()

    /** Called by SmartAutoClickerService.onAccessibilityEvent only when a semantic session is active. */
    fun onAccessibilityEvent(eventType: Int, windowId: Int, packageName: CharSequence?) {
        _events.tryEmit(
            SemanticEvent(
                eventType = eventType,
                windowId = windowId,
                packageName = packageName?.toString(),
                timestampMs = elapsedRealtimeMs(),
            )
        )
    }

    override fun isKeyguardLocked(): Boolean {
        val context = contextProvider() ?: return false
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return keyguard.isKeyguardLocked
    }

    override fun captureSnapshot(
        geometryRevision: Long,
        displayWidth: Int,
        displayHeight: Int,
        budget: SemanticTraversalBudget,
    ): SemanticSnapshot {
        val startNs = elapsedRealtimeNs()
        val nowMs = elapsedRealtimeMs()

        if (isKeyguardLocked()) {
            return emptyFallback(
                windowId = -1,
                nowMs = nowMs,
                geometryRevision = geometryRevision,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                reason = SemanticFallbackReason.LOCKSCREEN_ACTIVE,
                durationNs = elapsedRealtimeNs() - startNs,
            )
        }

        val service = serviceProvider() ?: return emptyFallback(
            windowId = -1,
            nowMs = nowMs,
            geometryRevision = geometryRevision,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            reason = SemanticFallbackReason.UNAVAILABLE_ON_DEVICE,
            durationNs = elapsedRealtimeNs() - startNs,
        )

        val root = service.rootInActiveWindow ?: return emptyFallback(
            windowId = -1,
            nowMs = nowMs,
            geometryRevision = geometryRevision,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            reason = SemanticFallbackReason.NO_ACTIVE_WINDOW,
            durationNs = elapsedRealtimeNs() - startNs,
        )

        val rootWindowId = root.windowId
        val rootPackage = root.packageName?.toString()
        val nodes = ArrayList<SemanticNode>(minOf(budget.maxNodes, 64))
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        val bounds = Rect()
        val maxDurationNs = budget.maxDurationMs * 1_000_000L

        var ipcCalls = 1 // rootInActiveWindow
        var truncated = false
        var containsCustomSurface = false
        var containsSensitive = false

        stack.addLast(root to 0)
        try {
            while (stack.isNotEmpty()) {
                if (nodes.size >= budget.maxNodes || (elapsedRealtimeNs() - startNs) >= maxDurationNs) {
                    truncated = true
                    break
                }

                val (node, depth) = stack.removeLast()
                try {
                    if (node.windowId != rootWindowId) {
                        return emptyFallback(
                            windowId = rootWindowId,
                            nowMs = nowMs,
                            geometryRevision = geometryRevision,
                            displayWidth = displayWidth,
                            displayHeight = displayHeight,
                            reason = SemanticFallbackReason.WINDOW_MISMATCH,
                            ipcCalls = ipcCalls,
                            durationNs = elapsedRealtimeNs() - startNs,
                        )
                    }

                    val className = node.className?.toString()
                    val isSurface = isCustomSurfaceClass(className)
                    if (isSurface) containsCustomSurface = true

                    val isSensitiveNode = node.isPassword || isAccessibilityDataSensitiveCompat(node)
                    if (isSensitiveNode) containsSensitive = true

                    node.getBoundsInScreen(bounds)
                    val safeText = if (isSensitiveNode) null else node.text?.toString()?.take(budget.maxTextLength)
                    val safeDesc = if (isSensitiveNode) null else node.contentDescription?.toString()?.take(budget.maxTextLength)

                    val childCount = node.childCount
                    nodes.add(
                        SemanticNode(
                            windowId = node.windowId,
                            packageName = if (isSensitiveNode) null else node.packageName?.toString(),
                            className = className,
                            text = safeText,
                            contentDescription = safeDesc,
                            left = bounds.left,
                            top = bounds.top,
                            right = bounds.right,
                            bottom = bounds.bottom,
                            isVisibleToUser = node.isVisibleToUser,
                            isEnabled = node.isEnabled,
                            isClickable = node.isClickable,
                            isPassword = node.isPassword,
                            isEditable = node.isEditable,
                            isSensitive = isSensitiveNode,
                            childCount = childCount,
                            isSurfaceOrCustomView = isSurface,
                        )
                    )

                    if (depth < budget.maxDepth) {
                        for (i in childCount - 1 downTo 0) {
                            if (nodes.size + stack.size >= budget.maxNodes ||
                                (elapsedRealtimeNs() - startNs) >= maxDurationNs
                            ) {
                                truncated = true
                                break
                            }
                            ipcCalls++
                            val child = node.getChild(i) ?: continue
                            stack.addLast(child to (depth + 1))
                        }
                    } else if (childCount > 0) {
                        truncated = true
                    }
                } finally {
                    recycleCompat(node)
                }
            }
        } finally {
            while (stack.isNotEmpty()) {
                recycleCompat(stack.removeLast().first)
            }
        }

        val fallbackReason = when {
            nodes.isEmpty() -> SemanticFallbackReason.EMPTY_TREE
            containsCustomSurface -> SemanticFallbackReason.GAME_OR_CUSTOM_SURFACE
            else -> null
        }

        return SemanticSnapshot(
            windowId = rootWindowId,
            packageName = if (containsSensitive) null else rootPackage,
            capturedAtElapsedMs = nowMs,
            geometryRevision = geometryRevision,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            nodes = nodes,
            truncated = truncated,
            containsCustomSurface = containsCustomSurface,
            containsPasswordOrSensitiveField = containsSensitive,
            traversalCount = 1,
            ipcCallCount = ipcCalls,
            traversalDurationNs = elapsedRealtimeNs() - startNs,
            fallbackReason = fallbackReason,
        )
    }

    private fun emptyFallback(
        windowId: Int,
        nowMs: Long,
        geometryRevision: Long,
        displayWidth: Int,
        displayHeight: Int,
        reason: SemanticFallbackReason,
        ipcCalls: Int = 1,
        durationNs: Long = 0L,
    ): SemanticSnapshot = SemanticSnapshot(
        windowId = windowId,
        packageName = null,
        capturedAtElapsedMs = nowMs,
        geometryRevision = geometryRevision,
        displayWidth = displayWidth,
        displayHeight = displayHeight,
        nodes = emptyList(),
        ipcCallCount = ipcCalls,
        traversalDurationNs = durationNs,
        fallbackReason = reason,
    )

    companion object {
        private val CUSTOM_SURFACE_MARKERS = arrayOf(
            "SurfaceView",
            "GLSurfaceView",
            "TextureView",
            "UnityPlayer",
            "Unreal",
            "FlutterView",
            "WebView",
            "Godot",
            "SDL",
        )

        internal fun isCustomSurfaceClass(className: String?): Boolean {
            if (className.isNullOrEmpty()) return false
            return CUSTOM_SURFACE_MARKERS.any { marker -> className.contains(marker, ignoreCase = true) }
        }

        private fun isAccessibilityDataSensitiveCompat(node: AccessibilityNodeInfo): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && node.isAccessibilityDataSensitive

        @Suppress("DEPRECATION")
        private fun recycleCompat(node: AccessibilityNodeInfo) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                node.recycle()
            }
        }
    }
}
