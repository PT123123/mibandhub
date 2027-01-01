package com.mibandhub.app.service

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.mibandhub.app.ble.ConnectionState
import com.mibandhub.app.data.BandPrefs
import com.mibandhub.app.link.LinkRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * 手机通话 / QQ、微信等第三方通话 → 手环来电页的桥。
 *
 * 手环侧（Mi Band 4/5）：
 *   - 来电页由标准 ANS 的 New Alert（2a46）驱动，类别 Call；
 *   - 按「拒接」→ 设备事件 0x07，按「静音」→ 0x09（见 Gadgetbridge HuamiDeviceEvent）。
 *
 * 手机侧：
 *   - 系统电话：PhoneStateListener 监听 RINGING；拒接走 TelecomManager.endCall()
 *     （ANSWER_PHONE_CALLS），失败再退回反射 ITelephony。
 *   - 第三方通话：通知监听里识别 CATEGORY_CALL / 「语音通话」「视频通话」等；
 *     拒接优先触发对方通知里自带的「拒绝 / 挂断」按钮。
 *   - 静音：临时静音铃声/通知流（第三方通话连媒体流一起静音），30 秒后自动恢复。
 *     全程只动音量、不切系统「静音模式」—— HyperOS 上应用切静音会把「免打扰」一起打开。
 *
 * 只在主线程跑：PhoneStateListener 回调、通知监听回调都切到这里的 scope，
 * 串行处理，不会出现两条来电同时抢 active 状态。
 */
class CallBridge private constructor(context: Context) {

    companion object {
        private const val TAG = "CallBridge"

        /** 手环设备事件。 */
        private const val EVENT_CALL_REJECT = 0x07
        private const val EVENT_CALL_IGNORE = 0x09
        private const val EVENT_SILENT_MODE = 0x10

        /**
         * 「静音」键的临时静音时长：到点自动恢复，不留在静音模式。
         * 用户明确要求：静音就是「暂时静音三十秒」这种，不要一直静音、更不要触发免打扰。
         */
        private const val MUTE_AUTO_RESTORE_MS = 30_000L

        /** 手环上按过「拒接/静音」处理过的可操作通知，这么久内不再重复弹来电页。 */
        const val HANDLED_KEY_COOLDOWN_MS = 3 * 60_000L

        /** 可操作通知在手环上最多停留这么久 —— 通知不像通话有明确的结束事件。 */
        private const val NOTIFICATION_ALERT_TIMEOUT_MS = 60_000L

        /** 手环来电页最多等这么久，用来等系统来电通知把联系人名字带上来。 */
        private const val CALLER_NAME_WAIT_MS = 450L

        /** 没连手环时，这通来电的补发窗口 —— 超过这么久还没连上就不再补发（电话多半已结束/接起）。 */
        private const val PENDING_ALERT_MAX_AGE_MS = 30_000L

        /** 为补发来电页发起的连接超时（和通知转发同值）。 */
        private const val CONNECT_FOR_CALL_TIMEOUT_MS = 35_000L

        /** 这些包名的通知即使没标 CATEGORY_CALL，也按第三方通话识别。 */
        private val VOIP_PACKAGES = setOf(
            "com.tencent.mobileqq",
            "com.tencent.tim",
            "com.tencent.mm",
            "com.tencent.wework",
            "com.alibaba.android.rimet",
            "com.ss.android.lark",
        )

        private val CALL_HINTS = listOf(
            "语音通话", "视频通话", "通话邀请", "邀请你", "来电", "语音聊天", "视频聊天",
        )

        private val CALL_NEGATIVE = listOf(
            "未接", "已取消", "已结束", "通话时长", "挂断", "已拒绝",
        )

        /** 这些字样说明通话已经被接起，手环不该继续停在来电页。 */
        private val CALL_ONGOING = listOf("通话中", "正在通话", "已接听", "通话时长")

        private val REJECT_ACTIONS = listOf(
            "拒接", "拒绝", "挂断", "结束通话", "挂断通话", "reject", "decline", "hang up", "hangup",
        )

        /**
         * 可操作通知里允许手环「拒接」键触发的动作。
         *
         * 只认应用自己提供的处理类按钮（标记已读/归档/删除/清除/忽略/完成），
         * 不碰「回复」这种需要 RemoteInput 的动作 —— 没输入内容点了也没用。
         */
        private val NOTIFICATION_ACTIONS = REJECT_ACTIONS + listOf(
            "已读", "标记为已读", "标记已读", "归档", "删除", "清除", "忽略", "完成",
            "关闭", "停止", "mark as read", "archive", "delete", "dismiss", "done", "close", "stop",
        )

        /** 通知里可交给手环「静音」键执行的动作（应用自己停声音/震动）。 */
        private val MUTE_ACTIONS = listOf(
            "静音", "静默", "关闭声音", "关掉声音", "静音提醒",
            "mute", "silence",
        )

        @Volatile
        private var instance: CallBridge? = null

        fun get(context: Context): CallBridge =
            instance ?: synchronized(this) {
                instance ?: CallBridge(context.applicationContext).also { instance = it }
            }
    }

