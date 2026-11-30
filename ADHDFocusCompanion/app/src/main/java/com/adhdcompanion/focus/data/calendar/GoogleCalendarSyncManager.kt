package com.adhdcompanion.focus.data.calendar

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.adhdcompanion.focus.model.BlockCategory
import com.adhdcompanion.focus.model.DayBlock
import com.adhdcompanion.focus.model.ExamGoal
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone

data class CalendarAccountInfo(
    val calendarId: Long,
    val displayName: String,
    val accountName: String,
    val accountType: String,
    val colorInt: Int,
    val isPrimary: Boolean,
    val isGoogleAccount: Boolean
)

data class CalendarEventItem(
    val eventId: Long,
    val calendarId: Long,
    val title: String,
    val description: String,
    val startMillis: Long,
    val endMillis: Long,
    val allDay: Boolean,
    val location: String
)

/**
 * Two-way Google Calendar integration using Android's Calendar Provider (CalendarContract)
 * synced directly with the user's on-device Google accounts, plus Intent deep-link fallback.
 */
class GoogleCalendarSyncManager(
    context: Context,
    private val prefs: SecurePrefsManager
) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val syncPrefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()

    fun hasReadPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_CALENDAR
        ) == PackageManager.PERMISSION_GRANTED

    fun hasWritePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_CALENDAR
        ) == PackageManager.PERMISSION_GRANTED

    fun hasCalendarPermissions(): Boolean = hasReadPermission() && hasWritePermission()

    suspend fun getAvailableCalendars(): List<CalendarAccountInfo> = withContext(Dispatchers.IO) {
        if (!hasReadPermission()) return@withContext emptyList()
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            CalendarContract.Calendars.ACCOUNT_NAME,
            CalendarContract.Calendars.ACCOUNT_TYPE,
            CalendarContract.Calendars.CALENDAR_COLOR,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
            CalendarContract.Calendars.VISIBLE
        )
        val results = mutableListOf<CalendarAccountInfo>()
        runCatching {
            resolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                projection,
                "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?",
                arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
                null
            )?.use { cursor ->
                val idxId = cursor.getColumnIndexOrThrow(CalendarContract.Calendars._ID)
                val idxName = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME)
                val idxAccount = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.ACCOUNT_NAME)
                val idxType = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.ACCOUNT_TYPE)
                val idxColor = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.CALENDAR_COLOR)
                val idxPrimary = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.IS_PRIMARY)

                while (cursor.moveToNext()) {
                    val accountType = cursor.getString(idxType).orEmpty()
                    val accountName = cursor.getString(idxAccount).orEmpty()
                    val displayName = cursor.getString(idxName).orEmpty().ifBlank { accountName.ifBlank { "Calendar" } }
                    val isGoogle = accountType == GOOGLE_ACCOUNT_TYPE
                    val isPrimary = cursor.getInt(idxPrimary) == 1
                    results.add(
                        CalendarAccountInfo(
                            calendarId = cursor.getLong(idxId),
                            displayName = displayName,
                            accountName = accountName,
                            accountType = accountType,
                            colorInt = cursor.getInt(idxColor),
                            isPrimary = isPrimary,
                            isGoogleAccount = isGoogle
                        )
                    )
                }
            }
        }
        results.sortedWith(
            compareByDescending<CalendarAccountInfo> { it.isGoogleAccount }
                .thenByDescending { it.isPrimary }
                .thenBy { it.displayName.lowercase() }
        )
    }

    suspend fun resolvePreferredCalendar(): CalendarAccountInfo? {
        val calendars = getAvailableCalendars()
        if (calendars.isEmpty()) return null
        val savedId = prefs.selectedGoogleCalendarId
        val matched = if (savedId > 0L) calendars.firstOrNull { it.calendarId == savedId } else null
        val chosen = matched ?: calendars.first()
        if (prefs.selectedGoogleCalendarId != chosen.calendarId || prefs.selectedGoogleCalendarName != chosen.displayName) {
            prefs.selectedGoogleCalendarId = chosen.calendarId
            prefs.selectedGoogleCalendarName = chosen.displayName
        }
        return chosen
    }

    fun selectCalendar(calendar: CalendarAccountInfo) {
        prefs.selectedGoogleCalendarId = calendar.calendarId
        prefs.selectedGoogleCalendarName = calendar.displayName
    }

    suspend fun fetchEventsForRange(
        startEpochDay: Long,
        daysCount: Int = 7,
        calendarIdFilter: Long? = null
    ): List<CalendarEventItem> = withContext(Dispatchers.IO) {
        if (!hasReadPermission()) return@withContext emptyList()
        val zone = ZoneId.systemDefault()
        val startMillis = LocalDate.ofEpochDay(startEpochDay).atStartOfDay(zone).toInstant().toEpochMilli()
        val endMillis = LocalDate.ofEpochDay(startEpochDay + daysCount.coerceAtLeast(1))
            .atStartOfDay(zone).toInstant().toEpochMilli()

        val uriBuilder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(uriBuilder, startMillis)
        ContentUris.appendId(uriBuilder, endMillis)

        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.CALENDAR_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION
        )

        val selection = if (calendarIdFilter != null && calendarIdFilter > 0L) {
            "${CalendarContract.Instances.CALENDAR_ID} = ?"
        } else null
        val selectionArgs = if (calendarIdFilter != null && calendarIdFilter > 0L) {
            arrayOf(calendarIdFilter.toString())
        } else null

        val items = mutableListOf<CalendarEventItem>()
        runCatching {
            resolver.query(
                uriBuilder.build(),
                projection,
                selection,
                selectionArgs,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { cursor ->
                val idxEventId = cursor.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_ID)
                val idxCalId = cursor.getColumnIndexOrThrow(CalendarContract.Instances.CALENDAR_ID)
                val idxTitle = cursor.getColumnIndexOrThrow(CalendarContract.Instances.TITLE)
                val idxDesc = cursor.getColumnIndexOrThrow(CalendarContract.Instances.DESCRIPTION)
                val idxBegin = cursor.getColumnIndexOrThrow(CalendarContract.Instances.BEGIN)
                val idxEnd = cursor.getColumnIndexOrThrow(CalendarContract.Instances.END)
                val idxAllDay = cursor.getColumnIndexOrThrow(CalendarContract.Instances.ALL_DAY)
                val idxLoc = cursor.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_LOCATION)

                while (cursor.moveToNext()) {
                    val title = cursor.getString(idxTitle).orEmpty().trim()
                    if (title.isBlank()) continue
                    items.add(
                        CalendarEventItem(
                            eventId = cursor.getLong(idxEventId),
                            calendarId = cursor.getLong(idxCalId),
                            title = title,
                            description = cursor.getString(idxDesc).orEmpty(),
                            startMillis = cursor.getLong(idxBegin),
                            endMillis = cursor.getLong(idxEnd),
                            allDay = cursor.getInt(idxAllDay) == 1,
                            location = cursor.getString(idxLoc).orEmpty()
                        )
                    )
                }
            }
        }
        items
    }

    fun calendarEventToDayBlock(event: CalendarEventItem, targetDayEpoch: Long): DayBlock? {
        val zone = ZoneId.systemDefault()
        val startLdt = LocalDateTime.ofInstant(Instant.ofEpochMilli(event.startMillis), zone)
        val endLdt = LocalDateTime.ofInstant(Instant.ofEpochMilli(event.endMillis), zone)
        val targetDate = LocalDate.ofEpochDay(targetDayEpoch)

        val startMin = if (event.allDay) {
            9 * 60
        } else if (startLdt.toLocalDate() == targetDate) {
            startLdt.hour * 60 + startLdt.minute
        } else {
            0
        }

        val durationMin = if (event.allDay) {
            60
        } else {
            val diff = ((event.endMillis - event.startMillis) / 60_000L).toInt()
            diff.coerceIn(10, 360)
        }

        val lowerTitle = event.title.lowercase()
        val category = when {
            lowerTitle.contains("med") || lowerTitle.contains("pill") -> BlockCategory.MEDS
            lowerTitle.contains("meditat") || lowerTitle.contains("breath") -> BlockCategory.MEDITATION
            lowerTitle.contains("lunch") || lowerTitle.contains("dinner") || lowerTitle.contains("breakfast") || lowerTitle.contains("meal") -> BlockCategory.MEAL
            lowerTitle.contains("walk") || lowerTitle.contains("gym") || lowerTitle.contains("run") -> BlockCategory.MOVEMENT
            lowerTitle.contains("code") || lowerTitle.contains("dev") || lowerTitle.contains("leetcode") -> BlockCategory.CODING
            lowerTitle.contains("break") || lowerTitle.contains("rest") -> BlockCategory.BUFFER
            else -> BlockCategory.STUDY
        }

        val cleanDesc = event.description
            .lines()
            .filterNot { it.startsWith(SYNC_TAG_PREFIX) }
            .joinToString(" ")
            .trim()
            .take(180)

        return DayBlock(
            title = event.title.take(100),
            why = cleanDesc.ifBlank { "Imported from Google Calendar" },
            microStep = "Open your materials for ${event.title.take(40)} and start for 2 minutes.",
            startMinuteOfDay = startMin.coerceIn(0, 23 * 60 + 50),
            durationMinutes = durationMin,
            category = category,
            isDecompressionBuffer = category == BlockCategory.BUFFER,
            isCompleted = false
        )
    }

    suspend fun syncBlocksToCalendar(
        dayEpoch: Long,
        blocks: List<DayBlock>,
        calendarIdOverride: Long? = null
    ): Result<Int> = withContext(Dispatchers.IO) {
        if (!hasWritePermission()) {
            return@withContext Result.failure(SecurityException("Calendar permission is required to sync schedules."))
        }
        val targetCalendarId = calendarIdOverride
            ?: resolvePreferredCalendar()?.calendarId
            ?: return@withContext Result.failure(IllegalStateException("No writable Google Calendar account found on this device."))

        val zone = ZoneId.systemDefault()
        val tzId = TimeZone.getDefault().id
        val dayDate = LocalDate.ofEpochDay(dayEpoch)
        val syncMap = loadSyncedEventMap().toMutableMap()
        var syncedCount = 0

        for (block in blocks) {
            val startMillis = dayDate
                .atTime(block.startMinuteOfDay / 60, block.startMinuteOfDay % 60)
                .atZone(zone)
                .toInstant()
                .toEpochMilli()
            val endMillis = startMillis + block.durationMinutes.coerceIn(5, 720) * 60_000L

            val syncKey = buildSyncKey(dayEpoch, block)
            val syncTag = "$SYNC_TAG_PREFIX$syncKey]"
            val desc = buildString {
                if (block.why.isNotBlank()) append("Why: ${block.why.trim()}\n")
                if (block.microStep.isNotBlank()) append("First tiny step: ${block.microStep.trim()}\n")
                append("Category: ${block.category.name}\n")
                append(syncTag)
            }.trim()

            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, targetCalendarId)
                put(CalendarContract.Events.TITLE, block.title.trim().take(120))
                put(CalendarContract.Events.DESCRIPTION, desc)
                put(CalendarContract.Events.DTSTART, startMillis)
                put(CalendarContract.Events.DTEND, endMillis)
                put(CalendarContract.Events.EVENT_TIMEZONE, tzId)
                put(
                    CalendarContract.Events.AVAILABILITY,
                    if (block.isDecompressionBuffer) CalendarContract.Events.AVAILABILITY_FREE
                    else CalendarContract.Events.AVAILABILITY_BUSY
                )
            }

            val existingEventId = syncMap[syncKey] ?: findExistingSyncedEventId(targetCalendarId, syncTag)
            if (existingEventId != null && existingEventId > 0L) {
                val updateUri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, existingEventId)
                val rows = runCatching { resolver.update(updateUri, values, null, null) }.getOrDefault(0)
                if (rows > 0) {
                    syncMap[syncKey] = existingEventId
                    syncedCount++
                    continue
                }
            }

            val insertedUri = runCatching {
                resolver.insert(CalendarContract.Events.CONTENT_URI, values)
            }.getOrNull()
            val newId = insertedUri?.lastPathSegment?.toLongOrNull()
            if (newId != null && newId > 0L) {
                syncMap[syncKey] = newId
                syncedCount++
            }
        }

        saveSyncedEventMap(syncMap)
        Result.success(syncedCount)
    }

    suspend fun syncExamGoalToCalendar(
        goal: ExamGoal,
        calendarIdOverride: Long? = null
    ): Result<Long> = withContext(Dispatchers.IO) {
        if (!hasWritePermission()) {
            return@withContext Result.failure(SecurityException("Calendar permission is required."))
        }
        val targetCalendarId = calendarIdOverride
            ?: resolvePreferredCalendar()?.calendarId
            ?: return@withContext Result.failure(IllegalStateException("No writable Google Calendar account found."))

        val utcZone = ZoneId.of("UTC")
        val targetDate = LocalDate.ofEpochDay(goal.targetDateEpoch)
        val startMillis = targetDate.atStartOfDay(utcZone).toInstant().toEpochMilli()
        val endMillis = targetDate.plusDays(1).atStartOfDay(utcZone).toInstant().toEpochMilli()
        val syncKey = "exam_goal_${goal.targetDateEpoch}_${goal.title.lowercase().hashCode()}"
        val syncTag = "$SYNC_TAG_PREFIX$syncKey]"
        val syncMap = loadSyncedEventMap().toMutableMap()

        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, targetCalendarId)
            put(CalendarContract.Events.TITLE, "Exam Target: ${goal.title}")
            put(
                CalendarContract.Events.DESCRIPTION,
                "Daily focus goal: ${goal.targetDailyMinutes / 60}h ${goal.targetDailyMinutes % 60}m/day.\n$syncTag"
            )
            put(CalendarContract.Events.DTSTART, startMillis)
            put(CalendarContract.Events.DTEND, endMillis)
            put(CalendarContract.Events.ALL_DAY, 1)
            put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
        }

        val existingId = syncMap[syncKey] ?: findExistingSyncedEventId(targetCalendarId, syncTag)
        if (existingId != null && existingId > 0L) {
            val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, existingId)
            if (runCatching { resolver.update(uri, values, null, null) }.getOrDefault(0) > 0) {
                return@withContext Result.success(existingId)
            }
        }

        val inserted = resolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?.lastPathSegment
            ?.toLongOrNull()
            ?: return@withContext Result.failure(IllegalStateException("Failed to insert exam goal into Calendar."))
        syncMap[syncKey] = inserted
        saveSyncedEventMap(syncMap)
        Result.success(inserted)
    }

    fun buildQuickAddIntent(block: DayBlock, dayEpoch: Long): Intent {
        val zone = ZoneId.systemDefault()
        val startMillis = LocalDate.ofEpochDay(dayEpoch)
            .atTime(block.startMinuteOfDay / 60, block.startMinuteOfDay % 60)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val endMillis = startMillis + block.durationMinutes * 60_000L
        return Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMillis)
            putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMillis)
            putExtra(CalendarContract.Events.TITLE, block.title)
            putExtra(
                CalendarContract.Events.DESCRIPTION,
                listOfNotNull(
                    block.why.takeIf { it.isNotBlank() },
                    block.microStep.takeIf { it.isNotBlank() }?.let { "First tiny step: $it" }
                ).joinToString("\n")
            )
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildOpenCalendarIntent(dayEpoch: Long = LocalDate.now(ZoneId.systemDefault()).toEpochDay()): Intent {
        val startMillis = LocalDate.ofEpochDay(dayEpoch)
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        val builder = CalendarContract.CONTENT_URI.buildUpon().appendPath("time")
        ContentUris.appendId(builder, startMillis)
        return Intent(Intent.ACTION_VIEW).apply {
            data = builder.build()
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun findExistingSyncedEventId(calendarId: Long, syncTag: String): Long? {
        if (!hasReadPermission()) return null
        return runCatching {
            resolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID),
                "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.DESCRIPTION} LIKE ? AND ${CalendarContract.Events.DELETED} = 0",
                arrayOf(calendarId.toString(), "%$syncTag%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else null
            }
        }.getOrNull()
    }

    private fun buildSyncKey(dayEpoch: Long, block: DayBlock): String {
        val normTitle = block.title.trim().lowercase().replace(Regex("\\s+"), "_")
        return "${dayEpoch}_${block.startMinuteOfDay}_${normTitle.hashCode()}"
    }

    private fun loadSyncedEventMap(): Map<String, Long> {
        val raw = syncPrefs.getString(KEY_SYNCED_EVENTS_MAP, null) ?: return emptyMap()
        val type = object : TypeToken<Map<String, Long>>() {}.type
        return runCatching { gson.fromJson<Map<String, Long>>(raw, type) }.getOrNull() ?: emptyMap()
    }

    private fun saveSyncedEventMap(map: Map<String, Long>) {
        // Keep recent 400 sync mappings bounded cleanly
        val bounded = if (map.size > 400) {
            map.entries.toList().takeLast(400).associate { it.key to it.value }
        } else map
        syncPrefs.edit().putString(KEY_SYNCED_EVENTS_MAP, gson.toJson(bounded)).apply()
    }

    companion object {
        private const val PREFS_NAME = "google_calendar_sync_prefs"
        private const val KEY_SYNCED_EVENTS_MAP = "synced_events_map"
        private const val GOOGLE_ACCOUNT_TYPE = "com.google"
        private const val SYNC_TAG_PREFIX = "[FocusCompanionSync:"
    }
}
