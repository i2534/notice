/**
 * 列表卡片的内容预览:抹掉 Markdown 标记,但**保留原始换行**(最多 maxChars 字符)。
 * 旧实现在 MessageCard.svelte 内联,用 \s+ 把换行也折叠成空格 → 多行内容永远显示成一行。
 * 视觉行数仍由 CSS 的 -webkit-line-clamp:2 负责。
 * @param {unknown} text @param {number} [maxChars]
 */
export function renderPreview(text, maxChars = 180) {
  if (text == null || text === '') return ''
  const normalized = String(text)
    .replace(/\r\n?/g, '\n')
    .replace(/[#*`\[\]()>|_-]/g, ' ')
  const lines = normalized.split('\n').map((line) => line.replace(/[ \t]+/g, ' ').trim())
  const collapsed = []
  for (const line of lines) {
    if (line === '' && collapsed[collapsed.length - 1] === '') continue
    collapsed.push(line)
  }
  let out = collapsed.join('\n').replace(/^\n+/, '')
  if (out.length > maxChars) out = out.slice(0, maxChars) + '...'
  return out
}
