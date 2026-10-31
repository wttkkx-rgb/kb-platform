import assert from 'node:assert/strict'
import { test } from 'node:test'
import { renderAnswerMarkdown } from './answerMarkdown.js'

test('model-provided HTML and unsafe links remain inert text', () => {
  const html = renderAnswerMarkdown('<script>alert(1)</script>\n\n<img src=x onerror=alert(1)>\n\n[x](javascript:alert(1))\n\n[x](JaVaScRiPt:alert(1))\n\n[x](data:text/html,hello)\n\n[x](file:///etc/passwd)')
  assert.doesNotMatch(html, /<script|<img|href="(?:javascript|data|file):/i)
  assert.match(html, /&lt;script&gt;/)
})

test('external links open safely without replacing the active chat', () => {
  const html = renderAnswerMarkdown('[制度说明](https://example.com/policy)')
  assert.match(html, /target="_blank"/)
  assert.match(html, /rel="noopener noreferrer"/)
})

test('headings, lists, tables and fenced code have readable semantic markup', () => {
  const html = renderAnswerMarkdown('## 制度\n\n- 申请\n\n| 工龄 | 天数 |\n| --- | --- |\n| 1 年 | 5 |\n\n```java\nString html = "<script>";\n```')
  assert.match(html, /<h2>制度<\/h2>/)
  assert.match(html, /<ul>/)
  assert.match(html, /class="answer-table-scroll"/)
  assert.match(html, /<table>/)
  assert.match(html, /<pre><code class="language-java">/)
  assert.match(html, /&lt;script&gt;/)
})
