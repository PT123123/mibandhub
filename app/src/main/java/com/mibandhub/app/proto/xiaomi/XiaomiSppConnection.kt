package com.mibandhub.app.proto.xiaomi

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import kotlinx.coroutines.channels.Channel
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * 小米手环 8 Pro 的传输层：经典蓝牙 RFCOMM 串口（SPP）。
 *
 * 和手环 5 的 BLE GATT 完全不同 —— 8 Pro 走的是蓝牙串口（服务 UUID 1101），
 * 手机端用 [BluetoothSocket] 建一条字节流，协议帧由 [XiaomiBandSession] 自己拆。
 * 连接方式照 Gadgetbridge `BtClassicIoThread`：按 MAC 直连，不做扫描。
 */
@SuppressLint("MissingPermission")
class XiaomiSppConnection(
    context: Context,
    private val log: (String) -> Unit,
    private val onClosed: (String) -> Unit,
) {
    private val adapter: BluetoothAdapter? =
        (context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var readThread: Thread? = null

    @Volatile
    private var running = false

    /** 从 socket 读到的原始字节块（无丢失队列，由会话自己拼帧）。 */
    val rawIncoming = Channel<ByteArray>(Channel.UNLIMITED)

    val isOpen: Boolean
        get() = running && socket?.isConnected == true

    fun open(mac: String): Boolean {
        val adapter = adapter ?: run {
            log("没有蓝牙适配器")
            return false
        }
        if (!adapter.isEnabled) {
            log("蓝牙没打开")
            return false
        }
        val device = try {
            adapter.getRemoteDevice(mac)
        } catch (e: IllegalArgumentException) {
            log("MAC 地址不合法：$mac")
            return false
        }
        runCatching { adapter.cancelDiscovery() }

        // 优先用标准 SPP 服务 UUID；个别固件 SDP 记录不同，再试设备广播的 UUID
        val candidates = buildList {
            add(SPP_UUID)
            runCatching { device.uuids?.firstOrNull()?.uuid }.getOrNull()?.let { add(it) }
        }.distinct()

        var lastError: String? = null
        for (uuid in candidates) {
            val s = try {
                device.createRfcommSocketToServiceRecord(uuid)
            } catch (e: Exception) {
                lastError = e.message
                continue
            }
            try {
                s.connect()
                socket = s
                input = s.inputStream
                output = s.outputStream
                running = true
                readThread = Thread({ readLoop(s) }, "XiaomiSppRead").apply {
                    isDaemon = true
                    start()
                }
                log("蓝牙串口已连接（${uuid.toString().take(8)}…）")
                return true
            } catch (e: IOException) {
                lastError = e.message
                runCatching { s.close() }
            } catch (e: SecurityException) {
                lastError = e.message
                runCatching { s.close() }
            }
        }
        log("蓝牙串口连接失败：${lastError ?: "未知原因"}")
        return false
    }

    fun write(bytes: ByteArray): Boolean {
        val out = output ?: return false
        return try {
            synchronized(this) {
                out.write(bytes)
                out.flush()
            }
            true
        } catch (e: IOException) {
            log("写入失败：${e.message}")
            false
        }
    }

    fun close() {
        val wasRunning = running
        running = false
        runCatching { socket?.close() }
        runCatching { input?.close() }
        runCatching { output?.close() }
        socket = null
        input = null
        output = null
        if (wasRunning) {
            readThread?.interrupt()
        }
        readThread = null
    }

    private fun readLoop(s: BluetoothSocket) {
        val buf = ByteArray(4096)
        var reason = "连接断开"
        try {
            while (running) {
                val n = s.inputStream.read(buf)
                if (n < 0) break
                if (n > 0) rawIncoming.trySend(buf.copyOf(n))
            }
        } catch (e: IOException) {
            reason = e.message ?: "读取异常"
        } catch (e: Exception) {
            reason = e.message ?: "读取异常"
        } finally {
            if (running) {
                running = false
                onClosed(reason)
            }
        }
    }

    private companion object {
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    }
}
