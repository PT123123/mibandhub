# 腕上速览（小米手环 8 Pro 快应用）

把手机桌面组件的两块内容搬到手环上：**碎片时间**、**股票**。
数据不在手环上算，全部由手机端推过来（`@system.interconnect` 通道），手环只负责渲染 + 本地缓存。

## 目录

```
quickapp/
├── package.json           # Vela 工程（AIoT-IDE 会补依赖）
├── .npmrc                 # 国内镜像，npm i 卡住时用
└── src/
    ├── manifest.json      # 包名 / 权限 / 路由
    ├── app.ux             # 应用入口，onCreate 建 interconnect 连接
    ├── i18n/defaults.json
    ├── common/
    │   ├── scripts/feed.js    # 手机↔手环数据通道 + storage 缓存 + 订阅
    │   ├── scripts/format.js  # 分钟/涨跌/迷你走势格式化
    │   └── styles/theme.css   # 深色主题（336×480）
    └── pages/
        ├── home/home.ux       # 总览：两张卡片
        ├── focus/focus.ux     # 碎片时间详情
        └── stock/stock.ux     # 股票行情
```

## 构建

1. 用 **AIoT-IDE**（小米 Vela JS 应用 IDE）打开 `quickapp/` 目录，右侧向导点「安装项目依赖」。
   `npm i` 卡住就在项目根放 `.npmrc`（已放）：`registry=https://registry.npmmirror.com/`。
2. 「运行/调试」选模拟器 → 预览；「打包」→ `dist/*.debug.rpk`，`build/` 出编译后的 js。
3. 正式包点「发布」，会在 `sign/` 生成 `private.pem` + `certificate.pem`，产出 `dist/*.release.rpk`。

命令行等价物（装了依赖后）：

```bash
npm i
npx aiot-toolkit build            # debug 包
npx aiot-toolkit build --release  # 需要 sign/ 下的证书
```

## 签名：必须和手机 App 一致

interconnect 的硬约束（Vela 官方文档）：**快应用 `manifest.package` 必须等于手机端 APK 的 `applicationId`，且签名必须同一把 key**。
本工程 `manifest.package` 已设为 `com.mibandhub.app`，即 shouhuan 的 applicationId。
把 shouhuan 用的 keystore 转成 pem 放进 `sign/`：

```bash
# 口令按提示输入，别写进仓库
keytool -importkeystore -srckeystore <你的 keystore 路径> \
  -destkeystore debug.p12 -srcstoretype jks -deststoretype pkcs12

# 拆成 IDE 要的两个文件
openssl pkcs12 -in debug.p12 -nocerts -nodes -out sign/private.pem
openssl pkcs12 -in debug.p12 -clcerts -nokeys -out sign/certificate.pem
```

`sign/` 里是私钥，已在 `.gitignore` 里排除，**不要提交**。

## 安装到表上

- `dist/*.debug.rpk` → 小米运动健康里的三方应用调试页安装（社区工具 `oryonatan/xiaomi-band-development` 的 `deploy.sh` 就是用 ADB 拉起 `com.xiaomi.wearable` 的 `ThirdAppDebugFragment` 自动填包名安装；需要手机连 ADB + 运动健康已配对手环）。
- 或者用你已经在用的 OronBox / MiWearBridge 把 rpk 推进去。

## 手机端

见 `phone/PROTOCOL.md`（消息格式）和 `phone/WatchFeedSender.kt`（发送端骨架）。
手机端要做的事只有两件：把「碎片时间」「股票」两个组件当前的数据序列化成 JSON，通过穿戴通道发出去；
手环端 `feed.js` 收到后写缓存并刷新页面，冷启动也能先显示上次的缓存。
