#!/usr/bin/env node
/**
 * 协议体检：手环端读的字段，手机端必须原样给出。
 *
 * 三件事一起查：
 *   1. phone/sample-*.json 符不符合 PROTOCOL.md v2 的字段/范围/体积约束；
 *   2. WatchFeedSender.kt 里组包用的 key 有没有漏（防手机端改了字段名手环端读不到）；
 *   3. 用页面真实用到的 format.js 函数跑一遍样例，看会不会算出 NaN / 空串。
 *
 * 用法：node tools/validate-payload.js     出错退出码 1
 */
const fs = require('fs')
const path = require('path')

const ROOT = path.join(__dirname, '..')
const errors = []
const warns = []
const oks = []

function ok(msg) { oks.push(msg) }
function bad(msg) { errors.push(msg) }
function warn(msg) { warns.push(msg) }

function readJson(name) {
  const p = path.join(ROOT, 'phone', name)
  if (!fs.existsSync(p)) {
    bad(`缺少 ${name}`)
    return null
  }
  let payload
  try {
    payload = JSON.parse(fs.readFileSync(p, 'utf8'))
  } catch (e) {
    bad(`${name} 不是合法 JSON：${e.message}`)
    return null
  }
  // 样例存的是完整消息（{type, data}），体检只关心 data 那一层
  if (payload && payload.data && typeof payload.data === 'object') {
    const expect = name.replace('sample-', '').replace('.json', '')
    if (payload.type !== expect) bad(`${name} 的 type 是 ${payload.type}，应为 ${expect}`)
    return payload.data
  }
  return payload
}

// ---------- 1. 字段与范围 ----------

const isNum = (v) => typeof v === 'number' && isFinite(v)

function need(obj, key, label, check, hint) {
  if (!(key in obj)) {
    bad(`${label} 缺字段 ${key}${hint ? '（' + hint + '）' : ''}`)
    return false
  }
  if (!check(obj[key])) {
    bad(`${label} 字段 ${key} 取值不合法：${JSON.stringify(obj[key])}${hint ? '（' + hint + '）' : ''}`)
    return false
  }
  return true
}

function checkFocus(d) {
  const L = 'focus'
  need(d, 'date', L, (v) => typeof v === 'string' && /^(\d{4}-)?\d{2}-\d{2}$/.test(v), 'MM-DD 或 YYYY-MM-DD')
  need(d, 'totalMinutes', L, (v) => isNum(v) && v >= 0 && v <= 1440, '0~1440')
  need(d, 'fragments', L, (v) => isNum(v) && v >= 0)
  need(d, 'longestMinutes', L, (v) => isNum(v) && v >= 0)
  if ('unlockCount' in d) {
    need(d, 'unlockCount', L, (v) => isNum(v) && v >= 0)
  }
  if (isNum(d.totalMinutes) && isNum(d.longestMinutes) && d.longestMinutes > d.totalMinutes) {
    warn(`focus.longestMinutes(${d.longestMinutes}) 大于 totalMinutes(${d.totalMinutes})，确认口径是否有意为之`)
  }
  if ('hours' in d) {
    const h = d.hours
    if (!Array.isArray(h) || h.length !== 24) {
      bad(`focus.hours 必须是长度 24 的数组，实际 ${Array.isArray(h) ? h.length : typeof h}`)
    } else if (!h.every((v) => isNum(v) && v >= 0 && v <= 60)) {
      bad('focus.hours 里存在非数字或越界值（每小时 0~60 分钟）')
    } else {
      const sum = h.reduce((a, b) => a + b, 0)
      ok(`focus.hours 24 格齐全，合计 ${sum} 分钟`)
      if (isNum(d.totalMinutes) && Math.abs(sum - d.totalMinutes) > 5) {
        warn(`focus.hours 合计 ${sum} 与 totalMinutes ${d.totalMinutes} 相差较大`)
      }
    }
  } else {
    warn('focus 没带 hours，手环端 24 小时分布图会走空态')
  }
  if (need(d, 'topApps', L, Array.isArray)) {
    if (d.topApps.length > 6) bad(`focus.topApps 最多 6 条，实际 ${d.topApps.length}`)
    d.topApps.forEach((a, i) => {
      if (typeof a.name !== 'string' || !a.name) bad(`focus.topApps[${i}].name 为空`)
      if (!isNum(a.minutes)) bad(`focus.topApps[${i}].minutes 不是数字`)
    })
  }
}

