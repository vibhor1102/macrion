/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.view.ViewGroup
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroSummary
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Switches a stopped Advanced session without discarding its screen-capture permission. */
internal class AdvancedScenarioSwitchDialog(
    private val store: AdvancedMacroStore,
    private val currentId: String,
    private val onSwitch: suspend (String) -> Boolean,
) : OverlayDialog(UiR.style.AppTheme) {
    private var loading by mutableStateOf(true)
    private var switching by mutableStateOf(false)
    private var macros by mutableStateOf<List<AdvancedMacroSummary>>(emptyList())
    private var error by mutableStateOf<String?>(null)
    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme {
            LaunchedEffect(Unit) {
                try { macros = withContext(Dispatchers.IO) { store.list() } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = failure.message }
                finally { loading = false }
            }
            Surface(shape = OverlayDialogShape, color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        IconButton(onClick = { back() }, enabled = !switching) {
                            Icon(painterResource(UiR.drawable.ic_back), stringResource(R.string.content_desc_back))
                        }
                        Text(stringResource(R.string.advanced_switch_macro), style = MaterialTheme.typography.titleLarge)
                    }
                    if (loading || switching) LinearProgressIndicator(Modifier.fillMaxWidth())
                    error?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                        items(macros, key = { it.id }) { macro ->
                            ListItem(headlineContent = { Text(macro.name, maxLines = 2) },
                                leadingContent = { Icon(painterResource(R.drawable.ic_advanced_code), null) },
                                trailingContent = { if (macro.id == currentId) Icon(painterResource(UiR.drawable.ic_check), null) },
                                modifier = Modifier.clickable(enabled = !loading && !switching) {
                                    if (macro.id == currentId) back()
                                    else {
                                        switching = true; error = null
                                        lifecycleScope.launch {
                                            try {
                                                if (onSwitch(macro.id)) { switching = false; back() }
                                                else error = context.getString(R.string.library_advanced_load_failed)
                                            } catch (cancelled: CancellationException) { throw cancelled }
                                            catch (failure: Exception) { error = failure.message }
                                            finally { switching = false }
                                        }
                                    }
                                })
                        }
                    }
                }
            }
        } }
    }
    override fun back() { if (!switching) super.back() }
}
