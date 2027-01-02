#!/usr/bin/env node
/**
 * 把 src/common/styles/theme.css 内联进每个页面的 <style> 块。
 *
 * 为什么需要：Vela 的 <style> 不支持 @import，公共样式只能复制进每个 .ux。
 * 约定：
 *   - 页面的样式块由本脚本整段接管，页面里不要写自己的规则；
 *     需要新样式就加到 theme.css，然后重跑本脚本。
 *   - 只替换第一个 <style>...</style>（Vela 页面本来就只允许一个）。
 *
 * 用法：node tools/inline-style.js [--check]
 *   --check  只报告哪些页面的样式和 theme.css 不一致，不写文件
 */
const fs = require('fs')
const path = require('path')

const root = path.resolve(__dirname, '..')
const themePath = path.join(root, 'src/common/styles/theme.css')
const pagesDir = path.join(root, 'src/pages')

const checkOnly = process.argv.includes('--check')
const theme = fs.readFileSync(themePath, 'utf8').trimEnd()
const block = '<style>\n' + theme + '\n</style>'

let changed = 0
let drift = 0

function walk(dir) {
  for (const name of fs.readdirSync(dir)) {
    const p = path.join(dir, name)
    const st = fs.statSync(p)
    if (st.isDirectory()) {
      walk(p)
      continue
    }
    if (!name.endsWith('.ux')) continue

    const src = fs.readFileSync(p, 'utf8')
    const rel = path.relative(root, p)
    const m = src.match(/<style>[\s\S]*?<\/style>/)
    if (!m) {
      console.log('· 没有样式块:', rel)
      continue
    }
    if (m[0] === block) continue

    drift++
    if (checkOnly) {
      console.log('! 样式和 theme.css 不一致:', rel)
      continue
    }
    fs.writeFileSync(p, src.replace(m[0], block), 'utf8')
    changed++
    console.log('✓ 已同步:', rel)
  }
}

walk(pagesDir)

if (checkOnly) {
  console.log(drift === 0 ? 'STYLE IN SYNC' : drift + ' 个页面需要重新内联')
  process.exit(drift === 0 ? 0 : 1)
}
console.log(changed === 0 ? '全部已是最新' : '完成：同步 ' + changed + ' 个页面')
