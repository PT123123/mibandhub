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

/**
 * 手环表盘小组件（WidgetV2，System.widget_v2_list = 29 / widget_group_list = 28）。
 *
 * 8 Pro 表盘左右滑/下滑看到的那几张「卡片」就是这里的 WidgetGroup：
 *   - 组（[XiaomiWidgetGroup]）：sequency 顺序 + style 模板（1024/2048/8192/16384…）+ 若干小组件；
 *   - 小组件（[XiaomiWidget]）：style（1/2/4/5/8/9…）+ function（Function 枚举，16=运动列表）
 *     + sub_type（布局变体编号）+ name + sport_type（function=16 时是 SportType，如 1=户外跑步）。
 *
 * 字段号照 Mi Fitness 3.62.0 的 `wear_system.proto`（OronBox 同源）：
 *   WidgetGroup.List{ groups=1, full=2, config=3 }；Config{ min=1, max=2, styles=3 }；
 *   WidgetGroup{ sequency=1, style=2, widgets=3 }；
 *   WidgetV2{ style=1, function=2, sub_type=3, name=4, sport_type=5, app_id=6, app_name=7, phone_type=8 }。
 */
data class XiaomiWidget(
    val style: Int = 0,
    val function: Int = 0,
    val subType: Int = 0,
    val name: String = "",
    val sportType: Int = 0,
    val appId: String = "",
    val appName: String = "",
    val phoneType: Int = 0,
) {
    /** 界面显示名：运动类小组件（function=16）名字在 sport_type 里，其余直接用 name。 */
    val label: String
        get() = when {
            function == FUNCTION_SPORT && sportType > 0 -> sportLabel(sportType)
            name.isNotBlank() -> name
            else -> "功能 #$function"
        }

    /** 同一小组件的稳定键（从支持列表里回查用）。 */
    val key: String get() = "$style:$function:$subType:$sportType"

    fun toPb(): PbWriter {
        val w = PbWriter().uint(1, style.toLong()).uint(2, function.toLong())
            .uint(3, subType.toLong())
        if (name.isNotEmpty()) w.string(4, name)
        if (sportType > 0) w.uint(5, sportType.toLong())
        if (appId.isNotEmpty()) w.string(6, appId)
        if (appName.isNotEmpty()) w.string(7, appName)
        if (phoneType > 0) w.uint(8, phoneType.toLong())
        return w
    }

    companion object {
        /** Function.SPORT_LIST —— 运动类小组件的 function。 */
        const val FUNCTION_SPORT = 16

        fun parse(r: PbReader): XiaomiWidget = XiaomiWidget(
            style = r.int(1),
            function = r.int(2),
            subType = r.int(3),
            name = r.stringOrEmpty(4),
            sportType = r.int(5),
            appId = r.stringOrEmpty(6),
            appName = r.stringOrEmpty(7),
            phoneType = r.int(8),
        )
    }
}

/** 一组小组件（表盘上的一张卡片/一页）。 */
data class XiaomiWidgetGroup(
    val sequency: Int = 0,
    val style: Int = 0,
    val widgets: List<XiaomiWidget> = emptyList(),
) {
    fun toPb(): PbWriter {
        val w = PbWriter().uint(1, sequency.toLong()).uint(2, style.toLong())
        widgets.forEach { w.message(3, it.toPb()) }
        return w
    }

    companion object {
        fun parse(r: PbReader): XiaomiWidgetGroup = XiaomiWidgetGroup(
            sequency = r.int(1),
            style = r.int(2),
            widgets = r.messages(3).map { XiaomiWidget.parse(it) },
        )
    }
}

/** 手环上的整份小组件组列表 + 手环给的上下限/模板约束（SET 时原样带回）。 */
data class XiaomiWidgetGroupList(
    val groups: List<XiaomiWidgetGroup> = emptyList(),
    val full: Boolean = false,
    val minGroupNumber: Int = 0,
    val maxGroupNumber: Int = 0,
    val supportGroupStyles: Int = 0,
) {
    fun toPb(): PbWriter {
        val w = PbWriter()
        groups.forEach { w.message(1, it.toPb()) }
        if (full) w.bool(2, true)
        if (minGroupNumber > 0 || maxGroupNumber > 0 || supportGroupStyles != 0) {
            w.message(
                3,
                PbWriter()
                    .uint(1, minGroupNumber.toLong())
                    .uint(2, maxGroupNumber.toLong())
                    .uint(3, supportGroupStyles.toLong()),
            )
        }
        return w
    }

    companion object {
        fun parse(r: PbReader): XiaomiWidgetGroupList {
            val config = r.message(3)
            return XiaomiWidgetGroupList(
                groups = r.messages(1).map { XiaomiWidgetGroup.parse(it) },
                full = r.bool(2),
                minGroupNumber = config?.int(1) ?: 0,
                maxGroupNumber = config?.int(2) ?: 0,
                supportGroupStyles = config?.int(3) ?: 0,
            )
        }
    }
}

/** SportType 枚举的中文名（运动类小组件 / 运动相关的显示名）。 */
fun sportLabel(sportType: Int): String = SPORT_LABELS[sportType] ?: "运动 #$sportType"

