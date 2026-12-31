package com.mibandhub.app.wrist

/*
 * 手机端发送器（参考实现，v1）
 *
 * 作用：把「碎片时间」「股票」两个桌面组件的当前数据，通过小米穿戴 interconnect
 *      通道发给手环上的快应用（quickapp/ 里的 com.mibandhub.app）。
 *
 * 三条硬约束（Vela 官方文档）：
 *   1. 手环快应用 manifest.package 必须等于本 App 的 applicationId；
 *   2. 手环快应用的签名必须与本 App 同一把 key；
 *   3. 通道只对已注册的三方应用开放（未注册会被小米侧拦掉，见 quickapp/README.md 里的备选方案）。
 *
 * 本文件默认不参与 shouhuan 的 Gradle 构建（没引穿戴 SDK），
 * 等接上 SDK 后再把 WATCH_SDK_AVAILABLE 打开、把 TODO 的调用换成真实 API。
 */

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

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

    /**
     * @param date           展示日期，如 "12-31"
     * @param totalMinutes   今日碎片总时长（分钟）
     * @param fragments      「碎片」段数
     * @param longestMinutes 最长一段专注（分钟）
     * @param unlockCount    解锁次数，未知传 null
     * @param topApps        占用最多的应用，Map<名称, 分钟>，取前几项即可
     */
    fun focusJson(
        date: String,
        totalMinutes: Int,
        fragments: Int,
        longestMinutes: Int,
        unlockCount: Int?,
        topApps: List<Pair<String, Int>>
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

    fun fullJson(focus: JSONObject?, stock: JSONObject?): JSONObject {
        val out = JSONObject().put("type", "full")
        // focus/stock 传进来的是带 type 的整包，剥一层
        if (focus != null) out.put("focus", focus.getJSONObject("data"))
        if (stock != null) out.put("stock", stock.getJSONObject("data"))
        return out
    }

    // ---------- 发送 ----------

    fun pushFocus(context: Context, payload: JSONObject) = send(context, payload)
    fun pushStock(context: Context, payload: JSONObject) = send(context, payload)
    fun pushAll(context: Context, payload: JSONObject) = send(context, payload)

    private fun send(context: Context, payload: JSONObject) {
        val bytes = payload.toString().toByteArray(StandardCharsets.UTF_8)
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
