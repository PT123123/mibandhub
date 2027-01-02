@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.mibandhub.app.ui.device

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Swipe
import androidx.compose.material.icons.automirrored.rounded.EventNote
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.material.icons.rounded.Widgets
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mibandhub.app.proto.xiaomi.XiaomiAlarm
import com.mibandhub.app.proto.xiaomi.XiaomiReminder
import com.mibandhub.app.proto.xiaomi.XiaomiWidget
import com.mibandhub.app.proto.xiaomi.XiaomiDndState
import com.mibandhub.app.proto.xiaomi.XiaomiWorldClockCatalog
import com.mibandhub.app.service.CalendarSyncManager
import com.mibandhub.app.ui.components.DragReorderList
import com.mibandhub.app.ui.components.FilterChipRow
import com.mibandhub.app.ui.components.NoticeBanner
import com.mibandhub.app.ui.components.SectionCard
import com.mibandhub.app.ui.components.SubPage
import com.mibandhub.app.ui.components.SwitchSettingRow
import com.mibandhub.app.ui.components.rememberConfirm
import com.mibandhub.app.ui.theme.Mint
import com.mibandhub.app.ui.theme.NotifyAmber
import com.mibandhub.app.ui.theme.PulseRed
import com.mibandhub.app.ui.theme.StepBlue
import com.mibandhub.app.util.minuteOfDayToClock
import java.time.LocalDate

/** 8 Pro 设置页里时间选择弹窗的目标（哪一项设置 + 开始/结束）。 */
private data class XiaoTimeEdit(val setting: String, val edge: String)

// ---------------------------------------------------------------------------
// 设备页里的「8 Pro 专属」入口区
// ---------------------------------------------------------------------------

/**
 * 小米手环 8 Pro 的专属功能入口：两列磁贴，一屏能看全每个功能的当前状态。
 *
 * 这些功能只有 8 Pro 走的小米 Vela 协议支持（闹钟/媒体/健康设置/菜单/查找手环），
 * 手环 5 的设备页不会出现这一区。
 */
