package com.adhdcompanion.focus.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adhdcompanion.focus.data.calendar.CalendarAccountInfo
import com.adhdcompanion.focus.data.calendar.CalendarEventItem
import com.adhdcompanion.focus.data.repository.StudyRepository
import com.adhdcompanion.focus.di.AppContainer
import com.adhdcompanion.focus.model.BlockCategory
import com.adhdcompanion.focus.model.DayBlock
import com.adhdcompanion.focus.model.EnergyLevel
import com.adhdcompanion.focus.model.ExamGoal
import com.adhdcompanion.focus.model.PlannerInput
import com.adhdcompanion.focus.model.StudySession
import com.adhdcompanion.focus.model.StudySubject
import com.adhdcompanion.focus.model.StudyTodoItem
import com.adhdcompanion.focus.model.TimelineTenMinCell
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class PlannerUiState(
    val availableHours: String = "",
    val energyLevel: EnergyLevel = EnergyLevel.MEDIUM,
    val goalsAndBlocks: String = "",
    val isGenerating: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val hasCalendarPermission: Boolean = false,
    val calendars: List<CalendarAccountInfo> = emptyList(),
    val selectedCalendar: CalendarAccountInfo? = null,
    val calendarEvents: List<CalendarEventItem> = emptyList(),
    val isSyncingCalendar: Boolean = false,
    val autoSyncCalendar: Boolean = false
)

@OptIn(ExperimentalCoroutinesApi::class)
class PlannerViewModel(private val container: AppContainer) : ViewModel() {

    private val studyRepo = container.studyRepository
    private val calendarManager = container.googleCalendarSyncManager
    private val initialTodayEpoch = container.blockRepository.todayEpoch()

    private val _selectedDayEpoch = MutableStateFlow(initialTodayEpoch)
    val selectedDayEpoch: StateFlow<Long> = _selectedDayEpoch.asStateFlow()

    private val _uiState = MutableStateFlow(
        PlannerUiState(
            hasCalendarPermission = calendarManager.hasCalendarPermissions(),
            autoSyncCalendar = container.prefs.autoSyncPlannerToCalendar
        )
    )
    val uiState: StateFlow<PlannerUiState> = _uiState.asStateFlow()

