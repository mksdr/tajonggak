package com.mksdr.tajonggak

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal data class BellFolderActions(
    val onCreate: (String) -> Unit,
    val onRename: (Long, String) -> Unit,
    val onDelete: (Long) -> Unit,
    val onMove: (Long, Long?) -> Unit,
    val onDismissError: () -> Unit
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BellFoldersScreen(
    folders: List<BellFolder>,
    onOpen: (Long?) -> Unit,
    onBack: () -> Unit,
    actions: BellFolderActions
) {
    var creating by rememberSaveable { mutableStateOf(false) }
    var renameId by rememberSaveable { mutableStateOf<Long?>(null) }
    var deleteId by rememberSaveable { mutableStateOf<Long?>(null) }
    val renamedFolder = folders.firstOrNull { it.id == renameId }
    val deletedFolder = folders.firstOrNull { it.id == deleteId }

    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("폴더") },
                navigationIcon = { TextButton(onClick = onBack) { Text("뒤로") } },
                actions = { TextButton(onClick = { creating = true }) { Text("폴더 만들기") } }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "unclassified") {
                OutlinedCard(onClick = { onOpen(null) }, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        UNCLASSIFIED_BELLS_LABEL,
                        modifier = Modifier.padding(16.dp),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }
            items(folders, key = { it.id }) { folder ->
                OutlinedCard(onClick = { onOpen(folder.id) }, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 8.dp)) {
                        Text(folder.name, style = MaterialTheme.typography.titleMedium)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(
                                onClick = { renameId = folder.id },
                                modifier = Modifier.semantics {
                                    contentDescription = "${folder.name} 이름 변경"
                                }
                            ) { Text("이름 변경") }
                            TextButton(
                                onClick = { deleteId = folder.id },
                                modifier = Modifier.semantics { contentDescription = "${folder.name} 폴더 삭제" }
                            ) { Text("삭제", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
            }
        }
    }

    if (creating) {
        BellFolderNameDialog(
            title = "폴더 만들기",
            initialName = "",
            folders = folders,
            onDismiss = { creating = false },
            onSave = { name ->
                creating = false
                actions.onCreate(name)
            }
        )
    }
    if (renamedFolder != null) {
        BellFolderNameDialog(
            title = "폴더 이름 변경",
            initialName = renamedFolder.name,
            folders = folders,
            editingFolderId = renamedFolder.id,
            onDismiss = { renameId = null },
            onSave = { name ->
                renameId = null
                actions.onRename(renamedFolder.id, name)
            }
        )
    }
    if (deletedFolder != null) {
        AlertDialog(
            onDismissRequest = { deleteId = null },
            title = { Text("폴더 삭제") },
            text = { Text("‘${deletedFolder.name}’ 폴더의 종소리는 미분류로 이동합니다.") },
            confirmButton = {
                TextButton(onClick = {
                    deleteId = null
                    actions.onDelete(deletedFolder.id)
                }) { Text("폴더 삭제") }
            },
            dismissButton = { TextButton(onClick = { deleteId = null }) { Text("취소") } }
        )
    }
}

@Composable
private fun BellFolderNameDialog(
    title: String,
    initialName: String,
    folders: List<BellFolder>,
    editingFolderId: Long? = null,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var name by rememberSaveable { mutableStateOf(initialName) }
    val trimmedName = name.trim()
    val duplicateName = trimmedName == UNCLASSIFIED_BELLS_LABEL ||
        folders.any { it.id != editingFolderId && it.name == trimmedName }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("폴더 이름") },
                singleLine = true,
                isError = duplicateName,
                supportingText = if (duplicateName) {
                    { Text(DUPLICATE_BELL_FOLDER_NAME_MESSAGE) }
                } else null,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = { onSave(trimmedName) }, enabled = trimmedName.isNotEmpty() && !duplicateName) {
                Text("저장")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("취소") } }
    )
}

@Composable
internal fun MoveBellDialog(
    folders: List<BellFolder>,
    currentFolderId: Long?,
    onDismiss: () -> Unit,
    onMove: (Long?) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("폴더로 이동") },
        text = {
            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                item(key = "unclassified") {
                    FolderDestination(UNCLASSIFIED_BELLS_LABEL, currentFolderId == null) { onMove(null) }
                }
                items(folders, key = { it.id }) { folder ->
                    FolderDestination(folder.name, currentFolderId == folder.id) { onMove(folder.id) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("취소") } }
    )
}

@Composable
private fun FolderDestination(name: String, selected: Boolean, onSelect: () -> Unit) {
    ListItem(
        headlineContent = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        leadingContent = { RadioButton(selected = selected, onClick = null) },
        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
    )
}
