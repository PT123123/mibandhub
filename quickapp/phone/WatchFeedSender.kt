package com.mibandhub.app.watchfeed

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/*
 * 手机端发送器（参考实现，对应协议 v2）
 *
 * 职责只有一件：把已经算好的数据组包，通过穿戴通道发出去。
 * 数据从哪来不归它管：
 *   - 碎片时间 → FocusStats.collect(context)
 *   - 股票     → StockQuotes.fetch(codes)
 *
 * 三条硬约束（Vela 官方文档）：
 *   1. 手环快应用 manifest.package 必须等于本 App 的 applicationId；
 *   2. 手环快应用的签名必须与本 App 同一把 key；
 *   3. 通道只对已注册的三方应用开放（未注册会被小米侧拦掉，见 ../README.md 的备选方案）。
 *
 * 本文件默认不参与 shouhuan 的 Gradle 构建（没引穿戴 SDK）。
 * 拿到 SDK 后把 WATCH_SDK_AVAILABLE 改成 true，再补三处 TODO。
 */

object WatchFeedSender {

    private const val TAG = "WatchFeedSender"
    private const val APP_ID = "com.mibandhub.app"

    /** 拿到穿戴 SDK 的 aar 并接进构建后改成 true。 */
    private const val WATCH_SDK_AVAILABLE = false

    /** 手环节点 id：SDK 的 NodeApi 连上后会回调，缓存下来复用。 */
    @Volatile
    private var nodeId: String? = null

