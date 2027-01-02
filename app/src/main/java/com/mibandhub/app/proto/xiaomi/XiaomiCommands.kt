package com.mibandhub.app.proto.xiaomi

/**
 * 小米 Vela 命令的 protobuf 构造（字段号照 Gadgetbridge 的 `xiaomi.proto`）。
 *
 * 每个函数返回一条 `Command` 消息的序列化字节，由 [XiaomiBandSession] 套上
 * SPP 帧发出去。解析侧直接用 [PbReader] 读字段，不在这里堆一大堆 DTO。
 */
object XiaomiCommands {

    const val TYPE_AUTH = 1
    const val TYPE_SYSTEM = 2
    const val TYPE_WATCHFACE = 4
    const val TYPE_NOTIFICATION = 7
    const val TYPE_HEALTH = 8
    const val TYPE_WEATHER = 10
    const val TYPE_CALENDAR = 12
    const val TYPE_SCHEDULE = 17
    const val TYPE_MUSIC = 18
    const val TYPE_THIRDPARTY_APP = 20
    const val TYPE_DATA_UPLOAD = 22

    // ---- Auth（type 1）----
    const val AUTH_SEND_USERID = 5
    const val AUTH_NONCE = 26
    const val AUTH_AUTH = 27

    // ---- System（type 2）----
    const val SYS_BATTERY = 1
    const val SYS_DEVICE_INFO = 2
    const val SYS_CLOCK = 3
    const val SYS_MISC_SETTING_GET = 14
    const val SYS_MISC_SETTING_SET = 15
    const val SYS_FIND_PHONE = 17
    const val SYS_FIND_WATCH = 18
    const val SYS_GET_DND_MODE = 22
    const val SYS_DND_MODE_SET = 23
    const val SYS_GET_WRIST_SCREEN = 24
    const val SYS_SET_WRIST_SCREEN = 25
    const val SYS_DISPLAY_ITEMS_GET = 29
    const val SYS_DISPLAY_ITEMS_SET = 30
    const val SYS_GET_APP_LAYOUT = 31
    const val SYS_SET_APP_LAYOUT = 41
    const val SYS_GET_WIDGET_GROUP_LIST = 51
    const val SYS_SET_WIDGET_GROUP_LIST = 52
    const val SYS_GET_SUPPORT_WIDGET_LIST = 53
    const val SYS_GET_STORAGE_INFO = 62
    const val SYS_DEVICE_STATE_GET = 78
    const val SYS_DEVICE_STATE = 79

    // ---- Notification（type 7）----
    const val NOTIF_SEND = 0
    const val NOTIF_DISMISS = 1
    const val NOTIF_CALL_REJECT = 2
    const val NOTIF_CALL_IGNORE = 5
    const val NOTIF_SCREEN_ON_GET = 6
    const val NOTIF_SCREEN_ON_SET = 7
    const val NOTIF_OPEN_ON_PHONE = 8
    const val NOTIF_CANNED_GET = 9
    const val NOTIF_CANNED_SET = 12
    const val NOTIF_CALL_REPLY_SEND = 13
    const val NOTIF_CALL_REPLY_ACK = 14
    const val NOTIF_ICON_REQUEST = 15
    const val NOTIF_ICON_QUERY = 16

    // ---- Health（type 8）----
    const val HEALTH_SET_USER_INFO = 0
    const val HEALTH_FETCH_TODAY = 1
    const val HEALTH_FETCH_PAST = 2
    const val HEALTH_FETCH_REQUEST = 3
    const val HEALTH_FETCH_ACK = 5
    const val HEALTH_SPO2_GET = 8
    const val HEALTH_SPO2_SET = 9
    const val HEALTH_HR_GET = 10
    const val HEALTH_HR_SET = 11
    const val HEALTH_STANDING_GET = 12
    const val HEALTH_STANDING_SET = 13
    const val HEALTH_STRESS_GET = 14
    const val HEALTH_STRESS_SET = 15
    const val HEALTH_GOAL_NOTIFICATION_GET = 21
    const val HEALTH_GOAL_NOTIFICATION_SET = 22
    const val HEALTH_REALTIME_START = 45
    const val HEALTH_REALTIME_STOP = 46
    const val HEALTH_REALTIME_EVENT = 47

