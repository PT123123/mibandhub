package com.mibandhub.app.proto

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 天气下发协议（Mi Band 3/4/5 通用）。
 *
 * 手环天气页显示「连接 APP 更新天气」= 它从没收到过手机推的天气。Mi Band 5
 * 没有独立的天气特征，走和通知同一条 **chunked 通道（00000020）**，子类型 **1**
 * （通知是 0、设置是 2）；一次下发是四条独立报文：
 *
 * ```
 * 02 <时间戳 u32le> <时区×4> <天气码> <当前温度> <天气描述 UTF-8> 00   当前天气
 * 04 <时间戳 u32le> <时区×4> <AQI i16le>  "(n/a)" 00              空气质量（未知）
 * 01 <时间戳 u32le> <时区×4> <天数> [<码><码><最高><最低><描述>00]×N  预报（第 0 天是今天）
 * 08 <城市名 UTF-8> 00                                            定位城市
 * ```
 *
 * 字节布局逐字段对照 Gadgetbridge `HuamiSupport.onSendWeather`
 *（`supportsConditionString = true`，MB5 走的就是这条分支），
 * 温度是摄氏度的有符号单字节，时区单位是 **15 分钟**（UTC+8 → 32）。
 * 天气码是华米自己的枚举（[clear]…[windAndRain]），不是 WMO / OpenWeatherMap 的码，
 * 由 [fromWmoCode] 做映射。
 */
object Weather {

    /** chunked 通道上的天气子类型。 */
    const val CHUNKED_TYPE_WEATHER = 1

    /** 报文里的天气码（华米枚举，GB HuamiWeatherConditions）。 */
    const val CLEAR = 0
    const val SCATTERED_CLOUDS = 1
    const val CLOUDY = 2
    const val RAIN_WITH_SUN = 3
    const val THUNDERSTORM = 4
    const val HAIL = 5
    const val RAIN_AND_SNOW = 6
    const val LIGHT_RAIN = 7
    const val MEDIUM_RAIN = 8
    const val HEAVY_RAIN = 9
    const val EXTREME_RAIN = 10
    const val SUPER_EXTREME_RAIN = 11
    const val TORRENTIAL_RAIN = 12
    const val SNOW_AND_SUN = 13
    const val LIGHT_SNOW = 14
    const val MEDIUM_SNOW = 15
    const val HEAVY_SNOW = 16
    const val EXTREME_SNOW = 17
    const val MIST = 18
    const val DRIZZLE = 19
    const val WIND_AND_RAIN = 20

    /** 描述文字上限 —— 手环只显示一小行，留足余量也避免单条报文过长。 */
    private const val MAX_CONDITION_BYTES = 32

    /** 城市名上限。 */
    private const val MAX_LOCATION_BYTES = 64

    /** 预报最多 6 天（加上今天共 7 天）—— GB 对 Huami 设备的统一上限。 */
    const val MAX_FORECAST_DAYS = 6

    /** 预报里的一天。 */
    data class Day(
        val condition: Int,
        val conditionText: String,
        val maxTemp: Int,
        val minTemp: Int,
    )

    /**
     * 一次下发的完整快照。时间戳与温度都由数据源算好，协议层只负责编码。
     *
     * @param timezoneOffsetQuarterHours 时区偏移，单位 15 分钟（东八区 = 32）
     */
    data class Spec(
        val timestampSeconds: Int,
        val timezoneOffsetQuarterHours: Int,
        val condition: Int,
        val conditionText: String,
        val currentTemp: Int,
        val todayMaxTemp: Int,
        val todayMinTemp: Int,
        val forecasts: List<Day>,
        val location: String,
    )

