package com.mibandhub.app.ui.device

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mibandhub.app.ble.ConnectionState
import com.mibandhub.app.data.BandPrefs
import com.mibandhub.app.data.BatterySample
import com.mibandhub.app.data.DataSources
import com.mibandhub.app.data.DeviceKind
import com.mibandhub.app.data.PairedDevice
import com.mibandhub.app.data.HealthConnectSleepSource
import com.mibandhub.app.data.XiaoBuiltInWatchFace
import com.mibandhub.app.data.XiaoBuiltInWatchFaces
import com.mibandhub.app.proto.BandSettings
import com.mibandhub.app.proto.FULL_HISTORY_DAYS
import com.mibandhub.app.proto.xiaomi.XiaomiAlarm
import com.mibandhub.app.proto.xiaomi.XiaomiDisplayItem
import com.mibandhub.app.proto.xiaomi.XiaomiDndState
import com.mibandhub.app.proto.xiaomi.XiaomiMediaState
import com.mibandhub.app.proto.xiaomi.XiaomiReminder
import com.mibandhub.app.proto.xiaomi.XiaomiWidget
import com.mibandhub.app.proto.xiaomi.XiaomiWidgetGroupList
import com.mibandhub.app.proto.xiaomi.XiaomiStorageInfo
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceFile
import com.mibandhub.app.proto.xiaomi.XiaomiQuickAppFile
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInfo
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallState
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfacePreviewStore
import com.mibandhub.app.proto.xiaomi.XiaomiWorldClockCatalog
import com.mibandhub.app.service.ActivityDataImport
import com.mibandhub.app.service.BandSessionProvider
import com.mibandhub.app.service.SleepSlotBridgeManager
import com.mibandhub.app.service.SleepSyncManager
import com.mibandhub.app.service.SleepSyncPhase
import com.mibandhub.app.service.WeatherSyncManager
import com.mibandhub.app.service.WeatherSyncPhase
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZonedDateTime

/**
 * 一条给用户看的连接失败原因。
 *
 * 和心率页的 [com.mibandhub.app.ui.heart.MeasureError] 是同一个形状（出了什么事 / 为什么 /
 * 怎么办），故意不共用一个类：两页的失败原因将来会各自长出自己的字段，
 * 硬绑在一起只会互相牵制。
 */
data class DeviceError(
    val title: String,
    val detail: String,
    val hint: String? = null,
    /** 能靠重新授权解决 —— 界面据此多给一个「去授权」按钮。 */
    val canGrantPermission: Boolean = false,
)

// 睡眠同步的阶段定义挪到了 service/SleepSyncManager（睡眠页也要看同一份状态），
// 本文件与 DeviceScreen 直接 import 使用。

/**
 * 已存下来的配对信息，用来给配对页做初值。
 *
 * 单独包一层是为了区分「还没从本地存储读出来」（null）和「读出来了但是空的」——
 * 两者都表现为空字符串的话，表单就没法既填上旧值、又不被尚未加载的空值覆盖。
 */
data class PairingSeed(
    val mac: String,
    val name: String,
    val authKey: String,
    val kind: DeviceKind,
)

/**
 * 设备页的状态。
 *
 * 这一页管两件事：
 *   1. **配对信息**（名称 / MAC / AuthKey）—— 读写全在 [BandPrefs]，界面只是搬运工；
 *   2. **手动连一次**（连接 → 认证 → 读电量），成功与否都给一句能照做的失败原因。
 *
 * 连接走**进程级共享会话**（[BandSessionProvider]）：这里点「连接」，通知栏的
 * 状态卡和首页跟着一起变 —— 它们看的就是同一条会话。连上之后也不主动断：
 * 常驻通知本来就要显示在线状态，而且心率页再测量时可以免重连直接用。
 * 「断开」只在用户明确点按钮时发生。
 */
@SuppressLint("MissingPermission")
class DeviceViewModel(app: Application) : AndroidViewModel(app) {

    private companion object {
        /** 连接 + 认证的总兜底（底层每一步自己还有 15 秒超时）。 */
        const val CONNECT_TIMEOUT_MS = 35_000L

        const val TAG = "DeviceViewModel"

        /** 菜单/快捷方式的项数上限 —— GB 的规则：主菜单超过 16 项会被手环截断。 */
        const val MAX_ITEMS = 16
    }

    private val prefs = BandPrefs(app)
    private val session = BandSessionProvider.get(app)

    // ---- 配对信息（本地存储是唯一来源，界面不另存一份）----
    val mac: StateFlow<String?> =
        prefs.mac.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val name: StateFlow<String?> =
        prefs.name.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val authKey: StateFlow<String?> =
        prefs.authKey.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 当前配对的型号 —— 决定走华米 BLE 还是小米 Vela 协议。 */
    val deviceKind: StateFlow<DeviceKind> =
        prefs.deviceKind.stateIn(viewModelScope, SharingStarted.Eagerly, DeviceKind.MI_BAND_5)

    val autoConnect: StateFlow<Boolean> =
        prefs.autoConnect.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val forwardNotifications: StateFlow<Boolean> =
        prefs.forwardNotifications.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** MAC 和 AuthKey 都齐了才算配好 —— 只有一个的话连不上，界面得按「没配好」提示。 */
    val paired: StateFlow<Boolean> =
        combine(prefs.mac, prefs.authKey) { mac, key ->
            !mac.isNullOrBlank() && !key.isNullOrBlank()
        }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 全部已配对设备（多设备切换 / 管理用）。 */
    val devices: StateFlow<List<PairedDevice>> =
        prefs.devices.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activeMac: StateFlow<String?> =
        prefs.activeMac.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** true = 配对页处于「添加新设备」模式（表单空白，而不是填当前设备）。 */
    private val _pairingNew = MutableStateFlow(false)
    val pairingNew: StateFlow<Boolean> = _pairingNew.asStateFlow()

