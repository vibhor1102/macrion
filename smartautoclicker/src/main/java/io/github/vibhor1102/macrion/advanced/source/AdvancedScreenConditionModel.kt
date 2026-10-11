/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

internal enum class AdvancedScreenConditionKind { IMAGE, COLOR, TEXT, NUMBER, ALL, ANY, NOT }

internal enum class AdvancedScreenConditionIssue {
    EMPTY_GROUP, INVALID_TARGET, DUPLICATE_ALIAS, TOO_DEEP, TOO_LARGE, INVALID_OPTIONS,
}

internal fun PythonSourceImageCondition.advancedConditionKind(): AdvancedScreenConditionKind = when (this) {
    is PythonSourceImageCondition.Image -> AdvancedScreenConditionKind.IMAGE
    is PythonSourceImageCondition.Color -> AdvancedScreenConditionKind.COLOR
    is PythonSourceImageCondition.Text -> AdvancedScreenConditionKind.TEXT
    is PythonSourceImageCondition.Number -> AdvancedScreenConditionKind.NUMBER
    is PythonSourceImageCondition.All -> AdvancedScreenConditionKind.ALL
    is PythonSourceImageCondition.Any -> AdvancedScreenConditionKind.ANY
    is PythonSourceImageCondition.Not -> AdvancedScreenConditionKind.NOT
}

internal fun PythonSourceImageCondition.advancedConditionChildren(): List<PythonSourceImageCondition> = when (this) {
    is PythonSourceImageCondition.All -> children
    is PythonSourceImageCondition.Any -> children
    is PythonSourceImageCondition.Not -> listOf(child)
    else -> emptyList()
}

internal fun PythonSourceImageCondition.advancedConditionAliases(): Set<String> {
    val aliases = linkedSetOf<String>()
    val pending = ArrayDeque<PythonSourceImageCondition>()
    pending.addLast(this)
    while (pending.isNotEmpty()) {
        val condition = pending.removeFirst()
        when (condition) {
            is PythonSourceImageCondition.Image -> aliases.add(condition.alias)
            is PythonSourceImageCondition.Color -> aliases.add(condition.alias)
            is PythonSourceImageCondition.Text -> aliases.add(condition.alias)
            is PythonSourceImageCondition.Number -> aliases.add(condition.alias)
            else -> pending.addAll(condition.advancedConditionChildren())
        }
    }
    return aliases
}

/** Validate the whole composed condition, including parent groups around a child being edited. */
internal fun PythonSourceImageCondition.advancedConditionIssue(): AdvancedScreenConditionIssue? {
    var remaining = 64
    val aliases = mutableSetOf<String>()

    fun leafIssue(alias: String, target: String, optionsValid: Boolean): AdvancedScreenConditionIssue? = when {
        alias.isEmpty() -> AdvancedScreenConditionIssue.INVALID_OPTIONS
        target.isEmpty() -> AdvancedScreenConditionIssue.INVALID_TARGET
        !aliases.add(alias) -> AdvancedScreenConditionIssue.DUPLICATE_ALIAS
        !optionsValid -> AdvancedScreenConditionIssue.INVALID_OPTIONS
        else -> null
    }

    fun visit(condition: PythonSourceImageCondition, depth: Int): AdvancedScreenConditionIssue? {
        remaining--
        if (depth > 8) return AdvancedScreenConditionIssue.TOO_DEEP
        if (remaining < 0) return AdvancedScreenConditionIssue.TOO_LARGE

        when (condition) {
            is PythonSourceImageCondition.Image -> return leafIssue(condition.alias, condition.targetId,
                condition.threshold == null || condition.threshold in 1..20)
            is PythonSourceImageCondition.Color -> return leafIssue(condition.alias, condition.targetId,
                condition.threshold == null || condition.threshold in 1..20)
            is PythonSourceImageCondition.Number -> return leafIssue(condition.alias, condition.targetId, true)
            is PythonSourceImageCondition.Text -> return leafIssue(condition.alias, condition.targetId,
                condition.minSimilarity == null || condition.minSimilarity in 80..95)
            else -> {
                val children = condition.advancedConditionChildren()
                if (children.isEmpty()) return AdvancedScreenConditionIssue.EMPTY_GROUP
                for (child in children) visit(child, depth + 1)?.let { return it }
                return null
            }
        }
    }

    // PythonSourceRegion already enforces nonnegative, ordered Int pixel bounds.
    return visit(this, 1)
}

internal fun nextAdvancedConditionAlias(used: Set<String>): String {
    var index = 1
    while ("target_$index" in used) index++
    return "target_$index"
}

/** A leaf shares the existing immediate target editor; waits belong to the enclosing value. */
internal fun advancedConditionFromValue(alias: String, value: PythonSourceValue): PythonSourceImageCondition? =
    when (value) {
        is PythonSourceValue.ImageCheck -> PythonSourceImageCondition.Image(alias, value.targetId,
            value.threshold, value.region)
        is PythonSourceValue.ColorCheck -> PythonSourceImageCondition.Color(alias, value.targetId,
            value.threshold, value.region)
        is PythonSourceValue.NumberCheck -> PythonSourceImageCondition.Number(alias, value.targetId)
        is PythonSourceValue.TextCheck -> PythonSourceImageCondition.Text(alias, value.targetId,
            value.minSimilarity, value.region)
        else -> null
    }

internal fun PythonSourceImageCondition.advancedConditionLeafValue(): PythonSourceValue? = when (this) {
    is PythonSourceImageCondition.Image -> PythonSourceValue.ImageCheck(targetId, threshold, region)
    is PythonSourceImageCondition.Color -> PythonSourceValue.ColorCheck(targetId, threshold, region)
    is PythonSourceImageCondition.Number -> PythonSourceValue.NumberCheck(targetId)
    is PythonSourceImageCondition.Text -> PythonSourceValue.TextCheck(targetId, minSimilarity, region)
    else -> null
}
