package com.mksdr.tajonggak

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerLayoutType
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt

private const val NO_ENTITY_ID_SENTINEL = -1L
private const val UNCLASSIFIED_BELLS_SCOPE = 0L

private val DayOfWeek.label: String
    get() = getDisplayName(TextStyle.SHORT, Locale.KOREAN)

internal fun restoreScheduleFailureReason(raw: Any?): ScheduleFailureReason = when (raw) {
    is Int -> ScheduleFailureReason.fromStorageCode(raw)
    // Preserve backward compatibility with saved editor state from v1 (scheduleFailed: Boolean).
    is Boolean -> if (raw) ScheduleFailureReason.SCHEDULER_ERROR else ScheduleFailureReason.NONE
    else -> ScheduleFailureReason.SCHEDULER_ERROR
}

internal val BellItemSaver = listSaver<BellItem?, Any>(
    save = { bell ->
        if (bell == null) emptyList()
        else listOf(
            bell.id,
            bell.name,
            bell.hour,
            bell.minute,
            bell.selectedDays.toDaysMask(),
            bell.isEnabled,
            bell.failureReason.storageCode,
            bell.audioAssetId ?: NO_ENTITY_ID_SENTINEL,
            bell.volume
        )
    },
    restore = { saved ->
        if (saved.isEmpty()) null
        else BellItem(
            id = saved[0] as Long,
            name = saved[1] as String,
            hour = saved[2] as Int,
            minute = saved[3] as Int,
            selectedDays = (saved[4] as Int).toDays(),
            isEnabled = saved[5] as Boolean,
            failureReason = restoreScheduleFailureReason(saved.getOrNull(6)),
            audioAssetId = (saved.getOrNull(7) as? Long)?.takeIf { it > 0L },
            volume = (saved.getOrNull(8) as? Int)?.coerceIn(MIN_BELL_VOLUME, MAX_BELL_VOLUME)
                ?: DEFAULT_BELL_VOLUME
        )
    }
)

internal data class BellEditorDraft(
    val editingBellId: Long?,
    val name: String,
    val hour: Int,
    val minute: Int,
    val daysMask: Int,
    val audioAssetId: Long?,
    val volume: Int
)

internal val BellEditorDraftSaver = listSaver<BellEditorDraft?, Any>(
    save = { draft ->
        if (draft == null) emptyList()
        else listOf(
            draft.editingBellId ?: NO_ENTITY_ID_SENTINEL,
            draft.name,
            draft.hour,
            draft.minute,
            draft.daysMask,
            draft.audioAssetId ?: NO_ENTITY_ID_SENTINEL,
            draft.volume
        )
    },
    restore = { saved ->
        if (saved.isEmpty()) null
        else BellEditorDraft(
            editingBellId = (saved[0] as Long).takeIf { it > 0L },
            name = saved[1] as String,
            hour = saved[2] as Int,
            minute = saved[3] as Int,
            daysMask = saved[4] as Int,
            audioAssetId = (saved.getOrNull(5) as? Long)?.takeIf { it > 0L },
            volume = (saved.getOrNull(6) as? Int)?.coerceIn(MIN_BELL_VOLUME, MAX_BELL_VOLUME)
                ?: DEFAULT_BELL_VOLUME
        )
    }
)

