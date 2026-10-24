/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.content.Context
import io.github.vibhor1102.macrion.advanced.proof.onDisplay
import io.github.vibhor1102.macrion.advanced.storage.effectiveReferenceLayout
import android.graphics.BitmapFactory
import android.graphics.Point
import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceGroup
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceGroupPosition
import io.github.vibhor1102.macrion.core.ui.compose.EditorGroupedItem
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedNumberTarget
import io.github.vibhor1102.macrion.advanced.storage.putAdvancedNumberTarget
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.number.NumberFormatField
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.number.NumberComparisonField
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingType
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import io.github.vibhor1102.macrion.advanced.storage.advancedSettingInputText
import io.github.vibhor1102.macrion.advanced.storage.advancedSettingType
import io.github.vibhor1102.macrion.advanced.storage.putAdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.putAdvancedTextTarget
import io.github.vibhor1102.macrion.advanced.storage.parseAdvancedSettingInput
import io.github.vibhor1102.macrion.advanced.storage.updateAdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.updateAdvancedSettingDeclarations
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedImageGeometry
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet
import io.github.vibhor1102.macrion.core.ui.R as UiR
import java.util.Locale

/** Requests identify existing immutable source keys; names remain editable. */
internal sealed interface AdvancedResourceRequest {
    data class Image(val target: AdvancedImageTarget) : AdvancedResourceRequest
    data class Color(val target: AdvancedColorTarget) : AdvancedResourceRequest
    data class Number(val target: AdvancedNumberTarget?) : AdvancedResourceRequest
    data class Text(val target: AdvancedTextTarget?) : AdvancedResourceRequest
    data class Setting(val declaration: AdvancedSettingDeclaration?) : AdvancedResourceRequest
    data class Gesture(val resource: io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureResource) : AdvancedResourceRequest
    data object MacroName : AdvancedResourceRequest
}

/** Kept by the parent child transaction, rather than an Activity's disposable composition. */
internal class AdvancedResourceEditorUiState {
    private var initialized = false
    var dimensions: Point = Point()
        private set
    var editDimensions: Point = Point()
        private set
    var page by mutableStateOf(ResourcePage.MAIN.name)
    var error by mutableStateOf<String?>(null)
    var name by mutableStateOf("")
    var key by mutableStateOf("")
    var primary by mutableStateOf("")
    var comparisonName by mutableStateOf(ComparisonOperation.GREATER_OR_EQUALS.name)
    var numberFormatName by mutableStateOf(NumberFormatType.AUTO.name)
    var typeName by mutableStateOf(AdvancedSettingType.BOOLEAN.name)
    var defaultText by mutableStateOf("false")
    var threshold by mutableStateOf(AdvancedTextTarget.DEFAULT_MIN_SIMILARITY.toString())
    var alphabetName by mutableStateOf(OCRAlphabet.LATIN.name)
    var fullFrame by mutableStateOf(true)
    var left by mutableStateOf("0")
    var top by mutableStateOf("0")
    var right by mutableStateOf("0")
    var bottom by mutableStateOf("0")
    // A submenu has its own transaction; cancelling it leaves the resource draft unchanged.
    var editNumberFormat by mutableStateOf(NumberFormatType.AUTO.name)
    var numberAreaSelected by mutableStateOf(false)
    var editThreshold by mutableStateOf("")
    var editAlphabet by mutableStateOf(OCRAlphabet.LATIN.name)
    var editFullFrame by mutableStateOf(true)
    var editLeft by mutableStateOf("0")
    var editTop by mutableStateOf("0")
    var editRight by mutableStateOf("0")
    var editBottom by mutableStateOf("0")
    val gestureFields = AdvancedFormDraftState()
    var gestureName by mutableStateOf<String?>(null)
    var gestureStrokes by mutableStateOf<String?>(null)
    var gestureGeometry by mutableStateOf<io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureGeometry?>(null)
    var gestureOptions by mutableStateOf(false)
    val mainScroll = ScrollState(0)
    val matchingScroll = ScrollState(0)
    val areaScroll = ScrollState(0)
    val typeScroll = ScrollState(0)
    val alphabetScroll = ScrollState(0)

