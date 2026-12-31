# 手机端（数据上游）

手环只渲染，所有数字都在手机这边算好再推过去。四个文件的分工：

| 文件 | 干什么 | 要不要进 shouhuan 的 Gradle 构建 |
| --- | --- | --- |
| `PROTOCOL.md` | 消息格式（v2），两端共同的契约 | — |
| `FocusStats.kt` | 用 `UsageStatsManager` 算「碎片时间」 | 可以，纯系统 API |
| `StockQuotes.kt` | 腾讯公开行情，实时快照 + 日 K | 可以，只用 `HttpURLConnection` |
| `WatchFeedSender.kt` | 组包 + 通过穿戴 SDK 发出去 | 接上 SDK 之后再进 |

## 跑通顺序

1. **先只验数据**（不碰手环）：
   ```kotlin
   val focus = FocusStats.collect(context)
   Log.d("feed", WatchFeedSender.focusJson(
       focus!!.date, focus.totalMinutes, focus.fragments,
       focus.longestMinutes, focus.unlockCount,
       focus.topApps.map { it.label to it.minutes }, focus.hours
   ).toString(2))
   ```
   跟 `sample-focus.json` 对一下字段名，能对上就说明协议没跑偏。

2. **再验通道**：把 SDK 的 aar 放进 `app/libs/`，`WatchFeedSender.WATCH_SDK_AVAILABLE` 改 `true`，补三处 TODO（节点回调 / 消息监听 / `sendMessage`），然后在手机端设置页放个「立刻同步到手环」按钮调 `pushSnapshot(context, codes)`。

3. **手环侧自检**：表上打开「关于」页，能看到「已连接手机」和两个数据的时间戳，就说明整条链路通了。

## 权限

- `PACKAGE_USAGE_STATS`：设置 → 应用 → 特殊权限 → 使用情况访问。没有这个权限 `FocusStats.collect()` 返回 `null`，手环保持旧数据不变（不会显示一堆 0 误导人）。
- 网络：`StockQuotes` 打腾讯接口，需要 INTERNET（shouhuan 本来就有）。
- 不需要任何读短信/读通知的权限。

## 口径可以自己调

`FocusStats` 顶部三个常量就是全部「算法」：

- `GAP_MS = 60_000`：两次使用间隔小于 1 分钟算同一段
- `FRAGMENT_MAX_MIN = 15`：段长 ≤ 15 分钟算「碎片」，更长的算整块专注
- `TOP_APPS = 6`：取占用最多的 6 个应用（手环只画前 4 条）

觉得手环上的数字和手机自带统计对不上，先看这三个值和自家口径的差异，别怀疑通道。

## 股票代码

`StockQuotes.fetch(listOf("hk00700", "hkHSI", "sh600519"))`：`hk` 港股、`sh`/`sz` A 股、`us` 美股；指数大小写敏感（恒指是 `hkHSI`）。自选列表跟着手机上 stockbuddy 的那份走即可，`StockStore` 里已经有代码字段。
