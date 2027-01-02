package com.mibandhub.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.mibandhub.app.link.LinkRole
import com.mibandhub.app.proto.xiaomi.XiaomiAlarm
import com.mibandhub.app.proto.xiaomi.XiaomiDndState
import com.mibandhub.app.proto.xiaomi.XiaomiDisplayItem
import com.mibandhub.app.proto.xiaomi.XiaomiReminder
import com.mibandhub.app.proto.xiaomi.XiaomiWidget
import com.mibandhub.app.proto.xiaomi.XiaomiWidgetGroup
import com.mibandhub.app.proto.xiaomi.XiaomiWidgetGroupList
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.bandDataStore: DataStore<Preferences> by preferencesDataStore(name = "band")

/**
 * 设备配置、测量/睡眠历史与通知设置的本地存储。
 *
 * 注意：AuthKey 等同于手环的控制权，这里和 Gadgetbridge 一样存在应用私有目录里，
 * 不上云、不导出。卸载应用即一并清除。
 */
class BandPrefs(private val context: Context) {

    companion object {
        /**
         * 官方「检测频率」的四个档位（分钟），也是协议允许下发的值。
         *
         * 1 分钟那档基本等于连续测量，手环续航掉得最厉害；30 分钟最省电。
         */
        val AUTO_HR_INTERVALS = listOf(1, 5, 10, 30)

        /** 自动心率检测的默认档位 —— 官方标称 15 天续航的测试条件正是 30 分钟这一档。 */
        const val AUTO_HR_DEFAULT_INTERVAL = 30

        /** 闪光灯 PPG 采样的可选时长（秒），界面和 [com.mibandhub.app.ppg.PpgMeasureController] 共用。 */
        val PPG_DURATION_OPTIONS = listOf(15, 20, 30)

        const val PPG_DURATION_DEFAULT_SEC = 20

        /** GymBuddy 的包名：训练提醒默认按「可操作通知」处理。 */
        const val GYM_BUDDY_PACKAGE = "com.pt123123.gymbuddy"
    }

    private object Keys {
        val MAC = stringPreferencesKey("device_mac")
        val NAME = stringPreferencesKey("device_name")
        val AUTH_KEY = stringPreferencesKey("auth_key")
        /** 型号名（[DeviceKind.name]）。老数据没有这个键，按手环 5 算。 */
        val DEVICE_KIND = stringPreferencesKey("device_kind")

        /**
         * 多设备配对表（JSON 数组）与当前设备 MAC。
         * 老的 MAC/NAME/AUTH_KEY/DEVICE_KIND 键继续保留并始终镜像「当前设备」，
         * 兼容外部读取与升级迁移（见 [migrateLegacyData]）。
         */
        val DEVICES = stringPreferencesKey("devices")
        val ACTIVE_MAC = stringPreferencesKey("active_device_mac")

        /**
         * 按设备打标的新版数据键（多一列 deviceId）。老 key 继续按老列数镜像「合并视图」，
         * 跨端契约（桌面端按固定列数解析）不受影响。
         */
        val SLEEP_HISTORY_V2 = stringPreferencesKey("sleep_history_v2")
        val HEART_RATE_SERIES_V2 = stringPreferencesKey("heart_rate_series_v2")
        val MEASURE_HISTORY_V2 = stringPreferencesKey("measure_history_v2")
        val BATTERY_HISTORY_V2 = stringPreferencesKey("battery_history_v2")
        val AUTO_CONNECT = booleanPreferencesKey("auto_connect")
        val FORWARD_NOTIFICATIONS = booleanPreferencesKey("forward_notifications")
        val HAS_DEVICE = booleanPreferencesKey("has_device")
        val MEASURE_HISTORY = stringPreferencesKey("measure_history")

        /**
         * 手机闪光灯 PPG 测出来的记录，**独立一个 key**。
         *
         * 不往 measure_history 里加列：桌面端 `sources/shouhuan.rs` 按固定 3 列解析
         * 那个 key，多一列它会把新记录整行丢掉。物理分开、App 内合并展示，
         * 桌面端靠 key 名识别来源（见 [HeartRateSource]）。
         */
        val PPG_MEASURE_HISTORY = stringPreferencesKey("ppg_measure_history")

        /**
         * 闪光灯测量的事后状态标注：每行 "finishedAtMillis|状态 id"。
         *
         * 单独一个 key 而不是往 [PPG_MEASURE_HISTORY] 加第 5 列 —— 那份 CSV 的列数
         * 是跨端契约，桌面端按固定列数解析，加列会把整行丢掉。
         */
        val PPG_MEASURE_ACTIVITY = stringPreferencesKey("ppg_measure_activity")

        /** 闪光灯采样时长（秒），取值见 [BandPrefs.PPG_DURATION_OPTIONS]。 */
        val PPG_DURATION_SEC = intPreferencesKey("ppg_duration_sec")

        // ---- 睡眠历史 ----
        val SLEEP_HISTORY = stringPreferencesKey("sleep_history")

        // ---- 心率分钟样本（桌面控件的心率曲线数据源）----
        val HEART_RATE_SERIES = stringPreferencesKey("heart_rate_series")

        /** 手环同步来的真实睡眠是否已经落过盘 —— 决定演示种子还能不能播种。 */
        val SLEEP_REAL_SYNCED = booleanPreferencesKey("sleep_real_synced")

        /** 记录是否由 v2 解析（kind/强度语义修正）产生 —— 之前的整批数据不可信。 */
        val SLEEP_PARSER_V2 = booleanPreferencesKey("sleep_parser_v2")

        // ---- 通知详细设置 ----
        val DND_ENABLED = booleanPreferencesKey("dnd_enabled")
        val DND_START = intPreferencesKey("dnd_start")
        val DND_END = intPreferencesKey("dnd_end")
        /**
         * **老版本**的关键词键：一个关键词列表 + 白/黑模式二选一。
         * 现在关键词拆成白名单 / 黑名单两份（同时生效），这两个键不再写入，
         * 只在读配置时用于把老数据搬到新键（见 keywordBlacklistRules / keywordWhitelistRules）。
         */
        val LEGACY_KEYWORD_BLACKLIST = booleanPreferencesKey("keyword_blacklist")
        val LEGACY_KEYWORDS = stringPreferencesKey("keywords")

        /** 关键词黑名单 / 白名单：每行 "关键词|包名,包名"（包名留空 = 全部应用）。 */
        val KEYWORD_BLACKLIST_RULES = stringPreferencesKey("keyword_blacklist_rules")
        val KEYWORD_WHITELIST = stringPreferencesKey("keyword_whitelist")

        /**
         * 敏感信息过滤：总开关（默认关）+ 内置识别（每行 "类型|开关|包名,包名"）
         * + 自定义敏感词（每行 "词|包名,包名"）。
         */
        val SENSITIVE_ENABLED = booleanPreferencesKey("sensitive_enabled")
        val SENSITIVE_BUILTIN = stringPreferencesKey("sensitive_builtin")
        val SENSITIVE_CUSTOM = stringPreferencesKey("sensitive_custom")

        /** 应用名单模式：false = 白名单（名单内才转发），true = 黑名单（名单内不转发）。 */
        val APP_FILTER_BLACKLIST = booleanPreferencesKey("app_filter_blacklist")
        val DEDUPE_ENABLED = booleanPreferencesKey("dedupe_enabled")
        val DEDUPE_SECONDS = intPreferencesKey("dedupe_seconds")
        val NOTIFY_ONLY_LOCKED = booleanPreferencesKey("notify_only_locked")
        val NOTIFY_VIBRATION = stringPreferencesKey("notify_vibration")

        /**
         * 转发常驻/前台服务通知：默认关（音乐播放器、下载进度这类常驻卡是噪音）。
         * 打开后这类通知继续走白名单等其余过滤。
         */
        val FORWARD_ONGOING = booleanPreferencesKey("forward_ongoing")
        val APP_RULES = stringPreferencesKey("app_rules")

        // ---- 来电控制 ----
        val CALL_ALERT = booleanPreferencesKey("call_alert_enabled")
        val CALL_REJECT = booleanPreferencesKey("call_reject_enabled")
        val CALL_MUTE = booleanPreferencesKey("call_mute_enabled")
        val CALL_THIRD_PARTY = booleanPreferencesKey("call_third_party_enabled")

        /** 通知快捷操作总开关：允许指定应用的通知复用手环来电页的两个按键。 */
        val NOTIFY_ACTIONABLE = booleanPreferencesKey("notify_actionable_enabled")

        /** GymBuddy 默认「可操作」的一次性迁移标记。 */
        val GYM_ACTIONABLE_MIGRATED = booleanPreferencesKey("gym_actionable_migrated")

        /** 真实推到手环的通知记录（最近推送页），新的在前。 */
        val RECENT_NOTIFICATIONS = stringPreferencesKey("recent_notifications")

        // ---- 主从转发：从机不连手环蓝牙，把过滤后的通知经局域网发给主机，由主机推手环 ----
        /** 本机角色："none" 独立使用 / "master" 主机（连手环）/ "slave" 从机（不连手环）。 */
        val LINK_ROLE = stringPreferencesKey("link_role")

        /** 本机在主从链路里的名字，主机用来宣告、从机随消息带上（主机记录里显示来源）。 */
        val LINK_ALIAS = stringPreferencesKey("link_alias")

        /** 6 位配对码：主机生成展示，从机填入。局域网 HTTP 请求凭它过门禁。 */
        val LINK_PAIRING_CODE = stringPreferencesKey("link_pairing_code")

        /** 从机的备用主机地址 "ip:端口"，仅在自动发现不可用时使用。 */
        val LINK_MANUAL_HOST = stringPreferencesKey("link_manual_host")

        /** 从机选中的主机指纹（空 = 自动选任一发现的主机）。 */
        val LINK_SELECTED_MASTER = stringPreferencesKey("link_selected_master")

        /** 从机记住的选中主机最近地址 "ip:端口" —— 重启后第一次发送、组播还没到时用。 */
        val LINK_SELECTED_ENDPOINT = stringPreferencesKey("link_selected_endpoint")

        /** 手环电量读数历史（时间点 + 电量）。永久保存，不清理。 */
        val BATTERY_HISTORY = stringPreferencesKey("battery_history")

        /** 上次成功连上（认证通过）手环的时间，epoch 毫秒。通知栏在断连时回显用。 */
        val LAST_CONNECTED_AT = longPreferencesKey("last_connected_at")

        // ---- 睡眠监测（手机侧开关）：控制应用打开时是否自动拉取睡眠。手环睡眠是
        // 硬件常开的，协议层没有关闭命令，所以这里只管应用自己的自动同步行为。----
        val SLEEP_MONITOR = booleanPreferencesKey("sleep_monitor")

        // ---- 手环本机设置（连接成功后整套下发，字节协议见 proto/BandSettings）----
        val SET_WEAR_LEFT = booleanPreferencesKey("band_wear_left")
        val SET_LIFT_WAKE = booleanPreferencesKey("band_lift_wake")
        val SET_SWIPE_UNLOCK = booleanPreferencesKey("band_swipe_unlock")
        val SET_DISCONNECT_ALERT = booleanPreferencesKey("band_disconnect_alert")

        /** 全天自动心率检测（手环侧）：默认**关**，手环不再全天定时探测心率。 */
        val SET_AUTO_HR = booleanPreferencesKey("band_auto_hr")

        /** 自动心率检测的探测间隔（分钟），取值见 [BandPrefs.AUTO_HR_INTERVALS]。 */
        val SET_AUTO_HR_INTERVAL = intPreferencesKey("band_auto_hr_interval")
        val SET_DND_MODE = stringPreferencesKey("band_dnd_mode")
        val SET_DND_START = intPreferencesKey("band_dnd_start")
        val SET_DND_END = intPreferencesKey("band_dnd_end")
        val SET_NIGHT_MODE = stringPreferencesKey("band_night_mode")
        val SET_NIGHT_START = intPreferencesKey("band_night_start")
        val SET_NIGHT_END = intPreferencesKey("band_night_end")
        val MENU_ORDER = stringPreferencesKey("band_menu_order")
        val SHORTCUT_ORDER = stringPreferencesKey("band_shortcut_order")

