package com.mibandhub.app.data

import android.util.Log
import com.mibandhub.app.proto.Weather
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.roundToInt

/**
 * 手环天气的数据源。
 *
 * 天气本身用 **Open-Meteo**（免 key、免注册，WMO 天气码 + 每日高低温一次给全），
 * 定位分两条路：
 *
 *  - 用户在「数据同步 → 天气」里填了城市 → Open-Meteo 的地理编码接口把城市名换成坐标；
 *  - 留空 → 按网络出口 IP 自动定位。主用 ip-api.com（直接给经纬度 + 城市名），
 *    拿不到就退到 api.vore.top（国内可用的纯城市名接口）再走地理编码。
 *
 * 不用系统定位是刻意的：天气只要城市级精度，为它申请定位权限不值得；
 * IP 定位在平板上实测也能落到城市（广州），换城市/换网络会跟着变。
 * 手填城市则覆盖自动结果，适合 IP 归属地不准的情况。
 */
object WeatherRepository {

    private const val TAG = "WeatherRepository"

    /** IP 定位结果缓存时长：一个进程里不必每 30 分钟都问一次出口 IP。 */
    private const val LOCATION_CACHE_MS = 60 * 60_000L

    private const val USER_AGENT = "shouhuan-weather/1.0 (Android)"

    private const val FORECAST_DAYS = 7

    data class Location(val name: String, val latitude: Double, val longitude: Double)

    /** 一次天气快照：协议层 [Weather.Spec] 的原料，不含时间戳（下发时现取）。 */
    data class Report(
        val locationName: String,
        val currentTemp: Int,
        val condition: Int,
        val conditionText: String,
        val todayMaxTemp: Int,
        val todayMinTemp: Int,
        val forecasts: List<Weather.Day>,
        val timezoneOffsetQuarterHours: Int,
    ) {
        /** 给界面/本地存储看的一行摘要。 */
        fun summary(): String = "$locationName ${currentTemp}°C $conditionText"
    }

    @Volatile
    private var cachedLocation: Location? = null

    @Volatile
    private var cachedLocationAt = 0L

    @Volatile
    private var cachedGeocode: Pair<String, Location>? = null

    /**
     * 取一份天气。
     *
     * @param manualCity 手填城市；空 = 自动定位
     * @throws IOException 定位或天气接口失败，message 是能直接给用户看的中文原因
     */
    suspend fun fetch(manualCity: String?): Report = withContext(Dispatchers.IO) {
        val location = if (!manualCity.isNullOrBlank()) {
            resolveCity(manualCity.trim())
        } else {
            resolveByIp()
        }
        fetchForecast(location)
    }

    // ------------------------------------------------------------------
    // 天气
    // ------------------------------------------------------------------

    private fun fetchForecast(location: Location): Report {
        val url = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=${location.latitude}&longitude=${location.longitude}" +
            "&current=temperature_2m,weather_code" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min" +
            "&timezone=auto&forecast_days=$FORECAST_DAYS"
        val root = JSONObject(httpGet(url))

        val tzSeconds = root.optInt("utc_offset_seconds", 0)
        // 协议单位是 15 分钟，且 GB 先截到整小时再 ×4（东八区 = 32）。
        val tzQuarterHours = tzSeconds / 3600 * 4

        val current = root.getJSONObject("current")
        val currentWmo = current.optInt("weather_code", 3)
        val currentTemp = current.getDouble("temperature_2m").roundToInt()

        val daily = root.getJSONObject("daily")
        val codes = daily.getJSONArray("weather_code")
        val maxTemps = daily.getJSONArray("temperature_2m_max")
        val minTemps = daily.getJSONArray("temperature_2m_min")
        val dayCount = minOf(codes.length(), maxTemps.length(), minTemps.length())
        if (dayCount == 0) throw IOException("天气接口没有返回预报数据")

        val todayWmo = codes.getInt(0)
        val forecasts = (1 until minOf(dayCount, FORECAST_DAYS)).map { i ->
            val wmo = codes.getInt(i)
            Weather.Day(
                condition = Weather.fromWmoCode(wmo),
                conditionText = Weather.describeWmo(wmo),
                maxTemp = maxTemps.getDouble(i).roundToInt(),
                minTemp = minTemps.getDouble(i).roundToInt(),
            )
        }

        val report = Report(
            locationName = location.name,
            currentTemp = currentTemp,
            condition = Weather.fromWmoCode(currentWmo),
            conditionText = Weather.describeWmo(currentWmo),
            todayMaxTemp = maxTemps.getDouble(0).roundToInt(),
            todayMinTemp = minTemps.getDouble(0).roundToInt(),
            forecasts = forecasts,
            timezoneOffsetQuarterHours = tzQuarterHours,
        )
        // 今日天气码以 current 为准（daily[0] 是当天汇总，可能和实时不同）。
        Log.d(
            TAG,
            "取到天气：${location.name} ${report.currentTemp}°C ${report.conditionText}" +
                "（今日 ${report.todayMinTemp}~${report.todayMaxTemp}，预报 ${forecasts.size} 天，" +
                "todayWmo=$todayWmo）",
        )
        return report
    }

