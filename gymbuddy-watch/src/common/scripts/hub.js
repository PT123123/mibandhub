/**
 * GymBuddy 手环端协议层（快照 / 事件队列 / ack）。
 *
 * 手机端契约（gymbuddy/watchhub）：
 *   GET  /watch/ping     → { ok, rev, time, proto }
 *   GET  /watch/snapshot → { ok, rev, epoch, snapshot: { today, presets, recent, defaults } | null }
 *   POST /watch/events   → { ok, acked: [id...] }   body: { events: [ {id,type:'set',...} ] }
 *
 * 语义：
 *   - 记组先入本地持久化队列（队列是事件的最后一份拷贝），POST 后只按 acked 的 id 删队；
 *     响应丢了就原样重发（同 id 去重，手机端照常 ack），收到 ack 才删。
 *   - 所有队列读改写走一条串行链，避免记组与 flush 并发互相覆盖。
 *   - snapshot: null 表示手机刚启动还没发过快照，保留手环已缓存内容。
 */
import storage from '@system.storage'
import vibrator from '@system.vibrator'
import * as transport from './transport'

var KEY_SNAPSHOT = 'gbw.snapshot'
var KEY_QUEUE = 'gbw.queue'
var KEY_REV = 'gbw.rev'
var MAX_QUEUE = 400

var state = {
  connected: false,
  lastError: '',
  snapshot: null,
  queue: [],
  rev: -1,
  lastSyncAt: 0,
  syncing: false
}

var listeners = []
var queueChain = Promise.resolve()
var inited = false
var flushing = false

function emit() {
  for (var i = 0; i < listeners.length; i++) {
    try { listeners[i](state) } catch (e) { console.log('hub listener: ' + e) }
  }
}

function sGet(key, fallback) {
  return new Promise(function (resolve) {
    try {
      storage.get({
        key: key,
        success: function (v) {
          if (!v) { resolve(fallback); return }
          try { resolve(JSON.parse(v)) } catch (e) { resolve(fallback) }
        },
        fail: function () { resolve(fallback) }
      })
    } catch (e) { resolve(fallback) }
  })
}

function sSet(key, value) {
  return new Promise(function (resolve) {
    try {
      storage.set({ key: key, value: JSON.stringify(value), success: resolve, fail: resolve })
    } catch (e) { resolve() }
  })
}

function vibrate() {
  try { vibrator.vibrate({ mode: 'short' }) } catch (e) {}
}

function makeId() {
  return Date.now().toString(36) + Math.random().toString(36).slice(2, 8)
}

function onChain(fn) {
  var result = queueChain.then(fn, fn)
  queueChain = result.then(function () {}, function () {})
  return result
}

/** 串行读改写队列 */
function mutateQueue(fn) {
  return onChain(function () {
    return sGet(KEY_QUEUE, []).then(function (list) {
      var queue = Array.isArray(list) ? list : []
      var ret = fn(queue)
      return sSet(KEY_QUEUE, queue).then(function () {
        state.queue = queue
        emit()
        return ret
      })
    })
  })
}

export function init() {
  if (inited) return
  inited = true
  Promise.all([sGet(KEY_SNAPSHOT, null), sGet(KEY_QUEUE, []), sGet(KEY_REV, -1)])
    .then(function (all) {
      state.snapshot = all[0]
      state.queue = Array.isArray(all[1]) ? all[1] : []
      state.rev = typeof all[2] === 'number' ? all[2] : -1
      emit()
      return sync()
    })
    .then(function () { return flush() })
    .catch(function (e) { console.log('hub init: ' + e) })
}

export function subscribe(fn) {
  listeners.push(fn)
  fn(state)
  return function () {
    var i = listeners.indexOf(fn)
    if (i >= 0) listeners.splice(i, 1)
  }
}

export function getState() { return state }

/** 拉快照：rev 严格单调，snapshot:null 保缓存 */
export function sync() {
  state.syncing = true
  emit()
  return transport.call('GET', '/watch/snapshot', null)
    .then(function (res) {
      if (!res || res.ok !== true) throw new Error('快照响应异常')
      state.connected = true
      state.lastError = ''
      var rev = typeof res.rev === 'number' ? res.rev : 0
      if (res.snapshot && rev > state.rev) {
        state.snapshot = res.snapshot
        state.rev = rev
        state.lastSyncAt = Date.now()
        return Promise.all([sSet(KEY_SNAPSHOT, res.snapshot), sSet(KEY_REV, rev)])
      }
      if (res.snapshot === null) {
        // 手机进程刚重启、页面还没发过快照：保持缓存，重置 rev 记忆
        state.rev = -1
        return sSet(KEY_REV, -1)
      }
      return undefined
    })
    .catch(function (e) {
      state.connected = false
      state.lastError = e.message || '连接失败'
      throw e
    })
    .then(function () {
      state.syncing = false
      emit()
      return state
    }, function (e) {
      state.syncing = false
      emit()
      throw e
    })
}

/** 把待发队列尽力送去手机；返回 { sent, acked } */
export function flush() {
  if (flushing) return Promise.resolve({ sent: 0, acked: 0 })
  flushing = true
  return sGet(KEY_QUEUE, []).then(function (list) {
    var batch = (Array.isArray(list) ? list : []).slice(0, 50)
    if (!batch.length) { flushing = false; return { sent: 0, acked: 0 } }
    return transport.call('POST', '/watch/events', { events: batch })
      .then(function (res) {
        if (!res || res.ok !== true) throw new Error('事件未被接收')
        state.connected = true
        state.lastError = ''
        var acked = Array.isArray(res.acked) ? res.acked : []
        return mutateQueue(function (queue) {
          for (var i = queue.length - 1; i >= 0; i--) {
            if (acked.indexOf(queue[i].id) >= 0) queue.splice(i, 1)
          }
        }).then(function () {
          return { sent: batch.length, acked: acked.length }
        })
      })
      .catch(function (e) {
        state.connected = false
        state.lastError = e.message || '同步失败'
        return { sent: 0, acked: 0, error: e }
      })
      .then(function (r) { flushing = false; emit(); return r })
  }, function () { flushing = false; return { sent: 0, acked: 0 } })
}

/** 记一组：入队 + 震动 + 尽力上报 */
export function recordSet(data) {
  var evt = {
    id: makeId(),
    type: 'set',
    ts: Date.now(),
    action: data.action || '',
    part: data.part || '',
    weight: String(data.weight == null ? '' : data.weight),
    reps: String(data.reps == null ? '' : data.reps),
    rest: Number(data.rest) || 0,
    note: data.note || ''
  }
  vibrate()
  return mutateQueue(function (queue) {
    if (queue.length >= MAX_QUEUE) queue.shift()
    queue.push(evt)
  }).then(function () {
    return flush()
  }).then(function (r) {
    return { event: evt, result: r }
  })
}

export function pendingCount() {
  return state.queue.length
}

export function diagnose() {
  return transport.diagnose().then(function (d) {
    state.connected = d.ok
    state.lastError = d.ok ? '' : d.message
    emit()
    return d
  })
}

export function saveConfig(values, cb) {
  transport.saveConfig(values, function () {
    state.rev = -1
    if (cb) cb()
  })
}

export function config(cb) { transport.config(cb) }
