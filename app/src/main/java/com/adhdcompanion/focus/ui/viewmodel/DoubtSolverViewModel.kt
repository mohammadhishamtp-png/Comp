package com.adhdcompanion.focus.ui.viewmodel

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adhdcompanion.focus.data.ai.ActionRouteResult
import com.adhdcompanion.focus.data.ai.DoubtBackend
import com.adhdcompanion.focus.data.ai.HybridDoubtEvent
import com.adhdcompanion.focus.data.ai.JarvisActionType
import com.adhdcompanion.focus.data.ai.LocalModelInfo
import com.adhdcompanion.focus.di.AppContainer
import com.adhdcompanion.focus.jarvis.FaceAuthResult
import com.adhdcompanion.focus.jarvis.JarvisAccessibilityService
import com.adhdcompanion.focus.jarvis.JarvisActionExecutor
import com.adhdcompanion.focus.jarvis.JarvisAgentBus
import com.adhdcompanion.focus.jarvis.JarvisForegroundService
import java.util.Locale
import com.adhdcompanion.focus.memory.ConversationBuffer
import com.adhdcompanion.focus.memory.MemoryFastPath
import com.adhdcompanion.focus.model.BlockCategory
import com.adhdcompanion.focus.model.DoubtSolution
import com.adhdcompanion.focus.model.EnergyLevel
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class DoubtSolverUiState(
    val doubtText: String = "",
    val subjectText: String = "",
    val energyLevel: EnergyLevel? = EnergyLevel.MEDIUM,
    val attachedImageUri: Uri? = null,
    val localModelInfo: LocalModelInfo = LocalModelInfo(),
    val isImportingModel: Boolean = false,
    val isListening: Boolean = false,
    val isLoading: Boolean = false,
    val isSpeaking: Boolean = false,
    val activeBackend: DoubtBackend? = null,
    val statusMessage: String? = null,
    val streamingText: String = "",
    val solution: DoubtSolution? = null,
    val statusNote: String? = null,
    val needsOfflineModel: Boolean = false,
    val actionFeedback: String? = null,
    val errorMessage: String? = null,
    val isVoiceCommandListening: Boolean = false,
    val isVoiceCommandRouting: Boolean = false,
    val jarvisAccessibilityEnabled: Boolean = false,
    val jarvisLastAction: JarvisActionType? = null,
    val jarvisLastReply: String? = null,
    val jarvisNeedsAccessibility: Boolean = false
)

class DoubtSolverViewModel(private val container: AppContainer) : ViewModel() {

    private val _uiState = MutableStateFlow(
        DoubtSolverUiState(localModelInfo = container.localLiteRtEngine.getModelInfo())
    )
    val uiState: StateFlow<DoubtSolverUiState> = _uiState.asStateFlow()

    private var activeGenerationJob: Job? = null
    private val turnCounter = AtomicLong(1000L)

    fun refreshLocalModelInfo() {
        _uiState.value = _uiState.value.copy(
            localModelInfo = container.localLiteRtEngine.getModelInfo()
        )
    }

    fun refreshJarvisAccessibilityState(context: Context) {
        val enabled = JarvisAccessibilityService.isServiceEnabled(context)
        _uiState.value = _uiState.value.copy(
            jarvisAccessibilityEnabled = enabled,
            jarvisNeedsAccessibility = if (enabled) false else _uiState.value.jarvisNeedsAccessibility
        )
    }

    fun startVoiceCommand(faceVerifier: (suspend () -> FaceAuthResult)? = null) {
        if (!container.speechRecognitionManager.isAvailable()) {
            _uiState.value = _uiState.value.copy(
                errorMessage = "Speech recognition isn't available on this device."
            )
            return
        }
        container.speechManager.stop()
        _uiState.value = _uiState.value.copy(
            errorMessage = null,
            jarvisLastReply = null,
            jarvisLastAction = null,
            jarvisNeedsAccessibility = false
        )
        container.speechRecognitionManager.startListening(
            onResult = { spokenText ->
                _uiState.value = _uiState.value.copy(
                    isVoiceCommandListening = false,
                    doubtText = spokenText
                )
                handleVoiceCommand(spokenText, faceVerifier)
            },
            onError = { message ->
                _uiState.value = _uiState.value.copy(
                    isVoiceCommandListening = false,
                    errorMessage = message
                )
            },
            onListeningStateChanged = { listening ->
                _uiState.value = _uiState.value.copy(isVoiceCommandListening = listening)
            }
        )
    }

