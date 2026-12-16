package com.mksdr.tajonggak

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
class BellScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private data class UpdateCall(
        val id: Long,
        val name: String,
        val hour: Int,
        val minute: Int,
        val days: Set<DayOfWeek>
    )

    @Test
    fun foldersCanBeManagedAndMovedBellsRemainVisibleInTheAppropriateLists() {
        val morning = BellItem(1L, "아침 벨", 8, 0, emptySet(), isEnabled = true)
        val evening = BellItem(2L, "저녁 벨", 18, 0, emptySet(), isEnabled = false)
        var contents by mutableStateOf(BellFolderContents(emptyList(), emptyMap()))
        var nextFolderId = 1L
        val restorer = StateRestorationTester(compose)
        restorer.setContent {
            타종각Theme {
                BellScreen(
                    bells = listOf(morning, evening),
                    audioAssets = emptyList(),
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
                    onDeleteAudio = {},
                    onPreviewAudio = {},
                    onPreviewEditorClip = { _, _ -> },
                    onStopPreview = {},
                    onDismissAudioError = {},
                    onConsumeBellAudioSelection = {},
                    onConsumeDeletedAudioAsset = {},
                    folderContents = contents,
                    folderActions = BellFolderActions(
                        onCreate = { name ->
                            contents = contents.copy(folders = contents.folders + BellFolder(nextFolderId++, name))
                        },
                        onRename = { id, name ->
                            contents = contents.copy(
                                folders = contents.folders.map { if (it.id == id) it.copy(name = name) else it }
                            )
                        },
                        onDelete = { id ->
                            contents = contents.copy(
                                folders = contents.folders.filterNot { it.id == id },
                                folderByBellId = contents.folderByBellId.filterValues { it != id }
                            )
                        },
                        onMove = { bellId, folderId ->
                            val memberships = contents.folderByBellId
                            contents = contents.copy(
                                folderByBellId = if (folderId == null) memberships - bellId
                                else memberships + (bellId to folderId)
                            )
                        },
                        onDismissError = {}
                    )
                )
            }
        }

        compose.onNodeWithText("아침 벨").assertIsDisplayed()
        compose.onNodeWithText("폴더").performClick()
        createFolder("학교")
        createFolder("집")
        compose.onNodeWithText("폴더 만들기").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement(" 학교 ")
        compose.onNodeWithText(DUPLICATE_BELL_FOLDER_NAME_MESSAGE).assertIsDisplayed()
        compose.onNodeWithText("저장").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement(UNCLASSIFIED_BELLS_LABEL)
        compose.onNodeWithText("저장").assertIsNotEnabled()
        compose.onNodeWithText("취소").performClick()

        compose.onNodeWithContentDescription("학교 이름 변경").performClick()
        compose.onNodeWithText("저장").assertIsEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("집")
        compose.onNodeWithText(DUPLICATE_BELL_FOLDER_NAME_MESSAGE).assertIsDisplayed()
        compose.onNodeWithText("저장").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("시간표")
        compose.onNodeWithText("저장").performClick()
        compose.onNodeWithText("뒤로").performClick()

        moveMorningBell("시간표")
        compose.onNodeWithText("아침 벨").assertIsDisplayed()
        compose.onNodeWithText("폴더").performClick()
        compose.onNodeWithText("시간표").performClick()
        compose.onNodeWithText("아침 벨").assertIsDisplayed()
        compose.onNodeWithText("저녁 벨").assertDoesNotExist()
        restorer.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("아침 벨").assertIsDisplayed()
        compose.onNodeWithText("저녁 벨").assertDoesNotExist()

        moveMorningBell("집")
        compose.onNodeWithText("아침 벨").assertDoesNotExist()
        compose.onNodeWithText("이 폴더에 종소리가 없습니다").assertIsDisplayed()
        compose.onNodeWithContentDescription("종소리 추가").assertDoesNotExist()
        compose.onNodeWithText("뒤로").performClick()
        compose.onNodeWithText("집").performClick()
        moveMorningBell(UNCLASSIFIED_BELLS_LABEL)
        compose.onNodeWithText("아침 벨").assertDoesNotExist()
        compose.onNodeWithText("뒤로").performClick()
        compose.onNodeWithText(UNCLASSIFIED_BELLS_LABEL).performClick()
        moveMorningBell("집")
        compose.onNodeWithText("뒤로").performClick()

        compose.onNodeWithContentDescription("집 폴더 삭제").performClick()
        compose.onNodeWithText("‘집’ 폴더의 종소리는 미분류로 이동합니다.").assertIsDisplayed()
        compose.onNode(hasText("폴더 삭제") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("집").assertDoesNotExist()
        compose.onNodeWithText(UNCLASSIFIED_BELLS_LABEL).performClick()
        compose.onNodeWithText("아침 벨").assertIsDisplayed()
        compose.onNodeWithText("저녁 벨").assertIsDisplayed()

        moveMorningBell("시간표")
        compose.onNodeWithContentDescription("저녁 벨 폴더로 이동").performScrollTo().performClick()
        compose.onNode(hasText("시간표") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("등록된 종소리가 없습니다").assertIsDisplayed()
        compose.onNodeWithContentDescription("종소리 추가").assertIsDisplayed()
    }

    private fun createFolder(name: String) {
        compose.onNodeWithText("폴더 만들기").performClick()
        compose.onNodeWithText("저장").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement(name)
        compose.onNodeWithText("저장").performClick()
    }

    private fun moveMorningBell(folderName: String) {
        compose.onNodeWithContentDescription("아침 벨 폴더로 이동").performScrollTo().performClick()
        compose.onNode(hasText(folderName) and hasAnyAncestor(isDialog())).performClick()
    }

    @Test
    fun editDialogPrepopulatesFieldsAndSubmitsUpdatedBell() {
        val bell = BellItem(
            id = 42L,
            name = "아침",
            hour = 3,
            minute = 47,
            selectedDays = setOf(DayOfWeek.MONDAY),
            isEnabled = false
        )
        val updates = mutableListOf<UpdateCall>()
        val adds = mutableListOf<String>()

        compose.setContent {
            타종각Theme {
                BellScreen(
                    bells = listOf(bell),
                    needsAccess = false,
                    onAdd = { name, _, _, _ -> adds += name },
                    onUpdate = { id, name, hour, minute, days ->
                        updates += UpdateCall(id, name, hour, minute, days)
                    },
                    onToggle = { _, _ -> },
                    onDelete = {},
                    onSettings = {},
                    onDismiss = {}
                )
            }
        }

        compose.onNodeWithContentDescription("아침 수정").performClick()

        compose.onNode(hasText("종소리 수정") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
            .performTextReplacement("1교시")
        compose.onNode(hasText("매주 반복") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(hasText("월") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsSelected()
            .performClick()
        compose.onNode(hasText("수") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsNotSelected()
            .performClick()
        compose.onNode(hasText("저장") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsEnabled()
            .performClick()

        assertTrue(adds.isEmpty())
        assertEquals(
            listOf(UpdateCall(42L, "1교시", 3, 47, setOf(DayOfWeek.WEDNESDAY))),
            updates
        )
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun clearingDaysAndBlankNameValidationWorkInEditDialog() {
        val bell = BellItem(
            id = 7L,
            name = "저녁",
            hour = 19,
            minute = 23,
            selectedDays = setOf(DayOfWeek.FRIDAY),
            isEnabled = true
        )
        val updates = mutableListOf<UpdateCall>()

        compose.setContent {
            타종각Theme {
                BellScreen(
                    bells = listOf(bell),
                    needsAccess = false,
                    onAdd = { _, _, _, _ -> },
                    onUpdate = { id, name, hour, minute, days ->
                        updates += UpdateCall(id, name, hour, minute, days)
                    },
                    onToggle = { _, _ -> },
                    onDelete = {},
                    onSettings = {},
                    onDismiss = {}
                )
            }
        }

        compose.onNodeWithText("저녁").performClick()

        compose.onNode(hasText("금") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .performClick()
        compose.onNode(
            hasText("요일을 선택하지 않으면 한 번만 울립니다") and hasAnyAncestor(isDialog())
        ).performScrollTo().assertIsDisplayed()

        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .performTextReplacement("   ")
        compose.onNode(hasText("저장") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsNotEnabled()

        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .performTextReplacement("야자")
        compose.onNode(hasText("저장") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsEnabled()
            .performClick()

        assertEquals(listOf(UpdateCall(7L, "야자", 19, 23, emptySet())), updates)
    }

    @Test
    fun cancellingEditResetsDialogWhenOpeningAddMode() {
        val bell = BellItem(
            id = 1L,
            name = "아침",
            hour = 8,
            minute = 0,
            selectedDays = setOf(DayOfWeek.MONDAY),
            isEnabled = true
        )
        val updates = mutableListOf<UpdateCall>()

        compose.setContent {
            타종각Theme {
                BellScreen(
                    bells = listOf(bell),
                    needsAccess = false,
                    onAdd = { _, _, _, _ -> },
                    onUpdate = { id, name, hour, minute, days ->
                        updates += UpdateCall(id, name, hour, minute, days)
                    },
                    onToggle = { _, _ -> },
                    onDelete = {},
                    onSettings = {},
                    onDismiss = {}
                )
            }
        }

        compose.onNodeWithContentDescription("아침 수정").performClick()
        compose.onNode(hasText("취소") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .performClick()
        assertTrue(updates.isEmpty())

        compose.onNodeWithContentDescription("종소리 추가").performClick()
        compose.onNode(hasText("종소리 추가") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNode(
            hasText("요일을 선택하지 않으면 한 번만 울립니다") and hasAnyAncestor(isDialog())
        ).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("추가") and hasAnyAncestor(isDialog()))
            .performScrollTo()
            .assertIsNotEnabled()
    }

    @Test
    fun distinguishesPermissionDeniedFromManuallyDisabledAndSchedulerErrorBells() {
        val manualDisabled = BellItem(
            id = 1L,
            name = "직접 끈 종",
            hour = 8,
            minute = 0,
            selectedDays = setOf(DayOfWeek.MONDAY),
            isEnabled = false,
            failureReason = ScheduleFailureReason.NONE
        )
        val permissionBlocked = BellItem(
            id = 2L,
            name = "권한 대기 종",
            hour = 9,
            minute = 0,
            selectedDays = setOf(DayOfWeek.TUESDAY),
            isEnabled = false,
            failureReason = ScheduleFailureReason.PERMISSION_DENIED
        )
        val schedulerFailed = BellItem(
            id = 3L,
            name = "시스템 실패 종",
            hour = 10,
            minute = 0,
            selectedDays = setOf(DayOfWeek.WEDNESDAY),
            isEnabled = false,
            failureReason = ScheduleFailureReason.SCHEDULER_ERROR
        )
        val toggles = mutableListOf<Pair<Long, Boolean>>()
        var settingsClicks = 0

        compose.setContent {
            타종각Theme {
                BellScreen(
                    bells = listOf(manualDisabled, permissionBlocked, schedulerFailed),
                    needsAccess = false,
                    onAdd = { _, _, _, _ -> },
                    onUpdate = { _, _, _, _, _ -> },
                    onToggle = { id, enabled -> toggles += id to enabled },
                    onDelete = {},
                    onSettings = { settingsClicks += 1 },
                    onDismiss = {},
                    permissionModel = ExactAlarmPermissionModel.SCHEDULE_EXACT_ALARM
                )
            }
        }

        // Inline banner appears for permission-blocked bells even when modal dialog is dismissed.
        compose.onNodeWithText("정확한 알람 권한 대기 중").assertIsDisplayed()
        compose.onNodeWithText("권한 설정").performClick()
        assertEquals(1, settingsClicks)

        // Distinct error messages for permission failure vs non-permission scheduler error.
        compose.onNodeWithText("정확한 알람 권한이 없어 예약에 실패했습니다. 권한을 허용하면 다시 예약됩니다.")
            .assertIsDisplayed()
        compose.onNodeWithText("예약할 수 없어 종소리를 껐습니다. 다시 켜서 시도해 주세요.")
            .assertIsDisplayed()

        // Only the permission-blocked bell offers "예약 취소", which converts it to manually disabled.
        compose.onNodeWithContentDescription("직접 끈 종 예약 취소").assertDoesNotExist()
        compose.onNodeWithContentDescription("시스템 실패 종 예약 취소").assertDoesNotExist()
        compose.onNodeWithContentDescription("권한 대기 종 예약 취소").performClick()
        assertEquals(listOf(2L to false), toggles)
    }

    @Test
    fun permissionDialogAdaptsCopyToAndroidPermissionModel() {
        compose.setContent {
            타종각Theme {
                BellScreen(
                    bells = listOf(
                        BellItem(
                            id = 1L,
                            name = "아침",
                            hour = 8,
                            minute = 0,
                            selectedDays = emptySet(),
                            isEnabled = false,
                            failureReason = ScheduleFailureReason.PERMISSION_DENIED
                        )
                    ),
                    needsAccess = true,
                    onAdd = { _, _, _, _ -> },
                    onUpdate = { _, _, _, _, _ -> },
                    onToggle = { _, _ -> },
                    onDelete = {},
                    onSettings = {},
                    onDismiss = {},
                    permissionModel = ExactAlarmPermissionModel.USE_EXACT_ALARM
                )
            }
        }

        compose.onNode(hasText("정확한 알람 권한이 필요합니다") and hasAnyAncestor(isDialog()))
            .assertIsDisplayed()
        compose.onNode(
            hasText("기기 설정이나 정책으로 정확한 알람 예약이 제한되어 있습니다. 앱 설정을 확인해 주세요.") and
                hasAnyAncestor(isDialog())
        ).assertIsDisplayed()
    }

    @Test
    fun bellItemSaverRestoresLegacyBooleanAndCurrentIntFailureReasons() {
        val legacyFailed = BellItemSaver.restore(
            listOf(10L, "구버전 실패", 7, 30, setOf(DayOfWeek.MONDAY).toDaysMask(), false, true)
        )
        assertEquals(
            BellItem(
                id = 10L,
                name = "구버전 실패",
                hour = 7,
                minute = 30,
                selectedDays = setOf(DayOfWeek.MONDAY),
                isEnabled = false,
                failureReason = ScheduleFailureReason.SCHEDULER_ERROR
            ),
            legacyFailed
        )

        val legacyNormal = BellItemSaver.restore(
            listOf(11L, "구버전 꺼짐", 8, 15, 0, false, false)
        )
        assertEquals(
            BellItem(
                id = 11L,
                name = "구버전 꺼짐",
                hour = 8,
                minute = 15,
                selectedDays = emptySet(),
                isEnabled = false,
                failureReason = ScheduleFailureReason.NONE
            ),
            legacyNormal
        )

        val currentPermissionBlocked = BellItemSaver.restore(
            listOf(12L, "권한 대기", 9, 0, 0, false, ScheduleFailureReason.PERMISSION_DENIED.storageCode)
        )
        assertEquals(
            BellItem(
                id = 12L,
                name = "권한 대기",
                hour = 9,
                minute = 0,
                selectedDays = emptySet(),
                isEnabled = false,
                failureReason = ScheduleFailureReason.PERMISSION_DENIED
            ),
            currentPermissionBlocked
        )

        val currentWithCustomAudioAndMute = BellItemSaver.restore(
            listOf(
                13L,
                "무음 커스텀",
                10,
                15,
                setOf(DayOfWeek.WEDNESDAY).toDaysMask(),
                true,
                ScheduleFailureReason.NONE.storageCode,
                77L,
                0
            )
        )
        assertEquals(
            BellItem(
                id = 13L,
                name = "무음 커스텀",
                hour = 10,
                minute = 15,
                selectedDays = setOf(DayOfWeek.WEDNESDAY),
                isEnabled = true,
                failureReason = ScheduleFailureReason.NONE,
                audioAssetId = 77L,
                volume = 0
            ),
            currentWithCustomAudioAndMute
        )

        val restoredDraft = BellEditorDraftSaver.restore(
            listOf(5L, "1교시", 8, 40, setOf(DayOfWeek.MONDAY).toDaysMask(), 77L, 35)
        )
        assertEquals(
            BellEditorDraft(
                editingBellId = 5L,
                name = "1교시",
                hour = 8,
                minute = 40,
                daysMask = setOf(DayOfWeek.MONDAY).toDaysMask(),
                audioAssetId = 77L,
                volume = 35
            ),
            restoredDraft
        )

        val restoredDefaultDraft = BellEditorDraftSaver.restore(
            listOf(-1L, "새 종", 9, 0, 0, -1L, 0)
        )
        assertEquals(
            BellEditorDraft(
                editingBellId = null,
                name = "새 종",
                hour = 9,
                minute = 0,
                daysMask = 0,
                audioAssetId = null,
                volume = 0
            ),
            restoredDefaultDraft
        )
    }
}
