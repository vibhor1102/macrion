/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import java.text.Normalizer

/** Transient editor identities never replace the parser-owned source ids used for editing. */
data class AdvancedEditorUnit(
    val key: String,
    val title: String,
    val functionName: String?,
    val routineLabels: List<String>,
    val statement: PythonSourceStatement?,
    val block: PythonSourceBlock,
)

enum class AdvancedEditorSymbol {
    IF, REPEAT, WHILE, FOR_EACH, FUNCTION, GROUP, TAP, SWIPE, WAIT, REPORT,
    TEXT, SYSTEM, EXTERNAL, SOUND, SCREENSHOT, INTENT,
    START_ROUTINE, PARALLEL, STOP, ASSIGN, CALL, RETURN, BREAK, CONTINUE, IMPORT, CODE,
}

/** One flat list allows nested guides without nesting scrolling containers. */
sealed interface AdvancedEditorOutlineRow {
    val key: String
    val depth: Int
    val ancestorKeys: List<String>

    data class Step(
        override val key: String,
        val statement: PythonSourceStatement,
        val parentBlock: PythonSourceBlock,
        val blockKey: String,
        override val depth: Int,
        val summary: String,
        val symbol: AdvancedEditorSymbol,
        val expanded: Boolean,
        override val ancestorKeys: List<String>,
    ) : AdvancedEditorOutlineRow

    data class Branch(
        override val key: String,
        val label: String,
        val owner: PythonSourceStatement,
        val block: PythonSourceBlock,
        val blockKey: String,
        override val depth: Int,
        override val ancestorKeys: List<String>,
    ) : AdvancedEditorOutlineRow

    data class Add(
        override val key: String,
        val block: PythonSourceBlock,
        val blockKey: String,
        override val depth: Int,
        override val ancestorKeys: List<String>,
    ) : AdvancedEditorOutlineRow
}

data class AdvancedEditorOutlineAncestor(
    val title: String,
    val blockKey: String,
    val block: PythonSourceBlock,
    val owner: PythonSourceStatement?,
)

data class AdvancedEditorOutlineState(
    val units: List<AdvancedEditorUnit> = emptyList(),
    val selectedUnit: AdvancedEditorUnit? = null,
    val rows: List<AdvancedEditorOutlineRow> = emptyList(),
    val focusPath: List<AdvancedEditorOutlineAncestor> = emptyList(),
    val collapsedKeys: Set<String> = emptySet(),
)

/**
 * A disposable view of the exact current Python analysis. Node keys follow source ranges rather
 * than positional AST ids. Callers should supply the trusted edit receipt after a visual edit;
 * arbitrary source changes deliberately lose ambiguous identities instead of collapsing a
 * different identical sibling. Invalid typing retains private navigation state until parsing
 * succeeds again, but never exposes stale statements as editable rows.
 */
class AdvancedEditorOutlineController {
    private var identityAnalysis: PythonSourceAnalysis? = null
    private var currentSourceValid = false
    private var statementKeys: Map<String, String> = emptyMap()
    private var blockKeys: Map<String, String> = emptyMap()
    private var nextKey = 0L
    private var selectedKey: String? = null
    private var unitExplicitlySelected = false
    private var focusedKey: String? = null
    private var collapsed = emptySet<String>()
    private var units = emptyList<AdvancedEditorUnit>()

    var state: AdvancedEditorOutlineState = AdvancedEditorOutlineState()
        private set

