package com.mibandhub.app.service

import android.content.Context
import android.util.Log
import com.mibandhub.app.data.BandPrefs
import com.mibandhub.app.data.WeatherRepository
import com.mibandhub.app.proto.Weather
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

/** 天气同步的阶段（设备页展示用）。 */
sealed interface WeatherSyncPhase {
    data object Idle : WeatherSyncPhase
    data object Syncing : WeatherSyncPhase
    data class Done(
        val summary: String,
        /** false = 只取到了天气、还没连手环（没下发）。 */
        val pushed: Boolean = true,
    ) : WeatherSyncPhase
    data class Failed(val message: String) : WeatherSyncPhase
}

/**
 * 天气同步编排：取天气（[WeatherRepository]）→ 下发（[BandSession.pushWeather]）。
 *
 * 触发点有三处，共用同一把互斥锁（不会叠两次下发）：
 *  1. 认证通过后，[BandService] 推完手环设置就顺手推一次；
 *  2. [BandService] 的每分钟 tick —— 内部按 [AUTO_INTERVAL_MS] 去抖，约半小时一刷；
 *  3. 设备页「立即更新天气」（force = true，跳过时间窗）。
 *
 * 状态是进程级的：页面切走再回来仍能看到上一次的「更新中 / 完成 / 失败」。
 * 「上次成功摘要」另外落在 [BandPrefs] 里，冷启动也能显示。
 */
object WeatherSyncManager {

    private const val TAG = "WeatherSync"

    /** 自动刷新间隔：天气变化以小时计，半小时一推足够，也不至于频繁唤醒网络。 */
    private const val AUTO_INTERVAL_MS = 30 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _phase = MutableStateFlow<WeatherSyncPhase>(WeatherSyncPhase.Idle)
    val phase: StateFlow<WeatherSyncPhase> = _phase.asStateFlow()

    /** 上次尝试的时间（成功失败都算）—— 失败后也等一个窗口再重试，别每分钟打网络。 */
    @Volatile
    private var lastAttemptAt = 0L

    /**
     * 异步发起一次天气同步。调用即返回，结果看 [phase]。
     *
     * @param force 手动更新：跳过间隔限制；未连接时给出明确失败原因
     */
    fun refresh(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        scope.launch {
            mutex.withLock {
                val prefs = BandPrefs(app)
                if (!prefs.weatherEnabled.first()) {
                    if (force) Log.d(TAG, "天气同步已关闭，跳过手动更新")
                    return@withLock
                }
                val now = System.currentTimeMillis()
                if (!force && now - lastAttemptAt < AUTO_INTERVAL_MS) return@withLock

                val session = BandSessionProvider.get(app)
                // 自动同步只认「已连接」；手动更新在未连接时也允许 —— 先把天气取回来、
                // 确认城市和网络没问题，连上手环后自动推。
                if (!session.authenticated.value && !force) return@withLock
                // 活动数据正在大批量传输时让路；手动更新不拦（只有几条包）。
                if (!force && session.syncBusy) return@withLock

                _phase.value = WeatherSyncPhase.Syncing
                try {
                    val city = prefs.weatherCity.first().trim().takeIf { it.isNotEmpty() }
                    val report = WeatherRepository.fetch(city)
                    if (!session.authenticated.value) {
                        // 未连接只取数不下发。**不记 lastAttemptAt** —— 否则用户
                        // 「取一下看看」之后马上连上手环，30 分钟窗口会把该推的那次挡掉。
                        _phase.value = WeatherSyncPhase.Done(report.summary(), pushed = false)
                        Log.d(TAG, "天气取到了但还没连手环：${report.summary()}")
                        return@withLock
                    }
                    // 从这里开始才算「一次已下发的尝试」，自动同步按它去抖。
                    lastAttemptAt = now
                    val spec = Weather.Spec(
                        timestampSeconds = (System.currentTimeMillis() / 1000L).toInt(),
                        timezoneOffsetQuarterHours = report.timezoneOffsetQuarterHours,
                        condition = report.condition,
                        conditionText = report.conditionText,
                        currentTemp = report.currentTemp,
                        todayMaxTemp = report.todayMaxTemp,
                        todayMinTemp = report.todayMinTemp,
                        forecasts = report.forecasts,
                        location = report.locationName,
                    )
                    if (!session.pushWeather(spec)) {
                        _phase.value = WeatherSyncPhase.Failed("手环没有收下天气，检查连接后重试")
                        return@withLock
                    }
                    val summary = report.summary()
                    prefs.recordWeatherSync(summary)
                    // 天气报文里的日落字段被表盘借去显示昨睡，补写一次把它还原成睡眠时间
                    SleepSlotBridgeManager.sync(app)
                    _phase.value = WeatherSyncPhase.Done(summary)
                    Log.d(TAG, "天气同步完成：$summary")
                } catch (e: Exception) {
                    Log.w(TAG, "天气同步失败", e)
                    _phase.value = WeatherSyncPhase.Failed(e.message ?: "天气同步失败")
                }
            }
        }
    }

    /** 手动更新（设备页按钮）。 */
    fun refreshNow(context: Context) = refresh(context, force = true)
}