    // ---- Schedule（type 17）----
    const val SCHED_ALARMS_GET = 0
    const val SCHED_ALARMS_CREATE = 1
    const val SCHED_ALARMS_EDIT = 2
    const val SCHED_ALARMS_DELETE = 4
    const val SCHED_SLEEP_MODE_GET = 8
    const val SCHED_SLEEP_MODE_SET = 9
    const val SCHED_REMINDERS_GET = 14
    const val SCHED_REMINDERS_CREATE = 15
    const val SCHED_REMINDERS_EDIT = 17
    const val SCHED_REMINDERS_DELETE = 18
    const val SCHED_WORLD_CLOCKS_GET = 10
    const val SCHED_WORLD_CLOCKS_SET = 11

    // ---- Music（type 18）----
    const val MUSIC_GET = 0
    const val MUSIC_SEND = 1
    const val MUSIC_BUTTON = 2

    // ---- Watchface（type 4）----
    const val WF_LIST = 0
    const val WF_SET = 1
    const val WF_DELETE = 2
    const val WF_INSTALL = 4

    // ---- ThirdpartyApp（type 20，第三方快应用）----
    const val THIRDPARTY_GET_LIST = 0
    const val THIRDPARTY_PREPARE_INSTALL = 1
    const val THIRDPARTY_REPORT_RESULT = 2
const val THIRDPARTY_UNINSTALL = 3

    // ---- Calendar（type 12）----
    const val CALENDAR_SET = 1

    // ---- DataUpload（type 22）----
    const val UPLOAD_START = 0
    const val UPLOAD_TYPE_WATCHFACE = 16
    const val UPLOAD_TYPE_NOTIFICATION_ICON = 50
    const val UPLOAD_TYPE_THIRD_PARTY_APP = 64

    private fun cmd(type: Int, subtype: Int, body: PbWriter.() -> Unit = {}): ByteArray {
        val w = PbWriter().uint(1, type.toLong()).uint(2, subtype.toLong())
        w.body()
        return w.toByteArray()
    }

    // ------------------------------------------------------------------
    // 认证
    // ------------------------------------------------------------------

    fun authPhoneNonce(nonce: ByteArray): ByteArray = cmd(TYPE_AUTH, AUTH_NONCE) {
        message(3, PbWriter().message(30, PbWriter().bytes(1, nonce)))
    }

    fun authStep3(encryptedNonces: ByteArray, encryptedDeviceInfo: ByteArray): ByteArray =
        cmd(TYPE_AUTH, AUTH_AUTH) {
            message(
                3,
                PbWriter().message(
                    32,
                    PbWriter().bytes(1, encryptedNonces).bytes(2, encryptedDeviceInfo),
                ),
            )
        }

    fun authSendUserId(userId: String): ByteArray = cmd(TYPE_AUTH, AUTH_SEND_USERID) {
        message(3, PbWriter().string(7, userId))
    }

    // ------------------------------------------------------------------
    // 系统
    // ------------------------------------------------------------------

    fun systemGet(subtype: Int): ByteArray = cmd(TYPE_SYSTEM, subtype)

    fun systemClock(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int,
        millisecond: Int,
        zoneOffsetQuarterHours: Int,
        dstOffsetQuarterHours: Int,
        timezoneName: String,
        isNot24Hour: Boolean,
    ): ByteArray = cmd(TYPE_SYSTEM, SYS_CLOCK) {
        // Command.system(4) → System.clock(4) → Clock{date=1, time=2, timezone=3, isNot24hour=4}
        message(
            4,
            PbWriter().message(
                4,
                PbWriter()
                    .message(
                        1,
                        PbWriter().uint(1, year.toLong()).uint(2, month.toLong()).uint(3, day.toLong()),
                    )
                    .message(
                        2,
                        PbWriter()
                            .uint(1, hour.toLong())
                            .uint(2, minute.toLong())
                            .uint(3, second.toLong())
                            .uint(4, millisecond.toLong()),
                    )
                    .message(
                        3,
                        PbWriter()
                            .sint(1, zoneOffsetQuarterHours)
                            .sint(2, dstOffsetQuarterHours)
                            .string(3, timezoneName),
                    )
                    .bool(4, isNot24Hour),
            ),
        )
    }