    private enum class Kind { PHONE, THIRD_PARTY, NOTIFICATION }

    /** 来电从哪里来：系统电话、第三方通知、QQ 全屏来电（无障碍/使用情况兜底）、可操作通知。 */
    private enum class Source { PHONE, NOTIFICATION, ACCESSIBILITY, USAGE, NOTIFICATION_ACTION }

    /** 可操作通知的投放结果。 */
    enum class OfferResult {
        /** 来电页已推到手环。 */
        SHOWN,
        /** 用户已按键处理过这条通知，冷却期内不再重复弹页。 */
        SUPPRESSED_HANDLED,
        /** 不满足投放条件，按普通通知继续走。 */
        NOT_OFFERED,
    }

    private data class ActiveCall(
        val kind: Kind,
        val source: Source,
        val label: String,
        val notificationKey: String? = null,
        val rejectIntent: PendingIntent? = null,
        /** 可操作通知里「静音」键要触发的应用动作（没有就退回静音系统铃声）。 */
        val muteIntent: PendingIntent? = null,
        /** 无障碍来源的拒接动作；返回是否点击成功。 */
        val rejectAction: (() -> Boolean)? = null,
        val ringing: Boolean = true,
        /** 第三方通话是否连媒体流一起静音（QQ 铃声常走媒体流）。 */
        val muteMedia: Boolean = false,
        /** 来电进入手环队列的时刻 —— 补发超过窗口就不再弹。 */
        val startedAt: Long = System.currentTimeMillis(),
    )

    private val appContext = context.applicationContext
    private val prefs = BandPrefs(appContext)
    private val session = BandSessionProvider.get(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val audio = appContext.getSystemService(AudioManager::class.java)
    private val telecom = appContext.getSystemService(TelecomManager::class.java)

    @Volatile
    private var active: ActiveCall? = null

    /** 系统来电通知里带的联系人名字（PhoneStateListener 本身不提供号码/名字）。 */
    @Volatile
    private var systemCallTitle: String? = null

    @Volatile
    private var phoneRinging = false

    private var phoneListening = false
    private var eventsJob: Job? = null
    private var alertJob: Job? = null

    /** 「先连手环、连上再补发来电页」的任务；通话结束/被新来电顶掉时取消。 */
    private var connectAlertJob: Job? = null

    /** 可操作通知的自动撤页计时。 */
    private var actionTimeoutJob: Job? = null

    // 静音前保存的系统音量（只动音量，不碰铃声模式 —— 那是免打扰的入口）
    private var muted = false
    private var muteJob: Job? = null
    private var savedRingVolume = -1
    private var savedMusicVolume = -1
    private var savedAlarmVolume = -1

    /** 手环上按过键处理过的可操作通知 key → 处理时刻；冷却期内不再重复弹页。 */
    private val handledActionKeys = ConcurrentHashMap<String, Long>()

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    /** 幂等：服务/通知监听谁先起来都可以调，重复调用只会补上还没注册的那部分。 */
    fun start() {
        if (eventsJob == null) {
            eventsJob = scope.launch {
                session.callEvents.collect { event ->
                    when (event) {
                        EVENT_CALL_REJECT -> rejectActiveCall()
                        EVENT_CALL_IGNORE -> muteActiveCall()
                        EVENT_SILENT_MODE -> Log.d(TAG, "手环上报手机静音状态，忽略")
                    }
                }
            }
        }
        registerPhoneListenerIfAllowed()
        // 不开无障碍时的兜底：靠 UsageStats 看 QQ/微信有没有把来电界面拉到前台
        CallUsageWatcher.start(appContext)
    }

    fun stop() {
        unregisterPhoneListener()
        CallUsageWatcher.stop()
        eventsJob?.cancel()
        eventsJob = null
        alertJob?.cancel()
        alertJob = null
        connectAlertJob?.cancel()
        connectAlertJob = null
        actionTimeoutJob?.cancel()
        actionTimeoutJob = null
        restoreAudio()
    }

    private fun registerPhoneListenerIfAllowed() {
        if (phoneListening) return
        if (!appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) return
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) return
        val tm = appContext.getSystemService(TelephonyManager::class.java) ?: return
        @Suppress("DEPRECATION")
        runCatching { tm.listen(phoneListener, PhoneStateListener.LISTEN_CALL_STATE) }
            .onSuccess {
                phoneListening = true
                Log.d(TAG, "已开始监听手机通话状态")
            }
            .onFailure { Log.w(TAG, "监听通话状态失败", it) }
    }