    fun update(
        analysis: PythonSourceAnalysis,
        sourcePatch: PythonSourceTextPatch? = null,
        movedStatementId: String? = null,
        moveDirection: Int = 0,
    ): AdvancedEditorOutlineState {
        currentSourceValid = analysis.valid
        if (!analysis.valid) {
            state = AdvancedEditorOutlineState(collapsedKeys = collapsed)
            return state
        }
        val root = analysis.rootBlock ?: PythonSourceBlock("Program", analysis.statements, "statement")
        val old = identityAnalysis
        val oldNodes = old?.let { indexedStatements(it, statementKeys, blockKeys) }.orEmpty()
        val edit = old?.let { SourceEdit.between(it.source, analysis.source, sourcePatch) }
        val forced = if (old != null && movedStatementId != null && edit?.trusted == true) {
            movedPairs(old, analysis, movedStatementId, moveDirection)
        } else emptyMap()
        val candidates = oldNodes.groupBy { node ->
            edit?.map(node.statement.span)?.let { node.statement.kind to it }
        }
        // A suite appended after its last physical line extends the owner's AST span even
        // though the receipt starts just beyond the old AST end. Its unchanged start still
        // identifies the owner, but only for a verified visual edit, never arbitrary typing.
        val containerCandidates = oldNodes.filter { it.statement.blocks.isNotEmpty() }
            .groupBy { node -> edit?.mapStart(node.statement.span)?.let { node.statement.kind to it } }
        val newStatements = mutableMapOf<String, String>()
        val newBlocks = mutableMapOf<String, String>()
        val usedKeys = mutableSetOf<String>()

        fun visit(block: PythonSourceBlock, parentKey: String) {
            newBlocks[block.id] = parentKey
            block.statements.forEach { statement ->
                val forcedNode = forced[statement.id]?.let { id -> oldNodes.singleOrNull { it.statement.id == id } }
                val matches = candidates[statement.kind to statement.span].orEmpty().filter { node ->
                    node.parentKey == parentKey && node.key !in usedKeys &&
                        edit?.canRetain(node.statement, statement, old!!.source, analysis.source) == true
                }
                val containers = if (edit?.trusted == true) {
                    containerCandidates[statement.kind to statement.span.start].orEmpty().filter { node ->
                        node.parentKey == parentKey && node.key !in usedKeys &&
                            edit.canRetainContainer(node.statement, statement, old!!.source, analysis.source)
                    }
                } else emptyList()
                val retained = forcedNode?.takeIf { it.parentKey == parentKey && it.key !in usedKeys }
                    ?: matches.singleOrNull() ?: containers.singleOrNull()
                val key = retained?.key ?: "step:${nextKey++}"
                usedKeys += key
                newStatements[statement.id] = key
                statement.blocks.forEachIndexed { index, child ->
                    visit(child, "$key/block:${blockSlot(statement, child, index)}")
                }
            }
        }
        visit(root, PROGRAM_BLOCK_KEY)
        statementKeys = newStatements
        blockKeys = newBlocks
        identityAnalysis = analysis.copy(rootBlock = root)
        collapsed = collapsed.intersect(usedKeys)
        units = buildUnits(root)
        if (units.none { it.key == selectedKey } ||
            (selectedKey == PROGRAM_KEY && !unitExplicitlySelected && units.any { it.routineLabels.isNotEmpty() || it.statement?.flowLabel != null })) {
            selectedKey = units.firstOrNull { it.routineLabels.isNotEmpty() }?.key
                ?: units.firstOrNull { it.functionName != null }?.key ?: PROGRAM_KEY
            focusedKey = null
        }
        return rebuild()
    }

    fun selectUnit(key: String): AdvancedEditorOutlineState {
        if (units.any { it.key == key }) {
            unitExplicitlySelected = true
        }
        if (units.any { it.key == key } && selectedKey != key) {
            selectedKey = key
            focusedKey = null
        }
        return rebuild()
    }

    fun toggleCollapsed(stepKey: String): AdvancedEditorOutlineState {
        val statement = identityAnalysis?.let { findStatement(it.statements, stepKey) }
        if (statement?.blocks?.isNotEmpty() == true) {
            collapsed = if (stepKey in collapsed) collapsed - stepKey else collapsed + stepKey
        }
        return rebuild()
    }

    fun focusBlock(blockKey: String): AdvancedEditorOutlineState {
        val unit = units.firstOrNull { it.key == selectedKey }
        if (unit != null && pathToBlock(unit, blockKey) != null) focusedKey = blockKey
        return rebuild()
    }

    fun clearFocus(): AdvancedEditorOutlineState {
        focusedKey = null
        return rebuild()
    }

