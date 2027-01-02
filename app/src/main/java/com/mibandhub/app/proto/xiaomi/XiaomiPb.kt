package com.mibandhub.app.proto.xiaomi

import java.io.ByteArrayOutputStream

/**
 * 极简 protobuf 线格式编码器（proto2）。
 *
 * 小米 Vela 协议的命令全是 protobuf（字段定义见 Gadgetbridge 的 xiaomi.proto）。
 * 这里不引入 protobuf 运行时和代码生成插件（本项目默认离线构建，加依赖要联网），
 * 只实现用到的那几种线类型：varint、length-delimited、fixed32、fixed64。
 *
 * 约定：**调用方显式调用哪个字段就写哪个字段** —— proto2 的 required 字段
 * 即使值为 0 也必须写出来（比如 AuthDeviceInfo.unknown1=0），所以这里不按
 * 「零值省略」处理。
 */
class PbWriter {
    private val out = ByteArrayOutputStream()

    fun varint(field: Int, value: Long): PbWriter {
        writeTag(field, WIRE_VARINT)
        writeVarint(value)
        return this
    }

    /** uint32 / uint64：负数按无符号 32 位写。 */
    fun uint(field: Int, value: Long): PbWriter = varint(field, value)

    fun int(field: Int, value: Int): PbWriter = varint(field, value.toLong() and 0xffffffffL)

    fun bool(field: Int, value: Boolean): PbWriter = varint(field, if (value) 1L else 0L)

    /** sint32：ZigZag 编码。 */
    fun sint(field: Int, value: Int): PbWriter =
        varint(field, ((value shl 1) xor (value shr 31)).toLong() and 0xffffffffL)

    fun bytes(field: Int, value: ByteArray): PbWriter {
        writeTag(field, WIRE_LEN)
        writeVarint(value.size.toLong())
        out.write(value)
        return this
    }

    fun string(field: Int, value: String): PbWriter = bytes(field, value.toByteArray(Charsets.UTF_8))

    fun message(field: Int, value: PbWriter): PbWriter = bytes(field, value.toByteArray())

    fun float(field: Int, value: Float): PbWriter {
        writeTag(field, WIRE_FIXED32)
        writeFixed32(java.lang.Float.floatToRawIntBits(value))
        return this
    }

    fun double(field: Int, value: Double): PbWriter {
        writeTag(field, WIRE_FIXED64)
        writeFixed64(java.lang.Double.doubleToRawLongBits(value))
        return this
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun writeTag(field: Int, wireType: Int) = writeVarint(((field shl 3) or wireType).toLong())

    private fun writeVarint(value0: Long) {
        var value = value0
        while (true) {
            if ((value and 0x7fL.inv()) == 0L) {
                out.write(value.toInt())
                return
            }
            out.write(((value and 0x7f) or 0x80).toInt())
            value = value ushr 7
        }
    }

    private fun writeFixed32(value: Int) {
        out.write(value and 0xff)
        out.write((value ushr 8) and 0xff)
        out.write((value ushr 16) and 0xff)
        out.write((value ushr 24) and 0xff)
    }

    private fun writeFixed64(value: Long) {
        for (i in 0 until 8) out.write(((value ushr (8 * i)) and 0xff).toInt())
    }

    private companion object {
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_LEN = 2
        const val WIRE_FIXED32 = 5
    }
}

/** 解析后的一个字段值。 */
class PbField(
    val wireType: Int,
    val varint: Long = 0L,
    val bytes: ByteArray? = null,
    val fixed32: Int = 0,
    val fixed64: Long = 0L,
)

/** 极简 protobuf 解码器：按字段号取最后一个值（repeated 用 [messages] 取全部）。 */
class PbReader(private val data: ByteArray) {

    private val fields = LinkedHashMap<Int, MutableList<PbField>>()

    init {
        parse()
    }

    fun has(field: Int): Boolean = fields.containsKey(field)

    fun uint(field: Int): Long = fields[field]?.lastOrNull()?.varint ?: 0L

    /** 所有 varint 字段值（repeated uint32 等用）。 */
    fun uintList(field: Int): List<Long> = fields[field].orEmpty().map { it.varint }

    fun int(field: Int): Int = uint(field).toInt()

    fun bool(field: Int): Boolean = uint(field) != 0L

    fun sint(field: Int): Int {
        val v = uint(field).toInt()
        return (v ushr 1) xor -(v and 1)
    }

    fun string(field: Int): String? = bytesOrNull(field)?.toString(Charsets.UTF_8)

