package com.mibandhub.app.proto.xiaomi

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 小米 Vela 协议的蓝牙串口（SPP）帧格式。
 *
 * 两代帧格式都在这里（Gadgetbridge `XiaomiSppPacketV1` / `V2` 的移植）：
 *   - **V1**：`BA DC FE | channel | flags | len(u16le) | opCode | seq | dataType | payload | EF`
 *   - **V2**：`A5 A5 | type | seq | len(u16le) | crc16(u16le) | payload`
 *
 * 连接后先发一条 V1 的「版本读」包；手环回的版本字节 >= 2 就切到 V2（手环 8 Pro 走 V2）。
 * 版本请求超时则继续用 V1。
 */
object XiaomiSpp {

    // ---------------- V1 ----------------
    val V1_PREAMBLE = byteArrayOf(0xBA.toByte(), 0xDC.toByte(), 0xFE.toByte())
    const val V1_EPILOGUE = 0xEF

    const val V1_CH_VERSION = 0
    const val V1_CH_PROTO_RX = 1
    const val V1_CH_PROTO_TX = 2
    const val V1_CH_FITNESS = 3
    const val V1_CH_MASS = 5

    const val V1_DATA_PLAIN = 0
    const val V1_DATA_ENCRYPTED = 1
    const val V1_DATA_AUTH = 2

    const val V1_OP_READ = 0
    const val V1_OP_SEND = 2

    class V1Packet(
        val rawChannel: Int,
        val flag: Boolean,
        val needsResponse: Boolean,
        val opCode: Int,
        val frameSerial: Int,
        val dataType: Int,
        val payload: ByteArray,
    )

    fun encodeV1(
        rawChannel: Int,
        opCode: Int,
        frameSerial: Int,
        dataType: Int,
        payload: ByteArray,
        flag: Boolean = true,
        needsResponse: Boolean = false,
    ): ByteArray {
        val out = ByteArray(11 + payload.size)
        out[0] = V1_PREAMBLE[0]
        out[1] = V1_PREAMBLE[1]
        out[2] = V1_PREAMBLE[2]
        out[3] = (rawChannel and 0x0f).toByte()
        out[4] = ((if (flag) 0x80 else 0) or (if (needsResponse) 0x40 else 0)).toByte()
        val size = payload.size + 3
        out[5] = (size and 0xff).toByte()
        out[6] = ((size shr 8) and 0xff).toByte()
        out[7] = (opCode and 0xff).toByte()
        out[8] = (frameSerial and 0xff).toByte()
        out[9] = (dataType and 0xff).toByte()
        System.arraycopy(payload, 0, out, 10, payload.size)
        out[10 + payload.size] = V1_EPILOGUE.toByte()
        return out
    }

    fun decodeV1(packet: ByteArray): V1Packet? {
        if (packet.size < 11) return null
        if (packet[0] != V1_PREAMBLE[0] || packet[1] != V1_PREAMBLE[1] || packet[2] != V1_PREAMBLE[2]) return null
        val rawChannel = packet[3].toInt() and 0x0f
        val flags = packet[4].toInt() and 0xff
        val size = (packet[5].toInt() and 0xff) or ((packet[6].toInt() and 0xff) shl 8)
        val payloadLength = size - 3
        if (payloadLength < 0 || payloadLength + 11 > packet.size) return null
        val opCode = packet[7].toInt() and 0xff
        val frameSerial = packet[8].toInt() and 0xff
        val dataType = packet[9].toInt() and 0xff
        val payload = packet.copyOfRange(10, 10 + payloadLength)
        if (packet[10 + payloadLength].toInt() and 0xff != V1_EPILOGUE) return null
        return V1Packet(
            rawChannel = rawChannel,
            flag = (flags and 0x80) != 0,
            needsResponse = (flags and 0x40) != 0,
            opCode = opCode,
            frameSerial = frameSerial,
            dataType = dataType,
            payload = payload,
        )
    }

    /** V1 一帧的总长度（从帧头起算）；不够返回 null。 */
    fun v1FrameSize(buffer: ByteArray, offset: Int = 0): Int? {
        if (buffer.size - offset < 11) return null
        if (buffer[offset] != V1_PREAMBLE[0] || buffer[offset + 1] != V1_PREAMBLE[1] ||
            buffer[offset + 2] != V1_PREAMBLE[2]
        ) return null
        val size = (buffer[offset + 5].toInt() and 0xff) or ((buffer[offset + 6].toInt() and 0xff) shl 8)
        val payloadLength = size - 3
        if (payloadLength < 0) return null
        return payloadLength + 11
    }