    private fun rebuild(): AdvancedEditorOutlineState {
        if (!currentSourceValid) {
            state = AdvancedEditorOutlineState(collapsedKeys = collapsed)
            return state
        }
        val selected = units.firstOrNull { it.key == selectedKey }
        if (selected == null) {
            state = AdvancedEditorOutlineState(units = units, collapsedKeys = collapsed)
            return state
        }
        val path = focusedKey?.let { pathToBlock(selected, it) }
        if (path == null) focusedKey = null
        val block = path?.lastOrNull()?.block ?: selected.block
        val rows = mutableListOf<AdvancedEditorOutlineRow>()

        fun flatten(body: PythonSourceBlock, depth: Int, ancestors: List<String>) {
            val bodyKey = blockKeys.getValue(body.id)
            val content = if (body === selected.block && selected.statement?.flowLabel != null) body.statements.drop(1) else body.statements
            val statements = content.filter { it.kind != "Pass" }
            statements.forEach { statement ->
                val key = statementKeys.getValue(statement.id)
                val expanded = statement.blocks.isNotEmpty() && key !in collapsed
                val (symbol, summary) = describe(statement, body)
                rows += AdvancedEditorOutlineRow.Step(key, statement, body, bodyKey, depth, statement.name ?: summary, symbol,
                    expanded, ancestors)
                val guarded = statement.executionGroup?.let {
                    statement.blocks.singleOrNull()?.statements?.singleOrNull()?.takeIf { guard ->
                        isAdmissionGuard(guard) && statement.expressions.any { expression ->
                            expression.id.endsWith("/expression/entry_predicate") }
                    }
                }
                val children = guarded?.blocks ?: statement.blocks
                if (expanded) children.forEachIndexed { index, child ->
                    val childKey = blockKeys.getValue(child.id)
                    if (index > 0 || child.label != "Body") {
                        rows += AdvancedEditorOutlineRow.Branch("$childKey/header", branchLabel(statement, child), statement, child,
                            childKey, depth, ancestors)
                    }
                    flatten(child, depth + 1, ancestors + key)
                }
            }
            if (body.canInsert) rows += AdvancedEditorOutlineRow.Add("$bodyKey/add", body, bodyKey, depth, ancestors)
        }
        flatten(block, 0, emptyList())
        state = AdvancedEditorOutlineState(units, selected, rows, path.orEmpty(), collapsed)
        return state
    }

    private fun buildUnits(root: PythonSourceBlock): List<AdvancedEditorUnit> {
        val launches = root.statements.mapNotNull { statement ->
            if (statement.kind != "Expr" || !macroCall.matchesAt(statement.title, 0) ||
                macroCall.find(statement.title)?.groupValues?.get(1) != "start_routine") return@mapNotNull null
            val name = statement.expressions.firstOrNull { it.id.endsWith("/argument/1") }?.value
                as? PythonSourceValue.Reference ?: return@mapNotNull null
            val label = statement.expressions.firstOrNull { it.id.endsWith("/argument/0") }?.value
                as? PythonSourceValue.TextLiteral ?: return@mapNotNull null
            name.name to label.value
        }.groupBy({ it.first }, { it.second })
        return listOf(AdvancedEditorUnit(PROGRAM_KEY, "program.py", null, emptyList(), null, root)) +
            root.statements.mapNotNull { statement ->
                if (statement.kind !in functionKinds) return@mapNotNull null
                val name = functionHeader.find(statement.title)?.groupValues?.get(1)
                    ?.let { Normalizer.normalize(it, Normalizer.Form.NFKC) } ?: return@mapNotNull null
                val body = statement.blocks.firstOrNull { it.label == "Body" } ?: return@mapNotNull null
                val labels = launches[name].orEmpty().distinct()
                AdvancedEditorUnit(statementKeys.getValue(statement.id), statement.name ?: labels.firstOrNull() ?: statement.flowLabel?.takeIf(String::isNotBlank) ?: name,
                    name, labels, statement, body)
            }
    }

    private fun pathToBlock(unit: AdvancedEditorUnit, requestedKey: String): List<AdvancedEditorOutlineAncestor>? {
        val root = AdvancedEditorOutlineAncestor(unit.title, blockKeys.getValue(unit.block.id), unit.block, unit.statement)
        fun visit(block: PythonSourceBlock, path: List<AdvancedEditorOutlineAncestor>): List<AdvancedEditorOutlineAncestor>? {
            if (blockKeys[block.id] == requestedKey) return path
            block.statements.forEach { statement ->
                statement.blocks.forEach { child ->
                    val title = describe(statement, block).second.let { if (child.label == "Body") it else "$it · ${branchLabel(statement, child)}" }
                    val found = visit(child, path + AdvancedEditorOutlineAncestor(title,
                        blockKeys.getValue(child.id), child, statement))
                    if (found != null) return found
                }
            }
            return null
        }
        return visit(unit.block, listOf(root))
    }

