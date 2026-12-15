package com.mksdr.tajonggak

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mksdr.tajonggak.ui.theme.타종각Theme
import java.time.DayOfWeek
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AudioScreensTest {
    @get:Rule
    val compose = createComposeRule()

    private fun sampleAsset(
        id: Long,
        name: String,
        originalDurationMillis: Long = 20_000L,
        startOffsetMillis: Long = 0L,
        playbackDurationMillis: Long = 5_000L
    ) = AudioAsset(
        id = id,
        name = name,
        storageKey = "asset_$id.audio",
        mimeType = "audio/mpeg",
        originalDurationMillis = originalDurationMillis,
        startOffsetMillis = startOffsetMillis,
        playbackDurationMillis = playbackDurationMillis,
        fileSizeBytes = 2048L,
        createdAt = 1L,
        updatedAt = 1L
    )

    @Test
    fun audioLibraryDisplaysEmptyStateThenListMissingStatusAndPreviewToggle() {
        var assets by mutableStateOf<List<AudioAsset>>(emptyList())
        var unavailableAssets by mutableStateOf<Map<Long, AudioFileAvailability>>(emptyMap())
        var previewState by mutableStateOf(AudioPreviewUiState())
        var stopCalls = 0
        var importCalls = 0

        compose.setContent {
            타종각Theme {
                AudioLibraryScreen(
                    mode = AudioLibraryMode.MANAGE,
                    audioAssets = assets,
                    bells = emptyList(),
                    unavailableAudioAssets = unavailableAssets,
                    selectedAudioAssetId = null,
                    previewUiState = previewState,
                    isImporting = false,
                    errorMessage = null,
                    onBack = {},
                    onImportAudio = { importCalls += 1 },
                    onSelectAudio = {},
                    onEditAudio = {},
                    onDeleteAudio = {},
                    onPreviewAudio = { id ->
                        previewState = AudioPreviewUiState(
                            state = AudioPreviewState.PLAYING,
                            target = PreviewTarget.Asset(id)
                        )
                    },
                    onStopPreview = {
                        stopCalls += 1
                        previewState = AudioPreviewUiState()
                    },
                    onDismissError = {}
                )
            }
        }

        // Empty state shown with system default info card and import CTA.
        compose.onNodeWithText(SYSTEM_DEFAULT_AUDIO_LABEL).assertIsDisplayed()
        compose.onNodeWithText("등록된 사용자 지정 음원이 없습니다").assertIsDisplayed()
        compose.onNodeWithText("새 음원 가져오기").performClick()
        assertEquals(1, importCalls)

        // Populate list with one valid asset, one missing-file asset, and one corrupted asset.
        val validAsset = sampleAsset(id = 1L, name = "학교 종소리", playbackDurationMillis = 12_500L)
        val missingAsset = sampleAsset(id = 2L, name = "유실된 음원", playbackDurationMillis = 5_000L)
        val corruptedAsset = sampleAsset(id = 3L, name = "손상된 음원", playbackDurationMillis = 5_000L)
        compose.runOnIdle {
            assets = listOf(validAsset, missingAsset, corruptedAsset)
            unavailableAssets = mapOf(
                2L to AudioFileAvailability.Missing,
                3L to AudioFileAvailability.UnreadableOrCorrupted
            )
        }

        val list = compose.onNode(hasScrollToIndexAction())
        val missingWarning =
            "음원 파일이 유실되었습니다. 미리 듣기를 할 수 없으며 예약 재생 시 시스템 기본 알람음으로 대체됩니다."
        val corruptedWarning =
            "음원 파일이 손상되었거나 읽을 수 없습니다. 미리 듣기를 할 수 없으며 예약 재생 시 시스템 기본 알람음으로 대체됩니다."

        list.performScrollToNode(hasText("학교 종소리"))
        compose.onNodeWithText("학교 종소리").assertIsDisplayed()

        list.performScrollToNode(hasText("유실된 음원"))
        compose.onNodeWithText("유실된 음원").assertIsDisplayed()
        list.performScrollToNode(hasText(missingWarning))
        compose.onNodeWithText(missingWarning).assertIsDisplayed()
        list.performScrollToNode(hasContentDescription("유실된 음원 미리 듣기"))
        compose.onNodeWithContentDescription("유실된 음원 미리 듣기").assertIsDisplayed().assertIsNotEnabled()

        list.performScrollToNode(hasText("손상된 음원"))
        compose.onNodeWithText("손상된 음원").assertIsDisplayed()
        list.performScrollToNode(hasText(corruptedWarning))
        compose.onNodeWithText(corruptedWarning).assertIsDisplayed()
        list.performScrollToNode(hasContentDescription("손상된 음원 미리 듣기"))
        compose.onNodeWithContentDescription("손상된 음원 미리 듣기").assertIsDisplayed().assertIsNotEnabled()

        // Toggle preview on valid asset -> changes to "중지" -> clicking stops preview.
        list.performScrollToNode(hasContentDescription("학교 종소리 미리 듣기"))
        compose.onNodeWithContentDescription("학교 종소리 미리 듣기").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("학교 종소리 미리 듣기 중지").assertIsDisplayed().performClick()
        assertTrue(stopCalls >= 1)
        compose.onNodeWithContentDescription("학교 종소리 미리 듣기").assertIsDisplayed()
    }

    @Test
    fun audioEditorValidatesNameTenthsUnitsFiveMinuteCapAndPreviewFailureWithoutFallback() {
        var previewState by mutableStateOf(AudioPreviewUiState())
        var savedCall: Triple<String, Long, Long>? = null
        val previewCalls = mutableListOf<Pair<Long, Long>>()
        val session = AudioEditorSession(
            sessionId = 1L,
            assetId = null,
            stagedImport = null,
            initialName = "긴 시험 음원",
            originalDurationMillis = 600_000L, // 10 minutes
            initialStartOffsetMillis = 0L,
            initialPlaybackDurationMillis = 5_000L
        )

        compose.setContent {
            타종각Theme {
                AudioEditorScreen(
                    session = session,
                    previewUiState = previewState,
                    isSaving = false,
                    errorMessage = null,
                    onPreviewClip = { start, duration ->
                        previewCalls += start to duration
                        previewState = AudioPreviewUiState(
                            state = AudioPreviewState.FAILED,
                            target = PreviewTarget.Editor
                        )
                    },
                    onStopPreview = { previewState = AudioPreviewUiState() },
                    onSave = { name, start, duration -> savedCall = Triple(name, start, duration) },
                    onCancel = {},
                    onDismissError = {}
                )
            }
        }

        compose.onNodeWithText("새 음원 편집").assertIsDisplayed()
        compose.onNodeWithText("원본 전체 길이: 10분").assertIsDisplayed()

        // 1. Blank name disables Save with Korean error message.
        compose.onNodeWithText("음원 이름").performScrollTo().performTextReplacement("   ")
        compose.onNodeWithText("음원 이름을 입력해 주세요.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("저장").performScrollTo().assertIsNotEnabled()

        // Restore valid name.
        compose.onNodeWithText("음원 이름").performScrollTo().performTextReplacement("수능 예비령")

        // 2. Duration exceeding 5-minute cap (300.1s) disables Save with clear error.
        compose.onNodeWithText("재생 지속 시간 (초 또는 분:초)").performScrollTo().performTextReplacement("300.1")
        compose.onNodeWithText("재생 지속 시간은 최대 5분(300.0초)까지 설정할 수 있습니다.")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("저장").performScrollTo().assertIsNotEnabled()

        // 3. Zero duration disables Save.
        compose.onNodeWithText("재생 지속 시간 (초 또는 분:초)").performScrollTo().performTextReplacement("0.0")
        compose.onNodeWithText("재생 지속 시간은 0초보다 커야 합니다.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("저장").performScrollTo().assertIsNotEnabled()

        // 4. Non-0.1s unit (1.25s) disables Save.
        compose.onNodeWithText("재생 지속 시간 (초 또는 분:초)").performScrollTo().performTextReplacement("1.25")
        compose.onNodeWithText("재생 지속 시간은 0.1초 단위로 입력해 주세요.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("저장").performScrollTo().assertIsNotEnabled()

        // 5. Start + duration exceeding original duration (595.0 + 10.0 > 600.0) disables Save.
        compose.onNodeWithText("시작 위치 (초 또는 분:초)").performScrollTo().performTextReplacement("595.0")
        compose.onNodeWithText("재생 지속 시간 (초 또는 분:초)").performScrollTo().performTextReplacement("10.0")
        compose.onNodeWithText(
            "시작 위치와 재생 지속 시간의 합이 원본 전체 길이(10분)를 초과할 수 없습니다."
        ).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("저장").performScrollTo().assertIsNotEnabled()

        // 6. Valid 0.1s start (1.1 + 0.1 = 1.2s via stepper) and exact 5-minute duration (05:00.0).
        compose.onNodeWithText("시작 위치 (초 또는 분:초)").performScrollTo().performTextReplacement("1.1")
        compose.onNodeWithContentDescription("시작 위치 0.1초 증가").performScrollTo().performClick()
        compose.onNodeWithText("재생 지속 시간 (초 또는 분:초)").performScrollTo().performTextReplacement("05:00.0")

        // Preview click triggers onPreviewClip and renders failure message without fallback.
        compose.onNodeWithContentDescription("설정 구간 미리 듣기").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf(1_200L to 300_000L), previewCalls)
        compose.onNodeWithText(
            "음원을 미리 듣지 못했습니다. 오디오 파일이 손상되었거나 현재 기기에서 재생할 수 없습니다."
        ).performScrollTo().assertIsDisplayed()

        // Save submits exact validated values.
        compose.onNodeWithText("저장").performScrollTo().assertIsEnabled().performClick()
        assertEquals(Triple("수능 예비령", 1_200L, 300_000L), savedCall)
    }

    @Test
    fun bellEditorSelectsCustomAudioAdjustsVolumeIncludingMuteAndRevertsToSystemDefault() {
        val customAsset = sampleAsset(id = 10L, name = "수능 본령", playbackDurationMillis = 15_500L)
        var bells by mutableStateOf(
            listOf(
                BellItem(
                    id = 1L,
                    name = "기존 종",
                    hour = 8,
                    minute = 40,
                    selectedDays = setOf(DayOfWeek.MONDAY),
                    isEnabled = true,
                    audioAssetId = 10L,
                    volume = 0
                )
            )
        )
        data class BellSubmit(
            val id: Long?,
            val name: String,
            val audioAssetId: Long?,
            val volume: Int
        )
        val submits = mutableListOf<BellSubmit>()

        compose.setContent {
            타종각Theme {
                BellScreen(
                    bells = bells,
                    audioAssets = listOf(customAsset),
                    unavailableAudioAssets = emptyMap(),
                    audioUiState = AudioUiState(),
                    previewUiState = AudioPreviewUiState(),
                    needsAccess = false,
                    onAdd = { name, _, _, _, audioAssetId, volume ->
                        submits += BellSubmit(null, name, audioAssetId, volume)
                    },
                    onUpdate = { id, name, _, _, _, audioAssetId, volume ->
                        submits += BellSubmit(id, name, audioAssetId, volume)
                    },
                    onToggle = { _, _ -> },
                    onDelete = {},
                    onSettings = {},
                    onDismiss = {},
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
                    onConsumeDeletedAudioAsset = {}
                )
            }
        }

        // Bell card displays custom audio name + duration and 0% mute volume.
        compose.onNodeWithText("수능 본령 · 15.5초").assertIsDisplayed()
        compose.onNodeWithText("음량 0% (무음)").assertIsDisplayed()

        // 1. Add new bell: defaults to system default 100%, set 0% mute notice, then 75% + custom audio.
        compose.onNodeWithContentDescription("종소리 추가").performClick()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("2교시")
        compose.onNode(hasText(SYSTEM_DEFAULT_AUDIO_SUMMARY) and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNode(hasText("100%") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsDisplayed()

        // Move volume slider to 0% -> shows mute warning.
        compose.onNodeWithContentDescription("종소리 개별 음량 슬라이더")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        compose.onNode(hasText("0% (무음)") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNode(
            hasText("무음(0%)으로 설정되어 예약 시각에 소리가 울리지 않습니다.") and hasAnyAncestor(isDialog())
        ).performScrollTo().assertIsDisplayed()

        // Move volume slider to 75%.
        compose.onNodeWithContentDescription("종소리 개별 음량 슬라이더")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(75f) }

        // Open Audio Picker from dialog and select custom audio.
        compose.onNodeWithContentDescription("음원 선택 변경").performScrollTo().performClick()
        compose.onNodeWithText("음원 선택").assertIsDisplayed()
        compose.onNodeWithContentDescription("수능 본령 선택").performClick()

        // Returned to BellEditorDialog with name, 75% volume, and custom audio preserved.
        compose.onNode(hasText("수능 본령 · 15.5초") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNode(hasText("75%") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNode(hasText("추가") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .performClick()

        assertEquals(BellSubmit(null, "2교시", 10L, 75), submits.last())

        // 2. Edit existing bell with custom audio -> revert to system default alarm.
        compose.onNodeWithContentDescription("기존 종 수정").performClick()
        compose.onNodeWithContentDescription("음원 선택 변경").performScrollTo().performClick()
        compose.onNodeWithText(SYSTEM_DEFAULT_AUDIO_LABEL).performClick()
        compose.onNode(hasText(SYSTEM_DEFAULT_AUDIO_SUMMARY) and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNode(hasText("저장") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .performClick()

        assertEquals(BellSubmit(1L, "기존 종", null, 0), submits.last())
    }

    @Test
    fun deletingReferencedAudioDisplaysAffectedBellsAndFallbackNotice() {
        val asset = sampleAsset(id = 5L, name = "공용 수업 종", playbackDurationMillis = 8_000L)
        val bells = listOf(
            BellItem(id = 1L, name = "1교시 시작", hour = 8, minute = 40, selectedDays = emptySet(), isEnabled = true, audioAssetId = 5L),
            BellItem(id = 2L, name = "3교시 시작", hour = 10, minute = 40, selectedDays = emptySet(), isEnabled = true, audioAssetId = 5L),
            BellItem(id = 3L, name = "기본 종", hour = 12, minute = 0, selectedDays = emptySet(), isEnabled = true, audioAssetId = null)
        )
        val deletedIds = mutableListOf<Long>()

        compose.setContent {
            타종각Theme {
                BellScreen(
                    bells = bells,
                    audioAssets = listOf(asset),
                    unavailableAudioAssets = emptyMap(),
                    audioUiState = AudioUiState(),
                    previewUiState = AudioPreviewUiState(),
                    needsAccess = false,
                    onAdd = { _, _, _, _, _, _ -> },
                    onUpdate = { _, _, _, _, _, _, _ -> },
                    onToggle = { _, _ -> },
                    onDelete = {},
                    onSettings = {},
                    onDismiss = {},
                    onImportAudio = {},
                    onCancelImportAudio = {},
                    onEditAudio = {},
                    onSaveAudioEditor = { _, _, _ -> },
                    onCancelAudioEditor = {},
                    onDeleteAudio = { deletedIds += it },
                    onPreviewAudio = {},
                    onPreviewEditorClip = { _, _ -> },
                    onStopPreview = {},
                    onDismissAudioError = {},
                    onConsumeBellAudioSelection = {},
                    onConsumeDeletedAudioAsset = {}
                )
            }
        }

        // Open Audio Library from BellScreen top bar.
        compose.onNodeWithContentDescription("음원 관리").performClick()
        compose.onNodeWithText("음원 라이브러리").assertIsDisplayed()

        // Request deletion of referenced asset -> shows affected bell names and fallback explanation.
        compose.onNodeWithContentDescription("공용 수업 종 삭제").performClick()
        compose.onNode(hasText("음원 삭제") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(hasText("현재 다음 종소리(2개)에서 사용 중입니다:") and hasAnyAncestor(isDialog()))
            .assertIsDisplayed()
        compose.onNode(hasText("• 1교시 시작 (08:40)") and hasAnyAncestor(isDialog()))
            .assertIsDisplayed()
        compose.onNode(hasText("• 3교시 시작 (10:40)") and hasAnyAncestor(isDialog()))
            .assertIsDisplayed()
        compose.onNode(
            hasText("삭제하면 위 종소리들은 시스템 기본 알람음으로 전환되며, 저장된 음량 설정은 유지됩니다.") and
                hasAnyAncestor(isDialog())
        ).assertIsDisplayed()

        // Confirm delete.
        compose.onNode(hasText("삭제") and hasAnyAncestor(isDialog())).performClick()
        assertEquals(listOf(5L), deletedIds)
    }

    @Test
    fun stateRestorationPreservesBellEditorDraftAndAudioEditorInputsAcrossRecreation() {
        val restorationTester = StateRestorationTester(compose)
        val asset = sampleAsset(id = 3L, name = "복원 테스트 음원", playbackDurationMillis = 12_000L)
        var editorSession by mutableStateOf<AudioEditorSession?>(null)

        restorationTester.setContent {
            타종각Theme {
                BellScreen(
                    bells = emptyList(),
                    audioAssets = listOf(asset),
                    unavailableAudioAssets = emptyMap(),
                    audioUiState = AudioUiState(editorSession = editorSession),
                    previewUiState = AudioPreviewUiState(),
                    needsAccess = false,
                    onAdd = { _, _, _, _, _, _ -> },
                    onUpdate = { _, _, _, _, _, _, _ -> },
                    onToggle = { _, _ -> },
                    onDelete = {},
                    onSettings = {},
                    onDismiss = {},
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
                    onConsumeDeletedAudioAsset = {}
                )
            }
        }

        // 1. Open BellEditorDialog, enter name, select custom audio, set 40% volume, then recreate.
        compose.onNodeWithContentDescription("종소리 추가").performClick()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("회전 테스트 종")
        compose.onNodeWithContentDescription("종소리 개별 음량 슬라이더")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(40f) }
        compose.onNodeWithContentDescription("음원 선택 변경").performScrollTo().performClick()
        compose.onNodeWithContentDescription("복원 테스트 음원 선택").performClick()

        restorationTester.emulateSavedInstanceStateRestore()

        compose.onNode(hasText("회전 테스트 종") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(hasText("복원 테스트 음원 · 12.0초") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNode(hasText("40%") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsDisplayed()

        // 2. Open AudioEditorScreen, enter unsaved edits, then recreate (ViewModel retains session).
        compose.runOnIdle {
            editorSession = AudioEditorSession(
                sessionId = 99L,
                assetId = 3L,
                initialName = "원래 이름",
                originalDurationMillis = 30_000L,
                initialStartOffsetMillis = 0L,
                initialPlaybackDurationMillis = 5_000L
            )
        }
        compose.onNodeWithText("음원 이름").performScrollTo().performTextReplacement("수정 중인 이름")
        compose.onNodeWithText("시작 위치 (초 또는 분:초)").performScrollTo().performTextReplacement("2.5")
        compose.onNodeWithText("재생 지속 시간 (초 또는 분:초)").performScrollTo().performTextReplacement("10.5")

        restorationTester.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("수정 중인 이름").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("2.5").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("10.5").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("선택된 재생 구간: 2.5초 ~ 13.0초 (10.5초)").performScrollTo().assertIsDisplayed()
    }
}
