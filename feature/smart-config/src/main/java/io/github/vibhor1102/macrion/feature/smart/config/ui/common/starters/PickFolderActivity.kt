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
package io.github.vibhor1102.macrion.feature.smart.config.ui.common.starters

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.Log
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.domain.model.action.CaptureScreenshot
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@AndroidEntryPoint
class PickFolderActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_REQUEST_ID = "starterRequestId"

        internal fun getStartIntent(context: Context, requestId: String): Intent =
            Intent(context, PickFolderActivity::class.java)
                .putExtra(EXTRA_REQUEST_ID, requestId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
    }

    @Inject lateinit var editionRepository: EditionRepository
    @Inject lateinit var overlayManager: OverlayManager
    private val viewModel: PickFolderViewModel by viewModels()
    private var pickerStarted = false

    private val openDocumentTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        val draft = editionRepository.currentEventDraft
        val action = editionRepository.editionState.getEditedAction<CaptureScreenshot>()
        if (treeUri != null && !isFinishing && ownsRequest() && draft != null && action != null) {
            viewModel.storeFolder(ScreenshotFolderSelection(treeUri, draft, action.id))
        } else {
            finishActivity()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!ownsRequest()) {
            finish()
            return
        }
        setContentView(FrameLayout(this).apply { setBackgroundColor(Color.TRANSPARENT) })
        onBackPressedDispatcher.addCallback(this) { finishActivity() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                viewModel.folder.filterNotNull().collect(::saveSelectedFolder)
            }
        }
        pickerStarted = savedInstanceState?.getBoolean("folderPickerStarted") == true
        if (pickerStarted) return
        try {
            pickerStarted = true
            openDocumentTreeLauncher.launch(null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch OPEN_DOCUMENT_TREE", e)
            finishActivity()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("folderPickerStarted", pickerStarted)
        super.onSaveInstanceState(outState)
    }

    private fun ownsRequest(): Boolean =
        overlayManager.ownsStarterRequest(intent.getStringExtra(EXTRA_REQUEST_ID))

    private fun finishActivity() {
        if (isFinishing) return
        if (ownsRequest()) overlayManager.navigateUp(this)
        finish()
    }

    private suspend fun saveSelectedFolder(selection: ScreenshotFolderSelection) {
        val (treeUri, draft, actionId) = selection
        if (!isFinishing && ownsRequest() && editionRepository.currentEventDraft === draft) {
            val folderName = withContext(Dispatchers.IO) { getFolderName(treeUri) }
            val currentAction = editionRepository.editionState.getEditedAction<CaptureScreenshot>()
            if (!isFinishing && ownsRequest() && editionRepository.currentEventDraft === draft &&
                currentAction != null && currentAction.id == actionId
            ) {
                try {
                    val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    contentResolver.takePersistableUriPermission(treeUri, takeFlags)
                    editionRepository.updateEditedAction(
                        currentAction.copy(screenshotFolderUri = treeUri.toString(), screenshotFolderName = folderName),
                    )
                } catch (error: Exception) {
                    Log.w(TAG, "Failed to persist URI permission or update folder", error)
                }
            }
        }
        finishActivity()
    }

    private fun getFolderName(treeUri: Uri): String {
        return try {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
            contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)
                } else null
            } ?: treeUri.lastPathSegment ?: "Custom folder"
        } catch (e: Exception) {
            treeUri.lastPathSegment ?: "Custom folder"
        }
    }
}

internal class PickFolderViewModel : ViewModel() {
    private val selectedFolder = MutableStateFlow<ScreenshotFolderSelection?>(null)
    val folder = selectedFolder.asStateFlow()

    fun storeFolder(selection: ScreenshotFolderSelection) {
        selectedFolder.value = selection
    }
}

internal data class ScreenshotFolderSelection(
    val uri: Uri,
    val draft: ScenarioEditor.EventDraft,
    val actionId: Identifier,
)

private const val TAG = "PickFolderActivity"