    fun stopVoiceCommand() {
        container.speechRecognitionManager.stopListening()
        _uiState.value = _uiState.value.copy(isVoiceCommandListening = false)
    }

    fun stopActiveAgent(context: Context) {
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        container.speechManager.stop()
        JarvisForegroundService.sendStopAgent(context)
        _uiState.value = _uiState.value.copy(
            isVoiceCommandRouting = false,
            isVoiceCommandListening = false,
            isSpeaking = false,
            statusMessage = null,
            jarvisLastReply = "Stopped."
        )
    }

    private fun handleVoiceCommand(
        spokenText: String,
        faceVerifier: (suspend () -> FaceAuthResult)? = null
    ) {
        val low = spokenText.lowercase(Locale.ROOT).trim()
        if (STOP_PHRASES.any { low == it || low.startsWith("$it ") }) {
            JarvisAgentBus.requestStop()
            container.speechManager.stop()
            _uiState.value = _uiState.value.copy(
                isVoiceCommandRouting = false,
                statusMessage = null,
                jarvisLastReply = "Stopped.",
                isSpeaking = true
            )
            container.speechManager.speakSmart("Stopped.", forceLocal = true) {
                _uiState.value = _uiState.value.copy(isSpeaking = false)
            }
            return
        }

        activeGenerationJob?.cancel()
        activeGenerationJob = viewModelScope.launch {
            JarvisAgentBus.clearStop()
            _uiState.value = _uiState.value.copy(
                isVoiceCommandRouting = true,
                statusMessage = "Routing voice command...",
                errorMessage = null
            )

            val turnId = turnCounter.incrementAndGet()

            when (val memResult = container.memoryFastPath.tryHandle(spokenText)) {
                is MemoryFastPath.MemoryFastPathResult.Handled -> {
                    _uiState.value = _uiState.value.copy(
                        isVoiceCommandRouting = false,
                        statusMessage = null,
                        jarvisLastAction = null,
                        jarvisLastReply = memResult.spokenReply,
                        isSpeaking = true
                    )
                    container.speechManager.speakSmart(memResult.spokenReply, forceLocal = true) {
                        _uiState.value = _uiState.value.copy(isSpeaking = false)
                    }
                    return@launch
                }
                MemoryFastPath.MemoryFastPathResult.NotMatched -> Unit
            }

            val history = container.conversationBuffer.formatForPrompt()
                .ifBlank { JarvisAgentBus.getFormattedHistory() }
            val memoryBlock = container.memoryRetriever.retrieveBlock(spokenText).block
            when (val routeResult = container.actionRouter.route(spokenText, historySummary = history, memoryBlock = memoryBlock)) {
                is ActionRouteResult.Action -> {
                    val faceCheck = if (
                        container.prefs.autoExecuteMode &&
                        container.faceAuthManager.canAutoVerifyWithoutUi() &&
                        faceVerifier != null &&
                        routeResult.command.action in JarvisActionExecutor.SENSITIVE_ACTIONS
                    ) {
                        faceVerifier()
                    } else {
                        null
                    }
                    val execResult = container.jarvisActionExecutor.execute(
                        command = routeResult.command,
                        faceCheckOverride = faceCheck,
                        onSpeakUpdate = { update ->
                            container.speechManager.speakSmart(update, forceLocal = true)
                        }
                    )
                    JarvisAgentBus.recordTurn(spokenText, execResult.spokenReply)
                    container.conversationBuffer.recordTurn(turnId, spokenText, execResult.spokenReply)
                    _uiState.value = _uiState.value.copy(
                        isVoiceCommandRouting = false,
                        statusMessage = null,
                        activeBackend = DoubtBackend.GROQ_GPT_OSS,
                        jarvisLastAction = execResult.action,
                        jarvisLastReply = execResult.spokenReply,
                        jarvisNeedsAccessibility = execResult.needsAccessibilitySettings,
                        isSpeaking = true
                    )
                    container.speechManager.speakSmart(execResult.spokenReply) {
                        _uiState.value = _uiState.value.copy(isSpeaking = false)
                    }
                }

                is ActionRouteResult.PlainText -> {
                    JarvisAgentBus.recordTurn(spokenText, routeResult.text)
                    container.conversationBuffer.recordTurn(turnId, spokenText, routeResult.text)
                    _uiState.value = _uiState.value.copy(
                        isVoiceCommandRouting = false,
                        statusMessage = null,
                        activeBackend = DoubtBackend.GROQ_GPT_OSS,
                        streamingText = routeResult.text,
                        solution = DoubtSolution(
                            coreIntuition = routeResult.text,
                            stepByStep = emptyList(),
                            twoMinuteMicroStep = "Ask another question or tap the mic for a quick command."
                        ),
                        jarvisLastAction = null,
                        jarvisLastReply = null,
                        isSpeaking = true
                    )
                    container.speechManager.speakSmart(routeResult.text) {
                        _uiState.value = _uiState.value.copy(isSpeaking = false)
                    }
                }

                is ActionRouteResult.Unavailable -> {
                    _uiState.value = _uiState.value.copy(
                        isVoiceCommandRouting = false,
                        statusMessage = null
                    )
                    solveDoubt()
                }
            }
        }
    }