    fun initialize(request: AdvancedResourceRequest, draft: AdvancedMacroDraft, context: Context) {
        if (initialized) return
        val image = (request as? AdvancedResourceRequest.Image)?.target
        val color = (request as? AdvancedResourceRequest.Color)?.target
        val number = (request as? AdvancedResourceRequest.Number)?.target
        val text = (request as? AdvancedResourceRequest.Text)?.target
        val setting = (request as? AdvancedResourceRequest.Setting)?.declaration
        dimensions = number?.let { Point(it.frameWidth, it.frameHeight) }
            ?: text?.let { Point(it.frameWidth, it.frameHeight) }
            ?: color?.let { Point(it.frameWidth, it.frameHeight) }
            ?: image?.geometry?.let { Point(it.frameWidth, it.frameHeight) }
            ?: referenceDimensions(draft, context)
        name = image?.name ?: color?.name ?: text?.name ?: number?.name ?: setting?.name
            ?: if (request == AdvancedResourceRequest.MacroName) draft.name else ""
        key = image?.id ?: color?.id ?: text?.id ?: number?.id ?: setting?.key ?: ""
        primary = text?.text ?: color?.let { String.format(Locale.ROOT, "%06X", it.rgb) } ?: ""
        if (request is AdvancedResourceRequest.Number) {
            if (number == null) {
                name = context.getString(R.string.advanced_number_default_name, draft.numberTargets.size + 1)
                key = "number_" + java.util.UUID.randomUUID().toString().replace("-", "")
            }
            primary = (number?.value ?: 0.0).toString()
            comparisonName = (number?.comparison ?: ComparisonOperation.GREATER_OR_EQUALS).name
            numberFormatName = (number?.numberFormat ?: NumberFormatType.AUTO).name
        }
        typeName = setting?.defaultValue?.let(::advancedSettingType)?.name ?: AdvancedSettingType.BOOLEAN.name
        defaultText = setting?.defaultValue?.let(::advancedSettingInputText) ?: "false"
        threshold = (image?.threshold ?: color?.threshold ?: text?.minSimilarity
            ?: number?.minConfidence ?: if (request is AdvancedResourceRequest.Number) 80 else AdvancedTextTarget.DEFAULT_MIN_SIMILARITY).toString()
        alphabetName = (text?.alphabet ?: OCRAlphabet.LATIN).name
        val area = image?.geometry?.searchArea ?: color?.area ?: text?.area ?: number?.area
        fullFrame = area == null || area == AdvancedScreenRect(0, 0, dimensions.x, dimensions.y)
        left = (area?.left ?: 0).toString()
        top = (area?.top ?: 0).toString()
        right = (area?.right ?: dimensions.x).toString()
        bottom = (area?.bottom ?: dimensions.y).toString()
        numberAreaSelected = number != null
        editDimensions = Point(dimensions)
        editThreshold = threshold
        editAlphabet = alphabetName
        editFullFrame = fullFrame
        editLeft = left
        editTop = top
        editRight = right
        editBottom = bottom
        initialized = true
    }
    fun beginAreaEdit() { editDimensions = Point(dimensions) }
    fun applyNumberDimensions() { dimensions = Point(editDimensions) }

    fun setNumberRegion(region: android.graphics.Rect, width: Int, height: Int) {
        editDimensions = Point(width, height)
        editFullFrame = false
        editLeft = region.left.toString(); editTop = region.top.toString()
        editRight = region.right.toString(); editBottom = region.bottom.toString()
    }

}

