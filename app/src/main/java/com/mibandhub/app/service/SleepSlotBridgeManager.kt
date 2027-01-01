package com.mibandhub.app.service

import android.content.Context
import android.util.Log
import com.mibandhub.app.data.BandPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.SimpleTimeZone

/**
 * 把最新一夜的昨睡 / 今起写进手环的「日落 / 日出」时间借槽，
 * 让自定义表盘（`watchface/` 下 `sleepViaBorrowedSlots`）能动态显示。
 *
 * 旧版借的是「闹钟」槽，真机上表盘 Alarm 块不渲染且会每天误振动；现在改走
 * 日出槽，与昨睡的日落槽同一条报文。
 *
 * 三个触发点共用这一份互斥与去抖：
 *  1. 睡眠同步导入完成后（[SleepSyncManager]）；
 *  2. 天气同步下发后补写（[WeatherSyncManager]）—— 天气同步会覆盖日出/日落字段；
 *  3. 认证通过后（[BandService]）—— 断线重连 / 手环重启后恢复。
 */
object SleepSlotBridgeManager {

    private const val TAG = "SleepSlotBridge"

    /** 同一秒内多次触发只写一次，避免天气与睡眠回填重复打 BLE。 */
    private const val MIN_INTERVAL_MS = 1_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _lastSummary = MutableStateFlow<String?>(null)
    val lastSummary: StateFlow<String?> = _lastSummary.asStateFlow()

    @Volatile
    private var lastSuccessAt = 0L

    fun sync(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                val prefs = BandPrefs(app)
                if (!prefs.sleepSlotBridge.first()) {
                    if (force) Log.d(TAG, "睡眠借槽已关闭，跳过")
                    return@withLock
                }
                val now = System.currentTimeMillis()
                if (!force && now - lastSuccessAt < MIN_INTERVAL_MS) return@withLock

                val session = BandSessionProvider.get(app)
                if (!session.authenticated.value) return@withLock

                val night = prefs.sleepHistory.first().maxByOrNull { it.epochDay }
                if (night == null) {
                    Log.d(TAG, "还没有真实睡眠夜，跳过借槽写入")
                    return@withLock
                }
                val tzQuarterHours =
                    SimpleTimeZone.getDefault().getOffset(now) / (1000 * 60 * 15)
                val ok = session.pushSleepSlots(
                    bedMinutes = night.bedMinutes,
                    wakeMinutes = night.wakeMinutes,
                    timezoneOffsetQuarterHours = tzQuarterHours,
                )
                if (ok) {
                    lastSuccessAt = System.currentTimeMillis()
                    val summary = "昨睡 %02d:%02d / 今起 %02d:%02d".format(
                        night.bedMinutes / 60, night.bedMinutes % 60,
                        night.wakeMinutes / 60, night.wakeMinutes % 60,
                    )
                    _lastSummary.value = summary
                    Log.d(TAG, "睡眠借槽已下发：$summary")
                } else {
                    Log.w(TAG, "睡眠借槽下发失败")
                }
            }
        }
    }

    fun syncNow(context: Context) = sync(context, force = true)
}
