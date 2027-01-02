package com.mibandhub.app.ui.device

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mibandhub.app.ble.ConnectionState
import com.mibandhub.app.data.DeviceKind
import com.mibandhub.app.data.Pairing
import com.mibandhub.app.ui.components.KeyValueRow
import com.mibandhub.app.ui.components.NavRow
import com.mibandhub.app.ui.components.NoticeBanner
import com.mibandhub.app.ui.components.SectionCard
import com.mibandhub.app.ui.components.StatusDot
import com.mibandhub.app.ui.theme.Mint
import com.mibandhub.app.ui.theme.NotifyAmber
import com.mibandhub.app.ui.theme.PulseRed
import com.mibandhub.app.ui.theme.StepBlue

/**
 * 设备 tab 的子页面路由。目录页和 AppRoot 认同一份字符串。
 */
object DeviceRoutes {
    const val CONNECT = "device-connect"
    const val BATTERY = "device-battery"
    const val SYNC = "device-sync"
    const val BAND = "device-band"
    const val MENU = "device-menu"
    const val SHORTCUT = "device-shortcuts"
    const val REMIND = "device-remind"
    const val WIDGET = "device-widget"
    const val PAIR = "device-pair"

    // ---- 数据中转（页面本体在 relay/ui，入口收在设备页目录里）----
    const val RELAY = "device-relay"
    const val RELAY_ADVANCED = "device-relay-advanced"

    // ---- 小米手环 8 Pro 专属 ----
    const val XIAOMI_ALARM = "device-xiao-alarm"
    const val XIAOMI_REMINDER = "device-xiao-reminder"
    const val XIAOMI_HEALTH = "device-xiao-health"
    const val XIAOMI_MEDIA = "device-xiao-media"
    const val XIAOMI_MENU = "device-xiao-menu"
    const val XIAOMI_WIDGET = "device-xiao-widget"

    /** 配对表单页（填 MAC / AuthKey 的那一页）。 */
    const val PAIRING_FORM = "pairing"
}

/**
 * 设备页的目录页。
 *
 * 一屏只剩下「这台手环现在什么状态 + 能点进哪一页」：手环设置、菜单顺序、
 * 快捷方式、手机提醒这些原本铺在同一页的内容，现在都要多点一下才进得去。
 * 改开关、删条目这类动作全部挪进了子页面，目录上滑一下不会再误触。
 */
