package com.mksdr.tajonggak

import android.app.Application
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteException
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.time.DayOfWeek
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class BellViewModel internal constructor(
    application: Application,
    private val state: SavedStateHandle,
    private val repository: BellRepository,
    private val audioAssetsRepository: AudioAssetRepository? = null,
    createPreviewPlayer: ((CoroutineScope) -> AudioPreviewPlayer)? = null,
    private val resolveDisplayName: suspend (Uri) -> String = { uri -> queryAudioDisplayName(application, uri) },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val folderRepository: BellFolderRepository? = null
) : AndroidViewModel(application) {
    constructor(application: Application, state: SavedStateHandle) : this(
        application = application,
        state = state,
        repository = (application as BellApplication).repository,
        audioAssetsRepository = application.audioAssetRepository,
        createPreviewPlayer = { scope ->
            AudioPreviewPlayer(
                audioPlayer = application.createBellAudioPlayer(),
                coordinator = application.playbackCoordinator,
                scope = scope
            )
        },
        resolveDisplayName = { uri -> queryAudioDisplayName(application, uri) },
        folderRepository = application.bellFolderRepository
    )

    private val mutations = Mutex()
    private val previewPlayer: AudioPreviewPlayer? = createPreviewPlayer?.invoke(viewModelScope)
    private var activeImportJob: Job? = null
    private var previewRequestJob: Job? = null
    private var availabilityRefreshJob: Job? = null
    private var isDocumentPickerOpen = false
    private var pendingImportAssignToBell = false
    private var nextSessionId = 1L
    private var nextEventId = 1L

    val bells = repository.bells
    val pendingIds = state.getStateFlow("pendingIds", longArrayOf())
    val audioAssets: Flow<List<AudioAsset>> = audioAssetsRepository?.assets ?: emptyFlow()
    internal val folderContents: Flow<BellFolderContents> = folderRepository?.contents ?: emptyFlow()

    private val _folderErrorMessage = MutableStateFlow<String?>(null)
    internal val folderErrorMessage = _folderErrorMessage.asStateFlow()

    private val _unavailableAudioAssets = MutableStateFlow<Map<Long, AudioFileAvailability>>(emptyMap())
    internal val unavailableAudioAssets: StateFlow<Map<Long, AudioFileAvailability>> =
        _unavailableAudioAssets.asStateFlow()

    private val _missingAudioAssetIds = MutableStateFlow<Set<Long>>(emptySet())
    val missingAudioAssetIds: StateFlow<Set<Long>> = _missingAudioAssetIds.asStateFlow()

    private val _audioUiState = MutableStateFlow(AudioUiState())
    internal val audioUiState: StateFlow<AudioUiState> = _audioUiState.asStateFlow()

    private val activePreviewTarget = MutableStateFlow<PreviewTarget?>(null)
    private val previewErrorMessage = MutableStateFlow<String?>(null)
    private val idlePreviewState = MutableStateFlow(AudioPreviewState.IDLE)

    internal val previewUiState: Flow<AudioPreviewUiState> = combine(
        previewPlayer?.state ?: idlePreviewState,
        activePreviewTarget,
        previewErrorMessage
    ) { state, target, errorMessage ->
        val effectiveTarget = if (state == AudioPreviewState.IDLE && errorMessage == null) {
            null
        } else {
            target
        }
        AudioPreviewUiState(
            state = state,
            target = effectiveTarget,
            errorMessage = errorMessage
        )
    }.distinctUntilChanged()

    init {
        mutate {
            val result = repository.reconcile(rearmInDeliveryWindow = repository.canSchedule())
            if (result.blockedIds.isNotEmpty()) {
                state["pendingIds"] =
                    (pendingIds.value.toList() + result.blockedIds).distinct().toLongArray()
            }
        }

        if (audioAssetsRepository != null) {
            viewModelScope.launch {
                try {
                    audioAssetsRepository.cleanupOrphanFiles()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Best-effort orphan file cleanup when main screen opens.
                }
            }
            refreshAudioFileAvailability()
        }
    }

    // Keep each permission result in the same order as the user actions that produced it.
    private fun mutate(action: suspend () -> Unit) {
        viewModelScope.launch { mutations.withLock { action() } }
    }

    fun add(
        name: String,
        hour: Int,
        minute: Int,
        days: Set<DayOfWeek>,
        audioAssetId: Long? = null,
        volume: Int = DEFAULT_BELL_VOLUME
    ) = mutate {
        val bell = repository.add(name, hour, minute, days, audioAssetId, volume)
        updateAccess(bell.id, bell)
    }

    fun update(id: Long, name: String, hour: Int, minute: Int, days: Set<DayOfWeek>) = mutate {
        val result = repository.update(id, name, hour, minute, days)
        when {
            result == null -> updateAccess(id, null)
            result.rescheduled -> updateAccess(id, result.bell)
        }
    }

    fun update(
        id: Long,
        name: String,
        hour: Int,
        minute: Int,
        days: Set<DayOfWeek>,
        audioAssetId: Long?,
        volume: Int
    ) = mutate {
        val result = repository.update(id, name, hour, minute, days, audioAssetId, volume)
        when {
            result == null -> updateAccess(id, null)
            result.rescheduled -> updateAccess(id, result.bell)
        }
    }

    fun delete(id: Long) = mutate {
        repository.delete(id)
        updateAccess(id, null)
    }

    fun setEnabled(id: Long, enabled: Boolean) = mutate {
        updateAccess(id, repository.setEnabled(id, enabled))
    }

    internal fun createFolder(name: String) = changeFolder(
        errorMessage = "폴더를 만들 수 없습니다.",
        constraintErrorMessage = DUPLICATE_BELL_FOLDER_NAME_MESSAGE
    ) {
        create(name)
    }

    internal fun renameFolder(id: Long, name: String) = changeFolder(
        errorMessage = "폴더 이름을 변경할 수 없습니다.",
        constraintErrorMessage = DUPLICATE_BELL_FOLDER_NAME_MESSAGE
    ) {
        rename(id, name)
    }

    internal fun deleteFolder(id: Long) = changeFolder("폴더를 삭제할 수 없습니다.") {
        delete(id)
    }

    internal fun moveBellToFolder(bellId: Long, folderId: Long?) = changeFolder("종소리를 이동할 수 없습니다.") {
        moveBell(bellId, folderId)
    }

    internal fun dismissFolderError() {
        _folderErrorMessage.value = null
    }

    private fun changeFolder(
        errorMessage: String,
        constraintErrorMessage: String = errorMessage,
        action: suspend BellFolderRepository.() -> Boolean
    ) {
        val repo = folderRepository ?: return
        viewModelScope.launch {
            val message = try {
                if (repo.action()) null else errorMessage
            } catch (_: SQLiteConstraintException) {
                constraintErrorMessage
            } catch (_: SQLiteException) {
                errorMessage
            }
            if (message != null) _folderErrorMessage.value = message
        }
    }

    private fun updateAccess(id: Long, bell: BellItem?) {
        val ids = pendingIds.value
        if (bell?.needsExactAlarmPermission == true) {
            if (id !in ids) state["pendingIds"] = ids + id
        } else if (id in ids) {
            state["pendingIds"] = ids.filterNot { it == id }.toLongArray()
        }
    }

    fun dismissAccess() {
        state["pendingIds"] = longArrayOf()
    }

    fun onSettingsResult() = mutate {
        dismissAccess()
        repository.reconcile(rearmInDeliveryWindow = repository.canSchedule())
    }

    fun onResume() {
        mutate {
            val result = repository.reconcile(rearmInDeliveryWindow = repository.canSchedule())
            if (result.blockedIds.isEmpty()) {
                dismissAccess()
            } else {
                val stillBlocked = result.blockedIds.toSet()
                val retained = pendingIds.value.filter { it in stillBlocked }
                state["pendingIds"] = (retained + result.newlyBlockedIds).distinct().toLongArray()
            }
        }
        if (audioAssetsRepository != null) {
            refreshAudioFileAvailability()
        }
    }

    fun beginAudioPickerRequest(assignToBellOnSave: Boolean): Boolean {
        if (audioAssetsRepository == null) return false
        val current = _audioUiState.value
        if (isDocumentPickerOpen || current.isImporting || current.isSaving) return false
        stopPreview()
        isDocumentPickerOpen = true
        pendingImportAssignToBell = assignToBellOnSave
        _audioUiState.update { it.copy(errorMessage = null) }
        return true
    }

    fun onAudioPickerLaunchFailed() {
        isDocumentPickerOpen = false
        pendingImportAssignToBell = false
        _audioUiState.update {
            it.copy(errorMessage = "기기에서 오디오 파일을 선택할 수 있는 앱을 찾지 못했습니다.")
        }
    }

    fun onAudioDocumentSelected(uri: Uri?) {
        isDocumentPickerOpen = false
        val assignToBell = pendingImportAssignToBell
        pendingImportAssignToBell = false
        if (uri == null) return
        startStagedImport(assignToBellOnSave = assignToBell) { repo ->
            val suggestedName = withContext(ioDispatcher) { resolveDisplayName(uri) }
            repo.stageImportFromUri(suggestedName, uri)
        }
    }

    internal fun importAudioSource(
        suggestedName: String,
        assignToBellOnSave: Boolean = false,
        source: AudioInputSource
    ) {
        startStagedImport(assignToBellOnSave = assignToBellOnSave) { repo ->
            repo.stageImport(suggestedName, source)
        }
    }

    private fun startStagedImport(
        assignToBellOnSave: Boolean,
        stageAction: suspend (AudioAssetRepository) -> AudioAssetResult<StagedAudioImport>
    ) {
        val repo = audioAssetsRepository ?: return
        if (activeImportJob?.isActive == true || _audioUiState.value.isSaving) return
        stopPreview()
        val previousStaged = _audioUiState.value.editorSession?.stagedImport
        _audioUiState.update { it.copy(isImporting = true, errorMessage = null, editorSession = null) }
        if (previousStaged != null) {
            viewModelScope.launch { repo.discardStagedImport(previousStaged) }
        }
        activeImportJob = viewModelScope.launch {
            try {
                when (val result = stageAction(repo)) {
                    is AudioAssetResult.Success -> {
                        val staged = result.value
                        _audioUiState.update {
                            it.copy(
                                isImporting = false,
                                errorMessage = null,
                                editorSession = AudioEditorSession(
                                    sessionId = nextSessionId++,
                                    assetId = null,
                                    stagedImport = staged,
                                    initialName = staged.suggestedName,
                                    originalDurationMillis = staged.originalDurationMillis,
                                    initialStartOffsetMillis = staged.defaultClip.startOffsetMillis,
                                    initialPlaybackDurationMillis = staged.defaultClip.playbackDurationMillis,
                                    assignToBellOnSave = assignToBellOnSave,
                                    unavailableFileState = null
                                )
                            )
                        }
                    }
                    is AudioAssetResult.Failure -> {
                        _audioUiState.update {
                            it.copy(
                                isImporting = false,
                                errorMessage = result.error.toKoreanMessage()
                            )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                _audioUiState.update { it.copy(isImporting = false) }
                throw cancelled
            } finally {
                activeImportJob = null
            }
        }
    }

    fun cancelAudioImport() {
        isDocumentPickerOpen = false
        pendingImportAssignToBell = false
        activeImportJob?.cancel()
        activeImportJob = null
        _audioUiState.update { it.copy(isImporting = false) }
    }

    fun openAudioEditor(asset: AudioAsset) {
        val current = _audioUiState.value
        if (current.isImporting || current.isSaving) return
        stopPreview()
        val previousStaged = current.editorSession?.stagedImport
        if (previousStaged != null && audioAssetsRepository != null) {
            viewModelScope.launch { audioAssetsRepository.discardStagedImport(previousStaged) }
        }
        val sessionId = nextSessionId++
        val initialUnavailable = _unavailableAudioAssets.value[asset.id]
        _audioUiState.update {
            it.copy(
                errorMessage = null,
                editorSession = AudioEditorSession(
                    sessionId = sessionId,
                    assetId = asset.id,
                    stagedImport = null,
                    initialName = asset.name,
                    originalDurationMillis = asset.originalDurationMillis,
                    initialStartOffsetMillis = asset.startOffsetMillis,
                    initialPlaybackDurationMillis = asset.playbackDurationMillis,
                    assignToBellOnSave = false,
                    unavailableFileState = initialUnavailable
                )
            )
        }
        val repo = audioAssetsRepository ?: return
        viewModelScope.launch {
            val availability = repo.resolveReadableFile(asset)
            recordFileAvailability(asset.id, availability)
            val unavailable = availability.takeUnless { it is AudioFileAvailability.Readable }
            _audioUiState.update { state ->
                val session = state.editorSession
                if (session != null && session.sessionId == sessionId) {
                    state.copy(editorSession = session.copy(unavailableFileState = unavailable))
                } else {
                    state
                }
            }
        }
    }

    fun saveAudioEditor(
        name: String,
        startOffsetMillis: Long,
        playbackDurationMillis: Long
    ) {
        val repo = audioAssetsRepository ?: return
        val session = _audioUiState.value.editorSession ?: return
        if (_audioUiState.value.isSaving) return
        stopPreview()
        _audioUiState.update { it.copy(isSaving = true, errorMessage = null) }
        viewModelScope.launch {
            if (session.isNewImport) {
                val staged = session.stagedImport
                if (staged == null) {
                    _audioUiState.update {
                        it.copy(
                            isSaving = false,
                            editorSession = null,
                            errorMessage = AudioAssetError.MissingFile.toKoreanMessage()
                        )
                    }
                    return@launch
                }
                when (val result = repo.commitStagedImport(staged, name, startOffsetMillis, playbackDurationMillis)) {
                    is AudioAssetResult.Success -> {
                        val saved = result.value
                        clearFileUnavailability(saved.id)
                        _audioUiState.update { state ->
                            state.copy(
                                isSaving = false,
                                editorSession = null,
                                errorMessage = null,
                                pendingBellAudioSelection = if (session.assignToBellOnSave) {
                                    PendingBellAudioSelection(nextEventId++, saved.id)
                                } else {
                                    state.pendingBellAudioSelection
                                }
                            )
                        }
                    }
                    is AudioAssetResult.Failure -> {
                        val keepOpen = !staged.session.closed
                        _audioUiState.update { state ->
                            state.copy(
                                isSaving = false,
                                editorSession = if (keepOpen) state.editorSession else null,
                                errorMessage = result.error.toKoreanMessage()
                            )
                        }
                    }
                }
            } else {
                val assetId = session.assetId ?: return@launch
                when (val result = repo.update(assetId, name, startOffsetMillis, playbackDurationMillis)) {
                    is AudioAssetResult.Success -> {
                        _audioUiState.update {
                            it.copy(isSaving = false, editorSession = null, errorMessage = null)
                        }
                    }
                    is AudioAssetResult.Failure -> {
                        val keepOpen = result.error != AudioAssetError.AssetNotFound
                        _audioUiState.update { state ->
                            state.copy(
                                isSaving = false,
                                editorSession = if (keepOpen) state.editorSession else null,
                                errorMessage = result.error.toKoreanMessage()
                            )
                        }
                    }
                }
            }
        }
    }

    fun cancelAudioEditor() {
        val current = _audioUiState.value
        if (current.isSaving) return
        stopPreview()
        val staged = current.editorSession?.stagedImport
        _audioUiState.update { it.copy(editorSession = null, errorMessage = null) }
        if (staged != null && audioAssetsRepository != null) {
            viewModelScope.launch { audioAssetsRepository.discardStagedImport(staged) }
        }
    }

    fun deleteAudioAsset(assetId: Long) {
        val repo = audioAssetsRepository ?: return
        if (activePreviewTarget.value == PreviewTarget.Asset(assetId)) {
            stopPreview()
        }
        viewModelScope.launch {
            when (val result = repo.delete(assetId)) {
                is AudioAssetResult.Success -> {
                    clearFileUnavailability(assetId)
                    _audioUiState.update { state ->
                        val closeEditor = state.editorSession?.assetId == assetId
                        state.copy(
                            editorSession = if (closeEditor) null else state.editorSession,
                            errorMessage = null,
                            deletedAudioAssetEvent = DeletedAudioAssetEvent(nextEventId++, assetId)
                        )
                    }
                }
                is AudioAssetResult.Failure -> {
                    _audioUiState.update { it.copy(errorMessage = result.error.toKoreanMessage()) }
                }
            }
        }
    }

    fun startPreviewAsset(assetId: Long) {
        val repo = audioAssetsRepository ?: return
        val player = previewPlayer ?: return
        previewRequestJob?.cancel()
        previewRequestJob = viewModelScope.launch {
            val asset = repo.find(assetId)
            if (asset == null) {
                player.stop()
                activePreviewTarget.value = PreviewTarget.Asset(assetId)
                previewErrorMessage.value = AudioAssetError.AssetNotFound.toKoreanMessage()
                return@launch
            }
            when (val availability = repo.resolveReadableFile(asset)) {
                is AudioFileAvailability.Readable -> {
                    clearFileUnavailability(assetId)
                    activePreviewTarget.value = PreviewTarget.Asset(assetId)
                    previewErrorMessage.value = null
                    player.play(
                        file = availability.file,
                        startOffsetMillis = asset.startOffsetMillis,
                        durationMillis = asset.playbackDurationMillis,
                        volumePercent = DEFAULT_BELL_VOLUME
                    )
                }
                else -> {
                    recordFileAvailability(assetId, availability)
                    player.stop()
                    activePreviewTarget.value = PreviewTarget.Asset(assetId)
                    previewErrorMessage.value = availability.toPreviewErrorMessage()
                }
            }
        }
    }

    fun startPreviewEditorClip(startOffsetMillis: Long, playbackDurationMillis: Long) {
        val session = _audioUiState.value.editorSession ?: return
        val player = previewPlayer ?: return
        val clipResult = validateAudioClip(
            originalDurationMillis = session.originalDurationMillis,
            startOffsetMillis = startOffsetMillis,
            playbackDurationMillis = playbackDurationMillis
        )
        if (clipResult !is AudioAssetResult.Success) {
            player.stop()
            activePreviewTarget.value = PreviewTarget.Editor
            previewErrorMessage.value = (clipResult as AudioAssetResult.Failure).error.toKoreanMessage()
            return
        }
        val clip = clipResult.value
        previewRequestJob?.cancel()
        previewRequestJob = viewModelScope.launch {
            val file = if (session.isNewImport) {
                val stagedFile = session.stagedImport?.previewFile
                if (stagedFile == null || !stagedFile.exists() || stagedFile.length() <= 0L) {
                    player.stop()
                    activePreviewTarget.value = PreviewTarget.Editor
                    previewErrorMessage.value = "가져온 임시 오디오 파일을 찾을 수 없어 미리 듣기를 할 수 없습니다."
                    return@launch
                }
                stagedFile
            } else {
                val repo = audioAssetsRepository ?: return@launch
                val assetId = session.assetId ?: return@launch
                when (val availability = repo.resolveReadableFileById(assetId)) {
                    is AudioFileAvailability.Readable -> {
                        clearFileUnavailability(assetId)
                        availability.file
                    }
                    else -> {
                        recordFileAvailability(assetId, availability)
                        _audioUiState.update { state ->
                            val current = state.editorSession
                            if (current != null && current.sessionId == session.sessionId) {
                                state.copy(editorSession = current.copy(unavailableFileState = availability))
                            } else {
                                state
                            }
                        }
                        player.stop()
                        activePreviewTarget.value = PreviewTarget.Editor
                        previewErrorMessage.value = availability.toPreviewErrorMessage()
                        return@launch
                    }
                }
            }
            activePreviewTarget.value = PreviewTarget.Editor
            previewErrorMessage.value = null
            player.play(
                file = file,
                startOffsetMillis = clip.startOffsetMillis,
                durationMillis = clip.playbackDurationMillis,
                volumePercent = DEFAULT_BELL_VOLUME
            )
        }
    }

    fun stopPreview() {
        previewRequestJob?.cancel()
        previewRequestJob = null
        previewPlayer?.stop()
        activePreviewTarget.value = null
        previewErrorMessage.value = null
    }

    fun clearAudioError() {
        _audioUiState.update { it.copy(errorMessage = null) }
    }

    fun consumePendingBellAudioSelection(eventId: Long) {
        _audioUiState.update { state ->
            if (state.pendingBellAudioSelection?.eventId == eventId) {
                state.copy(pendingBellAudioSelection = null)
            } else {
                state
            }
        }
    }

    fun consumeDeletedAudioAssetEvent(eventId: Long) {
        _audioUiState.update { state ->
            if (state.deletedAudioAssetEvent?.eventId == eventId) {
                state.copy(deletedAudioAssetEvent = null)
            } else {
                state
            }
        }
    }

    fun refreshAudioFileAvailability() {
        val repo = audioAssetsRepository ?: return
        availabilityRefreshJob?.cancel()
        availabilityRefreshJob = viewModelScope.launch {
            try {
                val assets = repo.getAll()
                val unavailable = LinkedHashMap<Long, AudioFileAvailability>()
                val missing = LinkedHashSet<Long>()
                for (asset in assets) {
                    val availability = repo.resolveReadableFile(asset)
                    if (availability !is AudioFileAvailability.Readable) {
                        unavailable[asset.id] = availability
                        if (availability == AudioFileAvailability.Missing) {
                            missing += asset.id
                        }
                    }
                }
                _unavailableAudioAssets.value = unavailable
                _missingAudioAssetIds.value = missing
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Best-effort availability refresh.
            }
        }
    }

    private fun recordFileAvailability(assetId: Long, availability: AudioFileAvailability) {
        if (availability is AudioFileAvailability.Readable) {
            clearFileUnavailability(assetId)
            return
        }
        _unavailableAudioAssets.update { it + (assetId to availability) }
        _missingAudioAssetIds.update { ids ->
            if (availability == AudioFileAvailability.Missing) ids + assetId else ids - assetId
        }
    }

    private fun clearFileUnavailability(assetId: Long) {
        _unavailableAudioAssets.update { it - assetId }
        _missingAudioAssetIds.update { it - assetId }
    }

    override fun onCleared() {
        activeImportJob?.cancel()
        stopPreview()
        val staged = _audioUiState.value.editorSession?.stagedImport
        val repo = audioAssetsRepository
        if (staged != null && repo != null) {
            CoroutineScope(SupervisorJob() + ioDispatcher).launch {
                repo.discardStagedImport(staged)
            }
        }
    }
}
