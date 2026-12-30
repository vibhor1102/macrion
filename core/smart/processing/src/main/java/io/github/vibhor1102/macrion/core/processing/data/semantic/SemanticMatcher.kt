package io.github.vibhor1102.macrion.core.processing.data.semantic

import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.core.domain.model.condition.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Outcome of evaluating one text or number condition against a [SemanticSnapshot]. */
data class SemanticMatchResult(
    val isDetected: Boolean,
    val confidenceRate: Double = 0.0,
    val position: Point? = null,
    val size: Point? = null,
    val detectedNumber: Double? = null,
    val matchedNodeWindowId: Int? = null,
    val detectionSource: DetectionSource = DetectionSource.NATIVE_SEMANTIC,
    val fallbackReason: SemanticFallbackReason? = null,
    val sensitiveSkipped: Int = 0,
    val spoofedRejected: Int = 0,
) {
    /** True when the semantic route cannot safely decide and image/OCR fallback is required. */
    val requiresFallback: Boolean get() = fallbackReason != null

    /** Intentionally excludes raw node text to prevent accidental logging or persistence. */
    override fun toString(): String =
        "SemanticMatchResult(detected=$isDetected, confidence=$confidenceRate, " +
            "source=$detectionSource, fallback=$fallbackReason, " +
            "sensitiveSkipped=$sensitiveSkipped, spoofedRejected=$spoofedRejected)"
}

/**
 * Local-only matcher for native accessibility snapshots.
 *
 * Enforces freshness, geometry, visibility, sensitivity, offscreen clipping, and ambiguity/spoof
 * safeguards. Never uses raw accessibility text as guaranteed pixel-OCR equivalence, and never
 * silently chooses a coordinate when multiple distinct candidates conflict.
 */
object SemanticMatcher {

    private const val DOUBLE_EQUALS_EPSILON = 1e-9

    fun matchText(
        snapshot: SemanticSnapshot,
        condition: ScreenCondition.Text,
        nowElapsedMs: Long,
        expectedGeometryRevision: Long,
        budget: SemanticTraversalBudget = SemanticTraversalBudget(),
    ): SemanticMatchResult {
        validateSnapshot(snapshot, nowElapsedMs, expectedGeometryRevision, budget)?.let { return it }

        val target = normalizeText(condition.text, budget.maxTextLength)
        if (target.isEmpty()) {
            return fallback(SemanticFallbackReason.AMBIGUOUS_OR_SPOOFED_NODE)
        }
        val maxErrorPercent = condition.threshold.coerceIn(0, 100)
        val requiredScore = (100 - maxErrorPercent) / 100.0
        val area = condition.detectionArea

        var sensitiveSkipped = 0
        var spoofedRejected = 0
        var bestScore = -1.0
        var bestCandidate: VisibleCandidate? = null
        var tiedDistinctCandidates = 0

        for (node in snapshot.nodes) {
            if (node.windowId != snapshot.windowId) {
                return fallback(SemanticFallbackReason.WINDOW_MISMATCH, sensitiveSkipped, spoofedRejected)
            }
            if (node.isPassword || node.isSensitive) {
                sensitiveSkipped++
                continue
            }
            if (!node.isVisibleToUser) continue

            val visible = clipVisibleBounds(node, area, snapshot.displayWidth, snapshot.displayHeight, budget)
            if (visible == null) {
                if (looksSpoofedBounds(node, snapshot.displayWidth, snapshot.displayHeight)) {
                    spoofedRejected++
                }
                continue
            }

            val textScore = scoreCandidateText(node.text, target, budget.maxTextLength)
            val descScore = scoreCandidateText(node.contentDescription, target, budget.maxTextLength)
            val score = max(textScore, descScore)
            if (score < requiredScore || score <= 0.0) continue

            val candidate = VisibleCandidate(node, visible, score)
            when {
                bestCandidate == null || score > bestScore + DOUBLE_EQUALS_EPSILON -> {
                    bestScore = score
                    bestCandidate = candidate
                    tiedDistinctCandidates = 1
                }
                abs(score - bestScore) <= DOUBLE_EQUALS_EPSILON &&
                    !boundsOverlapSignificantly(bestCandidate.bounds, candidate.bounds) -> {
                    tiedDistinctCandidates++
                }
            }
        }

        if (bestCandidate != null && tiedDistinctCandidates > budget.maxAmbiguousMatches) {
            return fallback(
                SemanticFallbackReason.AMBIGUOUS_OR_SPOOFED_NODE,
                sensitiveSkipped = sensitiveSkipped,
                spoofedRejected = spoofedRejected + tiedDistinctCandidates,
            )
        }

        if (snapshot.truncated && bestCandidate == null) {
            return fallback(SemanticFallbackReason.TRAVERSAL_BUDGET_EXCEEDED, sensitiveSkipped, spoofedRejected)
        }

        if (bestCandidate == null) {
            return SemanticMatchResult(
                isDetected = false,
                confidenceRate = 0.0,
                detectionSource = DetectionSource.NATIVE_SEMANTIC,
                sensitiveSkipped = sensitiveSkipped,
                spoofedRejected = spoofedRejected,
            )
        }

        val bounds = bestCandidate.bounds
        return SemanticMatchResult(
            isDetected = true,
            confidenceRate = bestCandidate.score.coerceIn(0.0, 1.0),
            position = Point(bounds.centerX(), bounds.centerY()),
            size = Point(bounds.width(), bounds.height()),
            matchedNodeWindowId = bestCandidate.node.windowId,
            detectionSource = DetectionSource.NATIVE_SEMANTIC,
            sensitiveSkipped = sensitiveSkipped,
            spoofedRejected = spoofedRejected,
        )
    }

