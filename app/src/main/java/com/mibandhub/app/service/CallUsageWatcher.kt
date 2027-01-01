package com.mibandhub.app.service

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 不开无障碍时的来电兜底：用「使用情况访问」看 QQ / TIM / 微信有没有把来电界面
 * 拉到前台。
 *
 * 为什么需要它：QQ 响铃阶段不发通知、不注册 Telecom，除了读屏幕（无障碍）之外，
 * 系统里唯一还会留下痕迹的就是 UsageStats 的 `ACTIVITY_RESUMED` 事件。
 * 真机实测 QQ 9.3.95 响铃时拉起 `com.tencent.av.ui.VideoInviteActivity`，
 * UsageStats 比无障碍还早约 1 秒记录到。
 *
 * 能力边界（刻意不假装能做到）：
 *   - 只能提醒，**拿不到来电人名字**，手环显示「QQ · 通话 / 微信 · 通话」；
 *   - **不能拒接** —— 没有读屏就点不到 QQ 的「拒绝」；
 *   - 只有无障碍服务没连上时才工作；无障碍在时完全让位，避免同一通电话振两次。
 */
object CallUsageWatcher {

    private const val TAG = "CallUsageWatcher"

    /** 轮询间隔。来电页最多响几十秒，2 秒的延迟可以接受，也比 1 秒省电。 */
    private const val POLL_MS = 2_000L

    /** 每次往前看这么久的事件：覆盖轮询间隔 + UsageStats 的投递延迟。 */
    private const val LOOKBACK_MS = 10_000L

    /** 兜底来电页最长停留时间（拿不到结束事件时的保险）。 */
    private const val ALERT_TIMEOUT_MS = 60_000L

    /** UsageStats 事件类型：1 = ACTIVITY_RESUMED（旧名 MOVE_TO_FOREGROUND），2 = ACTIVITY_PAUSED。 */
    private const val EVENT_RESUMED = 1
    private const val EVENT_PAUSED = 2

    private val CALL_PACKAGES = setOf(
        "com.tencent.mobileqq",
        "com.tencent.tim",
        "com.tencent.mm",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var job: Job? = null
    private var timeoutJob: Job? = null
    private lateinit var appContext: Context

    private var activePackage: String? = null
    private var activeClass: String? = null

    /** 已经处理过的事件（时间戳|类型|包名|类名），避免 2 秒轮询重复触发同一通来电。 */
    private val processed = LinkedHashSet<String>()

    /** 幂等启动。没拿到使用情况访问权限时也会待命，用户授权后下一轮自动生效。 */
    fun start(context: Context) {
        if (job?.isActive == true) return
        appContext = context.applicationContext
        processed.clear()
        activePackage = null
        activeClass = null
        Log.d(
            TAG,
            "兜底启动：usageAccess=${hasAccess(appContext)} " +
                "accessibility=${QqCallAccessibilityService.instance != null}",
        )
        job = scope.launch {
            var noAccessLogged = false
            var accessLogged = false
            while (isActive) {
                if (!hasAccess(appContext)) {
                    if (!noAccessLogged) {
                        Log.d(TAG, "没有使用情况访问权限，免无障碍兜底待命")
                        noAccessLogged = true
                    }
                    accessLogged = false
                    delay(POLL_MS)
                    continue
                }
                if (!accessLogged) {
                    Log.d(TAG, "使用情况访问可用，开始监听 QQ/微信来电界面")
                    accessLogged = true
                }
                noAccessLogged = false
                runCatching { poll() }
                    .onFailure { Log.w(TAG, "UsageStats 轮询失败", it) }
                delay(POLL_MS)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        timeoutJob?.cancel()
        timeoutJob = null
        activePackage = null
        activeClass = null
        processed.clear()
    }

    /** 系统设置里「使用情况访问」是否已对本应用开放。 */
    fun hasAccess(context: Context): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
        val mode = ops.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun poll() {
        // 无障碍在时让位：它能拿真名、能拒接
        if (QqCallAccessibilityService.instance != null) return
        val usage = appContext.getSystemService(UsageStatsManager::class.java) ?: return
        val now = System.currentTimeMillis()
        val events = usage.queryEvents(now - LOOKBACK_MS, now) ?: return
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName ?: continue
            if (pkg !in CALL_PACKAGES) continue
            val cls = event.className ?: continue
            val key = "${event.timeStamp}|${event.eventType}|$pkg|$cls"
            if (!processed.add(key)) continue
            when (event.eventType) {
                EVENT_RESUMED -> onForeground(pkg, cls)
                EVENT_PAUSED -> onBackground(pkg, cls)
            }
        }
        pruneProcessed(now)
    }

    private fun onForeground(pkg: String, cls: String) {
        if (isCallActivity(pkg, cls)) {
            if (activeClass != null) return
            activePackage = pkg
            activeClass = cls
            val label = callLabel(pkg)
            Log.d(TAG, "识别到来电界面：$pkg/$cls -> $label")
            CallBridge.get(appContext).notifyUsageCallStarted(label)
            scheduleTimeout()
            return
        }
        // 同一 App 的另一个页面把来电页顶掉了：用户接通/拒接/对方取消
        if (activePackage == pkg && activeClass != null) {
            Log.d(TAG, "来电界面已被 $cls 顶掉，结束兜底来电")
            end()
        }
    }

    private fun onBackground(pkg: String, cls: String) {
        if (activePackage == pkg && activeClass == cls) {
            Log.d(TAG, "来电界面退到后台，结束兜底来电")
            end()
        }
    }

    private fun scheduleTimeout() {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(ALERT_TIMEOUT_MS)
            if (activeClass != null) {
                Log.d(TAG, "兜底来电页超时，收起")
                end()
            }
        }
    }

    private fun end() {
        activePackage = null
        activeClass = null
        timeoutJob?.cancel()
        timeoutJob = null
        CallBridge.get(appContext).notifyUsageCallEnded()
    }

    private fun callLabel(pkg: String): String {
        val name = runCatching {
            val pm = appContext.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrElse {
            when (pkg) {
                "com.tencent.mobileqq" -> "QQ"
                "com.tencent.tim" -> "TIM"
                else -> "微信"
            }
        }
        return "$name · 通话"
    }

    /** 只保留最近的事件键，防止集合无限增长。 */
    private fun pruneProcessed(now: Long) {
        if (processed.size <= 400) return
        val cutoff = now - 60_000
        processed.removeAll { key ->
            val time = key.substringBefore('|').toLongOrNull() ?: return@removeAll true
            time < cutoff
        }
    }
}

/**
 * 判定一个 `ACTIVITY_RESUMED` 是不是「来电界面」。
 *
 * - QQ / TIM：响铃页叫 `VideoInviteActivity`（真机 9.3.95 已确认），统一点 InviteActivity；
 * - 微信：语音/视频通话界面在 `com.tencent.mm.plugin.voip.*` 下。
 *
 * 单独抽成纯函数，方便单测；不要放宽成 "video"/"call" 这种宽泛词，
 * 否则微信里看视频、聊天页也可能误判成来电。
 */
internal fun isCallActivity(packageName: String, className: String): Boolean = when (packageName) {
    "com.tencent.mobileqq", "com.tencent.tim" -> className.contains("InviteActivity", ignoreCase = true)
    "com.tencent.mm" -> className.contains("voip", ignoreCase = true)
    else -> false
}