function checkStock(d) {
  const L = 'stock'
  need(d, 'time', L, (v) => typeof v === 'string' && v.length > 0)
  need(d, 'updatedAt', L, (v) => isNum(v) && v > 1000000000000, 'epoch 毫秒')
  if (need(d, 'items', L, Array.isArray)) {
    if (d.items.length > 5) bad(`stock.items 最多 5 条（手环只画 5 支），实际 ${d.items.length}`)
    d.items.forEach((it, i) => {
      const at = `stock.items[${i}]`
      if (typeof it.code !== 'string' || !/^(sh|sz|hk|us)[A-Za-z0-9]+$/.test(it.code)) {
        bad(`${at}.code 不符合 sh/sz/hk/us 前缀规则：${it.code}`)
      }
      if (typeof it.name !== 'string' || !it.name) bad(`${at}.name 为空`)
      if (!isNum(it.price)) bad(`${at}.price 不是数字`)
      if (!isNum(it.digits) || it.digits < 0 || it.digits > 4) bad(`${at}.digits 应在 0~4`)
      if (!isNum(it.pct) || it.pct < -100 || it.pct > 100) bad(`${at}.pct 应为 -100~100`)
      if ('change' in it && !isNum(it.change)) bad(`${at}.change 不是数字`)
      if ('spark' in it) {
        if (!Array.isArray(it.spark)) bad(`${at}.spark 不是数组`)
        else {
          if (it.spark.length > 30) bad(`${at}.spark 最多 30 点，实际 ${it.spark.length}`)
          if (!it.spark.every(isNum)) bad(`${at}.spark 里有非数字`)
        }
      } else {
        warn(`${at} 没带 spark，走势条会空着`)
      }
    })
  }
}

function checkSchedule(d) {
  const L = 'schedule'
  need(d, 'date', L, (v) => typeof v === 'string')
  need(d, 'updatedAt', L, (v) => isNum(v) && v > 1000000000000, 'epoch 毫秒')
  if (need(d, 'items', L, Array.isArray)) {
    if (d.items.length > 20) bad(`schedule.items 最多 20 条，实际 ${d.items.length}`)
    let prev = -Infinity
    d.items.forEach((it, i) => {
      const at = `schedule.items[${i}]`
      if (typeof it.title !== 'string' || !it.title) bad(`${at}.title 为空`)
      if (!isNum(it.start) || it.start < 1000000000000) bad(`${at}.start 应是 epoch 毫秒`)
      if (!isNum(it.end)) bad(`${at}.end 应是 epoch 毫秒`)
      if (isNum(it.start) && isNum(it.end) && it.end < it.start) bad(`${at}.end 早于 start`)
      if ('allDay' in it && typeof it.allDay !== 'boolean') bad(`${at}.allDay 应为布尔`)
      if (isNum(it.start)) {
        if (it.start < prev) warn(`${at} 未按开始时间排序（手环端会自己再排一遍，但最好有序）`)
        prev = it.start
      }
    })
  }
}

// ---------- 2. 手机端组包 key 对齐 ----------

const SENDER_KEYS = [
  'date', 'totalMinutes', 'fragments', 'longestMinutes', 'unlockCount', 'hours', 'topApps', 'minutes',
  'time', 'updatedAt', 'items', 'code', 'name', 'price', 'digits', 'pct', 'change', 'spark',
  'title', 'start', 'end', 'allDay',
  'hello', 'focus', 'stock', 'schedule', 'full', 'pull'
]

function checkSender() {
  const p = path.join(ROOT, 'phone', 'WatchFeedSender.kt')
  if (!fs.existsSync(p)) {
    warn('没找到 WatchFeedSender.kt，跳过 key 对齐检查')
    return
  }
  const src = fs.readFileSync(p, 'utf8')
  const missing = SENDER_KEYS.filter((k) => !src.includes(`"${k}"`))
  if (missing.length) bad(`WatchFeedSender.kt 里没用到的 key：${missing.join(', ')}`)
  else ok(`手机端组包 key 与协议一致（${SENDER_KEYS.length} 个）`)
}