@Composable
fun DeviceScreen(vm: DeviceViewModel, onNavigate: (String) -> Unit) {
    val mac by vm.mac.collectAsStateWithLifecycle()
    val name by vm.name.collectAsStateWithLifecycle()
    val authKey by vm.authKey.collectAsStateWithLifecycle()
    val paired by vm.paired.collectAsStateWithLifecycle()
    val connected by vm.connected.collectAsStateWithLifecycle()
    val connection by vm.connectionState.collectAsStateWithLifecycle()
    val battery by vm.battery.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val autoConnect by vm.autoConnect.collectAsStateWithLifecycle()
    val forwardNotifications by vm.forwardNotifications.collectAsStateWithLifecycle()
    val sleepMonitoring by vm.sleepMonitoring.collectAsStateWithLifecycle()
    val batteryHistory by vm.batteryHistory.collectAsStateWithLifecycle()
    val menuOrder by vm.menuOrder.collectAsStateWithLifecycle()
    val shortcutOrder by vm.shortcutOrder.collectAsStateWithLifecycle()
    val remindOnConnect by vm.remindOnConnect.collectAsStateWithLifecycle()
    val remindLowBattery by vm.remindLowBattery.collectAsStateWithLifecycle()
    val remindFullyCharged by vm.remindFullyCharged.collectAsStateWithLifecycle()
    val deviceKind by vm.deviceKind.collectAsStateWithLifecycle()
    val devices by vm.devices.collectAsStateWithLifecycle()
    val switchingTo by vm.switchingTo.collectAsStateWithLifecycle()

    val permissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
        onResult = { granted -> vm.onPermissionResult(granted) },
    )
    val connect = {
        // API < 31 没有 BLUETOOTH_CONNECT 这个运行时权限，hasBluetoothPermission() 恒为 true，
        // 所以走不到 launch 那条分支。
        if (vm.hasBluetoothPermission()) {
            vm.connect()
        } else {
            permissionLauncher.launch(android.Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    val remindersOn = listOf(remindOnConnect, remindLowBattery, remindFullyCharged).count { it }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp),
    ) {
        Spacer(Modifier.height(14.dp))
        Text("设备", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(16.dp))

        if (!paired) {
            NoticeBanner(
                title = "还没有配对手环",
                tone = NotifyAmber,
                detail = "本地没存设备 MAC 和 AuthKey，心率页和表盘页都连不上手环。",
                hint = "用仓库里的 just fetch 能从官方 App 日志里直接读出密钥。",
            )
            Spacer(Modifier.height(12.dp))
        }

        // ---- 设备卡：状态与连接动作留在目录上，设置一律点进去改 ----
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(
                    Brush.linearGradient(
                        listOf(
                            MaterialTheme.colorScheme.surface,
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                        ),
                    ),
                )
                .padding(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BandGlyph(deviceKind)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        name ?: "未配对手环",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(connected)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            linkLabel(connection),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (paired) {
                            Spacer(Modifier.width(8.dp))
                            KindBadge(deviceKind)
                        }
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
            Spacer(Modifier.height(6.dp))

            KeyValueRow("MAC 地址", mac ?: "未配置")
            KeyValueRow(
                "协议",
                if (deviceKind.isHuami) "华米 BLE · 手环 5" else "小米 Vela · 手环 8 Pro",
                valueColor = kindAccent(deviceKind),
            )
            KeyValueRow(
                "配对密钥",
                Pairing.maskAuthKey(authKey),
                valueColor = if (paired) Mint else PulseRed,
            )
            KeyValueRow(
                "电量",
                // 只在真的连上时显示：断着的时候手环没上报，留着上一次的数字会骗人。
                if (connected) battery?.let { "$it%" } ?: "读取中…" else "—",
            )

            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    when {
                        !paired -> onNavigate(DeviceRoutes.PAIRING_FORM)
                        connected -> vm.disconnect()
                        else -> connect()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = if (connected) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    )
                } else {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    )
                },
            ) {
                Text(
                    when {
                        !paired -> "去配对"
                        connected -> "断开连接"
                        else -> "连接手环"
                    },
                )
            }
        }

        // ---- 连接失败：说清出了什么事 + 怎么办 ----
        val current = error
        if (current != null) {
            Spacer(Modifier.height(12.dp))
            NoticeBanner(
                title = current.title,
                tone = PulseRed,
                detail = current.detail,
                hint = current.hint,
                action = if (current.canGrantPermission) {
                    {
                        TextButton(
                            onClick = {
                                permissionLauncher.launch(android.Manifest.permission.BLUETOOTH_CONNECT)
                            },
                        ) {
                            Text("去授权", color = PulseRed)
                        }
                    }
                } else {
                    null
                },
            )
        }

        Spacer(Modifier.height(12.dp))

        // ---- 我的手环：一台一张卡，点整张卡就切换并自动连接 ----
        // 同一时间只有一条连接，所以「在线」只可能是当前那台；切换中会锁住别的卡，
        // 目标卡上转圈显示进度（连上了/失败都会自动结束）。
        if (devices.isNotEmpty()) {
            SectionCard(
                title = if (devices.size >= 2) "我的手环 · 点按切换" else "我的手环",
                accent = StepBlue,
            ) {
                devices.forEachIndexed { index, device ->
                    val isActive = device.mac == mac
                    val online = isActive && connected
                    val switching = switchingTo == device.mac
                    val accent = kindAccent(device.kind)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                when {
                                    switching -> accent.copy(alpha = 0.16f)
                                    isActive -> accent.copy(alpha = 0.08f)
                                    else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.30f)
                                },
                            )
                            .clickable(
                                enabled = !isActive && switchingTo == null,
                                onClick = { vm.quickSwitch(device.mac) },
                            )
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StatusDot(online)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        device.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (isActive) accent else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    KindBadge(device.kind)
                                    if (isActive) {
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            "当前",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = accent,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(accent.copy(alpha = 0.16f))
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    when {
                                        switching -> "正在切换并连接…"
                                        online -> "已连接"
                                        isActive -> "未连接 · 点「连接手环」重连"
                                        else -> "点这张卡切换并自动连接"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (switching) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = accent,
                                )
                            } else if (!isActive) {
                                Text("切换", style = MaterialTheme.typography.labelMedium, color = accent)
                            }
                        }
                    }
                    if (index != devices.lastIndex) {
                        Spacer(Modifier.height(8.dp))
                    }
                }
                Spacer(Modifier.height(10.dp))
                TextButton(onClick = { onNavigate(DeviceRoutes.PAIR) }) {
                    Text("管理设备 / 添加新手环", color = StepBlue)
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        if (deviceKind.isHuami) {
            Text(
                "当前型号：${deviceKind.label}（华米协议）—— 手环设置、菜单顺序与快捷方式都是手环 5 专属；" +
                    "下面每一项要点进去才改得到。",
                style = MaterialTheme.typography.labelMedium,
                color = kindAccent(deviceKind),
            )
        } else {
            Text(
                "当前型号：${deviceKind.label}（小米 Vela 协议）—— 下面的「8 Pro 专属」提供闹钟、查找手环、" +
                    "媒体控制、8 Pro 设置、应用列表、滑动卡片与表盘；手环 5 的华米设置不适用。",
                style = MaterialTheme.typography.labelMedium,
                color = kindAccent(deviceKind),
            )
        }
        Spacer(Modifier.height(10.dp))

        // ---- 小米手环 8 Pro 专属入口（仅 8 Pro 显示）----
        if (deviceKind == com.mibandhub.app.data.DeviceKind.MI_BAND_8_PRO) {
            XiaomiFeatureGrid(vm, onNavigate)
            Spacer(Modifier.height(12.dp))
        }

        // ---- 连接 ----
        NavRow(
            title = "连接",
            subtitle = "开机自动连接${if (autoConnect) "已开启" else "已关闭"} · " +
                "转发手机通知${if (forwardNotifications) "已开启" else "已关闭"}",
            accent = MaterialTheme.colorScheme.primary,
            onClick = { onNavigate(DeviceRoutes.CONNECT) },
        )
        Spacer(Modifier.height(10.dp))

        // ---- 电量记录 ----
        NavRow(
            title = "电量记录",
            subtitle = "每条读数 + 最近 7 天掉电速度，永久保存",
            badge = batteryHistory.lastOrNull()?.let { "最新 ${it.percent}%" } ?: "暂无",
            accent = Mint,
            onClick = { onNavigate(DeviceRoutes.BATTERY) },
        )
        Spacer(Modifier.height(10.dp))

        // ---- 数据同步 ----
        NavRow(
            title = "数据同步",
            subtitle = "睡眠监测${if (sleepMonitoring) "已开启" else "已关闭"} · 从手环拉活动与睡眠明细",
            accent = StepBlue,
            onClick = { onNavigate(DeviceRoutes.SYNC) },
        )
        Spacer(Modifier.height(10.dp))

        if (deviceKind.isHuami) {
            // ---- 手环设置 ----
            NavRow(
                title = "手环设置",
                subtitle = "佩戴手 / 抬腕亮屏 / 勿扰 / 夜间模式，连上后整套下发",
                accent = Mint,
                onClick = { onNavigate(DeviceRoutes.BAND) },
            )
            Spacer(Modifier.height(10.dp))

            // ---- 菜单顺序 ----
            NavRow(
                title = "菜单顺序",
                subtitle = "手环上划菜单的显示顺序，长按拖动排序",
                badge = "${menuOrder.size} 项",
                accent = StepBlue,
                onClick = { onNavigate(DeviceRoutes.MENU) },
            )
            Spacer(Modifier.height(10.dp))

            // ---- 快捷方式 ----
            NavRow(
                title = "快捷方式",
                subtitle = "表盘左右滑显示的快捷卡片，长按拖动排序",
                badge = "${shortcutOrder.size} 项",
                accent = NotifyAmber,
                onClick = { onNavigate(DeviceRoutes.SHORTCUT) },
            )
            Spacer(Modifier.height(10.dp))
        }

        // ---- 手机提醒 ----
        NavRow(
            title = "手机提醒",
            subtitle = "连接 / 低电量 / 充满 —— 手机这边的事转成手环通知",
            badge = "$remindersOn/3 开",
            accent = PulseRed,
            onClick = { onNavigate(DeviceRoutes.REMIND) },
        )
        Spacer(Modifier.height(10.dp))

        // ---- 桌面控件 ----
        NavRow(
            title = "桌面控件",
            subtitle = "把电量 / 睡眠 / 心率三个控件钉到桌面",
            accent = Mint,
            onClick = { onNavigate(DeviceRoutes.WIDGET) },
        )
        Spacer(Modifier.height(10.dp))

        // ---- 数据中转（原底栏「中转」tab，收进设备页避免占一格导航）----
        NavRow(
            title = "数据中转",
            subtitle = "把心率 / 睡眠 / 通知同步给电脑端；服务端设置与日志在二级页",
            accent = StepBlue,
            onClick = { onNavigate(DeviceRoutes.RELAY) },
        )
        Spacer(Modifier.height(10.dp))

        // ---- 配对 ----
        NavRow(
            title = "设备管理",
            subtitle = if (paired) {
                "已配对 ${devices.size} 台 · 当前 ${Pairing.maskAuthKey(authKey)}"
            } else {
                "未配对 · 填入 MAC 与 AuthKey"
            },
            badge = if (devices.size > 0) "${devices.size} 台" else null,
            accent = PulseRed,
            onClick = { onNavigate(DeviceRoutes.PAIR) },
        )

        Spacer(Modifier.height(24.dp))
    }
}

