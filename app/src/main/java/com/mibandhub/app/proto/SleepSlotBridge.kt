package com.mibandhub.app.proto

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 表盘「借槽」显示昨睡 / 今起时间的协议编码。
 *
 * Mi Band 5 的 UIHH 表盘格式没有睡眠数据块，所以自定义表盘
 * （`watchface/config.json` 里 `sleepViaBorrowedSlots: true`）借了两个低频时间槽：
 *
 * - 昨睡 → `Time.SunsetTimeNumber`；
 * - 今起 → `Time.SunriseTimeNumber`。
 *
 * 两者在**同一个**日出/日落报文里，一次 chunked 写入即可。旧版本把「今起」写进
 * 闹钟槽 9（`Alarm.Number`），真机上表盘的 Alarm 块不渲染，还会让手环每天在
 * 起床时间真的振动；现在 [alarmPacket] 只用来写一条 disabled 报文，把那个
 * 遗留的假闹钟关掉。
 *
 * 两条报文均逐字节对照 Gadgetbridge `HuamiSupport`（0.47.2，Mi Band 5 走经典 Huami 协议）：
 *
 * ```
 * 日出/日落（chunked 00000020，type = 1，10 字节 payload）：
 *   10 <timestamp u32le> <tz 15分钟单位> <sunriseH> <sunriseM> <sunsetH> <sunsetM>
 *
 * 闹钟（写 00000003，5 字节；仅用于关闭旧槽 9）：
 *   02 <0x00 | slot> <hour> <minute> <daysMask>
 * ```
 *
 * 注意：借槽会让手环「日出日落」页里的日出/日落显示起床/昨睡时间。用户可在
 * 设置里关掉这个桥接。
 */
object SleepSlotBridge {

    /** 旧版借用的闹钟槽；现在只用来写 enabled=false 把它关掉。 */
    const val ALARM_SLOT = 9

    /** 日出/日落报文的命令号。 */
    private const val CMD_SUNRISE_SUNSET = 0x10

    /** 周一到周日全选（Gadgetbridge Alarm.ALARM_MON..ALARM_SUN）。 */
    private const val DAYS_EVERY_DAY = 0x7F

    /** 闹钟写入报文（仅用于关闭旧版借的槽 9：enabled=false）。 */
    fun alarmPacket(slot: Int, hour: Int, minute: Int, enabled: Boolean = true): ByteArray {
        require(slot in 0..9) { "闹钟槽越界: $slot" }
        require(hour in 0..23 && minute in 0..59) { "时间越界: $hour:$minute" }
        // 对齐 Gadgetbridge queueAlarm：Mi Band 5 支持 snooze，启用时
        // actionMask = 0x80（启用）| 0x40（不贪睡）。少了 0x40，手环会把
        // 这条闹钟当成无效/不完整，表盘的 Alarm 槽就一直是空的。
        val action = if (enabled) 0xC0 else 0x00
        return byteArrayOf(
            0x02,
            (action or slot).toByte(),
            hour.toByte(),
            minute.toByte(),
            DAYS_EVERY_DAY.toByte(),
        )
    }

    /**
     * 日出/日落报文。表盘借的是 `SunsetTimeNumber`，所以 [sunsetHour]/[sunsetMinute]
     * 填昨睡时间；[sunriseHour]/[sunriseMinute] 照常填真实日出，不一起污染。
     */
    fun sunriseSunsetPacket(
        timestampSeconds: Int,
        timezoneOffsetQuarterHours: Int,
        sunriseHour: Int = 0,
        sunriseMinute: Int = 0,
        sunsetHour: Int,
        sunsetMinute: Int,
    ): ByteArray = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
        .put(CMD_SUNRISE_SUNSET.toByte())
        .putInt(timestampSeconds)
        .put(timezoneOffsetQuarterHours.toByte())
        .put(sunriseHour.coerceIn(0, 23).toByte())
        .put(sunriseMinute.coerceIn(0, 59).toByte())
        .put(sunsetHour.coerceIn(0, 23).toByte())
        .put(sunsetMinute.coerceIn(0, 59).toByte())
        .array()
}
