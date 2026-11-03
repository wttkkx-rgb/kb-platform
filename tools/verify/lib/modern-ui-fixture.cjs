/** 浏览器隔离测试数据：拦截所有 API，不访问业务库或真实模型。 */
const KB_ID = '9007199254740993001'
const markdown = '## 年假安排\n\n| 工龄 | 年假 |\n| --- | --- |\n| 满 1 年 | 5 天 |\n| 满 10 年 | 10 天 |\n\n- 请提前提交申请。\n\n<script>window.__unsafe = true</script>\n\n[危险链接](javascript:alert(1))\n\n[公开说明](https://example.com/policy)'
const citation = { index: 1, docId: '7', docTitle: '员工手册', headingPath: '第三章 / 休假制度', pageNo: 3, segmentId: 'seg-7', snippet: '累计工作已满一年不满十年的，年休假五天。' }

function streamFixture() {
  const originalFetch = window.fetch.bind(window)
  const encoder = new TextEncoder()
  const state = window.__chatTest = { payloads: [], streams: [], nextStatus: 0 }
  window.fetch = async (url, init = {}) => {
    if (String(url) !== '/api/ai/chat') return originalFetch(url, init)
    state.payloads.push(JSON.parse(init.body))
    if (state.nextStatus) {
      const status = state.nextStatus
      state.nextStatus = 0
      return new Response(JSON.stringify({ code: 10002, message: '登录已过期，请重新登录' }), { status, headers: { 'Content-Type': 'application/json' } })
    }
    const record = { aborted: false, closed: false }
    const stream = new ReadableStream({
      start(controller) {
        record.event = (event, data) => {
          if (!record.closed) controller.enqueue(encoder.encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`))
        }
        record.finish = (data = {}) => {
          if (record.closed) return
          record.event('done', { latencyMs: 120, rejected: false, ...data })
          record.closed = true
          controller.close()
        }
        init.signal?.addEventListener('abort', () => {
          record.aborted = true
          if (!record.closed) {
            record.closed = true
            controller.error(new DOMException('测试请求已取消', 'AbortError'))
          }
        }, { once: true })
        record.event('start', { sessionId: '101', traceId: 'test-trace' })
      },
    })
    state.streams.push(record)
    return new Response(stream, { headers: { 'Content-Type': 'text/event-stream' } })
  }
}

async function installFixture(cdp, origin = 'http://127.0.0.1:5174') {
  const state = { denied: false, scopeFail: false, requests: [], unexpected: [], errors: [], role: 'KB_ADMIN', messagesDelay: 0, kbCount: 2, cleanAnswers: false, twoCitations: false, previewDelay: 0, downloadDelay: 0 }
  await cdp.send('Page.addScriptToEvaluateOnNewDocument', { source: `sessionStorage.setItem('kb_token','isolated-ui-test-token');(${streamFixture.toString()})()` })
  const profile = () => ({ id: '1', username: 'test-user', nickname: '测试用户', deptName: '技术部', roles: state.role ? [state.role] : [], accessibleKbIds: [KB_ID, '2'] })
  const kbRows = [
    { id: KB_ID, name: '员工手册', visibility: 'INTERNAL', myPermLevel: 'MANAGE', ownerName: '测试用户', docCount: 3, description: '入职、考勤与休假规定' },
    { id: '2', name: '差旅与报销制度', visibility: 'PRIVATE', myPermLevel: 'READ', ownerName: '财务部', docCount: 2, description: '差旅标准与报销流程' },
  ]
  cdp.onEvent(message => {
    if (message.method === 'Runtime.exceptionThrown') state.errors.push(message.params.exceptionDetails.text)
    if (message.method !== 'Fetch.requestPaused') return
    ;(async () => {
      const { requestId, request } = message.params
      const url = new URL(request.url)
      const p = url.pathname
      if (!p.startsWith('/api/') && !p.startsWith('/actuator/')) {
        await cdp.send('Fetch.continueRequest', { requestId })
        return
      }
      state.requests.push({ path: p, query: url.search, method: request.method, authorization: request.headers.Authorization || request.headers.authorization || '' })
      let status = 200
      let data
      if (p === '/api/auth/me') data = profile()
      else if (p === '/api/chat/sessions') data = { total: 1, list: [{ sessionId: '101', title: '年假如何安排？', messageCount: 2, lastMessageAt: '2026-10-31T09:30:00+08:00' }] }
      else if (/^\/api\/chat\/sessions\/[^/]+\/messages$/.test(p)) {
        if (state.messagesDelay) await new Promise(r => setTimeout(r, state.messagesDelay))
        const answer = state.cleanAnswers ? '## 年假安排\n\n根据员工手册，年休假天数按累计工龄确定：\n\n| 累计工龄 | 每年年休假 |\n| --- | --- |\n| 已满 1 年、不满 10 年 | 5 天 |\n| 已满 10 年、不满 20 年 | 10 天 |\n| 已满 20 年 | 15 天 |\n\n请提前提交休假申请，并与直属负责人确认安排。具体规定可点击下方来源核对。' : markdown
        const citations = state.twoCitations ? [citation, { ...citation, index: 2, docId: '8', docTitle: '报销制度' }] : [citation]
        data = [{ role: 'user', content: '年假如何安排？' }, { role: 'assistant', content: answer, citations, latencyMs: 120 }]
      } else if (p === '/api/kb') {
        if (state.scopeFail) status = 503
        const pageNum = Number(url.searchParams.get('pageNum') || 1)
        const pageSize = Number(url.searchParams.get('pageSize') || 10)
        const allKbs = state.kbCount <= 2 ? kbRows.slice(0, state.kbCount) : [...kbRows, ...Array.from({ length: state.kbCount - 2 }, (_, i) => ({ ...kbRows[1], id: String(i + 3), name: `项目资料 ${i + 3}` }))]
        data = { total: allKbs.length, list: allKbs.slice((pageNum - 1) * pageSize, pageNum * pageSize) }
      } else if (p === '/api/admin/ai-config') data = { provider: 'openai', baseUrl: 'https://api.openai.com/v1', chatModel: 'test-model', hasApiKey: true, apiKeyHint: '已配置', configured: true, source: 'platform' }
      else if (p === '/api/doc/7/preview') {
        if (state.previewDelay) await new Promise(r => setTimeout(r, state.previewDelay))
        if (state.denied) status = 403
        data = { mode: 'text', fileName: '员工手册.md', fileType: 'md', content: '# 员工手册\n\n第三章 休假制度\n\n累计工作已满一年不满十年的，年休假五天。', size: 128, truncated: false }
      } else if (p === '/api/doc/8/preview') data = { mode: 'text', fileName: '报销制度.md', fileType: 'md', content: '# 报销制度\n\n报销需提供有效发票。', size: 64, truncated: false }
      else if (p === '/api/doc/7/download') {
        if (state.downloadDelay) await new Promise(r => setTimeout(r, state.downloadDelay))
        await cdp.send('Fetch.fulfillRequest', { requestId, responseCode: 200, responseHeaders: [{ name: 'Content-Type', value: 'text/markdown; charset=utf-8' }], body: Buffer.from('# 员工手册\n\n测试下载原文。').toString('base64') })
        return
      }
      else if (p === '/api/doc') data = { total: 1, list: [{ id: '7', title: '员工手册', fileName: '员工手册.md', kbId: KB_ID, kbName: '员工手册', fileType: 'md', fileSize: 2048, status: 'READY', chunkCount: 8, uploaderName: '测试用户', createdAt: '2026-10-30T09:00:00+08:00' }] }
      else if (/^\/api\/kb\/[^/]+$/.test(p)) data = kbRows.find(k => k.id === p.split('/').pop()) || kbRows[0]
      else if (p === '/api/depts/tree') data = []
      else {
        state.unexpected.push(p)
        status = 501
      }
      const body = JSON.stringify(status === 200 ? { code: 0, message: 'OK', data } : { code: status === 403 ? 10003 : 50000, message: status === 403 ? '无权访问该文档' : '测试接口暂时不可用' })
      await cdp.send('Fetch.fulfillRequest', { requestId, responseCode: status, responseHeaders: [{ name: 'Content-Type', value: 'application/json; charset=utf-8' }], body: Buffer.from(body).toString('base64') })
    })().catch(e => state.errors.push(e.message))
  })
  await cdp.send('Fetch.enable', { patterns: [{ urlPattern: `${origin}/api/*` }, { urlPattern: `${origin}/actuator/*` }] })
  return state
}

module.exports = { installFixture, markdown, citation, KB_ID }
