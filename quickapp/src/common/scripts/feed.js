/**
 * 手机 → 手环 数据通道
 *
 * 链路：手机 App（与 manifest.package 同包名同签名）
 *       → 小米穿戴 interconnect 通道
 *       → 本文件（@system.interconnect）
 *       → 页面
 *
 * 消息协议（JSON）见 phone/PROTOCOL.md：
 *   { "type": "focus", "data": { ... } }   碎片时间快照
 *   { "type": "stock", "data": { ... } }   股票快照
 *   { "type": "full",  "focus": {...}, "stock": {...} }
 *   { "type": "hello" }                    手机端上线握手
 *   { "type": "pull",  "what": "all" }     手环端请求（本文件发出）
 */

import interconnect from '@system.interconnect'
import storage from '@system.storage'

var KEY_FOCUS = 'feed.focus'
var KEY_STOCK = 'feed.stock'

var listeners = []
var conn = null
var inited = false

var state = {
  connected: false,
  focus: null,
  stock: null,
  lastUpdate: 0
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

function persist(key, value) {
  try {
    storage.set({
      key: key,
      value: JSON.stringify(value)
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

  if (msg.type === 'focus' && msg.data) {
    state.focus = msg.data
    persist(KEY_FOCUS, msg.data)
  } else if (msg.type === 'stock' && msg.data) {
    state.stock = msg.data
    persist(KEY_STOCK, msg.data)
  } else if (msg.type === 'full') {
    if (msg.focus) {
      state.focus = msg.focus
      persist(KEY_FOCUS, msg.focus)
    }
    if (msg.stock) {
      state.stock = msg.stock
      persist(KEY_STOCK, msg.stock)
    }
  } else if (msg.type === 'hello') {
    state.connected = true
  } else {
    return
  }

  state.lastUpdate = Date.now()
  emit()
}

var api = {
  state: state,

  init: function () {
    if (inited) {
      return
    }
    inited = true

    // 先用本地缓存把界面点亮，避免“空手环”
    restore(KEY_FOCUS, function (v) {
      if (v && !state.focus) {
        state.focus = v
        emit()
      }
    })
    restore(KEY_STOCK, function (v) {
      if (v && !state.stock) {
        state.stock = v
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
        emit()
      }
      conn.onclose = function () {
        state.connected = false
        emit()
      }
    } catch (e) {
      console.log('interconnect unavailable: ' + e)
      conn = null
    }
  },

  destroy: function () {
    listeners = []
    inited = false
    conn = null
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

  // 向手机端要一次全量数据
  request: function (what) {
    if (!conn) {
      return false
    }
    try {
      conn.send({
        type: 'pull',
        what: what || 'all',
        ts: Date.now()
      })
      return true
    } catch (e) {
      console.log('send failed: ' + e)
      return false
    }
  }
}

export default api
