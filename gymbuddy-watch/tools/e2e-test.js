#!/usr/bin/env node
/**
 * 手环端 hub.js ↔ gymbuddy Java WatchHub 跨端契约测试。
 *
 * 用法：
 *   1. 先在 PC 上启动真 Java hub（:18765，配对码 12345678）
 *   2. node tools/e2e-test.js
 *
 * 用内存 storage 与 node http 替换 Vela 的 @system.* 模块，加载真实的
 * src/common/scripts/transport.js 和 hub.js，跑：拉快照 → 记组 → ack →
 * 离线排队 → 恢复补传 → 快照对账。
 */
const fs = require('fs')
const path = require('path')
const vm = require('vm')
const http = require('http')

const ROOT = path.resolve(__dirname, '..')
const store = {}
let offline = false

function systemFetch(req) {
  const success = req.success
  const fail = req.fail
  if (offline) return fail && fail('offline', -1)
  const u = new URL(req.url)
  const body = req.data == null ? undefined : Buffer.from(req.data, 'utf8')
  const headers = Object.assign({}, req.header || {})
  if (body) headers['Content-Length'] = body.length
  const r = http.request({ hostname: u.hostname, port: u.port, path: u.pathname + u.search,
    method: req.method, headers: headers }, res => {
    let buf = ''
    res.setEncoding('utf8')
    res.on('data', c => { buf += c })
    res.on('end', () => success && success({ code: res.statusCode, data: buf }))
  })
  r.on('error', e => fail && fail(e.message, -1))
  if (body) r.write(body)
  r.end()
}

const modules = {
  '@system.storage': {
    get: ({ key, success, fail }) => {
      if (Object.prototype.hasOwnProperty.call(store, key)) success && success(store[key])
      else fail && fail()
    },
    set: ({ key, value, success }) => { store[key] = String(value); success && success() }
  },
  '@system.vibrator': { vibrate: () => {} },
  '@system.interconnect': { instance: () => { throw new Error('no interconnect on PC') } },
  '@system.fetch': { fetch: systemFetch }
}

function load(rel, exportsObj, deps) {
  let code = fs.readFileSync(path.join(ROOT, rel), 'utf8')
  code = code.replace(/^\s*import\s+\*\s+as\s+(\w+)\s+from\s+'([^']+)'/gm,
    (_, name, mod) => `var ${name} = __req(${JSON.stringify(mod)})`)
  code = code.replace(/^\s*import\s+(\w+)\s+from\s+'([^']+)'/gm,
    (_, name, mod) => `var ${name} = __req(${JSON.stringify(mod)})`)
  const names = []
  code = code.replace(/export\s+function\s+(\w+)/g, (_, n) => { names.push(n); return 'function ' + n })
  code = code.replace(/export\s+(var|const|let)\s+(\w+)/g, (_, k, n) => { names.push(n); return 'var ' + n })
  const sandbox = {
    exports: exportsObj,
    __req: id => deps[id] || modules[id] || (() => { throw new Error('unknown module ' + id) })(),
    Promise, setTimeout, clearTimeout, Date, Math, Number, String, Array, Object, Error, JSON, console
  }
  vm.runInNewContext(code + '\n' + names.map(n => `exports.${n} = ${n}`).join('\n'), sandbox, { filename: rel })
  return exportsObj
}

const transport = load('src/common/scripts/transport.js', {}, {})
const hub = load('src/common/scripts/hub.js', {}, { './transport': transport })

function assert(cond, msg) {
  if (!cond) throw new Error('ASSERT FAILED: ' + msg)
  console.log('  ok  ' + msg)
}

async function main() {
  store['gbw.mode'] = 'http'
  store['gbw.host'] = '127.0.0.1:18765'
  store['gbw.token'] = '12345678'

  console.log('1) 初始快照')
  await hub.sync()
  let s = hub.getState()
  assert(s.connected, '手环与 Java hub 已连接')
  assert(s.snapshot && s.snapshot.today && s.snapshot.today.sets === 0, '初始今日 0 组')

  console.log('2) 记一组并收到 ack')
  const r1 = await hub.recordSet({ action: '杠铃卧推', part: '胸', weight: '60', reps: '10', rest: 90 })
  assert(r1.result.acked === 1, '手机确认 1 条事件')
  assert(hub.pendingCount() === 0, '本地待发队列已清空')

  console.log('3) 快照对账')
  await hub.sync()
  s = hub.getState()
  assert(s.snapshot.today.sets === 1, '今日变为 1 组')
  assert(s.snapshot.today.volume === 600, '容量 600 kg')
  assert(s.snapshot.choices[0].action === '杠铃卧推', '动作已进入候选列表')
  assert(s.snapshot.defaults.weight === '60', '默认重量沿用上一组')

  console.log('4) 离线记组排队')
  offline = true
  const r2 = await hub.recordSet({ action: '深蹲', part: '腿', weight: '80', reps: '5', rest: 120 })
  assert(r2.result.acked === 0, '离线未确认')
  assert(hub.pendingCount() === 1, '事件留在本地队列')

  console.log('5) 恢复后自动补传')
  offline = false
  const r3 = await hub.flush()
  assert(r3.acked === 1, '补传收到 ack')
  assert(hub.pendingCount() === 0, '队列再次清空')
  await hub.sync()
  s = hub.getState()
  assert(s.snapshot.today.sets === 2, '今日变为 2 组')
  assert(s.snapshot.today.volume === 1000, '容量 600 + 400 = 1000 kg')

  console.log('\nALL E2E OK')
}

main().catch(e => { console.error(e); process.exit(1) })
