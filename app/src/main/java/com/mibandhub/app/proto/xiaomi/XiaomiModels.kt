package com.mibandhub.app.proto.xiaomi

import java.util.Locale

/**
 * 小米手环 8 Pro 专属功能用到的数据模型。
 *
 * 协议字段号对应 Gadgetbridge `xiaomi.proto`：
 *   - [XiaomiAlarm] ← Schedule.Alarm / AlarmDetails
 *   - [XiaomiDisplayItem] ← System.DisplayItem（手环菜单项）
 *   - [XiaomiMediaState] ← Music.MusicInfo（手机当前播放）
 */
data class XiaomiAlarm(
    /** 手环分配的闹钟 id；-1 表示本地新建、还没下发给手环。实测手环从 0 开始编号。 */
    val id: Int = -1,
    val hour: Int = 7,
    val minute: Int = 0,
    val repeatMode: Int = REPEAT_DAILY,
    val repeatFlags: Int = 0,
    val enabled: Boolean = true,
    val smart: Boolean = true,
) {
    val timeLabel: String get() = String.format(Locale.ROOT, "%02d:%02d", hour, minute)

    /** 列表里给人看的一行重复摘要。 */
    val repeatSummary: String
        get() = when (repeatMode) {
            REPEAT_ONCE -> "仅一次"
            REPEAT_DAILY -> "每天"
            REPEAT_WEEKLY -> weekdaySummary(repeatFlags)
            else -> "自定义"
        }

    companion object {
        /** AlarmDetails.repeatMode */
        const val REPEAT_ONCE = 0
        const val REPEAT_DAILY = 1
        const val REPEAT_WEEKLY = 5

        /** AlarmDetails.smart：1 智能唤醒，2 普通。 */
        const val SMART_ON = 1
        const val SMART_OFF = 2

        const val MON_BIT = 1 shl 0
        const val TUE_BIT = 1 shl 1
        const val WED_BIT = 1 shl 2
        const val THU_BIT = 1 shl 3
        const val FRI_BIT = 1 shl 4
        const val SAT_BIT = 1 shl 5
        const val SUN_BIT = 1 shl 6
        const val ALL_DAYS = 0x7f
        const val WEEKDAYS = MON_BIT or TUE_BIT or WED_BIT or THU_BIT or FRI_BIT
        const val WEEKENDS = SAT_BIT or SUN_BIT

        val DAY_LABELS = listOf("一", "二", "三", "四", "五", "六", "日")
    }
}

/** 星期位掩码 → 文字（周一=bit0 … 周日=bit6）。 */
fun weekdaySummary(flags: Int): String {
    val masked = flags and XiaomiAlarm.ALL_DAYS
    return when {
        masked == XiaomiAlarm.ALL_DAYS -> "每天"
        masked == XiaomiAlarm.WEEKDAYS -> "工作日"
        masked == XiaomiAlarm.WEEKENDS -> "周末"
        masked == 0 -> "每周"
        else -> XiaomiAlarm.DAY_LABELS.mapIndexedNotNull { i, label ->
            if (masked and (1 shl i) != 0) "周$label" else null
        }.joinToString("、")
    }
}

/**
 * 手环上的一条日程提醒（Schedule.Reminder / ReminderDetails）。
 *
 * 命令：type=17，GET=14 / CREATE=15 / EDIT=17 / DELETE=18。
 * repeatMode：0 仅一次 / 1 每天 / 5 每周（repeatFlags 为星期位）/ 7 每月 / 8 每年。
 */
data class XiaomiReminder(
    /** 手环分配的 id；-1 表示本地新建、还没下发给手环。 */
    val id: Int = -1,
    val year: Int = 2026,
    val month: Int = 1,
    val day: Int = 1,
    val hour: Int = 9,
    val minute: Int = 0,
    val repeatMode: Int = REPEAT_ONCE,
    val repeatFlags: Int = 0,
    val title: String = "",
) {
    val dateLabel: String get() = String.format(Locale.ROOT, "%04d-%02d-%02d", year, month, day)

    val timeLabel: String get() = String.format(Locale.ROOT, "%02d:%02d", hour, minute)

    /** 「2026-12-31 09:00」这样一行。 */
    val whenLabel: String get() = "$dateLabel $timeLabel"

    val repeatSummary: String
        get() = when (repeatMode) {
            REPEAT_ONCE -> "仅一次"
            REPEAT_DAILY -> "每天"
            REPEAT_WEEKLY -> weekdaySummary(repeatFlags).let { if (it == "每天") "每周" else "每$it" }
            REPEAT_MONTHLY -> "每月"
            REPEAT_YEARLY -> "每年"
            else -> "自定义"
        }

    companion object {
        /** ReminderDetails.repeatMode */
        const val REPEAT_ONCE = 0
        const val REPEAT_DAILY = 1
        const val REPEAT_WEEKLY = 5
        const val REPEAT_MONTHLY = 7
        const val REPEAT_YEARLY = 8
    }
}