    /** 配对页的初值。本地存储读出来之前是 null，读出来之后就不再变。 */
    val pairingSeed: StateFlow<PairingSeed?> =
        combine(prefs.mac, prefs.name, prefs.authKey, prefs.deviceKind, _pairingNew) { mac, name, key, kind, isNew ->
            if (isNew) {
                PairingSeed("", "", "", DeviceKind.MI_BAND_8_PRO)
            } else {
                PairingSeed(mac.orEmpty(), name.orEmpty(), key.orEmpty(), kind)
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // ---- 连接状态 ----
    val connectionState: StateFlow<ConnectionState> = session.connectionState

    val authenticated: StateFlow<Boolean> = session.authenticated

    /** 最近一次读到的电量。断开后保留旧值只是为了不闪 —— 界面只在已连接时才显示它。 */
    val battery: StateFlow<Int?> = session.battery

    val connected: StateFlow<Boolean> = session.connectionState
        .map { it is ConnectionState.Connected || it is ConnectionState.Authenticated }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _error = MutableStateFlow<DeviceError?>(null)
    val error: StateFlow<DeviceError?> = _error.asStateFlow()

    /**
     * 睡眠同步状态 —— 进程级共享（service/SleepSyncManager）：在这里点同步，
     * 睡眠页的进度条也跟着动；睡眠页自动拉取时，这里的进度也看得到。
     */
    val sleepSync: StateFlow<SleepSyncPhase> = SleepSyncManager.phase

    private var linking: Job? = null

    /** 正在切换到的设备 MAC（null = 没在切）；界面用它显示「正在切换…」并锁住按钮。 */
    private val _switchingTo = MutableStateFlow<String?>(null)
    val switchingTo: StateFlow<String?> = _switchingTo.asStateFlow()

    // ------------------------------------------------------------------
    // 对外动作
    // ------------------------------------------------------------------

    /** 点「连接手环」。 */
    fun connect() {
        if (linking?.isActive == true) return // 连点两下不叠两个流程
        _error.value = null
        linking = viewModelScope.launch { connectInternal() }
    }

    /** 连接当前设备（读当前配对信息 → 预检 → 带超时的认证连接）。 */
    private suspend fun connectInternal() {
        val mac = prefs.mac.first()
        val key = prefs.authKey.first()
        if (mac.isNullOrBlank() || key.isNullOrBlank()) {
            _error.value = notPairedError()
            return
        }
        preflight()?.let {
            _error.value = it
            return
        }
        val ok = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            session.connectAndAuthenticate(mac, key)
        } ?: false
        if (!ok) {
            _error.value = linkError()
            return
        }
        // 电量由 connectAndAuthenticate 顺序读一次，结果走 session.battery 上来。
    }

    /** 点「断开连接」。只由用户明确触发 —— 离开页面不断开（通知栏要如实显示在线状态）。 */
    fun disconnect() {
        linking?.cancel()
        linking = null
        _switchingTo.value = null
        session.disconnect()
    }

    /** 界面申请运行时权限后回填结果。 */
    fun onPermissionResult(granted: Boolean) {
        if (granted) {
            connect()
            return
        }
        _error.value = DeviceError(
            title = "没有蓝牙权限，连不上手环",
            detail = "你拒绝了「附近的设备」权限，系统不允许应用连接手环。",
            hint = "到「系统设置 → 应用 → 手环管家 → 权限」里手动打开，或者点重试再允许一次。",
            canGrantPermission = true,
        )
    }

    fun hasBluetoothPermission(): Boolean = checkBluetoothPermission(getApplication())

    /** 进入配对页前调用：true = 添加新设备（空白表单），false = 编辑当前设备。 */
    fun beginPairing(newDevice: Boolean) {
        _pairingNew.value = newDevice
    }

    /** 存下配对信息（已规范化过）。存完顺手清掉上一次的报错 —— 换了新信息，旧结论不作数了。 */
    suspend fun savePairing(
        mac: String,
        name: String,
        authKey: String,
        kind: DeviceKind = DeviceKind.MI_BAND_5,
    ) {
        // 换了型号旧连接就不能再用了，先断掉；BandSession 下次连接时会切到对应协议。
        session.disconnect()
        prefs.saveDevice(mac, name, authKey, kind)
        _pairingNew.value = false
        _error.value = null
    }

    /** 忘记设备：断开连接并抹掉本地的 MAC / 名称 / AuthKey（默认当前设备）。数据保留。 */
    suspend fun forgetDevice(mac: String? = null) {
        val target = mac ?: prefs.mac.first()
        if (target == null || target == prefs.mac.first()) disconnect()
        prefs.forgetDevice(target)
    }

    /** 切换当前设备（只切不连，等自动连接或手动点「连接手环」）。 */
    fun switchDevice(mac: String) {
        viewModelScope.launch {
            if (prefs.mac.first() == mac) return@launch
            disconnect()
            prefs.setActiveDevice(mac)
            _error.value = null
            _settingsStatus.value = null
        }
    }

    /**
     * 设备「快速切换」：切到目标设备并立刻连接。
     *
     * 一步到位 —— 断旧连新；连接过程有 [switchingTo] 状态给界面显示进度，
     * 整个流程都在同一个 Job 里，连点别的设备会取消上一轮再重来，不会两条连接打架。
     * 点的是当前设备时不动（避免把好好的连接断掉重连）。
     */
    fun quickSwitch(mac: String) {
        if (_switchingTo.value == mac) return
        linking?.cancel()
        linking = null
        linking = viewModelScope.launch {
            val target = devices.value.firstOrNull { it.mac == mac } ?: return@launch
            if (prefs.mac.first() == mac) return@launch
            _switchingTo.value = mac
            _error.value = null
            _settingsStatus.value = null
            try {
                // 不能调 disconnect()：它会 cancel 当前这个 Job（也就是切换流程自己）。
                session.disconnect()
                prefs.setActiveDevice(target.mac)
                connectInternal()
            } finally {
                _switchingTo.value = null
            }
        }
    }

    /** 改设备显示名（不影响连接）。 */
    fun renameDevice(mac: String, name: String) {
        viewModelScope.launch { prefs.renameDevice(mac, name) }
    }

    fun setAutoConnect(enabled: Boolean) {
        viewModelScope.launch { prefs.setAutoConnect(enabled) }
    }

    fun setForwardNotifications(enabled: Boolean) {
        viewModelScope.launch { prefs.setForwardNotifications(enabled) }
    }

    /** 关掉失败提示（用户看过、点了知道了）。 */
    fun dismissError() {
        _error.value = null
    }

    /**
     * 从手环同步全部可拉的活动明细，解析成睡眠夜写进本地（设备页的「同步手环数据」按钮）。
     *
     * 具体编排抽在 [SleepSyncManager]（睡眠页自动拉取/下拉刷新共用同一条流程与状态）：
     * 同步不清手环数据、没连就先走连接流程、心率测量进行中让路。
     */
    fun syncSleep() {
        SleepSyncManager.sync(getApplication())
    }

    /** 健康连接外部数据源 —— 界面先查可用性/权限，再拉这里。 */
    val healthConnect = HealthConnectSleepSource(getApplication())

    /**
     * 从健康连接导睡眠（小米运动健康等 App 同步进去的数据）。
     * 与手环同步共用 SleepSyncManager 的状态和统一的落库入口（[ActivityDataImport]）。
     */
    fun importSleepFromHealthConnect() {
        SleepSyncManager.importExternal(getApplication(), "健康连接导入失败") { app ->
            val nights = healthConnect.readNights(
                ZonedDateTime.now().minusDays(FULL_HISTORY_DAYS.toLong()),
            )
            ActivityDataImport.import(app, prefs, nights, deviceId = DataSources.HEALTH_CONNECT)
            nights.size to nights.sumOf { it.totalMinutes }
        }
    }

    // ------------------------------------------------------------------
    // 手环本机设置（存储 + 当场下发；连接后整套推送在 BandService）
    // ------------------------------------------------------------------

    val wearLeft: StateFlow<Boolean> =
        prefs.wearLeft.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** 睡眠监测（手机侧开关）：控制打开应用时是否自动拉取睡眠，默认开。 */
    val sleepMonitoring: StateFlow<Boolean> =
        prefs.sleepMonitoring.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val liftWake: StateFlow<Boolean> =
        prefs.liftWake.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val swipeUnlock: StateFlow<Boolean> =
        prefs.swipeUnlock.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val disconnectAlert: StateFlow<Boolean> =
        prefs.disconnectAlert.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 全天自动心率检测（手环侧），默认关。 */
    val autoHeartRate: StateFlow<Boolean> =
        prefs.autoHeartRate.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 自动心率检测的探测间隔（分钟）。 */
    val autoHeartRateInterval: StateFlow<Int> = prefs.autoHeartRateInterval
        .stateIn(viewModelScope, SharingStarted.Eagerly, BandPrefs.AUTO_HR_DEFAULT_INTERVAL)

    /** 可选档位（分钟），界面直接拿它渲染选项。 */
    val autoHeartRateIntervals: List<Int> = BandPrefs.AUTO_HR_INTERVALS

    // ---- 小米手环 8 Pro 专属 ----

    val xiaoAlarms: StateFlow<List<XiaomiAlarm>> =
        prefs.xiaoAlarms.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val xiaoAlarmMax: StateFlow<Int> =
        prefs.xiaoAlarmMax.stateIn(viewModelScope, SharingStarted.Eagerly, 10)

    val xiaoReminders: StateFlow<List<XiaomiReminder>> =
        prefs.xiaoReminders.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val xiaoReminderMax: StateFlow<Int> =
        prefs.xiaoReminderMax.stateIn(viewModelScope, SharingStarted.Eagerly, 10)

    val xiaoWorldClocks: StateFlow<List<String>> =
        prefs.xiaoWorldClocks.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val xiaoWorldClockSupported: StateFlow<Boolean> = session.xiaoWorldClockSupported
    val xiaoDndSupported: StateFlow<Boolean> = session.xiaoDndSupported
    val xiaoDndModeBased: StateFlow<Boolean> = session.xiaoDndModeBased
    val xiaoDndMode: StateFlow<Int> =
        prefs.xiaoDndMode.stateIn(viewModelScope, SharingStarted.Eagerly, XiaomiDndState.MODE_OFF)
    val xiaoDndStart: StateFlow<Int> =
        prefs.xiaoDndStart.stateIn(viewModelScope, SharingStarted.Eagerly, 22 * 60)
    val xiaoDndEnd: StateFlow<Int> =
        prefs.xiaoDndEnd.stateIn(viewModelScope, SharingStarted.Eagerly, 7 * 60)

    val xiaoDisplayItems: StateFlow<List<XiaomiDisplayItem>> =
        prefs.xiaoDisplayItems.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val xiaoWidgetGroups: StateFlow<XiaomiWidgetGroupList> =
        prefs.xiaoWidgetGroups.stateIn(viewModelScope, SharingStarted.Eagerly, XiaomiWidgetGroupList())
    val xiaoSupportWidgets: StateFlow<List<XiaomiWidget>> =
        prefs.xiaoSupportWidgets.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val xiaoWidgetSupported: StateFlow<Boolean> = session.xiaoWidgetSupported
    val xiaoStorageInfo: StateFlow<XiaomiStorageInfo?> = session.xiaoStorageInfo
    val xiaoWristSupported: StateFlow<Boolean> = session.xiaoWristSupported
    val xiaoAppLayout: StateFlow<Int> =
        prefs.xiaoAppLayout.stateIn(viewModelScope, SharingStarted.Eagerly, 1)
    val xiaoWristMode: StateFlow<Int> =
        prefs.xiaoWristMode.stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    val xiaoWristStart: StateFlow<Int> =
        prefs.xiaoWristStart.stateIn(viewModelScope, SharingStarted.Eagerly, 8 * 60)
    val xiaoWristEnd: StateFlow<Int> =
        prefs.xiaoWristEnd.stateIn(viewModelScope, SharingStarted.Eagerly, 22 * 60)
    val xiaoWristSensitivity: StateFlow<Int> =
        prefs.xiaoWristSensitivity.stateIn(viewModelScope, SharingStarted.Eagerly, 1)

    val xiaoHrDisabled: StateFlow<Boolean> =
        prefs.xiaoHrDisabled.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val xiaoHrInterval: StateFlow<Int> =
        prefs.xiaoHrInterval.stateIn(viewModelScope, SharingStarted.Eagerly, 10)
    val xiaoAdvancedMonitoring: StateFlow<Boolean> =
        prefs.xiaoAdvancedMonitoring.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val xiaoBreathingScore: StateFlow<Boolean> =
        prefs.xiaoBreathingScore.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val xiaoSpo2AllDay: StateFlow<Boolean> =
        prefs.xiaoSpo2AllDay.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val xiaoSpo2Low: StateFlow<Int> =
        prefs.xiaoSpo2Low.stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    val xiaoStressAllDay: StateFlow<Boolean> =
        prefs.xiaoStressAllDay.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val xiaoStressRelax: StateFlow<Boolean> =
        prefs.xiaoStressRelax.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val xiaoGoalNotify: StateFlow<Boolean> =
        prefs.xiaoGoalNotify.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val xiaoScreenOnNotify: StateFlow<Boolean> =
        prefs.xiaoScreenOnNotify.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val xiaoStandingEnabled: StateFlow<Boolean> =
        prefs.xiaoStandingEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val xiaoStandingStart: StateFlow<Int> =
        prefs.xiaoStandingStart.stateIn(viewModelScope, SharingStarted.Eagerly, 6 * 60)
    val xiaoStandingEnd: StateFlow<Int> =
        prefs.xiaoStandingEnd.stateIn(viewModelScope, SharingStarted.Eagerly, 22 * 60)
    val xiaoStandingDnd: StateFlow<Boolean> =
        prefs.xiaoStandingDnd.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val xiaoStandingDndStart: StateFlow<Int> =
        prefs.xiaoStandingDndStart.stateIn(viewModelScope, SharingStarted.Eagerly, 12 * 60)
    val xiaoStandingDndEnd: StateFlow<Int> =
        prefs.xiaoStandingDndEnd.stateIn(viewModelScope, SharingStarted.Eagerly, 14 * 60)
    val xiaoSleepModeEnabled: StateFlow<Boolean> =
        prefs.xiaoSleepModeEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val xiaoSleepModeStart: StateFlow<Int> =
        prefs.xiaoSleepModeStart.stateIn(viewModelScope, SharingStarted.Eagerly, 22 * 60)
    val xiaoSleepModeEnd: StateFlow<Int> =
        prefs.xiaoSleepModeEnd.stateIn(viewModelScope, SharingStarted.Eagerly, 6 * 60)
    val xiaoMusicEnabled: StateFlow<Boolean> =
        prefs.xiaoMusicEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** 手环正在振动（查找手环）—— 由会话层驱动。 */
    val findWatchActive: StateFlow<Boolean> = session.findWatchActive

    /** 手机当前媒体状态（推给手环的那份）。 */
    val mediaState: StateFlow<XiaomiMediaState?> = session.mediaState

    /** 手环上的表盘列表。 */
    val xiaoWatchfaces: StateFlow<List<XiaomiWatchfaceInfo>> =
        prefs.xiaoWatchfaces.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 8 Pro 日历同步开关（滴答清单等同步到系统日历后的待办也会进手环）。 */
    val xiaoCalendarSync: StateFlow<Boolean> =
        prefs.xiaoCalendarSync.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 8 Pro 快捷回复短语（以手环 GET 回读为准）。 */
    val xiaoCannedMessages: StateFlow<List<String>> =
        prefs.xiaoCannedMessages.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 表盘安装进度。 */
    val xiaoWatchfaceInstall: StateFlow<XiaomiWatchfaceInstallState> = session.xiaomiWatchfaceInstall

    /** 快应用（.rpk）安装进度 —— 直通会话层的状态。 */
    val xiaoAppInstall: StateFlow<XiaomiWatchfaceInstallState> = session.xiaomiAppInstall

    /** 用户刚选中的快应用 rpk 文件（解析成功才非 null）。 */
    private val _pickedApp = MutableStateFlow<XiaomiQuickAppFile?>(null)
    val pickedApp: StateFlow<XiaomiQuickAppFile?> = _pickedApp.asStateFlow()

    /** 选 rpk 文件失败的原因。 */
    private val _appFileError = MutableStateFlow<String?>(null)
    val appFileError: StateFlow<String?> = _appFileError.asStateFlow()

    /** 随 APK 打包的 8 Pro 内置表盘（assets/watchfaces8pro/，与手环 5 的内置表盘互不相干）。 */
    val xiaoBuiltInFaces: StateFlow<List<XiaoBuiltInWatchFace>> =
        MutableStateFlow(XiaoBuiltInWatchFaces.load(app)).asStateFlow()

    /** 用户刚选中的小米表盘文件（解析成功才非 null）。 */
    private val _pickedWatchface = MutableStateFlow<XiaomiWatchfaceFile?>(null)
    val pickedWatchface: StateFlow<XiaomiWatchfaceFile?> = _pickedWatchface.asStateFlow()

    /** 预览缓存写入版本号，变更时让手环表盘列表重新按 id 读取预览。 */
    private val _xiaoWatchfacePreviewRevision = MutableStateFlow(0)
    val xiaoWatchfacePreviewRevision: StateFlow<Int> = _xiaoWatchfacePreviewRevision.asStateFlow()

    init {
        // 启动时把内置表盘预览按 id 缓存好：手环 WF_LIST 不回预览，任何安装路径
        // （UI 安装 / adb 调试通道 / 其他工具）都能在「手环上的表盘」里显示真图。
        viewModelScope.launch(Dispatchers.IO) {
            if (XiaoBuiltInWatchFaces.syncPreviews(app) > 0) {
                _xiaoWatchfacePreviewRevision.value++
            }
        }
    }

    /** 选文件/解析失败的原因。 */
    private val _watchfaceFileError = MutableStateFlow<String?>(null)
    val watchfaceFileError: StateFlow<String?> = _watchfaceFileError.asStateFlow()

    /** 全部设备的电量记录（带 deviceId），电量页按设备筛选时用。 */
    val batteryHistoryAll: StateFlow<List<BatterySample>> =
        prefs.batteryHistoryAll.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 当前设备的电量记录（时间点 + 电量），按时间从早到晚，永久保存。 */
    val batteryHistory: StateFlow<List<BatterySample>> =
        combine(prefs.batteryHistoryAll, prefs.mac) { list, mac ->
            if (mac == null) list else list.filter { it.deviceId == mac }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val dndMode: StateFlow<String> =
        prefs.dndMode.stateIn(viewModelScope, SharingStarted.Eagerly, "off")

    val dndStart: StateFlow<Int> =
        prefs.dndStartMinute.stateIn(viewModelScope, SharingStarted.Eagerly, 22 * 60)

    val dndEnd: StateFlow<Int> =
        prefs.dndEndMinute.stateIn(viewModelScope, SharingStarted.Eagerly, 7 * 60)

    val nightMode: StateFlow<String> =
        prefs.nightMode.stateIn(viewModelScope, SharingStarted.Eagerly, "off")

    val nightStart: StateFlow<Int> =
        prefs.nightStartMinute.stateIn(viewModelScope, SharingStarted.Eagerly, 22 * 60)

    val nightEnd: StateFlow<Int> =
        prefs.nightEndMinute.stateIn(viewModelScope, SharingStarted.Eagerly, 7 * 60)

    // ---- 天气同步 ----
    /** 天气同步总开关（默认开）。 */
    val weatherEnabled: StateFlow<Boolean> =
        prefs.weatherEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** 手填城市；空 = 自动按 IP 定位。 */
    val weatherCity: StateFlow<String> =
        prefs.weatherCity.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** 上次成功下发的时间与摘要（冷启动也能显示）。 */
    val weatherLastAt: StateFlow<Long> =
        prefs.weatherLastAt.stateIn(viewModelScope, SharingStarted.Eagerly, 0L)
    val weatherLastSummary: StateFlow<String?> =
        prefs.weatherLastSummary.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 进程级的同步阶段：更新中 / 完成 / 失败。 */
    val weatherSync: StateFlow<WeatherSyncPhase> = WeatherSyncManager.phase

    /** 表盘睡眠借槽开关（默认开）。 */
    val sleepSlotBridge: StateFlow<Boolean> =
        prefs.sleepSlotBridge.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val sleepSlotSummary: StateFlow<String?> = SleepSlotBridgeManager.lastSummary

    /** 主菜单顺序。没存过时回落到 MB5 出厂默认。 */
    val menuOrder: StateFlow<List<BandSettings.Item>> =
        prefs.menuOrder.map { keys -> itemsOf(keys, BandSettings.Item.DEFAULT_MENU) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, BandSettings.Item.DEFAULT_MENU)

    /** 快捷方式顺序。 */
    val shortcutOrder: StateFlow<List<BandSettings.Item>> =
        prefs.shortcutOrder.map { keys -> itemsOf(keys, BandSettings.Item.DEFAULT_SHORTCUTS) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, BandSettings.Item.DEFAULT_SHORTCUTS)

    val remindOnConnect: StateFlow<Boolean> =
        prefs.remindOnConnect.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val remindLowBattery: StateFlow<Boolean> =
        prefs.remindLowBattery.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val remindLowBatteryPct: StateFlow<Int> =
        prefs.remindLowBatteryPct.stateIn(viewModelScope, SharingStarted.Eagerly, 15)

    val remindFullyCharged: StateFlow<Boolean> =
        prefs.remindFullyCharged.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 最近一次设置动作的结果，给界面显示一行反馈。 */
    private val _settingsStatus = MutableStateFlow<String?>(null)
    val settingsStatus: StateFlow<String?> = _settingsStatus.asStateFlow()

    fun clearSettingsStatus() {
        _settingsStatus.value = null
    }

    fun setWearLocation(left: Boolean) = applySetting("佩戴手") {
        prefs.setWearLeft(left)
        if (isLinked()) session.applyWearLocation(left)
    }

    /** 睡眠监测开关：只存偏好，不涉及手环下发 —— 它的效果在 BandService 的自动拉取。 */
    fun setSleepMonitoring(enabled: Boolean) {
        viewModelScope.launch { prefs.setSleepMonitoring(enabled) }
    }

    // ---- 天气同步 ----

    /** 开关：存偏好；打开且正连着就立刻推一次（不用等下一次自动刷新）。 */
    fun setWeatherEnabled(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setWeatherEnabled(enabled)
            if (enabled && isLinked()) WeatherSyncManager.refreshNow(getApplication())
        }
    }

    /** 手填城市（空 = 自动定位）：存完若正连着就立刻按新城市更新一次。 */
    fun setWeatherCity(city: String) {
        viewModelScope.launch {
            prefs.setWeatherCity(city)
            if (isLinked() && prefs.weatherEnabled.first()) {
                WeatherSyncManager.refreshNow(getApplication())
            }
        }
    }

    /** 设备页「立即更新天气」。 */
    fun refreshWeather() = WeatherSyncManager.refreshNow(getApplication())

    /** 表盘睡眠借槽开关：存偏好；打开且连着就立刻补写一次。 */
    fun setSleepSlotBridge(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setSleepSlotBridge(enabled)
            if (enabled && isLinked()) SleepSlotBridgeManager.syncNow(getApplication())
        }
    }

