package com.mksdr.tajonggak

import android.app.AlarmManager
import android.os.Build
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExactAlarmAccessTest {
    @Test
    fun permissionModelMatchesAndroidVersions() {
        assertEquals(ExactAlarmPermissionModel.NONE, exactAlarmPermissionModel(Build.VERSION_CODES.O))
        assertEquals(ExactAlarmPermissionModel.NONE, exactAlarmPermissionModel(Build.VERSION_CODES.R))
        assertEquals(
            ExactAlarmPermissionModel.SCHEDULE_EXACT_ALARM,
            exactAlarmPermissionModel(Build.VERSION_CODES.S)
        )
        assertEquals(
            ExactAlarmPermissionModel.SCHEDULE_EXACT_ALARM,
            exactAlarmPermissionModel(Build.VERSION_CODES.S_V2)
        )
        assertEquals(
            ExactAlarmPermissionModel.USE_EXACT_ALARM,
            exactAlarmPermissionModel(Build.VERSION_CODES.TIRAMISU)
        )
        assertEquals(
            ExactAlarmPermissionModel.USE_EXACT_ALARM,
            exactAlarmPermissionModel(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        )
        assertEquals(ExactAlarmPermissionModel.USE_EXACT_ALARM, exactAlarmPermissionModel(37))
    }

    @Test
    fun canScheduleExactAlarmsSkipsSystemCheckBelowAndroid12AndChecksOn12Plus() {
        var queried = false
        assertTrue(
            canScheduleExactAlarms(Build.VERSION_CODES.R) {
                queried = true
                false
            }
        )
        assertFalse(queried)

        assertFalse(
            canScheduleExactAlarms(Build.VERSION_CODES.S) {
                queried = true
                false
            }
        )
        assertTrue(queried)

        assertTrue(canScheduleExactAlarms(Build.VERSION_CODES.S_V2) { true })
        assertFalse(canScheduleExactAlarms(Build.VERSION_CODES.TIRAMISU) { false })
        assertTrue(canScheduleExactAlarms(37) { true })
    }

    @Test
    fun permissionStateChangedActionIsRecognizedOnlyOnAndroid12Plus() {
        val action = AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        assertFalse(isExactAlarmPermissionStateChangedAction(action, Build.VERSION_CODES.O))
        assertFalse(isExactAlarmPermissionStateChangedAction(action, Build.VERSION_CODES.R))
        assertTrue(isExactAlarmPermissionStateChangedAction(action, Build.VERSION_CODES.S))
        assertTrue(isExactAlarmPermissionStateChangedAction(action, Build.VERSION_CODES.S_V2))
        assertTrue(isExactAlarmPermissionStateChangedAction(action, Build.VERSION_CODES.TIRAMISU))
        assertTrue(isExactAlarmPermissionStateChangedAction(action, 37))

        assertFalse(isExactAlarmPermissionStateChangedAction(null, Build.VERSION_CODES.S))
        assertFalse(
            isExactAlarmPermissionStateChangedAction(
                "android.intent.action.BOOT_COMPLETED",
                Build.VERSION_CODES.S
            )
        )
    }

    @Test
    fun settingsIntentSpecsAdaptToAndroidVersion() {
        val pkg = "com.mksdr.tajonggak"
        val packageUri = "package:$pkg"

        // Android 8–11: No exact alarm settings screen exists.
        assertEquals(emptyList<SettingsIntentSpec>(), exactAlarmSettingsSpecs(pkg, Build.VERSION_CODES.O))
        assertEquals(emptyList<SettingsIntentSpec>(), exactAlarmSettingsSpecs(pkg, Build.VERSION_CODES.R))

        // Android 12/12L: Prefer app-specific SCHEDULE_EXACT_ALARM screen with safe fallbacks.
        val expected12 = listOf(
            SettingsIntentSpec(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri),
            SettingsIntentSpec(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM),
            SettingsIntentSpec(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        )
        assertEquals(expected12, exactAlarmSettingsSpecs(pkg, Build.VERSION_CODES.S))
        assertEquals(expected12, exactAlarmSettingsSpecs(pkg, Build.VERSION_CODES.S_V2))

        // Android 13+: SCHEDULE_EXACT_ALARM is capped at maxSdkVersion=32; use app details settings.
        val expected13Plus = listOf(
            SettingsIntentSpec(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        )
        assertEquals(expected13Plus, exactAlarmSettingsSpecs(pkg, Build.VERSION_CODES.TIRAMISU))
        assertEquals(expected13Plus, exactAlarmSettingsSpecs(pkg, Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
        assertEquals(expected13Plus, exactAlarmSettingsSpecs(pkg, 37))
    }

    @Test
    fun scheduleFailureReasonStorageCodeRoundTripsAndFailsSafeForUnknownCodes() {
        for (reason in ScheduleFailureReason.entries) {
            assertEquals(reason, ScheduleFailureReason.fromStorageCode(reason.storageCode))
        }
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, ScheduleFailureReason.fromStorageCode(-1))
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, ScheduleFailureReason.fromStorageCode(99))
    }

    @Test
    fun restoreScheduleFailureReasonSupportsIntAndLegacyBooleanValues() {
        assertEquals(ScheduleFailureReason.NONE, restoreScheduleFailureReason(0))
        assertEquals(ScheduleFailureReason.PERMISSION_DENIED, restoreScheduleFailureReason(1))
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, restoreScheduleFailureReason(2))
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, restoreScheduleFailureReason(99))
        assertEquals(ScheduleFailureReason.NONE, restoreScheduleFailureReason(false))
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, restoreScheduleFailureReason(true))
        assertEquals(ScheduleFailureReason.SCHEDULER_ERROR, restoreScheduleFailureReason(null))
    }
}
