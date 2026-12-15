package com.mksdr.tajonggak

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToLong

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AudioLibraryScreen(
    mode: AudioLibraryMode,
    audioAssets: List<AudioAsset>,
    bells: List<BellItem>,
    unavailableAudioAssets: Map<Long, AudioFileAvailability>,
    selectedAudioAssetId: Long?,
    previewUiState: AudioPreviewUiState,
    isImporting: Boolean,
    errorMessage: String?,
    onBack: () -> Unit,
    onImportAudio: () -> Unit,
    onSelectAudio: (Long?) -> Unit,
    onEditAudio: (AudioAsset) -> Unit,
    onDeleteAudio: (Long) -> Unit,
    onPreviewAudio: (Long) -> Unit,
    onStopPreview: () -> Unit,
    onDismissError: () -> Unit
) {
    var pendingDeleteAssetId by rememberSaveable { mutableStateOf<Long?>(null) }
    val pendingDeleteAsset = pendingDeleteAssetId?.let { id -> audioAssets.firstOrNull { it.id == id } }

    BackHandler(enabled = !isImporting) {
        onStopPreview()
        onBack()
    }
    DisposableEffect(Unit) {
        onDispose { onStopPreview() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    TextButton(
                        onClick = {
                            onStopPreview()
                            onBack()
                        },
                        enabled = !isImporting,
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { contentDescription = "뒤로 가기" }
                    ) {
                        Text("뒤로")
                    }
                },
                title = {
                    Text(
                        text = if (mode == AudioLibraryMode.PICKER) "음원 선택" else "음원 라이브러리",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                actions = {
                    TextButton(
                        onClick = onImportAudio,
                        enabled = !isImporting,
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { contentDescription = "새 음원 가져오기" }
                    ) {
                        Text("가져오기")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { if (!isImporting) onImportAudio() },
                modifier = Modifier.semantics { contentDescription = "새 음원 추가" }
            ) {
                Text("+", style = MaterialTheme.typography.headlineMedium)
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (errorMessage != null) {
                item(key = "audio-error-banner") {
                    AudioBannerCard(
                        message = errorMessage,
                        isError = true,
                        onDismiss = onDismissError
                    )
                }
            }

            val previewNotice = previewUiState.displayErrorMessage
            if (previewNotice != null && previewUiState.target != PreviewTarget.Editor) {
                item(key = "audio-preview-notice") {
                    AudioBannerCard(
                        message = previewNotice,
                        isError = previewUiState.state != AudioPreviewState.BLOCKED_BY_SCHEDULED_PLAYBACK,
                        onDismiss = onStopPreview
                    )
                }
            }

            item(key = "system-default-audio") {
                val isDefaultSelected = mode == AudioLibraryMode.PICKER && selectedAudioAssetId == null
                if (mode == AudioLibraryMode.PICKER) {
                    Card(
                        onClick = {
                            onStopPreview()
                            onSelectAudio(null)
                        },
                        colors = CardDefaults.cardColors(
                            containerColor = if (isDefaultSelected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            }
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = SYSTEM_DEFAULT_AUDIO_LABEL,
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.weight(1f)
                                )
                                if (isDefaultSelected) {
                                    Text(
                                        text = "선택됨",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                            Text(
                                text = "$SYSTEM_DEFAULT_DURATION_LABEL · 기기 기본 알람음을 사용합니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                } else {
                    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp)) {
                            Text(
                                text = SYSTEM_DEFAULT_AUDIO_LABEL,
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "$SYSTEM_DEFAULT_DURATION_LABEL · 기본 종소리 및 사용자 지정 음원 재생 불가 시 대체 음원으로 사용됩니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                }
            }

            item(key = "custom-audio-section-header") {
                Text(
                    text = "사용자 지정 음원 (${audioAssets.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            if (audioAssets.isEmpty()) {
                item(key = "audio-empty-state") {
                    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "등록된 사용자 지정 음원이 없습니다",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "기기의 오디오 파일을 가져와 원하는 구간(최대 5분)만 잘라 종소리로 사용할 수 있습니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = onImportAudio,
                                enabled = !isImporting,
                                modifier = Modifier
                                    .padding(top = 4.dp)
                                    .defaultMinSize(minHeight = 48.dp)
                            ) {
                                Text("새 음원 가져오기")
                            }
                        }
                    }
                }
            } else {
                items(audioAssets, key = { it.id }) { asset ->
                    val unavailableState = unavailableAudioAssets[asset.id]
                        ?.takeUnless { it is AudioFileAvailability.Readable }
                    val isSelected = mode == AudioLibraryMode.PICKER && selectedAudioAssetId == asset.id
                    val isPreviewing = previewUiState.isActiveForAsset(asset.id)
                    val referencingCount = bells.count { it.audioAssetId == asset.id }

                    AudioAssetCard(
                        asset = asset,
                        mode = mode,
                        unavailableState = unavailableState,
                        isSelected = isSelected,
                        isPreviewing = isPreviewing,
                        isPreparing = isPreviewing && previewUiState.state == AudioPreviewState.PREPARING,
                        referencingCount = referencingCount,
                        onSelect = {
                            onStopPreview()
                            onSelectAudio(asset.id)
                        },
                        onTogglePreview = {
                            if (isPreviewing) {
                                onStopPreview()
                            } else {
                                onPreviewAudio(asset.id)
                            }
                        },
                        onEdit = {
                            onStopPreview()
                            onEditAudio(asset)
                        },
                        onRequestDelete = {
                            if (isPreviewing) onStopPreview()
                            pendingDeleteAssetId = asset.id
                        }
                    )
                }
            }
        }
    }

    if (pendingDeleteAsset != null) {
        val referencingBells = bells.filter { it.audioAssetId == pendingDeleteAsset.id }
        AlertDialog(
            onDismissRequest = { pendingDeleteAssetId = null },
            title = { Text("음원 삭제") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "‘${pendingDeleteAsset.name}’ 음원을 삭제하시겠습니까?",
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (referencingBells.isNotEmpty()) {
                        Text(
                            text = "현재 다음 종소리(${referencingBells.size}개)에서 사용 중입니다:",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 180.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            referencingBells.forEach { bell ->
                                Text(
                                    text = "• ${bell.name} (${"%02d:%02d".format(Locale.KOREA, bell.hour, bell.minute)})",
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        Text(
                            text = "삭제하면 위 종소리들은 시스템 기본 알람음으로 전환되며, 저장된 음량 설정은 유지됩니다.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Text(
                            text = "삭제한 음원은 복구할 수 없습니다.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val idToDelete = pendingDeleteAsset.id
                        pendingDeleteAssetId = null
                        onDeleteAudio(idToDelete)
                    },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text("삭제", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteAssetId = null },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text("취소")
                }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AudioAssetCard(
    asset: AudioAsset,
    mode: AudioLibraryMode,
    unavailableState: AudioFileAvailability?,
    isSelected: Boolean,
    isPreviewing: Boolean,
    isPreparing: Boolean,
    referencingCount: Int,
    onSelect: () -> Unit,
    onTogglePreview: () -> Unit,
    onEdit: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val isUnavailable = unavailableState != null
    val warningMessage = unavailableState?.toLibraryWarningMessage()
    val cardColors = if (isSelected) {
        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    } else {
        CardDefaults.cardColors()
    }
    val content: @Composable () -> Unit = {
        Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = asset.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (isSelected) {
                    Text(
                        text = "선택됨",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Text(
                text = "재생 길이 ${formatAudioDurationKorean(asset.playbackDurationMillis)} · 구간 ${
                    formatAudioClipRangeKorean(asset.startOffsetMillis, asset.playbackDurationMillis)
                }",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 4.dp)
            )
            val usageSuffix = if (referencingCount > 0) " · 종소리 ${referencingCount}개에서 사용 중" else ""
            Text(
                text = "원본 ${formatAudioDurationKorean(asset.originalDurationMillis)}$usageSuffix",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
            if (warningMessage != null) {
                Text(
                    text = warningMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 6.dp)
                )
            } else if (isPreviewing) {
                Text(
                    text = if (isPreparing) "미리 듣기 준비 중..." else "미리 듣기 재생 중",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)
            ) {
                if (mode == AudioLibraryMode.PICKER) {
                    TextButton(
                        onClick = onSelect,
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .semantics { contentDescription = "${asset.name} 선택" }
                    ) {
                        Text("선택")
                    }
                }
                TextButton(
                    onClick = onTogglePreview,
                    enabled = !isUnavailable || isPreviewing,
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .semantics {
                            contentDescription = if (isPreviewing) {
                                "${asset.name} 미리 듣기 중지"
                            } else {
                                "${asset.name} 미리 듣기"
                            }
                        }
                ) {
                    Text(if (isPreviewing) "중지" else "미리 듣기")
                }
                TextButton(
                    onClick = onEdit,
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .semantics { contentDescription = "${asset.name} 편집" }
                ) {
                    Text("편집")
                }
                TextButton(
                    onClick = onRequestDelete,
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .semantics { contentDescription = "${asset.name} 삭제" }
                ) {
                    Text("삭제", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }

    if (mode == AudioLibraryMode.PICKER) {
        Card(
            onClick = onSelect,
            colors = cardColors,
            modifier = Modifier.fillMaxWidth()
        ) {
            content()
        }
    } else {
        Card(
            colors = cardColors,
            modifier = Modifier.fillMaxWidth()
        ) {
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AudioEditorScreen(
    session: AudioEditorSession,
    previewUiState: AudioPreviewUiState,
    isSaving: Boolean,
    errorMessage: String?,
    onPreviewClip: (startOffsetMillis: Long, playbackDurationMillis: Long) -> Unit,
    onStopPreview: () -> Unit,
    onSave: (name: String, startOffsetMillis: Long, playbackDurationMillis: Long) -> Unit,
    onCancel: () -> Unit,
    onDismissError: () -> Unit
) {
    var name by rememberSaveable(session.sessionId) { mutableStateOf(session.initialName) }
    var startText by rememberSaveable(session.sessionId) {
        mutableStateOf(formatEditableSeconds(session.initialStartOffsetMillis))
    }
    var durationText by rememberSaveable(session.sessionId) {
        mutableStateOf(formatEditableSeconds(session.initialPlaybackDurationMillis))
    }
    var lastValidStartMillis by rememberSaveable(session.sessionId) {
        mutableLongStateOf(session.initialStartOffsetMillis)
    }
    var lastValidDurationMillis by rememberSaveable(session.sessionId) {
        mutableLongStateOf(session.initialPlaybackDurationMillis)
    }

    val validation = remember(name, startText, durationText, session.originalDurationMillis) {
        validateAudioEditorInput(
            name = name,
            startText = startText,
            durationText = durationText,
            originalDurationMillis = session.originalDurationMillis
        )
    }

    LaunchedEffect(validation.parsedStartOffsetMillis) {
        validation.parsedStartOffsetMillis?.let { lastValidStartMillis = it }
    }
    LaunchedEffect(validation.parsedPlaybackDurationMillis) {
        validation.parsedPlaybackDurationMillis?.let { lastValidDurationMillis = it }
    }

    BackHandler(enabled = !isSaving) {
        onStopPreview()
        onCancel()
    }
    DisposableEffect(session.sessionId) {
        onDispose { onStopPreview() }
    }

    val maxStart = maxStartOffsetMillis(session.originalDurationMillis)
    val sliderStartMillis = (validation.parsedStartOffsetMillis ?: lastValidStartMillis).coerceIn(0L, maxStart)
    val effectiveMaxDuration = maxPlaybackDurationMillis(session.originalDurationMillis, sliderStartMillis)
    val minSliderDuration = minOf(TIME_EDIT_STEP_MILLIS, effectiveMaxDuration).coerceAtLeast(1L)
    val sliderDurationMillis = (validation.parsedPlaybackDurationMillis ?: lastValidDurationMillis)
        .coerceIn(minSliderDuration, effectiveMaxDuration.coerceAtLeast(minSliderDuration))

    fun stopPreviewOnEdit() {
        if (previewUiState.isActiveForEditor || previewUiState.displayErrorMessage != null) {
            onStopPreview()
        }
    }

    fun applyStartFromControl(newStartMillis: Long) {
        stopPreviewOnEdit()
        val clampedStart = newStartMillis.coerceIn(0L, maxStart)
        lastValidStartMillis = clampedStart
        startText = formatEditableSeconds(clampedStart)
        val newMaxDuration = maxPlaybackDurationMillis(session.originalDurationMillis, clampedStart)
        if (sliderDurationMillis > newMaxDuration) {
            lastValidDurationMillis = newMaxDuration
            durationText = formatEditableSeconds(newMaxDuration)
        }
    }

    fun applyDurationFromControl(newDurationMillis: Long) {
        stopPreviewOnEdit()
        val maxDuration = effectiveMaxDuration.coerceAtLeast(minSliderDuration)
        val clampedDuration = newDurationMillis.coerceIn(minSliderDuration, maxDuration)
        lastValidDurationMillis = clampedDuration
        durationText = formatEditableSeconds(clampedDuration)
        if (validation.startError != null) {
            startText = formatEditableSeconds(sliderStartMillis)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    TextButton(
                        onClick = {
                            onStopPreview()
                            onCancel()
                        },
                        enabled = !isSaving,
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { contentDescription = "음원 편집 닫기" }
                    ) {
                        Text("뒤로")
                    }
                },
                title = {
                    Text(
                        text = if (session.isNewImport) "새 음원 편집" else "음원 편집",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (errorMessage != null) {
                AudioBannerCard(
                    message = errorMessage,
                    isError = true,
                    onDismiss = onDismissError
                )
            }

            val editorFileWarning = session.unavailableFileState?.toEditorWarningMessage()
            if (editorFileWarning != null) {
                AudioBannerCard(
                    message = editorFileWarning,
                    isError = true,
                    onDismiss = null
                )
            }

            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "원본 전체 길이: ${formatAudioDurationKorean(session.originalDurationMillis)}",
                        style = MaterialTheme.typography.titleSmall
                    )
                    val clip = validation.validClip
                    if (clip != null) {
                        Text(
                            text = "선택된 재생 구간: ${
                                formatAudioClipRangeKorean(clip.startOffsetMillis, clip.playbackDurationMillis)
                            } (${formatAudioDurationKorean(clip.playbackDurationMillis)})",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    } else {
                        Text(
                            text = "유효한 재생 구간을 설정해 주세요.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("음원 이름") },
                singleLine = true,
                enabled = !isSaving,
                isError = validation.nameError != null,
                supportingText = {
                    Text(validation.nameError ?: "종소리 목록과 선택 화면에 표시될 이름입니다.")
                },
                modifier = Modifier.fillMaxWidth()
            )

            // Start offset controls
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("재생 시작 위치", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = formatAudioDurationKorean(sliderStartMillis),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = if (maxStart > 0L) sliderStartMillis.toFloat() else 0f,
                    onValueChange = { raw ->
                        val snapped = snapToTimeEditStep(raw.roundToLong()).coerceIn(0L, maxStart)
                        applyStartFromControl(snapped)
                    },
                    valueRange = 0f..maxStart.coerceAtLeast(1L).toFloat(),
                    enabled = maxStart > 0L && !isSaving,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics {
                            contentDescription = "재생 시작 위치 슬라이더"
                            stateDescription = formatAudioDurationKorean(sliderStartMillis)
                        }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    OutlinedTextField(
                        value = startText,
                        onValueChange = {
                            stopPreviewOnEdit()
                            startText = it
                        },
                        label = { Text("시작 위치 (초 또는 분:초)") },
                        singleLine = true,
                        enabled = !isSaving,
                        isError = validation.startError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        supportingText = {
                            Text(
                                validation.startError
                                    ?: "0.1초 단위 (예: 0.0 또는 01:30.5) · 최대 ${formatAudioDurationKorean(maxStart)}"
                            )
                        },
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            val stepped = stepStartOffsetMillis(session.originalDurationMillis, sliderStartMillis, -1)
                            applyStartFromControl(stepped)
                        },
                        enabled = maxStart > 0L && sliderStartMillis > 0L && !isSaving,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { contentDescription = "시작 위치 0.1초 감소" }
                    ) {
                        Text("-0.1")
                    }
                    OutlinedButton(
                        onClick = {
                            val stepped = stepStartOffsetMillis(session.originalDurationMillis, sliderStartMillis, +1)
                            applyStartFromControl(stepped)
                        },
                        enabled = maxStart > 0L && sliderStartMillis < maxStart && !isSaving,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { contentDescription = "시작 위치 0.1초 증가" }
                    ) {
                        Text("+0.1")
                    }
                }
            }

            // Playback duration controls
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("재생 지속 시간", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = formatAudioDurationKorean(sliderDurationMillis),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = if (effectiveMaxDuration > minSliderDuration) {
                        sliderDurationMillis.toFloat()
                    } else {
                        1f
                    },
                    onValueChange = { raw ->
                        val rawMillis = raw.roundToLong()
                        val snapped = if (rawMillis >= effectiveMaxDuration - (TIME_EDIT_STEP_MILLIS / 2L)) {
                            effectiveMaxDuration
                        } else {
                            snapToTimeEditStep(rawMillis).coerceIn(minSliderDuration, effectiveMaxDuration)
                        }
                        applyDurationFromControl(snapped)
                    },
                    valueRange = if (effectiveMaxDuration > minSliderDuration) {
                        minSliderDuration.toFloat()..effectiveMaxDuration.toFloat()
                    } else {
                        0f..1f
                    },
                    enabled = effectiveMaxDuration > minSliderDuration && !isSaving,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics {
                            contentDescription = "재생 지속 시간 슬라이더"
                            stateDescription = formatAudioDurationKorean(sliderDurationMillis)
                        }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    OutlinedTextField(
                        value = durationText,
                        onValueChange = {
                            stopPreviewOnEdit()
                            durationText = it
                        },
                        label = { Text("재생 지속 시간 (초 또는 분:초)") },
                        singleLine = true,
                        enabled = !isSaving,
                        isError = validation.durationError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        supportingText = {
                            Text(
                                validation.durationError
                                    ?: "0.1초 단위 · 최대 ${formatAudioDurationKorean(effectiveMaxDuration)} (상한 5분)"
                            )
                        },
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            val stepped = stepPlaybackDurationMillis(
                                originalDurationMillis = session.originalDurationMillis,
                                startOffsetMillis = sliderStartMillis,
                                currentPlaybackDurationMillis = sliderDurationMillis,
                                deltaSteps = -1
                            )
                            applyDurationFromControl(stepped)
                        },
                        enabled = effectiveMaxDuration > minSliderDuration && sliderDurationMillis > minSliderDuration && !isSaving,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { contentDescription = "재생 지속 시간 0.1초 감소" }
                    ) {
                        Text("-0.1")
                    }
                    OutlinedButton(
                        onClick = {
                            val stepped = stepPlaybackDurationMillis(
                                originalDurationMillis = session.originalDurationMillis,
                                startOffsetMillis = sliderStartMillis,
                                currentPlaybackDurationMillis = sliderDurationMillis,
                                deltaSteps = +1
                            )
                            applyDurationFromControl(stepped)
                        },
                        enabled = effectiveMaxDuration > minSliderDuration && sliderDurationMillis < effectiveMaxDuration && !isSaving,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .semantics { contentDescription = "재생 지속 시간 0.1초 증가" }
                    ) {
                        Text("+0.1")
                    }
                }
            }

            // Preview controls
            OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("구간 미리 듣기", style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = when {
                                    previewUiState.isActiveForEditor && previewUiState.state == AudioPreviewState.PREPARING ->
                                        "미리 듣기를 준비하고 있습니다..."
                                    previewUiState.isActiveForEditor ->
                                        "설정한 구간을 재생하고 있습니다."
                                    else ->
                                        "저장 전에 설정한 시작 위치와 재생 시간을 확인해 보세요."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        if (previewUiState.isActiveForEditor) {
                            FilledTonalButton(
                                onClick = onStopPreview,
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .semantics { contentDescription = "설정 구간 미리 듣기 중지" }
                            ) {
                                Text("중지")
                            }
                        } else {
                            FilledTonalButton(
                                onClick = {
                                    validation.validClip?.let { clip ->
                                        onPreviewClip(clip.startOffsetMillis, clip.playbackDurationMillis)
                                    }
                                },
                                enabled = validation.canPreview && !session.isFileUnavailable && !isSaving,
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .semantics { contentDescription = "설정 구간 미리 듣기" }
                            ) {
                                Text("미리 듣기")
                            }
                        }
                    }

                    val previewNotice = previewUiState.displayErrorMessage
                    if (previewNotice != null) {
                        Text(
                            text = previewNotice,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (previewUiState.state == AudioPreviewState.BLOCKED_BY_SCHEDULED_PLAYBACK) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
            ) {
                OutlinedButton(
                    onClick = {
                        onStopPreview()
                        onCancel()
                    },
                    enabled = !isSaving,
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text("취소")
                }
                Button(
                    onClick = {
                        val validName = validation.validName ?: return@Button
                        val clip = validation.validClip ?: return@Button
                        onStopPreview()
                        onSave(validName, clip.startOffsetMillis, clip.playbackDurationMillis)
                    },
                    enabled = validation.canSave && !isSaving,
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text("저장")
                }
            }
        }
    }
}

@Composable
internal fun AudioImportLoadingDialog(
    onCancel: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("음원 가져오는 중") },
        text = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp))
                Column {
                    Text("오디오 파일을 복사하고 재생 길이를 확인하고 있습니다.")
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "취소하면 복사 중인 임시 파일이 정리됩니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(
                onClick = onCancel,
                modifier = Modifier.defaultMinSize(minHeight = 48.dp)
            ) {
                Text("취소")
            }
        }
    )
}

@Composable
private fun AudioBannerCard(
    message: String,
    isError: Boolean,
    onDismiss: (() -> Unit)?
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isError) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.secondaryContainer
            }
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(
                start = 16.dp,
                top = 12.dp,
                end = 16.dp,
                bottom = if (onDismiss != null) 4.dp else 12.dp
            )
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isError) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onSecondaryContainer
                }
            )
            if (onDismiss != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) {
                        Text("닫기")
                    }
                }
            }
        }
    }
}