    private fun findStatement(statements: List<PythonSourceStatement>, key: String): PythonSourceStatement? {
        statements.forEach { statement ->
            if (statementKeys[statement.id] == key) return statement
            statement.blocks.forEach { findStatement(it.statements, key)?.let { found -> return found } }
        }
        return null
    }

    private fun describe(statement: PythonSourceStatement, parentBlock: PythonSourceBlock): Pair<AdvancedEditorSymbol, String> {
        fun value(path: String): PythonSourceValue? = statement.expressions.firstOrNull { it.id.endsWith("/$path") }?.value
        fun short(value: PythonSourceValue?): String = when (value) {
            is PythonSourceValue.Reference -> value.name
            is PythonSourceValue.Setting -> value.key
            is PythonSourceValue.TextLiteral -> value.value
            is PythonSourceValue.IntegerLiteral -> value.value.toString()
            is PythonSourceValue.DecimalLiteral -> value.value.toString()
            is PythonSourceValue.BooleanLiteral -> value.value.toString()
            is PythonSourceValue.ImageCheck -> value.targetId
            is PythonSourceValue.ImageWait -> value.targetId
            is PythonSourceValue.ColorCheck -> value.targetId
            is PythonSourceValue.ColorWait -> value.targetId
            is PythonSourceValue.NumberCheck -> value.targetId
            is PythonSourceValue.NumberWait -> value.targetId
            is PythonSourceValue.TextCheck -> value.targetId
            is PythonSourceValue.TextWait -> value.targetId
            else -> ""
        }
        fun summary(label: String, detail: String = "") = if (detail.isBlank()) label else "$label $detail"
        val title = statement.title.trim()
        return when (statement.kind) {
            "If" -> AdvancedEditorSymbol.IF to if (isAdmissionGuard(statement)) "Run" else summary("If", short(value("test")))
            "While" -> AdvancedEditorSymbol.WHILE to summary("While", short(value("test")))
            "For", "AsyncFor" -> if (value("count") != null) {
                AdvancedEditorSymbol.REPEAT to summary("Repeat", short(value("count")))
            } else AdvancedEditorSymbol.FOR_EACH to "For each"
            "FunctionDef", "AsyncFunctionDef" -> AdvancedEditorSymbol.FUNCTION to
                (functionHeader.find(title)?.groupValues?.get(1) ?: "Function")
            "With", "AsyncWith" -> if (statement.executionGroup != null && statement.expressions.any { it.id.endsWith("/expression/entry_predicate") })
                AdvancedEditorSymbol.IF to "If"
            else AdvancedEditorSymbol.GROUP to (statement.executionGroup?.name ?: statement.fields.firstOrNull { it.kind == "text" }?.displayValue ?: "Group")
            "Try" -> AdvancedEditorSymbol.CODE to if (statement.blocks.any { it.label == "Except macro.GroupCancelled" })
                "Handle cancellation" else title
            "Assign", "AnnAssign", "AugAssign" -> AdvancedEditorSymbol.ASSIGN to
                summary("Set", title.substringBefore('=').substringBefore(':').trim().removeSuffix("+").trim())
            "Return" -> AdvancedEditorSymbol.RETURN to "Return"
            "Break" -> AdvancedEditorSymbol.BREAK to "Break"
            "Continue" -> AdvancedEditorSymbol.CONTINUE to "Continue"
            "Import", "ImportFrom" -> AdvancedEditorSymbol.IMPORT to "Import"
            "Expr" -> when (macroCall.find(title)?.takeIf { it.range.first == 0 }?.groupValues?.get(1)) {
                "tap" -> {
                    val target = statement.matchedTap?.let { tap ->
                        parentBlock.imageResults.singleOrNull { result ->
                            result.binding == tap.binding && result.alias == tap.alias
                        }?.targetId
                    }
                    AdvancedEditorSymbol.TAP to summary("Click", target ?: short(value("argument/0")))
                }
                "write_text" -> AdvancedEditorSymbol.TEXT to summary("Write text", short(value("keyword/text") ?: value("argument/0")))
                "system_action" -> AdvancedEditorSymbol.SYSTEM to summary("System action", short(value("keyword/action") ?: value("argument/0")))
                "external_action" -> AdvancedEditorSymbol.EXTERNAL to summary("External action", short(value("keyword/name") ?: value("argument/0")))
                "notify" -> AdvancedEditorSymbol.REPORT to summary("Notification", short(value("keyword/title") ?: value("argument/0")))
                "play_sound" -> AdvancedEditorSymbol.SOUND to "Play sound"
                "capture_screenshot" -> AdvancedEditorSymbol.SCREENSHOT to "Capture screenshot"
                "send_intent" -> AdvancedEditorSymbol.INTENT to summary("Intent", short(value("keyword/action") ?: value("argument/0")))
                "swipe" -> AdvancedEditorSymbol.SWIPE to "Swipe"
                "gesture" -> AdvancedEditorSymbol.SWIPE to "Recorded gesture"
                "sleep", "wait_for" -> AdvancedEditorSymbol.WAIT to "Wait"
                "report" -> AdvancedEditorSymbol.REPORT to summary("Report", short(value("argument/0")))
                "start_routine" -> AdvancedEditorSymbol.START_ROUTINE to summary("Start", short(value("argument/0")))
                "parallel" -> AdvancedEditorSymbol.PARALLEL to summary("Parallel", short(value("argument/0")))
                "stop_macro" -> AdvancedEditorSymbol.STOP to "Stop macro"
                else -> AdvancedEditorSymbol.CALL to title.substringBefore('(').takeIf { it != title }.orEmpty()
                    .ifBlank { title }
            }
            else -> AdvancedEditorSymbol.CODE to title
        }
    }

