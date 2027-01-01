package com.mibandhub.app.proto.xiaomi

import com.mibandhub.app.data.SleepNightRecord
import com.mibandhub.app.proto.ActivitySync
import com.mibandhub.app.proto.MinuteSample
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * 小米 Vela 活动数据文件的解析。
 *
 * 字节布局照 Gadgetbridge `activity/impl/` 下的各个 Parser 移植，只保留本应用要用的几类：
 *   - `ACTIVITY_DAILY` 明细（subtype 0 / detail 0）：每分钟的步数、心率；
 *   - `ACTIVITY_SLEEP`（subtype 8）：睡眠汇总 + 分期时间线（类型 17 包）；
 *   - `ACTIVITY_SLEEP_STAGES`（subtype 3）：旧式分期时间线；
 *   - `ACTIVITY_MANUAL_SAMPLES`（subtype 6）：手动测量心率（等）。
 *
 * 解析结果统一归约成 [MinuteSample]（本应用既有的分钟样本模型），这样睡眠夜、
 * 心率序列都能复用 [ActivitySync.nightsFromSamples] / [ActivityDataImport]，
 * 不用为手环 8 Pro 再造一套入库逻辑。
 */
object XiaomiActivity {

    const val TYPE_ACTIVITY = 0
    const val TYPE_SPORTS = 1

    const val SUBTYPE_DAILY = 0x00
    const val SUBTYPE_SLEEP_STAGES = 0x03
    const val SUBTYPE_MANUAL_SAMPLES = 0x06
    const val SUBTYPE_SLEEP = 0x08

    const val DETAIL_DETAILS = 0
    const val DETAIL_SUMMARY = 1
    const val DETAIL_GPS_TRACK = 2

    private const val MANUAL_TYPE_HR = 0x11
    private const val MANUAL_TYPE_SPO2 = 0x12
    private const val MANUAL_TYPE_STRESS = 0x13
    private const val MANUAL_TYPE_TEMPERATURE = 0x44

    /** 活动文件 ID —— 7 字节，出现在文件头、取数请求和应答里。 */
    class FileId(
        val timestampSeconds: Long,
        val timezone: Int,
        val version: Int,
        val type: Int,
        val subtype: Int,
        val detailType: Int,
    ) : Comparable<FileId> {
        fun toBytes(): ByteArray = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(timestampSeconds.toInt())
            put(timezone.toByte())
            put(version.toByte())
            put(((type shl 7) or (subtype shl 2) or detailType).toByte())
        }.array()

        fun key(): String = "$timestampSeconds-$timezone-$version-$type-$subtype-$detailType"

        private fun fetchOrder(): Int = when (detailType) {
            DETAIL_SUMMARY -> 0
            DETAIL_DETAILS -> 1
            DETAIL_GPS_TRACK -> 2
            else -> 3
        }

        override fun compareTo(other: FileId): Int {
            if (timestampSeconds != other.timestampSeconds) return timestampSeconds.compareTo(other.timestampSeconds)
            if (timezone != other.timezone) return timezone.compareTo(other.timezone)
            if (type != other.type) return type.compareTo(other.type)
            if (subtype != other.subtype) return subtype.compareTo(other.subtype)
            if (fetchOrder() != other.fetchOrder()) return fetchOrder().compareTo(other.fetchOrder())
            return version.compareTo(other.version)
        }

        override fun toString(): String =
            "FileId(ts=$timestampSeconds, tz=$timezone, v=$version, type=$type, sub=$subtype, detail=$detailType)"