    /** 勿扰同步等杂项设置。传 null 表示不改那一项。 */
    fun systemMiscSettingSet(
        wakeScreen: Int? = null,
        onlyWhenPhoneLocked: Int? = null,
        dndSync: Boolean? = null,
        wearingMode: Int? = null,
    ): ByteArray = cmd(TYPE_SYSTEM, SYS_MISC_SETTING_SET) {
        val misc = PbWriter()
        if (wakeScreen != null || onlyWhenPhoneLocked != null) {
            val n = PbWriter()
            if (wakeScreen != null) n.uint(1, wakeScreen.toLong())
            if (onlyWhenPhoneLocked != null) n.uint(2, onlyWhenPhoneLocked.toLong())
            misc.message(1, n)
        }
        if (dndSync != null) {
            misc.message(2, PbWriter().uint(1, if (dndSync) 1L else 0L))
        }
        if (wearingMode != null) {
            misc.message(3, PbWriter().uint(1, wearingMode.toLong()))
        }
        message(4, PbWriter().message(35, misc))
    }

    /** 手环上的「查找手机」：0 = 开始响铃，1 = 停止。 */
    fun systemFindDevice(value: Int): ByteArray = cmd(TYPE_SYSTEM, SYS_FIND_WATCH) {
        message(4, PbWriter().uint(5, value.toLong()))
    }

    /** 手机侧回应「查找手机」：1 = 停止手环上的查找页。 */
    fun systemFindPhoneStop(): ByteArray = cmd(TYPE_SYSTEM, SYS_FIND_PHONE) {
        message(4, PbWriter().uint(5, 1))
    }

    fun systemGetMiscSetting(): ByteArray = systemGet(SYS_MISC_SETTING_GET)

    /**
     * 免打扰（OronBox wear_system.proto：GET_QUIET_MODE=22 / SET_QUIET_MODE=23，
     * System.night_mode=23）：mode 1 关闭 / 2 日落自动 / 3 定时 + 起止时间。
     */
    fun systemSetDndMode(mode: Int, startMinute: Int, endMinute: Int): ByteArray =
        cmd(TYPE_SYSTEM, SYS_DND_MODE_SET) {
            message(
                4,
                PbWriter().message(
                    23,
                    PbWriter()
                        .uint(1, mode.toLong())
                        .message(2, hourMinute(startMinute))
                        .message(3, hourMinute(endMinute)),
                ),
            )
        }

    /** 兼容旧固件：System.dndStatus = 11（DoNotDisturb.status：0 开启 / 2 关闭）。 */
    fun systemSetDndStatus(enabled: Boolean): ByteArray =
        cmd(TYPE_SYSTEM, SYS_DND_MODE_SET) {
            message(
                4,
                PbWriter().message(11, PbWriter().uint(1, if (enabled) 0L else 2L)),
            )
        }

    fun systemGetDndMode(): ByteArray = systemGet(SYS_GET_DND_MODE)

    /**
     * 抬腕亮屏（System.wristScreen = 7）。
     * timingMode: 0 全天开 / 1 定时开 / 2 全天关 / 3 智能；sensitivity: 0 无 / 1 标准 / 2 高。
     */
    fun systemSetWristScreen(
        timingMode: Int,
        startMinute: Int,
        endMinute: Int,
        sensitivity: Int,
    ): ByteArray = cmd(TYPE_SYSTEM, SYS_SET_WRIST_SCREEN) {
        val w = PbWriter().uint(1, timingMode.toLong())
        if (timingMode == 1) {
            w.message(2, hourMinute(startMinute)).message(3, hourMinute(endMinute))
        }
        w.uint(4, sensitivity.toLong())
        message(4, PbWriter().message(7, w))
    }

    fun systemGetWristScreen(): ByteArray = systemGet(SYS_GET_WRIST_SCREEN)

    /** 应用列表布局（System.appLayout = 18）：1 列表 / 2 宫格 / 4 图文宫格。 */
    fun systemSetAppLayout(layout: Int): ByteArray = cmd(TYPE_SYSTEM, SYS_SET_APP_LAYOUT) {
        message(4, PbWriter().message(18, PbWriter().uint(1, layout.toLong())))
    }

    fun systemGetAppLayout(): ByteArray = systemGet(SYS_GET_APP_LAYOUT)

    /**
     * 表盘小组件组（System.widget_group_list = 28）：GET_WIDGET_GROUP_LIST=51 / SET=52。
     * 手环上的 4 张「卡片」（天气+运动、心率+血氧+睡眠、支付+音乐、小爱）就存在这里。
     */
    fun systemGetWidgetGroups(): ByteArray = systemGet(SYS_GET_WIDGET_GROUP_LIST)

    fun systemSetWidgetGroups(list: XiaomiWidgetGroupList): ByteArray =
        cmd(TYPE_SYSTEM, SYS_SET_WIDGET_GROUP_LIST) {
            message(4, PbWriter().message(28, list.toPb()))
        }