// ---------- 3. 用真实的 format 函数跑样例 ----------

function loadFormat() {
  const p = path.join(ROOT, 'src', 'common', 'scripts', 'format.js')
  let src = fs.readFileSync(p, 'utf8')
  // 去掉 ESM 语法后当普通脚本执行，避免为了跑体检再装 babel
  src = src.replace(/^export\s+(function|const|let)\s/gm, '$1 ')
  const names = [...src.matchAll(/^function\s+([A-Za-z0-9_]+)/gm)].map((m) => m[1])
  const fn = new Function(src + '\nreturn {' + names.map((n) => `${n}:${n}`).join(',') + '}')
  return fn()
}

function checkRender(fmt, focus, stock, schedule) {
  if (focus && focus.hours) {
    const bars = fmt.hourBars(focus.hours)
    if (bars.length !== 24) bad(`hourBars 输出 ${bars.length} 根柱，应为 24`)
    else if (!bars.every((b) => b.height >= 2 && b.height <= 40)) bad('hourBars 柱高越界（应 2~40）')
    else ok('24 小时分布图数据正常')
    const hot = bars.filter((b) => b.cls.indexOf('hot') >= 0).length
    if (!hot) warn('没有任何小时被标成高峰，图上全是暗柱')
  }
  if (focus) {
    const t = fmt.minutesToText(focus.totalMinutes)
    if (/NaN|undefined/.test(t)) bad(`minutesToText 输出异常：${t}`)
  }
  if (stock && stock.items) {
    stock.items.forEach((it, i) => {
      const h = fmt.sparkBars(it.spark || [])
      if (it.spark && it.spark.length && (!h.length || h.some((v) => !isFinite(v) || v < 20 || v > 100))) {
        bad(`stock.items[${i}] 走势柱高异常`)
      }
      const p = fmt.priceText(it.price, it.digits)
      if (p.indexOf('NaN') >= 0) bad(`stock.items[${i}].price 格式化出 NaN`)
      const pc = fmt.signedPct(it.pct)
      if (pc.indexOf('NaN') >= 0) bad(`stock.items[${i}].pct 格式化出 NaN`)
    })
    const c = fmt.upDownCount(stock.items)
    ok(`涨跌家数：${c.text}`)
  }
  if (schedule && schedule.items) {
    const picked = fmt.splitSchedule(schedule.items)
    if (!picked.next) warn('样例里的日程全部已结束，手环首页会显示「今天没有安排」')
    else {
      const cd = fmt.countdownText(Number(picked.next.start))
      if (/NaN|undefined/.test(cd)) bad(`countdownText 输出异常：${cd}`)
      else ok(`下一件事：${picked.next.title} / ${fmt.itemTimeText(picked.next)} / ${cd}`)
    }
  }
}

// ---------- main ----------

const focus = readJson('sample-focus.json')
const stock = readJson('sample-stock.json')
const schedule = readJson('sample-schedule.json')

if (focus) checkFocus(focus)
if (stock) checkStock(stock)
if (schedule) checkSchedule(schedule)
checkSender()

for (const [name, payload] of [['sample-focus.json', focus], ['sample-stock.json', stock], ['sample-schedule.json', schedule]]) {
  if (!payload) continue
  const size = Buffer.byteLength(JSON.stringify(payload), 'utf8')
  if (size > 8192) bad(`${name} 有 ${size}B，超过单条 8KB 上限`)
  else ok(`${name} ${size}B`)
}

try {
  const fmt = loadFormat()
  checkRender(fmt, focus, stock, schedule)
} catch (e) {
  bad(`format.js 无法加载：${e.message}`)
}

const lines = []
oks.forEach((m) => lines.push('  ok   ' + m))
warns.forEach((m) => lines.push('  warn ' + m))
errors.forEach((m) => lines.push('  FAIL ' + m))
console.log(lines.join('\n'))
console.log(`\n${oks.length} ok / ${warns.length} warn / ${errors.length} fail`)
if (errors.length) {
  console.log('协议体检未通过')
  process.exit(1)
}
console.log('协议体检通过')
