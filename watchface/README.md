# 表盘设计工作台

自己设计 Mi Band 5 表盘的独立工作区。所有工具已装好，打开即用。

当前成品：`output/my-daily-face.bin`（538.2 KB，ID `0x4D590002`，CRC32 `3d67f941`），
`wfjs readBin` 往返校验通过，组件：`Background / Time / Date / Weather / Status / Battery / Alarm`。

## 需求对照与实现

| 需求 | 状态 | 表盘数据块 |
|---|---|---|
| 电量（横向指示） | ✅ 动态 | `Battery.BatteryIcon` 9 帧画成横向填充条 + `Battery.BatteryText` 百分比 |
| 蓝牙连接与否 | ✅ 动态 | `Status.Bluetooth` On/Off 两张图 |
| 时间 24 小时制、左右排一行 | ✅ 动态 | `Time.Hours` + `Time.Minutes` 同排（24/12 小时制由手环系统设置决定，表盘显示 0–23） |
| 星期几、日期、月份 | ✅ 动态 | `Date.ENWeekDays` / `Date.CNWeekDays`（两个槽指向同一组中文图，真机只认 EN 槽）+ `Date.MonthAndDayAndYear.Separate` |
| 天气指示（阴天等） | ✅ 动态 | `Weather.Icon.CustomIcon` 26 帧，索引顺序沿用真机验证表盘 |
| 当前气温 | ✅ 动态 | `Weather.Temperature.Current`（含负号、° 后缀） |
| 最高温 / 最低温 | ✅ 动态 | `Weather.Temperature.Today.Separate.Day` / `Night`（固件只有「白天/夜间温度」，通常对应最高/最低） |
| 昨天睡觉 / 今天起床时间 | ✅ 借槽动态（已接 App） | `Time.SunsetTimeNumber`（昨睡）+ `Time.SunriseTimeNumber`（今起），见下方说明 |

### 睡眠时间为什么用「借槽」

`node_modules/watchface-js/dist/watchFaceBinTools/models/fileTypes/UIHH_MIBAND.json`
是 Mi Band 5 表盘支持的全量参数表，里面**没有 Sleep / 入睡 / 起床字段**。
天气、时间、步数、电量、蓝牙是手环固件自己维护的实时状态，渲染表盘时按参数表槽位填图；
睡眠则只在同步时把原始分钟样本传给手机，由 App 侧（`proto/ActivitySync.kt`，见 `docs/sleep-sync.md`）
解析成睡眠夜，**固件没有把睡眠结果回灌给表盘渲染器的槽位**。

因此采用「借槽」——**不占用任何天气温度/图标/高低温**，改借两个低频时间槽：

| 显示 | 借用的槽位 | 原本含义 | 更新频率 |
|---|---|---|---|
| 昨睡 `23:30` | `Time.SunsetTimeNumber` + `SunsetTimeDelimiterImageIndex` | 日落时间（HH:MM） | 随日出/日落报文更新 |
| 今起 `07:10` | `Time.SunriseTimeNumber` + `SunriseTimeDelimiterImageIndex` | 日出时间（HH:MM） | 与昨睡同一条报文，一次写入 |

**App 侧已接好**（`proto/SleepSlotBridge.kt` + `service/SleepSlotBridgeManager.kt`）：
- 每次睡眠同步落库后，把最新一夜的 `bedMinutes` / `wakeMinutes` 写进日落槽和日出槽；
- 天气同步下发后、认证重连后各补写一次，防止日出/日落字段被天气报文覆盖；
- 旧版借的 9 号闹钟槽会被写一条 disabled 报文关掉，不再每天振动；
- 设备页新增「表盘睡眠借槽」开关（默认开），关掉即停止写入。

风险提示：
- 借 `SunsetTimeNumber` / `SunriseTimeNumber` 会让手环「日出日落」页的日出/日落显示起床/昨睡时间；
- 若不想借槽，把 `config.json` 里 `"sleepViaBorrowedSlots": false` + `"steps": true` 即可切回步数，同时关掉 App 里的开关。

## 目录

