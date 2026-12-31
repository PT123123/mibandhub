/**
 * 展示层格式化：只做字符串/颜色换算，不碰数据通道
 */

export function minutesToText(min) {
  var m = Math.round(min || 0)
  if (m <= 0) {
    return '0 分'
  }
  if (m < 60) {
    return m + ' 分'
  }
  var h = Math.floor(m / 60)
  var rest = m % 60
  if (rest === 0) {
    return h + ' 小时'
  }
  return h + ' 小时 ' + rest + ' 分'
}

export function minutesToShort(min) {
  var m = Math.round(min || 0)
  if (m < 60) {
    return m + 'm'
  }
  var h = Math.floor(m / 60)
  var rest = m % 60
  return rest === 0 ? h + 'h' : h + 'h' + rest + 'm'
}

export function clockText(iso) {
  if (!iso) {
    return '--:--'
  }
  var d = new Date(iso)
  var h = d.getHours()
  var m = d.getMinutes()
  return (h < 10 ? '0' + h : '' + h) + ':' + (m < 10 ? '0' + m : '' + m)
}

// 首页右上角：1月1日 周四
export function dayText(ts) {
  var d = ts ? new Date(ts) : new Date()
  var w = ['周日', '周一', '周二', '周三', '周四', '周五', '周六']
  return (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + w[d.getDay()]
}

// 「3 分钟前」这类相对时间，超过一天就退回具体钟点
export function agoText(ts) {
  if (!ts) {
    return '还没同步'
  }
  var diff = Date.now() - ts
  if (diff < 0) {
    diff = 0
  }
  if (diff < 60 * 1000) {
    return '刚刚'
  }
  if (diff < 60 * 60 * 1000) {
    return Math.floor(diff / 60000) + ' 分钟前'
  }
  if (diff < 24 * 60 * 60 * 1000) {
    return Math.floor(diff / 3600000) + ' 小时前'
  }
  return clockText(ts)
}

// A 股/港股习惯：涨红跌绿
export function trendColor(pct) {
  if (pct > 0) {
    return '#F2555A'
  }
  if (pct < 0) {
    return '#33C48D'
  }
  return '#8A93A0'
}

export function trendClass(pct) {
  if (pct > 0) {
    return 'trend-up'
  }
  if (pct < 0) {
    return 'trend-down'
  }
  return 'trend-flat'
}

export function signedPct(pct) {
  var v = Number(pct || 0)
  var s = v > 0 ? '+' : ''
  return s + v.toFixed(2) + '%'
}

export function priceText(price, digits) {
  var p = Number(price || 0)
  return p.toFixed(typeof digits === 'number' ? digits : 2)
}

// 迷你走势：把收盘价数组归一化成 20~100 的柱高
export function sparkBars(series, maxBars) {
  var arr = series || []
  var limit = maxBars || 24
  if (arr.length > limit) {
    arr = arr.slice(arr.length - limit)
  }
  if (arr.length === 0) {
    return []
  }
  var min = Math.min.apply(null, arr)
  var max = Math.max.apply(null, arr)
  var span = max - min
  var out = []
  for (var i = 0; i < arr.length; i++) {
    out.push(span === 0 ? 50 : Math.round(((arr[i] - min) / span) * 80) + 20)
  }
  return out
}

/**
 * 24 小时碎片分布 → 柱状图数据
 * @param hours 长度为 24 的分钟数组（可能缺失，缺了返回 [])
 */
export function hourBars(hours) {
  if (!hours || !hours.length) {
    return []
  }
  var max = 0
  var i
  for (i = 0; i < hours.length && i < 24; i++) {
    if (hours[i] > max) {
      max = hours[i]
    }
  }
  var out = []
  for (i = 0; i < 24; i++) {
    var v = hours[i] || 0
    var h = max === 0 ? 2 : Math.round((v / max) * 38) + 2
    out.push({
      height: h,
      cls: v > 0 && v >= max * 0.6 ? 'hour-bar hour-bar-hot' : 'hour-bar',
      label: v > 0 ? v + 'm' : ''
    })
  }
  return out
}

// 碎片时间集中出现在哪几个小时（用于一句总结）
export function busiestRange(hours) {
  if (!hours || !hours.length) {
    return ''
  }
  var best = -1
  var bestVal = 0
  var i
  for (i = 0; i < 24 && i < hours.length; i++) {
    if (hours[i] > bestVal) {
      bestVal = hours[i]
      best = i
    }
  }
  if (best < 0) {
    return ''
  }
  return pad2(best) + ':00 这小时最碎（' + bestVal + ' 分钟）'
}

function pad2(n) {
  return n < 10 ? '0' + n : '' + n
}

// 日程倒计时：29 分钟后 / 3 小时 12 分后 / 明天 09:00 / 01-03 09:00
export function countdownText(start) {
  if (!start) {
    return '--'
  }
  var diff = start - Date.now()
  if (diff <= 0) {
    return '进行中'
  }
  if (diff < 60 * 60 * 1000) {
    return Math.max(1, Math.round(diff / 60000)) + ' 分钟后'
  }
  if (diff < 12 * 60 * 60 * 1000) {
    var h = Math.floor(diff / 3600000)
    var m = Math.round((diff % 3600000) / 60000)
    return h + ' 小时' + (m > 0 ? ' ' + m + ' 分' : '') + '后'
  }
  var d = new Date(start)
  var today = new Date()
  var sameDay = d.getFullYear() === today.getFullYear() &&
    d.getMonth() === today.getMonth() && d.getDate() === today.getDate()
  var clock = pad2(d.getHours()) + ':' + pad2(d.getMinutes())
  if (sameDay) {
    return '今天 ' + clock
  }
  return (d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' + clock
}

// 日程列表里的时间列：全天 → 全天，其余 HH:mm
export function itemTimeText(item) {
  if (!item) {
    return '--'
  }
  if (item.allDay) {
    return '全天'
  }
  return clockText(item.start)
}

/**
 * 从日程列表里挑出「下一件事」和后面的几条。
 * @return { next: item|null, rest: item[], count: number }
 */
export function splitSchedule(items) {
  var list = (items || []).slice(0)
  list.sort(function (a, b) {
    return Number(a.start || 0) - Number(b.start || 0)
  })
  var now = Date.now()
  var next = null
  var rest = []
  for (var i = 0; i < list.length; i++) {
    var s = Number(list[i].start || 0)
    var e = Number(list[i].end || s)
    if (e >= now || list[i].allDay) {
      if (!next) {
        next = list[i]
      } else if (rest.length < 3) {
        rest.push(list[i])
      }
    }
  }
  return { next: next, rest: rest, count: list.length }
}

// 股票页顶部：涨跌家数
export function upDownCount(items) {
  var up = 0
  var down = 0
  var flat = 0
  var list = items || []
  for (var i = 0; i < list.length; i++) {
    var p = Number(list[i].pct || 0)
    if (p > 0) {
      up++
    } else if (p < 0) {
      down++
    } else {
      flat++
    }
  }
  return { up: up, down: down, flat: flat, text: '涨 ' + up + ' · 跌 ' + down + ' · 平 ' + flat }
}
