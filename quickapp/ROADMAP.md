# 腕上速览 · 功能路线图

写这份东西的出发点：手环这块屏不联网、不算数、不存历史，所以**能加什么，只取决于手机端手里有什么数据**。
下面先盘手机端（shouhuan + 参照 Gadgetbridge 的小米协议实现），再按「成本 / 收益」排出三批手环端功能，最后是协议要提前改的地方。

---

## 一、手机端现在有什么（能直接喂给手环的）

对照 `app/src/main/java/com/mibandhub/app/proto/xiaomi/`：

| 数据 | 现状 | 出处 |
|---|---|---|
| 每分钟活动明细（步数 / 心率 / 血氧 / 压力 / 睡眠等级） | **已解析** | `XiaomiActivity.SUBTYPE_DAILY` |
| 睡眠汇总 + 分期时间线 | **已解析**，含 REM | `SUBTYPE_SLEEP` / `SUBTYPE_SLEEP_STAGES` |
| 手动测量（心率 / 血氧 / 压力 / 体温） | **已解析** | `SUBTYPE_MANUAL_SAMPLES` |
| 实时心率 | **可下发** | `healthRealtimeStart/Stop` |
| 通知转发 + 快捷回复 | **已实现** | `Notify.kt` / `XiaomiCommands.notificationSend` |
| 日历事件下发 | **已实现** | `calendarSync` |
| 闹钟 / 提醒 | **已实现** | `XiaomiAlarm` / `XiaomiReminder` |
| 天气 | **已实现**（含手环端天气文件） | `XiaomiWeather` / `WeatherRepository` |
| 音乐状态（曲名 / 歌手 / 进度 / 音量） | **已实现** | `XiaomiMediaBridge` |
| 电量 / 存储 / 显示项顺序 / 勿扰 / 找手机 | **已实现** | `XiaomiCommands` 系统类命令 |
| 运动记录（跑步/骑行，含 GPS 轨迹） | **没有**：`TYPE_SPORTS = 1` 只定义了常量，`DETAIL_GPS_TRACK` 也没解析 | `XiaomiActivity` |
| PAI / 静息心率 / 睡眠呼吸率 | **没有**（Gadgetbridge 有，`XiaomiPaiSampleProvider` 等） | Gadgetbridge `devices/xiaomi` |

结论：**健康类数据基本齐了，缺的是运动记录和 PAI 这三样**；这也决定了手环端不用等新解析就能先加一堆东西。

---

## 二、手环端可加的功能（三批）

### A 批：数据已有，只加页面（成本最低，先做）

1. **健康页**：今日心率区间（最低/平均/最高）+ 血氧 + 压力三个数值，配一条今日心率曲线（复用 `hourBars` 的柱状思路，改成折线柱）。
   - 手机端：`XiaomiActivity` 的分钟样本直接聚合，新增 `healthJson`。
2. **睡眠页**：昨晚总时长、深/浅/REM/清醒四段占比条、入睡与起床时间、与 7 天均值对比。
   - 手机端：`SleepNightRecord` 已有，`sleepJson` 直接出。
3. **天气卡**（首页或独立页）：当前温度、今日高低温、天气图标、空气质量（若有）。
   - 手机端：`WeatherRepository` 已有数据，顺手就能推。
4. **闹钟页**：启用的闹钟列表 + 下一次响铃倒计时（和日程页同一个倒计时组件）。
   - 手机端：`XiaomiAlarm` 已有。
5. **状态行**：手环电量和手机电量/网络并排显示在首页顶部（现在只有一个连接点）。
   - 手机端：`hello` 消息里带上 `phoneBattery` / `network`。

### B 批：需要协议 v3（手环 → 手机发命令）

现在协议是单向的（手环只会 `pull`）。加一层 `cmd` 之后，下面这些才有意义：