| 路径 | 用途 |
|---|---|
| `config.json` | **主要改这里**：配色、字号、元素坐标、表盘 ID、预览内容、借槽开关 |
| `design/` | 126×294 空白画布、透明参考线、1:1 带安全区底图、3× 布局标注图、13 组配色板 |
| `design/weather_icons/` | 旧参考：Digital Codex 的 26 帧 16×16（**顺序与固件枚举对不上，已停用**） |
| `tools/weather_icons.py` | 现用天气图标生成器：按固件 `WeatherCondition` 枚举顺序自绘 26 帧 30×30 |
| `src/` | 表盘素材 `0.png`~`122.png` + `watchface.json`，可直接用设计软件改 |
| `output/` | 打好的 `.bin` 和预览 `.png` |
| `tools/build.py` | 一键：生成素材 → 打包 → 补丁唯一 ID → 615KB 检查 → `readBin` 往返校验 |
| `tools/inspect.py` | 解包 / 检查任意 `.bin`（头、ID、CRC、体积、素材与组件） |
| `tools/make_canvas.py` | 重新生成 `design/` 下的画布与参考图 |
| `tools/preview.html` | 浏览器实时预览台：加载 `src/` 后任意调时间/天气/电量/蓝牙/昨睡今起 |
| `refs/digital-codex/extracted/` | 解包好的参考表盘（本地参考，已 gitignore） |
| `node_modules/` | 已安装 `watchface-js`（`wfjs` CLI） |

## 开工方式

```bash
python tools/build.py                 # 改完 config.json 后全流程重出
python tools/build.py --assets-only   # 只生成 src/ 素材与布局
python tools/build.py --pack-only     # 手工改过 src/*.png 后只打包
python tools/inspect.py               # 检查 output/ 下所有 .bin
```

打开 `tools/preview.html`，点「载入示例表盘」或「选择 src 文件夹」，即可实时改时间、天气类型、气温、电量、蓝牙、昨睡今起看效果。

### 改装现成表盘（App 内置）

App 的「我的表盘」现在只保留 **我的日常表盘 + 三张改装现成表盘**：

| 文件 | 来源 | 改法 |
|---|---|---|
| `assets/watchfaces/mint-minimal.bin` | 原薄荷极简 | 沿用薄荷配色/字体/双行时间，去掉步数，加星期/天气/昨睡今起；`configs/mint-minimal.json` |
| `assets/watchfaces/amber-minimal.bin` | 原琥珀极简 | 同上，琥珀配色/Consolas；`configs/amber-minimal.json` |
| `assets/watchfaces/digital-codex.bin` | Digital Codex | 删 Activity/Alarm，挪星期，底部两行加睡眠；日数字段另起 94..103，天气图标换成固件枚举顺序；`tools/build_digital_codex.py` |

```bash
python tools/build.py --config configs/mint-minimal.json
python tools/build.py --config configs/amber-minimal.json
python tools/build_digital_codex.py
```

### 风格变体（工作台实验，不进 App）

`tools/make_variant_configs.py` 从 `config.json` 克隆出 8 套变体：配色、字体、
背景、**版式**都可以单独覆盖。其中两张是真的换了区块位置：

| 配置 | 名字 | 风格 | ID |
|---|---|---|---|
| `configs/terminal-green.json` | 终端绿 | **双行时间（上时下分）** + Consolas + 绿色扫描线 | `0x4D590003` |
| `configs/amber-night.json` | 琥珀夜 | 琥珀渐变 + Bahnschrift | `0x4D590004` |
| `configs/minimal-white.json` | 极简白 | 黑白灰，无强调色 | `0x4D590005` |
| `configs/purple-night.json` | 紫夜 | 紫色渐变 + Bahnschrift | `0x4D590006` |
| `configs/ocean-night.json` | 深海 | **日期在上 + 双行时间居中** + 蓝色渐变 | `0x4D590007` |
| `configs/sakura.json` | 樱花 | 粉色渐变 + Bahnschrift | `0x4D590008` |
| `configs/graphite.json` | 石墨 | 点阵背景 + 黑白灰 | `0x4D590009` |
| `configs/gold.json` | 暗金 | 金色渐变 + Bahnschrift | `0x4D59000A` |

```bash
python tools/make_variant_configs.py
python tools/build.py --config configs/terminal-green.json
```

版式覆盖靠 `layout`（各区块坐标）+ `dividers` / `timeColon` / `dateDot` /
`rangeSep` 这四组背景点缀坐标；双行时间把 `timeColon` 设成 `null` 即可。
每张都会写到 `output/<name>.bin` 和 `output/<name>_preview.png`。这 8 张纯配色/字体变体
只留在工作台实验，**不再打进 App**；App 里只放上面三张改装现成表盘 + 我的日常表盘。

## 素材编号（固定，手工替换 PNG 时保持编号与尺寸）

