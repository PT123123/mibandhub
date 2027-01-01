@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.mibandhub.app.ui.notify

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.mibandhub.app.service.CallUsageWatcher
import com.mibandhub.app.service.QqCallAccessibilityService
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mibandhub.app.data.InstalledApp
import com.mibandhub.app.data.KeywordRule
import com.mibandhub.app.data.SensitiveRule
import com.mibandhub.app.ui.components.ConfirmHost
import com.mibandhub.app.ui.components.FilterChipRow
import com.mibandhub.app.ui.components.KeyValueRow
import com.mibandhub.app.ui.components.NoticeBanner
import com.mibandhub.app.ui.components.SectionCard
import com.mibandhub.app.ui.components.SubPage
import com.mibandhub.app.ui.components.SwitchSettingRow
import com.mibandhub.app.ui.components.rememberConfirm
import com.mibandhub.app.ui.components.rememberStatusHint
import com.mibandhub.app.ui.theme.Mint
import com.mibandhub.app.ui.theme.NotifyAmber
import com.mibandhub.app.ui.theme.PulseRed
import com.mibandhub.app.ui.theme.StepBlue
import com.mibandhub.app.util.minuteOfDayToClock

private val DEDUPE_SECONDS = listOf(10, 30, 60, 300)
private val DEDUPE_LABELS = listOf("10秒", "30秒", "1分钟", "5分钟")

internal val VIBRATIONS = listOf("standard", "short", "strong")
internal val VIBRATION_LABELS = listOf("标准", "短促", "强提醒")

/** 振动档位的显示名（目录页摘要和振动子页面共用）。 */
internal fun vibrationLabel(pattern: String): String =
    VIBRATION_LABELS[VIBRATIONS.indexOf(pattern).coerceAtLeast(0)]

/**
 * 关键词编辑弹窗的状态。[blacklist] 指明在编辑哪一份名单 —— 白/黑两份同时存在；
 * [rule] 为 null = 新增一条，否则是改这条关键词的生效应用。
 */
private data class KeywordEditorState(
    val blacklist: Boolean,
    val rule: KeywordRule? = null,
)

/** 敏感信息编辑弹窗的状态：[isNew] = 新增自定义敏感词，否则用 [rule] 改它的生效应用。 */
private data class SensitiveEditorState(
    val rule: SensitiveRule? = null,
    val isNew: Boolean = false,
)

// ---------------------------------------------------------------------------
// 转发 / 测试
// ---------------------------------------------------------------------------

