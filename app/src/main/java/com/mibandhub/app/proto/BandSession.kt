package com.mibandhub.app.proto

import android.content.Context
import com.mibandhub.app.ble.ConnectionState
import com.mibandhub.app.data.BandPrefs
import com.mibandhub.app.data.DeviceKind
import com.mibandhub.app.proto.xiaomi.XiaomiAlarm
import com.mibandhub.app.proto.xiaomi.XiaomiBandSession
import com.mibandhub.app.proto.xiaomi.XiaomiDisplayItem
import com.mibandhub.app.proto.xiaomi.XiaomiMediaState
import com.mibandhub.app.proto.xiaomi.XiaomiReminder
import com.mibandhub.app.proto.xiaomi.XiaomiWidgetGroup
import com.mibandhub.app.proto.xiaomi.XiaomiStorageInfo
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceFile
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 「手环会话」的门面：界面与服务只跟它打交道，不直接碰具体协议。
 *
 * 两套实现藏在后面，按配对信息里存的型号（[BandPrefs.deviceKind]）分派：
 *   - 小米手环 5  → [HuamiBandSession]（华米 FEE0/FEE1，BLE GATT）
 *   - 小米手环 8 Pro → [XiaomiBandSession]（小米 Vela，蓝牙串口 SPP + protobuf）
 *
 * 对外暴露的状态流由门面持有并镜像当前引擎的值 —— 这样界面拿到的
 * `StateFlow` 实例在整个生命周期里都不变，切换型号时也不会出现
 * 「订阅着旧流、新数据却在另一条流上」的问题。
 *
 * 型号只在连接时切换（[selectEngine]），切换前会把旧引擎断开并复位状态。
 */