    private companion object {
        val STOP_PHRASES = listOf("stop", "stop agent", "cancel", "abort", "halt")
    }

    fun updateDoubtText(text: String) {
        _uiState.value = _uiState.value.copy(doubtText = text, errorMessage = null)
    }

    fun updateSubjectText(text: String) {
        _uiState.value = _uiState.value.copy(subjectText = text)
    }

    fun updateEnergyLevel(level: EnergyLevel?) {
        _uiState.value = _uiState.value.copy(energyLevel = level)
    }

    fun attachImage(uri: Uri?) {
        _uiState.value = _uiState.value.copy(attachedImageUri = uri, errorMessage = null)
    }

    fun importOfflineModel(uri: Uri) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isImportingModel = true,
                errorMessage = null,
                actionFeedback = null
            )
            container.localLiteRtEngine.importModelFromUri(uri)
                .onSuccess { info ->
                    _uiState.value = _uiState.value.copy(
                        isImportingModel = false,
                        localModelInfo = info,
                        needsOfflineModel = false,
                        actionFeedback = "Offline model ready: ${info.fileName} • ${info.formattedSize}"
                    )
                }
                .onFailure { err ->
                    _uiState.value = _uiState.value.copy(
                        isImportingModel = false,
                        errorMessage = err.message ?: "Failed to import .litertlm model file."
                    )
                }
        }
    }

    fun startVoiceInput() {
        if (!container.speechRecognitionManager.isAvailable()) {
            _uiState.value = _uiState.value.copy(errorMessage = "Voice input isn't available on this device.")
            return
        }
        container.speechRecognitionManager.startListening(
            onResult = { text ->
                _uiState.value = _uiState.value.copy(doubtText = text, isListening = false)
            },
            onError = { message ->
                _uiState.value = _uiState.value.copy(errorMessage = message, isListening = false)
            },
            onListeningStateChanged = { listening ->
                _uiState.value = _uiState.value.copy(isListening = listening)
            }
        )
    }

    fun stopVoiceInput() {
        container.speechRecognitionManager.stopListening()
        _uiState.value = _uiState.value.copy(isListening = false)
    }

    fun solveDoubt() {
        val state = _uiState.value
        val promptText = state.doubtText.trim().ifBlank {
            if (state.attachedImageUri != null) "Explain what is shown in this study image step by step." else ""
        }
        if (promptText.isBlank()) {
            _uiState.value = state.copy(errorMessage = "Enter a doubt or attach a study photo first.")
            return
        }

        activeGenerationJob?.cancel()
        activeGenerationJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isLoading = true,
                errorMessage = null,
                actionFeedback = null,
                statusNote = null,
                needsOfflineModel = false,
                streamingText = "",
                solution = null,
                activeBackend = null,
                statusMessage = "Routing request..."
            )

            val turnId = turnCounter.incrementAndGet()
            val conversationContext = container.conversationBuffer.formatForPrompt(
                maxChars = if (container.hybridDoubtEngine.isOnline()) {
                    ConversationBuffer.DEFAULT_MAX_CHARS
                } else {
                    ConversationBuffer.OFFLINE_MAX_CHARS
                }
            )
            val memoryBlock = container.memoryRetriever.retrieveBlock(promptText).block

            container.hybridDoubtEngine.solveDoubtStream(
                doubt = promptText,
                subject = state.subjectText.trim().ifBlank { null },
                energyLevel = state.energyLevel,
                imageUri = state.attachedImageUri,
                conversationContext = conversationContext,
                memoryBlock = memoryBlock
            ).collect { event ->
                when (event) {
                    is HybridDoubtEvent.Status -> {
                        _uiState.value = _uiState.value.copy(
                            activeBackend = event.backend,
                            statusMessage = event.message
                        )
                    }

                    is HybridDoubtEvent.Delta -> {
                        _uiState.value = _uiState.value.copy(
                            activeBackend = event.backend,
                            streamingText = event.fullText,
                            statusMessage = null
                        )
                    }

                    is HybridDoubtEvent.Completed -> {
                        container.conversationBuffer.recordTurn(turnId, promptText, event.fullText)
                        _uiState.value = _uiState.value.copy(
                            isLoading = false,
                            activeBackend = event.backend,
                            streamingText = event.fullText,
                            solution = event.solution,
                            statusNote = event.note,
                            statusMessage = null,
                            needsOfflineModel = false
                        )
                    }

                    is HybridDoubtEvent.Error -> {
                        _uiState.value = _uiState.value.copy(
                            isLoading = false,
                            statusMessage = null,
                            errorMessage = event.message,
                            needsOfflineModel = event.needsOfflineModel
                        )
                    }
                }
            }
        }
    }

    fun cancelGeneration() {
        activeGenerationJob?.cancel()
        activeGenerationJob = null
        viewModelScope.launch {
            container.localLiteRtEngine.cancelGeneration()
        }
        _uiState.value = _uiState.value.copy(
            isLoading = false,
            statusMessage = null
        )
    }

    fun speakSolution() {
        val sol = _uiState.value.solution ?: return
        val spokenText = buildString {
            append("Core intuition: ${sol.coreIntuition}. ")
            if (sol.stepByStep.isNotEmpty()) {
                append("Step by step: ")
                sol.stepByStep.forEachIndexed { index, step ->
                    append("Step ${index + 1}: $step. ")
                }
            }
            append("Your two-minute practice micro-step: ${sol.twoMinuteMicroStep}.")
        }
        _uiState.value = _uiState.value.copy(isSpeaking = true)
        container.speechManager.speak(spokenText) {
            _uiState.value = _uiState.value.copy(isSpeaking = false)
        }
    }

    fun stopSpeaking() {
        container.speechManager.stop(reason = "user_stop", caller = "DoubtSolverViewModel.stopSpeaking")
        _uiState.value = _uiState.value.copy(isSpeaking = false)
    }

    fun sendMicroStepToDump() {
        val sol = _uiState.value.solution ?: return
        val prefix = _uiState.value.subjectText.trim().takeIf { it.isNotBlank() }?.let { "[$it] " } ?: ""
        viewModelScope.launch {
            container.brainDumpRepository.quickCapture("${prefix}Practice: ${sol.twoMinuteMicroStep}")
            _uiState.value = _uiState.value.copy(actionFeedback = "Micro-step saved to Brain Dump.")
        }
    }

    fun sendMicroStepToSchedule() {
        val sol = _uiState.value.solution ?: return
        val subject = _uiState.value.subjectText.trim().ifBlank { "Doubt practice" }
        viewModelScope.launch {
            container.blockRepository.addQuickMicroStepBlock(
                title = "Practice: $subject",
                why = "Lock in the concept while it's fresh.",
                microStep = sol.twoMinuteMicroStep,
                durationMinutes = 10,
                category = BlockCategory.STUDY
            )
            _uiState.value = _uiState.value.copy(actionFeedback = "Micro-step added to today's schedule.")
        }
    }

    fun reset() {
        cancelGeneration()
        container.speechManager.stop()
        _uiState.value = DoubtSolverUiState(
            localModelInfo = container.localLiteRtEngine.getModelInfo()
        )
    }

    override fun onCleared() {
        activeGenerationJob?.cancel()
        super.onCleared()
    }
}
