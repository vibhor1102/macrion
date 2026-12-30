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
package io.github.vibhor1102.macrion.feature.smart.config.data.base

import io.github.vibhor1102.macrion.core.base.interfaces.Prioritizable
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedElementState
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedListState

/**
 * Feature flags for experimental reactive editor state optimizations.
 *
 * All flags default to `false` so existing behavior is preserved until device verification.
 */
internal object EditorReactiveOptimizations {
    @Volatile
    var incrementalEditorStateEnabled: Boolean = false
}

/**
 * Thread-safe incremental tracker for [EditedListState].
 *
 * Exploits immutable domain model references (`===`) so single-item edits inside a large scenario
 * only re-check equality and validity on the modified slot(s), reusing unchanged validity snapshots
 * and avoiding O(N) deep recursive structural equality (`ref != edit`) on every emission.
 */
internal class IncrementalListStateTracker<Item, Parent>(
    private val canBeEmpty: Boolean,
    private val itemCanBeSaved: (Item?, Parent?) -> Boolean,
    private val parentAffectsValidity: (Parent?, Parent?) -> Boolean = { old, new -> old != new },
) {
    private var lastRef: List<Item>? = null
    private var lastEdit: List<Item>? = null
    private var lastParent: Parent? = null
    private var hasLastParent: Boolean = false
    private var lastState: EditedListState<Item>? = null
    private var lastValidity: List<Boolean> = emptyList()
    private var lastSlotDiffers: BooleanArray = EMPTY_BOOLEANS
    private var changedCount: Int = 0
    private var invalidCount: Int = 0

    @Synchronized
    fun compute(ref: List<Item>?, edit: List<Item>?, parent: Parent?): EditedListState<Item> {
        val prevState = lastState
        val prevRef = lastRef
        val prevEdit = lastEdit
        val prevParent = lastParent

        // Exact cache hit across concurrent collectors or redundant parent/list emissions.
        if (prevState != null && ref === prevRef && edit === prevEdit && (!hasLastParent || parent === prevParent)) {
            return prevState
        }

        if (ref == null || edit == null) {
            val state = EditedListState(
                value = edit,
                itemValidity = emptyList(),
                hasChanged = false,
                canBeSaved = false,
            )
            // When edit is non-null but ref is null, match baseline validity calculation exactly.
            val computed = if (edit != null) {
                computeFresh(ref = null, edit = edit, parent = parent)
            } else {
                storeSnapshot(ref, edit = null, parent, state, emptyList(), EMPTY_BOOLEANS, 0, 0)
                state
            }
            return computed
        }

        if (edit.isEmpty()) {
            val hasChanged = ref.isNotEmpty()
            val state = EditedListState(
                value = edit,
                itemValidity = emptyList(),
                hasChanged = hasChanged,
                canBeSaved = canBeEmpty,
            )
            storeSnapshot(ref, edit, parent, state, emptyList(), EMPTY_BOOLEANS, if (hasChanged) ref.size else 0, 0)
            return state
        }

        val canDiffAgainstPrev = prevState != null &&
            prevRef === ref &&
            prevEdit != null &&
            prevEdit.size == edit.size &&
            prevEdit.isNotEmpty() &&
            (!hasLastParent || parent === prevParent || !parentAffectsValidity(prevParent, parent))

        if (canDiffAgainstPrev) {
            return computeIncremental(ref, prevEdit, edit, parent)
        }

        return computeFresh(ref, edit, parent)
    }

    private fun computeIncremental(
        ref: List<Item>,
        prevEdit: List<Item>,
        edit: List<Item>,
        parent: Parent?,
    ): EditedListState<Item> {
        val size = edit.size
        val sameSizeAsRef = ref.size == size
        val slotDiffers = if (sameSizeAsRef && lastSlotDiffers.size == size) lastSlotDiffers else null
        var nextChanged = if (slotDiffers != null) changedCount else 0
        var nextInvalid = invalidCount
        var mutableValidity: ArrayList<Boolean>? = null
        val prevValidity = lastValidity

        for (i in 0 until size) {
            val newItem = edit[i]
            val oldItem = prevEdit[i]
            if (newItem === oldItem) continue

            val newValid = itemCanBeSaved(newItem, parent)
            val oldValid = prevValidity[i]
            if (newValid != oldValid) {
                val copy = mutableValidity ?: ArrayList(prevValidity).also { mutableValidity = it }
                copy[i] = newValid
                if (newValid) nextInvalid-- else nextInvalid++
            }

            if (slotDiffers != null) {
                val refItem = ref[i]
                val nowDiffers = refItem !== newItem && refItem != newItem
                val previouslyDiffered = slotDiffers[i]
                if (nowDiffers != previouslyDiffered) {
                    slotDiffers[i] = nowDiffers
                    if (nowDiffers) nextChanged++ else nextChanged--
                }
            }
        }

        val hasChanged = if (sameSizeAsRef) nextChanged > 0 else true
        val canBeSaved = nextInvalid == 0
        val finalValidity = mutableValidity ?: prevValidity
        val state = if (lastState != null &&
            lastEdit === edit &&
            finalValidity === prevValidity &&
            lastState!!.hasChanged == hasChanged &&
            lastState!!.canBeSaved == canBeSaved
        ) {
            lastState!!
        } else {
            EditedListState(
                value = edit,
                itemValidity = finalValidity,
                hasChanged = hasChanged,
                canBeSaved = canBeSaved,
            )
        }

        storeSnapshot(
            ref = ref,
            edit = edit,
            parent = parent,
            state = state,
            validity = finalValidity,
            slotDiffers = slotDiffers ?: EMPTY_BOOLEANS,
            changed = nextChanged,
            invalid = nextInvalid,
        )
        return state
    }

    private fun computeFresh(
        ref: List<Item>?,
        edit: List<Item>,
        parent: Parent?,
    ): EditedListState<Item> {
        val size = edit.size
        if (size == 0) {
            val hasChanged = ref != null && ref.isNotEmpty()
            val state = EditedListState(
                value = edit,
                itemValidity = emptyList(),
                hasChanged = hasChanged,
                canBeSaved = canBeEmpty,
            )
            storeSnapshot(ref, edit, parent, state, emptyList(), EMPTY_BOOLEANS, 0, 0)
            return state
        }

        val prevValidity = lastValidity
        val canReuseValidity = prevValidity.size == size
        var mutableValidity: ArrayList<Boolean>? = if (canReuseValidity) null else ArrayList(size)
        var nextInvalid = 0

        for (i in 0 until size) {
            val valid = itemCanBeSaved(edit[i], parent)
            if (!valid) nextInvalid++
            if (canReuseValidity) {
                if (valid != prevValidity[i]) {
                    val copy = mutableValidity ?: ArrayList(prevValidity).also { mutableValidity = it }
                    copy[i] = valid
                }
            } else {
                mutableValidity!!.add(valid)
            }
        }

        val finalValidity = mutableValidity ?: prevValidity
        val trackDiffs = ref != null && ref.size == size
        val slotDiffers: BooleanArray
        var nextChanged = 0
        if (trackDiffs) {
            slotDiffers = if (lastSlotDiffers.size == size) lastSlotDiffers else BooleanArray(size)
            for (i in 0 until size) {
                val refItem = ref[i]
                val editItem = edit[i]
                val differs = refItem !== editItem && refItem != editItem
                slotDiffers[i] = differs
                if (differs) nextChanged++
            }
        } else {
            slotDiffers = EMPTY_BOOLEANS
        }

        val hasChanged = when {
            ref == null -> false
            ref.size != size -> true
            else -> nextChanged > 0
        }
        val canBeSaved = nextInvalid == 0

        val state = EditedListState(
            value = edit,
            itemValidity = finalValidity,
            hasChanged = hasChanged,
            canBeSaved = canBeSaved,
        )
        storeSnapshot(ref, edit, parent, state, finalValidity, slotDiffers, nextChanged, nextInvalid)
        return state
    }

    private fun storeSnapshot(
        ref: List<Item>?,
        edit: List<Item>?,
        parent: Parent?,
        state: EditedListState<Item>,
        validity: List<Boolean>,
        slotDiffers: BooleanArray,
        changed: Int,
        invalid: Int,
    ) {
        lastRef = ref
        lastEdit = edit
        lastParent = parent
        hasLastParent = true
        lastState = state
        lastValidity = validity
        lastSlotDiffers = slotDiffers
        changedCount = changed
        invalidCount = invalid
    }

    companion object {
        private val EMPTY_BOOLEANS = BooleanArray(0)
    }
}

