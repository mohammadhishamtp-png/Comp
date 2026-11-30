package com.adhdcompanion.focus.ui.screens

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.adhdcompanion.focus.alarm.TaskAlarmScheduler
import com.adhdcompanion.focus.di.AppContainer
import com.adhdcompanion.focus.model.BlockCategory
import com.adhdcompanion.focus.model.DayBlock
import com.adhdcompanion.focus.model.EnergyLevel
import com.adhdcompanion.focus.model.StudySubject
import com.adhdcompanion.focus.ui.components.AmoledCard
import com.adhdcompanion.focus.ui.components.SectionLabel
import com.adhdcompanion.focus.ui.components.SegmentedModeBar
import com.adhdcompanion.focus.ui.components.TenMinuteTimelineCard
import com.adhdcompanion.focus.ui.components.formatMinutesReadable
import com.adhdcompanion.focus.ui.theme.AmoledBlack
import com.adhdcompanion.focus.ui.theme.AmoledOutline
import com.adhdcompanion.focus.ui.theme.AmoledOutlineSubtle
import com.adhdcompanion.focus.ui.theme.AmoledSurface
import com.adhdcompanion.focus.ui.theme.AmoledSurfaceElevated
import com.adhdcompanion.focus.ui.theme.AmoledSurfaceHigh
import com.adhdcompanion.focus.ui.theme.FocusAmber
import com.adhdcompanion.focus.ui.theme.FocusCoral
import com.adhdcompanion.focus.ui.theme.FocusCyan
import com.adhdcompanion.focus.ui.theme.FocusEmerald
import com.adhdcompanion.focus.ui.theme.FocusEmeraldDim
import com.adhdcompanion.focus.ui.theme.OnAmoled
import com.adhdcompanion.focus.ui.theme.OnAmoledMuted
import com.adhdcompanion.focus.ui.theme.OnAmoledSubtle
import com.adhdcompanion.focus.ui.theme.TabularStatStyle
import com.adhdcompanion.focus.ui.viewmodel.PlannerViewModel
import com.adhdcompanion.focus.ui.viewmodel.ViewModelFactories
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Locale

