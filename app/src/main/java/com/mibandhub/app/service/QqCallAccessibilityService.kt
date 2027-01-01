package com.mibandhub.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** 来电页的拒接/接听按钮文字（文件级，纯匹配逻辑可单测）。 */
private val REJECT_TEXTS = listOf("拒绝", "拒接", "挂断")
private val ANSWER_TEXTS = listOf("接听", "接通")

/**
 * 一组可见文字里是否同时出现「接听」和「拒绝/挂断」。
 *
 * 用来在不认识 Activity 名（QQ 换版本 / 来电是应用内浮层）时识别来电页：
 * 普通聊天和列表页不会同时给出这两个动作。识别到之后仍走原来的链路，
 * 拒接就是点屏幕上的「拒绝」。
 */
internal fun hasCallButtonLabels(labels: List<String>): Boolean {
    var answer = false
    var reject = false
    for (raw in labels) {
        val label = raw.lowercase()
        if (!answer && ANSWER_TEXTS.any { label.contains(it) }) answer = true
        if (!reject && REJECT_TEXTS.any { label.contains(it) }) reject = true
        if (answer && reject) return true
    }
    return false
}

/**
 * QQ / TIM 全屏来电的无障碍桥。
 *
 * QQ 来电不会发通知，而是直接拉起 [com.tencent.av.ui.VideoInviteActivity]，
 * 所以只能靠无障碍读界面：
 *   - 识别来电 Activity 进来 → 读来电人 → 让 CallBridge 推手环来电页；
 *   - 手环按「拒接」→ CallBridge 回调 [clickReject] → 点击 QQ 界面上的「拒绝」；
 *   - Activity 关闭（接起/拒绝/对方取消）→ 延迟验证窗口后撤掉手环来电页并恢复音量。
 *     QQ 自己弹的 Toast/弹窗不算关闭 —— 立刻当结束处理的话，Toast 一关、焦点回到
 *     来电页，又会被当成新来电重弹，手环就一通电话振好几回。
 *
 * 只在 QQ/TIM 的窗口事件上工作（见 accessibility_service_config.xml 的 packageNames），
 * 不读其他应用的内容。
 */
class QqCallAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "QqCallA11y"

        /** QQ 来电页（语音/视频都用这个 Activity，日志已确认）。 */
        private const val QQ_INVITE_ACTIVITY = "com.tencent.av.ui.VideoInviteActivity"

        /** 读不到来电人时的占位名（后续升级成真名时会重发一次来电页）。 */
        private const val FALLBACK_LABEL = "QQ 通话"

        /**
         * 来电页「结束」的验证窗口（毫秒）。
         *
         * QQ 自己的 Toast / 弹窗也会报窗口事件，立刻当结束处理的话，Toast 一关、
         * 焦点回到来电页，又会被当成新来电重弹 —— 手环一通电话振好几回就是这么来的。
         * 延迟到点再验证窗口：来电页还活着就继续，真没了才算结束。
         */
        private const val INVITE_END_VERIFY_MS = 1200L

        /**
         * 「按界面文字探测来电页」的节流间隔。
         *
         * 浮层式来电不一定有新的窗口事件，只能跟在内容变化里找；但 QQ 前台时内容
         * 变化很密（消息、动画），每次都遍历整棵无障碍树太费，800ms 一次足够。
         */
        private const val INVITE_PROBE_INTERVAL_MS = 800L

        private val IGNORED_TEXTS = setOf(
            "拒绝", "拒接", "挂断", "接听", "视频通话", "语音通话", "邀请你视频通话",
            "邀请你语音通话", "邀请你", "QQ", "TIM", "通话", "视频", "语音",
        )

        @Volatile
        var instance: QqCallAccessibilityService? = null
            private set
    }

    private var inviteVisible = false
    private var rejected = false
    private var lastLabel = ""

    /** 主线程 Handler：来电页「结束」的延迟验证用它排队（无障碍回调本来就在主线程）。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 待执行的结束验证；null = 没有在等的。 */
    private var endVerify: Runnable? = null

    /** 上次按界面文字探测来电页的时间（节流用）。 */
    private var lastInviteProbeAt = 0L

    /** 上一次打日志的 QQ 窗口类名，避免同一类刷屏。 */
    private var lastLoggedWindowClass = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // XML 已经配好，这里再兜底一次，防止某些 ROM 丢掉 flags。
        serviceInfo = serviceInfo?.apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            notificationTimeout = 100
        }
        Log.d(TAG, "无障碍服务已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        val pkg = e.packageName?.toString().orEmpty()
        if (pkg != "com.tencent.mobileqq" && pkg != "com.tencent.tim") return
        val cls = e.className?.toString().orEmpty()

        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                logWindowClassIfUseful(cls)
                if (isInviteActivity(cls)) {
                    // 来电页窗口还在（或又回来了）：挂起的结束验证作废
                    cancelEndVerify()
                    if (!inviteVisible) beginInvite("来电 Activity") else updateLabel()
                } else if (!inviteVisible && looksLikeInviteUi()) {
                    // Activity 名对不上（QQ 版本差异，或来电是应用内浮层）：
                    // 按「接听 + 拒绝」两个按钮兜底识别。
                    cancelEndVerify()
                    beginInvite("界面文字")
                } else if (inviteVisible && endVerify == null) {
                    // 另一个 QQ 窗口盖上来了 —— 来电页自己的 Toast/弹窗最常见，它们
                    // 不代表来电页关了。延迟验证：到点后窗口列表里还有来电页就继续，
                    // 真没了才算结束（见 INVITE_END_VERIFY_MS 注释）。
                    scheduleEndVerify(cls)
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // 内容变化事件的 className 往往是子 View，不能拿它判断 Activity。
                if (!inviteVisible) {
                    // 浮层式来电不一定有窗口状态变化，只在内容变化里按文字探测。
                    probeInviteByText()
                } else if (!rejected) {
                    updateLabel()
                }
            }
        }
    }

    private fun isInviteActivity(cls: String): Boolean =
        cls == QQ_INVITE_ACTIVITY || cls.contains("InviteActivity")

    /** 首次识别到来电页：通知 CallBridge 推手环来电页，并记下来电人。 */
    private fun beginInvite(reason: String) {
        inviteVisible = true
        rejected = false
        lastLabel = ""
        val label = readCaller().ifBlank { FALLBACK_LABEL }
        lastLabel = label
        CallBridge.get(applicationContext)
            .notifyAccessibilityCallStarted(label) { clickReject() }
        Log.d(TAG, "识别到 QQ 来电页（$reason）-> $label")
    }

    private fun cancelEndVerify() {
        endVerify?.let { mainHandler.removeCallbacks(it) }
        endVerify = null
    }

    /** 别的 QQ 窗口盖上来后延迟验证：来电页真的没了才判定结束。 */
    private fun scheduleEndVerify(cls: String) {
        val verify = Runnable {
            endVerify = null
            if (!inviteVisible) return@Runnable
            if (inviteWindowStillUp()) {
                Log.d(TAG, "QQ 来电页仍在（窗口验证通过），继续")
                return@Runnable
            }
            inviteVisible = false
            rejected = false
            CallBridge.get(applicationContext).notifyAccessibilityCallEnded()
            Log.d(TAG, "QQ 来电页结束（窗口验证后）：$cls")
        }
        endVerify = verify
        mainHandler.postDelayed(verify, INVITE_END_VERIFY_MS)
    }

    /** 内容变化里的文字探测（带节流，见 [INVITE_PROBE_INTERVAL_MS]）。 */
    private fun probeInviteByText() {
        val now = SystemClock.uptimeMillis()
        if (now - lastInviteProbeAt < INVITE_PROBE_INTERVAL_MS) return
        lastInviteProbeAt = now
        if (looksLikeInviteUi()) beginInvite("界面文字")
    }

    /**
     * 不依赖 Activity 名的兜底判断：屏幕上同时存在「接听」和「拒绝/挂断」两个按钮。
     * 普通聊天/列表页不会同时给出这两个动作，误报概率很低；命中后走同一条
     * 来电推送链路（拒接仍是点屏幕上的「拒绝」）。
     */
    private fun looksLikeInviteUi(): Boolean {
        val roots = runCatching {
            val list = ArrayList<AccessibilityNodeInfo>()
            windows?.forEach { w -> w.root?.let { list.add(it) } }
            list
        }.getOrElse { ArrayList() }
        if (roots.isEmpty()) rootInActiveWindow?.let { roots.add(it) }
        // 单个窗口的节点树可能已经失效（抛 IllegalStateException），
        // 不能让它把整个探测/无障碍服务带崩。
        return roots.any { root -> runCatching { hasCallButtons(root) }.getOrDefault(false) }
    }

    private fun hasCallButtons(root: AccessibilityNodeInfo?): Boolean {
        val labels = ArrayList<String>()

        fun walk(node: AccessibilityNodeInfo?) {
            node ?: return
            if (node.isVisibleToUser) {
                val label = buildString {
                    node.text?.toString()?.let { append(it) }
                    append(' ')
                    node.contentDescription?.toString()?.let { append(it) }
                }
                if (label.isNotBlank()) labels.add(label)
            }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }

        walk(root)
        return hasCallButtonLabels(labels)
    }

    /** 只记录「像通话」的窗口类，方便用户反馈时直接从 logcat 看出 QQ 换没换 Activity。 */
    private fun logWindowClassIfUseful(cls: String) {
        if (cls.isBlank() || cls == lastLoggedWindowClass) return
        val lower = cls.lowercase()
        val useful = lower.contains("invite") || lower.contains("av.ui") ||
            lower.contains("avactivity") || lower.contains("call")
        if (!useful) return
        lastLoggedWindowClass = cls
        Log.d(TAG, "QQ 窗口类：$cls")
    }

    private fun updateLabel() {
        val label = readCaller()
        if (label.isBlank() || label == lastLabel) return
        // 只允许「占位名 → 真名」的单向升级。来电页内容一直在变（提示语、倒计时、
        // 动画），照着文本随便换名字的话，每次都会重发来电页 —— 手环一通电话
        // 振好几回。已有真名时就不再换。
        if (lastLabel.isNotBlank() && lastLabel != FALLBACK_LABEL) return
        lastLabel = label
        CallBridge.get(applicationContext).notifyAccessibilityCallUpdated(label)
        Log.d(TAG, "来电人更新 -> $label")
    }

    /** 来电页窗口是否还活着（被自己的 Toast/弹窗盖住也算活着）。 */
    private fun inviteWindowStillUp(): Boolean {
        val byClass = runCatching {
            windows?.any { isInviteActivity(it.root?.className?.toString().orEmpty()) } ?: false
        }.getOrDefault(false)
        if (byClass) return true
        // 当前窗口的类名也可能是来电 Activity（拿不到窗口列表时的兜底）
        if (isInviteActivity(rootInActiveWindow?.className?.toString().orEmpty())) return true
        // Activity 名对不上 / 来电是浮层：只要「接听 + 拒绝」还在，就说明来电页还在
        return looksLikeInviteUi()
    }

    /** 点击 QQ 来电页上的「拒绝」。由手环按键回调触发。 */
    fun clickReject(): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findRejectNode(root)
        if (node == null) {
            Log.d(TAG, "QQ 来电页没找到「拒绝」按钮")
            return false
        }
        val clicked = clickNodeOrParent(node)
        if (clicked) rejected = true
        Log.d(TAG, "点击 QQ 拒绝 -> $clicked")
        return clicked
    }

    private fun findRejectNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        node ?: return null
        if (node.isVisibleToUser) {
            val label = buildString {
                node.text?.toString()?.let { append(it) }
                append(' ')
                node.contentDescription?.toString()?.let { append(it) }
            }.trim()
            if (label.isNotBlank() && REJECT_TEXTS.any { label.contains(it) }) {
                return node
            }
        }
        for (i in 0 until node.childCount) {
            findRejectNode(node.getChild(i))?.let { return it }
        }
        return null
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isClickable &&
                current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) {
                return true
            }
            current = current.parent
            depth++
        }
        // 有些 QQ 版本把点击事件挂在自绘 View 上，isClickable 为 false 但 ACTION_CLICK 仍然有效
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /** 从 QQ 来电页读来电人。 */
    private fun readCaller(): String {
        val root = rootInActiveWindow ?: return ""
        val texts = ArrayList<String>()
        collectTexts(root, texts)
        for (raw in texts) {
            extractName(raw)?.let { return it }
        }
        return ""
    }

    private fun collectTexts(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        node ?: return
        if (node.isVisibleToUser) {
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        }
        for (i in 0 until node.childCount) {
            collectTexts(node.getChild(i), out)
        }
    }

    private fun extractName(raw: String): String? {
        var s = raw.trim()
        if (s.isBlank()) return null
        // 「张三邀请你视频通话」→ 张三
        val inviteIndex = s.indexOf("邀请你")
        if (inviteIndex > 0) s = s.substring(0, inviteIndex).trim()
        s = s.removeSuffix("邀请").trim()
        if (s.isBlank() || s.length > 24) return null
        if (IGNORED_TEXTS.any { s.equals(it, ignoreCase = true) }) return null
        if (s.contains("通话") || s.contains("视频") || s.contains("语音") ||
            s.contains("接听") || s.contains("拒绝") || s.contains("挂断")
        ) {
            return null
        }
        return s
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        instance = null
        Log.d(TAG, "无障碍服务已断开")
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
