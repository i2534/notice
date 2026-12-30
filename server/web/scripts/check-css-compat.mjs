// 断言构建产物不依赖媒体查询"范围语法"(如 @media (width<=640px))。
// 原因:Safari<16.4 / Chrome<104 / 部分国产内置浏览器不支持该语法,
// 会把整块移动端样式丢掉(实测:侧栏常驻 220px、顶栏按钮被挤出屏幕)。
// 边界:只查 @media(不含 @supports/@container 的范围语法,当前项目没用到)。
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const dir = fileURLToPath(new URL('../dist/assets/', import.meta.url))
let entries
try {
  entries = readdirSync(dir, { recursive: true })
} catch (err) {
  if (err && err.code === 'ENOENT') {
    console.error('找不到 dist/assets 目录 —— 先跑 npm run build')
  } else {
    console.error('读取 dist/assets 目录失败: ' + (err && err.message ? err.message : String(err)))
  }
  process.exit(1)
}
// 递归扫描:产物可能被 vite 拆进子目录
const files = entries.filter((f) => typeof f === 'string' && f.endsWith('.css'))
if (files.length === 0) {
  console.error('dist/assets 下没有 CSS —— 先跑 npm run build')
  process.exit(1)
}

const offenses = []
for (const f of files) {
  let css
  try {
    css = readFileSync(join(dir, f), 'utf8')
  } catch (err) {
    console.error('读取 ' + f + ' 失败: ' + (err && err.message ? err.message : String(err)))
    process.exit(1)
  }
  const hits = css.match(/@media[^{]*[<>]=?[^{]*\{/g) || []
  if (hits.length > 0) offenses.push(f + ': ' + hits.join(' '))
}
if (offenses.length > 0) {
  console.error('媒体查询范围语法会击穿移动端断点:\n' + offenses.join('\n'))
  process.exit(1)
}
console.log('ok: ' + files.length + ' 个 CSS,无媒体查询范围语法')