/** 手环菜单里的一项（DisplayItem）。 */
data class XiaomiDisplayItem(
    val code: String,
    val name: String,
    val enabled: Boolean = true,
    val inMoreSection: Boolean = false,
    val isSettings: Boolean = false,
)

/** 手机当前播放状态（推给手环媒体控制页用）。 */
data class XiaomiMediaState(
    val title: String = "",
    val artist: String = "",
    val playing: Boolean = false,
    val positionSec: Int = 0,
    val durationSec: Int = 0,
    val volume: Int = 0,
)

/** 手环上报的心率监测配置（改开关 / 频率时把其余字段按原样带回去）。 */
data class XiaomiHeartRateConfig(
    val disabled: Boolean = false,
    val intervalMinutes: Int = 10,
    val advancedMonitoring: Boolean = false,
    val breathingScoreOn: Boolean = true,
    val alarmHigh: Int = 0,
    val alarmLow: Int = 0,
)

/** 手环存储占用（System.storageInfo = 44，单位字节）。 */
data class XiaomiStorageInfo(
    val usedBytes: Long = 0L,
    val totalBytes: Long = 0L,
)

/** 同步到 8 Pro 的一条日程（CalendarEvent，type=12 subtype=1）。 */
data class XiaomiCalendarEvent(
    val title: String,
    val description: String = "",
    val location: String = "",
    val startEpochSec: Long,
    val endEpochSec: Long,
    val allDay: Boolean = false,
    val notifyMinutesBefore: Int = 0,
)

/** 手环上的快捷回复短语（CannedMessages，type=7 subtype=9/12）。 */
data class XiaomiCannedMessages(
    val replies: List<String> = emptyList(),
    val minReplies: Int = 0,
    val maxReplies: Int = 0,
)

/** 手环上的一个表盘（WatchfaceInfo）。 */
data class XiaomiWatchfaceInfo(
    val id: String,
    val name: String,
    val active: Boolean = false,
    val canDelete: Boolean = false,
)

/** 表盘安装流程的阶段。 */
enum class XiaomiWatchfaceInstallPhase {
    IDLE,
    PREPARING,
    UPLOADING,
    APPLYING,
    DONE,
    FAILED,
}

data class XiaomiWatchfaceInstallState(
    val phase: XiaomiWatchfaceInstallPhase = XiaomiWatchfaceInstallPhase.IDLE,
    val percent: Int = 0,
    val name: String = "",
    val message: String = "",
)

/**
 * 手环世界时钟（Schedule.worldClocks = 11，type=17 subtype=10/11）。
 *
 * 手环只认小米的城市代码（如 `C173` 里斯本、`C151` 悉尼，见 Gadgetbridge
 * `XiaomiScheduleService.WORLD_CLOCK_CODES`），不认 IANA 时区名。已知映射放这里，
 * 没收录的城市允许用户直接填代码，手环会用 worldClockStatus 校验。
 */
object XiaomiWorldClockCatalog {
    val knownCities: List<Pair<String, String>> = listOf(
        "C173" to "里斯本",
        "C151" to "悉尼",
    )

    fun label(code: String): String {
        val normalized = code.trim().uppercase(Locale.ROOT)
        val known = knownCities.firstOrNull { it.first == normalized }?.second
        return if (known != null) "$known（$normalized）" else normalized
    }

    fun normalize(raw: String): String? {
        val code = raw.trim().uppercase(Locale.ROOT)
        if (code.isEmpty()) return null
        return code.take(16)
    }
}

/**
 * 手环免打扰状态。
 *
 * 新协议（OronBox wear_system.proto SystemID 22/23）用 System.night_mode(23)：
 * mode 1 关闭 / 2 日落自动 / 3 定时。旧固件用 System.dndStatus(11) 的
 * DoNotDisturb.status（0 开启 / 2 关闭），只有开/关两档 —— 用 [MODE_ALWAYS] 表示。
 */
data class XiaomiDndState(
    val mode: Int = MODE_OFF,
    val startMinute: Int = 22 * 60,
    val endMinute: Int = 7 * 60,
) {
    val enabled: Boolean get() = mode != MODE_OFF

    companion object {
        const val MODE_OFF = 1
        const val MODE_SUNSET = 2
        const val MODE_TIMED = 3

        /** 仅旧固件 DoNotDisturb.status 路径使用：手环只回报开/关。 */
        const val MODE_ALWAYS = 0
    }
}