    fun setLiftWake(enabled: Boolean) = applySetting("抬腕亮屏") {
        prefs.setLiftWake(enabled)
        if (isLinked()) session.applyDisplayOnLiftWrist(enabled)
    }

    fun setSwipeUnlock(enabled: Boolean) = applySetting("滑动解锁") {
        prefs.setSwipeUnlock(enabled)
        if (isLinked()) session.applySwipeUnlock(enabled)
    }

    fun setDisconnectAlert(enabled: Boolean) = applySetting("断开提醒") {
        prefs.setDisconnectAlert(enabled)
        if (isLinked()) session.applyDisconnectAlert(enabled)
    }

    fun setAutoHeartRate(enabled: Boolean) = applySetting("自动心率检测") {
        prefs.setAutoHeartRate(enabled)
        // 关掉就是间隔 0（官方「检测模式 → 关闭」）；打开才带上选定的档位。
        val minutes = if (enabled) prefs.autoHeartRateInterval.first() else 0
        if (isLinked()) session.applyAutoHeartRate(minutes)
    }

    fun setAutoHeartRateInterval(minutes: Int) = applySetting("心率检测频率") {
        prefs.setAutoHeartRateInterval(minutes)
        // 开关关着时改频率只落盘，不下发 —— 免得把刚关掉的探测又打开。
        if (prefs.autoHeartRate.first() && isLinked()) session.applyAutoHeartRate(minutes)
    }