/** 连接状态 → 给人看的一句话。 */
internal fun linkLabel(state: ConnectionState): String = when (state) {
    is ConnectionState.Connected,
    is ConnectionState.Authenticated,
    -> "已连接"

    is ConnectionState.Connecting,
    is ConnectionState.Discovering,
    -> "正在连接…"

    is ConnectionState.Failed -> "连接失败"

    ConnectionState.Disconnected -> "未连接"
}

/** 两种型号的界面主色：手环 5 薄荷绿，8 Pro 天蓝（各页面的徽标、当前设备高亮共用）。 */
internal fun kindAccent(kind: DeviceKind): Color = when (kind) {
    DeviceKind.MI_BAND_5 -> Mint
    DeviceKind.MI_BAND_8_PRO -> StepBlue
}

/** 型号小徽标：贴在设备卡 / 设备列表 / 切换卡片上，一眼分清两台手环。 */
@Composable
internal fun KindBadge(kind: DeviceKind, modifier: Modifier = Modifier) {
    val accent = kindAccent(kind)
    Text(
        kind.label,
        style = MaterialTheme.typography.labelSmall,
        color = accent,
        maxLines = 1,
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(accent.copy(alpha = 0.16f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** 一个简单的手环图标（纯 Compose 画，不引图标资源），颜色跟着型号走。 */
@Composable
private fun BandGlyph(kind: DeviceKind) {
    val accent = kindAccent(kind)
    Box(
        Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(accent.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(width = 16.dp, height = 24.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.background),
        ) {
            Box(
                Modifier
                    .align(Alignment.Center)
                    .size(width = 8.dp, height = 12.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(accent),
            )
        }
    }
}
