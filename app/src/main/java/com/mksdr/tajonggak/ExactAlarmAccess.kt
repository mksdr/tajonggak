package com.mksdr.tajonggak

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.net.toUri

enum class ExactAlarmPermissionModel {
    /** Android 8.0–11 (API 26–30): Exact alarms do not require special permission. */
    NONE,

    /** Android 12/12L (API 31–32): SCHEDULE_EXACT_ALARM is user-revocable in system settings. */
    SCHEDULE_EXACT_ALARM,

    /** Android 13+ (API 33+): USE_EXACT_ALARM is granted at install for alarm clock apps. */
    USE_EXACT_ALARM
}

internal data class SettingsIntentSpec(val action: String, val dataUri: String? = null)

internal fun exactAlarmPermissionModel(
    sdkInt: Int = Build.VERSION.SDK_INT
): ExactAlarmPermissionModel = when {
    sdkInt < Build.VERSION_CODES.S -> ExactAlarmPermissionModel.NONE
    sdkInt <= Build.VERSION_CODES.S_V2 -> ExactAlarmPermissionModel.SCHEDULE_EXACT_ALARM
    else -> ExactAlarmPermissionModel.USE_EXACT_ALARM
}

internal inline fun canScheduleExactAlarms(
    sdkInt: Int = Build.VERSION.SDK_INT,
    systemCanSchedule: () -> Boolean
): Boolean = sdkInt < Build.VERSION_CODES.S || systemCanSchedule()

@SuppressLint("InlinedApi")
internal fun isExactAlarmPermissionStateChangedAction(
    action: String?,
    sdkInt: Int = Build.VERSION.SDK_INT
): Boolean =
    sdkInt >= Build.VERSION_CODES.S &&
        action == AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED

@SuppressLint("InlinedApi")
internal fun exactAlarmSettingsSpecs(
    packageName: String,
    sdkInt: Int = Build.VERSION.SDK_INT
): List<SettingsIntentSpec> {
    val packageUri = "package:$packageName"
    return when (exactAlarmPermissionModel(sdkInt)) {
        ExactAlarmPermissionModel.NONE -> emptyList()
        ExactAlarmPermissionModel.SCHEDULE_EXACT_ALARM -> listOf(
            SettingsIntentSpec(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri),
            SettingsIntentSpec(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM),
            SettingsIntentSpec(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        )
        ExactAlarmPermissionModel.USE_EXACT_ALARM -> listOf(
            SettingsIntentSpec(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        )
    }
}

internal fun exactAlarmSettingsIntents(
    packageName: String,
    sdkInt: Int = Build.VERSION.SDK_INT
): List<Intent> = exactAlarmSettingsSpecs(packageName, sdkInt).map { spec ->
    if (spec.dataUri != null) Intent(spec.action, spec.dataUri.toUri())
    else Intent(spec.action)
}