    fun setDndSetting(mode: String, startMinute: Int, endMinute: Int) = applySetting("勿扰模式") {
        prefs.setDndSetting(mode, startMinute, endMinute)
        if (isLinked()) session.applyDnd(dndModeOf(mode), startMinute, endMinute)
    }

    fun setNightSetting(mode: String, startMinute: Int, endMinute: Int) = applySetting("夜间模式") {
        prefs.setNightSetting(mode, startMinute, endMinute)
        if (isLinked()) session.applyNightMode(nightModeOf(mode), startMinute, endMinute)
    }

    /** 拖拽排序回调：换位 → 落盘 → 下发整套顺序。 */
    fun moveMenuItem(from: Int, to: Int) {
        val next = menuOrder.value.toMutableList().apply { add(to, removeAt(from)) }
        applySetting("菜单顺序") {
            prefs.setMenuOrder(next.map { it.key })
            if (isLinked()) session.applyMenuOrder(next)
        }
    }

    fun moveShortcutItem(from: Int, to: Int) {
        val next = shortcutOrder.value.toMutableList().apply { add(to, removeAt(from)) }
        applySetting("快捷方式") {
            prefs.setShortcutOrder(next.map { it.key })
            if (isLinked()) session.applyShortcutOrder(next)
        }
    }

