package com.adhdcompanion.focus.di

import android.content.Context
import com.adhdcompanion.focus.R
import com.adhdcompanion.focus.alarm.TaskAlarmScheduler
import com.adhdcompanion.focus.audio.FocusSoundscapeEngine
import com.adhdcompanion.focus.blocker.AndroidFocusBlockerController
import com.adhdcompanion.focus.blocker.FocusBlockerController
import com.adhdcompanion.focus.blocker.FocusLockManager
import com.adhdcompanion.focus.data.ai.ActionRouter
import com.adhdcompanion.focus.data.ai.HybridDoubtEngine
import com.adhdcompanion.focus.data.ai.LocalLiteRtEngine
import com.adhdcompanion.focus.data.ai.RateLimitManager
import com.adhdcompanion.focus.jarvis.CallAgentManager
import com.adhdcompanion.focus.jarvis.FaceAuthManager
import com.adhdcompanion.focus.jarvis.GroqWhisperTranscriber
import com.adhdcompanion.focus.jarvis.IntentFastPath
import com.adhdcompanion.focus.jarvis.JarvisActionExecutor
import com.adhdcompanion.focus.jarvis.ScreenAgentLoop
import com.adhdcompanion.focus.jarvis.SecurityGateManager
import com.adhdcompanion.focus.jarvis.VoskSttEngine
import com.adhdcompanion.focus.jarvis.WebDownloadAgent
import com.adhdcompanion.focus.data.calendar.GoogleCalendarSyncManager
import com.adhdcompanion.focus.data.local.AppDatabase
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.adhdcompanion.focus.data.remote.AuthManager
import com.adhdcompanion.focus.data.remote.FirestoreStudySyncRepository
import com.adhdcompanion.focus.data.remote.GeminiRepository
import com.adhdcompanion.focus.data.repository.BlockRepository
import com.adhdcompanion.focus.data.repository.BrainDumpRepository
import com.adhdcompanion.focus.data.repository.FirestoreStudyGroupRepository
import com.adhdcompanion.focus.data.repository.StudyGroupRepository
import com.adhdcompanion.focus.data.repository.StudyRepository
import com.adhdcompanion.focus.memory.ConversationBuffer
import com.adhdcompanion.focus.memory.MemoryFastPath
import com.adhdcompanion.focus.memory.MemoryRepository
import com.adhdcompanion.focus.memory.MemoryRetriever
import com.adhdcompanion.focus.speech.SpeechRecognitionManager
import com.adhdcompanion.focus.tts.AudioFocusCoordinator
import com.adhdcompanion.focus.tts.CueManager
import com.adhdcompanion.focus.tts.SpeechManager
import com.adhdcompanion.focus.tts.TtsManager
import com.google.firebase.firestore.FirebaseFirestore

class AppContainer(context: Context) {

    private val appContext = context.applicationContext

    val prefs: SecurePrefsManager by lazy { SecurePrefsManager(appContext) }

    val googleCalendarSyncManager: GoogleCalendarSyncManager by lazy {
        GoogleCalendarSyncManager(appContext, prefs)
    }

    val firestore: FirebaseFirestore by lazy {
        val dbId = appContext.getString(R.string.firestore_database_id)
        FirebaseFirestore.getInstance(dbId)
    }

    val authManager: AuthManager by lazy {
        AuthManager(appContext, firestore)
    }

    val focusLockManager: FocusLockManager by lazy { FocusLockManager.getInstance(appContext) }

    val focusBlockerController: FocusBlockerController by lazy {
        AndroidFocusBlockerController(appContext, focusLockManager)
    }

    val taskAlarmScheduler: TaskAlarmScheduler by lazy { TaskAlarmScheduler(appContext) }

    private val database: AppDatabase by lazy { AppDatabase.getInstance(appContext) }

    val firestoreStudySync: FirestoreStudySyncRepository by lazy {
        FirestoreStudySyncRepository(firestore)
    }

    val blockRepository: BlockRepository by lazy {
        BlockRepository(database.blockDao(), firestoreStudySync, taskAlarmScheduler)
    }

    val brainDumpRepository: BrainDumpRepository by lazy {
        BrainDumpRepository(database.brainDumpDao(), firestoreStudySync)
    }

