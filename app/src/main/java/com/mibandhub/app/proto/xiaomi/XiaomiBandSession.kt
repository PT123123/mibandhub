package com.mibandhub.app.proto.xiaomi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Build
import android.text.format.DateFormat
import android.util.Log
import com.mibandhub.app.ble.ConnectionState
import com.mibandhub.app.data.BandPrefs
import com.mibandhub.app.data.SleepNightRecord
import com.mibandhub.app.proto.ActivitySync
import com.mibandhub.app.proto.ActivitySyncProgress
import com.mibandhub.app.proto.ActivitySyncResult
import com.mibandhub.app.proto.BandSettings
import com.mibandhub.app.proto.MinuteSample
import com.mibandhub.app.service.CalendarSyncManager
import com.mibandhub.app.proto.Notify
import com.mibandhub.app.proto.Weather
import com.mibandhub.app.proto.WatchFaceOutcome
import com.mibandhub.app.proto.WatchFaceProgress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32

/**
 * 小米手环 8 Pro 的会话实现（小米 Vela 协议）。
 *
 * 与华米手环 5（[com.mibandhub.app.proto.HuamiBandSession]）走的是完全不同的协议：
 *   - 传输：经典蓝牙 SPP（[XiaomiSppConnection]），不是 BLE GATT；
 *   - 命令：protobuf（[XiaomiCommands]），V2 帧 + AES-CTR 加密（[XiaomiSpp] / [XiaomiCrypto]）；
 *   - 认证：手机发随机数 → 手环回随机数 + HMAC → 手机回确认 + 设备信息。
 *
 * 对外状态流与方法签名与华米实现保持一致，由 [com.mibandhub.app.proto.BandSession]
 * 门面按配对型号分派。字节级细节来自 Gadgetbridge 的 Xiaomi 支持（miband8pro）。
 *
 * 暂不支持（返回 false / 记录日志，不影响连接与通知）：
 *   - 表盘下发（小米表盘是另一种容器格式，和内置的华米 .bin 不通用）；
 *   - 天气 / 睡眠借槽 / 手环本机设置下发（保留手环上官方 App 设好的状态）。
 */