    fun stringOrEmpty(field: Int): String = string(field) ?: ""

    /** 所有 length-delimited 字段按 UTF-8 解码（repeated string 用）。 */
    fun strings(field: Int): List<String> =
        fields[field].orEmpty().mapNotNull { it.bytes?.toString(Charsets.UTF_8) }

    fun bytesOrNull(field: Int): ByteArray? = fields[field]?.lastOrNull()?.bytes

    fun bytes(field: Int): ByteArray = bytesOrNull(field) ?: ByteArray(0)

    fun message(field: Int): PbReader? = bytesOrNull(field)?.let { PbReader(it) }

    fun messages(field: Int): List<PbReader> =
        fields[field].orEmpty().mapNotNull { it.bytes?.let { b -> PbReader(b) } }

    fun float(field: Int): Float =
        fields[field]?.lastOrNull()?.let { java.lang.Float.intBitsToFloat(it.fixed32) } ?: 0f

    fun double(field: Int): Double =
        fields[field]?.lastOrNull()?.let { java.lang.Double.longBitsToDouble(it.fixed64) } ?: 0.0

    /**
     * 调试用：把全部字段摊开成一行可读文本（探测未知应答时看结构用）。
     * 长度受限的字段先试 UTF-8，不像文本再试嵌套消息，最后退到 hex。
     */
    fun dump(): String = fields.entries.sortedBy { it.key }.joinToString(", ") { (field, list) ->
        list.joinToString("|") { f ->
            when {
                f.bytes != null -> "$field=${describeBytes(f.bytes!!)}"
                f.fixed64 != 0L -> "$field=0x${java.lang.Long.toHexString(f.fixed64)}"
                else -> "$field=${f.varint}"
            }
        }
    }

    private fun describeBytes(b: ByteArray): String {
        if (b.isEmpty()) return "empty"
        if (b.all { it in 0x20..0x7e }) return "\"${b.toString(Charsets.UTF_8).take(48)}\""
        runCatching { PbReader(b) }.getOrNull()?.let { nested ->
            val d = nested.dump()
            if (d.isNotBlank()) return "{${d.take(120)}}"
        }
        return b.take(12).joinToString(" ") { "%02x".format(it) } + (if (b.size > 12) "…" else "")
    }

    private fun parse() {
        var pos = 0
        while (pos < data.size) {
            val tagResult = readVarint(pos) ?: return
            val tag = tagResult.first
            pos = tagResult.second
            val field = (tag ushr 3).toInt()
            val wireType = (tag and 7L).toInt()
            when (wireType) {
                WIRE_VARINT -> {
                    val r = readVarint(pos) ?: return
                    pos = r.second
                    add(field, PbField(WIRE_VARINT, varint = r.first))
                }

                WIRE_FIXED64 -> {
                    if (pos + 8 > data.size) return
                    add(field, PbField(WIRE_FIXED64, fixed64 = readFixed64(pos)))
                    pos += 8
                }

                WIRE_LEN -> {
                    val r = readVarint(pos) ?: return
                    pos = r.second
                    val len = r.first.toInt()
                    if (len < 0 || pos + len > data.size) return
                    val b = data.copyOfRange(pos, pos + len)
                    pos += len
                    add(field, PbField(WIRE_LEN, bytes = b))
                }

                WIRE_FIXED32 -> {
                    if (pos + 4 > data.size) return
                    add(field, PbField(WIRE_FIXED32, fixed32 = readFixed32(pos)))
                    pos += 4
                }

                else -> return // 不认识的线类型，放弃剩余字段
            }
        }
    }

    private fun add(field: Int, value: PbField) {
        fields.getOrPut(field) { ArrayList() }.add(value)
    }

    private fun readVarint(start: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < data.size && shift < 64) {
            val b = data[pos].toInt() and 0xff
            pos++
            result = result or ((b and 0x7f).toLong() shl shift)
            if ((b and 0x80) == 0) return result to pos
            shift += 7
        }
        return null
    }

    private fun readFixed32(pos: Int): Int =
        (data[pos].toInt() and 0xff) or
            ((data[pos + 1].toInt() and 0xff) shl 8) or
            ((data[pos + 2].toInt() and 0xff) shl 16) or
            ((data[pos + 3].toInt() and 0xff) shl 24)

    private fun readFixed64(pos: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = v or ((data[pos + i].toLong() and 0xff) shl (8 * i))
        return v
    }

    private companion object {
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_LEN = 2
        const val WIRE_FIXED32 = 5
    }
}