    /** 手环支持的小组件清单（GET_SUPPORT_WIDGET_LIST=53 → System.widget_v2_list = 29）。 */
    fun systemGetSupportWidgets(): ByteArray = systemGet(SYS_GET_SUPPORT_WIDGET_LIST)

    fun systemGetStorageInfo(): ByteArray = systemGet(SYS_GET_STORAGE_INFO)

    // ------------------------------------------------------------------
    // 通知
    // ------------------------------------------------------------------

    fun notificationSend(
        packageName: String,
        appName: String,
        title: String,
        body: String,
        timestamp: String,
        id: Int,
        isCall: Boolean = false,
        repliesAllowed: Boolean = false,
        key: String? = null,
        openOnPhone: Boolean = false,
    ): ByteArray = cmd(TYPE_NOTIFICATION, NOTIF_SEND) {
        val n3 = PbWriter()
            .string(1, packageName)
            .string(2, appName)
            .string(3, title)
            .string(4, "")
            .string(5, body)
            .string(6, timestamp)
            .uint(7, id.toLong() and 0xffffffffL)
        if (isCall) {
            n3.bool(8, true)
            n3.bool(11, repliesAllowed)
        }
        if (key != null) {
            n3.string(12, key)
            n3.bool(13, openOnPhone)
        }
        message(9, PbWriter().message(3, PbWriter().message(1, n3)))
    }

    fun notificationDismiss(ids: List<DismissId>): ByteArray = cmd(TYPE_NOTIFICATION, NOTIF_DISMISS) {
        val dismiss = PbWriter()
        for (item in ids) {
            val n = PbWriter().uint(1, item.id.toLong() and 0xffffffffL).string(2, item.packageName)
            if (item.key != null) n.string(4, item.key)
            dismiss.message(1, n)
        }
        message(9, PbWriter().message(4, dismiss))
    }

    data class DismissId(val id: Int, val packageName: String, val key: String? = null)

    fun notificationScreenOnSet(enabled: Boolean): ByteArray =
        cmd(TYPE_NOTIFICATION, NOTIF_SCREEN_ON_SET) {
            message(9, PbWriter().bool(7, enabled))
        }

    fun notificationCannedGet(): ByteArray = cmd(TYPE_NOTIFICATION, NOTIF_CANNED_GET) {
        message(9, PbWriter().bool(8, true))
    }

    /** 设置手环上的快捷回复短语（CannedMessages：minReplies=1, reply=2, maxReplies=3）。 */
    fun notificationCannedSet(replies: List<String>, minReplies: Int, maxReplies: Int): ByteArray =
        cmd(TYPE_NOTIFICATION, NOTIF_CANNED_SET) {
            val canned = PbWriter().uint(1, minReplies.toLong()).uint(3, maxReplies.toLong())
            for (reply in replies) canned.string(2, reply)
            message(9, PbWriter().message(9, canned))
        }

    /** 回应手环的图标查询（NotificationIconQuery=16，回传包名）。 */
    fun notificationIconReply(packageName: String): ByteArray =
        cmd(TYPE_NOTIFICATION, NOTIF_ICON_REQUEST) {
            message(9, PbWriter().message(14, PbWriter().string(1, packageName)))
        }

    /** 日程同步（Calendar.calendarSync=2，type=12 subtype=1；最多 50 条）。 */
    fun calendarSync(events: List<XiaomiCalendarEvent>, disabled: Boolean = false): ByteArray =
        cmd(TYPE_CALENDAR, CALENDAR_SET) {
            val sync = PbWriter()
            if (disabled) sync.bool(2, true)
            for (e in events.take(50)) {
                sync.message(
                    1,
                    PbWriter()
                        .string(1, e.title)
                        .string(2, e.description)
                        .string(3, e.location)
                        .uint(4, e.startEpochSec)
                        .uint(5, e.endEpochSec)
                        .bool(6, e.allDay)
                        .uint(7, e.notifyMinutesBefore.toLong()),
                )
            }
            message(14, PbWriter().message(2, sync))
        }

    fun notificationReplyAck(success: Boolean): ByteArray = cmd(TYPE_NOTIFICATION, NOTIF_CALL_REPLY_ACK) {
        message(9, PbWriter().uint(13, if (success) 0L else 1L))
    }

    // ------------------------------------------------------------------
    // 健康
    // ------------------------------------------------------------------