    fun addMenuItem(item: BandSettings.Item) {
        val current = menuOrder.value
        if (item in current || current.size >= MAX_ITEMS) return
        val next = current + item
        applySetting("菜单顺序") {
            prefs.setMenuOrder(next.map { it.key })
            if (isLinked()) session.applyMenuOrder(next)
        }
    }

    fun addShortcutItem(item: BandSettings.Item) {
        val current = shortcutOrder.value
        if (item in current || current.size >= MAX_ITEMS) return
        val next = current + item
        applySetting("快捷方式") {
            prefs.setShortcutOrder(next.map { it.key })
            if (isLinked()) session.applyShortcutOrder(next)
        }
    }

    fun removeMenuItem(item: BandSettings.Item) {
        if (item !in menuOrder.value) return
        val next = menuOrder.value - item
        applySetting("菜单顺序") {
            prefs.setMenuOrder(next.map { it.key })
            if (isLinked()) session.applyMenuOrder(next)
        }
    }

    fun removeShortcutItem(item: BandSettings.Item) {
        if (item !in shortcutOrder.value) return
        val next = shortcutOrder.value - item
        applySetting("快捷方式") {
            prefs.setShortcutOrder(next.map { it.key })
            if (isLinked()) session.applyShortcutOrder(next)
        }
    }

    fun setRemindOnConnect(enabled: Boolean) {
        viewModelScope.launch { prefs.setRemindOnConnect(enabled) }
    }

    fun setRemindLowBattery(enabled: Boolean, thresholdPct: Int) {
        viewModelScope.launch { prefs.setRemindLowBattery(enabled, thresholdPct) }
    }

    fun setRemindFullyCharged(enabled: Boolean) {
        viewModelScope.launch { prefs.setRemindFullyCharged(enabled) }
    }

    // ---- 8 Pro 专属动作 ----

    /** 查找手环：点一下开始振动，再点一下停止（会话层 30 秒自动停）。 */
    fun toggleFindWatch() {
        if (!isLinked()) {
            _settingsStatus.value = "先连接手环，才能查找手环"
            return
        }
        if (session.findWatchActive.value) {
            session.stopFindWatch()
            _settingsStatus.value = "已停止查找手环"
        } else {
            session.startFindWatch()
            _settingsStatus.value = "手环开始振动，找到后再点一次停止"
        }
    }

    fun refreshAlarms() {
        if (isLinked()) session.requestAlarms()
    }

    /** 新建或修改一个闹钟（id > 0 走编辑，否则新建）。 */
    fun saveAlarm(alarm: XiaomiAlarm) {
        if (!isLinked()) {
            _settingsStatus.value = "先连接手环，才能同步闹钟"
            return
        }
        if (alarm.id >= 0) session.updateAlarm(alarm) else session.createAlarm(alarm)
        _settingsStatus.value = "闹钟 ${alarm.timeLabel} 已下发到手环"
    }

    fun setAlarmEnabled(alarm: XiaomiAlarm, enabled: Boolean) {
        if (!isLinked()) {
            _settingsStatus.value = "先连接手环，才能修改闹钟"
            return
        }
        session.updateAlarm(alarm.copy(enabled = enabled))
        _settingsStatus.value = if (enabled) "已开启 ${alarm.timeLabel}" else "已关闭 ${alarm.timeLabel}"
    }

    fun deleteAlarm(alarm: XiaomiAlarm) {
        if (!isLinked()) {
            _settingsStatus.value = "先连接手环，才能删除闹钟"
            return
        }
        session.deleteAlarm(alarm.id)
        _settingsStatus.value = "已删除闹钟 ${alarm.timeLabel}"
    }

    fun refreshReminders() {
        if (isLinked()) session.requestReminders()
    }

    /** 新建或修改一条日程提醒（id >= 0 走编辑，否则新建）。 */
    fun saveReminder(reminder: XiaomiReminder) {
        if (!isLinked()) {
            _settingsStatus.value = "先连接手环，才能同步日程提醒"
            return
        }
        if (reminder.title.isBlank()) {
            _settingsStatus.value = "提醒标题不能为空"
            return
        }
        if (reminder.id >= 0) session.updateReminder(reminder) else session.createReminder(reminder)
        _settingsStatus.value = "日程提醒「${reminder.title}」已下发到手环"
    }

