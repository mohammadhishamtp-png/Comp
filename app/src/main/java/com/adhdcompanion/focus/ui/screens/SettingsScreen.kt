package com.adhdcompanion.focus.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.adhdcompanion.focus.alarm.AlarmScheduler
import com.adhdcompanion.focus.alarm.AlarmService
import com.adhdcompanion.focus.alarm.TtsAvailabilityStatus
import com.adhdcompanion.focus.blocker.FocusBlockerAccessibilityService
import com.adhdcompanion.focus.data.ai.AiModelConfig
import com.adhdcompanion.focus.data.calendar.CalendarAccountInfo
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.adhdcompanion.focus.di.AppContainer
import com.adhdcompanion.focus.jarvis.FaceAuthResult
import com.adhdcompanion.focus.jarvis.JarvisAccessibilityService
import com.adhdcompanion.focus.jarvis.JarvisForegroundService
import com.adhdcompanion.focus.jarvis.PinVerifyResult
import com.adhdcompanion.focus.model.ExamCategoryCatalog
import com.adhdcompanion.focus.tts.SpeechManager
import com.adhdcompanion.focus.tts.SpeechifyVoice
import com.adhdcompanion.focus.tts.TtsManager
import com.adhdcompanion.focus.util.DebugLogExporter
import com.adhdcompanion.focus.ui.components.AmoledCard
import com.adhdcompanion.focus.ui.components.ExamCategoryPickerSheet
import com.adhdcompanion.focus.ui.components.KairosCompactMark
import com.adhdcompanion.focus.ui.components.RotatingClockPicker
import com.adhdcompanion.focus.ui.components.SectionLabel
import com.adhdcompanion.focus.ui.theme.AmoledBlack
import com.adhdcompanion.focus.ui.theme.AmoledOutline
import com.adhdcompanion.focus.ui.theme.AmoledOutlineSubtle
import com.adhdcompanion.focus.ui.theme.AmoledSurface
import com.adhdcompanion.focus.ui.theme.AmoledSurfaceElevated
import com.adhdcompanion.focus.ui.theme.FocusCoral
import com.adhdcompanion.focus.ui.theme.FocusCoralContainer
import com.adhdcompanion.focus.ui.theme.FocusCyan
import com.adhdcompanion.focus.ui.theme.FocusEmerald
import com.adhdcompanion.focus.ui.theme.FocusEmeraldDim
import com.adhdcompanion.focus.ui.theme.OnAmoled
import com.adhdcompanion.focus.ui.theme.OnAmoledMuted
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onOpenFocusLock: () -> Unit,
    onOpenStudyPlanWizard: () -> Unit = {},
    onOpenFaceEnroll: () -> Unit = {},
    onOpenMemory: () -> Unit = {}
) {
    BackHandler { onBack() }

    val context = LocalContext.current
    val prefs = container.prefs
    val scheduler = remember { AlarmScheduler(context) }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val currentUser = container.authManager.currentUser

    val initialParts = remember {
        val raw = prefs.morningBriefingTime ?: "07:30"
        val split = raw.split(":")
        val h = split.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 7
        val m = split.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 30
        h to m
    }

    var groqApiKey by remember { mutableStateOf(prefs.groqApiKey.orEmpty()) }
    var groqKeyVisible by remember { mutableStateOf(false) }

    var apiKey by remember { mutableStateOf(prefs.geminiApiKey.orEmpty()) }
    var keyVisible by remember { mutableStateOf(false) }
    var useFallback by remember { mutableStateOf(prefs.useFlashLiteFallbackModel) }
    var voicePref by remember { mutableStateOf(prefs.voicePreference) }

    var localModelInfo by remember { mutableStateOf(container.localLiteRtEngine.getModelInfo()) }
    var isImportingModel by remember { mutableStateOf(false) }
    var modelImportMessage by remember { mutableStateOf<String?>(null) }

    var alarmHour24 by remember { mutableIntStateOf(initialParts.first) }
    var alarmMinute by remember { mutableIntStateOf(initialParts.second) }
    var alarmEnabled by remember { mutableStateOf(prefs.morningAlarmEnabled) }
    var alarmStatusMessage by remember { mutableStateOf<String?>(null) }
    var ttsStatus by remember { mutableStateOf<TtsAvailabilityStatus?>(null) }
    var savedMessage by remember { mutableStateOf<String?>(null) }
    var isSigningOut by remember { mutableStateOf(false) }

    var showCategorySheet by remember { mutableStateOf(false) }
    var categoryLabel by remember {
        mutableStateOf(
            prefs.studyCategoryLabel
                ?: prefs.onboardingExamDream?.takeIf { it.isNotBlank() }
                ?: "Not selected"
        )
    }
    var hasCalendarPerm by remember {
        mutableStateOf(container.googleCalendarSyncManager.hasCalendarPermissions())
    }
    var calendarAccounts by remember { mutableStateOf<List<CalendarAccountInfo>>(emptyList()) }
    var selectedCalName by remember { mutableStateOf(prefs.selectedGoogleCalendarName ?: "Not connected") }
    var autoSyncCal by remember { mutableStateOf(prefs.autoSyncPlannerToCalendar) }

    val lifecycleOwner = LocalLifecycleOwner.current
    var autoExecuteMode by remember { mutableStateOf(prefs.autoExecuteMode) }
    var continuousVoiceEnabled by remember { mutableStateOf(prefs.continuousVoiceEnabled) }
    var sttLanguageMode by remember { mutableStateOf(prefs.sttLanguageMode) }
    var bargeInByVoiceEnabled by remember { mutableStateOf(prefs.bargeInByVoiceEnabled) }
    var callSpeakerphoneEnabled by remember { mutableStateOf(prefs.callSpeakerphoneEnabled) }
    var captureTicksEnabled by remember { mutableStateOf(prefs.captureTicksEnabled) }
    var debugReadoutEnabled by remember { mutableStateOf(prefs.debugReadoutEnabled) }
    var allowSpeechRecognizerFallback by remember { mutableStateOf(prefs.allowSpeechRecognizerFallback) }
    var whisperAppPromptEnabled by remember { mutableStateOf(prefs.whisperAppPromptEnabled) }
    var ttsEngineMode by remember { mutableStateOf(prefs.ttsEngineMode) }
    var preferNeuralCloudTts by remember { mutableStateOf(prefs.preferNeuralCloudTts) }
    var speechifyEnabled by remember { mutableStateOf(prefs.speechifyEnabled) }
    var speechifyEndpoint by remember { mutableStateOf(prefs.speechifyEndpoint.orEmpty()) }
    var speechifyApiKey by remember { mutableStateOf(prefs.speechifyApiKey.orEmpty()) }
    var speechifyVoiceId by remember { mutableStateOf(prefs.speechifyVoiceId.orEmpty()) }
    var speechifyModel by remember { mutableStateOf(prefs.speechifyModel) }
    var speechifyKeyVisible by remember { mutableStateOf(false) }
    var isLoadingSpeechifyVoices by remember { mutableStateOf(false) }
    var speechifyVoices by remember { mutableStateOf<List<SpeechifyVoice>>(emptyList()) }
    var speechifyVoicesError by remember { mutableStateOf<String?>(null) }
    var showSpeechifyVoicesDialog by remember { mutableStateOf(false) }
    var cloudTtsEndpoint by remember { mutableStateOf(prefs.cloudTtsEndpoint.orEmpty()) }
    var cloudTtsApiKey by remember { mutableStateOf(prefs.cloudTtsApiKey.orEmpty()) }
    var cloudTtsKeyVisible by remember { mutableStateOf(false) }
    val sonnxStatusVersion by container.ttsManager.sherpaTtsEngine.statusVersion.collectAsState()
    var sonnxStatus by remember { mutableStateOf(container.ttsManager.sherpaTtsEngine.getStatus()) }
    var lastSonnxSummary by remember { mutableStateOf(sonnxStatus.summary) }
    var isSonnxTestInFlight by remember { mutableStateOf(false) }
    var voiceTestResults by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var showFallbackPinDialog by remember { mutableStateOf(false) }
    var fallbackPinInput by remember { mutableStateOf("") }
    var fallbackPinFeedback by remember { mutableStateOf<String?>(null) }
    var deviceAdminActive by remember { mutableStateOf(container.securityGateManager.isDeviceAdminActive()) }
    var isEnrollingFace by remember { mutableStateOf(false) }
    var faceStatusText by remember {
        mutableStateOf(
            when {
                !container.faceAuthManager.isModelAvailable() ->
                    "Missing app/src/main/assets/mobilefacenet.tflite — rebuild via GitHub Actions."
                container.faceAuthManager.isFaceEnrolled() -> "Owner Face-ID is enrolled."
                else -> "Ready to enroll owner Face-ID."
            }
        )
    }
    var jarvisA11yEnabled by remember { mutableStateOf(JarvisAccessibilityService.isServiceEnabled(context)) }

    fun syncSonnxStatus(clearTestResultOnChange: Boolean) {
        val updated = container.ttsManager.sherpaTtsEngine.getStatus()
        if (updated.summary != lastSonnxSummary) {
            lastSonnxSummary = updated.summary
            if (clearTestResultOnChange) {
                voiceTestResults = voiceTestResults - SecurePrefsManager.TTS_ENGINE_SONNX
            }
        }
        sonnxStatus = updated
        if (updated.hasError) {
            Log.e("SettingsScreen", "sonnx status error: ${updated.summary}")
        }
    }

    LaunchedEffect(sonnxStatusVersion) {
        syncSonnxStatus(clearTestResultOnChange = !isSonnxTestInFlight)
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                jarvisA11yEnabled = JarvisAccessibilityService.isServiceEnabled(context)
                deviceAdminActive = container.securityGateManager.isDeviceAdminActive()
                syncSonnxStatus(clearTestResultOnChange = true)
                faceStatusText = when {
                    !container.faceAuthManager.isModelAvailable() ->
                        "Missing app/src/main/assets/mobilefacenet.tflite — rebuild via GitHub Actions."
                    container.faceAuthManager.isFaceEnrolled() -> "Owner Face-ID is enrolled."
                    else -> "Ready to enroll owner Face-ID."
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val continuousVoicePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micOk = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micOk) {
            prefs.continuousVoiceEnabled = true
            continuousVoiceEnabled = true
            JarvisForegroundService.start(context)
        } else {
            prefs.continuousVoiceEnabled = false
            continuousVoiceEnabled = false
        }
    }

    val calendarPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasCalendarPerm = container.googleCalendarSyncManager.hasCalendarPermissions()
        scope.launch {
            if (container.googleCalendarSyncManager.hasReadPermission()) {
                calendarAccounts = container.googleCalendarSyncManager.getAvailableCalendars()
                val preferred = container.googleCalendarSyncManager.resolvePreferredCalendar()
                selectedCalName = preferred?.let { "${it.displayName} (${it.accountName})" } ?: "Device Calendar"
            }
        }
    }

    LaunchedEffect(Unit) {
        AlarmService.checkTtsAvailability(context) { status ->
            ttsStatus = status
        }
        if (container.googleCalendarSyncManager.hasReadPermission()) {
            calendarAccounts = container.googleCalendarSyncManager.getAvailableCalendars()
            val preferred = container.googleCalendarSyncManager.resolvePreferredCalendar()
            if (preferred != null) {
                selectedCalName = "${preferred.displayName} (${preferred.accountName})"
            }
        }
    }

    val modelPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                isImportingModel = true
                modelImportMessage = null
                container.localLiteRtEngine.importModelFromUri(uri)
                    .onSuccess { info ->
                        localModelInfo = info
                        isImportingModel = false
                        modelImportMessage = "Imported ${info.fileName} (${info.formattedSize})."
                    }
                    .onFailure { err ->
                        isImportingModel = false
                        modelImportMessage = err.message ?: "Could not import selected model."
                    }
            }
        }
    }

    var pendingActionAfterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            pendingActionAfterPermission?.invoke()
        } else {
            alarmStatusMessage = "Notification permission denied — alarm sound will still ring, but notifications won't show."
            pendingActionAfterPermission?.invoke()
        }
        pendingActionAfterPermission = null
    }

    fun ensureNotificationPermissionThen(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingActionAfterPermission = action
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        action()
    }

    val accessibilityEnabled = FocusBlockerAccessibilityService.isServiceEnabled(context)
    val lockEval = container.focusLockManager.evaluateNow()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AmoledBlack)
    ) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AmoledBlack)
    ) {
        TopAppBar(
            title = { Text("Settings", fontWeight = FontWeight.Bold) },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = AmoledBlack,
                titleContentColor = OnAmoled,
                navigationIconContentColor = OnAmoled
            ),
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 14.dp)
        ) {
            // Brand Identity Header
            AmoledCard(
                containerColor = AmoledSurface,
                borderColor = FocusEmerald.copy(alpha = 0.35f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        KairosCompactMark(size = 44.dp, cornerRadius = 12.dp)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Kairos",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = OnAmoled
                            )
                            Text(
                                text = "Deep Focus · Study Shield · v1.0.6",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = FocusEmeraldDim,
                        border = BorderStroke(0.75.dp, FocusEmerald.copy(alpha = 0.45f))
                    ) {
                        Text(
                            text = "EDITION",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = FocusEmerald,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // 0. Google Account & Cloud Sync
            AmoledCard(
                containerColor = AmoledSurface,
                borderColor = AmoledOutlineSubtle,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(FocusEmeraldDim),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Filled.AccountCircle,
                                contentDescription = null,
                                tint = FocusEmerald,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = currentUser?.displayName?.takeIf { it.isNotBlank() } ?: "Signed-in Scholar",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = OnAmoled,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = currentUser?.email ?: "Google Account connected",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = FocusEmeraldDim
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Filled.CloudDone,
                                    contentDescription = null,
                                    tint = FocusEmerald,
                                    modifier = Modifier.size(13.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    "Synced",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = FocusEmerald
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                isSigningOut = true
                                container.authManager.signOut()
                                isSigningOut = false
                            }
                        },
                        enabled = !isSigningOut,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.75.dp, AmoledOutline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("settings_sign_out_button")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.Logout,
                            contentDescription = null,
                            tint = OnAmoledMuted,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (isSigningOut) "Signing out…" else "Sign Out",
                            color = OnAmoled
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // 1. Focus Lock Quick Access Card
            AmoledCard(
                containerColor = AmoledSurface,
                borderColor = FocusEmerald.copy(alpha = 0.35f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenFocusLock)
                    .testTag("settings_focus_lock_card")
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.Shield,
                        contentDescription = null,
                        tint = FocusEmerald
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Scheduled App Blocker & Anti-Impulse Lock",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = OnAmoled
                        )
                        Text(
                            when {
                                lockEval.isBlockingActive -> "Active right now · Cooldown protected"
                                accessibilityEnabled -> "Accessibility ready · Tap to configure windows & apps"
                                else -> "Tap to set up Accessibility Blocker & lock windows"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = OnAmoledMuted
                        )
                    }
                    Icon(
                        Icons.Filled.ChevronRight,
                        contentDescription = null,
                        tint = OnAmoledMuted
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            // 1b. Interactive Study Plan & Screen-Time Impact Wizard
            AmoledCard(
                containerColor = AmoledSurface,
                borderColor = AmoledOutlineSubtle,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenStudyPlanWizard)
                    .testTag("settings_study_plan_wizard_card")
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.AutoAwesome,
                        contentDescription = null,
                        tint = FocusEmerald
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Study Plan & Impact Wizard",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = OnAmoled
                        )
                        Text(
                            "Reconfigure exam target, 30-day goal & Morning Study lock",
                            style = MaterialTheme.typography.bodySmall,
                            color = OnAmoledMuted
                        )
                    }
                    Icon(
                        Icons.Filled.ChevronRight,
                        contentDescription = null,
                        tint = OnAmoledMuted
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            // 1c. YPT Study Category Card
            val categoryCooldownHours = ExamCategoryCatalog.remainingCooldownHours(prefs.studyCategoryUpdatedAtMillis)
            AmoledCard(
                containerColor = AmoledSurface,
                borderColor = AmoledOutlineSubtle,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showCategorySheet = true }
                    .testTag("settings_study_category_card")
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Filled.Category, contentDescription = null, tint = FocusEmerald)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Exam & Study Category",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = OnAmoled
                        )
                        Text(
                            text = if (categoryCooldownHours > 0) {
                                "$categoryLabel · Locked for ${categoryCooldownHours}h"
                            } else {
                                "$categoryLabel · Tap to choose School / Entrance / Uni / Govt"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = OnAmoledMuted
                        )
                    }
                    Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = OnAmoledMuted)
                }
            }

            Spacer(Modifier.height(12.dp))

            // 1d. Google Calendar Sync Settings Card
            AmoledCard(
                containerColor = AmoledSurface,
                borderColor = if (hasCalendarPerm) FocusCyan.copy(alpha = 0.45f) else AmoledOutlineSubtle,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.CalendarMonth, contentDescription = null, tint = FocusCyan)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Google Calendar Integration",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = OnAmoled
                            )
                            Text(
                                text = if (hasCalendarPerm) selectedCalName else "Sync schedules & Exam D-Days two-way",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (!hasCalendarPerm) {
                        OutlinedButton(
                            onClick = {
                                calendarPermLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.READ_CALENDAR,
                                        Manifest.permission.WRITE_CALENDAR
                                    )
                                )
                            },
                            border = BorderStroke(0.75.dp, FocusCyan.copy(alpha = 0.6f)),
                            modifier = Modifier.fillMaxWidth().testTag("settings_connect_calendar_button")
                        ) {
                            Text("Grant Google Calendar Permission", color = FocusCyan)
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Auto-sync new schedules", style = MaterialTheme.typography.bodySmall, color = OnAmoled)
                            Switch(
                                checked = autoSyncCal,
                                onCheckedChange = {
                                    autoSyncCal = it
                                    prefs.autoSyncPlannerToCalendar = it
                                },
                                modifier = Modifier.testTag("settings_calendar_autosync_switch")
                            )
                        }
                        if (calendarAccounts.size > 1) {
                            Text(
                                "Detected ${calendarAccounts.size} device calendars (switch anytime in Planner).",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(22.dp))

            // 2. Google Clock-Style Rotating Analog Dial Alarm
            RotatingClockPicker(
                hour24 = alarmHour24,
                minute = alarmMinute,
                alarmEnabled = alarmEnabled,
                nextAlarmReadout = formatNextAlarmReadout(alarmHour24, alarmMinute, alarmEnabled),
                onTimeChanged = { h24, min ->
                    alarmHour24 = h24
                    alarmMinute = min
                    val formatted = "%02d:%02d".format(Locale.US, h24, min)
                    prefs.morningBriefingTime = formatted
                    if (alarmEnabled) {
                        scheduler.scheduleNextMorningBriefing()
                    }
                },
                onToggleAlarmEnabled = { wantEnabled ->
                    if (wantEnabled) {
                        ensureNotificationPermissionThen {
                            alarmEnabled = true
                            prefs.morningAlarmEnabled = true
                            prefs.morningBriefingTime = "%02d:%02d".format(Locale.US, alarmHour24, alarmMinute)
                            scheduler.scheduleNextMorningBriefing()
                            alarmStatusMessage = "Daily alarm scheduled using AlarmClock."
                        }
                    } else {
                        alarmEnabled = false
                        prefs.morningAlarmEnabled = false
                        scheduler.cancelDailyAlarm()
                        alarmStatusMessage = "Daily morning alarm turned off."
                    }
                },
                onTestAlarmClick = {
                    ensureNotificationPermissionThen {
                        scheduler.scheduleTestAlarm(delaySeconds = 5)
                        alarmStatusMessage = "Test alarm set! Foreground AlarmService will ring and read your schedule in 5 seconds."
                    }
                }
            )

            alarmStatusMessage?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = FocusEmerald)
            }

            ttsStatus?.message?.let { ttsWarn ->
                Spacer(Modifier.height(12.dp))
                AmoledCard(
                    containerColor = FocusCoralContainer,
                    borderColor = FocusCoral.copy(alpha = 0.4f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.Warning,
                                contentDescription = null,
                                tint = FocusCoral
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "Text-to-Speech Setup Needed",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = FocusCoral
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            ttsWarn,
                            style = MaterialTheme.typography.bodySmall,
                            color = OnAmoled
                        )
                        Spacer(Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }.onFailure {
                                    runCatching {
                                        context.startActivity(
                                            Intent("com.android.settings.TTS_SETTINGS")
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        )
                                    }
                                }
                            },
                            border = BorderStroke(0.75.dp, FocusCoral.copy(alpha = 0.5f))
                        ) {
                            Text("Install / Check Voice Data", color = OnAmoled)
                        }
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !scheduler.canScheduleExactAlarms()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "Exact alarms are currently restricted by the system for this app.",
                    color = FocusCoral,
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(6.dp))
                Button(onClick = {
                    val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                        data = Uri.parse("package:${context.packageName}")
                    }
                    context.startActivity(intent)
                }) {
                    Text("Allow exact alarms")
                }
            }

            Spacer(Modifier.height(24.dp))
            HorizontalDivider(thickness = 0.75.dp, color = AmoledOutlineSubtle)
            Spacer(Modifier.height(20.dp))

            // 2b. Kairos Autonomous Voice & Face-ID
            SectionLabel("Kairos Autonomous Agent")
            Spacer(Modifier.height(8.dp))
            AmoledCard(
                containerColor = AmoledSurface,
                borderColor = FocusEmerald.copy(alpha = 0.35f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenMemory)
                    .testTag("settings_memory_card")
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.Memory,
                        contentDescription = null,
                        tint = FocusEmerald
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Kairos Memory",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = OnAmoled
                        )
                        Text(
                            if (prefs.memoryEnabled) {
                                "Encrypted on-device memory · Tap to view, edit, export or clear"
                            } else {
                                "Paused · Tap to manage saved facts"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = OnAmoledMuted
                        )
                    }
                    Icon(
                        Icons.Filled.ChevronRight,
                        contentDescription = null,
                        tint = OnAmoledMuted
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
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
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Auto-Execute Mode",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = OnAmoled
                            )
                            Text(
                                "ON by default: executes actions directly with no per-action confirmation. UPI PIN stays manual.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = autoExecuteMode,
                            onCheckedChange = { enabled ->
                                autoExecuteMode = enabled
                                prefs.autoExecuteMode = enabled
                            },
                            modifier = Modifier.testTag("jarvis_auto_execute_switch")
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(thickness = 0.5.dp, color = AmoledOutlineSubtle)
                    Spacer(Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Continuous Background Voice",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = OnAmoled
                            )
                            Text(
                                "Zero-break listener with barge-in and STOP AGENT notification.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = continuousVoiceEnabled,
                            onCheckedChange = { enabled ->
                                if (enabled) {
                                    val perms = buildList {
                                        add(Manifest.permission.RECORD_AUDIO)
                                        add(Manifest.permission.CALL_PHONE)
                                        add(Manifest.permission.READ_PHONE_STATE)
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                            add(Manifest.permission.POST_NOTIFICATIONS)
                                        }
                                    }
                                    val allGranted = perms.all {
                                        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
                                    }
                                    if (allGranted) {
                                        continuousVoiceEnabled = true
                                        prefs.continuousVoiceEnabled = true
                                        JarvisForegroundService.start(context)
                                    } else {
                                        continuousVoicePermLauncher.launch(perms.toTypedArray())
                                    }
                                } else {
                                    continuousVoiceEnabled = false
                                    prefs.continuousVoiceEnabled = false
                                    JarvisForegroundService.stop(context)
                                }
                            },
                            modifier = Modifier.testTag("jarvis_continuous_voice_switch")
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(thickness = 0.5.dp, color = AmoledOutlineSubtle)
                    Spacer(Modifier.height(14.dp))

                    Text(
                        "On-Device Face-ID Gate",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = OnAmoled
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        faceStatusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = OnAmoledMuted
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                if (!container.faceAuthManager.isModelAvailable()) {
                                    val msg = "Missing app/src/main/assets/mobilefacenet.tflite — rebuild via GitHub Actions."
                                    faceStatusText = msg
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                } else {
                                    onOpenFaceEnroll()
                                }
                            },
                            enabled = !isEnrollingFace,
                            border = BorderStroke(0.75.dp, FocusEmerald.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("jarvis_enroll_face_button")
                        ) {
                            Text(
                                if (container.faceAuthManager.isFaceEnrolled()) "Re-Enroll Face-ID" else "Enroll Face-ID",
                                color = OnAmoled
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                JarvisAccessibilityService.openAccessibilitySettings(context)
                                jarvisA11yEnabled = JarvisAccessibilityService.isServiceEnabled(context)
                            },
                            border = BorderStroke(0.75.dp, AmoledOutline),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("jarvis_accessibility_settings_button")
                        ) {
                            Text(
                                if (jarvisA11yEnabled) "Accessibility On" else "Enable Control",
                                color = if (jarvisA11yEnabled) FocusEmerald else OnAmoled
                            )
                        }
                    }

                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(thickness = 0.5.dp, color = AmoledOutlineSubtle)
                    Spacer(Modifier.height(14.dp))

                    // Voice Language Selector (Groq Whisper + SpeechRecognizer fallback)
                    Text(
                        "Voice Recognition Language",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = OnAmoled
                    )
                    Spacer(Modifier.height(4.dp))
                    val sttSpec = AiModelConfig.resolveSttLanguage(sttLanguageMode)
                    Text(
                        "Whisper: ${sttSpec.whisperLanguageParam ?: "auto"} · SpeechRecognizer fallback: ${sttSpec.fallbackLocale}",
                        style = MaterialTheme.typography.bodySmall,
                        color = OnAmoledMuted
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val langOptions = listOf(
                            SecurePrefsManager.STT_LANG_EN to "English",
                            SecurePrefsManager.STT_LANG_ML to "Malayalam",
                            SecurePrefsManager.STT_LANG_AUTO to "Auto (EN+ML)"
                        )
                        langOptions.forEach { (mode, label) ->
                            FilterChip(
                                selected = sttLanguageMode == mode,
                                onClick = {
                                    sttLanguageMode = mode
                                    prefs.sttLanguageMode = mode
                                },
                                label = {
                                    Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("stt_lang_chip_$mode")
                            )
                        }
                    }
                    if (sttLanguageMode == SecurePrefsManager.STT_LANG_AUTO) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Auto can mishear short clips",
                            style = MaterialTheme.typography.bodySmall,
                            color = OnAmoledMuted,
                            modifier = Modifier.testTag("stt_auto_hint")
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(thickness = 0.5.dp, color = AmoledOutlineSubtle)
                    Spacer(Modifier.height(14.dp))

                    // Interrupt by voice (barge-in) toggle — default OFF
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Interrupt by voice",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = OnAmoled
                            )
                            Text(
                                "Default OFF. Only interrupts after 800 ms guard if energy stays high for 600 ms.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = bargeInByVoiceEnabled,
                            onCheckedChange = { enabled ->
                                bargeInByVoiceEnabled = enabled
                                prefs.bargeInByVoiceEnabled = enabled
                                JarvisForegroundService.setBargeInByVoiceEnabled(context, enabled)
                            },
                            modifier = Modifier.testTag("barge_in_voice_switch")
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(thickness = 0.5.dp, color = AmoledOutlineSubtle)
                    Spacer(Modifier.height(14.dp))

                    // Call Speakerphone Toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Speakerphone for Scripted Calls",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = OnAmoled
                            )
                            Text(
                                "Plays spoken message on speaker when call connects (firmware may block cellular uplink).",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = callSpeakerphoneEnabled,
                            onCheckedChange = { enabled ->
                                callSpeakerphoneEnabled = enabled
                                prefs.callSpeakerphoneEnabled = enabled
                            },
                            modifier = Modifier.testTag("jarvis_call_speakerphone_switch")
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(thickness = 0.5.dp, color = AmoledOutlineSubtle)
                    Spacer(Modifier.height(14.dp))

                    // Capture Ticks (default OFF) & Debug Readout (default OFF)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Capture ticks",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = OnAmoled
                            )
                            Text(
                                "Default OFF. Optional soft pulse after post-TTS cooldown; never plays during AudioRecord startup.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = captureTicksEnabled,
                            onCheckedChange = { enabled ->
                                captureTicksEnabled = enabled
                                prefs.captureTicksEnabled = enabled
                            },
                            modifier = Modifier.testTag("capture_ticks_switch")
                        )
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Debug readout",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = OnAmoled
                            )
                            Text(
                                "Default OFF. Shows STT raw | lang | routed action | final TTS text.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = debugReadoutEnabled,
                            onCheckedChange = { enabled ->
                                debugReadoutEnabled = enabled
                                prefs.debugReadoutEnabled = enabled
                            },
                            modifier = Modifier.testTag("debug_readout_switch")
                        )
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Allow SpeechRecognizer fallback (beeps)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = OnAmoled
                            )
                            Text(
                                "Default OFF. Only use Android SpeechRecognizer as a last resort if Groq Whisper fails. Causes system start/stop beeps.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = allowSpeechRecognizerFallback,
                            onCheckedChange = { enabled ->
                                allowSpeechRecognizerFallback = enabled
                                prefs.allowSpeechRecognizerFallback = enabled
                            },
                            modifier = Modifier.testTag("allow_sr_fallback_switch")
                        )
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Whisper app-name prompt (EN only)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = OnAmoled
                            )
                            Text(
                                "Default ON. Biases clean English clips with top 12 installed app labels.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = whisperAppPromptEnabled,
                            onCheckedChange = { enabled ->
                                whisperAppPromptEnabled = enabled
                                prefs.whisperAppPromptEnabled = enabled
                            },
                            modifier = Modifier.testTag("whisper_app_prompt_switch")
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(thickness = 0.5.dp, color = AmoledOutlineSubtle)
                    Spacer(Modifier.height(14.dp))

                    // TTS Engine Mode Selector driven by SecurePrefsManager.DEFAULT_TTS_AUTO_ORDER
                    Text(
                        "Voice Output Engine (TTS)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = OnAmoled
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Auto order: ${TtsManager.autoOrderDisplayLabel()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = OnAmoledMuted
                    )
                    Spacer(Modifier.height(8.dp))

                    // Chips strictly ordered: Auto, then DEFAULT_TTS_AUTO_ORDER (Speechify last)
                    val orderedTtsChips = buildList {
                        add(SecurePrefsManager.TTS_ENGINE_AUTO to TtsManager.engineDisplayLabel(SecurePrefsManager.TTS_ENGINE_AUTO))
                        SecurePrefsManager.DEFAULT_TTS_AUTO_ORDER.forEach { mode ->
                            add(mode to TtsManager.engineShortLabel(mode))
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        orderedTtsChips.take(3).forEach { (mode, label) ->
                            FilterChip(
                                selected = ttsEngineMode == mode,
                                onClick = {
                                    ttsEngineMode = mode
                                    prefs.ttsEngineMode = mode
                                    voiceTestResults = emptyMap()
                                },
                                label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("tts_engine_chip_$mode")
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        orderedTtsChips.drop(3).forEach { (mode, label) ->
                            val chipLabel = if (mode == SecurePrefsManager.TTS_ENGINE_SPEECHIFY) {
                                "$label (optional, off by default)"
                            } else label
                            FilterChip(
                                selected = ttsEngineMode == mode,
                                onClick = {
                                    ttsEngineMode = mode
                                    prefs.ttsEngineMode = mode
                                    voiceTestResults = emptyMap()
                                },
                                label = { Text(chipLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("tts_engine_chip_$mode")
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "sonnx: ${sonnxStatus.summary}",
                        style = MaterialTheme.typography.bodySmall,
                        softWrap = true,
                        color = when {
                            sonnxStatus.hasError -> FocusCoral
                            sonnxStatus.compiled && sonnxStatus.hasUsableBundle -> FocusEmerald
                            else -> FocusCyan
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("sonnx_status_text")
                    )

                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Per-engine voice test",
                        style = MaterialTheme.typography.labelLarge,
                        color = OnAmoled
                    )
                    Spacer(Modifier.height(6.dp))
                    SecurePrefsManager.DEFAULT_TTS_AUTO_ORDER.forEach { engineMode ->
                        val label = TtsManager.engineDisplayLabel(engineMode)
                        val resultText = voiceTestResults[engineMode]
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = OnAmoled,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (!resultText.isNullOrBlank()) {
                                    Text(
                                        text = resultText,
                                        style = MaterialTheme.typography.labelSmall,
                                        softWrap = true,
                                        color = if (resultText.startsWith("PASS")) FocusEmerald else FocusCoral
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = {
                                    if (engineMode == SecurePrefsManager.TTS_ENGINE_SONNX) {
                                        isSonnxTestInFlight = true
                                    }
                                    voiceTestResults = voiceTestResults + (engineMode to "Testing…")
                                    container.ttsManager.testEngine(
                                        engineMode = engineMode,
                                        onAndroidTest = { sample, cb ->
                                            container.speechManager.testAndroidVoice(sample, cb)
                                        },
                                        onResult = { passed, detail ->
                                            val formatted = if (passed) detail else if (detail.startsWith("FAIL")) detail else "FAIL: $detail"
                                            if (engineMode == SecurePrefsManager.TTS_ENGINE_SONNX) {
                                                syncSonnxStatus(clearTestResultOnChange = false)
                                                isSonnxTestInFlight = false
                                            }
                                            voiceTestResults = voiceTestResults + (engineMode to formatted)
                                        }
                                    )
                                },
                                border = BorderStroke(0.75.dp, AmoledOutline),
                                modifier = Modifier.testTag("test_voice_button_$engineMode")
                            ) {
                                Text("Test voice", style = MaterialTheme.typography.labelMedium, color = OnAmoled)
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    var isExportingLogs by remember { mutableStateOf(false) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                if (isExportingLogs) return@OutlinedButton
                                isExportingLogs = true
                                scope.launch {
                                    val result = DebugLogExporter.collectFilteredLogs(context)
                                    isExportingLogs = false
                                    when {
                                        result.errorMessage != null -> {
                                            snackbarHostState.showSnackbar("Logcat failed: ${result.errorMessage}")
                                        }
                                        result.lineCount == 0 || result.text.isBlank() -> {
                                            snackbarHostState.showSnackbar("No matching Kairos logs returned by logcat.")
                                        }
                                        else -> {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("Kairos Logs", result.text))
                                            snackbarHostState.showSnackbar("Copied ${result.lineCount} lines")
                                        }
                                    }
                                }
                            },
                            enabled = !isExportingLogs,
                            border = BorderStroke(0.75.dp, AmoledOutline),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("copy_logs_button")
                        ) {
                            Text("Copy logs", style = MaterialTheme.typography.labelMedium, color = OnAmoled)
                        }
                        OutlinedButton(
                            onClick = {
                                if (isExportingLogs) return@OutlinedButton
                                isExportingLogs = true
                                scope.launch {
                                    val result = DebugLogExporter.collectFilteredLogs(context)
                                    isExportingLogs = false
                                    when {
                                        result.errorMessage != null -> {
                                            snackbarHostState.showSnackbar("Logcat failed: ${result.errorMessage}")
                                        }
                                        result.lineCount == 0 || result.text.isBlank() -> {
                                            snackbarHostState.showSnackbar("No matching Kairos logs returned by logcat.")
                                        }
                                        else -> {
                                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_SUBJECT, "Kairos debug logs (${result.lineCount} lines)")
                                                putExtra(Intent.EXTRA_TEXT, result.text)
                                            }
                                            runCatching {
                                                context.startActivity(Intent.createChooser(shareIntent, "Share Kairos logs"))
                                            }.onFailure { err ->
                                                snackbarHostState.showSnackbar("Share failed: ${err.message ?: "no handler"}")
                                            }
                                        }
                                    }
                                }
                            },
                            enabled = !isExportingLogs,
                            border = BorderStroke(0.75.dp, AmoledOutline),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("share_logs_button")
                        ) {
                            Text("Share logs", style = MaterialTheme.typography.labelMedium, color = OnAmoled)
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Prefer Neural Cloud TTS",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = OnAmoled
                            )
                            Text(
                                "Applies only to Speechify / Custom HTTP cloud tiers, never local PCM engines (sonnx / Android TTS). Default OFF.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = preferNeuralCloudTts,
                            onCheckedChange = { enabled ->
                                preferNeuralCloudTts = enabled
                                prefs.preferNeuralCloudTts = enabled
                                voiceTestResults = voiceTestResults -
                                    SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP -
                                    SecurePrefsManager.TTS_ENGINE_SPEECHIFY
                            },
                            modifier = Modifier.testTag("neural_cloud_tts_switch")
                        )
                    }

                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = cloudTtsEndpoint,
                        onValueChange = {
                            cloudTtsEndpoint = it
                            prefs.cloudTtsEndpoint = it.trim().ifBlank { null }
                            voiceTestResults = voiceTestResults - SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP
                        },
                        label = { Text("Custom HTTP TTS endpoint URL") },
                        placeholder = { Text("Optional — leave empty if unused") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("cloud_tts_endpoint_input")
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = cloudTtsApiKey,
                        onValueChange = {
                            cloudTtsApiKey = it
                            prefs.cloudTtsApiKey = it.trim().ifBlank { null }
                            voiceTestResults = voiceTestResults - SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP
                        },
                        label = { Text("Custom HTTP TTS API key") },
                        singleLine = true,
                        visualTransformation = if (cloudTtsKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { cloudTtsKeyVisible = !cloudTtsKeyVisible }) {
                                Icon(
                                    if (cloudTtsKeyVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = "Toggle Cloud TTS key visibility"
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("cloud_tts_api_key_input")
                    )

                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(thickness = 0.5.dp, color = AmoledOutlineSubtle)
                    Spacer(Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Speechify (optional, off by default)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = OnAmoled
                            )
                            Text(
                                "Isolated from Custom HTTP. Enable only if you want Speechify /v1/audio/speech.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = speechifyEnabled,
                            onCheckedChange = { enabled ->
                                speechifyEnabled = enabled
                                prefs.speechifyEnabled = enabled
                                voiceTestResults = voiceTestResults - SecurePrefsManager.TTS_ENGINE_SPEECHIFY
                            },
                            modifier = Modifier.testTag("speechify_enabled_switch")
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = speechifyEndpoint,
                        onValueChange = {
                            speechifyEndpoint = it
                            prefs.speechifyEndpoint = it.trim().ifBlank { SecurePrefsManager.DEFAULT_SPEECHIFY_ENDPOINT }
                            voiceTestResults = voiceTestResults - SecurePrefsManager.TTS_ENGINE_SPEECHIFY
                        },
                        label = { Text("Speechify endpoint URL") },
                        placeholder = { Text(SecurePrefsManager.DEFAULT_SPEECHIFY_ENDPOINT) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("speechify_endpoint_input")
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = speechifyApiKey,
                        onValueChange = {
                            speechifyApiKey = it
                            prefs.speechifyApiKey = it.trim().ifBlank { null }
                            voiceTestResults = voiceTestResults - SecurePrefsManager.TTS_ENGINE_SPEECHIFY
                        },
                        label = { Text("Speechify API key") },
                        singleLine = true,
                        visualTransformation = if (speechifyKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { speechifyKeyVisible = !speechifyKeyVisible }) {
                                Icon(
                                    if (speechifyKeyVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = "Toggle Speechify key visibility"
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("speechify_api_key_input")
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = speechifyVoiceId,
                        onValueChange = {
                            speechifyVoiceId = it
                            prefs.speechifyVoiceId = it.trim().ifBlank { null }
                            voiceTestResults = voiceTestResults - SecurePrefsManager.TTS_ENGINE_SPEECHIFY
                        },
                        label = { Text("Speechify Voice ID (required)") },
                        placeholder = { Text("Required for Speechify API calls") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("speechify_voice_id_input")
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            if (isLoadingSpeechifyVoices) return@OutlinedButton
                            isLoadingSpeechifyVoices = true
                            speechifyVoicesError = null
                            scope.launch {
                                val res = container.ttsManager.fetchSpeechifyVoices(speechifyApiKey)
                                isLoadingSpeechifyVoices = false
                                res.onSuccess { list ->
                                    speechifyVoices = list
                                    if (list.isEmpty()) {
                                        speechifyVoicesError = "Speechify returned 0 voices for this key."
                                    } else {
                                        showSpeechifyVoicesDialog = true
                                    }
                                }.onFailure { err ->
                                    speechifyVoicesError = err.message ?: err.javaClass.simpleName
                                }
                            }
                        },
                        enabled = !isLoadingSpeechifyVoices,
                        border = BorderStroke(0.75.dp, AmoledOutline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("speechify_load_voices_button")
                    ) {
                        if (isLoadingSpeechifyVoices) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("Loading voices…", color = OnAmoled)
                        } else {
                            Text("Load voices", color = OnAmoled)
                        }
                    }
                    speechifyVoicesError?.let { errText ->
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = errText,
                            style = MaterialTheme.typography.bodySmall,
                            color = FocusCoral,
                            modifier = Modifier.testTag("speechify_voices_error")
                        )
                    }
                    if (showSpeechifyVoicesDialog && speechifyVoices.isNotEmpty()) {
                        AlertDialog(
                            onDismissRequest = { showSpeechifyVoicesDialog = false },
                            title = { Text("Select Speechify voice") },
                            text = {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(320.dp)
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    speechifyVoices.forEach { voice ->
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = if (speechifyVoiceId == voice.id) FocusEmeraldDim else AmoledSurfaceElevated,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    speechifyVoiceId = voice.id
                                                    prefs.speechifyVoiceId = voice.id
                                                    voiceTestResults = voiceTestResults - SecurePrefsManager.TTS_ENGINE_SPEECHIFY
                                                    showSpeechifyVoicesDialog = false
                                                }
                                        ) {
                                            Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                                                Text(
                                                    text = if (voice.locale.isNotBlank()) "${voice.displayName} (${voice.locale})" else voice.displayName,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = OnAmoled,
                                                    fontWeight = FontWeight.Medium
                                                )
                                                Text(
                                                    text = voice.id,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = OnAmoledMuted
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = { showSpeechifyVoicesDialog = false }) {
                                    Text("Close")
                                }
                            }
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = speechifyModel,
                        onValueChange = {
                            speechifyModel = it
                            prefs.speechifyModel = it.trim().ifBlank { SecurePrefsManager.DEFAULT_SPEECHIFY_MODEL }
                            voiceTestResults = voiceTestResults - SecurePrefsManager.TTS_ENGINE_SPEECHIFY
                        },
                        label = { Text("Speechify model") },
                        placeholder = { Text(SecurePrefsManager.DEFAULT_SPEECHIFY_MODEL) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("speechify_model_input")
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Keys stored encrypted locally and never shared between engines. HTTP audio cached in cacheDir/tts_* (24h TTL, max 20 clips); skipped for local PCM engines.",
                        style = MaterialTheme.typography.bodySmall,
                        color = OnAmoledMuted
                    )

                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(thickness = 0.5.dp, color = AmoledOutlineSubtle)
                    Spacer(Modifier.height(14.dp))

                    // Security Fallback PIN, Device Admin Lock & TTS Voice Settings
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                fallbackPinInput = ""
                                fallbackPinFeedback = null
                                showFallbackPinDialog = true
                            },
                            border = BorderStroke(0.75.dp, FocusCyan.copy(alpha = 0.55f)),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("jarvis_fallback_pin_button")
                        ) {
                            Text("Fallback Unlock", color = OnAmoled, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = { SpeechManager.openTtsSettings(context) },
                            border = BorderStroke(0.75.dp, AmoledOutline),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("jarvis_tts_settings_button")
                        ) {
                            Text("TTS Voices", color = OnAmoled, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            if (!deviceAdminActive) {
                                runCatching {
                                    context.startActivity(container.securityGateManager.buildEnableDeviceAdminIntent())
                                }
                            } else {
                                Toast.makeText(context, "Device Admin lock fallback is active.", Toast.LENGTH_SHORT).show()
                            }
                        },
                        border = BorderStroke(0.75.dp, AmoledOutline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("jarvis_device_admin_button")
                    ) {
                        Text(
                            if (deviceAdminActive) "Device Admin Lock Fallback: Active" else "Enable Device Admin Lock Fallback",
                            color = if (deviceAdminActive) FocusEmerald else OnAmoledMuted
                        )
                    }
                }
            }

            if (showFallbackPinDialog) {
                val lockoutSec = container.securityGateManager.remainingLockoutSeconds()
                AlertDialog(
                    onDismissRequest = { showFallbackPinDialog = false },
                    title = { Text("Fallback Security Unlock") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Use this password when camera Face-ID is unavailable. Verified via salted SHA-256 with cooldown protection.",
                                style = MaterialTheme.typography.bodySmall,
                                color = OnAmoledMuted
                            )
                            OutlinedTextField(
                                value = fallbackPinInput,
                                onValueChange = { fallbackPinInput = it },
                                label = { Text("Fallback password") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("fallback_pin_input")
                            )
                            val displayMsg = fallbackPinFeedback ?: if (lockoutSec > 0L) {
                                "Locked out. Try again in ${lockoutSec}s."
                            } else null
                            displayMsg?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (it.startsWith("Unlocked")) FocusEmerald else FocusCoral
                                )
                            }
                        }
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                when (val res = container.securityGateManager.verifyFallbackPin(fallbackPinInput)) {
                                    PinVerifyResult.Success -> {
                                        fallbackPinFeedback = "Unlocked."
                                        Toast.makeText(context, "Security gate unlocked.", Toast.LENGTH_SHORT).show()
                                        showFallbackPinDialog = false
                                    }
                                    is PinVerifyResult.Invalid -> {
                                        fallbackPinFeedback = "Incorrect password (${res.remainingAttemptsBeforeCooldown} left before cooldown)."
                                    }
                                    is PinVerifyResult.LockedOut -> {
                                        fallbackPinFeedback = "Too many attempts. Cooldown: ${res.remainingSeconds}s."
                                    }
                                }
                            },
                            modifier = Modifier.testTag("fallback_pin_verify_button")
                        ) {
                            Text("Unlock")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showFallbackPinDialog = false }) {
                            Text("Close")
                        }
                    }
                )
            }

            Spacer(Modifier.height(24.dp))
            HorizontalDivider(thickness = 0.75.dp, color = AmoledOutlineSubtle)
            Spacer(Modifier.height(20.dp))

            // 3. Hybrid AI Keys (Groq Primary + Gemini Image/Fallback)
            SectionLabel("Hybrid AI Study Engine")
            Spacer(Modifier.height(6.dp))
            Text("Groq API key (Fast text primary)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = OnAmoled)
            Spacer(Modifier.height(4.dp))
            Text(
                "Used first for Doubt Solver text streaming (openai/gpt-oss-120b). Stored encrypted on this device only.",
                style = MaterialTheme.typography.bodySmall,
                color = OnAmoledMuted
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = groqApiKey,
                onValueChange = { groqApiKey = it },
                label = { Text("Groq API key") },
                singleLine = true,
                visualTransformation = if (groqKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { groqKeyVisible = !groqKeyVisible }) {
                        Icon(
                            if (groqKeyVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = "Toggle Groq key visibility"
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("groq_api_key_input")
            )

            Spacer(Modifier.height(18.dp))
            Text("Gemini API key (Images & fallback)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = OnAmoled)
            Spacer(Modifier.height(4.dp))
            Text(
                "Used for photo doubts (gemini-3.5-flash-lite), Planner/Stuck, and automatic Groq fallback.",
                style = MaterialTheme.typography.bodySmall,
                color = OnAmoledMuted
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text("Gemini API key") },
                singleLine = true,
                visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { keyVisible = !keyVisible }) {
                        Icon(
                            if (keyVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = "Toggle Gemini key visibility"
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("gemini_api_key_input")
            )

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Use lighter fallback model", style = MaterialTheme.typography.titleSmall, color = OnAmoled)
                    Text(
                        "Prefer lighter Flash-Lite models (auto-discovers compatible models if needed).",
                        style = MaterialTheme.typography.bodySmall,
                        color = OnAmoledMuted
                    )
                }
                Switch(checked = useFallback, onCheckedChange = { useFallback = it })
            }

            Spacer(Modifier.height(18.dp))
            AmoledCard(
                containerColor = AmoledSurface,
                borderColor = AmoledOutlineSubtle,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "Offline LiteRT-LM Model (.litertlm)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = OnAmoled
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (localModelInfo.exists) {
                            "Loaded: ${localModelInfo.fileName} • ${localModelInfo.formattedSize}"
                        } else {
                            "No offline model loaded yet. Import a .litertlm model file for offline Doubt Solver fallback."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (localModelInfo.exists) FocusEmerald else OnAmoledMuted
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { modelPickerLauncher.launch(arrayOf("*/*")) },
                        enabled = !isImportingModel,
                        border = BorderStroke(0.75.dp, AmoledOutline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("settings_select_offline_model_button")
                    ) {
                        if (isImportingModel) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("Importing .litertlm model…", color = OnAmoled)
                        } else {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp), tint = OnAmoled)
                            Spacer(Modifier.width(8.dp))
                            Text("Select Offline Model (.litertlm)", color = OnAmoled)
                        }
                    }
                    modelImportMessage?.let { msg ->
                        Spacer(Modifier.height(6.dp))
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = FocusEmerald)
                    }
                }
            }

            Spacer(Modifier.height(22.dp))
            HorizontalDivider(thickness = 0.75.dp, color = AmoledOutlineSubtle)
            Spacer(Modifier.height(20.dp))

            // 4. Voice preference
            SectionLabel("Alarm Voice Engine")
            Spacer(Modifier.height(8.dp))
            VoiceOptionRow(
                label = "Gemini expressive voice (falls back automatically if offline)",
                selected = voicePref == SecurePrefsManager.VOICE_GEMINI_WITH_FALLBACK,
                onSelect = { voicePref = SecurePrefsManager.VOICE_GEMINI_WITH_FALLBACK }
            )
            VoiceOptionRow(
                label = "Android built-in voice only",
                selected = voicePref == SecurePrefsManager.VOICE_ANDROID_ONLY,
                onSelect = { voicePref = SecurePrefsManager.VOICE_ANDROID_ONLY }
            )

            Spacer(Modifier.height(24.dp))
            Button(
                onClick = {
                    prefs.groqApiKey = groqApiKey.trim().ifBlank { null }
                    prefs.geminiApiKey = apiKey.trim().ifBlank { null }
                    prefs.sttLanguageMode = sttLanguageMode
                    prefs.bargeInByVoiceEnabled = bargeInByVoiceEnabled
                    JarvisForegroundService.setBargeInByVoiceEnabled(context, bargeInByVoiceEnabled)
                    prefs.captureTicksEnabled = captureTicksEnabled
                    prefs.debugReadoutEnabled = debugReadoutEnabled
                    prefs.allowSpeechRecognizerFallback = allowSpeechRecognizerFallback
                    prefs.whisperAppPromptEnabled = whisperAppPromptEnabled
                    prefs.ttsEngineMode = ttsEngineMode
                    prefs.preferNeuralCloudTts = preferNeuralCloudTts
                    prefs.speechifyEnabled = speechifyEnabled
                    prefs.speechifyEndpoint = speechifyEndpoint.trim().ifBlank { SecurePrefsManager.DEFAULT_SPEECHIFY_ENDPOINT }
                    prefs.speechifyApiKey = speechifyApiKey.trim().ifBlank { null }
                    prefs.speechifyVoiceId = speechifyVoiceId.trim().ifBlank { null }
                    prefs.speechifyModel = speechifyModel.trim().ifBlank { SecurePrefsManager.DEFAULT_SPEECHIFY_MODEL }
                    prefs.cloudTtsEndpoint = cloudTtsEndpoint.trim().ifBlank { null }
                    prefs.cloudTtsApiKey = cloudTtsApiKey.trim().ifBlank { null }
                    prefs.useFlashLiteFallbackModel = useFallback
                    prefs.voicePreference = voicePref
                    prefs.morningBriefingTime = "%02d:%02d".format(Locale.US, alarmHour24, alarmMinute)
                    prefs.morningAlarmEnabled = alarmEnabled

                    if (alarmEnabled) {
                        scheduler.scheduleNextMorningBriefing()
                    } else {
                        scheduler.cancelDailyAlarm()
                    }
                    savedMessage = "Settings saved."
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = FocusEmerald,
                    contentColor = AmoledBlack
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("save_settings_button")
            ) {
                Text("Save settings", fontWeight = FontWeight.Bold)
            }

            savedMessage?.let {
                Spacer(Modifier.height(10.dp))
                Text(it, color = FocusEmerald)
            }

            Spacer(Modifier.height(40.dp))
        }
    }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 14.dp)
                .testTag("settings_snackbar_host")
        )
    }

    if (showCategorySheet) {
        ExamCategoryPickerSheet(
            prefs = prefs,
            onDismiss = { showCategorySheet = false },
            onCategorySelected = { opt ->
                categoryLabel = opt.shortLabel
            }
        )
    }
}

@Composable
private fun VoiceOptionRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clickable(onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = OnAmoled)
    }
}

private fun formatNextAlarmReadout(hour24: Int, minute: Int, enabled: Boolean): String {
    if (!enabled) return "Alarm off"
    val now = Calendar.getInstance()
    val target = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour24)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= now.timeInMillis) {
            add(Calendar.DAY_OF_YEAR, 1)
        }
    }
    val diffMins = ((target.timeInMillis - now.timeInMillis) / 60_000L).coerceAtLeast(1L)
    val hrs = diffMins / 60
    val mins = diffMins % 60
    val dayWord = if (target.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)) "Today" else "Tomorrow"
    val amPm = if (hour24 < 12) "AM" else "PM"
    val h12 = when (val h = hour24 % 12) {
        0 -> 12
        else -> h
    }
    val timeText = "%d:%02d %s".format(Locale.getDefault(), h12, minute, amPm)
    val deltaText = if (hrs > 0) "${hrs}h ${mins}m" else "${mins}m"
    return "Next: $dayWord at $timeText (in $deltaText)"
}
