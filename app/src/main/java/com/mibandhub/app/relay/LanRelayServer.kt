package com.mibandhub.app.relay

import android.content.Context
import android.net.wifi.WifiManager
import android.provider.Settings
import android.util.Log
import com.mibandhub.app.relay.model.RelayBatch
import java.io.BufferedInputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 手机侧局域网伴随服务 + 组播宣告 —— 对应电脑端 vigorhub（health-motion）LAN hub 的「被拉取」半边。
 *
 * 桌面端会主动「发现 → 拉取」这台手机，所以手机必须：
 *  - 嵌一个极简 HTTP 服务，暴露三个端点（其余路径回 `{"app":"shouhuan-relay"}`）：
 *      GET /api/health-motion/v1/info     报自身 DeviceInfo（alias / device_type=phone / port / fingerprint）
 *      GET /api/health-motion/v1/snapshot 把当前手环数据打成桌面端 Snapshot 返回，供桌面「拉取」
 *      POST /api/health-motion/v1/report  收桌面端推来的「状态报告」，弹一条手机通知
 *  - 通过 UDP 组播 224.0.0.167:53317 每 2 秒宣告自身，桌面端据此把本机列进「已发现设备」。
 *
 * 契约以桌面端 `src/lan.rs` / `src/model.rs` / `src/report.rs` 为准；API 路径里的
 * health-motion 是协议名，桌面程序后来改名 vigorhub，路径**没有跟着改**，不要擅自「顺手改名」。
 *
 * 这个服务只在「局域网中转」模式下由 [RelayRepository] 启停。
 * 零额外依赖：标准 Socket + org.json。
 */
object LanRelayServer {

    private const val TAG = "LanRelayServer"
    private const val MULTICAST_ADDR = "224.0.0.167"
    private const val MULTICAST_PORT = 53317
    private const val ANNOUNCE_INTERVAL_MS = 2000L
    private const val CLIENT_TIMEOUT_MS = 5000

    /** 桌面端推「状态报告」的路径（跨端契约，health-motion 是协议名，别改）。 */
    private const val REPORT_PATH = "/api/health-motion/v1/report"

    /**
     * 本地没数据时的最小合法快照。桌面端 `ShouhuanData` 的三个数组字段没有
     * `#[serde(default)]`，缺键会让整个 Snapshot 解析失败，所以这里必须带空数组。
     */
    private const val EMPTY_SNAPSHOT =
        "{\"band\":{\"sleeps\":[],\"hr_samples\":[],\"measures\":[]}}"

    /**
     * 设备指纹：桌面端按 fingerprint 对「已发现设备」去重，所以必须**跨进程重启稳定**。
     * 桌面端（src/lan.rs）用「主机名 + 用户名」FNV-1a 派生；手机端用 ANDROID_ID 派生
     * 同一套哈希，只有卸载重装 / 恢复出厂才会变。
     * 早期用 nanoTime^pid 每次启动都换，桌面端会把同一台手机当成新设备，列表里堆幽灵条目。
     */
    @Volatile private var fingerprint: String = ""

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var announceSocket: DatagramSocket? = null
    @Volatile private var running = false
    private var serverJob: Job? = null
    private var announceJob: Job? = null
    /** 组播锁：很多 Android 设备默认丢弃组播包，拿了锁接收桌面宣告才稳。 */
    private var multicastLock: WifiManager.MulticastLock? = null

    /** 当前 HTTP 服务监听的端口（0 = 未启动）。 */
    @Volatile var httpPort: Int = 0
        private set

    fun isRunning(): Boolean = running

    /**
     * 启动伴随服务（幂等：已在运行直接返回）。
     * @param context 用于申请组播锁（[Context.WIFI_SERVICE]）与派生稳定指纹。
     * @param aliasProvider 取本机别名（随配置变化）。
     * @param snapshotProvider 取当前要同步的 [RelayBatch]（band 数据从这里来；为 null 时回空快照）。
     *        因为底层是 DataStore 的挂起 Flow，所以这个 provider 本身是挂起函数。
     * @param reportHandler 处理桌面端推来的状态报告（弹通知）。返回 false 表示
     *        「收到了但没弹出来」（比如用户没给通知权限），桌面端会稍后重试。
     * @param scope 运行协程的作用域（用仓库的进程级作用域即可）。
     */
    fun start(
        context: Context,
        aliasProvider: () -> String,
        snapshotProvider: suspend () -> RelayBatch?,
        reportHandler: suspend (JSONObject) -> Boolean = { true },
        scope: CoroutineScope,
    ) {
        if (running) return
        fingerprint = buildFingerprint(context.applicationContext)
        running = true
        // 申请组播锁，保证能收到桌面端的 UDP 组播宣告
        runCatching {
            val wifi = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("relay-discovery").also {
                it.setReferenceCounted(false)
                it.acquire()
            }
        }.onFailure { Log.w(TAG, "申请组播锁失败（不影响手动填地址同步）：${it.message}") }
        serverJob = scope.launch(Dispatchers.IO) {
            runCatching {
                val ss = ServerSocket(0) // 系统分配空闲端口
                serverSocket = ss
                httpPort = ss.localPort
                Log.i(TAG, "局域网伴随服务已启动 :$httpPort，指纹 $fingerprint")
                announceJob = launch { announceLoop(aliasProvider) }
                while (isActive && running) {
                    runCatching {
                        ss.accept().use { client ->
                            handleClient(client, aliasProvider, snapshotProvider, reportHandler)
                        }
                    }.onFailure {
                        if (running) Log.w(TAG, "处理连接异常：${it.message}")
                    }
                }
            }.onFailure { Log.w(TAG, "伴随服务启动失败：${it.message}") }
            stopInternal()
        }
    }