    fun deleteReminder(reminder: XiaomiReminder) {
        if (!isLinked()) {
            _settingsStatus.value = "先连接手环，才能删除日程提醒"
            return
        }
        session.deleteReminder(reminder.id)
        _settingsStatus.value = "已删除日程提醒「${reminder.title}」"
    }

    fun refreshXiaoWorldClocks() {
        if (isLinked()) session.requestXiaoWorldClocks()
    }

    /** 添加一个世界时钟城市代码（手环只认 C 开头的小米城市代码）。 */
    fun addXiaoWorldClock(raw: String) {
        val code = XiaomiWorldClockCatalog.normalize(raw)
        if (code == null) {
            _settingsStatus.value = "请填写城市代码（如 C173）"
            return
        }
        xiaoSetting("世界时钟") {
            val current = prefs.xiaoWorldClocks.first()
            if (current.none { it.equals(code, ignoreCase = true) }) {
                session.applyXiaoWorldClocks(current + code)
            }
        }
    }

    fun removeXiaoWorldClock(code: String) = xiaoSetting("世界时钟") {
        session.applyXiaoWorldClocks(
            prefs.xiaoWorldClocks.first().filterNot { it.equals(code, ignoreCase = true) },
        )
    }

    fun setXiaoDndMode(mode: Int) = xiaoSetting("免打扰") {
        session.applyXiaoDnd(mode, prefs.xiaoDndStart.first(), prefs.xiaoDndEnd.first())
    }

    fun setXiaoDndEnabled(enabled: Boolean) = xiaoSetting("免打扰") {
        val mode = if (enabled) XiaomiDndState.MODE_ALWAYS else XiaomiDndState.MODE_OFF
        session.applyXiaoDnd(mode, prefs.xiaoDndStart.first(), prefs.xiaoDndEnd.first())
    }

    fun setXiaoDndTimes(startMinute: Int, endMinute: Int) = xiaoSetting("免打扰时段") {
        session.applyXiaoDnd(prefs.xiaoDndMode.first(), startMinute, endMinute)
    }

    fun setXiaoHrDisabled(disabled: Boolean) = xiaoSetting("自动心率检测") {
        session.applyXiaoHeartRate(
            disabled = disabled,
            intervalMinutes = prefs.xiaoHrInterval.first(),
            advancedMonitoring = prefs.xiaoAdvancedMonitoring.first(),
            breathingScoreOn = prefs.xiaoBreathingScore.first(),
        )
    }

    fun setXiaoHrInterval(minutes: Int) = xiaoSetting("心率检测频率") {
        session.applyXiaoHeartRate(
            disabled = prefs.xiaoHrDisabled.first(),
            intervalMinutes = minutes,
            advancedMonitoring = prefs.xiaoAdvancedMonitoring.first(),
            breathingScoreOn = prefs.xiaoBreathingScore.first(),
        )
    }

    fun setXiaoAdvancedMonitoring(enabled: Boolean) = xiaoSetting("高精度睡眠监测") {
        session.applyXiaoHeartRate(
            disabled = prefs.xiaoHrDisabled.first(),
            intervalMinutes = prefs.xiaoHrInterval.first(),
            advancedMonitoring = enabled,
            breathingScoreOn = prefs.xiaoBreathingScore.first(),
        )
    }

    fun setXiaoBreathingScore(enabled: Boolean) = xiaoSetting("睡眠呼吸质量监测") {
        session.applyXiaoHeartRate(
            disabled = prefs.xiaoHrDisabled.first(),
            intervalMinutes = prefs.xiaoHrInterval.first(),
            advancedMonitoring = prefs.xiaoAdvancedMonitoring.first(),
            breathingScoreOn = enabled,
        )
    }

    fun setXiaoSpo2AllDay(enabled: Boolean) = xiaoSetting("血氧监测") {
        session.applyXiaoSpo2(enabled, prefs.xiaoSpo2Low.first())
    }

    fun setXiaoSpo2Low(threshold: Int) = xiaoSetting("低血氧提醒") {
        session.applyXiaoSpo2(prefs.xiaoSpo2AllDay.first(), threshold)
    }

    fun setXiaoStressAllDay(enabled: Boolean) = xiaoSetting("压力监测") {
        session.applyXiaoStress(enabled, prefs.xiaoStressRelax.first())
    }

    fun setXiaoStressRelax(enabled: Boolean) = xiaoSetting("放松提醒") {
        session.applyXiaoStress(prefs.xiaoStressAllDay.first(), enabled)
    }

    fun setXiaoGoalNotify(enabled: Boolean) = xiaoSetting("达标通知") {
        session.applyXiaoGoalNotification(enabled)
    }

    fun setXiaoScreenOnNotify(enabled: Boolean) = xiaoSetting("通知亮屏") {
        session.applyXiaoScreenOnNotify(enabled)
    }

    fun setXiaoStandingEnabled(enabled: Boolean) = xiaoSetting("久坐提醒") {
        session.applyXiaoStanding(
            enabled = enabled,
            startMinute = prefs.xiaoStandingStart.first(),
            endMinute = prefs.xiaoStandingEnd.first(),
            dnd = prefs.xiaoStandingDnd.first(),
            dndStartMinute = prefs.xiaoStandingDndStart.first(),
            dndEndMinute = prefs.xiaoStandingDndEnd.first(),
        )
    }

    fun setXiaoStandingTimes(startMinute: Int, endMinute: Int) = xiaoSetting("久坐提醒时段") {
        session.applyXiaoStanding(
            enabled = prefs.xiaoStandingEnabled.first(),
            startMinute = startMinute,
            endMinute = endMinute,
            dnd = prefs.xiaoStandingDnd.first(),
            dndStartMinute = prefs.xiaoStandingDndStart.first(),
            dndEndMinute = prefs.xiaoStandingDndEnd.first(),
        )
    }

    fun setXiaoStandingDnd(enabled: Boolean) = xiaoSetting("久坐免打扰") {
        session.applyXiaoStanding(
            enabled = prefs.xiaoStandingEnabled.first(),
            startMinute = prefs.xiaoStandingStart.first(),
            endMinute = prefs.xiaoStandingEnd.first(),
            dnd = enabled,
            dndStartMinute = prefs.xiaoStandingDndStart.first(),
            dndEndMinute = prefs.xiaoStandingDndEnd.first(),
        )
    }

    fun setXiaoStandingDndTimes(startMinute: Int, endMinute: Int) = xiaoSetting("久坐免打扰时段") {
        session.applyXiaoStanding(
            enabled = prefs.xiaoStandingEnabled.first(),
            startMinute = prefs.xiaoStandingStart.first(),
            endMinute = prefs.xiaoStandingEnd.first(),
            dnd = prefs.xiaoStandingDnd.first(),
            dndStartMinute = startMinute,
            dndEndMinute = endMinute,
        )
    }

    fun setXiaoSleepModeEnabled(enabled: Boolean) = xiaoSetting("睡眠模式") {
        session.applyXiaoSleepMode(enabled, prefs.xiaoSleepModeStart.first(), prefs.xiaoSleepModeEnd.first())
    }