@Composable
fun PlannerScreen(
    container: AppContainer,
    onStartFocusForSubject: (Long, String) -> Unit = { _, _ -> },
    onOpenStudyPlanWizard: () -> Unit = {}
) {
    val viewModel = viewModel<PlannerViewModel>(factory = ViewModelFactories.planner(container))
    val state by viewModel.uiState.collectAsState()
    val selectedDayEpoch by viewModel.selectedDayEpoch.collectAsState()
    val blocks by viewModel.todaysBlocks.collectAsState()
    val subjects by viewModel.subjects.collectAsState()
    val timelineCells by viewModel.timelineCells.collectAsState()
    val todaysSessions by viewModel.todaysSessions.collectAsState()
    val todos by viewModel.todaysTodos.collectAsState()
    val examGoals by viewModel.examGoals.collectAsState()

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val todayEpoch = remember { LocalDate.now(ZoneId.systemDefault()).toEpochDay() }
    val canScheduleExact = remember(container) {
        container.taskAlarmScheduler.canScheduleExactAlarms()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshCalendarState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val calendarPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshCalendarState()
    }

    var activeTab by remember { mutableIntStateOf(0) } // 0 = Timeline & Tasks, 1 = AI Schedules & Calendar
    var editingBlock by remember { mutableStateOf<DayBlock?>(null) }
    var showBlockDialog by remember { mutableStateOf(false) }
    var dialogBatchNonce by remember { mutableIntStateOf(0) }
    var suggestedStartMinute by remember { mutableIntStateOf(9 * 60) }
    var showTodoDialog by remember { mutableStateOf(false) }
    var showGoalDialog by remember { mutableStateOf(false) }
    var replaceExistingOnGenerate by remember { mutableStateOf(false) }

    val studiedMinutesToday = remember(todaysSessions) {
        todaysSessions.sumOf { it.durationSeconds } / 60
    }

    val nextSuggestedSlot = remember(blocks) {
        val lastEnd = blocks.maxOfOrNull { it.startMinuteOfDay + it.durationMinutes }
        if (lastEnd != null) {
            (lastEnd + 5).coerceIn(0, 23 * 60 + 45)
        } else {
            val cal = Calendar.getInstance()
            val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            (((nowMin + 4) / 5) * 5).coerceIn(0, 23 * 60 + 45)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AmoledBlack)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Plan & Timeline",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = OnAmoled
                )
                Text(
                    text = "Unlimited daily schedules, voice alarms & Google Calendar sync",
                    style = MaterialTheme.typography.bodySmall,
                    color = OnAmoledMuted
                )
            }
            OutlinedButton(
                onClick = onOpenStudyPlanWizard,
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(0.75.dp, FocusEmerald.copy(alpha = 0.5f)),
                modifier = Modifier.testTag("planner_study_plan_wizard_button")
            ) {
                Icon(Icons.Filled.AutoAwesome, contentDescription = null, tint = FocusEmerald, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text("Wizard", color = FocusEmerald, style = MaterialTheme.typography.labelMedium)
            }
        }

        Spacer(Modifier.height(12.dp))

        // Multi-day selector pills (Today .. +6 days)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val dayFormatter = remember { DateTimeFormatter.ofPattern("EEE d", Locale.getDefault()) }
            (0L..6L).forEach { offset ->
                val epoch = todayEpoch + offset
                val label = when (offset) {
                    0L -> "Today"
                    1L -> "Tomorrow"
                    else -> LocalDate.ofEpochDay(epoch).format(dayFormatter)
                }
                val selected = selectedDayEpoch == epoch
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (selected) FocusEmeraldDim else AmoledSurface,
                    border = BorderStroke(0.75.dp, if (selected) FocusEmerald else AmoledOutlineSubtle),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable { viewModel.selectDayEpoch(epoch) }
                        .testTag("planner_day_chip_$offset")
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        color = if (selected) FocusEmerald else OnAmoledMuted,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        SegmentedModeBar(
            options = listOf(
                "Timeline & Tasks",
                if (blocks.isNotEmpty()) "Schedules (${blocks.size})" else "AI Schedules & Cal"
            ),
            selectedIndex = activeTab,
            onSelect = { activeTab = it },
            testTagPrefix = "planner_tab"
        )

        Spacer(Modifier.height(16.dp))

        if (activeTab == 0) {
            // 1. Minimalist Exam D-Day Hero Bar
            val primaryGoal = examGoals.firstOrNull()
            AmoledCard(
                containerColor = AmoledSurface,
                borderColor = AmoledOutlineSubtle,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Filled.Flag, contentDescription = null, tint = FocusAmber, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(
                                    text = primaryGoal?.title ?: "Set Exam / Target Countdown",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = OnAmoled
                                )
                                if (primaryGoal != null) {
                                    val daysLeft = (primaryGoal.targetDateEpoch - todayEpoch).coerceAtLeast(0L)
                                    Text(
                                        text = "D-$daysLeft · Daily goal ${formatMinutesReadable(primaryGoal.targetDailyMinutes)}",
                                        style = TabularStatStyle.copy(fontSize = 12.sp),
                                        color = FocusAmber
                                    )
                                } else {
                                    Text("Track D-Day countdown & daily hours", style = MaterialTheme.typography.bodySmall, color = OnAmoledMuted)
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (primaryGoal != null && state.hasCalendarPermission) {
                                IconButton(
                                    onClick = { viewModel.syncExamGoalToGoogleCalendar(primaryGoal) },
                                    modifier = Modifier.testTag("sync_exam_goal_calendar_button")
                                ) {
                                    Icon(
                                        Icons.Filled.CalendarMonth,
                                        contentDescription = "Add Exam D-Day to Google Calendar",
                                        tint = FocusCyan,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            }
                            TextButton(
                                onClick = { showGoalDialog = true },
                                modifier = Modifier.testTag("edit_exam_goal_button")
                            ) {
                                Text(if (primaryGoal == null) "Set Goal" else "Update", color = FocusEmerald)
                            }
                        }
                    }
                    if (primaryGoal != null) {
                        Spacer(Modifier.height(10.dp))
                        val progress = (studiedMinutesToday.toFloat() / primaryGoal.targetDailyMinutes.coerceAtLeast(1)).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { progress },
                            color = FocusEmerald,
                            trackColor = AmoledSurfaceHigh,
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(3.dp))
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "${formatMinutesReadable(studiedMinutesToday)} / ${formatMinutesReadable(primaryGoal.targetDailyMinutes)}",
                            style = TabularStatStyle.copy(fontSize = 11.5.sp),
                            color = OnAmoledMuted
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // 2. YPT 10-Min Grid
            TenMinuteTimelineCard(cells = timelineCells)

            Spacer(Modifier.height(18.dp))

            // 3. Minimalist Subject To-Do Checklist
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                SectionLabel("Subject Checklist · ${todos.count { it.isCompleted }}/${todos.size}")
                TextButton(
                    onClick = { showTodoDialog = true },
                    modifier = Modifier.testTag("add_study_todo_button")
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(15.dp), tint = FocusEmerald)
                    Spacer(Modifier.width(4.dp))
                    Text("Add Task", color = FocusEmerald)
                }
            }

            if (todos.isEmpty()) {
                AmoledCard(containerColor = AmoledSurface, borderColor = AmoledOutlineSubtle) {
                    Text(
                        "Add problem sets or chapters per subject for this day, then tap Play to jump right into focus.",
                        style = MaterialTheme.typography.bodySmall,
                        color = OnAmoledMuted,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            } else {
                AmoledCard(containerColor = AmoledSurface, borderColor = AmoledOutlineSubtle) {
                    todos.forEachIndexed { idx, todo ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = { viewModel.toggleTodo(todo) }) {
                                Icon(
                                    if (todo.isCompleted) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                                    contentDescription = "Toggle task",
                                    tint = if (todo.isCompleted) FocusEmerald else OnAmoledSubtle
                                )
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = todo.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (todo.isCompleted) OnAmoledMuted else OnAmoled,
                                    textDecoration = if (todo.isCompleted) TextDecoration.LineThrough else null
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier.size(7.dp).clip(CircleShape).background(Color(todo.subjectColorHex))
                                    )
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        text = "${todo.subjectName} · ${todo.estimatedMinutes}m",
                                        style = TabularStatStyle.copy(fontSize = 11.sp),
                                        color = OnAmoledMuted
                                    )
                                }
                            }
                            IconButton(onClick = { onStartFocusForSubject(todo.subjectId, todo.subjectName) }) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = "Focus on ${todo.subjectName}", tint = FocusEmerald)
                            }
                            IconButton(onClick = { viewModel.deleteTodo(todo) }) {
                                Icon(Icons.Filled.Close, contentDescription = "Delete task", tint = OnAmoledSubtle)
                            }
                        }
                        if (idx < todos.lastIndex) {
                            HorizontalDivider(thickness = 0.75.dp, color = AmoledOutlineSubtle)
                        }
                    }
                }
            }
        } else {
            // TAB 1: GOOGLE CALENDAR + AI DAY SCHEDULER + UNLIMITED VOICE ALARMS
            if (!canScheduleExact) {
                AmoledCard(
                    containerColor = AmoledSurfaceElevated,
                    borderColor = FocusAmber.copy(alpha = 0.5f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "Allow exact alarms so every schedule announces on time.",
                            style = MaterialTheme.typography.bodySmall,
                            color = OnAmoled,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { context.startActivity(TaskAlarmScheduler.requestExactAlarmPermissionIntent(context)) },
                            modifier = Modifier.testTag("grant_exact_alarm_button")
                        ) { Text("Allow", color = FocusAmber) }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            // Google Calendar Two-Way Sync Card
            GoogleCalendarSyncCard(
                hasPermission = state.hasCalendarPermission,
                calendars = state.calendars,
                selectedCalendar = state.selectedCalendar,
                events = state.calendarEvents,
                blocksCount = blocks.size,
                isSyncing = state.isSyncingCalendar,
                autoSync = state.autoSyncCalendar,
                onRequestPermission = {
                    calendarPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.READ_CALENDAR,
                            Manifest.permission.WRITE_CALENDAR
                        )
                    )
                },
                onSelectCalendar = viewModel::selectCalendar,
                onToggleAutoSync = viewModel::setAutoSyncCalendar,
                onImportEvents = viewModel::importCalendarEventsForSelectedDay,
                onSyncAllBlocks = viewModel::syncSelectedDayToGoogleCalendar,
                onImportSingleEvent = viewModel::importSingleCalendarEvent,
                onOpenCalendarApp = {
                    runCatching {
                        context.startActivity(container.googleCalendarSyncManager.buildOpenCalendarIntent(selectedDayEpoch))
                    }
                }
            )

            Spacer(Modifier.height(14.dp))

            AmoledCard(containerColor = AmoledSurface, borderColor = AmoledOutlineSubtle) {
                Column(Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SectionLabel("AI Day Architect · Unlimited Schedules")
                        if (blocks.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = if (replaceExistingOnGenerate) FocusAmber.copy(alpha = 0.16f) else FocusEmeraldDim,
                                border = BorderStroke(
                                    0.75.dp,
                                    if (replaceExistingOnGenerate) FocusAmber else FocusEmerald.copy(alpha = 0.5f)
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .clickable { replaceExistingOnGenerate = !replaceExistingOnGenerate }
                                    .testTag("planner_append_replace_toggle")
                            ) {
                                Text(
                                    text = if (replaceExistingOnGenerate) "Mode: Replace Day" else "Mode: Append",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (replaceExistingOnGenerate) FocusAmber else FocusEmerald,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = state.availableHours,
                        onValueChange = viewModel::updateHours,
                        label = { Text("Available hours") },
                        placeholder = { Text("e.g. 6am-10pm or full day") },
                        modifier = Modifier.fillMaxWidth().testTag("planner_hours_input")
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("Energy level", style = MaterialTheme.typography.labelLarge, color = OnAmoled)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EnergyLevel.entries.forEach { level ->
                            AssistChip(
                                onClick = { viewModel.updateEnergy(level) },
                                label = { Text(level.name.lowercase().replaceFirstChar { it.uppercase() }) },
                                colors = if (state.energyLevel == level) {
                                    AssistChipDefaults.assistChipColors(
                                        containerColor = FocusEmerald,
                                        labelColor = AmoledBlack
                                    )
                                } else AssistChipDefaults.assistChipColors()
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = state.goalsAndBlocks,
                        onValueChange = viewModel::updateGoals,
                        label = { Text("All schedules / required blocks (no limit)") },
                        placeholder = { Text("List as many schedules as you want — 5, 10, 15+ blocks") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth().testTag("planner_goals_input")
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = { viewModel.generatePlan(replaceExisting = replaceExistingOnGenerate) },
                            enabled = !state.isGenerating,
                            colors = ButtonDefaults.buttonColors(containerColor = FocusEmerald, contentColor = AmoledBlack),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).testTag("generate_plan_button")
                        ) {
                            if (state.isGenerating) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = AmoledBlack)
                                Spacer(Modifier.width(6.dp))
                            } else {
                                Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                text = when {
                                    state.isGenerating -> "Building…"
                                    blocks.isNotEmpty() && !replaceExistingOnGenerate -> "Append AI"
                                    else -> "Generate"
                                },
                                fontWeight = FontWeight.Bold
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                editingBlock = null
                                suggestedStartMinute = nextSuggestedSlot
                                dialogBatchNonce += 1
                                showBlockDialog = true
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.testTag("add_block_button")
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Add Schedule", color = OnAmoled)
                        }
                    }
                }
            }

            state.statusMessage?.let {
                Spacer(Modifier.height(10.dp))
                Text(it, color = FocusEmerald, style = MaterialTheme.typography.bodySmall)
            }
            state.errorMessage?.let {
                Spacer(Modifier.height(10.dp))
                Text(it, color = FocusCoral, style = MaterialTheme.typography.bodySmall)
            }

            if (blocks.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SectionLabel("Scheduled Blocks (${blocks.size})")
                    TextButton(
                        onClick = {
                            editingBlock = null
                            suggestedStartMinute = nextSuggestedSlot
                            dialogBatchNonce += 1
                            showBlockDialog = true
                        }
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(15.dp), tint = FocusEmerald)
                        Spacer(Modifier.width(4.dp))
                        Text("Add More", color = FocusEmerald)
                    }
                }
                Spacer(Modifier.height(8.dp))
                blocks.sortedBy { it.startMinuteOfDay }.forEach { block ->
                    BlockRow(
                        block = block,
                        onToggle = { viewModel.toggleCompleted(block) },
                        onEdit = {
                            editingBlock = block
                            suggestedStartMinute = block.startMinuteOfDay
                            dialogBatchNonce += 1
                            showBlockDialog = true
                        },
                        onAddToCalendar = {
                            runCatching {
                                context.startActivity(
                                    container.googleCalendarSyncManager.buildQuickAddIntent(block, selectedDayEpoch)
                                )
                            }
                        },
                        onDelete = { viewModel.deleteBlock(block) }
                    )
                    Spacer(Modifier.height(8.dp))
                }
            }
        }

        Spacer(Modifier.height(28.dp))
    }

    if (showTodoDialog) {
        AddStudyTodoDialog(
            subjects = subjects,
            onDismiss = { showTodoDialog = false },
            onSave = { subject, title, estMinutes ->
                viewModel.addTodo(subject, title, estMinutes)
                showTodoDialog = false
            }
        )
    }

    if (showGoalDialog) {
        ExamGoalEditorDialog(
            onDismiss = { showGoalDialog = false },
            onSave = { title, targetEpoch, targetDailyMin ->
                viewModel.saveExamGoal(title, targetEpoch, targetDailyMin)
                showGoalDialog = false
            }
        )
    }

    if (showBlockDialog) {
        androidx.compose.runtime.key(dialogBatchNonce) {
            BlockEditorDialog(
                initial = editingBlock,
                defaultStartMinute = editingBlock?.startMinuteOfDay ?: suggestedStartMinute,
                onDismiss = { showBlockDialog = false },
                onSave = { title, why, microStep, startMin, durationMin, category, isBuffer, addAnother ->
                    viewModel.saveBlock(
                        existing = editingBlock,
                        title = title,
                        why = why,
                        microStep = microStep,
                        startMinuteOfDay = startMin,
                        durationMinutes = durationMin,
                        category = category,
                        isDecompressionBuffer = isBuffer
                    )
                    if (addAnother && editingBlock == null) {
                        suggestedStartMinute = (startMin + durationMin + 5).coerceIn(0, 23 * 60 + 45)
                        dialogBatchNonce += 1
                    } else {
                        showBlockDialog = false
                    }
                }
            )
        }
    }
}

