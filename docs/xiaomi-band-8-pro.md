# 小米手环 8 Pro（小米 Vela 协议）

> 状态：**真机已联调通过（2026-12-30，小米手环 8 Pro，固件 1.6.113，型号 M2303B1）**。
> 已实测：配对/连接/认证、时间同步、电量（95%）、单次心率（74 bpm）、实时步数、
> 测试通知下发（手环随即回查通知图标）、活动文件拉取 + 每日明细解析（3 分钟样本）、
> 杀掉进程后自动重连。**睡眠文件尚未实测**（手环当天刚绑定，还没有睡眠文件；
> 解析器按 Gadgetbridge 移植并有合成数据单测，等实际睡一晚后再验）。

## 为什么单开一套

手环 5 走华米 BLE（FEE0/FEE1 + AES 挑战应答），手环 8 Pro 完全是另一套：

| | 小米手环 5（华米） | 小米手环 8 Pro（小米 Vela） |
|---|---|---|
| 传输 | BLE GATT | **经典蓝牙 SPP**（RFCOMM） |
| 报文 | 私有字节流 | **protobuf**（`xiaomi.proto`） |
| 帧格式 | 单特征写入 | V1（`BA DC FE … EF`）/ V2（`A5 A5 …` + CRC16） |
| 认证 | `82 00 02 01 00` → AES-ECB 挑战 | 随机数 + HMAC-SHA256 派生，AES-CCM / AES-CTR 加密 |
| 表盘 | 华米 `.bin`（UIHH） | 小米 `.bin`（`5A A5` 容器，独立表盘页） |

两套实现都在 `app/src/main/java/com/mibandhub/app/proto/` 下：

- 门面：`BandSession`（按配对的 `DeviceKind` 分派，对外状态流实例不变）
- 手环 5：`HuamiBandSession` + `ble/`
- 手环 8 Pro：`proto/xiaomi/`
  - `XiaomiPb.kt`：极简 protobuf 编解码（不引 protobuf 运行时）
  - `XiaomiCrypto.kt`：HMAC-SHA256 / 认证派生 / AES-CCM（手写，JVM 可测）/ AES-CTR
  - `XiaomiSpp.kt`：V1 / V2 帧、CRC16
  - `XiaomiCommands.kt`：命令构造（字段号照 Gadgetbridge `xiaomi.proto`）
  - `XiaomiSppConnection.kt`：RFCOMM 串口连接与读线程
  - `XiaomiBandSession.kt`：握手、命令分发、通知、心率/步数、活动同步
  - `XiaomiActivity.kt`：活动文件解析（睡眠分期/每日明细/手动测量）→ 复用 `ActivitySync`
- 单测：`app/src/test/java/com/mibandhub/app/proto/xiaomi/XiaomiProtocolTest.kt`

协议字节来源：Gadgetbridge 的 Xiaomi 支持（`devices/xiaomi/miband8pro`、`XiaomiAuthService`、
`XiaomiSppPacketV1/V2`、`XiaomiHealthService`、`activity/impl/*Parser`）。

## 配对与取密钥

1. 配对页先选「小米手环 8 Pro」，填 MAC + AuthKey（格式与手环 5 相同：`0x` + 32 位 hex）。
2. AuthKey 来源：
   - `python xiaomi_authkey.py -e 你的账号`（走 hlth.io.mi.com 的设备列表，返回 `auth_key` / `mac`）；
   - 或手动解析「小米运动健康」日志里的 `auth_key` / `encryptKey`（不保证 8 Pro 一定有）。
3. 手环 8 Pro 用经典蓝牙串口，**手机系统蓝牙里先配对过这台手环**更稳；同时把
   「小米运动健康」的后台连接停掉（同一时间只能有一个 App 占着它）。
4. 不建议在官方 App 里「解除绑定」——那可能重置手环并换密钥；只是想接管的话停掉它的
   后台/蓝牙权限即可。

## 已实现的能力