/** 转发总开关所在的子页面。 */
@Composable
fun NotifyForwardPage(vm: NotifyViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val forwardEnabled by vm.forwardEnabled.collectAsStateWithLifecycle()
    val notifyPermission by vm.notifyPermission.collectAsStateWithLifecycle()
    val confirm = rememberConfirm()
    val status = rememberStatusHint()

    SubPage("转发到手机", onBack, status = status.value, statusAccent = NotifyAmber) {
        if (!notifyPermission) {
            NoticeBanner(
                title = "需要开启「通知使用权限」",
                tone = PulseRed,
                detail = "手环管家需要读取手机通知，才能把微信、短信等消息转发到手环。" +
                    "现在没有权限，下面的转发规则都不会生效。",
                action = {
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = { runCatching { context.startActivity(vm.notifyListenerSettingsIntent()) } },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PulseRed,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("去系统设置授权")
                    }
                },
            )
            Spacer(Modifier.height(12.dp))
        }

        SectionCard(title = "转发总开关", accent = NotifyAmber) {
            SwitchSettingRow(
                title = "手机通知同步到手环",
                subtitle = if (forwardEnabled) {
                    "已开启 · 命中规则的通知会振动提醒"
                } else {
                    "已关闭"
                },
                checked = forwardEnabled,
                onCheckedChange = { target ->
                    confirm.ask(
                        title = if (target) "开启通知同步？" else "关闭通知同步？",
                        message = if (target) {
                            "手机通知会按关键词 / 敏感信息 / 应用名单这些规则转发到手环。"
                        } else {
                            "关闭后手机通知一律不上手环，下面配的规则也都不生效（设置会保留）。"
                        },
                        confirmLabel = if (target) "开启" else "关闭",
                        accent = NotifyAmber,
                    ) {
                        vm.setForward(target)
                        status.show(if (target) "已开启通知同步" else "已关闭通知同步")
                    }
                },
                accent = NotifyAmber,
            )
            if (!forwardEnabled) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "关掉后，关键词 / 敏感信息 / 应用名单这些规则都不会生效。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // ---- OPPO / ColorOS 专项适配 ----
        SectionCard(title = "OPPO / ColorOS 适配检查", accent = NotifyAmber) {
            val bound = vm.isListenerBound()
            val colorOs = vm.isColorOs()
            Text(
                if (colorOs) {
                    "检测到 ColorOS / 一加 / realme 系系统。国产 ROM 常见「设置里已授权，但后台没真正启动监听」，" +
                        "需要同时打开通知使用权、自启动和后台运行。"
                } else {
                    "当前不是 ColorOS，以下检查同样适用于其他国产 ROM 的后台保活排查。"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "① 通知使用权：" + (if (notifyPermission) "已授权" else "未授权") +
                    "　② 监听服务：" + (if (bound) "已绑定" else "未绑定（转发不会生效）"),
                style = MaterialTheme.typography.labelMedium,
                color = if (notifyPermission && bound) Mint else NotifyAmber,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { runCatching { context.startActivity(vm.notifyListenerSettingsIntent()) } },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("通知使用权")
                }
                OutlinedButton(
                    onClick = { vm.openAutoStartSettings() },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("自启动 / 电池")
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "若「已授权但未绑定」：到 设置 → 应用管理 → 手环管家 允许自启动、允许后台运行、" +
                    "关闭「睡眠待机优化」，然后重新打开本 App。8 Pro 走 SPP 时还需停掉「小米运动健康」" +
                    "的后台连接，否则蓝牙串口会被占用。",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        val assistants = vm.voiceAssistants()
        if (assistants.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            SectionCard(title = "手机侧语音助手", accent = StepBlue) {
                Text(
                    "小米手环 8 Pro 本体没有麦克风，手环上的「小爱同学」入口需要手机侧语音助手接管。" +
                        "可以一键拉起手机上的助手，或直接在手环应用列表里保留「小爱同学」项。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                assistants.forEach { (pkg, label) ->
                    OutlinedButton(
                        onClick = {
                            if (!vm.launchVoiceAssistant(pkg)) {
                                status.show("拉起「$label」失败，请检查该应用是否可用")
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("唤醒 $label")
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
        }
    }

    ConfirmHost(confirm)
}

/** 测试通知子页面：发一条真的到手环，成功失败都摊开说。 */
@Composable
fun NotifyTestPage(vm: NotifyViewModel, onBack: () -> Unit) {
    val testSend by vm.testSend.collectAsStateWithLifecycle()

    val btPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) vm.sendTestNotification() else vm.onBluetoothPermissionDenied()
    }
    val sendTest = {
        if (vm.hasBluetoothPermission()) {
            vm.sendTestNotification()
        } else {
            btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
        Unit
    }

    SubPage("测试通知", onBack) {
        SectionCard(title = "测试", accent = NotifyAmber) {
            Text(
                "连上手环后真实发一条通知过去 —— 手环上应立即弹出「手环管家 · 测试通知」并振动。" +
                    "这是验证整条通知链路（连接 → 认证 → chunked 通道写入）最直接的办法。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            val testBusy = testSend == TestSendState.Connecting || testSend == TestSendState.Sending
            Button(
                onClick = sendTest,
                enabled = !testBusy,
                colors = ButtonDefaults.buttonColors(
                    containerColor = NotifyAmber,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    disabledContainerColor = NotifyAmber.copy(alpha = 0.4f),
                    disabledContentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(
                    when (testSend) {
                        TestSendState.Connecting -> "正在连接手环…"
                        TestSendState.Sending -> "正在发送…"
                        else -> "发送测试通知到手环"
                    },
                )
            }
            when (val state = testSend) {
                is TestSendState.Success -> {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "✓ 已发到手环 —— 看一眼手环屏幕，应该已经弹出来了。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                is TestSendState.Failure -> {
                    Spacer(Modifier.height(10.dp))
                    NoticeBanner(
                        title = state.title,
                        tone = PulseRed,
                        detail = state.detail,
                        hint = state.hint,
                    )
                }

                else -> {}
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 勿扰时段
// ---------------------------------------------------------------------------

/** 勿扰时段子页面：起止时间 + 仅锁屏 / 常驻通知两个相关开关。 */
@Composable
fun NotifyDndPage(vm: NotifyViewModel, onBack: () -> Unit) {
    val forwardEnabled by vm.forwardEnabled.collectAsStateWithLifecycle()
    val dndEnabled by vm.dndEnabled.collectAsStateWithLifecycle()
    val dndStart by vm.dndStart.collectAsStateWithLifecycle()
    val dndEnd by vm.dndEnd.collectAsStateWithLifecycle()
    val onlyLocked by vm.onlyLocked.collectAsStateWithLifecycle()
    val forwardOngoing by vm.forwardOngoing.collectAsStateWithLifecycle()
    var editingDndEdge by remember { mutableStateOf<String?>(null) }

    SubPage("勿扰时段", onBack) {
        SectionCard(title = "勿扰时段", accent = NotifyAmber) {
            SwitchSettingRow(
                title = "该时段内不转发",
                subtitle = "支持跨零点，例如 23:00 – 07:30",
                checked = dndEnabled,
                onCheckedChange = vm::setDnd,
                accent = NotifyAmber,
            )
            Spacer(Modifier.height(4.dp))
            KeyValueRow(
                "当前时段",
                vm.dndWindowLabel(dndStart, dndEnd),
                valueColor = if (dndEnabled) NotifyAmber else MaterialTheme.colorScheme.onSurface,
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TimePickButton("开始 ${minuteOfDayToClock(dndStart)}", Modifier.weight(1f)) {
                    editingDndEdge = "start"
                }
                TimePickButton("结束 ${minuteOfDayToClock(dndEnd)}", Modifier.weight(1f)) {
                    editingDndEdge = "end"
                }
            }
            if (!forwardEnabled) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "转发总开关关闭时，勿扰时段不生效。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
            SwitchSettingRow(
                title = "仅锁屏时转发",
                subtitle = "亮屏使用手机期间的通知不推到手环，锁屏后才转发",
                checked = onlyLocked,
                onCheckedChange = vm::setOnlyLocked,
                accent = NotifyAmber,
            )
            Spacer(Modifier.height(4.dp))
            SwitchSettingRow(
                title = "转发常驻通知",
                subtitle = "常驻/前台服务通知（骑手位置、音乐播放器等）默认不上手环；" +
                    "打开后这类通知也要过白名单等其余过滤",
                checked = forwardOngoing,
                onCheckedChange = vm::setForwardOngoing,
                accent = NotifyAmber,
            )
        }

        editingDndEdge?.let { edge ->
            val initialMinute = if (edge == "start") dndStart else dndEnd
            val pickerState = rememberTimePickerState(
                initialHour = initialMinute / 60,
                initialMinute = initialMinute % 60,
                is24Hour = true,
            )
            AlertDialog(
                onDismissRequest = { editingDndEdge = null },
                title = { Text(if (edge == "start") "勿扰开始时间" else "勿扰结束时间") },
                text = { TimePicker(state = pickerState) },
                confirmButton = {
                    TextButton(onClick = {
                        val next = pickerState.hour * 60 + pickerState.minute
                        if (edge == "start") vm.setDndWindow(next, dndEnd)
                        else vm.setDndWindow(dndStart, next)
                        editingDndEdge = null
                    }) {
                        Text("确定")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { editingDndEdge = null }) { Text("取消") }
                },
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 关键词过滤
// ---------------------------------------------------------------------------

/**
 * 关键词过滤子页面：白名单 + 黑名单同时存在、同屏展示。
 *
 * 黑名单（命中只推标题）的**添加和删除都要再点一次确认** —— 它直接决定一条通知
 * 的正文还上不上手环，误删/误加的代价是「该拦的没拦、不该拦的被静音」。
 */
@Composable
fun NotifyKeywordPage(vm: NotifyViewModel, onBack: () -> Unit) {
    val keywordBlacklist by vm.keywordBlacklist.collectAsStateWithLifecycle()
    val keywordWhitelist by vm.keywordWhitelist.collectAsStateWithLifecycle()
    val installedApps by vm.installedApps.collectAsStateWithLifecycle()
    var keywordEditor by remember { mutableStateOf<KeywordEditorState?>(null) }
    val confirm = rememberConfirm()
    val status = rememberStatusHint()

    LaunchedEffect(Unit) { vm.loadInstalledApps() }

    SubPage("关键词过滤", onBack, status = status.value, statusAccent = NotifyAmber) {
        SectionCard(title = "关键词过滤", accent = NotifyAmber) {
            Text(
                "白名单和黑名单同时生效（不是二选一）：黑名单命中、或白名单未命中时，" +
                    "通知只推标题、正文不上手环。每条规则都能限定生效应用，不选 = 全部应用。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            KeywordRuleBlock(
                title = "黑名单（命中只推标题）",
                hint = "出厂已放好系统提示词，例如「正在运行」「点按即可了解详情或停止应用」——命中后只推标题。",
                rules = keywordBlacklist,
                installedApps = installedApps,
                onAdd = { keywordEditor = KeywordEditorState(blacklist = true) },
                onRemove = { rule ->
                    confirm.ask(
                        title = "删除黑名单关键词？",
                        message = "「${rule.keyword}」要从黑名单里删掉。\n" +
                            "删掉之后，命中它的通知不再只推标题，正文会照常推上手环。",
                        confirmLabel = "删除",
                        accent = PulseRed,
                    ) {
                        vm.removeKeyword(true, rule.keyword)
                        status.show("已删除黑名单关键词「${rule.keyword}」")
                    }
                },
                onEditApps = { keywordEditor = KeywordEditorState(blacklist = true, rule = it) },
            )
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
            Spacer(Modifier.height(10.dp))
            KeywordRuleBlock(
                title = "白名单（未命中只推标题）",
                hint = "只约束出现过规则的应用；一条都没有时白名单不生效。",
                rules = keywordWhitelist,
                installedApps = installedApps,
                onAdd = { keywordEditor = KeywordEditorState(blacklist = false) },
                onRemove = { rule ->
                    confirm.ask(
                        title = "删除白名单关键词？",
                        message = "「${rule.keyword}」要从白名单里删掉。\n" +
                            "删掉之后，只靠它生效的应用不再受白名单约束。",
                        confirmLabel = "删除",
                        accent = PulseRed,
                    ) {
                        vm.removeKeyword(false, rule.keyword)
                        status.show("已删除白名单关键词「${rule.keyword}」")
                    }
                },
                onEditApps = { keywordEditor = KeywordEditorState(blacklist = false, rule = it) },
            )
        }
    }

    // ---- 关键词编辑弹窗：新增（可同时选生效应用）或改已有词的生效应用 ----
    keywordEditor?.let { state ->
        val editing = state.rule
        var draft by remember(state) { mutableStateOf(editing?.keyword.orEmpty()) }
        var apps by remember(state) { mutableStateOf(editing?.packages.orEmpty()) }
        AlertDialog(
            onDismissRequest = { keywordEditor = null },
            title = { Text(if (editing == null) "添加关键词" else "生效应用") },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    if (editing == null) {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("例如：验证码、快递") },
                        )
                        Spacer(Modifier.height(10.dp))
                        if (state.blacklist) {
                            Text(
                                "加入黑名单后，命中这条关键词的通知只推标题，正文不上手环。",
                                style = MaterialTheme.typography.labelMedium,
                                color = NotifyAmber,
                            )
                            Spacer(Modifier.height(10.dp))
                        }
                    } else {
                        Text(
                            "「${editing.keyword}」只在这些应用里生效：",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    AppScopePicker(apps, installedApps) { apps = it }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (editing == null) {
                        val keyword = draft.trim()
                        val scope = apps.distinct()
                        keywordEditor = null
                        when {
                            keyword.isEmpty() -> status.show("关键词是空的，什么也没加")

                            // 黑名单新增：先存草稿、关掉编辑器，再弹一次确认
                            state.blacklist -> confirm.ask(
                                title = "加入黑名单？",
                                message = "「${keyword}」将加入黑名单。\n" +
                                    "生效后，命中它的通知只推标题、正文不上手环。\n" +
                                    "生效应用：${appScopeLabel(scope, installedApps)}",
                                confirmLabel = "加入黑名单",
                                accent = NotifyAmber,
                            ) {
                                vm.addKeyword(true, keyword, scope)
                                status.show("已加入黑名单「${keyword}」")
                            }

                            else -> {
                                vm.addKeyword(false, keyword, scope)
                                status.show("已加入白名单「${keyword}」")
                            }
                        }
                    } else {
                        vm.setKeywordApps(state.blacklist, editing.keyword, apps)
                        keywordEditor = null
                    }
                }) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { keywordEditor = null }) { Text("取消") }
            },
        )
    }

    ConfirmHost(confirm)
}

/** 一份关键词名单（白名单或黑名单）：标题 + 说明 + 逐条「关键词 / 生效应用 / 删除」+ 添加。 */
@Composable
private fun KeywordRuleBlock(
    title: String,
    hint: String,
    rules: List<KeywordRule>,
    installedApps: List<InstalledApp>,
    onAdd: () -> Unit,
    onRemove: (KeywordRule) -> Unit,
    onEditApps: (KeywordRule) -> Unit,
) {
    Text(title, style = MaterialTheme.typography.bodyMedium, color = NotifyAmber)
    Spacer(Modifier.height(2.dp))
    Text(
        hint,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(6.dp))
    if (rules.isEmpty()) {
        Text(
            "还没有关键词。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        rules.forEach { rule ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(rule.keyword, style = MaterialTheme.typography.bodyMedium)
                    AppScopeChip(rule.packages, installedApps) { onEditApps(rule) }
                }
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = "删除 ${rule.keyword}",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(18.dp)
                        .clickable { onRemove(rule) },
                )
            }
        }
    }
    Spacer(Modifier.height(6.dp))
    TextButton(onClick = onAdd) {
        Text("+ 添加关键词", color = NotifyAmber)
    }
}

// ---------------------------------------------------------------------------
// 敏感信息过滤
// ---------------------------------------------------------------------------

/** 敏感信息过滤子页面：内置识别逐条开关 + 自定义敏感词（增删都要确认）。 */
@Composable
fun NotifySensitivePage(vm: NotifyViewModel, onBack: () -> Unit) {
    val sensitiveEnabled by vm.sensitiveEnabled.collectAsStateWithLifecycle()
    val sensitiveRules by vm.sensitiveRules.collectAsStateWithLifecycle()
    val installedApps by vm.installedApps.collectAsStateWithLifecycle()
    var sensitiveEditor by remember { mutableStateOf<SensitiveEditorState?>(null) }
    val confirm = rememberConfirm()
    val status = rememberStatusHint()

    LaunchedEffect(Unit) { vm.loadInstalledApps() }

    SubPage("敏感信息过滤", onBack, status = status.value, statusAccent = NotifyAmber) {
        SectionCard(title = "敏感信息过滤", accent = NotifyAmber) {
            Text(
                "验证码、银行卡号这类内容推到手环上等于摊在手腕上。开启后命中的通知只推标题、" +
                    "正文不上手环；内置识别可以逐条开关，也能自己加敏感词，每条都能限定生效应用" +
                    "（不选 = 全部应用）。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            SwitchSettingRow(
                title = "开启敏感信息过滤",
                subtitle = if (sensitiveEnabled) "命中时只推标题，正文不上手环" else "当前关闭",
                checked = sensitiveEnabled,
                onCheckedChange = vm::setSensitiveEnabled,
                accent = NotifyAmber,
            )
            if (sensitiveEnabled) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "内置识别（可逐条开关）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                sensitiveRules.filter { it.kind != null }.forEach { rule ->
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(rule.label, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                rule.kind?.hint.orEmpty(),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            AppScopeChip(rule.packages, installedApps) {
                                sensitiveEditor = SensitiveEditorState(rule = rule)
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = rule.enabled,
                            onCheckedChange = { vm.setSensitiveKindEnabled(rule.kind!!, it) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.surface,
                                checkedTrackColor = NotifyAmber,
                            ),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "自定义敏感词",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val custom = sensitiveRules.filter { it.kind == null }
                if (custom.isEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "还没有自定义敏感词。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    custom.forEach { rule ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(rule.keyword, style = MaterialTheme.typography.bodyMedium)
                                AppScopeChip(rule.packages, installedApps) {
                                    sensitiveEditor = SensitiveEditorState(rule = rule)
                                }
                            }
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "删除 ${rule.keyword}",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .size(18.dp)
                                    .clickable {
                                        confirm.ask(
                                            title = "删除敏感词？",
                                            message = "「${rule.keyword}」要从自定义敏感词里删掉。\n" +
                                                "删掉之后，含这个词的通知正文会照常推上手环。",
                                            confirmLabel = "删除",
                                            accent = PulseRed,
                                        ) {
                                            vm.removeSensitiveKeyword(rule.keyword)
                                            status.show("已删除敏感词「${rule.keyword}」")
                                        }
                                    },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                TextButton(onClick = { sensitiveEditor = SensitiveEditorState(isNew = true) }) {
                    Text("+ 添加敏感词", color = NotifyAmber)
                }
            }
        }
    }

    // ---- 敏感信息编辑弹窗：新增自定义敏感词，或改某条规则的生效应用 ----
    sensitiveEditor?.let { state ->
        val editing = state.rule
        var draft by remember(state) { mutableStateOf(editing?.keyword.orEmpty()) }
        var apps by remember(state) { mutableStateOf(editing?.packages.orEmpty()) }
        AlertDialog(
            onDismissRequest = { sensitiveEditor = null },
            title = { Text(if (state.isNew) "添加敏感词" else "生效应用") },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    if (state.isNew) {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("例如：密码、工资") },
                        )
                        Spacer(Modifier.height(10.dp))
                    } else if (editing != null) {
                        Text(
                            "「${editing.label}」只在这些应用里生效：",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    AppScopePicker(apps, installedApps) { apps = it }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (state.isNew) {
                        vm.addSensitiveKeyword(draft, apps)
                    } else if (editing != null) {
                        vm.setSensitiveApps(editing.id, apps)
                    }
                    sensitiveEditor = null
                }) {
                    Text("保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { sensitiveEditor = null }) { Text("取消") }
            },
        )
    }

    ConfirmHost(confirm)
}

// ---------------------------------------------------------------------------
// 防重复 / 振动
// ---------------------------------------------------------------------------

/** 防重复转发子页面。 */
@Composable
fun NotifyDedupePage(vm: NotifyViewModel, onBack: () -> Unit) {
    val dedupeEnabled by vm.dedupeEnabled.collectAsStateWithLifecycle()
    val dedupeSeconds by vm.dedupeSeconds.collectAsStateWithLifecycle()

    SubPage("防重复转发", onBack) {
        SectionCard(title = "防重复转发", accent = NotifyAmber) {
            SwitchSettingRow(
                title = "同一通知短时间内只转发一次",
                subtitle = "应用连续弹出的重复通知（抢红包、验证码重发）不再连震",
                checked = dedupeEnabled,
                onCheckedChange = { vm.setDedupe(it, dedupeSeconds) },
                accent = NotifyAmber,
            )
            if (dedupeEnabled) {
                Spacer(Modifier.height(8.dp))
                FilterChipRow(
                    options = DEDUPE_LABELS,
                    selectedIndex = DEDUPE_SECONDS.indexOf(dedupeSeconds).coerceAtLeast(0),
                    accent = NotifyAmber,
                    onSelect = { vm.setDedupe(true, DEDUPE_SECONDS[it]) },
                )
            }
        }
    }
}

/** 振动模式子页面。 */
@Composable
fun NotifyVibrationPage(vm: NotifyViewModel, onBack: () -> Unit) {
    val vibration by vm.vibration.collectAsStateWithLifecycle()

    SubPage("振动", onBack) {
        SectionCard(title = "振动", accent = NotifyAmber) {
            Text(
                "转发通知到手环时的振动方式。协议没法直接下发「强度/时长」，" +
                    "所以每一档走手环的一个告警类别，手环按该类别存的振动模式来震 —— " +
                    "在官方 App 的「振动模式」里可以给对应类别单独调节奏。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            FilterChipRow(
                options = VIBRATION_LABELS,
                selectedIndex = VIBRATIONS.indexOf(vibration).coerceAtLeast(0),
                accent = NotifyAmber,
                onSelect = { vm.setVibration(VIBRATIONS[it]) },
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 来电控制
// ---------------------------------------------------------------------------

/**
 * 来电控制子页面：系统电话 + QQ/微信等第三方通话。
 *
 * 两个能力分别对应手环来电页上的两个按钮：
 *   - 「拒接」→ 手机结束通话；
 *   - 「静音」→ 手机铃声/媒体音量静音，通话结束自动恢复。
 */
@Composable
fun NotifyCallPage(vm: NotifyViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val callAlertEnabled by vm.callAlertEnabled.collectAsStateWithLifecycle()
    val callRejectEnabled by vm.callRejectEnabled.collectAsStateWithLifecycle()
    val callMuteEnabled by vm.callMuteEnabled.collectAsStateWithLifecycle()
    val callThirdPartyEnabled by vm.callThirdPartyEnabled.collectAsStateWithLifecycle()
    val notifyActionableEnabled by vm.notifyActionableEnabled.collectAsStateWithLifecycle()

    val notificationManager =
        context.getSystemService(android.app.NotificationManager::class.java)
    var phoneGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var answerGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var dndGranted by remember {
        mutableStateOf(notificationManager?.isNotificationPolicyAccessGranted == true)
    }
    var a11yGranted by remember { mutableStateOf(isQqAccessibilityEnabled(context)) }
    var usageGranted by remember { mutableStateOf(CallUsageWatcher.hasAccess(context)) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        phoneGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE,
        ) == PackageManager.PERMISSION_GRANTED
        answerGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ANSWER_PHONE_CALLS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    // 从系统设置授权回来时刷新状态
    LaunchedEffect(Unit) {
        phoneGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE,
        ) == PackageManager.PERMISSION_GRANTED
        answerGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ANSWER_PHONE_CALLS,
        ) == PackageManager.PERMISSION_GRANTED
        dndGranted = notificationManager?.isNotificationPolicyAccessGranted == true
    }

    // 从系统无障碍设置返回时刷新状态
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        a11yGranted = isQqAccessibilityEnabled(context)
        usageGranted = CallUsageWatcher.hasAccess(context)
    }

    SubPage("来电控制", onBack) {
        if (!phoneGranted || !answerGranted) {
            NoticeBanner(
                title = "需要电话权限才能在手机上执行拒接",
                tone = NotifyAmber,
                detail = "「电话状态」用来识别来电，「拒接电话」用于手环上按拒接。" +
                    "没有授权时，来电识别和普通通知转发都不受影响。",
                action = {
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = {
                            permissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.READ_PHONE_STATE,
                                    Manifest.permission.ANSWER_PHONE_CALLS,
                                ),
                            )
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = NotifyAmber,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("申请通话权限")
                    }
                },
            )
            Spacer(Modifier.height(12.dp))
        }

        if (!a11yGranted && callThirdPartyEnabled) {
            NoticeBanner(
                title = "QQ 来电要开无障碍才会在响铃时提醒",
                tone = NotifyAmber,
                detail = "QQ 的全屏来电页不发普通通知。没开无障碍时，只能靠“使用情况访问”兜底：" +
                    "响铃时提醒，但显示“QQ · 通话”、拿不到来电人，也不能拒接。",
                action = {
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = NotifyAmber,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("去开启 QQ 通话无障碍")
                    }
                },
            )
            Spacer(Modifier.height(12.dp))
        }

        SectionCard(title = "来电页", accent = NotifyAmber) {
            SwitchSettingRow(
                title = "来电时显示在手环上",
                subtitle = "系统电话和 QQ / 微信等第三方通话都会进入手环来电页",
                checked = callAlertEnabled,
                onCheckedChange = { vm.setCallAlert(it) },
                accent = NotifyAmber,
            )
            Spacer(Modifier.height(8.dp))
            SwitchSettingRow(
                title = "允许手环拒接",
                subtitle = "手环上按「拒接」结束通话；第三方通话依赖对方通知里的「拒绝 / 挂断」按钮",
                checked = callRejectEnabled,
                onCheckedChange = { vm.setCallReject(it) },
                enabled = callAlertEnabled,
                accent = NotifyAmber,
            )
            Spacer(Modifier.height(8.dp))
            SwitchSettingRow(
                title = "允许手环静音",
                subtitle = "手环上按「静音」静音手机铃声；通话结束或超时后自动恢复",
                checked = callMuteEnabled,
                onCheckedChange = { vm.setCallMute(it) },
                enabled = callAlertEnabled,
                accent = NotifyAmber,
            )
            Spacer(Modifier.height(8.dp))
            SwitchSettingRow(
                title = "QQ / 微信等第三方通话",
                subtitle = "从通知里识别语音、视频通话；关闭后这些通知按普通消息转发",
                checked = callThirdPartyEnabled,
                onCheckedChange = { vm.setCallThirdParty(it) },
                accent = NotifyAmber,
            )
        }

        Spacer(Modifier.height(10.dp))

        SectionCard(title = "通知快捷操作", accent = NotifyAmber) {
            SwitchSettingRow(
                title = "允许通知复用来电页",
                subtitle = "在「应用名单」里给单个应用打开「可操作」后，它的通知会以手环来电页显示：" +
                    "按拒接执行通知自带的处理按钮（没有就清除通知），按静音静音铃声并收起页面",
                checked = notifyActionableEnabled,
                onCheckedChange = { vm.setNotifyActionable(it) },
                accent = NotifyAmber,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "两个按键是否生效沿用上面的「允许手环拒接 / 静音」开关。" +
                    "手环上没有接听键，所以这里只能「处理掉」或「静音」；一次只显示一条，" +
                    "真正的来电会顶掉通知页。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(10.dp))

        SectionCard(title = "权限与限制", accent = NotifyAmber) {
            KeyValueRow(
                key = "电话状态",
                value = if (phoneGranted) "已授权" else "未授权",
                valueColor = if (phoneGranted) MaterialTheme.colorScheme.onSurface else PulseRed,
            )
            KeyValueRow(
                key = "拒接电话",
                value = if (answerGranted) "已授权" else "未授权",
                valueColor = if (answerGranted) MaterialTheme.colorScheme.onSurface else PulseRed,
            )
            KeyValueRow(
                key = "静音（勿扰访问）",
                value = if (dndGranted) "已授权" else "未授权（仍会静音铃声流）",
                valueColor = if (dndGranted) MaterialTheme.colorScheme.onSurface else NotifyAmber,
            )
            KeyValueRow(
                key = "QQ 全屏来电（无障碍）",
                value = if (a11yGranted) "已开启" else "未开启",
                valueColor = if (a11yGranted) MaterialTheme.colorScheme.onSurface else NotifyAmber,
            )
            KeyValueRow(
                key = "使用情况访问（免无障碍兜底）",
                value = if (usageGranted) "已授权" else "未授权",
                valueColor = if (usageGranted) MaterialTheme.colorScheme.onSurface else NotifyAmber,
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!phoneGranted || !answerGranted) {
                    Button(
                        onClick = {
                            permissionLauncher.launch(
                                arrayOf(
                                    Manifest.permission.READ_PHONE_STATE,
                                    Manifest.permission.ANSWER_PHONE_CALLS,
                                ),
                            )
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = NotifyAmber,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("申请通话权限")
                    }
                }
                if (!dndGranted) {
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(vm.notificationPolicySettingsIntent())
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("去开勿扰访问")
                    }
                }
            }
            if (!a11yGranted) {
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = NotifyAmber,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("去开启 QQ 通话无障碍")
                }
            }
            if (!usageGranted) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("去开使用情况访问")
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "免无障碍兜底：不开无障碍时，通过系统「使用情况访问」观察 QQ/微信是否把来电界面" +
                    "拉到前台，响铃即提醒。代价是显示「QQ · 通话」、拿不到来电人，也不能拒接；" +
                    "无障碍已开启时优先用无障碍（真名 + 拒接）。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 无障碍服务是否已在系统设置里启用。 */
private fun isQqAccessibilityEnabled(context: Context): Boolean {
    val enabled = Settings.Secure.getInt(
        context.contentResolver,
        Settings.Secure.ACCESSIBILITY_ENABLED,
        0,
    ) == 1
    if (!enabled) return false
    val services = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    ).orEmpty()
    val component = ComponentName(context, QqCallAccessibilityService::class.java)
    val full = component.flattenToString()
    val short = component.flattenToShortString()
    return services.split(':').any { it.equals(full, true) || it.equals(short, true) }
}

// ---------------------------------------------------------------------------
// 应用名单
// ---------------------------------------------------------------------------

/** 应用名单子页面：白/黑模式二选一 + 逐应用开关（移除要再确认一次）。 */
@Composable
fun NotifyAppsPage(vm: NotifyViewModel, onBack: () -> Unit) {
    val forwardEnabled by vm.forwardEnabled.collectAsStateWithLifecycle()
    val appFilterBlacklist by vm.appFilterBlacklist.collectAsStateWithLifecycle()
    val appRules by vm.appRules.collectAsStateWithLifecycle()
    val installedApps by vm.installedApps.collectAsStateWithLifecycle()
    var showAppPicker by remember { mutableStateOf(false) }
    val confirm = rememberConfirm()
    val status = rememberStatusHint()

    LaunchedEffect(Unit) { vm.loadInstalledApps() }

    SubPage("应用名单", onBack, status = status.value, statusAccent = NotifyAmber) {
        SectionCard(title = "待办 / 提醒类应用预设", accent = Mint) {
            Text(
                "一键把本机已安装的滴答清单（国内版 / 国际版）、系统日历、时钟加入白名单并保留正文。" +
                    "带时间的待办建议在滴答清单里开启「同步到系统日历」，再打开 8 Pro 设置里的" +
                    "「同步系统日历到手环」，就能直接在手环日程里看到。",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    vm.addReminderAppsPreset { added ->
                        status.show(
                            if (added > 0) "已添加 $added 个提醒类应用"
                            else "这些应用都已在名单里，或本机未安装",
                        )
                    }
                },
                enabled = !appFilterBlacklist,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("一键添加滴答清单等提醒应用")
            }
            if (appFilterBlacklist) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "当前是黑名单模式，请先切回白名单再使用一键预设。",
                    style = MaterialTheme.typography.labelMedium,
                    color = NotifyAmber,
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        SectionCard(
            title = if (appFilterBlacklist) "不转发的应用（黑名单）" else "允许转发的应用（白名单）",
            accent = NotifyAmber,
        ) {
            Text(
                if (appFilterBlacklist) {
                    "黑名单模式：名单内的应用不转发，其余应用的通知都推到手环。"
                } else {
                    "白名单模式：只有名单内的应用才转发，其余应用一律不打扰。"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            FilterChipRow(
                options = listOf("白名单（名单内才转发）", "黑名单（名单内不转发）"),
                selectedIndex = if (appFilterBlacklist) 1 else 0,
                accent = NotifyAmber,
                onSelect = { vm.setAppFilterMode(it == 1) },
            )
            Spacer(Modifier.height(12.dp))
            Text(
                "手机上的应用都能加进来：下面这份只是出厂参考名单，点「添加应用」" +
                    "从已安装的应用里随便挑。每个应用还可以单独点「含正文 / 仅标题」" +
                    "决定它的通知要不要带上正文；点「可操作」可以让它的通知复用手环" +
                    "来电页的拒接 / 静音键。",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            if (appRules.isEmpty()) {
                Text(
                    "还没有选任何应用。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            appRules.forEachIndexed { index, rule ->
                if (index > 0) {
                    HorizontalDivider(
                        Modifier.padding(vertical = 2.dp),
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            rule.appName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (forwardEnabled) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                            },
                        )
                        Text(
                            rule.packageName,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // 单应用的「详细内容」开关：点一下在 含正文 / 仅标题 之间切换
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                if (rule.showDetail) NotifyAmber.copy(alpha = 0.12f)
                                else Color.Transparent,
                            )
                            .clickable(enabled = forwardEnabled) {
                                vm.setAppShowDetail(rule.packageName, !rule.showDetail)
                            }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Text(
                            if (rule.showDetail) "含正文" else "仅标题",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (rule.showDetail) {
                                NotifyAmber
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    // 单应用的「可操作」开关：让它的通知复用手环来电页的两个按键
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                if (rule.actionable) NotifyAmber.copy(alpha = 0.12f)
                                else Color.Transparent,
                            )
                            .clickable(enabled = forwardEnabled) {
                                vm.setAppActionable(rule.packageName, !rule.actionable)
                            }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Text(
                            if (rule.actionable) "可操作 ✓" else "可操作",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (rule.actionable) {
                                NotifyAmber
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    IconButton(
                        onClick = {
                            confirm.ask(
                                title = "从名单里移除？",
                                message = "「${rule.appName}」要从这份名单里移除。\n" +
                                    "移除后它按名单模式的默认规则处理（${modeFallback(appFilterBlacklist)}）。",
                                confirmLabel = "移除",
                                accent = PulseRed,
                            ) {
                                vm.removeAppRule(rule.packageName)
                                status.show("已移除「${rule.appName}」")
                            }
                        },
                        enabled = forwardEnabled,
                    ) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = "移除 ${rule.appName}",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = rule.enabled,
                        onCheckedChange = { vm.setAppEnabled(rule.packageName, it) },
                        enabled = forwardEnabled,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.surface,
                            checkedTrackColor = NotifyAmber,
                        ),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = {
                    vm.loadInstalledApps()
                    showAppPicker = true
                },
                enabled = forwardEnabled,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text("添加应用")
            }
        }
    }

    // ---- 添加转发应用：从手机上装的应用里挑 ----
    if (showAppPicker) {
        var query by remember { mutableStateOf("") }
        val added = appRules.map { it.packageName }.toSet()
        val matched = installedApps.filter { app ->
            query.isBlank() ||
                app.label.contains(query, ignoreCase = true) ||
                app.packageName.contains(query, ignoreCase = true)
        }
        AlertDialog(
            onDismissRequest = { showAppPicker = false },
            title = { Text("添加应用") },
            text = {
                Column {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("搜应用名或包名") },
                    )
                    Spacer(Modifier.height(10.dp))
                    when {
                        installedApps.isEmpty() -> Text(
                            "正在读取手机上的应用…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        matched.isEmpty() -> Text(
                            "没有匹配的应用。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        else -> Column(
                            Modifier
                                .heightIn(max = 340.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            matched.forEach { app ->
                                val already = app.packageName in added
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !already) {
                                            vm.addAppRule(app.packageName, app.label)
                                        }
                                        .padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            app.label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (already) {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                        )
                                        Text(
                                            app.packageName,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Text(
                                        if (already) "已添加" else "添加",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (already) {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        } else {
                                            NotifyAmber
                                        },
                                    )
                                }
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showAppPicker = false }) { Text("完成") }
            },
        )
    }

    ConfirmHost(confirm)
}

/** 移除一个应用后，它会按名单模式落到什么规则上（确认弹窗里要说人话）。 */
private fun modeFallback(blacklist: Boolean): String =
    if (blacklist) "不在黑名单里 = 正常转发" else "不在白名单里 = 不转发"

// ---------------------------------------------------------------------------
// 小部件
// ---------------------------------------------------------------------------

/** 时间选择入口的小按钮（勿扰起止时刻）。 */
@Composable
private fun TimePickButton(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(NotifyAmber.copy(alpha = 0.12f))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = NotifyAmber,
        )
    }
}

/** 「生效应用」小胶囊：点一下改这条规则的生效范围。空列表 = 全部应用。 */
@Composable
private fun AppScopeChip(
    packages: List<String>,
    installedApps: List<InstalledApp>,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .padding(top = 2.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(NotifyAmber.copy(alpha = 0.10f))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            appScopeLabel(packages, installedApps),
            style = MaterialTheme.typography.labelMedium,
            color = NotifyAmber,
        )
    }
}

/** 生效应用的显示文案：不限定 → 全部应用；1 个 → 应用名；多个 → 「第一个 等 N 个应用」。 */
private fun appScopeLabel(packages: List<String>, installedApps: List<InstalledApp>): String {
    if (packages.isEmpty()) return "全部应用"
    fun name(pkg: String) = installedApps.firstOrNull { it.packageName == pkg }?.label ?: pkg
    return if (packages.size == 1) name(packages[0]) else "${name(packages[0])} 等 ${packages.size} 个应用"
}

/**
 * 应用范围多选：一个都不勾 = 全部应用。自带搜索框，列表高了可滚。
 * 关键词 / 敏感信息规则的「生效应用」共用它 —— 规则「附着 0 到多个应用」就靠这里选。
 */
@Composable
private fun AppScopePicker(
    selected: List<String>,
    installedApps: List<InstalledApp>,
    onChange: (List<String>) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val matched = installedApps.filter { app ->
        query.isBlank() ||
            app.label.contains(query, ignoreCase = true) ||
            app.packageName.contains(query, ignoreCase = true)
    }
    Column {
        Text(
            if (selected.isEmpty()) {
                "生效应用：全部应用（不勾 = 不限定）"
            } else {
                "生效应用：已选 ${selected.size} 个"
            },
            style = MaterialTheme.typography.labelMedium,
            color = NotifyAmber,
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("搜应用名或包名") },
        )
        Spacer(Modifier.height(6.dp))
        when {
            installedApps.isEmpty() -> Text(
                "正在读取手机上的应用…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            matched.isEmpty() -> Text(
                "没有匹配的应用。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            else -> Column(
                Modifier
                    .heightIn(max = 260.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                matched.forEach { app ->
                    val checked = app.packageName in selected
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                onChange(
                                    if (checked) selected - app.packageName
                                    else selected + app.packageName,
                                )
                            }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                app.label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (checked) {
                                    NotifyAmber
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                            Text(
                                app.packageName,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            if (checked) "已选 ✓" else "选择",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (checked) NotifyAmber
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 转发冲突检测
// ---------------------------------------------------------------------------

/**
 * 转发冲突检测页：扫描已知会往手环转发通知的第三方 App
 * （小米运动健康、Gadgetbridge 等）是否安装、是否授权了通知监听。
 *
 * 这些 App 会绕过本 App 的过滤规则、独立把手环通知推上去，
 * 正是「没加白名单却收到 / 重复推送」的常见元凶。
 */
@Composable
fun NotifyConflictPage(vm: NotifyViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val conflicts by vm.conflictApps.collectAsStateWithLifecycle()
    val notifyPermission by vm.notifyPermission.collectAsStateWithLifecycle()
    val listenerBound by vm.listenerBound.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        vm.refreshConflicts()
        vm.refreshNotifyPermission()
    }

    SubPage("转发冲突检测", onBack) {
        // 本 App 自己的授权状态排在最前：外部冲突再少，自己没权限就是一条都不推，
        // 那是更前置、也更容易被忽略的原因。
        if (!notifyPermission) {
            NoticeBanner(
                title = "⚠ 手环管家还没有通知使用权",
                tone = PulseRed,
                detail = "这是「手机通知转到手环」的前提条件。现在没授权，下面所有过滤规则都不会生效，" +
                    "手环收不到任何通知 —— 部分 OPPO/ColorOS 机型还会把入口藏在「其他权限」里，" +
                    "找不到时可以在系统设置里直接搜「通知使用权」。",
                action = {
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = { runCatching { context.startActivity(vm.notifyListenerSettingsIntent()) } },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PulseRed,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("去系统设置授权")
                    }
                },
            )
            Spacer(Modifier.height(12.dp))
        } else if (!listenerBound) {
            // 授权记录为真、系统却没起监听服务。这是 OPPO / ColorOS 上最常见的一种
            // 「有权限但没转发」，不给按钮的话用户只能反复开关授权，永远碰不到真因。
            NoticeBanner(
                title = "⚠ 已授权，但系统没有启动通知监听",
                tone = PulseRed,
                detail = "权限开关显示是开的，可系统并没有真正运行手环管家的通知监听服务，" +
                    "所以手机通知一条都转发不到手环。这不是本 App 的问题，是系统在后台管理上拦的：" +
                    "① 允许「手环管家」自启动（设置 → 应用管理 → 自启动管理）；" +
                    "② 允许后台运行 / 关闭「智能耗电」限制（设置 → 电池 → 应用耗电管理）；" +
                    "③ 回到系统「通知使用权」里把手环管家关掉再打开，然后重新打开本 App。",
                action = {
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { vm.openAutoStartSettings() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PulseRed,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("去开自启动/后台运行")
                        }
                        OutlinedButton(
                            onClick = { runCatching { context.startActivity(vm.notifyListenerSettingsIntent()) } },
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("重新授权")
                        }
                    }
                },
            )
            Spacer(Modifier.height(12.dp))
        }

        NoticeBanner(
            title = "什么是转发冲突？",
            tone = NotifyAmber,
            detail = "小米手环允许被多个 App 同时连接。如果手机上还装着别的会转发通知的 App" +
                "（如小米运动健康、Gadgetbridge），它们会绕过本 App 的过滤规则，" +
                "独立把通知（含安全中心警告等）推到手环，造成重复或漏拦。",
        )
        Spacer(Modifier.height(12.dp))

        conflicts.forEach { app ->
            ConflictAppCard(app = app, onOpenSettings = {
                runCatching { context.startActivity(vm.notifyListenerSettingsIntent()) }
            })
            Spacer(Modifier.height(10.dp))
        }

        if (conflicts.none { it.conflict }) {
            Spacer(Modifier.height(4.dp))
            Text(
                if (notifyPermission) {
                    "未发现其他转发应用。手环收到的通知应该都来自本 App。"
                } else {
                    "未发现其他转发应用，但本 App 尚未授权通知监听 —— 先把上面的授权打开，" +
                        "否则手环一条通知都收不到。"
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ConflictAppCard(
    app: NotifyViewModel.ConflictApp,
    onOpenSettings: () -> Unit,
) {
    val tone = when {
        app.conflict && app.target.risky -> PulseRed
        app.conflict -> NotifyAmber
        else -> MaterialTheme.colorScheme.outline
    }
    SectionCard(title = app.label, accent = tone) {
        KeyValueRow(key = "包名", value = app.target.packageName)
        KeyValueRow(
            key = "是否已安装",
            value = if (app.installed) "已安装" else "未安装",
            valueColor = if (app.installed) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        KeyValueRow(
            key = "是否授权通知监听",
            value = if (app.installed && app.listenerEnabled) "已授权" else "未授权",
            valueColor = if (app.installed && app.listenerEnabled) {
                PulseRed
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Spacer(Modifier.height(8.dp))
        Text(
            app.target.role,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (app.conflict) {
            Spacer(Modifier.height(10.dp))
            val detail = if (app.target.risky) {
                "它正在把通知转发到手环，可能正是「没加白名单却收到 / 重复推送」的来源。" +
                    "建议到系统「通知使用权」里关闭它的开关，只保留手环管家。"
            } else {
                "它已授权通知监听，但通常不会把手环作为通知同步目标。" +
                    "如果你不希望它读取通知，也可以到系统设置里关闭。"
            }
            NoticeBanner(
                title = if (app.target.risky) "检测到转发冲突" else "已授权通知监听",
                tone = tone,
                detail = detail,
                action = {
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = onOpenSettings,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = tone,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("去系统设置关闭")
                    }
                },
            )
        }
    }
}
