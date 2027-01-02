package com.mibandhub.app.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.mibandhub.app.ui.device.DeviceBandSettingsPage
import com.mibandhub.app.ui.device.DeviceBatteryPage
import com.mibandhub.app.ui.device.DeviceConnectPage
import com.mibandhub.app.ui.device.DeviceMenuPage
import com.mibandhub.app.ui.device.DevicePairPage
import com.mibandhub.app.ui.device.DeviceRemindPage
import com.mibandhub.app.ui.device.DeviceRoutes
import com.mibandhub.app.ui.device.DeviceScreen
import com.mibandhub.app.ui.device.DeviceShortcutPage
import com.mibandhub.app.ui.device.DeviceSyncPage
import com.mibandhub.app.ui.device.DeviceViewModel
import com.mibandhub.app.ui.device.DeviceWidgetPage
import com.mibandhub.app.data.DeviceKind
import com.mibandhub.app.ui.device.DeviceXiaomiAlarmPage
import com.mibandhub.app.ui.device.DeviceXiaomiHealthPage
import com.mibandhub.app.ui.device.DeviceXiaomiMediaPage
import com.mibandhub.app.ui.device.DeviceXiaomiMenuPage
import com.mibandhub.app.ui.device.DeviceXiaomiReminderPage
import com.mibandhub.app.ui.device.DeviceXiaomiWidgetPage
import com.mibandhub.app.ui.device.XiaomiWatchFaceScreen
import com.mibandhub.app.ui.device.PairingScreen
import com.mibandhub.app.ui.heart.HeartRateScreen
import com.mibandhub.app.ui.heart.HeartRateViewModel
import com.mibandhub.app.ui.home.HomeScreen
import com.mibandhub.app.ui.home.HomeViewModel
import com.mibandhub.app.ui.market.BrowserScreen
import com.mibandhub.app.ui.market.MarketScreen
import com.mibandhub.app.ui.market.MarketViewModel
import com.mibandhub.app.ui.notify.NotifyAppsPage
import com.mibandhub.app.ui.notify.NotifyCallPage
import com.mibandhub.app.ui.notify.NotifyDedupePage
import com.mibandhub.app.ui.notify.NotifyDndPage
import com.mibandhub.app.ui.notify.NotifyForwardPage
import com.mibandhub.app.ui.notify.NotifyKeywordPage
import com.mibandhub.app.ui.notify.NotifyConflictPage
import com.mibandhub.app.ui.notify.NotifyLinkPage
import com.mibandhub.app.ui.notify.NotifyRoutes
import com.mibandhub.app.ui.notify.NotifyScreen
import com.mibandhub.app.ui.notify.NotifySensitivePage
import com.mibandhub.app.ui.notify.NotifyTestPage
import com.mibandhub.app.ui.notify.NotifyViewModel
import com.mibandhub.app.ui.notify.NotifyVibrationPage
import com.mibandhub.app.ui.notify.RecentNotificationsScreen
import com.mibandhub.app.ui.notify.RecentNotificationsViewModel
import com.mibandhub.app.ui.sleep.SleepScreen
import com.mibandhub.app.ui.sleep.SleepViewModel
import com.mibandhub.app.ui.watchface.WatchFaceScreen
import com.mibandhub.app.ui.watchface.WatchFaceViewModel
import com.mibandhub.app.relay.RelayViewModel
import com.mibandhub.app.relay.ui.RelayAdvancedPage
import com.mibandhub.app.relay.ui.RelayScreen
import com.mibandhub.app.service.FindPhoneAlert

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val Tabs = listOf(
    Tab("home", "首页", Icons.Rounded.Home),
    Tab("heart", "心率", Icons.Rounded.MonitorHeart),
    Tab("sleep", "睡眠", Icons.Rounded.Bedtime),
    Tab("notify", "通知", Icons.Rounded.Notifications),
    Tab("watchface", "表盘", Icons.Rounded.Wallpaper),
    Tab("device", "设备", Icons.Rounded.Watch),
)