@Composable
internal fun AdvancedResourcesList(
    draft: AdvancedMacroDraft,
    onEdit: (AdvancedResourceRequest) -> Unit,
    onCapture: (Boolean) -> Unit,
    listState: LazyListState = rememberLazyListState(),
) {
    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        itemsIndexed(draft.gestures, key = { _, resource -> "gesture:${resource.id}" }) { index, resource ->
            ResourceRow(resource.name, UiR.drawable.ic_swipe,
                groupPosition = EditorChoiceGroupPosition.of(index, draft.gestures.size)) {
                onEdit(AdvancedResourceRequest.Gesture(resource))
            }
        }
        itemsIndexed(draft.imageTargets, key = { _, target -> "image:${target.id}" }) { index, target ->
            ResourceRow(target.name, UiR.drawable.ic_image_condition,
                groupPosition = EditorChoiceGroupPosition.of(index, draft.imageTargets.size)) {
                onEdit(AdvancedResourceRequest.Image(target))
            }
        }
        itemsIndexed(draft.colorTargets, key = { _, target -> "color:${target.id}" }) { index, target ->
            ResourceRow(target.name, UiR.drawable.ic_color_condition,
                groupPosition = EditorChoiceGroupPosition.of(index, draft.colorTargets.size)) {
                onEdit(AdvancedResourceRequest.Color(target))
            }
        }
        itemsIndexed(draft.textTargets, key = { _, target -> "text:${target.id}" }) { index, target ->
            ResourceRow(target.name, UiR.drawable.ic_text_condition,
                groupPosition = EditorChoiceGroupPosition.of(index, draft.textTargets.size)) {
                onEdit(AdvancedResourceRequest.Text(target))
            }
        }
        itemsIndexed(draft.numberTargets, key = { _, target -> "number:${target.id}" }) { index, target ->
            ResourceRow(target.name, UiR.drawable.ic_numbers,
                groupPosition = EditorChoiceGroupPosition.of(index, draft.numberTargets.size)) { onEdit(AdvancedResourceRequest.Number(target)) }
        }
        if (draft.imageTargets.isEmpty() && draft.colorTargets.isEmpty() && draft.textTargets.isEmpty() && draft.numberTargets.isEmpty()) {
            item("empty") {
                Text(stringResource(R.string.advanced_resource_empty_targets),
                    modifier = Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item("capture") {
            ResourceRow(stringResource(R.string.advanced_resource_capture), UiR.drawable.ic_capture,
                groupPosition = EditorChoiceGroupPosition.First, onClick = { onCapture(false) })
        }
        item("capture_color") {
            ResourceRow(stringResource(R.string.advanced_capture_color), UiR.drawable.ic_color_condition,
                groupPosition = EditorChoiceGroupPosition.Middle) { onCapture(true) }
        }
        item("add_number") {
            ResourceRow(stringResource(R.string.advanced_resource_add_number), UiR.drawable.ic_add,
                groupPosition = EditorChoiceGroupPosition.Middle) {
                onEdit(AdvancedResourceRequest.Number(null))
            }
        }
        item("add_text") {
            ResourceRow(stringResource(R.string.advanced_resource_add_text), UiR.drawable.ic_add,
                groupPosition = EditorChoiceGroupPosition.Last) {
                onEdit(AdvancedResourceRequest.Text(null))
            }
        }
    }
}

@Composable
internal fun AdvancedSettingsList(
    draft: AdvancedMacroDraft,
    onEdit: (AdvancedResourceRequest) -> Unit,
    listState: LazyListState = rememberLazyListState(),
    onShowInputs: (Boolean) -> Unit = {},
) {
    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        item("inputs_toolbar") {
            EditorGroupedItem(EditorChoiceGroupPosition.First) {
                ListItem(headlineContent = { Text(stringResource(R.string.advanced_inputs_setting)) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    trailingContent = { Switch(draft.showInputs, onShowInputs) })
            }
        }
        item("macro_name") {
            ResourceRow(stringResource(R.string.advanced_resource_macro_name), UiR.drawable.ic_edit,
                value = draft.name, groupPosition = EditorChoiceGroupPosition.Last) { onEdit(AdvancedResourceRequest.MacroName) }
        }
        itemsIndexed(draft.settings, key = { _, declaration -> "setting:${declaration.key}" }) { index, declaration ->
            ResourceRow(declaration.name, advancedSettingType(declaration.defaultValue).symbol(),
                groupPosition = EditorChoiceGroupPosition.of(index, draft.settings.size + 1)) {
                onEdit(AdvancedResourceRequest.Setting(declaration))
            }
        }
        item("add_setting") {
            ResourceRow(stringResource(R.string.advanced_resource_add_setting), UiR.drawable.ic_add,
                groupPosition = if (draft.settings.isEmpty()) EditorChoiceGroupPosition.Single else EditorChoiceGroupPosition.Last) {
                onEdit(AdvancedResourceRequest.Setting(null))
            }
        }
    }
}

/** Child edits stay local until Apply, which only stages a transform in the root working draft. */
@Composable
internal fun AdvancedResourceEditorScreen(
    request: AdvancedResourceRequest,
    draft: AdvancedMacroDraft,
    generation: Long,
    onApply: (Long, (AdvancedMacroDraft) -> AdvancedMacroDraft) -> Boolean,
    onDismiss: () -> Unit,
    registerBackHandler: ((() -> Unit)?) -> Unit = {},
    uiState: AdvancedResourceEditorUiState? = null,
) {
    if (request is AdvancedResourceRequest.Gesture) {
        AdvancedGestureResourceEditor(request.resource, uiState, generation, onApply, onDismiss, registerBackHandler)
        return
    }
    val context = LocalContext.current
    val ui = uiState ?: remember(request) { AdvancedResourceEditorUiState() }
    ui.initialize(request, draft, context)
    with(ui) {
        val image = (request as? AdvancedResourceRequest.Image)?.target
        val color = (request as? AdvancedResourceRequest.Color)?.target
        val number = (request as? AdvancedResourceRequest.Number)?.target
        val text = (request as? AdvancedResourceRequest.Text)?.target
        val setting = (request as? AdvancedResourceRequest.Setting)?.declaration
        val invalidMessage = stringResource(R.string.advanced_resource_invalid)
        val changedMessage = stringResource(R.string.advanced_resource_changed)
        val invalidName = stringResource(R.string.advanced_resource_invalid_name)
        val invalidKey = stringResource(R.string.advanced_resource_invalid_key)
        val duplicateKey = stringResource(R.string.advanced_resource_duplicate_key)
        val invalidRgb = stringResource(R.string.advanced_resource_invalid_rgb)
        val invalidText = stringResource(R.string.advanced_resource_invalid_text)
        val invalidThreshold = stringResource(R.string.advanced_resource_invalid_threshold)
        val invalidArea = stringResource(R.string.advanced_resource_invalid_area)
        val invalidDefault = stringResource(R.string.advanced_resource_invalid_default)
        val currentPage = ResourcePage.valueOf(page)
        val type = AdvancedSettingType.valueOf(typeName)
        val currentScroll = when (currentPage) {
            ResourcePage.MAIN -> mainScroll
            ResourcePage.MATCH -> matchingScroll
            ResourcePage.AREA -> areaScroll
            ResourcePage.TYPE -> typeScroll
            ResourcePage.ALPHABET -> alphabetScroll
            ResourcePage.NUMBER_OPTIONS -> matchingScroll
        }
        val back: () -> Unit = {
            error = null
            when (currentPage) {
                ResourcePage.MAIN -> onDismiss()
                ResourcePage.ALPHABET -> page = ResourcePage.MATCH.name
                else -> page = ResourcePage.MAIN.name
            }
        }
        BackHandler(onBack = back)
        // Overlay hosts can route their own Back event to the same current submenu transaction.
        DisposableEffect(currentPage, request, registerBackHandler) {
            registerBackHandler(back)
            onDispose { registerBackHandler(null) }
        }
        val openArea: () -> Unit = {
            ui.beginAreaEdit()
            editFullFrame = fullFrame; editLeft = left; editTop = top; editRight = right; editBottom = bottom
            error = null; page = ResourcePage.AREA.name
        }
        val openMatch: () -> Unit = {
            editThreshold = threshold; editAlphabet = alphabetName
            error = null; page = ResourcePage.MATCH.name
        }
        val apply: () -> Unit = {
            try {
                when (currentPage) {
                    ResourcePage.MAIN -> {
                        val editedName = name.trim()
                        val editedKey = key.trim()
                        val editedPrimary = primary
                        val editedThreshold = threshold
                        val editedDefault = defaultText
                        val editedAlphabet = OCRAlphabet.valueOf(alphabetName)
                        require(editedName.isNotBlank() && editedName.length <= 160) { invalidName }
                        if (request != AdvancedResourceRequest.MacroName) {
                            require(editedKey.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { invalidKey }
                        }
                        val editedArea = if (fullFrame) null
                            else parseArea(left, top, right, bottom, dimensions, invalidArea)
                        val transform: (AdvancedMacroDraft) -> AdvancedMacroDraft = when (request) {
                            is AdvancedResourceRequest.Gesture -> error("Gesture editor owns this transaction")
                            AdvancedResourceRequest.MacroName -> { current ->
                                current.copy(name = editedName)
                            }
                            is AdvancedResourceRequest.Image -> { current ->
                                val original = requireNotNull(current.imageTargets.find { it.id == request.target.id })
                                current.copy(imageTargets = updateAdvancedImageTarget(current.imageTargets,
                                    original.id, editedName, editedThreshold,
                                    original.geometry?.copy(searchArea = editedArea)))
                            }
                            is AdvancedResourceRequest.Color -> { current ->
                                val original = requireNotNull(current.colorTargets.find { it.id == request.target.id })
                                val rgb = editedPrimary.trim().removePrefix("#")
                                require(rgb.matches(Regex("[0-9A-Fa-f]{6}"))) { invalidRgb }
                                val replacement = original.copy(name = editedName, rgb = rgb.toInt(16),
                                    threshold = requireNotNull(editedThreshold.trim().toIntOrNull()),
                                    area = editedArea ?: AdvancedScreenRect(0, 0, dimensions.x, dimensions.y))
                                current.copy(colorTargets = putAdvancedColorTarget(current.colorTargets, replacement))
                            }
                            is AdvancedResourceRequest.Text -> { current ->
                                val original = request.target?.let { target ->
                                    requireNotNull(current.textTargets.find { it.id == target.id })
                                }
                                if (original == null) require(current.textTargets.none { it.id == editedKey }) { duplicateKey }
                                val id = original?.id ?: editedKey
                                require(current.imageTargets.none { it.id == id } && current.colorTargets.none { it.id == id } && current.numberTargets.none { it.id == id }) {
                                    duplicateKey
                                }
                                require(editedPrimary.isNotBlank() && editedPrimary.length <= AdvancedTextTarget.MAX_TEXT_LENGTH &&
                                    '\u0000' !in editedPrimary) { invalidText }
                                val replacement = (original ?: AdvancedTextTarget(id, editedName, editedPrimary,
                                    dimensions.x, dimensions.y)).copy(name = editedName, text = editedPrimary,
                                    area = editedArea, alphabet = editedAlphabet,
                                    minSimilarity = requireNotNull(editedThreshold.trim().toIntOrNull()))
                                current.copy(textTargets = putAdvancedTextTarget(current.textTargets, replacement))
                            }
                            is AdvancedResourceRequest.Number -> { current ->
                                val original = request.target?.let { target ->
                                    requireNotNull(current.numberTargets.find { it.id == target.id })
                                }
                                val id = original?.id ?: editedKey
                                if (original == null) require(current.numberTargets.none { it.id == id }) { duplicateKey }
                                require(current.imageTargets.none { it.id == id } && current.colorTargets.none { it.id == id } &&
                                    current.textTargets.none { it.id == id }) { duplicateKey }
                                require(numberAreaSelected) { "Select the number detection region" }
                                val value = requireNotNull(editedPrimary.trim().toDoubleOrNull()) { invalidDefault }
                                val replacement = AdvancedNumberTarget(id, editedName, dimensions.x, dimensions.y,
                                    editedArea ?: AdvancedScreenRect(0, 0, dimensions.x, dimensions.y),
                                    ComparisonOperation.valueOf(comparisonName), value, NumberFormatType.valueOf(numberFormatName),
                                    requireNotNull(editedThreshold.trim().toIntOrNull()) { invalidThreshold })
                                current.copy(numberTargets = putAdvancedNumberTarget(current.numberTargets, replacement))
                            }
                            is AdvancedResourceRequest.Setting -> { current ->
                                if (request.declaration == null) require(current.settings.none { it.key == editedKey }) { duplicateKey }
                                require(parseAdvancedSettingInput(
                                    type.defaultValue(), editedDefault) != null) { invalidDefault }
                                current.copy(settings = updateAdvancedSettingDeclarations(current.settings,
                                    request.declaration?.key, editedKey, editedName, type, editedDefault))
                            }
                        }
                        // Validate before invoking the parent, so rejected input never stages a partial edit.
                        AdvancedMacroFormat.validateDraft(transform(draft))
                        if (onApply(generation, transform)) onDismiss() else error = changedMessage
                    }
                    ResourcePage.NUMBER_OPTIONS -> {
                        val parsed = requireNotNull(editThreshold.trim().toIntOrNull()) { invalidThreshold }
                        require(parsed in 0..100) { invalidThreshold }
                        threshold = editThreshold
                        numberFormatName = editNumberFormat
                        error = null; page = ResourcePage.MAIN.name
                    }
                    ResourcePage.MATCH -> {
                        val parsed = requireNotNull(editThreshold.trim().toIntOrNull()) { invalidThreshold }
                        require(parsed in if (request is AdvancedResourceRequest.Text)
                            AdvancedTextTarget.MIN_SIMILARITY..AdvancedTextTarget.MAX_SIMILARITY
                        else AdvancedImageTarget.MIN_THRESHOLD..AdvancedImageTarget.MAX_THRESHOLD) { invalidThreshold }
                        threshold = editThreshold
                        alphabetName = editAlphabet
                        error = null; page = ResourcePage.MAIN.name
                    }
                    ResourcePage.AREA -> {
                        val area = if (editFullFrame) null
                            else parseArea(editLeft, editTop, editRight, editBottom, editDimensions, invalidArea)
                        image?.geometry?.copy(searchArea = area)?.let(::validateAdvancedImageGeometry)
                        if (request is AdvancedResourceRequest.Number) {
                            ui.applyNumberDimensions()
                            numberAreaSelected = true
                        }
                        fullFrame = editFullFrame; left = editLeft; top = editTop; right = editRight; bottom = editBottom
                        error = null; page = ResourcePage.MAIN.name
                    }
                    else -> Unit
                }
            } catch (failure: IllegalArgumentException) {
                error = failure.message ?: invalidMessage
            }
        }
        AdvancedEditorChildPanel(
            title = stringResource(currentPage.title(request)),
            onBack = back,
            error = error,
            onApply = apply.takeUnless { currentPage == ResourcePage.TYPE || currentPage == ResourcePage.ALPHABET },
            backIcon = if (currentPage == ResourcePage.MAIN) UiR.drawable.ic_cancel else UiR.drawable.ic_back,
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(currentScroll).padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (currentPage) {
                    ResourcePage.MAIN -> {
                        ResourceField(name, { name = it; error = null }, R.string.advanced_resource_name,
                            error != null && (name.isBlank() || name.trim().length > 160))
                        if (request != AdvancedResourceRequest.MacroName) {
                            ResourceField(key, { key = it; error = null }, R.string.advanced_resource_key,
                                error != null && !key.trim().matches(Regex("[A-Za-z0-9_-]{1,64}")),
                                enabled = number == null && request is AdvancedResourceRequest.Number ||
                                    text == null && request is AdvancedResourceRequest.Text ||
                                    setting == null && request is AdvancedResourceRequest.Setting)
                        }
                        when (request) {
                            is AdvancedResourceRequest.Image -> {
                                val preview = remember(request.target) {
                                    runCatching { BitmapFactory.decodeByteArray(image!!.encodedImage, 0,
                                        image.encodedImage.size)?.asImageBitmap() }.getOrNull()
                                }
                                preview?.let { Image(it, contentDescription = null,
                                    modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp).padding(horizontal = 16.dp),
                                    contentScale = ContentScale.Fit) }
                                ResourceDetectionNavigation(openMatch, openArea.takeIf { image?.geometry != null })
                            }
                            is AdvancedResourceRequest.Color -> {
                                ResourceField(primary, { primary = it; error = null }, R.string.advanced_resource_rgb)
                                ResourceDetectionNavigation(openMatch, openArea)
                            }
                            is AdvancedResourceRequest.Text -> {
                                ResourceField(primary, { primary = it; error = null }, R.string.advanced_resource_expected_text,
                                    error != null && (primary.isBlank() || primary.length > AdvancedTextTarget.MAX_TEXT_LENGTH),
                                    multiline = true)
                                ResourceDetectionNavigation(openMatch, openArea)
                            }
                            is AdvancedResourceRequest.Number -> {
                                EditorChoiceGroup(listOf(false, true)) { reference ->
                                    if (reference) ResourceField(primary, { primary = it; error = null }, R.string.advanced_number_value,
                                        isError = error != null && primary.toDoubleOrNull()?.isFinite() != true, decimal = true)
                                    else NumberComparisonField(ComparisonOperation.valueOf(comparisonName),
                                        { comparisonName = it.name; error = null }, Modifier.padding(16.dp))
                                }
                                ResourceDetectionNavigation(openMatch = {
                                    editThreshold = threshold; editNumberFormat = numberFormatName; error = null; page = ResourcePage.NUMBER_OPTIONS.name
                                }, openArea = openArea)
                            }
                            is AdvancedResourceRequest.Setting -> {
                                EditorChoiceGroup(listOf(false, true)) { default ->
                                    if (!default) ResourceRow(stringResource(R.string.advanced_resource_type), type.symbol(),
                                        value = stringResource(type.title())) { error = null; page = ResourcePage.TYPE.name }
                                    else if (type == AdvancedSettingType.BOOLEAN) {
                                        ListItem(headlineContent = { Text(stringResource(R.string.advanced_resource_default)) },
                                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                            trailingContent = { Switch(defaultText == "true", { defaultText = it.toString(); error = null }) })
                                    } else ResourceField(defaultText, { defaultText = it; error = null },
                                        R.string.advanced_resource_default, numeric = type != AdvancedSettingType.TEXT,
                                        multiline = type == AdvancedSettingType.TEXT,
                                        decimal = type == AdvancedSettingType.DECIMAL)
                                }
                            }
                            is AdvancedResourceRequest.Gesture -> Unit
                            AdvancedResourceRequest.MacroName -> Unit
                        }
                    }
                    ResourcePage.NUMBER_OPTIONS -> EditorChoiceGroup(listOf(false, true)) { confidence ->
                        if (!confidence) NumberFormatField(NumberFormatType.valueOf(editNumberFormat).let {
                            io.github.vibhor1102.macrion.core.domain.model.condition.NumberFormatType.valueOf(it.name)
                        }, { editNumberFormat = it.name }, Modifier.padding(16.dp))
                        else ResourceField(editThreshold, { editThreshold = it; error = null },
                            R.string.advanced_number_confidence, numeric = true)
                    }
                    ResourcePage.MATCH -> EditorChoiceGroup(if (request is AdvancedResourceRequest.Text) listOf(false, true) else listOf(false)) { alphabet ->
                        if (!alphabet) ResourceField(editThreshold, { editThreshold = it; error = null },
                            if (request is AdvancedResourceRequest.Text) R.string.advanced_resource_similarity
                            else R.string.advanced_resource_threshold, numeric = true)
                        else ResourceRow(
                            stringResource(R.string.advanced_resource_alphabet), UiR.drawable.ic_text_condition,
                            value = stringResource(OCRAlphabet.valueOf(editAlphabet).title())) {
                            error = null; page = ResourcePage.ALPHABET.name
                        }
                    }
                    ResourcePage.AREA -> {
                        val tools = LocalAdvancedScreenTools.current
                        if (tools != null && request is AdvancedResourceRequest.Number) {
                            ResourceRow(stringResource(R.string.advanced_number_select_region), UiR.drawable.ic_detect_in_area) {
                                tools(AdvancedScreenTool.Capture(false) { region, bitmap, width, height ->
                                    try {
                                        ui.setNumberRegion(region, width, height)
                                        error = null
                                    } finally { bitmap.recycle() }
                                })
                            }
                        }
                        EditorChoiceGroup(if (editFullFrame) listOf(0) else (0..4).toList()) { field ->
                            when (field) {
                                0 -> ListItem(headlineContent = { Text(stringResource(R.string.advanced_resource_whole_screen)) },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    trailingContent = { Switch(editFullFrame, { editFullFrame = it; error = null }) })
                                1 -> ResourceField(editLeft, { editLeft = it; error = null }, R.string.advanced_resource_left, numeric = true)
                                2 -> ResourceField(editTop, { editTop = it; error = null }, R.string.advanced_resource_top, numeric = true)
                                3 -> ResourceField(editRight, { editRight = it; error = null }, R.string.advanced_resource_right, numeric = true)
                                4 -> ResourceField(editBottom, { editBottom = it; error = null }, R.string.advanced_resource_bottom, numeric = true)
                            }
                        }
                    }
                    ResourcePage.TYPE -> EditorChoiceGroup(AdvancedSettingType.entries) { candidate ->
                        ResourceRow(stringResource(candidate.title()), candidate.symbol(), selected = type == candidate) {
                            if (type != candidate) {
                                typeName = candidate.name
                                defaultText = advancedSettingInputText(candidate.defaultValue())
                            }
                            page = ResourcePage.MAIN.name
                        }
                    }
                    ResourcePage.ALPHABET -> EditorChoiceGroup(OCRAlphabet.entries) { candidate ->
                        ResourceRow(stringResource(candidate.title()), UiR.drawable.ic_text_condition,
                            selected = editAlphabet == candidate.name) {
                            editAlphabet = candidate.name; page = ResourcePage.MATCH.name
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ResourceRow(
    name: String,
    @DrawableRes symbol: Int,
    value: String? = null,
    selected: Boolean? = null,
    groupPosition: EditorChoiceGroupPosition = EditorChoiceGroupPosition.Single,
    onClick: () -> Unit,
) {
    EditorGroupedItem(groupPosition) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = if (selected == null) Modifier.clickable(role = Role.Button, onClick = onClick)
                else Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
            headlineContent = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = value?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
            leadingContent = { Icon(painterResource(symbol), contentDescription = null, modifier = Modifier.size(24.dp)) },
            trailingContent = if (selected == false) null else {
                { Icon(painterResource(if (selected == true) UiR.drawable.ic_check else UiR.drawable.ic_chevron_right),
                    contentDescription = null, modifier = Modifier.size(24.dp)) }
            },
        )
    }
}

@Composable
private fun ResourceDetectionNavigation(openMatch: () -> Unit, openArea: (() -> Unit)?) {
    EditorChoiceGroup(if (openArea == null) listOf(false) else listOf(false, true)) { area ->
        ResourceRow(stringResource(if (area) R.string.advanced_resource_area else R.string.advanced_resource_matching),
            if (area) UiR.drawable.ic_detect_in_area else UiR.drawable.ic_detection_quality,
            onClick = if (area) requireNotNull(openArea) else openMatch)
    }
}

@Composable
private fun ResourceField(
    value: String,
    onChange: (String) -> Unit,
    label: Int,
    isError: Boolean = false,
    enabled: Boolean = true,
    numeric: Boolean = false,
    decimal: Boolean = false,
    multiline: Boolean = false,
) {
    OutlinedTextField(value, onChange, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        label = { Text(stringResource(label)) }, enabled = enabled, isError = isError,
        singleLine = !multiline, minLines = if (multiline) 2 else 1,
        keyboardOptions = KeyboardOptions(keyboardType = when {
            decimal -> KeyboardType.Decimal
            numeric -> KeyboardType.Number
            else -> KeyboardType.Text
        }))
}

private enum class ResourcePage { MAIN, MATCH, AREA, TYPE, ALPHABET, NUMBER_OPTIONS;
    fun title(request: AdvancedResourceRequest): Int = when (this) {
        MAIN -> when (request) {
            is AdvancedResourceRequest.Gesture -> R.string.advanced_resource_gesture
            is AdvancedResourceRequest.Image -> R.string.advanced_resource_image
            is AdvancedResourceRequest.Color -> R.string.advanced_resource_color
            is AdvancedResourceRequest.Text -> R.string.advanced_resource_text
            is AdvancedResourceRequest.Number -> R.string.advanced_value_numeric_ocr
            is AdvancedResourceRequest.Setting -> R.string.advanced_resource_setting
            AdvancedResourceRequest.MacroName -> R.string.advanced_resource_macro_name
        }
        NUMBER_OPTIONS, MATCH -> R.string.advanced_resource_matching
        AREA -> R.string.advanced_resource_area
        TYPE -> R.string.advanced_resource_type
        ALPHABET -> R.string.advanced_resource_alphabet
    }
}

private fun AdvancedSettingType.title(): Int = when (this) {
    AdvancedSettingType.BOOLEAN -> R.string.advanced_resource_boolean
    AdvancedSettingType.INTEGER -> R.string.advanced_resource_integer
    AdvancedSettingType.DECIMAL -> R.string.advanced_resource_decimal
    AdvancedSettingType.TEXT -> R.string.advanced_resource_text_type
}

@DrawableRes
private fun AdvancedSettingType.symbol(): Int = when (this) {
    AdvancedSettingType.BOOLEAN -> UiR.drawable.ic_toggle_event
    AdvancedSettingType.INTEGER, AdvancedSettingType.DECIMAL -> UiR.drawable.ic_numbers
    AdvancedSettingType.TEXT -> UiR.drawable.ic_text_condition
}

private fun OCRAlphabet.title(): Int = when (this) {
    OCRAlphabet.ARABIC -> R.string.advanced_resource_alphabet_arabic
    OCRAlphabet.CHINESE_SIMPLIFIED -> R.string.advanced_resource_alphabet_chinese_simplified
    OCRAlphabet.CHINESE_TRADITIONAL -> R.string.advanced_resource_alphabet_chinese_traditional
    OCRAlphabet.CYRILLIC -> R.string.advanced_resource_alphabet_cyrillic
    OCRAlphabet.DEVANAGARI -> R.string.advanced_resource_alphabet_devanagari
    OCRAlphabet.JAPANESE -> R.string.advanced_resource_alphabet_japanese
    OCRAlphabet.KANNADA -> R.string.advanced_resource_alphabet_kannada
    OCRAlphabet.KOREAN -> R.string.advanced_resource_alphabet_korean
    OCRAlphabet.LATIN -> R.string.advanced_resource_alphabet_latin
    OCRAlphabet.TAMIL -> R.string.advanced_resource_alphabet_tamil
    OCRAlphabet.TELUGU -> R.string.advanced_resource_alphabet_telugu
}

private fun parseArea(
    left: String, top: String, right: String, bottom: String, dimensions: Point, invalidMessage: String,
): AdvancedScreenRect {
    val area = AdvancedScreenRect(requireNotNull(left.trim().toIntOrNull()) { invalidMessage },
        requireNotNull(top.trim().toIntOrNull()) { invalidMessage },
        requireNotNull(right.trim().toIntOrNull()) { invalidMessage },
        requireNotNull(bottom.trim().toIntOrNull()) { invalidMessage })
    require(area.left >= 0 && area.top >= 0 && area.right <= dimensions.x && area.bottom <= dimensions.y &&
        area.left < area.right && area.top < area.bottom) { invalidMessage }
    return area
}

/** Retain the macro's reference display when available; otherwise use the current full display. */
@Suppress("DEPRECATION")
private fun referenceDimensions(draft: AdvancedMacroDraft, context: Context): Point {
    draft.imageTargets.firstNotNullOfOrNull { it.geometry }?.let { return Point(it.frameWidth, it.frameHeight) }
    draft.colorTargets.firstOrNull()?.let { return Point(it.frameWidth, it.frameHeight) }
    draft.numberTargets.firstOrNull()?.let { return Point(it.frameWidth, it.frameHeight) }
    draft.textTargets.firstOrNull()?.let { return Point(it.frameWidth, it.frameHeight) }
    val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) manager.maximumWindowMetrics.bounds.let {
        Point(it.width(), it.height())
    } else Point().also(manager.defaultDisplay::getRealSize)
}

@Composable
private fun AdvancedGestureResourceEditor(resource: io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureResource,
    retained: AdvancedResourceEditorUiState?, generation: Long,
    onApply: (Long, (AdvancedMacroDraft) -> AdvancedMacroDraft) -> Boolean,
    onDismiss: () -> Unit, registerBackHandler: ((() -> Unit)?) -> Unit) {
    val ui = retained ?: remember { AdvancedResourceEditorUiState() }
    if (ui.gestureName == null) ui.gestureName = resource.name
    if (ui.gestureStrokes == null) { ui.gestureStrokes = resource.strokes; ui.gestureGeometry = resource.geometry }
    val name = ui.gestureName.orEmpty()
    val strokes = ui.gestureStrokes.orEmpty()
    val fields = ui.gestureFields
    val tools = LocalAdvancedScreenTools.current
    val displaySize = LocalAdvancedDisplaySize.current
    val resources = LocalAdvancedResourceDraft.current
    if (ui.gestureOptions) {
        AdvancedRecordedGestureOptions(strokes, fields, { ui.gestureStrokes = it; ui.gestureOptions = false },
            { ui.gestureOptions = false }, registerBackHandler)
        return
    }
    AdvancedStepScaffold(stringResource(R.string.advanced_resource_gesture), false, ui.error,
        onBack = onDismiss, onApply = {
            try {
                val replacement = resource.copy(name = name.trim(), strokes = strokes, geometry = ui.gestureGeometry)
                io.github.vibhor1102.macrion.advanced.storage.validateAdvancedGesture(replacement)
                if (onApply(generation) { current -> current.copy(gestures = current.gestures.map { if (it.id == resource.id) replacement else it }) }) onDismiss()
            } catch (failure: IllegalArgumentException) { ui.error = failure.message }
        }, applyEnabled = name.isNotBlank(), registerBackHandler = registerBackHandler) {
        LazyColumn(contentPadding = PaddingValues(16.dp)) {
            item { OutlinedTextField(name, { ui.gestureName = it }, singleLine = true, label = { Text(stringResource(R.string.advanced_step_name)) }, modifier = Modifier.fillMaxWidth()) }
            item { ResourceRow(stringResource(R.string.advanced_resource_gesture), UiR.drawable.ic_swipe,
                groupPosition = EditorChoiceGroupPosition.First, value = resource.id) {
                try {
                    val current = resource.copy(strokes = strokes, geometry = ui.gestureGeometry)
                    val mapped = displaySize?.let { current.onDisplay(it, resources?.read?.invoke()?.effectiveReferenceLayout()) } ?: current
                    tools?.invoke(AdvancedScreenTool.Position(recordedGestureDescription(mapped.strokes)) {
                        ui.gestureStrokes = recordedGestureJson(it)
                        ui.gestureGeometry = displaySize?.let { size ->
                            io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureGeometry(size.x, size.y)
                        } ?: mapped.geometry
                    })
                } catch (failure: IllegalArgumentException) { ui.error = failure.message }
            } }
            item { ResourceRow(stringResource(R.string.advanced_step_duration), UiR.drawable.ic_wait,
                groupPosition = EditorChoiceGroupPosition.Last) { ui.gestureOptions = true } }
        }
    }
}
