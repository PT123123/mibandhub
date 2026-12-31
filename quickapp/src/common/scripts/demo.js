/**
 * 演示数据：手机端还没接上时，先在表上把界面看清楚。
 *
 * 只做一件事：按协议 v2 的格式造一份「现在」的数据（时间戳都相对当前时刻算），
 * 由 about 页的按钮塞进 feed，写完就走正常渲染路径，不做任何特判。
 * 真机联调接上以后就不用它了，数据会被手机端推来的覆盖。
 */

// 一分钟 = 60000ms，写在这里省得每处都算
var MIN = 60000

function pad2(n) {
  return n < 10 ? '0' + n : '' + n
}

function dateLabel(d) {
  return pad2(d.getMonth() + 1) + '-' + pad2(d.getDate())
}

// 今天某个钟点的 epoch 毫秒
function at(hour, minute) {
  var d = new Date()
  d.setHours(hour, minute, 0, 0)
  return d.getTime()
}

function focus() {
  // 一天的碎片分布：早高峰通勤、午休、晚上躺床上刷手机
  var hours = [
    0, 0, 0, 0, 0, 1, 3, 6, 9, 12, 7, 2,
    1, 4, 9, 14, 17, 12, 8, 6, 11, 9, 4, 1
  ]
  var total = 0
  var fragments = 0
  for (var i = 0; i < hours.length; i++) {
    total += hours[i]
    if (hours[i] > 0) {
      fragments += 1
    }
  }
  return {
    date: dateLabel(new Date()),
    totalMinutes: total,
    fragments: fragments,
    longestMinutes: 27,
    unlockCount: 63,
    hours: hours,
    topApps: [
      { name: '微信', minutes: 38 },
      { name: 'Chrome', minutes: 24 },
      { name: '小红书', minutes: 17 },
      { name: 'Termux', minutes: 9 },
      { name: '抖音', minutes: 7 }
    ]
  }
}

function stock() {
  // 代码用手机端同一套规则（hk/sz/sh/us 前缀），spark 是近 N 日收盘价
  var now = new Date()
  var time = pad2(now.getHours()) + ':' + pad2(now.getMinutes())
  function spark(seed, n) {
    var out = []
    var v = seed
    for (var i = 0; i < n; i++) {
      v = v + (i % 3 === 0 ? 1.2 : i % 3 === 1 ? -0.8 : 0.5)
      out.push(Math.round(v * 100) / 100)
    }
    return out
  }
  return {
    time: time,
    updatedAt: Date.now(),
    items: [
      {
        code: 'hk00700',
        name: '腾讯控股',
        price: 402.6,
        digits: 2,
        pct: 1.84,
        change: 7.3,
        spark: spark(380, 22)
      },
      {
        code: 'hkHSI',
        name: '恒生指数',
        price: 19684.2,
        digits: 2,
        pct: 0.62,
        change: 121.4,
        spark: spark(19400, 22)
      },
      {
        code: 'sh600519',
        name: '贵州茅台',
        price: 1428.5,
        digits: 2,
        pct: -0.93,
        change: -13.4,
        spark: spark(1460, 22)
      },
      {
        code: 'sz000001',
        name: '平安银行',
        price: 11.36,
        digits: 2,
        pct: 2.16,
        change: 0.24,
        spark: spark(10.9, 22)
      },
      {
        code: 'usAAPL',
        name: '苹果',
        price: 232.14,
        digits: 2,
        pct: -0.41,
        change: -0.96,
        spark: spark(235, 22)
      }
    ]
  }
}

function schedule() {
  // 挑三个和「现在」有关的点，保证首页总能算出一个倒计时
  var t1 = Date.now() + 38 * MIN
  var t2 = Date.now() + 3 * 60 * MIN
  var t3 = at(20, 30)
  if (t3 < t2) {
    t3 = t2 + 90 * MIN
  }
  return {
    date: dateLabel(new Date()),
    updatedAt: Date.now(),
    items: [
      { title: '周会 · 迭代评审', start: t1, end: t1 + 45 * MIN, allDay: false },
      { title: '和外包对接口联调', start: t2, end: t2 + 60 * MIN, allDay: false },
      { title: '健身房 · 推日', start: t3, end: t3 + 75 * MIN, allDay: false }
    ]
  }
}

export default {
  build: function () {
    return { focus: focus(), stock: stock(), schedule: schedule() }
  }
}
