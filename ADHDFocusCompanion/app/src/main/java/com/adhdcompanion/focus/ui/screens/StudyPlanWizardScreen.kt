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
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.OndemandVideo
import androidx.compose.material.icons.filled.PlayDisabled
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.adhdcompanion.focus.blocker.FocusBlockerAccessibilityService
import com.adhdcompanion.focus.di.AppContainer
import com.adhdcompanion.focus.model.ExamCategoryCatalog
import com.adhdcompanion.focus.model.ExamGoal
import com.adhdcompanion.focus.ui.components.AmoledCard
import com.adhdcompanion.focus.ui.components.BackgroundAutostartDiagramCard
import com.adhdcompanion.focus.ui.components.DreamMountainParticleCanvas
import com.adhdcompanion.focus.ui.components.ExamCategoryPickerSheet
import com.adhdcompanion.focus.ui.components.FocusMascotSpeechHeader
import com.adhdcompanion.focus.ui.components.ReclaimedHourglassParticleCanvas
import com.adhdcompanion.focus.ui.components.SectionLabel
import com.adhdcompanion.focus.ui.components.UsageAccessRiskDiagramCard
import com.adhdcompanion.focus.ui.theme.AmoledBlack
import com.adhdcompanion.focus.ui.theme.AmoledOutline
import com.adhdcompanion.focus.ui.theme.AmoledOutlineSubtle
import com.adhdcompanion.focus.ui.theme.AmoledSurface
import com.adhdcompanion.focus.ui.theme.AmoledSurfaceHigh
import com.adhdcompanion.focus.ui.theme.FocusAmber
import com.adhdcompanion.focus.ui.theme.FocusCoral
import com.adhdcompanion.focus.ui.theme.FocusCyan
import com.adhdcompanion.focus.ui.theme.FocusEmerald
import com.adhdcompanion.focus.ui.theme.FocusEmeraldDim
import com.adhdcompanion.focus.ui.theme.FocusIndigo
import com.adhdcompanion.focus.ui.theme.OnAmoled
import com.adhdcompanion.focus.ui.theme.OnAmoledMuted
import com.adhdcompanion.focus.ui.theme.OnAmoledSubtle
import com.adhdcompanion.focus.ui.theme.TabularStatStyle
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