    // ---------------- V2 ----------------
    const val V2_PREAMBLE = 0xA5
    const val V2_TYPE_ACK = 1
    const val V2_TYPE_SESSION_CONFIG = 2
    const val V2_TYPE_DATA = 3

    const val V2_CH_PROTO = 1
    const val V2_CH_DATA = 2
    const val V2_CH_ACTIVITY = 5

    const val V2_OP_PLAIN = 1
    const val V2_OP_ENCRYPTED = 2

    const val V2_SESSION_START_REQUEST = 1
    const val V2_SESSION_START_RESPONSE = 2

    class V2Packet(val type: Int, val seq: Int, val payload: ByteArray)

    fun encodeV2(type: Int, seq: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        out[0] = V2_PREAMBLE.toByte()
        out[1] = V2_PREAMBLE.toByte()
        out[2] = (type and 0x0f).toByte()
        out[3] = (seq and 0xff).toByte()
        out[4] = (payload.size and 0xff).toByte()
        out[5] = ((payload.size shr 8) and 0xff).toByte()
        val crc = crc16(payload)
        out[6] = (crc and 0xff).toByte()
        out[7] = ((crc shr 8) and 0xff).toByte()
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    /** V2 一帧的总长度；不够或帧头不对返回 null。 */
    fun v2FrameSize(buffer: ByteArray, offset: Int = 0): Int? {
        if (buffer.size - offset < 8) return null
        if (buffer[offset].toInt() and 0xff != V2_PREAMBLE ||
            buffer[offset + 1].toInt() and 0xff != V2_PREAMBLE
        ) return null
        val len = (buffer[offset + 4].toInt() and 0xff) or ((buffer[offset + 5].toInt() and 0xff) shl 8)
        return 8 + len
    }

    fun decodeV2(bytes: ByteArray): V2Packet? {
        if (bytes.size < 8) return null
        if (bytes[0].toInt() and 0xff != V2_PREAMBLE || bytes[1].toInt() and 0xff != V2_PREAMBLE) return null
        val type = bytes[2].toInt() and 0x0f
        val seq = bytes[3].toInt() and 0xff
        val len = (bytes[4].toInt() and 0xff) or ((bytes[5].toInt() and 0xff) shl 8)
        val checksum = (bytes[6].toInt() and 0xff) or ((bytes[7].toInt() and 0xff) shl 8)
        if (bytes.size < 8 + len) return null
        val payload = bytes.copyOfRange(8, 8 + len)
        if (crc16(payload) != checksum) return null
        return V2Packet(type, seq, payload)
    }

    /** V2 会话配置包（开始会话请求）的负载 —— 照 Gadgetbridge 抄的官方抓包。 */
    fun sessionConfigRequestPayload(): ByteArray = byteArrayOf(
        V2_SESSION_START_REQUEST.toByte(),
        // VERSION = 1.0.0
        1, 0x03, 0x00, 0x01, 0x00, 0x00,
        // MAX_FRAME_SIZE = 64512
        2, 0x02, 0x00, 0x00, 0xfc.toByte(),
        // TX_WIN = 32
        3, 0x02, 0x00, 0x20, 0x00,
        // SEND_TIMEOUT = 10000ms
        4, 0x02, 0x10, 0x27,
    )

    /** V2 数据包负载：`channel(1) | opCode(1) | payload`。 */
    fun encodeV2Data(channel: Int, opCode: Int, payload: ByteArray): ByteArray =
        byteArrayOf((channel and 0x0f).toByte(), (opCode and 0xff).toByte()) + payload

    class V2Data(val channel: Int, val opCode: Int, val payload: ByteArray)

    fun decodeV2Data(payload: ByteArray): V2Data? {
        if (payload.size < 2) return null
        val channel = payload[0].toInt() and 0x0f
        val opCode = payload[1].toInt() and 0xff
        return V2Data(channel, opCode, payload.copyOfRange(2, payload.size))
    }

    /**
     * CRC-16/ARC（poly 0x8005，反射）—— 照 Gadgetbridge `XiaomiSppPacketV2.calculatePayloadChecksum`
     * 的位循环逐行移植。
     */
    fun crc16(payload: ByteArray): Int {
        var crc = 0
        for (b in payload) {
            for (j in 0 until 8) {
                crc = crc shl 1
                if ((((crc ushr 16) and 1) xor ((b.toInt() shr j) and 1)) == 1) {
                    crc = crc xor 0x8005
                }
            }
        }
        return Integer.reverse(crc) ushr 16
    }

    /** 把字节数组按小端读 u16 / u32 的小工具（活动文件里到处是小端）。 */
    fun u16le(buf: ByteBuffer): Int = buf.short.toInt() and 0xffff

    fun u32le(buf: ByteBuffer): Int = buf.int
}
