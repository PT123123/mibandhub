# 手机 ↔ 手环 数据协议 v1

通道：小米穿戴 interconnect（手环端 `@system.interconnect`，手机端穿戴 SDK 的 message 通道）。
编码：**UTF-8 的 JSON 文本**。手机端先 `json.toString().getBytes(UTF_8)`，手环端按字符串解析（`feed.js` 里对 ArrayBuffer/Uint8Array 也做了兜底）。

## 手机 → 手环

### hello（可选，上线握手）
```json
{ "type": "hello", "app": "com.mibandhub.app", "ts": 1798720000000 }
```
手环收到后把状态标成「已连接」。

### focus（碎片时间快照）
```json
{
  "type": "focus",
  "data": {
    "date": "12-31",
    "totalMinutes": 86,
    "fragments": 14,
    "longestMinutes": 21,
    "unlockCount": 57,
    "topApps": [
      { "name": "微信", "minutes": 32 },
      { "name": "Chrome", "minutes": 18 }
    ]
  }
}
```
字段都可缺省，手环会显示 `--`；`topApps` 最多取前 4 个画条。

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
- `spark` 是近 N 日收盘价原始数组，手环端 `format.sparkBars()` 会归一化成柱高，取最后 20 根。
- 涨跌颜色按 A 股习惯：`pct > 0` 红、`< 0` 绿。
- 最多展示 5 支。

### full（一次推全量）
```json
{ "type": "full", "focus": { ...focus.data... }, "stock": { ...stock.data... } }
```

## 手环 → 手机

### pull（请求数据）
```json
{ "type": "pull", "what": "all", "ts": 1798720000000 }
```
`what` 取 `all` / `focus` / `stock`。手环每次进入页面都会发一次，手机端收到就回对应快照。

## 约定

1. 手机端只推**已经算好的展示数据**，不要把手环当客户端去联网。
2. 手环端每次收到就写 `@system.storage`（`feed.focus` / `feed.stock`），冷启动先读缓存再等新数据。
3. 单条消息控制在 8KB 内，`spark` 最多 30 个点，够画迷你走势。
4. 增量更新可以只推变化的那一个 `type`，不必每次 `full`。
