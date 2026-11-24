package com.mibandhub.app.relay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.mibandhub.app.MainActivity
import com.mibandhub.app.R
import org.json.JSONArray
import org.json.JSONObject

/**
 * 桌面端（vigorhub / health-motion）推来的「状态报告」在手机上的呈现。
 *
 * 桌面端每隔几天把最近 N 天的睡眠 / 运动 / 心率 / 屏幕使用汇总成一份报告，
 * 经局域网 `POST /api/health-motion/v1/report` 推过来，这里弹一条本地通知。
 *
 * 两条硬要求：
 *
 * 1. **同一条报告只弹一次**。桌面端投不到时会重试（手机可能刚上线、刚解冻），
 *    报告 id 不变，所以这里按 id 去重 —— 否则用户会收到一串重复通知。
 * 2. **没有通知权限就安静跳过**，不崩、不弹系统对话框。权限的申请与引导
 *    由 App 自己的权限提醒流程负责（见 `NotifyPermissionReminder`）。
 */
object StatusReportNotifier {

    private const val TAG = "StatusReportNotifier"

    /** 通知渠道 ID：与 App 其它渠道分开，方便用户单独关掉。 */
    const val CHANNEL_ID = "vigorhub_report"

    /** 通知栏固定 ID：同一份报告覆盖同一条，不会在通知栏堆一列。 */
    private const val NOTIFICATION_ID = 4201

    /** 去重用的轻量 SharedPreferences 文件名。 */
    private const val PREFS = "vigorhub_report"

    /** 最近一次已弹出的报告 id。 */
    private const val KEY_LAST_REPORT_ID = "last_report_id"

    /**
     * 处理一份报告并弹通知。
     *
     * @return true 表示这份报告已经处理过（无论是不是重复投递）。
     */
    fun handle(context: Context, report: JSONObject): Boolean {
        val reportId = report.optString("report_id").ifBlank { return false }
        if (alreadyHandled(context, reportId)) {
            Log.i(TAG, "报告 $reportId 已经弹过，忽略重复投递")
            return true
        }
        val title = report.optString("title").ifBlank { "最近状态" }
        val summary = report.optString("summary")
        val lines = parseLines(report.optJSONArray("lines"))
        val body = if (lines.isEmpty()) summary else buildString {
            append(summary)
            lines.forEach { append("\n").append(it) }
        }
        if (body.isBlank()) {
            Log.w(TAG, "报告 $reportId 没有可显示的内容，忽略")
            markHandled(context, reportId)
            return true
        }

        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) {
            // 没权限就别弹，也不去要权限（用户可能在专注模式里）。
            Log.w(TAG, "通知权限未开启，状态报告只记录不弹出")
            // 不标记为已处理：等用户开了权限、桌面端重试时还能弹出来。
            return false
        }

        val posted = runCatching { post(context, title, body, reportId) }
            .onFailure { Log.w(TAG, "弹出状态报告失败：${it.message}") }
            .isSuccess
        if (posted) {
            markHandled(context, reportId)
            Log.i(TAG, "已弹出状态报告 $reportId")
        }
        return posted
    }

    /** 弹通知本体。 */
    private fun post(context: Context, title: String, body: String, reportId: String) {
        ensureChannel(context)
        val intent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_band)
            .setContentTitle(title)
            .setContentText(body.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(intent)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            // 同一条报告覆盖同一条通知，不在通知栏堆一列。
            .setOnlyAlertOnce(true)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
    }

    /** 渠道可能还没建（App 刚起、还没进 Application.onCreate），这里补一次。 */
    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "状态报告",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "桌面端每隔几天推来的最近状态汇总（睡眠 / 运动 / 心率 / 屏幕使用）"
            },
        )
    }

    private fun parseLines(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val s = array.optString(i).trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun alreadyHandled(context: Context, reportId: String): Boolean =
        prefs(context).getString(KEY_LAST_REPORT_ID, "") == reportId

    private fun markHandled(context: Context, reportId: String) {
        prefs(context).edit().putString(KEY_LAST_REPORT_ID, reportId).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