/**
 * Thread-safe incremental tracker for [EditedElementState] using identity short-circuiting.
 */
internal class IncrementalElementStateTracker<Item, Parent>(
    private val itemCanBeSaved: (Item?, Parent?) -> Boolean,
) {
    private var lastRef: Item? = null
    private var lastEdit: Item? = null
    private var lastParent: Parent? = null
    private var hasLast: Boolean = false
    private var lastState: EditedElementState<Item>? = null

    @Synchronized
    fun compute(ref: Item?, edit: Item?, parent: Parent?): EditedElementState<Item> {
        val prev = lastState
        if (hasLast && prev != null && ref === lastRef && edit === lastEdit && parent === lastParent) {
            return prev
        }

        val hasChanged = when {
            ref == null || edit == null -> false
            ref === edit -> false
            else -> ref != edit
        }
        val canBeSaved = itemCanBeSaved(edit, parent)
        val state = EditedElementState(edit, hasChanged, canBeSaved)
        lastRef = ref
        lastEdit = edit
        lastParent = parent
        hasLast = true
        lastState = state
        return state
    }
}

/**
 * Applies [transform] to each element, reusing [this] directly when every result is identical (`===`).
 */
internal inline fun <T> List<T>.mapIndexedIfChanged(transform: (index: Int, T) -> T): List<T> {
    var copy: ArrayList<T>? = null
    for (i in indices) {
        val original = this[i]
        val updated = transform(i, original)
        if (updated !== original) {
            val list = copy ?: ArrayList(this).also { copy = it }
            list[i] = updated
        }
    }
    return copy ?: this
}

/**
 * Returns true if the list is already in non-decreasing priority order (zero allocation).
 */
internal fun <T : Prioritizable> List<T>.isSortedByPriority(): Boolean {
    if (size <= 1) return true
    var prev = this[0].priority
    for (i in 1 until size) {
        val current = this[i].priority
        if (current < prev) return false
        prev = current
    }
    return true
}

/**
 * O(1)-allocation immutable list view that substitutes a single element at [replaceIndex].
 *
 * Avoids copying an entire N-element [ArrayList] on every keystroke or slider tick while editing
 * a single event or condition inside a large scenario.
 */
internal class ReplacingListView<T>(
    private val backing: List<T>,
    private val replaceIndex: Int,
    private val replacement: T,
) : AbstractList<T>() {
    override val size: Int get() = backing.size

    override fun get(index: Int): T {
        if (index !in backing.indices) {
            throw IndexOutOfBoundsException("Index $index out of bounds for length ${backing.size}")
        }
        return if (index == replaceIndex) replacement else backing[index]
    }
}
