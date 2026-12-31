/**
 * 手机 → 手环 数据通道
 *
 * 链路：手机 App（与 manifest.package 同包名同签名）
 *       → 小米穿戴 interconnect 通道
 *       → 本文件（@system.interconnect）
 *       → 页面
 *
 * 消息协议（JSON，v2）见 phone/PROTOCOL.md：
 *   { "type": "focus", "data": { ... } }   碎片时间快照
 *   { "type": "stock", "data": { ... } }   股票快照
 *   { "type": "full",  "focus": {...}, "stock": {...} }
 *   { "type": "hello" }                    手机端上线握手
 *   { "type": "pull",  "what": "all" }     手环端请求（本文件发出）
 *
 * 设计取舍：
 *   - 手环永远不联网，只负责渲染；手机推什么就显示什么。
 *   - 每次收到数据先落 storage，冷启动/断连也能亮出上一次的样子。
 *   - pull 做 3 秒节流，避免手指多点把手机端刷爆。
 */

import interconnect from '@system.interconnect'
import storage from '@system.storage'

var KEY_FOCUS = 'feed.focus'
var KEY_STOCK = 'feed.stock'
var KEY_SCHEDULE = 'feed.schedule'

var PULL_THROTTLE = 3000

var listeners = []
var conn = null
var inited = false
var lastPullAt = 0
var pendingWhat = ''

var state = {
  connected: false,
  focus: null,
  stock: null,
  schedule: null,
  focusAt: 0,
  stockAt: 0,
  scheduleAt: 0,
  lastUpdate: 0,
  offline: false
}

function emit() {
  for (var i = 0; i < listeners.length; i++) {
    try {
      listeners[i](state)
    } catch (e) {
      console.log('listener error: ' + e)
    }
  }
}

// 落盘时塞一个 __at（收到时刻），冷启动恢复出来的时间戳才不会变 0
function persist(key, value, at) {
  try {
    var copy = {}
    for (var k in value) {
      if (Object.prototype.hasOwnProperty.call(value, k)) {
        copy[k] = value[k]
      }
    }
    copy.__at = at || Date.now()
    storage.set({
      key: key,
      value: JSON.stringify(copy)
    })
  } catch (e) {
    console.log('storage.set failed: ' + e)
  }
}

function restore(key, onDone) {
  try {
    storage.get({
      key: key,
      success: function (val) {
        if (!val) {
          onDone(null)
          return
        }
        try {
          onDone(JSON.parse(val))
        } catch (e) {
          onDone(null)
        }
      },
      fail: function () {
        onDone(null)
      }
    })
  } catch (e) {
    onDone(null)
  }
}

// interconnect 可能给到 string / ArrayBuffer / Uint8Array
function toText(payload) {
  if (payload === null || payload === undefined) {
    return ''
  }
  if (typeof payload === 'string') {
    return payload
  }
  if (typeof ArrayBuffer !== 'undefined' && payload instanceof ArrayBuffer) {
    payload = new Uint8Array(payload)
  }
  if (payload && typeof payload.length === 'number' && typeof payload !== 'string') {
    var out = ''
    for (var i = 0; i < payload.length; i++) {
      out += String.fromCharCode(payload[i])
    }
    return out
  }
  try {
    return JSON.stringify(payload)
  } catch (e) {
    return ''
  }
}

function handleMessage(payload) {
  var text = toText(payload)
  if (!text) {
    return
  }
  var msg = null
  try {
    msg = JSON.parse(text)
  } catch (e) {
    console.log('bad payload: ' + text)
    return
  }
  if (!msg || !msg.type) {
    return
  }

  var now = Date.now()

  if (msg.type === 'focus' && msg.data) {
    state.focus = msg.data
    state.focusAt = now
    persist(KEY_FOCUS, msg.data, now)
  } else if (msg.type === 'stock' && msg.data) {
    state.stock = msg.data
    state.stockAt = now
    persist(KEY_STOCK, msg.data, now)
  } else if (msg.type === 'schedule' && msg.data) {
    state.schedule = msg.data
    state.scheduleAt = now
    persist(KEY_SCHEDULE, msg.data, now)
  } else if (msg.type === 'full') {
    if (msg.focus) {
      state.focus = msg.focus
      state.focusAt = now
      persist(KEY_FOCUS, msg.focus, now)
    }
    if (msg.stock) {
      state.stock = msg.stock
      state.stockAt = now
      persist(KEY_STOCK, msg.stock, now)
    }
    if (msg.schedule) {
      state.schedule = msg.schedule
      state.scheduleAt = now
      persist(KEY_SCHEDULE, msg.schedule, now)
    }
  } else if (msg.type === 'hello') {
    state.connected = true
    state.offline = false
  } else {
    return
  }

  state.connected = true
  state.offline = false
  state.lastUpdate = now
  emit()
}