    fun setXiaoSleepModeTimes(startMinute: Int, endMinute: Int) = xiaoSetting("睡眠模式时段") {
        session.applyXiaoSleepMode(prefs.xiaoSleepModeEnabled.first(), startMinute, endMinute)
    }

    /** 拖动排序松手后一次性下发整包应用列表（避免每跨一格就发一条 SET）。 */
    fun commitXiaoDisplayItems(items: List<XiaomiDisplayItem>) = xiaoSetting("应用列表") {
        session.applyXiaoDisplayItems(items)
    }

    fun setXiaoAppLayout(layout: Int) = xiaoSetting("应用布局") {
        session.applyXiaoAppLayout(layout)
    }

    /** 把某张卡片里的某个小组件换成另一个（同一张卡片整组下发，手环回读为准）。 */
    fun replaceXiaoWidget(groupIndex: Int, widgetIndex: Int, newWidget: XiaomiWidget) = xiaoSetting("小组件") {
        val list = xiaoWidgetGroups.value
        val group = list.groups.getOrNull(groupIndex) ?: return@xiaoSetting
        if (widgetIndex !in group.widgets.indices) return@xiaoSetting
        val next = group.copy(
            widgets = group.widgets.mapIndexed { i, w -> if (i == widgetIndex) newWidget else w },
        )
        session.applyXiaoWidgetGroup(next)
    }

    fun setXiaoWristMode(mode: Int) = xiaoSetting("抬腕亮屏") {
        session.applyXiaoWristScreen(
            mode = mode,
            startMinute = prefs.xiaoWristStart.first(),
            endMinute = prefs.xiaoWristEnd.first(),
            sensitivity = prefs.xiaoWristSensitivity.first(),
        )
    }

    fun setXiaoWristTimes(startMinute: Int, endMinute: Int) = xiaoSetting("抬腕亮屏时段") {
        session.applyXiaoWristScreen(
            mode = prefs.xiaoWristMode.first(),
            startMinute = startMinute,
            endMinute = endMinute,
            sensitivity = prefs.xiaoWristSensitivity.first(),
        )
    }

    fun setXiaoWristSensitivity(sensitivity: Int) = xiaoSetting("抬腕灵敏度") {
        session.applyXiaoWristScreen(
            mode = prefs.xiaoWristMode.first(),
            startMinute = prefs.xiaoWristStart.first(),
            endMinute = prefs.xiaoWristEnd.first(),
            sensitivity = sensitivity,
        )
    }

    fun toggleXiaoDisplayItem(item: XiaomiDisplayItem) {
        val next = xiaoDisplayItems.value.map {
            if (it.code == item.code) it.copy(enabled = !it.enabled) else it
        }
        commitXiaoDisplayItems(next)
    }

    fun setXiaoMusicEnabled(enabled: Boolean) = xiaoSetting("手环媒体控制") {
        session.applyXiaoMusicControl(enabled)
    }

    fun mediaControl(action: String) {
        session.mediaControl(action)
    }

    // ---- 8 Pro 表盘 ----

    fun refreshXiaoWatchfaces() {
        if (isLinked()) session.requestXiaoWatchfaces()
    }

    fun setXiaoWatchface(info: XiaomiWatchfaceInfo) {
        if (!isLinked()) {
            _settingsStatus.value = "先连接手环，才能切换表盘"
            return
        }
        session.setXiaoWatchface(info.id)
        _settingsStatus.value = "已切换到表盘「${info.name}」"
    }

    fun deleteXiaoWatchface(info: XiaomiWatchfaceInfo) {
        if (!isLinked()) {
            _settingsStatus.value = "先连接手环，才能删除表盘"
            return
        }
        session.deleteXiaoWatchface(info.id)
        XiaomiWatchfacePreviewStore.delete(getApplication(), info.id)
        _settingsStatus.value = "已删除表盘「${info.name}」"
    }