        companion object {
            fun from(bytes: ByteArray, offset: Int = 0): FileId? {
                if (bytes.size - offset < 7) return null
                val bb = ByteBuffer.wrap(bytes, offset, 7).order(ByteOrder.LITTLE_ENDIAN)
                val ts = bb.int.toLong() and 0xffffffffL
                val tz = bb.get().toInt() and 0xff
                val version = bb.get().toInt() and 0xff
                val flags = bb.get().toInt() and 0xff
                val type = (flags shr 7) and 1
                val subtype = (flags and 0x7f) shr 2
                val detailType = flags and 3
                return FileId(ts, tz, version, type, subtype, detailType)
            }
        }
    }

    /** 一个活动文件的解析结果。 */
    class ParsedFile(
        val samples: List<MinuteSample>,
        /** 只有汇总、没有分期时间线时兜底生成的睡眠夜。 */
        val summaryNights: List<SleepNightRecord>,
    )

    private enum class StageKind { AWAKE, LIGHT, DEEP, REM, NOT_SLEEP, NA }

    private class StagePoint(val timestampMs: Long, val stage: StageKind)

    private class SleepSummary(
        val bedTimeSeconds: Int,
        val wakeupTimeSeconds: Int,
        val sleepDuration: Int,
        val wakeDuration: Int,
        val lightDuration: Int,
        val remDuration: Int,
        val deepDuration: Int,
    )

    /**
     * 这个文件是不是当前解析器认识的形态（版本/明细类型都支持）。
     * 不认识的不要 ACK —— 留在手环上，等以后补上解析还能再拉。
     */
    fun isSupported(fileId: FileId): Boolean {
        if (fileId.type != TYPE_ACTIVITY) return false
        return when (fileId.subtype) {
            SUBTYPE_DAILY -> when (fileId.detailType) {
                DETAIL_DETAILS -> fileId.version in 1..4
                DETAIL_SUMMARY -> fileId.version == 5
                else -> false
            }

            SUBTYPE_SLEEP -> fileId.version <= 4
            SUBTYPE_SLEEP_STAGES -> fileId.detailType == DETAIL_DETAILS && fileId.version == 2
            SUBTYPE_MANUAL_SAMPLES -> fileId.detailType == DETAIL_DETAILS && fileId.version == 2
            else -> false
        }
    }

    fun parse(
        fileId: FileId,
        bytes: ByteArray,
        zone: ZoneId = ZoneId.systemDefault(),
        onLog: (String) -> Unit = {},
    ): ParsedFile {
        if (bytes.size < 8) return ParsedFile(emptyList(), emptyList())
        return try {
            if (fileId.type == TYPE_ACTIVITY) {
                when (fileId.subtype) {
                    SUBTYPE_DAILY -> {
                        if (fileId.detailType == DETAIL_DETAILS) {
                            ParsedFile(parseDailyDetails(fileId, bytes, zone, onLog), emptyList())
                        } else {
                            ParsedFile(emptyList(), emptyList())
                        }
                    }

                    SUBTYPE_SLEEP -> parseSleepDetails(fileId, bytes, zone, onLog)
                    SUBTYPE_SLEEP_STAGES -> {
                        if (fileId.detailType == DETAIL_DETAILS) parseSleepStages(fileId, bytes, zone, onLog)
                        else ParsedFile(emptyList(), emptyList())
                    }

                    SUBTYPE_MANUAL_SAMPLES -> {
                        if (fileId.detailType == DETAIL_DETAILS) ParsedFile(parseManualSamples(fileId, bytes, zone), emptyList())
                        else ParsedFile(emptyList(), emptyList())
                    }

                    else -> ParsedFile(emptyList(), emptyList())
                }
            } else {
                ParsedFile(emptyList(), emptyList())
            }
        } catch (e: Exception) {
            onLog("解析 ${fileId} 异常：${e.javaClass.simpleName}: ${e.message}")
            ParsedFile(emptyList(), emptyList())
        }
    }

    // ------------------------------------------------------------------
    // 每日明细：每分钟步数 / 心率
    // ------------------------------------------------------------------

    private fun parseDailyDetails(
        fileId: FileId,
        bytes: ByteArray,
        zone: ZoneId,
        onLog: (String) -> Unit,
    ): List<MinuteSample> {
        val headerSize = when (fileId.version) {
            1, 2 -> 4
            3 -> 5
            4 -> 6
            else -> {
                onLog("每日明细 v${fileId.version} 暂不支持（${bytes.size} 字节）")
                return emptyList()
            }
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.limit() < 8 + headerSize + 4) return emptyList()
        buf.limit(buf.limit() - 4) // 去掉末尾 CRC
        buf.position(8) // 7 字节 fileId + 1 字节 0 填充
        val header = ByteArray(headerSize)
        buf.get(header)
        val parser = ComplexActivityParser(header, buf)
        val base = Instant.ofEpochSecond(fileId.timestampSeconds).atZone(zone).toLocalDateTime()
        val out = ArrayList<MinuteSample>()
        var minute = 0
        while (buf.position() < buf.limit()) {
            parser.reset()
            var steps = 0
            var heartRate = 0
            var includeExtraEntry = 0
            if (parser.nextGroup(16)) {
                if (parser.hasSecond()) includeExtraEntry = parser.get(1, 1)
                if (parser.hasThird()) steps = parser.get(2, 14)
            }
            if (parser.nextGroup(8)) {
                // 活动类型 / 热量，本应用不存
                if (parser.hasSecond()) parser.get(2, 6)
            }
            if (parser.nextGroup(8)) {
                // 未知
            }
            if (parser.nextGroup(16)) {
                // 距离
            }
            if (parser.nextGroup(8)) {
                if (parser.hasFirst()) heartRate = parser.get(0, 8)
            }
            if (parser.nextGroup(8)) {
                // 能量
                if (parser.hasFirst()) parser.get(0, 8)
            }
            if (parser.nextGroup(16)) {
                // 未知
            }
            if (fileId.version >= 3) {
                if (parser.nextGroup(8)) {
                    if (parser.hasFirst()) parser.get(0, 8) // SpO2
                }
                if (parser.nextGroup(8)) {
                    if (parser.hasFirst()) {
                        val stress = parser.get(0, 8)
                        if (stress == 255) Unit // 无数据
                    }
                }
            }
            if (includeExtraEntry == 1) {
                if (parser.nextGroup(8)) {
                    // 未知
                }
            }
            if (fileId.version >= 4) {
                parser.nextGroup(16) // 光照
                parser.nextGroup(16) // 身体活动量
            }
            out.add(
                MinuteSample(
                    time = base.plusMinutes(minute.toLong()),
                    kind = 0,
                    intensity = 0,
                    steps = steps,
                    heartRate = heartRate,
                    sleepLevel = 0,
                    deepRaw = ActivitySync.NO_SLEEP_STAGE,
                    remRaw = ActivitySync.NO_SLEEP_STAGE,
                ),
            )
            minute++
            if (minute > 24 * 60 * 3) break // 防御：最多三天
        }
        return out
    }

    /**
     * Gadgetbridge `XiaomiComplexActivityParser` 的移植：
     * 头部是一串 4 位「组描述符」，每组的最高位表示这组在数据里是否存在。
     */
    private class ComplexActivityParser(
        private val header: ByteArray,
        private val buf: ByteBuffer,
    ) {
        private var currentGroup = -1
        private var currentGroupBits = 0
        private var currentVal = 0

        fun reset() {
            currentGroup = -1
            currentGroupBits = 0
            currentVal = 0
        }

        fun nextGroup(nBits: Int): Boolean {
            currentGroup++
            if (currentGroup >= header.size * 2) {
                consume(nBits)
                return false
            }
            if ((currentNibble() and 8) == 0) return false
            currentGroupBits = nBits
            currentVal = consume(nBits)
            return (currentNibble() and 8) != 0
        }

        private fun consume(nBits: Int): Int = when (nBits) {
            8 -> buf.get().toInt() and 0xff
            16 -> buf.short.toInt() and 0xffff
            32 -> buf.int
            else -> throw IllegalArgumentException("不支持的位宽 $nBits")
        }

        private fun currentNibble(): Int {
            val headerByte = currentGroup / 2
            if (headerByte >= header.size) return 0
            return if (currentGroup % 2 == 0) {
                (header[headerByte].toInt() and 0xf0) ushr 4
            } else {
                header[headerByte].toInt() and 0x0f
            }
        }

        fun hasFirst(): Boolean = isValid(0)
        fun hasSecond(): Boolean = isValid(1)
        fun hasThird(): Boolean = isValid(2)

        fun isValid(idx: Int): Boolean {
            if (idx < 0 || idx > 2) throw IllegalArgumentException("非法 idx $idx")
            return (currentNibble() and (1 shl (2 - idx))) != 0
        }

        fun get(idx: Int, nBits: Int): Int {
            val shift = currentGroupBits - idx - nBits
            if (shift < 0) return 0
            return (currentVal and (((1 shl nBits) - 1) shl shift)) ushr shift
        }
    }

    // ------------------------------------------------------------------
    // 睡眠（subtype 8）：汇总 + 类型 17 分期包
    // ------------------------------------------------------------------

    private fun parseSleepDetails(
        fileId: FileId,
        bytes: ByteArray,
        zone: ZoneId,
        onLog: (String) -> Unit,
    ): ParsedFile {
        if (fileId.version > 4) {
            onLog("睡眠明细 v${fileId.version} 暂不支持（${bytes.size} 字节）")
            return ParsedFile(emptyList(), emptyList())
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.limit() < 20) return ParsedFile(emptyList(), emptyList())
        buf.position(8) // 7 字节 fileId + 1 字节 0 填充
        val header = buf.get().toInt() and 0xff
        val isAwake = buf.get().toInt() and 0xff
        val bedTime = buf.int
        val wakeupTime = buf.int
        var versionDependentFields = 0
        if (fileId.version >= 4) {
            versionDependentFields += 1
            buf.get() // sleepQuality
        }

        // 心率样本段
        if ((header and (1 shl (5 - versionDependentFields))) != 0) {
            val unit = buf.short.toInt() and 0xffff
            val count = buf.short.toInt() and 0xffff
            if (count > 0) {
                if (fileId.version >= 2) buf.int // firstRecordTime
                if (buf.remaining() < count) return ParsedFile(emptyList(), emptyList())
                buf.position(buf.position() + count)
            }
            if (unit == 0) Unit
        }
        // SpO2 段
        if ((header and (1 shl (4 - versionDependentFields))) != 0) {
            buf.short
            val count = buf.short.toInt() and 0xffff
            if (count > 0) {
                if (fileId.version >= 2) buf.int
                if (buf.remaining() < count) return ParsedFile(emptyList(), emptyList())
                buf.position(buf.position() + count)
            }
        }
        // 鼾声段
        if (fileId.version >= 3 && (header and (1 shl (3 - versionDependentFields))) != 0) {
            buf.short
            val count = buf.short.toInt() and 0xffff
            if (count > 0) {
                if (fileId.version >= 2) buf.int
                val skip = count * 4
                if (buf.remaining() < skip) return ParsedFile(emptyList(), emptyList())
                buf.position(buf.position() + skip)
            }
        }

        val stages = ArrayList<StagePoint>()
        var summary: SleepSummary? = null

        while (buf.remaining() >= 17) {
            if (!readStagePacketHeader(buf)) break
            buf.get() // headerLen（通常是 17）
            if (buf.remaining() < 12) break
            val ts = buf.long
            buf.get() // parity
            val type = buf.get().toInt() and 0xff
            val dataLen = ((buf.get().toInt() and 0xff) shl 8) or (buf.get().toInt() and 0xff)
            if (type == 0x2 || type == 0x3 || type == 0x9 || type == 0xc || type == 0xd ||
                type == 0xe || type == 0xf
            ) {
                continue
            }
            if (dataLen > buf.remaining()) break
            val data = ByteArray(dataLen)
            buf.get(data)
            val dataBuf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
            when (type) {
                16 -> {
                    if (dataLen < 12) continue
                    dataBuf.get() // sleep_index + wake_count
                    val sleepDuration = dataBuf.short.toInt() and 0xffff
                    val wakeDuration = dataBuf.short.toInt() and 0xffff
                    val light = dataBuf.short.toInt() and 0xffff
                    val rem = dataBuf.short.toInt() and 0xffff
                    val deep = dataBuf.short.toInt() and 0xffff
                    dataBuf.get() // has_rem / has_stage
                    dataBuf.get() // unk
                    summary = SleepSummary(
                        bedTimeSeconds = bedTime,
                        wakeupTimeSeconds = wakeupTime,
                        sleepDuration = sleepDuration,
                        wakeDuration = wakeDuration,
                        lightDuration = light,
                        remDuration = rem,
                        deepDuration = deep,
                    )
                }

                17 -> {
                    var currentTime = ts * 1000L
                    for (i in 0 until dataLen / 2) {
                        val v = dataBuf.short.toInt() and 0xffff
                        val stage = v ushr 12
                        val offsetMinutes = v and 0xfff
                        stages.add(StagePoint(currentTime, decodeSleepDetailsStage(stage)))
                        currentTime += offsetMinutes * 60_000L
                    }
                }
            }
        }

        if (bedTime <= 0 || wakeupTime <= 0) {
            return ParsedFile(emptyList(), emptyList())
        }
        val samples = stagePointsToSamples(stages, bedTime.toLong(), wakeupTime.toLong(), zone)
        val nights = if (samples.any { ActivitySync.isSleepMinute(it) }) {
            emptyList()
        } else {
            summary?.let { listOf(summaryToNight(it, zone)) } ?: emptyList()
        }
        return ParsedFile(samples, nights)
    }

    private fun readStagePacketHeader(buffer: ByteBuffer): Boolean {
        while (buffer.remaining() >= 17) {
            if (buffer.int != 0xfffcfafb.toInt()) {
                buffer.position(buffer.position() - 3)
                continue
            }
            return true
        }
        return false
    }

    private fun decodeSleepDetailsStage(rawStage: Int): StageKind = when (rawStage) {
        0 -> StageKind.AWAKE
        1 -> StageKind.LIGHT
        2 -> StageKind.DEEP
        3 -> StageKind.REM
        4 -> StageKind.NOT_SLEEP
        else -> StageKind.NA
    }

    // ------------------------------------------------------------------
    // 旧式睡眠分期（subtype 3，版本 2）
    // ------------------------------------------------------------------

    private fun parseSleepStages(
        fileId: FileId,
        bytes: ByteArray,
        zone: ZoneId,
        onLog: (String) -> Unit,
    ): ParsedFile {
        if (fileId.version != 2) {
            onLog("睡眠分期 v${fileId.version} 暂不支持（${bytes.size} 字节）")
            return ParsedFile(emptyList(), emptyList())
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.limit() < 39) return ParsedFile(emptyList(), emptyList())
        buf.position(8)
        buf.position(buf.position() + 7) // unk1
        buf.short // sleepDuration
        val bedTime = buf.int
        val wakeupTime = buf.int
        buf.position(buf.position() + 3) // unk2
        val deep = buf.short.toInt() and 0xffff
        val light = buf.short.toInt() and 0xffff
        val rem = buf.short.toInt() and 0xffff
        val wake = buf.short.toInt() and 0xffff
        buf.get() // unk3
        val stages = ArrayList<StagePoint>()
        while (buf.remaining() >= 5) {
            val time = buf.int
            val phase = buf.get().toInt() and 0xff
            stages.add(StagePoint(time * 1000L, decodeStagesPhase(phase)))
        }
        if (bedTime <= 0 || wakeupTime <= 0) return ParsedFile(emptyList(), emptyList())
        val samples = stagePointsToSamples(stages, bedTime.toLong(), wakeupTime.toLong(), zone)
        val summary = SleepSummary(
            bedTimeSeconds = bedTime,
            wakeupTimeSeconds = wakeupTime,
            sleepDuration = deep + light + rem,
            wakeDuration = wake,
            lightDuration = light,
            remDuration = rem,
            deepDuration = deep,
        )
        val nights = if (samples.any { ActivitySync.isSleepMinute(it) }) {
            emptyList()
        } else {
            listOf(summaryToNight(summary, zone))
        }
        return ParsedFile(samples, nights)
    }

    private fun decodeStagesPhase(phase: Int): StageKind = when (phase) {
        2 -> StageKind.DEEP
        3 -> StageKind.LIGHT
        4 -> StageKind.REM
        5 -> StageKind.AWAKE
        0 -> StageKind.NOT_SLEEP
        else -> StageKind.NA
    }

    // ------------------------------------------------------------------
    // 手动测量样本（subtype 6）
    // ------------------------------------------------------------------

    private fun parseManualSamples(fileId: FileId, bytes: ByteArray, zone: ZoneId): List<MinuteSample> {
        if (fileId.version != 2) return emptyList()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.limit() < 8 + 4) return emptyList()
        buf.limit(buf.limit() - 4) // 去掉 CRC
        buf.position(8)
        val out = ArrayList<MinuteSample>()
        while (buf.remaining() >= 5) {
            val ts = buf.int.toLong() and 0xffffffffL
            val type = buf.get().toInt() and 0xff
            val value: Int
            when (type) {
                MANUAL_TYPE_HR, MANUAL_TYPE_SPO2, MANUAL_TYPE_STRESS -> {
                    if (buf.remaining() < 1) break
                    value = buf.get().toInt() and 0xff
                }

                MANUAL_TYPE_TEMPERATURE -> {
                    if (buf.remaining() < 4) break
                    value = buf.int
                }

                else -> return emptyList() // 不知道长度就没法继续
            }
            if (value == 0) continue
            if (type == MANUAL_TYPE_HR) {
                val time = Instant.ofEpochSecond(ts).atZone(zone).toLocalDateTime()
                    .truncatedTo(ChronoUnit.MINUTES)
                out.add(
                    MinuteSample(
                        time = time,
                        kind = 0,
                        intensity = 0,
                        steps = 0,
                        heartRate = value,
                        sleepLevel = 0,
                        deepRaw = ActivitySync.NO_SLEEP_STAGE,
                        remRaw = ActivitySync.NO_SLEEP_STAGE,
                    ),
                )
            }
        }
        return out
    }

    // ------------------------------------------------------------------
    // 分期时间线 → 分钟样本 / 汇总 → 睡眠夜
    // ------------------------------------------------------------------

    private fun stagePointsToSamples(
        points: List<StagePoint>,
        bedTimeSeconds: Long,
        wakeupTimeSeconds: Long,
        zone: ZoneId,
    ): List<MinuteSample> {
        if (points.isEmpty()) return emptyList()
        val sorted = points.sortedBy { it.timestampMs }
        val startMs = minOf(sorted.first().timestampMs, bedTimeSeconds * 1000L)
        val lastMs = sorted.last().timestampMs
        val endMs = maxOf(lastMs, wakeupTimeSeconds * 1000L).coerceAtMost(startMs + 24 * 3600_000L)
        if (endMs <= startMs) return emptyList()
        val out = ArrayList<MinuteSample>()
        var t = startMs - (startMs % 60_000L) // 对齐到整分钟
        var idx = 0
        while (t < endMs) {
            while (idx + 1 < sorted.size && sorted[idx + 1].timestampMs <= t) idx++
            val stage = if (sorted[idx].timestampMs <= t) sorted[idx].stage else sorted[idx].stage
            val time = Instant.ofEpochMilli(t).atZone(zone).toLocalDateTime()
            out.add(sampleForStage(time, stage))
            t += 60_000L
        }
        return out
    }

    private fun sampleForStage(time: LocalDateTime, stage: StageKind): MinuteSample {
        val sleeping = stage == StageKind.LIGHT || stage == StageKind.DEEP || stage == StageKind.REM
        val deepRaw = when (stage) {
            StageKind.DEEP -> 50
            StageKind.LIGHT, StageKind.REM -> 0
            else -> ActivitySync.NO_SLEEP_STAGE
        }
        val remRaw = when (stage) {
            StageKind.REM -> 60
            StageKind.LIGHT, StageKind.DEEP -> 0
            else -> ActivitySync.NO_SLEEP_STAGE
        }
        return MinuteSample(
            time = time,
            kind = if (sleeping) ActivitySync.KIND_SLEEP else 0,
            intensity = 0,
            steps = 0,
            heartRate = 0,
            sleepLevel = 0,
            deepRaw = deepRaw,
            remRaw = remRaw,
        )
    }

    private fun summaryToNight(summary: SleepSummary, zone: ZoneId): SleepNightRecord {
        val deep = summary.deepDuration
        val rem = summary.remDuration
        val light = summary.lightDuration
        val total = (light + deep + rem).let { if (it > 0) it else summary.sleepDuration }
        val bed = Instant.ofEpochSecond(summary.bedTimeSeconds.toLong()).atZone(zone)
        val wake = Instant.ofEpochSecond(summary.wakeupTimeSeconds.toLong()).atZone(zone)
        return SleepNightRecord(
            epochDay = wake.toLocalDate().toEpochDay(),
            totalMinutes = total,
            score = ActivitySync.sleepScore(total, deep, rem),
            bedMinutes = bed.hour * 60 + bed.minute,
            wakeMinutes = wake.hour * 60 + wake.minute,
            deepMinutes = deep,
            lightMinutes = light,
            remMinutes = rem,
            awakeMinutes = summary.wakeDuration,
        )
    }
}