class BandSession(
    context: Context,
    private val scope: CoroutineScope,
) {

    private val appContext = context.applicationContext
    private val prefs = BandPrefs(appContext)
    private val huami = HuamiBandSession(appContext, scope)
    private var xiaomi: XiaomiBandSession? = null

    /** 当前绑定的引擎型号；null 表示还没绑定（构造时先默认绑手环 5）。 */
    private var engineKind: DeviceKind? = null
    private var mirrorJobs = mutableListOf<Job>()
    private var callQuickReplyHandler: ((String, String) -> Boolean)? = null

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    private val _authenticated = MutableStateFlow(false)
    val authenticated: StateFlow<Boolean> = _authenticated

    private val _heartRate = MutableStateFlow<Int?>(null)
    val heartRate: StateFlow<Int?> = _heartRate

    private val _battery = MutableStateFlow<Int?>(null)
    val battery: StateFlow<Int?> = _battery

    private val _steps = MutableStateFlow<Int?>(null)
    val steps: StateFlow<Int?> = _steps

    private val _logs = MutableSharedFlow<String>(extraBufferCapacity = 256)
    val logs: SharedFlow<String> = _logs

    private val _callEvents = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    val callEvents: SharedFlow<Int> = _callEvents

    private val _findPhoneEvents = MutableSharedFlow<Boolean>(extraBufferCapacity = 4)
    val findPhoneEvents: SharedFlow<Boolean> = _findPhoneEvents

    // ---- 8 Pro 专属（手环 5 上恒为 false / null）----
    private val _findWatchActive = MutableStateFlow(false)
    val findWatchActive: StateFlow<Boolean> = _findWatchActive

    private val _mediaState = MutableStateFlow<XiaomiMediaState?>(null)
    val mediaState: StateFlow<XiaomiMediaState?> = _mediaState

    private val _xiaomiWatchfaceInstall = MutableStateFlow(XiaomiWatchfaceInstallState())
    val xiaomiWatchfaceInstall: StateFlow<XiaomiWatchfaceInstallState> = _xiaomiWatchfaceInstall

    /** 快应用（.rpk）安装进度，镜像小米会话层同名状态。 */
    private val _xiaomiAppInstall = MutableStateFlow(XiaomiWatchfaceInstallState())
    val xiaomiAppInstall: StateFlow<XiaomiWatchfaceInstallState> = _xiaomiAppInstall

    private val _xiaoStorageInfo = MutableStateFlow<XiaomiStorageInfo?>(null)
    val xiaoStorageInfo: StateFlow<XiaomiStorageInfo?> = _xiaoStorageInfo

    private val _xiaoWristSupported = MutableStateFlow(false)
    val xiaoWristSupported: StateFlow<Boolean> = _xiaoWristSupported

    private val _xiaoWorldClockSupported = MutableStateFlow(false)
    val xiaoWorldClockSupported: StateFlow<Boolean> = _xiaoWorldClockSupported

    private val _xiaoDndSupported = MutableStateFlow(false)
    val xiaoDndSupported: StateFlow<Boolean> = _xiaoDndSupported

    private val _xiaoDndModeBased = MutableStateFlow(false)
    val xiaoDndModeBased: StateFlow<Boolean> = _xiaoDndModeBased

    private val _xiaoWidgetSupported = MutableStateFlow(false)
    val xiaoWidgetSupported: StateFlow<Boolean> = _xiaoWidgetSupported

    /**
     * 用户主动断开的意图标记 —— 自动重连看到它就让位。
     * 由门面自己维护：任何一次 [connectAndAuthenticate] 开始时清除。
     */
    @Volatile
    var userDisconnected = false
        private set

    /** 活动同步是否正在进行（含排队等待）。 */
    val syncBusy: Boolean
        get() = if (isXiaomi) xiaomi?.syncBusy == true else huami.syncBusy

    private val isXiaomi: Boolean
        get() = engineKind == DeviceKind.MI_BAND_8_PRO

    init {
        bind(DeviceKind.MI_BAND_5)
    }

    fun log(message: String) {
        _logs.tryEmit(message)
    }

    // ------------------------------------------------------------------
    // 引擎选择与状态镜像
    // ------------------------------------------------------------------

    private fun <T> StateFlow<T>.mirrorTo(target: MutableStateFlow<T>) {
        mirrorJobs += scope.launch { collect { target.value = it } }
    }

    private fun <T> SharedFlow<T>.mirrorTo(target: MutableSharedFlow<T>) {
        mirrorJobs += scope.launch { collect { target.tryEmit(it) } }
    }

    private fun bind(kind: DeviceKind) {
        mirrorJobs.forEach { it.cancel() }
        mirrorJobs.clear()
        engineKind = kind
        if (kind == DeviceKind.MI_BAND_8_PRO) {
            val x = xiaomi ?: XiaomiBandSession(appContext, scope).also { xiaomi = it }
            x.connectionState.mirrorTo(_connectionState)
            x.authenticated.mirrorTo(_authenticated)
            x.heartRate.mirrorTo(_heartRate)
            x.battery.mirrorTo(_battery)
            x.steps.mirrorTo(_steps)
            x.logs.mirrorTo(_logs)
            x.callEvents.mirrorTo(_callEvents)
            x.findPhoneEvents.mirrorTo(_findPhoneEvents)
            x.findWatchActive.mirrorTo(_findWatchActive)
            x.mediaState.mirrorTo(_mediaState)
            x.watchfaceInstall.mirrorTo(_xiaomiWatchfaceInstall)
            x.xiaomiAppInstall.mirrorTo(_xiaomiAppInstall)
            x.storageInfo.mirrorTo(_xiaoStorageInfo)
            x.wristSupported.mirrorTo(_xiaoWristSupported)
            x.worldClockSupported.mirrorTo(_xiaoWorldClockSupported)
            x.dndSupported.mirrorTo(_xiaoDndSupported)
            x.dndModeBased.mirrorTo(_xiaoDndModeBased)
            x.widgetSupported.mirrorTo(_xiaoWidgetSupported)
            x.onCallQuickReply = callQuickReplyHandler
        } else {
            huami.connectionState.mirrorTo(_connectionState)
            huami.authenticated.mirrorTo(_authenticated)
            huami.heartRate.mirrorTo(_heartRate)
            huami.battery.mirrorTo(_battery)
            huami.steps.mirrorTo(_steps)
            huami.logs.mirrorTo(_logs)
            huami.callEvents.mirrorTo(_callEvents)
            huami.findPhoneEvents.mirrorTo(_findPhoneEvents)
            _findWatchActive.value = false
            _mediaState.value = null
            _xiaomiWatchfaceInstall.value = XiaomiWatchfaceInstallState()
            _xiaomiAppInstall.value = XiaomiWatchfaceInstallState()
            _xiaoStorageInfo.value = null
            _xiaoWristSupported.value = false
            _xiaoWorldClockSupported.value = false
            _xiaoDndSupported.value = false
            _xiaoDndModeBased.value = false
            _xiaoWidgetSupported.value = false
        }
    }

    /** 按本地存的型号切换引擎；型号没变就什么都不做。 */
    private suspend fun selectEngine(): DeviceKind {
        val kind = prefs.deviceKind.first()
        if (kind == engineKind) return kind
        log("切换设备协议：${engineKind?.label ?: "默认"} → ${kind.label}")
        val old = engineKind
        mirrorJobs.forEach { it.cancel() }
        mirrorJobs.clear()
        if (old == DeviceKind.MI_BAND_8_PRO) xiaomi?.disconnect() else huami.disconnect()
        _connectionState.value = ConnectionState.Disconnected
        _authenticated.value = false
        _heartRate.value = null
        _battery.value = null
        _steps.value = null
        _findWatchActive.value = false
        _mediaState.value = null
        _xiaomiWatchfaceInstall.value = XiaomiWatchfaceInstallState()
        _xiaoStorageInfo.value = null
        _xiaoWristSupported.value = false
        _xiaoWorldClockSupported.value = false
        _xiaoDndSupported.value = false
        _xiaoDndModeBased.value = false
        _xiaoWidgetSupported.value = false
        bind(kind)
        return kind
    }

    // ------------------------------------------------------------------
    // 连接与认证
    // ------------------------------------------------------------------

    suspend fun connectAndAuthenticate(mac: String, authKey: String): Boolean {
        userDisconnected = false
        val kind = selectEngine()
        return if (kind == DeviceKind.MI_BAND_8_PRO) {
            xiaomi!!.connectAndAuthenticate(mac, authKey)
        } else {
            huami.connectAndAuthenticate(mac, authKey)
        }
    }

    fun disconnect() {
        userDisconnected = true
        if (isXiaomi) xiaomi?.disconnect() else huami.disconnect()
    }

    // ------------------------------------------------------------------
    // 心率
    // ------------------------------------------------------------------

    suspend fun startRealtimeHeartRate(): Boolean =
        if (isXiaomi) xiaomi!!.startRealtimeHeartRate() else huami.startRealtimeHeartRate()

    suspend fun stopRealtimeHeartRate(): Boolean =
        if (isXiaomi) xiaomi!!.stopRealtimeHeartRate() else huami.stopRealtimeHeartRate()

    suspend fun measureOnce(): Boolean =
        if (isXiaomi) xiaomi!!.measureOnce() else huami.measureOnce()

    fun clearHeartRate() {
        if (isXiaomi) xiaomi?.clearHeartRate() else huami.clearHeartRate()
    }

    // ------------------------------------------------------------------
    // 通知 / 天气 / 来电
    // ------------------------------------------------------------------

    suspend fun sendNotification(
        appName: String,
        title: String,
        body: String,
        alertCategory: Int = Notify.ALERT_CATEGORY_CUSTOM_HUAMI,
        packageName: String? = null,
        key: String? = null,
    ): Boolean = if (isXiaomi) {
        xiaomi!!.sendNotification(appName, title, body, alertCategory, packageName, key)
    } else {
        huami.sendNotification(appName, title, body, alertCategory)
    }

    /** 手环点「在手机上打开」的回调（只有小米手环 8 Pro 支持）。 */
    fun setOpenOnPhoneHandler(handler: (String?, String?) -> Unit) {
        if (isXiaomi) xiaomi!!.onOpenOnPhoneRequest = handler
    }

    /** 8 Pro 来电快捷回复回调：(号码, 内容) -> 是否已发出。 */
    fun setCallQuickReplyHandler(handler: (String, String) -> Boolean) {
        callQuickReplyHandler = handler
        xiaomi?.onCallQuickReply = handler
    }

    suspend fun pushWeather(spec: Weather.Spec): Boolean =
        if (isXiaomi) xiaomi!!.pushWeather(spec) else huami.pushWeather(spec)

    suspend fun pushSleepSlots(
        bedMinutes: Int,
        wakeMinutes: Int,
        timezoneOffsetQuarterHours: Int,
    ): Boolean = if (isXiaomi) {
        xiaomi!!.pushSleepSlots(bedMinutes, wakeMinutes, timezoneOffsetQuarterHours)
    } else {
        huami.pushSleepSlots(bedMinutes, wakeMinutes, timezoneOffsetQuarterHours)
    }

    suspend fun sendIncomingCall(caller: String): Boolean =
        if (isXiaomi) xiaomi!!.sendIncomingCall(caller) else huami.sendIncomingCall(caller)

    suspend fun stopIncomingCall() {
        if (isXiaomi) xiaomi!!.stopIncomingCall() else huami.stopIncomingCall()
    }

    // ------------------------------------------------------------------
    // 电量与手环设置
    // ------------------------------------------------------------------

    suspend fun refreshBattery() {
        if (isXiaomi) xiaomi!!.refreshBattery() else huami.refreshBattery()
    }

    suspend fun applyMenuOrder(items: List<BandSettings.Item>): Boolean =
        if (isXiaomi) xiaomi!!.applyMenuOrder(items) else huami.applyMenuOrder(items)

    suspend fun applyShortcutOrder(items: List<BandSettings.Item>): Boolean =
        if (isXiaomi) xiaomi!!.applyShortcutOrder(items) else huami.applyShortcutOrder(items)

    suspend fun applyWearLocation(left: Boolean): Boolean =
        if (isXiaomi) xiaomi!!.applyWearLocation(left) else huami.applyWearLocation(left)

    suspend fun applyDisplayOnLiftWrist(enabled: Boolean): Boolean =
        if (isXiaomi) xiaomi!!.applyDisplayOnLiftWrist(enabled) else huami.applyDisplayOnLiftWrist(enabled)

    suspend fun applySwipeUnlock(enabled: Boolean): Boolean =
        if (isXiaomi) xiaomi!!.applySwipeUnlock(enabled) else huami.applySwipeUnlock(enabled)

    suspend fun applyDisconnectAlert(enabled: Boolean): Boolean =
        if (isXiaomi) xiaomi!!.applyDisconnectAlert(enabled) else huami.applyDisconnectAlert(enabled)

    suspend fun applyGoalNotification(enabled: Boolean): Boolean =
        if (isXiaomi) xiaomi!!.applyGoalNotification(enabled) else huami.applyGoalNotification(enabled)

    suspend fun applyDnd(
        mode: BandSettings.DndMode,
        startMinute: Int,
        endMinute: Int,
    ): Boolean = if (isXiaomi) {
        xiaomi!!.applyDnd(mode, startMinute, endMinute)
    } else {
        huami.applyDnd(mode, startMinute, endMinute)
    }

    suspend fun applyNightMode(
        mode: BandSettings.NightMode,
        startMinute: Int,
        endMinute: Int,
    ): Boolean = if (isXiaomi) {
        xiaomi!!.applyNightMode(mode, startMinute, endMinute)
    } else {
        huami.applyNightMode(mode, startMinute, endMinute)
    }

    suspend fun applyAutoHeartRate(minutes: Int): Boolean =
        if (isXiaomi) xiaomi!!.applyAutoHeartRate(minutes) else huami.applyAutoHeartRate(minutes)

    // ------------------------------------------------------------------
    // 活动数据同步与表盘
    // ------------------------------------------------------------------

    suspend fun syncActivity(
        sinceDays: Int = 7,
        onProgress: (ActivitySyncProgress) -> Unit = {},
    ): ActivitySyncResult = if (isXiaomi) {
        xiaomi!!.syncActivity(sinceDays, onProgress)
    } else {
        huami.syncActivity(sinceDays, onProgress)
    }

    suspend fun installWatchFace(
        payload: ByteArray,
        onProgress: (WatchFaceProgress) -> Unit = {},
    ): WatchFaceOutcome = if (isXiaomi) {
        xiaomi!!.installWatchFace(payload, onProgress)
    } else {
        huami.installWatchFace(payload, onProgress)
    }

    // ------------------------------------------------------------------
    // 8 Pro 专属：查找手环 / 闹钟 / 手环设置 / 菜单 / 媒体控制
    // ------------------------------------------------------------------

    fun startFindWatch() {
        if (isXiaomi) xiaomi!!.startFindWatch() else log("当前设备不支持查找手环")
    }

    fun stopFindWatch() {
        if (isXiaomi) xiaomi!!.stopFindWatch()
    }

    fun requestAlarms() {
        if (isXiaomi) xiaomi!!.requestAlarms()
    }

    fun createAlarm(alarm: XiaomiAlarm) {
        if (isXiaomi) xiaomi!!.createAlarm(alarm) else log("当前设备不支持手环闹钟")
    }

    fun updateAlarm(alarm: XiaomiAlarm) {
        if (isXiaomi) xiaomi!!.updateAlarm(alarm) else log("当前设备不支持手环闹钟")
    }

    fun deleteAlarm(id: Int) {
        if (isXiaomi) xiaomi!!.deleteAlarm(id) else log("当前设备不支持手环闹钟")
    }

    fun requestReminders() {
        if (isXiaomi) xiaomi!!.requestReminders()
    }

    fun createReminder(reminder: XiaomiReminder) {
        if (isXiaomi) xiaomi!!.createReminder(reminder) else log("当前设备不支持手环日程提醒")
    }

    fun updateReminder(reminder: XiaomiReminder) {
        if (isXiaomi) xiaomi!!.updateReminder(reminder) else log("当前设备不支持手环日程提醒")
    }

    fun deleteReminder(id: Int) {
        if (isXiaomi) xiaomi!!.deleteReminder(id) else log("当前设备不支持手环日程提醒")
    }

    fun requestXiaoWorldClocks() {
        if (isXiaomi) xiaomi!!.requestWorldClocks()
    }

    suspend fun applyXiaoWorldClocks(codes: List<String>) {
        if (isXiaomi) xiaomi!!.applyXiaoWorldClocks(codes)
    }

    suspend fun applyXiaoDnd(mode: Int, startMinute: Int, endMinute: Int) {
        if (isXiaomi) xiaomi!!.applyXiaoDnd(mode, startMinute, endMinute)
    }

    suspend fun applyXiaoHeartRate(
        disabled: Boolean,
        intervalMinutes: Int,
        advancedMonitoring: Boolean,
        breathingScoreOn: Boolean,
    ) {
        if (isXiaomi) {
            xiaomi!!.applyXiaoHeartRate(disabled, intervalMinutes, advancedMonitoring, breathingScoreOn)
        }
    }

    suspend fun applyXiaoSpo2(allDay: Boolean, lowAlertThreshold: Int) {
        if (isXiaomi) xiaomi!!.applyXiaoSpo2(allDay, lowAlertThreshold)
    }

    suspend fun applyXiaoStress(allDay: Boolean, relaxReminder: Boolean) {
        if (isXiaomi) xiaomi!!.applyXiaoStress(allDay, relaxReminder)
    }

    suspend fun applyXiaoGoalNotification(enabled: Boolean) {
        if (isXiaomi) xiaomi!!.applyXiaoGoalNotification(enabled)
    }

    suspend fun applyXiaoScreenOnNotify(enabled: Boolean) {
        if (isXiaomi) xiaomi!!.applyXiaoScreenOnNotify(enabled)
    }

    suspend fun applyXiaoStanding(
        enabled: Boolean,
        startMinute: Int,
        endMinute: Int,
        dnd: Boolean,
        dndStartMinute: Int,
        dndEndMinute: Int,
    ) {
        if (isXiaomi) {
            xiaomi!!.applyXiaoStanding(enabled, startMinute, endMinute, dnd, dndStartMinute, dndEndMinute)
        }
    }

    suspend fun applyXiaoSleepMode(enabled: Boolean, startMinute: Int, endMinute: Int) {
        if (isXiaomi) xiaomi!!.applyXiaoSleepMode(enabled, startMinute, endMinute)
    }

    suspend fun applyXiaoDisplayItems(items: List<XiaomiDisplayItem>) {
        if (isXiaomi) xiaomi!!.applyXiaoDisplayItems(items)
    }

    suspend fun applyXiaoWristScreen(
        mode: Int,
        startMinute: Int,
        endMinute: Int,
        sensitivity: Int,
    ) {
        if (isXiaomi) xiaomi!!.applyXiaoWristScreen(mode, startMinute, endMinute, sensitivity)
    }

    suspend fun applyXiaoAppLayout(layout: Int) {
        if (isXiaomi) xiaomi!!.applyXiaoAppLayout(layout)
    }

    suspend fun applyXiaoWidgetGroup(group: XiaomiWidgetGroup) {
        if (isXiaomi) xiaomi!!.applyXiaoWidgetGroup(group)
    }

    suspend fun applyXiaoMusicControl(enabled: Boolean) {
        if (isXiaomi) xiaomi!!.applyXiaoMusicControl(enabled)
    }

    fun mediaControl(action: String) {
        if (isXiaomi) xiaomi!!.mediaControl(action)
    }

    fun requestXiaoWatchfaces() {
        if (isXiaomi) xiaomi!!.requestWatchfaces()
    }

    fun setXiaoWatchface(id: String) {
        if (isXiaomi) xiaomi!!.setWatchface(id) else log("当前设备不支持小米表盘")
    }

    fun deleteXiaoWatchface(id: String) {
        if (isXiaomi) xiaomi!!.deleteWatchface(id) else log("当前设备不支持小米表盘")
    }

    fun installXiaoWatchface(file: XiaomiWatchfaceFile) {
        if (isXiaomi) xiaomi!!.installXiaomiWatchface(file) else log("当前设备不支持小米表盘")
    }

    /** 安装第三方快应用（.rpk）；手环 5 不支持，直接忽略。 */
    fun installXiaoApp(packageName: String, appName: String, versionCode: Long, bytes: ByteArray) {
        if (isXiaomi) {
            xiaomi!!.installXiaoApp(packageName, appName, versionCode, bytes)
        } else {
            log("当前设备不支持快应用安装")
        }
    }

    /** 查手环已装快应用列表（调试通道用，结果进 Logcat tag DebugInstall）。 */
    fun queryInstalledXiaoApps() {
        if (isXiaomi) {
            xiaomi!!.queryInstalledXiaoApps()
        } else {
            log("当前设备不支持快应用")
        }
    }

    /** 快应用卸载（type=20 id=3）；手环 5 不支持。手环静默执行，结果用列表核对。 */
    fun uninstallXiaoApp(packageName: String) {
        if (isXiaomi) {
            xiaomi!!.uninstallXiaoApp(packageName)
        } else {
            log("当前设备不支持快应用卸载")
        }
    }

    /** 8 Pro 日历同步（type=12 subtype=1）。 */
    fun syncXiaoCalendar(): Boolean =
        if (isXiaomi) xiaomi!!.syncCalendarNow() else false

    fun disableXiaoCalendar(): Boolean =
        if (isXiaomi) xiaomi!!.disableCalendarSync() else false

    /** 8 Pro 快捷回复短语（type=7 subtype=12）。 */
    fun applyXiaoCannedMessages(replies: List<String>): Boolean =
        if (isXiaomi) xiaomi!!.applyXiaoCannedMessages(replies) else false
}
