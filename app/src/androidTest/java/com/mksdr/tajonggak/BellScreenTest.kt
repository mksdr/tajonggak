package com.mksdr.tajonggak

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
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
}