@Composable
private fun GoogleCalendarSyncCard(
    hasPermission: Boolean,
    calendars: List<com.adhdcompanion.focus.data.calendar.CalendarAccountInfo>,
    selectedCalendar: com.adhdcompanion.focus.data.calendar.CalendarAccountInfo?,
    events: List<com.adhdcompanion.focus.data.calendar.CalendarEventItem>,
    blocksCount: Int,
    isSyncing: Boolean,
    autoSync: Boolean,
    onRequestPermission: () -> Unit,
    onSelectCalendar: (com.adhdcompanion.focus.data.calendar.CalendarAccountInfo) -> Unit,
    onToggleAutoSync: (Boolean) -> Unit,
    onImportEvents: () -> Unit,
    onSyncAllBlocks: () -> Unit,
    onImportSingleEvent: (com.adhdcompanion.focus.data.calendar.CalendarEventItem) -> Unit,
    onOpenCalendarApp: () -> Unit
) {
    AmoledCard(
        containerColor = AmoledSurface,
        borderColor = if (hasPermission) FocusCyan.copy(alpha = 0.4f) else AmoledOutlineSubtle,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Filled.CalendarMonth, contentDescription = null, tint = FocusCyan, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text(
                            text = "Google Calendar Sync",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = OnAmoled
                        )
                        Text(
                            text = if (hasPermission) {
                                selectedCalendar?.let { "${it.displayName} (${it.accountName})" }
                                    ?: "Connected to device Calendar"
                            } else {
                                "Import events & sync all schedules two-way"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = OnAmoledMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                IconButton(onClick = onOpenCalendarApp, modifier = Modifier.testTag("open_google_calendar_button")) {
                    Icon(Icons.Filled.OpenInNew, contentDescription = "Open Calendar app", tint = FocusCyan, modifier = Modifier.size(18.dp))
                }
            }

            if (!hasPermission) {
                Button(
                    onClick = onRequestPermission,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = FocusCyan, contentColor = AmoledBlack),
                    modifier = Modifier.fillMaxWidth().testTag("connect_google_calendar_button")
                ) {
                    Icon(Icons.Filled.CalendarMonth, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Connect Google Calendar", fontWeight = FontWeight.Bold)
                }
            } else {
                if (calendars.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        calendars.forEach { cal ->
                            val isSelected = cal.calendarId == selectedCalendar?.calendarId
                            FilterChip(
                                selected = isSelected,
                                onClick = { onSelectCalendar(cal) },
                                label = {
                                    Text(
                                        text = if (cal.isGoogleAccount) cal.accountName.ifBlank { cal.displayName } else cal.displayName,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FocusCyan.copy(alpha = 0.2f),
                                    selectedLabelColor = FocusCyan
                                )
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Auto-sync new schedules to Calendar", style = MaterialTheme.typography.bodySmall, color = OnAmoled)
                    Switch(
                        checked = autoSync,
                        onCheckedChange = onToggleAutoSync,
                        colors = SwitchDefaults.colors(checkedThumbColor = AmoledBlack, checkedTrackColor = FocusCyan),
                        modifier = Modifier.testTag("calendar_auto_sync_switch")
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onImportEvents,
                        enabled = !isSyncing,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.75.dp, FocusCyan.copy(alpha = 0.5f)),
                        modifier = Modifier.weight(1f).testTag("calendar_import_button")
                    ) {
                        Icon(Icons.Filled.CloudDownload, contentDescription = null, tint = FocusCyan, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Import", color = FocusCyan, style = MaterialTheme.typography.labelMedium)
                    }
                    Button(
                        onClick = onSyncAllBlocks,
                        enabled = !isSyncing && blocksCount > 0,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = FocusCyan, contentColor = AmoledBlack),
                        modifier = Modifier.weight(1f).testTag("calendar_push_all_button")
                    ) {
                        Icon(Icons.Filled.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Sync All ($blocksCount)", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                    }
                }

                if (events.isNotEmpty()) {
                    HorizontalDivider(thickness = 0.75.dp, color = AmoledOutlineSubtle)
                    Text(
                        text = "Events on Calendar (${events.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = FocusCyan
                    )
                    val zone = remember { ZoneId.systemDefault() }
                    val timeFmt = remember { DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault()) }
                    events.take(8).forEach { ev ->
                        val startStr = if (ev.allDay) {
                            "All day"
                        } else {
                            LocalDateTime.ofInstant(Instant.ofEpochMilli(ev.startMillis), zone).format(timeFmt)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Icon(Icons.Filled.Event, contentDescription = null, tint = FocusCyan, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(6.dp))
                                Column {
                                    Text(ev.title, style = MaterialTheme.typography.bodySmall, color = OnAmoled, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(startStr, style = TabularStatStyle.copy(fontSize = 11.sp), color = OnAmoledMuted)
                                }
                            }
                            TextButton(onClick = { onImportSingleEvent(ev) }) {
                                Text("+ Schedule", color = FocusEmerald, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddStudyTodoDialog(
    subjects: List<StudySubject>,
    onDismiss: () -> Unit,
    onSave: (StudySubject?, String, Int) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var selectedSubject by remember { mutableStateOf(subjects.firstOrNull()) }
    var estMinutes by remember { mutableIntStateOf(30) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AmoledSurfaceElevated,
        title = { Text("Add Subject Task", color = OnAmoled) },
        text = {
            Column {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Task (e.g. 25 Electrostatics problems)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Text("Subject", style = MaterialTheme.typography.labelLarge, color = OnAmoled)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    subjects.forEach { sub ->
                        FilterChip(
                            selected = selectedSubject?.id == sub.id,
                            onClick = { selectedSubject = sub },
                            label = { Text(sub.name) }
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("Estimated time", style = MaterialTheme.typography.labelLarge, color = OnAmoled)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(15, 30, 45, 60, 90).forEach { mins ->
                        FilterChip(
                            selected = estMinutes == mins,
                            onClick = { estMinutes = mins },
                            label = { Text("${mins}m") }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(selectedSubject, title, estMinutes) }, enabled = title.isNotBlank()) { Text("Add") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExamGoalEditorDialog(
    onDismiss: () -> Unit,
    onSave: (String, Long, Int) -> Unit
) {
    var title by remember { mutableStateOf("Exam Target") }
    var daysOut by remember { mutableIntStateOf(45) }
    var dailyHours by remember { mutableIntStateOf(4) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AmoledSurfaceElevated,
        title = { Text("Exam Countdown Goal", color = OnAmoled) },
        text = {
            Column {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Exam / Milestone name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Text("Days until exam", style = MaterialTheme.typography.labelLarge, color = OnAmoled)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(14, 30, 45, 60, 90, 180).forEach { d ->
                        FilterChip(selected = daysOut == d, onClick = { daysOut = d }, label = { Text("${d}d") })
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("Daily target hours", style = MaterialTheme.typography.labelLarge, color = OnAmoled)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(2, 3, 4, 6, 8).forEach { h ->
                        FilterChip(selected = dailyHours == h, onClick = { dailyHours = h }, label = { Text("${h}h") })
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val todayEpoch = LocalDate.now(ZoneId.systemDefault()).toEpochDay()
                    onSave(title, todayEpoch + daysOut.toLong(), dailyHours * 60)
                },
                enabled = title.isNotBlank()
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun BlockRow(
    block: DayBlock,
    onToggle: () -> Unit,
    onEdit: () -> Unit,
    onAddToCalendar: () -> Unit,
    onDelete: () -> Unit
) {
    AmoledCard(
        containerColor = AmoledSurface,
        borderColor = if (block.isDecompressionBuffer) FocusAmber.copy(alpha = 0.4f) else AmoledOutlineSubtle,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onToggle) {
                Icon(
                    if (block.isCompleted) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                    contentDescription = "Toggle complete",
                    tint = if (block.isCompleted) FocusEmerald else OnAmoledSubtle
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    "${formatMinutes(block.startMinuteOfDay)} (${block.durationMinutes}m) · ${block.title}",
                    style = MaterialTheme.typography.titleSmall,
                    color = OnAmoled,
                    textDecoration = if (block.isCompleted) TextDecoration.LineThrough else null
                )
                if (block.why.isNotBlank()) {
                    Text(block.why, style = MaterialTheme.typography.bodySmall, color = OnAmoledMuted)
                }
                if (block.microStep.isNotBlank()) {
                    Text("Step: ${block.microStep}", style = MaterialTheme.typography.labelSmall, color = FocusEmerald)
                }
            }
            IconButton(onClick = onAddToCalendar) {
                Icon(Icons.Filled.CalendarMonth, contentDescription = "Send to Google Calendar", tint = FocusCyan, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onEdit) {
                Icon(Icons.Filled.Edit, contentDescription = "Edit block", tint = OnAmoledMuted)
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Close, contentDescription = "Remove block", tint = OnAmoledSubtle)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun BlockEditorDialog(
    initial: DayBlock?,
    defaultStartMinute: Int,
    onDismiss: () -> Unit,
    onSave: (
        title: String,
        why: String,
        microStep: String,
        startMinuteOfDay: Int,
        durationMinutes: Int,
        category: BlockCategory,
        isBuffer: Boolean,
        addAnother: Boolean
    ) -> Unit
) {
    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var why by remember { mutableStateOf(initial?.why.orEmpty()) }
    var microStep by remember { mutableStateOf(initial?.microStep.orEmpty()) }
    var durationMinutes by remember { mutableIntStateOf(initial?.durationMinutes ?: 45) }
    var category by remember { mutableStateOf(initial?.category ?: BlockCategory.STUDY) }
    var isBuffer by remember { mutableStateOf(initial?.isDecompressionBuffer ?: false) }

    val timeState = rememberTimePickerState(
        initialHour = (defaultStartMinute / 60).coerceIn(0, 23),
        initialMinute = (defaultStartMinute % 60).coerceIn(0, 59),
        is24Hour = false
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AmoledSurfaceElevated,
        title = { Text(if (initial == null) "Add Schedule" else "Edit Schedule", color = OnAmoled) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Schedule title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("block_editor_title_input")
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = why,
                    onValueChange = { why = it },
                    label = { Text("Why it matters (optional)") },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = microStep,
                    onValueChange = { microStep = it },
                    label = { Text("Tiny first step") },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Text("Start time", style = MaterialTheme.typography.labelLarge, color = OnAmoled)
                Spacer(Modifier.height(4.dp))
                TimeInput(state = timeState)
                Spacer(Modifier.height(8.dp))
                Text("Duration", style = MaterialTheme.typography.labelLarge, color = OnAmoled)
                Spacer(Modifier.height(4.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(10, 15, 25, 45, 60, 90, 120).forEach { mins ->
                        FilterChip(selected = durationMinutes == mins, onClick = { durationMinutes = mins }, label = { Text("${mins}m") })
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("Category", style = MaterialTheme.typography.labelLarge, color = OnAmoled)
                Spacer(Modifier.height(4.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BlockCategory.entries.forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = {
                                category = cat
                                isBuffer = (cat == BlockCategory.BUFFER)
                            },
                            label = { Text(cat.name.lowercase().replaceFirstChar { it.uppercase() }) }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Decompression buffer", style = MaterialTheme.typography.bodyMedium, color = OnAmoled)
                    Switch(checked = isBuffer, onCheckedChange = { isBuffer = it })
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (initial == null) {
                    OutlinedButton(
                        onClick = {
                            val startMin = timeState.hour * 60 + timeState.minute
                            onSave(title, why, microStep, startMin, durationMinutes, category, isBuffer, true)
                        },
                        enabled = title.isNotBlank(),
                        border = BorderStroke(0.75.dp, AmoledOutline),
                        modifier = Modifier.testTag("block_editor_save_next_button")
                    ) { Text("+ Another", color = FocusEmerald) }
                }
                Button(
                    onClick = {
                        val startMin = timeState.hour * 60 + timeState.minute
                        onSave(title, why, microStep, startMin, durationMinutes, category, isBuffer, false)
                    },
                    enabled = title.isNotBlank(),
                    modifier = Modifier.testTag("block_editor_save_button")
                ) { Text("Save") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

private fun formatMinutes(minuteOfDay: Int): String {
    val hour24 = minuteOfDay / 60
    val minute = minuteOfDay % 60
    val amPm = if (hour24 < 12) "AM" else "PM"
    val hour12 = when {
        hour24 == 0 -> 12
        hour24 > 12 -> hour24 - 12
        else -> hour24
    }
    return "%d:%02d %s".format(Locale.getDefault(), hour12, minute, amPm)
}