class XiaomiBandSession(
    context: Context,
    private val scope: CoroutineScope,
) {
    private companion object {
        const val TAG = "XiaomiBandSession"
        const val TAG_DEBUG_APP = "DebugInstall"
        const val VERSION_TIMEOUT_MS = 5_000L
        const val AUTH_TIMEOUT_MS = 20_000L
        const val FETCH_LIST_TIMEOUT_MS = 10_000L
        const val EVENT_CALL_REJECT = 0x07
        const val EVENT_CALL_IGNORE = 0x09
    }

    private val appContext = context.applicationContext
    private val prefs = BandPrefs(appContext)

    // ---- 对外状态（与 HuamiBandSession 对齐）----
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

    // ---- 8 Pro 专属：查找手环 / 媒体控制 ----
    private val _findWatchActive = MutableStateFlow(false)
    val findWatchActive: StateFlow<Boolean> = _findWatchActive

    private val _mediaState = MutableStateFlow<XiaomiMediaState?>(null)
    val mediaState: StateFlow<XiaomiMediaState?> = _mediaState

    private val _watchfaceInstall = MutableStateFlow(XiaomiWatchfaceInstallState())
    val watchfaceInstall: StateFlow<XiaomiWatchfaceInstallState> = _watchfaceInstall

    /** 快应用（.rpk）安装进度 —— 复用表盘安装的状态形状（阶段/百分比/名字/消息）。 */
    private val _appInstall = MutableStateFlow(XiaomiWatchfaceInstallState())
    val xiaomiAppInstall: StateFlow<XiaomiWatchfaceInstallState> = _appInstall

    private val _storageInfo = MutableStateFlow<XiaomiStorageInfo?>(null)
    val storageInfo: StateFlow<XiaomiStorageInfo?> = _storageInfo

    /** 抬腕亮屏是否可读：只有手环对 GET 24 回了真实 WristScreen 才开放 UI。 */
    private val _wristSupported = MutableStateFlow(false)
    val wristSupported: StateFlow<Boolean> = _wristSupported

    /** 世界时钟是否可读：手环对 GET 10 回了 worldClocks(11) 才开放 UI。 */
    private val _worldClockSupported = MutableStateFlow(false)
    val worldClockSupported: StateFlow<Boolean> = _worldClockSupported

    /** 免打扰是否可读：手环回 System.night_mode(23) 或 dndStatus(11) 才开放 UI。 */
    private val _dndSupported = MutableStateFlow(false)
    val dndSupported: StateFlow<Boolean> = _dndSupported

    /** true = 新固件 NightMode 模式（关/日落/定时）；false = 旧固件 DoNotDisturb 开关。 */
    private val _dndModeBased = MutableStateFlow(false)
    val dndModeBased: StateFlow<Boolean> = _dndModeBased

    /** 表盘小组件是否可读：手环对 GET 51 回了 widget_group_list 才开放 UI。 */
    private val _widgetSupported = MutableStateFlow(false)
    val widgetSupported: StateFlow<Boolean> = _widgetSupported

    private data class PendingWatchfaceUpload(
        val id: String,
        val name: String,
        val bytes: ByteArray,
        val md5: ByteArray,
    )

    private var pendingWatchfaceUpload: PendingWatchfaceUpload? = null
    private var pendingIconUpload: PendingWatchfaceUpload? = null
    private var pendingIconPackage: String? = null
    private var pendingAppUpload: PendingWatchfaceUpload? = null
    private var uploadJob: Job? = null
    /** 调试仪表：手环回过的 V2 ACK seq 集合。 */
    private val ackedSeqs = mutableSetOf<Int>()
    /** 调试仪表：本端发出的 V2 DATA seq 计数。 */
    private var sentSeqCount = 0
    /** 快应用上传完之后等手环回 REPORT_INSTALL_RESULT 的兜底计时。 */
    private var appResultTimeoutJob: Job? = null

    /** DataUpload 通道当前在传哪类文件（应答处理按它分流）。 */
    private enum class UploadKind { WATCHFACE, ICON, APP }
    /** 串行化 SPP 写包（命令 + 表盘数据分片共用 frameSerial / 加密计数器）。 */
    private val txLock = Any()

    private var mediaBridge: XiaomiMediaBridge? = null
    private var findWatchStopJob: Job? = null
    /** 最近一次从手环读到的心率监测配置：改开关/频率时其余字段原样带回。 */
    private var hrConfig = XiaomiHeartRateConfig()
    /** 手环快捷回复条数上下限（GET 回读，SET 必须原样带回）。 */
    private var cannedMinReplies = 0
    private var cannedMaxReplies = 10

    @Volatile
    var userDisconnected = false
        private set

    private val syncMutex = Mutex()
    val syncBusy: Boolean
        get() = syncMutex.isLocked

    private val connectMutex = Mutex()

    // ---- 连接与协议状态 ----
    private enum class Version { V1, V2 }

    private var conn: XiaomiSppConnection? = null
    private var pumpJob: Job? = null
    private var versionTimeoutJob: Job? = null
    private var authResult: CompletableDeferred<Boolean>? = null

    private var protocol = Version.V1
    private var handshakeStarted = false
    private var encryptionInitialized = false
    /** 第 2 步拿到手环随机数后密钥就已派生 —— V2 认证结果包可能已经加密。 */
    private var keysDerived = false
    private var frameCounter = 0
    private var encryptionCounter = 0
    private var packetSeq = 0

    private var authKey = ByteArray(16)
    private var phoneNonce = ByteArray(0)
    private var decryptionKey = ByteArray(16)
    private var encryptionKey = ByteArray(16)
    private var decryptionNonce = ByteArray(4)
    private var encryptionNonce = ByteArray(4)

    // ---- 实时统计 / 心率 ----
    private var statsStarted = false
    private var hrRealtimeOn = false
    private var oneShot = false
    private var previousSteps = -1

    private var notificationIdCounter = 1

    /** 手环点「在手机上打开」时，把 (包名, key) 交给上层去把通知拉回前台。 */
    var onOpenOnPhoneRequest: ((String?, String?) -> Unit)? = null

    /** 手环发来快捷回复（NotificationReply）：(号码, 短信内容) -> 是否已发出。 */
    var onCallQuickReply: ((String, String) -> Boolean)? = null

    /** 已下发通知 id -> (包名, 通知 key)：手环回传的 NotificationId.key 常为空，用它兜底。 */
    private val openOnPhoneKeys = java.util.concurrent.ConcurrentHashMap<Int, Pair<String, String>>()
    private val OPEN_ON_PHONE_CACHE = 32
    /** 上次下发的天气快照：手环主动请求天气（type=10 subtype=3）时直接重发。 */
    private var lastWeatherSpec: Weather.Spec? = null

    // ---- 活动同步 ----
    private val fileIdResponses = Channel<Pair<Int, List<XiaomiActivity.FileId>>>(Channel.UNLIMITED)
    private val activityChunks = Channel<ByteArray>(Channel.UNLIMITED)
    /** 表盘/固件上传的数据分片通道（V1 CH_MASS / V2 CH_DATA）。 */
    private val dataChunks = Channel<ByteArray>(Channel.UNLIMITED)

    fun log(message: String) {
        Log.d(TAG, message)
        _logs.tryEmit(message)
    }

    // ------------------------------------------------------------------
    // 连接 + 认证
    // ------------------------------------------------------------------

    suspend fun connectAndAuthenticate(mac: String, authKey: String): Boolean = connectMutex.withLock {
        if (_connectionState.value == ConnectionState.Authenticated) {
            log("已经连上了，跳过重复连接")
            return@withLock true
        }
        userDisconnected = false
        resetProtocolState()
        this.authKey = parseAuthKey(authKey)
        _connectionState.value = ConnectionState.Connecting
        log("正在连接 $mac（小米手环 8 Pro / 蓝牙串口）…")

        val result = CompletableDeferred<Boolean>()
        authResult = result
        val connection = XiaomiSppConnection(appContext, ::log) { reason ->
            handleConnectionClosed(reason)
        }
        conn = connection
        if (!connection.open(mac)) {
            authResult = null
            conn = null
            _connectionState.value = ConnectionState.Failed(
                "蓝牙串口连接失败（确认手环已开机、在附近，且手机蓝牙里已配对这台手环；" +
                    "同时关掉「小米运动健康」的连接）",
            )
            return@withLock false
        }
        _connectionState.value = ConnectionState.Connected
        drainChannels()
        pumpJob = scope.launch(Dispatchers.IO) { pumpRaw(connection) }

        // ① 版本探测：先按 V1 发一条「读版本」空包
        val versionRequest = XiaomiSpp.encodeV1(
            rawChannel = XiaomiSpp.V1_CH_VERSION,
            opCode = XiaomiSpp.V1_OP_READ,
            frameSerial = 0,
            dataType = XiaomiSpp.V1_DATA_PLAIN,
            payload = ByteArray(0),
            needsResponse = true,
        )
        connection.write(versionRequest)
        versionTimeoutJob = scope.launch {
            delay(VERSION_TIMEOUT_MS)
            if (!handshakeStarted) {
                log("版本请求超时，按 V1 协议继续")
                startEncryptedHandshake()
            }
        }

        val ok = withTimeoutOrNull(AUTH_TIMEOUT_MS) { result.await() } ?: false
        versionTimeoutJob?.cancel()
        versionTimeoutJob = null
        if (!ok) {
            log("连接 + 认证失败")
            closeConnection()
            if (_connectionState.value !is ConnectionState.Failed) {
                _connectionState.value = ConnectionState.Failed("认证超时（手环没有完成握手，检查 AuthKey 是否正确）")
            }
        }
        ok
    }

    private fun resetProtocolState() {
        protocol = Version.V1
        handshakeStarted = false
        encryptionInitialized = false
        keysDerived = false
        frameCounter = 0
        encryptionCounter = 0
        packetSeq = 0
        statsStarted = false
        hrRealtimeOn = false
        oneShot = false
        previousSteps = -1
        phoneNonce = ByteArray(0)
        decryptionKey = ByteArray(16)
        encryptionKey = ByteArray(16)
        decryptionNonce = ByteArray(4)
        encryptionNonce = ByteArray(4)
        findWatchStopJob?.cancel()
        findWatchStopJob = null
        _findWatchActive.value = false
        _worldClockSupported.value = false
        _dndSupported.value = false
        _dndModeBased.value = false
    }

    private fun drainChannels() {
        while (fileIdResponses.tryReceive().isSuccess) { /* discard */ }
        while (activityChunks.tryReceive().isSuccess) { /* discard */ }
    }

    private fun closeConnection() {
        pumpJob?.cancel()
        pumpJob = null
        versionTimeoutJob?.cancel()
        versionTimeoutJob = null
        conn?.close()
        conn = null
        authResult?.complete(false)
        authResult = null
    }

    private fun handleConnectionClosed(reason: String) {
        scope.launch {
            val wasAuthenticated = _authenticated.value
            log(if (userDisconnected) "连接已断开：$reason" else "手环连接断开：$reason")
            _authenticated.value = false
            _heartRate.value = null
            encryptionInitialized = false
            statsStarted = false
            hrRealtimeOn = false
            oneShot = false
            findWatchStopJob?.cancel()
            findWatchStopJob = null
            _findWatchActive.value = false
            failPendingWatchface("连接断开，表盘安装中断")
            stopMediaBridge()
            authResult?.complete(false)
            if (_connectionState.value != ConnectionState.Disconnected) {
                _connectionState.value = if (wasAuthenticated || userDisconnected) {
                    ConnectionState.Disconnected
                } else {
                    ConnectionState.Failed("连接中断：$reason")
                }
            }
            pumpJob?.cancel()
            pumpJob = null
            conn = null
        }
    }

    fun disconnect() {
        userDisconnected = true
        closeConnection()
        _authenticated.value = false
        _heartRate.value = null
        findWatchStopJob?.cancel()
        findWatchStopJob = null
        _findWatchActive.value = false
        failPendingWatchface("连接已断开，表盘安装中断")
        stopMediaBridge()
        _connectionState.value = ConnectionState.Disconnected
    }

    // ------------------------------------------------------------------
    // 收包：原始字节 → 帧 → 命令
    // ------------------------------------------------------------------

    private suspend fun pumpRaw(connection: XiaomiSppConnection) {
        val buffer = ByteArrayOutputStream()
        for (chunk in connection.rawIncoming) {
            buffer.write(chunk)
            while (true) {
                val bytes = buffer.toByteArray()
                val consumed = try {
                    processFrame(bytes)
                } catch (e: Exception) {
                    log("处理数据包异常：${e.message}")
                    bytes.size
                }
                if (consumed == null) break // 帧还不完整
                if (consumed <= 0) break
                if (consumed >= bytes.size) {
                    buffer.reset()
                } else {
                    buffer.reset()
                    buffer.write(bytes, consumed, bytes.size - consumed)
                }
            }
        }
    }

    /** 返回消费掉的字节数；null 表示还需要更多数据。 */
    private fun processFrame(bytes: ByteArray): Int? {
        return if (protocol == Version.V2) processV2Frame(bytes) else processV1Frame(bytes)
    }

    private fun processV1Frame(bytes: ByteArray): Int? {
        if (bytes.size < 3) {
            // 前缀还没收全
            if (bytes.isNotEmpty() && bytes[0] != XiaomiSpp.V1_PREAMBLE[0]) return skipToNext(bytes, XiaomiSpp.V1_PREAMBLE[0])
            return null
        }
        if (bytes[0] != XiaomiSpp.V1_PREAMBLE[0] || bytes[1] != XiaomiSpp.V1_PREAMBLE[1] ||
            bytes[2] != XiaomiSpp.V1_PREAMBLE[2]
        ) {
            return skipToNext(bytes, XiaomiSpp.V1_PREAMBLE[0])
        }
        if (bytes.size < 11) return null
        val size = XiaomiSpp.v1FrameSize(bytes) ?: return skipToNext(bytes, XiaomiSpp.V1_PREAMBLE[0])
        if (bytes.size < size) return null
        val packet = XiaomiSpp.decodeV1(bytes.copyOfRange(0, size))
        if (packet == null) {
            log("无法解析 V1 帧")
            return 1
        }
        handleV1Packet(packet)
        return size
    }

    private fun processV2Frame(bytes: ByteArray): Int? {
        if (bytes.size < 2) {
            if (bytes.isNotEmpty() && bytes[0] != XiaomiSpp.V2_PREAMBLE.toByte()) {
                return skipToNext(bytes, XiaomiSpp.V2_PREAMBLE.toByte())
            }
            return null
        }
        if (bytes[0] != XiaomiSpp.V2_PREAMBLE.toByte() || bytes[1] != XiaomiSpp.V2_PREAMBLE.toByte()) {
            return skipToNext(bytes, XiaomiSpp.V2_PREAMBLE.toByte())
        }
        val size = XiaomiSpp.v2FrameSize(bytes) ?: return null
        if (bytes.size < size) return null
        val packet = XiaomiSpp.decodeV2(bytes.copyOfRange(0, size))
        if (packet == null) {
            log("V2 帧 CRC 校验失败，丢弃")
            return 1
        }
        handleV2Packet(packet)
        return size
    }

    /** 从 buffer 里找下一个可能的帧头；找不到就丢掉整段（返回 size）。 */
    private fun skipToNext(bytes: ByteArray, magic: Byte): Int {
        for (i in 1 until bytes.size) {
            if (bytes[i] == magic) return i
        }
        return bytes.size
    }

    private fun handleV1Packet(p: XiaomiSpp.V1Packet) {
        when (p.rawChannel) {
            XiaomiSpp.V1_CH_VERSION -> handleVersionPayload(p.payload)
            XiaomiSpp.V1_CH_PROTO_RX, XiaomiSpp.V1_CH_PROTO_TX -> {
                val payload = if (p.dataType == XiaomiSpp.V1_DATA_ENCRYPTED && encryptionInitialized) {
                    try {
                        decryptV1(p.payload)
                    } catch (e: Exception) {
                        log("V1 解密失败：${e.message}")
                        return
                    }
                } else {
                    p.payload
                }
                handleCommandBytes(payload)
            }

            XiaomiSpp.V1_CH_FITNESS -> {
                // 活动分片按整包加密（和 protobuf 命令一样走 CCM），必须先解密再交给分片重组
                val payload = if (p.dataType == XiaomiSpp.V1_DATA_ENCRYPTED && encryptionInitialized) {
                    try {
                        decryptV1(p.payload)
                    } catch (e: Exception) {
                        log("V1 活动分片解密失败：${e.message}")
                        return
                    }
                } else {
                    p.payload
                }
                activityChunks.trySend(payload)
            }
            XiaomiSpp.V1_CH_MASS -> {
                // 数据通道（表盘/图标/固件上传）也是 CCM 整包加密的
                val payload = if (p.dataType == XiaomiSpp.V1_DATA_ENCRYPTED && encryptionInitialized) {
                    try {
                        decryptV1(p.payload)
                    } catch (e: Exception) {
                        log("V1 数据通道解密失败：${e.message}")
                        return
                    }
                } else {
                    p.payload
                }
                dataChunks.trySend(payload)
            }
            else -> log("未识别的 V1 通道 ${p.rawChannel}")
        }
    }

    private fun handleVersionPayload(payload: ByteArray) {
        versionTimeoutJob?.cancel()
        versionTimeoutJob = null
        if (payload.isNotEmpty()) {
            val version = payload[0].toInt() and 0xff
            log("SPP 协议版本：${payload.joinToString(" ") { "%02x".format(it) }}")
            if (version >= 2) {
                protocol = Version.V2
                packetSeq = 0
                log("切换到 V2 协议，发送会话配置")
                conn?.write(
                    XiaomiSpp.encodeV2(
                        XiaomiSpp.V2_TYPE_SESSION_CONFIG,
                        0,
                        XiaomiSpp.sessionConfigRequestPayload(),
                    ),
                )
                return
            }
        }
        startEncryptedHandshake()
    }

    private fun handleV2Packet(p: XiaomiSpp.V2Packet) {
        when (p.type) {
            XiaomiSpp.V2_TYPE_SESSION_CONFIG -> {
                val opcode = p.payload.firstOrNull()?.toInt()?.and(0xff)
                log("收到 V2 会话配置应答（opcode=$opcode）")
                if (opcode == XiaomiSpp.V2_SESSION_START_RESPONSE) startEncryptedHandshake()
            }

            XiaomiSpp.V2_TYPE_DATA -> {
                val data = XiaomiSpp.decodeV2Data(p.payload) ?: return
                val payload = if (data.opCode == XiaomiSpp.V2_OP_ENCRYPTED) {
                    if (!keysDerived) {
                        log("收到加密包但尚未派生出密钥，丢弃")
                        return
                    }
                    try {
                        XiaomiCrypto.aesCtr(decryptionKey, decryptionKey, data.payload)
                    } catch (e: Exception) {
                        log("V2 解密失败：${e.message}")
                        return
                    }
                } else {
                    data.payload
                }
                when (data.channel) {
                    XiaomiSpp.V2_CH_PROTO -> handleCommandBytes(payload)
                    XiaomiSpp.V2_CH_ACTIVITY -> activityChunks.trySend(payload)
                    XiaomiSpp.V2_CH_DATA -> dataChunks.trySend(p.payload)
                    else -> log("未识别的 V2 通道 ${data.channel}")
                }
                // 每个数据包都要回 ACK（手环按序号等应答）
                conn?.write(XiaomiSpp.encodeV2(XiaomiSpp.V2_TYPE_ACK, p.seq, ByteArray(0)))
            }

            XiaomiSpp.V2_TYPE_ACK -> {
                // 手环确认收到我们的包。调试仪表：记录 seq，快应用上传后核对覆盖率。
                synchronized(ackedSeqs) { ackedSeqs.add(p.seq) }
            }
            else -> log("未识别的 V2 包类型 ${p.type}")
        }
    }

    // ------------------------------------------------------------------
    // 认证
    // ------------------------------------------------------------------

    private fun startEncryptedHandshake() {
        if (handshakeStarted) return
        handshakeStarted = true
        encryptionInitialized = false
        phoneNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        sendCommand(XiaomiCommands.authPhoneNonce(phoneNonce))
        log("认证第 1 步：已发送手机随机数")
    }

    private fun handleAuth(pb: PbReader) {
        val subtype = pb.int(2)
        val auth = pb.message(3)
        when (subtype) {
            XiaomiCommands.AUTH_NONCE -> {
                val watch = auth?.message(31) ?: return
                val watchNonce = watch.bytes(1)
                val watchHmac = watch.bytes(2)
                if (watchNonce.size != 16) {
                    failAuth("手环随机数长度不对（${watchNonce.size}）")
                    return
                }
                val keys = XiaomiCrypto.deriveAuthKeys(authKey, phoneNonce, watchNonce)
                decryptionKey = keys.copyOfRange(0, 16)
                encryptionKey = keys.copyOfRange(16, 32)
                decryptionNonce = keys.copyOfRange(32, 36)
                encryptionNonce = keys.copyOfRange(36, 40)
                keysDerived = true
                val expected = XiaomiCrypto.watchConfirmation(decryptionKey, phoneNonce, watchNonce)
                if (!MessageDigest.isEqual(expected, watchHmac)) {
                    failAuth("手环 HMAC 校验不通过 —— AuthKey 不对，或手环不认这个密钥")
                    return
                }
                val deviceInfo = PbWriter()
                    .uint(1, 0)
                    .float(2, Build.VERSION.SDK_INT.toFloat())
                    .string(3, Build.MODEL ?: "Android")
                    .uint(4, 224)
                    .string(5, regionCode())
                    .toByteArray()
                val nonceForEncrypt = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                    .put(encryptionNonce)
                    .putInt(0)
                    .putInt(0)
                    .array()
                val encryptedDeviceInfo = XiaomiCrypto.aesCcmEncrypt(encryptionKey, nonceForEncrypt, deviceInfo)
                val encryptedNonces = XiaomiCrypto.authConfirmation(encryptionKey, phoneNonce, watchNonce)
                sendCommand(XiaomiCommands.authStep3(encryptedNonces, encryptedDeviceInfo))
                log("认证第 2 步：已回确认 HMAC 与设备信息")
            }

            XiaomiCommands.AUTH_AUTH, XiaomiCommands.AUTH_SEND_USERID -> {
                val status = auth?.int(8) ?: 0
                if (subtype == XiaomiCommands.AUTH_AUTH || status == 1) {
                    encryptionInitialized = subtype == XiaomiCommands.AUTH_AUTH
                    onAuthenticated()
                } else {
                    failAuth("手环拒绝认证（status=$status）")
                }
            }

            else -> log("未处理的认证子类型 $subtype")
        }
    }

    private fun failAuth(reason: String) {
        log("认证失败：$reason")
        _connectionState.value = ConnectionState.Failed(reason)
        authResult?.complete(false)
        closeConnection()
    }

    /** AuthKey 字符串（32 位 hex，可带 0x / 分隔符）→ 16 字节 AES key。 */
    private fun parseAuthKey(raw: String): ByteArray {
        val out = ByteArray(16)
        val hex = raw.trim().removePrefix("0x").removePrefix("0X")
            .filter { it.digitToIntOrNull(16) != null }
        if (hex.length == 32) {
            for (i in 0 until 16) {
                out[i] = ((hex[i * 2].digitToInt(16) shl 4) or hex[i * 2 + 1].digitToInt(16)).toByte()
            }
        } else {
            val bytes = raw.trim().toByteArray(Charsets.UTF_8)
            System.arraycopy(bytes, 0, out, 0, minOf(bytes.size, 16))
        }
        return out
    }

    private fun onAuthenticated() {
        _authenticated.value = true
        _connectionState.value = ConnectionState.Authenticated
        log("认证通过（${if (encryptionInitialized) "加密通道" else "明文通道"}）")
        authResult?.complete(true)

        sendClock()
        sendCommand(XiaomiCommands.systemGet(XiaomiCommands.SYS_DEVICE_INFO))
        sendCommand(XiaomiCommands.systemGet(XiaomiCommands.SYS_DEVICE_STATE_GET))
        sendCommand(XiaomiCommands.systemGet(XiaomiCommands.SYS_BATTERY))
        // 温度单位：摄氏度（手环自己持久化，和 GB 一样在初始化时写一次）
        sendCommand(XiaomiWeather.setTemperatureScaleCelsius())

        // 打开实时状态上报：拿实时步数；心率只在测量时才取
        statsStarted = true
        hrRealtimeOn = false
        oneShot = false
        previousSteps = -1
        sendCommand(XiaomiCommands.healthRealtimeStart())

        // 8 Pro 专属：把当前设置/闹钟/菜单读上来（界面以手环真实状态为准），
        // 不改写手环上由官方 App 设好的值。
        sendCommand(XiaomiCommands.healthGet(XiaomiCommands.HEALTH_SPO2_GET))
        sendCommand(XiaomiCommands.healthGet(XiaomiCommands.HEALTH_HR_GET))
        sendCommand(XiaomiCommands.healthGet(XiaomiCommands.HEALTH_STANDING_GET))
        sendCommand(XiaomiCommands.healthGet(XiaomiCommands.HEALTH_STRESS_GET))
        sendCommand(XiaomiCommands.healthGet(XiaomiCommands.HEALTH_GOAL_NOTIFICATION_GET))
        sendCommand(XiaomiCommands.notificationScreenOnGet())
        sendCommand(XiaomiCommands.scheduleGetAlarms())
        sendCommand(XiaomiCommands.scheduleGetReminders())
        sendCommand(XiaomiCommands.scheduleGetSleepMode())
        sendCommand(XiaomiCommands.scheduleGetWorldClocks())
        sendCommand(XiaomiCommands.systemGetDndMode())
        sendCommand(XiaomiCommands.systemDisplayItemsGet())
        sendCommand(XiaomiCommands.systemGetAppLayout())
        sendCommand(XiaomiCommands.systemGetWristScreen())
        sendCommand(XiaomiCommands.systemGetMiscSetting())
        sendCommand(XiaomiCommands.systemGetStorageInfo())
        sendCommand(XiaomiCommands.watchfaceList())
        sendCommand(XiaomiCommands.notificationCannedGet())

        scope.launch {
            if (runCatching { prefs.xiaoMusicEnabled.first() }.getOrDefault(true)) startMediaBridge()
            if (runCatching { prefs.xiaoCalendarSync.first() }.getOrDefault(false)) {
                delay(600)
                syncCalendarNow()
            }
            // 表盘小组件（卡片）：认证瞬间一口气发二十多条命令时手环不回 51/53，错开 1.2 秒再要
            delay(1200)
            val ids = listOf(
                XiaomiCommands.SYS_GET_WIDGET_GROUP_LIST,
                XiaomiCommands.SYS_GET_SUPPORT_WIDGET_LIST,
            )
            log("小组件查询已发送：${ids.map { "$it=${sendCommand(XiaomiCommands.systemGet(it))}" }}")
        }
    }

    private fun regionCode(): String {
        val lang = Locale.getDefault().language
        return if (lang.length >= 2) lang.substring(0, 2).uppercase(Locale.ROOT) else "CN"
    }

    // ------------------------------------------------------------------
    // 发命令 / 加密
    // ------------------------------------------------------------------

    /** 发一条 protobuf 命令（[XiaomiCommands] 生成的字节）。和表盘分片写共用同一把锁。 */
    fun sendCommand(commandBytes: ByteArray): Boolean {
        val connection = conn ?: return false
        synchronized(txLock) {
            val type = PbReader(commandBytes).int(1)
            return if (protocol == Version.V2) {
                val isAuth = type == XiaomiCommands.TYPE_AUTH
                val encrypted = !isAuth && encryptionInitialized
                val payload = if (encrypted) {
                    XiaomiCrypto.aesCtr(encryptionKey, encryptionKey, commandBytes)
                } else {
                    commandBytes
                }
                val data = XiaomiSpp.encodeV2Data(
                    channel = XiaomiSpp.V2_CH_PROTO,
                    opCode = if (encrypted) XiaomiSpp.V2_OP_ENCRYPTED else XiaomiSpp.V2_OP_PLAIN,
                    payload = payload,
                )
                val frame = XiaomiSpp.encodeV2(XiaomiSpp.V2_TYPE_DATA, packetSeq, data)
                packetSeq = (packetSeq + 1) and 0xff
                connection.write(frame)
            } else {
                val dataType = if (type == XiaomiCommands.TYPE_AUTH) {
                    XiaomiSpp.V1_DATA_AUTH
                } else {
                    XiaomiSpp.V1_DATA_ENCRYPTED
                }
                val payload = if (dataType == XiaomiSpp.V1_DATA_ENCRYPTED && encryptionInitialized) {
                    val counter = encryptionCounter + 1
                    encryptionCounter = counter
                    val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                        .put(encryptionNonce)
                        .putInt(0)
                        .putInt(counter)
                        .array()
                    val enc = XiaomiCrypto.aesCcmEncrypt(encryptionKey, nonce, commandBytes)
                    ByteBuffer.allocate(2 + enc.size).order(ByteOrder.LITTLE_ENDIAN)
                        .putShort(counter.toShort())
                        .put(enc)
                        .array()
                } else {
                    commandBytes
                }
                val frame = XiaomiSpp.encodeV1(
                    rawChannel = XiaomiSpp.V1_CH_PROTO_TX,
                    opCode = XiaomiSpp.V1_OP_SEND,
                    frameSerial = frameCounter,
                    dataType = dataType,
                    payload = payload,
                )
                frameCounter = (frameCounter + 1) and 0xff
                connection.write(frame)
            }
        }
    }

    /**
     * 发一个数据分片（Channel MASS / V2 DATA）。
     *
     * V1 走整包 AES-CCM，固定 nonce、密文不带 counter（区别于 protobuf 通道，见 sendMassChunk）；
     * V2 的 Data 通道按 Gadgetbridge 是明文（opCode=1），见 `XiaomiSppPacketV2.DataPacket`。
     */
    private fun sendMassChunk(chunk: ByteArray): Boolean {
        val connection = conn ?: return false
        synchronized(txLock) {
            if (protocol == Version.V2) {
                val data = XiaomiSpp.encodeV2Data(
                    channel = XiaomiSpp.V2_CH_DATA,
                    opCode = XiaomiSpp.V2_OP_PLAIN,
                    payload = chunk,
                )
                val frame = XiaomiSpp.encodeV2(XiaomiSpp.V2_TYPE_DATA, packetSeq, data)
                packetSeq = (packetSeq + 1) and 0xff
                sentSeqCount++
                return connection.write(frame)
            }
            if (!encryptionInitialized) {
                log("数据通道未加密初始化，放弃发送分片")
                return false
            }
            // V1 mass 分片加密：固定 nonce（encryptionNonce + 8 字节零），密文不带
            // counter 前缀 —— 对齐 OronBox encodeData 与手环侧解包约定（同 decryptV1
            // 的对称格式）。递增 counter 只用于 protobuf 通道，混用会导致手环解密
            // 失败并静默丢弃分片（2027-01-02 真机验证的根因）。
            val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .put(encryptionNonce)
                .putInt(0)
                .putInt(0)
                .array()
            val enc = XiaomiCrypto.aesCcmEncrypt(encryptionKey, nonce, chunk)
            val frame = XiaomiSpp.encodeV1(
                rawChannel = XiaomiSpp.V1_CH_MASS,
                opCode = XiaomiSpp.V1_OP_SEND,
                frameSerial = frameCounter,
                dataType = XiaomiSpp.V1_DATA_ENCRYPTED,
                payload = enc,
            )
            frameCounter = (frameCounter + 1) and 0xff
            return connection.write(frame)
        }
    }

    private fun decryptV1(payload: ByteArray): ByteArray {
        val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put(decryptionNonce)
            .putInt(0)
            .putInt(0)
            .array()
        return XiaomiCrypto.aesCcmDecrypt(decryptionKey, nonce, payload)
    }

    private fun sendClock() {
        val now = Calendar.getInstance()
        val tz = TimeZone.getDefault()
        val is24 = DateFormat.is24HourFormat(appContext)
        val zoneQuarter = ((now.get(Calendar.ZONE_OFFSET) / 1000) / 60) / 15
        val dstQuarter = ((now.get(Calendar.DST_OFFSET) / 1000) / 60) / 15
        val ok = sendCommand(
            XiaomiCommands.systemClock(
                year = now.get(Calendar.YEAR),
                month = now.get(Calendar.MONTH) + 1,
                day = now.get(Calendar.DAY_OF_MONTH),
                hour = now.get(Calendar.HOUR_OF_DAY),
                minute = now.get(Calendar.MINUTE),
                second = now.get(Calendar.SECOND),
                millisecond = now.get(Calendar.MILLISECOND),
                zoneOffsetQuarterHours = zoneQuarter,
                dstOffsetQuarterHours = dstQuarter,
                timezoneName = tz.id,
                isNot24Hour = !is24,
            ),
        )
        log("时间同步（${if (ok) "已下发" else "下发失败"}）：${tz.id}")
    }

    // ------------------------------------------------------------------
    // 命令分发
    // ------------------------------------------------------------------

    private fun handleCommandBytes(bytes: ByteArray) {
        val pb = PbReader(bytes)
        when (pb.int(1)) {
            XiaomiCommands.TYPE_AUTH -> handleAuth(pb)
            XiaomiCommands.TYPE_SYSTEM -> handleSystem(pb)
            XiaomiCommands.TYPE_NOTIFICATION -> handleNotification(pb)
            XiaomiCommands.TYPE_HEALTH -> handleHealth(pb)
            XiaomiCommands.TYPE_WEATHER -> handleWeather(pb)
            XiaomiCommands.TYPE_SCHEDULE -> handleSchedule(pb)
            XiaomiCommands.TYPE_MUSIC -> handleMusic(pb)
            XiaomiCommands.TYPE_WATCHFACE -> handleWatchface(pb)
            XiaomiCommands.TYPE_THIRDPARTY_APP -> handleThirdpartyApp(pb)
            XiaomiCommands.TYPE_DATA_UPLOAD -> handleDataUpload(pb)
            else -> log("未处理的小米命令 type=${pb.int(1)} subtype=${pb.int(2)}")
        }
    }

    private fun handleSystem(pb: PbReader) {
        val subtype = pb.int(2)
        val sys = pb.message(4)
        when (subtype) {
            XiaomiCommands.SYS_BATTERY -> {
                val battery = sys?.message(2)?.message(1) ?: return
                val level = battery.int(1)
                if (level in 0..100) _battery.value = level
            }

            XiaomiCommands.SYS_DEVICE_INFO -> {
                val info = sys?.message(3) ?: return
                log("设备信息：型号=${info.stringOrEmpty(4)} 固件=${info.stringOrEmpty(2)} SN=${info.stringOrEmpty(1)}")
            }

            XiaomiCommands.SYS_DEVICE_STATE_GET, XiaomiCommands.SYS_DEVICE_STATE -> {
                val basic = sys?.message(48)
                if (basic != null) {
                    val level = basic.int(2)
                    if (level in 1..100) _battery.value = level
                }
                val state = sys?.message(49)
                if (state != null) {
                    // DeviceState 只有充电/佩戴/睡眠状态，没有电量
                    log("设备状态：充电=${state.int(1)} 佩戴=${state.int(2)} 睡眠=${state.int(3)}")
                }
            }

            XiaomiCommands.SYS_FIND_PHONE -> {
                val value = sys?.int(5) ?: 0
                val start = value == 0
                log(if (start) "手环请求查找手机" else "手环结束查找手机")
                _findPhoneEvents.tryEmit(start)
            }

            XiaomiCommands.SYS_FIND_WATCH -> {
                val value = sys?.int(5) ?: 0
                log("手环确认查找设备（$value）")
                if (value == 1) {
                    // 手环上点了「找到了」：停止振动
                    findWatchStopJob?.cancel()
                    findWatchStopJob = null
                    _findWatchActive.value = false
                }
            }
            XiaomiCommands.SYS_DISPLAY_ITEMS_GET -> handleDisplayItems(sys)
            XiaomiCommands.SYS_MISC_SETTING_GET -> {
                val setting = sys?.message(35)
                if (setting == null) {
                    log("系统杂项：当前固件不支持直接读取（无 system_setting 应答）")
                    return
                }
                val notif = setting.message(1)
                val autoScreen = notif?.int(1)
                val onlyLockscreen = notif?.int(2)
                val dndSync = setting.message(2)?.bool(1)
                val wearMode = setting.message(3)?.int(1)
                log("系统杂项：通知亮屏=${switcherLabel(autoScreen)} 仅锁屏=${switcherLabel(onlyLockscreen)} 勿扰同步=$dndSync 佩戴=$wearMode")
            }

            XiaomiCommands.SYS_GET_DND_MODE -> handleDnd(sys)
            XiaomiCommands.SYS_GET_WRIST_SCREEN -> handleWristScreen(sys?.message(7))
            XiaomiCommands.SYS_GET_APP_LAYOUT -> handleAppLayout(sys?.message(18))
            XiaomiCommands.SYS_GET_WIDGET_GROUP_LIST -> handleWidgetGroups(sys?.message(28))
            XiaomiCommands.SYS_GET_SUPPORT_WIDGET_LIST -> handleSupportWidgets(sys?.message(29))
            XiaomiCommands.SYS_SET_WIDGET_GROUP_LIST -> {
                log("小组件设置应答 status=${pb.int(100)}")
                refreshLater { XiaomiCommands.systemGetWidgetGroups() }
            }
            XiaomiCommands.SYS_GET_STORAGE_INFO -> {
                if (pb.int(100) != 0) {
                    log("存储信息：当前固件不支持查询（status=${pb.int(100)}）")
                    return
                }
                val storage = sys?.message(44) ?: return
                val info = XiaomiStorageInfo(storage.uint(1), storage.uint(2))
                _storageInfo.value = info
                log("存储信息：已用 ${info.usedBytes / 1024} KB / 共 ${info.totalBytes / 1024} KB")
            }

            XiaomiCommands.SYS_SET_WRIST_SCREEN,
            XiaomiCommands.SYS_SET_APP_LAYOUT,
            XiaomiCommands.SYS_MISC_SETTING_SET -> log("系统设置应答 subtype=$subtype status=${pb.int(100)}")
            XiaomiCommands.SYS_DND_MODE_SET -> {
                log("免打扰设置应答：status=${pb.int(100)}")
                refreshLater { XiaomiCommands.systemGetDndMode() }
            }
            else -> log("未处理的系统命令 subtype=$subtype")
        }
    }

    private fun handleNotification(pb: PbReader) {
        val subtype = pb.int(2)
        val notif = pb.message(9)
        when (subtype) {
            XiaomiCommands.NOTIF_CALL_REJECT -> {
                log("手环按了拒接")
                _callEvents.tryEmit(EVENT_CALL_REJECT)
            }

            XiaomiCommands.NOTIF_CALL_IGNORE -> {
                log("手环按了静音")
                _callEvents.tryEmit(EVENT_CALL_IGNORE)
            }

            XiaomiCommands.NOTIF_DISMISS -> {
                val count = notif?.message(4)?.messages(1)?.size ?: 0
                log("手环划掉了 $count 条通知")
            }

            XiaomiCommands.NOTIF_OPEN_ON_PHONE -> {
                // 手环返回 NotificationId{id=1, package=2, key=4}；key 常被截断成空，
                // 用下发时记的 id -> key 兜底。
                val request = notif?.message(2)
                val id = request?.int(1) ?: -1
                val remembered = openOnPhoneKeys[id]
                val pkg = request?.string(2)?.takeIf { it.isNotBlank() } ?: remembered?.first
                val key = request?.string(4)?.takeIf { it.isNotBlank() } ?: remembered?.second
                log("手环请求在手机上打开通知：${pkg ?: "未知应用"}")
                if (!pkg.isNullOrBlank() || !key.isNullOrBlank()) {
                    onOpenOnPhoneRequest?.invoke(pkg, key)
                }
            }
            XiaomiCommands.NOTIF_SCREEN_ON_GET -> {
                val enabled = notif?.bool(7) ?: true
                log("亮屏通知设置：$enabled")
                scope.launch { prefs.setXiaoScreenOnNotify(enabled) }
            }
            XiaomiCommands.NOTIF_CANNED_GET -> {
                val c = notif?.message(9)
                val replies = c?.strings(2)?.filter { it.isNotBlank() } ?: emptyList()
                val min = c?.int(1) ?: 0
                val max = c?.int(3) ?: 0
                if (max > 0) {
                    cannedMinReplies = min
                    cannedMaxReplies = max
                }
                log("快捷回复 ${replies.size} 条（min=$min max=$max）")
                if (replies.isNotEmpty() || c != null) {
                    scope.launch { prefs.setXiaoCannedMessages(replies) }
                }
            }
            XiaomiCommands.NOTIF_CALL_REPLY_SEND -> {
                val reply = notif?.message(12)
                val message = reply?.string(2)?.trim().orEmpty()
                val number = reply?.string(4)?.trim().orEmpty()
                if (message.isEmpty() || number.isEmpty()) {
                    log("手环快捷回复缺少号码或内容（number=${number.ifEmpty { "空" }} message=${message.ifEmpty { "空" }}）")
                    sendCommand(XiaomiCommands.notificationReplyAck(false))
                } else {
                    val ok = runCatching { onCallQuickReply?.invoke(number, message) ?: false }
                        .getOrDefault(false)
                    sendCommand(XiaomiCommands.notificationReplyAck(ok))
                    log("手环快捷回复 -> $number：${if (ok) "已发送" else "发送失败"}")
                }
            }

            XiaomiCommands.NOTIF_ICON_QUERY -> {
                val pkg = notif?.message(16)?.string(1)?.takeIf { it.isNotBlank() }
                if (pkg != null) {
                    pendingIconPackage = pkg
                    log("手环查询通知图标：$pkg")
                    sendCommand(XiaomiCommands.notificationIconReply(pkg))
                }
            }
            XiaomiCommands.NOTIF_ICON_REQUEST -> {
                val req = notif?.message(15)
                val status = req?.int(1) ?: -1
                val pixelFormat = req?.int(2) ?: -1
                val size = req?.int(3) ?: 0
                val pkg = pendingIconPackage
                if (status == 0 && pkg != null && size > 0) {
                    val bytes = buildIconBytes(pkg, pixelFormat, size)
                    if (bytes != null) {
                        val digest = MessageDigest.getInstance("MD5").digest(bytes)
                        pendingIconUpload = PendingWatchfaceUpload(
                            id = pkg, name = pkg, bytes = bytes, md5 = digest,
                        )
                        if (!sendCommand(
                                XiaomiCommands.dataUploadRequest(
                                    XiaomiCommands.UPLOAD_TYPE_NOTIFICATION_ICON,
                                    digest, bytes.size,
                                ),
                            )
                        ) {
                            pendingIconUpload = null
                        }
                    }
                }
            }

            else -> log("未处理的通知命令 subtype=$subtype")
        }
    }

    private fun handleHealth(pb: PbReader) {
        val subtype = pb.int(2)
        val health = pb.message(10)
        when (subtype) {
            XiaomiCommands.HEALTH_FETCH_TODAY, XiaomiCommands.HEALTH_FETCH_PAST -> {
                val raw = health?.bytes(2) ?: ByteArray(0)
                val ids = parseFileIds(raw)
                log("手环返回 ${ids.size} 个活动文件（${if (subtype == XiaomiCommands.HEALTH_FETCH_TODAY) "今日" else "历史"}）")
                fileIdResponses.trySend(subtype to ids)
            }

            XiaomiCommands.HEALTH_REALTIME_EVENT -> {
                val stats = health?.message(39) ?: return
                val steps = stats.int(1)
                val hr = stats.int(4)
                if (stats.has(1)) _steps.value = steps
                if (hr > 0) {
                    if (oneShot) {
                        if (hr > 10) {
                            _heartRate.value = hr
                            oneShot = false
                            hrRealtimeOn = false
                            sendCommand(XiaomiCommands.healthRealtimeStop())
                            statsStarted = false
                            log("单次心率测量结果：$hr bpm")
                            // 恢复步数用的实时上报
                            statsStarted = true
                            sendCommand(XiaomiCommands.healthRealtimeStart())
                        }
                    } else if (hrRealtimeOn) {
                        _heartRate.value = hr
                    }
                }
            }

            XiaomiCommands.HEALTH_SPO2_GET,
            XiaomiCommands.HEALTH_SPO2_SET,
            XiaomiCommands.HEALTH_HR_GET,
            XiaomiCommands.HEALTH_HR_SET,
            XiaomiCommands.HEALTH_STANDING_GET,
            XiaomiCommands.HEALTH_STANDING_SET,
            XiaomiCommands.HEALTH_STRESS_GET,
            XiaomiCommands.HEALTH_STRESS_SET,
            XiaomiCommands.HEALTH_GOAL_NOTIFICATION_GET,
            XiaomiCommands.HEALTH_GOAL_NOTIFICATION_SET,
            -> parseHealthSettings(pb, subtype, health)

            else -> log("未处理的健康命令 subtype=$subtype")
        }
    }

    // ------------------------------------------------------------------
    // 8 Pro 专属：健康 / 通知设置、菜单、闹钟、媒体 的解析
    // ------------------------------------------------------------------

    private fun handleDisplayItems(sys: PbReader?) {
        val items = sys?.message(10)?.messages(1)?.mapNotNull { item ->
            val code = item.string(1)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            XiaomiDisplayItem(
                code = code,
                name = item.string(2).orEmpty(),
                enabled = !item.bool(3),
                inMoreSection = item.bool(6),
                isSettings = item.int(4) == 1,
            )
        } ?: return
        log("读取到应用列表 ${items.size} 项")
        scope.launch { prefs.setXiaoDisplayItems(items) }
    }

    /** 免打扰：优先解析新固件 NightMode(23)，其次旧固件 DoNotDisturb(11)。 */
    private fun handleDnd(sys: PbReader?) {
        val nightMode = sys?.message(23)
        if (nightMode != null) {
            _dndSupported.value = true
            _dndModeBased.value = true
            val rawMode = nightMode.int(1)
            val mode = if (rawMode in XiaomiDndState.MODE_OFF..XiaomiDndState.MODE_TIMED) {
                rawMode
            } else {
                XiaomiDndState.MODE_OFF
            }
            val startMsg = nightMode.message(2)
            val endMsg = nightMode.message(3)
            val start = minuteOf(startMsg)
            val end = minuteOf(endMsg)
            log("免打扰：${dndModeLabel(mode)}" + if (startMsg != null && endMsg != null) {
                " ${"%02d:%02d".format(start / 60, start % 60)}–${"%02d:%02d".format(end / 60, end % 60)}"
            } else {
                ""
            })
            scope.launch {
                val savedStart = if (startMsg != null) start else prefs.xiaoDndStart.first()
                val savedEnd = if (endMsg != null) end else prefs.xiaoDndEnd.first()
                prefs.setXiaoDnd(mode, savedStart, savedEnd)
            }
            return
        }
        val dnd = sys?.message(11)
        if (dnd != null) {
            _dndSupported.value = true
            _dndModeBased.value = false
            val status = dnd.int(1)
            val mode = if (status == 0) XiaomiDndState.MODE_ALWAYS else XiaomiDndState.MODE_OFF
            log("免打扰（开关）：${if (mode == XiaomiDndState.MODE_ALWAYS) "开启" else "关闭"}（status=$status）")
            scope.launch {
                val current = prefs.xiaoDndStart.first() to prefs.xiaoDndEnd.first()
                prefs.setXiaoDnd(mode, current.first, current.second)
            }
            return
        }
        log("免打扰：手环没有返回 night_mode/dndStatus 数据（当前固件可能不支持）")
    }

    private fun dndModeLabel(mode: Int): String = when (mode) {
        XiaomiDndState.MODE_OFF -> "关闭"
        XiaomiDndState.MODE_SUNSET -> "日落自动"
        XiaomiDndState.MODE_TIMED -> "定时"
        XiaomiDndState.MODE_ALWAYS -> "全天开启"
        else -> "未知($mode)"
    }

    /** 抬腕亮屏（System.wristScreen = 7）。 */
    private fun handleWristScreen(r: PbReader?) {        if (r == null) {
            log("抬腕亮屏：当前固件不支持查询（无 wrist_screen 应答）")
            return
        }
        _wristSupported.value = true
        val mode = r.int(1)
        val start = minuteOf(r.message(2))
        val end = minuteOf(r.message(3))
        val sensitivity = r.int(4)
        log("抬腕亮屏：${wristModeLabel(mode)}${if (mode == 1) " $start–$end" else ""}，灵敏度=$sensitivity")
        scope.launch { prefs.setXiaoWristScreen(mode, start, end, sensitivity) }
    }

    /** 应用列表布局（System.appLayout = 18）：1 列表 / 2 宫格 / 4 图文宫格。 */
    private fun handleAppLayout(r: PbReader?) {
        if (r == null) return
        val layout = r.int(1)
        log("应用布局：$layout（支持=${r.int(2)}）")
        scope.launch { prefs.setXiaoAppLayout(layout) }
    }

    /** 表盘小组件组（System.widget_group_list = 28）：手环上几张「卡片」的内容。 */
    private fun handleWidgetGroups(r: PbReader?) {
        if (r == null) {
            log("小组件：当前固件不支持查询（无 widget_group_list 应答）")
            return
        }
        _widgetSupported.value = true
        val list = XiaomiWidgetGroupList.parse(r)
        log(
            "小组件组 ${list.groups.size} 组（上限 ${list.maxGroupNumber}，模板 ${list.supportGroupStyles}）：" +
                list.groups.joinToString(" | ") { g ->
                    "组${g.sequency}[style=${g.style}]: " + g.widgets.joinToString("、") { it.label }
                },
        )
        scope.launch { prefs.setXiaoWidgetGroups(list) }
    }

    /** 手环支持的小组件清单（GET_SUPPORT_WIDGET_LIST → System.widget_v2_list = 29）。 */
    private fun handleSupportWidgets(r: PbReader?) {
        if (r == null) {
            log("小组件支持列表：当前固件不支持查询（无 widget_v2_list 应答）")
            return
        }
        val list = r.messages(1).map { XiaomiWidget.parse(it) }
        log("小组件支持列表 ${list.size} 项")
        scope.launch { prefs.setXiaoSupportWidgets(list) }
    }

    private fun switcherLabel(value: Int?): String = when (value) {
        null -> "未知"
        1 -> "开"
        2 -> "关"
        else -> "无此功能($value)"
    }

    private fun wristModeLabel(mode: Int): String = when (mode) {
        0 -> "全天开"
        1 -> "定时开"
        2 -> "全天关"
        3 -> "智能"
        else -> "未知($mode)"
    }

    private fun minuteOf(r: PbReader?): Int {
        if (r == null) return 0
        return ((r.int(1) * 60 + r.int(2)) % 1440 + 1440) % 1440
    }

    private fun handleSchedule(pb: PbReader) {
        val subtype = pb.int(2)
        val schedule = pb.message(19)
        when (subtype) {
            XiaomiCommands.SCHED_ALARMS_GET -> handleAlarms(schedule?.message(1))

            XiaomiCommands.SCHED_ALARMS_CREATE,
            XiaomiCommands.SCHED_ALARMS_EDIT,
            XiaomiCommands.SCHED_ALARMS_DELETE,
            -> {
                log("闹钟操作应答 subtype=$subtype status=${pb.int(100)}")
                // 手环定稿后再拉一遍列表（新建/编辑后才有真实 id）
                scope.launch {
                    delay(500)
                    requestAlarms()
                }
            }

            XiaomiCommands.SCHED_SLEEP_MODE_GET -> {
                val sleepMode = schedule?.message(9) ?: return
                val enabled = sleepMode.bool(1)
                val sched = sleepMode.message(2)
                val start = minuteOf(sched?.message(1))
                val end = minuteOf(sched?.message(2))
                log("睡眠模式：${if (enabled) "开" else "关"} ${"%02d:%02d".format(start / 60, start % 60)}–${"%02d:%02d".format(end / 60, end % 60)}")
                scope.launch { prefs.setXiaoSleepMode(enabled, start, end) }
            }

            XiaomiCommands.SCHED_REMINDERS_GET -> handleReminders(schedule?.message(10))

            XiaomiCommands.SCHED_REMINDERS_CREATE,
            XiaomiCommands.SCHED_REMINDERS_EDIT,
            XiaomiCommands.SCHED_REMINDERS_DELETE,
            -> {
                log("日程提醒操作应答 subtype=$subtype status=${pb.int(100)}")
                // 新建后手环才给真实 id，等一下再拉一遍列表。
                scope.launch {
                    delay(600)
                    requestReminders()
                }
            }

            XiaomiCommands.SCHED_WORLD_CLOCKS_GET -> {
                val list = schedule?.message(11)
                if (list == null) {
                    log("世界时钟：手环没有返回 worldClocks 字段（当前固件可能不支持）")
                    return
                }
                _worldClockSupported.value = true
                val codes = list.strings(1).mapNotNull { XiaomiWorldClockCatalog.normalize(it) }
                log("手环世界时钟：${if (codes.isEmpty()) "无" else codes.joinToString("、")}")
                scope.launch { prefs.setXiaoWorldClocks(codes) }
            }

            XiaomiCommands.SCHED_WORLD_CLOCKS_SET -> {
                val worldStatus = schedule?.int(13) ?: 0
                log("世界时钟设置应答 status=${pb.int(100)} worldClockStatus=$worldStatus")
                scope.launch {
                    delay(600)
                    requestWorldClocks()
                }
            }

            XiaomiCommands.SCHED_SLEEP_MODE_SET -> log("睡眠模式设置应答 status=${pb.int(100)}")
            else -> log("未处理的日程命令 subtype=$subtype")
        }
    }

    private fun handleAlarms(alarmsMsg: PbReader?) {
        val max = alarmsMsg?.int(2) ?: 10
        val list = alarmsMsg?.messages(1)?.mapNotNull { alarm ->
            val id = alarm.int(1)
            val details = alarm.message(2) ?: return@mapNotNull null
            val time = details.message(2)
            XiaomiAlarm(
                id = id,
                hour = time?.int(1)?.coerceIn(0, 23) ?: 0,
                minute = time?.int(2)?.coerceIn(0, 59) ?: 0,
                repeatMode = details.int(3),
                repeatFlags = details.int(4),
                enabled = details.bool(5),
                smart = details.int(7) == XiaomiAlarm.SMART_ON,
            )
        }?.sortedBy { it.id } ?: emptyList()
        log("读取到手环闹钟 ${list.size} 个（上限 $max）")
        scope.launch {
            prefs.setXiaoAlarmMax(max)
            prefs.setXiaoAlarms(list)
        }
    }

    private fun handleReminders(remindersMsg: PbReader?) {
        val max = remindersMsg?.int(2)?.takeIf { it > 0 } ?: 10
        val list = remindersMsg?.messages(1)?.mapNotNull { reminder ->
            val id = reminder.int(1)
            val details = reminder.message(2) ?: return@mapNotNull null
            val date = details.message(1)
            val time = details.message(2)
            XiaomiReminder(
                id = id,
                year = date?.int(1) ?: 0,
                month = date?.int(2) ?: 0,
                day = date?.int(3) ?: 0,
                hour = time?.int(1)?.coerceIn(0, 23) ?: 0,
                minute = time?.int(2)?.coerceIn(0, 59) ?: 0,
                repeatMode = details.int(3),
                repeatFlags = details.int(4),
                title = details.string(5) ?: "",
            )
        }?.sortedBy { it.id } ?: emptyList()
        log("读取到手环日程提醒 ${list.size} 条（上限 $max）")
        scope.launch {
            prefs.setXiaoReminderMax(max)
            prefs.setXiaoReminders(list)
        }
    }

    private fun handleMusic(pb: PbReader) {
        val subtype = pb.int(2)
        when (subtype) {
            XiaomiCommands.MUSIC_GET -> {
                log("手环请求当前媒体状态")
                if (mediaBridge == null) {
                    scope.launch {
                        if (runCatching { prefs.xiaoMusicEnabled.first() }.getOrDefault(true)) startMediaBridge()
                    }
                } else {
                    mediaBridge?.refresh()
                }
            }

            XiaomiCommands.MUSIC_BUTTON -> {
                val key = pb.message(20)?.message(2)
                val code = key?.int(1) ?: 0
                val volume = key?.int(2) ?: 0
                log("手环媒体按键 $code" + if (code == 5) "（音量 $volume）" else "")
                mediaBridge?.handleBandKey(code, volume) ?: log("媒体控制未开启，忽略按键")
            }

            XiaomiCommands.MUSIC_SEND -> { /* 手环对我们状态包的应答，不处理 */ }
            else -> log("未处理的媒体命令 subtype=$subtype")
        }
    }

    private fun handleWatchface(pb: PbReader) {
        val subtype = pb.int(2)
        val wf = pb.message(6)
        when (subtype) {
            XiaomiCommands.WF_LIST -> {
                val list = wf?.message(1)?.messages(1)?.mapNotNull { info ->
                    val id = info.string(1)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    XiaomiWatchfaceInfo(
                        id = id,
                        name = info.string(2)?.takeIf { it.isNotBlank() } ?: id,
                        active = info.bool(3),
                        canDelete = info.bool(4),
                    )
                } ?: emptyList()
                val activeName = list.firstOrNull { it.active }?.name ?: "无"
                log(
                    "读取到手环表盘 ${list.size} 个（当前：$activeName）。明细：" +
                        list.joinToString { "${it.id}/${it.name}${if (it.active) "*" else ""}" },
                )
                scope.launch { prefs.setXiaoWatchfaces(list) }
            }

            XiaomiCommands.WF_SET -> {
                log("切换表盘应答 ack=${wf?.int(4)}")
                scope.launch {
                    delay(700)
                    requestWatchfaces()
                }
            }

            XiaomiCommands.WF_DELETE -> {
                log("删除表盘应答 ack=${wf?.int(4)}")
                scope.launch {
                    delay(700)
                    requestWatchfaces()
                }
            }

            XiaomiCommands.WF_INSTALL -> {
                val status = wf?.int(5) ?: -1
                val pending = pendingWatchfaceUpload
                if (pending == null) {
                    log("收到表盘安装应答但没有待安装文件（status=$status）")
                    return
                }
                if (status != 0) {
                    failPendingWatchface("手环拒绝安装（status=$status）")
                    return
                }
                log("表盘安装已获准，开始上传 ${pending.bytes.size} 字节")
                if (!sendCommand(
                        XiaomiCommands.dataUploadRequest(
                            XiaomiCommands.UPLOAD_TYPE_WATCHFACE,
                            pending.md5,
                            pending.bytes.size,
                        ),
                    )
                ) {
                    failPendingWatchface("数据上传请求发送失败")
                }
            }

            else -> log("未处理的表盘命令 subtype=$subtype")
        }
    }

    private fun handleDataUpload(pb: PbReader) {
        val subtype = pb.int(2)
        when (subtype) {
            XiaomiCommands.UPLOAD_START -> {
                val kind = when {
                    pendingWatchfaceUpload != null -> UploadKind.WATCHFACE
                    pendingIconUpload != null -> UploadKind.ICON
                    pendingAppUpload != null -> UploadKind.APP
                    else -> null
                }
                val pending = pendingWatchfaceUpload ?: pendingIconUpload ?: pendingAppUpload
                if (pending == null || kind == null) {
                    log("收到上传应答但没有待上传文件")
                    return
                }
                val ack = pb.message(24)?.message(2)
                if (ack == null) {
                    when (kind) {
                        UploadKind.ICON -> {
                            pendingIconUpload = null
                            log("图标上传被手环拒绝（应答为空）")
                        }
                        UploadKind.APP -> failPendingApp("上传应答为空")
                        UploadKind.WATCHFACE -> failPendingWatchface("上传应答为空")
                    }
                    return
                }
                val unknown2 = ack.int(2)
                val resume = ack.int(4)
                val chunkSize = if (ack.has(5)) ack.int(5) else 2048
                if (unknown2 != 0 || resume != 0 || chunkSize <= 4) {
                    when (kind) {
                        UploadKind.ICON -> {
                            pendingIconUpload = null
                            log("图标上传被手环拒绝（unknown2=$unknown2 resume=$resume chunk=$chunkSize）")
                        }
                        UploadKind.APP -> failPendingApp(
                            "手环不接受上传（unknown2=$unknown2 resume=$resume chunk=$chunkSize）",
                        )
                        UploadKind.WATCHFACE -> failPendingWatchface(
                            "手环不接受上传（unknown2=$unknown2 resume=$resume chunk=$chunkSize）",
                        )
                    }
                    return
                }
                log("上传已就绪：分片大小 $chunkSize 字节")
                when (kind) {
                    UploadKind.WATCHFACE -> startWatchfaceUpload(pending, chunkSize)
                    UploadKind.ICON -> startIconUpload(pending, chunkSize)
                    UploadKind.APP -> startAppUpload(pending, chunkSize)
                }
            }

            else -> log("未处理的数据上传命令 subtype=$subtype")
        }
    }

    private fun parseHealthSettings(pb: PbReader, subtype: Int, health: PbReader?) {
        when (subtype) {
            XiaomiCommands.HEALTH_SPO2_GET -> {
                val spo2 = health?.message(7) ?: return
                val allDay = spo2.bool(2)
                val low = spo2.message(4)?.let { if (it.bool(1)) it.int(2) else 0 } ?: 0
                log("血氧配置：全天=${if (allDay) "开" else "关"} 低血氧提醒=${if (low > 0) "$low%" else "关"}")
                scope.launch { prefs.setXiaoSpo2(allDay, low) }
            }

            XiaomiCommands.HEALTH_HR_GET -> {
                val hr = health?.message(8) ?: return
                val disabled = hr.bool(1)
                val interval = hr.int(2)
                val alarmHigh = if (hr.bool(3)) hr.int(4) else 0
                val alarmLow = hr.message(8)?.let { if (it.bool(1)) it.int(2) else 0 } ?: 0
                val advanced = hr.message(5)?.bool(1) ?: false
                val breathing = hr.int(9) != 2
                hrConfig = XiaomiHeartRateConfig(disabled, interval, advanced, breathing, alarmHigh, alarmLow)
                log("心率配置：${if (disabled) "关闭" else if (interval == 0) "智能" else "${interval} 分钟"}，高精度睡眠=${if (advanced) "开" else "关"} 睡眠呼吸质量=${if (breathing) "开" else "关"}，高提醒=$alarmHigh 低提醒=$alarmLow")
                scope.launch { prefs.setXiaoHeartRate(disabled, interval, advanced, breathing) }
            }

            XiaomiCommands.HEALTH_STANDING_GET -> {
                val sr = health?.message(9) ?: return
                val enabled = sr.bool(1)
                val start = minuteOf(sr.message(2))
                val end = minuteOf(sr.message(3))
                val dnd = sr.bool(4)
                val dndStart = minuteOf(sr.message(6))
                val dndEnd = minuteOf(sr.message(7))
                log("久坐提醒：${if (enabled) "开" else "关"} $start–$end，免打扰=$dnd")
                scope.launch { prefs.setXiaoStanding(enabled, start, end, dnd, dndStart, dndEnd) }
            }

            XiaomiCommands.HEALTH_STRESS_GET -> {
                val stress = health?.message(10) ?: return
                val allDay = stress.bool(1)
                val relax = stress.message(2)?.bool(1) ?: false
                log("压力监测：全天=${if (allDay) "开" else "关"} 放松提醒=${if (relax) "开" else "关"}")
                scope.launch { prefs.setXiaoStress(allDay, relax) }
            }

            XiaomiCommands.HEALTH_GOAL_NOTIFICATION_GET -> {
                val goal = health?.message(13) ?: return
                val enabled = goal.bool(1)
                log("达标通知：${if (enabled) "开" else "关"}")
                scope.launch { prefs.setXiaoGoalNotify(enabled) }
            }

            XiaomiCommands.HEALTH_SPO2_SET,
            XiaomiCommands.HEALTH_HR_SET,
            XiaomiCommands.HEALTH_STANDING_SET,
            XiaomiCommands.HEALTH_STRESS_SET,
            XiaomiCommands.HEALTH_GOAL_NOTIFICATION_SET,
            -> log("健康设置应答 subtype=$subtype status=${pb.int(100)}")
        }
    }

    private fun parseFileIds(raw: ByteArray): List<XiaomiActivity.FileId> {
        if (raw.isEmpty() || raw.size % 7 != 0) {
            if (raw.isNotEmpty()) log("活动文件 ID 长度 ${raw.size} 不是 7 的倍数，忽略")
            return emptyList()
        }
        val out = ArrayList<XiaomiActivity.FileId>(raw.size / 7)
        var offset = 0
        while (offset + 7 <= raw.size) {
            val id = XiaomiActivity.FileId.from(raw, offset)
            if (id != null && !(id.timestampSeconds == 0L && id.version == 0)) {
                out.add(id)
            }
            offset += 7
        }
        return out
    }

    // ------------------------------------------------------------------
    // 心率
    // ------------------------------------------------------------------

    suspend fun startRealtimeHeartRate(): Boolean {
        if (!_authenticated.value) {
            log("开始实时心率失败：会话未认证")
            return false
        }
        hrRealtimeOn = true
        oneShot = false
        statsStarted = true
        sendCommand(XiaomiCommands.healthRealtimeStart())
        log("已开始实时心率")
        return true
    }

    suspend fun stopRealtimeHeartRate(): Boolean {
        if (!_authenticated.value) return false
        hrRealtimeOn = false
        oneShot = false
        statsStarted = false
        sendCommand(XiaomiCommands.healthRealtimeStop())
        log("已停止实时心率")
        return true
    }

    suspend fun measureOnce(): Boolean {
        if (!_authenticated.value) {
            log("单次测量失败：会话未认证")
            return false
        }
        oneShot = true
        hrRealtimeOn = false
        statsStarted = true
        sendCommand(XiaomiCommands.healthRealtimeStart())
        log("已触发单次测量（等待手环上报心率）")
        return true
    }

    fun clearHeartRate() {
        _heartRate.value = null
    }

    // ------------------------------------------------------------------
    // 通知 / 来电
    // ------------------------------------------------------------------

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.ROOT).format(Date())

    suspend fun sendNotification(
        appName: String,
        title: String,
        body: String,
        alertCategory: Int = Notify.ALERT_CATEGORY_CUSTOM_HUAMI,
        packageName: String? = null,
        key: String? = null,
    ): Boolean {
        if (!_authenticated.value) {
            log("发送通知失败：会话未认证")
            return false
        }
        val id = notificationIdCounter++
        // 带上 key + openOnPhone，手环的通知详情里才会出现「在手机上打开」。
        if (key != null) {
            openOnPhoneKeys[id] = (packageName ?: "") to key
            if (openOnPhoneKeys.size > OPEN_ON_PHONE_CACHE) {
                openOnPhoneKeys.keys.minOrNull()?.let { openOnPhoneKeys.remove(it) }
            }
        }
        val ok = sendCommand(
            XiaomiCommands.notificationSend(
                packageName = packageName ?: "com.mibandhub.app",
                appName = appName,
                title = title,
                body = body,
                timestamp = timestamp(),
                id = id,
                key = key,
                openOnPhone = key != null,
            ),
        )
        log("发送通知 -> $appName / $title（${if (ok) "已写入" else "写入失败"}）")
        return ok
    }

    suspend fun sendIncomingCall(caller: String): Boolean {
        if (!_authenticated.value) {
            log("来电页下发失败：会话未认证")
            return false
        }
        val name = caller.trim().ifBlank { "来电" }
        val ok = sendCommand(
            XiaomiCommands.notificationSend(
                packageName = "phone",
                appName = "phone",
                title = name,
                body = "",
                timestamp = timestamp(),
                id = 0,
                isCall = true,
                repliesAllowed = false,
            ),
        )
        log("来电页已下发 -> $name（${if (ok) "成功" else "失败"}）")
        return ok
    }

    suspend fun stopIncomingCall() {
        if (!_authenticated.value) return
        sendCommand(XiaomiCommands.notificationDismiss(listOf(XiaomiCommands.DismissId(0, "phone"))))
        log("来电页已结束")
    }

    // ------------------------------------------------------------------
    // 电量
    // ------------------------------------------------------------------

    suspend fun refreshBattery() {
        if (!_authenticated.value) return
        sendCommand(XiaomiCommands.systemGet(XiaomiCommands.SYS_BATTERY))
        sendCommand(XiaomiCommands.systemGet(XiaomiCommands.SYS_DEVICE_STATE_GET))
    }

    private fun handleWeather(pb: PbReader) {
        val subtype = pb.int(2)
        val weather = pb.message(12)
        when (subtype) {
            XiaomiWeather.CMD_REQUEST_CONDITIONS -> {
                val loc = weather?.message(5)
                log("手环请求天气（${loc?.stringOrEmpty(2)?.ifBlank { "当前位置" } ?: "当前位置"}）")
                val spec = lastWeatherSpec
                if (spec != null) {
                    sendWeatherCommands(spec)
                } else {
                    // 还没取过天气：让同步管理器去取一次，取到后会自动 pushWeather 回来
                    com.mibandhub.app.service.WeatherSyncManager.refresh(appContext, force = true)
                }
            }

            XiaomiWeather.CMD_SET_CURRENT, XiaomiWeather.CMD_UPDATE_DAILY_FORECAST,
            XiaomiWeather.CMD_ADD_LOCATION, XiaomiWeather.CMD_SET_LOCATIONS,
            XiaomiWeather.CMD_SET_WEATHER_PREFS,
            -> log("天气命令应答（subtype=$subtype status=${pb.int(100)}）")

            XiaomiWeather.CMD_GET_LOCATIONS -> log("手环天气城市列表应答（status=${pb.int(100)}）")
            else -> log("未处理的天气命令 subtype=$subtype")
        }
    }

    private fun sendWeatherCommands(spec: Weather.Spec): Boolean {
        var ok = true
        ok = sendCommand(XiaomiWeather.addLocation(spec)) && ok
        ok = sendCommand(XiaomiWeather.setLocations(spec)) && ok
        ok = sendCommand(XiaomiWeather.currentConditions(spec)) && ok
        ok = sendCommand(XiaomiWeather.dailyForecast(spec)) && ok
        return ok
    }

    // ------------------------------------------------------------------
    // 8 Pro 专属：查找手环 / 闹钟 / 手环设置 / 菜单 / 媒体控制
    // ------------------------------------------------------------------

    fun startFindWatch() {
        if (!_authenticated.value) {
            log("查找手环失败：会话未认证")
            return
        }
        if (_findWatchActive.value) return
        _findWatchActive.value = true
        sendCommand(XiaomiCommands.systemFindDevice(0))
        log("已让手环振动（查找手环）")
        findWatchStopJob?.cancel()
        findWatchStopJob = scope.launch {
            delay(30_000)
            if (_findWatchActive.value) {
                log("查找手环 30 秒未手动停止，自动结束")
                stopFindWatch()
            }
        }
    }

    fun stopFindWatch() {
        if (!_findWatchActive.value) return
        findWatchStopJob?.cancel()
        findWatchStopJob = null
        _findWatchActive.value = false
        sendCommand(XiaomiCommands.systemFindDevice(1))
        log("已停止查找手环")
    }

    fun requestAlarms() {
        sendCommand(XiaomiCommands.scheduleGetAlarms())
        log("请求手环闹钟列表")
    }

    fun createAlarm(alarm: XiaomiAlarm) {
        if (!_authenticated.value) {
            log("新建闹钟失败：会话未认证")
            return
        }
        sendCommand(XiaomiCommands.scheduleCreateAlarm(alarm))
        log("新建闹钟 ${alarm.timeLabel}（${alarm.repeatSummary}）")
        scope.launch {
            delay(700)
            requestAlarms()
        }
    }

    fun updateAlarm(alarm: XiaomiAlarm) {
        if (!_authenticated.value) {
            log("修改闹钟失败：会话未认证")
            return
        }
        if (alarm.id < 0) {
            createAlarm(alarm)
            return
        }
        sendCommand(XiaomiCommands.scheduleEditAlarm(alarm))
        log("修改闹钟 #${alarm.id} -> ${alarm.timeLabel}（${alarm.repeatSummary}）")
        scope.launch {
            delay(700)
            requestAlarms()
        }
    }

    fun deleteAlarm(id: Int) {
        if (!_authenticated.value) {
            log("删除闹钟失败：会话未认证")
            return
        }
        sendCommand(XiaomiCommands.scheduleDeleteAlarms(listOf(id)))
        log("删除闹钟 #$id")
        scope.launch {
            delay(700)
            requestAlarms()
        }
    }

    fun requestReminders() {
        sendCommand(XiaomiCommands.scheduleGetReminders())
        log("请求手环日程提醒列表")
    }

    fun requestWorldClocks() {
        sendCommand(XiaomiCommands.scheduleGetWorldClocks())
        log("请求手环世界时钟列表")
    }

    suspend fun applyXiaoWorldClocks(codes: List<String>) {
        val normalized = codes.mapNotNull { XiaomiWorldClockCatalog.normalize(it) }.distinct()
        prefs.setXiaoWorldClocks(normalized)
        if (!_authenticated.value) {
            log("世界时钟设置已保存，连接手环后生效")
            return
        }
        val ok = sendCommand(XiaomiCommands.scheduleSetWorldClocks(normalized))
        log("世界时钟 -> ${if (normalized.isEmpty()) "清空" else normalized.joinToString("、")}（${if (ok) "已下发" else "下发失败"}）")
        if (ok) {
            scope.launch {
                delay(700)
                requestWorldClocks()
            }
        }
    }

    suspend fun applyXiaoDnd(mode: Int, startMinute: Int, endMinute: Int) {
        prefs.setXiaoDnd(mode, startMinute, endMinute)
        if (!_authenticated.value) {
            log("免打扰设置已保存，连接手环后生效")
            return
        }
        val ok = if (_dndModeBased.value) {
            sendCommand(XiaomiCommands.systemSetDndMode(mode, startMinute, endMinute))
        } else {
            sendCommand(XiaomiCommands.systemSetDndStatus(mode != XiaomiDndState.MODE_OFF))
        }
        refreshLater { XiaomiCommands.systemGetDndMode() }
        log("免打扰 -> ${dndModeLabel(mode)}（${if (ok) "已下发" else "下发失败"}）")
    }

    fun createReminder(reminder: XiaomiReminder) {
        if (!_authenticated.value) {
            log("新建日程提醒失败：会话未认证")
            return
        }
        sendCommand(XiaomiCommands.scheduleCreateReminder(reminder))
        log("新建日程提醒「${reminder.title}」${reminder.whenLabel}（${reminder.repeatSummary}）")
        scope.launch {
            delay(700)
            requestReminders()
        }
    }

    fun updateReminder(reminder: XiaomiReminder) {
        if (!_authenticated.value) {
            log("修改日程提醒失败：会话未认证")
            return
        }
        if (reminder.id < 0) {
            createReminder(reminder)
            return
        }
        sendCommand(XiaomiCommands.scheduleEditReminder(reminder))
        log("修改日程提醒 #${reminder.id} -> ${reminder.whenLabel}（${reminder.repeatSummary}）")
        scope.launch {
            delay(700)
            requestReminders()
        }
    }

    fun deleteReminder(id: Int) {
        if (!_authenticated.value) {
            log("删除日程提醒失败：会话未认证")
            return
        }
        sendCommand(XiaomiCommands.scheduleDeleteReminders(listOf(id)))
        log("删除日程提醒 #$id")
        scope.launch {
            delay(700)
            requestReminders()
        }
    }

    suspend fun applyXiaoHeartRate(
        disabled: Boolean,
        intervalMinutes: Int,
        advancedMonitoring: Boolean,
        breathingScoreOn: Boolean,
    ) {
        prefs.setXiaoHeartRate(disabled, intervalMinutes, advancedMonitoring, breathingScoreOn)
        hrConfig = hrConfig.copy(
            disabled = disabled,
            intervalMinutes = intervalMinutes,
            advancedMonitoring = advancedMonitoring,
            breathingScoreOn = breathingScoreOn,
        )
        if (!_authenticated.value) {
            log("心率与睡眠监测设置已保存，连接手环后生效")
            return
        }
        val ok = sendCommand(
            XiaomiCommands.healthHeartRateSet(
                disabled = disabled,
                intervalMinutes = intervalMinutes,
                advancedMonitoring = advancedMonitoring,
                breathingScoreOn = breathingScoreOn,
                alarmHigh = hrConfig.alarmHigh,
                alarmLow = hrConfig.alarmLow,
            ),
        )
        refreshLater { XiaomiCommands.healthGet(XiaomiCommands.HEALTH_HR_GET) }
        val label = when {
            disabled -> "关闭"
            intervalMinutes == 0 -> "智能监测"
            else -> "$intervalMinutes 分钟"
        }
        log("心率配置 -> ${label}、高精度睡眠=${if (advancedMonitoring) "开" else "关"}、睡眠呼吸质量=${if (breathingScoreOn) "开" else "关"}（${if (ok) "已下发" else "下发失败"}）")
    }

    suspend fun applyXiaoSpo2(allDay: Boolean, lowAlertThreshold: Int) {
        prefs.setXiaoSpo2(allDay, lowAlertThreshold)
        if (!_authenticated.value) {
            log("血氧设置已保存，连接手环后生效")
            return
        }
        val ok = sendCommand(XiaomiCommands.healthSpo2Set(allDay, lowAlertThreshold))
        refreshLater { XiaomiCommands.healthGet(XiaomiCommands.HEALTH_SPO2_GET) }
        log("血氧监测 -> 全天${if (allDay) "开" else "关"}，低血氧提醒=${if (lowAlertThreshold > 0) "$lowAlertThreshold%" else "关"}（${if (ok) "已下发" else "下发失败"}）")
    }

    suspend fun applyXiaoStress(allDay: Boolean, relaxReminder: Boolean) {
        prefs.setXiaoStress(allDay, relaxReminder)
        if (!_authenticated.value) {
            log("压力设置已保存，连接手环后生效")
            return
        }
        val ok = sendCommand(XiaomiCommands.healthStressSet(allDay, relaxReminder))
        refreshLater { XiaomiCommands.healthGet(XiaomiCommands.HEALTH_STRESS_GET) }
        log("压力监测 -> 全天${if (allDay) "开" else "关"}，放松提醒${if (relaxReminder) "开" else "关"}（${if (ok) "已下发" else "下发失败"}）")
    }

    suspend fun applyXiaoGoalNotification(enabled: Boolean) {
        prefs.setXiaoGoalNotify(enabled)
        if (!_authenticated.value) {
            log("达标通知设置已保存，连接手环后生效")
            return
        }
        val ok = sendCommand(XiaomiCommands.healthGoalNotificationSet(enabled))
        refreshLater { XiaomiCommands.healthGet(XiaomiCommands.HEALTH_GOAL_NOTIFICATION_GET) }
        log("达标通知 -> ${if (enabled) "开" else "关"}（${if (ok) "已下发" else "下发失败"}）")
    }

    suspend fun applyXiaoScreenOnNotify(enabled: Boolean) {
        prefs.setXiaoScreenOnNotify(enabled)
        if (!_authenticated.value) {
            log("通知亮屏设置已保存，连接手环后生效")
            return
        }
        val ok = sendCommand(XiaomiCommands.notificationScreenOnSet(enabled))
        refreshLater { XiaomiCommands.notificationScreenOnGet() }
        log("收到通知点亮屏幕 -> ${if (enabled) "开" else "关"}（${if (ok) "已下发" else "下发失败"}）")
    }

    suspend fun applyXiaoStanding(
        enabled: Boolean,
        startMinute: Int,
        endMinute: Int,
        dnd: Boolean,
        dndStartMinute: Int,
        dndEndMinute: Int,
    ) {
        prefs.setXiaoStanding(enabled, startMinute, endMinute, dnd, dndStartMinute, dndEndMinute)
        if (!_authenticated.value) {
            log("久坐提醒设置已保存，连接手环后生效")
            return
        }
        val ok = sendCommand(
            XiaomiCommands.healthStandingReminderSet(
                enabled = enabled,
                startMinute = startMinute,
                endMinute = endMinute,
                dnd = dnd,
                dndStartMinute = dndStartMinute,
                dndEndMinute = dndEndMinute,
            ),
        )
        refreshLater { XiaomiCommands.healthGet(XiaomiCommands.HEALTH_STANDING_GET) }
        log("久坐提醒 -> ${if (enabled) "开" else "关"}（${if (ok) "已下发" else "下发失败"}）")
    }

    suspend fun applyXiaoSleepMode(enabled: Boolean, startMinute: Int, endMinute: Int) {
        prefs.setXiaoSleepMode(enabled, startMinute, endMinute)
        if (!_authenticated.value) {
            log("睡眠模式设置已保存，连接手环后生效")
            return
        }
        val ok = sendCommand(XiaomiCommands.scheduleSetSleepMode(enabled, startMinute, endMinute))
        refreshLater { XiaomiCommands.scheduleGetSleepMode() }
        log("睡眠模式 -> ${if (enabled) "开" else "关"}（${if (ok) "已下发" else "下发失败"}）")
    }

    suspend fun applyXiaoDisplayItems(items: List<XiaomiDisplayItem>) {
        prefs.setXiaoDisplayItems(items)
        if (!_authenticated.value) {
            log("应用列表设置已保存，连接手环后生效")
            return
        }
        val ok = sendCommand(XiaomiCommands.systemDisplayItemsSet(items))
        refreshLater { XiaomiCommands.systemDisplayItemsGet() }
        log("应用列表 -> ${items.count { it.enabled }}/${items.size} 项显示（${if (ok) "已下发" else "下发失败"}）")
    }

    suspend fun applyXiaoWristScreen(
        mode: Int,
        startMinute: Int,
        endMinute: Int,
        sensitivity: Int,
    ) {
        prefs.setXiaoWristScreen(mode, startMinute, endMinute, sensitivity)
        if (!_authenticated.value) {
            log("抬腕亮屏设置已保存，连接手环后生效")
            return
        }
        val ok = sendCommand(
            XiaomiCommands.systemSetWristScreen(mode, startMinute, endMinute, sensitivity),
        )
        refreshLater { XiaomiCommands.systemGetWristScreen() }
        log("抬腕亮屏 -> ${wristModeLabel(mode)}（${if (ok) "已下发" else "下发失败"}）")
    }

    suspend fun applyXiaoAppLayout(layout: Int) {
        prefs.setXiaoAppLayout(layout)
        if (!_authenticated.value) {
            log("应用布局设置已保存，连接手环后生效")
            return
        }
        val ok = sendCommand(XiaomiCommands.systemSetAppLayout(layout))
        refreshLater { XiaomiCommands.systemGetAppLayout() }
        log("应用布局 -> $layout（${if (ok) "已下发" else "下发失败"}）")
    }

    /**
     * 更新一张卡片（WidgetGroup）。
     *
     * 手环按「一组」收更新：payload 只带这一组、`full=false`、不带 config ——
     * 和 Mi Fitness 的 `WidgetGroupEditFragment.getUpdateWidgetGroupList` 一致。
     * 卡片模板的格子数固定（手环校验「widget 数 == 模板格子数」），格子内可以换功能，
     * 不能直接把格子删掉（删了整组会被回 status=3 SET_FAILED）。
     */
    suspend fun applyXiaoWidgetGroup(group: XiaomiWidgetGroup) {
        if (!_authenticated.value) {
            log("小组件设置已保存，连接手环后生效")
            return
        }
        val payload = XiaomiWidgetGroupList(groups = listOf(group), full = false)
        val ok = sendCommand(XiaomiCommands.systemSetWidgetGroups(payload))
        refreshLater { XiaomiCommands.systemGetWidgetGroups() }
        log(
            "小组件组 ${group.sequency} -> ${group.widgets.joinToString("、") { it.label }}" +
                "（${if (ok) "已下发" else "下发失败"}）",
        )
    }

    suspend fun applyXiaoMusicControl(enabled: Boolean) {
        prefs.setXiaoMusicEnabled(enabled)
        if (enabled && _authenticated.value) {
            startMediaBridge()
        } else if (!enabled) {
            stopMediaBridge()
        }
        log("手环媒体控制 -> ${if (enabled) "开" else "关"}")
    }

    fun mediaControl(action: String) {
        val bridge = mediaBridge
        if (bridge == null) {
            log("媒体控制未开启，忽略 $action")
            return
        }
        when (action) {
            "toggle" -> bridge.togglePlayPause()
            "prev" -> bridge.previous()
            "next" -> bridge.next()
        }
    }

    /** 设置下发后隔一会儿回读一次，以手环真实状态为准（手环不接受时界面跟着回退）。 */
    private fun refreshLater(command: () -> ByteArray) {
        scope.launch {
            delay(700)
            sendCommand(command())
        }
    }

    private fun startMediaBridge() {
        if (mediaBridge != null) return
        val bridge = XiaomiMediaBridge(
            context = appContext,
            sendCommand = ::sendCommand,
            log = ::log,
            onState = { state -> _mediaState.value = state },
        )
        mediaBridge = bridge
        bridge.start()
    }

    private fun stopMediaBridge() {
        mediaBridge?.stop()
        mediaBridge = null
        _mediaState.value = null
    }

    // ------------------------------------------------------------------
    // 8 Pro 专属：日历同步 / 快捷回复（Gadgetbridge xiaomi.proto）
    // ------------------------------------------------------------------

    /** 读取系统日历未来 30 天事件并下发到手环（type=12 subtype=1）。 */
    fun syncCalendarNow(): Boolean {
        val events = CalendarSyncManager.readUpcoming(appContext)
        val ok = sendCommand(XiaomiCommands.calendarSync(events))
        log("日历同步 -> ${events.size} 条事件（${if (ok) "已下发" else "下发失败"}）")
        return ok
    }

    /** 关闭日历同步：下发 disabled=true 清掉手环上的日程。 */
    fun disableCalendarSync(): Boolean {
        val ok = sendCommand(XiaomiCommands.calendarSync(emptyList(), disabled = true))
        log("日历同步已关闭（${if (ok) "已下发" else "下发失败"}）")
        return ok
    }

    /** 设置手环快捷回复短语（type=7 subtype=12），条数上限按手环 GET 回读值。 */
    fun applyXiaoCannedMessages(replies: List<String>): Boolean {
        val max = cannedMaxReplies.coerceAtLeast(1)
        val ok = sendCommand(
            XiaomiCommands.notificationCannedSet(replies.take(max), cannedMinReplies, max),
        )
        log("快捷回复 -> ${replies.size} 条（${if (ok) "已下发" else "下发失败"}）")
        return ok
    }

    // ------------------------------------------------------------------
    // 8 Pro 专属：表盘（列表 / 切换 / 删除 / 安装）
    // ------------------------------------------------------------------

    fun requestWatchfaces() {
        sendCommand(XiaomiCommands.watchfaceList())
        log("请求手环表盘列表")
    }

    fun setWatchface(id: String) {
        if (!_authenticated.value) {
            log("切换表盘失败：会话未认证")
            return
        }
        sendCommand(XiaomiCommands.watchfaceSet(id))
        log("切换表盘 -> $id")
    }

    fun deleteWatchface(id: String) {
        if (!_authenticated.value) {
            log("删除表盘失败：会话未认证")
            return
        }
        sendCommand(XiaomiCommands.watchfaceDelete(id))
        log("删除表盘 -> $id")
    }

    /**
     * 安装一个小米表盘文件（`5A A5` 容器）：
     * Watchface.installStart → 手环回 status=0 → DataUpload.request → 等手环给分片大小 →
     * 在数据通道（MASS）分片上传 → 切到新表盘 → 重新拉列表。
     */
    fun installXiaomiWatchface(file: XiaomiWatchfaceFile) {
        if (!_authenticated.value) {
            _watchfaceInstall.value = XiaomiWatchfaceInstallState(
                phase = XiaomiWatchfaceInstallPhase.FAILED,
                name = file.name,
                message = "会话未连接手环",
            )
            return
        }
        if (pendingWatchfaceUpload != null) {
            _watchfaceInstall.value = XiaomiWatchfaceInstallState(
                phase = XiaomiWatchfaceInstallPhase.FAILED,
                name = file.name,
                message = "已有表盘正在上传，等它结束再试",
            )
            return
        }
        val md5 = MessageDigest.getInstance("MD5").digest(file.bytes)
        pendingWatchfaceUpload = PendingWatchfaceUpload(file.id, file.name, file.bytes, md5)
        _watchfaceInstall.value = XiaomiWatchfaceInstallState(
            phase = XiaomiWatchfaceInstallPhase.PREPARING,
            name = file.name,
            message = "正在请求手环开始安装…",
        )
        if (!sendCommand(XiaomiCommands.watchfaceInstallStart(file.id, file.bytes.size))) {
            failPendingWatchface("安装请求发送失败")
            return
        }
        log("请求安装表盘「${file.name}」(id=${file.id}, ${file.bytes.size} 字节)")
    }

    /** 通用数据分片上传：表盘(type=16) 与通知图标(type=50) 共用同一 DataUpload 通道。 */
    private suspend fun uploadChunks(
        type: Int,
        pending: PendingWatchfaceUpload,
        chunkSize: Int,
        isCancelled: () -> Boolean,
        /** 每片在 [total,current] 前缀之外再扣掉的字节：表盘 4，快应用 6（对齐 OronBox）。 */
        sliceOverhead: Int = 4,
        /** 每片之间的强制间隔（毫秒）：快应用通道缓冲小，OronBox 有逐片 ACK 流控，这里用节流近似。 */
        sliceDelayMs: Long = 0,
        onProgress: (current: Int, total: Int) -> Unit,
    ): Int? {
        // 与 Gadgetbridge XiaomiDataUploadService.doUpload 同布局：
        // 00 | type | md5(16) | size(u32le) | bytes | crc32(u32le)
        val header = ByteBuffer.allocate(2 + 16 + 4 + pending.bytes.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(0.toByte())
            .put(type.toByte())
            .put(pending.md5)
            .putInt(pending.bytes.size)
            .put(pending.bytes)
        val crc = CRC32()
        crc.update(header.array(), 0, header.capacity())
        val payload = ByteBuffer.allocate(header.capacity() + 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(header.array())
            .putInt(crc.value.toInt())
            .array()

        // 每片 L2 包 = [total,current](4) + 数据，必须 ≤ 手环承诺的 slice；
        // OronBox 的预算是 slice-6（给 L2 通道/操作码留 2 字节），实测快应用
        // 通道按 slice-4 组包会被静默丢包（表盘 16 通道宽松，看不出来）。
        val partSize = chunkSize - sliceOverhead
        val totalParts = (payload.size + partSize - 1) / partSize
        onProgress(0, totalParts)
        for (i in 0 until totalParts) {
            if (isCancelled()) return null
            val start = i * partSize
            val end = minOf(start + partSize, payload.size)
            val chunk = ByteArray(4 + (end - start))
            chunk[0] = (totalParts and 0xff).toByte()
            chunk[1] = ((totalParts shr 8) and 0xff).toByte()
            val current = i + 1
            chunk[2] = (current and 0xff).toByte()
            chunk[3] = ((current shr 8) and 0xff).toByte()
            System.arraycopy(payload, start, chunk, 4, end - start)
            if (!sendMassChunk(chunk)) return -1
            onProgress(current, totalParts)
            // 给手环串口一点消化时间，避免连续刷包把对端缓冲打满
            if (sliceDelayMs > 0) delay(sliceDelayMs)
            else if (i % 16 == 15) delay(4)
        }
        return totalParts
    }

    /**
     * 安装一个第三方快应用（.rpk 包）：
     * ThirdpartyApp.PREPARE_INSTALL_APP（type=20 id=1，带包名/版本/大小）→ 手环回 READY →
     * DataUpload（type=64）分片上传 → 手环自动安装并回 REPORT_INSTALL_RESULT。
     * 与表盘安装（Watchface.installStart）不同源：prepare 的应答格式和收尾都在 type=20 上。
     */
    /** 查手环已装快应用列表（应答走 handleThirdpartyApp 的 THIRDPARTY_GET_LIST 分支）。 */
    fun queryInstalledXiaoApps() {
        if (!_authenticated.value) {
            log("查询快应用列表失败：会话未连接")
            return
        }
        log("查询手环已装快应用列表...")
        sendCommand(XiaomiCommands.thirdpartyGetInstalledList())
    }

    fun installXiaoApp(packageName: String, appName: String, versionCode: Long, bytes: ByteArray) {
        if (!_authenticated.value) {
            _appInstall.value = XiaomiWatchfaceInstallState(
                phase = XiaomiWatchfaceInstallPhase.FAILED,
                name = appName,
                message = "会话未连接手环",
            )
            return
        }
        if (pendingWatchfaceUpload != null || pendingIconUpload != null || pendingAppUpload != null) {
            _appInstall.value = XiaomiWatchfaceInstallState(
                phase = XiaomiWatchfaceInstallPhase.FAILED,
                name = appName,
                message = "有别的传输正在进行，等它结束再试",
            )
            return
        }
        val md5 = MessageDigest.getInstance("MD5").digest(bytes)
        pendingAppUpload = PendingWatchfaceUpload(packageName, appName, bytes, md5)
        _appInstall.value = XiaomiWatchfaceInstallState(
            phase = XiaomiWatchfaceInstallPhase.PREPARING,
            name = appName,
            message = "正在请求手环开始安装…",
        )
        if (!sendCommand(XiaomiCommands.thirdpartyPrepareInstall(packageName, versionCode, bytes.size))) {
            failPendingApp("安装请求发送失败")
            return
        }
        log("请求安装快应用「$appName」($packageName v$versionCode, ${bytes.size} 字节)")
    }

    /**
     * 快应用卸载（type=20 id=3，payload uninstall_request{package_name=1}）。
     * 手环静默执行、不回复 —— 成没成用 GET_INSTALLED_LIST 核对。
     */
    fun uninstallXiaoApp(packageName: String) {
        if (!_authenticated.value) {
            Log.i(TAG_DEBUG_APP, "卸载失败：会话未连接手环")
            return
        }
        log("卸载快应用 $packageName")
        sendCommand(XiaomiCommands.thirdpartyUninstall(packageName))
    }

    /** ThirdpartyApp（type=20）：快应用安装的 prepare 应答与安装结果。 */
    private fun handleThirdpartyApp(pb: PbReader) {
        val subtype = pb.int(2)
        val tpa = pb.message(22)
        when (subtype) {
            XiaomiCommands.THIRDPARTY_GET_LIST -> {
                val apps = tpa?.message(1)?.messages(1).orEmpty()
                if (apps.isEmpty()) {
                    Log.i(TAG_DEBUG_APP, "手环上没有已装快应用（或列表为空）")
                }
                apps.forEach { app ->
                    val name = app.string(5) ?: "?"
                    val pkg = app.string(1) ?: "?"
                    val ver = app.int(3)
                    val canRemove = app.bool(4)
                    Log.i(TAG_DEBUG_APP, "手环快应用：$name（$pkg v$ver，可卸载=$canRemove）")
                }
                log("读取到手环快应用 ${apps.size} 个")
            }

            XiaomiCommands.THIRDPARTY_PREPARE_INSTALL -> {
                val pending = pendingAppUpload
                if (pending == null) {
                    log("收到快应用安装应答但没有待安装文件")
                    return
                }
                val status = tpa?.message(3)?.int(1) ?: -1
                if (status != 0) {
                    failPendingApp("手环拒绝安装（${prepareStatusName(status)}）")
                    return
                }
                log("快应用安装已获准，开始上传 ${pending.bytes.size} 字节")
                if (!sendCommand(
                        XiaomiCommands.dataUploadRequest(
                            XiaomiCommands.UPLOAD_TYPE_THIRD_PARTY_APP,
                            pending.md5,
                            pending.bytes.size,
                        ),
                    )
                ) {
                    failPendingApp("数据上传请求发送失败")
                }
            }

            XiaomiCommands.THIRDPARTY_REPORT_RESULT -> {
                val code = tpa?.message(4)?.int(1) ?: -1
                val name = pendingAppUpload?.name ?: "快应用"
                appResultTimeoutJob?.cancel()
                appResultTimeoutJob = null
                pendingAppUpload = null
                if (code == 0) {
                    _appInstall.value = XiaomiWatchfaceInstallState(
                        phase = XiaomiWatchfaceInstallPhase.DONE,
                        percent = 100,
                        name = name,
                        message = "快应用「$name」已安装到手环",
                    )
                    log("快应用「$name」安装成功")
                } else {
                    _appInstall.value = XiaomiWatchfaceInstallState(
                        phase = XiaomiWatchfaceInstallPhase.FAILED,
                        name = name,
                        message = "手环返回安装失败（code=$code）",
                    )
                    log("快应用安装失败：code=$code")
                }
            }

            else -> {
                val payload = tpa?.dump() ?: "(无 payload)"
                log("未处理的快应用命令 subtype=$subtype payload=$payload")
                Log.i(TAG_DEBUG_APP, "ThirdpartyApp subtype=$subtype payload=$payload")
            }
        }
    }

    /** AppInstaller.Response.prepare_status 的可读名（枚举对照 wear_thirdparty_app.proto）。 */
    private fun prepareStatusName(status: Int): String = when (status) {
        1 -> "忙（BUSY）"
        2 -> "重复安装（DUPLICATED）"
        3 -> "存储不足（LOW_STORAGE）"
        4 -> "电量不足（LOW_BATTERY）"
        5 -> "不允许降级（DOWNGRADE）"
        6 -> "不支持此操作（OP_NOT_SUPPORT）"
        7 -> "超过数量上限（EXCEED_QUANTITY_LIMIT，8 Pro 上限 20 个快应用）"
        else -> "status=$status"
    }

    private fun startAppUpload(pending: PendingWatchfaceUpload, chunkSize: Int) {
        uploadJob?.cancel()
        uploadJob = scope.launch(Dispatchers.IO) {
            try {
                val totalParts = uploadChunks(
                    XiaomiCommands.UPLOAD_TYPE_THIRD_PARTY_APP,
                    pending,
                    chunkSize,
                    isCancelled = { pendingAppUpload == null },
                    onProgress = { current, total ->
                        val pct = if (total > 0) (current * 100) / total else 0
                        _appInstall.value = XiaomiWatchfaceInstallState(
                            phase = XiaomiWatchfaceInstallPhase.UPLOADING,
                            percent = pct,
                            name = pending.name,
                            message = "正在上传 $current/$total 片（$pct%）",
                        )
                    },
                )
                if (totalParts == null) return@launch
                if (totalParts < 0) {
                    failPendingApp("发送分片失败")
                    return@launch
                }
                _appInstall.value = XiaomiWatchfaceInstallState(
                    phase = XiaomiWatchfaceInstallPhase.APPLYING,
                    percent = 100,
                    name = pending.name,
                    message = "上传完成，手环安装中…",
                )
                log("快应用「${pending.name}」上传完成（${pending.bytes.size} 字节），等手环回安装结果")
                // 仪表：等 5 秒让最后的 ACK 到齐，看手环到底确认了多少包
                delay(5_000)
                log(
                    "ACK 仪表：已发 $sentSeqCount 个 V2 包，手环确认 " +
                        synchronized(ackedSeqs) { ackedSeqs.size } + " 个",
                )
                // 手环装完会主动回 REPORT_INSTALL_RESULT；60 秒没回就按超时失败处理
                appResultTimeoutJob = scope.launch {
                    delay(60_000)
                    if (pendingAppUpload != null) {
                        failPendingApp("手环 60 秒内没有回安装结果 —— 去手环应用列表确认一下是否实际装上了")
                    }
                }
            } catch (e: Exception) {
                failPendingApp("安装快应用失败：${e.message}")
            }
        }
    }

    private fun failPendingApp(message: String) {
        if (pendingAppUpload == null) return
        pendingAppUpload = null
        appResultTimeoutJob?.cancel()
        appResultTimeoutJob = null
        if (uploadJob?.isActive == true) uploadJob?.cancel()
        uploadJob = null
        _appInstall.value = XiaomiWatchfaceInstallState(
            phase = XiaomiWatchfaceInstallPhase.FAILED,
            message = message,
        )
        log("快应用安装失败：$message")
    }

    private fun startWatchfaceUpload(pending: PendingWatchfaceUpload, chunkSize: Int) {
        uploadJob?.cancel()
        uploadJob = scope.launch(Dispatchers.IO) {
            try {
                val totalParts = uploadChunks(
                    XiaomiCommands.UPLOAD_TYPE_WATCHFACE,
                    pending,
                    chunkSize,
                    isCancelled = { pendingWatchfaceUpload == null },
                ) { current, total ->
                    val pct = if (total > 0) (current * 100) / total else 0
                    _watchfaceInstall.value = XiaomiWatchfaceInstallState(
                        phase = XiaomiWatchfaceInstallPhase.UPLOADING,
                        percent = pct,
                        name = pending.name,
                        message = "正在上传 $current/$total 片（$pct%）",
                    )
                }
                if (totalParts == null) return@launch
                if (totalParts < 0) {
                    failPendingWatchface("发送分片失败")
                    return@launch
                }

                _watchfaceInstall.value = XiaomiWatchfaceInstallState(
                    phase = XiaomiWatchfaceInstallPhase.APPLYING,
                    percent = 100,
                    name = pending.name,
                    message = "上传完成，正在切换到新表盘…",
                )
                delay(1200)
                setWatchface(pending.id)
                delay(700)
                requestWatchfaces()
                pendingWatchfaceUpload = null
                _watchfaceInstall.value = XiaomiWatchfaceInstallState(
                    phase = XiaomiWatchfaceInstallPhase.DONE,
                    percent = 100,
                    name = pending.name,
                    message = "表盘「${pending.name}」已安装并切换",
                )
                log("表盘「${pending.name}」上传完成（${pending.bytes.size} 字节，$totalParts 片）")
            } catch (e: Exception) {
                failPendingWatchface("安装表盘失败：${e.message}")
            }
        }
    }

    private fun startIconUpload(pending: PendingWatchfaceUpload, chunkSize: Int) {
        uploadJob?.cancel()
        uploadJob = scope.launch(Dispatchers.IO) {
            try {
                val totalParts = uploadChunks(
                    XiaomiCommands.UPLOAD_TYPE_NOTIFICATION_ICON,
                    pending,
                    chunkSize,
                    isCancelled = { pendingIconUpload == null },
                ) { _, _ -> }
                pendingIconUpload = null
                if (totalParts == null || totalParts < 0) {
                    log("通知图标上传失败：${pending.name}")
                } else {
                    log("通知图标已上传：${pending.name}（${pending.bytes.size} 字节，$totalParts 片）")
                }
            } catch (e: Exception) {
                pendingIconUpload = null
                log("通知图标上传异常：${e.message}")
            }
        }
    }

    /** 按手环指定的 pixelFormat 把应用图标编码成原始像素字节（GB XiaomiBitmapUtils 移植）。 */
    private fun buildIconBytes(packageName: String, pixelFormat: Int, size: Int): ByteArray? {
        val drawable: Drawable = runCatching {
            appContext.packageManager.getApplicationIcon(packageName)
        }.getOrNull() ?: return null
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bmp))
        val bytes = ByteArrayOutputStream(size * size * 4 + 16)
        val swap = pixelFormat == 8
        for (y in 0 until size) {
            for (x in 0 until size) {
                val p = bmp.getPixel(x, y)
                val a = (p ushr 24) and 0xff
                val r = (p ushr 19) and 0x1f
                val g = (p ushr 10) and 0x3f
                val b = p and 0x1f
                when (pixelFormat) {
                    0, 1 -> {
                        val c565 = (r shl 11) or (g shl 5) or b
                        if (pixelFormat == 0) {
                            bytes.write(c565 and 0xff)
                            bytes.write((c565 ushr 8) and 0xff)
                        } else {
                            bytes.write((c565 ushr 8) and 0xff)
                            bytes.write(c565 and 0xff)
                        }
                    }
                    2, 3 -> {
                        // ARGB_8888 小端写 int：低字节在前 = B, G, R, A
                        bytes.write(b shl 3)
                        bytes.write(g shl 2)
                        bytes.write(r shl 3)
                        bytes.write(a)
                    }
                    7, 8 -> {
                        val c565 = ((if (swap) b else r) shl 11) or (g shl 5) or (if (swap) r else b)
                        bytes.write(c565 and 0xff)
                        bytes.write((c565 ushr 8) and 0xff)
                        bytes.write(a)
                    }
                    else -> return null
                }
            }
        }
        return bytes.toByteArray()
    }

    private fun failPendingWatchface(message: String) {
        if (pendingWatchfaceUpload == null) return
        pendingWatchfaceUpload = null
        if (uploadJob?.isActive == true) uploadJob?.cancel()
        uploadJob = null
        _watchfaceInstall.value = XiaomiWatchfaceInstallState(
            phase = XiaomiWatchfaceInstallPhase.FAILED,
            message = message,
        )
        log("表盘安装失败：$message")
    }

    // ------------------------------------------------------------------
    // 暂不支持的华米专属功能（保留手环上官方 App 设好的状态）
    // ------------------------------------------------------------------

    suspend fun pushWeather(spec: Weather.Spec): Boolean {
        if (!_authenticated.value) {
            log("天气下发失败：会话未认证")
            return false
        }
        lastWeatherSpec = spec
        val ok = sendWeatherCommands(spec)
        log("天气下发 -> ${spec.location} ${spec.currentTemp}°C ${spec.conditionText}：${if (ok) "成功" else "失败"}")
        return ok
    }

    suspend fun pushSleepSlots(
        bedMinutes: Int,
        wakeMinutes: Int,
        timezoneOffsetQuarterHours: Int,
    ): Boolean {
        log("小米手环 8 Pro 没有华米的日出/日落表盘槽，跳过睡眠借槽")
        return false
    }

    suspend fun applyMenuOrder(items: List<BandSettings.Item>): Boolean = unsupportedSetting("菜单顺序")

    suspend fun applyShortcutOrder(items: List<BandSettings.Item>): Boolean = unsupportedSetting("快捷方式")

    suspend fun applyWearLocation(left: Boolean): Boolean = unsupportedSetting("佩戴手")

    suspend fun applyDisplayOnLiftWrist(enabled: Boolean): Boolean = unsupportedSetting("抬腕亮屏")

    suspend fun applySwipeUnlock(enabled: Boolean): Boolean = unsupportedSetting("滑动解锁")

    suspend fun applyDisconnectAlert(enabled: Boolean): Boolean = unsupportedSetting("断开提醒")

    suspend fun applyGoalNotification(enabled: Boolean): Boolean = unsupportedSetting("达标提醒")

    suspend fun applyDnd(
        mode: BandSettings.DndMode,
        startMinute: Int,
        endMinute: Int,
    ): Boolean = unsupportedSetting("勿扰模式")

    suspend fun applyNightMode(
        mode: BandSettings.NightMode,
        startMinute: Int,
        endMinute: Int,
    ): Boolean = unsupportedSetting("夜间模式")

    suspend fun applyAutoHeartRate(minutes: Int): Boolean = unsupportedSetting("自动心率检测")

    private fun unsupportedSetting(name: String): Boolean {
        log("跳过「$name」下发：小米手环 8 Pro 暂不支持在 App 里改这项设置（保留手环当前设置）")
        return true
    }

    suspend fun installWatchFace(
        payload: ByteArray,
        onProgress: (WatchFaceProgress) -> Unit = {},
    ): WatchFaceOutcome = WatchFaceOutcome.Failed(
        title = "小米手环 8 Pro 不支持这种表盘",
        detail = "内置表盘是华米的 .bin 容器（UIHH 头），和手环 8 Pro 的表盘格式不通用。",
        hint = "表盘请继续在「小米运动健康」里安装；其他功能（通知、睡眠、心率）已由本应用接管。",
    )

    // ------------------------------------------------------------------
    // 活动数据同步（今日 + 历史文件）
    // ------------------------------------------------------------------

    suspend fun syncActivity(
        sinceDays: Int = 7,
        onProgress: (ActivitySyncProgress) -> Unit = {},
    ): ActivitySyncResult = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            check(_authenticated.value) { "会话未认证，先连接手环" }
            log("开始同步小米手环活动数据（今日 + 历史）")
            drainChannels()

            val fileIds = LinkedHashSet<XiaomiActivity.FileId>()
            sendCommand(XiaomiCommands.healthFetchToday())
            val todayResp = withTimeoutOrNull(FETCH_LIST_TIMEOUT_MS) { fileIdResponses.receive() }
            if (todayResp == null) throw IOException("手环没有应答活动文件列表（今日）")
            fileIds.addAll(todayResp.second)

            sendCommand(XiaomiCommands.healthFetchPast())
            val pastResp = withTimeoutOrNull(FETCH_LIST_TIMEOUT_MS) { fileIdResponses.receive() }
            if (pastResp != null) {
                fileIds.addAll(pastResp.second)
            } else {
                log("⚠ 历史文件列表超时，只处理今日文件")
            }

            val cutoff = System.currentTimeMillis() / 1000L - sinceDays.toLong() * 86_400L
            // 只要活动类文件（睡眠 / 每日明细 / 手动测量）；运动记录本应用暂不解析
            val ordered = fileIds
                .filter { it.type == XiaomiActivity.TYPE_ACTIVITY && it.timestampSeconds >= cutoff }
                .sorted()
            log("待拉取文件 ${ordered.size} 个（窗口 ${sinceDays} 天，共收到 ${fileIds.size} 个）")

            val merged = LinkedHashMap<LocalDateTime, MinuteSample>()
            val summaryNights = ArrayList<SleepNightRecord>()
            var processedBytes = 0
            var processedFiles = 0
            for ((index, id) in ordered.withIndex()) {
                onProgress(ActivitySyncProgress(processedBytes, 0))
                sendCommand(XiaomiCommands.healthFetchRequest(id.toBytes()))
                val data = collectActivityFile()
                if (data == null) {
                    log("⚠ 文件 ${id} 超时或校验失败（${index + 1}/${ordered.size}）")
                    continue
                }
                processedBytes += data.size
                processedFiles++
                // 文件内容自带 fileId（7 字节）。实测 8 Pro 回传的文件与请求的 id 可能
                // 对不上（同一批里顺序会换、时间戳也会刷新到最新分钟），以内容里的为准。
                val contentId = XiaomiActivity.FileId.from(data) ?: id
                val supported = XiaomiActivity.isSupported(contentId)
                if (supported) {
                    // 已经完整收到并校验过 CRC，告诉手环可以删掉这个文件了
                    sendCommand(XiaomiCommands.healthFetchAck(contentId.toBytes()))
                } else {
                    // 不认识的版本别删 —— 先留在手环上，等以后补上解析还能再拉
                    log("⚠ ${contentId} 当前解析器不支持，不 ACK（数据留在手环上）")
                }
                val hex = if (data.size <= 96) {
                    " 全部字节 ${data.joinToString(" ") { "%02x".format(it) }}"
                } else {
                    " 前 32 字节 ${data.take(32).joinToString(" ") { "%02x".format(it) }}"
                }
                log("收到文件（请求 $id）$contentId，${data.size} 字节；$hex")
                val parsed = XiaomiActivity.parse(contentId, data, onLog = ::log)
                if (parsed.samples.isNotEmpty() || parsed.summaryNights.isNotEmpty()) {
                    log("解析 ${contentId}：${parsed.samples.size} 分钟样本，${parsed.summaryNights.size} 个汇总夜")
                } else {
                    log("解析 ${contentId}：无数据（${data.size} 字节）")
                }
                for (sample in parsed.samples) mergeSample(merged, sample)
                summaryNights.addAll(parsed.summaryNights)
                onProgress(ActivitySyncProgress(processedBytes, 0))
            }

            val samples = merged.values.sortedBy { it.time }
            val stageNights = ActivitySync.nightsFromSamples(samples)
            val nights = mergeNights(stageNights, summaryNights)
            log(
                "同步完成：$processedFiles/${ordered.size} 个文件，${samples.size} 分钟样本，" +
                    "${nights.size} 夜（分期 ${stageNights.size} + 汇总 ${summaryNights.size}）",
            )
            ActivitySyncResult(
                sampleMinutes = samples.size,
                since = ZonedDateTime.now().minusDays(sinceDays.toLong()),
                nights = nights,
                samples = samples,
            )
        }
    }

    /** 从活动通道收齐一个文件（分片头 4 字节 + 数据，末尾 4 字节 CRC32）。 */
    private suspend fun collectActivityFile(): ByteArray? = withTimeoutOrNull(60_000L) {
        val buffer = ByteArrayOutputStream()
        var total = -1
        while (true) {
            // 每个分片之间允许空闲 5 秒（GB 同款超时）；整体 60 秒兜底
            val chunk = withTimeoutOrNull(5_000L) { activityChunks.receive() } ?: return@withTimeoutOrNull null
            if (chunk.size < 4) continue
            val cTotal = (chunk[0].toInt() and 0xff) or ((chunk[1].toInt() and 0xff) shl 8)
            val cNum = (chunk[2].toInt() and 0xff) or ((chunk[3].toInt() and 0xff) shl 8)
            if (cNum == 1) {
                buffer.reset()
                total = cTotal
            }
            buffer.write(chunk, 4, chunk.size - 4)
            if (total > 0 && cNum == total) {
                val data = buffer.toByteArray()
                if (data.size < 13) return@withTimeoutOrNull null
                val crc = CRC32()
                crc.update(data, 0, data.size - 4)
                val expected = (data[data.size - 4].toInt() and 0xff) or
                    ((data[data.size - 3].toInt() and 0xff) shl 8) or
                    ((data[data.size - 2].toInt() and 0xff) shl 16) or
                    ((data[data.size - 1].toInt() and 0xff) shl 24)
                if (crc.value != (expected.toLong() and 0xffffffffL)) {
                    log("⚠ 活动文件 CRC 校验失败（${data.size} 字节）")
                    return@withTimeoutOrNull null
                }
                return@withTimeoutOrNull data
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private fun mergeSample(map: MutableMap<LocalDateTime, MinuteSample>, sample: MinuteSample) {
        val old = map[sample.time]
        if (old == null) {
            map[sample.time] = sample
            return
        }
        val oldSleep = old.hasSleepStage || old.kind == ActivitySync.KIND_SLEEP
        val newSleep = sample.hasSleepStage || sample.kind == ActivitySync.KIND_SLEEP
        val sleepSource = if (newSleep && !oldSleep) sample else old
        map[sample.time] = MinuteSample(
            time = old.time,
            kind = if (oldSleep || newSleep) ActivitySync.KIND_SLEEP else old.kind,
            intensity = maxOf(old.intensity, sample.intensity),
            steps = if (old.steps != 0) old.steps else sample.steps,
            heartRate = if (old.heartRate != 0) old.heartRate else sample.heartRate,
            sleepLevel = sleepSource.sleepLevel,
            deepRaw = sleepSource.deepRaw,
            remRaw = sleepSource.remRaw,
        )
    }

    private fun mergeNights(
        stageNights: List<SleepNightRecord>,
        summaryNights: List<SleepNightRecord>,
    ): List<SleepNightRecord> {
        val map = LinkedHashMap<Long, SleepNightRecord>()
        for (night in stageNights + summaryNights) {
            val old = map[night.epochDay]
            if (old == null || night.totalMinutes > old.totalMinutes) map[night.epochDay] = night
        }
        return map.values.sortedBy { it.epochDay }
    }
}