    fun matchNumber(
        snapshot: SemanticSnapshot,
        condition: ScreenCondition.Number,
        nowElapsedMs: Long,
        expectedGeometryRevision: Long,
        budget: SemanticTraversalBudget = SemanticTraversalBudget(),
    ): SemanticMatchResult {
        validateSnapshot(snapshot, nowElapsedMs, expectedGeometryRevision, budget)?.let { return it }

        val area = condition.detectionArea
        var sensitiveSkipped = 0
        var spoofedRejected = 0
        val matches = mutableListOf<NumberCandidate>()

        for (node in snapshot.nodes) {
            if (node.windowId != snapshot.windowId) {
                return fallback(SemanticFallbackReason.WINDOW_MISMATCH, sensitiveSkipped, spoofedRejected)
            }
            if (node.isPassword || node.isSensitive) {
                sensitiveSkipped++
                continue
            }
            if (!node.isVisibleToUser) continue

            val visible = clipVisibleBounds(node, area, snapshot.displayWidth, snapshot.displayHeight, budget)
            if (visible == null) {
                if (looksSpoofedBounds(node, snapshot.displayWidth, snapshot.displayHeight)) {
                    spoofedRejected++
                }
                continue
            }

            val parsed = parseSemanticNumber(node.text, condition.numberFormatType, budget.maxTextLength)
                ?: parseSemanticNumber(node.contentDescription, condition.numberFormatType, budget.maxTextLength)
                ?: continue

            matches.add(NumberCandidate(node, visible, parsed))
        }

        if (matches.size > 1) {
            val distinctValues = matches.any { abs(it.value - matches[0].value) > DOUBLE_EQUALS_EPSILON }
            val distinctLocations = matches.drop(1).any { !boundsOverlapSignificantly(matches[0].bounds, it.bounds) }
            if (distinctValues && distinctLocations) {
                return fallback(
                    SemanticFallbackReason.AMBIGUOUS_OR_SPOOFED_NODE,
                    sensitiveSkipped = sensitiveSkipped,
                    spoofedRejected = spoofedRejected + matches.size,
                )
            }
        }

        if (snapshot.truncated && matches.isEmpty()) {
            return fallback(SemanticFallbackReason.TRAVERSAL_BUDGET_EXCEEDED, sensitiveSkipped, spoofedRejected)
        }

        val winner = matches.firstOrNull() ?: return SemanticMatchResult(
            isDetected = false,
            confidenceRate = 0.0,
            detectionSource = DetectionSource.NATIVE_SEMANTIC,
            sensitiveSkipped = sensitiveSkipped,
            spoofedRejected = spoofedRejected,
        )

        return SemanticMatchResult(
            isDetected = true,
            confidenceRate = 1.0,
            position = Point(winner.bounds.centerX(), winner.bounds.centerY()),
            size = Point(winner.bounds.width(), winner.bounds.height()),
            detectedNumber = winner.value,
            matchedNodeWindowId = winner.node.windowId,
            detectionSource = DetectionSource.NATIVE_SEMANTIC,
            sensitiveSkipped = sensitiveSkipped,
            spoofedRejected = spoofedRejected,
        )
    }

