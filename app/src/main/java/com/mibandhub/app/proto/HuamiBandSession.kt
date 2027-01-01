package com.mibandhub.app.proto

import android.content.Context
import android.util.Log
import com.mibandhub.app.ble.BandConnection
import com.mibandhub.app.ble.ConnectionState
import com.mibandhub.app.ble.Gatt
import com.mibandhub.app.ble.Incoming
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.ZonedDateTime
import java.util.UUID

/**
 * 一次「手环会话」：连接 → 认证 → 可用。
 *
 * 这是协议层的门面，界面只跟它打交道，不直接碰 GATT。
 */
class HuamiBandSession(
    context: Context,
    private val scope: CoroutineScope,
) {

    private companion object {
        const val TAG = "BandSession"
        const val AUTH_TIMEOUT_MS = 10_000L

        /** 等元数据应答 —— 手环对这个基本是秒回。 */
        const val INIT_TIMEOUT_MS = 20_000L

        /** 等校验结果 —— 手环要算完整个文件的校验和，文件越大越慢。 */
        const val CHECKSUM_TIMEOUT_MS = 90_000L

        /**
         * 数据包之间的最小间隔：6 ms ≈ 166 包/秒。
         *
         * 这个数是实测出来的。手环的接收缓冲有限，而每秒能灌多少取决于当时协商的
         * BLE 连接间隔 —— 全速写大约 300 包/秒，会在 4000 包上下被手环打回；
         * 同一条链路按 ~170 包/秒 匀速推就能一路跑完。多花 20 秒换一次成功率，
         * 比传到 40% 崩掉重来划算。
         */
        const val PACKET_INTERVAL_NANOS = 6_000_000L

        /** 单个数据包写失败后的重试次数。 */
        const val PACKET_WRITE_ATTEMPTS = 4

        /** 重试的退避步长（第 n 次等 n × 这个值）。 */
        const val PACKET_RETRY_BASE_MS = 120L

        /** 每这么多包回调一次进度（≈3 秒一次）。 */
        const val PROGRESS_EVERY_PACKETS = 500

        // ---- 活动数据同步（syncActivity）----
        // 近 7 天 ≈ 8 万字节 ≈ 4000 包，限速推大约 25~40 秒；给足余量。
        private const val SYNC_TOTAL_TIMEOUT_MS = 300_000L

        /** 这么久没有新包就算卡死（传输途中偶尔停顿几秒是正常的，别太敏感）。 */
        private const val SYNC_IDLE_TIMEOUT_MS = 30_000L

        /** 每次等包的超时 —— 也是「停顿了多久」的计时粒度。 */
        private const val SYNC_POLL_MS = 1_000L

        /** 进度日志粒度（样本字节数）。 */
        private const val SAMPLE_LOG_EVERY_BYTES = 8_000

        /** 序号跳变时整轮作废重来的上限（含第一次），防着极端固件反复断流时无限转。 */
        private const val SYNC_MAX_ROUNDS = 3

        // ---- 来电页 ----
        /** ANS New Alert 的 Call 类别。 */
        private const val ALERT_CATEGORY_CALL = 0x03

        /** 手环设备事件：来电页按了「拒接」。 */
        private const val NOTIFY_CALL_REJECT = 0x07

        /** 手环设备事件：来电页按了「忽略 / 静音」。 */
        private const val NOTIFY_CALL_IGNORE = 0x09

        /** 手环设备事件：手机静音模式状态变化（部分固件会用来上报「静音」）。 */
        private const val NOTIFY_SILENT_MODE = 0x10

        /** 手环设备事件：进入了「查找手机」页，手机该响铃。 */
        private const val NOTIFY_FIND_PHONE_START = 0x08

        /** 手环设备事件：退出了「查找手机」页，手机该停止响铃。 */
        private const val NOTIFY_FIND_PHONE_STOP = 0x0f
    }

    private val connection = BandConnection(context)

    /** 底层 GATT 连接状态。 */
    val connectionState: StateFlow<ConnectionState> = connection.state

    /**
     * 用户主动断开的意图标记：自动重连（BandService 的保活重试）看到它就让位，
     * 不然用户点完「断开连接」一分钟又被偷偷连回去。任何一次
     * [connectAndAuthenticate] 开始时清除 —— 手动点连接等于收回这句话。
     */
    @Volatile
    var userDisconnected = false
        private set

    private val _authenticated = MutableStateFlow(false)
    val authenticated: StateFlow<Boolean> = _authenticated

    private val _heartRate = MutableStateFlow<Int?>(null)
    val heartRate: StateFlow<Int?> = _heartRate

    private val _battery = MutableStateFlow<Int?>(null)
    val battery: StateFlow<Int?> = _battery

    /**
     * 实时步数（当天累计）。认证连接后由手环主动推送（见 [enableRealtimeSteps]）；
     * 掉线后保留最后一次的值 —— 和 [battery] 一个待遇，通知栏显示「最后已知」。
     */
    private val _steps = MutableStateFlow<Int?>(null)
    val steps: StateFlow<Int?> = _steps

    private val _logs = MutableSharedFlow<String>(extraBufferCapacity = 256)
    val logs: SharedFlow<String> = _logs

    /**
     * 手环设备事件（00000010）的首字节。
     *
     * 来电页上的「拒接 / 静音」就是从这里上来的：0x07 = 拒接，0x09 = 忽略（静音）。
     * 用 SharedFlow 而不是 StateFlow —— 这是一次性动作，不能被新订阅者重放，
     * 否则刚连上就会把历史按键再执行一遍。
     */
    private val _callEvents = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    val callEvents: SharedFlow<Int> = _callEvents

    /**
     * 手环上的「查找手机」：true = 进入查找页（手机响铃），false = 退出（停止响铃）。
     *
     * 事件来自设备事件特征 00000010 的 0x08 / 0x0f（GB HuamiDeviceEvent 的
     * FIND_PHONE_START / FIND_PHONE_STOP）。同样用 SharedFlow —— 一次性动作，
     * 不能给新订阅者重放，否则连上手环就会莫名其妙响一轮。
     */
    private val _findPhoneEvents = MutableSharedFlow<Boolean>(extraBufferCapacity = 4)
    val findPhoneEvents: SharedFlow<Boolean> = _findPhoneEvents

    /**
     * 固件/表盘通道（1531）推上来的原始回复。
     *
     * 用 Channel 而不是 Flow：表盘下发是「发一条命令、等一条回复」的严格一问一答，
     * 中途没人订阅时也不能把消息丢掉（Flow 的 replay=0 就会丢）。
     */
    private val firmwareIn = Channel<ByteArray>(Channel.UNLIMITED)

    /**
     * 活动取数的互斥锁：同一时刻只跑一轮（自动拉取和设备页手动同步都可能触发，
     * 各自的 Job 去重挡不住跨层并发）。[syncBusy] 给自动拉取当让路信号。
     */
    private val syncMutex = Mutex()

    /** 活动同步是否正在进行（含排队等待）。 */
    val syncBusy: Boolean
        get() = syncMutex.isLocked

    /**
     * chunked 通道（00000020）的**整条报文**互斥锁。
     *
     * 通知、菜单顺序、天气共用这条特征，固件靠「首包 + 包序号」重组；
     * 两条报文的分块交错会互相污染（手环上表现为空通知/天气不刷新）。
     * 单包写入有连接层的 GATT 锁，但一整条报文的多个分块必须在更高一层串起来。
     */
    private val chunkedMutex = Mutex()

    private var collector: Job? = null

    /** 连接状态监听：GATT 意外断开时复位「已认证」。 */
    private var stateCollector: Job? = null

    fun log(message: String) {
        Log.d(TAG, message)
        _logs.tryEmit(message)
    }

    /**
     * 「连接 + 认证」的互斥锁。
     *
     * 三处都会发起连接（BandService 自动连接、通知触发的连接、主机侧收从机通知），
     * 各自有独立的「正在连」标志，但底层只有一条 GATT：并发发起时后一个会 close()
     * 掉前一个的 GATT 并覆盖 pendingConnect/pendingServices，前一个只能干等到
     * 15 秒超时，还把 gatt 引用搞丢 —— 实测表现为偶发几十秒的卡死。排队 + 排到
     * 时发现已经连好就直接返回，就不会互相踩。
     */
    private val connectMutex = Mutex()

    /**
     * 连接 + 认证。成功后手环即可收发指令。
     *
     * 同一时刻只跑一轮；排到时若已经连上，直接返回成功，不再重连一次。
     */
    suspend fun connectAndAuthenticate(mac: String, authKey: String): Boolean = connectMutex.withLock {
        // 排到我们时前面那轮可能已经连好了 —— 再连一遍就是白等几秒。
        if (connectionState.value == ConnectionState.Authenticated) {
            log("已经连上了，跳过重复连接")
            return@withLock true
        }
        userDisconnected = false
        log("正在连接 $mac …")
        if (!connection.connect(mac)) {
            val state = connectionState.value
            log("连接失败：${(state as? ConnectionState.Failed)?.reason ?: state}")
            return@withLock false
        }
        log("服务发现完成，共 ${if (connection.hasCharacteristic(Gatt.CHAR_AUTH)) "能" else "不能"}找到认证特征")

        // 先订阅事件流，再发指令 —— 否则早期上报会丢
        startCollector()

        if (!authenticate(Auth.parseKey(authKey))) {
            return@withLock false
        }

        _authenticated.value = true
        // 「已认证」这一档之前没人置位，导致通知路径每条都重连手环（每条约 5 秒）。
        connection.markAuthenticated()
        watchConnectionState()
        connection.enableNotify(Gatt.CHAR_HR_MEASUREMENT)
        refreshBattery()
        enableRealtimeSteps()
        enableDeviceEvents()
        return@withLock true
    }

    /**
     * 盯住底层连接状态：GATT 意外断开时把「已认证」复位。
     *
     * 不复位的话标志会一直停在 true，让人以为还连着 —— 通知就会对着一条死链路
     * 空写一遍（写失败也只是白等一个写超时）。
     */
    private fun watchConnectionState() {
        stateCollector?.cancel()
        stateCollector = scope.launch {
            connection.state.collect { st ->
                if (st is ConnectionState.Disconnected || st is ConnectionState.Failed) {
                    _authenticated.value = false
                }
            }
        }
    }

    /**
     * 两步认证（字节序列与 Gadgetbridge 的 `InitOperation` 一致）：请求随机数 → 回加密结果。
     * 每一步都只认「针对上一步的回复」，避免手环连发多条时把消息错配。
     *
     * 曾经试过在它前面补一步「先交密钥」（对齐抓到的官方 App 流程），但那救不回
     * `authFlags=0x08` —— 这台手环拒的是 authFlags 本身，不是缺了哪一步。
     * 完整实测矩阵见 [Auth] 的类注释。
     */
    private suspend fun authenticate(key: ByteArray): Boolean {
        if (!connection.enableNotify(Gatt.CHAR_AUTH)) {
            log("订阅认证特征失败")
            return false
        }

        // 认证是一来一回的字节对话。手环可能在 GATT 写回调返回之前就把应答
        // 推上来；如果等写完再订阅 incoming，这条消息会从 replay=0 的
        // SharedFlow 里错过 —— 真机表现就是拿到随机数、回了密文，然后超时。
        // 所以先用 UNDISPATCHED 起一个收集器把认证消息排进独立 Channel，
        // 再开始发请求。
        val authMessages = Channel<ByteArray>(Channel.UNLIMITED)
        val authCollector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connection.incoming
                .filter { it.characteristic == Gatt.CHAR_AUTH }
                .collect { authMessages.send(it.value) }
        }

        try {
            val request = Auth.requestAuthNumberPacket()
            log("① 请求随机数：${request.joinToString(" ") { "%02x".format(it) }}")
            if (!connection.write(Gatt.CHAR_AUTH, request)) {
                log("写入认证请求失败")
                return false
            }

            repeat(6) {
                val incoming = withTimeoutOrNull(AUTH_TIMEOUT_MS) { authMessages.receive() }
                if (incoming == null) {
                    log("认证超时（手环没有回应）")
                    return false
                }

                when (val event = Auth.classify(incoming)) {
                    is AuthEvent.Challenge -> {
                        val packet = Auth.encryptedPacket(event.value, key)
                        log(
                            "② 回加密结果：密文 " +
                                packet.drop(2).joinToString(" ") { "%02x".format(it) },
                        )
                        connection.write(Gatt.CHAR_AUTH, packet)
                    }

                    AuthEvent.Authenticated -> {
                        log("认证通过")
                        return true
                    }

                    // 正常流程不会走到这里（我们不先交密钥）。真收到了说明手环在就
                    // authFlags 提意见，按被拒处理更安全。
                    AuthEvent.KeyAccepted -> log("收到密钥应答，但当前流程不该出现这一步")

                    AuthEvent.KeyRejected -> {
                        log(
                            "认证被拒（手环回 " +
                                incoming.joinToString(" ") { "%02x".format(it) } + "）",
                        )
                        return false
                    }

                    AuthEvent.Failed -> {
                        log(
                            "认证失败（手环回 " +
                                incoming.joinToString(" ") { "%02x".format(it) } + "）",
                        )
                        return false
                    }

                    AuthEvent.Unknown -> {
                        log("收到未识别的认证消息，跳过")
                    }
                }
            }

            log("认证轮次用尽，未通过")
            return false
        } finally {
            authCollector.cancel()
            authMessages.close()
        }
    }

    /** 订阅手环主动上报的数据。 */
    private fun startCollector() {
        collector?.cancel()
        collector = scope.launch {
            connection.incoming.collect { msg ->
                when (msg.characteristic) {
                    Gatt.CHAR_HR_MEASUREMENT -> {
                        HeartRateParser.parse(msg.value)?.let { _heartRate.value = it }
                    }

                    Gatt.CHAR_BATTERY_INFO -> {
                        parseBattery(msg.value)?.let { _battery.value = it }
                    }

                    Gatt.CHAR_REALTIME_STEPS_HUAMI, Gatt.CHAR_REALTIME_STEPS -> {
                        parseSteps(msg.value)?.let { _steps.value = it }
                    }

                    // 认证是一来一回的字节对话，被拒时没原文根本分不清
                    // 是「key 不对」还是「解析错位」。
                    Gatt.CHAR_AUTH -> log(
                        "认证上报 <- " + msg.value.joinToString(" ") { "%02x".format(it) },
                    )

                    // 手环按键/状态事件。来电页的「拒接（0x07）/ 静音（0x09）」、
                    // 「查找手机」的开始（0x08）/ 结束（0x0f）都从这里来；
                    // 其他事件目前只打日志，保留原始字节便于排查。
                    Gatt.CHAR_DEVICE_EVENT -> {
                        val event = msg.value.firstOrNull()?.toInt()?.and(0xff)
                        if (event != null) {
                            when (event) {
                                NOTIFY_CALL_REJECT, NOTIFY_CALL_IGNORE, NOTIFY_SILENT_MODE ->
                                    _callEvents.tryEmit(event)

                                NOTIFY_FIND_PHONE_START -> {
                                    _findPhoneEvents.tryEmit(true)
                                    // 回执要写 BLE，别卡住这条 collect：否则回执等写入
                                    // 回调的十几秒里，后面的来电/查找事件全被堵住。
                                    scope.launch { acknowledgeFindPhone() }
                                }

                                NOTIFY_FIND_PHONE_STOP -> _findPhoneEvents.tryEmit(false)
                            }
                            log(
                                "设备事件 <- " +
                                    msg.value.joinToString(" ") { "%02x".format(it) },
                            )
                        }
                    }

                    // 表盘下发期间手环的应答 —— 逐条排队，等 [installWatchFace] 来取。
                    WatchFace.CHAR_CONTROL -> firmwareIn.trySend(msg.value)
                }
            }
        }
    }

    /** 开始实时心率（连续测量）。 */
    suspend fun startRealtimeHeartRate(): Boolean {
        if (!connection.enableNotify(Gatt.CHAR_HR_MEASUREMENT)) {
            log("订阅心率特征失败")
            return false
        }
        Commands.HR_START_REALTIME_SEQUENCE.forEach {
            connection.write(Gatt.CHAR_HR_CONTROL_POINT, it)
        }
        log("已开始实时心率")
        return true
    }

    /** 停止实时心率。 */
    suspend fun stopRealtimeHeartRate(): Boolean {
        val ok = connection.write(Gatt.CHAR_HR_CONTROL_POINT, Commands.HR_STOP_CONTINUOUS)
        log(if (ok) "已停止实时心率" else "停止心率失败")
        return ok
    }

    /** 单次测量（省电，测完自动停）。 */
    suspend fun measureOnce(): Boolean {
        if (!connection.enableNotify(Gatt.CHAR_HR_MEASUREMENT)) {
            log("订阅心率特征失败")
            return false
        }
        Commands.HR_MEASURE_ONCE_SEQUENCE.forEach {
            connection.write(Gatt.CHAR_HR_CONTROL_POINT, it)
        }
        log("已触发单次测量")
        return true
    }

    /**
     * 抹掉上一次的读数。
     *
     * 每次开始测量前必须调用：`heartRate` 是 StateFlow，上一轮的值会一直留在里面，
     * 不清理的话界面会把旧读数当成新结果，或者等待逻辑立刻就"满足条件"返回。
     */
    fun clearHeartRate() {
        _heartRate.value = null
    }

    // ------------------------------------------------------------------
    // 文字通知下发（MB3/4/5 走 chunked 通道，编码细节见 [Notify]）
    // ------------------------------------------------------------------

    /**
     * 往手环发一条文字通知。要求会话已认证（没有就先走 connectAndAuthenticate）。
     *
     * 每个分块的写入结果都打日志 —— 通知链路的字节序列是照 Gadgetbridge 抄的，
     * 还没在我们自己的真机流程里验证过，出了问题原始日志是唯一的排查起点。
     *
     * @return 全部分块写入成功为 true；任一分块失败立即中止（手环不会显示半条）。
     */
    suspend fun sendNotification(
        appName: String,
        title: String,
        body: String,
        alertCategory: Int = Notify.ALERT_CATEGORY_CUSTOM_HUAMI,
    ): Boolean {
        if (!_authenticated.value) {
            log("发送通知失败：会话未认证")
            return false
        }
        if (!connection.hasCharacteristic(Gatt.CHAR_CHUNKED)) {
            log("发送通知失败：手环没有 chunked 通道（00000020）")
            return false
        }
        val payload = Notify.buildPacket(appName, title, body, alertCategory = alertCategory)
        val chunks = Notify.chunk(payload)
        log(
            "发送通知 -> $appName / $title，类别 0x%02x，payload %d 字节分 %d 包"
                .format(alertCategory, payload.size, chunks.size),
        )
        return chunkedMutex.withLock {
            for ((index, chunk) in chunks.withIndex()) {
                // 包与包之间垫一小口气：长通知十几包背靠背写，固件的 chunked
                // 重组缓冲跟不上会整条丢，手环只弹一张空卡
                if (index > 0) delay(30)
                if (!connection.write(Gatt.CHAR_CHUNKED, chunk)) {
                    log("通知第 ${index + 1}/${chunks.size} 包写入失败，中止")
                    return@withLock false
                }
            }
            log("通知发送完成（${chunks.size} 包全部写入）")
            true
        }
    }

    // ------------------------------------------------------------------
    // 天气下发（chunked 通道，子类型 1，字节布局见 [Weather]）
    // ------------------------------------------------------------------

    /**
     * 把一份天气推给手环：当前天气 / 空气质量 / 预报 / 城市四条报文。
     *
     * 手环天气页显示「连接 APP 更新天气」就是因为它从没收到过这组数据；
     * 四条缺一不可（没有城市时天气页标题是空的，没有预报就只显示当天）。
     * 与通知共用 chunked 通道，写入串行队列保证不会和别的消息交错。
     *
     * @return 四条报文的全部分块都写入成功为 true
     */
    suspend fun pushWeather(spec: Weather.Spec): Boolean {
        if (!_authenticated.value) {
            log("天气下发失败：会话未认证")
            return false
        }
        if (!connection.hasCharacteristic(Gatt.CHAR_CHUNKED)) {
            log("天气下发失败：手环没有 chunked 通道（00000020）")
            return false
        }
        val packets = Weather.packets(spec)
        log(
            "天气下发 -> ${spec.location} ${spec.currentTemp}°C ${spec.conditionText}，" +
                "共 ${packets.size} 条报文",
        )
        return chunkedMutex.withLock {
            for ((label, payload) in packets) {
                val chunks = Notify.chunk(payload, type = Weather.CHUNKED_TYPE_WEATHER)
                log("  $label：${payload.size} 字节分 ${chunks.size} 包")
                for ((index, chunk) in chunks.withIndex()) {
                    // 和通知一样，包与包之间留一点时间给固件重组缓冲
                    if (index > 0) delay(30)
                    if (!connection.write(Gatt.CHAR_CHUNKED, chunk)) {
                        log("天气下发失败：$label 第 ${index + 1}/${chunks.size} 包写入失败")
                        return@withLock false
                    }
                }
                // 两条报文之间也停一拍，避免天气页只处理到一半
                delay(60)
            }
            log("天气下发完成（4 条报文全部写入）")
            true
        }
    }

    /**
     * 把昨睡 / 今起写进手环的日出、日落两个低频时间槽，供自定义表盘借槽动态显示：
     * 今起 → `Time.SunriseTimeNumber`，昨睡 → `Time.SunsetTimeNumber`。
     * 两者在同一个日出/日落报文里，一次 chunked 写入即可。
     *
     * 旧版本把「今起」写进闹钟槽 9；真机上表盘的 Alarm 块不渲染，而且会让手环
     * 每天在起床时间振动。现在顺手写一条 disabled 闹钟报文把那个假闹钟关掉。
     *
     * 与天气、通知共用 chunkedMutex 串行，避免和天气下发交错。
     *
     * @param bedMinutes 昨睡时刻（当天 0..1439 分钟）
     * @param wakeMinutes 今起时刻（当天 0..1439 分钟）
     */
    suspend fun pushSleepSlots(
        bedMinutes: Int,
        wakeMinutes: Int,
        timezoneOffsetQuarterHours: Int,
    ): Boolean {
        if (!_authenticated.value) {
            log("睡眠借槽下发失败：会话未认证")
            return false
        }
        if (!connection.hasCharacteristic(Gatt.CHAR_CONFIGURATION) ||
            !connection.hasCharacteristic(Gatt.CHAR_CHUNKED)
        ) {
            log("睡眠借槽下发失败：缺少配置特征（00000003）或 chunked 通道（00000020）")
            return false
        }
        val bed = bedMinutes.coerceIn(0, 1439)
        val wake = wakeMinutes.coerceIn(0, 1439)
        val sun = SleepSlotBridge.sunriseSunsetPacket(
            timestampSeconds = (System.currentTimeMillis() / 1000L).toInt(),
            timezoneOffsetQuarterHours = timezoneOffsetQuarterHours,
            sunriseHour = wake / 60,
            sunriseMinute = wake % 60,
            sunsetHour = bed / 60,
            sunsetMinute = bed % 60,
        )
        return chunkedMutex.withLock {
            // 关掉旧版借的闹钟槽 9（disabled），否则手环每天在起床时间振动。
            val disableOldAlarm = SleepSlotBridge.alarmPacket(
                SleepSlotBridge.ALARM_SLOT, 0, 0, enabled = false,
            )
            if (!connection.write(Gatt.CHAR_CONFIGURATION, disableOldAlarm)) {
                log("睡眠借槽下发失败：关闭旧闹钟槽 ${SleepSlotBridge.ALARM_SLOT} 失败")
                return@withLock false
            }
            delay(60)
            val chunks = Notify.chunk(sun, type = Weather.CHUNKED_TYPE_WEATHER)
            for ((index, chunk) in chunks.withIndex()) {
                if (index > 0) delay(30)
                if (!connection.write(Gatt.CHAR_CHUNKED, chunk)) {
                    log("睡眠借槽下发失败：日出日落字段第 ${index + 1}/${chunks.size} 包写入失败")
                    return@withLock false
                }
            }
            log(
                "睡眠借槽下发完成：昨睡 %02d:%02d → 日落槽 / 今起 %02d:%02d → 日出槽".format(
                    bed / 60, bed % 60, wake / 60, wake % 60,
                ),
            )
            true
        }
    }

    // ------------------------------------------------------------------
    // 设备事件：来电页 + 查找手机
    // ------------------------------------------------------------------

    /**
     * 订阅手环设备事件（00000010）—— 来电页上的「拒接 / 静音」、
     * 手环上的「查找手机」都从这里上来。
     * 这条特征缺失时不影响普通通知，只是手环上的按键控制/查找手机不可用。
     */
    private suspend fun enableDeviceEvents() {
        if (!connection.hasCharacteristic(Gatt.CHAR_DEVICE_EVENT)) {
            log("没有设备事件特征（00000010），来电按键与查找手机不可用")
            return
        }
        if (!connection.enableNotify(Gatt.CHAR_DEVICE_EVENT)) {
            log("订阅设备事件失败，来电按键与查找手机不可用")
        }
    }

    /**
     * 「查找手机」回执：手环上报 0x08 后必须回写配置特征 06 14 00 00
     * （字节来源见 [BandSettings.findPhoneAckCommand]），手环才会显示
     * 「手机响铃中」而不是一直停在「正在连接手机」。
     */
    private suspend fun acknowledgeFindPhone() {
        if (!connection.hasCharacteristic(Gatt.CHAR_CONFIGURATION)) {
            log("查找手机回执失败：没有配置特征（00000003）")
            return
        }
        val ok = connection.write(
            Gatt.CHAR_CONFIGURATION,
            BandSettings.findPhoneAckCommand(),
        )
        log(if (ok) "已回执查找手机" else "查找手机回执写入失败")
    }

    /**
     * 让手环显示来电页（来电人 + 拒接/静音按钮）。
     *
     * 优先走标准 ANS 的 New Alert（2a46）：`[Call 类别, 1, 来电人名字]`。
     * Gadgetbridge 对 Mi Band 4/5 的来电就是这么发的。部分固件没有 ANS 服务，
     * 这时退回 MB3 的 chunked 来电包 `[0x03, 0x01, 名字, 0, 0, 0]`。
     */
    suspend fun sendIncomingCall(caller: String): Boolean {
        if (!_authenticated.value) {
            log("来电页下发失败：会话未认证")
            return false
        }
        val name = caller.trim().ifBlank { "来电" }
        val nameBytes = Notify.truncateUtf8(name, 60).toByteArray(Charsets.UTF_8)

        if (connection.hasCharacteristic(Gatt.CHAR_NEW_ALERT)) {
            val payload = byteArrayOf(ALERT_CATEGORY_CALL.toByte(), 0x01) + nameBytes
            if (connection.write(Gatt.CHAR_NEW_ALERT, payload)) {
                log("来电页已下发 -> $name（ANS）")
                return true
            }
            log("ANS 写入失败，改用 chunked 兜底")
        }

        if (!connection.hasCharacteristic(Gatt.CHAR_CHUNKED)) {
            log("来电页下发失败：没有 ANS 也没有 chunked 通道")
            return false
        }
        val payload = byteArrayOf(ALERT_CATEGORY_CALL.toByte(), 0x01) + nameBytes +
            byteArrayOf(0x00, 0x00, 0x00)
        val chunks = Notify.chunk(payload)
        for ((index, chunk) in chunks.withIndex()) {
            if (index > 0) delay(30)
            if (!connection.write(Gatt.CHAR_CHUNKED, chunk)) {
                log("来电页第 ${index + 1}/${chunks.size} 包写入失败，中止")
                return false
            }
        }
        log("来电页已下发 -> $name（chunked 兜底）")
        return true
    }

    /** 结束手环上的来电页（通话接通/挂断/被拒后调用）。 */
    suspend fun stopIncomingCall() {
        if (!_authenticated.value) return
        if (connection.hasCharacteristic(Gatt.CHAR_NEW_ALERT)) {
            if (connection.write(Gatt.CHAR_NEW_ALERT, byteArrayOf(ALERT_CATEGORY_CALL.toByte(), 0x00))) {
                log("来电页已结束（ANS）")
            } else {
                log("结束来电页失败（ANS 写入被拒）")
            }
            return
        }
        if (connection.hasCharacteristic(Gatt.CHAR_CHUNKED)) {
            Notify.chunk(byteArrayOf(ALERT_CATEGORY_CALL.toByte(), 0x00)).forEach {
                connection.write(Gatt.CHAR_CHUNKED, it)
            }
            log("来电页已结束（chunked 兜底）")
        }
    }

    /** 读一次电量。 */
    suspend fun refreshBattery() {
        if (!connection.hasCharacteristic(Gatt.CHAR_BATTERY_INFO)) return
        val raw = connection.read(Gatt.CHAR_BATTERY_INFO) ?: return
        parseBattery(raw)?.let { _battery.value = it }
    }

    // ------------------------------------------------------------------
    // 手环本机设置（字节构造见 [BandSettings]）
    //
    // 这些设置写完即生效、手环自己持久化，但没有读取接口 —— 手环上现在是
    // 什么状态只有手环知道。所以应用侧存一份偏好，连接成功后整套下发
    // （见 BandService），用户当场改的当场也推一条。
    // ------------------------------------------------------------------

    private suspend fun requireAuthenticated() {
        check(_authenticated.value) { "会话未认证，先连接手环" }
    }

    /** 写配置特征（00000003）—— 开关类设置都走这里。 */
    private suspend fun writeConfiguration(data: ByteArray): Boolean {
        requireAuthenticated()
        if (!connection.hasCharacteristic(Gatt.CHAR_CONFIGURATION)) {
            log("设置下发失败：没有配置特征（00000003）")
            return false
        }
        val ok = connection.write(Gatt.CHAR_CONFIGURATION, data)
        log("设置 ${BandSettings.hex(data)} -> ${if (ok) "已下发" else "下发失败"}")
        return ok
    }

    /** 菜单/快捷方式顺序：payload 常超过单包上限，走 chunked 通道（类型号 2）。 */
    private suspend fun applyDisplayItems(items: List<BandSettings.Item>, shortcuts: Boolean): Boolean {
        requireAuthenticated()
        if (!connection.hasCharacteristic(Gatt.CHAR_CHUNKED)) {
            log("设置下发失败：没有 chunked 通道（00000020）")
            return false
        }
        val data = BandSettings.displayItemsCommand(items, shortcuts)
        val chunks = Notify.chunk(data, type = BandSettings.CHUNKED_TYPE_DISPLAY_ITEMS)
        log(
            "${if (shortcuts) "快捷方式" else "菜单"}顺序下发：${items.size} 项，" +
                "payload ${data.size} 字节分 ${chunks.size} 包",
        )
        return chunkedMutex.withLock {
            for ((index, chunk) in chunks.withIndex()) {
                if (!connection.write(Gatt.CHAR_CHUNKED, chunk)) {
                    log("设置第 ${index + 1}/${chunks.size} 包写入失败，中止")
                    return@withLock false
                }
            }
            true
        }
    }

    /** 手环上划菜单的显示顺序。 */
    suspend fun applyMenuOrder(items: List<BandSettings.Item>): Boolean =
        applyDisplayItems(items, shortcuts = false)

    /** 表盘左右滑的快捷方式。 */
    suspend fun applyShortcutOrder(items: List<BandSettings.Item>): Boolean =
        applyDisplayItems(items, shortcuts = true)

    /**
     * 佩戴手。GB 写之前先在用户设置特征（00000008）上开一次 notify ——
     * 手环会在这条特征上回执，照做但收完就关掉。
     */
    suspend fun applyWearLocation(left: Boolean): Boolean {
        requireAuthenticated()
        if (!connection.hasCharacteristic(Gatt.CHAR_USER_SETTINGS)) {
            log("设置下发失败：没有用户设置特征（00000008）")
            return false
        }
        connection.enableNotify(Gatt.CHAR_USER_SETTINGS)
        val ok = connection.write(Gatt.CHAR_USER_SETTINGS, BandSettings.wearLocationCommand(left))
        connection.enableNotify(Gatt.CHAR_USER_SETTINGS, enable = false)
        log("佩戴手（${if (left) "左" else "右"}）-> ${if (ok) "已下发" else "下发失败"}")
        return ok
    }

    /** 抬腕亮屏。 */
    suspend fun applyDisplayOnLiftWrist(enabled: Boolean): Boolean =
        writeConfiguration(BandSettings.displayOnLiftWristCommand(enabled))

    /** 滑动解锁（锁屏后需上滑解锁）。 */
    suspend fun applySwipeUnlock(enabled: Boolean): Boolean =
        writeConfiguration(BandSettings.swipeUnlockCommand(enabled))

    /** 断开提醒：手环与手机断开蓝牙时手环自己振动。 */
    suspend fun applyDisconnectAlert(enabled: Boolean): Boolean =
        writeConfiguration(BandSettings.disconnectAlertCommand(enabled))

    /** 达标提醒：每日步数到达目标时手环振动（GB setGoalNotification）。 */
    suspend fun applyGoalNotification(enabled: Boolean): Boolean =
        writeConfiguration(BandSettings.goalNotificationCommand(enabled))

    /** 勿扰模式。 */
    suspend fun applyDnd(
        mode: BandSettings.DndMode,
        startMinute: Int,
        endMinute: Int,
    ): Boolean = writeConfiguration(BandSettings.dndCommand(mode, startMinute, endMinute))

    /** 夜间模式。 */
    suspend fun applyNightMode(
        mode: BandSettings.NightMode,
        startMinute: Int,
        endMinute: Int,
    ): Boolean = writeConfiguration(BandSettings.nightModeCommand(mode, startMinute, endMinute))

    /**
     * 全天自动心率检测（官方「检测模式」里的自动心率检测档）。
     *
     * 这条**不走配置特征**，而是写心率控制点（0x2A39）—— 和单次/连续测量同一条特征，
     * 所以带 notify 开关的仪式照 GB `setHeartrateMeasurementInterval` 抄：
     * 写之前先在该特征上开 notify（收手环回执），写完关掉。
     *
     * [minutes] 就是官方「检测频率」那几档（1/5/10/30 分钟）；**0 表示关闭**，
     * 手环不再全天定时探测心率。
     */
    suspend fun applyAutoHeartRate(minutes: Int): Boolean {
        requireAuthenticated()
        if (!connection.hasCharacteristic(Gatt.CHAR_HR_CONTROL_POINT)) {
            log("设置下发失败：没有心率控制点（0x2A39）")
            return false
        }
        val data = Commands.periodicHeartRateInterval(minutes)
        connection.enableNotify(Gatt.CHAR_HR_CONTROL_POINT)
        val ok = connection.write(Gatt.CHAR_HR_CONTROL_POINT, data)
        connection.enableNotify(Gatt.CHAR_HR_CONTROL_POINT, enable = false)
        log(
            "自动心率检测（${if (minutes > 0) "$minutes 分钟一次" else "关闭"}）" +
                "设置 ${BandSettings.hex(data)} -> ${if (ok) "已下发" else "下发失败"}",
        )
        return ok
    }

    // ------------------------------------------------------------------
    // 活动数据同步（含睡眠）—— 字节层见 ActivitySync
    // ------------------------------------------------------------------

    /**
     * 从手环拉 [sinceDays] 天的活动明细并归并成睡眠夜。
     *
     * 字节序列照 Gadgetbridge 的 AbstractFetchOperation 抄的，但**砍掉了最后一步**：
     *
     * ```
     * ① 00000004 写 [0x01,0x01,时间8字节]     → 元数据应答 [0x10,0x01,状态,采样数,起点]
     * ② 00000004 写 [0x02]                    → 00000005 开始推样本（序号+8字节/分钟）
     * ③ 00000004 收 [0x10,0x02,0x01]（数据齐） → 解析 + 归并成夜
     * ④ 00000004 写 [0x03] ack                → GB 发这步让手环删数据 —— 我们不发
     * ```
     *
     * 不 ack 是有意为之（2026-09-13，用户明确要求）：同步后的数据**留在手环上**，
     * 下次拉取会把同一窗口重复推一遍。入库端是幂等的 —— 睡眠夜按醒来日期取
     * 分钟数多的那条（[com.mibandhub.app.data.BandPrefs.replaceSleepNight]），
     * 心率分钟样本按时刻去重（[com.mibandhub.app.data.BandPrefs.replaceHeartRateSamples]），
     * 重复推送没有副作用。代价是窗口给得越远重复传输越多，调用方自己权衡窗口大小。
     *
     * 收包的两条硬规矩（都是丢过数据才懂的）：
     *   - 样本只从 [BandConnection.activityQueue] 这条无丢失队列取，且用
     *     tryReceive + delay 轮询，不要挂在 receive/first 上等 —— 挂起被取消的瞬间
     *     可能吞掉一条刚送达的消息，又是序号跳变；每次重新订阅 first 的间隙也一样。
     *   - 实测 7 天 ≈ 286 包 ≈ 3 秒（MTU 244），超时常量按最坏情况给宽，别收紧。
     *
     * 序号跳变时整轮作废重来（最多 [SYNC_MAX_ROUNDS] 次）—— 手环没收到 ack，
     * 数据一直留着，重发 ① 就能从头再要一遍。
     *
     * 并发：同一时刻只允许一轮取数（自动拉取和手动同步共用这条互斥锁，
     * 后到的排队等），两层各查各的 busy 标记挡不住交叉触发。
     */
    suspend fun syncActivity(
        sinceDays: Int = 7,
        onProgress: (ActivitySyncProgress) -> Unit = {},
    ): ActivitySyncResult = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            check(_authenticated.value) { "会话未认证，先连接手环" }
            val hasFetch = connection.hasCharacteristic(Gatt.CHAR_ACTIVITY_FETCH)
            val hasData = connection.hasCharacteristic(Gatt.CHAR_ACTIVITY_SAMPLES)
            if (!hasFetch || !hasData) {
                throw IOException("手环没有活动数据特征（00000004=$hasFetch，00000005=$hasData）")
            }
            if (!connection.enableNotify(Gatt.CHAR_ACTIVITY_FETCH)) {
                throw IOException("订阅活动元数据通道（00000004）失败")
            }

            val since = ZonedDateTime.now().minusDays(sinceDays.toLong())
            val sampleQueue = connection.activityQueue()
            var lastJump: SampleCounterJump? = null
            repeat(SYNC_MAX_ROUNDS) { attempt ->
                try {
                    return@withContext fetchActivityBlocks(since, sampleQueue, onProgress)
                } catch (e: SampleCounterJump) {
                    lastJump = e
                    if (attempt < SYNC_MAX_ROUNDS - 1) {
                        log("⚠ ${e.message} —— 整轮作废，自动重试（${attempt + 1}/${SYNC_MAX_ROUNDS - 1}）")
                    }
                }
            }
            throw (lastJump ?: IllegalStateException("取数循环退出但没有任何结果，不应发生"))
        }
    }

    /**
     * 把 [since] 之后的数据**重复抓完**：手环一次应答只给一段时间（实测约 3~8 天）的
     * 样本，超出就要求从上一次的末尾重新发 [startRequest]。这里顺着块尾一路要下去，
     * 直到手环说「没有更多数据」，或追上当前时刻 —— 对应 Gadgetbridge 的
     * AbstractRepeatingFetchOperation。
     *
     * 每块 [fetchActivityRound] 只负责取满一块并抽走队列；本函数负责拼装累计样本，
     * 最后**一次**按全量样本归并成夜 —— 跨块边界的一觉不会被切成两半丢掉。
     */
    private suspend fun fetchActivityBlocks(
        since: ZonedDateTime,
        sampleQueue: Channel<Incoming>,
        onProgress: (ActivitySyncProgress) -> Unit,
    ): ActivitySyncResult {
        val allSamples = ArrayList<MinuteSample>()
        var blockSince = since
        while (true) {
            val r = fetchActivityRound(blockSince, sampleQueue, onProgress)
            if (r.samples.isEmpty()) break           // 手环说这个时刻之后没有新数据，收工
            allSamples.addAll(r.samples)
            val last = r.samples.maxOf { it.time }
            blockSince = last.atZone(java.time.ZoneId.systemDefault()).plusMinutes(1)
            if (!blockSince.isBefore(ZonedDateTime.now())) break   // 已经追上当前时刻
        }
        val allNights = ActivitySync.nightsFromSamples(allSamples)
        log("重复抓取完成：累计 ${allSamples.size} 分钟样本（自 ${allSamples.minOf { it.time }} 起），归并出 ${allNights.size} 夜")
        return ActivitySyncResult(
            sampleMinutes = allSamples.size,
            since = since,
            nights = allNights,
            samples = allSamples,
        )
    }

    /**
     * 一轮完整的取数（①→⑦）。样本序号断了就抛 [SampleCounterJump]，
     * 重试与否由 [syncActivity] 决定 —— 这里只管把这一轮跑干净。
     */
    private suspend fun fetchActivityRound(
        since: ZonedDateTime,
        sampleQueue: Channel<Incoming>,
        onProgress: (ActivitySyncProgress) -> Unit,
    ): ActivitySyncResult {
        // 每轮都先排空 —— 重试时上一轮的包还压在队列里，收到就会立刻又跳变
        while (sampleQueue.tryReceive().isSuccess) { /* discard */ }

        val request = ActivitySync.startRequest(since)
        log("① 取数请求 -> ${hexOf(request)}")
        if (!connection.write(Gatt.CHAR_ACTIVITY_FETCH, request)) {
            throw IOException("写取数请求失败（00000004 拒绝写入）")
        }

        var startInfo: FetchStartInfo? = null
        val buffer = ByteArrayOutputStream(128 * 1024)
        var lastCounter = -1
        var lastLoggedBytes = 0

        suspend fun processSamples(): ActivitySyncResult {
            val info = startInfo ?: throw IOException("没有起始应答就想处理数据？不可能走到这")
            val bytes = buffer.toByteArray()
            if (bytes.size % ActivitySync.SAMPLE_SIZE != 0) {
                log("⚠ 样本字节数不是 8 的倍数（${bytes.size}），丢弃尾巴继续")
            }
            val samples = ActivitySync.parseSamples(bytes, info.start)
            val nights = ActivitySync.nightsFromSamples(samples)
            log("⑤ 样本解析：${samples.size} 分钟（${info.start} 起），归并出 ${nights.size} 夜")
            // kind 分布留着诊断用。⚠️ MB5 的睡眠**不在这里**：不要找 0x78（那是新一代固件的
            // 格式），判据是分期字段有没有被填，见 ActivitySync.isSleepMinute。
            val kindCounts = samples.groupingBy { it.kind }.eachCount().entries.sortedByDescending { it.value }
            log("   kind 分布：${kindCounts.joinToString(" ") { "0x%02x×%d".format(it.key, it.value) }}")
            log("   判据睡眠分钟(isSleepMinute)=${samples.count { ActivitySync.isSleepMinute(it) }}")
            // 诊断：打印每种 (kind,浅睡,深睡,REM) 原始字节签名及其出现次数。
            // 这里用**原始字节**（不 &0x7f）—— 0x80 是「这一分钟没有分期数据」的哨兵，
            // 掩掉就分不出「清醒(80 80)」和「强度真的是 0」了，当初就是这么看走眼的。
            val sig = samples.groupingBy { Triple(it.kind, it.sleepLevel, it.deepRaw) to it.remRaw }
                .eachCount()
                .entries
                .sortedByDescending { it.value }
                .take(24)
            log("● 字节签名(前24种)：${
                sig.joinToString(" "){ (s,c) ->
                    val (k,sleep,deep) = s.first; "k%02x s%02x d%02x r%02x×%d".format(k, sleep, deep, s.second, c) }
            }")
            // 诊断2：按时间把「连续同签名」段 RLE 压缩，看清睡眠块长什么样。
            // 每段输出：起始时刻(分钟) | 持续分钟 | kind | 字节5 | 字节6 | 字节7
            val runs = ArrayList<String>()
            var idx = 0
            while (idx < samples.size) {
                val m = samples[idx]
                var j = idx + 1
                while (j < samples.size) {
                    val n = samples[j]
                    if (n.kind != m.kind || n.sleepLevel != m.sleepLevel ||
                        n.deepRaw != m.deepRaw || n.remRaw != m.remRaw) break
                    j++
                }
                if (j - idx >= 15) { // 只打足够长、连贯的段，短噪声跳过
                    runs.add("%s %04d k%02x s%02x d%02x r%02x".format(
                        m.time.hour * 60 + m.time.minute, j - idx, m.kind, m.sleepLevel, m.deepRaw, m.remRaw))
                }
                idx = j
            }
            log("  ▸ 长连贯段(≥15分)：${runs.joinToString("  ")}")
            // 诊断3：判据认定为睡眠的分钟按时段落点 —— 睡眠会在夜里凝成一条浓带。
            val hourTally = IntArray(24)
            for (m in samples) if (ActivitySync.isSleepMinute(m)) hourTally[m.time.hour]++
            log("  ▷ 睡眠分钟按时段(0-23点)：${hourTally.joinToString(" ")}")
            // 诊断4：按「夜」（21:00-次日09:00 算一晚）切块，直接回答「手环这几晚到底有没有记录睡眠」。
            val byNight = samples.groupBy { m ->
                if (m.time.hour < 9) m.time.toLocalDate().minusDays(1) else m.time.toLocalDate()
            }.toSortedMap()
            log("  ░ 每晚情况(夜定义=21:00起)：")
            for ((day, mins) in byNight) {
                val total = mins.size
                val sleepCount = mins.count { ActivitySync.isSleepMinute(it) }
                val sleepKind = mins.count { it.kind == 0x78 }
                val nz = mins
                    .filter { ActivitySync.isSleepMinute(it) }
                    .groupingBy { "${it.sleepLevel.toString(16).padStart(2, '0')}${it.deepRaw.toString(16).padStart(2, '0')}${it.remRaw.toString(16).padStart(2, '0')}" }
                    .eachCount().entries.sortedByDescending { it.value }.take(6)
                    .joinToString(" ") { (sig, c) -> "$sig×$c" }
                log("   #$day 分钟=$total 判据睡眠=$sleepCount 0x78=$sleepKind 分期片段=${if (nz.isEmpty()) "-" else nz}")
            }
            // 不写 0x03 ack —— 手环保留数据，下次同一窗口会重复推；
            // 入库按醒来日期/样本时刻幂等去重，重复没有副作用（见 syncActivity 注释）。
            log("⑥ 不写 ack，数据留在手环上")
            return ActivitySyncResult(
                sampleMinutes = samples.size,
                since = since,
                nights = nights,
                samples = samples,
            )
        }

        val deadline = System.currentTimeMillis() + SYNC_TOTAL_TIMEOUT_MS
        var idleStart = System.currentTimeMillis()
        var result: ActivitySyncResult? = null

        while (result == null) {
            if (System.currentTimeMillis() > deadline) {
                throw IOException("同步超时（${SYNC_TOTAL_TIMEOUT_MS / 1000} 秒），样本收到 ${buffer.size()} 字节")
            }
            // 轮询取包而不是挂起等待：tryReceive 拿不到就 delay 一拍，
            // 整条路径没有任何「取消瞬间丢消息」的窗口（见 syncActivity 注释）
            val msg = sampleQueue.tryReceive().getOrNull()
            if (msg == null) {
                if (System.currentTimeMillis() - idleStart > SYNC_IDLE_TIMEOUT_MS) {
                    throw IOException(
                        "同步卡住了（${SYNC_IDLE_TIMEOUT_MS / 1000} 秒没有新数据），" +
                            "样本已收 ${buffer.size()} 字节",
                    )
                }
                delay(SYNC_POLL_MS)
                continue
            }
            idleStart = System.currentTimeMillis()

            when (msg.characteristic) {
                Gatt.CHAR_ACTIVITY_FETCH -> {
                    val value = msg.value
                    log("元数据 <- ${hexOf(value)}")
                    if (value.size < 3) throw IOException("活动元数据太短（${value.size} 字节）")
                    if ((value[0].toInt() and 0xff) != ActivitySync.RESPONSE) {
                        throw IOException("活动元数据不是应答（0x%02x）".format(value[0].toInt()))
                    }
                    when (value[1].toInt() and 0xff) {
                        ActivitySync.CMD_START_DATE -> {
                            if ((value[2].toInt() and 0xff) != ActivitySync.SUCCESS) {
                                throw IOException(
                                    "取数请求被拒（status=0x%02x）".format(value[2].toInt()),
                                )
                            }
                            startInfo = ActivitySync.parseStartResponse(value)
                                ?: throw IOException("起始应答解析失败：${hexOf(value)}")
                            if (startInfo.expectedBytes == 0) {
                                log("② 手环说这个时间之后没有新数据")
                                result = processSamples()
                            } else {
                                log(
                                    "② 手环有 ${startInfo.expectedBytes / ActivitySync.SAMPLE_SIZE}" +
                                        " 个采样（${startInfo.expectedBytes} 字节），起点 ${startInfo.start}",
                                )
                                if (!connection.enableNotify(Gatt.CHAR_ACTIVITY_SAMPLES)) {
                                    throw IOException("订阅样本通道（00000005）失败")
                                }
                                buffer.reset()
                                lastCounter = -1
                                if (!connection.write(Gatt.CHAR_ACTIVITY_FETCH, byteArrayOf(ActivitySync.CMD_FETCH.toByte()))) {
                                    throw IOException("写取数指令（0x02）失败")
                                }
                                log("③ 已下发 0x02，等样本从 00000005 推上来")
                            }
                        }

                        ActivitySync.CMD_FETCH -> {
                            if ((value[2].toInt() and 0xff) != ActivitySync.SUCCESS) {
                                throw IOException("样本传输失败（status=0x%02x）".format(value[2].toInt()))
                            }
                            log("④ 手环报告数据齐了：收到 ${buffer.size()} 字节")
                            result = processSamples()
                        }

                        else -> log("（忽略未识别的元数据命令 0x%02x）".format(value[1].toInt()))
                    }
                }

                Gatt.CHAR_ACTIVITY_SAMPLES -> {
                    val value = msg.value
                    if (value.isEmpty()) continue
                    val counter = value[0].toInt() and 0xff
                    if (lastCounter >= 0) {
                        when (counter) {
                            // 同一个序号再来一遍是重复送达，数据本身没丢，跳过即可
                            lastCounter -> {
                                log("⚠ 样本包 $counter 重复送达，跳过")
                                continue
                            }
                            (lastCounter + 1) and 0xff -> {}
                            else -> throw SampleCounterJump(
                                "样本包序号跳变：上一包 $lastCounter，这一包 $counter",
                            )
                        }
                    }
                    lastCounter = counter
                    buffer.write(value, 1, value.size - 1)
                    val info = startInfo
                    if (info != null && buffer.size() >= info.expectedBytes) {
                        // 样本收齐 —— 「数据齐」元数据有时贴着最后一包就来，
                        // 不主动处理，等 00000004 的完成标记（下一轮循环会收到）
                        onProgress(ActivitySyncProgress(buffer.size(), info.expectedBytes))
                    } else if (buffer.size() - lastLoggedBytes >= SAMPLE_LOG_EVERY_BYTES) {
                        lastLoggedBytes = buffer.size()
                        log("   样本进度 ${buffer.size()} 字节（包 $counter）")
                        info?.let { onProgress(ActivitySyncProgress(buffer.size(), it.expectedBytes)) }
                    }
                }

                else -> {} // 不会走到：队列里只进这两条特征
            }
        }

        return result!!
    }

    /** 样本包序号不连续 —— 时间戳没法对齐，这一轮作废；手环未收到 ack，可以整轮重来。 */
    private class SampleCounterJump(message: String) : IOException(message)

    private fun hexOf(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02x".format(it) }

    /**
     * 订阅实时步数。
     *
     * Gadgetbridge 的做法（onEnableRealtimeSteps）：不用写任何控制点指令，
     * 先 read 一次（手环收到读请求就把当前值推上来），再挂 notify 接住后续推送。
     * MB3+ 走华米 7 号特征，老 MiBand 的 ff06 留作兼容。
     */
    private suspend fun enableRealtimeSteps() {
        val uuid = when {
            connection.hasCharacteristic(Gatt.CHAR_REALTIME_STEPS_HUAMI) -> Gatt.CHAR_REALTIME_STEPS_HUAMI
            connection.hasCharacteristic(Gatt.CHAR_REALTIME_STEPS) -> Gatt.CHAR_REALTIME_STEPS
            else -> {
                log("没有实时步数特征，跳过订阅")
                return
            }
        }
        if (!connection.enableNotify(uuid)) {
            log("订阅实时步数失败")
            return
        }
        val raw = connection.read(uuid) ?: return
        parseSteps(raw)?.let { _steps.value = it }
    }

    // ------------------------------------------------------------------
    // 表盘下发（实验性 —— 协议细节见 WatchFace 的类注释）
    // ------------------------------------------------------------------

    /**
     * 把一份表盘包下发到手环。
     *
     * 这里只负责「发一条、等一条」的编排；每一步的真实回应都用 [log] 原样打出来 ——
     * 这条链路还有没确认的环节，出问题时没有原始字节根本查不下去。
     *
     * @param onProgress 每 100 包回调一次（不包在 suspend 里也没关系，调用方自己切线程）；
     *                   太密反而拖慢下发。
     */
    suspend fun installWatchFace(
        payload: ByteArray,
        onProgress: (WatchFaceProgress) -> Unit = {},
    ): WatchFaceOutcome = coroutineScope {
        if (payload.isEmpty()) {
            return@coroutineScope WatchFaceOutcome.Failed(
                title = "表盘包是空的",
                detail = "读出来 0 字节，没什么可下发的。",
            )
        }
        if (payload.size > WatchFace.MAX_PAYLOAD_BYTES) {
            return@coroutineScope WatchFaceOutcome.Failed(
                title = "表盘包太大",
                detail = "文件 ${payload.size} 字节，上限 ${WatchFace.MAX_PAYLOAD_BYTES} 字节。",
                hint = "确认选的是手环表盘包（官方自定义表盘约 240 KB），不是别的压缩文件。",
            )
        }
        if (!connection.hasCharacteristic(WatchFace.CHAR_CONTROL)) {
            return@coroutineScope WatchFaceOutcome.Failed(
                title = "这个手环没有固件传输通道",
                detail = "连接上找不到 1531 这条特征，表盘下发走不通。",
                hint = "这条通道是华米设备才有的；换型号可能就不支持。",
            )
        }
        if (!connection.enableNotify(WatchFace.CHAR_CONTROL)) {
            return@coroutineScope WatchFaceOutcome.Failed(
                title = "订阅固件通道失败",
                detail = "没能打开 1531 的通知，手环的应答收不到。",
                hint = "断开重连一次再试。",
            )
        }

        // 排空上一次残留的应答 —— 别把旧消息当成这次的回执。
        while (firmwareIn.tryReceive().isSuccess) { /* discard */ }

        // ---- ⓪ 选表盘槽（仅 UIHH 容器）----
        // 照 Gadgetbridge：表盘上传前要先往配置特征写「39 00 00 ff ff ff <表盘ID>」，
        // 手环才知道收到的包归哪个表盘槽。缺了这一步，数据推得再完整，
        // 收尾校验也会被拒（实测回 10 20 08 / 10 20 00，表盘不换）。
        if (WatchFace.isUihh(payload)) {
            if (!connection.hasCharacteristic(WatchFace.CHAR_CONFIG)) {
                return@coroutineScope WatchFaceOutcome.Failed(
                    title = "这个手环没有表盘配置通道",
                    detail = "连接上找不到 00000003 这条配置特征，没法选表盘槽。",
                    hint = "这条特征华米设备才有；把协议日志发出来一起看看。",
                )
            }
            val slot = WatchFace.slotSelectPacket(payload)
            log("⓪ 选表盘槽 -> ${WatchFace.hex(slot)}")
            if (!connection.write(WatchFace.CHAR_CONFIG, slot)) {
                return@coroutineScope WatchFaceOutcome.Failed(
                    title = "写表盘槽选择命令失败",
                    detail = "配置特征（00000003）拒绝写入。",
                    hint = "手环可能已经断开了，重连后再试。",
                )
            }
        }

        val crc = WatchFace.crc32Of(payload)
        val totalPackets = WatchFace.packetCount(payload.size)
        val startedAt = System.currentTimeMillis()
        log(
            "表盘下发开始：${payload.size} 字节 / $totalPackets 包，CRC32 ${WatchFace.hex32(crc)}",
        )

        // ---- ① 元数据 ----
        val init = WatchFace.initPacket(payload)
        log("① 报元数据 -> ${WatchFace.hex(init)}")
        if (!connection.write(WatchFace.CHAR_CONTROL, init)) {
            return@coroutineScope WatchFaceOutcome.Failed(
                title = "写元数据失败",
                detail = "1531 特征拒绝写入。",
                hint = "手环可能已经断开了，重连后再试。",
            )
        }

        // ---- ② 手环收下了吗 ----
        // 上游实现里 ⓪ 的槽选择命令不会有应答，但万一某版固件回了，
        // 别把它误判成「元数据被拒」—— 认不出的 Ack 先记日志、继续等真正的 10 01 01。
        var initAcked = false
        var attempts = 0
        while (!initAcked && attempts < 3) {
            attempts++
            when (val resp = awaitFirmware(INIT_TIMEOUT_MS)) {
                null -> return@coroutineScope WatchFaceOutcome.Failed(
                    title = "手环没有回应元数据",
                    detail = "${INIT_TIMEOUT_MS / 1000} 秒内 1531 上没有任何回复。",
                    hint = "手环是不是还连在「小米运动健康」上？它同一时间只服务一个 App。",
                )

                is WatchFace.Response.Ack -> {
                    log("② <- ${WatchFace.hex(resp.raw)}")
                    if (resp.command == WatchFace.CMD_INIT && resp.ok) {
                        log("   ✓ 手环收下了元数据")
                        initAcked = true
                    } else if (resp.ok) {
                        // 槽选择之类的旁路应答 —— 不是拒绝，继续等元数据的回执。
                        log("   （0x%02x 不是元数据应答，继续等）".format(resp.command))
                    } else {
                        return@coroutineScope WatchFaceOutcome.Failed(
                            title = "手环拒了这份表盘包",
                            detail = "元数据没被接受，手环回的是 ${WatchFace.hex(resp.raw)}。",
                            hint = "包体格式可能不被这台固件认。",
                        )
                    }
                }

                is WatchFace.Response.Other -> return@coroutineScope WatchFaceOutcome.Failed(
                    title = "手环回了个看不懂的东西",
                    detail = "元数据之后收到 ${WatchFace.hex(resp.raw)}，不像标准的应答格式。",
                )
            }
        }
        if (!initAcked) {
            return@coroutineScope WatchFaceOutcome.Failed(
                title = "手环没有回应元数据",
                detail = "等了几轮也没等到 10 01 01。",
                hint = "把协议日志发出来一起看看。",
            )
        }

        // ---- ③ 开始推 ----
        val start = WatchFace.startPacket()
        log("③ 开始推 -> ${WatchFace.hex(start)}")
        if (!connection.write(WatchFace.CHAR_CONTROL, start)) {
            return@coroutineScope WatchFaceOutcome.Failed("写开始命令失败", "1531 特征拒绝写入。")
        }

        // ---- ④ 灌数据 ----
        //
        // 这里**主动限速**（每包至少间隔 PACKET_INTERVAL_NANOS），不是闲的：
        // 手环的接收缓冲有限，全速灌会在中途被整包打回。实测数据见常量注释。
        var sent = 0
        var nextSlot = System.nanoTime()
        while (sent < totalPackets) {
            if (!writePacket(WatchFace.CHAR_DATA, WatchFace.packetAt(payload, sent))) {
                return@coroutineScope WatchFaceOutcome.Failed(
                    title = "数据传到第 ${sent + 1} 包失败了",
                    detail = "数据通道（1532）在 $sent/$totalPackets 处连续 $PACKET_WRITE_ATTEMPTS 次拒绝写入。",
                    hint = "手环多半是中途断开了，或者接收缓冲被打满。重连后再试；" +
                        "手环没收到完整文件就不会生效，现有表盘不受影响。",
                )
            }
            sent++

            if (sent % WatchFace.SYNC_EVERY_PACKETS == 0) {
                // 上游也是每 100 包插一条同步命令，给手环一个「刷缓冲」的机会。
                connection.write(WatchFace.CHAR_CONTROL, WatchFace.syncPacket())
            }
            // 进度约每 3 秒报一次（500 包）—— 每 100 包就报会让界面一直重组。
            if (sent % PROGRESS_EVERY_PACKETS == 0 || sent == totalPackets) {
                onProgress(
                    WatchFaceProgress(
                        sentPackets = sent,
                        totalPackets = totalPackets,
                        sentBytes = minOf(sent * WatchFace.PACKET_SIZE, payload.size),
                        totalBytes = payload.size,
                        elapsedMillis = System.currentTimeMillis() - startedAt,
                    ),
                )
            }

            // 按「时间片」限速：落后了就立刻发下一包，超前了就等到该发的时刻。
            // 这样不会因为 delay 的毫秒精度把总时长拖得更长。
            nextSlot += PACKET_INTERVAL_NANOS
            val waitMs = (nextSlot - System.nanoTime()) / 1_000_000
            if (waitMs > 0) delay(waitMs)
        }
        log("④ 数据推完：$sent 包 / ${payload.size} 字节")

        // ---- ⑤ 收尾 ----
        val finish = WatchFace.syncPacket()
        log("⑤ 推完 -> ${WatchFace.hex(finish)}")
        connection.write(WatchFace.CHAR_CONTROL, finish)

        // ---- ⑥⑦⑧ 逐条处理应答 ----
        // 正常是 10 03 01（数据齐了）→ 我们回 04 → 10 04 01（校验通过）。
        // 实测里最后收到的是 10 20 08 —— 所以这里不预设顺序，来一条处理一条。
        var lastRaw: String? = null
        repeat(6) {
            val resp = awaitFirmware(CHECKSUM_TIMEOUT_MS) ?: return@coroutineScope WatchFaceOutcome.Failed(
                title = "等手环的结果超时",
                detail = "${CHECKSUM_TIMEOUT_MS / 1000} 秒内 1531 上没有新回复。",
                hint = "手环要算完整个文件的校验和，大文件慢一些；也可以直接看手环屏幕。",
            )
            val raw = WatchFace.hex(resp.raw)
            lastRaw = raw
            log("<- $raw")

            when (resp) {
                is WatchFace.Response.Ack -> when (resp.command) {
                    WatchFace.CMD_DATA_COMPLETE -> {
                        log("⑥ ✓ 手环说数据齐了，请求校验（带 CRC16）")
                        val checksum = WatchFace.checksumPacket(payload)
                        if (!connection.write(WatchFace.CHAR_CONTROL, checksum)) {
                            return@coroutineScope WatchFaceOutcome.Failed(
                                "写校验命令失败",
                                "1531 特征拒绝写入。",
                            )
                        }
                        log("⑦ 请校验 -> ${WatchFace.hex(checksum)}")
                    }

                    WatchFace.CMD_CHECKSUM -> {
                        if (resp.ok) {
                            log("⑧ ★ 校验通过 —— 手环接受了这个表盘包")
                            return@coroutineScope WatchFaceOutcome.Success
                        }
                        // 走到校验这一步说明数据是全的，只是结果不是 0x01。
                        log("⑧ ✗ 校验结果不是成功（status=0x%02x）".format(resp.status))
                        return@coroutineScope WatchFaceOutcome.Unconfirmed(raw)
                    }

                    else -> log("   （0x%02x 这条命令我们没定义，继续等）".format(resp.command))
                }

                is WatchFace.Response.Other -> log("   （认不出的形态，继续等）")
            }
        }
        return@coroutineScope WatchFaceOutcome.Unconfirmed(lastRaw ?: "(没收到任何回复)")
    }

    /**
     * 写一个数据包，失败就退避重试。
     *
     * BLE 写入偶发失败是常态（手环端缓冲满、连接事件被别的通知挤占）。
     * 一失败就整个放弃，等于前面那 70 秒白跑 —— 所以给它几次机会。
     */
    private suspend fun writePacket(characteristic: UUID, data: ByteArray): Boolean {
        repeat(PACKET_WRITE_ATTEMPTS) { attempt ->
            if (connection.write(characteristic, data)) return true
            delay(PACKET_RETRY_BASE_MS * (attempt + 1))
        }
        return false
    }

    /** 等一条固件通道的回复；超时返回 null。 */
    private suspend fun awaitFirmware(timeoutMs: Long): WatchFace.Response? =
        withTimeoutOrNull(timeoutMs) { firmwareIn.receive() }?.let { WatchFace.parse(it) }

    fun disconnect() {
        userDisconnected = true
        collector?.cancel()
        collector = null
        stateCollector?.cancel()
        stateCollector = null
        connection.close()
        _heartRate.value = null
        _authenticated.value = false
    }

    /**
     * 华米电量特征的格式：`[状态, 电量百分比, ...]`，取 byte[1]。
     * 若落在 0..100 之外视为无效，宁可显示「--」也不要报个假数字。
     */
    private fun parseBattery(value: ByteArray): Int? {
        if (value.size < 2) return null
        val percent = value[1].toInt() and 0xFF
        return percent.takeIf { it in 0..100 }
    }

    /**
     * 实时步数的字节布局照 Gadgetbridge 的 handleRealtimeSteps 抄的：
     * 13 字节包，步数在 bytes[1..2]（uint16 小端）。其余长度一律视为未识别 ——
     * 原样打进日志，等真机对过抓包再扩。
     */
    private fun parseSteps(value: ByteArray): Int? {
        val steps = when (value.size) {
            13 -> (value[1].toInt() and 0xFF) or ((value[2].toInt() and 0xFF) shl 8)
            2 -> (value[0].toInt() and 0xFF) or ((value[1].toInt() and 0xFF) shl 8)
            else -> null
        }?.takeIf { it <= 500_000 }
        if (steps == null) {
            log("未识别的步数上报 <- " + value.joinToString(" ") { "%02x".format(it) })
        }
        return steps
    }
}
