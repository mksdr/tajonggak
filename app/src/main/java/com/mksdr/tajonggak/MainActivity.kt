package com.mksdr.tajonggak

import android.content.ActivityNotFoundException
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mksdr.tajonggak.ui.theme.타종각Theme

class MainActivity : ComponentActivity() {
    private val viewModel: BellViewModel by viewModels()
    private val alarmSettings = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { viewModel.onSettingsResult() }
    private val openAudioDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> viewModel.onAudioDocumentSelected(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            타종각Theme {
                LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
                    viewModel.stopPreview()
                }
                val bells by viewModel.bells.collectAsStateWithLifecycle(initialValue = emptyList())
                val audioAssets by viewModel.audioAssets.collectAsStateWithLifecycle(initialValue = emptyList())
                val unavailableAudioAssets by viewModel.unavailableAudioAssets.collectAsStateWithLifecycle()
                val audioUiState by viewModel.audioUiState.collectAsStateWithLifecycle()
                val previewUiState by viewModel.previewUiState.collectAsStateWithLifecycle(
                    initialValue = AudioPreviewUiState()
                )
                val pendingIds by viewModel.pendingIds.collectAsStateWithLifecycle()
                val folderContents by viewModel.folderContents.collectAsStateWithLifecycle(initialValue = null)
                val folderErrorMessage by viewModel.folderErrorMessage.collectAsStateWithLifecycle()
                BellScreen(
                    bells = bells,
                    audioAssets = audioAssets,
                    unavailableAudioAssets = unavailableAudioAssets,
                    audioUiState = audioUiState,
                    previewUiState = previewUiState,
                    needsAccess = pendingIds.isNotEmpty(),
                    onAdd = viewModel::add,
                    onUpdate = viewModel::update,
                    onToggle = viewModel::setEnabled,
                    onDelete = viewModel::delete,
                    onSettings = ::openAlarmSettings,
                    onDismiss = viewModel::dismissAccess,
                    onImportAudio = ::launchAudioDocumentPicker,
                    onCancelImportAudio = viewModel::cancelAudioImport,
                    onEditAudio = viewModel::openAudioEditor,
                    onSaveAudioEditor = viewModel::saveAudioEditor,
                    onCancelAudioEditor = viewModel::cancelAudioEditor,
                    onDeleteAudio = viewModel::deleteAudioAsset,
                    onPreviewAudio = viewModel::startPreviewAsset,
                    onPreviewEditorClip = viewModel::startPreviewEditorClip,
                    onStopPreview = viewModel::stopPreview,
                    onDismissAudioError = viewModel::clearAudioError,
                    onConsumeBellAudioSelection = viewModel::consumePendingBellAudioSelection,
                    onConsumeDeletedAudioAsset = viewModel::consumeDeletedAudioAssetEvent,
                    folderContents = folderContents,
                    folderErrorMessage = folderErrorMessage,
                    folderActions = BellFolderActions(
                        onCreate = viewModel::createFolder,
                        onRename = viewModel::renameFolder,
                        onDelete = viewModel::deleteFolder,
                        onMove = viewModel::moveBellToFolder,
                        onDismissError = viewModel::dismissFolderError
                    )
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onResume()
    }

    private fun launchAudioDocumentPicker(assignToBellOnSave: Boolean) {
        if (!viewModel.beginAudioPickerRequest(assignToBellOnSave)) return
        try {
            openAudioDocument.launch(arrayOf("audio/*"))
        } catch (_: ActivityNotFoundException) {
            viewModel.onAudioPickerLaunchFailed()
        } catch (_: SecurityException) {
            viewModel.onAudioPickerLaunchFailed()
        }
    }

    private fun openAlarmSettings() {
        val candidates = exactAlarmSettingsIntents(packageName)
        for (intent in candidates) {
            try {
                alarmSettings.launch(intent)
                return
            } catch (_: ActivityNotFoundException) {
                // Try the next fallback settings screen.
            } catch (_: SecurityException) {
                // Some devices restrict launching the package-scoped settings screen directly.
            }
        }
        viewModel.dismissAccess()
        val message = when (exactAlarmPermissionModel()) {
            ExactAlarmPermissionModel.USE_EXACT_ALARM ->
                "앱 설정에서 정확한 알람 권한 상태를 확인해 주세요."
            else ->
                "설정에서 알람 및 리마인더 권한을 허용해 주세요."
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
