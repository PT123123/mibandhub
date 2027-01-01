package com.mibandhub.app.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * 睡眠借槽的字节布局照 Gadgetbridge 0.47.2 HuamiSupport 手写，
 * 这里把「已知输入 → 精确字节」固化下来，避免字段顺序或掩码改错后手环静默不认。
 */
class SleepSlotBridgeTest {

    private fun ByteArray.hex(): String = joinToString(" ") { "%02x".format(it) }

    @Test
    fun `闹钟写入 5 字节 槽9 启用 每天重复`() {
        // 02 | 0x80|0x40（启用|不贪睡）|slot(9)=c9 | 23=17 | 30=1e | 周一..周日=7f
        assertEquals(
            "02 c9 17 1e 7f",
            SleepSlotBridge.alarmPacket(SleepSlotBridge.ALARM_SLOT, 23, 30).hex(),
        )
        // 禁用：actionMask=0
        assertEquals(
            "02 09 07 0a 7f",
            SleepSlotBridge.alarmPacket(9, 7, 10, enabled = false).hex(),
        )
    }

    @Test
    fun `日出日落 10 字节 小端时间戳与日落字段`() {
        // 10 | ts 44 33 22 11 | tz 20 (=UTC+8 的 32 个 15 分钟) | 日出 00 00 | 昨睡 17 1e
        assertEquals(
            "10 44 33 22 11 20 00 00 17 1e",
            SleepSlotBridge.sunriseSunsetPacket(
                timestampSeconds = 0x11223344,
                timezoneOffsetQuarterHours = 32,
                sunsetHour = 23,
                sunsetMinute = 30,
            ).hex(),
        )
        // 日出字段照常填真实值，不被昨睡覆盖
        assertEquals(
            "10 44 33 22 11 20 06 0c 07 0a",
            SleepSlotBridge.sunriseSunsetPacket(
                timestampSeconds = 0x11223344,
                timezoneOffsetQuarterHours = 32,
                sunriseHour = 6,
                sunriseMinute = 12,
                sunsetHour = 7,
                sunsetMinute = 10,
            ).hex(),
        )
    }

    @Test
    fun `越界槽位与时间直接拒绝`() {
        assertThrows(IllegalArgumentException::class.java) {
            SleepSlotBridge.alarmPacket(10, 7, 10)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SleepSlotBridge.alarmPacket(9, 24, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SleepSlotBridge.alarmPacket(9, 7, 60)
        }
    }
}