    /** Only the parser's positive scoped-result metadata identifies a generated admission guard. */
    private fun isAdmissionGuard(statement: PythonSourceStatement): Boolean = statement.kind == "If" &&
        statement.blocks.firstOrNull { it.label == "Body" }?.entryResults.orEmpty().any { result ->
            statement.title.trim() == "if ${result.binding}.allowed:"
        }

    private fun branchLabel(owner: PythonSourceStatement, block: PythonSourceBlock): String =
        if (block.label == "Else" && isAdmissionGuard(owner)) "Skipped" else block.label

    private data class IndexedStatement(val statement: PythonSourceStatement, val key: String, val parentKey: String)

    private fun indexedStatements(
        analysis: PythonSourceAnalysis,
        keys: Map<String, String>,
        blocks: Map<String, String>,
    ): List<IndexedStatement> = buildList {
        fun visit(block: PythonSourceBlock) {
            block.statements.forEach { statement ->
                keys[statement.id]?.let { add(IndexedStatement(statement, it, blocks[block.id] ?: PROGRAM_BLOCK_KEY)) }
                statement.blocks.forEach(::visit)
            }
        }
        visit(analysis.rootBlock ?: PythonSourceBlock("Program", analysis.statements, "statement"))
    }

    /** A verified sibling move pairs subtrees explicitly; identical source text cannot identify it. */
    private fun movedPairs(
        old: PythonSourceAnalysis,
        new: PythonSourceAnalysis,
        movedId: String,
        direction: Int,
    ): Map<String, String> {
        if (direction != -1 && direction != 1) return emptyMap()
        fun blocks(analysis: PythonSourceAnalysis): List<PythonSourceBlock> = buildList {
            fun visit(block: PythonSourceBlock) {
                add(block)
                block.statements.forEach { it.blocks.forEach(::visit) }
            }
            visit(analysis.rootBlock ?: PythonSourceBlock("Program", analysis.statements, "statement"))
        }
        val oldParent = blocks(old).singleOrNull { block -> block.statements.any { it.id == movedId } }
            ?: return emptyMap()
        val index = oldParent.statements.indexOfFirst { it.id == movedId }
        val neighbor = index + direction
        if (neighbor !in oldParent.statements.indices) return emptyMap()
        val newParent = blocks(new).singleOrNull { it.id == oldParent.id } ?: return emptyMap()
        if (newParent.statements.size != oldParent.statements.size) return emptyMap()
        val result = mutableMapOf<String, String>()
        fun pair(before: PythonSourceStatement, after: PythonSourceStatement): Boolean {
            if (before.kind != after.kind || before.blocks.size != after.blocks.size ||
                sourceText(old.source, before.span) != sourceText(new.source, after.span)) return false
            result[after.id] = before.id
            before.blocks.zip(after.blocks).forEach { (oldBlock, newBlock) ->
                if (oldBlock.statements.size != newBlock.statements.size) return false
                oldBlock.statements.zip(newBlock.statements).forEach { (a, b) -> if (!pair(a, b)) return false }
            }
            return true
        }
        if (!pair(oldParent.statements[index], newParent.statements[neighbor]) ||
            !pair(oldParent.statements[neighbor], newParent.statements[index])) return emptyMap()
        return result
    }

