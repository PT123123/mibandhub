# 天气同步（手环天气页）

## 为什么手环一直显示「连接 APP 更新天气」

Mi Band 5 没有独立的天气特征，天气完全靠手机推。手环收不到就显示这句提示。
本项目的天气实现原先只有「菜单/快捷方式里的天气入口」（`BandSettings.WEATHER`），
没有任何下发协议 —— 所以手环的天气页永远停在初始提示。

现在补上了完整链路：**取天气 → 编码 → 认证后经 chunked 通道下发**，
默认开、约每 30 分钟刷新，设备页「数据同步 → 天气」可手动更新或手填城市。

## 协议

来源：Gadgetbridge `HuamiSupport.onSendWeather`（MB5 走 `supportsConditionString = true`
分支，`characteristicChunked != null` → `writeToChunkedOld(type = 1)`）。
与通知共用 chunked 特征 `00000020-0000-3512-2118-0009af100700`，子类型 **1**。

一次下发四条报文（小端）：

| 命令 | 长度 | 布局 |
|---|---|---|
| `0x02` 当前天气 | 8 + 描述 + 1 | `02` `时间戳 u32` `时区×4 i8` `天气码 u8` `当前温度 i8` `描述 UTF-8` `00` |
| `0x04` 空气质量 | 8 + 5 + 1 | `04` `时间戳` `时区×4` `AQI i16 = -1` `"(n/a)"` `00` |
| `0x01` 预报 | 7 + Σ(5+描述) | `01` `时间戳` `时区×4` `天数`，每天 `天气码 ×2` `最高 i8` `最低 i8` `描述` `00` |
| `0x08` 城市 | 2 + 城市 + 1 | `08` `城市 UTF-8` `00` |

关键细节：

- **时区单位是 15 分钟**：东八区 = `8 × 4 = 32`（GB 先按整小时截断）。
- **温度是摄氏度单字节有符号数**（-128..127）。
- **预报第 0 天是今天**，用当前天气码与今日高低温；之后最多 6 天。
  每天的天气码写两遍（GB 原样行为）。
- **天气码是华米私有枚举**（0 晴 / 1 少云 / 2 阴 / 7 小雨 … / 18 雾 / 19 毛毛雨），
  不是 WMO 码。`Weather.fromWmoCode` 负责从 Open-Meteo 的 WMO 码映射。
- **描述发中文**（手环中文固件直接显示），单条按 UTF-8 截断，不会劈开多字节字符。
- 四条报文之间停 60 ms、分块之间停 30 ms —— 和通知一样，给固件重组缓冲留时间。

## 数据源

`data/WeatherRepository.kt`，不需要任何 API key：

| 用途 | 接口 |
|---|---|
| 天气 + 7 天预报 | `https://api.open-meteo.com/v1/forecast?...&timezone=auto&forecast_days=7` |
| 手填城市 → 坐标 | `https://geocoding-api.open-meteo.com/v1/search`（GeoNames，支持中文） |
| 自动定位（主） | `http://ip-api.com/json/?lang=zh-CN&fields=...`（直接给城市 + 经纬度） |
| 自动定位（备） | `https://api.vore.top/api/IPdata`（国内可用，只给城市名，再走地理编码） |

定位刻意**不申请系统定位权限**：天气只要城市级精度，按网络出口 IP 定位在平板上
实测能落到城市；手填城市可覆盖 IP 归属地不准的情况。IP 定位结果在进程内缓存 1 小时。

## 触发与状态

- `BandService` 认证通过、推完手环设置后推一次；
- 前台服务每分钟 tick 里检查，`WeatherSyncManager` 内部按 30 分钟去抖；
- 活动数据大批量同步（`session.syncBusy`）时自动让路；
- 设备页「立即更新天气」`force = true`，跳过时间窗；
- 成功摘要与时间落在 `BandPrefs`（`weather_last_summary` / `weather_last_at`），
  冷启动也能显示；开关 `weather_sync_enabled`、手填城市 `weather_city`。

## 验证

logcat 过滤 `WeatherSync` / `BandSession`，连上手环后应看到：

```
WeatherSync: 天气同步完成：广州 18°C 阴
BandSession: 天气下发 -> 广州 18°C 阴，共 4 条报文
BandSession:   当前天气：12 字节分 1 包
...
BandSession: 天气下发完成（4 条报文全部写入）
```

协议没有 ACK —— 写入成功不等于手环一定刷新了页面。以手环天气页实际显示为准。