6. **找手机**：手环点一下，手机响铃震动（`systemFindPhoneStop` 反向用）。
7. **勿扰开关**：手环上一键静音手机（`systemSetDndStatus`），返回当前状态。
8. **补测一次**：手环点「测一下心率」，手机触发 `healthRealtimeStart`，测完把结果推回来（手环显示 30 秒倒计时 + 结果）。
9. **跳转**：股票卡点某支 → 手机打开行情 App；日程点某条 → 手机打开日程详情。手环不显示链接，只发 `open` 指令。
10. **番茄钟**：手环本地计时 + 结束时发 `focus.done`，手机侧静音、记录时长并计入碎片时间（这是「碎片时间」的反向用法，收益中等，但体验很顺）。
11. **待办勾选**：手环勾掉一条待办 → 手机侧写入（依赖 shouhuan 将来接 todo 源，暂时可以只记本地）。

### C 批：要先补手机端解析

12. **运动页**：最近一次跑步/骑行的时长、距离、配速、心率区间，加一张 GPS 轨迹缩略图（手机端渲染成小图传给手环，手环只画图）。
    - 前置：实现 `TYPE_SPORTS` 解析（Gadgetbridge 的 `activity/impl/` 里有对应 Parser 可移植，和当初移植睡眠解析是一条路）。
13. **PAI / 静息心率 / 睡眠呼吸率**：三个轻量数值卡，能补齐「身体状态」视角。
    - 前置：`XiaomiPaiSampleProvider`、`XiaomiHeartRateRestingSampleProvider` 的取数命令（走 `healthGet(subtype)` 系列）。

### 不建议加的

- **手环上做输入**（搜索、回复长文本）：Vela 的输入法体验很差，通知回复已经在系统层做了。
- **手环上画完整折线图/地图**：屏幕 336×480、无 GPU 加速，柱状够用，轨迹用手机渲染成图再传。
- **手环上存历史**：storage 有配额，跨天数据一律以手机为准。

---

## 三、协议要提前改的地方（做 B 批之前就必须定）

现在 `phone/PROTOCOL.md` 是 v2，单向、按类型分包。建议 v3 加四件事：

1. **双向**：手环 → 手机 `{"type":"cmd","action":"find_phone|dnd|measure_hr|open|focus_done","args":{...}}`，手机回 `{"type":"ack","id":"<cmd id>","ok":true,"data":{...}}`。
2. **版本与日期**：每条 payload 带 `v:3`、`day:"2026-01-01"`；手环收到 `day` 变化就清空当日缓存，避免今天显示昨天的碎片时间。
3. **时间基准**：所有时间戳仍用 epoch 毫秒，但手环冷启动后先用 `hello.ts` 校正一次本地时钟（手表时钟漂移会直接毁掉倒计时）。
4. **分片**：单条 8KB 上限不变，超过就 `{"type":"chunk","id":..,"i":0,"n":3,"data":"..."}` 分片传，接收端拼完再落盘。目前三份数据都远小于 8KB，但运动轨迹和 7 天曲线会用上。

---

## 四、顺手要修的三个坑

1. **跨日**：现在 `hours`/`totalMinutes` 只看 `date` 字段，没人校验；跨过零点首页还是昨天数据。
2. **离线队列**：手环 `pull` 时手机不在线，消息直接丢；应该让手机上线后主动推一次 `full`（现在靠页面重进时 pull，够用但不保险）。
3. **同一份数据两套口径**：手机端 `FocusStats` 用 UsageStatsManager 算碎片时间，而 shouhuan 自己也有活动数据；等接上以后要明确「碎片时间」只取一处，否则首页和手表数字会对不上。

---

## 五、排期建议

| 批次 | 内容 | 依赖 | 预估 |
|---|---|---|---|
| A | 健康页、睡眠页、天气卡、闹钟页、状态行 | 只改 `quickapp` + 手机端三个 `*Json` builder | 2~3 天 |
| B | 协议 v3 + 找手机 / 勿扰 / 补测 / 跳转 | 穿戴通道要先通（`WATCH_SDK_AVAILABLE`） | 3~4 天 |
| C | 运动页（含 GPS 缩略图）、PAI / 静息心率 / 呼吸率 | 手机端先补 `TYPE_SPORTS` 与 PAI 取数 | 5 天+ |

**判定标准**：A 批每加一页，`node tools/validate-payload.js` 要能校验它的样例负载；页面必须能在「关于 → 填入示例数据」里开出真实样子，不靠手机也能验收。