| 编号 | 内容 | 尺寸 |
|---|---|---|
| `0`–`9` | 时间「时」数字 0-9（Impact 88，纵向拉伸） | 28×94 |
| `10`–`19` | 时间「分」数字 0-9（同上） | 28×94 |
| `20`–`29` | 日期「月」数字 0-9 | 17×20 |
| `30`–`39` | 日期「日」数字 0-9 | 17×20 |
| `40`–`49` | 当前气温数字 0-9 | 16×20 |
| `50`–`59` | 最低温数字 0-9（冷色） | 12×14 |
| `60`–`69` | 最高温数字 0-9（暖色） | 12×14 |
| `70`–`79` | 电量数字 0-9 | 15×18 |
| `80`–`89` | 昨睡数字 0-9 | 14×18 |
| `90`–`99` | 今起数字 0-9 | 14×18 |
| `100`–`106` | 中文星期 周一..周日 | 28×18 |
| `107`–`132` | 天气图标 26 帧（自绘，按固件 WeatherCondition 顺序） | 26×26 |
| `133`–`141` | 横向电量条 9 帧 | 24×9 |
| `142`–`143` | 蓝牙 ON / OFF | 16×16 |
| `144` / `145` / `146` | `%` / `°` / `-` | 10×14 / 5×5 / 5×7 |
| `147` / `148` | 背景 / 内嵌预览图 | 126×294 |
| `149` | `:` 冒号分隔符 | 4×18 |
| `150`–`152` | 闹钟图标 ON / OFF / NoData（当前布局不用） | 12×12 |
| `153`–`162` | 步数数字 0-9（备用） | 25×30 |
| `163` | 1×1 不透明黑（备用占位，当前布局不用） | 1×1 |

字体尺寸均按实际 `textbbox` 留了 2px 以上余量，避免字形被素材框裁边；三组极端值压测（23:59 / 00:00 / 08:08、-99°、100%、23:59 睡眠）安全区外 0 个越界像素。

同一数字条内 10 张图必须同尺寸；PNG 透明通道有效；alpha 反相由 `wfjs` 处理。

## 规格速查（详见 `docs/watchface.md`）

- 屏幕 **126×294**，容器 **UIHH** `.bin`，上限 **615 KB**
- 表盘 ID 在文件头 **offset 18..21**（小端 u32），下发选槽命令 `39 00 00 ff ff ff` + 这 4 字节。`config.json` 默认 `0x4D590002`（"MY"），与市场 `0x4D4Bxxxx` 不冲突；**每换一张表盘必须换 ID**，否则互相覆盖
- 下发到手环：App 表盘页已支持「本地导入 `.bin`」——直接选 `output/my-daily-face.bin` 下发即可（502.1 KB < 615 KB 上限）；这张 + 薄荷/琥珀/Digital 三张改装版都在 App 的「我的表盘」里（`app/src/main/assets/watchfaces/`）

## 真机踩过的坑（2026-12-24）

| 现象 | 根因 | 修法 |
|---|---|---|
| 时间只剩一个 `0` | `Time.Hours/Minutes` 的 `ImagesCount` 没传，默认 1；手环越界位直接不画，只有值为 0 的那位画得出来 | 四个数字槽都显式 `ImagesCount: 10` |
| 只剩分钟、小时整段空白 | Hours / Minutes 共用一个 `ImageIndex` 素材段，真机只画得出一边 | 每个数字槽各占一段独立素材（见上方编号表） |
| 星期不显示 | Mi Band 5 固件不渲染 `CNWeekDays`；同时写 CN + EN 时 EN 槽也可能被顶掉 | 只写 `ENWeekDays`，素材用中文星期图 |
| 天气图标和天气对不上（毛毛雨显示成扬沙/漏斗） | 用的 Digital Codex 图标顺序是作者私有的，和固件 `WeatherCondition` 枚举顺序不一致 | 按固件枚举顺序自绘 26 帧，见 `tools/weather_icons.py` |
| 天气图标画歪/像缺一块 | 图标套了 24×24 透明画布，且缺 `Position1/Position2` | 30×30 原图 + 两个 Position 坐标 |
| 星期顶部被切一点、时间下方留白多 | 星期图只有 16px 高、字形贴边；时间字号 42 偏小且靠上 | 星期图改 28×18 留边，时间改 Impact 50 / 28×46 并在区块内居中 |
| 屏幕四周像有一圈框、没铺满 | 背景是近黑色 + 画了 2px 内缩圆角描边 | 纯黑满屏底色，去掉外框，分隔线铺满整宽 |


## 依赖

已备齐：`watchface-js 0.5.0`（本地 `node_modules`）、Pillow 12.3（本机 `~/.workbuddy/binaries/python/envs/default`，脚本自动切换）。
换机器时：`npm i watchface-js` + `pip install Pillow`。