- 连接 + 认证（V1/V2 自动探测，V2 会话配置 → 加密握手）
- 连接后同步时间；读取设备信息、电量、设备状态
- 通知转发（标题/正文/时间戳/应用名）；来电页（`isCall`）+ 手环「拒接」/「静音」回传
- 实时状态：步数（连接后开启实时统计）、单次心率测量、实时心率
- 活动同步：今日 + 历史文件列表 → 逐个拉取（分片 + CRC32）→ ACK 删除 → 解析
  - 睡眠（`SleepDetails` / `SleepStages`）：生成分钟样本并复用 `ActivitySync.nightsFromSamples`
    归并睡眠夜；只有汇总没有分期时用汇总兜底
  - 每日明细：每分钟步数 + 心率
  - 手动测量：心率样本
- 「查找手机」事件（手环请求 → 手机响铃）
- **8 Pro 专属（2026-12-31 新增，界面入口在设备页「小米手环 8 Pro 专属」磁贴区）**：
  - **手环闹钟**：连接后读取手环闹钟列表（`type=17 subtype=0`），新建/编辑/删除/开关
    （subtype 1/3/4）；支持仅一次 / 每天 / 自定义星期、智能唤醒。
  - **查找手环**：`type=2 subtype=18` 让手环振动（0 开始 / 1 停止，30 秒兜底自动停）。
  - **媒体控制**：手机媒体会话 → 手环（`type=18 subtype=1`），手环媒体按键
    （subtype=0 询问 / subtype=2 播放/暂停/上一首/下一首/音量）→ 手机 MediaController。
  - **8 Pro 设置**：自动心率检测（智能/1/10/30 分钟）、高精度睡眠监测
    （`advancedMonitoring`，用心率辅助睡眠检测）、睡眠呼吸质量监测（`breathingScore`，1 开 / 2 关）、
    血氧全天监测 + 低血氧提醒、压力全天监测 + 放松提醒、每日目标达标通知、通知亮屏、
    久坐提醒（时段 + 午休免打扰）、睡眠模式（定时）。连接后先 GET 手环真实值，
    改了一项立即 SET 并回读确认；心率/睡眠监测共用同一条 `HEALTH_HR_SET`，
    改任一开关都会把其余字段（频率、高低心率阈值、另两个睡眠开关）原样带回。
  - **应用列表**：读取 `type=2 subtype=29` 的 DisplayItems，支持拖动排序与启用/禁用，
    整套下发（`subtype=30`），「设置」项固定保留；拖动过程只改本地草稿，松手后一次性下发。
  - **应用布局**：`GET_APP_LAYOUT=31` / `SET_APP_LAYOUT=41`（`System.appLayout=18`），
    列表(1) / 宫格(2) / 图文宫格(4)。
  - **抬腕亮屏**（条件显示）：`GET_WRIST_SCREEN=24` / `SET_WRIST_SCREEN=25`（`System.wristScreen=7`），
    时机 0 全天开 / 1 定时 / 2 全天关 / 3 智能，灵敏度 0 无 / 1 标准 / 2 高。
    仅当手环对 GET 24 回了真实 `WristScreen` 才显示该卡片，避免固件不支持时出现假开关。
  - **存储概览**（条件显示）：`GET_STORAGE_INFO=62`（`System.storageInfo=44`，used/total 字节），
    仅 status=0 且带回数据时显示。
  - 连接后还会 GET `SYS_MISC_SETTING_GET=14`（`System.systemSetting=35`）记录通知亮屏 /
    勿扰同步 / 佩戴手等手环侧真实状态；以上新增字段号参考 OronBox `protos/xiaomi/wear_system.proto`
    与 8 Pro 能力表（`feature: wrist / app_layout / thirdparty_app`）。
  - **真机校验（固件 1.6.113 / M2303B1，2026-12-31）**：
    `HEALTH_HR_GET` 回读 `高精度睡眠=关 睡眠呼吸质量=关`；`GET_APP_LAYOUT=31` 回读 `layout=2`（宫格）；
    `GET_DISPLAY_ITEMS=29` 回读 32 项；`GET_STORAGE_INFO=62` 返回 `status=1`（不支持）；
    `GET_SYSTEM_SETTING=14` 只回空 `SystemSetting.Request(field 34)`，读不到 `system_setting(35)`；
    `GET_WRIST_SCREEN=24` 完全无应答（带空 System 请求体亦同）。因此后三项在真机上按「不支持」处理，
    协议代码保留但 UI 不显示假值，待固件支持后自动启用。
  - **表盘（独立页 `"watchface-xiaomi"`，与手环 5 的 `"watchface"` 互不替换）**：
    `type=4` 读取列表(subtype=0) / 切换(1) / 删除(2) / 安装(4)，安装走加密数据通道分片上传；
    支持小米表盘 `5A A5` 容器，解析 id / 名称 / 内嵌预览图（0x20 偏移，LVGL RLE 解压）。
    手环列表协议只回 id / name / active / canDelete，不返回预览图，因此选中或安装 `.bin`
    时把解出的预览按表盘 id 缓存到 `XiaomiWatchfacePreviewStore`，列表按 id 显示真预览；
    内置表盘没有本地 `.bin`，显示表盘样式占位并标注「无预览」。
    官方 App 的内置表盘缩略图来自小米云表盘接口（Mi Fitness 3.62.0 的 RN 表盘页调
    `/ops/v1/mall/v4/watchface/*`，不带账号 cookie 直接 401），本应用不接账号，所以改为
    **手动设预览图**：列表每行「设预览图/换预览图」（点缩略图也行）从相册选一张图，
    压到 ≤480px 存进 `XiaomiWatchfacePreviewStore`（按表盘 id 缓存），之后按真图显示。
    随 APK 打包的内置表盘预览由 `XiaoBuiltInWatchFaces.syncPreviews()` 在 DeviceViewModel
    启动时按 id 幂等同步进缓存，所以不论走 UI 安装还是 adb 调试通道安装都能显示真图。
  - **设备名**：配对记录里的显示名（首页标题、设备页设备卡都读它）。配对表单切型号时，
    如果名称还是空的或仍是某个型号的默认名（`DeviceKind.defaultName`），会自动换成新选型号的
    默认名；从系统已配对蓝牙设备里选时同样替换；设备管理页每个设备有「改名」（带「用默认名」一键填）。
  - **日历同步**（`type=12 subtype=1`，`Calendar.calendarSync`）：读系统日历未来 30 天、
    最多 50 条事件（标题/描述/地点/起止/提前提醒分钟数）下发到手环；滴答清单开启
    「同步到系统日历」后，其带时间的待办也会随日历进手环。需 `READ_CALENDAR` 权限。
  - **快捷回复**（`type=7 subtype=9 GET / 12 SET`，`CannedMessages`）：连接后 GET 手环
    短语与条数上下限，设置时原样带回 min/max。
  - **通知图标**（`type=7 subtype=16 QUERY / 15 REQUEST` + `DataUpload type=50`）：
    手环查询通知图标时回传包名，按手环要求的 pixelFormat 编码应用图标并经分片通道上传。
  - **日程提醒**（`type=17 subtype=14 GET / 15 CREATE / 17 EDIT / 18 DELETE`，
    `Schedule.reminders=10` / `createReminder=14` / `editReminder=15` / `deleteReminder=17`）：
    连接后读取手环上的提醒（`Reminder{id, ReminderDetails}`，含上限），设备页新增
    「日程提醒」磁贴与独立页（`device-xiao-reminder`），可新建/编辑/删除；重复支持
    仅一次 / 每天 / 每周（选星期几）/ 每月 / 每年。提醒存在手环本地，到点由手环振动，
    与「日历同步」是两条独立通道（后者把手机日历条目推给手环）。
  - **通知「在手机上打开」**：下发通知时带 `key` + `openOnPhone=1`（`Notification3.key=12` /
    `openOnPhone=13`，key 用本机 `StatusBarNotification.key`），手环点该项回
    `type=7 subtype=8 NotificationId{id,package,key}`；手机侧按 key 触发原通知的
    `contentIntent`（等于自己点通知），找不到就按包名拉起应用首页。
    key 在手环侧常被截断成空，会话层按「下发通知 id → key」兜底。
  - **世界时钟**（`type=17 subtype=10 GET / 11 SET`，`Schedule.worldClocks=11`，
    `WorldClocks{repeated string worldClock=1}`）：连接后读取手环上的城市代码，8 Pro
    设置页「世界时钟」卡片可增删并整表下发；手环只认小米城市代码（Gadgetbridge 已知映射
    `C173` 里斯本、`C151` 悉尼，其他城市可在界面直接填代码，手环回 `worldClockStatus`
    校验）。手环没有返回 `worldClocks` 字段时卡片显示「当前固件可能不支持」并可重新读取。
  - **免打扰**（`type=2 subtype=22 GET / 23 SET`）：优先按 OronBox
    `wear_system.proto` 的 `System.night_mode(23)` 解析/下发（mode 1 关 / 2 日落自动 /
    3 定时 + 起止时间）；若固件回的是旧字段 `System.dndStatus(11)`
    （`DoNotDisturb.status`：0 开启 / 2 关闭）则退化为开关。只有手环真实返回这两种数据
    之一才在 8 Pro 设置页显示该卡片，避免假开关。
  - **来电快捷回复**（`type=7 subtype=13` `NotificationReply{message=2, number=4}` →
    `subtype=14` `notificationReplyStatus` 0/1）：手环选快捷回复后，手机给来电号码发短信
    （`SmsManager`，需 `SEND_SMS` 运行时权限）并拒接当前来电；8 Pro 设置页「快捷回复短语」
    卡片提供短信权限授予入口，缺权限时回 ACK 失败。
  - **端内多设备切换（2027-01-02）**：设备页每台手环一张卡，点整张卡 `quickSwitch`：
    断旧连新在同一个 Job 里完成（`switchingTo` 状态驱动转圈、锁住其它卡），失败回到设备页
    给出原因。表盘 tab 路由统一为 `watchface`，按当前型号渲染华米表盘页或 8 Pro 表盘页
    （以前靠 tab 路由改名区分型号，切换后当前页不跟着换、底栏高亮也丢）。设备卡 / 列表 /
    配对表单统一带型号徽标和型号主色（手环 5 薄荷绿、8 Pro 天蓝），并按型号显示专属入口。
  - **内置表盘扩到 105 张（2027-01-02）**：在原有 6 张基础上加入
    [hassan-xsf/watchfaces](https://github.com/hassan-xsf/watchfaces)（MIT）的 99 张
    Band 8 Pro 表盘（`band8pro` 发行包 v1.0.0 原样拷贝，预览图来自同仓库 `faces/<id>/preview.png`）。
    清单新增可选 `category` 字段，8 Pro 表盘页改为三列网格 + 分类筛选
    （全部/风景/指针/现代/运动/复古/游戏/工具），点表盘出详情弹窗（大图、作者、授权、
    简介、来源）再安装。
  - **手势与卡片页（2027-01-02）**：8 Pro 设备页磁贴改名「手势与卡片」，页面顶部
    按方向列出手势总览：左右滑/下滑 = 卡片（下面每张卡片按模板列格子，可换同尺寸小组件）、
    上滑 = 应用列表（带入口跳转）、表盘长按 = 切表盘、下拉 = 控制中心（固件管理，协议未开放）。
  - **表盘小组件（卡片）**（`type=2`：`GET_WIDGET_GROUP_LIST=51` /
    `SET_WIDGET_GROUP_LIST=52`、`GET_SUPPORT_WIDGET_LIST=53`；`System.widget_group_list=28`
    `= WidgetGroup.List{groups=1, full=2, config=3}`、`System.widget_v2_list=29`）：
    表盘左右滑/下滑看到的那几张卡片就是 `WidgetGroup`（`sequency=1` + 模板 `style=2` +
    若干 `WidgetV2{style=1, function=2, sub_type=3, name=4, sport_type=5, app_id=6, app_name=7}`）。
    连接后读 51/53 —— **要在认证后错开 ~1.2s 再发**（认证瞬间一口气发二十多条时手环不回这两条），
    存 prefs；设备页「小组件」磁贴/独立页（`device-xiao-widget`）按卡片列出格子，「更换」=
    把某个格子换成同尺寸（同 `style`）的另一个小组件。**SET 只带改动的那一组、`full=false`、
    不带 config**（照 Mi Fitness `WidgetGroupEditFragment.getUpdateWidgetGroupList`）；
    手环按模板校验「widget 数 == 模板格子数」，拿整份 4 组或删掉一个格子的 SET 都会回
    `status=3 SET_FAILED`。实测（固件 1.6.113）：4 张卡片 = `[8192: 天气(style4)+运动(style2,
    sport=1 户外跑步)]`、`[2048: 心率+血氧+睡眠]`、`[1024: 微信支付+支付宝+音乐]`、
    `[16384: 小爱同学]`，支持列表 95 项；把「户外跑步」格子换成 `步数(style2, sub=3106)`
    后 `status=0`、回读生效。运动类小组件 `function=16`、`sport_type` 是 SportType（1=户外跑步）。
  - **快捷方式（`SHORTCUT_1/2/3`：GET 35/36/37、SET 32/33/34，支持列表 38，
    `System.shortcut=12`）**：Mi Fitness 3.62.0 里有实现（`BleShortcutViewModel`），但
    **固件 1.6.113 完全无应答** —— 表盘上「滑动会进什么」实际走的是上面的「小组件（卡片）」，
    不是 shortcut；协议字段留档备查，代码未接入。
- 仍不支持（会记日志并返回失败）：睡眠借槽、华米手环 5 那套设置（佩戴手/抬腕/滑动解锁/
  勿扰/夜间模式/快捷方式）—— 8 Pro 的对应设置请用上面的「8 Pro 设置」或官方 App。
- **小爱同学**：8 Pro 无麦克风，手环侧小爱同学入口需手机侧语音助手接管（需装小爱同学并登录
  小米账号）；OPPO/ColorOS 手机上可用「小布助手」（`com.heytap.speechassist`），
  通知转发页提供一键拉起入口。OronBox 的 AIVS/Opus 语音通道属于新版 V2 协议，
  8 Pro 固件 1.6.113 走 V1，不适用。

- **快应用安装（.rpk）**：应用列表页「安装快应用」卡片，选 rpk → 解析包内 manifest.json
  （包名/版本）→ `ThirdpartyApp.PREPARE_INSTALL_APP`（type=20 id=1，AppInstaller.Request）
  → 手环回 READY → DataUpload（type=64）分片上传 → 手环自动安装并回
  `REPORT_INSTALL_RESULT`（code=0 成功；60 秒没回按超时失败）。协议字段对照
  OronBox `protos/xiaomi/wear_thirdparty_app.proto`（与 Gadgetbridge 同源）。
  注意 8 Pro 快应用上限 20 个；手环同一时间只服务一个连接，安装前别让别的 App 占着。
  首个安装对象是 GymBuddy（`com.pt123123.gymbuddy`，gymbuddy-watch 工程）。
  GymBuddy 踩过的坑与结论（2027-01-02）：
  - **图标用 96x96**（真机基准）：manifest 文档写的「192x192」不适用于 8 Pro 桌面——
    192 会被按原尺寸铺进宫格（占 2×2/3×3 格）；其他显示成 1×1 的三方快应用全是 96×96。
    图标用 `gymbuddy-watch/tools/make-icon.py` 照手机版 gymbuddy 的矢量重画
    （渐变蓝杠铃片 + 银杆、**中灰圆底**——纯黑圆底在纯黑桌面上糊成一团；
    手环端不放设置页，配置一律在手机侧），别随手放占位图。
  - **覆盖安装不刷新图标**：手环解包时应用名/版本号都更新，但桌面的图标一直停在
    首次安装提取的那张（连着两版都不刷）。两条对策都用上了：
    ① 图标换新路径（logo.png → icon.png，防解包同名文件不覆盖）；
    ② **卸载后全新安装**——调试通道的 target=uninstall（协议见下）。
  - **快应用卸载协议（真机探测出）**：`type=20 id=3`，payload field 5 =
    `uninstall_request{package_name=1}`；手环**静默执行不回复**，结果用
    GET_INSTALLED_LIST 核对。id=3 + install_request 形状（field 2）无反应。
  - **调试通道安装要用 rpk 的真实 versionCode**：早前写死 114514，每次 prepare 都
    宣告同一版本号，也是图标不刷新的诱因之一；已改用 manifest 里的真实值。
  - **手环会按包名缓存旧版本的图标和应用名**：改了 logo / name 后光 versionCode+1
    重装，桌面上可能还是旧的；看到旧图标先卸载再装。
  - **字号下限 18px**（designWidth 336 = 1 CSS px 对 1 物理px，18px 只有 9dp）：
    再小的字在手上根本看不清，body 文本给 21~22px，标题 32px 起。

- **✅ 真机实测（2027-01-02）：表盘 + 快应用安装全部成功落盘。** 表盘 6 张内置全部
  装上（WF_LIST 13 个 = 7 出厂 + 6 自定义），GymBuddy（com.pt123123.gymbuddy v1）
  出现在 GET_INSTALLED_LIST 且可卸载。
  **此前的「固件墙」结论是误判**，真正根因是 V1 mass 分片的加密格式与手环约定不符：
  - protobuf 通道：递增 counter nonce（encNonce + 0 + counter）+ 密文前带 u16 counter；
  - **mass 分片通道：固定 nonce（encNonce + 8 字节零）+ 密文不带 counter 前缀**
    （对齐 OronBox `XiaomiSppV1Codec.encodeData`，与手环→手机方向 `decryptV1` 对称）。
    之前误用了 protobuf 的 counter 格式发分片，手环解密失败后**静默丢弃**——传输层
    应答（prepare READY、DONE、ack=1）全部正常，极具迷惑性。判据教训：
    **只有带 id 的 WF_LIST / GET_INSTALLED_LIST 明细才算数，DONE/ack 只是传输层信号。**
  - 排查中试过的 slice-4/-6、节流、versionCode=114514 都不是变量；V1 mass 的
    partSize = chunkSize − 4（OronBox `_sendV1File`），分片裸发无 SAR（SAR 仅 V2 启动，
    `if (!sppV1) sar.start()`）。
  调试通道保留：adb 发 `am start -n com.mibandhub.app/.MainActivity -a
  com.mibandhub.app.action.DEBUG_INSTALL --es target faces|rpk|applist|uninstall
  [--es path <app可读路径>] [--es name <表盘名>] [--es pkg <快应用包名>]`，结果看
  logcat tag DebugInstall（经 MainActivity 转发，服务非导出）。**path 注意**：这台 ColorOS 上 App 读不了
  自己的 `/sdcard/Android/data/.../files/`（EACCES），要把 rpk 放进内部存储：
  `adb push xxx.rpk /data/local/tmp/ && adb shell run-as com.mibandhub.app
  cp /data/local/tmp/xxx.rpk files/xxx.rpk`，path 填
  `/data/data/com.mibandhub.app/files/xxx.rpk`。V1 SPP 会话里 protocol==V1（OronBox 目录
  写死 m67=sppV1，一致）；WF_LIST 日志已带 id/名字明细便于排查。

## 真机实测记下的几条（改代码前先看）

- **OPPO/一加 ColorOS 上「小米运动健康」的 `com.mi.health:device` 进程会一直占着 SPP**：
  `am force-stop com.mi.health` 后它会被系统/自身拉起来继续发 SppPacket，表现是
  蓝牙串口连接失败 `read failed, socket might closed or timeout`。
  实测用 `adb shell pm disable-user --user 0 com.mi.health` 停用后本应用第一次就握手成功。
  需要官方 App 时 `adb shell pm enable com.mi.health`。
- **8 Pro 实测回的是 V1 协议**（版本应答 `01 00 32`），所以真正跑的是 V1 + AES-CCM 分支；
  V2 分支按 Gadgetbridge 实现保留，留给新固件。
- **活动分片是加密的**：通道 3（fitness）的分片 `dataType=1`，必须先用 V1 `decryptV1`
  再交给分片重组，否则前 4 字节的 `total/num` 是密文、永远收不齐。
- **回传文件的内容 fileId 和请求时用的 id 可能对不上**：同一批里的文件顺序会换
  （请求 summary 先收到 details），并且每日明细的时间戳会刷新到最新分钟。
  所以解析和 ACK 都以**内容前 7 字节的 fileId** 为准，不能拿请求 id。
- **每日明细文件只覆盖最近几分钟**（实测 41 字节/2 条、53 字节/3 条，时间戳是当前时刻）：
  它像是「最新窗口」而不是整日全量；历史数据靠历史上传过的文件（或官方 App 消费前的分片）。
- 每日汇总文件 version=5（69 字节）会一并返回，目前只 ACK 不解析（步数/心率区间等
  来自每日明细与实时统计已够用）。
- **不认识版本的文件不要 ACK**：留在手环上，以后补解析还能拉。当前支持：
  每日明细 v1~4、每日汇总 v5、睡眠明细 v1~4、旧式睡眠分期 v2、手动测量 v2。
- 手环收到通知后会发 `type=10 subtype=3`（天气请求）和通知图标查询（`type=7 subtype=16`），
  本应用目前忽略（通知仍会正常显示，只是用默认图标）。
- **闹钟 id 实测从 0 开始编号**（Gadgetbridge 注释写 starts at 1，但本机固件 1.6.113 返回的
  第一个闹钟 id=0）：本地新建用 `id=-1` 当哨兵，编辑/删除直接用读到的 id，不能把 0 当新闹钟。
- **8 Pro 设置 GET 在连接后立刻发就能拿到值**：血氧/心率/久坐/压力/达标通知/亮屏通知/睡眠模式/
  闹钟/菜单（实测一次连接拿到 32 个菜单项）都有应答；改设置后手环不一定会回 SET 应答，
  所以代码里 SET 之后 700ms 再 GET 一次回读确认。
- **健康设置里没管的字段要原样带回**：心率 SET 必须带上从 GET 读到的高/低心率提醒阈值、
  高级监测、呼吸质量开关，否则会把用户在手环上设的提醒关掉（与 GB 的 setHeartRateConfig 对齐）。

## 排障

- **连不上（蓝牙串口连接失败）**：手环是否开机、在附近；系统蓝牙里是否已配对；
  小米运动健康是否还连着（强行停止或 `pm disable-user`）；换一次「重新配对」重试。
- **认证失败（HMAC 不匹配）**：AuthKey 不对（是不是另一台设备的密钥 / 取到了旧账号的密钥）。
  8 Pro 的 AuthKey 在「小米运动健康」日志里是 `encryptKey`（不是 `huamiAuthKey`），
  也可用 `python xiaomi_authkey.py -e 账号` 取。
- **认证超时**：手环没回随机数/设备没回会话配置，多半是连接被官方 App 抢走或系统蓝牙未配对。
- **同步 0 文件 / 超时**：确认手环上有最近活动数据；日志里会打印文件列表、每个文件的解析结果。
  本实现按 Gadgetbridge 约定**拉完文件就 ACK**（让手环删掉已传文件），数据落本地。