    fun healthSetUserInfo(
        heightCm: Int,
        weightKg: Float,
        birthdayYyyymmdd: Int,
        gender: Int,
        maxHeartRate: Int,
        goalCalories: Int,
        goalSteps: Int,
        goalStandingHours: Int,
        goalMovingMinutes: Int,
    ): ByteArray = cmd(TYPE_HEALTH, HEALTH_SET_USER_INFO) {
        message(
            10,
            PbWriter().message(
                1,
                PbWriter()
                    .uint(1, heightCm.toLong())
                    .float(2, weightKg)
                    .uint(3, birthdayYyyymmdd.toLong())
                    .uint(4, gender.toLong())
                    .uint(5, maxHeartRate.toLong())
                    .uint(6, goalCalories.toLong())
                    .uint(7, goalSteps.toLong())
                    .uint(9, goalStandingHours.toLong())
                    .uint(11, goalMovingMinutes.toLong()),
            ),
        )
    }

    fun healthFetchToday(): ByteArray = cmd(TYPE_HEALTH, HEALTH_FETCH_TODAY) {
        message(10, PbWriter().message(5, PbWriter().uint(1, 0)))
    }

    fun healthFetchPast(): ByteArray = cmd(TYPE_HEALTH, HEALTH_FETCH_PAST)

    fun healthFetchRequest(fileId7: ByteArray): ByteArray = cmd(TYPE_HEALTH, HEALTH_FETCH_REQUEST) {
        message(10, PbWriter().bytes(2, fileId7))
    }

    fun healthFetchAck(fileId7: ByteArray): ByteArray = cmd(TYPE_HEALTH, HEALTH_FETCH_ACK) {
        message(10, PbWriter().bytes(3, fileId7))
    }

    fun healthRealtimeStart(): ByteArray = cmd(TYPE_HEALTH, HEALTH_REALTIME_START)

    fun healthRealtimeStop(): ByteArray = cmd(TYPE_HEALTH, HEALTH_REALTIME_STOP)

    fun healthHeartRateSet(
        disabled: Boolean,
        intervalMinutes: Int,
        advancedMonitoring: Boolean,
        breathingScoreOn: Boolean,
        alarmHigh: Int,
        alarmLow: Int,
    ): ByteArray = cmd(TYPE_HEALTH, HEALTH_HR_SET) {
        message(
            10,
            PbWriter().message(
                8,
                PbWriter()
                    .bool(1, disabled)
                    .uint(2, intervalMinutes.toLong())
                    .bool(3, alarmHigh > 0)
                    .uint(4, alarmHigh.toLong())
                    .message(5, PbWriter().bool(1, advancedMonitoring))
                    .uint(7, 1)
                    .message(
                        8,
                        PbWriter()
                            .bool(1, alarmLow > 0)
                            .uint(2, alarmLow.toLong()),
                    )
                    .uint(9, if (breathingScoreOn) 1L else 2L),
            ),
        )
    }

    // ------------------------------------------------------------------
    // 8 Pro 专属：健康 / 通知设置
    // ------------------------------------------------------------------

    fun healthGet(subtype: Int): ByteArray = cmd(TYPE_HEALTH, subtype)

    /** 血氧监测配置（Health.spo2 = 7；set subtype 9）。 */
    fun healthSpo2Set(allDayTracking: Boolean, lowAlertThreshold: Int): ByteArray =
        cmd(TYPE_HEALTH, HEALTH_SPO2_SET) {
            val alarmLow = PbWriter().bool(1, lowAlertThreshold > 0)
            if (lowAlertThreshold > 0) alarmLow.uint(2, lowAlertThreshold.toLong())
            message(
                10,
                PbWriter().message(
                    7,
                    PbWriter()
                        .uint(1, 1)
                        .bool(2, allDayTracking)
                        .message(4, alarmLow),
                ),
            )
        }

    /** 压力监测配置（Health.stress = 10；set subtype 15）。 */
    fun healthStressSet(allDayTracking: Boolean, relaxReminder: Boolean): ByteArray =
        cmd(TYPE_HEALTH, HEALTH_STRESS_SET) {
            message(
                10,
                PbWriter().message(
                    10,
                    PbWriter()
                        .bool(1, allDayTracking)
                        .message(2, PbWriter().bool(1, relaxReminder).uint(2, 0)),
                ),
            )
        }

    /** 达标通知（Health.goalNotification = 13；set subtype 22）。 */
    fun healthGoalNotificationSet(enabled: Boolean): ByteArray =
        cmd(TYPE_HEALTH, HEALTH_GOAL_NOTIFICATION_SET) {
            message(10, PbWriter().message(13, PbWriter().bool(1, enabled).uint(2, 1)))
        }