    val studyRepository: StudyRepository by lazy {
        StudyRepository(
            subjectDao = database.studySubjectDao(),
            sessionDao = database.studySessionDao(),
            todoDao = database.studyTodoDao(),
            examGoalDao = database.examGoalDao(),
            cloudSync = firestoreStudySync
        )
    }

    val studyGroupRepository: StudyGroupRepository by lazy {
        FirestoreStudyGroupRepository(appContext, firestore)
    }

    val soundscapeEngine: FocusSoundscapeEngine by lazy {
        FocusSoundscapeEngine()
    }

    val rateLimitManager: RateLimitManager by lazy {
        RateLimitManager(prefs)
    }

    val geminiRepository: GeminiRepository by lazy {
        GeminiRepository(prefs, rateLimitManager)
    }

    val localLiteRtEngine: LocalLiteRtEngine by lazy {
        LocalLiteRtEngine(appContext)
    }

    val hybridDoubtEngine: HybridDoubtEngine by lazy {
        HybridDoubtEngine(appContext, prefs, localLiteRtEngine)
    }

    val audioFocusCoordinator: AudioFocusCoordinator by lazy {
        AudioFocusCoordinator(appContext)
    }

    val cueManager: CueManager by lazy {
        CueManager(prefs)
    }

    val intentFastPath: IntentFastPath by lazy {
        IntentFastPath(appContext)
    }

    val ttsManager: TtsManager by lazy {
        TtsManager(
            context = appContext,
            prefs = prefs,
            audioFocusCoordinator = audioFocusCoordinator,
            cueManager = cueManager
        )
    }

    val speechManager: SpeechManager by lazy {
        SpeechManager(
            context = appContext,
            geminiRepository = geminiRepository,
            prefs = prefs,
            ttsManager = ttsManager,
            audioFocusCoordinator = audioFocusCoordinator,
            cueManager = cueManager
        )
    }

    val speechRecognitionManager: SpeechRecognitionManager by lazy {
        SpeechRecognitionManager(appContext)
    }

    val actionRouter: ActionRouter by lazy {
        ActionRouter(prefs, rateLimitManager)
    }

    val webDownloadAgent: WebDownloadAgent by lazy {
        WebDownloadAgent(appContext, actionRouter)
    }

    val screenAgentLoop: ScreenAgentLoop by lazy {
        ScreenAgentLoop(appContext, prefs, webDownloadAgent)
    }

    val faceAuthManager: FaceAuthManager by lazy {
        FaceAuthManager(appContext, prefs)
    }

    val groqWhisperTranscriber: GroqWhisperTranscriber by lazy {
        GroqWhisperTranscriber(appContext, prefs, rateLimitManager)
    }

    val voskSttEngine: VoskSttEngine by lazy {
        VoskSttEngine(appContext)
    }

    val securityGateManager: SecurityGateManager by lazy {
        SecurityGateManager(appContext, prefs, speechManager)
    }

    val callAgentManager: CallAgentManager by lazy {
        CallAgentManager(appContext, prefs, securityGateManager, speechManager)
    }

    val conversationBuffer: ConversationBuffer by lazy {
        ConversationBuffer()
    }

    val memoryRepository: MemoryRepository by lazy {
        MemoryRepository(database.memoryDao())
    }

    val memoryRetriever: MemoryRetriever by lazy {
        MemoryRetriever(
            repository = memoryRepository,
            isMemoryEnabled = { prefs.memoryEnabled }
        )
    }

    val memoryFastPath: MemoryFastPath by lazy {
        MemoryFastPath(
            repository = memoryRepository,
            conversationBuffer = conversationBuffer,
            isMemoryEnabled = { prefs.memoryEnabled }
        )
    }

    val jarvisActionExecutor: JarvisActionExecutor by lazy {
        JarvisActionExecutor(
            context = appContext,
            prefs = prefs,
            webDownloadAgent = webDownloadAgent,
            screenAgentLoop = screenAgentLoop,
            speechManager = speechManager,
            securityGateManager = securityGateManager,
            callAgentManager = callAgentManager
        )
    }
}
