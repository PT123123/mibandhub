/**
 * 组件注册表
 *
 * 手环首页就是按这张表渲染的：把手机上有的桌面组件一个个搬上来。
 * 新增一个组件只做两件事：
 *   1. 这里加一条（ready 先设成 false，首页会显示成「待接入」）
 *   2. 写好页面 + 手机端推送，再把 ready 改成 true、填上 page
 *
 * status 约定：
 *   ready   —— 已经有页面和手机端数据，首页卡片可点进去
 *   wip     —— 页面已经在做，但数据没接完，首页显示「接入中」
 *   planned —— 只是占个位，告诉未来的自己还有哪些要搬
 */

export var WIDGETS = [
  {
    key: 'focus',
    title: '碎片时间',
    page: '/pages/focus',
    status: 'ready',
    desc: '今天被切碎的时间与占用最多的应用'
  },
  {
    key: 'stock',
    title: '股票',
    page: '/pages/stock',
    status: 'ready',
    desc: '自选行情，涨红跌绿 + 近月走势'
  },
  {
    key: 'schedule',
    title: '日程提醒',
    page: '/pages/schedule',
    status: 'ready',
    desc: '下一件事 + 倒计时（手机端已用 Schedule 19 的数据）'
  },
  {
    key: 'sleep',
    title: '睡眠',
    page: '',
    status: 'planned',
    desc: '昨夜睡眠时长与分期'
  }
]

// 只取还没搬上来的，首页「待接入」区块用
export function pendingWidgets() {
  var out = []
  for (var i = 0; i < WIDGETS.length; i++) {
    if (WIDGETS[i].status !== 'ready') {
      out.push({
        key: WIDGETS[i].key,
        title: WIDGETS[i].title,
        desc: WIDGETS[i].desc,
        badge: WIDGETS[i].status === 'wip' ? '接入中' : '待接入',
        badgeClass: WIDGETS[i].status === 'wip' ? 'chip' : 'chip chip-off'
      })
    }
  }
  return out
}

export function widgetTitle(key) {
  for (var i = 0; i < WIDGETS.length; i++) {
    if (WIDGETS[i].key === key) {
      return WIDGETS[i].title
    }
  }
  return key
}
