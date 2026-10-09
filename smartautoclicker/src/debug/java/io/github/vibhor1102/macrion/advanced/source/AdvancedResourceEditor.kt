/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Point
import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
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
    data class Text(val target: AdvancedTextTarget?) : AdvancedResourceRequest
    data class Setting(val declaration: AdvancedSettingDeclaration?) : AdvancedResourceRequest
    data object MacroName : AdvancedResourceRequest
}

/** Kept by the parent child transaction, rather than an Activity's disposable composition. */
internal class AdvancedResourceEditorUiState {
    private var initialized = false
    var dimensions: Point = Point()
        private set
    var page by mutableStateOf(ResourcePage.MAIN.name)
    var error by mutableStateOf<String?>(null)
    var name by mutableStateOf("")
    var key by mutableStateOf("")
    var primary by mutableStateOf("")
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
    var editThreshold by mutableStateOf("")
    var editAlphabet by mutableStateOf(OCRAlphabet.LATIN.name)
    var editFullFrame by mutableStateOf(true)
    var editLeft by mutableStateOf("0")
    var editTop by mutableStateOf("0")
    var editRight by mutableStateOf("0")
    var editBottom by mutableStateOf("0")
    val mainScroll = ScrollState(0)
    val matchingScroll = ScrollState(0)
    val areaScroll = ScrollState(0)
    val typeScroll = ScrollState(0)
    val alphabetScroll = ScrollState(0)

    fun initialize(request: AdvancedResourceRequest, draft: AdvancedMacroDraft, context: Context) {
        if (initialized) return
        val image = (request as? AdvancedResourceRequest.Image)?.target
        val color = (request as? AdvancedResourceRequest.Color)?.target
        val text = (request as? AdvancedResourceRequest.Text)?.target
        val setting = (request as? AdvancedResourceRequest.Setting)?.declaration
        dimensions = text?.let { Point(it.frameWidth, it.frameHeight) }
            ?: color?.let { Point(it.frameWidth, it.frameHeight) }
            ?: image?.geometry?.let { Point(it.frameWidth, it.frameHeight) }
            ?: referenceDimensions(draft, context)
        name = image?.name ?: color?.name ?: text?.name ?: setting?.name
            ?: if (request == AdvancedResourceRequest.MacroName) draft.name else ""
        key = image?.id ?: color?.id ?: text?.id ?: setting?.key ?: ""
        primary = text?.text ?: color?.let { String.format(Locale.ROOT, "%06X", it.rgb) } ?: ""
        typeName = setting?.defaultValue?.let(::advancedSettingType)?.name ?: AdvancedSettingType.BOOLEAN.name
        defaultText = setting?.defaultValue?.let(::advancedSettingInputText) ?: "false"
        threshold = (image?.threshold ?: color?.threshold ?: text?.minSimilarity
            ?: AdvancedTextTarget.DEFAULT_MIN_SIMILARITY).toString()
        alphabetName = (text?.alphabet ?: OCRAlphabet.LATIN).name
        val area = image?.geometry?.searchArea ?: color?.area ?: text?.area
        fullFrame = area == null || area == AdvancedScreenRect(0, 0, dimensions.x, dimensions.y)
        left = (area?.left ?: 0).toString()
        top = (area?.top ?: 0).toString()
        right = (area?.right ?: dimensions.x).toString()
        bottom = (area?.bottom ?: dimensions.y).toString()
        editThreshold = threshold
        editAlphabet = alphabetName
        editFullFrame = fullFrame
        editLeft = left
        editTop = top
        editRight = right
        editBottom = bottom
        initialized = true
    }
}