var api = {
  state: state,

  init: function () {
    if (inited) {
      return
    }
    inited = true

    // 先用本地缓存把界面点亮，避免「空手环」
    restore(KEY_FOCUS, function (v) {
      if (v && !state.focus) {
        state.focus = v
        state.focusAt = v.__at || 0
        emit()
      }
    })
    restore(KEY_STOCK, function (v) {
      if (v && !state.stock) {
        state.stock = v
        state.stockAt = v.__at || 0
        emit()
      }
    })
    restore(KEY_SCHEDULE, function (v) {
      if (v && !state.schedule) {
        state.schedule = v
        state.scheduleAt = v.__at || 0
        emit()
      }
    })

    try {
      conn = interconnect.instance()
      conn.onmessage = function (payload) {
        state.connected = true
        handleMessage(payload)
      }
      conn.onopen = function () {
        state.connected = true
        state.offline = false
        emit()
      }
      conn.onclose = function () {
        state.connected = false
        state.offline = true
        emit()
      }
    } catch (e) {
      console.log('interconnect unavailable: ' + e)
      conn = null
      state.offline = true
    }
  },

  destroy: function () {
    listeners = []
    inited = false
    conn = null
    lastPullAt = 0
  },

  subscribe: function (fn) {
    listeners.push(fn)
    fn(state)
    return function () {
      var idx = listeners.indexOf(fn)
      if (idx >= 0) {
        listeners.splice(idx, 1)
      }
    }
  },

  /**
   * 向手机端要一次数据。
   * @param what 'all' | 'focus' | 'stock'
   * @param force 跳过 3 秒节流（用户主动点刷新时用）
   * @return true 表示这次真的发出去了
   */
  request: function (what, force) {
    var now = Date.now()
    if (!force && now - lastPullAt < PULL_THROTTLE) {
      return false
    }
    if (!conn) {
      return false
    }
    lastPullAt = now
    pendingWhat = what || 'all'
    try {
      conn.send({
        type: 'pull',
        what: pendingWhat,
        ts: now
      })
      return true
    } catch (e) {
      console.log('send failed: ' + e)
      return false
    }
  },

  /**
   * 直接塞一份数据（演示数据用）。结构就是 { focus, stock, schedule }，
   * 走的是和真实消息完全一样的落盘 + 通知路径。
   */
  inject: function (bundle) {
    if (!bundle) {
      return
    }
    var now = Date.now()
    if (bundle.focus) {
      state.focus = bundle.focus
      state.focusAt = now
      persist(KEY_FOCUS, bundle.focus, now)
    }
    if (bundle.stock) {
      state.stock = bundle.stock
      state.stockAt = now
      persist(KEY_STOCK, bundle.stock, now)
    }
    if (bundle.schedule) {
      state.schedule = bundle.schedule
      state.scheduleAt = now
      persist(KEY_SCHEDULE, bundle.schedule, now)
    }
    state.lastUpdate = now
    emit()
  },

  /** 清掉三份数据（含缓存），回到「还没同步」的空状态 */
  clear: function () {
    state.focus = null
    state.stock = null
    state.schedule = null
    state.focusAt = 0
    state.stockAt = 0
    state.scheduleAt = 0
    state.lastUpdate = 0
    var keys = [KEY_FOCUS, KEY_STOCK, KEY_SCHEDULE]
    for (var i = 0; i < keys.length; i++) {
      try {
        storage.delete({ key: keys[i] })
      } catch (e) {
        console.log('storage.delete failed: ' + e)
      }
    }
    emit()
  },

  // 页面用：当前数据是不是「旧的」（超过 2 小时没更新）
  stale: function () {
    if (!state.lastUpdate) {
      return true
    }
    return Date.now() - state.lastUpdate > 2 * 60 * 60 * 1000
  }
}

export default api
