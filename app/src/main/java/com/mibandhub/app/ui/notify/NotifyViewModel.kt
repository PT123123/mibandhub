package com.mibandhub.app.ui.notify

import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mibandhub.app.ble.ConnectionState
import com.mibandhub.app.data.AppRule
import com.mibandhub.app.data.BandNotification
import com.mibandhub.app.data.BandPrefs
import com.mibandhub.app.data.DemoData
import com.mibandhub.app.data.InstalledApp
import com.mibandhub.app.data.KeywordRule
import com.mibandhub.app.data.SensitiveKind
import com.mibandhub.app.data.SensitiveRule
import com.mibandhub.app.link.DiscoveredMaster
import com.mibandhub.app.link.LinkManager
import com.mibandhub.app.link.LinkRole
import com.mibandhub.app.link.LinkSendResult
import com.mibandhub.app.proto.Notify
import com.mibandhub.app.service.BandSessionProvider
import com.mibandhub.app.service.HeartMeasureController
import com.mibandhub.app.service.NotifyPermissionReminder
import com.mibandhub.app.util.minuteOfDayToClock
import java.text.Collator
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 测试通知发到哪一步了。任何一步都可能失败，失败要给出「为什么 + 怎么办」。 */
sealed interface TestSendState {
    data object Idle : TestSendState

    /** 正在连接/认证手环。 */
    data object Connecting : TestSendState

    /** 已连接，正在往 chunked 通道写通知。 */
    data object Sending : TestSendState

    data object Success : TestSendState

    data class Failure(
        val title: String,
        val detail: String,
        val hint: String? = null,
    ) : TestSendState
}

/**
 * 通知页的状态：所有设置都以本地存储为唯一来源，改开关 = 落盘，
 * 重启后原样还在。转发协议接通时读的也是这一份配置。
 */
class NotifyViewModel(app: Application) : AndroidViewModel(app) {

    private companion object {
        /** 连接 + 认证的总兜底（与心率测量同值：底层每步还有 15 秒超时）。 */
        const val CONNECT_TIMEOUT_MS = 35_000L
    }

    private val prefs = BandPrefs(app)
    private val session = BandSessionProvider.get(app)

    init {
        // GymBuddy 的训练提醒默认走手环的拒接/静音（只迁移一次）。
        launch { prefs.ensureGymBuddyActionable() }
    }

    val forwardEnabled: StateFlow<Boolean> =
        prefs.forwardNotifications.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    // ---- 来电控制 ----
    val callAlertEnabled: StateFlow<Boolean> =
        prefs.callAlertEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val callRejectEnabled: StateFlow<Boolean> =
        prefs.callRejectEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val callMuteEnabled: StateFlow<Boolean> =
        prefs.callMuteEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val callThirdPartyEnabled: StateFlow<Boolean> =
        prefs.callThirdPartyEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val notifyActionableEnabled: StateFlow<Boolean> =
        prefs.notifyActionableEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val dndEnabled: StateFlow<Boolean> =
        prefs.dndEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val dndStart: StateFlow<Int> = prefs.dndStart.stateIn(viewModelScope, SharingStarted.Eagerly, 22 * 60)
    val dndEnd: StateFlow<Int> = prefs.dndEnd.stateIn(viewModelScope, SharingStarted.Eagerly, 7 * 60 + 30)

