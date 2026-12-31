/**
 * 展示层格式化：只做字符串/颜色转换，不碰数据通道
 */

export function minutesToText(min) {
  var m = Math.round(min || 0)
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

export function signedPct(pct) {
  var v = Number(pct || 0)
  var s = v > 0 ? '+' : ''
  return s + v.toFixed(2) + '%'
}

export function priceText(price, digits) {
  var p = Number(price || 0)
  return p.toFixed(typeof digits === 'number' ? digits : 2)
}

// 迷你走势：把 30 天收盘价归一化成 0~100 的柱高数组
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
    var h = span === 0 ? 50 : Math.round(((arr[i] - min) / span) * 80) + 20
    out.push(h)
  }
  return out
}
