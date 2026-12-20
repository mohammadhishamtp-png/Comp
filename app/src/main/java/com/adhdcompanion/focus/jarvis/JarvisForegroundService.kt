package com.adhdcompanion.focus.jarvis

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.adhdcompanion.focus.App
import com.adhdcompanion.focus.MainActivity
import com.adhdcompanion.focus.R
import com.adhdcompanion.focus.data.ai.ActionRouteResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Continuous zero-break foreground voice listener (`FOREGROUND_SERVICE_MICROPHONE`)
 * optimized for Hisham's 4GB RAM Redmi Pad SE 4G.
 *
 * Features:
 * - Immediately re-arms SpeechRecognizer in `onResults`, `onError` (ignoring NO_MATCH/TIMEOUT silently),
 *   and after TTS `onDone`.
 * - Barge-in: speaking or tapping the floating mic pill stops TTS immediately and captures the new command.
 * - Global STOP AGENT kill-switch via notification action or voice ("stop", "cancel", "stop agent").
 * - Feeds 6-turn rolling context from [JarvisAgentBus] into `ActionRouter`.
 */
class JarvisForegroundService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var recognizer: SpeechRecognizer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeCommandJob: Job? = null
    private var isServiceActive = false
    private var isRestartScheduled = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        acquireWakeLock()
        JarvisAgentBus.registerActiveAgentCanceller {
            activeCommandJob?.cancel()
            activeCommandJob = null
            val container = (application as App).container
            container.speechManager.stop()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_AGENT -> {
                JarvisAgentBus.requestStop()
                val container = (application as App).container
                container.speechManager.speakNativeOnly("Stopped, Hisham.") {
                    scheduleRearm(180L)
                }
                return START_STICKY
            }
            ACTION_STOP_SERVICE -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_BARGE_IN -> {
                triggerBargeIn()
                return START_STICKY
            }
        }

        if (!hasRecordAudioPermission()) {
            JarvisAgentBus.updateState {
                it.copy(
                    isServiceRunning = false,
                    statusText = "Microphone permission needed, Hisham."
                )
            }
            stopSelf()
            return START_NOT_STICKY
        }

        startAsMicrophoneForeground()
        isServiceActive = true
        JarvisAgentBus.updateState {
            it.copy(isServiceRunning = true, statusText = "Listening continuously, Hisham.")
        }
        startListeningNow()
        return START_STICKY
    }

    private fun startAsMicrophoneForeground() {
        val notification = buildNotification("Listening continuously for Hisham…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun triggerBargeIn() {
        val container = (application as App).container
        container.speechManager.stop()
        JarvisAgentBus.updateState { it.copy(isSpeaking = false, statusText = "Listening, Hisham…") }
        startListeningNow()
    }

    private fun startListeningNow() {
        if (!isServiceActive || !SpeechRecognizer.isRecognitionAvailable(this)) return
        isRestartScheduled = false
        destroyRecognizer()

        val rec = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                JarvisAgentBus.updateState { it.copy(isListening = true) }
            }

            override fun onBeginningOfSpeech() {
                val container = (application as App).container
                if (JarvisAgentBus.state.value.isSpeaking) {
                    container.speechManager.stop()
                    JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
                }
            }

            override fun onResults(results: Bundle?) {
                JarvisAgentBus.updateState { it.copy(isListening = false) }
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotBlank()) {
                    handleRecognizedUtterance(text)
                } else {
                    scheduleRearm(150L)
                }
            }

            override fun onError(error: Int) {
                JarvisAgentBus.updateState { it.copy(isListening = false) }
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> scheduleRearm(150L)
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> stopSelfCleanly()
                    else -> scheduleRearm(350L)
                }
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                JarvisAgentBus.updateState { it.copy(isListening = false) }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                if (partial.isNotBlank() && JarvisAgentBus.state.value.isSpeaking) {
                    (application as App).container.speechManager.stop()
                    JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching { rec.startListening(intent) }
            .onFailure { scheduleRearm(400L) }
    }

    private fun handleRecognizedUtterance(utterance: String) {
        val low = utterance.lowercase(Locale.ROOT).trim()
        if (STOP_PHRASES.any { low == it || low.startsWith("$it ") }) {
            JarvisAgentBus.requestStop()
            speakThenRearm("Stopped, Hisham.")
            return
        }

        val container = (application as App).container
        activeCommandJob?.cancel()
        activeCommandJob = serviceScope.launch {
            JarvisAgentBus.clearStop()
            JarvisAgentBus.updateState {
                it.copy(isRouting = true, statusText = "Thinking, Hisham…")
            }

            val history = JarvisAgentBus.getFormattedHistory()
            when (val route = container.actionRouter.route(utterance, historySummary = history)) {
                is ActionRouteResult.Action -> {
                    val result = container.jarvisActionExecutor.execute(
                        command = route.command,
                        onSpeakUpdate = { updateText ->
                            container.speechManager.speakNativeOnly(updateText)
                        }
                    )
                    JarvisAgentBus.recordTurn(utterance, result.spokenReply)
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = result.action.wireName,
                            lastReply = result.spokenReply,
                            needsAccessibility = result.needsAccessibilitySettings,
                            statusText = result.spokenReply
                        )
                    }
                    speakThenRearm(result.spokenReply)
                }

                is ActionRouteResult.PlainText -> {
                    JarvisAgentBus.recordTurn(utterance, route.text)
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = null,
                            lastReply = route.text,
                            statusText = route.text
                        )
                    }
                    speakThenRearm(route.text)
                }

                is ActionRouteResult.Unavailable -> {
                    val msg = "I'm having trouble connecting right now, Hisham."
                    JarvisAgentBus.updateState {
                        it.copy(isRouting = false, statusText = msg)
                    }
                    speakThenRearm(msg)
                }
            }
        }
    }

    private fun speakThenRearm(text: String) {
        val container = (application as App).container
        JarvisAgentBus.updateState { it.copy(isSpeaking = true) }
        container.speechManager.speakNativeOnly(text) {
            JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
            scheduleRearm(120L)
        }
    }

    private fun scheduleRearm(delayMs: Long) {
        if (!isServiceActive || isRestartScheduled) return
        isRestartScheduled = true
        mainHandler.postDelayed({
            isRestartScheduled = false
            if (isServiceActive) startListeningNow()
        }, delayMs)
    }

    private fun destroyRecognizer() {
        recognizer?.let { rec ->
            runCatching { rec.stopListening() }
            runCatching { rec.destroy() }
        }
        recognizer = null
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kairos::JarvisVoiceWakeLock").apply {
            setReferenceCounted(false)
            acquire(10 * 60 * 1000L)
        }
    }

    private fun stopSelfCleanly() {
        isServiceActive = false
        JarvisAgentBus.requestStop()
        destroyRecognizer()
        JarvisAgentBus.updateState {
            it.copy(isServiceRunning = false, isListening = false, isSpeaking = false)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Kairos Voice Assistant",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Continuous voice listener and STOP AGENT control for Hisham."
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(status: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAgentIntent = PendingIntent.getService(
            this, 1,
            Intent(this, JarvisForegroundService::class.java).apply { action = ACTION_STOP_AGENT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopServiceIntent = PendingIntent.getService(
            this, 2,
            Intent(this, JarvisForegroundService::class.java).apply { action = ACTION_STOP_SERVICE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Kairos Voice Active")
            .setContentText(status)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "STOP AGENT", stopAgentIntent)
            .addAction(0, "Stop Mic", stopServiceIntent)
            .build()
    }

    override fun onDestroy() {
        isServiceActive = false
        mainHandler.removeCallbacksAndMessages(null)
        destroyRecognizer()
        activeCommandJob?.cancel()
        serviceScope.cancel()
        JarvisAgentBus.registerActiveAgentCanceller(null)
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
        JarvisAgentBus.updateState {
            it.copy(isServiceRunning = false, isListening = false, isSpeaking = false)
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "kairos_jarvis_voice"
        private const val NOTIFICATION_ID = 4207
        const val ACTION_STOP_AGENT = "com.adhdcompanion.focus.ACTION_STOP_AGENT"
        const val ACTION_STOP_SERVICE = "com.adhdcompanion.focus.ACTION_STOP_SERVICE"
        const val ACTION_BARGE_IN = "com.adhdcompanion.focus.ACTION_BARGE_IN"

        private val STOP_PHRASES = listOf("stop", "stop agent", "cancel", "abort", "halt")

        fun start(context: Context) {
            val intent = Intent(context, JarvisForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, JarvisForegroundService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            runCatching { context.startService(intent) }
        }

        fun sendBargeIn(context: Context) {
            val intent = Intent(context, JarvisForegroundService::class.java).apply {
                action = ACTION_BARGE_IN
            }
            runCatching { context.startService(intent) }
        }

        fun sendStopAgent(context: Context) {
            JarvisAgentBus.requestStop()
            val intent = Intent(context, JarvisForegroundService::class.java).apply {
                action = ACTION_STOP_AGENT
            }
            runCatching { context.startService(intent) }
        }
    }
}