    private data class SourceEdit(val start: Int, val oldEnd: Int, val newEnd: Int, val trusted: Boolean) {
        private val delta get() = newEnd - oldEnd

        fun map(span: PythonSourceSpan): PythonSourceSpan? = when {
            span.start >= oldEnd -> PythonSourceSpan(span.start + delta, span.end + delta)
            span.end <= start -> span
            span.start <= start && span.end >= oldEnd && (span.start < start || span.end > oldEnd) ->
                PythonSourceSpan(span.start, span.end + delta)
            else -> null
        }

        fun mapStart(span: PythonSourceSpan): Int? = when {
            span.start >= oldEnd -> span.start + delta
            span.start < start -> span.start
            else -> null
        }

        fun canRetainContainer(
            old: PythonSourceStatement,
            new: PythonSourceStatement,
            oldSource: String,
            newSource: String,
        ): Boolean {
            if (!trusted || old.span.start >= start || new.blocks.isEmpty()) return false
            val prefixEnd = minOf(start, old.span.end)
            val prefix = sourceText(oldSource, PythonSourceSpan(old.span.start, prefixEnd)) ?: return false
            val containsEdit = new.span.end >= newEnd || (new.span.end >= start &&
                sourceText(newSource, PythonSourceSpan(new.span.end, newEnd))?.isBlank() == true)
            return containsEdit &&
                sourceText(newSource, PythonSourceSpan(new.span.start, new.span.start + prefix.length)) == prefix
        }

        fun canRetain(
            old: PythonSourceStatement,
            new: PythonSourceStatement,
            oldSource: String,
            newSource: String,
        ): Boolean = if (old.span.start >= oldEnd || old.span.end <= start) {
            sourceText(oldSource, old.span) == sourceText(newSource, new.span)
        } else old.blocks.isNotEmpty() &&
            (old.span.start < start || old.span.end > oldEnd)

        companion object {
            fun between(old: String, new: String, receipt: PythonSourceTextPatch?): SourceEdit {
                if (receipt != null && receipt.span.start >= 0 && receipt.span.end >= receipt.span.start &&
                    receipt.span.end <= old.length && sourceText(old, receipt.span) == receipt.expectedText &&
                    old.replaceRange(receipt.span.start, receipt.span.end, receipt.replacementText) == new) {
                    return SourceEdit(receipt.span.start, receipt.span.end,
                        receipt.span.start + receipt.replacementText.length, trusted = true)
                }
                if (old == new) return SourceEdit(old.length, old.length, new.length, trusted = false)
                var prefix = 0
                while (prefix < old.length && prefix < new.length && old[prefix] == new[prefix]) prefix++
                var suffix = 0
                while (suffix < old.length && suffix < new.length &&
                    old[old.lastIndex - suffix] == new[new.lastIndex - suffix]) suffix++
                // Overlapping matches allow several equally valid insertion locations. Only ranges
                // guaranteed unchanged under every such alignment are safe to retain.
                val safePrefix = minOf(prefix, old.length - suffix, new.length - suffix)
                val safeSuffix = minOf(suffix, old.length - prefix, new.length - prefix)
                return SourceEdit(safePrefix, old.length - safeSuffix, new.length - safeSuffix, trusted = false)
            }
        }
    }

    companion object {
        private const val PROGRAM_KEY = "program"
        private const val PROGRAM_BLOCK_KEY = "program/body"
        private val functionKinds = setOf("FunctionDef", "AsyncFunctionDef")
        private val functionHeader = Regex("^(?:async\\s+)?def\\s+([^\\s(\\[]+)")
        private val macroCall = Regex("macro\\.([a-z_]+)\\s*\\(")
        private fun blockSlot(statement: PythonSourceStatement, block: PythonSourceBlock, index: Int): String =
            block.id.removePrefix(statement.id).takeIf { it.isNotBlank() && it != block.id }
                ?: "${block.label}:$index"
        private fun sourceText(source: String, span: PythonSourceSpan): String? =
            if (span.start >= 0 && span.end >= span.start && span.end <= source.length) source.substring(span.start, span.end)
            else null
    }
}