    /** 久坐提醒（Health.standingReminder = 9；set subtype 13）。 */
    fun healthStandingReminderSet(
        enabled: Boolean,
        startMinute: Int,
        endMinute: Int,
        dnd: Boolean,
        dndStartMinute: Int,
        dndEndMinute: Int,
    ): ByteArray = cmd(TYPE_HEALTH, HEALTH_STANDING_SET) {
        message(
            10,
            PbWriter().message(
                9,
                PbWriter()
                    .bool(1, enabled)
                    .message(2, hourMinute(startMinute))
                    .message(3, hourMinute(endMinute))
                    .bool(4, dnd)
                    .message(6, hourMinute(dndStartMinute))
                    .message(7, hourMinute(dndEndMinute)),
            ),
        )
    }

    fun notificationScreenOnGet(): ByteArray = cmd(TYPE_NOTIFICATION, NOTIF_SCREEN_ON_GET)

    /** 手环菜单（System.displayItems = 10；get 29 / set 30）。 */
    fun systemDisplayItemsGet(): ByteArray = systemGet(SYS_DISPLAY_ITEMS_GET)

    fun systemDisplayItemsSet(items: List<XiaomiDisplayItem>): ByteArray =
        cmd(TYPE_SYSTEM, SYS_DISPLAY_ITEMS_SET) {
            val list = PbWriter()
            // 启用的排前面，停用的排后面（照 GB 的 setDisplayItems：先 main、再 more、最后 disabled）。
            val ordered = items.filter { it.enabled } + items.filter { !it.enabled }
            for (item in ordered) {
                val w = PbWriter().string(1, item.code).string(2, item.name).uint(5, 1)
                if (item.isSettings) w.uint(4, 1)
                if (!item.enabled && !item.isSettings) w.bool(3, true)
                if (item.enabled && item.inMoreSection) w.bool(6, true)
                list.message(1, w)
            }
            message(4, PbWriter().message(10, list))
        }

    // ------------------------------------------------------------------
    // 闹钟 / 睡眠模式（Schedule, type 17）
    // ------------------------------------------------------------------

    private fun hourMinute(minuteOfDay: Int): PbWriter =
        PbWriter()
            .uint(1, ((minuteOfDay % 1440 + 1440) % 1440 / 60).toLong())
            .uint(2, ((minuteOfDay % 1440 + 1440) % 1440 % 60).toLong())

    private fun hourMinute(hour: Int, minute: Int): PbWriter =
        PbWriter().uint(1, hour.toLong()).uint(2, minute.toLong())

    private fun alarmDetails(alarm: XiaomiAlarm): PbWriter {
        val details = PbWriter()
            .message(2, hourMinute(alarm.hour, alarm.minute))
            .uint(3, alarm.repeatMode.toLong())
            .bool(5, alarm.enabled)
            .uint(7, if (alarm.smart) XiaomiAlarm.SMART_ON.toLong() else XiaomiAlarm.SMART_OFF.toLong())
        if (alarm.repeatMode == XiaomiAlarm.REPEAT_WEEKLY) {
            details.uint(4, (alarm.repeatFlags and XiaomiAlarm.ALL_DAYS).toLong())
        }
        return details
    }

    fun scheduleGetAlarms(): ByteArray = cmd(TYPE_SCHEDULE, SCHED_ALARMS_GET)

    /** Schedule.createAlarm = 2；Command.schedule = 19。 */
    fun scheduleCreateAlarm(alarm: XiaomiAlarm): ByteArray =
        cmd(TYPE_SCHEDULE, SCHED_ALARMS_CREATE) {
            message(19, PbWriter().message(2, alarmDetails(alarm)))
        }

    /** Schedule.editAlarm = 3：Alarm{id=1, alarmDetails=2}。 */
    fun scheduleEditAlarm(alarm: XiaomiAlarm): ByteArray =
        cmd(TYPE_SCHEDULE, SCHED_ALARMS_EDIT) {
            message(
                19,
                PbWriter().message(
                    3,
                    PbWriter()
                        .uint(1, alarm.id.toLong())
                        .message(2, alarmDetails(alarm)),
                ),
            )
        }

    /** Schedule.deleteAlarm = 5：AlarmDelete{repeated id = 1}。 */
    fun scheduleDeleteAlarms(ids: List<Int>): ByteArray =
        cmd(TYPE_SCHEDULE, SCHED_ALARMS_DELETE) {
            val delete = PbWriter()
            for (id in ids) delete.uint(1, id.toLong())
            message(19, PbWriter().message(5, delete))
        }