    /** 停止伴随服务（幂等）。 */
    fun stop() {
        if (!running) return
        running = false
        runCatching { serverSocket?.close() }
        runCatching { announceSocket?.close() }
        announceJob?.cancel()
        serverJob?.cancel()
        releaseMulticastLock()
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }

    private fun stopInternal() {
        running = false
        httpPort = 0
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { announceSocket?.close() }
        announceSocket = null
        announceJob = null
        serverJob = null
        releaseMulticastLock()
    }

    /** 周期性向组播组宣告自身，让桌面端发现并得知拉取端口。 */
    private suspend fun CoroutineScope.announceLoop(aliasProvider: () -> String) {
        runCatching {
            val sock = DatagramSocket().also { announceSocket = it }
            val group = InetAddress.getByName(MULTICAST_ADDR)
            while (isActive && running) {
                runCatching {
                    val body = JSONObject()
                        .put("alias", aliasProvider())
                        .put("device_type", "phone")
                        .put("port", httpPort)
                        .put("protocol", "http")
                        .put("fingerprint", fingerprint)
                        .put("announce", true)
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    sock.send(DatagramPacket(body, body.size, group, MULTICAST_PORT))
                }.onFailure { if (running) Log.w(TAG, "宣告发送失败：${it.message}") }
                delay(ANNOUNCE_INTERVAL_MS)
            }
        }.onFailure { if (running) Log.w(TAG, "宣告循环异常：${it.message}") }
    }

    /** 处理一个 HTTP 客户端连接（最小 HTTP/1.1 实现：GET + POST）。 */
    private suspend fun handleClient(
        client: Socket,
        aliasProvider: () -> String,
        snapshotProvider: suspend () -> RelayBatch?,
        reportHandler: suspend (JSONObject) -> Boolean,
    ) {
        client.soTimeout = CLIENT_TIMEOUT_MS
        // 不用 use 包 reader：关 InputStream 会把整个 Socket 一起关掉，响应可能来不及发完。
        // Socket 由外层 accept().use 统一关闭。
        //
        // 请求解析交给 [HttpRequestParser]：那里按**字节**读（Content-Length 是字节数，
        // 报告正文是中文，一个字符三个字节），按字符读会读少 body 然后一直等到超时。
        val input = BufferedInputStream(client.getInputStream(), 8192)
        val req = HttpRequestParser.read(input) ?: return
        val method = req.method
        val path = req.path
        val (status, body) = when {
            method == "GET" && path == "/api/health-motion/v1/info" ->
                200 to JSONObject()
                    .put("alias", aliasProvider())
                    .put("device_type", "phone")
                    .put("port", httpPort)
                    .put("protocol", "http")
                    .put("fingerprint", fingerprint)
                    .toString()

            method == "GET" && path == "/api/health-motion/v1/snapshot" ->
                200 to (snapshotProvider()?.toSnapshotJson() ?: EMPTY_SNAPSHOT)

            method == "POST" && path == REPORT_PATH -> {
                val json = runCatching { JSONObject(req.body) }.getOrNull()
                if (json == null) {
                    Log.w(TAG, "状态报告不是合法 JSON")
                    400 to """{"ok":false,"error":"invalid json"}"""
                } else {
                    val handled = runCatching { reportHandler(json) }
                        .onFailure { Log.w(TAG, "处理状态报告失败：${it.message}") }
                        .getOrDefault(false)
                    // 回执里要 echo 报告编号：桌面端据此判断「真的收到了」，
                    // 而不是只看到一个含糊的 200。用 JSONObject 拼，字符串转义交给它。
                    val reportId = json.optString("report_id")
                    val ack = JSONObject().put("report_id", reportId)
                    // 没弹出来就回 5xx：桌面端会过一会儿重投，用户开了通知权限还能收到。
                    if (handled) {
                        200 to ack.put("ok", true).toString()
                    } else {
                        503 to ack.put("ok", false).toString()
                    }
                }
            }

            else -> 200 to """{"app":"shouhuan-relay"}"""
        }
        writeResponse(client.getOutputStream(), status, body)
    }

    private fun writeResponse(out: OutputStream, status: Int, body: String) {
        val payload = body.toByteArray(Charsets.UTF_8)
        val statusText = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${payload.size}\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(payload)
        out.flush()
    }

    /** 与桌面端同款 FNV-1a 64，按 ANDROID_ID 派生，跨重启稳定；异常时回落到随机值。 */
    private fun buildFingerprint(context: Context): String {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()
        if (androidId.isNullOrBlank()) {
            val n = System.nanoTime() xor (android.os.Process.myPid().toLong() shl 16)
            return "%032x".format(n)
        }
        val seed = "shouhuan|$androidId"
        var h: Long = 0xcbf2_9ce4_8422_2325uL.toLong()
        for (b in seed.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toLong() and 0xff)
            h *= 0x100_0000_01b3L
        }
        return java.lang.Long.toHexString(h).padStart(32, '0')
    }
}