    /** 选中一个本地文件并解析成小米表盘（读字节在 IO 线程）。 */
    fun pickXiaoWatchfaceFile(uri: Uri) {
        viewModelScope.launch {
            _watchfaceFileError.value = null
            _pickedWatchface.value = null
            try {
                val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("无法读取文件")
                }
                val parsed = XiaomiWatchfaceFile.parse(bytes)
                parsed.onSuccess { file ->
                    file.preview?.let { preview ->
                        XiaomiWatchfacePreviewStore.save(getApplication(), file.id, preview)
                        _xiaoWatchfacePreviewRevision.value++
                    }
                    _pickedWatchface.value = file
                }.onFailure { e ->
                    _watchfaceFileError.value = e.message ?: "表盘文件解析失败"
                }
            } catch (e: Exception) {
                _watchfaceFileError.value = "读取文件失败：${e.message}"
            }
        }
    }

    fun clearPickedWatchface() {
        _pickedWatchface.value = null
        _watchfaceFileError.value = null
    }

    /**
     * 给手环上的某个表盘手动设一张预览图（从相册选）。
     *
     * 8 Pro 的表盘列表只回 id / 名字，手环不给预览图、小米云表盘接口要账号 ——
     * 内置表盘只能由用户自己给一张图当缩略图（存进 PreviewStore，按表盘 id 匹配）。
     */
    fun setXiaoWatchfacePreview(id: String, uri: Uri) {
        viewModelScope.launch {
            try {
                val bitmap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val app = getApplication<Application>()
                    val raw = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("无法读取图片")
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
                    var sample = 1
                    val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
                    while (maxSide / sample > 480) sample *= 2
                    android.graphics.BitmapFactory.decodeByteArray(
                        raw,
                        0,
                        raw.size,
                        android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
                    ) ?: throw IllegalStateException("图片解码失败")
                }
                XiaomiWatchfacePreviewStore.save(getApplication(), id, bitmap)
                _xiaoWatchfacePreviewRevision.value++
            } catch (e: Exception) {
                Log.w(TAG, "设置表盘预览图失败", e)
                _settingsStatus.value = "设置预览图失败：${e.message}"
            }
        }
    }

    fun installPickedXiaoWatchface() {
        val file = _pickedWatchface.value
        if (file == null) {
            _watchfaceFileError.value = "先选择一个小米表盘文件（.bin）"
            return
        }
        if (!isLinked()) {
            _settingsStatus.value = "先连接手环，才能安装表盘"
            return
        }
        session.installXiaoWatchface(file)
        _settingsStatus.value = "开始安装表盘「${file.name}」"
    }

    /**
     * 安装一张内置表盘（assets/watchfaces8pro/）：读包 → 解析校验 → 存预览 → 上传。
     *
     * 走的是和「选文件安装」完全同一条链路（[session.installXiaoWatchface]）——
     * 内置只是省掉「从文件管理器挑文件」这一步，不另开通道。
     */
    fun installBuiltInXiaoWatchface(face: XiaoBuiltInWatchFace) {
        if (xiaoWatchfaceInstall.value.phase in
            setOf(
                XiaomiWatchfaceInstallPhase.PREPARING,
                XiaomiWatchfaceInstallPhase.UPLOADING,
                XiaomiWatchfaceInstallPhase.APPLYING,
            )
        ) {
            return
        }
        if (!isLinked()) {
            _settingsStatus.value = "先连接手环，才能安装表盘"
            return
        }
        viewModelScope.launch {
            try {
                val parsed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val bytes = XiaoBuiltInWatchFaces.readPayload(getApplication(), face)
                    XiaomiWatchfaceFile.parse(bytes).getOrThrow()
                }
                parsed.preview?.let { preview ->
                    XiaomiWatchfacePreviewStore.save(getApplication(), parsed.id, preview)
                    _xiaoWatchfacePreviewRevision.value++
                }
                session.installXiaoWatchface(parsed)
                _settingsStatus.value = "开始安装内置表盘「${face.name}」"
            } catch (e: Exception) {
                Log.w(TAG, "内置表盘解析失败：${face.file}", e)
                _watchfaceFileError.value =
                    "内置表盘「${face.name}」读不出来：${e.message}（换个构建产物试试）"
            }
        }
    }

    /** 选中一个本地 rpk 快应用文件并解析（读字节在 IO 线程）。 */
    fun pickXiaoAppFile(uri: Uri) {
        viewModelScope.launch {
            _appFileError.value = null
            _pickedApp.value = null
            try {
                val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw IllegalStateException("无法读取文件")
                }
                XiaomiQuickAppFile.parse(bytes)
                    .onSuccess { _pickedApp.value = it }
                    .onFailure { e -> _appFileError.value = e.message ?: "rpk 文件解析失败" }
            } catch (e: Exception) {
                _appFileError.value = "读取文件失败：${e.message}"
            }
        }
    }

    fun clearPickedApp() {
        _pickedApp.value = null
        _appFileError.value = null
    }

    /** 安装刚选中的快应用 rpk。 */
    fun installPickedXiaoApp() {
        val file = _pickedApp.value ?: run {
            _appFileError.value = "先选择一个 rpk 快应用文件"
            return
        }
        if (!isLinked()) {
            _settingsStatus.value = "先连接手环，才能安装快应用"
            return
        }
        session.installXiaoApp(file.packageName, file.appName, file.versionCode, file.bytes)
        _settingsStatus.value = "开始安装快应用「${file.appName}」"
    }

    /** 8 Pro 日历同步开关：偏好立即保存，连接时下发未来 30 天日程。 */
    fun setXiaoCalendarSync(enabled: Boolean) {
        viewModelScope.launch {
            prefs.setXiaoCalendarSync(enabled)
            if (!isLinked()) {
                _settingsStatus.value = "日历同步偏好已保存，连接手环后生效"
                return@launch
            }
            val ok = if (enabled) session.syncXiaoCalendar() else session.disableXiaoCalendar()
            _settingsStatus.value = "日历同步${if (enabled) "开启" else "关闭"}（${if (ok) "已下发" else "下发失败"}）"
        }
    }

    fun syncXiaoCalendarNow() = xiaoSetting("日历同步") {
        session.syncXiaoCalendar()
    }

    /** 8 Pro 快捷回复：每行一条，上限按手环回读的 maxReplies 决定。 */
    fun setXiaoCannedMessages(raw: String) = xiaoSetting("快捷回复") {
        val replies = raw.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.take(10).toList()
        prefs.setXiaoCannedMessages(replies)
        session.applyXiaoCannedMessages(replies)
    }

    // ---- 手环设置的内部工具 ----

    /** 8 Pro 专属设置：必须先连着（值以手环为准，断开时改了也会被手环覆盖）。 */
    private fun xiaoSetting(label: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            if (!isLinked()) {
                _settingsStatus.value = "先连接手环，才能修改「$label」"
                return@launch
            }
            try {
                block()
                _settingsStatus.value = "$label 已下发到手环"
            } catch (e: Exception) {
                Log.w(TAG, "$label 下发失败", e)
                _settingsStatus.value = "$label 下发失败：${e.message}"
            }
        }
    }

    private fun isLinked(): Boolean = session.authenticated.value

    private fun dndModeOf(raw: String): BandSettings.DndMode = when (raw) {
        "scheduled" -> BandSettings.DndMode.SCHEDULED
        "automatic" -> BandSettings.DndMode.AUTOMATIC
        else -> BandSettings.DndMode.OFF
    }

    private fun nightModeOf(raw: String): BandSettings.NightMode = when (raw) {
        "scheduled" -> BandSettings.NightMode.SCHEDULED
        "sunset" -> BandSettings.NightMode.SUNSET
        else -> BandSettings.NightMode.OFF
    }

    private fun itemsOf(keys: List<String>?, defaults: List<BandSettings.Item>): List<BandSettings.Item> =
        keys?.mapNotNull { BandSettings.Item.fromKey(it) }?.takeIf { it.isNotEmpty() } ?: defaults

    /**
     * 「存偏好 → 连着就当场下发」的统一包装。
     * 没连手环不算失败 —— 偏好已落盘，下次连接 BandService 会整套推过去。
     */
    private fun applySetting(label: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            val linked = isLinked()
            try {
                block()
                _settingsStatus.value = if (linked) {
                    "$label 已下发到手环"
                } else {
                    "$label 已保存，连接手环后自动应用"
                }
            } catch (e: Exception) {
                Log.w(TAG, "$label 下发失败", e)
                _settingsStatus.value = "$label 已保存，但下发失败：${e.message}"
            }
        }
    }

    override fun onCleared() {
        // 会话是进程级的（BandSessionProvider），这里绝不能替它断开 ——
        // Activity 被回收不等于用户要断连，通知栏还指着它显示状态。
        linking?.cancel()
        super.onCleared()
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /** 返回 null 表示前置条件都满足。顺序：先看权限、再看适配器、最后看蓝牙开关。 */
    private fun preflight(): DeviceError? {
        val app = getApplication<Application>()

        if (!checkBluetoothPermission(app)) {
            return DeviceError(
                title = "缺少蓝牙权限",
                detail = "Android 12 及以上要连手环，必须有 BLUETOOTH_CONNECT 这个运行时权限。",
                hint = "点下面的按钮，在系统弹窗里允许「附近的设备」。",
                canGrantPermission = true,
            )
        }

        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null) {
            return DeviceError(
                title = "这台设备没有蓝牙适配器",
                detail = "系统报告 BLUETOOTH_SERVICE 不可用。",
                hint = "换一台手机，或检查是不是在模拟器里跑。",
            )
        }
        if (!adapter.isEnabled) {
            return DeviceError(
                title = "蓝牙没开",
                detail = "蓝牙适配器处于关闭状态，连不上手环。",
                hint = "下拉通知栏打开蓝牙，然后点重试。",
            )
        }
        return null
    }

    private fun notPairedError(): DeviceError = DeviceError(
        title = "还没配对手环",
        detail = "本地没存设备 MAC 和 AuthKey，不知道要连哪一台。",
        hint = "点下面的「去配对」填进 MAC 与 AuthKey —— 密钥可以用仓库里的 just fetch 取。",
    )

    /** 把底层报的原因翻译成给用户看的话。 */
    private fun linkError(): DeviceError {
        val reason = (connectionState.value as? ConnectionState.Failed)?.reason
            ?: "认证没有走完 —— 手环没回应，或者 AuthKey 不匹配。"
        return DeviceError(
            title = "连接手环失败",
            detail = reason,
            hint = "① 手环是不是还连在「小米运动健康」上？它同一时间只服务一个 App；" +
                "② 把手环贴近手机；③ 确认 AuthKey 确实是这个 MAC 对应的那一台。",
        )
    }

    private fun checkBluetoothPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }
}