private val SPORT_LABELS = mapOf(
    1 to "户外跑步",
    2 to "户外步行",
    3 to "室内跑步",
    4 to "登山",
    5 to "越野跑",
    6 to "户外骑行",
    7 to "室内骑行",
    8 to "自由训练",
    9 to "泳池游泳",
    10 to "开放水域游泳",
    11 to "椭圆机",
    12 to "瑜伽",
    13 to "划船机",
    14 to "跳绳",
    15 to "户外徒步",
    16 to "高强度间歇训练",
    17 to "铁人三项",
    18 to "球类",
    19 to "篮球",
    20 to "高尔夫",
    21 to "滑雪",
    22 to "户外步行（类别）",
    23 to "户外非步行（类别）",
    24 to "攀岩",
    25 to "潜水",
    100 to "帆船",
    101 to "桨板",
    102 to "水球",
    103 to "水上运动",
    104 to "冲浪",
    105 to "皮划艇",
    106 to "漂流",
    107 to "赛艇",
    108 to "摩托艇",
    109 to "游泳",
    110 to "驾车",
    111 to "花样游泳",
    112 to "浮潜",
    113 to "风筝冲浪",
    114 to "室内冲浪",
    115 to "龙舟",
    116 to "自由潜水",
    117 to "水肺潜水",
    118 to "器械潜水",
    200 to "攀岩",
    201 to "滑冰",
    202 to "轮滑",
    203 to "跑酷",
    204 to "全地形车",
    205 to "滑翔伞",
    206 to "摩托骑行",
    207 to "足跟走",
    300 to "爬楼机",
    301 to "爬楼梯",
    302 to "踏步机",
    303 to "核心训练",
    304 to "柔韧训练",
    305 to "普拉提",
    306 to "体操",
    307 to "拉伸",
    308 to "力量训练",
    309 to "混合健身",
    310 to "有氧运动",
    311 to "体能训练",
    312 to "墙球",
    313 to "哑铃训练",
    314 to "杠铃训练",
    315 to "举重",
    316 to "硬拉",
    317 to "波比跳",
    318 to "仰卧起坐",
    319 to "功能性训练",
    320 to "上肢训练",
    321 to "下肢训练",
    322 to "腰腹训练",
    323 to "背部训练",
    324 to "动感单车",
    325 to "走步机",
    326 to "台阶训练",
    327 to "单杠",
    328 to "双杠",
    329 to "团体操",
    330 to "搏击",
    331 to "战绳",
    332 to "混合有氧",
    333 to "室内步行",
    399 to "健身房",
    400 to "广场舞",
    401 to "肚皮舞",
    402 to "芭蕾",
    403 to "街舞",
    404 to "尊巴",
    405 to "民族舞",
    406 to "爵士舞",
    407 to "拉丁舞",
    408 to "嘻哈舞",
    409 to "钢管舞",
    410 to "霹雳舞",
    411 to "交际舞",
    412 to "现代舞",
    499 to "舞蹈",
    500 to "拳击",
    501 to "摔跤",
    502 to "武术",
    503 to "太极",
    504 to "泰拳",
    505 to "柔道",
    506 to "跆拳道",
    507 to "空手道",
    508 to "自由搏击",
    509 to "剑术",
    510 to "击剑",
    511 to "柔术",
    600 to "足球",
    601 to "篮球",
    602 to "排球",
    603 to "棒球",
    604 to "垒球",
    605 to "橄榄球",
    606 to "曲棍球",
    607 to "乒乓球",
    608 to "羽毛球",
    609 to "网球",
    610 to "板球",
    611 to "手球",
    612 to "保龄球",
    613 to "壁球",
    614 to "台球",
    615 to "毽球",
    616 to "沙滩足球",
    617 to "沙滩排球",
    618 to "藤球",
    619 to "高尔夫",
    620 to "桌上足球",
    621 to "室内足球",
    622 to "沙包球",
    623 to "地掷球",
    624 to "乐乐球",
    625 to "门球",
    626 to "躲避球",
    627 to "沙狐球",
    700 to "户外滑冰",
    701 to "冰壶",
    702 to "雪上运动",
    703 to "雪地摩托",
    704 to "冰球",
    705 to "雪车",
    706 to "雪橇",
    707 to "室内滑冰",
    708 to "单板滑雪",
    709 to "双板滑雪",
    710 to "越野滑雪",
    800 to "射箭",
    801 to "飞镖",
    802 to "骑马",
    803 to "拔河",
    804 to "呼啦圈",
    805 to "放风筝",
    806 to "钓鱼",
    807 to "飞盘",
    808 to "踢毽子",
    809 to "秋千",
    810 to "体感游戏",
    811 to "电子竞技",
    812 to "舞力全开",
    900 to "国际象棋",
    901 to "跳棋",
    902 to "围棋",
    903 to "桥牌",
    904 to "桌游",
    1000 to "室内攀岩",
    1001 to "户外攀岩",
    10000 to "马术",
    10001 to "田径",
    10002 to "赛车",
)