    fun scheduleGetSleepMode(): ByteArray = cmd(TYPE_SCHEDULE, SCHED_SLEEP_MODE_GET)

    /** Schedule.sleepMode = 9：SleepMode{enabled=1, schedule=2{start=1, end=2, unknown3=3}}。 */
    fun scheduleSetSleepMode(
        enabled: Boolean,
        startMinute: Int,
        endMinute: Int,
    ): ByteArray = cmd(TYPE_SCHEDULE, SCHED_SLEEP_MODE_SET) {
        message(
            19,
            PbWriter().message(
                9,
                PbWriter()
                    .bool(1, enabled)
                    .message(
                        2,
                        PbWriter()
                            .message(1, hourMinute(startMinute))
                            .message(2, hourMinute(endMinute))
                            .uint(3, 0),
                    ),
            ),
        )
    }

    // ------------------------------------------------------------------
    // 日程提醒（Schedule，type 17 subtype 14/15/17/18）
    // ------------------------------------------------------------------

    /** ReminderDetails：date=1 / time=2 / repeatMode=3 / repeatFlags=4 / title=5。 */
    private fun reminderDetails(reminder: XiaomiReminder): PbWriter {
        val details = PbWriter()
            .message(
                1,
                PbWriter()
                    .uint(1, reminder.year.toLong())
                    .uint(2, reminder.month.toLong())
                    .uint(3, reminder.day.toLong()),
            )
            .message(2, hourMinute(reminder.hour, reminder.minute))
            .uint(3, reminder.repeatMode.toLong())
        if (reminder.repeatMode == XiaomiReminder.REPEAT_WEEKLY) {
            details.uint(4, (reminder.repeatFlags and XiaomiAlarm.ALL_DAYS).toLong())
        }
        details.string(5, reminder.title)
        return details
    }

    fun scheduleGetReminders(): ByteArray = cmd(TYPE_SCHEDULE, SCHED_REMINDERS_GET)

    /** Schedule.createReminder = 14（只带 ReminderDetails，id 由手环分配）。 */
    fun scheduleCreateReminder(reminder: XiaomiReminder): ByteArray =
        cmd(TYPE_SCHEDULE, SCHED_REMINDERS_CREATE) {
            message(19, PbWriter().message(14, reminderDetails(reminder)))
        }

    /** Schedule.editReminder = 15：Reminder{id=1, reminderDetails=2}。 */
    fun scheduleEditReminder(reminder: XiaomiReminder): ByteArray =
        cmd(TYPE_SCHEDULE, SCHED_REMINDERS_EDIT) {
            message(
                19,
                PbWriter().message(
                    15,
                    PbWriter()
                        .uint(1, reminder.id.toLong())
                        .message(2, reminderDetails(reminder)),
                ),
            )
        }

    /** Schedule.deleteReminder = 17：ReminderDelete{repeated id = 1}。 */
    fun scheduleDeleteReminders(ids: List<Int>): ByteArray =
        cmd(TYPE_SCHEDULE, SCHED_REMINDERS_DELETE) {
            val delete = PbWriter()
            for (id in ids) delete.uint(1, id.toLong())
            message(19, PbWriter().message(17, delete))
        }

    // ------------------------------------------------------------------
    // 世界时钟（Schedule.worldClocks = 11，type=17 subtype=10/11）
    // ------------------------------------------------------------------

    fun scheduleGetWorldClocks(): ByteArray = cmd(TYPE_SCHEDULE, SCHED_WORLD_CLOCKS_GET)

    /** Schedule.worldClocks = 11：WorldClocks{repeated string worldClock = 1}，整表下发。 */
    fun scheduleSetWorldClocks(codes: List<String>): ByteArray =
        cmd(TYPE_SCHEDULE, SCHED_WORLD_CLOCKS_SET) {
            val list = PbWriter()
            for (code in codes) list.string(1, code)
            message(19, PbWriter().message(11, list))
        }

    // ------------------------------------------------------------------
    // 媒体控制（Music, type 18）
    // ------------------------------------------------------------------