@Composable
internal fun AdvancedResourcesList(
    draft: AdvancedMacroDraft,
    onEdit: (AdvancedResourceRequest) -> Unit,
    onCapture: () -> Unit,
    listState: LazyListState = rememberLazyListState(),
) {
    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        items(draft.imageTargets, key = { "image:${it.id}" }) { target ->
            ResourceRow(target.name, UiR.drawable.ic_image_condition) {
                onEdit(AdvancedResourceRequest.Image(target))
            }
        }
        items(draft.colorTargets, key = { "color:${it.id}" }) { target ->
            ResourceRow(target.name, UiR.drawable.ic_color_condition) {
                onEdit(AdvancedResourceRequest.Color(target))
            }
        }
        items(draft.textTargets, key = { "text:${it.id}" }) { target ->
            ResourceRow(target.name, UiR.drawable.ic_text_condition) {
                onEdit(AdvancedResourceRequest.Text(target))
            }
        }
        if (draft.imageTargets.isEmpty() && draft.colorTargets.isEmpty() && draft.textTargets.isEmpty()) {
            item("empty") {
                Text(stringResource(R.string.advanced_resource_empty_targets),
                    modifier = Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item("capture") {
            ResourceRow(stringResource(R.string.advanced_resource_capture), UiR.drawable.ic_capture,
                onClick = onCapture)
        }
        item("add_text") {
            ResourceRow(stringResource(R.string.advanced_resource_add_text), UiR.drawable.ic_add) {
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
) {
    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        item("macro_name") {
            ResourceRow(stringResource(R.string.advanced_resource_macro_name), UiR.drawable.ic_edit,
                value = draft.name) { onEdit(AdvancedResourceRequest.MacroName) }
        }
        items(draft.settings, key = { "setting:${it.key}" }) { declaration ->
            ResourceRow(declaration.name, advancedSettingType(declaration.defaultValue).symbol()) {
                onEdit(AdvancedResourceRequest.Setting(declaration))
            }
        }
        item("add_setting") {
            ResourceRow(stringResource(R.string.advanced_resource_add_setting), UiR.drawable.ic_add) {
                onEdit(AdvancedResourceRequest.Setting(null))
            }
        }
    }
}

/** Child edits stay local until Apply, which only stages a transform in the root working draft. */
@OptIn(ExperimentalMaterial3Api::class)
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
    val context = LocalContext.current
    val ui = uiState ?: remember(request) { AdvancedResourceEditorUiState() }
    ui.initialize(request, draft, context)
    with(ui) {
        val image = (request as? AdvancedResourceRequest.Image)?.target
        val color = (request as? AdvancedResourceRequest.Color)?.target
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
                                require(current.imageTargets.none { it.id == id } && current.colorTargets.none { it.id == id }) {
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
                            else parseArea(editLeft, editTop, editRight, editBottom, dimensions, invalidArea)
                        image?.geometry?.copy(searchArea = area)?.let(::validateAdvancedImageGeometry)
                        fullFrame = editFullFrame; left = editLeft; top = editTop; right = editRight; bottom = editBottom
                        error = null; page = ResourcePage.MAIN.name
                    }
                    else -> Unit
                }
            } catch (failure: IllegalArgumentException) {
                error = failure.message ?: invalidMessage
            }
        }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(currentPage.title(request)), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = back) {
                            Icon(painterResource(UiR.drawable.ic_back), stringResource(R.string.advanced_resource_back))
                        }
                    },
                    actions = {
                        if (currentPage != ResourcePage.TYPE && currentPage != ResourcePage.ALPHABET) {
                            TextButton(onClick = apply) { Text(stringResource(R.string.advanced_resource_apply)) }
                        }
                    },
                )
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(currentScroll),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (currentPage) {
                    ResourcePage.MAIN -> {
                        ResourceField(name, { name = it; error = null }, R.string.advanced_resource_name,
                            error != null && (name.isBlank() || name.trim().length > 160))
                        if (request != AdvancedResourceRequest.MacroName) {
                            ResourceField(key, { key = it; error = null }, R.string.advanced_resource_key,
                                error != null && !key.trim().matches(Regex("[A-Za-z0-9_-]{1,64}")),
                                enabled = text == null && request is AdvancedResourceRequest.Text ||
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
                                ResourceRow(stringResource(R.string.advanced_resource_matching), UiR.drawable.ic_detection_quality,
                                    onClick = openMatch)
                                if (image?.geometry != null) ResourceRow(stringResource(R.string.advanced_resource_area),
                                    UiR.drawable.ic_detect_in_area, onClick = openArea)
                            }
                            is AdvancedResourceRequest.Color -> {
                                ResourceField(primary, { primary = it; error = null }, R.string.advanced_resource_rgb)
                                ResourceRow(stringResource(R.string.advanced_resource_matching), UiR.drawable.ic_detection_quality,
                                    onClick = openMatch)
                                ResourceRow(stringResource(R.string.advanced_resource_area), UiR.drawable.ic_detect_in_area,
                                    onClick = openArea)
                            }
                            is AdvancedResourceRequest.Text -> {
                                ResourceField(primary, { primary = it; error = null }, R.string.advanced_resource_expected_text,
                                    error != null && (primary.isBlank() || primary.length > AdvancedTextTarget.MAX_TEXT_LENGTH),
                                    multiline = true)
                                ResourceRow(stringResource(R.string.advanced_resource_matching), UiR.drawable.ic_detection_quality,
                                    onClick = openMatch)
                                ResourceRow(stringResource(R.string.advanced_resource_area), UiR.drawable.ic_detect_in_area,
                                    onClick = openArea)
                            }
                            is AdvancedResourceRequest.Setting -> {
                                ResourceRow(stringResource(R.string.advanced_resource_type), type.symbol(),
                                    value = stringResource(type.title())) { error = null; page = ResourcePage.TYPE.name }
                                if (type == AdvancedSettingType.BOOLEAN) {
                                    ListItem(headlineContent = { Text(stringResource(R.string.advanced_resource_default)) },
                                        trailingContent = { Switch(defaultText == "true", { defaultText = it.toString(); error = null }) })
                                } else ResourceField(defaultText, { defaultText = it; error = null },
                                    R.string.advanced_resource_default, numeric = type != AdvancedSettingType.TEXT,
                                    multiline = type == AdvancedSettingType.TEXT,
                                    decimal = type == AdvancedSettingType.DECIMAL)
                            }
                            AdvancedResourceRequest.MacroName -> Unit
                        }
                    }
                    ResourcePage.MATCH -> {
                        ResourceField(editThreshold, { editThreshold = it; error = null },
                            if (request is AdvancedResourceRequest.Text) R.string.advanced_resource_similarity
                            else R.string.advanced_resource_threshold, numeric = true)
                        if (request is AdvancedResourceRequest.Text) ResourceRow(
                            stringResource(R.string.advanced_resource_alphabet), UiR.drawable.ic_text_condition,
                            value = stringResource(OCRAlphabet.valueOf(editAlphabet).title())) {
                            error = null; page = ResourcePage.ALPHABET.name
                        }
                    }
                    ResourcePage.AREA -> {
                        ListItem(headlineContent = { Text(stringResource(R.string.advanced_resource_whole_screen)) },
                            trailingContent = { Switch(editFullFrame, { editFullFrame = it; error = null }) })
                        if (!editFullFrame) {
                            ResourceField(editLeft, { editLeft = it; error = null }, R.string.advanced_resource_left, numeric = true)
                            ResourceField(editTop, { editTop = it; error = null }, R.string.advanced_resource_top, numeric = true)
                            ResourceField(editRight, { editRight = it; error = null }, R.string.advanced_resource_right, numeric = true)
                            ResourceField(editBottom, { editBottom = it; error = null }, R.string.advanced_resource_bottom, numeric = true)
                        }
                    }
                    ResourcePage.TYPE -> AdvancedSettingType.entries.forEach { candidate ->
                        ResourceRow(stringResource(candidate.title()), candidate.symbol(), selected = type == candidate) {
                            if (type != candidate) {
                                typeName = candidate.name
                                defaultText = advancedSettingInputText(candidate.defaultValue())
                            }
                            page = ResourcePage.MAIN.name
                        }
                    }
                    ResourcePage.ALPHABET -> OCRAlphabet.entries.forEach { candidate ->
                        ResourceRow(stringResource(candidate.title()), UiR.drawable.ic_text_condition,
                            selected = editAlphabet == candidate.name) {
                            editAlphabet = candidate.name; page = ResourcePage.MATCH.name
                        }
                    }
                }
                error?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                    color = MaterialTheme.colorScheme.error) }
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
    onClick: () -> Unit,
) {
    ListItem(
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
    OutlinedTextField(value, onChange, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        label = { Text(stringResource(label)) }, enabled = enabled, isError = isError,
        singleLine = !multiline, minLines = if (multiline) 2 else 1,
        keyboardOptions = KeyboardOptions(keyboardType = when {
            decimal -> KeyboardType.Decimal
            numeric -> KeyboardType.Number
            else -> KeyboardType.Text
        }))
}

private enum class ResourcePage { MAIN, MATCH, AREA, TYPE, ALPHABET;
    fun title(request: AdvancedResourceRequest): Int = when (this) {
        MAIN -> when (request) {
            is AdvancedResourceRequest.Image -> R.string.advanced_resource_image
            is AdvancedResourceRequest.Color -> R.string.advanced_resource_color
            is AdvancedResourceRequest.Text -> R.string.advanced_resource_text
            is AdvancedResourceRequest.Setting -> R.string.advanced_resource_setting
            AdvancedResourceRequest.MacroName -> R.string.advanced_resource_macro_name
        }
        MATCH -> R.string.advanced_resource_matching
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
    draft.textTargets.firstOrNull()?.let { return Point(it.frameWidth, it.frameHeight) }
    val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) manager.maximumWindowMetrics.bounds.let {
        Point(it.width(), it.height())
    } else Point().also(manager.defaultDisplay::getRealSize)
}
