package com.mibandhub.app.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.mibandhub.app.proto.xiaomi.XiaomiCalendarEvent
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 读取 Android 系统日历的未来事件，供 8 Pro 的 `CalendarSync` 下发。
 *
 * 滴答清单等效率 App 开启「同步到系统日历」后，带时间的待办提醒会出现在系统日历里，
 * 这里一并同步到手环，用户就能在手环上看到日程提醒，而不只是被动收通知。
 */
object CalendarSyncManager {
    private const val MAX_EVENTS = 50
    private const val DAYS_AHEAD = 30L

    private val PROJECTION = arrayOf(
        CalendarContract.Events._ID,
        CalendarContract.Events.TITLE,
        CalendarContract.Events.DESCRIPTION,
        CalendarContract.Events.EVENT_LOCATION,
        CalendarContract.Events.DTSTART,
        CalendarContract.Events.DTEND,
        CalendarContract.Events.ALL_DAY,
        CalendarContract.Events.DELETED,
    )

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    fun readUpcoming(context: Context): List<XiaomiCalendarEvent> {
        if (!hasPermission(context)) return emptyList()
        val now = System.currentTimeMillis()
        val end = now + ChronoUnit.DAYS.duration.toMillis() * DAYS_AHEAD
        val selection = "${CalendarContract.Events.DTEND} >= ? AND ${CalendarContract.Events.DTSTART} <= ? " +
            "AND ${CalendarContract.Events.DELETED} = 0"
        val cursor = runCatching {
            context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                PROJECTION,
                selection,
                arrayOf(now.toString(), end.toString()),
                "${CalendarContract.Events.DTSTART} ASC LIMIT $MAX_EVENTS",
            )
        }.getOrNull() ?: return emptyList()

        val out = mutableListOf<XiaomiCalendarEvent>()
        cursor.use { c ->
            val idIdx = c.getColumnIndex(CalendarContract.Events._ID)
            val titleIdx = c.getColumnIndex(CalendarContract.Events.TITLE)
            val descIdx = c.getColumnIndex(CalendarContract.Events.DESCRIPTION)
            val locIdx = c.getColumnIndex(CalendarContract.Events.EVENT_LOCATION)
            val startIdx = c.getColumnIndex(CalendarContract.Events.DTSTART)
            val endIdx = c.getColumnIndex(CalendarContract.Events.DTEND)
            val allDayIdx = c.getColumnIndex(CalendarContract.Events.ALL_DAY)
            while (c.moveToNext() && out.size < MAX_EVENTS) {
                val title = if (titleIdx >= 0) c.getString(titleIdx).orEmpty().trim() else ""
                if (title.isEmpty()) continue
                val start = if (startIdx >= 0) c.getLong(startIdx) else continue
                val eventEnd = if (endIdx >= 0) c.getLong(endIdx) else start + 3_600_000L
                val allDay = allDayIdx >= 0 && c.getInt(allDayIdx) != 0
                val id = if (idIdx >= 0) c.getLong(idIdx) else -1L
                out.add(
                    XiaomiCalendarEvent(
                        title = title.take(60),
                        description = (if (descIdx >= 0) c.getString(descIdx).orEmpty() else "").take(100),
                        location = (if (locIdx >= 0) c.getString(locIdx).orEmpty() else "").take(60),
                        startEpochSec = start / 1000L,
                        endEpochSec = maxOf(eventEnd, start) / 1000L,
                        allDay = allDay,
                        notifyMinutesBefore = if (id > 0) readReminderMinutes(context, id) else 10,
                    ),
                )
            }
        }
        return out
    }

    /** 取该事件最早的一条提醒（分钟），默认 10 分钟。 */
    private fun readReminderMinutes(context: Context, eventId: Long): Int {
        val queryUri = CalendarContract.Reminders.CONTENT_URI
        val projection = arrayOf(CalendarContract.Reminders.MINUTES)
        val sel = "${CalendarContract.Reminders.EVENT_ID} = ?"
        val cursor = runCatching {
            context.contentResolver.query(
                queryUri, projection, sel, arrayOf(eventId.toString()),
                "${CalendarContract.Reminders.MINUTES} ASC LIMIT 1",
            )
        }.getOrNull() ?: return 10
        return cursor.use { c ->
            val idx = c.getColumnIndex(CalendarContract.Reminders.MINUTES)
            if (idx >= 0 && c.moveToFirst()) c.getInt(idx).coerceIn(0, 10080) else 10
        }
    }

    /** 供日志显示的时间点（仅调试用）。 */
    fun formatSec(sec: Long): String = Instant.ofEpochSecond(sec).toString()
}