/**
 * @param initialRoute 冷启动直接落在哪个 tab（桌面控件点击、deep link 用）。
 * @param externalRoute 运行中（onNewIntent）从外部要跳去的 tab；变化即导航。
 */
@Composable
fun AppRoot(initialRoute: String? = null, externalRoute: String? = null) {
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val current = backStack?.destination

    val context = LocalContext.current

    // 手环「查找手机」正在响铃时，全局盖一层停止入口 —— 除了通知栏按钮，
    // 用户打开 App（包括点响铃通知进来）也能立刻关掉声音。
    val findPhoneActive by FindPhoneAlert.active.collectAsStateWithLifecycle()

    // 设备页的状态提到这里：配对页和设备页要共用同一份配对信息，
    // 在配对页存完回到设备页，那页已经是新数据了，不需要手动刷新。
    val deviceVm: DeviceViewModel = viewModel()

    // 当前配对型号：表盘 tab 的路由固定是 "watchface"，进去后按型号渲染手环 5
    // 或 8 Pro 的表盘页。以前靠把 tab 路由改成 "watchface-xiaomi" 来区分型号，
    // 切换设备时当前页不会跟着换，还会丢掉底栏高亮 —— 现在统一收在同一个入口。
    val deviceKind by deviceVm.deviceKind.collectAsStateWithLifecycle()
    val tabs = Tabs

    // 桌面控件点击 / deep link：MainActivity 收到 onNewIntent 后更新 externalRoute，
    // 这里按底部导航的标准导航参数切过去（pop 到起点不叠历史）。
    LaunchedEffect(externalRoute) {
        if (externalRoute != null) {
            nav.navigate(externalRoute) {
                popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    // 提到这里创建：一是切 tab 不丢测量状态，二是连接本身是「一条」长连接，
    // 让心率页和以后的设备页共用同一个会话，别各连各的。
    // （更强的保证在 service/HeartMeasureController：会话和测量编排是进程级单例，
    //   即使 Activity 被系统回收，测量也会继续跑完，结果落在存储里。）
    val heartVm: HeartRateViewModel = viewModel()

    // 表盘页单独一条会话：它是一次性的「连上 → 传完 → 断开」，
    // 跟心率那条长连接混在一起只会互相干扰。
    val watchFaceVm: WatchFaceViewModel = viewModel()

    // 市场页：目录拉取和下载进度不该随着页面推入/弹出被销毁重建。
    val marketVm: MarketViewModel = viewModel()

    // 睡眠页：历史在 DataStore 里，VM 负责首次播种与读取；提到这里切 tab 不丢筛选状态
    val sleepVm: SleepViewModel = viewModel()

    // 通知页：设置全部落在 BandPrefs，VM 就是「改设置 = 落盘」的薄封装
    val notifyVm: NotifyViewModel = viewModel()

    // 最近推送浏览页：直接实例化（需要传 parentVm，viewModel() 无法自动注入）
    val recentNotificationsVm = RecentNotificationsViewModel(LocalContext.current.applicationContext as android.app.Application, notifyVm)

    // 首页：全部数据来自共享会话与存储，提到这里切 tab 不重算
    val homeVm: HomeViewModel = viewModel()

    // 数据中转：发现局域网中转、后台同步、日志；进程级单例，切 tab 不丢状态
    val relayVm: RelayViewModel = viewModel()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface,
                tonalElevation = 0.dp,
            ) {
                tabs.forEach { tab ->
                    // 子页面（notify-forward / device-band 这类）也算在所属 tab 上：
                    // 推进子页面后底栏仍然高亮那一格，不然会以为自己哪儿都不在。
                    val selected = current?.hierarchy?.any {
                        it.route == tab.route || it.route?.startsWith("${tab.route}-") == true
                    } == true
                    NavigationBarItem(
                        selected = selected,
                        onClick = {
                            nav.navigate(tab.route) {
                                // 底部导航的标准做法：回到起始页且不堆栈，切换 tab 不叠历史
                                popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = MaterialTheme.colorScheme.primary,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                            indicatorColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    )
                }
            }
        },
    ) { inner ->
        NavHost(
            navController = nav,
            startDestination = initialRoute ?: "home",
            modifier = Modifier.padding(inner),
        ) {
            composable("home") { HomeScreen(homeVm) }
            composable("heart") { HeartRateScreen(heartVm) }
            composable("sleep") { SleepScreen(sleepVm) }
            composable("notify") {
                NotifyScreen(notifyVm, onNavigate = { route -> nav.navigate(route) { launchSingleTop = true } })
            }
            // 通知 tab 的子页面：目录上点一下才进得来，返回一律 pop 回目录。
            composable(NotifyRoutes.FORWARD) { NotifyForwardPage(notifyVm) { nav.popBackStack() } }
            composable(NotifyRoutes.CALLS) { NotifyCallPage(notifyVm) { nav.popBackStack() } }
            composable(NotifyRoutes.TEST) { NotifyTestPage(notifyVm) { nav.popBackStack() } }
            composable(NotifyRoutes.DND) { NotifyDndPage(notifyVm) { nav.popBackStack() } }
            composable(NotifyRoutes.KEYWORD) { NotifyKeywordPage(notifyVm) { nav.popBackStack() } }
            composable(NotifyRoutes.SENSITIVE) { NotifySensitivePage(notifyVm) { nav.popBackStack() } }
            composable(NotifyRoutes.DEDUPE) { NotifyDedupePage(notifyVm) { nav.popBackStack() } }
            composable(NotifyRoutes.VIBRATION) { NotifyVibrationPage(notifyVm) { nav.popBackStack() } }
            composable(NotifyRoutes.APPS) { NotifyAppsPage(notifyVm) { nav.popBackStack() } }
            composable(NotifyRoutes.CONFLICT) { NotifyConflictPage(notifyVm) { nav.popBackStack() } }
            composable(NotifyRoutes.LINK) { NotifyLinkPage(notifyVm) { nav.popBackStack() } }
            composable(NotifyRoutes.RECENT) {
                RecentNotificationsScreen(
                    vm = recentNotificationsVm,
                    onBack = { nav.popBackStack() },
                )
            }
            // 表盘 tab：按当前设备型号分派到两套完全独立的表盘页。
            //   - 小米手环 5（华米）：内置 .bin 目录 + 市场
            //   - 小米手环 8 Pro（Vela）：手环侧表盘列表 / 切换 / 删除 / 安装
            // 路由只有这一个，设备切换后页面内容自动跟着当前型号走。
            composable("watchface") {
                if (deviceKind == DeviceKind.MI_BAND_8_PRO) {
                    XiaomiWatchFaceScreen(deviceVm)
                } else {
                    WatchFaceScreen(
                        vm = watchFaceVm,
                        onOpenMarket = { nav.navigate("market") { launchSingleTop = true } },
                    )
                }
            }
            // 旧版本 deep link / 桌面快捷方式compatibility：直接落到同一个表盘入口。
            composable("watchface-xiaomi") {
                XiaomiWatchFaceScreen(deviceVm)
            }
            // 市场页不是 tab，从表盘页推上来（和配对页同一个模式）。
            // watchFaceVm 一起传：卡片上的「安装」直接走表盘那条下发流程。
            composable("market") {
                MarketScreen(
                    vm = marketVm,
                    installVm = watchFaceVm,
                    onBack = { nav.popBackStack() },
                    onOpenBrowser = { nav.navigate("market-browser") { launchSingleTop = true } },
                )
            }
            // 站点浏览器：从市场页推上来，直接逛 amazfitwatchfaces（WebView 能过反爬）。
            composable("market-browser") {
                BrowserScreen(onBack = { nav.popBackStack() })
            }
            composable("device") {
                DeviceScreen(deviceVm, onNavigate = { route -> nav.navigate(route) { launchSingleTop = true } })
            }
            // 设备 tab 的子页面：手环设置 / 菜单顺序 / 快捷方式 / 手机提醒等，
            // 目录上点一下才进得来，返回一律 pop 回目录。
            composable(DeviceRoutes.CONNECT) { DeviceConnectPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.BATTERY) { DeviceBatteryPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.SYNC) { DeviceSyncPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.BAND) { DeviceBandSettingsPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.MENU) { DeviceMenuPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.SHORTCUT) { DeviceShortcutPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.REMIND) { DeviceRemindPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.WIDGET) { DeviceWidgetPage { nav.popBackStack() } }
            composable(DeviceRoutes.PAIR) {
                DevicePairPage(
                    vm = deviceVm,
                    onPair = { nav.navigate(DeviceRoutes.PAIRING_FORM) { launchSingleTop = true } },
                    onBack = { nav.popBackStack() },
                )
            }
            // 小米手环 8 Pro 专属：闹钟 / 设置 / 媒体控制 / 应用列表
            composable(DeviceRoutes.XIAOMI_ALARM) { DeviceXiaomiAlarmPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.XIAOMI_REMINDER) { DeviceXiaomiReminderPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.XIAOMI_HEALTH) { DeviceXiaomiHealthPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.XIAOMI_MEDIA) { DeviceXiaomiMediaPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.XIAOMI_MENU) { DeviceXiaomiMenuPage(deviceVm) { nav.popBackStack() } }
            composable(DeviceRoutes.XIAOMI_WIDGET) {
                DeviceXiaomiWidgetPage(
                    vm = deviceVm,
                    onBack = { nav.popBackStack() },
                    onOpenAppList = { nav.navigate(DeviceRoutes.XIAOMI_MENU) { launchSingleTop = true } },
                )
            }
            // 配对表单不是独立 tab，从配对子页面推上来；存完就 pop 回去。
            composable(DeviceRoutes.PAIRING_FORM) {
                PairingScreen(deviceVm, onDone = { nav.popBackStack() })
            }
            // 数据中转：不再占一格底栏，从设备页目录进来。
            // 服务端设置 / 同步日志这类误触了麻烦的东西，再往深一层（relay-advanced）。
            composable(DeviceRoutes.RELAY) {
                RelayScreen(
                    vm = relayVm,
                    onAdvanced = {
                        nav.navigate(DeviceRoutes.RELAY_ADVANCED) { launchSingleTop = true }
                    },
                )
            }
            composable(DeviceRoutes.RELAY_ADVANCED) {
                RelayAdvancedPage(relayVm) { nav.popBackStack() }
            }
        }
    }

    // 手环找手机期间盖在最上层：应用内也要有一个一眼可见的关闭入口，
    // 不能只靠下拉通知栏（尤其从响铃通知点开 App 时，进来就该知道怎么停）。
    if (findPhoneActive) {
        FindPhoneRingingDialog(onStop = { FindPhoneAlert.requestStop(context) })
    }
}

/**
 * 「手环正在找手机」的全局弹窗。
 *
 * 点按钮、点弹窗外、按返回键都按「已找到」处理：这个弹窗是响铃期间唯一的
 * 应用内控制面，关掉却继续响会让人以为没关成功。想让它继续响就别点它 ——
 * 手环那边不退出查找就会一直响（最长 [FindPhoneAlert] 的兜底时长）。
 */
@Composable
private fun FindPhoneRingingDialog(onStop: () -> Unit) {
    AlertDialog(
        onDismissRequest = onStop,
        title = { Text("手环正在找手机") },
        text = {
            Text(
                "手机正在响铃和振动。找到后点下面的按钮停止；" +
                    "在手环上退出查找页也会自动停。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        confirmButton = {
            Button(onClick = onStop) { Text("已找到，停止响铃") }
        },
    )
}