@Composable
fun BellScreen(
    bells: List<BellItem>,
    needsAccess: Boolean,
    onAdd: (String, Int, Int, Set<DayOfWeek>) -> Unit,
    onUpdate: (Long, String, Int, Int, Set<DayOfWeek>) -> Unit,
    onToggle: (Long, Boolean) -> Unit,
    onDelete: (Long) -> Unit,
    onSettings: () -> Unit,
    onDismiss: () -> Unit,
    permissionModel: ExactAlarmPermissionModel = exactAlarmPermissionModel()
) {
    BellScreen(
        bells = bells,
        audioAssets = emptyList(),
        unavailableAudioAssets = emptyMap(),
        audioUiState = AudioUiState(),
        previewUiState = AudioPreviewUiState(),
        needsAccess = needsAccess,
        onAdd = { name, hour, minute, days, _, _ -> onAdd(name, hour, minute, days) },
        onUpdate = { id, name, hour, minute, days, _, _ -> onUpdate(id, name, hour, minute, days) },
        onToggle = onToggle,
        onDelete = onDelete,
        onSettings = onSettings,
        onDismiss = onDismiss,
        onImportAudio = {},
        onCancelImportAudio = {},
        onEditAudio = {},
        onSaveAudioEditor = { _, _, _ -> },
        onCancelAudioEditor = {},
        onDeleteAudio = {},
        onPreviewAudio = {},
        onPreviewEditorClip = { _, _ -> },
        onStopPreview = {},
        onDismissAudioError = {},
        onConsumeBellAudioSelection = {},
        onConsumeDeletedAudioAsset = {},
        permissionModel = permissionModel
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BellScreen(
    bells: List<BellItem>,
    audioAssets: List<AudioAsset>,
    unavailableAudioAssets: Map<Long, AudioFileAvailability>,
    audioUiState: AudioUiState,
    previewUiState: AudioPreviewUiState,
    needsAccess: Boolean,
    onAdd: (String, Int, Int, Set<DayOfWeek>, Long?, Int) -> Unit,
    onUpdate: (Long, String, Int, Int, Set<DayOfWeek>, Long?, Int) -> Unit,
    onToggle: (Long, Boolean) -> Unit,
    onDelete: (Long) -> Unit,
    onSettings: () -> Unit,
    onDismiss: () -> Unit,
    onImportAudio: (assignToBellOnSave: Boolean) -> Unit,
    onCancelImportAudio: () -> Unit,
    onEditAudio: (AudioAsset) -> Unit,
    onSaveAudioEditor: (String, Long, Long) -> Unit,
    onCancelAudioEditor: () -> Unit,
    onDeleteAudio: (Long) -> Unit,
    onPreviewAudio: (Long) -> Unit,
    onPreviewEditorClip: (Long, Long) -> Unit,
    onStopPreview: () -> Unit,
    onDismissAudioError: () -> Unit,
    onConsumeBellAudioSelection: (Long) -> Unit,
    onConsumeDeletedAudioAsset: (Long) -> Unit,
    permissionModel: ExactAlarmPermissionModel = exactAlarmPermissionModel(),
    folderContents: BellFolderContents? = null,
    folderActions: BellFolderActions? = null,
    folderErrorMessage: String? = null
) {
    var destination by rememberSaveable { mutableStateOf(AppDestination.BELL_LIST) }
    var folderScope by rememberSaveable { mutableStateOf<Long?>(null) }
    var moveBellId by rememberSaveable { mutableStateOf<Long?>(null) }
    var editorDraft by rememberSaveable(stateSaver = BellEditorDraftSaver) {
        mutableStateOf<BellEditorDraft?>(null)
    }
    val assetsById = remember(audioAssets) { audioAssets.associateBy { it.id } }
    val activeFolder = folderContents?.folders?.firstOrNull { it.id == folderScope }
    val openFolders = {
        folderScope = null
        destination = AppDestination.BELL_FOLDERS
    }

    LaunchedEffect(destination, folderScope, folderContents) {
        if (
            destination == AppDestination.BELL_LIST &&
            folderScope != null && folderScope != UNCLASSIFIED_BELLS_SCOPE &&
            folderContents != null && activeFolder == null
        ) {
            openFolders()
        }
    }

    LaunchedEffect(audioUiState.pendingBellAudioSelection) {
        val selection = audioUiState.pendingBellAudioSelection ?: return@LaunchedEffect
        if (editorDraft != null) {
            editorDraft = editorDraft?.copy(audioAssetId = selection.assetId)
            destination = AppDestination.BELL_LIST
        }
        onConsumeBellAudioSelection(selection.eventId)
    }

    LaunchedEffect(audioUiState.deletedAudioAssetEvent) {
        val deleted = audioUiState.deletedAudioAssetEvent ?: return@LaunchedEffect
        if (editorDraft?.audioAssetId == deleted.assetId) {
            editorDraft = editorDraft?.copy(audioAssetId = null)
        }
        onConsumeDeletedAudioAsset(deleted.eventId)
    }

    val editorSession = audioUiState.editorSession
    when {
        editorSession != null -> {
            AudioEditorScreen(
                session = editorSession,
                previewUiState = previewUiState,
                isSaving = audioUiState.isSaving,
                errorMessage = audioUiState.errorMessage,
                onPreviewClip = onPreviewEditorClip,
                onStopPreview = onStopPreview,
                onSave = onSaveAudioEditor,
                onCancel = onCancelAudioEditor,
                onDismissError = onDismissAudioError
            )
        }
        destination == AppDestination.AUDIO_LIBRARY || destination == AppDestination.AUDIO_PICKER -> {
            val isPickerMode = destination == AppDestination.AUDIO_PICKER && editorDraft != null
            AudioLibraryScreen(
                mode = if (isPickerMode) AudioLibraryMode.PICKER else AudioLibraryMode.MANAGE,
                audioAssets = audioAssets,
                bells = bells,
                unavailableAudioAssets = unavailableAudioAssets,
                selectedAudioAssetId = if (isPickerMode) editorDraft?.audioAssetId else null,
                previewUiState = previewUiState,
                isImporting = audioUiState.isImporting,
                errorMessage = audioUiState.errorMessage,
                onBack = {
                    destination = AppDestination.BELL_LIST
                },
                onImportAudio = { onImportAudio(isPickerMode) },
                onSelectAudio = { selectedAssetId ->
                    editorDraft = editorDraft?.copy(audioAssetId = selectedAssetId)
                    destination = AppDestination.BELL_LIST
                },
                onEditAudio = onEditAudio,
                onDeleteAudio = onDeleteAudio,
                onPreviewAudio = onPreviewAudio,
                onStopPreview = onStopPreview,
                onDismissError = onDismissAudioError
            )
        }
        destination == AppDestination.BELL_FOLDERS && folderActions != null -> {
            BellFoldersScreen(
                folders = folderContents?.folders.orEmpty(),
                onOpen = { folderId ->
                    folderScope = folderId ?: UNCLASSIFIED_BELLS_SCOPE
                    destination = AppDestination.BELL_LIST
                },
                onBack = { destination = AppDestination.BELL_LIST },
                actions = folderActions
            )
        }
        else -> {
            val scope = folderScope
            val visibleBells = remember(scope, folderContents, bells) {
                if (scope == null) bells
                else folderContents?.bellsIn(scope.takeUnless { it == UNCLASSIFIED_BELLS_SCOPE }, bells).orEmpty()
            }
            val title = when (scope) {
                null -> "종소리"
                UNCLASSIFIED_BELLS_SCOPE -> UNCLASSIFIED_BELLS_LABEL
                else -> activeFolder?.name ?: "폴더"
            }
            BackHandler(enabled = scope != null, onBack = openFolders)
            BellListContent(
                bells = visibleBells,
                title = title,
                onBack = if (scope != null) openFolders else null,
                onOpenFolders = if (scope == null && folderActions != null) openFolders else null,
                assetsById = assetsById,
                unavailableAudioAssets = unavailableAudioAssets,
                audioErrorMessage = if (editorDraft == null) audioUiState.errorMessage else null,
                permissionModel = permissionModel,
                onOpenAudioLibrary = {
                    onStopPreview()
                    destination = AppDestination.AUDIO_LIBRARY
                },
                onStartAddBell = if (scope == null || scope == UNCLASSIFIED_BELLS_SCOPE) ({
                    val defaultTime = LocalTime.now().plusMinutes(1)
                    editorDraft = BellEditorDraft(
                        editingBellId = null,
                        name = "",
                        hour = defaultTime.hour,
                        minute = defaultTime.minute,
                        daysMask = 0,
                        audioAssetId = null,
                        volume = DEFAULT_BELL_VOLUME
                    )
                }) else null,
                onStartEditBell = { bell ->
                    editorDraft = BellEditorDraft(
                        editingBellId = bell.id,
                        name = bell.name,
                        hour = bell.hour,
                        minute = bell.minute,
                        daysMask = bell.selectedDays.toDaysMask(),
                        audioAssetId = bell.audioAssetId,
                        volume = bell.volume
                    )
                },
                onToggle = onToggle,
                onDelete = onDelete,
                onMoveBell = if (folderActions != null && !folderContents?.folders.isNullOrEmpty()) {
                    { bellId -> moveBellId = bellId }
                } else null,
                onSettings = onSettings,
                onDismissAudioError = onDismissAudioError
            )

            val bellToMove = bells.firstOrNull { it.id == moveBellId }
            if (bellToMove != null && folderActions != null && folderContents != null) {
                val currentFolderId = folderContents.folderByBellId[bellToMove.id]
                MoveBellDialog(
                    folders = folderContents.folders,
                    currentFolderId = currentFolderId,
                    onDismiss = { moveBellId = null },
                    onMove = { folderId ->
                        moveBellId = null
                        if (folderId != currentFolderId) folderActions.onMove(bellToMove.id, folderId)
                    }
                )
            }

            val currentDraft = editorDraft
            if (currentDraft != null) {
                BellEditorDialog(
                    draft = currentDraft,
                    assetsById = assetsById,
                    unavailableAudioAssets = unavailableAudioAssets,
                    isImportingAudio = audioUiState.isImporting,
                    audioErrorMessage = audioUiState.errorMessage,
                    onUpdateDraft = { transform ->
                        editorDraft = editorDraft?.let(transform)
                    },
                    onOpenAudioPicker = {
                        onStopPreview()
                        destination = AppDestination.AUDIO_PICKER
                    },
                    onImportAudioForBell = {
                        onImportAudio(true)
                    },
                    onDismissAudioError = onDismissAudioError,
                    onDismiss = {
                        onDismissAudioError()
                        editorDraft = null
                    },
                    onSave = { name, hour, minute, days, audioAssetId, volume ->
                        val targetId = currentDraft.editingBellId
                        editorDraft = null
                        if (targetId == null) {
                            onAdd(name, hour, minute, days, audioAssetId, volume)
                        } else {
                            onUpdate(targetId, name, hour, minute, days, audioAssetId, volume)
                        }
                    }
                )
            }

            if (needsAccess) {
                AlertDialog(
                    onDismissRequest = onDismiss,
                    title = { Text("정확한 알람 권한이 필요합니다") },
                    text = {
                        Text(
                            when (permissionModel) {
                                ExactAlarmPermissionModel.USE_EXACT_ALARM ->
                                    "기기 설정이나 정책으로 정확한 알람 예약이 제한되어 있습니다. 앱 설정을 확인해 주세요."
                                else ->
                                    "설정에서 ‘알람 및 리마인더’를 허용해 주세요. 권한이 허용되면 예약에 실패한 종소리가 자동으로 다시 예약되며, 직접 끈 종소리는 꺼진 상태로 유지됩니다."
                            }
                        )
                    },
                    confirmButton = {
                        if (permissionModel != ExactAlarmPermissionModel.NONE) {
                            TextButton(onClick = onSettings) { Text("설정 열기") }
                        }
                    },
                    dismissButton = { TextButton(onClick = onDismiss) { Text("나중에") } }
                )
            }
        }
    }

    if (audioUiState.isImporting) {
        AudioImportLoadingDialog(onCancel = onCancelImportAudio)
    }
    if (folderErrorMessage != null && folderActions != null) {
        AlertDialog(
            onDismissRequest = folderActions.onDismissError,
            text = { Text(folderErrorMessage) },
            confirmButton = { TextButton(onClick = folderActions.onDismissError) { Text("확인") } }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun BellListContent(
    bells: List<BellItem>,
    title: String,
    onBack: (() -> Unit)?,
    onOpenFolders: (() -> Unit)?,
    assetsById: Map<Long, AudioAsset>,
    unavailableAudioAssets: Map<Long, AudioFileAvailability>,
    audioErrorMessage: String?,
    permissionModel: ExactAlarmPermissionModel,
    onOpenAudioLibrary: () -> Unit,
    onStartAddBell: (() -> Unit)?,
    onStartEditBell: (BellItem) -> Unit,
    onToggle: (Long, Boolean) -> Unit,
    onDelete: (Long) -> Unit,
    onMoveBell: ((Long) -> Unit)?,
    onSettings: () -> Unit,
    onDismissAudioError: () -> Unit
) {
    val hasPermissionBlockedBells = bells.any { it.needsExactAlarmPermission }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    if (onBack != null) TextButton(onClick = onBack) { Text("뒤로") }
                },
                actions = {
                    if (onOpenFolders != null) {
                        TextButton(onClick = onOpenFolders) { Text("폴더") }
                    }
                    TextButton(
                        onClick = onOpenAudioLibrary,
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { contentDescription = "음원 관리" }
                    ) {
                        Text("음원 관리")
                    }
                }
            )
        },
        floatingActionButton = {
            if (onStartAddBell != null) {
                FloatingActionButton(
                    onClick = onStartAddBell,
                    modifier = Modifier.semantics { contentDescription = "종소리 추가" }
                ) { Text("+", style = MaterialTheme.typography.headlineMedium) }
            }
        }
    ) { padding ->
        if (bells.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                if (audioErrorMessage != null) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 16.dp)
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text(
                                text = audioErrorMessage,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(onClick = onDismissAudioError) { Text("닫기") }
                            }
                        }
                    }
                }
                val emptyMessage = if (onStartAddBell != null) {
                    "등록된 종소리가 없습니다"
                } else {
                    "이 폴더에 종소리가 없습니다"
                }
                Text(emptyMessage, style = MaterialTheme.typography.titleMedium)
                if (onStartAddBell != null) Text("+ 버튼으로 새 종소리를 추가하세요.")
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (audioErrorMessage != null) {
                    item(key = "bell-list-audio-error") {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                Modifier.padding(
                                    start = 16.dp,
                                    top = 12.dp,
                                    end = 16.dp,
                                    bottom = 4.dp
                                )
                            ) {
                                Text(
                                    text = audioErrorMessage,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    TextButton(onClick = onDismissAudioError) { Text("닫기") }
                                }
                            }
                        }
                    }
                }
                if (hasPermissionBlockedBells) {
                    item(key = "exact-alarm-permission-banner") {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                Modifier.padding(
                                    start = 16.dp,
                                    top = 16.dp,
                                    end = 16.dp,
                                    bottom = 8.dp
                                )
                            ) {
                                Text(
                                    "정확한 알람 권한 대기 중",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                Text(
                                    when (permissionModel) {
                                        ExactAlarmPermissionModel.USE_EXACT_ALARM ->
                                            "기기 설정이나 정책으로 정확한 알람 예약이 제한되어 있습니다. 앱 설정을 확인해 주세요."
                                        else ->
                                            "권한을 허용하면 권한 부족으로 예약에 실패한 종소리가 자동으로 다시 예약됩니다. 직접 끈 종소리는 꺼진 상태로 유지됩니다."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                                if (permissionModel != ExactAlarmPermissionModel.NONE) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        TextButton(onClick = onSettings) {
                                            Text("권한 설정")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                items(bells, key = { it.id }) { bell ->
                    val audioSummary = formatBellAudioSummary(bell.audioAssetId, assetsById)
                    val volumeSummary = formatBellVolumeSummary(bell.volume)
                    val audioWarning = bell.audioAssetId
                        ?.let { unavailableAudioAssets[it] }
                        ?.toBellCardWarningMessage()
                    Card(
                        onClick = { onStartEditBell(bell) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = bell.name,
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        "%02d:%02d".format(Locale.KOREA, bell.hour, bell.minute),
                                        style = MaterialTheme.typography.headlineLarge,
                                        color = if (bell.isEnabled) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        bell.selectedDays.sorted().joinToString(" ") { it.label }
                                            .ifEmpty { "한 번만" }
                                    )
                                    Text(
                                        text = audioSummary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                    Text(
                                        text = volumeSummary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (bell.volume <= MIN_BELL_VOLUME) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                                Switch(
                                    checked = bell.isEnabled,
                                    onCheckedChange = { onToggle(bell.id, it) },
                                    modifier = Modifier.semantics { contentDescription = bell.name }
                                )
                            }
                            if (audioWarning != null) {
                                Text(
                                    text = audioWarning,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                            when (bell.failureReason) {
                                ScheduleFailureReason.PERMISSION_DENIED -> {
                                    Text(
                                        "정확한 알람 권한이 없어 예약에 실패했습니다. 권한을 허용하면 다시 예약됩니다.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                }
                                ScheduleFailureReason.SCHEDULER_ERROR -> {
                                    Text(
                                        "예약할 수 없어 종소리를 껐습니다. 다시 켜서 시도해 주세요.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                }
                                ScheduleFailureReason.NONE -> Unit
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                if (onMoveBell != null) {
                                    TextButton(
                                        onClick = { onMoveBell(bell.id) },
                                        modifier = Modifier.semantics {
                                            contentDescription = "${bell.name} 폴더로 이동"
                                        }
                                    ) { Text("폴더로 이동") }
                                }
                                if (bell.needsExactAlarmPermission) {
                                    TextButton(
                                        onClick = { onToggle(bell.id, false) },
                                        modifier = Modifier
                                            .defaultMinSize(minHeight = 48.dp)
                                            .semantics {
                                                contentDescription = "${bell.name} 예약 취소"
                                            }
                                    ) {
                                        Text("예약 취소")
                                    }
                                }
                                TextButton(
                                    onClick = { onStartEditBell(bell) },
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 48.dp)
                                        .semantics { contentDescription = "${bell.name} 수정" }
                                ) {
                                    Text("수정")
                                }
                                TextButton(
                                    onClick = { onDelete(bell.id) },
                                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                                ) {
                                    Text("삭제", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun BellEditorDialog(
    draft: BellEditorDraft,
    assetsById: Map<Long, AudioAsset>,
    unavailableAudioAssets: Map<Long, AudioFileAvailability>,
    isImportingAudio: Boolean,
    audioErrorMessage: String?,
    onUpdateDraft: ((BellEditorDraft) -> BellEditorDraft) -> Unit,
    onOpenAudioPicker: () -> Unit,
    onImportAudioForBell: () -> Unit,
    onDismissAudioError: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (String, Int, Int, Set<DayOfWeek>, Long?, Int) -> Unit
) {
    val isEditing = draft.editingBellId != null
    val days = draft.daysMask.toDays()
    val time = key(draft.editingBellId) {
        rememberTimePickerState(
            initialHour = draft.hour,
            initialMinute = draft.minute,
            is24Hour = true
        )
    }

    LaunchedEffect(time.hour, time.minute) {
        onUpdateDraft { current ->
            if (current.hour == time.hour && current.minute == time.minute) {
                current
            } else {
                current.copy(hour = time.hour, minute = time.minute)
            }
        }
    }

    val selectedAudioSummary = formatBellAudioSummary(draft.audioAssetId, assetsById)
    val selectedAudioWarning = draft.audioAssetId
        ?.let { unavailableAudioAssets[it] }
        ?.toBellEditorWarningMessage()

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier
                .widthIn(max = 440.dp)
                .fillMaxWidth()
                .padding(8.dp),
            shape = MaterialTheme.shapes.extraLarge
        ) {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    if (isEditing) "종소리 수정" else "종소리 추가",
                    style = MaterialTheme.typography.titleLarge
                )
                OutlinedTextField(
                    value = draft.name,
                    onValueChange = { updated -> onUpdateDraft { it.copy(name = updated) } },
                    label = { Text("종소리 이름") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                )
                TimePicker(state = time, layoutType = TimePickerLayoutType.Vertical)
                Text(if (days.isEmpty()) "요일을 선택하지 않으면 한 번만 울립니다" else "매주 반복")
                FlowRow(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)
                ) {
                    DayOfWeek.values().forEach { day ->
                        val selected = day in days
                        FilterChip(
                            selected = selected,
                            onClick = {
                                val nextMask = (if (selected) days - day else days + day).toDaysMask()
                                onUpdateDraft { it.copy(daysMask = nextMask) }
                            },
                            label = { Text(day.label) }
                        )
                    }
                }

                // Audio selection section
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "음원 선택",
                        style = MaterialTheme.typography.titleSmall
                    )
                    OutlinedCard(
                        onClick = {
                            onUpdateDraft { it.copy(hour = time.hour, minute = time.minute) }
                            onOpenAudioPicker()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .semantics { contentDescription = "음원 선택 변경" }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = selectedAudioSummary,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (selectedAudioWarning != null) {
                                    Text(
                                        text = selectedAudioWarning,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            Text(
                                text = "변경",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            onClick = {
                                onUpdateDraft { it.copy(hour = time.hour, minute = time.minute) }
                                onImportAudioForBell()
                            },
                            enabled = !isImportingAudio,
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .semantics { contentDescription = "종소리 편집에서 새 음원 가져오기" }
                        ) {
                            Text("새 음원 가져오기")
                        }
                    }
                    if (audioErrorMessage != null) {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(start = 12.dp, top = 8.dp, end = 12.dp, bottom = 4.dp)) {
                                Text(
                                    text = audioErrorMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    TextButton(onClick = onDismissAudioError) { Text("닫기") }
                                }
                            }
                        }
                    }
                }

                // Individual volume control section
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "개별 음량",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = if (draft.volume <= MIN_BELL_VOLUME) "0% (무음)" else "${draft.volume}%",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (draft.volume <= MIN_BELL_VOLUME) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                        )
                    }
                    Slider(
                        value = draft.volume.toFloat(),
                        onValueChange = { raw ->
                            val percent = raw.roundToInt().coerceIn(MIN_BELL_VOLUME, MAX_BELL_VOLUME)
                            onUpdateDraft { it.copy(volume = percent) }
                        },
                        valueRange = MIN_BELL_VOLUME.toFloat()..MAX_BELL_VOLUME.toFloat(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics {
                                contentDescription = "종소리 개별 음량 슬라이더"
                                stateDescription = if (draft.volume <= MIN_BELL_VOLUME) {
                                    "0퍼센트, 무음"
                                } else {
                                    "${draft.volume}퍼센트"
                                }
                            }
                    )
                    if (draft.volume <= MIN_BELL_VOLUME) {
                        Text(
                            text = "무음(0%)으로 설정되어 예약 시각에 소리가 울리지 않습니다.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Text(
                        text = "시스템 기본 알람음과 사용자 지정 음원 모두에 적용되는 개별 종소리 음량입니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) { Text("취소") }
                    Button(
                        enabled = draft.name.isNotBlank(),
                        onClick = {
                            onSave(
                                draft.name,
                                time.hour,
                                time.minute,
                                days,
                                draft.audioAssetId,
                                draft.volume
                            )
                        },
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) { Text(if (isEditing) "저장" else "추가") }
                }
            }
        }
    }
}
