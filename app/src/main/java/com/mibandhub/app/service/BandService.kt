package com.mibandhub.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mibandhub.app.MainActivity
import com.mibandhub.app.R
import com.mibandhub.app.ShouhuanApp
import com.mibandhub.app.ble.ConnectionState
import com.mibandhub.app.data.BandNotification
import com.mibandhub.app.data.DeviceKind
import com.mibandhub.app.util.formatHours
import com.mibandhub.app.data.BandPrefs
import com.mibandhub.app.data.SleepNightRecord
import com.mibandhub.app.data.XiaoBuiltInWatchFaces
import com.mibandhub.app.proto.xiaomi.XiaomiQuickAppFile
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceFile
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallState
import com.mibandhub.app.link.LinkRole
import com.mibandhub.app.proto.BandSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 前台服务：一条常驻的状态通知 + START_STICKY。
 *
 * 国产 ROM 和各版本 Android 对后台进程下手都很狠 —— 应用退到后台不久就会被
 * 冻结或杀掉，手环的 GATT 长连接随之断掉。把它抬成前台服务是唯一可靠的办法。
 *
 * 这条通知本身也是手环状态的展示位：设备名 + 在线状态做标题，
 * 电量 / 今日步数 / 最近一晚睡眠拼正文，随数据流实时刷新。
 * 数据来自进程级单例（[BandSessionProvider] 的连接状态与电量/步数）和
 * 本地存储（[BandPrefs] 的睡眠历史）。
 *
 * 服务还承担两个「不用用户操心」的自动化：按偏好自动连接手环（[maybeAutoConnect]），
 * 以及打开 app 时自动拉取活动明细（[maybeAutoSync]，近 7 天，静默执行）。
 */