    private fun validateSnapshot(
        snapshot: SemanticSnapshot,
        nowElapsedMs: Long,
        expectedGeometryRevision: Long,
        budget: SemanticTraversalBudget,
    ): SemanticMatchResult? {
        snapshot.fallbackReason?.let { return fallback(it) }
        if (snapshot.windowId == -1) return fallback(SemanticFallbackReason.NO_ACTIVE_WINDOW)
        if (snapshot.displayWidth <= 0 || snapshot.displayHeight <= 0) {
            return fallback(SemanticFallbackReason.STALE_SNAPSHOT)
        }
        if (snapshot.geometryRevision != expectedGeometryRevision) {
            return fallback(SemanticFallbackReason.STALE_SNAPSHOT)
        }
        val ageMs = nowElapsedMs - snapshot.capturedAtElapsedMs
        if (ageMs < 0L || ageMs > budget.maxSnapshotAgeMs) {
            return fallback(SemanticFallbackReason.STALE_SNAPSHOT)
        }
        if (snapshot.containsCustomSurface) {
            return fallback(SemanticFallbackReason.GAME_OR_CUSTOM_SURFACE)
        }
        if (snapshot.nodes.isEmpty()) {
            return fallback(SemanticFallbackReason.EMPTY_TREE)
        }
        return null
    }

    private fun clipVisibleBounds(
        node: SemanticNode,
        detectionArea: Rect,
        displayWidth: Int,
        displayHeight: Int,
        budget: SemanticTraversalBudget,
    ): Rect? {
        if (node.right <= node.left || node.bottom <= node.top) return null
        val left = max(max(node.left, 0), detectionArea.left)
        val top = max(max(node.top, 0), detectionArea.top)
        val right = min(min(node.right, displayWidth), detectionArea.right)
        val bottom = min(min(node.bottom, displayHeight), detectionArea.bottom)
        if (right - left < budget.minVisibleBoundsPx || bottom - top < budget.minVisibleBoundsPx) {
            return null
        }
        return Rect(left, top, right, bottom)
    }

    private fun looksSpoofedBounds(node: SemanticNode, displayWidth: Int, displayHeight: Int): Boolean {
        if (node.right <= node.left || node.bottom <= node.top) return true
        // Completely offscreen node claiming visible content.
        return node.right <= 0 || node.bottom <= 0 || node.left >= displayWidth || node.top >= displayHeight
    }

    private fun boundsOverlapSignificantly(a: Rect, b: Rect): Boolean {
        val ix = min(a.right, b.right) - max(a.left, b.left)
        val iy = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (ix <= 0 || iy <= 0) return false
        val inter = ix.toLong() * iy.toLong()
        val smaller = min(a.width().toLong() * a.height().toLong(), b.width().toLong() * b.height().toLong())
        return smaller > 0L && inter.toDouble() / smaller.toDouble() >= 0.5
    }

