#!/usr/bin/env node
/**
 * 秒级语法体检：不想为了看一眼错别字就跑 30 秒构建时用它。
 *   - 所有 .json 必须能 JSON.parse
 *   - 所有 .js 和 .ux 里的 <script> 必须能被 V8 编译（import/export 先剥掉）
 *
 * 用法：node tools/check.js
 * 退出码 0 = 全通过。
 */
const fs = require('fs')
const path = require('path')
const vm = require('vm')

const root = path.resolve(__dirname, '..')
const SKIP_DIRS = new Set(['node_modules', 'build', 'dist', '.temp_quickapp', 'sign', 'phone'])
let problems = 0

function strip(code) {
  return code
    .split('\n')
    .filter(l => !/^\s*#!/.test(l) && !/^\s*import\s/.test(l) && !/^\s*export\s+default\s*$/.test(l))
    .join('\n')
    .replace(/export\s+default\s+/g, 'var __default = ')
    .replace(/export\s+function\s+/g, 'function ')
    .replace(/export\s+(var|const|let)\s+/g, 'var ')
}

function compile(rel, code) {
  try {
    new vm.Script('(function(){\n' + strip(code) + '\n})', { filename: rel })
    return true
  } catch (e) {
    problems++
    console.log('✗ ' + rel + ': ' + e.message)
    return false
  }
}

function json(rel, file) {
  try {
    JSON.parse(fs.readFileSync(file, 'utf8'))
    return true
  } catch (e) {
    problems++
    console.log('✗ ' + rel + ': ' + e.message)
    return false
  }
}

function walk(dir) {
  for (const name of fs.readdirSync(dir)) {
    const p = path.join(dir, name)
    const st = fs.statSync(p)
    const rel = path.relative(root, p)
    if (st.isDirectory()) {
      if (SKIP_DIRS.has(name)) continue
      walk(p)
      continue
    }
    if (name.endsWith('.json')) {
      json(rel, p)
    } else if (name.endsWith('.js')) {
      compile(rel, fs.readFileSync(p, 'utf8'))
    } else if (name.endsWith('.ux')) {
      const src = fs.readFileSync(p, 'utf8')
      const m = src.match(/<script>([\s\S]*?)<\/script>/)
      if (!m) {
        console.log('· ' + rel + ' 没有 script 块（只有模板也算正常）')
        continue
      }
      compile(rel, m[1])
      if (src.includes('/*__THEME__*/')) {
        problems++
        console.log('✗ ' + rel + ': 样式还是占位符，先跑 node tools/inline-style.js')
      }
    }
  }
}

walk(root)
console.log(problems === 0 ? 'ALL OK' : problems + ' 个问题')
process.exit(problems === 0 ? 0 : 1)