    private fun unregisterPhoneListener() {
        if (!phoneListening) return
        val tm = appContext.getSystemService(TelephonyManager::class.java)
        @Suppress("DEPRECATION")
        runCatching { tm?.listen(phoneListener, PhoneStateListener.LISTEN_NONE) }
        phoneListening = false
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------
    // 系统电话（PhoneStateListener）
    // ------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private val phoneListener = object : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            when (state) {
                TelephonyManager.CALL_STATE_RINGING -> onPhoneRinging()
                TelephonyManager.CALL_STATE_OFFHOOK -> onPhoneStoppedRinging()
                TelephonyManager.CALL_STATE_IDLE -> onPhoneStoppedRinging()
            }
        }
    }

    private fun onPhoneRinging() {
        phoneRinging = true
        // 第三方通话正在响铃时，系统电话通常不会同时来；真重叠时以先到的为准。
        if (active?.kind == Kind.THIRD_PARTY) return
        alertJob?.cancel()
        alertJob = scope.launch {
            // 稍等一下，让 InCallUI 的来电通知把联系人名字带上来
            delay(CALLER_NAME_WAIT_MS)
            if (!phoneRinging) return@launch
            val label = systemCallTitle?.takeIf { it.isNotBlank() } ?: "来电"
            showAlert(ActiveCall(Kind.PHONE, Source.PHONE, label, ringing = true))
        }
    }

    private fun onPhoneStoppedRinging() {
        phoneRinging = false
        alertJob?.cancel()
        if (active?.kind == Kind.PHONE) clearCall()
        if (!phoneRinging) systemCallTitle = null
    }

    /** 系统电话拒接：Android 9+ 的 TelecomManager.endCall 优先，失败再试反射。 */
    private suspend fun endPhoneCall(): Boolean {
        if (telecom != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val ok = telecom.endCall()
                Log.d(TAG, "TelecomManager.endCall -> $ok")
                if (ok) return true
            } catch (e: SecurityException) {
                Log.w(TAG, "endCall 被拒（缺少 ANSWER_PHONE_CALLS？）", e)
            } catch (e: Exception) {
                Log.w(TAG, "endCall 失败", e)
            }
        }
        val reflected = endCallViaReflection()
        Log.d(TAG, "反射 endCall -> $reflected")
        return reflected
    }

    @Suppress("PrivateApi")
    private fun endCallViaReflection(): Boolean {
        return try {
            val tm = appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                ?: return false
            val getITelephony = TelephonyManager::class.java
                .getDeclaredMethod("getITelephony")
                .apply { isAccessible = true }
            val service = getITelephony.invoke(tm) ?: return false
            service.javaClass
                .getDeclaredMethod("endCall")
                .apply { isAccessible = true }
                .invoke(service)
            true
        } catch (e: Throwable) {
            Log.w(TAG, "反射结束通话失败（系统限制）", e)
            false
        }
    }

    // ------------------------------------------------------------------
    // 通知入口（由 BandNotificationListener 调用）
    // ------------------------------------------------------------------

    /**
     * 判断一条通知是不是来电，并交给手环。
     *
     * @return true = 已按「来电」处理，调用方不要再当普通消息转发。
     */
    suspend fun consumeNotification(
        packageName: String,
        notificationKey: String,
        title: String,
        body: String,
        notification: Notification,
    ): Boolean {
        val text = "$title\n$body"
        if (isSystemDialerPackage(packageName)) {
            return consumeSystemCallNotification(notificationKey, title, body, notification, text)
        }

        // 不能只看「有没有全屏意图」——闹钟、日历也会用全屏意图。
        // 允许的三类：标了 CATEGORY_CALL；已知通话应用带通话特征；
        // 未知应用但同时有全屏意图和通话字样（覆盖一些没规范打标的 VoIP）。
        val isCallCategory = notification.category == Notification.CATEGORY_CALL
        val isKnownVoip = packageName in VOIP_PACKAGES
        val hasCallHints = CALL_HINTS.any { text.contains(it) }
        val looksLikeCall = isCallCategory ||
            (isKnownVoip && (notification.fullScreenIntent != null || hasRejectAction(notification) || hasCallHints)) ||
            (notification.fullScreenIntent != null && hasCallHints)
        if (!looksLikeCall) return false
        if (CALL_NEGATIVE.any { text.contains(it) }) return false

        if (!prefs.callThirdPartyEnabled.first()) return false
        // 无障碍已经识别到 QQ 全屏来电时，不要再被同一通电话的通知覆盖
        if (active?.source == Source.ACCESSIBILITY) return true

        val appName = resolveAppLabel(packageName)
        val label = buildThirdPartyLabel(appName, title, body)
        val existing = active
        if (existing?.kind == Kind.THIRD_PARTY) {
            // 同一通第三方通话：接起后 QQ/微信会继续保留「通话中」通知（有时连通知 key
            // 都会换），这时要撤掉来电页；同一条通知的普通更新直接吞掉，不重弹。
            if (CALL_ONGOING.any { text.contains(it) }) {
                clearCall()
                return true
            }
            if (existing.notificationKey == notificationKey) return true
        }
        showAlert(
            ActiveCall(
                kind = Kind.THIRD_PARTY,
                source = Source.NOTIFICATION,
                label = label,
                notificationKey = notificationKey,
                rejectIntent = findRejectIntent(notification),
                ringing = true,
            ),
        )
        return true
    }

    /**
     * 可操作通知入口：把指定应用的通知伪装成手环来电页，复用「拒接 / 静音」两个键。
     *
     * 通知卡片本身没有任何回传事件，所以想让手环能按键处理某条通知，只能借来电页。
     *
     * @return true = 已作为可操作通知显示在手环上，调用方不要再发普通通知卡片；
     *         false = 条件不满足（开关 / 应用规则 / 没有可用按键 / 手环连接 / 已有通话），
     *         按普通通知继续。
     */
    suspend fun offerActionableNotification(
        packageName: String,
        notificationKey: String,
        appName: String,
        title: String,
        notification: Notification,
    ): OfferResult {
        if (!prefs.notifyActionableEnabled.first()) return OfferResult.NOT_OFFERED
        // 复用的是来电页，来电页总开关关掉时也不该出现
        if (!prefs.callAlertEnabled.first()) return OfferResult.NOT_OFFERED
        val rule = prefs.appRules.first().firstOrNull { it.packageName == packageName }
        if (rule == null || !rule.actionable) return OfferResult.NOT_OFFERED

        val current = active
        // 真正的通话优先：已有来电页时，普通通知不抢占
        if (current != null && current.source != Source.NOTIFICATION_ACTION) {
            return OfferResult.NOT_OFFERED
        }
        if (session.connectionState.value != ConnectionState.Authenticated) {
            return OfferResult.NOT_OFFERED
        }

        // 用户已按键处理过的通知，冷却期内不再重复弹页 —— 有些应用（训练计时器、
        // 重复提醒类）处理完还会原样重发同一条通知，不拦会变成「点了以后又提醒」。
        val handledAt = handledActionKeys[notificationKey]
        if (handledAt != null) {
            val now = System.currentTimeMillis()
            if (now - handledAt < HANDLED_KEY_COOLDOWN_MS) return OfferResult.SUPPRESSED_HANDLED
            handledActionKeys.remove(notificationKey)
        }

        val previous = active
        val label = buildActionableLabel(appName, title)
        if (previous != null && previous.notificationKey == notificationKey &&
            previous.label == label
        ) {
            return OfferResult.SHOWN
        }

        // 通知里必须真的有能交给两个按键的动作，才值得借来电页。
        // 来电页会像真来电一样持续响铃/振动（最长一分钟），而纯展示型通知
        // （典型例子：桌面端推来的「最近 N 天状态」报告）两个按键对它没有任何意义，
        // 借用只会让手环把它渲染成来电并反复响 —— 这类通知继续走普通消息卡片。
        val rejectIntent = findActionIntent(notification)
        val muteIntent = findMuteIntent(notification)
        if (rejectIntent == null && muteIntent == null) return OfferResult.NOT_OFFERED

        val call = ActiveCall(
            kind = Kind.NOTIFICATION,
            source = Source.NOTIFICATION_ACTION,
            label = label,
            notificationKey = notificationKey,
            rejectIntent = rejectIntent,
            muteIntent = muteIntent,
            ringing = true,
        )
        active = call
        if (!session.sendIncomingCall(label)) {
            // 发送失败：把上一条可操作通知的状态还回去，别把它的按键一起弄丢
            active = previous
            return OfferResult.NOT_OFFERED
        }
        scheduleActionTimeout(notificationKey)
        Log.d(TAG, "可操作通知 -> $label")
        return OfferResult.SHOWN
    }

    private suspend fun consumeSystemCallNotification(
        notificationKey: String,
        title: String,
        body: String,
        notification: Notification,
        text: String,
    ): Boolean {
        val isCall = notification.category == Notification.CATEGORY_CALL ||
            notification.fullScreenIntent != null ||
            hasRejectAction(notification) ||
            CALL_HINTS.any { text.contains(it) }
        if (!isCall) return false
        // 未接来电、通话结束这类不进入来电页，交给普通通知链路
        if (CALL_NEGATIVE.any { text.contains(it) }) return false

        // 已经接起（ColorOS 有时先发通知、PhoneState 后到）
        if (CALL_ONGOING.any { text.contains(it) }) {
            if (active?.kind == Kind.PHONE && !phoneRinging) clearCall()
            return true
        }

        val genericTitles = listOf("来电", "incoming call")
        val caller = title.trim()
            .takeIf { it.isNotBlank() && it.lowercase() !in genericTitles }
            ?: body.trim()
        if (caller.isNotBlank()) systemCallTitle = caller.take(40)

        // 有电话权限：以 PhoneStateListener 的 RINGING 为准，通知只补名字
        if (hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            if (phoneRinging) {
                val current = active
                if (current != null && current.kind == Kind.PHONE && caller.isNotBlank() &&
                    current.label != caller
                ) {
                    showAlert(current.copy(label = caller, notificationKey = notificationKey))
                }
            } else if (notification.category == Notification.CATEGORY_CALL ||
                notification.fullScreenIntent != null
            ) {
                // 个别 ROM 的 PhoneStateListener 不上报响铃，用 InCallUI 通知兜底。
                // 已经在通话中（例如系统补发的常驻通知）就不要弹出新的来电页。
                val inCall = runCatching { telecom?.isInCall == true }.getOrDefault(false)
                val current = active
                if (!inCall && (current == null || current.kind != Kind.PHONE)) {
                    showAlert(
                        ActiveCall(
                            kind = Kind.PHONE,
                            source = Source.PHONE,
                            label = caller.ifBlank { "来电" },
                            notificationKey = notificationKey,
                            ringing = true,
                        ),
                    )
                }
            }
            return true
        }

        // 没有电话权限时，退化为「系统来电通知也能触发手环来电页」
        val current = active
        if (current != null && current.kind == Kind.PHONE && current.notificationKey == notificationKey) {
            return true
        }
        showAlert(
            ActiveCall(
                kind = Kind.PHONE,
                source = Source.PHONE,
                label = caller.ifBlank { "来电" },
                notificationKey = notificationKey,
                ringing = true,
            ),
        )
        return true
    }

    /** 通知被移除：第三方来电通知消失就结束来电页；系统电话仍以通话状态为准。 */
    fun onNotificationRemoved(notificationKey: String) {
        val current = active ?: return
        if (current.notificationKey != notificationKey) return
        // 可操作通知不在这里收页：GymBuddy 的全屏提醒弹窗一出现就会清掉自己的通知，
        // 跟着收会让手环刚弹出的页面立刻消失。它靠按键或 60 秒超时结束。
        if (current.kind == Kind.THIRD_PARTY || !phoneRinging) {
            clearCall()
        }
    }

    // ------------------------------------------------------------------
    // QQ / 微信全屏来电（无障碍服务调用）
    // ------------------------------------------------------------------

    /**
     * 无障碍服务识别到 QQ 全屏来电页。
     *
     * @param reject 由无障碍服务提供的拒接动作（点击 QQ 界面的「拒绝」）。
     */
    fun notifyAccessibilityCallStarted(label: String, reject: () -> Boolean) {
        scope.launch {
            val current = active
            if (current != null && current.source != Source.NOTIFICATION_ACTION &&
                current.source != Source.USAGE
            ) {
                Log.d(TAG, "已有通话在手环上，忽略新的无障碍来电：$label")
                return@launch
            }
            // 可操作通知页直接让位；UsageStats 的占位页也让位 ——
            // 无障碍能拿到真名和拒接动作，信息更全，值得用新来电页替换。
            if (current?.source == Source.NOTIFICATION_ACTION || current?.source == Source.USAGE) {
                actionTimeoutJob?.cancel()
                actionTimeoutJob = null
                active = null
            }
            if (!prefs.callThirdPartyEnabled.first()) return@launch
            showAlert(
                ActiveCall(
                    kind = Kind.THIRD_PARTY,
                    source = Source.ACCESSIBILITY,
                    label = label,
                    rejectAction = reject,
                    ringing = true,
                    muteMedia = true,
                ),
            )
            Log.d(TAG, "无障碍来电 -> $label")
        }
    }

    /** 来电页内容变化，例如联系人名字后到达。 */
    fun notifyAccessibilityCallUpdated(label: String) {
        scope.launch {
            val current = active ?: return@launch
            if (current.source != Source.ACCESSIBILITY || current.label == label) return@launch
            showAlert(current.copy(label = label))
        }
    }

    /** 来电页关闭：接起、拒接、对方取消，都走这里撤掉手环来电页并恢复音量。 */
    fun notifyAccessibilityCallEnded() {
        if (active?.source == Source.ACCESSIBILITY) {
            Log.d(TAG, "无障碍来电结束")
            clearCall()
        }
    }

    // ------------------------------------------------------------------
    // 免无障碍兜底（CallUsageWatcher 调用）
    // ------------------------------------------------------------------

    /**
     * 使用情况访问观察到 QQ/微信把来电界面拉到了前台。
     *
     * 只有「无障碍没识别到」时才会走到这里（CallUsageWatcher 自己让位）。
     * 拿不到来电人名字，也点不到 QQ 的「拒绝」，所以只做一个占位来电页。
     */
    fun notifyUsageCallStarted(label: String) {
        scope.launch {
            val current = active
            // 无障碍/通知已经先识别到真来电时，不要用占位名覆盖
            if (current != null && current.source != Source.USAGE) {
                Log.d(TAG, "已有通话在手环上，忽略 UsageStats 兜底来电：$label")
                return@launch
            }
            if (!prefs.callThirdPartyEnabled.first()) return@launch
            showAlert(
                ActiveCall(
                    kind = Kind.THIRD_PARTY,
                    source = Source.USAGE,
                    label = label,
                    ringing = true,
                    muteMedia = true,
                ),
            )
            Log.d(TAG, "UsageStats 兜底来电 -> $label")
        }
    }

    /** UsageStats 兜底来电结束（接通/拒接/取消/超时）。 */
    fun notifyUsageCallEnded() {
        if (active?.source == Source.USAGE) {
            Log.d(TAG, "UsageStats 兜底来电结束")
            clearCall()
        }
    }

    // ------------------------------------------------------------------
    // 手环按键
    // ------------------------------------------------------------------

    /**
     * 8 Pro 来电快捷回复（NotificationReply，type=7 subtype=13）：
     * 给来电号码发短信，再拒接当前来电。返回短信是否已交给系统发出（用于回 ACK）。
     */
    fun handleBandQuickReply(number: String, message: String): Boolean {
        val target = number.trim()
        val text = message.trim()
        if (target.isEmpty() || text.isEmpty()) {
            Log.w(TAG, "手环快捷回复缺少号码或内容")
            return false
        }
        if (!hasPermission(Manifest.permission.SEND_SMS)) {
            Log.w(TAG, "手环快捷回复缺少 SEND_SMS 权限")
            return false
        }
        val sent = try {
            val sms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                appContext.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            if (sms == null) {
                Log.w(TAG, "SmsManager 不可用")
                false
            } else {
                val parts = sms.divideMessage(text)
                sms.sendMultipartTextMessage(target, null, parts, null, null)
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "发送快捷回复短信失败", e)
            false
        }
        if (sent) {
            Log.d(TAG, "手环快捷回复已发短信 -> $target")
            scope.launch { rejectActiveCall(force = true) }
        }
        return sent
    }

    private suspend fun rejectActiveCall(force: Boolean = false) {
        val call = active ?: run {
            Log.d(TAG, "手环拒接：当前没有进行中的来电")
            return
        }
        if (!force && !prefs.callRejectEnabled.first()) {
            Log.d(TAG, "手环拒接已关闭，忽略")
            return
        }
        if (call.source == Source.NOTIFICATION_ACTION) markActionHandled(call.notificationKey)
        val ok = when (call.source) {
            Source.PHONE -> if (call.ringing) endPhoneCall() else false
            Source.NOTIFICATION -> sendRejectIntent(call.rejectIntent)
            Source.ACCESSIBILITY -> call.rejectAction?.invoke() ?: false
            Source.NOTIFICATION_ACTION -> rejectNotification(call)
            // UsageStats 兜底只负责响铃提醒，没有读屏就点不到 QQ 的「拒绝」按钮
            Source.USAGE -> {
                Log.d(TAG, "免无障碍兜底来电没有可执行的拒接动作")
                false
            }
        }
        Log.d(TAG, "手环拒接 -> ${call.label}：${if (ok) "成功" else "失败"}")
        clearCall()
    }

    private suspend fun muteActiveCall() {
        val call = active ?: run {
            Log.d(TAG, "手环静音：当前没有进行中的来电")
            return
        }
        if (!prefs.callMuteEnabled.first()) {
            Log.d(TAG, "手环静音已关闭，忽略")
            return
        }
        if (call.source == Source.NOTIFICATION_ACTION) {
            markActionHandled(call.notificationKey)
            // 应用自带「静音」按钮（如 GymBuddy）：让它自己停声音/震动，不动系统音量
            if (sendRejectIntent(call.muteIntent)) {
                clearCall()
            } else {
                // 没有按钮就退回静音铃声；闹钟类提醒要连闹钟流一起静音
                muteRinger(includeMedia = false, includeAlarm = true)
                clearCall(restoreAudio = false)
            }
            return
        }
        muteRinger(includeMedia = call.muteMedia)
    }

    /**
     * 可操作通知的「拒接」：优先触发通知自带的处理按钮（已读/归档/删除等），
     * 没有可用按钮或触发失败时，直接把手环对应的通知从手机通知栏清除。
     */
    private fun rejectNotification(call: ActiveCall): Boolean {
        if (sendRejectIntent(call.rejectIntent)) return true
        val key = call.notificationKey ?: return false
        // cancelNotification 是 NotificationListenerService 的实例方法，借监听器实例来清
        return BandNotificationListener.instance?.cancelByKey(key) ?: false
    }

    private fun sendRejectIntent(intent: PendingIntent?): Boolean {
        if (intent == null) {
            Log.d(TAG, "通知里没有可执行的动作按钮")
            return false
        }
        return try {
            intent.send()
            true
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "触发第三方拒接按钮失败", e)
            false
        }
    }

    // ------------------------------------------------------------------
    // 手环下发
    // ------------------------------------------------------------------

    private suspend fun showAlert(call: ActiveCall) {
        val previous = active
        if (previous != null && previous.source == Source.NOTIFICATION_ACTION) {
            // 真来电优先：可操作通知页直接让位，发送新来电页本身就是替换
            actionTimeoutJob?.cancel()
            actionTimeoutJob = null
            active = null
        } else if (previous != null && previous.kind == call.kind &&
            previous.label == call.label
        ) {
            // 同一通来电（同类别 + 同名字）：系统会反复更新来电通知，有时连通知 key 都换。
            // ANS New Alert 每发一次手环就振一次，名字没变还重发正是「同一通电话
            // 振好几回」的来源 —— 只更新通知 key，不重弹。
            if (previous.notificationKey != call.notificationKey) {
                active = previous.copy(notificationKey = call.notificationKey)
            }
            return
        }
        active = call
        if (!prefs.callAlertEnabled.first()) {
            Log.d(TAG, "来电提醒已关闭，不上手环：${call.label}")
            return
        }
        if (session.connectionState.value != ConnectionState.Authenticated) {
            // 手环没连着时不丢这通来电：主动连一次，连上后补发。
            // 以前这里直接 return，来电页就永久丢了 —— 用户看到的现象是
            // 「电话响的时候手环不提醒，等手环自己连上/接通后才补一声」。
            // 同一通电话的「占位名 → 真名」更新不算新来电：active 已经换成新名字，
            // 正在等待的连接继续，补发时读 active 的最新 label。
            if (connectAlertJob?.isActive == true && previous?.startedAt == call.startedAt) {
                return
            }
            Log.d(TAG, "手环未连接，先连接再补发来电页：${call.label}")
            connectAlertJob?.cancel()
            val key = call.startedAt
            connectAlertJob = scope.launch {
                if (!ensureConnectedForCall()) {
                    Log.d(TAG, "来电页补发放弃：连接失败 / 没有配对信息（${call.label}）")
                    return@launch
                }
                // 连接期间这通电话可能已经接起、挂断，或被新来电顶掉
                val current = active
                if (current == null || current.startedAt != key) return@launch
                if (!prefs.callAlertEnabled.first()) return@launch
                if (System.currentTimeMillis() - current.startedAt > PENDING_ALERT_MAX_AGE_MS) {
                    Log.d(TAG, "来电页补发放弃：等待超过 ${PENDING_ALERT_MAX_AGE_MS / 1000} 秒（${current.label}）")
                    return@launch
                }
                session.sendIncomingCall(current.label)
                Log.d(TAG, "手环已连上，补发来电页：${current.label}")
            }
            return
        }
        connectAlertJob?.cancel()
        connectAlertJob = null
        session.sendIncomingCall(call.label)
    }

    /**
     * 来电提醒专用的「先连上手环」。
     *
     * 和通知转发的 ensureConnected 同思路：从机模式不连；已连就直接用；
     * 没配对信息就放弃；否则真的发起连接（[BandSession.connectAndAuthenticate]
     * 自带连接互斥，和 BandService 的自动连接不会互相打断）。
     */
    private suspend fun ensureConnectedForCall(): Boolean {
        if (prefs.linkRole.first() == LinkRole.SLAVE) return false
        if (session.connectionState.value == ConnectionState.Authenticated) return true
        val mac = prefs.mac.first()
        val key = prefs.authKey.first()
        if (mac.isNullOrBlank() || key.isNullOrBlank()) {
            Log.d(TAG, "没有配对信息，来电页无法补发")
            return false
        }
        Log.d(TAG, "来电触发连接手环：$mac")
        return withTimeoutOrNull(CONNECT_FOR_CALL_TIMEOUT_MS) {
            session.connectAndAuthenticate(mac, key)
        } ?: false
    }

    private fun clearCall(restoreAudio: Boolean = true) {
        alertJob?.cancel()
        alertJob = null
        connectAlertJob?.cancel()
        connectAlertJob = null
        actionTimeoutJob?.cancel()
        actionTimeoutJob = null
        val had = active
        active = null
        // 通知的「静音」= 先静音铃声再收页，这时不能恢复音量（否则静音立刻被撤掉）
        if (restoreAudio) restoreAudio()
        if (had != null) {
            scope.launch { session.stopIncomingCall() }
        }
    }

    /** 可操作通知最多在手环上停留 [NOTIFICATION_ALERT_TIMEOUT_MS]；同一条通知更新会重置。 */
    private fun scheduleActionTimeout(notificationKey: String) {
        actionTimeoutJob?.cancel()
        actionTimeoutJob = scope.launch {
            delay(NOTIFICATION_ALERT_TIMEOUT_MS)
            val current = active ?: return@launch
            if (current.source == Source.NOTIFICATION_ACTION &&
                current.notificationKey == notificationKey
            ) {
                Log.d(TAG, "可操作通知超时，收起手环页")
                clearCall()
            }
        }
    }

    /**
     * 记下「用户已在手环上按过键处理」的可操作通知。有些应用（训练计时器、
     * 重复提醒类）处理完还会原样重发同一条通知，不拦住就会变成
     * 「点了以后手环又提醒好几回」。
     */
    private fun markActionHandled(notificationKey: String?) {
        if (notificationKey == null) return
        val now = System.currentTimeMillis()
        handledActionKeys[notificationKey] = now
        // 顺手清掉过期条目，别让表越积越大
        handledActionKeys.entries.removeIf { now - it.value > HANDLED_KEY_COOLDOWN_MS }
    }

    /**
     * 通知里可以交给手环「拒接」键执行的处理按钮。
     *
     * 需要 RemoteInput 的「回复」不算 —— 没有输入内容点下去只会失败。
     */
    private fun findActionIntent(notification: Notification): PendingIntent? =
        notification.actions.orEmpty().firstOrNull { action ->
            if (!action.remoteInputs.isNullOrEmpty()) return@firstOrNull false
            val label = action.title?.toString().orEmpty().lowercase()
            NOTIFICATION_ACTIONS.any { label.contains(it) }
        }?.actionIntent

    /** 通知里「静音」键要触发的应用动作；没有就由 [muteRinger] 兜底。 */
    private fun findMuteIntent(notification: Notification): PendingIntent? =
        notification.actions.orEmpty().firstOrNull { action ->
            if (!action.remoteInputs.isNullOrEmpty()) return@firstOrNull false
            val label = action.title?.toString().orEmpty().lowercase()
            MUTE_ACTIONS.any { label.contains(it) }
        }?.actionIntent

    /** 可操作通知在手环上的标题：「应用 · 通知标题」。 */
    private fun buildActionableLabel(appName: String, title: String): String {
        val text = title.trim()
        return if (text.isBlank() || text.equals(appName, ignoreCase = true)) {
            "$appName · 新通知"
        } else {
            "$appName · ${text.take(30)}"
        }
    }

    // ------------------------------------------------------------------
    // 静音 / 恢复
    // ------------------------------------------------------------------

    private fun muteRinger(includeMedia: Boolean, includeAlarm: Boolean = false) {
        if (muted) return
        val am = audio ?: return
        savedRingVolume = am.getStreamVolume(AudioManager.STREAM_RING)
        savedMusicVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)

        runCatching { am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_MUTE, 0) }
            .onFailure { Log.w(TAG, "静音铃声流失败", it) }
        runCatching {
            am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
        }
        // 闹钟类提醒（GymBuddy 等）走 USAGE_ALARM，只静音铃声流管不住它
        if (includeAlarm) {
            runCatching { am.adjustStreamVolume(AudioManager.STREAM_ALARM, AudioManager.ADJUST_MUTE, 0) }
                .onFailure { Log.w(TAG, "静音闹钟流失败", it) }
        }
        // 无障碍能检测到 QQ 来电页关闭（接起/挂断），所以这里可以安全地连媒体流一起静音；
        // 通知来源的第三方通话无法可靠判断接起时机，不静音媒体流。
        if (includeMedia) {
            runCatching { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0) }
                .onFailure { Log.w(TAG, "静音媒体流失败", it) }
        }

        // 故意不切系统「静音模式」：HyperOS 上应用切静音会把「免打扰」一起打开，
        // 恢复时还得动用户自己的音量设置。只静音铃声/通知流，到点原样恢复。
        muted = true
        muteJob?.cancel()
        muteJob = scope.launch {
            delay(MUTE_AUTO_RESTORE_MS)
            restoreAudio()
        }
        Log.d(TAG, "已临时静音铃声（${MUTE_AUTO_RESTORE_MS / 1000} 秒后自动恢复）")
    }

    private fun restoreAudio() {
        muteJob?.cancel()
        muteJob = null
        if (!muted) return
        muted = false
        val am = audio ?: return
        runCatching {
            if (savedRingVolume >= 0) {
                am.setStreamVolume(AudioManager.STREAM_RING, savedRingVolume, 0)
            }
            if (savedMusicVolume >= 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicVolume, 0)
            }
            if (savedAlarmVolume >= 0) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0)
            }
        }.onFailure { Log.w(TAG, "恢复手机音量失败", it) }
        savedRingVolume = -1
        savedMusicVolume = -1
        savedAlarmVolume = -1
        Log.d(TAG, "已恢复手机音量")
    }

    // ------------------------------------------------------------------
    // 通知解析辅助
    // ------------------------------------------------------------------

    private fun isSystemDialerPackage(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val defaultDialer = runCatching { telecom?.defaultDialerPackage }.getOrNull()
        if (!defaultDialer.isNullOrBlank() && packageName == defaultDialer) return true
        val p = packageName.lowercase()
        return p.contains("incallui") || p.contains("dialer") ||
            p.endsWith(".phone") || p.contains("telecom")
    }

    private fun hasRejectAction(notification: Notification): Boolean =
        notification.actions.orEmpty().any { action ->
            val actionTitle = action.title?.toString().orEmpty().lowercase()
            REJECT_ACTIONS.any { actionTitle.contains(it) }
        }

    private fun findRejectIntent(notification: Notification): PendingIntent? =
        notification.actions.orEmpty().firstOrNull { action ->
            val actionTitle = action.title?.toString().orEmpty().lowercase()
            REJECT_ACTIONS.any { actionTitle.contains(it) }
        }?.actionIntent

    private fun buildThirdPartyLabel(appName: String, title: String, body: String): String {
        // 有的应用把通知标题直接写成应用名，这时退回正文（通常含联系人名）
        val who = title.trim()
            .takeIf { it.isNotBlank() && !it.equals(appName, ignoreCase = true) }
            ?: body.trim()
        return if (who.isBlank()) {
            "$appName · 通话"
        } else {
            "$appName · ${who.take(24)}"
        }
    }

    private fun resolveAppLabel(packageName: String): String = try {
        appContext.packageManager
            .getApplicationLabel(appContext.packageManager.getApplicationInfo(packageName, 0))
            .toString()
    } catch (_: Exception) {
        packageName
    }
}
