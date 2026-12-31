package com.mibandhub.app.watchfeed

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「股票」数据源：直接打腾讯的公开行情接口，不依赖任何第三方库。
 *
 *   ｜实时快照｜https://qt.gtimg.cn/q=hk00700,sh600519
 *       GBK 编码，一行一个标的，字段用 ~ 分隔；涨跌幅在第 33 个字段（下标 32）。
 *   ｜日 K｜https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param=hk00700,day,,,30,qfq
 *       JSON，data[code]["qfqday"] 或 data[code]["day"]，每根是 [日期, 开, 收, 高, 低, 量]。
 *
 * 代码格式（大小写敏感，指数尤其）：
 *   港股 hk00700、恒指 hkHSI、沪市 sh600519、深市 sz000001、美股 usAAPL
 *
 * 产物直接给 WatchFeedSender.stockJson(time, quotes)。
 */
object StockQuotes {

    private const val SNAPSHOT = "https://qt.gtimg.cn/q="
    private const val KLINE = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param="
    private const val SPARK_DAYS = 30

    data class Quote(
        val code: String,
        val name: String,
        val price: Double,
        val digits: Int,
        val pct: Double,
        val change: Double,
        val spark: List<Double>
    )

    /**
     * 拉一批标的的快照。
     * @param codes 如 listOf("hk00700", "hkHSI", "sh600519")
     * @param withSpark 是否补上近 30 日收盘价（每只多一次请求，只给首页那几支用）
     * @return 成功解析出的报价，失败的标的会被跳过
     */
    fun fetch(codes: List<String>, withSpark: Boolean = false): List<Quote> {
        if (codes.isEmpty()) return emptyList()
        val text = httpGet(SNAPSHOT + codes.joinToString(","), Charset.forName("GBK"))
        val out = ArrayList<Quote>()
        for (line in text.split("\n")) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("v_")) continue
            val body = trimmed.substringAfter("=\"", "").trimEnd(';', '"')
            if (body.isEmpty()) continue
            val f = body.split("~")
            if (f.size < 33) continue
            val priceRaw = f[3]
            val price = priceRaw.toDoubleOrNull() ?: continue
            val prevClose = f[4].toDoubleOrNull() ?: price
            val change = f[31].toDoubleOrNull() ?: (price - prevClose)
            val pct = f[32].toDoubleOrNull()
                ?: if (prevClose != 0.0) (price - prevClose) / prevClose * 100 else 0.0
            val code = f[2]
            val digits = digitsOf(priceRaw)
            val spark = if (withSpark) fetchCloses(code).takeLast(SPARK_DAYS) else emptyList()
            out.add(Quote(code = code, name = f[1], price = price, digits = digits, pct = pct, change = change, spark = spark))
        }
        return out
    }

    /** 收盘价序列，失败返回空表（手环那边会自动不画走势） */
    fun fetchCloses(code: String): List<Double> {
        return try {
            val json = JSONObject(httpGet(KLINE + "$code,day,,,$SPARK_DAYS,qfq", Charsets.UTF_8))
            val node = json.optJSONObject("data")?.optJSONObject(code) ?: return emptyList()
            val rows = node.optJSONArray("qfqday") ?: node.optJSONArray("day") ?: return emptyList()
            val out = ArrayList<Double>()
            for (i in 0 until rows.length()) {
                val row = rows.optJSONArray(i) ?: continue
                row.optString(2).toDoubleOrNull()?.let { out.add(it) }
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun timeLabel(ts: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ts))

    private fun digitsOf(raw: String): Int {
        val dot = raw.indexOf('.')
        return if (dot < 0) 0 else (raw.length - dot - 1).coerceIn(0, 4)
    }

    private fun httpGet(url: String, charset: Charset): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) WatchFeed/1.0")
        conn.setRequestProperty("Referer", "https://gu.qq.com/")
        try {
            val buf = ByteArrayOutputStream()
            conn.inputStream.use { it.copyTo(buf) }
            return buf.toString(charset.name())
        } finally {
            conn.disconnect()
        }
    }

    /** 方便调试：把报价压成和手环协议一致的 JSON（发送器内部也是这个结构） */
    fun toJson(quotes: List<Quote>): JSONObject {
        val items = JSONArray()
        for (q in quotes.take(5)) {
            val spark = JSONArray()
            for (v in q.spark.takeLast(30)) spark.put(v)
            items.put(
                JSONObject()
                    .put("code", q.code)
                    .put("name", q.name)
                    .put("price", q.price)
                    .put("digits", q.digits)
                    .put("pct", q.pct)
                    .put("change", q.change)
                    .put("spark", spark)
            )
        }
        return JSONObject()
            .put("time", timeLabel())
            .put("updatedAt", System.currentTimeMillis())
            .put("items", items)
    }
}
