package com.mksdr.tajonggak

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BellScreen(
    bells: List<BellItem>,
    needsAccess: Boolean,
    onAdd: (String, Int, Int, Set<DayOfWeek>) -> Unit,
    onToggle: (Long, Boolean) -> Unit,
    onDelete: (Long) -> Unit,
    onSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    var adding by rememberSaveable { mutableStateOf(false) }
    Scaffold(
        topBar = { TopAppBar(title = { Text("종소리") }) },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { adding = true },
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
                items(bells, key = { it.id }) { bell ->
                    Card(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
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
                                if (bell.scheduleFailed) {
                                    Text(
                                        "예약할 수 없어 종소리를 껐습니다. 다시 켜서 시도해 주세요.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Switch(
                                    checked = bell.isEnabled,
                                    onCheckedChange = { onToggle(bell.id, it) },
                                    modifier = Modifier.semantics { contentDescription = bell.name }
                                )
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

    if (adding) {
        AddBellDialog(onDismiss = { adding = false }) { name, hour, minute, days ->
            adding = false
            onAdd(name, hour, minute, days)
        }
    }
    if (needsAccess) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("정확한 알람 권한이 필요합니다") },
            text = { Text("설정에서 ‘알람 및 리마인더’를 허용해 주세요. 허용하기 전까지 종소리는 꺼져 있습니다.") },
            confirmButton = { TextButton(onClick = onSettings) { Text("설정 열기") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("나중에") } }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AddBellDialog(
    onDismiss: () -> Unit,
    onSave: (String, Int, Int, Set<DayOfWeek>) -> Unit
) {
    var name by rememberSaveable { mutableStateOf("") }
    var days by rememberSaveable { mutableStateOf(listOf<DayOfWeek>()) }
    val now = remember { LocalTime.now().plusMinutes(1) }
    val time = rememberTimePickerState(now.hour, now.minute, is24Hour = true)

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
                Text("종소리 추가", style = MaterialTheme.typography.titleLarge)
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
                            onClick = { days = if (selected) days - day else days + day },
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
                        onClick = { onSave(name, time.hour, time.minute, days.toSet()) }
                    ) { Text("추가") }
                }
            }
        }
    }
}
