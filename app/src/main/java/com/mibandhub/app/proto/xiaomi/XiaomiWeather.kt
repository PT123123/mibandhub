package com.mibandhub.app.proto.xiaomi

import com.mibandhub.app.proto.Weather
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 小米 Vela 天气协议（Command type=10）。
 *
 * 照 Gadgetbridge `XiaomiWeatherService` 移植：当前天气（subtype 0）、每日预报（1）、
 * 添加/设置城市（7/6）、温度单位偏好（10）。手环在需要天气时会主动发 subtype 3
 * （请求某城市的天气），收到后用上次下发的快照重发一遍即可。
 *
 * 我们的 [Weather.Spec] 只有温度/天气码/城市（没有湿度、风速、日出日落等），
 * 这些字段按「0 / 空」发 —— 手环照样能显示温度、天气图标和预报高低温。
 */
object XiaomiWeather {

    const val TYPE_WEATHER = 10
    const val CMD_SET_CURRENT = 0
    const val CMD_UPDATE_DAILY_FORECAST = 1
    const val CMD_UPDATE_HOURLY_FORECAST = 2
    const val CMD_REQUEST_CONDITIONS = 3
    const val CMD_GET_LOCATIONS = 5
    const val CMD_SET_LOCATIONS = 6
    const val CMD_ADD_LOCATION = 7
    const val CMD_REMOVE_LOCATIONS = 8
    const val CMD_GET_WEATHER_PREFS = 9
    const val CMD_SET_WEATHER_PREFS = 10

    /** 华米天气码（0..20）→ 小米天气码（XiaomiWeatherConditions 0..33）。 */
    fun conditionCode(huamiCode: Int): Int = when (huamiCode) {
        in 0..18 -> huamiCode
        19 -> 7 // 毛毛雨 → 小雨
        20 -> 30 // 风雨 → 大风
        else -> 2 // 阴
    }

    private fun cmd(subtype: Int, weather: PbWriter.() -> Unit): ByteArray {
        val w = PbWriter().uint(1, TYPE_WEATHER.toLong()).uint(2, subtype.toLong())
        w.message(12, PbWriter().apply(weather))
        return w.toByteArray()
    }

    private fun unitValue(value: Int, unit: String): PbWriter =
        PbWriter().string(1, unit).sint(2, value)

    private fun metadata(spec: Weather.Spec): PbWriter =
        PbWriter()
            .string(1, isoTimestamp(spec.timestampSeconds))
            .string(2, "")
            .string(3, spec.location)
            .string(4, locationKey(spec.location))
            .bool(5, true)

    private fun locationKey(name: String): String =
        "accu:${Math.abs(name.hashCode()) % 1000000}"

    private fun isoTimestamp(seconds: Int): String {
        val text = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)
            .format(Date(seconds * 1000L))
        // +0800 → +08:00
        return if (text.length >= 23) text.substring(0, 22) + ":" + text.substring(22) else text
    }

    fun addLocation(spec: Weather.Spec): ByteArray = cmd(CMD_ADD_LOCATION) {
        message(
            5,
            PbWriter().string(1, locationKey(spec.location)).string(2, spec.location),
        )
    }

    fun setLocations(spec: Weather.Spec): ByteArray = cmd(CMD_SET_LOCATIONS) {
        message(
            4,
            PbWriter().message(
                1,
                PbWriter().string(1, locationKey(spec.location)).string(2, spec.location),
            ),
        )
    }

    fun getLocations(): ByteArray = cmd(CMD_GET_LOCATIONS) {}

    fun setTemperatureScaleCelsius(): ByteArray = cmd(CMD_SET_WEATHER_PREFS) {
        message(6, PbWriter().uint(1, 1))
    }

    fun currentConditions(spec: Weather.Spec): ByteArray = cmd(CMD_SET_CURRENT) {
        message(
            1,
            PbWriter()
                .message(1, metadata(spec))
                .uint(2, conditionCode(spec.condition).toLong())
                .message(3, unitValue(spec.currentTemp, "℃"))
                .message(4, unitValue(0, "%"))
                .message(5, unitValue(0, "0"))
                .message(6, unitValue(0, ""))
                .message(7, unitValue(0, "Unknown"))
                .message(8, PbWriter())
                .float(9, 0f),
        )
    }

    fun dailyForecast(spec: Weather.Spec): ByteArray = cmd(CMD_UPDATE_DAILY_FORECAST) {
        val entries = PbWriter()
        // 第 0 天 = 今天（用当前天气 + 今日高低温）
        entries.message(
            1,
            forecastEntry(
                condition = conditionCode(spec.condition),
                minTemp = spec.todayMinTemp,
                maxTemp = spec.todayMaxTemp,
            ),
        )
        spec.forecasts.take(6).forEach { day ->
            entries.message(
                1,
                forecastEntry(
                    condition = conditionCode(day.condition),
                    minTemp = day.minTemp,
                    maxTemp = day.maxTemp,
                ),
            )
        }
        message(2, PbWriter().message(1, metadata(spec)).message(2, entries))
    }

    private fun forecastEntry(condition: Int, minTemp: Int, maxTemp: Int): PbWriter =
        PbWriter()
            .message(1, unitValue(0, "Unknown"))
            .message(2, PbWriter().sint(1, condition).sint(2, condition))
            .message(3, PbWriter().sint(1, minTemp).sint(2, maxTemp))
            .string(4, "℃")
            .message(5, PbWriter().string(1, "").string(2, ""))
}
