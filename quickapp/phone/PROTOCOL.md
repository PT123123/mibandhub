# 手机 ↔ 手环 数据协议 v2

通道：小米穿戴 interconnect（手环端 `@system.interconnect`，手机端穿戴 SDK 的 message 通道）。
编码：**UTF-8 的 JSON 文本**。手机端先 `json.toString().getBytes(UTF_8)`，手环端按字符串解析（`feed.js` 里对 ArrayBuffer/Uint8Array 也做了兜底）。

v1 → v2 的唯一变化：`focus.data.hours`（24 个小时格的碎片分钟数组）。旧版手机端不推这个字段，手环只是不画分布图，其余照旧。

## 手机 → 手环

### hello（可选，上线握手）
```json
{ "type": "hello", "app": "com.mibandhub.app", "ts": 1798720000000 }
```
手环收到后把状态标成「已连接」，首页右上角点亮。

### focus（碎片时间快照）
```json
{
  "type": "focus",
  "data": {
    "date": "01-01",
    "totalMinutes": 86,
    "fragments": 14,
    "longestMinutes": 21,
    "unlockCount": 57,
    "hours": [0,0,0,0,0,0,0,3,6,12,8,0,0,4,9,15,11,7,5,3,0,0,0,0],
    "topApps": [
      { "name": "微信", "minutes": 32 },
      { "name": "Chrome", "minutes": 18 }
    ]
  }
}
```
- 字段都可缺省，手环显示 `--`；`topApps` 最多画前 4 条。
- `hours` 长度为 24，单位分钟；缺失时详情页只显示「手机端这版还没带小时分布」。
- 全部由手机端 `FocusStats.collect()` 算好，手环不做二次统计。

### stock（行情快照）
```json
{
  "type": "stock",
  "data": {
    "time": "15:00",
    "updatedAt": 1798720000000,
    "items": [
      {
        "code": "hk00700",
        "name": "腾讯控股",
        "price": 380.2,
        "digits": 2,
        "pct": 0.32,
        "change": 1.2,
        "spark": [372.1, 375.8, 380.2]
      }
    ]
  }
}
```
- `spark` 是近 N 日收盘价原始数组，手环端 `format.sparkBars()` 归一化成柱高，取最后 18 根。
- 涨跌颜色按 A 股习惯：`pct > 0` 红、`< 0` 绿。
- 最多展示 5 支；`digits` 决定小数位（腾讯接口原始字符串的小数位直接透传即可）。

### full（一次推全量）
```json
{ "type": "full", "focus": { ...focus.data... }, "stock": { ...stock.data... }, "schedule": { ...schedule.data... } }
```

## 日程（schedule）

```json
{
  "type": "schedule",
  "data": {
    "date": "01-01",
    "updatedAt": 1798780800000,
    "items": [
      { "title": "周会 · 迭代评审", "start": 1798784400000, "end": 1798786200000, "allDay": false }
    ]
  }
}
```
- `start` / `end` 是 **epoch 毫秒**，手环用本地时钟算倒计时（「29 分钟后」），所以两端时钟要准。
- `allDay: true` 的条目时间列显示「全天」，且一直视为「还没过」。
- 最多推今天的条目；手环这边列表只画 3 条，首页卡片显示最近的一条 + 倒计时。
- 数据源就用 shouhuan 里已有的日程（Schedule 19 那套存储），不需要重新抓系统日历。

## 手环 → 手机

### pull（请求数据）
```json
{ "type": "pull", "what": "all", "ts": 1798720000000 }
```
`what` 取 `all` / `focus` / `stock`。手环进入页面、点「刷新数据」都会发；手环端做了 3 秒节流，手机端不用再防抖。

## 约定

1. 手机端只推**已经算好的展示数据**，手环不联网。
2. 手环每次收到就写 `@system.storage`（`feed.focus` / `feed.stock`），冷启动先读缓存再等新数据。
3. 单条消息控制在 8KB 内，`spark` 最多 30 个点，够画迷你走势。
4. 增量更新可以只推变化的那一个 `type`，不必每次 `full`。
5. 字段只增不改：加新字段时手环端用 `xxx || 默认值` 兜底，旧手环不会崩。