    private fun scoreCandidateText(raw: String?, normalizedTarget: String, maxTextLength: Int): Double {
        val candidate = normalizeText(raw, maxTextLength)
        if (candidate.isEmpty()) return 0.0
        if (candidate == normalizedTarget) return 1.0
        if (candidate.contains(normalizedTarget)) {
            return (normalizedTarget.length.toDouble() / candidate.length.toDouble()).coerceIn(0.5, 0.99)
        }
        val distance = boundedLevenshtein(candidate, normalizedTarget)
        val maxLen = max(candidate.length, normalizedTarget.length)
        return (1.0 - distance.toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
    }

    private fun normalizeText(raw: String?, maxTextLength: Int): String {
        if (raw.isNullOrBlank()) return ""
        val capped = if (raw.length > maxTextLength) raw.substring(0, maxTextLength) else raw
        val sb = StringBuilder(capped.length)
        var lastWasSpace = true
        for (c in capped) {
            if (c.isWhitespace()) {
                if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
            } else {
                sb.append(c.lowercaseChar())
                lastWasSpace = false
            }
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') sb.setLength(sb.length - 1)
        return sb.toString()
    }

    private fun boundedLevenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val shorter = if (a.length <= b.length) a else b
        val longer = if (a.length <= b.length) b else a
        var prev = IntArray(shorter.length + 1) { it }
        var curr = IntArray(shorter.length + 1)
        for (i in 1..longer.length) {
            curr[0] = i
            val lc = longer[i - 1]
            for (j in 1..shorter.length) {
                val cost = if (lc == shorter[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[shorter.length]
    }

    /**
     * Local number parser aligned with Macrion's native OCR number parser rules
     * (`AUTO`, `DOT_DECIMAL`, `COMMA_DECIMAL`).
     */
    fun parseSemanticNumber(
        raw: String?,
        format: NumberFormatType,
        maxTextLength: Int = 512,
    ): Double? {
        if (raw.isNullOrEmpty()) return null
        if (raw.length > maxTextLength) return null

        var start = 0
        var end = raw.length
        var strippedLeadingParen = false
        var strippedTrailingParen = false
        while (start < end && isOuterNoise(raw[start])) {
            if (raw[start] == '(') strippedLeadingParen = true
            start++
        }
        while (end > start && isOuterNoise(raw[end - 1])) {
            if (raw[end - 1] == ')') strippedTrailingParen = true
            end--
        }
        if (start >= end) return null

        var text = raw.substring(start, end)
        var sign = ""
        if (text[0] == '+' || text[0] == '-') {
            sign = text.substring(0, 1)
            text = text.substring(1)
        }
        if (sign.isEmpty() && strippedLeadingParen && strippedTrailingParen) return null
        if (text.isEmpty()) return null
        for (c in text) {
            if (c !in '0'..'9' && c != '.' && c != ',' && c != ' ') return null
        }

        val spaceGrouped = text.indexOf(' ') >= 0
        if (spaceGrouped) {
            val decIdx = text.indexOfAny(charArrayOf('.', ','))
            val intPart = if (decIdx >= 0) text.substring(0, decIdx) else text
            if (!isGrouped(intPart, ' ')) return null
            if (decIdx >= 0 && !isAllDigits(text.substring(decIdx + 1))) return null
            text = text.replace(" ", "")
        }

        var decimal: Char = when (format) {
            NumberFormatType.DOT_DECIMAL -> '.'
            NumberFormatType.COMMA_DECIMAL -> ','
            NumberFormatType.AUTO -> '\u0000'
        }
        if (format == NumberFormatType.AUTO) {
            val dot = text.lastIndexOf('.')
            val comma = text.lastIndexOf(',')
            when {
                dot >= 0 && comma >= 0 -> decimal = if (dot > comma) '.' else ','
                comma >= 0 -> {
                    val legacyGrouping = !spaceGrouped && (comma > 0 || sign.isNotEmpty()) && (text.length - comma - 1 == 3)
                    if (legacyGrouping && comma == text.indexOf(',')) {
                        text = text.removeRange(comma, comma + 1)
                    } else {
                        decimal = if (legacyGrouping) '.' else ','
                    }
                }
                dot >= 0 -> {
                    decimal = if (dot == text.indexOf('.')) '.' else ','
                }
            }
        }

        if (decimal != '\u0000') {
            val grouping = if (decimal == '.') ',' else '.'
            if (text.count { it == decimal } > 1) return null
            val pos = text.indexOf(decimal)
            val hasDecimal = pos >= 0
            var integer = if (hasDecimal) text.substring(0, pos) else text
            val fraction = if (hasDecimal) text.substring(pos + 1) else ""
            if (integer.indexOf(grouping) >= 0) {
                if (!isGrouped(integer, grouping)) return null
                integer = integer.replace(grouping.toString(), "")
            }
            if ((integer.isNotEmpty() && !isAllDigits(integer)) ||
                (hasDecimal && !isAllDigits(fraction)) ||
                (!hasDecimal && integer.isEmpty())
            ) return null
            text = if (hasDecimal) "$integer.$fraction" else integer
        } else if (!isAllDigits(text)) {
            return null
        }

        val parsed = (sign + text).toDoubleOrNull() ?: return null
        return parsed.takeIf { it.isFinite() }
    }

    private fun isOuterNoise(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\u000c' || c == '\u000b' ||
            c == '(' || c == ')' || c == '[' || c == ']' || c == '{' || c == '}' || c == '|'

    private fun isAllDigits(s: String): Boolean = s.isNotEmpty() && s.all { it in '0'..'9' }

    private fun isGrouped(value: String, separator: Char): Boolean {
        val first = value.indexOf(separator)
        if (first <= 0 || first > 3 || !isAllDigits(value.substring(0, first))) return false
        var start = first + 1
        while (true) {
            val end = value.indexOf(separator, start)
            val group = if (end < 0) value.substring(start) else value.substring(start, end)
            if (group.length != 3 || !isAllDigits(group)) return false
            if (end < 0) return true
            start = end + 1
        }
    }

    private fun fallback(
        reason: SemanticFallbackReason,
        sensitiveSkipped: Int = 0,
        spoofedRejected: Int = 0,
    ): SemanticMatchResult = SemanticMatchResult(
        isDetected = false,
        detectionSource = DetectionSource.NATIVE_SEMANTIC,
        fallbackReason = reason,
        sensitiveSkipped = sensitiveSkipped,
        spoofedRejected = spoofedRejected,
    )

    private data class VisibleCandidate(
        val node: SemanticNode,
        val bounds: Rect,
        val score: Double,
    )

    private data class NumberCandidate(
        val node: SemanticNode,
        val bounds: Rect,
        val value: Double,
    )
}