    // ------------------------------------------------------------------
    // 定位
    // ------------------------------------------------------------------

    /**
     * 自动定位：出口 IP → 城市 + 坐标。
     * 先问 ip-api（一次拿全），失败再问 vore.top（只有城市名，需再地理编码）。
     */
    private fun resolveByIp(): Location {
        cachedLocation?.let {
            if (System.currentTimeMillis() - cachedLocationAt < LOCATION_CACHE_MS) return it
        }

        val fromIpApi = runCatching {
            val json = JSONObject(
                httpGet("http://ip-api.com/json/?lang=zh-CN&fields=status,message,city,regionName,lat,lon"),
            )
            if (json.optString("status") != "success") {
                throw IOException(json.optString("message", "ip-api 返回失败"))
            }
            val city = json.optString("city").ifBlank { json.optString("regionName") }
            if (city.isBlank()) throw IOException("ip-api 没有返回城市")
            Location(city, json.getDouble("lat"), json.getDouble("lon"))
        }.onFailure { Log.w(TAG, "ip-api 定位失败：${it.message}") }.getOrNull()
        if (fromIpApi != null) return cacheLocation(fromIpApi)

        // 兜底：国内可用的城市名接口，再走 Open-Meteo 地理编码取坐标。
        val fromVore = runCatching {
            val json = JSONObject(httpGet("https://api.vore.top/api/IPdata"))
            val city = json.getJSONObject("ipdata").optString("info2").ifBlank {
                throw IOException("vore.top 没有返回城市")
            }
            resolveCity(city)
        }.onFailure { Log.w(TAG, "vore.top 定位失败：${it.message}") }.getOrNull()
        if (fromVore != null) return cacheLocation(fromVore)

        throw IOException("定位失败：自动定位拿不到城市，请在设备页手填城市")
    }

    /** 城市名 → 坐标（Open-Meteo 地理编码，GeoNames 数据，支持中文）。 */
    private fun resolveCity(city: String): Location {
        cachedGeocode?.let { (key, value) -> if (key == city) return value }

        // GeoNames 对「广州市」这种带行政后缀的名字匹配不好，先原样试，再去掉后缀试。
        val candidates = listOf(city, city.removeSuffix("市"), city.removeSuffix("县"), city.removeSuffix("区"))
            .filter { it.isNotBlank() }
            .distinct()
        for (name in candidates) {
            val location = runCatching { geocode(name) }.getOrNull()
            if (location != null) {
                cachedGeocode = city to location
                return location
            }
        }
        throw IOException("找不到城市「$city」，换个写法试试（如：广州）")
    }

    private fun geocode(name: String): Location {
        val encoded = URLEncoder.encode(name, "UTF-8")
        val url = "https://geocoding-api.open-meteo.com/v1/search" +
            "?name=$encoded&count=1&language=zh&format=json"
        val json = JSONObject(httpGet(url, timeoutMs = 8_000))
        val results = json.optJSONArray("results") ?: throw IOException("地理编码没有结果")
        if (results.length() == 0) throw IOException("地理编码没有结果")
        val first = results.getJSONObject(0)
        val displayName = first.optString("name").ifBlank { name }
        return Location(displayName, first.getDouble("latitude"), first.getDouble("longitude"))
    }

    private fun cacheLocation(location: Location): Location {
        cachedLocation = location
        cachedLocationAt = System.currentTimeMillis()
        return location
    }

    // ------------------------------------------------------------------
    // HTTP
    // ------------------------------------------------------------------

    private fun httpGet(url: String, timeoutMs: Int = 10_000): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = timeoutMs
            requestMethod = "GET"
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("HTTP $code：${body.take(120)}")
            }
            return body
        } finally {
            conn.disconnect()
        }
    }
}
