/**
 * 问答页浏览器回归。Node >=21 + Chrome/Edge，无新增 npm 测试依赖。
 * 先启动 kb-web（例：npm run dev -- --port 5174），然后：
 * KB_APP=http://127.0.0.1:5174 node tools/verify/ui_chat_modern.cjs
 * 所有 API 与 SSE 都使用隔离数据，绝不访问真实模型或业务数据库。
 */
const path = require('node:path')
const { launch, sleep, createChecker } = require('./lib/cdp')
const { installFixture, citation, KB_ID } = require('./lib/modern-ui-fixture.cjs')
const base = process.env.KB_APP || 'http://127.0.0.1:5174'
const { check, finish } = createChecker()

async function waitFor(cdp, expression, timeout = 5000) {
  const until = Date.now() + timeout
  while (Date.now() < until) {
    if (await cdp.eval(expression)) return true
    await sleep(50)
  }
  return false
}

async function main() {
  const cdp = await launch({ port: Number(process.env.KB_CDP_PORT || 9341) })
  try {
    const fixture = await installFixture(cdp, new URL(base).origin)
    await cdp.navigate(base + '/chat', 400)
    check('问答页面与隔离历史消息确实加载完成', await waitFor(cdp, `document.querySelector('.answer, .answer-markdown')`))
    check('提问范围提供按名称多选的知识库选择器', await cdp.exists('[data-test="chat-scope"].el-select'))
    check('历史回答渲染 Markdown 表格', await cdp.exists('.answer-markdown table'))
    check('来源可以点击预览', await cdp.exists('button[data-test="chat-citation"]'))
    check('没有执行回答中的 HTML', !(await cdp.eval('window.__unsafe === true')))
    check('页面没有未捕获异常', fixture.errors.length === 0, fixture.errors.join('; '))
    if (process.argv.includes('--baseline')) {
      process.exitCode = finish()
      return
    }
    check('危险链接协议没有进入DOM', !(await cdp.eval(`!!document.querySelector('.answer-markdown a[href^="javascript:"]')`)))
    check('外部链接有安全的新窗口属性', await cdp.eval(`(() => { const a = document.querySelector('.answer-markdown a[href="https://example.com/policy"]'); return !!a && a.target === '_blank' && /noopener/.test(a.rel) && /noreferrer/.test(a.rel) })()`))

    await cdp.click('[data-test="chat-citation"]')
    check('点击来源加载员工手册原文', await waitFor(cdp, `Array.from(document.querySelectorAll('.el-dialog')).some(d => d.textContent.includes('累计工作已满一年'))`))
    check('来源预览仍携带登录凭证', fixture.requests.some(r => r.path === '/api/doc/7/preview' && r.authorization === 'Bearer isolated-ui-test-token'))
    await cdp.click('.el-dialog__headerbtn')
    await sleep(250)
    fixture.denied = true
    await cdp.click('[data-test="chat-citation"]')
    check('预览权限不足有明确反馈', await waitFor(cdp, `document.querySelector('.el-dialog')?.textContent.includes('无权访问该文档')`))
    await cdp.click('.el-dialog__headerbtn')
    fixture.denied = false
    await sleep(250)

    await cdp.click('[data-test="chat-new"]')
    await cdp.click('[data-test="chat-scope"] .el-select__wrapper')
    await waitFor(cdp, `Array.from(document.querySelectorAll('.el-select-dropdown__item')).some(e => e.offsetParent && e.textContent.includes('员工手册'))`)
    await cdp.eval(`Array.from(document.querySelectorAll('.el-select-dropdown__item')).find(e => e.offsetParent && e.textContent.includes('员工手册')).click()`)
    await cdp.eval('document.body.click()')
    await cdp.type('[data-test="chat-input"]', '请说明年假安排')
    await cdp.click('[data-test="chat-send"]')
    await waitFor(cdp, 'window.__chatTest.streams.length === 1')
    const payload = await cdp.eval('window.__chatTest.payloads[0]')
    check('按名称选择后发送精确字符串ID', payload.kbIds?.length === 1 && payload.kbIds[0] === KB_ID)
    check('保留原问答API参数', payload.retrievalMode === 'auto' && payload.enableRerank === true && payload.topK === 5 && payload.sessionId === null)
    await cdp.eval(`__chatTest.streams.at(-1).event('stage', { text: '正在检索相关文档' }); __chatTest.streams.at(-1).event('retrieval', { segments: [{ docTitle: '员工手册', score: 0.987, headingPath: '休假制度' }] }); __chatTest.streams.at(-1).event('delta', { text: '## 年假安排\\n\\n正在生成回答。' })`)
    check('流式内容在结束前即可见', await waitFor(cdp, `document.querySelector('.answer-markdown')?.textContent.includes('正在生成回答')`))
    check('检索详情默认收起', await cdp.eval(`(() => { const d = document.querySelector('details[data-test="chat-retrieval"]'); return !!d && !d.open })()`))
    await cdp.click('[data-test="chat-retrieval"] summary')
    check('展开后能核对检索片段与分数', await cdp.eval(`document.querySelector('[data-test="chat-retrieval"]').open && document.querySelector('[data-test="chat-retrieval"]').textContent.includes('0.987')`))
    await cdp.click('[data-test="chat-retrieval"] summary')

    await cdp.eval(`__chatTest.streams.at(-1).event('delta', { text: '\\n\\n' + Array.from({length:60}, (_,i) => '阅读段落 ' + i + '：这是用于验证滚动位置的隔离测试内容。').join('\\n\\n') })`)
    await waitFor(cdp, `document.querySelector('.output').scrollHeight > document.querySelector('.output').clientHeight + 200`)
    await sleep(100)
    check('正在底部阅读时跟随新回答', await cdp.eval(`(() => { const o = document.querySelector('.output'); return o.scrollHeight - o.scrollTop - o.clientHeight < 100 })()`))
    await cdp.eval(`const output = document.querySelector('.output'); output.scrollTop = 0; output.dispatchEvent(new Event('scroll'))`)
    await cdp.eval(`__chatTest.streams.at(-1).event('delta', { text: '\\n\\n新增的最后一段。' })`)
    await sleep(100)
    check('上翻阅读后不被增量拉回底部', await cdp.eval(`document.querySelector('.output').scrollTop < 10`))
    check('提供回到最新回答按钮', await cdp.exists('[data-test="chat-scroll-latest"]'))
    await cdp.click('[data-test="chat-scroll-latest"]')
    await sleep(300)
    check('点击回最新能恢复到底部', await cdp.eval(`(() => { const o = document.querySelector('.output'); return o.scrollHeight - o.scrollTop - o.clientHeight < 100 })()`))
    await cdp.eval(`__chatTest.streams.at(-1).event('citation', { citations: [${JSON.stringify(citation)}] }); __chatTest.streams.at(-1).finish()`)
    await waitFor(cdp, `!document.querySelector('[data-test="chat-stop"]')`)

    await cdp.click('[data-test="chat-new"]')
    // 多选选择器保留范围；通过组件清空按钮恢复全部可见范围。
    await cdp.eval(`(() => { const root = document.querySelector('[data-test="chat-scope"]'); const clear = root.querySelector('.el-select__clear'); if (clear) { clear.dispatchEvent(new MouseEvent('mousedown', {bubbles:true})); clear.click() } else { const close = root.querySelector('.el-tag__close'); close?.click() } })()`)
    await cdp.type('[data-test="chat-input"]', '请继续说明')
    await cdp.click('[data-test="chat-send"]')
    await waitFor(cdp, 'window.__chatTest.payloads.length === 2')
    check('清空选库后检索全部可见知识库', await cdp.eval(`!('kbIds' in __chatTest.payloads[1]) || __chatTest.payloads[1].kbIds.length === 0`))
    await cdp.eval(`__chatTest.streams.at(-1).event('delta', { text: '应保留的部分回答。' })`)
    await waitFor(cdp, `document.querySelector('.answer-markdown')?.textContent.includes('应保留')`)
    await cdp.click('[data-test="chat-stop"]')
    check('停止按钮中断请求并保留已有内容', await waitFor(cdp, `__chatTest.streams.at(-1).aborted && document.querySelector('.answer-markdown')?.textContent.includes('应保留') && !document.querySelector('[data-test="chat-stop"]')`))

    await cdp.click('[data-test="chat-new"]')
    await cdp.type('[data-test="chat-input"]', '输入法组合中的问题')
    const beforeIme = await cdp.eval('__chatTest.payloads.length')
    await cdp.eval(`document.querySelector('[data-test="chat-input"]').dispatchEvent(new KeyboardEvent('keydown', {key:'Enter', code:'Enter', isComposing:true, bubbles:true, cancelable:true}))`)
    await sleep(100)
    check('中文输入法组合期间Enter不发送', (await cdp.eval('__chatTest.payloads.length')) === beforeIme)
    await cdp.click('[data-test="chat-send"]')
    await waitFor(cdp, `__chatTest.payloads.length > ${beforeIme}`)
    await cdp.eval(`__chatTest.streams.at(-1).event('delta', { text: '已有回答' }); __chatTest.streams.at(-1).event('error', { code: 40002, message: '模型暂时不可用，请稍后重试' }); __chatTest.streams.at(-1).finish()`)
    check('流内错误保留正文并提示恢复', await waitFor(cdp, `document.body.textContent.includes('模型暂时不可用') && document.querySelector('.answer-markdown')?.textContent.includes('已有回答')`))

    fixture.messagesDelay = 350
    await cdp.click('[data-test="chat-history"]')
    await waitFor(cdp, `document.querySelector('[data-test="chat-session"]')`)
    await cdp.click('[data-test="chat-session"]')
    await cdp.click('[data-test="chat-new"]')
    await sleep(500)
    check('延迟历史响应不会覆盖新会话', !(await cdp.exists('.answer-markdown table')))
    fixture.messagesDelay = 0

    await cdp.type('[data-test="chat-input"]', '离开页面时取消')
    await cdp.click('[data-test="chat-send"]')
    await waitFor(cdp, `!__chatTest.streams.at(-1).closed`)
    await cdp.eval(`document.querySelector('a[href="/docs"]').click()`)
    check('离开问答页会取消在途请求', await waitFor(cdp, `location.pathname === '/docs' && __chatTest.streams.at(-1).aborted`))

    fixture.kbCount = 102
    const requestsBefore = fixture.requests.length
    await cdp.navigate(base + '/chat', 200)
    check('可见知识库超过一页也完整加载', await waitFor(cdp, `document.querySelector('[data-test="chat-scope"]') && !document.querySelector('[data-test="chat-scope"]').classList.contains('is-loading')`) && (await (async () => { await sleep(200); return fixture.requests.slice(requestsBefore).some(r => r.path === '/api/kb' && new URLSearchParams(r.query).get('pageNum') === '2') })()))
    await cdp.click('[data-test="chat-new"]')
    await cdp.click('[data-test="chat-scope"] .el-select__wrapper')
    await waitFor(cdp, `Array.from(document.querySelectorAll('.el-select-dropdown__item')).some(e => e.offsetParent && e.textContent.includes('项目资料 102'))`)
    await cdp.eval(`Array.from(document.querySelectorAll('.el-select-dropdown__item')).find(e => e.offsetParent && e.textContent.includes('项目资料 102')).click(); document.body.click()`)
    await cdp.type('[data-test="chat-input"]', '检索第二页的知识库')
    await cdp.click('[data-test="chat-send"]')
    await waitFor(cdp, '__chatTest.payloads.length === 1')
    check('第二页知识库确实可以选中并传给后端', await cdp.eval(`__chatTest.payloads[0].kbIds?.includes('102') === true`))
    await cdp.eval('__chatTest.streams.at(-1).finish()')

    fixture.kbCount = 2
    fixture.scopeFail = true
    await cdp.navigate(base + '/chat', 200)
    check('选库加载失败提供重试入口', await waitFor(cdp, `document.querySelector('[data-test="chat-scope-retry"]')`))
    fixture.scopeFail = false
    await cdp.click('[data-test="chat-scope-retry"]')
    check('重试可以恢复知识库选项', await waitFor(cdp, `!document.querySelector('[data-test="chat-scope-retry"]')`))

    fixture.twoCitations = true
    fixture.previewDelay = 350
    await cdp.navigate(base + '/chat', 250)
    await waitFor(cdp, `document.querySelectorAll('[data-test="chat-citation"]').length === 2`)
    await cdp.click('[data-test="chat-citation"]')
    await sleep(40)
    await cdp.click('.el-dialog__headerbtn')
    await sleep(80)
    await cdp.eval(`document.querySelectorAll('[data-test="chat-citation"]')[1].click()`)
    check('第二份引用文档能正常预览', await waitFor(cdp, `document.querySelector('.el-dialog')?.textContent.includes('报销需提供有效发票')`))
    await sleep(450)
    check('旧预览慢响应不会覆盖新文档', await cdp.eval(`document.querySelector('.el-dialog')?.textContent.includes('报销需提供有效发票') && !document.querySelector('.el-dialog')?.textContent.includes('累计工作已满一年')`))
    await cdp.click('.el-dialog__headerbtn')
    await waitFor(cdp, `!document.querySelector('.el-dialog') || document.querySelector('.el-dialog').offsetParent === null`)
    fixture.twoCitations = false
    fixture.previewDelay = 0

    await cdp.eval(`window.__downloadNames = []; const originalAnchorClick = HTMLAnchorElement.prototype.click; HTMLAnchorElement.prototype.click = function() { if (this.download && this.href.startsWith('blob:')) { __downloadNames.push(this.download); return } return originalAnchorClick.call(this) }`)
    fixture.downloadDelay = 350
    await cdp.click('[data-test="chat-citation"]')
    if (!(await waitFor(cdp, `document.querySelector('.el-dialog')?.textContent.includes('累计工作已满一年')`))) throw new Error('下载测试前原文预览未就绪')
    await cdp.eval(`Array.from(document.querySelectorAll('.el-dialog button')).find(e => e.textContent.includes('下载原文')).click()`)
    await cdp.click('.el-dialog__headerbtn')
    await sleep(80)
    await cdp.eval(`document.querySelectorAll('[data-test="chat-citation"]')[1].click()`)
    await waitFor(cdp, '__downloadNames.length === 1')
    check('切换引用后下载仍保留原文档文件名与扩展名', await cdp.eval(`__downloadNames[0] === '员工手册.md'`))
    await cdp.click('.el-dialog__headerbtn')
    fixture.downloadDelay = 0

    await cdp.click('[data-test="chat-new"]')
    await cdp.type('[data-test="chat-input"]', '测试登录过期')
    await cdp.eval('__chatTest.nextStatus = 401')
    await cdp.click('[data-test="chat-send"]')
    check('登录过期有明确提示', await waitFor(cdp, `document.body.textContent.includes('登录已过期')`))

    check('没有请求未经声明的业务接口', fixture.unexpected.length === 0, fixture.unexpected.join(', '))
    check('整轮交互没有未捕获异常', fixture.errors.length === 0, fixture.errors.join('; '))
    const shotDir = process.env.KB_SHOT_DIR || path.join(__dirname, '.out', 'modern-ui')
    await cdp.screenshot(path.join(shotDir, 'chat-desktop.png'))
    process.exitCode = finish()
  } finally { await cdp.close() }
}
main().catch(e => { console.error(e); process.exitCode = 1 })
