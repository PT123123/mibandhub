package com.mibandhub.app.watchfeed

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 「碎片时间」数据源：从系统的使用情况统计（UsageStatsManager）算出当天被切碎的时间。
 *
 * 需要的权限：设置 → 应用 → 特殊权限 → 使用情况访问（PACKAGE_USAGE_STATS）。
 * 没授权时 collect() 会返回 null，手环那边保持旧缓存不变，不会显示一堆 0。
 *
 * 口径（可按自己习惯改这几个常量）：
 *   - 两次使用之间间隔 < GAP_MS 视为同一段，否则算新的一段；
 *   - 段长 ≤ FRAGMENT_MAX_MIN 的算「碎片」，更长的算整块专注；
 *   - totalMinutes = 当天所有「碎片」时长之和（这就是手环首页那个大字）；
 *   - longestMinutes = 当天最长的一段（含整块专注），用来对比「今天有没有沉下去」；
 *   - hours = 24 个小时格里各自的碎片分钟数，手环用来画柱状分布；
 *   - unlockCount = 当天亮屏次数（SCREEN_INTERACTIVE），近似解锁次数。
 *
 * 成品直接喂给 WatchFeedSender.focusJson(...)，不需要再做转换。
 */
object FocusStats {

    private const val GAP_MS = 60_000L
    private const val FRAGMENT_MAX_MIN = 15
    private const val TOP_APPS = 6

    data class AppUse(val label: String, val minutes: Int)

    data class Focus(
        val date: String,
        val totalMinutes: Int,
        val fragments: Int,
        val longestMinutes: Int,
        val unlockCount: Int,
        val topApps: List<AppUse>,
        val hours: List<Int>
    )

    /** 有没有拿到「使用情况访问」权限 */
    fun hasPermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** 当天 0 点的时间戳 */
    fun dayStart(now: Long = System.currentTimeMillis()): Long {
        val c = Calendar.getInstance()
        c.timeInMillis = now
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    fun dateLabel(ts: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("MM-dd", Locale.getDefault()).format(Date(ts))

    /**
     * 采一次。没权限 / 统计服务不可用时返回 null。
     */
    fun collect(context: Context, from: Long = dayStart()): Focus? {
        if (!hasPermission(context)) return null
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null

        val to = System.currentTimeMillis()
        val events = usm.queryEvents(from, to) ?: return null

        // 逐条扫描：把「某应用在前台」的事件压成连续段
        val segments = ArrayList<Segment>()
        var current: Segment? = null
        var unlocks = 0
        val e = UsageEvents.Event()

        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            when (e.eventType) {
                UsageEvents.Event.SCREEN_INTERACTIVE -> unlocks++
                UsageEvents.Event.MOVE_TO_FOREGROUND, UsageEvents.Event.ACTIVITY_RESUMED -> {
                    val pkg = e.packageName ?: continue
                    if (pkg == context.packageName) continue
                    val ts = e.timeStamp
                    val cur = current
                    if (cur != null && cur.pkg == pkg && ts - cur.end <= GAP_MS) {
                        cur.end = ts
                    } else {
                        cur?.let { segments.add(it) }
                        current = Segment(pkg, ts, ts)
                    }
                }
                UsageEvents.Event.MOVE_TO_BACKGROUND, UsageEvents.Event.ACTIVITY_PAUSED -> {
                    val cur = current ?: continue
                    if (cur.pkg == e.packageName) {
                        cur.end = e.timeStamp
                        segments.add(cur)
                        current = null
                    }
                }
            }
        }
        current?.let { segments.add(it) }

        // 段 → 分钟 & 小时分布
        val hours = IntArray(24)
        val perApp = HashMap<String, Int>()
        var total = 0
        var fragments = 0
        var longest = 0
        val cal = Calendar.getInstance()

        for (s in segments) {
            val minutes = ((s.end - s.start) / 60_000L).toInt()
            if (minutes <= 0) continue
            if (minutes > longest) longest = minutes

            // 统一按段的起点记到小时格，简单且和手机上看的一致
            cal.timeInMillis = s.start
            val h = cal.get(Calendar.HOUR_OF_DAY)
            if (h in 0..23) hours[h] += minutes

            perApp[s.pkg] = (perApp[s.pkg] ?: 0) + minutes
            if (minutes <= FRAGMENT_MAX_MIN) {
                total += minutes
                fragments++
            }
        }

        val pm = context.packageManager
        val top = perApp.entries
            .sortedByDescending { it.value }
            .take(TOP_APPS)
            .map { AppUse(labelOf(pm, it.key), it.value) }

        return Focus(
            date = dateLabel(from),
            totalMinutes = total,
            fragments = fragments,
            longestMinutes = longest,
            unlockCount = unlocks,
            topApps = top,
            hours = hours.toList()
        )
    }

    private fun labelOf(pm: PackageManager, pkg: String): String = try {
        val info = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(info).toString()
    } catch (e: Exception) {
        pkg
    }

    private class Segment(val pkg: String, val start: Long, var end: Long)
}
