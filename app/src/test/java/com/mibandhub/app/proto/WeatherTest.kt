package com.mibandhub.app.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 天气报文是照 Gadgetbridge 的字节布局手写的，这里把「已知输入 → 精确字节」
 * 固化下来：字段顺序、字节序（小端）、时区单位（15 分钟）、有符号温度
 * 任何一处写反，手环都会静默不认（天气页继续显示「连接 APP 更新天气」）。
 */
class WeatherTest {

    private fun spec(
        conditionText: String = "阴",
        currentTemp: Int = 18,
        todayMaxTemp: Int = 20,
        todayMinTemp: Int = 14,
        forecasts: List<Weather.Day> = emptyList(),
    ) = Weather.Spec(
        timestampSeconds = 0x11223344,
        timezoneOffsetQuarterHours = 32, // UTC+8
        condition = Weather.CLOUDY,
        conditionText = conditionText,
        currentTemp = currentTemp,
        todayMaxTemp = todayMaxTemp,
        todayMinTemp = todayMinTemp,
        forecasts = forecasts,
        location = "广州",
    )

    private fun ByteArray.hex(): String = joinToString(" ") { "%02x".format(it) }

    @Test
    fun `当前天气 字段顺序与小端编码`() {
        val bytes = Weather.buildCurrent(spec())
        // 02 | 时间戳 44 33 22 11 | 时区 20 (=8h*4) | 阴 02 | 18°C 12 | "阴" e9 98 b4 | 00
        assertEquals("02 44 33 22 11 20 02 12 e9 98 b4 00", bytes.hex())
    }

    @Test
    fun `空气质量 未知值 -1 与小端 short`() {
        val bytes = Weather.buildAqi(spec())
        assertEquals("04 44 33 22 11 20 ff ff 28 6e 2f 61 29 00", bytes.hex())
    }

    @Test
    fun `预报 第 0 天是今天 天气码写两遍`() {
        val bytes = Weather.buildForecast(
            spec(
                forecasts = listOf(
                    Weather.Day(Weather.LIGHT_RAIN, "小雨", 16, 9),
                ),
            ),
        )
        // 01 | 时间戳 | 时区 | 天数 02
        // 今天：02 02 20 14 "阴" 00
        // 明天：07 07 10 09 "小雨" 00
        assertEquals(
            "01 44 33 22 11 20 02 " +
                "02 02 14 0e e9 98 b4 00 " +
                "07 07 10 09 e5 b0 8f e9 9b a8 00",
            bytes.hex(),
        )
    }

    @Test
    fun `温度是单字节有符号数`() {
        val bytes = Weather.buildCurrent(spec(currentTemp = -5))
        assertEquals("fb", bytes.copyOfRange(7, 8).hex())
        assertEquals(-128, Weather.clampTemp(-200))
        assertEquals(127, Weather.clampTemp(200))
    }

    @Test
    fun `定位城市 以 0x08 开头并以 0 结尾`() {
        val bytes = Weather.buildLocation(spec())
        assertEquals("08 e5 b9 bf e5 b7 9e 00", bytes.hex())
    }

    @Test
    fun `一次下发四条报文 顺序固定`() {
        val packets = Weather.packets(spec())
        assertEquals(listOf("当前天气", "空气质量", "天气预报", "定位城市"), packets.map { it.first })
        assertArrayEquals(Weather.buildCurrent(spec()), packets[0].second)
        assertArrayEquals(Weather.buildAqi(spec()), packets[1].second)
        assertArrayEquals(Weather.buildForecast(spec()), packets[2].second)
        assertArrayEquals(Weather.buildLocation(spec()), packets[3].second)
    }

    @Test
    fun `WMO 天气码映射到华米图标`() {
        assertEquals(Weather.CLEAR, Weather.fromWmoCode(0))
        assertEquals(Weather.SCATTERED_CLOUDS, Weather.fromWmoCode(2))
        assertEquals(Weather.CLOUDY, Weather.fromWmoCode(3))
        assertEquals(Weather.DRIZZLE, Weather.fromWmoCode(51))
        assertEquals(Weather.LIGHT_RAIN, Weather.fromWmoCode(61))
        assertEquals(Weather.HEAVY_RAIN, Weather.fromWmoCode(82))
        assertEquals(Weather.LIGHT_SNOW, Weather.fromWmoCode(71))
        assertEquals(Weather.THUNDERSTORM, Weather.fromWmoCode(95))
        assertEquals(Weather.HAIL, Weather.fromWmoCode(99))
    }

    @Test
    fun `天气描述是中文`() {
        assertEquals("晴", Weather.describeWmo(0))
        assertEquals("多云", Weather.describeWmo(2))
        assertEquals("小雨", Weather.describeWmo(61))
        assertEquals("雷阵雨", Weather.describeWmo(95))
    }

    @Test
    fun `预报最多 6 天`() {
        val days = (1..10).map { Weather.Day(Weather.CLEAR, "晴", 20, 10) }
        val bytes = Weather.buildForecast(spec(forecasts = days))
        // 第 7 字节是天数：今天 1 + 最多 6 天
        assertEquals(7, bytes[6].toInt())
    }
}
