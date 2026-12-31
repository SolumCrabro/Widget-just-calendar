package com.solumcrabro.justcalendar

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth

object NoteStore {
    private const val PREFS = "just_calendar"
    private const val KEY_NOTES = "notes"
    private const val KEY_THEME = "theme_mode"
    private const val KEY_ACCENT = "accent_preset"
    private const val KEY_LAYOUT_MODE = "layout_mode"
    private const val KEY_WIDGET_DAYS_MODE = "widget_days_mode"
    private const val KEY_WIDGET_FONT_SCALE = "widget_font_scale"
    private const val KEY_WIDGET_AUTO_RETURN = "widget_auto_return"
    private const val KEY_SHOW_HOLIDAYS = "show_holidays"
    private const val KEY_HOLIDAY_REGION = "holiday_region"
    private const val KEY_READ_DEVICE_CALENDAR = "read_device_calendar"
    private const val KEY_EXPORT_DEVICE_CALENDAR = "export_device_calendar"
    private const val KEY_EXPORT_CALENDAR_ID = "export_calendar_id"
    private const val KEY_WIDGET_DATE = "widget_selected_date"
    private const val KEY_WIDGET_DATE_SET_ON = "widget_selected_date_set_on"
    private const val KEY_WIDGET_DATE_UPDATED_AT = "widget_selected_date_updated_at"
    private const val KEY_WIDGET_MONTH = "widget_month"
    private const val KEY_WIDGET_FILTER = "widget_filter"

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): List<Note> {
        val raw = prefs(context).getString(KEY_NOTES, "[]") ?: "[]"
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                val rawTime = item.optString("time", "").takeIf { it.isNotBlank() }
                val rawEventId = if (item.has("calendarEventId")) item.optLong("calendarEventId", -1L) else -1L
                Note(
                    id = item.optLong("id"),
                    date = item.optString("date"),
                    text = item.optString("text"),
                    done = item.optBoolean("done", false),
                    category = item.optString("category", Note.CATEGORY_PERSONAL),
                    time = rawTime,
                    isImportant = item.optBoolean("isImportant", false),
                    reminderEnabled = item.optBoolean("reminderEnabled", false),
                    calendarEventId = rawEventId.takeIf { it > 0L }
                )
            }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, notes: List<Note>) {
        val array = JSONArray()
        notes.forEach { note ->
            array.put(JSONObject().apply {
                put("id", note.id)
                put("date", note.date)
                put("text", note.text)
                put("done", note.done)
                put("category", note.category)
                if (!note.time.isNullOrBlank()) put("time", note.time)
                put("isImportant", note.isImportant)
                put("reminderEnabled", note.reminderEnabled)
                note.calendarEventId?.let { put("calendarEventId", it) }
            })
        }
        prefs(context).edit().putString(KEY_NOTES, array.toString()).apply()
        CalendarWidgetProvider.updateAll(context)
    }

    fun upsertNote(context: Context, note: Note): List<Note> {
        val current = load(context)
        val existing = current.firstOrNull { it.id == note.id }
        var merged = if (existing != null) {
            note.copy(
                done = existing.done,
                calendarEventId = existing.calendarEventId ?: note.calendarEventId
            )
        } else {
            note
        }
        val settings = loadSettings(context)
        if (settings.exportToDeviceCalendar && settings.exportCalendarId > 0L) {
            val eventId = DeviceCalendarSync.upsertEvent(context, merged, settings.exportCalendarId)
            if (eventId != merged.calendarEventId) {
                merged = merged.copy(calendarEventId = eventId)
            }
        }
        val updated = if (existing != null) {
            current.map { if (it.id == merged.id) merged else it }
        } else {
            current + merged
        }
        if (merged.date == loadWidgetDate(context).toString()) {
            touchWidgetSelection(context)
        }
        save(context, updated)
        ReminderScheduler.schedule(context, merged)
        return updated
    }

    fun deleteNote(context: Context, noteId: Long): List<Note> {
        val current = load(context)
        val target = current.firstOrNull { it.id == noteId }
        val settings = loadSettings(context)
        if (settings.exportToDeviceCalendar && target?.calendarEventId != null) {
            DeviceCalendarSync.deleteEvent(context, target.calendarEventId)
        }
        val updated = current.filterNot { it.id == noteId }
        ReminderScheduler.cancel(context, noteId)
        save(context, updated)
        return updated
    }

    fun toggleDone(context: Context, noteId: Long): List<Note> {
        val current = load(context)
        var toggled: Note? = null
        val updated = current.map { note ->
            if (note.id == noteId) {
                note.copy(done = !note.done).also { toggled = it }
            } else {
                note
            }
        }
        save(context, updated)
        toggled?.let { ReminderScheduler.schedule(context, it) }
        return updated
    }

    fun markDone(context: Context, noteId: Long): List<Note> {
        val current = load(context)
        var changed: Note? = null
        val updated = current.map { note ->
            if (note.id == noteId && !note.done) {
                note.copy(done = true).also { changed = it }
            } else {
                note
            }
        }
        if (changed != null) {
            save(context, updated)
            ReminderScheduler.cancel(context, noteId)
        }
        return updated
    }

    fun exportAllNotesToDeviceCalendar(context: Context, calendarId: Long): Int {
        if (calendarId <= 0L || !DeviceCalendarSync.hasWritePermission(context)) return 0
        val snapshot = load(context)
        val exportedIds = mutableMapOf<Long, Long>()
        snapshot.forEach { note ->
            val eventId = DeviceCalendarSync.upsertEvent(context, note, calendarId)
            if (eventId != null && eventId > 0L) {
                exportedIds[note.id] = eventId
            }
        }
        if (exportedIds.isNotEmpty()) {
            val latest = load(context)
            val merged = latest.map { note ->
                val newEventId = exportedIds[note.id]
                if (newEventId != null) note.copy(calendarEventId = newEventId) else note
            }
            save(context, merged)
        }
        return exportedIds.size
    }

    fun observeNotes(context: Context): Flow<List<Note>> = callbackFlow {
        val sp = prefs(context)
        trySend(load(context))
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_NOTES || key == null) {
                trySend(load(context))
            }
        }
        sp.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { sp.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun loadSettings(context: Context): AppSettings {
        val sp = prefs(context)
        return AppSettings(
            themeMode = ThemeMode.fromKey(sp.getString(KEY_THEME, ThemeMode.DARK.key)),
            accent = AccentPreset.fromKey(sp.getString(KEY_ACCENT, AccentPreset.TERRACOTTA.key)),
            layoutMode = LayoutMode.fromKey(sp.getString(KEY_LAYOUT_MODE, LayoutMode.AUTO.key)),
            widgetDaysMode = WidgetDaysMode.fromKey(sp.getString(KEY_WIDGET_DAYS_MODE, WidgetDaysMode.AUTO.key)),
            widgetFontScale = WidgetFontScale.fromKey(sp.getString(KEY_WIDGET_FONT_SCALE, WidgetFontScale.NORMAL.key)),
            widgetAutoReturn = WidgetAutoReturn.fromKey(sp.getString(KEY_WIDGET_AUTO_RETURN, WidgetAutoReturn.MIN_2.key)),
            showHolidays = sp.getBoolean(KEY_SHOW_HOLIDAYS, false),
            holidayRegion = HolidayRegion.fromKey(sp.getString(KEY_HOLIDAY_REGION, HolidayRegion.AUTO.key)),
            readDeviceCalendar = sp.getBoolean(KEY_READ_DEVICE_CALENDAR, false),
            exportToDeviceCalendar = sp.getBoolean(KEY_EXPORT_DEVICE_CALENDAR, false),
            exportCalendarId = sp.getLong(KEY_EXPORT_CALENDAR_ID, -1L)
        )
    }

    fun saveSettings(context: Context, settings: AppSettings) {
        val sp = prefs(context)
        val prevDelayMs = autoReturnDelayMs(sp)
        val newDelayMs = settings.widgetAutoReturn.delayMs
        if (prevDelayMs != newDelayMs) {
            resetWidgetDateIfExpired(context)
        }
        sp.edit()
            .putString(KEY_THEME, settings.themeMode.key)
            .putString(KEY_ACCENT, settings.accent.key)
            .putString(KEY_LAYOUT_MODE, settings.layoutMode.key)
            .putString(KEY_WIDGET_DAYS_MODE, settings.widgetDaysMode.key)
            .putString(KEY_WIDGET_FONT_SCALE, settings.widgetFontScale.key)
            .putString(KEY_WIDGET_AUTO_RETURN, settings.widgetAutoReturn.key)
            .putBoolean(KEY_SHOW_HOLIDAYS, settings.showHolidays)
            .putString(KEY_HOLIDAY_REGION, settings.holidayRegion.key)
            .putBoolean(KEY_READ_DEVICE_CALENDAR, settings.readDeviceCalendar)
            .putBoolean(KEY_EXPORT_DEVICE_CALENDAR, settings.exportToDeviceCalendar)
            .putLong(KEY_EXPORT_CALENDAR_ID, settings.exportCalendarId)
            .apply()
        if (prevDelayMs != newDelayMs) {
            syncAutoReturnAfterSettingChange(context, newDelayMs)
        }
        CalendarWidgetProvider.updateAll(context)
    }

    fun observeSettings(context: Context): Flow<AppSettings> = callbackFlow {
        val sp = prefs(context)
        trySend(loadSettings(context))
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            trySend(loadSettings(context))
        }
        sp.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { sp.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun loadTheme(context: Context): ThemeMode = loadSettings(context).themeMode

    fun saveTheme(context: Context, mode: ThemeMode) {
        saveSettings(context, loadSettings(context).copy(themeMode = mode))
    }

    private fun autoReturnDelayMs(sp: SharedPreferences): Long =
        WidgetAutoReturn.fromKey(sp.getString(KEY_WIDGET_AUTO_RETURN, WidgetAutoReturn.MIN_2.key)).delayMs

    private fun syncAutoReturnAfterSettingChange(context: Context, delayMs: Long) {
        val sp = prefs(context)
        if (delayMs <= 0L) {
            sp.edit().remove(KEY_WIDGET_DATE_UPDATED_AT).apply()
            CalendarWidgetProvider.cancelAutoReturn(context)
            return
        }
        val today = LocalDate.now()
        val todayMonth = YearMonth.from(today)
        val storedDate = sp.getString(KEY_WIDGET_DATE, null)
        val storedMonth = sp.getString(KEY_WIDGET_MONTH, null)
        val hasNonTodaySelection =
            (storedDate != null && storedDate != today.toString()) ||
                (storedMonth != null && storedMonth != todayMonth.toString())
        if (!hasNonTodaySelection) {
            sp.edit().remove(KEY_WIDGET_DATE_UPDATED_AT).apply()
            CalendarWidgetProvider.cancelAutoReturn(context)
            return
        }
        val now = System.currentTimeMillis()
        val updatedAt = sp.getLong(KEY_WIDGET_DATE_UPDATED_AT, 0L)
        if (updatedAt > 0L) {
            val elapsed = now - updatedAt
            if (elapsed >= delayMs || elapsed < 0L) {
                resetWidgetDateIfExpired(context)
            } else {
                CalendarWidgetProvider.scheduleAutoReturn(context, (delayMs - elapsed).coerceAtLeast(1_000L))
            }
        } else {
            sp.edit()
                .putString(KEY_WIDGET_DATE_SET_ON, today.toString())
                .putLong(KEY_WIDGET_DATE_UPDATED_AT, now)
                .apply()
            CalendarWidgetProvider.scheduleAutoReturn(context, delayMs)
        }
    }

    private fun isWidgetSelectionExpired(sp: SharedPreferences, today: LocalDate): Boolean {
        val setOn = sp.getString(KEY_WIDGET_DATE_SET_ON, null)
        if (setOn != null && setOn != today.toString()) {
            return true
        }
        val delayMs = autoReturnDelayMs(sp)
        if (delayMs <= 0L) {
            return false
        }
        val updatedAt = sp.getLong(KEY_WIDGET_DATE_UPDATED_AT, 0L)
        if (updatedAt > 0L) {
            val elapsed = System.currentTimeMillis() - updatedAt
            if (elapsed >= delayMs || elapsed < 0L) {
                return true
            }
        }
        return false
    }

    fun loadWidgetDate(context: Context): LocalDate {
        val sp = prefs(context)
        val today = LocalDate.now()
        if (isWidgetSelectionExpired(sp, today)) {
            return today
        }
        val raw = sp.getString(KEY_WIDGET_DATE, null)
        return runCatching { if (raw != null) LocalDate.parse(raw) else today }
            .getOrElse { today }
    }

    fun saveWidgetDate(context: Context, date: LocalDate) {
        val sp = prefs(context)
        val today = LocalDate.now()
        val delayMs = autoReturnDelayMs(sp)
        val editor = sp.edit()
            .putString(KEY_WIDGET_DATE, date.toString())
            .putString(KEY_WIDGET_DATE_SET_ON, today.toString())
            .putString(KEY_WIDGET_MONTH, YearMonth.from(date).toString())
        if (date == today || delayMs <= 0L) {
            editor.remove(KEY_WIDGET_DATE_UPDATED_AT).apply()
            CalendarWidgetProvider.cancelAutoReturn(context)
        } else {
            editor.putLong(KEY_WIDGET_DATE_UPDATED_AT, System.currentTimeMillis()).apply()
            CalendarWidgetProvider.scheduleAutoReturn(context, delayMs)
        }
    }

    fun loadWidgetMonth(context: Context): YearMonth {
        val sp = prefs(context)
        val today = LocalDate.now()
        if (isWidgetSelectionExpired(sp, today)) {
            return YearMonth.from(today)
        }
        val raw = sp.getString(KEY_WIDGET_MONTH, null)
        return runCatching { if (raw != null) YearMonth.parse(raw) else YearMonth.from(loadWidgetDate(context)) }
            .getOrElse { YearMonth.now() }
    }

    fun saveWidgetMonth(context: Context, month: YearMonth) {
        val sp = prefs(context)
        val today = LocalDate.now()
        val selectedDate = loadWidgetDate(context)
        val delayMs = autoReturnDelayMs(sp)
        val needsAutoReturn = delayMs > 0L && (month != YearMonth.from(today) || selectedDate != today)
        val editor = sp.edit()
            .putString(KEY_WIDGET_DATE, selectedDate.toString())
            .putString(KEY_WIDGET_MONTH, month.toString())
            .putString(KEY_WIDGET_DATE_SET_ON, today.toString())
        if (needsAutoReturn) {
            editor.putLong(KEY_WIDGET_DATE_UPDATED_AT, System.currentTimeMillis()).apply()
            CalendarWidgetProvider.scheduleAutoReturn(context, delayMs)
        } else {
            editor.remove(KEY_WIDGET_DATE_UPDATED_AT).apply()
            CalendarWidgetProvider.cancelAutoReturn(context)
        }
    }

    fun touchWidgetSelection(context: Context) {
        val sp = prefs(context)
        val delayMs = autoReturnDelayMs(sp)
        if (delayMs <= 0L) return
        val today = LocalDate.now()
        if (loadWidgetDate(context) != today || loadWidgetMonth(context) != YearMonth.from(today)) {
            sp.edit()
                .putString(KEY_WIDGET_DATE_SET_ON, today.toString())
                .putLong(KEY_WIDGET_DATE_UPDATED_AT, System.currentTimeMillis())
                .apply()
            CalendarWidgetProvider.scheduleAutoReturn(context, delayMs)
        }
    }

    fun resetWidgetDateIfExpired(context: Context): Boolean {
        val sp = prefs(context)
        val today = LocalDate.now()
        val todayMonth = YearMonth.from(today)
        val setOn = sp.getString(KEY_WIDGET_DATE_SET_ON, null)
        val updatedAt = sp.getLong(KEY_WIDGET_DATE_UPDATED_AT, 0L)
        val delayMs = autoReturnDelayMs(sp)
        val now = System.currentTimeMillis()
        val dateChanged = setOn != null && setOn != today.toString()
        val timedOut = delayMs > 0L && updatedAt > 0L && (now - updatedAt >= delayMs - 5_000L || now < updatedAt)
        if (!dateChanged && !timedOut) return false

        val storedDate = sp.getString(KEY_WIDGET_DATE, null)
        val storedMonth = sp.getString(KEY_WIDGET_MONTH, null)
        val hadNonTodaySelection =
            (storedDate != null && storedDate != today.toString()) ||
                (storedMonth != null && storedMonth != todayMonth.toString()) ||
                updatedAt > 0L

        sp.edit()
            .putString(KEY_WIDGET_DATE, today.toString())
            .putString(KEY_WIDGET_DATE_SET_ON, today.toString())
            .putString(KEY_WIDGET_MONTH, todayMonth.toString())
            .remove(KEY_WIDGET_DATE_UPDATED_AT)
            .apply()
        CalendarWidgetProvider.cancelAutoReturn(context)
        return hadNonTodaySelection
    }

    fun loadWidgetFilter(context: Context): String =
        prefs(context).getString(KEY_WIDGET_FILTER, Note.CATEGORY_ALL) ?: Note.CATEGORY_ALL

    fun saveWidgetFilter(context: Context, filter: String) {
        prefs(context).edit().putString(KEY_WIDGET_FILTER, filter).apply()
    }

    data class WidgetState(
        val notes: List<Note>,
        val selectedDate: LocalDate,
        val currentMonth: YearMonth,
        val filter: String,
        val settings: AppSettings
    )

    fun loadWidgetState(context: Context): WidgetState = WidgetState(
        notes = load(context),
        selectedDate = loadWidgetDate(context),
        currentMonth = loadWidgetMonth(context),
        filter = loadWidgetFilter(context),
        settings = loadSettings(context)
    )

    fun observeWidgetState(context: Context): Flow<WidgetState> = callbackFlow {
        val sp = prefs(context)
        trySend(loadWidgetState(context))
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            trySend(loadWidgetState(context))
        }
        sp.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { sp.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
