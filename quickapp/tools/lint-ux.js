#!/usr/bin/env node
/**
 * Vela 兼容性挑刺：只报问题，不改文件。
 *
 * 踩过的坑都在这里兜着：
 *   - <style> 不支持 @import（theme.css 必须内联）
 *   - 选择器不支持后代/子代组合（.a .b、.a > .b 都会被整条丢掉）
 *   - 尺寸单位只认 px（em/rem/vh/vw/% 在部分属性上不生效）
 *   - text 里不要混 flex 布局、div 里不要直接塞字符串
 *   - 单页事件绑定的函数名必须在同页 <script> 里存在
 *
 * 用法：node tools/lint-ux.js        有问题退出码 1？—— 不，这里始终 0，只提示
 */
const fs = require('fs')
const path = require('path')

const ROOT = path.join(__dirname, '..')
const SRC = path.join(ROOT, 'src')

function walk(dir, out) {
  for (const name of fs.readdirSync(dir)) {
    const p = path.join(dir, name)
    const st = fs.statSync(p)
    if (st.isDirectory()) walk(p, out)
    else if (name.endsWith('.ux')) out.push(p)
  }
  return out
}

const files = walk(SRC, [])
const problems = []

function report(file, msg) {
  problems.push(`${path.relative(ROOT, file)}: ${msg}`)
}

for (const file of files) {
  const text = fs.readFileSync(file, 'utf8')
  const styleMatch = text.match(/<style>([\s\S]*?)<\/style>/)
  const scriptMatch = text.match(/<script>([\s\S]*?)<\/script>/)

  if (styleMatch) {
    // 先去掉注释，否则主题文件头部那段说明会被误判成 @import / 选择器
    const css = styleMatch[1].replace(/\/\*[\s\S]*?\*\//g, '')
    if (/@import/.test(css)) report(file, '样式里有 @import，Vela 不支持，请用 tools/inline-style.js 内联')
    if (/@media/.test(css)) report(file, '样式里有 @media，Vela 不支持媒体查询')
    if (/\b\d+(\.\d+)?(em|rem|vh|vw)\b/.test(css)) report(file, '用到了 em/rem/vh/vw，改 px')

    // 逐条选择器检查
    const selectors = [...css.matchAll(/(^|\})\s*([^{}@\/][^{}]*?)\{/g)].map((m) => m[2].trim())
    for (const sel of selectors) {
      if (!sel) continue
      const first = sel.split(',')[0].trim()
      if (/\s/.test(first) || first.includes('>') || first.includes('+') || first.includes('~')) {
        report(file, `选择器「${first}」用了后代/兄弟组合，Vela 会整条忽略`)
      }
      if (/:hover|:active|:focus/.test(first) && !first.includes('active')) {
        // Vela 有 active 伪类但形式不同，先只提示 hover
        if (first.includes('hover')) report(file, `选择器「${first}」用了 :hover，手环上没有悬停态`)
      }
    }
  }

  // 事件绑定 → 函数是否存在
  const handlers = [...text.matchAll(/\son(click|change|longpress)="([A-Za-z0-9_]+)"/g)].map((m) => m[2])
  if (handlers.length && scriptMatch) {
    const js = scriptMatch[1]
    for (const fn of [...new Set(handlers)]) {
      const re = new RegExp(`(^|[^A-Za-z0-9_])${fn}\\s*\\(`, 'm')
      if (!re.test(js)) report(file, `模板绑定了 ${fn}()，但 <script> 里没有这个方法`)
    }
  }

  // text 标签里混用 flex 属性通常是想当容器用
  const textBlocks = [...text.matchAll(/<text\b([^>]*)>/g)]
  for (const m of textBlocks) {
    if (/flex-direction|justify-content/.test(m[1])) {
      report(file, '<text> 上写了 flex 容器属性，应该用 <div>')
    }
  }
}

if (!problems.length) {
  console.log(`UX 检查通过（${files.length} 个页面）`)
} else {
  problems.forEach((p) => console.log('  warn ' + p))
  console.log(`\n${problems.length} 条提示（不拦构建，改 UI 时顺手看）`)
}