    /** Music.musicInfo = 1；Command.music = 20。state: 0 未播放 / 1 播放中 / 2 暂停。 */
    fun musicInfo(
        state: Int,
        volume: Int,
        track: String,
        artist: String,
        positionSec: Int,
        durationSec: Int,
    ): ByteArray = cmd(TYPE_MUSIC, MUSIC_SEND) {
        message(
            20,
            PbWriter().message(
                1,
                PbWriter()
                    .uint(1, state.toLong())
                    .uint(2, volume.coerceIn(0, 100).toLong())
                    .string(4, track)
                    .string(5, artist)
                    .uint(6, positionSec.coerceAtLeast(0).toLong())
                    .uint(7, durationSec.coerceAtLeast(0).toLong()),
            ),
        )
    }

    // ------------------------------------------------------------------
    // 表盘（Watchface, type 4）与数据上传（DataUpload, type 22）
    // ------------------------------------------------------------------

    fun watchfaceList(): ByteArray = cmd(TYPE_WATCHFACE, WF_LIST)

    /** 切换当前表盘：Watchface.watchfaceId = 2。 */
    fun watchfaceSet(id: String): ByteArray = cmd(TYPE_WATCHFACE, WF_SET) {
        message(6, PbWriter().string(2, id))
    }

    /** 删除表盘：Watchface.watchfaceId = 2。 */
    fun watchfaceDelete(id: String): ByteArray = cmd(TYPE_WATCHFACE, WF_DELETE) {
        message(6, PbWriter().string(2, id))
    }

    /** 开始安装表盘：Watchface.watchfaceInstallStart = 6{id=1, size=2}。 */
    fun watchfaceInstallStart(id: String, size: Int): ByteArray = cmd(TYPE_WATCHFACE, WF_INSTALL) {
        message(
            6,
            PbWriter().message(
                6,
                PbWriter()
                    .string(1, id)
                    .uint(2, size.toLong()),
            ),
        )
    }

    /** 数据上传请求：Command.dataUpload = 24 → DataUpload.dataUploadRequest = 1{type=1, md5sum=2, size=3}。 */
    fun dataUploadRequest(type: Int, md5: ByteArray, size: Int): ByteArray =
        cmd(TYPE_DATA_UPLOAD, UPLOAD_START) {
            message(
                24,
                PbWriter().message(
                    1,
                    PbWriter()
                        .uint(1, type.toLong())
                        .bytes(2, md5)
                        .uint(3, size.toLong()),
                ),
            )
        }

    /**
     * 快应用安装准备：ThirdpartyApp（type=20）id=1 PREPARE_INSTALL_APP，
     * payload field 22 = thirdparty_app → ThirdpartyApp.install_request(2) =
     * AppInstaller.Request{package_name=1, version_code=2, package_size=3}。
     * 手环回同 id 的 install_response(3){prepare_status=1}，READY(0) 才能继续上传。
     * （协议对照 OronBox protos/xiaomi/wear_thirdparty_app.proto，与 Gadgetbridge 同源）
     */
    fun thirdpartyPrepareInstall(packageName: String, versionCode: Long, size: Int): ByteArray =
        cmd(TYPE_THIRDPARTY_APP, THIRDPARTY_PREPARE_INSTALL) {
            message(
                22,
                PbWriter().message(
                    2,
                    PbWriter()
                        .string(1, packageName)
                        .uint(2, versionCode)
                        .uint(3, size.toLong()),
                ),
            )
        }

    /**
     * 查已装快应用列表：ThirdpartyApp（type=20）id=0 GET_INSTALLED_LIST，
     * 手环回同 id 的 app_item_list(1){repeated AppItem{package_name=1,
     * fingerprint=2, version_code=3, can_remove=4, app_name=5}}。
     */
    fun thirdpartyGetInstalledList(): ByteArray =
        cmd(TYPE_THIRDPARTY_APP, THIRDPARTY_GET_LIST) {}

    /**
     * 快应用卸载：ThirdpartyApp（type=20）id=3 UNINSTALL_APP，
     * payload field 5 = uninstall_request{package_name=1}。
     * 手环**不回复**（静默卸载），成没成用 GET_INSTALLED_LIST 核对。
     * 2027-01-02 真机探测确认：id=3 + field 5 生效；id=3 + field 2（install_request
     * 形状）无反应。GB 的 xiaomi.proto 没有 ThirdpartyApp，OronBox 也只做安装，
     * 这组字段号是拿已装应用试出来的。
     */
    fun thirdpartyUninstall(packageName: String): ByteArray =
        cmd(TYPE_THIRDPARTY_APP, THIRDPARTY_UNINSTALL) {
            message(22, PbWriter().message(5, PbWriter().string(1, packageName)))
        }
}