    @Volatile
    private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        if (!WATCH_SDK_AVAILABLE) {
            Log.w(TAG, "watch SDK not wired yet; feed stays local")
            return
        }
        // TODO(1): 注册节点回调，拿到 nodeId
        //   val nodeApi = Wearable.getNodeApi(context)
        //   nodeApi.addNodeCallback { nodes -> nodeId = nodes.firstOrNull()?.id }
        // TODO(2): 注册消息监听，响应手环的 {"type":"pull"} 请求
        //   val msgApi = Wearable.getMessageApi(context)
        //   msgApi.addListener(nodeId) { _, data ->
        //       val text = String(data, StandardCharsets.UTF_8)
        //       if (text.contains("\"pull\"")) pushAll(context)
        //   }
    }

    // ---------- 组包 ----------

    fun helloJson(): JSONObject = JSONObject()
        .put("type", "hello")
        .put("app", APP_ID)
        .put("ts", System.currentTimeMillis())

    /** v2：多一个 hours（24 个小时格的碎片分钟），手环用它画分布图 */
    fun focusJson(
        date: String,
        totalMinutes: Int,
        fragments: Int,
        longestMinutes: Int,
        unlockCount: Int?,
        topApps: List<Pair<String, Int>>,
        hours: List<Int>? = null
    ): JSONObject {
        val apps = JSONArray()
        topApps.take(6).forEach { (name, minutes) ->
            apps.put(JSONObject().put("name", name).put("minutes", minutes))
        }
        val data = JSONObject()
            .put("date", date)
            .put("totalMinutes", totalMinutes)
            .put("fragments", fragments)
            .put("longestMinutes", longestMinutes)
            .put("topApps", apps)
        if (unlockCount != null) data.put("unlockCount", unlockCount)
        if (hours != null && hours.size == 24) {
            val arr = JSONArray()
            hours.forEach { arr.put(it.coerceAtLeast(0)) }
            data.put("hours", arr)
        }
        return JSONObject().put("type", "focus").put("data", data)
    }

    /** 一支股票。spark 传近 N 日收盘价，手环端自己归一化。 */
    data class Quote(
        val code: String,
        val name: String,
        val price: Double,
        val digits: Int,
        val pct: Double,
        val change: Double,
        val spark: List<Double>
    )

    fun stockJson(time: String, quotes: List<Quote>): JSONObject {
        val items = JSONArray()
        quotes.take(5).forEach { q ->
            val spark = JSONArray()
            q.spark.takeLast(30).forEach { spark.put(it) }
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
        val data = JSONObject()
            .put("time", time)
            .put("updatedAt", System.currentTimeMillis())
            .put("items", items)
        return JSONObject().put("type", "stock").put("data", data)
    }

    fun fullJson(focus: JSONObject?, stock: JSONObject?, schedule: JSONObject? = null): JSONObject {
        val out = JSONObject().put("type", "full")
        // focus/stock/schedule 传进来的是带 type 的整包，剥一层
        if (focus != null) out.put("focus", focus.getJSONObject("data"))
        if (stock != null) out.put("stock", stock.getJSONObject("data"))
        if (schedule != null) out.put("schedule", schedule.getJSONObject("data"))
        return out
    }

    /** 一条日程。start/end 用 epoch 毫秒，手环按本地时钟算倒计时。 */
    data class Event(
        val title: String,
        val start: Long,
        val end: Long,
        val allDay: Boolean = false
    )

    fun scheduleJson(date: String, events: List<Event>): JSONObject {
        val items = JSONArray()
        events.take(20).forEach { e ->
            items.put(
                JSONObject()
                    .put("title", e.title)
                    .put("start", e.start)
                    .put("end", e.end)
                    .put("allDay", e.allDay)
            )
        }
        val data = JSONObject()
            .put("date", date)
            .put("updatedAt", System.currentTimeMillis())
            .put("items", items)
        return JSONObject().put("type", "schedule").put("data", data)
    }

    // ---------- 发送 ----------

    fun pushFocus(context: Context, payload: JSONObject) = send(context, payload)
    fun pushStock(context: Context, payload: JSONObject) = send(context, payload)
    fun pushAll(context: Context, payload: JSONObject) = send(context, payload)

    /**
     * 一次推全量：碎片时间 + 股票 + 日程。
     * 数据源自己采（FocusStats / StockQuotes），日程由 shouhuan 那边传进来（它本来就有）。
     */
    fun pushSnapshot(context: Context, codes: List<String>, events: List<Event> = emptyList()) {
        val focus = FocusStats.collect(context)
        val focusPayload = focus?.let {
            focusJson(
                date = it.date,
                totalMinutes = it.totalMinutes,
                fragments = it.fragments,
                longestMinutes = it.longestMinutes,
                unlockCount = it.unlockCount,
                topApps = it.topApps.map { app -> app.label to app.minutes },
                hours = it.hours
            )
        }
        val stockPayload = try {
            val quotes = StockQuotes.fetch(codes, withSpark = true)
            if (quotes.isEmpty()) null else stockJson(StockQuotes.timeLabel(), quotes)
        } catch (e: Exception) {
            Log.w(TAG, "stock fetch failed", e)
            null
        }
        val schedulePayload = if (events.isEmpty()) null else scheduleJson(FocusStats.dateLabel(), events)
        send(context, fullJson(focusPayload, stockPayload, schedulePayload))
    }

    private fun send(context: Context, payload: JSONObject) {
        val bytes = payload.toString().toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > 8 * 1024) {
            Log.w(TAG, "payload ${bytes.size}B 超过 8KB，手环端可能截断")
        }
        if (!WATCH_SDK_AVAILABLE) {
            Log.i(TAG, "would send ${bytes.size}B: ${payload.optString("type")}")
            return
        }
        val id = nodeId ?: run {
            Log.w(TAG, "no watch node yet, skip ${payload.optString("type")}")
            return
        }
        // TODO(3): 真正发出去
        //   Wearable.getMessageApi(context).sendMessage(id, bytes)
        //       .addOnSuccessListener { Log.i(TAG, "sent ${bytes.size}B") }
        //       .addOnFailureListener { Log.w(TAG, "send failed", it) }
        Log.i(TAG, "send not wired, node=$id size=${bytes.size}")
    }
}
