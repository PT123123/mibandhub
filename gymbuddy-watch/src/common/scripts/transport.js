/**
 * 手环 ↔ gymbuddy 手机端传输层。
 *
 * 两条链路，同一套 hub 协议（GET /watch/ping、GET /watch/snapshot、POST /watch/events）：
 *   1. interconnect：系统通道，免配对。前提：RPK package 与 gymbuddy APK applicationId
 *      一致（com.pt123123.gymbuddy）且使用同一签名证书。对端用 xms-wearable SDK。
 *   2. http：手动配对，填手机局域网 IP + 手机前台通知里的 8 位数字 token，:8765。
 *      手机与手环需在同一 Wi-Fi；不需要 xms-wearable SDK。
 *
 * 优先 interconnect，失败且已配置手动地址时回退 HTTP。
 */
import IC from '@system.interconnect'
import fetch from '@system.fetch'
import storage from '@system.storage'

var KEY_MODE = 'gbw.mode'       // 'auto'（默认）| 'http'
var KEY_HOST = 'gbw.host'       // '192.168.1.10:8765'
var KEY_TOKEN = 'gbw.token'     // 8 位数字

var conn = null
var connTried = false
var seq = 0
var pending = {}
var icOkAt = 0

function storageGet(key, cb) {
  try {
    storage.get({ key: key, success: cb, fail: function () { cb('') } })
  } catch (e) {
    cb('')
  }
}

function storageSet(key, value) {
  try {
    storage.set({ key: key, value: String(value) })
  } catch (e) {
    console.log('storage.set failed: ' + e)
  }
}

function error(msg, code) {
  var e = new Error(msg)
  e.code = code
  e.transport = true
  return e
}

function ensureConn() {
  if (conn) return conn
  if (connTried) return null
  connTried = true
  var candidates = (IC && IC.default && IC.default !== IC) ? [IC, IC.default] : [IC]
  for (var i = 0; i < candidates.length; i++) {
    var mod = candidates[i]
    if (!mod || typeof mod.instance !== 'function') continue
    try {
      var c = mod.instance()
      if (!c || typeof c.send !== 'function') continue
      c.onmessage = deliver
      c.onopen = function () {}
      c.onclose = function () { failAll('系统通道断开', 1006) }
      c.onerror = function () { failAll('系统通道错误', 1000) }
      conn = c
      return conn
    } catch (e) {
      console.log('interconnect instance failed: ' + e)
    }
  }
  return null
}

function deliver(res) {
  var text = ''
  if (res && typeof res.data === 'string') text = res.data
  else if (typeof res === 'string') text = res
  if (!text) return
  var msg = null
  try { msg = JSON.parse(text) } catch (e) { return }
  if (!msg || typeof msg.id !== 'string') return
  var p = pending[msg.id]
  if (!p) return
  delete pending[msg.id]
  clearTimeout(p.timer)
  var code = typeof msg.status === 'number' ? msg.status : 200
  var body = msg.body
  if (typeof body === 'string') {
    try { body = JSON.parse(body) } catch (e) { body = null }
  }
  if (code >= 200 && code < 300) {
    if (body && typeof body === 'object') {
      icOkAt = Date.now()
      p.resolve(body)
    } else {
      p.reject(error('系统通道响应格式异常', 502))
    }
  } else {
    p.reject(error((body && body.error) || ('HTTP ' + code), code))
  }
}

function failAll(msg, code) {
  for (var id in pending) {
    if (!Object.prototype.hasOwnProperty.call(pending, id)) continue
    var p = pending[id]
    clearTimeout(p.timer)
    p.reject(error(msg, code))
  }
  pending = {}
}

function icCall(method, path, body) {
  var c = ensureConn()
  if (!c) return Promise.reject(error('系统通道不可用', -1))
  seq += 1
  var id = Date.now().toString(36) + '-' + seq
  return new Promise(function (resolve, reject) {
    var timer = setTimeout(function () {
      delete pending[id]
      reject(error('系统通道应答超时', 204))
    }, 8000)
    pending[id] = { resolve: resolve, reject: reject, timer: timer }
    try {
      c.send({
        data: { id: id, method: method, path: path, body: body == null ? null : body },
        success: function () {},
        fail: function (data, code) {
          delete pending[id]
          clearTimeout(timer)
          reject(error('系统通道发送失败 ' + code, code))
        }
      })
    } catch (e) {
      delete pending[id]
      clearTimeout(timer)
      reject(error(e.message || '系统通道发送失败', e.code))
    }
  })
}