class BandService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs by lazy { BandPrefs(this) }
    private val session by lazy { BandSessionProvider.get(this) }

    /** 手环「查找手机」的响铃器（见 [FindPhoneAlert]）。 */
    private val findPhoneAlert by lazy { FindPhoneAlert(this) }

    /** 每分钟跳一格：驱动睡眠日期越过零点、电量定时重读这类「没有流变化」的刷新。 */
    private val tick = MutableStateFlow(0)

    /** 上次成功连上手环的时间（epoch 毫秒），断连时通知栏回显「上次连接 HH:MM」。 */
    private val lastConnectedAt = MutableStateFlow(0L)

    /** onStartCommand 会被反复调用（开屏、开机广播……），状态订阅只能挂一份。 */
    private var watching = false

    /** 自动连接进行中 / 上次尝试的时间 —— onStartCommand 反复触发时不叠流程、不刷屏。 */
    private var autoConnecting = false
    private var lastAutoConnectAt = 0L

    /** 上次自动拉取的时间 —— 打开 app 频繁进出时靠它去抖。 */
    private var lastAutoSyncAt = 0L

    /**
     * 「连上就拉」的意图标记：打开 app 时还没连上手环（自动连接在跑），
     * 先把拉取的意图记下，认证通过后由回调接着执行；拉取完成/开跑即清除。
     */
    @Volatile
    private var syncAfterAuth = false

    /** 手环提醒相关的最新配置（广播回调里不能挂起读 DataStore，这里常备一份）。 */
    @Volatile
    private var reminderConfig: ReminderConfig? = null

    /** 提醒的状态锁：低电量提醒发过一次就不再重复，回充/回升后复位。 */
    private var lowBatterySent = false
    private var fullBatterySent = false

    override fun onBind(intent: Intent?): IBinder? = null

    /** 手机电池广播：低电量 / 充满时给手环发提醒。 */
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            if (level < 0 || scale <= 0) return
            val pct = level * 100 / scale
            val cfg = reminderConfig ?: return

            if (cfg.lowBattery) {
                if (!lowBatterySent && !plugged && pct <= cfg.lowBatteryPct) {
                    lowBatterySent = true
                    sendBandReminder("手机电量低", "手机只剩 $pct% 电量，记得充电")
                } else if (lowBatterySent && (plugged || pct > cfg.lowBatteryPct + 5)) {
                    lowBatterySent = false
                }
            }

            if (cfg.fullyCharged) {
                if (!fullBatterySent && plugged && status == BatteryManager.BATTERY_STATUS_FULL) {
                    fullBatterySent = true
                    sendBandReminder("充电完成", "手机已充满电（$pct%）")
                } else if (fullBatterySent && !plugged) {
                    fullBatterySent = false
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // 通话桥：保活服务常驻，顺便把系统来电监听挂上；
        // 通知监听里也有一处 start()，两处幂等，不互相覆盖。
        CallBridge.get(this).start()

        // 手环「查找手机」：0x08 开始响铃 / 0x0f 停止。服务是常驻的，
        // 订阅放在这里即可，断线重连后新建的会话事件照样能从这条流里收到。
        scope.launch {
            session.findPhoneEvents.collect { started ->
                if (started) findPhoneAlert.start() else findPhoneAlert.stop()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // 通知栏「已找到，停止响铃」：响铃器在跑，服务必然还活着，
        // 这里只需要停掉声音，不碰常驻通知和连接。
        if (intent?.action == ACTION_STOP_FIND_PHONE) {
            findPhoneAlert.stop()
            return START_STICKY
        }
        if (intent?.action == ACTION_DEBUG_INSTALL) {
            handleDebugInstall(intent)
            return START_STICKY
        }
        // APP_OPEN 是「服务已在跑、通知别动」的轻量触发（Activity onResume 发来）：
        // 再走一遍 startAsForeground 会把常驻通知重置成占位文案，StateFlow 不变更
        // 就不重发，得干等下一个分钟 tick 才恢复。冷启动的第一次 start 不带 action，
        // 负责把前台通知立起来；onCreate 先 start、onResume 后 APP_OPEN，顺序天然安全。
        // 从系统设置授完电话权限回到 app 时，这里会把来电监听补注册上
        CallBridge.get(this).start()
        if (intent?.action != ACTION_APP_OPEN) {
            startAsForeground()
        }
        if (!watching) {
            watching = true
            watchState()
        }
        // 每次被拉起（开应用、开机）都试一把自动连接 —— 打开应用就该看到
        // 状态栏自己在刷新，而不是等用户去设备页点「连接手环」。
        maybeAutoConnect()
        // 打开应用也顺手把数据拉下来：连着就直接拉，还没连上就等这次连接完成。
        maybeAutoSync()
        return START_STICKY
    }

    override fun onDestroy() {
        // 服务都退了就别留着一个响不停的闹钟：停铃、撤通知、恢复音量
        findPhoneAlert.stop()
        runCatching { unregisterReceiver(batteryReceiver) }
        scope.cancel()
        super.onDestroy()
    }

    /**
     * 先用占位文案立刻上屏（FGS 启动有时限，不能等 DataStore），
     * 然后交给 [watchState] 在几百毫秒内替换成真实状态。
     */
    private fun startAsForeground() {
        val notification = buildNotification(
            state = session.connectionState.value,
            battery = session.battery.value,
            steps = session.steps.value,
            sleep = null,
            lastConnectedAt = lastConnectedAt.value,
        )

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // targetSdk 34+ 必须把 manifest 里声明的类型再传一次，否则直接抛异常
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: SecurityException) {
            // start() 门口已拦过 connectedDevice 权限，这里只是兜底：
            // 真被系统拒了也不能把进程带崩，老老实实退掉，等下次授权后再拉起。
            Log.w(TAG, "前台服务启动被系统拒绝（connectedDevice 权限缺失？）", e)
            stopSelf()
        }
    }

    /** 订阅状态流刷新通知；顺手做每分钟一次的电量重读。 */
    private fun watchState() {
        // 先把上次连接时间从存储读进来，断连时通知栏才能回显
        scope.launch { prefs.lastConnectedAt.firstOrNull()?.let { lastConnectedAt.value = it } }

        scope.launch {
            while (isActive) {
                delay(60_000)
                // 手环连着时重读一次电量，通知栏的数字才不会停在几小时前
                if (session.connectionState.value == ConnectionState.Authenticated) {
                    runCatching { session.refreshBattery() }
                    // 天气每半小时刷一次（内部去抖）；手环天气页不是实时刷新的，
                    // 不主动推的话过一夜就变成「连接 APP 更新天气」
                    WeatherSyncManager.refresh(this@BandService)
                }
                // 没连上就顺手再试一次自动连接 —— 手环回到范围内 / 蓝牙重开后的自愈
                maybeAutoConnect()
                tick.value += 1
            }
        }

        // 电量记录：连着的时候手环每分钟上报一次，把「变了」的点落盘 ——
        // 时间点 + 电量攒起来就能算耗电速度。断线时读到的还是上一次的值，
        // 记下来会把旧数字当成现在的，所以只认认证连接的读数。
        scope.launch {
            combine(session.battery, session.connectionState) { pct, state -> pct to state }
                .collect { (pct, state) ->
                    if (pct != null && state == ConnectionState.Authenticated) {
                        val mac = prefs.mac.firstOrNull().orEmpty()
                        runCatching { prefs.recordBattery(pct, deviceId = mac) }
                    }
                }
        }

        // 手环提醒配置 —— 收敛成一个不可变快照，广播回调直接读
        scope.launch {
            combine(
                prefs.remindOnConnect,
                prefs.remindLowBattery,
                prefs.remindLowBatteryPct,
                prefs.remindFullyCharged,
            ) { onConnect, lowBattery, lowPct, fullyCharged ->
                ReminderConfig(onConnect, lowBattery, lowPct, fullyCharged)
            }.collect { reminderConfig = it }
        }

        // 认证通过（含断线重连）后：整套下发手环设置，再按需发连接提醒。
        // 只认「假 → 真」的跳变，避免重复推送。
        var lastAuthenticated = false
        scope.launch {
            session.authenticated.collect { auth ->
                val was = lastAuthenticated
                lastAuthenticated = auth
                if (auth && !was) {
                    // 手环刚认证完还在收尾（读电量、订阅步数），缓一拍再推
                    delay(1_500)
                    pushBandSettings()
                    // 设置推完顺手把天气推了 —— 手环天气页显示「连接 APP 更新天气」
                    // 就是缺这一组数据（见 WeatherSyncManager）。异步执行，不挡下面。
                    // 重连时强制推：手环的天气预报会过期，出去走一圈回来若还按
                    // 30 分钟去抖跳过，表盘上的最高/最低温就会空着。
                    WeatherSyncManager.refresh(this@BandService, force = true)
                    // 重连后恢复表盘借槽（睡眠同步/天气同步也会各自补写）
                    SleepSlotBridgeManager.sync(this@BandService)
                    if (reminderConfig?.onConnect == true) {
                        sendBandReminder("已连接", "$BAND_APP_NAME 已连上手环")
                    }
                    // 记一次成功连接，断连后通知栏好回显「上次连接 HH:MM」
                    val now = System.currentTimeMillis()
                    lastConnectedAt.value = now
                    runCatching { prefs.recordConnectedAt(now) }
                    // 打开 app 时还没连上的场景：这次连接是替「自动拉取」连的，
                    // 认证一过就把数据拉下来。
                    if (syncAfterAuth) {
                        syncAfterAuth = false
                        startAutoSync()
                    }
                }
            }
        }

        // 六路数据嵌两层 combine：内层打包成对，外层再合并 ticker
        val connection = combine(
            session.connectionState,
            session.battery,
            session.steps,
        ) { state, battery, steps -> Triple(state, battery, steps) }
        val context = combine(
            prefs.name,
            prefs.sleepHistory,
        ) { name, sleep -> name to sleep.firstOrNull() }

        scope.launch {
            combine(connection, context, tick, lastConnectedAt) { (state, battery, steps), (_, sleep), _, last ->
                buildNotification(state, battery, steps, sleep, last)
            }.collect { notification ->
                getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
            }
        }
    }

    // ------------------------------------------------------------------
    // 自动连接
    // ------------------------------------------------------------------

    /**
     * 按偏好自动连手环。满足全部条件才动手：
     * 开了「自动连接」、配对信息齐、当前没连（也没在连）、不是用户自己断开的、
     * 心率测量没在跑（共用一条 GATT，测量优先）。
     */
    private fun maybeAutoConnect() {
        if (autoConnecting) return
        val now = System.currentTimeMillis()
        if (now - lastAutoConnectAt < AUTO_CONNECT_MIN_INTERVAL_MS) return
        val state = session.connectionState.value
        if (state is ConnectionState.Authenticated ||
            state is ConnectionState.Connected ||
            state is ConnectionState.Connecting ||
            state is ConnectionState.Discovering
        ) {
            return
        }
        if (session.userDisconnected) return
        if (HeartMeasureController.get(application).busy) return

        lastAutoConnectAt = now
        autoConnecting = true
        scope.launch {
            try {
                // 主从模式：从机不连手环蓝牙 —— 手环只由主机负责，从机的通知走局域网转发
                if (prefs.linkRole.first() == LinkRole.SLAVE) {
                    Log.d(TAG, "从机模式，跳过自动连接手环")
                    return@launch
                }
                val enabled = prefs.autoConnect.first()
                if (!enabled) return@launch
                val mac = prefs.mac.first()
                val key = prefs.authKey.first()
                if (mac.isNullOrBlank() || key.isNullOrBlank()) {
                    Log.d(TAG, "自动连接跳过：还没配对手环")
                    return@launch
                }
                Log.d(TAG, "自动连接：尝试连 $mac")
                val ok = withTimeoutOrNull(AUTO_CONNECT_TIMEOUT_MS) {
                    session.connectAndAuthenticate(mac, key)
                } ?: false
                Log.d(TAG, if (ok) "自动连接成功" else "自动连接未成功（等下一轮重试或手动连接）")
            } catch (e: Exception) {
                Log.w(TAG, "自动连接异常", e)
            } finally {
                autoConnecting = false
            }
        }
    }

    // ------------------------------------------------------------------
    // 自动拉取活动数据（打开 app 即拉，不等用户去设备页手点）
    // ------------------------------------------------------------------

    /**
     * 打开 app 时的自动拉取判断：连着就直接拉；还没连上但自动连接正在跑，
     * 记下意图等认证回调接手；两边条件都不满足（用户自己断了连接、自动连接
     * 被关掉）就什么都不做 —— 自动拉取从不替用户决定「要连手环」。
     */
    private fun maybeAutoSync() {
        if (session.connectionState.value == ConnectionState.Authenticated) {
            startAutoSync()
        } else if (autoConnecting) {
            syncAfterAuth = true
        }
    }

    /**
     * 实际发起一次自动拉取：近 [AUTO_SYNC_DAYS] 天活动明细 → 统一落库
     * （[ActivityDataImport]）。静默执行 —— 成败都只进日志，不打扰界面；
     * 拉取窗口只给 7 天（实测约 3 秒），比起十年全量更适合每次开 app 都跑。
     *
     * 让路规则：同步已在跑（手动同步或上一轮自动拉取）、心率测量进行中，
     * 都直接跳过；重复触发靠 [lastAutoSyncAt] 的最小间隔去抖。
     */
    private fun startAutoSync() {
        if (session.syncBusy) return
        if (HeartMeasureController.get(application).busy) return
        val now = System.currentTimeMillis()
        if (now - lastAutoSyncAt < AUTO_SYNC_MIN_INTERVAL_MS) return
        lastAutoSyncAt = now
        scope.launch {
            try {
                // 睡眠监测开关关掉时不做自动拉取（设备页的手动同步照常可用）。
                if (prefs.sleepMonitoring.firstOrNull() == false) {
                    Log.d(TAG, "睡眠监测已关闭，跳过自动拉取")
                    return@launch
                }
                val mac = prefs.mac.first()
                val key = prefs.authKey.first()
                if (mac.isNullOrBlank() || key.isNullOrBlank()) return@launch
                Log.d(TAG, "自动拉取：近 $AUTO_SYNC_DAYS 天活动明细")
                val result = session.syncActivity(sinceDays = AUTO_SYNC_DAYS)
                ActivityDataImport.import(this@BandService, prefs, result.nights, result.samples, deviceId = mac)
                Log.d(
                    TAG,
                    "自动拉取完成：${result.nights.size} 夜 / ${result.sampleMinutes} 分钟样本",
                )
            } catch (e: Exception) {
                Log.w(TAG, "自动拉取失败（下次打开 app 或手动同步再试）", e)
            }
        }
    }

    // ------------------------------------------------------------------
    // 手环设置整套下发 + 手环提醒
    // ------------------------------------------------------------------

    /** 手环设置快照 —— 从 DataStore 一次读全，推送过程中用同一份，免得中途改出半套。 */
    private data class BandSettingsSnapshot(
        val wearLeft: Boolean,
        val liftWake: Boolean,
        val swipeUnlock: Boolean,
        val disconnectAlert: Boolean,
        val autoHeartRate: Boolean,
        val autoHeartRateInterval: Int,
        val dndMode: String,
        val dndStart: Int,
        val dndEnd: Int,
        val nightMode: String,
        val nightStart: Int,
        val nightEnd: Int,
        val menuOrder: List<String>?,
        val shortcutOrder: List<String>?,
    )

    private data class ReminderConfig(
        val onConnect: Boolean,
        val lowBattery: Boolean,
        val lowBatteryPct: Int,
        val fullyCharged: Boolean,
    )

    /** 连接成功后把手环设置整套推过去。单项失败不中断 —— 尽量把剩下的推完。 */
    private suspend fun pushBandSettings() {
        // 小米手环 8 Pro 的设置是连接后从手环读取（XiaomiBandSession 自己发 GET），
        // 不套用华米那套「本地偏好整套覆盖」—— 否则会把官方 App 设好的值冲掉。
        if (prefs.deviceKind.firstOrNull() == DeviceKind.MI_BAND_8_PRO) {
            Log.d(TAG, "小米手环 8 Pro：设置以手环为准，跳过华米整套下发")
            return
        }
        val s = try {
            readSettingsSnapshot()
        } catch (e: Exception) {
            Log.w(TAG, "读取手环设置失败，跳过下发", e)
            return
        }
        runCatching {
            session.applyWearLocation(s.wearLeft)
            session.applyDisplayOnLiftWrist(s.liftWake)
            session.applySwipeUnlock(s.swipeUnlock)
            session.applyDisconnectAlert(s.disconnectAlert)
            // 用户要求关掉「每日步数达标」的振动；应用侧暂不开放开关，连接即关闭。
            session.applyGoalNotification(false)
            session.applyAutoHeartRate(if (s.autoHeartRate) s.autoHeartRateInterval else 0)
            session.applyDnd(dndModeOf(s.dndMode), s.dndStart, s.dndEnd)
            session.applyNightMode(nightModeOf(s.nightMode), s.nightStart, s.nightEnd)
            session.applyMenuOrder(itemsOf(s.menuOrder, BandSettings.Item.DEFAULT_MENU))
            session.applyShortcutOrder(itemsOf(s.shortcutOrder, BandSettings.Item.DEFAULT_SHORTCUTS))
        }.onFailure { Log.w(TAG, "手环设置下发中断", it) }
    }

    private suspend fun readSettingsSnapshot(): BandSettingsSnapshot {
        return BandSettingsSnapshot(
            wearLeft = prefs.wearLeft.first(),
            liftWake = prefs.liftWake.first(),
            swipeUnlock = prefs.swipeUnlock.first(),
            disconnectAlert = prefs.disconnectAlert.first(),
            autoHeartRate = prefs.autoHeartRate.first(),
            autoHeartRateInterval = prefs.autoHeartRateInterval.first(),
            dndMode = prefs.dndMode.first(),
            dndStart = prefs.dndStartMinute.first(),
            dndEnd = prefs.dndEndMinute.first(),
            nightMode = prefs.nightMode.first(),
            nightStart = prefs.nightStartMinute.first(),
            nightEnd = prefs.nightEndMinute.first(),
            menuOrder = prefs.menuOrder.firstOrNull(),
            shortcutOrder = prefs.shortcutOrder.firstOrNull(),
        )
    }

    private fun itemsOf(
        keys: List<String>?,
        defaults: List<BandSettings.Item>,
    ): List<BandSettings.Item> = keys
        ?.mapNotNull { BandSettings.Item.fromKey(it) }
        ?.takeIf { it.isNotEmpty() }
        ?: defaults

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

    /** 给手环发一条提醒（未连接时静默放弃 —— 手环不在，发了也白发）。 */
    private fun sendBandReminder(title: String, body: String) {
        if (session.connectionState.value != ConnectionState.Authenticated) {
            Log.d(TAG, "手环未连接，跳过提醒：$title")
            return
        }
        scope.launch {
            val sent = runCatching { session.sendNotification(BAND_APP_NAME, title, body) }
                .onFailure { Log.w(TAG, "手环提醒发送失败：$title", it) }
                .getOrDefault(false)
            if (sent) {
                val now = java.time.LocalTime.now()
                prefs.recordNotification(
                    BandNotification(
                        appName = BAND_APP_NAME,
                        title = title,
                        body = body,
                        timeLabel = "%02d:%02d".format(now.hour, now.minute),
                        forwarded = true,
                    ),
                )
                Log.d(TAG, "手环提醒已发送：$title")
            }
        }
    }

    private fun buildNotification(
        state: ConnectionState,
        battery: Int?,
        steps: Int?,
        sleep: SleepNightRecord?,
        lastConnectedAt: Long,
    ): Notification {
        val stateLabel = when (state) {
            // Authenticated = 认证过的长连接，才是真正「在线」
            ConnectionState.Authenticated -> "已连接"
            // 正在连：只在本次重连尝试开头的短暂窗口里显示「连接中」，
            // 之后回到「上次连接」时间 —— 别让通知栏一直挂着「连接中」（后台反复重连尤其明显）。
            ConnectionState.Connecting, ConnectionState.Discovering, ConnectionState.Connected -> {
                if (System.currentTimeMillis() - lastAutoConnectAt < CONNECTING_LABEL_WINDOW_MS) {
                    "连接中"
                } else {
                    lastConnLabel(lastConnectedAt)
                }
            }
            // 断连 / 失败：回显上次连上的时间，没连上过就显示「未连接」
            ConnectionState.Disconnected, is ConnectionState.Failed -> lastConnLabel(lastConnectedAt)
        }
        // 精简正文：「电87 睡4.5h 走6234步」。
        // 拿不到的那段直接略过（断连时电量/步数留着旧值，只有从未读过才是 null），
        // 三段全空就给个占位符，正文不至于空白。
        val summary = listOfNotNull(
            battery?.let { "电$it" },
            sleep?.let { "睡${formatHours(it.totalMinutes)}" },
            steps?.let { "走${it}步" },
        ).joinToString(" ").ifEmpty { "—" }

        return NotificationCompat.Builder(this, ShouhuanApp.CHANNEL_KEEP_ALIVE)
            .setSmallIcon(R.drawable.ic_stat_band)
            .setContentTitle("手环管家 · $stateLabel")
            .setContentText(summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .setContentIntent(openAppIntent())
            .addAction(0, "停止运行", stopIntent())
            .setOngoing(true)
            // 同 id 反复 notify 刷新内容，别每次都响一声/弹横幅
            .setOnlyAlertOnce(true)
            .build()
    }

    /** 断连状态栏文案：连上过就回显「上次连接 HH:MM」，否则「未连接」。 */
    private fun lastConnLabel(lastConnectedAt: Long): String {
        if (lastConnectedAt <= 0L) return "未连接"
        val t = LocalDateTime.ofInstant(Instant.ofEpochMilli(lastConnectedAt), ZoneId.systemDefault())
        return "上次连接 %02d:%02d".format(t.hour, t.minute)
    }

    /** 「442」→「7H12分」，通知栏精简正文用 —— 小时缩成 H，省字符。 */
    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun stopIntent(): PendingIntent = PendingIntent.getService(
        this,
        1,
        Intent(this, BandService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    // ------------------------------------------------------------------
    // adb 调试安装通道实现
    // ------------------------------------------------------------------

    /**
     * adb 发 [ACTION_DEBUG_INSTALL] 触发：连接手环（如未连）后装一个 rpk
     * （target=rpk，path 指向 app 可读的文件）或内置表盘（target=faces，
     * name 可选）。所有进展写 Logcat（tag DebugInstall），不打扰任何界面。
     */
    private fun handleDebugInstall(intent: Intent) {
        val target = intent.getStringExtra(EXTRA_DEBUG_TARGET)
        if (target.isNullOrBlank()) {
            Log.i(TAG_DEBUG, "缺 target 参数（rpk | faces）")
            return
        }
        scope.launch {
            try {
                if (!ensureConnectedForDebug()) return@launch
                when (target) {
                    "rpk" -> installRpkForDebug(intent.getStringExtra(EXTRA_DEBUG_PATH))
                    "faces" -> installFacesForDebug(intent.getStringExtra(EXTRA_DEBUG_NAME))
                    "applist" -> session.queryInstalledXiaoApps()
                    "uninstall" -> uninstallAppForDebug(intent)
                    else -> Log.i(TAG_DEBUG, "未知 target=$target")
                }
            } catch (e: Exception) {
                Log.w(TAG_DEBUG, "调试安装异常", e)
            }
        }
    }

    private suspend fun ensureConnectedForDebug(): Boolean {
        if (session.connectionState.value == ConnectionState.Authenticated) {
            Log.i(TAG_DEBUG, "手环已连接")
            return true
        }
        if (prefs.linkRole.first() == LinkRole.SLAVE) {
            Log.i(TAG_DEBUG, "从机模式不连手环，装不了")
            return false
        }
        val mac = prefs.mac.first()
        val key = prefs.authKey.first()
        if (mac.isNullOrBlank() || key.isNullOrBlank()) {
            Log.i(TAG_DEBUG, "没有配对信息，连不了")
            return false
        }
        Log.i(TAG_DEBUG, "连接手环 $mac ...")
        val ok = withTimeoutOrNull(DEBUG_CONNECT_TIMEOUT_MS) {
            session.connectAndAuthenticate(mac, key)
        } ?: false
        Log.i(TAG_DEBUG, if (ok) "手环已连接" else "连接失败")
        return ok
    }

    private suspend fun installRpkForDebug(path: String?) {
        if (path.isNullOrBlank()) {
            Log.i(TAG_DEBUG, "缺 path 参数")
            return
        }
        val bytes = runCatching { java.io.File(path).readBytes() }
            .getOrElse { Log.i(TAG_DEBUG, "读文件失败：$it"); return }
        val app = XiaomiQuickAppFile.parse(bytes).getOrNull()
        if (app == null) {
            Log.i(TAG_DEBUG, "rpk 解析失败（不是小米快应用包）")
            return
        }
        Log.i(
            TAG_DEBUG,
            "开始安装快应用「${app.appName}」（${app.packageName} v${app.versionCode}，${app.sizeBytes} 字节）",
        )
        // 用 rpk manifest 里的真实 versionCode（和 UI 安装路径一致）：早前这里写死
        // OronBox 同款 114514，每次 prepare 都宣告同一个版本号，手环桌面把首次
        // 安装提取的图标一直缓存着不刷新（应用名/版本都更新了、图标纹丝不动）。
        session.installXiaoApp(app.packageName, app.appName, app.versionCode, app.bytes)
        awaitInstallDone("快应用「${app.appName}」", session.xiaomiAppInstall)
    }

    /** 调试通道探测卸载：id / payload 字段号走 extras（没有权威参考，实测为准）。 */
    private fun uninstallAppForDebug(intent: Intent) {
        val pkg = intent.getStringExtra(EXTRA_DEBUG_PKG)
        if (pkg.isNullOrBlank()) {
            Log.i(TAG_DEBUG, "缺 pkg 参数")
            return
        }
        session.uninstallXiaoApp(pkg)
    }

    private suspend fun installFacesForDebug(name: String?) {
        val all = XiaoBuiltInWatchFaces.load(this)
        if (all.isEmpty()) {
            Log.i(TAG_DEBUG, "没有内置表盘")
            return
        }
        // adb shell 会把引号原样传进来，匹配时剥掉
        val wanted = name?.trim('\'', '"', ' ')
        val targets = if (wanted.isNullOrBlank()) all else all.filter { it.name == wanted }
        if (targets.isEmpty()) {
            Log.i(TAG_DEBUG, "找不到名为「$name」的内置表盘，现有：${all.joinToString { it.name }}")
            return
        }
        for (face in targets) {
            // 手环装完一张要消化几秒（立刻连发第二张会回 BUSY），失败也重试几次
            for (attempt in 1..3) {
                if (attempt > 1) delay(6_000)
                val payload = XiaoBuiltInWatchFaces.readPayload(this, face)
                val file = XiaomiWatchfaceFile.parse(payload, includePreview = false).getOrNull()
                if (file == null) {
                    Log.i(TAG_DEBUG, "表盘「${face.name}」解析失败（不是 5A A5 容器）")
                    break
                }
                Log.i(TAG_DEBUG, "开始安装表盘「${face.name}」（${payload.size} 字节，第 $attempt 次尝试）")
                session.installXiaoWatchface(file)
                val done = awaitInstallDone("表盘「${face.name}」", session.xiaomiWatchfaceInstall)
                if (done) {
                    delay(3_000) // 给手环留消化时间
                    break
                }
            }
        }
        Log.i(TAG_DEBUG, "表盘安装流程结束")
    }

    /** 等一条安装状态流落到 DONE/FAILED（或超时），结果写日志。返回是否成功。 */
    private suspend fun awaitInstallDone(label: String, flow: StateFlow<XiaomiWatchfaceInstallState>): Boolean {
        val start = flow.value
        val result = withTimeoutOrNull(INSTALL_TIMEOUT_MS) {
            flow.first { it !== start && (it.phase == XiaomiWatchfaceInstallPhase.DONE || it.phase == XiaomiWatchfaceInstallPhase.FAILED) }
        }
        if (result == null) {
            Log.i(TAG_DEBUG, "$label 超时（${INSTALL_TIMEOUT_MS / 1000} 秒无结果）")
            return false
        }
        Log.i(TAG_DEBUG, "$label -> ${result.phase} ${result.message}")
        return result.phase == XiaomiWatchfaceInstallPhase.DONE
    }

    companion object {
        private const val TAG = "BandService"
        private const val BAND_APP_NAME = "手环管家"

        // ------------------------------------------------------------------
        // adb 调试安装通道：免 UI，装快应用（rpk）和内置表盘全走日志汇报
        // ------------------------------------------------------------------

        const val ACTION_DEBUG_INSTALL = "com.mibandhub.app.action.DEBUG_INSTALL"
        const val EXTRA_DEBUG_TARGET = "target" // "rpk" | "faces"
        const val EXTRA_DEBUG_PATH = "path" // rpk 的绝对路径（app 可读，如 external files dir）
        const val EXTRA_DEBUG_NAME = "name" // faces 可选：只装名字匹配的那张；缺省装全部
        const val EXTRA_DEBUG_PKG = "pkg" // uninstall：要卸载的快应用包名
        private const val TAG_DEBUG = "DebugInstall"
        private const val INSTALL_TIMEOUT_MS = 90_000L
        private const val DEBUG_CONNECT_TIMEOUT_MS = 35_000L
        const val ACTION_STOP = "com.mibandhub.app.action.STOP_KEEP_ALIVE"

        /** 通知栏「已找到，停止响铃」（见 [FindPhoneAlert]）。 */
        const val ACTION_STOP_FIND_PHONE = "com.mibandhub.app.action.STOP_FIND_PHONE"

        /** 「app 在前台」的轻量触发：只跑自动连接/自动拉取的判断，不动常驻通知。 */
        const val ACTION_APP_OPEN = "com.mibandhub.app.action.APP_OPEN"
        const val NOTIFICATION_ID = 1

        /** 连接 + 认证的总兜底（底层每一步自己还有 15 秒超时）。 */
        private const val AUTO_CONNECT_TIMEOUT_MS = 35_000L

        /** 状态栏「连接中」只在每次重连尝试开头这么长（毫秒）内显示，过后回显上次连接时间。 */
        private const val CONNECTING_LABEL_WINDOW_MS = 8_000L

        /** 两次自动连接尝试的最小间隔：onStartCommand 反复触发时不至于连番轰炸。 */
        private const val AUTO_CONNECT_MIN_INTERVAL_MS = 10_000L

        /** 两次自动拉取的最小间隔：频繁进出 app 也不反复折腾手环。 */
        private const val AUTO_SYNC_MIN_INTERVAL_MS = 10 * 60_000L

        /** 自动拉取的窗口：覆盖最近的睡眠夜，实测约 3 秒传完；全量走设备页手动同步。 */
        private const val AUTO_SYNC_DAYS = 7

        /**
         * Android 14+ 的 connectedDevice 型前台服务要跑，必须先授予
         * FOREGROUND_SERVICE_CONNECTED_DEVICE 这个运行时权限（跟 BLUETOOTH_CONNECT
         * 同属「附近的设备」权限组）。没授予就 startForegroundService + startForeground，
         * 系统直接抛 SecurityException 把进程带崩 —— 开机广播、冷启动都可能先于授权触发，
         * 所以统一在这道门槛拦下来。Android 13 及以下没有这个权限，恒为 true。
         */
        fun hasConnectedDevicePermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE,
            ) == PackageManager.PERMISSION_GRANTED
        }

        /** 统一的拉起入口：Activity 开屏和开机广播都走这里。权限没齐就跳过，不硬启。 */
        fun start(context: Context) {
            if (!hasConnectedDevicePermission(context)) {
                Log.w(TAG, "跳过启动保活服务：还没授予 connectedDevice 前台服务权限")
                return
            }
            val intent = Intent(context, BandService::class.java)
            context.startForegroundService(intent)
        }

        /** app 已到前台（Activity onResume）。服务已在前台时不会重置常驻通知。 */
        fun notifyAppOpen(context: Context) {
            if (!hasConnectedDevicePermission(context)) {
                Log.w(TAG, "跳过通知保活服务：还没授予 connectedDevice 前台服务权限")
                return
            }
            val intent = Intent(context, BandService::class.java).setAction(ACTION_APP_OPEN)
            context.startForegroundService(intent)
        }
    }
}
