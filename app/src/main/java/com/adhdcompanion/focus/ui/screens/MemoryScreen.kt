package com.adhdcompanion.focus.ui.screens

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.adhdcompanion.focus.data.local.MemoryEntity
import com.adhdcompanion.focus.di.AppContainer
import com.adhdcompanion.focus.memory.MemorySaveResult
import com.adhdcompanion.focus.ui.components.AmoledCard
import com.adhdcompanion.focus.ui.components.SectionLabel
import com.adhdcompanion.focus.ui.theme.AmoledBlack
import com.adhdcompanion.focus.ui.theme.AmoledOutline
import com.adhdcompanion.focus.ui.theme.AmoledOutlineSubtle
import com.adhdcompanion.focus.ui.theme.AmoledSurface
import com.adhdcompanion.focus.ui.theme.FocusCoral
import com.adhdcompanion.focus.ui.theme.FocusCyan
import com.adhdcompanion.focus.ui.theme.FocusEmerald
import com.adhdcompanion.focus.ui.theme.FocusEmeraldDim
import com.adhdcompanion.focus.ui.theme.OnAmoled
import com.adhdcompanion.focus.ui.theme.OnAmoledMuted
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryScreen(
    container: AppContainer,
    onBack: () -> Unit
) {
    BackHandler { onBack() }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val memories by container.memoryRepository.memoriesFlow.collectAsState(initial = emptyList())

    var memoryEnabled by remember { mutableStateOf(container.prefs.memoryEnabled) }
    var feedbackBanner by remember { mutableStateOf<String?>(null) }
    var isFeedbackError by remember { mutableStateOf(false) }

    var showEditorDialog by remember { mutableStateOf(false) }
    var editingEntity by remember { mutableStateOf<MemoryEntity?>(null) }
    var draftKey by remember { mutableStateOf("") }
    var draftValue by remember { mutableStateOf("") }
    var draftCategory by remember { mutableStateOf("general") }
    var dialogError by remember { mutableStateOf<String?>(null) }

    var showClearConfirm by remember { mutableStateOf(false) }

    fun openAddDialog() {
        editingEntity = null
        draftKey = ""
        draftValue = ""
        draftCategory = "general"
        dialogError = null
        showEditorDialog = true
    }

    fun openEditDialog(entity: MemoryEntity) {
        editingEntity = entity
        draftKey = entity.key
        draftValue = entity.value
        draftCategory = entity.category
        dialogError = null
        showEditorDialog = true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AmoledBlack)
    ) {
        TopAppBar(
            title = { Text("Kairos Memory", fontWeight = FontWeight.Bold) },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = AmoledBlack,
                titleContentColor = OnAmoled,
                navigationIconContentColor = OnAmoled
            ),
            navigationIcon = {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("memory_back_button")
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                AmoledCard(
                    containerColor = AmoledSurface,
                    borderColor = if (memoryEnabled) FocusEmerald.copy(alpha = 0.4f) else AmoledOutlineSubtle,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = "Persistent Memory",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = OnAmoled
                                )
                                Text(
                                    text = "Encrypted on-device (AES-256-GCM). Injected as passive data only; PINs, passwords, OTPs, API keys, and face data are blocked.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = OnAmoledMuted
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Switch(
                                checked = memoryEnabled,
                                onCheckedChange = { enabled ->
                                    memoryEnabled = enabled
                                    container.prefs.memoryEnabled = enabled
                                    feedbackBanner = if (enabled) {
                                        "Memory enabled."
                                    } else {
                                        "Memory paused — saved facts won't be injected into prompts."
                                    }
                                    isFeedbackError = false
                                },
                                modifier = Modifier.testTag("memory_enabled_switch")
                            )
                        }

                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.Lock,
                                contentDescription = null,
                                tint = FocusEmerald,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "${memories.size} saved ${if (memories.size == 1) "fact" else "facts"} · Max 8 recalled per prompt",
                                style = MaterialTheme.typography.labelSmall,
                                color = OnAmoledMuted
                            )
                        }

                        Spacer(Modifier.height(14.dp))
                        HorizontalDivider(thickness = 0.5.dp, color = AmoledOutlineSubtle)
                        Spacer(Modifier.height(12.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { openAddDialog() },
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = FocusEmerald,
                                    contentColor = AmoledBlack
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("memory_add_button")
                            ) {
                                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Add", fontWeight = FontWeight.SemiBold)
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val json = container.memoryRepository.exportAsJson()
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "application/json"
                                            putExtra(Intent.EXTRA_SUBJECT, "Kairos Memory Export")
                                            putExtra(Intent.EXTRA_TEXT, json)
                                        }
                                        runCatching {
                                            context.startActivity(
                                                Intent.createChooser(share, "Export Kairos Memory")
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }.onFailure {
                                            feedbackBanner = "No share target available for export."
                                            isFeedbackError = true
                                        }
                                    }
                                },
                                enabled = memories.isNotEmpty(),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(0.75.dp, AmoledOutline),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("memory_export_button")
                            ) {
                                Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp), tint = OnAmoled)
                                Spacer(Modifier.width(4.dp))
                                Text("Export", color = OnAmoled)
                            }
                            OutlinedButton(
                                onClick = { showClearConfirm = true },
                                enabled = memories.isNotEmpty(),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(0.75.dp, FocusCoral.copy(alpha = 0.55f)),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("memory_clear_all_button")
                            ) {
                                Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp), tint = FocusCoral)
                                Spacer(Modifier.width(4.dp))
                                Text("Clear", color = FocusCoral)
                            }
                        }
                    }
                }
            }

            feedbackBanner?.let { msg ->
                item {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isFeedbackError) FocusCoral.copy(alpha = 0.14f) else FocusEmeraldDim,
                        border = BorderStroke(
                            0.75.dp,
                            if (isFeedbackError) FocusCoral.copy(alpha = 0.5f) else FocusEmerald.copy(alpha = 0.45f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isFeedbackError) FocusCoral else FocusEmerald,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                        )
                    }
                }
            }

            item {
                SectionLabel(
                    if (memories.isEmpty()) "No Saved Facts Yet" else "Saved Facts"
                )
            }

            if (memories.isEmpty()) {
                item {
                    AmoledCard(
                        containerColor = AmoledSurface,
                        borderColor = AmoledOutlineSubtle,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Say \"remember that my exam is on May 12\" or tap Add above. Kairos also accepts Malayalam/Manglish memory commands like \"orthu vekku\".",
                            style = MaterialTheme.typography.bodySmall,
                            color = OnAmoledMuted,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                items(memories, key = { it.id }) { entity ->
                    MemoryEntryCard(
                        entity = entity,
                        onTogglePin = {
                            scope.launch {
                                container.memoryRepository.togglePinned(entity)
                            }
                        },
                        onEdit = { openEditDialog(entity) },
                        onDelete = {
                            scope.launch {
                                container.memoryRepository.deleteById(entity.id)
                                feedbackBanner = "Deleted saved fact."
                                isFeedbackError = false
                            }
                        }
                    )
                }
            }

            item {
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (showEditorDialog) {
        val isEditing = editingEntity != null
        AlertDialog(
            onDismissRequest = { showEditorDialog = false },
            containerColor = AmoledSurface,
            title = {
                Text(
                    if (isEditing) "Edit Memory" else "Add Memory",
                    color = OnAmoled,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = draftKey,
                        onValueChange = {
                            draftKey = it
                            dialogError = null
                        },
                        label = { Text("Short label (optional)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("memory_key_input")
                    )
                    OutlinedTextField(
                        value = draftValue,
                        onValueChange = {
                            draftValue = it
                            dialogError = null
                        },
                        label = { Text("Fact to remember") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("memory_value_input")
                    )
                    OutlinedTextField(
                        value = draftCategory,
                        onValueChange = { draftCategory = it },
                        label = { Text("Category (e.g. study, personal, general)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("memory_category_input")
                    )
                    dialogError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = FocusCoral
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            val current = editingEntity
                            val result = if (current != null) {
                                container.memoryRepository.updateMemory(
                                    existingId = current.id,
                                    key = draftKey,
                                    value = draftValue,
                                    category = draftCategory,
                                    createdAt = current.createdAt,
                                    pinned = current.pinned
                                )
                            } else {
                                container.memoryRepository.remember(
                                    key = draftKey,
                                    value = draftValue,
                                    category = draftCategory
                                )
                            }
                            when (result) {
                                is MemorySaveResult.Saved -> {
                                    showEditorDialog = false
                                    feedbackBanner = if (isEditing) "Memory updated." else "Memory saved."
                                    isFeedbackError = false
                                }
                                is MemorySaveResult.Rejected -> {
                                    dialogError = result.message
                                }
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FocusEmerald,
                        contentColor = AmoledBlack
                    ),
                    modifier = Modifier.testTag("memory_dialog_save_button")
                ) {
                    Text("Save", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showEditorDialog = false },
                    modifier = Modifier.testTag("memory_dialog_cancel_button")
                ) {
                    Text("Cancel", color = OnAmoledMuted)
                }
            }
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = AmoledSurface,
            title = {
                Text("Clear all memories?", color = OnAmoled, fontWeight = FontWeight.Bold)
            },
            text = {
                Text(
                    "This permanently deletes all ${memories.size} saved facts and resets the active conversation buffer.",
                    color = OnAmoledMuted
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearConfirm = false
                        scope.launch {
                            container.memoryRepository.clearAll()
                            container.conversationBuffer.clear()
                            feedbackBanner = "Cleared all saved memories."
                            isFeedbackError = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FocusCoral,
                        contentColor = AmoledBlack
                    ),
                    modifier = Modifier.testTag("memory_clear_confirm_button")
                ) {
                    Text("Clear All", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("Cancel", color = OnAmoledMuted)
                }
            }
        )
    }
}

@Composable
private fun MemoryEntryCard(
    entity: MemoryEntity,
    onTogglePin: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val dateLabel = remember(entity.lastUsedAt) {
        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(entity.lastUsedAt))
    }

    AmoledCard(
        containerColor = AmoledSurface,
        borderColor = if (entity.pinned) FocusEmerald.copy(alpha = 0.45f) else AmoledOutlineSubtle,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("memory_item_${entity.id}")
    ) {
        Column(modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 6.dp, bottom = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = entity.key,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = OnAmoled,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (entity.pinned) FocusEmeraldDim else FocusCyan.copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = entity.category,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (entity.pinned) FocusEmerald else FocusCyan,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = entity.value,
                        style = MaterialTheme.typography.bodySmall,
                        color = OnAmoled
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Last used $dateLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = OnAmoledMuted
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onTogglePin,
                    modifier = Modifier.testTag("memory_pin_${entity.id}")
                ) {
                    Icon(
                        imageVector = if (entity.pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                        contentDescription = if (entity.pinned) "Unpin memory" else "Pin memory",
                        tint = if (entity.pinned) FocusEmerald else OnAmoledMuted,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier.testTag("memory_edit_${entity.id}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Edit,
                        contentDescription = "Edit memory",
                        tint = OnAmoledMuted,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("memory_delete_${entity.id}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = "Delete memory",
                        tint = FocusCoral,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}
