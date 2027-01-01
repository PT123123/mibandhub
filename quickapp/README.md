# 腕上速览（小米手环 8 Pro 快应用）

把手机桌面组件的功能一个个搬到手环上。已搬上来三块：**碎片时间**、**股票**、**日程提醒**。
数据不在手环上算，全部由手机端推过来（`@system.interconnect`），手环只负责渲染 + 本地缓存。

## 现在有什么

- **首页**：大时钟 + 日期 + 连接状态；碎片时间卡、股票卡、日程卡（各点进详情）；「还能搬上来的组件」清单；底部「刷新数据 / 关于」。
- **碎片时间**：今日碎片总时长、段数、最长专注、解锁次数、平均段长；**24 小时分布柱状图**（手机端推 `hours`）；占用最多的应用条形图。
- **股票**：涨跌家数、一键按涨幅排序、最多 5 支、每支带近月迷你走势；涨红跌绿。
- **日程**：下一件事大字 + 倒计时 chip（30 秒自刷），后面 3 条时间线；数据来自手机端已有的日程存储。
- **关于**：包名、协议版本、通道状态、三份数据各自的时间戳、组件接入进度 —— 排查链路问题就看这一页。
  底下还有两个联调按钮：**填入示例数据**（手机端没接上时先看效果，数据来自 `scripts/demo.js`）、**清空**。

## 目录

```
quickapp/
├── package.json            # aiot-toolkit 构建脚本
├── .npmrc                  # 国内镜像
├── tools/
│   ├── build.ps1           # 一键：同步样式 → 语法体检 → 协议体检 → 打包
│   ├── inline-style.js     # 把 theme.css 内联进各页面（Vela 不支持 @import）
│   ├── check.js            # 秒级语法体检（JSON + <script> 能否编译）
│   ├── lint-ux.js          # Vela 兼容性挑刺（@import / 后代选择器 / em 单位 / 事件函数是否存在）
│   └── validate-payload.js # 手机端样例 ↔ 手环端字段对齐（防协议漂移）
├── src/
│   ├── manifest.json       # 包名 / 权限 / 路由（5 页）
│   ├── app.ux              # 入口，onCreate 建 interconnect 连接
│   ├── i18n/defaults.json
│   ├── common/
│   │   ├── scripts/feed.js      # 通道 + 缓存 + 订阅 + pull 节流
│   │   ├── scripts/format.js    # 分钟/涨跌/迷你走势/小时分布/相对时间
│   │   ├── scripts/widgets.js   # 组件注册表（决定首页清单和「待接入」）
│   │   ├── styles/theme.css     # 深色主题（336×480），改配色只改这里
│   │   └── logo.png
│   └── pages/
│       ├── home/home.ux         # 总览
│       ├── focus/focus.ux       # 碎片时间详情
│       ├── stock/stock.ux       # 行情
│       ├── schedule/schedule.ux # 日程 + 倒计时
│       └── about/about.ux       # 关于 / 自检
└── phone/                  # 手机端（数据上游）
    ├── PROTOCOL.md         # 协议 v2（focus / stock / schedule）
    ├── FocusStats.kt       # UsageStatsManager → 碎片时间
    ├── StockQuotes.kt      # 腾讯行情 → 报价 + 日 K
    ├── WatchFeedSender.kt  # 组包 + 穿戴 SDK 发送（骨架）
    ├── README.md           # 手机端怎么接
    └── sample-*.json       # 三份可直接对照的样例负载
```

## 构建

```powershell
# 一条命令搞定：内联样式 → 语法体检 → UX 兼容性 → 协议体检 → 打包
.\tools\build.ps1

# 或者手动五步
node tools/inline-style.js
node tools/check.js
node tools/lint-ux.js
node tools/validate-payload.js
node node_modules\aiot-toolkit\lib\bin.js build
```

`validate-payload.js` 会拿 `phone/sample-*.json` 走一遍手环端真实用到的格式化函数：
字段缺失、`hours` 不是 24 格、`spark` 超 30 点、单条超 8KB、`WatchFeedSender.kt` 改了字段名但样例没跟，都会直接报出来。
改协议或改手机端组包后先跑它，比装到表上快得多。

产物：`dist/com.mibandhub.app.debug.<version>.rpk`（约 51KB）。
正式包：`node node_modules\aiot-toolkit\lib\bin.js release`，需要 `sign/` 下的证书。

> 也支持 AIoT-IDE（Vela JS 应用 IDE）打开 `quickapp/` → 安装依赖 → 运行/打包，效果等价。

## 签名：必须和手机 App 一致

interconnect 的硬约束：**快应用 `manifest.package` 必须等于手机端 APK 的 `applicationId`，且签名必须同一把 key**。
本工程 `manifest.package` 已设为 `com.mibandhub.app`（shouhuan 的 applicationId）。
把 shouhuan 用的 keystore 转成 pem 放进 `sign/`：

```bash
# 口令按提示输入，别写进仓库
keytool -importkeystore -srckeystore <你的 keystore 路径> \
  -destkeystore debug.p12 -srcstoretype jks -deststoretype pkcs12

openssl pkcs12 -in debug.p12 -nocerts -nodes -out sign/private.pem
openssl pkcs12 -in debug.p12 -clcerts -nokeys -out sign/certificate.pem
```

`aiot-toolkit` 打包时会优先用 `sign/private.pem` + `sign/certificate.pem`，没有才退回内置测试证书。
`sign/` 是私钥，已在 `.gitignore` 排除，**不要提交**。

## 安装到表上

- `dist/*.debug.rpk` → 小米运动健康里的三方应用调试页安装（社区工具 `oryonatan/xiaomi-band-development` 就是用 ADB 拉起 `com.xiaomi.wearable` 的 `ThirdAppDebugFragment` 自动填包名安装）。
- 或者用 OronBox / MiWearBridge 把 rpk 推进去。

## 加一个新组件（以「睡眠」为例）

1. `src/common/scripts/widgets.js`：把那条目的 `status` 从 `planned` 改成 `ready`（或先 `wip`），`page` 填页面路径。
2. `src/pages/<name>/<name>.ux`：照样板写页面，样式块跑 `node tools/inline-style.js` 生成。
3. `src/manifest.json`：`router.pages` 里加一条。
4. `phone/PROTOCOL.md` 加新 `type`，手机端组包推送，`feed.js` 里加一个分支 + 一份 storage 缓存键。
5. 首页那张卡片的入口、`about` 页的进度会自动跟着注册表变。

## 手机端

见 `phone/README.md`。一句话：手机端算好数据 → `WatchFeedSender` 组包 → 穿戴 SDK 发出；
手环 `feed.js` 收到即写 storage 并刷新页面，冷启动先显示上次缓存。

后面还能加什么、按什么顺序加，见 [ROADMAP.md](ROADMAP.md)。