    val todaysBlocks: StateFlow<List<DayBlock>> = _selectedDayEpoch
        .flatMapLatest { epoch -> container.blockRepository.observeBlocksForDay(epoch) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val subjects: StateFlow<List<StudySubject>> = studyRepo
        .observeActiveSubjects()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val todaysSessions: StateFlow<List<StudySession>> = _selectedDayEpoch
        .flatMapLatest { epoch -> studyRepo.observeSessionsForDay(epoch) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val timelineCells: StateFlow<List<TimelineTenMinCell>> = todaysSessions
        .map { sessions -> StudyRepository.buildTenMinuteTimeline(sessions, _selectedDayEpoch.value) }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            StudyRepository.buildTenMinuteTimeline(emptyList(), initialTodayEpoch)
        )

    val todaysTodos: StateFlow<List<StudyTodoItem>> = _selectedDayEpoch
        .flatMapLatest { epoch -> studyRepo.observeTodosForDay(epoch) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val examGoals: StateFlow<List<ExamGoal>> = studyRepo
        .observeExamGoals()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch {
            studyRepo.ensureDefaultSubjects()
        }
        refreshCalendarState()
    }

    fun selectDayEpoch(dayEpoch: Long) {
        _selectedDayEpoch.value = dayEpoch
        refreshCalendarEventsOnly()
    }

    fun updateHours(value: String) {
        _uiState.value = _uiState.value.copy(availableHours = value, errorMessage = null)
    }

    fun updateEnergy(value: EnergyLevel) {
        _uiState.value = _uiState.value.copy(energyLevel = value)
    }

    fun updateGoals(value: String) {
        _uiState.value = _uiState.value.copy(goalsAndBlocks = value, errorMessage = null)
    }

    fun clearStatus() {
        _uiState.value = _uiState.value.copy(statusMessage = null, errorMessage = null)
    }

    fun addTodo(subject: StudySubject?, title: String, estimatedMinutes: Int) {
        if (title.isBlank()) return
        val epoch = _selectedDayEpoch.value
        viewModelScope.launch {
            studyRepo.addTodo(subject, title, estimatedMinutes, dayEpoch = epoch)
        }
    }

    fun toggleTodo(item: StudyTodoItem) {
        viewModelScope.launch {
            studyRepo.toggleTodo(item)
        }
    }

    fun deleteTodo(item: StudyTodoItem) {
        viewModelScope.launch {
            studyRepo.deleteTodo(item)
        }
    }

    fun saveExamGoal(title: String, targetDateEpoch: Long, targetDailyMinutes: Int) {
        if (title.isBlank()) return
        viewModelScope.launch {
            val goal = ExamGoal(
                title = title.trim(),
                targetDateEpoch = targetDateEpoch,
                targetDailyMinutes = targetDailyMinutes.coerceIn(30, 720)
            )
            studyRepo.upsertExamGoal(goal)
            if (container.prefs.autoSyncPlannerToCalendar && calendarManager.hasWritePermission()) {
                calendarManager.syncExamGoalToCalendar(goal)
            }
        }
    }

    fun deleteExamGoal(goal: ExamGoal) {
        viewModelScope.launch {
            studyRepo.deleteExamGoal(goal)
        }
    }

    fun generatePlan(replaceExisting: Boolean = false) {
        val state = _uiState.value
        if (state.availableHours.isBlank() || state.goalsAndBlocks.isBlank()) {
            _uiState.value = state.copy(errorMessage = "Fill in your available hours and goals first.")
            return
        }
        if (!container.prefs.hasApiKey()) {
            _uiState.value = state.copy(errorMessage = "Add your Gemini API key in Settings first.")
            return
        }

        val targetEpoch = _selectedDayEpoch.value
        val existingCount = todaysBlocks.value.size

        viewModelScope.launch {
            _uiState.value = state.copy(isGenerating = true, errorMessage = null, statusMessage = null)
            val input = PlannerInput(
                availableHours = state.availableHours,
                energyLevel = state.energyLevel,
                goalsAndBlocks = state.goalsAndBlocks
            )
            container.geminiRepository.generateDayPlan(input)
                .onSuccess { blocks ->
                    if (replaceExisting || existingCount == 0) {
                        container.blockRepository.replaceDayPlan(blocks, targetEpoch)
                    } else {
                        container.blockRepository.appendDayBlocks(blocks, targetEpoch)
                    }
                    var statusMsg = if (replaceExisting || existingCount == 0) {
                        "Saved ${blocks.size} schedules to this day."
                    } else {
                        "Appended ${blocks.size} schedules (total ${existingCount + blocks.size})."
                    }
                    if (container.prefs.autoSyncPlannerToCalendar && calendarManager.hasWritePermission()) {
                        calendarManager.syncBlocksToCalendar(targetEpoch, blocks)
                            .onSuccess { synced ->
                                statusMsg += " Synced $synced to Google Calendar."
                            }
                    }
                    _uiState.value = _uiState.value.copy(
                        isGenerating = false,
                        statusMessage = statusMsg
                    )
                }
                .onFailure { error ->
                    _uiState.value = _uiState.value.copy(
                        isGenerating = false,
                        errorMessage = error.message ?: "Couldn't generate a plan. Check your connection and API key."
                    )
                }
        }
    }

    fun saveBlock(
        existing: DayBlock?,
        title: String,
        why: String,
        microStep: String,
        startMinuteOfDay: Int,
        durationMinutes: Int,
        category: BlockCategory,
        isDecompressionBuffer: Boolean
    ) {
        if (title.isBlank()) return
        val targetEpoch = _selectedDayEpoch.value
        viewModelScope.launch {
            val block = DayBlock(
                id = existing?.id ?: 0L,
                title = title.trim(),
                why = why.trim(),
                microStep = microStep.trim(),
                startMinuteOfDay = startMinuteOfDay.coerceIn(0, 23 * 60 + 59),
                durationMinutes = durationMinutes.coerceIn(5, 720),
                category = category,
                isDecompressionBuffer = isDecompressionBuffer,
                isCompleted = existing?.isCompleted ?: false
            )
            val savedId = container.blockRepository.upsertBlock(block, targetEpoch)
            val savedBlock = block.copy(id = savedId)
            if (container.prefs.autoSyncPlannerToCalendar && calendarManager.hasWritePermission()) {
                calendarManager.syncBlocksToCalendar(targetEpoch, listOf(savedBlock))
            }
            _uiState.value = _uiState.value.copy(
                statusMessage = if (existing == null) "Schedule added." else "Schedule updated.",
                errorMessage = null
            )
        }
    }

    fun deleteBlock(block: DayBlock) {
        val targetEpoch = _selectedDayEpoch.value
        viewModelScope.launch { container.blockRepository.deleteBlock(block, targetEpoch) }
    }

    fun toggleCompleted(block: DayBlock) {
        val targetEpoch = _selectedDayEpoch.value
        viewModelScope.launch {
            if (!block.isCompleted) {
                container.blockRepository.markCompleted(block, targetEpoch)
            } else {
                container.blockRepository.upsertBlock(block.copy(isCompleted = false), targetEpoch)
            }
        }
    }

    // ---------------------------------------------------------------
    // Google Calendar Sync
    // ---------------------------------------------------------------

    fun refreshCalendarState() {
        val hasPerm = calendarManager.hasCalendarPermissions()
        val hasRead = calendarManager.hasReadPermission()
        _uiState.value = _uiState.value.copy(
            hasCalendarPermission = hasPerm,
            autoSyncCalendar = container.prefs.autoSyncPlannerToCalendar
        )
        if (!hasRead) {
            _uiState.value = _uiState.value.copy(
                calendars = emptyList(),
                selectedCalendar = null,
                calendarEvents = emptyList()
            )
            return
        }
        viewModelScope.launch {
            val cals = calendarManager.getAvailableCalendars()
            val preferred = calendarManager.resolvePreferredCalendar()
            val events = calendarManager.fetchEventsForRange(
                startEpochDay = _selectedDayEpoch.value,
                daysCount = 1,
                calendarIdFilter = preferred?.calendarId
            )
            _uiState.value = _uiState.value.copy(
                hasCalendarPermission = calendarManager.hasCalendarPermissions(),
                calendars = cals,
                selectedCalendar = preferred,
                calendarEvents = events
            )
        }
    }

    private fun refreshCalendarEventsOnly() {
        if (!calendarManager.hasReadPermission()) return
        val selectedId = _uiState.value.selectedCalendar?.calendarId
        viewModelScope.launch {
            val events = calendarManager.fetchEventsForRange(
                startEpochDay = _selectedDayEpoch.value,
                daysCount = 1,
                calendarIdFilter = selectedId
            )
            _uiState.value = _uiState.value.copy(calendarEvents = events)
        }
    }

    fun selectCalendar(calendar: CalendarAccountInfo) {
        calendarManager.selectCalendar(calendar)
        _uiState.value = _uiState.value.copy(selectedCalendar = calendar)
        refreshCalendarEventsOnly()
    }

    fun setAutoSyncCalendar(enabled: Boolean) {
        container.prefs.autoSyncPlannerToCalendar = enabled
        _uiState.value = _uiState.value.copy(autoSyncCalendar = enabled)
    }

    fun importCalendarEventsForSelectedDay() {
        if (!calendarManager.hasReadPermission()) {
            _uiState.value = _uiState.value.copy(errorMessage = "Grant Calendar permission to import Google Calendar events.")
            return
        }
        val targetEpoch = _selectedDayEpoch.value
        val selectedCalId = _uiState.value.selectedCalendar?.calendarId
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSyncingCalendar = true, errorMessage = null)
            val events = calendarManager.fetchEventsForRange(targetEpoch, daysCount = 1, calendarIdFilter = selectedCalId)
            val existing = container.blockRepository.getBlocksForDay(targetEpoch)
            val existingKeys = existing.map { "${it.startMinuteOfDay}_${it.title.lowercase()}" }.toSet()
            val toImport = events.mapNotNull { ev ->
                calendarManager.calendarEventToDayBlock(ev, targetEpoch)
            }.filter { block ->
                "${block.startMinuteOfDay}_${block.title.lowercase()}" !in existingKeys
            }
            if (toImport.isNotEmpty()) {
                container.blockRepository.appendDayBlocks(toImport, targetEpoch)
            }
            _uiState.value = _uiState.value.copy(
                isSyncingCalendar = false,
                calendarEvents = events,
                statusMessage = if (toImport.isNotEmpty()) {
                    "Imported ${toImport.size} Google Calendar events."
                } else if (events.isEmpty()) {
                    "No Google Calendar events found for this day."
                } else {
                    "All ${events.size} Calendar events are already in your schedule."
                }
            )
        }
    }

    fun importSingleCalendarEvent(event: CalendarEventItem) {
        val targetEpoch = _selectedDayEpoch.value
        val block = calendarManager.calendarEventToDayBlock(event, targetEpoch) ?: return
        viewModelScope.launch {
            container.blockRepository.appendDayBlocks(listOf(block), targetEpoch)
            _uiState.value = _uiState.value.copy(
                statusMessage = "Imported \"${block.title}\" into schedule.",
                errorMessage = null
            )
        }
    }

    fun syncSelectedDayToGoogleCalendar() {
        if (!calendarManager.hasWritePermission()) {
            _uiState.value = _uiState.value.copy(errorMessage = "Grant Calendar permission to sync schedules.")
            return
        }
        val targetEpoch = _selectedDayEpoch.value
        val blocks = todaysBlocks.value
        if (blocks.isEmpty()) {
            _uiState.value = _uiState.value.copy(statusMessage = "No schedules on this day to sync yet.")
            return
        }
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSyncingCalendar = true, errorMessage = null)
            calendarManager.syncBlocksToCalendar(
                dayEpoch = targetEpoch,
                blocks = blocks,
                calendarIdOverride = _uiState.value.selectedCalendar?.calendarId
            ).onSuccess { count ->
                val refreshed = calendarManager.fetchEventsForRange(
                    startEpochDay = targetEpoch,
                    daysCount = 1,
                    calendarIdFilter = _uiState.value.selectedCalendar?.calendarId
                )
                _uiState.value = _uiState.value.copy(
                    isSyncingCalendar = false,
                    calendarEvents = refreshed,
                    statusMessage = "Synced all $count schedules to Google Calendar."
                )
            }.onFailure { err ->
                _uiState.value = _uiState.value.copy(
                    isSyncingCalendar = false,
                    errorMessage = err.message ?: "Could not sync to Google Calendar."
                )
            }
        }
    }

    fun syncExamGoalToGoogleCalendar(goal: ExamGoal) {
        if (!calendarManager.hasWritePermission()) {
            _uiState.value = _uiState.value.copy(errorMessage = "Grant Calendar permission to export Exam Goal.")
            return
        }
        viewModelScope.launch {
            calendarManager.syncExamGoalToCalendar(goal, _uiState.value.selectedCalendar?.calendarId)
                .onSuccess {
                    _uiState.value = _uiState.value.copy(statusMessage = "Added '${goal.title}' D-Day to Google Calendar.")
                }
                .onFailure { err ->
                    _uiState.value = _uiState.value.copy(errorMessage = err.message ?: "Failed to sync goal.")
                }
        }
    }
}