function httpConfig(cb) {
  storageGet(KEY_MODE, function (mode) {
    storageGet(KEY_HOST, function (hostText) {
      storageGet(KEY_TOKEN, function (token) {
        var host = (hostText || '').replace(/^http:\/\//, '').trim()
        if (host && host.indexOf(':') < 0) host += ':8765'
        cb({ mode: mode || 'auto', host: host, token: (token || '').trim() })
      })
    })
  })
}

function httpCall(cfg, method, path, body) {
  if (!cfg.host || !cfg.token) {
    return Promise.reject(error('未配置手机 IP 与配对码', -2))
  }
  var header = { 'Content-Type': 'application/json', 'Authorization': 'Bearer ' + cfg.token }
  return new Promise(function (resolve, reject) {
    try {
      fetch.fetch({
        url: 'http://' + cfg.host + path,
        method: method,
        header: header,
        data: body == null ? undefined : JSON.stringify(body),
        responseType: 'text',
        success: function (r) {
          var d = null
          try {
            d = (r.data == null || r.data === '') ? null : JSON.parse(r.data)
          } catch (e) {
            d = null
          }
          if (r.code >= 200 && r.code < 300) resolve(d)
          else reject(error((d && d.error) || ('HTTP ' + r.code), r.code))
        },
        fail: function (m, c) { reject(error('网络失败 ' + (m || c || ''), c)) }
      })
    } catch (e) {
      reject(e)
    }
  })
}

export function call(method, path, body) {
  return new Promise(function (resolve, reject) {
    httpConfig(function (cfg) {
      var tryHttp = function (icErr) {
        if (cfg.mode === 'http') {
          reject(cfg.host && cfg.token ? icErr : error('未连接手机：等系统通道连上再试', -3))
          return
        }
        httpCall(cfg, method, path, body).then(resolve, function (httpErr) {
          reject(icErr && icErr.code === -1 ? httpErr : icErr)
        })
      }
      // 手动模式直接走 HTTP；自动模式先走系统通道，不通再回退 HTTP
      if (cfg.mode === 'http') {
        httpCall(cfg, method, path, body).then(resolve, reject)
      } else {
        icCall(method, path, body).then(resolve, tryHttp)
      }
    })
  })
}

/** 通道诊断：返回 { mode, via, host, ok, message } */
export function diagnose() {
  return new Promise(function (resolve) {
    httpConfig(function (cfg) {
      var viaHttp = function () {
        if (!cfg.host || !cfg.token) {
          resolve({ mode: cfg.mode, via: 'none', host: cfg.host, ok: false, message: '未配对' })
          return
        }
        httpCall(cfg, 'GET', '/watch/ping', null).then(function (r) {
          resolve({ mode: cfg.mode, via: 'http', host: cfg.host, ok: !!(r && r.ok), message: r && r.ok ? 'HTTP 已连接' : '响应异常' })
        }, function (e) {
          resolve({ mode: cfg.mode, via: 'http', host: cfg.host, ok: false, message: e.message })
        })
      }
      if (cfg.mode === 'http') { viaHttp(); return }
      icCall('GET', '/watch/ping', null).then(function (r) {
        resolve({ mode: cfg.mode, via: 'interconnect', host: '', ok: !!(r && r.ok), message: r && r.ok ? '系统通道已连接' : '响应异常' })
      }, viaHttp)
    })
  })
}

export function config(cb) { httpConfig(cb) }

export function saveConfig(values, cb) {
  if (values.mode !== undefined) storageSet(KEY_MODE, values.mode)
  if (values.host !== undefined) storageSet(KEY_HOST, values.host)
  if (values.token !== undefined) storageSet(KEY_TOKEN, values.token)
  connTried = false
  icOkAt = 0
  if (cb) cb()
}