        // ---- 天气同步（手机取天气 → 推手环天气页）----
        /** 总开关，默认开。关掉后自动与手动都不再取数下发。 */
        val WEATHER_ENABLED = booleanPreferencesKey("weather_sync_enabled")

        /** 手填城市；空 = 按网络出口 IP 自动定位（约到城市级）。 */
        val WEATHER_CITY = stringPreferencesKey("weather_city")

        /** 上次成功下发的时间，界面用来显示「几点更新的」。 */
        val WEATHER_LAST_AT = longPreferencesKey("weather_last_at")

        /** 上次成功下发的摘要，例如「广州 18°C 阴」。 */
        val WEATHER_LAST_SUMMARY = stringPreferencesKey("weather_last_summary")

        // ---- 自定义表盘睡眠借槽（把昨睡/今起写进日落与闹钟槽）----
        val SLEEP_SLOT_BRIDGE = booleanPreferencesKey("sleep_slot_bridge")

        // ---- 手机状态提醒（手机这边发生事件 → 发到手环）----
        val REMIND_ON_CONNECT = booleanPreferencesKey("remind_on_connect")
        val REMIND_LOW_BATTERY = booleanPreferencesKey("remind_low_battery")
        val REMIND_LOW_BATTERY_PCT = intPreferencesKey("remind_low_battery_pct")
        val REMIND_FULLY_CHARGED = booleanPreferencesKey("remind_fully_charged")

        // ---- 小米手环 8 Pro 专属（独立一组键，不跟手环 5 的设置混用）----
        /** 手环闹钟列表（JSON 数组）。从手环读取/改动后由会话层回写。 */
        val XIAO_ALARMS = stringPreferencesKey("xiao_alarms")
        val XIAO_ALARM_MAX = intPreferencesKey("xiao_alarm_max")
        /** 手环日程提醒列表（JSON 数组）与手环支持的上限。 */
        val XIAO_REMINDERS = stringPreferencesKey("xiao_reminders")
        val XIAO_REMINDER_MAX = intPreferencesKey("xiao_reminder_max")
        /** 手环菜单项（JSON 数组，含顺序、启用与分组）。 */
        val XIAO_DISPLAY_ITEMS = stringPreferencesKey("xiao_display_items")
        /** 应用布局：1 列表 / 2 宫格 / 4 图文宫格。 */
        val XIAO_APP_LAYOUT = intPreferencesKey("xiao_app_layout")
        /** 抬腕亮屏：timingMode 0 全天开 / 1 定时 / 2 全天关 / 3 智能，灵敏度 0/1/2。 */
        val XIAO_WRIST_MODE = intPreferencesKey("xiao_wrist_mode")
        val XIAO_WRIST_START = intPreferencesKey("xiao_wrist_start")
        val XIAO_WRIST_END = intPreferencesKey("xiao_wrist_end")
        val XIAO_WRIST_SENSITIVITY = intPreferencesKey("xiao_wrist_sensitivity")
        /** 自动心率检测：关闭 / 间隔（0 智能、1、10、30 分钟）。 */
        val XIAO_HR_DISABLED = booleanPreferencesKey("xiao_hr_disabled")
        val XIAO_HR_INTERVAL = intPreferencesKey("xiao_hr_interval")
        /** 高精度睡眠监测（advancedMonitoring：用心率辅助睡眠检测）与睡眠呼吸质量监测（breathingScore=1 开、2 关）。 */
        val XIAO_ADVANCED_MONITORING = booleanPreferencesKey("xiao_advanced_monitoring")
        val XIAO_BREATHING_SCORE = booleanPreferencesKey("xiao_breathing_score")
        /** 血氧全天监测与低血氧提醒阈值（0 = 不提醒）。 */
        val XIAO_SPO2_ALL_DAY = booleanPreferencesKey("xiao_spo2_all_day")
        val XIAO_SPO2_LOW = intPreferencesKey("xiao_spo2_low")
        /** 压力全天监测与放松提醒。 */
        val XIAO_STRESS_ALL_DAY = booleanPreferencesKey("xiao_stress_all_day")
        val XIAO_STRESS_RELAX = booleanPreferencesKey("xiao_stress_relax")
        /** 每日目标达标通知。 */
        val XIAO_GOAL_NOTIFY = booleanPreferencesKey("xiao_goal_notify")
        /** 收到通知时点亮手环屏幕。 */
        val XIAO_SCREEN_ON_NOTIFY = booleanPreferencesKey("xiao_screen_on_notify")
        /** 久坐提醒（开关 / 时段 / 午休免打扰时段）。 */
        val XIAO_STANDING_ENABLED = booleanPreferencesKey("xiao_standing_enabled")
        val XIAO_STANDING_START = intPreferencesKey("xiao_standing_start")
        val XIAO_STANDING_END = intPreferencesKey("xiao_standing_end")
        val XIAO_STANDING_DND = booleanPreferencesKey("xiao_standing_dnd")
        val XIAO_STANDING_DND_START = intPreferencesKey("xiao_standing_dnd_start")
        val XIAO_STANDING_DND_END = intPreferencesKey("xiao_standing_dnd_end")
        /** 睡眠模式（手环的定时睡眠模式）。 */
        val XIAO_SLEEP_MODE_ENABLED = booleanPreferencesKey("xiao_sleep_mode_enabled")
        val XIAO_SLEEP_MODE_START = intPreferencesKey("xiao_sleep_mode_start")
        val XIAO_SLEEP_MODE_END = intPreferencesKey("xiao_sleep_mode_end")
        /** 手环控制手机媒体播放。 */
        val XIAO_MUSIC_ENABLED = booleanPreferencesKey("xiao_music_enabled")
        /** 手环上的表盘列表（JSON 数组）。 */
        val XIAO_WATCHFACES = stringPreferencesKey("xiao_watchfaces")
        /** 8 Pro 日历同步开关（type=12 subtype=1）。 */
        val XIAO_CALENDAR_SYNC = booleanPreferencesKey("xiao_calendar_sync")
        /** 8 Pro 快捷回复短语（JSON 数组，type=7 subtype=9/12）。 */
        val XIAO_CANNED_MESSAGES = stringPreferencesKey("xiao_canned_messages")
        /** 8 Pro 世界时钟（城市代码 JSON 数组，type=17 subtype=10/11）。 */
        val XIAO_WORLD_CLOCKS = stringPreferencesKey("xiao_world_clocks")
        /** 8 Pro 免打扰：mode 1 关 / 2 日落自动 / 3 定时（0 仅旧固件开关路径=全天开）。 */
        val XIAO_DND_MODE = intPreferencesKey("xiao_dnd_mode")
        val XIAO_DND_START = intPreferencesKey("xiao_dnd_start")
        val XIAO_DND_END = intPreferencesKey("xiao_dnd_end")
        /** 8 Pro 表盘小组件组（JSON：groups + full + config）。 */
        val XIAO_WIDGET_GROUPS = stringPreferencesKey("xiao_widget_groups")
        /** 8 Pro 手环支持的小组件清单（JSON 数组）。 */
        val XIAO_SUPPORT_WIDGETS = stringPreferencesKey("xiao_support_widgets")
    }

    // ---- 多设备配对 ----
    /** 全部已配对的设备（含当前设备）。 */
    val devices: Flow<List<PairedDevice>> = context.bandDataStore.data.map { decodeDevices(it) }

    /** 当前设备 MAC；没有配对设备时为 null。 */
    val activeMac: Flow<String?> = context.bandDataStore.data.map { activeDeviceOf(it)?.mac }

    val mac: Flow<String?> = context.bandDataStore.data.map { activeDeviceOf(it)?.mac }
    val name: Flow<String?> = context.bandDataStore.data.map { activeDeviceOf(it)?.name }
    val authKey: Flow<String?> = context.bandDataStore.data.map { activeDeviceOf(it)?.authKey }
    val deviceKind: Flow<DeviceKind> =
        context.bandDataStore.data.map { activeDeviceOf(it)?.kind ?: DeviceKind.fromKey(it[Keys.DEVICE_KIND]) }
    val hasDevice: Flow<Boolean> = context.bandDataStore.data.map { activeDeviceOf(it) != null }
    val autoConnect: Flow<Boolean> = context.bandDataStore.data.map { it[Keys.AUTO_CONNECT] ?: true }