    /** 当前天气（命令 0x02）。 */
    fun buildCurrent(spec: Spec): ByteArray {
        val text = Notify.truncateUtf8(spec.conditionText, MAX_CONDITION_BYTES)
            .toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(8 + text.size + 1).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x02)
        buf.putInt(spec.timestampSeconds)
        buf.put((spec.timezoneOffsetQuarterHours).toByte())
        buf.put(spec.condition.toByte())
        buf.put(clampTemp(spec.currentTemp).toByte())
        buf.put(text)
        buf.put(0)
        return buf.array()
    }

    /** 空气质量（命令 0x04）。GB 对没有 AQI 数据的设备也发这条，值 -1 = 未知。 */
    fun buildAqi(spec: Spec): ByteArray {
        val text = "(n/a)".toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(8 + text.size + 1).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x04)
        buf.putInt(spec.timestampSeconds)
        buf.put((spec.timezoneOffsetQuarterHours).toByte())
        buf.putShort(-1)
        buf.put(text)
        buf.put(0)
        return buf.array()
    }

    /**
     * 预报（命令 0x01）。第 0 天固定是「今天」（用当前天气的码与今日高低温），
     * 后面跟 [Spec.forecasts]。每一天的天气码写两遍 —— GB 就是这么发的，
     * 手环按「白天码 + 夜间码」读。
     */
    fun buildForecast(spec: Spec): ByteArray {
        val forecastDays = spec.forecasts.take(MAX_FORECAST_DAYS)
        val days = ArrayList<Day>(forecastDays.size + 1)
        days += Day(spec.condition, spec.conditionText, spec.todayMaxTemp, spec.todayMinTemp)
        days += forecastDays

        val bytesPerDay = 4
        var payload = 0
        for (day in days) payload += bytesPerDay + 1 + day.conditionText.toByteArray(Charsets.UTF_8).size
        // 报文头 7 字节：命令 + 时间戳 + 时区 + 天数
        val buf = ByteBuffer.allocate(7 + payload).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x01)
        buf.putInt(spec.timestampSeconds)
        buf.put((spec.timezoneOffsetQuarterHours).toByte())
        buf.put(days.size.toByte())
        for (day in days) {
            val text = Notify.truncateUtf8(day.conditionText, MAX_CONDITION_BYTES)
                .toByteArray(Charsets.UTF_8)
            buf.put(day.condition.toByte())
            buf.put(day.condition.toByte())
            buf.put(clampTemp(day.maxTemp).toByte())
            buf.put(clampTemp(day.minTemp).toByte())
            buf.put(text)
            buf.put(0)
        }
        return buf.array()
    }

    /** 定位城市（命令 0x08）。手环天气页标题显示它。 */
    fun buildLocation(spec: Spec): ByteArray {
        val text = Notify.truncateUtf8(spec.location, MAX_LOCATION_BYTES)
            .toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(2 + text.size)
        buf.put(0x08)
        buf.put(text)
        buf.put(0)
        return buf.array()
    }

    /** 一次下发的四条报文，顺序与 GB 一致（当前天气 → AQI → 预报 → 城市）。 */
    fun packets(spec: Spec): List<Pair<String, ByteArray>> = listOf(
        "当前天气" to buildCurrent(spec),
        "空气质量" to buildAqi(spec),
        "天气预报" to buildForecast(spec),
        "定位城市" to buildLocation(spec),
    )

    /** 温度是单字节有符号数，超出范围就夹住，别让 -200°C 这种值绕回成正数。 */
    internal fun clampTemp(temp: Int): Int = temp.coerceIn(-128, 127)

    /**
     * WMO 天气码（Open-Meteo 的 `weather_code`）→ 华米天气码。
     * 分组依据 WMO 4677 的常用区间，映射到 Mi Band 能画的图标。
     */
    fun fromWmoCode(code: Int): Int = when (code) {
        0 -> CLEAR
        1 -> SCATTERED_CLOUDS
        2 -> SCATTERED_CLOUDS
        3 -> CLOUDY
        45, 48 -> MIST
        51, 53, 55 -> DRIZZLE
        56, 57 -> MEDIUM_RAIN // 冻雨
        61 -> LIGHT_RAIN
        63 -> MEDIUM_RAIN
        65 -> HEAVY_RAIN
        66, 67 -> MEDIUM_RAIN
        71 -> LIGHT_SNOW
        73 -> MEDIUM_SNOW
        75 -> HEAVY_SNOW
        77 -> LIGHT_SNOW
        80 -> LIGHT_RAIN // 阵雨
        81 -> MEDIUM_RAIN
        82 -> HEAVY_RAIN
        85 -> LIGHT_SNOW
        86 -> HEAVY_SNOW
        95 -> THUNDERSTORM
        96, 99 -> HAIL
        else -> CLOUDY
    }

    /** WMO 天气码 → 手环上显示的中文描述。 */
    fun describeWmo(code: Int): String = when (code) {
        0 -> "晴"
        1 -> "晴间多云"
        2 -> "多云"
        3 -> "阴"
        45, 48 -> "雾"
        51, 53, 55 -> "毛毛雨"
        56, 57 -> "冻雨"
        61 -> "小雨"
        63 -> "中雨"
        65 -> "大雨"
        66, 67 -> "冻雨"
        71 -> "小雪"
        73 -> "中雪"
        75 -> "大雪"
        77 -> "米雪"
        80 -> "阵雨"
        81 -> "强阵雨"
        82 -> "暴雨"
        85 -> "阵雪"
        86 -> "强阵雪"
        95 -> "雷阵雨"
        96, 99 -> "雷阵雨伴冰雹"
        else -> "阴"
    }
}