private const val TOTAL_WIZARD_STEPS = 10

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudyPlanWizardScreen(
    container: AppContainer,
    onDone: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val prefs = container.prefs
    val scope = rememberCoroutineScope()

    var step by remember { mutableIntStateOf(0) }
    var showCategorySheet by remember { mutableStateOf(false) }

    // Step 0: Exam track + search + YPT category
    var examSearchQuery by remember { mutableStateOf("") }
    var selectedCategoryId by remember { mutableStateOf(prefs.studyCategoryId) }
    var selectedExamLabel by remember {
        mutableStateOf(
            prefs.studyCategoryLabel
                ?: prefs.onboardingExamDream?.takeIf { it.isNotBlank() }
                ?: "IIT JEE"
        )
    }
    var customExamName by remember { mutableStateOf("") }

    // Step 1: Study frequency
    var studyFrequency by remember {
        mutableStateOf(prefs.onboardingStudyFrequency ?: "Only when I'm motivated")
    }

    // Step 2: Phone problems & distraction leak
    var selectedProblems by remember {
        mutableStateOf(setOf("I open YouTube/Reels for 5 min and lose 2 hours", "My brain freezes before starting hard topics"))
    }
    var distractionTag by remember { mutableStateOf("YouTube Shorts & Reels") }

    // Step 3: Dream & daily screen time
    var lifeDream by remember {
        mutableStateOf(prefs.onboardingLifeDream ?: "Top rank & stress-free mastery")
    }
    var screenTimeHours by remember { mutableIntStateOf(prefs.onboardingScreenTimeHours.coerceIn(1, 14)) }

    // Step 6: Daily focus goal
    var dailyGoalHours by remember { mutableIntStateOf(prefs.onboardingDailyHours.coerceIn(1, 12)) }

    // Step 7: Morning Study window & content guards
    var morningStartHour by remember { mutableIntStateOf(6) }
    var morningEndHour by remember { mutableIntStateOf(8) }
    var enableShortsBlocker by remember { mutableStateOf(true) }
    var enableYoutubeStudy by remember { mutableStateOf(true) }

    // Step 8: Permission status polling on resume
    var hasAccessibility by remember {
        mutableStateOf(FocusBlockerAccessibilityService.isServiceEnabled(context))
    }
    var hasUsageAccess by remember {
        mutableStateOf(FocusBlockerAccessibilityService.hasUsageStatsPermission(context))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAccessibility = FocusBlockerAccessibilityService.isServiceEnabled(context)
                hasUsageAccess = FocusBlockerAccessibilityService.hasUsageStatsPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var isSaving by remember { mutableStateOf(false) }

    val resolvedExamTitle = customExamName.trim().ifBlank { selectedExamLabel.ifBlank { "My Focus Goal" } }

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
        // Header + Progress Bar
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
                text = "Step ${step + 1} of $TOTAL_WIZARD_STEPS",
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
            progress = { (step + 1).toFloat() / TOTAL_WIZARD_STEPS.toFloat() },
            color = FocusEmerald,
            trackColor = AmoledSurfaceHigh,
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(999.dp))
        )

        Spacer(Modifier.height(18.dp))

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            when (step) {
                0 -> {
                    FocusMascotSpeechHeader("Which exam or study track are you preparing for?")

                    OutlinedButton(
                        onClick = { showCategorySheet = true },
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(0.75.dp, FocusEmerald.copy(alpha = 0.55f)),
                        modifier = Modifier.fillMaxWidth().testTag("wizard_open_category_sheet_button")
                    ) {
                        Icon(Icons.Filled.Category, contentDescription = null, tint = FocusEmerald, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Browse All YPT Categories (${selectedCategoryId?.let { ExamCategoryCatalog.findById(it)?.groupTitle } ?: "School · Entrance · Uni · Govt"})",
                            color = FocusEmerald,
                            style = MaterialTheme.typography.labelLarge
                        )
                    }

                    OutlinedTextField(
                        value = examSearchQuery,
                        onValueChange = { examSearchQuery = it },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = OnAmoledMuted) },
                        placeholder = { Text("Search JEE, NEET, UPSC, SSC, Coding, School...") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().testTag("wizard_exam_search_input")
                    )

                    val filteredExams = remember(examSearchQuery) {
                        val q = examSearchQuery.trim().lowercase()
                        val list = if (q.isBlank()) {
                            ExamCategoryCatalog.allOptions.take(10)
                        } else {
                            ExamCategoryCatalog.allOptions.filter {
                                it.label.lowercase().contains(q) || it.shortLabel.lowercase().contains(q)
                            }
                        }
                        list
                    }

                    filteredExams.forEach { opt ->
                        val isSelected = selectedCategoryId == opt.id ||
                            (selectedCategoryId == null && selectedExamLabel.equals(opt.shortLabel, ignoreCase = true))
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (isSelected) FocusEmeraldDim else AmoledSurface,
                            border = BorderStroke(if (isSelected) 1.25.dp else 0.75.dp, if (isSelected) FocusEmerald else AmoledOutlineSubtle),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    selectedCategoryId = opt.id
                                    selectedExamLabel = opt.shortLabel
                                    customExamName = ""
                                }
                                .testTag("wizard_exam_${opt.id}")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(opt.label, style = MaterialTheme.typography.titleSmall, color = OnAmoled)
                                    if (opt.competitionHint.isNotBlank()) {
                                        Text(opt.competitionHint, style = MaterialTheme.typography.bodySmall, color = OnAmoledMuted)
                                    }
                                }
                                Icon(
                                    imageVector = if (isSelected) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                                    contentDescription = null,
                                    tint = if (isSelected) FocusEmerald else OnAmoledSubtle
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = customExamName,
                        onValueChange = { customExamName = it },
                        label = { Text("Or enter custom exam / goal") },
                        placeholder = { Text("e.g. Semester Finals, CFA Level 1") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().testTag("wizard_custom_exam_input")
                    )
                }

                1 -> {
                    FocusMascotSpeechHeader("How often do you study consistently right now?")

                    listOf(
                        "Rarely",
                        "Sometimes",
                        "Only when I'm motivated",
                        "I don't study",
                        "During exam time",
                        "Daily with a fixed schedule"
                    ).forEach { freq ->
                        val isSelected = studyFrequency == freq
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (isSelected) FocusEmeraldDim else AmoledSurface,
                            border = BorderStroke(if (isSelected) 1.25.dp else 0.75.dp, if (isSelected) FocusEmerald else AmoledOutlineSubtle),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { studyFrequency = freq }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(freq, style = MaterialTheme.typography.titleSmall, color = OnAmoled)
                                Icon(
                                    imageVector = if (isSelected) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                                    contentDescription = null,
                                    tint = if (isSelected) FocusEmerald else OnAmoledSubtle
                                )
                            }
                        }
                    }
                }

                2 -> {
                    FocusMascotSpeechHeader("What phone habits pull you away from $resolvedExamTitle?")

                    val problemOptions = listOf(
                        "I open YouTube/Reels for 5 min and lose 2 hours",
                        "My brain freezes before starting hard topics",
                        "Notifications hijack my study flow",
                        "I keep switching tabs or checking social feeds",
                        "Late-night scrolling ruins my next morning"
                    )
                    problemOptions.forEach { item ->
                        val checked = item in selectedProblems
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (checked) FocusAmber.copy(alpha = 0.14f) else AmoledSurface,
                            border = BorderStroke(0.75.dp, if (checked) FocusAmber else AmoledOutlineSubtle),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    selectedProblems = if (checked) selectedProblems - item else selectedProblems + item
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(20.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (checked) FocusAmber else AmoledSurfaceHigh),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (checked) {
                                        Icon(Icons.Filled.Check, contentDescription = null, tint = AmoledBlack, modifier = Modifier.size(14.dp))
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                                Text(item, style = MaterialTheme.typography.bodyMedium, color = OnAmoled)
                            }
                        }
                    }

                    SectionLabel("Biggest Focus Leak")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            "YouTube Shorts & Reels",
                            "Instagram / Social",
                            "Random Browsing",
                            "Notifications & Chat"
                        ).forEach { leak ->
                            FilterChip(
                                selected = distractionTag == leak,
                                onClick = { distractionTag = leak },
                                label = { Text(leak) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FocusAmber.copy(alpha = 0.2f),
                                    selectedLabelColor = FocusAmber
                                )
                            )
                        }
                    }
                }

                3 -> {
                    FocusMascotSpeechHeader("What are you climbing toward, and how much screen time drains each day?")

                    OutlinedTextField(
                        value = lifeDream,
                        onValueChange = { lifeDream = it },
                        label = { Text("Your dream outcome / milestone") },
                        placeholder = { Text("e.g. Crack top rank, build confidence, finish syllabus") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().testTag("wizard_dream_input")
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
                                text = "Daily non-study phone screen time",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                            Spacer(Modifier.height(10.dp))
                            Slider(
                                value = screenTimeHours.toFloat(),
                                onValueChange = { screenTimeHours = it.roundToInt().coerceIn(1, 14) },
                                valueRange = 1f..14f,
                                colors = SliderDefaults.colors(
                                    thumbColor = FocusAmber,
                                    activeTrackColor = FocusAmber
                                ),
                                modifier = Modifier.testTag("wizard_screen_time_slider")
                            )
                        }
                    }
                }

                4 -> {
                    SectionLabel("The Reality Check")
                    Text(
                        text = "Your goal is a mountain climb — don't let scrolling pull you off the trail.",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = OnAmoled
                    )
                    DreamMountainParticleCanvas(
                        dreamTitle = lifeDream.ifBlank { resolvedExamTitle },
                        screenTimeHours = screenTimeHours,
                        dailyGoalHours = dailyGoalHours
                    )
                    val matchedCategory = ExamCategoryCatalog.findById(selectedCategoryId)
                    if (matchedCategory != null && matchedCategory.competitionHint.isNotBlank()) {
                        AmoledCard(containerColor = AmoledSurface, borderColor = FocusAmber.copy(alpha = 0.4f)) {
                            Text(
                                text = "${matchedCategory.shortLabel}: ${matchedCategory.competitionHint}. Focus Companion guards your attention so every deep work sprint counts.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoled,
                                modifier = Modifier.padding(14.dp)
                            )
                        }
                    }
                }

                5 -> {
                    val weeklyHours = screenTimeHours * 7
                    val monthlyHours = screenTimeHours * 30
                    val yearlyHours = screenTimeHours * 365
                    val yearlyMonths = yearlyHours / (30.0 * 24.0)
                    val formattedMonths = String.format(Locale.US, "%.1f months", yearlyMonths)

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "$screenTimeHours hours a day",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = FocusCoral
                        )
                        Text(
                            text = "on your phone adds up fast",
                            style = MaterialTheme.typography.titleMedium,
                            color = OnAmoled
                        )
                    }

                    Spacer(Modifier.height(6.dp))

                    AmoledCard(containerColor = AmoledSurface, borderColor = AmoledOutlineSubtle) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            CostBreakdownRow("A week", "$weeklyHours hours", OnAmoled)
                            HorizontalDivider(thickness = 0.75.dp, color = AmoledOutlineSubtle)
                            CostBreakdownRow("A month", "$monthlyHours hours", OnAmoled)
                            HorizontalDivider(thickness = 0.75.dp, color = AmoledOutlineSubtle)
                            CostBreakdownRow("A year", formattedMonths, FocusCoral)
                        }
                    }

                    Text(
                        text = "That's not an accident — infinite feeds are engineered to keep you scrolling past $distractionTag.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = OnAmoledMuted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                6 -> {
                    val thirtyDayReclaimedHours = dailyGoalHours * 30
                    val reclaimedMonths = String.format(Locale.US, "%.1f mo", (thirtyDayReclaimedHours * 12) / (30.0 * 24.0))

                    var revealActive by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) { revealActive = true }
                    val animProgress by animateFloatAsState(
                        targetValue = if (revealActive) 1f else 0f,
                        animationSpec = tween(durationMillis = 900),
                        label = "dot_matrix_reveal"
                    )

                    Text(
                        text = "Reclaim $thirtyDayReclaimedHours hours in 30 days",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = FocusEmerald
                    )
                    Text(
                        text = "Focus Companion blocks the apps that pull you down and turns reclaimed minutes into steady climb steps.",
                        style = MaterialTheme.typography.bodySmall,
                        color = OnAmoledMuted
                    )

                    ReclaimedHourglassParticleCanvas(
                        reclaimedMonthsPerYear = reclaimedMonths,
                        dailyGoalHours = dailyGoalHours
                    )

                    SectionLabel("Pick Your Daily Study Target")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(2, 4, 6, 8).forEach { hrs ->
                            val selected = dailyGoalHours == hrs
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (selected) FocusEmeraldDim else AmoledSurface,
                                border = BorderStroke(0.75.dp, if (selected) FocusEmerald else AmoledOutlineSubtle),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable { dailyGoalHours = hrs }
                                    .testTag("wizard_goal_${hrs}h")
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 12.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "${hrs}h/day",
                                        style = TabularStatStyle.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold),
                                        color = if (selected) FocusEmerald else OnAmoled
                                    )
                                }
                            }
                        }
                    }

                    // 30-Day Dot Matrix Preview
                    AmoledCard(containerColor = AmoledSurface, borderColor = AmoledOutlineSubtle) {
                        Column(Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("30-Day Reclaimed Focus Matrix", style = MaterialTheme.typography.labelMedium, color = OnAmoled)
                                Text("${dailyGoalHours * 30} hrs", style = TabularStatStyle.copy(fontSize = 13.sp), color = FocusEmerald)
                            }
                            Spacer(Modifier.height(10.dp))
                            Canvas(modifier = Modifier.fillMaxWidth().height(92.dp)) {
                                val cols = 10
                                val rows = 3
                                val totalDots = cols * rows
                                val lit = (totalDots * animProgress).roundToInt()
                                val cellW = size.width / cols
                                val cellH = size.height / rows
                                val radius = minOf(cellW, cellH) * 0.28f
                                for (r in 0 until rows) {
                                    for (c in 0 until cols) {
                                        val idx = r * cols + c
                                        drawCircle(
                                            color = if (idx < lit) FocusEmerald else AmoledSurfaceHigh,
                                            radius = radius,
                                            center = Offset(c * cellW + cellW / 2f, r * cellH + cellH / 2f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                7 -> {
                    SectionLabel("Prime Focus Window")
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
                                        listOf(FocusEmerald.copy(alpha = 0.16f), Color.Transparent)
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
                                    modifier = Modifier.size(36.dp)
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
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                                        Text("Watch only your study channels", style = MaterialTheme.typography.bodySmall, color = OnAmoledMuted)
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

                8 -> {
                    SectionLabel("Permission Walkthrough")
                    Text(
                        text = "Activate device shields for Focus Companion",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = OnAmoled
                    )
                    Text(
                        text = "Grant these permissions so Morning Study, Shorts Blocker, and YouTube Study Mode work reliably on your device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = OnAmoledMuted
                    )

                    // Accessibility Shield Status
                    AmoledCard(
                        containerColor = AmoledSurface,
                        borderColor = if (hasAccessibility) FocusEmerald.copy(alpha = 0.5f) else FocusAmber.copy(alpha = 0.5f)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Accessibility Focus Shield", style = MaterialTheme.typography.titleSmall, color = OnAmoled)
                                Text(
                                    text = if (hasAccessibility) "Enabled and protecting your focus" else "Required for blocking apps & YouTube Shorts",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (hasAccessibility) FocusEmerald else OnAmoledMuted
                                )
                            }
                            OutlinedButton(
                                onClick = { FocusBlockerAccessibilityService.openAccessibilitySettings(context) },
                                border = BorderStroke(0.75.dp, if (hasAccessibility) FocusEmerald else FocusAmber)
                            ) {
                                Text(if (hasAccessibility) "Ready" else "Enable", color = if (hasAccessibility) FocusEmerald else FocusAmber)
                            }
                        }
                    }

                    UsageAccessRiskDiagramCard()
                    OutlinedButton(
                        onClick = { FocusBlockerAccessibilityService.openUsageStatsSettings(context) },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.75.dp, if (hasUsageAccess) FocusEmerald else AmoledOutline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (hasUsageAccess) "Usage Access Granted" else "Open Usage Access Settings",
                            color = if (hasUsageAccess) FocusEmerald else OnAmoled
                        )
                    }

                    BackgroundAutostartDiagramCard()
                    OutlinedButton(
                        onClick = { FocusBlockerAccessibilityService.openAutostartSettings(context) },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.75.dp, AmoledOutline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Open Background Autostart / Battery Settings", color = OnAmoled)
                    }
                }

                else -> {
                    SectionLabel("Plan Summary")
                    Text(
                        text = "Your Study Plan is Ready",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = OnAmoled
                    )
                    Text(
                        text = "Your exam target, reclaimed goal of ${dailyGoalHours * 30} hours/month, and Morning Study lock are ready.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = OnAmoledMuted
                    )

                    AmoledCard(
                        containerColor = AmoledSurface,
                        borderColor = FocusEmerald.copy(alpha = 0.45f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            SummaryLine(Icons.Filled.School, "Target & Track", "$resolvedExamTitle · $dailyGoalHours hrs/day", FocusEmerald)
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
                if (step < TOTAL_WIZARD_STEPS - 1) {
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
                            endMinuteOfDay = morningEndHour * 60,
                            enableShortsBlocker = enableShortsBlocker,
                            enableYoutubeStudyMode = enableYoutubeStudy
                        )
                        container.focusLockManager.setBlockShortsAndReels(enableShortsBlocker)
                        container.focusLockManager.setYoutubeStudyModeEnabled(enableYoutubeStudy)
                        prefs.onboardingExamDream = resolvedExamTitle
                        prefs.onboardingLifeDream = lifeDream.trim().ifBlank { null }
                        prefs.onboardingStudyFrequency = studyFrequency
                        prefs.onboardingDailyHours = dailyGoalHours
                        prefs.onboardingScreenTimeHours = screenTimeHours
                        selectedCategoryId?.let { catId ->
                            prefs.studyCategoryId = catId
                            prefs.studyCategoryLabel = selectedExamLabel
                            prefs.studyCategoryUpdatedAtMillis = System.currentTimeMillis()
                        }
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
                .testTag(if (step < TOTAL_WIZARD_STEPS - 1) "wizard_next_button" else "wizard_finish_button")
        ) {
            Text(
                text = when {
                    isSaving -> "Saving Plan…"
                    step < TOTAL_WIZARD_STEPS - 1 -> "Continue"
                    else -> "Start My Plan"
                },
                fontWeight = FontWeight.Bold
            )
        }
    }

    if (showCategorySheet) {
        ExamCategoryPickerSheet(
            prefs = prefs,
            selectedCategoryId = selectedCategoryId,
            allowImmediateChangeDuringOnboarding = true,
            onDismiss = { showCategorySheet = false },
            onCategorySelected = { opt ->
                selectedCategoryId = opt.id
                selectedExamLabel = opt.shortLabel
                customExamName = ""
            }
        )
    }
}

@Composable
private fun CostBreakdownRow(label: String, value: String, valueColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.titleSmall, color = OnAmoledMuted)
        Text(value, style = TabularStatStyle.copy(fontSize = 16.sp, fontWeight = FontWeight.Bold), color = valueColor)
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