    /**
     * 关键词黑名单：命中（且规则作用于该应用）就不转发。
     *
     * 默认给一份出厂黑名单 —— 系统「短信正在运行，点按即可了解详情或停止应用」这类提示卡
     * 就是靠它拦下的；用户只要动过（哪怕删空）就照用户的来。
     */
    val keywordBlacklist: StateFlow<List<KeywordRule>> =
        prefs.keywordBlacklistRules.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            DemoData.defaultKeywordBlacklist(),
        )

    /**
     * 关键词白名单：命中才转发。和黑名单**同时生效**（不像应用名单那样白/黑二选一），
     * 而且只对「生效应用」里出现过规则的应用形成约束。
     */
    val keywordWhitelist: StateFlow<List<KeywordRule>> =
        prefs.keywordWhitelistRules.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 敏感信息过滤总开关，默认关（属于额外要开的设置）。 */
    val sensitiveEnabled: StateFlow<Boolean> =
        prefs.sensitiveEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 敏感信息规则：内置识别（可逐条开关）+ 自定义敏感词。 */
    val sensitiveRules: StateFlow<List<SensitiveRule>> =
        prefs.sensitiveRules.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            DemoData.defaultSensitiveRules(),
        )

    /** 应用名单模式：true = 黑名单（名单内不转发），false = 白名单（名单内才转发）。 */
    val appFilterBlacklist: StateFlow<Boolean> =
        prefs.appFilterBlacklist.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val dedupeEnabled: StateFlow<Boolean> =
        prefs.dedupeEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val dedupeSeconds: StateFlow<Int> =
        prefs.dedupeSeconds.stateIn(viewModelScope, SharingStarted.Eagerly, 30)

    val onlyLocked: StateFlow<Boolean> =
        prefs.notifyOnlyLocked.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** 转发常驻/前台服务通知（骑手位置、音乐播放器等），默认关。 */
    val forwardOngoing: StateFlow<Boolean> =
        prefs.forwardOngoing.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // ---- 主从转发：本机角色、发现的主机、链路状态 ----
    val linkRole: StateFlow<LinkRole> =
        prefs.linkRole.stateIn(viewModelScope, SharingStarted.Eagerly, LinkRole.NONE)
    val linkAlias: StateFlow<String> =
        prefs.linkAlias.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val linkPairingCode: StateFlow<String> =
        prefs.linkPairingCode.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val linkManualHost: StateFlow<String> =
        prefs.linkManualHost.stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val linkMasters: StateFlow<List<DiscoveredMaster>> = LinkManager.get(app).masters
    val linkSearchStatus: StateFlow<String> = LinkManager.get(app).searchStatus
    val linkActiveEndpoint: StateFlow<String?> = LinkManager.get(app).activeEndpoint
    val linkLastSend: StateFlow<LinkSendResult?> = LinkManager.get(app).lastSend

    val vibration: StateFlow<String> =
        prefs.notifyVibration.stateIn(viewModelScope, SharingStarted.Eagerly, "standard")

    val appRules: StateFlow<List<AppRule>> =
        prefs.appRules.stateIn(viewModelScope, SharingStarted.Eagerly, DemoData.appRules())

    /**
     * 手机上能选的转发应用（「添加应用」列表）。
     *
     * 不在构造时读 —— 读一遍要遍历包管理器，只有用户真打开选择器时才值得花这份钱。
     * 读完缓在内存，同一个进程里不重复读。
     */
    private val _installedApps = MutableStateFlow<List<InstalledApp>>(emptyList())
    val installedApps: StateFlow<List<InstalledApp>> = _installedApps.asStateFlow()

    private var appsLoading = false

    /** 读一遍手机上的应用：只取「能启动的」（有桌面图标的那种），自己排除掉。 */
    fun loadInstalledApps(force: Boolean = false) {
        if (appsLoading) return
        if (!force && _installedApps.value.isNotEmpty()) return
        appsLoading = true
        viewModelScope.launch {
            val app = getApplication<Application>()
            val list = withContext(Dispatchers.IO) {
                val pm = app.packageManager
                val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                pm.queryIntentActivities(launcher, 0)
                    .mapNotNull { it.activityInfo?.applicationInfo }
                    .distinctBy { it.packageName }
                    .filter { it.packageName != app.packageName }
                    .map { InstalledApp(it.packageName, pm.getApplicationLabel(it).toString()) }
                    .sortedWith(compareBy(Collator.getInstance(Locale.CHINA)) { it.label })
            }
            _installedApps.value = list
            appsLoading = false
        }
    }

    /**
     * 最近推送：真实推到手环的通知记录（持久化在 [BandPrefs]）。除了测试通知，
     * 手环提醒（低电量/充满/连接）也会记进来。无记录时为空 —— 不放演示条目。
     */
    val recent: StateFlow<List<BandNotification>> =
        prefs.recentNotifications.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** 测试通知的进行状态（连接 → 发送 → 结果）。 */
    private val _testSend = MutableStateFlow<TestSendState>(TestSendState.Idle)
    val testSend: StateFlow<TestSendState> = _testSend.asStateFlow()

    /** 通知监听权限是否已授予（读 Settings.Secure 的 enabled_notification_listeners）。 */
    private val _notifyPermission = MutableStateFlow(checkNotifyPermission(getApplication()))
    val notifyPermission: StateFlow<Boolean> = _notifyPermission.asStateFlow()

    /**
     * 监听服务是否真的被系统绑定并跑起来了。
     *
     * 和 [notifyPermission] 分开是有意的：授权记录为真 ≠ 监听服务在跑。
     * ColorOS 这类 ROM 会在后台管理上拦截，出现「已授权但收不到任何通知」，
     * 只看授权状态永远发现不了，所以转发能不能用要看这个。
     */
    private val _listenerBound = MutableStateFlow(NotifyPermissionReminder.isListenerBound())
    val listenerBound: StateFlow<Boolean> = _listenerBound.asStateFlow()

    /** 从系统设置页返回后调一次，刷新权限状态 + 通知栏那条提醒。 */
    fun refreshNotifyPermission() {
        _notifyPermission.value = checkNotifyPermission(getApplication())
        // 监听服务是异步被系统绑定的，给它一拍再读，否则刚进页面必然是「未绑定」。
        viewModelScope.launch {
            delay(1200)
            _listenerBound.value = NotifyPermissionReminder.isListenerBound()
            NotifyPermissionReminder.sync(getApplication())
        }
    }

    /** 生成跳转到系统通知监听设置页的 Intent（不同 ROM 入口不同，这里用通用入口 + 兜底）。 */
    fun notifyListenerSettingsIntent(): Intent = NotifyPermissionReminder.settingsIntent(getApplication())

    /**
     * 去厂商的「自启动 / 后台运行」设置页。
     *
     * 不返回 Intent 而是直接开：ColorOS 的自启动页会拒绝被第三方 App 拉起，
     * 异常发生在我们进程里，用户只会看到「点一下退回桌面」。逐个候选 try 一遍
     * 才不会崩，逻辑见 [NotifyPermissionReminder.openAutoStartSettings]。
     */
    fun openAutoStartSettings() {
        NotifyPermissionReminder.openAutoStartSettings(getApplication())
    }

    // ---------------------------------------------------------------------------
    // 转发冲突检测：别的 App 是否也在把手环通知转发到手环
    // ---------------------------------------------------------------------------

    /** 已知的、可能把手环通知也转发的第三方 App（用户明确点名了小米运动健康与 Gadgetbridge）。 */
    data class ConflictTarget(
        val packageName: String,
        val labelHint: String,
        val role: String,
        /** 已知会把通知同步到手环（true）= 高概率就是重复/漏拦推送的元凶。 */
        val risky: Boolean,
    )

    /** 某个候选 App 在本机上的实测状态。 */
    data class ConflictApp(
        val target: ConflictTarget,
        val installed: Boolean,
        val label: String,
        val listenerEnabled: Boolean,
    ) {
        /** 已安装 + 已授权通知监听 = 它确实有能力独立转发通知到手环。 */
        val conflict: Boolean get() = installed && listenerEnabled
    }

    private val KNOWN_FORWARDERS = listOf(
        ConflictTarget(
            "com.mi.health",
            "小米运动健康",
            "小米官方 App，内置把手环通知同步到手环的服务（NotifySyncService）。",
            risky = true,
        ),
        ConflictTarget(
            "nodomain.freeyourgadget.gadgetbridge",
            "Gadgetbridge",
            "开源手环管理工具，会按自己的规则把手机通知转发到手环。",
            risky = true,
        ),
        ConflictTarget(
            "com.xiaomi.barrage",
            "小米妙享",
            "系统级跨设备通知同步（手机→平板/电视），一般不把手环作为同步目标。",
            risky = false,
        ),
    )

    /** 已知的、会往手环转发通知的其他 App 的实测状态（安装 + 监听授权）。 */
    private val _conflictApps = MutableStateFlow(scanConflictApps(getApplication()))
    val conflictApps: StateFlow<List<ConflictApp>> = _conflictApps.asStateFlow()

    /** 从系统设置返回或进页面时调一次，刷新冲突检测结果。 */
    fun refreshConflicts() {
        _conflictApps.value = scanConflictApps(getApplication())
    }

    private fun scanConflictApps(app: Application): List<ConflictApp> {
        val pm = app.packageManager
        val enabled = NotificationManagerCompat.getEnabledListenerPackages(app)
        return KNOWN_FORWARDERS.map { t ->
            val (installed, label) = try {
                val ai = pm.getApplicationInfo(t.packageName, 0)
                true to pm.getApplicationLabel(ai).toString()
            } catch (_: PackageManager.NameNotFoundException) {
                false to t.labelHint
            }
            ConflictApp(
                target = t,
                installed = installed,
                label = label,
                listenerEnabled = installed && enabled.contains(t.packageName),
            )
        }
    }

    private fun checkNotifyPermission(context: Context): Boolean =
        NotifyPermissionReminder.hasPermission(context)

    fun setForward(enabled: Boolean) = launch { prefs.setForwardNotifications(enabled) }

    fun setDnd(enabled: Boolean) = launch { prefs.setDndEnabled(enabled) }

    fun setDndWindow(startMinute: Int, endMinute: Int) =
        launch { prefs.setDndWindow(startMinute, endMinute) }

    /** 切应用名单模式（白名单 / 黑名单）。名单内容不变，只是语义反过来。 */
    fun setAppFilterMode(blacklist: Boolean) = launch { prefs.setAppFilterBlacklist(blacklist) }

    /**
     * 往关键词白名单 / 黑名单里加一条（[packages] 空 = 对所有应用生效）。
     * 两份名单同时存在、同时生效，所以要用 [blacklist] 指明加进哪一份。
     */
    fun addKeyword(blacklist: Boolean, keyword: String, packages: List<String> = emptyList()) = launch {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return@launch
        val current = keywordRules(blacklist)
        if (current.any { it.keyword.equals(trimmed, ignoreCase = true) }) return@launch
        saveKeywordRules(blacklist, current + KeywordRule(trimmed, packages.distinct()))
    }

    fun removeKeyword(blacklist: Boolean, keyword: String) = launch {
        saveKeywordRules(blacklist, keywordRules(blacklist).filterNot { it.keyword == keyword })
    }

    /** 改一条关键词的生效应用（空列表 = 对所有应用生效）。 */
    fun setKeywordApps(blacklist: Boolean, keyword: String, packages: List<String>) = launch {
        saveKeywordRules(
            blacklist,
            keywordRules(blacklist).map {
                if (it.keyword == keyword) it.copy(packages = packages.distinct()) else it
            },
        )
    }

    private suspend fun keywordRules(blacklist: Boolean): List<KeywordRule> =
        if (blacklist) prefs.keywordBlacklistRules.first() else prefs.keywordWhitelistRules.first()

    private suspend fun saveKeywordRules(blacklist: Boolean, rules: List<KeywordRule>) {
        if (blacklist) prefs.setKeywordBlacklistRules(rules) else prefs.setKeywordWhitelistRules(rules)
    }

    /** 敏感信息过滤总开关，默认关 —— 属于要额外打开的设置。 */
    fun setSensitiveEnabled(enabled: Boolean) = launch { prefs.setSensitiveEnabled(enabled) }

    /** 内置敏感识别类型的开关（逐条独立，可以只留验证码、关掉手机号）。 */
    fun setSensitiveKindEnabled(kind: SensitiveKind, enabled: Boolean) = launch {
        val builtin = prefs.sensitiveRules.first().filter { it.kind != null }
        prefs.setSensitiveBuiltin(builtin.map { if (it.kind == kind) it.copy(enabled = enabled) else it })
    }

    /**
     * 改一条敏感信息规则的生效应用：内置按类型（[SensitiveRule.id] = 类型名）、
     * 自定义按敏感词定位。两份都写一遍，谁命中就改谁。
     */
    fun setSensitiveApps(id: String, packages: List<String>) = launch {
        val all = prefs.sensitiveRules.first()
        val distinct = packages.distinct()
        prefs.setSensitiveBuiltin(
            all.filter { it.kind != null }.map { if (it.id == id) it.copy(packages = distinct) else it },
        )
        prefs.setSensitiveCustom(
            all.filter { it.kind == null }.map { if (it.id == id) it.copy(packages = distinct) else it },
        )
    }

    /** 自定义敏感词：新增（[packages] 空 = 对所有应用生效）。 */
    fun addSensitiveKeyword(keyword: String, packages: List<String> = emptyList()) = launch {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return@launch
        val custom = prefs.sensitiveRules.first().filter { it.kind == null }
        if (custom.any { it.keyword.equals(trimmed, ignoreCase = true) }) return@launch
        prefs.setSensitiveCustom(custom + SensitiveRule(keyword = trimmed, packages = packages.distinct()))
    }

    fun removeSensitiveKeyword(keyword: String) = launch {
        val custom = prefs.sensitiveRules.first().filter { it.kind == null }
        prefs.setSensitiveCustom(custom.filterNot { it.keyword == keyword })
    }

    fun setDedupe(enabled: Boolean, seconds: Int) = launch { prefs.setDedupe(enabled, seconds) }

    fun setOnlyLocked(enabled: Boolean) = launch { prefs.setNotifyOnlyLocked(enabled) }

    fun setForwardOngoing(enabled: Boolean) = launch { prefs.setForwardOngoing(enabled) }

    // ---- 来电控制 ----
    fun setCallAlert(enabled: Boolean) = launch { prefs.setCallAlertEnabled(enabled) }

    fun setCallReject(enabled: Boolean) = launch { prefs.setCallRejectEnabled(enabled) }

    fun setCallMute(enabled: Boolean) = launch { prefs.setCallMuteEnabled(enabled) }

    fun setCallThirdParty(enabled: Boolean) = launch { prefs.setCallThirdPartyEnabled(enabled) }

    fun setNotifyActionable(enabled: Boolean) = launch { prefs.setNotifyActionableEnabled(enabled) }

    /** 系统「勿扰访问」设置页：部分 ROM 切静音模式需要这里授权。 */
    fun notificationPolicySettingsIntent(): Intent =
        Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)

    fun setVibration(pattern: String) = launch { prefs.setNotifyVibration(pattern) }

    // ---- 主从转发 ----

    /**
     * 切换角色。切主机且还没配对码时顺手生成一个 —— 用户进页面就能看到码，
     * 不用再点「重新生成」。
     */
    fun setLinkRole(role: LinkRole) = launch {
        if (role == LinkRole.MASTER && prefs.linkPairingCode.first().isBlank()) {
            prefs.regenerateLinkPairingCode()
        }
        prefs.setLinkRole(role)
    }

    fun setLinkAlias(alias: String) = launch { prefs.setLinkAlias(alias) }

    /** 从机填入主机的配对码（主机页展示的 6 位数字）。 */
    fun setLinkPairingCode(code: String) = launch { prefs.setLinkPairingCode(code) }

    fun regenerateLinkPairingCode() = launch { prefs.regenerateLinkPairingCode() }

    /** 从机手动发一条测试通知给主机，验证整条主从链路（结果进 lastSend / 最近推送）。 */
    fun sendLinkTest() = launch {
        LinkManager.get(getApplication()).relayFromSlave(
            pkg = "",
            appLabel = "手环管家",
            title = "从机测试通知",
            body = "主从链路测试：手环弹出这条说明从机 → 主机 → 手环全通了。",
            alertCategory = Notify.alertCategoryFor("standard"),
        )
    }

    fun setLinkManualHost(host: String) = launch { prefs.setLinkManualHost(host) }

    /** 手动选择主机（null/空串 = 回到自动选择）。 */
    fun selectLinkMaster(fingerprint: String?) =
        launch { LinkManager.get(getApplication()).selectMaster(fingerprint) }

    /** 本机名称的兜底显示（机型名），给输入框的 placeholder 用。 */
    fun defaultAlias(): String = LinkManager.get(getApplication()).defaultAlias()

    fun setAppEnabled(packageName: String, enabled: Boolean) = launch {
        prefs.setAppRules(
            prefs.appRules.first().map {
                if (it.packageName == packageName) it.copy(enabled = enabled) else it
            },
        )
    }

    /** 单个应用的「详细内容」开关：关掉后该应用的通知只推标题，正文不上手环。 */
    fun setAppShowDetail(packageName: String, showDetail: Boolean) = launch {
        prefs.setAppRules(
            prefs.appRules.first().map {
                if (it.packageName == packageName) it.copy(showDetail = showDetail) else it
            },
        )
    }

    /** 单个应用的「可操作」开关：开启后它的通知复用手环来电页的两个按键。 */
    fun setAppActionable(packageName: String, actionable: Boolean) = launch {
        prefs.setAppRules(
            prefs.appRules.first().map {
                if (it.packageName == packageName) it.copy(actionable = actionable) else it
            },
        )
    }

    /**
     * 把手机上的某个应用加进名单（加进来默认允许转发）。
     * 用于白名单模式：加进来 = 要转发它。
     */
    fun addAppRule(packageName: String, appName: String) = launch {
        val current = prefs.appRules.first()
        if (current.any { it.packageName == packageName }) return@launch
        prefs.setAppRules(current + AppRule(packageName, appName, enabled = true))
    }

    /**
     * 把某个应用加进黑名单（加进来默认生效，黑名单模式下名单内启用才拦截）。
     * 用于黑名单模式：加进来 = 要拦它。enabled 必须为 true，
     * 监听器只在 rule.enabled 时命中拦截，写 false 等于加了不拦。
     */
    fun addToBlacklist(packageName: String, appName: String) = launch {
        val current = prefs.appRules.first()
        if (current.any { it.packageName == packageName }) return@launch
        prefs.setAppRules(current + AppRule(packageName, appName, enabled = true))
    }

    /** 从白名单里移除某个应用 —— 不再关心它的通知，也不占列表位置。 */
    fun removeAppRule(packageName: String) = launch {
        prefs.setAppRules(prefs.appRules.first().filterNot { it.packageName == packageName })
    }

    /**
     * 滴答清单等待办/提醒类应用一键预设：只把手机上真装了的加进白名单并保留正文。
     * 带时间的待办建议再开「同步到系统日历」+ 8 Pro「同步系统日历到手环」。
     */
    fun addReminderAppsPreset(onDone: (Int) -> Unit) = launch {
        val pm = getApplication<Application>().packageManager
        val candidates = listOf(
            "cn.ticktick.task", "com.ticktick.task",
            "com.android.calendar", "com.google.android.calendar",
            "com.android.deskclock", "com.google.android.deskclock",
        )
        val current = prefs.appRules.first().toMutableList()
        var added = 0
        for (pkg in candidates) {
            if (current.any { it.packageName == pkg }) continue
            val label = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrNull() ?: continue
            current.add(AppRule(pkg, label, enabled = true, showDetail = true))
            added++
        }
        if (added > 0) prefs.setAppRules(current)
        withContext(Dispatchers.Main) { onDone(added) }
    }

    /** 本机已安装的手机侧语音助手（小爱同学 / OPPO 小布）。 */
    fun voiceAssistants(): List<Pair<String, String>> {
        val pm = getApplication<Application>().packageManager
        return listOf(
            "com.miui.voiceassist" to "小爱同学",
            "com.heytap.speechassist" to "小布助手",
        ).filter { (pkg, _) -> runCatching { pm.getApplicationInfo(pkg, 0) }.isSuccess }
    }

    /** 拉起手机侧语音助手；手环 8 Pro 没有麦克风，需要由手机侧接管语音。 */
    fun launchVoiceAssistant(pkg: String): Boolean {
        val app = getApplication<Application>()
        val intent = app.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { app.startActivity(intent) }.isSuccess
    }

    /** 通知监听服务是否真的被系统绑定（ColorOS 假授权检测）。 */
    fun isListenerBound(): Boolean = NotifyPermissionReminder.isListenerBound()

    fun isColorOs(): Boolean = Build.MANUFACTURER.lowercase(Locale.ROOT).let {
        it.contains("oppo") || it.contains("oneplus") || it.contains("realme")
    }

    /**
     * 「最近推送」条目对应的包名：新记录自带 packageName；老记录只有应用名，
     * 按已加载的安装应用列表按名反查（查不到返回 null，界面就不显示快捷按钮）。
     */
    fun resolvePackageName(item: BandNotification): String? {
        if (item.packageName.isNotBlank()) return item.packageName
        if (item.appName.isBlank()) return null
        return installedApps.value.firstOrNull { it.label == item.appName }?.packageName
    }

    /** 勿扰时段展示成 "22:00 – 07:30"。 */
    fun dndWindowLabel(startMinute: Int, endMinute: Int): String =
        "${minuteOfDayToClock(startMinute)} – ${minuteOfDayToClock(endMinute)}"

    /** 蓝牙运行时权限给没给（Android 12 以下恒为 true）。 */
    fun hasBluetoothPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            getApplication(),
            android.Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED
    }

    /** 权限被拒：把失败原因摆到界面上，不让用户干等。 */
    fun onBluetoothPermissionDenied() {
        _testSend.value = TestSendState.Failure(
            title = "没有蓝牙权限",
            detail = "发通知到手环要先连上它 —— 你拒绝了「附近的设备」权限。",
            hint = "到「系统设置 → 应用 → 手环管家 → 权限」里打开，或重新点一次允许。",
        )
    }

    /**
     * 发一条测试通知到手环。
     *
     * 流程：前置检查（配对 / 权限 / 蓝牙 / 没在测心率）→ 需要时连接认证
     * （复用进程级共享会话，发完保持连接不断开）→ chunked 通道分块写入。
     *
     * 成功 = 所有分块都被手环接受；手环屏幕应立刻弹出这条通知并按它的设置振动。
     */
    fun sendTestNotification() {
        val current = _testSend.value
        if (current == TestSendState.Connecting || current == TestSendState.Sending) return
        viewModelScope.launch { runTestSend() }
    }

    private suspend fun runTestSend() {
        val app = getApplication<Application>()

        // ---- 前置检查，每一步失败都给可操作的原因 ----
        val mac = prefs.mac.first()
        val key = prefs.authKey.first()
        if (mac.isNullOrBlank() || key.isNullOrBlank()) {
            _testSend.value = TestSendState.Failure(
                title = "还没配对手环",
                detail = "本地没有设备 MAC 和 AuthKey，不知道要连哪一台。",
                hint = "先到「设备」页完成配对。",
            )
            return
        }
        if (!hasBluetoothPermission()) {
            _testSend.value = TestSendState.Failure(
                title = "缺少蓝牙权限",
                detail = "Android 12 及以上连接手环需要 BLUETOOTH_CONNECT 权限。",
                hint = "重新点一次「发送测试通知」，在系统弹窗里允许「附近的设备」。",
            )
            return
        }
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _testSend.value = TestSendState.Failure(
                title = "蓝牙没开",
                detail = "蓝牙适配器不可用或处于关闭状态。",
                hint = "下拉通知栏打开蓝牙后重试。",
            )
            return
        }
        if (HeartMeasureController.get(app).busy) {
            _testSend.value = TestSendState.Failure(
                title = "正在测心率",
                detail = "测试通知和心率测量共用同一条手环连接，先等测量结束。",
                hint = "回心率页看一下，测量跑完再发。",
            )
            return
        }

        // ---- 连接认证（会话已就绪就跳过）----
        if (!session.authenticated.value) {
            _testSend.value = TestSendState.Connecting
            val ok = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                session.connectAndAuthenticate(mac, key)
            } ?: false
            if (!ok) {
                _testSend.value = TestSendState.Failure(
                    title = "连接手环失败",
                    detail = (session.connectionState.value as? ConnectionState.Failed)?.reason
                        ?: "认证没有走完 —— 手环没回应，或者 AuthKey 不匹配。",
                    hint = "① 手环是不是还连在「小米运动健康」上？② 把手环贴近手机再试。",
                )
                return
            }
        }

        // ---- 发送 ----
        _testSend.value = TestSendState.Sending
        val now = LocalDateTime.ofInstant(java.time.Instant.now(), ZoneId.systemDefault())
        val sent = session.sendNotification(
            appName = "手环管家",
            title = "测试通知",
            body = "如果你在手环上看到这条，说明通知通道是通的。发送于 " +
                "%02d:%02d".format(now.hour, now.minute),
        )
        if (sent) {
            _testSend.value = TestSendState.Success
        } else {
            _testSend.value = TestSendState.Failure(
                title = "手环没有接受通知",
                detail = "chunked 通道（00000020）有分块写入失败。协议日志（logcat -s BandSession）里有具体是第几包。",
                hint = "确认手环在附近且已连接（心率页能看到连接状态），然后重试。",
            )
        }
        rememberTestInRecent(forwarded = sent)
    }

    /** 测试结果也记进「最近推送」，成功/失败一目了然。 */
    private suspend fun rememberTestInRecent(forwarded: Boolean) {
        val now = LocalDateTime.ofInstant(java.time.Instant.now(), ZoneId.systemDefault())
        prefs.recordNotification(
            BandNotification(
                appName = "手环管家",
                title = "测试通知",
                body = if (forwarded) {
                    "已发到手环。这是一条测试通知，用于验证通知通道。"
                } else {
                    "发送失败（写入被拒）。这是一条测试通知。"
                },
                timeLabel = "%02d:%02d".format(now.hour, now.minute),
                forwarded = forwarded,
            ),
        )
    }

    private fun launch(block: suspend () -> Unit) {
        viewModelScope.launch { block() }
    }
}