@Composable
fun XiaomiFeatureGrid(vm: DeviceViewModel, onNavigate: (String) -> Unit) {
    val alarms by vm.xiaoAlarms.collectAsStateWithLifecycle()
    val reminders by vm.xiaoReminders.collectAsStateWithLifecycle()
    val findWatchActive by vm.findWatchActive.collectAsStateWithLifecycle()
    val mediaState by vm.mediaState.collectAsStateWithLifecycle()
    val musicEnabled by vm.xiaoMusicEnabled.collectAsStateWithLifecycle()
    val displayItems by vm.xiaoDisplayItems.collectAsStateWithLifecycle()
    val widgetGroups by vm.xiaoWidgetGroups.collectAsStateWithLifecycle()
    val watchfaces by vm.xiaoWatchfaces.collectAsStateWithLifecycle()
    val storageInfo by vm.xiaoStorageInfo.collectAsStateWithLifecycle()
    val connected by vm.connected.collectAsStateWithLifecycle()

    val nextAlarm = alarms.filter { it.enabled }.minByOrNull { it.hour * 60 + it.minute }
    val nextReminder = reminders.minByOrNull {
        runCatching { LocalDate.of(it.year, it.month, it.day).toEpochDay() * 1440 + it.hour * 60 + it.minute }
            .getOrDefault(Long.MAX_VALUE)
    }

    SectionCard(title = "小米手环 8 Pro 专属", accent = StepBlue) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            XiaomiTile(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Alarm,
                title = "闹钟",
                subtitle = nextAlarm?.let { "${it.timeLabel} ${it.repeatSummary}" }
                    ?: if (alarms.isEmpty()) "未设置" else "全部关闭",
                accent = NotifyAmber,
                onClick = { onNavigate(DeviceRoutes.XIAOMI_ALARM) },
            )
            XiaomiTile(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Vibration,
                title = if (findWatchActive) "停止振动" else "查找手环",
                subtitle = if (findWatchActive) "手环正在振动…" else "让手环振动提醒",
                accent = if (findWatchActive) PulseRed else StepBlue,
                onClick = { vm.toggleFindWatch() },
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            XiaomiTile(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.MusicNote,
                title = "媒体控制",
                subtitle = when {
                    !musicEnabled -> "已关闭"
                    mediaState == null -> "未在播放"
                    else -> mediaState?.title?.takeIf { it.isNotBlank() } ?: "已连接"
                },
                accent = Mint,
                onClick = { onNavigate(DeviceRoutes.XIAOMI_MEDIA) },
            )
            XiaomiTile(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.MonitorHeart,
                title = "8 Pro 设置",
                subtitle = "心率 · 血氧 · 提醒 · 睡眠",
                accent = PulseRed,
                onClick = { onNavigate(DeviceRoutes.XIAOMI_HEALTH) },
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            XiaomiTile(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Tune,
                title = "应用列表",
                subtitle = if (displayItems.isEmpty()) "连接后读取"
                else "${displayItems.count { it.enabled }}/${displayItems.size} 项显示",
                accent = StepBlue,
                onClick = { onNavigate(DeviceRoutes.XIAOMI_MENU) },
            )
            XiaomiTile(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Wallpaper,
                title = "表盘",
                subtitle = watchfaces.firstOrNull { it.active }?.name ?: "管理 / 安装",
                accent = Mint,
                onClick = { onNavigate("watchface") },
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            XiaomiTile(
                modifier = Modifier.weight(1f),
                icon = Icons.AutoMirrored.Rounded.EventNote,
                title = "日程提醒",
                subtitle = when {
                    reminders.isEmpty() -> "未设置"
                    nextReminder == null -> "${reminders.size} 条"
                    else -> "${reminders.size} 条 · 最近 ${nextReminder!!.whenLabel}"
                },
                accent = NotifyAmber,
                onClick = { onNavigate(DeviceRoutes.XIAOMI_REMINDER) },
            )
            XiaomiTile(
                modifier = Modifier.weight(1f),
                icon = Icons.Rounded.Swipe,
                title = "手势与卡片",
                subtitle = widgetGroups.groups.joinToString(" · ") { g ->
                    g.widgets.joinToString("+") { it.label }
                }.ifEmpty { "左右滑 / 下滑卡片" },
                accent = StepBlue,
                onClick = { onNavigate(DeviceRoutes.XIAOMI_WIDGET) },
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            if (connected) "以上均为 8 Pro 专属功能，设置值以手环为准。"
            else "连接手环后可读取和修改这些 8 Pro 专属功能。",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val info = storageInfo
        if (info != null && info.totalBytes > 0) {
            Spacer(Modifier.height(6.dp))
            Text(
                "手环存储：${info.usedBytes / 1024} KB / ${info.totalBytes / 1024} KB（${info.usedBytes * 100 / info.totalBytes}%）",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun XiaomiTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    accent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .height(96.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .clickable(onClick = onClick)
            .padding(14.dp),
    ) {
        Box(
            Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
        Spacer(Modifier.height(2.dp))
        Text(
            subtitle,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------------------------------------------------------------------------
// 闹钟
// ---------------------------------------------------------------------------

@Composable
fun DeviceXiaomiAlarmPage(vm: DeviceViewModel, onBack: () -> Unit) {
    val alarms by vm.xiaoAlarms.collectAsStateWithLifecycle()
    val max by vm.xiaoAlarmMax.collectAsStateWithLifecycle()
    val connected by vm.connected.collectAsStateWithLifecycle()
    val status by vm.settingsStatus.collectAsStateWithLifecycle()

    var editor by remember { mutableStateOf<XiaomiAlarm?>(null) }
    var isNew by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.clearSettingsStatus()
        vm.refreshAlarms()
    }

    SubPage("闹钟", onBack, status = status, statusAccent = NotifyAmber) {
        if (!connected) {
            NoticeBanner(
                title = "手环未连接",
                tone = NotifyAmber,
                detail = "闹钟保存在手环上，连接后才能读取和修改。",
                hint = "回到设备页点「连接手环」后再进来。",
            )
            Spacer(Modifier.height(12.dp))
        }

        SectionCard(title = "手环闹钟", accent = NotifyAmber) {
            if (alarms.isEmpty()) {
                Text(
                    if (connected) "手环上还没有闹钟，点下面的按钮添加一个。"
                    else "连接手环后会读取手环上的闹钟。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                alarms.forEachIndexed { index, alarm ->
                    AlarmRow(
                        alarm = alarm,
                        enabled = connected,
                        onToggle = { vm.setAlarmEnabled(alarm, it) },
                        onClick = {
                            editor = alarm
                            isNew = false
                        },
                    )
                    if (index != alarms.lastIndex) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = {
                    editor = XiaomiAlarm()
                    isNew = true
                },
                enabled = connected && alarms.size < max,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("添加闹钟（${alarms.size}/$max）")
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "闹钟保存在手环上，到点由手环自己振动；这里只是读写手环里的闹钟列表。",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    val editing = editor
    if (editing != null) {
        AlarmEditorDialog(
            initial = editing,
            isNew = isNew,
            onDismiss = { editor = null },
            onSave = { updated ->
                vm.saveAlarm(updated)
                editor = null
            },
            onDelete = if (isNew) {
                null
            } else {
                {
                    vm.deleteAlarm(editing)
                    editor = null
                }
            },
        )
    }
}

@Composable
private fun AlarmRow(
    alarm: XiaomiAlarm,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                alarm.timeLabel,
                style = MaterialTheme.typography.headlineMedium,
                color = if (alarm.enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                },
            )
            Spacer(Modifier.height(2.dp))
            Text(
                buildString {
                    append(alarm.repeatSummary)
                    if (alarm.smart) append(" · 智能唤醒")
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = alarm.enabled,
            onCheckedChange = onToggle,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.surface,
                checkedTrackColor = NotifyAmber,
            ),
        )
    }
}

@Composable
private fun AlarmEditorDialog(
    initial: XiaomiAlarm,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (XiaomiAlarm) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var repeatMode by remember { mutableIntStateOf(initial.repeatMode) }
    var flags by remember {
        mutableIntStateOf(
            if (initial.repeatMode == XiaomiAlarm.REPEAT_WEEKLY && initial.repeatFlags != 0) {
                initial.repeatFlags
            } else {
                XiaomiAlarm.WEEKDAYS
            },
        )
    }
    var smart by remember { mutableStateOf(initial.smart) }
    var enabled by remember { mutableStateOf(initial.enabled) }
    val picker = rememberTimePickerState(
        initialHour = initial.hour,
        initialMinute = initial.minute,
        is24Hour = true,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "新建闹钟" else "编辑闹钟") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TimePicker(state = picker)
                Spacer(Modifier.height(6.dp))

                Text("重复", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                FilterChipRow(
                    options = listOf("仅一次", "每天", "自定义"),
                    selectedIndex = when (repeatMode) {
                        XiaomiAlarm.REPEAT_ONCE -> 0
                        XiaomiAlarm.REPEAT_DAILY -> 1
                        else -> 2
                    },
                    accent = NotifyAmber,
                    onSelect = { index ->
                        repeatMode = when (index) {
                            0 -> XiaomiAlarm.REPEAT_ONCE
                            1 -> XiaomiAlarm.REPEAT_DAILY
                            else -> XiaomiAlarm.REPEAT_WEEKLY
                        }
                    },
                )

                if (repeatMode == XiaomiAlarm.REPEAT_WEEKLY) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        XiaomiAlarm.DAY_LABELS.forEachIndexed { i, label ->
                            val bit = 1 shl i
                            val selected = flags and bit != 0
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(34.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (selected) NotifyAmber.copy(alpha = 0.20f)
                                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                                    )
                                    .clickable { flags = flags xor bit },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) NotifyAmber else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        QuickDayChip("工作日") { flags = XiaomiAlarm.WEEKDAYS }
                        QuickDayChip("周末") { flags = XiaomiAlarm.WEEKENDS }
                        QuickDayChip("全选") { flags = XiaomiAlarm.ALL_DAYS }
                    }
                }

                Spacer(Modifier.height(10.dp))
                SwitchSettingRow(
                    title = "智能唤醒",
                    subtitle = "在闹钟前的一段时间浅睡时提前叫醒",
                    checked = smart,
                    onCheckedChange = { smart = it },
                    accent = NotifyAmber,
                )
                SwitchSettingRow(
                    title = "启用",
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                    accent = NotifyAmber,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val mode = if (repeatMode == XiaomiAlarm.REPEAT_WEEKLY && flags == 0) {
                        XiaomiAlarm.WEEKDAYS
                    } else {
                        repeatMode
                    }
                    val finalFlags = if (mode == XiaomiAlarm.REPEAT_WEEKLY) flags else 0
                    onSave(
                        initial.copy(
                            hour = picker.hour,
                            minute = picker.minute,
                            repeatMode = mode,
                            repeatFlags = finalFlags,
                            enabled = enabled,
                            smart = smart,
                        ),
                    )
                },
            ) {
                Text("保存", color = NotifyAmber)
            }
        },
        dismissButton = {
            Row {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) { Text("删除", color = PulseRed) }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

@Composable
private fun QuickDayChip(label: String, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

// ---------------------------------------------------------------------------
// 日程提醒（Schedule reminders，type=17 subtype=14/15/17/18）
// ---------------------------------------------------------------------------

@Composable
fun DeviceXiaomiReminderPage(vm: DeviceViewModel, onBack: () -> Unit) {
    val reminders by vm.xiaoReminders.collectAsStateWithLifecycle()
    val max by vm.xiaoReminderMax.collectAsStateWithLifecycle()
    val connected by vm.connected.collectAsStateWithLifecycle()
    val status by vm.settingsStatus.collectAsStateWithLifecycle()

    var editor by remember { mutableStateOf<XiaomiReminder?>(null) }
    var isNew by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.clearSettingsStatus()
        vm.refreshReminders()
    }

    SubPage("日程提醒", onBack, status = status, statusAccent = NotifyAmber) {
        if (!connected) {
            NoticeBanner(
                title = "手环未连接",
                tone = NotifyAmber,
                detail = "日程提醒存在手环上，连接后才能读取和修改。",
                hint = "回到设备页点「连接手环」后再进来。",
            )
            Spacer(Modifier.height(12.dp))
        }

        SectionCard(title = "手环日程提醒", accent = NotifyAmber) {
            if (reminders.isEmpty()) {
                Text(
                    if (connected) "手环上还没有日程提醒，点下面的按钮加一条。"
                    else "连接手环后会读取手环上的日程提醒。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                reminders.forEachIndexed { index, reminder ->
                    ReminderRow(
                        reminder = reminder,
                        enabled = connected,
                        onClick = {
                            editor = reminder
                            isNew = false
                        },
                    )
                    if (index != reminders.lastIndex) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = {
                    val today = LocalDate.now()
                    editor = XiaomiReminder(
                        year = today.year,
                        month = today.monthValue,
                        day = today.dayOfMonth,
                        hour = 9,
                        minute = 0,
                    )
                    isNew = true
                },
                enabled = connected && reminders.size < max,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("添加提醒（${reminders.size}/$max）")
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "提醒保存在手环上，到点由手环自己振动；和「日历同步」不同，这里只写手环本地提醒。",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    val editing = editor
    if (editing != null) {
        ReminderEditorDialog(
            initial = editing,
            isNew = isNew,
            onDismiss = { editor = null },
            onSave = { updated ->
                vm.saveReminder(updated)
                editor = null
            },
            onDelete = if (isNew) {
                null
            } else {
                {
                    vm.deleteReminder(editing)
                    editor = null
                }
            },
        )
    }
}

@Composable
private fun ReminderRow(
    reminder: XiaomiReminder,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                reminder.title.ifBlank { "（无标题）" },
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "${reminder.whenLabel} · ${reminder.repeatSummary}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ReminderEditorDialog(
    initial: XiaomiReminder,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (XiaomiReminder) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var title by remember { mutableStateOf(initial.title) }
    var year by remember { mutableStateOf(initial.year.toString()) }
    var month by remember { mutableStateOf(initial.month.toString()) }
    var day by remember { mutableStateOf(initial.day.toString()) }
    var repeatMode by remember { mutableIntStateOf(initial.repeatMode) }
    var flag by remember {
        mutableIntStateOf(
            initial.repeatFlags.takeIf { it != 0 } ?: XiaomiAlarm.MON_BIT,
        )
    }
    val picker = rememberTimePickerState(
        initialHour = initial.hour,
        initialMinute = initial.minute,
        is24Hour = true,
    )

    fun digits(value: String) = value.filter { it.isDigit() }.take(4)

    fun buildReminder(): XiaomiReminder? {
        val y = year.toIntOrNull() ?: return null
        val mo = month.toIntOrNull()?.takeIf { it in 1..12 } ?: return null
        val d = day.toIntOrNull()?.takeIf { it in 1..31 } ?: return null
        val valid = runCatching { LocalDate.of(y, mo, d) }.getOrNull() ?: return null
        val mode = if (repeatMode == XiaomiReminder.REPEAT_WEEKLY && flag == 0) {
            XiaomiAlarm.MON_BIT
        } else {
            repeatMode
        }
        return initial.copy(
            year = valid.year,
            month = valid.monthValue,
            day = valid.dayOfMonth,
            hour = picker.hour,
            minute = picker.minute,
            repeatMode = mode,
            repeatFlags = if (mode == XiaomiReminder.REPEAT_WEEKLY) flag else 0,
            title = title.trim(),
        )
    }

    val parsed = buildReminder()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "新建日程提醒" else "编辑日程提醒") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it.take(24) },
                    label = { Text("标题") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))

                Text("日期", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = year,
                        onValueChange = { year = digits(it) },
                        label = { Text("年") },
                        singleLine = true,
                        modifier = Modifier.weight(1.3f),
                    )
                    OutlinedTextField(
                        value = month,
                        onValueChange = { month = digits(it).take(2) },
                        label = { Text("月") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = day,
                        onValueChange = { day = digits(it).take(2) },
                        label = { Text("日") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (parsed == null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "日期不合法，检查月/日。",
                        style = MaterialTheme.typography.labelMedium,
                        color = PulseRed,
                    )
                }
                Spacer(Modifier.height(10.dp))

                Text("时间", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                TimePicker(state = picker)
                Spacer(Modifier.height(6.dp))

                Text("重复", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                FilterChipRow(
                    options = listOf("仅一次", "每天", "每周", "每月", "每年"),
                    selectedIndex = when (repeatMode) {
                        XiaomiReminder.REPEAT_ONCE -> 0
                        XiaomiReminder.REPEAT_DAILY -> 1
                        XiaomiReminder.REPEAT_WEEKLY -> 2
                        XiaomiReminder.REPEAT_MONTHLY -> 3
                        else -> 4
                    },
                    accent = NotifyAmber,
                    onSelect = { index ->
                        repeatMode = when (index) {
                            0 -> XiaomiReminder.REPEAT_ONCE
                            1 -> XiaomiReminder.REPEAT_DAILY
                            2 -> XiaomiReminder.REPEAT_WEEKLY
                            3 -> XiaomiReminder.REPEAT_MONTHLY
                            else -> XiaomiReminder.REPEAT_YEARLY
                        }
                    },
                )

                if (repeatMode == XiaomiReminder.REPEAT_WEEKLY) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        XiaomiAlarm.DAY_LABELS.forEachIndexed { i, label ->
                            val bit = 1 shl i
                            val selected = flag == bit
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(34.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (selected) NotifyAmber.copy(alpha = 0.20f)
                                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                                    )
                                    .clickable { flag = bit },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) NotifyAmber else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { parsed?.let(onSave) },
                enabled = parsed != null && title.isNotBlank(),
            ) {
                Text("保存", color = if (parsed != null && title.isNotBlank()) NotifyAmber else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        dismissButton = {
            Row {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) { Text("删除", color = PulseRed) }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

// ---------------------------------------------------------------------------
// 8 Pro 手环设置（健康 / 提醒 / 睡眠模式）
// ---------------------------------------------------------------------------

@Composable
fun DeviceXiaomiHealthPage(vm: DeviceViewModel, onBack: () -> Unit) {
    val connected by vm.connected.collectAsStateWithLifecycle()
    val status by vm.settingsStatus.collectAsStateWithLifecycle()

    val hrDisabled by vm.xiaoHrDisabled.collectAsStateWithLifecycle()
    val hrInterval by vm.xiaoHrInterval.collectAsStateWithLifecycle()
    val advancedMonitoring by vm.xiaoAdvancedMonitoring.collectAsStateWithLifecycle()
    val breathingScore by vm.xiaoBreathingScore.collectAsStateWithLifecycle()
    val spo2AllDay by vm.xiaoSpo2AllDay.collectAsStateWithLifecycle()
    val spo2Low by vm.xiaoSpo2Low.collectAsStateWithLifecycle()
    val stressAllDay by vm.xiaoStressAllDay.collectAsStateWithLifecycle()
    val stressRelax by vm.xiaoStressRelax.collectAsStateWithLifecycle()
    val goalNotify by vm.xiaoGoalNotify.collectAsStateWithLifecycle()
    val screenOnNotify by vm.xiaoScreenOnNotify.collectAsStateWithLifecycle()
    val standingEnabled by vm.xiaoStandingEnabled.collectAsStateWithLifecycle()
    val standingStart by vm.xiaoStandingStart.collectAsStateWithLifecycle()
    val standingEnd by vm.xiaoStandingEnd.collectAsStateWithLifecycle()
    val standingDnd by vm.xiaoStandingDnd.collectAsStateWithLifecycle()
    val standingDndStart by vm.xiaoStandingDndStart.collectAsStateWithLifecycle()
    val standingDndEnd by vm.xiaoStandingDndEnd.collectAsStateWithLifecycle()
    val sleepModeEnabled by vm.xiaoSleepModeEnabled.collectAsStateWithLifecycle()
    val sleepModeStart by vm.xiaoSleepModeStart.collectAsStateWithLifecycle()
    val sleepModeEnd by vm.xiaoSleepModeEnd.collectAsStateWithLifecycle()
    val wristMode by vm.xiaoWristMode.collectAsStateWithLifecycle()
    val wristStart by vm.xiaoWristStart.collectAsStateWithLifecycle()
    val wristEnd by vm.xiaoWristEnd.collectAsStateWithLifecycle()
    val wristSensitivity by vm.xiaoWristSensitivity.collectAsStateWithLifecycle()
    val wristSupported by vm.xiaoWristSupported.collectAsStateWithLifecycle()
    val calendarSync by vm.xiaoCalendarSync.collectAsStateWithLifecycle()
    val cannedMessages by vm.xiaoCannedMessages.collectAsStateWithLifecycle()
    val worldClocks by vm.xiaoWorldClocks.collectAsStateWithLifecycle()
    val worldClockSupported by vm.xiaoWorldClockSupported.collectAsStateWithLifecycle()
    var worldClockInput by remember { mutableStateOf("") }
    val dndSupported by vm.xiaoDndSupported.collectAsStateWithLifecycle()
    val dndModeBased by vm.xiaoDndModeBased.collectAsStateWithLifecycle()
    val dndMode by vm.xiaoDndMode.collectAsStateWithLifecycle()
    val dndStart by vm.xiaoDndStart.collectAsStateWithLifecycle()
    val dndEnd by vm.xiaoDndEnd.collectAsStateWithLifecycle()

    val context = LocalContext.current
    var calendarGranted by remember { mutableStateOf(CalendarSyncManager.hasPermission(context)) }
    val calendarPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        calendarGranted = granted
        if (granted) vm.syncXiaoCalendarNow()
    }
    var cannedDraft by remember { mutableStateOf("") }
    LaunchedEffect(cannedMessages) {
        if (cannedMessages.isNotEmpty()) cannedDraft = cannedMessages.joinToString("\n")
    }
    var smsGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val smsPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> smsGranted = granted }
    var editingTime by remember { mutableStateOf<XiaoTimeEdit?>(null) }

    LaunchedEffect(Unit) { vm.clearSettingsStatus() }

    SubPage("8 Pro 设置", onBack, status = status, statusAccent = Mint) {
        if (!connected) {
            NoticeBanner(
                title = "手环未连接",
                tone = NotifyAmber,
                detail = "这些设置连接时从手环读取真实值；断开时只能查看，不能修改。",
                hint = "回到设备页点「连接手环」后再进来。",
            )
            Spacer(Modifier.height(12.dp))
        }

        // ---- 抬腕亮屏（OronBox wear_system.proto: WristScreen）----
        // 8 Pro 固件 1.6.113 不响应 GET 24，只有手环回真实值才显示，避免假开关。
        if (wristSupported) {
            SectionCard(title = "抬腕亮屏", accent = StepBlue) {
                val wristModes = listOf(0, 1, 2, 3)
                Text("亮屏时机", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                FilterChipRow(
                    options = listOf("全天开", "定时", "全天关", "智能"),
                    selectedIndex = wristModes.indexOf(wristMode).coerceAtLeast(0),
                    accent = StepBlue,
                    onSelect = { if (connected) vm.setXiaoWristMode(wristModes[it]) },
                )
                if (wristMode == 1) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        XiaoTimeChip("开始 ${minuteOfDayToClock(wristStart)}", Modifier.weight(1f)) {
                            editingTime = XiaoTimeEdit("wrist", "start")
                        }
                        XiaoTimeChip("结束 ${minuteOfDayToClock(wristEnd)}", Modifier.weight(1f)) {
                            editingTime = XiaoTimeEdit("wrist", "end")
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("灵敏度", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                FilterChipRow(
                    options = listOf("关闭", "标准", "高"),
                    selectedIndex = wristSensitivity.coerceIn(0, 2),
                    accent = StepBlue,
                    onSelect = { if (connected) vm.setXiaoWristSensitivity(it) },
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "「全天关」+「关闭」灵敏度最省电；定时模式只在设定时段内抬腕亮屏。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(12.dp))
        }

        // ---- 心率 ----
        SectionCard(title = "心率监测", accent = PulseRed) {
            SwitchSettingRow(
                title = "自动心率检测",
                subtitle = "关闭后手环不再全天定时测心率（最省电）",
                checked = !hrDisabled,
                enabled = connected,
                onCheckedChange = { vm.setXiaoHrDisabled(!it) },
                accent = PulseRed,
            )
            if (!hrDisabled) {
                Spacer(Modifier.height(8.dp))
                Text("检测频率", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                val values = listOf(0, 1, 10, 30)
                FilterChipRow(
                    options = listOf("智能", "1 分钟", "10 分钟", "30 分钟"),
                    selectedIndex = values.indexOf(hrInterval).coerceAtLeast(0),
                    accent = PulseRed,
                    onSelect = { if (connected) vm.setXiaoHrInterval(values[it]) },
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "智能档由手环按活动和心率自动调整频率；档位越小越费电。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(
                Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            SwitchSettingRow(
                title = "高精度睡眠监测",
                subtitle = "睡眠时用心率辅助判断睡眠分期（官方称明显缩短续航）",
                checked = advancedMonitoring,
                enabled = connected,
                onCheckedChange = { vm.setXiaoAdvancedMonitoring(it) },
                accent = PulseRed,
            )
            SwitchSettingRow(
                title = "睡眠呼吸质量监测",
                subtitle = "睡眠时持续监测呼吸质量（官方称大幅缩短续航）",
                checked = breathingScore,
                enabled = connected,
                onCheckedChange = { vm.setXiaoBreathingScore(it) },
                accent = PulseRed,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "这两项与自动心率检测共用一条配置下发，单独关闭其中一项不会改动其他设置。",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(12.dp))

        // ---- 血氧 / 压力 ----
        SectionCard(title = "血氧与压力", accent = StepBlue) {
            SwitchSettingRow(
                title = "血氧全天监测",
                subtitle = "全天定时测量血氧饱和度（耗电略增）",
                checked = spo2AllDay,
                enabled = connected,
                onCheckedChange = { vm.setXiaoSpo2AllDay(it) },
                accent = StepBlue,
            )
            if (spo2AllDay) {
                Spacer(Modifier.height(6.dp))
                Text("低血氧提醒", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                val thresholds = listOf(0, 90, 85, 80)
                FilterChipRow(
                    options = listOf("关闭", "低于 90%", "低于 85%", "低于 80%"),
                    selectedIndex = thresholds.indexOf(spo2Low).coerceAtLeast(0),
                    accent = StepBlue,
                    onSelect = { if (connected) vm.setXiaoSpo2Low(thresholds[it]) },
                )
            }
            HorizontalDivider(
                Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            SwitchSettingRow(
                title = "压力全天监测",
                subtitle = "全天记录压力值",
                checked = stressAllDay,
                enabled = connected,
                onCheckedChange = { vm.setXiaoStressAllDay(it) },
                accent = StepBlue,
            )
            SwitchSettingRow(
                title = "放松提醒",
                subtitle = "压力持续偏高时提醒做呼吸放松",
                checked = stressRelax,
                enabled = connected && stressAllDay,
                onCheckedChange = { vm.setXiaoStressRelax(it) },
                accent = StepBlue,
            )
        }

        Spacer(Modifier.height(12.dp))

        // ---- 提醒与通知 ----
        SectionCard(title = "提醒与通知", accent = Mint) {
            SwitchSettingRow(
                title = "每日目标达标通知",
                subtitle = "达到步数 / 卡路里目标时手环提醒",
                checked = goalNotify,
                enabled = connected,
                onCheckedChange = { vm.setXiaoGoalNotify(it) },
                accent = Mint,
            )
            HorizontalDivider(
                Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            SwitchSettingRow(
                title = "通知亮屏",
                subtitle = "收到通知时点亮手环屏幕",
                checked = screenOnNotify,
                enabled = connected,
                onCheckedChange = { vm.setXiaoScreenOnNotify(it) },
                accent = Mint,
            )
            HorizontalDivider(
                Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            SwitchSettingRow(
                title = "久坐提醒",
                subtitle = "久坐一段时间后提醒起身活动",
                checked = standingEnabled,
                enabled = connected,
                onCheckedChange = { vm.setXiaoStandingEnabled(it) },
                accent = Mint,
            )
            if (standingEnabled) {
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    XiaoTimeChip(
                        "开始 ${minuteOfDayToClock(standingStart)}",
                        Modifier.weight(1f),
                    ) { editingTime = XiaoTimeEdit("standing", "start") }
                    XiaoTimeChip(
                        "结束 ${minuteOfDayToClock(standingEnd)}",
                        Modifier.weight(1f),
                    ) { editingTime = XiaoTimeEdit("standing", "end") }
                }
                Spacer(Modifier.height(6.dp))
                SwitchSettingRow(
                    title = "午休免打扰",
                    subtitle = "免打扰时段内不提醒",
                    checked = standingDnd,
                    enabled = connected,
                    onCheckedChange = { vm.setXiaoStandingDnd(it) },
                    accent = Mint,
                )
                if (standingDnd) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        XiaoTimeChip(
                            "免打扰 ${minuteOfDayToClock(standingDndStart)}",
                            Modifier.weight(1f),
                        ) { editingTime = XiaoTimeEdit("standingDnd", "start") }
                        XiaoTimeChip(
                            "结束 ${minuteOfDayToClock(standingDndEnd)}",
                            Modifier.weight(1f),
                        ) { editingTime = XiaoTimeEdit("standingDnd", "end") }
                    }
                }
            }
            HorizontalDivider(
                Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            SwitchSettingRow(
                title = "睡眠模式",
                subtitle = "到点自动进入睡眠模式（抬腕不亮屏等）",
                checked = sleepModeEnabled,
                enabled = connected,
                onCheckedChange = { vm.setXiaoSleepModeEnabled(it) },
                accent = Mint,
            )
            if (sleepModeEnabled) {
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    XiaoTimeChip(
                        "开始 ${minuteOfDayToClock(sleepModeStart)}",
                        Modifier.weight(1f),
                    ) { editingTime = XiaoTimeEdit("sleep", "start") }
                    XiaoTimeChip(
                        "结束 ${minuteOfDayToClock(sleepModeEnd)}",
                        Modifier.weight(1f),
                    ) { editingTime = XiaoTimeEdit("sleep", "end") }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // ---- 免打扰（System quiet/dnd：22 GET / 23 SET，新固件 NightMode / 旧固件 DoNotDisturb）----
        if (dndSupported) {
            SectionCard(title = "免打扰", accent = StepBlue) {
                if (dndModeBased) {
                    val modes = listOf(
                        XiaomiDndState.MODE_OFF,
                        XiaomiDndState.MODE_SUNSET,
                        XiaomiDndState.MODE_TIMED,
                    )
                    FilterChipRow(
                        options = listOf("关闭", "日落自动", "定时"),
                        selectedIndex = modes.indexOf(dndMode).coerceAtLeast(0),
                        accent = StepBlue,
                        onSelect = { if (connected) vm.setXiaoDndMode(modes[it]) },
                    )
                    if (dndMode == XiaomiDndState.MODE_TIMED) {
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            XiaoTimeChip(
                                "开始 ${minuteOfDayToClock(dndStart)}",
                                Modifier.weight(1f),
                            ) { editingTime = XiaoTimeEdit("dnd", "start") }
                            XiaoTimeChip(
                                "结束 ${minuteOfDayToClock(dndEnd)}",
                                Modifier.weight(1f),
                            ) { editingTime = XiaoTimeEdit("dnd", "end") }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "手环勿扰模式（type=2 subtype=22/23）。「日落自动」按手环所在地日落时间进入；" +
                            "「定时」只在上面时段内生效。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    SwitchSettingRow(
                        title = "免打扰",
                        subtitle = "手环当前固件只回报开/关（DoNotDisturb）",
                        checked = dndMode != XiaomiDndState.MODE_OFF,
                        enabled = connected,
                        onCheckedChange = { vm.setXiaoDndEnabled(it) },
                        accent = StepBlue,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        // ---- 日历同步（type=12 subtype=1，滴答清单等同步到系统日历后进手环）----
        SectionCard(title = "日程与日历", accent = StepBlue) {
            SwitchSettingRow(
                title = "同步系统日历到手环",
                subtitle = "未来 30 天日程，最多 50 条",
                checked = calendarSync,
                enabled = connected,
                onCheckedChange = { vm.setXiaoCalendarSync(it) },
                accent = StepBlue,
            )
            if (!calendarGranted) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "还没拿到日历读取权限。滴答清单开启「同步到系统日历」后，待办提醒也会一起进手环。",
                    style = MaterialTheme.typography.labelMedium,
                    color = NotifyAmber,
                )
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { calendarPermission.launch(Manifest.permission.READ_CALENDAR) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("授予日历读取权限")
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { vm.syncXiaoCalendarNow() },
                enabled = connected && calendarGranted,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("立即同步日历")
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "在滴答清单「设置 → 日历同步」里打开系统日历同步，带时间的任务就会随日历下发到手环；" +
                    "不带时间的待办仍走通知转发。",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(12.dp))

        // ---- 世界时钟（type=17 subtype=10/11，城市代码整表下发）----
        SectionCard(title = "世界时钟", accent = StepBlue) {
            if (!worldClockSupported) {
                Text(
                    "手环还没有返回世界时钟数据。当前固件可能不支持，或连接后还没同步到；可点下面重新读取。",
                    style = MaterialTheme.typography.labelMedium,
                    color = NotifyAmber,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { vm.refreshXiaoWorldClocks() },
                    enabled = connected,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("重新读取世界时钟")
                }
            } else {
                if (worldClocks.isEmpty()) {
                    Text(
                        "手环上没有世界时钟，添加一个城市代码即可。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    worldClocks.forEachIndexed { index, code ->
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                XiaomiWorldClockCatalog.label(code),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { vm.removeXiaoWorldClock(code) },
                                enabled = connected,
                            ) {
                                Text("删除")
                            }
                        }
                        if (index != worldClocks.lastIndex) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                val knownToAdd = XiaomiWorldClockCatalog.knownCities.filter { (code, _) ->
                    worldClocks.none { it.equals(code, ignoreCase = true) }
                }
                if (knownToAdd.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        knownToAdd.forEach { (code, city) ->
                            OutlinedButton(
                                onClick = { vm.addXiaoWorldClock(code) },
                                enabled = connected,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("添加 $city")
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = worldClockInput,
                        onValueChange = { worldClockInput = it.uppercase().take(16) },
                        label = { Text("城市代码，如 C173") },
                        singleLine = true,
                        enabled = connected,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = {
                            vm.addXiaoWorldClock(worldClockInput)
                            worldClockInput = ""
                        },
                        enabled = connected && worldClockInput.isNotBlank(),
                    ) {
                        Text("添加")
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "手环只认小米的城市代码（如 C173 里斯本、C151 悉尼），不认 IANA 时区名。" +
                        "添加后手环会用 worldClockStatus 校验，不支持的代码不会保留。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // ---- 快捷回复（type=7 subtype=9/12）----
        SectionCard(title = "快捷回复短语", accent = Mint) {
            Text(
                "来电/通知快捷回复里显示的短语，每行一条；条数上限以手环回读为准。",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = cannedDraft,
                onValueChange = { cannedDraft = it },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                maxLines = 6,
                enabled = connected,
                label = { Text("例如：稍后回复、正在开会、马上到") },
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { vm.setXiaoCannedMessages(cannedDraft) },
                enabled = connected,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("保存并下发")
            }
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            Spacer(Modifier.height(8.dp))
            if (smsGranted) {
                Text(
                    "来电快捷回复已就绪：手环上选短语后会发短信并拒接当前来电。",
                    style = MaterialTheme.typography.labelMedium,
                    color = Mint,
                )
            } else {
                Text(
                    "来电快捷回复需要短信权限：手环选短语后，手机给来电号码发短信并拒接。",
                    style = MaterialTheme.typography.labelMedium,
                    color = NotifyAmber,
                )
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { smsPermission.launch(Manifest.permission.SEND_SMS) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("授予短信权限")
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Text(
            "这些设置连接时从手环读取真实状态，改了立即下发；在官方 App 或手环上改的值下次连接会同步过来。",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    // ---- 时间选择弹窗 ----
    val edit = editingTime
    if (edit != null) {
        val initialMinute = when (edit.setting) {
            "standing" -> if (edit.edge == "start") standingStart else standingEnd
            "standingDnd" -> if (edit.edge == "start") standingDndStart else standingDndEnd
            "wrist" -> if (edit.edge == "start") wristStart else wristEnd
            "dnd" -> if (edit.edge == "start") dndStart else dndEnd
            else -> if (edit.edge == "start") sleepModeStart else sleepModeEnd
        }
        val picker = rememberTimePickerState(
            initialHour = initialMinute / 60,
            initialMinute = initialMinute % 60,
            is24Hour = true,
        )
        AlertDialog(
            onDismissRequest = { editingTime = null },
            title = {
                Text(
                    when (edit.setting) {
                        "standing" -> "久坐提醒"
                        "standingDnd" -> "久坐免打扰"
                        "wrist" -> "抬腕亮屏"
                        "dnd" -> "免打扰"
                        else -> "睡眠模式"
                    } + if (edit.edge == "start") "开始时间" else "结束时间",
                )
            },
            text = { TimePicker(state = picker) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val next = picker.hour * 60 + picker.minute
                        when (edit.setting) {
                            "standing" -> vm.setXiaoStandingTimes(
                                if (edit.edge == "start") next else standingStart,
                                if (edit.edge == "start") standingEnd else next,
                            )
                            "standingDnd" -> vm.setXiaoStandingDndTimes(
                                if (edit.edge == "start") next else standingDndStart,
                                if (edit.edge == "start") standingDndEnd else next,
                            )
                            "wrist" -> vm.setXiaoWristTimes(
                                if (edit.edge == "start") next else wristStart,
                                if (edit.edge == "start") wristEnd else next,
                            )
                            "dnd" -> vm.setXiaoDndTimes(
                                if (edit.edge == "start") next else dndStart,
                                if (edit.edge == "start") dndEnd else next,
                            )
                            else -> vm.setXiaoSleepModeTimes(
                                if (edit.edge == "start") next else sleepModeStart,
                                if (edit.edge == "start") sleepModeEnd else next,
                            )
                        }
                        editingTime = null
                    },
                ) {
                    Text("确定")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingTime = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun XiaoTimeChip(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = Mint,
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Mint.copy(alpha = 0.10f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    )
}

// ---------------------------------------------------------------------------
// 媒体控制
// ---------------------------------------------------------------------------

@Composable
fun DeviceXiaomiMediaPage(vm: DeviceViewModel, onBack: () -> Unit) {
    val enabled by vm.xiaoMusicEnabled.collectAsStateWithLifecycle()
    val mediaState by vm.mediaState.collectAsStateWithLifecycle()
    val connected by vm.connected.collectAsStateWithLifecycle()
    val status by vm.settingsStatus.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { vm.clearSettingsStatus() }

    SubPage("媒体控制", onBack, status = status, statusAccent = Mint) {
        if (!connected) {
            NoticeBanner(
                title = "手环未连接",
                tone = NotifyAmber,
                detail = "媒体控制需要手环在线才能同步播放状态。",
                hint = "回到设备页点「连接手环」后再进来。",
            )
            Spacer(Modifier.height(12.dp))
        }

        SectionCard(title = "手环控制手机媒体", accent = Mint) {
            SwitchSettingRow(
                title = "媒体控制",
                subtitle = "手环的「媒体控制」页会显示当前歌曲，并可播放/暂停/切歌/调音量",
                checked = enabled,
                enabled = connected,
                onCheckedChange = { vm.setXiaoMusicEnabled(it) },
                accent = Mint,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "复用「通知使用权」读取系统媒体会话，不需要额外授权；没在播放音乐时手环上显示「未在播放」。",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(12.dp))

        SectionCard(title = "当前播放", accent = Mint) {
            val state = mediaState
            when {
                !enabled -> Text(
                    "媒体控制已关闭。打开上面的开关后，这里会显示手机正在播放的媒体。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                state == null -> {
                    Text(
                        "手机上没有正在播放的媒体。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "打开任意音乐 App 播放后，手环媒体控制页会自动同步曲名、歌手和进度。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                else -> {
                    Text(
                        state.title.ifBlank { "未知曲目" },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state.artist.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            state.artist,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    val fraction = if (state.durationSec > 0) {
                        (state.positionSec.toFloat() / state.durationSec).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(fraction)
                                .height(4.dp)
                                .background(Mint),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(Modifier.fillMaxWidth()) {
                        Text(
                            mmss(state.positionSec),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            mmss(state.durationSec),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { vm.mediaControl("prev") }) {
                            Icon(Icons.Rounded.SkipPrevious, contentDescription = "上一首")
                        }
                        IconButton(onClick = { vm.mediaControl("toggle") }) {
                            Icon(
                                if (state.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (state.playing) "暂停" else "播放",
                                tint = Mint,
                                modifier = Modifier.size(30.dp),
                            )
                        }
                        IconButton(onClick = { vm.mediaControl("next") }) {
                            Icon(Icons.Rounded.SkipNext, contentDescription = "下一首")
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${if (state.playing) "播放中" else "已暂停"} · 音量 ${state.volume}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun mmss(seconds: Int): String {
    val s = seconds.coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}

// ---------------------------------------------------------------------------
// 手环菜单（DisplayItems）
// ---------------------------------------------------------------------------

@Composable
fun DeviceXiaomiMenuPage(vm: DeviceViewModel, onBack: () -> Unit) {
    val items by vm.xiaoDisplayItems.collectAsStateWithLifecycle()
    // 拖动过程只改本地草稿，松手后一次性下发，避免每跨一格就发一条整包 SET
    var draftItems by remember { mutableStateOf(items) }
    LaunchedEffect(items) { draftItems = items }
    val connected by vm.connected.collectAsStateWithLifecycle()
    val status by vm.settingsStatus.collectAsStateWithLifecycle()
    val appLayout by vm.xiaoAppLayout.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { vm.clearSettingsStatus() }

    SubPage("应用列表", onBack, status = status, statusAccent = StepBlue) {
        if (!connected) {
            NoticeBanner(
                title = "手环未连接",
                tone = NotifyAmber,
                detail = "应用列表在手环上，连接后才能读取和修改。",
                hint = "回到设备页点「连接手环」后再进来。",
            )
            Spacer(Modifier.height(12.dp))
        }

        SectionCard(title = "应用布局", accent = StepBlue) {
            val layouts = listOf(1, 2, 4)
            FilterChipRow(
                options = listOf("列表", "宫格", "图文宫格"),
                selectedIndex = layouts.indexOf(appLayout).coerceAtLeast(0),
                accent = StepBlue,
                onSelect = { if (connected) vm.setXiaoAppLayout(layouts[it]) },
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "调整手环启动器里应用的排列方式，连接时从手环读取当前布局。",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(12.dp))

        SectionCard(title = "应用列表", accent = StepBlue) {
            if (items.isEmpty()) {
                Text(
                    if (connected) "手环还没有上报应用列表，稍等几秒或重新进入本页。"
                    else "连接手环后会读取手环的应用列表。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    "长按拖动排序；关掉的应用不在手环上显示。顺序和开关整套下发给手环。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                DragReorderList(
                    items = draftItems,
                    onMove = { from, to ->
                        if (connected) {
                            val next = draftItems.toMutableList()
                            if (from in next.indices && to in next.indices) {
                                next.add(to, next.removeAt(from))
                                draftItems = next
                            }
                        }
                    },
                    onDragFinished = {
                        if (connected && draftItems != items) vm.commitXiaoDisplayItems(draftItems)
                    },
                ) { item ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .padding(horizontal = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.DragHandle,
                            contentDescription = "拖动排序",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                item.name.ifBlank { item.code },
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (item.isSettings) {
                                Text(
                                    "设置入口（固定保留）",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = item.enabled || item.isSettings,
                            onCheckedChange = { if (connected) vm.toggleXiaoDisplayItem(item) },
                            enabled = connected && !item.isSettings,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = MaterialTheme.colorScheme.surface,
                                checkedTrackColor = StepBlue,
                            ),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        QuickAppInstallCard(vm = vm, connected = connected, busy = vm.appInstallBusy)

        Spacer(Modifier.height(10.dp))
        Text(
            "应用列表来自手环当前固件（不同固件可能略有不同）；「更多」分组里的项保持原来的分组。",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 快应用安装进行中（准备/上传/安装中三个阶段都算忙）。 */
private val DeviceViewModel.appInstallBusy: Boolean
    get() = xiaoAppInstall.value.phase in
        setOf(
            com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase.PREPARING,
            com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase.UPLOADING,
            com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase.APPLYING,
        )

/** 安装快应用（.rpk）卡片：选文件 → 校验解析 → 上传到手环。 */
@Composable
private fun QuickAppInstallCard(vm: DeviceViewModel, connected: Boolean, busy: Boolean) {
    val picked by vm.pickedApp.collectAsStateWithLifecycle()
    val fileError by vm.appFileError.collectAsStateWithLifecycle()
    val installState by vm.xiaoAppInstall.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = { uri -> uri?.let(vm::pickXiaoAppFile) },
    )

    SectionCard(title = "安装快应用", accent = Mint) {
        Text(
            "选择一个 Vela 快应用包（.rpk，zip 容器）。安装前会从包内 manifest.json 读出包名与" +
                "版本，包体原样上传，手环验签通过后自动安装。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = {
                vm.clearPickedApp()
                picker.launch(arrayOf("*/*"))
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Rounded.Widgets, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (picked == null) "选择快应用文件（.rpk）" else "换一个文件")
        }

        val error = fileError
        if (error != null) {
            Spacer(Modifier.height(10.dp))
            NoticeBanner(
                title = "这个文件不是可用的快应用包",
                tone = PulseRed,
                detail = error,
                hint = "快应用是 .rpk（zip 容器，内含 manifest.json）；表盘是 5A A5 开头的 .bin，两者不通用。",
            )
        }

        val file = picked
        if (file != null) {
            Spacer(Modifier.height(12.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                    .padding(12.dp),
            ) {
                Text(
                    file.appName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "${file.packageName} · v${file.versionName} (${file.versionCode}) · " +
                        formatQuickAppSize(file.sizeBytes),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { vm.installPickedXiaoApp() },
                enabled = connected && !busy,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Mint,
                    contentColor = MaterialTheme.colorScheme.background,
                ),
            ) {
                Text(if (busy) "正在安装…" else "安装到手环")
            }
        }

        // ---- 安装进度 / 结果 ----
        if (installState.phase != com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase.IDLE) {
            Spacer(Modifier.height(12.dp))
            when (installState.phase) {
                com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase.PREPARING,
                com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase.UPLOADING,
                com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase.APPLYING,
                -> {
                    Text(
                        installState.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    val fraction = (installState.percent / 100f).coerceIn(0f, 1f)
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(fraction)
                                .height(6.dp)
                                .background(Mint),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "${installState.percent}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = Mint,
                    )
                }

                com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase.DONE -> {
                    NoticeBanner(
                        title = "快应用安装完成",
                        tone = Mint,
                        detail = installState.message.ifBlank { "新快应用已安装到手环" },
                    )
                }

                com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase.FAILED -> {
                    NoticeBanner(
                        title = "快应用安装失败",
                        tone = PulseRed,
                        detail = installState.message.ifBlank { "未知原因" },
                        hint = "手环上不会有残留，检查文件后可重试；8 Pro 上限 20 个快应用。",
                    )
                }

                com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase.IDLE -> Unit
            }
        }
    }
}

private fun formatQuickAppSize(bytes: Int): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024f / 1024f)
    bytes >= 1024 -> "%.1f KB".format(bytes / 1024f)
    else -> "$bytes B"
}

// ---------------------------------------------------------------------------
// 表盘小组件（WidgetGroup / WidgetV2）
// ---------------------------------------------------------------------------

/** 手势总览里的一行：方向 + 对应功能 + 是否能在 App 里改。 */
@Composable
private fun GestureInfoRow(
    direction: String,
    title: String,
    detail: String,
    configurable: Boolean,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    direction,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (configurable) StepBlue else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(
                            (if (configurable) StepBlue else MaterialTheme.colorScheme.outline)
                                .copy(alpha = 0.14f),
                        )
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(title, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(3.dp))
            Text(
                detail,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) { Text(actionLabel, color = StepBlue) }
        }
    }
}

/** 小组件样式名（WidgetStyle：1/2/4 = 1×1、1×2、2×2，8/9/10 = 方形/长条/圆形）。 */
private fun widgetStyleLabel(style: Int): String = when (style) {
    1 -> "1×1"
    2 -> "1×2"
    3 -> "2×1"
    4 -> "2×2"
    5 -> "2×1 图文"
    8 -> "方形"
    9 -> "长条"
    10 -> "圆形"
    else -> "样式 $style"
}

/** 小组件副标题：样式 + 变体编号，方便区分支持列表里同名的多个变体。 */
private fun widgetSubtitle(w: XiaomiWidget): String = "${widgetStyleLabel(w.style)} · 变体 ${w.subType}"

/**
 * 8 Pro 的表盘小组件（卡片）：表盘左右滑 / 下滑看到的那几张卡片，每张卡片里是固定几个格子。
 *
 * 协议（Mi Fitness 3.62.0 `wear_system.proto`，OronBox 同源；固件 1.6.113 实测）：
 *   GET_WIDGET_GROUP_LIST=51 → System.widget_group_list(28) = WidgetGroup.List
 *   SET_WIDGET_GROUP_LIST=52 ← 只带改动的那一组、full=false、不带 config
 *   GET_SUPPORT_WIDGET_LIST=53 → System.widget_v2_list(29) = WidgetV2.List
 *
 * 卡片模板的格子数固定（手环校验「widget 数 == 模板格子数」，删格子会回 SET_FAILED），
 * 所以这里只做「换格子里的功能」：换成同尺寸（同 style）的另一个小组件。
 * 「运动」类小组件（function=16，sport_type=1 就是户外跑步）误触会直接进运动界面，
 * 不想要就换掉。
 */
@Composable
fun DeviceXiaomiWidgetPage(
    vm: DeviceViewModel,
    onBack: () -> Unit,
    onOpenAppList: () -> Unit = {},
) {
    val groupList by vm.xiaoWidgetGroups.collectAsStateWithLifecycle()
    val support by vm.xiaoSupportWidgets.collectAsStateWithLifecycle()
    val supported by vm.xiaoWidgetSupported.collectAsStateWithLifecycle()
    val connected by vm.connected.collectAsStateWithLifecycle()
    val status by vm.settingsStatus.collectAsStateWithLifecycle()
    val displayItems by vm.xiaoDisplayItems.collectAsStateWithLifecycle()

    // 正在换哪个格子：(组下标, 格子下标, 当前小组件)
    var editing by remember { mutableStateOf<Triple<Int, Int, XiaomiWidget>?>(null) }

    LaunchedEffect(Unit) { vm.clearSettingsStatus() }

    SubPage("手势与卡片", onBack, status = status, statusAccent = StepBlue) {
        // ---- 滑动手势总览：哪些方向能在 App 里调、哪些由手环固件决定 ----
        SectionCard(title = "滑动手势", accent = StepBlue) {
            GestureInfoRow(
                direction = "左右滑 / 下滑",
                title = "卡片",
                detail = "下面列出的卡片就是左右滑/下滑翻到的页面，格子里可以换功能。",
                configurable = true,
            )
            HorizontalDivider(
                Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            GestureInfoRow(
                direction = "上滑",
                title = "应用列表",
                detail = if (displayItems.isEmpty()) "连接后读取手环上的应用列表。"
                else "当前显示 ${displayItems.count { it.enabled }}/${displayItems.size} 项，可排序 / 启用停用。",
                configurable = true,
                actionLabel = "去调整",
                onAction = onOpenAppList,
            )
            HorizontalDivider(
                Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            GestureInfoRow(
                direction = "表盘长按",
                title = "切换表盘",
                detail = "在「表盘」页切换当前表盘、安装新表盘或删除自定义表盘。",
                configurable = false,
            )
            HorizontalDivider(
                Modifier.padding(vertical = 8.dp),
                color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f),
            )
            GestureInfoRow(
                direction = "下拉",
                title = "控制中心",
                detail = "快捷开关由手环固件管理，小米 Vela 协议没有开放给第三方改。",
                configurable = false,
            )
        }
        Spacer(Modifier.height(12.dp))
        if (!connected) {
            NoticeBanner(
                title = "手环未连接",
                tone = NotifyAmber,
                detail = "小组件保存在手环上，连接后才能读取和修改。",
                hint = "回到设备页点「连接手环」后再进来。",
            )
            Spacer(Modifier.height(12.dp))
        } else if (!supported) {
            NoticeBanner(
                title = "手环还没上报小组件",
                tone = NotifyAmber,
                detail = "连接后等几秒，或退出重进本页。",
                hint = "连接手环后这里会显示手环当前回读的卡片与小组件。",
            )
            Spacer(Modifier.height(12.dp))
        }

        groupList.groups.forEachIndexed { groupIndex, group ->
            SectionCard(
                title = "第 ${group.sequency.coerceAtLeast(groupIndex + 1)} 张卡片 · 左右滑 / 下滑",
                accent = StepBlue,
            ) {
                Text(
                    "表盘左右滑或下滑翻到这一张卡片时看到的格子（模板 ${group.style}）。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                group.widgets.forEachIndexed { wi, w ->
                    if (wi > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(w.label, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                widgetSubtitle(w),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(
                            onClick = { editing = Triple(groupIndex, wi, w) },
                            enabled = connected && support.isNotEmpty(),
                        ) {
                            Text("更换", color = if (connected && support.isNotEmpty()) StepBlue else MaterialTheme.colorScheme.outline)
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        Text(
            "卡片和格子由手环模板决定，格子数不能增减（手环会校验并拒绝）；每个格子里的功能可以换成同尺寸的其他小组件。" +
                "「运动」类小组件（如户外跑步）误触会直接进运动界面，不想要就点「更换」换掉。",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    editing?.let { (groupIndex, widgetIndex, current) ->
        // 只列同一种样式（同尺寸格子）的小组件；同名多版本只留一个
        val options = remember(support, current) {
            support.filter { it.style == current.style }
                .distinctBy { it.function to it.label }
                .filter { it.key != current.key }
        }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("更换「${current.label}」") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (options.isEmpty()) {
                        Text(
                            "手环没有上报同一尺寸的其他小组件。",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    options.forEach { w ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    vm.replaceXiaoWidget(groupIndex, widgetIndex, w)
                                    editing = null
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(w.label, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    widgetSubtitle(w),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { editing = null }) { Text("取消") } },
        )
    }
}
