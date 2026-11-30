package com.adhdcompanion.focus.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.OndemandVideo
import androidx.compose.material.icons.filled.PlayDisabled
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.adhdcompanion.focus.di.AppContainer
import com.adhdcompanion.focus.model.ExamGoal
import com.adhdcompanion.focus.ui.components.AmoledCard
import com.adhdcompanion.focus.ui.components.SectionLabel
import com.adhdcompanion.focus.ui.theme.AmoledBlack
import com.adhdcompanion.focus.ui.theme.AmoledOutline
import com.adhdcompanion.focus.ui.theme.AmoledOutlineSubtle
import com.adhdcompanion.focus.ui.theme.AmoledSurface
import com.adhdcompanion.focus.ui.theme.AmoledSurfaceHigh
import com.adhdcompanion.focus.ui.theme.FocusAmber
import com.adhdcompanion.focus.ui.theme.FocusCoral
import com.adhdcompanion.focus.ui.theme.FocusCyan
import com.adhdcompanion.focus.ui.theme.FocusEmerald
import com.adhdcompanion.focus.ui.theme.FocusIndigo
import com.adhdcompanion.focus.ui.theme.OnAmoled
import com.adhdcompanion.focus.ui.theme.OnAmoledMuted
import com.adhdcompanion.focus.ui.theme.OnAmoledSubtle
import com.adhdcompanion.focus.ui.theme.TabularStatStyle
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudyPlanWizardScreen(
    container: AppContainer,
    onDone: () -> Unit
) {
    val prefs = container.prefs
    val scope = rememberCoroutineScope()

    var step by remember { mutableIntStateOf(0) }
    val presetTargets = remember { listOf("JEE", "NEET", "UPSC", "Coding / Tech", "Board Exams", "Custom") }
    val initialDream = remember { prefs.onboardingExamDream.orEmpty() }
    var selectedPreset by remember {
        mutableStateOf(
            when {
                initialDream.isBlank() -> "JEE"
                initialDream in presetTargets -> initialDream
                else -> "Custom"
            }
        )
    }
    var customExamName by remember {
        mutableStateOf(if (initialDream !in presetTargets) initialDream else "")
    }
    var dailyGoalHours by remember { mutableIntStateOf(prefs.onboardingDailyHours.coerceIn(1, 12)) }
    var screenTimeHours by remember { mutableIntStateOf(prefs.onboardingScreenTimeHours.coerceIn(1, 14)) }
    var distractionTag by remember { mutableStateOf("YouTube Rabbitholes") }
    var morningStartHour by remember { mutableIntStateOf(6) }
    var morningEndHour by remember { mutableIntStateOf(8) }
    var enableShortsBlocker by remember { mutableStateOf(true) }
    var enableYoutubeStudy by remember { mutableStateOf(true) }
    var isSaving by remember { mutableStateOf(false) }

    val resolvedExamTitle = if (selectedPreset == "Custom") {
        customExamName.trim().ifBlank { "My Focus Goal" }
    } else {
        selectedPreset
    }

    fun skipWizard() {
        prefs.hasCompletedStudyPlanWizard = true
        onDone()
    }

    BackHandler {
        if (step > 0) {
            step -= 1
        } else {
            skipWizard()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AmoledBlack)
            .padding(horizontal = 20.dp, vertical = 14.dp)
    ) {
        // Header + Progress
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            if (step > 0) {
                IconButton(onClick = { step -= 1 }, modifier = Modifier.testTag("wizard_back_button")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Previous step", tint = OnAmoled)
                }
            } else {
                Spacer(Modifier.width(48.dp))
            }

            Text(
                text = "Step ${step + 1} of 5",
                style = TabularStatStyle.copy(fontSize = 12.sp),
                color = OnAmoledMuted
            )

            TextButton(
                onClick = ::skipWizard,
                modifier = Modifier.testTag("wizard_skip_button")
            ) {
                Text("Skip", color = OnAmoledMuted)
            }
        }

        LinearProgressIndicator(
            progress = { (step + 1) / 5f },
            color = FocusEmerald,
            trackColor = AmoledSurfaceHigh,
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(999.dp))
        )

        Spacer(Modifier.height(20.dp))

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            when (step) {
                0 -> {
                    SectionLabel("Step 1 · Target & Daily Goal")
                    Text(
                        text = "What are you preparing for?",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = OnAmoled
                    )
                    Text(
                        text = "We tailor your Morning Study lock and daily goal around your exam.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = OnAmoledMuted
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        presetTargets.forEach { target ->
                            val selected = selectedPreset == target
                            FilterChip(
                                selected = selected,
                                onClick = { selectedPreset = target },
                                label = { Text(target) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FocusEmerald.copy(alpha = 0.22f),
                                    selectedLabelColor = FocusEmerald
                                ),
                                modifier = Modifier.testTag("wizard_exam_${target.lowercase().replace(" ", "_")}")
                            )
                        }
                    }

                    if (selectedPreset == "Custom") {
                        OutlinedTextField(
                            value = customExamName,
                            onValueChange = { customExamName = it },
                            label = { Text("Your custom goal or exam") },
                            placeholder = { Text("e.g. GATE CS, CFA Level 1") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("wizard_custom_exam_input")
                        )
                    }

                    Spacer(Modifier.height(4.dp))
                    SectionLabel("Daily Study Target")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(2, 4, 6, 8).forEach { hrs ->
                            val selected = dailyGoalHours == hrs
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (selected) FocusEmerald.copy(alpha = 0.16f) else AmoledSurface,
                                border = BorderStroke(0.75.dp, if (selected) FocusEmerald else AmoledOutlineSubtle),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable { dailyGoalHours = hrs }
                                    .testTag("wizard_goal_${hrs}h")
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 14.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "${hrs}h",
                                        style = TabularStatStyle.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold),
                                        color = if (selected) FocusEmerald else OnAmoled
                                    )
                                }
                            }
                        }
                    }
                }

                1 -> {
                    SectionLabel("Step 2 · Screen-Time Check")
                    Text(
                        text = "How much daily screen time pulls you away from studying?",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = OnAmoled
                    )

                    AmoledCard(containerColor = AmoledSurface, borderColor = AmoledOutlineSubtle) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = "$screenTimeHours hours / day",
                                style = TabularStatStyle.copy(fontSize = 30.sp, fontWeight = FontWeight.Bold),
                                color = FocusAmber
                            )
                            Text(
                                text = "Estimated non-study phone scrolling",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                            Spacer(Modifier.height(12.dp))
                            Slider(
                                value = screenTimeHours.toFloat(),
                                onValueChange = { screenTimeHours = it.roundToInt().coerceIn(1, 12) },
                                valueRange = 1f..12f,
                                colors = SliderDefaults.colors(
                                    thumbColor = FocusAmber,
                                    activeTrackColor = FocusAmber
                                ),
                                modifier = Modifier.testTag("wizard_screen_time_slider")
                            )
                        }
                    }

                    SectionLabel("Biggest Focus Leak")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            "YouTube Rabbitholes",
                            "Instagram Reels",
                            "Browser Feeds",
                            "Notifications & Chat"
                        ).forEach { item ->
                            FilterChip(
                                selected = distractionTag == item,
                                onClick = { distractionTag = item },
                                label = { Text(item) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FocusAmber.copy(alpha = 0.2f),
                                    selectedLabelColor = FocusAmber
                                )
                            )
                        }
                    }
                }

                2 -> {
                    SectionLabel("Step 3 · 30-Day Impact")
                    var revealActive by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) { revealActive = true }
                    val animProgress by animateFloatAsState(
                        targetValue = if (revealActive) 1f else 0f,
                        animationSpec = tween(durationMillis = 900),
                        label = "dot_matrix_reveal"
                    )

                    val daysLostPerYear = ((screenTimeHours * 365f) / 24f).roundToInt()
                    val thirtyDayReclaimedHours = dailyGoalHours * 30

                    Text(
                        text = "$daysLostPerYear days/year lost to $distractionTag",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = FocusCoral
                    )
                    Text(
                        text = "Reclaim $thirtyDayReclaimedHours hours in 30 days with structured blocks and Study Mode.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = OnAmoledMuted
                    )

                    // Dot-Matrix Impact Canvas
                    AmoledCard(containerColor = AmoledSurface, borderColor = AmoledOutlineSubtle) {
                        Column(Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("30-Day Reclaimed Focus Matrix", style = MaterialTheme.typography.labelLarge, color = OnAmoled)
                                Text(
                                    text = "$thirtyDayReclaimedHours hrs",
                                    style = TabularStatStyle.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold),
                                    color = FocusEmerald
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            Canvas(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(170.dp)
                            ) {
                                val cols = 10
                                val rows = 5
                                val totalDots = cols * rows
                                val litReclaimed = (totalDots * animProgress).roundToInt()
                                val costDotsCount = ((screenTimeHours / 12f) * totalDots).roundToInt().coerceIn(3, totalDots)
                                val cellW = size.width / cols
                                val cellH = size.height / rows
                                val radius = (minOf(cellW, cellH) * 0.28f)

                                for (r in 0 until rows) {
                                    for (c in 0 until cols) {
                                        val index = r * cols + c
                                        val cx = c * cellW + cellW / 2f
                                        val cy = r * cellH + cellH / 2f
                                        val dotColor = when {
                                            index < litReclaimed -> FocusEmerald
                                            index < costDotsCount -> FocusCoral.copy(alpha = 0.55f)
                                            else -> AmoledSurfaceHigh
                                        }
                                        drawCircle(
                                            color = dotColor,
                                            radius = radius,
                                            center = Offset(cx, cy)
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(8.dp).clip(CircleShape).background(FocusEmerald))
                                    Spacer(Modifier.width(6.dp))
                                    Text("$dailyGoalHours h/day = $thirtyDayReclaimedHours h / 30 days", style = MaterialTheme.typography.labelSmall, color = FocusEmerald)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(8.dp).clip(CircleShape).background(FocusCoral))
                                    Spacer(Modifier.width(6.dp))
                                    Text("$daysLostPerYear d/yr cost", style = MaterialTheme.typography.labelSmall, color = FocusCoral)
                                }
                            }
                        }
                    }
                }

                3 -> {
                    SectionLabel("Step 4 · Morning Study Schedule")
                    Text(
                        text = "Lock your prime morning focus window",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = OnAmoled
                    )

                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = AmoledSurface,
                        border = BorderStroke(1.dp, FocusEmerald.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    Brush.verticalGradient(
                                        listOf(FocusEmerald.copy(alpha = 0.14f), Color.Transparent)
                                    )
                                )
                                .padding(20.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    imageVector = Icons.Filled.WbSunny,
                                    contentDescription = null,
                                    tint = FocusAmber,
                                    modifier = Modifier.size(34.dp)
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "Morning Study set up!",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = OnAmoled,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "${formatHourLabel(morningStartHour)} – ${formatHourLabel(morningEndHour)}",
                                    style = TabularStatStyle.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                                    color = FocusEmerald
                                )
                                Spacer(Modifier.height(12.dp))
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    listOf(5 to 7, 6 to 8, 7 to 9, 8 to 10).forEach { (s, e) ->
                                        val selected = morningStartHour == s && morningEndHour == e
                                        FilterChip(
                                            selected = selected,
                                            onClick = {
                                                morningStartHour = s
                                                morningEndHour = e
                                            },
                                            label = { Text("${s}–${e}AM") }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    AmoledCard(containerColor = AmoledSurface, borderColor = AmoledOutlineSubtle) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                    Icon(Icons.Filled.PlayDisabled, contentDescription = null, tint = FocusCyan, modifier = Modifier.size(20.dp))
                                    Spacer(Modifier.width(10.dp))
                                    Column {
                                        Text("Block Shorts & Reels", style = MaterialTheme.typography.titleSmall, color = OnAmoled)
                                        Text("Stop infinite vertical feeds", style = MaterialTheme.typography.bodySmall, color = OnAmoledMuted)
                                    }
                                }
                                Switch(
                                    checked = enableShortsBlocker,
                                    onCheckedChange = { enableShortsBlocker = it },
                                    colors = SwitchDefaults.colors(checkedThumbColor = AmoledBlack, checkedTrackColor = FocusCyan)
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                    Icon(Icons.Filled.OndemandVideo, contentDescription = null, tint = FocusIndigo, modifier = Modifier.size(20.dp))
                                    Spacer(Modifier.width(10.dp))
                                    Column {
                                        Text("YouTube Study Mode", style = MaterialTheme.typography.titleSmall, color = OnAmoled)
                                        Text("Watch only study channels", style = MaterialTheme.typography.bodySmall, color = OnAmoledMuted)
                                    }
                                }
                                Switch(
                                    checked = enableYoutubeStudy,
                                    onCheckedChange = { enableYoutubeStudy = it },
                                    colors = SwitchDefaults.colors(checkedThumbColor = AmoledBlack, checkedTrackColor = FocusIndigo)
                                )
                            }
                        }
                    }
                }

                else -> {
                    SectionLabel("Step 5 · Plan Summary")
                    Text(
                        text = "Your Study Plan is Ready",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = OnAmoled
                    )
                    Text(
                        text = "Your goals and Morning Study guard are ready to lock in ${dailyGoalHours * 30} hours over the next 30 days.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = OnAmoledMuted
                    )

                    AmoledCard(
                        containerColor = AmoledSurface,
                        borderColor = FocusEmerald.copy(alpha = 0.45f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            SummaryLine(Icons.Filled.School, "Target", "$resolvedExamTitle · $dailyGoalHours hrs/day", FocusEmerald)
                            SummaryLine(Icons.Filled.WbSunny, "Morning Study Window", "${formatHourLabel(morningStartHour)} – ${formatHourLabel(morningEndHour)} daily", FocusAmber)
                            SummaryLine(
                                Icons.Filled.Shield,
                                "Active Content Guards",
                                listOfNotNull(
                                    if (enableShortsBlocker) "Shorts & Reels Blocker" else null,
                                    if (enableYoutubeStudy) "YouTube Study Mode" else null
                                ).ifEmpty { listOf("Configure anytime in Shield tab") }.joinToString(" · "),
                                FocusCyan
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        Button(
            onClick = {
                if (step < 4) {
                    step += 1
                } else if (!isSaving) {
                    isSaving = true
                    scope.launch {
                        val todayEpoch = LocalDate.now(ZoneId.systemDefault()).toEpochDay()
                        container.studyRepository.upsertExamGoal(
                            ExamGoal(
                                title = resolvedExamTitle,
                                targetDateEpoch = todayEpoch + 90L,
                                targetDailyMinutes = dailyGoalHours * 60
                            )
                        )
                        container.focusLockManager.ensureMorningStudySchedule(
                            startMinuteOfDay = morningStartHour * 60,
                            endMinuteOfDay = morningEndHour * 60
                        )
                        container.focusLockManager.setBlockShortsAndReels(enableShortsBlocker)
                        container.focusLockManager.setYoutubeStudyModeEnabled(enableYoutubeStudy)
                        prefs.onboardingExamDream = resolvedExamTitle
                        prefs.onboardingDailyHours = dailyGoalHours
                        prefs.onboardingScreenTimeHours = screenTimeHours
                        prefs.hasCompletedStudyPlanWizard = true
                        isSaving = false
                        onDone()
                    }
                }
            },
            enabled = !isSaving,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = FocusEmerald, contentColor = AmoledBlack),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag(if (step < 4) "wizard_next_button" else "wizard_finish_button")
        ) {
            Text(
                text = when {
                    isSaving -> "Saving Plan…"
                    step < 4 -> "Continue"
                    else -> "Start My Plan"
                },
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun SummaryLine(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    value: String,
    accent: Color
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column {
            Text(label, style = MaterialTheme.typography.labelSmall, color = OnAmoledMuted)
            Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = OnAmoled)
        }
    }
}

private fun formatHourLabel(hour24: Int): String {
    val h = hour24 % 24
    val amPm = if (h < 12) "AM" else "PM"
    val h12 = when {
        h == 0 -> 12
        h > 12 -> h - 12
        else -> h
    }
    return "$h12:00 $amPm"
}
