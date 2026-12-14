package com.mksdr.tajonggak

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.format.TextStyle
import java.util.Locale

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
            bell.failureReason.storageCode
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
            failureReason = restoreScheduleFailureReason(saved.getOrNull(6))
        )
    }
)

@OptIn(ExperimentalMaterial3Api::class)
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
    var adding by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable(stateSaver = BellItemSaver) { mutableStateOf<BellItem?>(null) }
    val hasPermissionBlockedBells = bells.any { it.needsExactAlarmPermission }
    Scaffold(
        topBar = { TopAppBar(title = { Text("종소리") }) },
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    editing = null
                    adding = true
                },
                modifier = Modifier.semantics { contentDescription = "종소리 추가" }
            ) { Text("+", style = MaterialTheme.typography.headlineMedium) }
        }
    ) { padding ->
        if (bells.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("등록된 종소리가 없습니다", style = MaterialTheme.typography.titleMedium)
                Text("+ 버튼으로 5초 동안 울릴 종을 추가하세요.")
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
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
                    Card(
                        onClick = {
                            adding = false
                            editing = bell
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(bell.name, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "%02d:%02d".format(Locale.KOREA, bell.hour, bell.minute),
                                        style = MaterialTheme.typography.headlineLarge,
                                        color = if (bell.isEnabled) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(bell.selectedDays.sorted().joinToString(" ") { it.label }
                                        .ifEmpty { "한 번만" })
                                }
                                Switch(
                                    checked = bell.isEnabled,
                                    onCheckedChange = { onToggle(bell.id, it) },
                                    modifier = Modifier.semantics { contentDescription = bell.name }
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
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                if (bell.needsExactAlarmPermission) {
                                    TextButton(
                                        onClick = { onToggle(bell.id, false) },
                                        modifier = Modifier.semantics {
                                            contentDescription = "${bell.name} 예약 취소"
                                        }
                                    ) {
                                        Text("예약 취소")
                                    }
                                }
                                TextButton(
                                    onClick = {
                                        adding = false
                                        editing = bell
                                    },
                                    modifier = Modifier.semantics { contentDescription = "${bell.name} 수정" }
                                ) {
                                    Text("수정")
                                }
                                TextButton(onClick = { onDelete(bell.id) }) {
                                    Text("삭제", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (adding || editing != null) {
        BellEditorDialog(
            initial = editing,
            onDismiss = {
                adding = false
                editing = null
            }
        ) { name, hour, minute, days ->
            val target = editing
            adding = false
            editing = null
            if (target == null) onAdd(name, hour, minute, days)
            else onUpdate(target.id, name, hour, minute, days)
        }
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun BellEditorDialog(
    initial: BellItem?,
    onDismiss: () -> Unit,
    onSave: (String, Int, Int, Set<DayOfWeek>) -> Unit
) {
    val isEditing = initial != null
    var name by rememberSaveable(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var daysMask by rememberSaveable(initial?.id) {
        mutableIntStateOf(initial?.selectedDays?.toDaysMask() ?: 0)
    }
    val days = daysMask.toDays()
    val defaultTime = remember { LocalTime.now().plusMinutes(1) }
    val time = key(initial?.id) {
        rememberTimePickerState(
            initialHour = initial?.hour ?: defaultTime.hour,
            initialMinute = initial?.minute ?: defaultTime.minute,
            is24Hour = true
        )
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.widthIn(max = 440.dp).fillMaxWidth().padding(8.dp),
            shape = MaterialTheme.shapes.extraLarge
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    if (isEditing) "종소리 수정" else "종소리 추가",
                    style = MaterialTheme.typography.titleLarge
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("종소리 이름") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp)
                )
                TimePicker(state = time, layoutType = TimePickerLayoutType.Vertical)
                Text(if (days.isEmpty()) "요일을 선택하지 않으면 한 번만 울립니다" else "매주 반복")
                FlowRow(
                    modifier = Modifier.padding(horizontal = 12.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)
                ) {
                    DayOfWeek.values().forEach { day ->
                        val selected = day in days
                        FilterChip(
                            selected = selected,
                            onClick = { daysMask = (if (selected) days - day else days + day).toDaysMask() },
                            label = { Text(day.label) }
                        )
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    TextButton(onClick = onDismiss) { Text("취소") }
                    Button(
                        enabled = name.isNotBlank(),
                        onClick = { onSave(name, time.hour, time.minute, days) }
                    ) { Text(if (isEditing) "저장" else "추가") }
                }
            }
        }
    }
}