    // ---- 天气同步 ----
    val weatherEnabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.WEATHER_ENABLED] ?: true }
    val weatherCity: Flow<String> =
        context.bandDataStore.data.map { it[Keys.WEATHER_CITY] ?: "" }
    val weatherLastAt: Flow<Long> =
        context.bandDataStore.data.map { it[Keys.WEATHER_LAST_AT] ?: 0L }
    val weatherLastSummary: Flow<String?> =
        context.bandDataStore.data.map { it[Keys.WEATHER_LAST_SUMMARY] }
    /** 自定义表盘睡眠借槽总开关，默认开（用户要求把昨睡/今起送到表盘）。 */
    val sleepSlotBridge: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.SLEEP_SLOT_BRIDGE] ?: true }
    val forwardNotifications: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.FORWARD_NOTIFICATIONS] ?: true }

    // ---- 来电控制（默认全开：来电页 + 拒接 + 静音 + 第三方通话） ----
    val callAlertEnabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.CALL_ALERT] ?: true }
    val callRejectEnabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.CALL_REJECT] ?: true }
    val callMuteEnabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.CALL_MUTE] ?: true }
    val callThirdPartyEnabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.CALL_THIRD_PARTY] ?: true }

    /** 通知快捷操作总开关；从未设置过时，GymBuddy 迁移会默认打开一次。 */
    val notifyActionableEnabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.NOTIFY_ACTIONABLE] ?: false }

    // ---- 主从转发 ----
    val linkRole: Flow<LinkRole> =
        context.bandDataStore.data.map { LinkRole.fromKey(it[Keys.LINK_ROLE]) }
    val linkAlias: Flow<String> = context.bandDataStore.data.map { it[Keys.LINK_ALIAS] ?: "" }
    val linkPairingCode: Flow<String> =
        context.bandDataStore.data.map { it[Keys.LINK_PAIRING_CODE] ?: "" }
    val linkManualHost: Flow<String> =
        context.bandDataStore.data.map { it[Keys.LINK_MANUAL_HOST] ?: "" }

    /** 从机选中的主机指纹；null = 自动选任一发现的主机。 */
    val linkSelectedMaster: Flow<String?> =
        context.bandDataStore.data.map { it[Keys.LINK_SELECTED_MASTER] }

    /** 从机记住的选中主机最近地址 "ip:端口"。 */
    val linkSelectedEndpoint: Flow<String?> =
        context.bandDataStore.data.map { it[Keys.LINK_SELECTED_ENDPOINT] }

    /** 测量记录，新的在前（按设备打标）。 */
    val measureHistory: Flow<List<MeasureResult>> =
        context.bandDataStore.data.map { decodeHistory(it[Keys.MEASURE_HISTORY_V2] ?: it[Keys.MEASURE_HISTORY]) }

    /**
     * 闪光灯 PPG 的记录，新的在前，每行 4 列：bpm,finishedAtMillis,durationSec,quality。
     * 事后标注的状态从 [Keys.PPG_MEASURE_ACTIVITY] 合并进来，存储格式保持不变。
     */
    val ppgMeasureHistory: Flow<List<PpgMeasureResult>> =
        context.bandDataStore.data.map { prefs ->
            decodePpgHistory(
                prefs[Keys.PPG_MEASURE_HISTORY],
                decodePpgActivity(prefs[Keys.PPG_MEASURE_ACTIVITY]),
            )
        }

    val ppgDurationSec: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.PPG_DURATION_SEC] ?: PPG_DURATION_DEFAULT_SEC }

    /**
     * 手环 + 手机闪光灯合并成一条时间线，**每条都带来源**。
     *
     * 存储层刻意分成两个 key（老 CSV 格式一个字节都不动，桌面端零影响），
     * 合并只发生在读侧：界面、统计、LAN 快照都吃这一条流。
     */
    val allMeasureRecords: Flow<List<HeartMeasureRecord>> = combine(
        measureHistory,
        ppgMeasureHistory,
    ) { band, ppg ->
        (band.map { it.asRecord() } + ppg.map { it.asRecord() })
            .sortedByDescending { it.finishedAtMillis }
    }

    suspend fun recordPpgMeasure(result: PpgMeasureResult) {
        context.bandDataStore.edit { prefs ->
            prefs[Keys.PPG_MEASURE_HISTORY] = encodePpgHistory(
                listOf(result) + decodePpgHistory(prefs[Keys.PPG_MEASURE_HISTORY]),
            )
        }
    }

    /** 给一次已落盘的闪光灯测量补上事后状态标注（用户没选就一直是 null）。 */
    suspend fun setPpgMeasureActivity(finishedAtMillis: Long, activity: MeasureActivity) {
        context.bandDataStore.edit { prefs ->
            val tags = decodePpgActivity(prefs[Keys.PPG_MEASURE_ACTIVITY]) +
                (finishedAtMillis to activity)
            prefs[Keys.PPG_MEASURE_ACTIVITY] =
                tags.entries.joinToString("\n") { "${it.key}|${it.value.id}" }
        }
    }

    suspend fun clearPpgMeasureHistory() {
        context.bandDataStore.edit {
            it.remove(Keys.PPG_MEASURE_HISTORY)
            it.remove(Keys.PPG_MEASURE_ACTIVITY)
        }
    }

    suspend fun setPpgDurationSec(seconds: Int) {
        if (seconds !in PPG_DURATION_OPTIONS) return
        context.bandDataStore.edit { it[Keys.PPG_DURATION_SEC] = seconds }
    }

    suspend fun saveDevice(
        mac: String,
        name: String,
        authKey: String,
        kind: DeviceKind = DeviceKind.MI_BAND_5,
    ) {
        context.bandDataStore.edit {
            val list = decodeDevices(it).filterNot { d -> d.mac == mac } +
                PairedDevice(mac, name, authKey, kind)
            it[Keys.DEVICES] = encodeDevices(list)
            it[Keys.ACTIVE_MAC] = mac
            mirrorActiveDeviceKeys(it, PairedDevice(mac, name, authKey, kind))
        }
    }

    /** 切换当前设备（自动连接 / 通知转发 / 测量都跟着它走）。 */
    suspend fun setActiveDevice(mac: String) {
        context.bandDataStore.edit { prefs ->
            val device = decodeDevices(prefs).firstOrNull { it.mac == mac } ?: return@edit
            prefs[Keys.ACTIVE_MAC] = mac
            mirrorActiveDeviceKeys(prefs, device)
        }
    }

    /** 改名（不影响连接，只是显示名）。 */
    suspend fun renameDevice(mac: String, name: String) {
        context.bandDataStore.edit { prefs ->
            val list = decodeDevices(prefs)
            val target = list.firstOrNull { it.mac == mac } ?: return@edit
            val updated = target.copy(name = name.trim().ifBlank { target.kind.defaultName })
            prefs[Keys.DEVICES] = encodeDevices(list.map { if (it.mac == mac) updated else it })
            if (activeDeviceOf(prefs)?.mac == mac) mirrorActiveDeviceKeys(prefs, updated)
        }
    }

    private fun mirrorActiveDeviceKeys(prefs: MutablePreferences, device: PairedDevice) {
        prefs[Keys.MAC] = device.mac
        prefs[Keys.NAME] = device.name
        prefs[Keys.AUTH_KEY] = device.authKey
        prefs[Keys.DEVICE_KIND] = device.kind.name
        prefs[Keys.HAS_DEVICE] = true
    }

    private fun decodeDevices(prefs: Preferences): List<PairedDevice> {
        val raw = prefs[Keys.DEVICES]
        if (!raw.isNullOrBlank()) {
            return runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.getJSONObject(i)
                    val mac = Pairing.normalizeMac(o.optString("mac")) ?: return@mapNotNull null
                    val kind = DeviceKind.fromKey(o.optString("kind"))
                    PairedDevice(
                        mac = mac,
                        name = o.optString("name").ifBlank { kind.defaultName },
                        authKey = o.optString("authKey"),
                        kind = kind,
                    )
                }
            }.getOrElse { emptyList() }
        }
        // 老版本单设备：从 MAC/NAME/AUTH_KEY/DEVICE_KIND 还原
        val mac = prefs[Keys.MAC]?.takeIf { it.isNotBlank() } ?: return emptyList()
        val kind = DeviceKind.fromKey(prefs[Keys.DEVICE_KIND])
        return listOf(
            PairedDevice(
                mac = mac,
                name = prefs[Keys.NAME]?.takeIf { it.isNotBlank() } ?: kind.defaultName,
                authKey = prefs[Keys.AUTH_KEY].orEmpty(),
                kind = kind,
            ),
        )
    }

    private fun activeDeviceOf(prefs: Preferences): PairedDevice? {
        val list = decodeDevices(prefs)
        if (list.isEmpty()) return null
        val activeMac = prefs[Keys.ACTIVE_MAC]
        return list.firstOrNull { it.mac == activeMac } ?: list.first()
    }

    private fun encodeDevices(list: List<PairedDevice>): String = JSONArray().apply {
        list.forEach { d ->
            put(
                JSONObject()
                    .put("mac", d.mac)
                    .put("name", d.name)
                    .put("authKey", d.authKey)
                    .put("kind", d.kind.name),
            )
        }
    }.toString()

    /**
     * 升级迁移（进程启动时跑一次，幂等）：
     *   1. 老的单设备键 → [Keys.DEVICES] + [Keys.ACTIVE_MAC]；
     *   2. 老的单设备历史键（无 deviceId 列）→ 对应的 V2 键（deviceId 留空 = 历史数据）。
     * 只做「V2 不存在时复制」，绝不覆盖用户已经产生的新数据。
     */
    suspend fun migrateLegacyData() {
        context.bandDataStore.edit { prefs ->
            if (prefs[Keys.DEVICES] == null) {
                val list = decodeDevices(prefs)
                if (list.isNotEmpty()) {
                    prefs[Keys.DEVICES] = encodeDevices(list)
                    prefs[Keys.ACTIVE_MAC] = list.first().mac
                }
            }
            if (prefs[Keys.SLEEP_HISTORY_V2] == null && !prefs[Keys.SLEEP_HISTORY].isNullOrBlank()) {
                prefs[Keys.SLEEP_HISTORY_V2] = prefs[Keys.SLEEP_HISTORY]!!
            }
            if (prefs[Keys.HEART_RATE_SERIES_V2] == null && !prefs[Keys.HEART_RATE_SERIES].isNullOrBlank()) {
                prefs[Keys.HEART_RATE_SERIES_V2] = prefs[Keys.HEART_RATE_SERIES]!!
            }
            if (prefs[Keys.MEASURE_HISTORY_V2] == null && !prefs[Keys.MEASURE_HISTORY].isNullOrBlank()) {
                prefs[Keys.MEASURE_HISTORY_V2] = prefs[Keys.MEASURE_HISTORY]!!
            }
            if (prefs[Keys.BATTERY_HISTORY_V2] == null && !prefs[Keys.BATTERY_HISTORY].isNullOrBlank()) {
                prefs[Keys.BATTERY_HISTORY_V2] = prefs[Keys.BATTERY_HISTORY]!!
            }
        }
    }

    suspend fun setAutoConnect(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.AUTO_CONNECT] = enabled }
    }

    suspend fun setForwardNotifications(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.FORWARD_NOTIFICATIONS] = enabled }
    }

    // ---- 来电控制 ----
    suspend fun setCallAlertEnabled(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.CALL_ALERT] = enabled }
    }

    suspend fun setCallRejectEnabled(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.CALL_REJECT] = enabled }
    }

    suspend fun setCallMuteEnabled(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.CALL_MUTE] = enabled }
    }

    suspend fun setCallThirdPartyEnabled(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.CALL_THIRD_PARTY] = enabled }
    }

    suspend fun setNotifyActionableEnabled(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.NOTIFY_ACTIONABLE] = enabled }
    }

    // ---- 主从转发 ----

    suspend fun setLinkRole(role: LinkRole) {
        context.bandDataStore.edit { it[Keys.LINK_ROLE] = role.key }
    }

    suspend fun setLinkAlias(alias: String) {
        context.bandDataStore.edit { it[Keys.LINK_ALIAS] = alias.trim().take(30) }
    }

    suspend fun setLinkPairingCode(code: String) {
        context.bandDataStore.edit { it[Keys.LINK_PAIRING_CODE] = code.trim().take(6) }
    }

    /** 生成并保存一个 6 位随机配对码，返回新码。 */
    suspend fun regenerateLinkPairingCode(): String {
        val code = (100000..999999).random().toString()
        context.bandDataStore.edit { it[Keys.LINK_PAIRING_CODE] = code }
        return code
    }

    suspend fun setLinkManualHost(host: String) {
        context.bandDataStore.edit { it[Keys.LINK_MANUAL_HOST] = host.trim() }
    }

    /**
     * 记住从机选中的主机：指纹 + 最近一次见到的 "ip:端口"。
     * 两者都可以为 null（清掉选择 = 回到自动模式）。
     */
    suspend fun setLinkSelection(fingerprint: String?, endpoint: String?) {
        context.bandDataStore.edit {
            if (fingerprint.isNullOrBlank()) {
                it.remove(Keys.LINK_SELECTED_MASTER)
            } else {
                it[Keys.LINK_SELECTED_MASTER] = fingerprint
            }
            if (endpoint.isNullOrBlank()) {
                it.remove(Keys.LINK_SELECTED_ENDPOINT)
            } else {
                it[Keys.LINK_SELECTED_ENDPOINT] = endpoint
            }
        }
    }

    /** 记一次测量结果，全部保留。 */
    suspend fun recordMeasure(result: MeasureResult, deviceId: String = result.deviceId) {
        val tagged = if (result.deviceId.isEmpty() && deviceId.isNotEmpty()) result.copy(deviceId = deviceId) else result
        context.bandDataStore.edit { prefs ->
            val all = listOf(tagged) + decodeHistory(prefs[Keys.MEASURE_HISTORY_V2])
            prefs[Keys.MEASURE_HISTORY_V2] = encodeHistory(all)
            prefs[Keys.MEASURE_HISTORY] = encodeHistoryLegacy(all)
        }
    }

    /** 清空测量记录。只清手环测量；手机闪光灯那份由 [clearPpgMeasureHistory] 管。 */
    suspend fun clearMeasureHistory() {
        context.bandDataStore.edit {
            it.remove(Keys.MEASURE_HISTORY)
            it.remove(Keys.MEASURE_HISTORY_V2)
        }
    }

    /**
     * 忘记设备：把设备身份与密钥一并抹掉。
     *
     * 只删设备相关的键，**不动测量记录** —— 「不要这台手环了」和「把心率历史也删掉」
     * 是两件事，顺手清空等于让用户莫名其妙丢数据。
     */
    suspend fun forgetDevice(mac: String? = null) {
        context.bandDataStore.edit { prefs ->
            val list = decodeDevices(prefs)
            val target = mac ?: activeDeviceOf(prefs)?.mac
            val rest = list.filterNot { it.mac == target }
            if (rest.isEmpty()) {
                prefs.remove(Keys.DEVICES)
                prefs.remove(Keys.ACTIVE_MAC)
                prefs.remove(Keys.MAC)
                prefs.remove(Keys.NAME)
                prefs.remove(Keys.AUTH_KEY)
                prefs.remove(Keys.DEVICE_KIND)
                prefs.remove(Keys.HAS_DEVICE)
            } else {
                prefs[Keys.DEVICES] = encodeDevices(rest)
                val next = if (prefs[Keys.ACTIVE_MAC] == target) rest.first() else activeDeviceOf(prefs) ?: rest.first()
                prefs[Keys.ACTIVE_MAC] = next.mac
                mirrorActiveDeviceKeys(prefs, next)
            }
        }
    }

    // ------------------------------------------------------------------
    // 睡眠历史
    //
    // 唯一来源是手环同步（DeviceViewModel → [importSleepNights]），
    // 应用自己不生成任何演示数据。
    //
    // 不设条数上限：一年 365 行 × ~40 字节，几十年的量也占不满 DataStore。
    // ------------------------------------------------------------------

    /** 按设备打标的全部睡眠夜（可能同一天有多台设备各一条），新的在前。 */
    val sleepHistoryAll: Flow<List<SleepNightRecord>> =
        context.bandDataStore.data.map { prefs ->
            decodeSleepHistory(prefs[Keys.SLEEP_HISTORY_V2] ?: prefs[Keys.SLEEP_HISTORY])
        }

    /**
     * 合并后的睡眠夜（每天一条，取总分钟数最多的那条）—— 首页 / 控件 / 中转用这份。
     * 按设备筛选的界面用 [sleepHistoryAll]。
     */
    val sleepHistory: Flow<List<SleepNightRecord>> =
        sleepHistoryAll.map { mergeSleepByDay(it) }

    private fun mergeSleepByDay(list: List<SleepNightRecord>): List<SleepNightRecord> =
        list.groupBy { it.epochDay }
            .map { (_, sameDay) -> sameDay.maxBy { it.totalMinutes } }
            .sortedByDescending { it.epochDay }

    /**
     * 清掉历史版本播种过的演示睡眠数据。
     *
     * 早期版本在首次启动时会写近 180 天的演示记录；没有 [SLEEP_REAL_SYNCED]
     * 标记的存储里只剩这些假数据 —— 升级后静默删除一次，真数据照常不受影响。
     */
    suspend fun removeDemoSleep() {
        context.bandDataStore.edit { prefs ->
            if (prefs[Keys.SLEEP_REAL_SYNCED] != true) {
                prefs.remove(Keys.SLEEP_HISTORY)
                prefs.remove(Keys.SLEEP_HISTORY_V2)
            }
        }
    }

    /**
     * 导入手环同步来的真实睡眠。
     *
     * v2 解析之前入库的记录全部不可信（旧解析把 0x80 基础位当睡眠旗标，
     * 产出的「睡眠夜」把清醒也算成深睡）—— 第一批 v2 数据到达时整份清掉重来，
     * 和演示种子的退役同款处理。之后的导入按天合并（[replaceSleepNight]）。
     */
    suspend fun importSleepNights(nights: List<SleepNightRecord>, deviceId: String? = null) {
        context.bandDataStore.edit { prefs ->
            if (prefs[Keys.SLEEP_PARSER_V2] != true) {
                prefs.remove(Keys.SLEEP_HISTORY)
                prefs.remove(Keys.SLEEP_HISTORY_V2)
                prefs[Keys.SLEEP_PARSER_V2] = true
                prefs[Keys.SLEEP_REAL_SYNCED] = true
            } else if (prefs[Keys.SLEEP_REAL_SYNCED] != true) {
                prefs.remove(Keys.SLEEP_HISTORY)
                prefs.remove(Keys.SLEEP_HISTORY_V2)
                prefs[Keys.SLEEP_REAL_SYNCED] = true
            }
        }
        val tagged = nights.map { if (deviceId != null) it.copy(deviceId = deviceId) else it }
        tagged.forEach { replaceSleepNight(it) }
    }

    /**
     * 写入/覆盖一晚记录（真实同步接通后用）。
     *
     * 同一醒来日只留一条，两份记录取**总分钟数多的** —— 不是简单地「新的覆盖旧的」：
     * 同步不删手环数据后，拉取窗口的起点可能恰好落在某夜睡眠中间（比如凌晨打开 app
     * 时 7 天窗口的边界），只推来半截夜；手环没删过数据，窗口起点再早一轮时推来的
     * 必然是完整夜。半截的样本数一定比完整的少，取多者即可保证完整的记录不被冲掉。
     */
    suspend fun replaceSleepNight(record: SleepNightRecord) {
        context.bandDataStore.edit { prefs ->
            val next = (listOf(record) + decodeSleepHistory(prefs[Keys.SLEEP_HISTORY_V2]))
                .groupBy { it.epochDay to it.deviceId }
                .map { (_, same) -> same.maxBy { it.totalMinutes } }
                .sortedByDescending { it.epochDay }
            prefs[Keys.SLEEP_HISTORY_V2] = encodeSleepHistory(next)
            prefs[Keys.SLEEP_HISTORY] = encodeSleepHistoryLegacy(mergeSleepByDay(next))
        }
    }

    /**
     * 批量并入多晚记录（CSV 导入用）。与 [replaceSleepNight] 同款「按醒来日合并、取总分钟多者」，
     * 但一次性落盘 —— 几百行也只触发一次 DataStore 写，避免逐行 replace 的 N 次写。
     */
    suspend fun mergeSleepNights(records: List<SleepNightRecord>, deviceId: String = DataSources.LEGACY) {
        if (records.isEmpty()) return
        val tagged = records.map { if (it.deviceId.isEmpty()) it.copy(deviceId = deviceId) else it }
        context.bandDataStore.edit { prefs ->
            val next = (tagged + decodeSleepHistory(prefs[Keys.SLEEP_HISTORY_V2]))
                .groupBy { it.epochDay to it.deviceId }
                .map { (_, same) -> same.maxBy { it.totalMinutes } }
                .sortedByDescending { it.epochDay }
            prefs[Keys.SLEEP_HISTORY_V2] = encodeSleepHistory(next)
            prefs[Keys.SLEEP_HISTORY] = encodeSleepHistoryLegacy(mergeSleepByDay(next))
        }
    }

    /** 清空睡眠史。 */
    suspend fun clearSleepHistory() {
        context.bandDataStore.edit {
            it.remove(Keys.SLEEP_HISTORY)
            it.remove(Keys.SLEEP_HISTORY_V2)
        }
    }

    private fun encodeSleepHistory(list: List<SleepNightRecord>): String =
        list.joinToString("\n") {
            "${it.epochDay},${it.totalMinutes},${it.score},${it.bedMinutes},${it.wakeMinutes}," +
                "${it.deepMinutes},${it.lightMinutes},${it.remMinutes},${it.awakeMinutes}," +
                it.deviceId.replace(',', ' ')
        }

    /** 老 key 镜像：固定 9 列（跨端契约，不能多列）。 */
    private fun encodeSleepHistoryLegacy(list: List<SleepNightRecord>): String =
        list.joinToString("\n") {
            "${it.epochDay},${it.totalMinutes},${it.score},${it.bedMinutes},${it.wakeMinutes}," +
                "${it.deepMinutes},${it.lightMinutes},${it.remMinutes},${it.awakeMinutes}"
        }

    private fun decodeSleepHistory(raw: String?): List<SleepNightRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val p = line.split(',')
            // 9 列 = 老格式（无设备归属）；10 列 = 带 deviceId
            if (p.size !in 9..10) return@mapNotNull null
            val nums = p.take(9).map { it.toLongOrNull() ?: return@mapNotNull null }
            SleepNightRecord(
                epochDay = nums[0],
                totalMinutes = nums[1].toInt(),
                score = nums[2].toInt(),
                bedMinutes = nums[3].toInt(),
                wakeMinutes = nums[4].toInt(),
                deepMinutes = nums[5].toInt(),
                lightMinutes = nums[6].toInt(),
                remMinutes = nums[7].toInt(),
                awakeMinutes = nums[8].toInt(),
                deviceId = p.getOrNull(9)?.trim().orEmpty(),
            )
        }.sortedByDescending { it.epochDay }.toList()
    }

    // ------------------------------------------------------------------
    // 心率分钟样本
    //
    // 唯一来源同样是手环同步：分钟样本里 heartRate > 0 的分钟（DeviceViewModel
    // 落盘）。只给桌面控件的心率曲线用，应用内界面暂时不消费它。
    //
    // 只留最近 [HR_KEEP_DAYS] 天：曲线只画近 24 小时，多留一天是给
    // 「几天没同步」的场景垫底；再多是白占 DataStore（全量 ~60KB 级别）。
    // ------------------------------------------------------------------

    /** 心率样本的保留天数：曲线窗口 24 小时 + 一天余量。 */
    private val hrKeepDays = 3L

    /** 「最近推送」最多留的记录条数。存上千条通知，每条不过几十字节，总量可控。 */
    private val recentKeep = 2000

    /** 按设备打标的全部心率样本，按时间升序。 */
    val heartRateSamplesAll: Flow<List<HeartRateSample>> =
        context.bandDataStore.data.map { prefs ->
            decodeHeartRate(prefs[Keys.HEART_RATE_SERIES_V2] ?: prefs[Keys.HEART_RATE_SERIES])
        }

    /** 合并视图（同一时刻多台设备都有样本时只留一条）—— 控件曲线用这份。 */
    val heartRateSamples: Flow<List<HeartRateSample>> =
        heartRateSamplesAll.map { list -> list.distinctBy { it.atMillis }.sortedBy { it.atMillis } }

    /**
     * 用一批新样本替换同刻旧值后整体入库（同刻重复推送以新的为准），
     * 顺手裁掉 [hrKeepDays] 天之前的存量。样本按 [deviceId] 打标。
     */
    suspend fun replaceHeartRateSamples(samples: List<HeartRateSample>, deviceId: String = DataSources.LEGACY) {
        val tagged = samples.map { if (it.deviceId.isEmpty()) it.copy(deviceId = deviceId) else it }
        context.bandDataStore.edit { prefs ->
            val cutoff = System.currentTimeMillis() - hrKeepDays * 24 * 60 * 60 * 1000L
            val merged = (tagged.asSequence() + decodeHeartRate(prefs[Keys.HEART_RATE_SERIES_V2]))
                .filter { it.atMillis >= cutoff && it.bpm in 20..250 }
                .distinctBy { it.atMillis to it.deviceId }
                .sortedBy { it.atMillis }
                .toList()
            if (merged.isEmpty()) {
                prefs.remove(Keys.HEART_RATE_SERIES_V2)
                prefs.remove(Keys.HEART_RATE_SERIES)
            } else {
                prefs[Keys.HEART_RATE_SERIES_V2] = encodeHeartRate(merged)
                prefs[Keys.HEART_RATE_SERIES] = encodeHeartRateLegacy(merged.distinctBy { it.atMillis })
            }
        }
    }

    private fun encodeHeartRate(list: List<HeartRateSample>): String =
        list.joinToString("\n") { "${it.atMillis},${it.bpm},${it.deviceId.replace(',', ' ')}" }

    /** 老 key 镜像：固定 2 列（跨端契约）。 */
    private fun encodeHeartRateLegacy(list: List<HeartRateSample>): String =
        list.joinToString("\n") { "${it.atMillis},${it.bpm}" }

    private fun decodeHeartRate(raw: String?): List<HeartRateSample> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val p = line.split(',')
            if (p.size !in 2..3) return@mapNotNull null
            val at = p[0].toLongOrNull() ?: return@mapNotNull null
            val bpm = p[1].toIntOrNull() ?: return@mapNotNull null
            HeartRateSample(at, bpm, p.getOrNull(2)?.trim().orEmpty())
        }.toList()
    }

    // ------------------------------------------------------------------
    // 通知详细设置
    //
    // 全部先落存储：转发协议接通时读的就是这份配置，界面不需要再动。
    // ------------------------------------------------------------------

    /** 勿扰时段开关。 */
    val dndEnabled: Flow<Boolean> = context.bandDataStore.data.map { it[Keys.DND_ENABLED] ?: false }

    /** 勿扰开始 / 结束，「当天第几分钟」。支持跨零点（如 22:00 – 07:30）。 */
    val dndStart: Flow<Int> = context.bandDataStore.data.map { it[Keys.DND_START] ?: 22 * 60 }
    val dndEnd: Flow<Int> = context.bandDataStore.data.map { it[Keys.DND_END] ?: 7 * 60 + 30 }

    /**
     * 关键词黑名单：命中（且规则作用于该应用）就不转发。
     *
     * 默认给一份出厂黑名单 —— 系统「短信正在运行，点按即可了解详情或停止应用」这类提示卡
     * 就是靠它拦下的；用户只要动过关键词（哪怕删空）就照用户的来。
     *
     * 老版本是「单个关键词列表 + 白/黑模式二选一」，这里按老模式把老关键词搬到对应列表。
     */
    val keywordBlacklistRules: Flow<List<KeywordRule>> =
        context.bandDataStore.data.map { prefs ->
            when {
                prefs.contains(Keys.KEYWORD_BLACKLIST_RULES) ->
                    decodeKeywordRules(prefs[Keys.KEYWORD_BLACKLIST_RULES])

                hasLegacyKeywords(prefs) ->
                    if (prefs[Keys.LEGACY_KEYWORD_BLACKLIST] ?: true) {
                        legacyBlacklistRules(prefs)
                    } else {
                        emptyList()
                    }

                else -> DemoData.defaultKeywordBlacklist()
            }
        }

    /** 关键词白名单：命中才转发（只对规则生效的应用形成约束）。 */
    val keywordWhitelistRules: Flow<List<KeywordRule>> =
        context.bandDataStore.data.map { prefs ->
            when {
                prefs.contains(Keys.KEYWORD_WHITELIST) ->
                    decodeKeywordRules(prefs[Keys.KEYWORD_WHITELIST])

                hasLegacyKeywords(prefs) ->
                    if (prefs[Keys.LEGACY_KEYWORD_BLACKLIST] ?: true) {
                        emptyList()
                    } else {
                        legacyKeywordRules(prefs)
                    }

                else -> emptyList()
            }
        }

    /** 应用名单模式：true = 黑名单（名单内不转发，其余转发），默认白名单。 */
    val appFilterBlacklist: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.APP_FILTER_BLACKLIST] ?: false }

    /** 敏感信息过滤总开关，默认关 —— 要用户自己额外打开。 */
    val sensitiveEnabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.SENSITIVE_ENABLED] ?: false }

    /** 敏感信息规则：内置识别（缺的按默认补全）+ 自定义敏感词。 */
    val sensitiveRules: Flow<List<SensitiveRule>> =
        context.bandDataStore.data.map { prefs ->
            decodeSensitiveBuiltin(prefs[Keys.SENSITIVE_BUILTIN]) +
                decodeSensitiveCustom(prefs[Keys.SENSITIVE_CUSTOM])
        }

    /** 同一应用 + 同一标题在 [dedupeSeconds] 内的重复通知只转发一次。 */
    val dedupeEnabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.DEDUPE_ENABLED] ?: true }
    val dedupeSeconds: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.DEDUPE_SECONDS] ?: 30 }

    /** 仅锁屏时转发：开着的时候，亮屏解锁使用手机期间的通知不打扰。默认关。 */
    val notifyOnlyLocked: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.NOTIFY_ONLY_LOCKED] ?: false }

    /**
     * 通知振动的档位："standard" / "short" / "strong"。
     * 每档映射到手环的一个告警类别（proto/Notify.kt 的 alertCategoryFor），
     * 手环按类别自己存的振动模式来震。
     */
    val notifyVibration: Flow<String> =
        context.bandDataStore.data.map { it[Keys.NOTIFY_VIBRATION] ?: "standard" }

    /** 转发常驻/前台服务通知，默认关。 */
    val forwardOngoing: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.FORWARD_ONGOING] ?: false }

    /** 应用白名单。没存过时给一份出厂参考名单；只要存过一次（哪怕存的是空），就照存的来。 */
    val appRules: Flow<List<AppRule>> =
        context.bandDataStore.data.map { prefs ->
            if (prefs.contains(Keys.APP_RULES)) {
                decodeAppRules(prefs[Keys.APP_RULES])
            } else {
                DemoData.appRules()
            }
        }

    /** 手环电量读数历史（全部设备，带 deviceId），按时间从早到晚。**永不清理**。 */
    val batteryHistoryAll: Flow<List<BatterySample>> =
        context.bandDataStore.data.map { prefs ->
            decodeBatteryHistory(prefs[Keys.BATTERY_HISTORY_V2] ?: prefs[Keys.BATTERY_HISTORY])
        }

    /** 兼容旧调用方：全部设备的合并视图（页面按设备筛选用 [batteryHistoryAll]）。 */
    val batteryHistory: Flow<List<BatterySample>> = batteryHistoryAll

    /** 上次成功连上手环的时间（epoch 毫秒），0 表示从未连上过。 */
    val lastConnectedAt: Flow<Long> =
        context.bandDataStore.data.map { it[Keys.LAST_CONNECTED_AT] ?: 0L }

    /** 记一次成功连接的时间戳。 */
    suspend fun recordConnectedAt(atMillis: Long) {
        context.bandDataStore.edit { it[Keys.LAST_CONNECTED_AT] = atMillis }
    }

    /** 真实推到手环的通知记录，新的在前（无记录时为空，不放演示条目）。 */
    val recentNotifications: Flow<List<BandNotification>> =
        context.bandDataStore.data.map { decodeRecentNotifications(it[Keys.RECENT_NOTIFICATIONS]) }

    suspend fun setDndEnabled(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.DND_ENABLED] = enabled }
    }

    suspend fun setDndWindow(startMinute: Int, endMinute: Int) {
        context.bandDataStore.edit {
            it[Keys.DND_START] = ((startMinute % 1440) + 1440) % 1440
            it[Keys.DND_END] = ((endMinute % 1440) + 1440) % 1440
        }
    }

    suspend fun setKeywordBlacklistRules(rules: List<KeywordRule>) {
        context.bandDataStore.edit { it[Keys.KEYWORD_BLACKLIST_RULES] = encodeKeywordRules(rules) }
    }

    suspend fun setKeywordWhitelistRules(rules: List<KeywordRule>) {
        context.bandDataStore.edit { it[Keys.KEYWORD_WHITELIST] = encodeKeywordRules(rules) }
    }

    /** 切应用名单模式（白名单 / 黑名单）。 */
    suspend fun setAppFilterBlacklist(blacklist: Boolean) {
        context.bandDataStore.edit { it[Keys.APP_FILTER_BLACKLIST] = blacklist }
    }

    suspend fun setSensitiveEnabled(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.SENSITIVE_ENABLED] = enabled }
    }

    /** 写内置敏感规则时必须四条全写 —— 缺的行解码时按默认（启用 + 全部应用）补回。 */
    suspend fun setSensitiveBuiltin(rules: List<SensitiveRule>) {
        context.bandDataStore.edit { it[Keys.SENSITIVE_BUILTIN] = encodeSensitiveBuiltin(rules) }
    }

    suspend fun setSensitiveCustom(rules: List<SensitiveRule>) {
        context.bandDataStore.edit { it[Keys.SENSITIVE_CUSTOM] = encodeSensitiveCustom(rules) }
    }

    suspend fun setDedupe(enabled: Boolean, seconds: Int) {
        context.bandDataStore.edit {
            it[Keys.DEDUPE_ENABLED] = enabled
            it[Keys.DEDUPE_SECONDS] = seconds
        }
    }

    suspend fun setNotifyOnlyLocked(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.NOTIFY_ONLY_LOCKED] = enabled }
    }

    suspend fun setNotifyVibration(pattern: String) {
        context.bandDataStore.edit { it[Keys.NOTIFY_VIBRATION] = pattern }
    }

    suspend fun setForwardOngoing(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.FORWARD_ONGOING] = enabled }
    }

    suspend fun setAppRules(rules: List<AppRule>) {
        context.bandDataStore.edit { prefs ->
            // 空列表也照写（写空串）—— 键存在就代表「用户已经动过」，
            // 不能让它再回落到出厂参考名单，否则移除过的应用会自己回来。
            prefs[Keys.APP_RULES] = encodeAppRules(rules)
        }
    }

    /**
     * 一次性迁移：把 GymBuddy 加入名单并标记为「可操作」。
     *
     * 用户明确要求训练提醒也走手环的拒接/静音，所以升级后默认打开一次；
     * 迁移只跑一次，之后用户在应用名单里关掉「可操作」不会被再次覆盖。
     */
    suspend fun ensureGymBuddyActionable() {
        context.bandDataStore.edit { prefs ->
            if (prefs[Keys.GYM_ACTIONABLE_MIGRATED] == true) return@edit
            prefs[Keys.GYM_ACTIONABLE_MIGRATED] = true
            // 从未设置过总开关时顺手打开一次；用户明确关过就尊重用户的选择
            if (prefs[Keys.NOTIFY_ACTIONABLE] == null) {
                prefs[Keys.NOTIFY_ACTIONABLE] = true
            }

            val raw = prefs[Keys.APP_RULES]
            // 名单还没落盘时，出厂默认（DemoData.appRules）里已经带了 GymBuddy，
            // 不要为了迁移把整份默认名单实体化。
            if (raw == null) return@edit

            val rules = decodeAppRules(raw)
            val existing = rules.firstOrNull { it.packageName == GYM_BUDDY_PACKAGE }
            val updated = when {
                existing == null -> {
                    // 黑名单模式下 enabled=true 表示「拦截」，新加进来要让它是放行状态
                    val enabled = prefs[Keys.APP_FILTER_BLACKLIST] != true
                    rules + AppRule(GYM_BUDDY_PACKAGE, "GymBuddy", enabled, actionable = true)
                }
                existing.actionable -> return@edit
                else -> rules.map {
                    if (it.packageName == GYM_BUDDY_PACKAGE) it.copy(actionable = true) else it
                }
            }
            prefs[Keys.APP_RULES] = encodeAppRules(updated)
        }
    }

    private fun encodeAppRules(rules: List<AppRule>): String = rules.joinToString("\n") {
        "${it.packageName}|${it.appName}|${if (it.enabled) 1 else 0}" +
            "|${if (it.showDetail) 1 else 0}|${if (it.actionable) 1 else 0}"
    }

    /**
     * 记一次手环电量读数。
     *
     * 同一个数字不重复记；历史**不设上限、不清理**，攒着才看得出耗电速度。
     * 时间戳默认取当下 —— 电量是手环实时上报的，上报时刻就是读到的时刻。
     */
    suspend fun recordBattery(
        percent: Int,
        atMillis: Long = System.currentTimeMillis(),
        deviceId: String = DataSources.LEGACY,
    ) {
        if (percent !in 0..100) return
        context.bandDataStore.edit { prefs ->
            val all = decodeBatteryHistory(prefs[Keys.BATTERY_HISTORY_V2])
            val last = all.lastOrNull { it.deviceId == deviceId }
            if (last?.percent == percent) return@edit
            val next = all + BatterySample(atMillis, percent, deviceId)
            prefs[Keys.BATTERY_HISTORY_V2] = encodeBatteryHistory(next)
            prefs[Keys.BATTERY_HISTORY] = encodeBatteryHistoryLegacy(next)
        }
    }

    /**
     * 记一条真实推到手环的通知，新的在前，只留最近 [recentKeep] 条。
     *
     * title/body 里可能出现任意字符（含换行、逗号），用 org.json 编码最稳，
     * 不必像睡眠史那样赌内容里没有分隔符。
     */
    suspend fun recordNotification(notification: BandNotification) {
        context.bandDataStore.edit { prefs ->
            val next = (listOf(notification) + decodeRecentNotifications(prefs[Keys.RECENT_NOTIFICATIONS]))
                .take(recentKeep)
            prefs[Keys.RECENT_NOTIFICATIONS] = encodeRecentNotifications(next)
        }
    }

    private fun encodeRecentNotifications(list: List<BandNotification>): String =
        JSONArray().apply {
            list.forEach { n ->
                put(
                    JSONObject().put("app", n.appName)
                        .put("title", n.title)
                        .put("body", n.body)
                        .put("time", n.timeLabel)
                        .put("ok", n.forwarded)
                        .put("pkg", n.packageName)
                        .put("reason", n.dropReason)
                        .put("dev", n.deviceId),
                )
            }
        }.toString()

    private fun decodeRecentNotifications(raw: String?): List<BandNotification> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                BandNotification(
                    appName = o.getString("app"),
                    title = o.getString("title"),
                    body = o.getString("body"),
                    timeLabel = o.getString("time"),
                    forwarded = o.getBoolean("ok"),
                    // 老记录没有 pkg 字段，optString 回空串（界面按应用名兜底反查）
                    packageName = o.optString("pkg"),
                    // 老记录没有 reason 字段，回空串（界面回退显示「未推送」）
                    dropReason = o.optString("reason"),
                    deviceId = o.optString("dev"),
                )
            }
        }.getOrElse { emptyList() }
    }

    private fun decodeAppRules(raw: String?): List<AppRule> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val p = line.split('|')
            // 第 4 列（showDetail）、第 5 列（actionable）都是后来加的：
            // 老数据只有 3 / 4 列，分别默认「显示详细内容」「不可操作」。
            if (p.size !in 3..5) return@mapNotNull null
            AppRule(
                packageName = p[0],
                appName = p[1],
                enabled = p[2] == "1",
                showDetail = p.getOrNull(3) != "0",
                actionable = p.getOrNull(4) == "1",
            )
        }.toList()
    }

    // ---- 关键词 / 敏感信息规则的编解码 ----
    // 一行一条，形如 "关键词|包名,包名"（包名留空 = 全部应用）。关键词里的 | 和 ,
    // 写入前换成空格 —— 它们是分隔符，混进去会把整行解析歪。

    private fun encodeKeywordRules(rules: List<KeywordRule>): String =
        rules.joinToString("\n") { r ->
            "${r.keyword.replace('|', ' ').replace(',', ' ')}|${r.packages.joinToString(",")}"
        }

    private fun decodeKeywordRules(raw: String?): List<KeywordRule> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val p = line.split('|')
            val keyword = p.getOrNull(0)?.trim().orEmpty()
            if (keyword.isEmpty()) return@mapNotNull null
            KeywordRule(keyword, decodePackages(p.getOrNull(1)))
        }.toList()
    }

    private fun decodePackages(raw: String?): List<String> =
        raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    // ---- 老数据迁移：旧版本「单个关键词列表 + 白/黑模式」→ 新的白/黑两份名单 ----

    private fun hasLegacyKeywords(prefs: Preferences): Boolean =
        decodeLines(prefs[Keys.LEGACY_KEYWORDS]).isNotEmpty()

    private fun legacyKeywordRules(prefs: Preferences): List<KeywordRule> =
        decodeLines(prefs[Keys.LEGACY_KEYWORDS]).map { KeywordRule(it) }

    /**
     * 老配置搬到黑名单时，顺带把出厂系统提示词并进去：老版本没有这份默认值，
     * 升级上来的用户（可能早就自己加过几个词）也应该立刻摆脱「XX 正在运行」这类系统卡。
     * 重复的词只留一份；之后用户自己删掉就是删掉了（删完会落盘，不再回落）。
     */
    private fun legacyBlacklistRules(prefs: Preferences): List<KeywordRule> {
        val legacy = legacyKeywordRules(prefs)
        val known = legacy.map { it.keyword.lowercase() }.toSet()
        return legacy + DemoData.defaultKeywordBlacklist().filterNot { it.keyword.lowercase() in known }
    }

    // ---- 敏感信息规则 ----

    private fun encodeSensitiveBuiltin(rules: List<SensitiveRule>): String =
        rules.filter { it.kind != null }.joinToString("\n") { r ->
            "${r.kind!!.name}|${if (r.enabled) 1 else 0}|${r.packages.joinToString(",")}"
        }

    /** 内置规则：键不存在、或某一行缺了，都按「启用 + 全部应用」补全，顺序固定按枚举走。 */
    private fun decodeSensitiveBuiltin(raw: String?): List<SensitiveRule> {
        val stored = raw?.lineSequence()?.mapNotNull { line ->
            val p = line.split('|')
            val kind = SensitiveKind.entries.firstOrNull { it.name == p.getOrNull(0)?.trim() }
                ?: return@mapNotNull null
            SensitiveRule(
                kind = kind,
                enabled = p.getOrNull(1)?.trim() != "0",
                packages = decodePackages(p.getOrNull(2)),
            )
        }?.toList().orEmpty()
        return SensitiveKind.entries.map { kind ->
            stored.firstOrNull { it.kind == kind } ?: SensitiveRule(kind = kind)
        }
    }

    private fun encodeSensitiveCustom(rules: List<SensitiveRule>): String =
        rules.filter { it.kind == null && it.keyword.isNotBlank() }.joinToString("\n") { r ->
            "${r.keyword.replace('|', ' ').replace(',', ' ')}|${r.packages.joinToString(",")}"
        }

    private fun decodeSensitiveCustom(raw: String?): List<SensitiveRule> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val p = line.split('|')
            val keyword = p.getOrNull(0)?.trim().orEmpty()
            if (keyword.isEmpty()) return@mapNotNull null
            SensitiveRule(keyword = keyword, packages = decodePackages(p.getOrNull(1)))
        }.toList()
    }

    private fun decodeLines(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    }

    private fun encodeBatteryHistory(list: List<BatterySample>): String =
        list.joinToString("\n") { "${it.atMillis}|${it.percent}|${it.deviceId.replace('|', ' ')}" }

    /** 老 key 镜像：固定 2 列（跨端契约）。 */
    private fun encodeBatteryHistoryLegacy(list: List<BatterySample>): String =
        list.joinToString("\n") { "${it.atMillis}|${it.percent}" }

    private fun decodeBatteryHistory(raw: String?): List<BatterySample> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val p = line.split('|')
            val at = p.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            val pct = p.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
            BatterySample(at, pct, p.getOrNull(2)?.trim().orEmpty())
        }.toList()
    }

    // ------------------------------------------------------------------
    // 手环本机设置 + 手机状态提醒
    //
    // 只管存储；下发时机有两处 —— 用户当场改动（DeviceViewModel）和
    // 连接成功后整套推送（BandService）。默认值全部对齐 MB5 出厂状态，
    // 首次连接就整套下发也只是把手环写回它本来就在的状态。
    // ------------------------------------------------------------------

    /** 睡眠监测（手机侧开关）：打开时应用会在打开后自动拉取近几天睡眠，默认开。 */
    val sleepMonitoring: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.SLEEP_MONITOR] ?: true }

    /** 佩戴手，true = 左手（出厂默认）。 */
    val wearLeft: Flow<Boolean> = context.bandDataStore.data.map { it[Keys.SET_WEAR_LEFT] ?: true }

    /** 抬腕亮屏，出厂默认开。 */
    val liftWake: Flow<Boolean> = context.bandDataStore.data.map { it[Keys.SET_LIFT_WAKE] ?: true }

    /** 滑动解锁，出厂默认关。 */
    val swipeUnlock: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.SET_SWIPE_UNLOCK] ?: false }

    /** 手环与手机断开蓝牙时手环自己提醒，出厂默认关。 */
    val disconnectAlert: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.SET_DISCONNECT_ALERT] ?: false }

    /**
     * 全天自动心率检测（手环侧），**默认关**。
     *
     * 官方 App 出厂是按 30 分钟一次全天探测的，这里默认关掉：手环的探测频次直接
     * 关系到它自己的续航，而连续心率分钟样本只是桌面控件的曲线用；用户要曲线时
     * 再自己打开。
     */
    val autoHeartRate: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.SET_AUTO_HR] ?: false }

    /** 打开自动心率检测时下发的探测间隔（分钟），取值见 [AUTO_HR_INTERVALS]。 */
    val autoHeartRateInterval: Flow<Int> = context.bandDataStore.data
        .map { it[Keys.SET_AUTO_HR_INTERVAL] ?: AUTO_HR_DEFAULT_INTERVAL }

    /** 勿扰模式："off" / "scheduled" / "automatic"。 */
    val dndMode: Flow<String> = context.bandDataStore.data.map { it[Keys.SET_DND_MODE] ?: "off" }
    val dndStartMinute: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.SET_DND_START] ?: 22 * 60 }
    val dndEndMinute: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.SET_DND_END] ?: 7 * 60 }

    /** 夜间模式："off" / "scheduled" / "sunset"。 */
    val nightMode: Flow<String> = context.bandDataStore.data.map { it[Keys.SET_NIGHT_MODE] ?: "off" }
    val nightStartMinute: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.SET_NIGHT_START] ?: 22 * 60 }
    val nightEndMinute: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.SET_NIGHT_END] ?: 7 * 60 }

    /** 主菜单顺序（Item.key 逗号分隔）。没存过 = 还没动过，用出厂默认。 */
    val menuOrder: Flow<List<String>?> =
        context.bandDataStore.data.map { it[Keys.MENU_ORDER]?.split(',')?.filter { k -> k.isNotBlank() } }

    /** 快捷方式顺序（Item.key 逗号分隔）。 */
    val shortcutOrder: Flow<List<String>?> =
        context.bandDataStore.data.map { it[Keys.SHORTCUT_ORDER]?.split(',')?.filter { k -> k.isNotBlank() } }

    /** 连接成功后是否在手环上提醒一声。 */
    val remindOnConnect: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.REMIND_ON_CONNECT] ?: false }

    /** 手机低电量提醒：开关与阈值（百分比，0 表示从未设置过）。 */
    val remindLowBattery: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.REMIND_LOW_BATTERY] ?: false }
    val remindLowBatteryPct: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.REMIND_LOW_BATTERY_PCT] ?: 15 }

    /** 手机充满电提醒。 */
    val remindFullyCharged: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.REMIND_FULLY_CHARGED] ?: false }

    suspend fun setWearLeft(left: Boolean) {
        context.bandDataStore.edit { it[Keys.SET_WEAR_LEFT] = left }
    }

    suspend fun setSleepMonitoring(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.SLEEP_MONITOR] = enabled }
    }

    suspend fun setLiftWake(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.SET_LIFT_WAKE] = enabled }
    }

    suspend fun setSwipeUnlock(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.SET_SWIPE_UNLOCK] = enabled }
    }

    suspend fun setDisconnectAlert(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.SET_DISCONNECT_ALERT] = enabled }
    }

    suspend fun setAutoHeartRate(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.SET_AUTO_HR] = enabled }
    }

    suspend fun setAutoHeartRateInterval(minutes: Int) {
        context.bandDataStore.edit { it[Keys.SET_AUTO_HR_INTERVAL] = minutes }
    }

    suspend fun setDndSetting(mode: String, startMinute: Int, endMinute: Int) {
        context.bandDataStore.edit {
            it[Keys.SET_DND_MODE] = mode
            it[Keys.SET_DND_START] = clampMinuteOfDay(startMinute)
            it[Keys.SET_DND_END] = clampMinuteOfDay(endMinute)
        }
    }

    suspend fun setNightSetting(mode: String, startMinute: Int, endMinute: Int) {
        context.bandDataStore.edit {
            it[Keys.SET_NIGHT_MODE] = mode
            it[Keys.SET_NIGHT_START] = clampMinuteOfDay(startMinute)
            it[Keys.SET_NIGHT_END] = clampMinuteOfDay(endMinute)
        }
    }

    suspend fun setMenuOrder(keys: List<String>) {
        context.bandDataStore.edit {
            if (keys.isEmpty()) it.remove(Keys.MENU_ORDER)
            else it[Keys.MENU_ORDER] = keys.joinToString(",")
        }
    }

    suspend fun setShortcutOrder(keys: List<String>) {
        context.bandDataStore.edit {
            if (keys.isEmpty()) it.remove(Keys.SHORTCUT_ORDER)
            else it[Keys.SHORTCUT_ORDER] = keys.joinToString(",")
        }
    }

    // ---- 天气同步 ----

    suspend fun setWeatherEnabled(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.WEATHER_ENABLED] = enabled }
    }

    suspend fun setSleepSlotBridge(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.SLEEP_SLOT_BRIDGE] = enabled }
    }

    /** 手填城市；空字符串 = 回到自动定位。 */
    suspend fun setWeatherCity(city: String) {
        context.bandDataStore.edit {
            val trimmed = city.trim()
            if (trimmed.isEmpty()) it.remove(Keys.WEATHER_CITY)
            else it[Keys.WEATHER_CITY] = trimmed
        }
    }

    /** 一次天气成功下发之后落库，界面/下次启动都能显示上次结果。 */
    suspend fun recordWeatherSync(summary: String, atMillis: Long = System.currentTimeMillis()) {
        context.bandDataStore.edit {
            it[Keys.WEATHER_LAST_SUMMARY] = summary
            it[Keys.WEATHER_LAST_AT] = atMillis
        }
    }

    suspend fun setRemindOnConnect(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.REMIND_ON_CONNECT] = enabled }
    }

    suspend fun setRemindLowBattery(enabled: Boolean, thresholdPct: Int) {
        context.bandDataStore.edit {
            it[Keys.REMIND_LOW_BATTERY] = enabled
            it[Keys.REMIND_LOW_BATTERY_PCT] = thresholdPct.coerceIn(5, 50)
        }
    }

    suspend fun setRemindFullyCharged(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.REMIND_FULLY_CHARGED] = enabled }
    }

    // ---- 小米手环 8 Pro 专属 ----

    /** 手环闹钟（以手环上读到的为准；连上时刷新）。 */
    val xiaoAlarms: Flow<List<XiaomiAlarm>> =
        context.bandDataStore.data.map { decodeXiaoAlarms(it[Keys.XIAO_ALARMS]) }
    val xiaoAlarmMax: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_ALARM_MAX] ?: 10 }

    /** 手环日程提醒（以手环上读到的为准；连上时刷新）。 */
    val xiaoReminders: Flow<List<XiaomiReminder>> =
        context.bandDataStore.data.map { decodeXiaoReminders(it[Keys.XIAO_REMINDERS]) }
    val xiaoReminderMax: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_REMINDER_MAX] ?: 10 }

    /** 手环菜单项（顺序即显示顺序）。 */
    val xiaoDisplayItems: Flow<List<XiaomiDisplayItem>> =
        context.bandDataStore.data.map { decodeXiaoDisplayItems(it[Keys.XIAO_DISPLAY_ITEMS]) }
    /** 应用列表布局：1 列表 / 2 宫格 / 4 图文宫格。 */
    val xiaoAppLayout: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_APP_LAYOUT] ?: 1 }
    /** 8 Pro 表盘小组件组（手环上的几张卡片；没读到之前为空）。 */
    val xiaoWidgetGroups: Flow<XiaomiWidgetGroupList> =
        context.bandDataStore.data.map { decodeXiaoWidgetGroups(it[Keys.XIAO_WIDGET_GROUPS]) }
    /** 手环支持的小组件清单（以手环 GET 53 的应答为准）。 */
    val xiaoSupportWidgets: Flow<List<XiaomiWidget>> =
        context.bandDataStore.data.map { decodeXiaoWidgetList(it[Keys.XIAO_SUPPORT_WIDGETS]) }
    val xiaoWristMode: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_WRIST_MODE] ?: 0 }
    val xiaoWristStart: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_WRIST_START] ?: 8 * 60 }
    val xiaoWristEnd: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_WRIST_END] ?: 22 * 60 }
    val xiaoWristSensitivity: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_WRIST_SENSITIVITY] ?: 1 }

    val xiaoHrDisabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_HR_DISABLED] ?: false }
    /** 0 = 智能监测，其余为分钟数（1 / 10 / 30）。 */
    val xiaoHrInterval: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_HR_INTERVAL] ?: 10 }
    /** 高精度睡眠监测（用心率辅助睡眠检测，耗电明显）。 */
    val xiaoAdvancedMonitoring: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_ADVANCED_MONITORING] ?: false }
    /** 睡眠呼吸质量监测（耗电明显）。 */
    val xiaoBreathingScore: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_BREATHING_SCORE] ?: false }

    val xiaoSpo2AllDay: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_SPO2_ALL_DAY] ?: false }
    val xiaoSpo2Low: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_SPO2_LOW] ?: 0 }

    val xiaoStressAllDay: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_STRESS_ALL_DAY] ?: false }
    val xiaoStressRelax: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_STRESS_RELAX] ?: false }

    val xiaoGoalNotify: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_GOAL_NOTIFY] ?: false }
    val xiaoScreenOnNotify: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_SCREEN_ON_NOTIFY] ?: true }

    val xiaoStandingEnabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_STANDING_ENABLED] ?: false }
    val xiaoStandingStart: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_STANDING_START] ?: 6 * 60 }
    val xiaoStandingEnd: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_STANDING_END] ?: 22 * 60 }
    val xiaoStandingDnd: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_STANDING_DND] ?: true }
    val xiaoStandingDndStart: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_STANDING_DND_START] ?: 12 * 60 }
    val xiaoStandingDndEnd: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_STANDING_DND_END] ?: 14 * 60 }

    val xiaoSleepModeEnabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_SLEEP_MODE_ENABLED] ?: false }
    val xiaoSleepModeStart: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_SLEEP_MODE_START] ?: 22 * 60 }
    val xiaoSleepModeEnd: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_SLEEP_MODE_END] ?: 6 * 60 }

    val xiaoMusicEnabled: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_MUSIC_ENABLED] ?: true }

    /** 手环上的表盘列表（以手环上报为准）。 */
    val xiaoWatchfaces: Flow<List<XiaomiWatchfaceInfo>> =
        context.bandDataStore.data.map { decodeXiaoWatchfaces(it[Keys.XIAO_WATCHFACES]) }

    /** 8 Pro 日历同步开关。 */
    val xiaoCalendarSync: Flow<Boolean> =
        context.bandDataStore.data.map { it[Keys.XIAO_CALENDAR_SYNC] ?: false }

    /** 8 Pro 快捷回复短语（以手环 GET 回读为准）。 */
    val xiaoCannedMessages: Flow<List<String>> =
        context.bandDataStore.data.map { raw ->
            raw[Keys.XIAO_CANNED_MESSAGES]?.let { text ->
                runCatching {
                    val arr = JSONArray(text)
                    (0 until arr.length()).map { arr.optString(it) }
                }.getOrNull()
            } ?: emptyList()
        }

    /** 8 Pro 世界时钟（以手环 GET 回读为准，存城市代码）。 */
    val xiaoWorldClocks: Flow<List<String>> =
        context.bandDataStore.data.map { raw ->
            raw[Keys.XIAO_WORLD_CLOCKS]?.let { text ->
                runCatching {
                    val arr = JSONArray(text)
                    (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
                }.getOrNull()
            } ?: emptyList()
        }

    /** 8 Pro 免打扰（mode 1 关 / 2 日落自动 / 3 定时 / 0 旧固件全天开）。 */
    val xiaoDndMode: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_DND_MODE] ?: XiaomiDndState.MODE_OFF }
    val xiaoDndStart: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_DND_START] ?: 22 * 60 }
    val xiaoDndEnd: Flow<Int> =
        context.bandDataStore.data.map { it[Keys.XIAO_DND_END] ?: 7 * 60 }

    suspend fun setXiaoAlarms(alarms: List<XiaomiAlarm>) {
        context.bandDataStore.edit { it[Keys.XIAO_ALARMS] = encodeXiaoAlarms(alarms) }
    }

    suspend fun setXiaoAlarmMax(max: Int) {
        context.bandDataStore.edit { it[Keys.XIAO_ALARM_MAX] = max }
    }

    suspend fun setXiaoReminders(reminders: List<XiaomiReminder>) {
        context.bandDataStore.edit { it[Keys.XIAO_REMINDERS] = encodeXiaoReminders(reminders) }
    }

    suspend fun setXiaoReminderMax(max: Int) {
        context.bandDataStore.edit { it[Keys.XIAO_REMINDER_MAX] = max }
    }

    suspend fun setXiaoDisplayItems(items: List<XiaomiDisplayItem>) {
        context.bandDataStore.edit { it[Keys.XIAO_DISPLAY_ITEMS] = encodeXiaoDisplayItems(items) }
    }

    suspend fun setXiaoWidgetGroups(list: XiaomiWidgetGroupList) {
        context.bandDataStore.edit { it[Keys.XIAO_WIDGET_GROUPS] = encodeXiaoWidgetGroups(list) }
    }

    suspend fun setXiaoSupportWidgets(list: List<XiaomiWidget>) {
        context.bandDataStore.edit { it[Keys.XIAO_SUPPORT_WIDGETS] = encodeXiaoWidgetList(list) }
    }

    suspend fun setXiaoCalendarSync(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.XIAO_CALENDAR_SYNC] = enabled }
    }

    suspend fun setXiaoCannedMessages(replies: List<String>) {
        val arr = JSONArray()
        replies.forEach { arr.put(it) }
        context.bandDataStore.edit { it[Keys.XIAO_CANNED_MESSAGES] = arr.toString() }
    }

    suspend fun setXiaoWorldClocks(codes: List<String>) {
        val arr = JSONArray()
        codes.forEach { arr.put(it) }
        context.bandDataStore.edit { it[Keys.XIAO_WORLD_CLOCKS] = arr.toString() }
    }

    suspend fun setXiaoDnd(mode: Int, startMinute: Int, endMinute: Int) {
        context.bandDataStore.edit {
            it[Keys.XIAO_DND_MODE] = mode
            it[Keys.XIAO_DND_START] = startMinute
            it[Keys.XIAO_DND_END] = endMinute
        }
    }

    suspend fun setXiaoAppLayout(layout: Int) {
        context.bandDataStore.edit { it[Keys.XIAO_APP_LAYOUT] = layout }
    }

    suspend fun setXiaoWristScreen(mode: Int, startMinute: Int, endMinute: Int, sensitivity: Int) {
        context.bandDataStore.edit {
            it[Keys.XIAO_WRIST_MODE] = mode
            it[Keys.XIAO_WRIST_START] = startMinute
            it[Keys.XIAO_WRIST_END] = endMinute
            it[Keys.XIAO_WRIST_SENSITIVITY] = sensitivity
        }
    }

    suspend fun setXiaoHeartRate(
        disabled: Boolean,
        intervalMinutes: Int,
        advancedMonitoring: Boolean,
        breathingScoreOn: Boolean,
    ) {
        context.bandDataStore.edit {
            it[Keys.XIAO_HR_DISABLED] = disabled
            it[Keys.XIAO_HR_INTERVAL] = intervalMinutes
            it[Keys.XIAO_ADVANCED_MONITORING] = advancedMonitoring
            it[Keys.XIAO_BREATHING_SCORE] = breathingScoreOn
        }
    }

    suspend fun setXiaoSpo2(allDay: Boolean, lowAlertThreshold: Int) {
        context.bandDataStore.edit {
            it[Keys.XIAO_SPO2_ALL_DAY] = allDay
            it[Keys.XIAO_SPO2_LOW] = lowAlertThreshold
        }
    }

    suspend fun setXiaoStress(allDay: Boolean, relaxReminder: Boolean) {
        context.bandDataStore.edit {
            it[Keys.XIAO_STRESS_ALL_DAY] = allDay
            it[Keys.XIAO_STRESS_RELAX] = relaxReminder
        }
    }

    suspend fun setXiaoGoalNotify(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.XIAO_GOAL_NOTIFY] = enabled }
    }

    suspend fun setXiaoScreenOnNotify(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.XIAO_SCREEN_ON_NOTIFY] = enabled }
    }

    suspend fun setXiaoStanding(
        enabled: Boolean,
        startMinute: Int,
        endMinute: Int,
        dnd: Boolean,
        dndStartMinute: Int,
        dndEndMinute: Int,
    ) {
        context.bandDataStore.edit {
            it[Keys.XIAO_STANDING_ENABLED] = enabled
            it[Keys.XIAO_STANDING_START] = clampMinuteOfDay(startMinute)
            it[Keys.XIAO_STANDING_END] = clampMinuteOfDay(endMinute)
            it[Keys.XIAO_STANDING_DND] = dnd
            it[Keys.XIAO_STANDING_DND_START] = clampMinuteOfDay(dndStartMinute)
            it[Keys.XIAO_STANDING_DND_END] = clampMinuteOfDay(dndEndMinute)
        }
    }

    suspend fun setXiaoSleepMode(enabled: Boolean, startMinute: Int, endMinute: Int) {
        context.bandDataStore.edit {
            it[Keys.XIAO_SLEEP_MODE_ENABLED] = enabled
            it[Keys.XIAO_SLEEP_MODE_START] = clampMinuteOfDay(startMinute)
            it[Keys.XIAO_SLEEP_MODE_END] = clampMinuteOfDay(endMinute)
        }
    }

    suspend fun setXiaoMusicEnabled(enabled: Boolean) {
        context.bandDataStore.edit { it[Keys.XIAO_MUSIC_ENABLED] = enabled }
    }

    suspend fun setXiaoWatchfaces(list: List<XiaomiWatchfaceInfo>) {
        context.bandDataStore.edit { it[Keys.XIAO_WATCHFACES] = encodeXiaoWatchfaces(list) }
    }

    private fun encodeXiaoWatchfaces(list: List<XiaomiWatchfaceInfo>): String {
        val arr = JSONArray()
        for (w in list) {
            arr.put(
                JSONObject()
                    .put("id", w.id)
                    .put("name", w.name)
                    .put("active", w.active)
                    .put("delete", w.canDelete),
            )
        }
        return arr.toString()
    }

    private fun decodeXiaoWatchfaces(raw: String?): List<XiaomiWatchfaceInfo> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                XiaomiWatchfaceInfo(
                    id = id,
                    name = o.optString("name").ifBlank { id },
                    active = o.optBoolean("active", false),
                    canDelete = o.optBoolean("delete", false),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeXiaoAlarms(list: List<XiaomiAlarm>): String {
        val arr = JSONArray()
        for (a in list) {
            arr.put(
                JSONObject()
                    .put("id", a.id)
                    .put("h", a.hour)
                    .put("m", a.minute)
                    .put("mode", a.repeatMode)
                    .put("flags", a.repeatFlags)
                    .put("en", a.enabled)
                    .put("smart", a.smart),
            )
        }
        return arr.toString()
    }

    private fun decodeXiaoAlarms(raw: String?): List<XiaomiAlarm> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                XiaomiAlarm(
                    id = o.optInt("id"),
                    hour = o.optInt("h").coerceIn(0, 23),
                    minute = o.optInt("m").coerceIn(0, 59),
                    repeatMode = o.optInt("mode", XiaomiAlarm.REPEAT_DAILY),
                    repeatFlags = o.optInt("flags", 0),
                    enabled = o.optBoolean("en", true),
                    smart = o.optBoolean("smart", true),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeXiaoReminders(list: List<XiaomiReminder>): String {
        val arr = JSONArray()
        for (r in list) {
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("y", r.year)
                    .put("mo", r.month)
                    .put("d", r.day)
                    .put("h", r.hour)
                    .put("mi", r.minute)
                    .put("mode", r.repeatMode)
                    .put("flags", r.repeatFlags)
                    .put("title", r.title),
            )
        }
        return arr.toString()
    }

    private fun decodeXiaoReminders(raw: String?): List<XiaomiReminder> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                XiaomiReminder(
                    id = o.optInt("id"),
                    year = o.optInt("y", 2026),
                    month = o.optInt("mo", 1).coerceIn(1, 12),
                    day = o.optInt("d", 1).coerceIn(1, 31),
                    hour = o.optInt("h").coerceIn(0, 23),
                    minute = o.optInt("mi").coerceIn(0, 59),
                    repeatMode = o.optInt("mode", XiaomiReminder.REPEAT_ONCE),
                    repeatFlags = o.optInt("flags", 0),
                    title = o.optString("title"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeXiaoDisplayItems(items: List<XiaomiDisplayItem>): String {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("code", item.code)
                    .put("name", item.name)
                    .put("en", item.enabled)
                    .put("more", item.inMoreSection)
                    .put("settings", item.isSettings),
            )
        }
        return arr.toString()
    }

    private fun decodeXiaoDisplayItems(raw: String?): List<XiaomiDisplayItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val code = o.optString("code").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                XiaomiDisplayItem(
                    code = code,
                    name = o.optString("name"),
                    enabled = o.optBoolean("en", true),
                    inMoreSection = o.optBoolean("more", false),
                    isSettings = o.optBoolean("settings", false),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeXiaoWidget(w: XiaomiWidget): JSONObject = JSONObject()
        .put("style", w.style)
        .put("func", w.function)
        .put("sub", w.subType)
        .put("name", w.name)
        .put("sport", w.sportType)
        .put("appId", w.appId)
        .put("appName", w.appName)
        .put("phone", w.phoneType)

    private fun decodeXiaoWidget(o: JSONObject): XiaomiWidget = XiaomiWidget(
        style = o.optInt("style"),
        function = o.optInt("func"),
        subType = o.optInt("sub"),
        name = o.optString("name"),
        sportType = o.optInt("sport"),
        appId = o.optString("appId"),
        appName = o.optString("appName"),
        phoneType = o.optInt("phone"),
    )

    private fun encodeXiaoWidgetList(list: List<XiaomiWidget>): String {
        val arr = JSONArray()
        list.forEach { arr.put(encodeXiaoWidget(it)) }
        return arr.toString()
    }

    private fun decodeXiaoWidgetList(raw: String?): List<XiaomiWidget> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { decodeXiaoWidget(it) }
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeXiaoWidgetGroups(list: XiaomiWidgetGroupList): String {
        val groups = JSONArray()
        list.groups.forEach { g ->
            val widgets = JSONArray()
            g.widgets.forEach { widgets.put(encodeXiaoWidget(it)) }
            groups.put(JSONObject().put("seq", g.sequency).put("style", g.style).put("widgets", widgets))
        }
        return JSONObject()
            .put("groups", groups)
            .put("full", list.full)
            .put("min", list.minGroupNumber)
            .put("max", list.maxGroupNumber)
            .put("styles", list.supportGroupStyles)
            .toString()
    }

    private fun decodeXiaoWidgetGroups(raw: String?): XiaomiWidgetGroupList {
        if (raw.isNullOrBlank()) return XiaomiWidgetGroupList()
        return runCatching {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("groups") ?: JSONArray()
            val groups = (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val ws = o.optJSONArray("widgets") ?: JSONArray()
                XiaomiWidgetGroup(
                    sequency = o.optInt("seq"),
                    style = o.optInt("style"),
                    widgets = (0 until ws.length()).mapNotNull { j ->
                        ws.optJSONObject(j)?.let { decodeXiaoWidget(it) }
                    },
                )
            }
            XiaomiWidgetGroupList(
                groups = groups,
                full = root.optBoolean("full"),
                minGroupNumber = root.optInt("min"),
                maxGroupNumber = root.optInt("max"),
                supportGroupStyles = root.optInt("styles"),
            )
        }.getOrDefault(XiaomiWidgetGroupList())
    }

    private fun clampMinuteOfDay(minute: Int): Int = ((minute % 1440) + 1440) % 1440

    // ------------------------------------------------------------------
    // 测量记录的编解码
    //
    // 就三个整数，为它引一个 JSON 依赖不值当：一行一条、逗号分隔就够。
    // 解码时单条坏掉只丢那一条，不会把整份记录带崩。
    // ------------------------------------------------------------------

    private fun encodeHistory(list: List<MeasureResult>): String =
        list.joinToString("\n") { "${it.bpm},${it.finishedAtMillis},${it.durationSec},${it.deviceId.replace(',', ' ')}" }

    /** 老 key 镜像：固定 3 列（跨端契约）。 */
    private fun encodeHistoryLegacy(list: List<MeasureResult>): String =
        list.joinToString("\n") { "${it.bpm},${it.finishedAtMillis},${it.durationSec}" }

    private fun decodeHistory(raw: String?): List<MeasureResult> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split(',')
            if (parts.size !in 3..4) return@mapNotNull null
            val bpm = parts[0].toIntOrNull() ?: return@mapNotNull null
            val finishedAt = parts[1].toLongOrNull() ?: return@mapNotNull null
            val duration = parts[2].toIntOrNull() ?: return@mapNotNull null
            MeasureResult(bpm, finishedAt, duration, parts.getOrNull(3)?.trim().orEmpty())
        }.toList()
    }

    // ------------------------------------------------------------------
    // 闪光灯 PPG 记录的编解码
    //
    // 4 列：bpm,finishedAtMillis,durationSec,quality。桌面端按同一个 key、
    // 同一个列数解析（见 vigorhub/src/sources/shouhuan.rs），所以这个格式
    // 和上面那三个整数一样属于跨端契约，改动要两边一起改。
    // sampleCount 不上盘：桌面端用不到，少一列就少一处要对齐的地方。
    // 解码兼容 3 列（quality 回 0），老行也不会被整批丢掉。
    // ------------------------------------------------------------------

    private fun encodePpgHistory(list: List<PpgMeasureResult>): String =
        list.joinToString("\n") {
            "${it.bpm},${it.finishedAtMillis},${it.durationSec},${it.quality}"
        }

    private fun decodePpgHistory(
        raw: String?,
        activityTags: Map<Long, MeasureActivity> = emptyMap(),
    ): List<PpgMeasureResult> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split(',')
            if (parts.size !in 3..4) return@mapNotNull null
            val bpm = parts[0].toIntOrNull() ?: return@mapNotNull null
            val finishedAt = parts[1].toLongOrNull() ?: return@mapNotNull null
            val duration = parts[2].toIntOrNull() ?: return@mapNotNull null
            val quality = parts.getOrNull(3)?.toIntOrNull() ?: 0
            PpgMeasureResult(
                bpm, finishedAt, duration, quality.coerceIn(0, 100), 0,
                activityTags[finishedAt],
            )
        }.toList()
    }

    /** 事后状态标注："finishedAtMillis|状态 id" 一行一条，坏行单丢。 */
    private fun decodePpgActivity(raw: String?): Map<Long, MeasureActivity> {
        if (raw.isNullOrBlank()) return emptyMap()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split('|')
            val at = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            val activity = MeasureActivity.of(parts.getOrNull(1)) ?: return@mapNotNull null
            at to activity
        }.toMap()
    }
}
