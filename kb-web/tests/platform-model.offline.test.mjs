import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import { mkdtemp, rm } from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'

const require = createRequire(import.meta.url)
const { launch, sleep } = require('../../tools/verify/lib/cdp.js')
const root = fileURLToPath(new URL('..', import.meta.url))
const artifacts = process.env.KB_OFFLINE_ARTIFACTS

// 独立 Vite（无代理、空 env 目录）和浏览器 profile；所有 API 在 CDP 层拦截。
// 不读取真实凭据、不访问现有服务、不发起模型请求。
test('平台模型设置：隔离浏览器权限与表单回归', { timeout: 120000 }, async t => {
  const envDir = await mkdtemp(path.join(os.tmpdir(), 'kb-model-env-'))
  const server = await createServer({
    configFile: false, root, envDir, plugins: [vue()],
    resolve: { alias: { '@': path.join(root, 'src') } },
    define: {
      'import.meta.env.VITE_REQUIRE_AUTH': JSON.stringify('true'),
      'import.meta.env.VITE_DEMO_MODE': JSON.stringify(process.env.KB_TEST_DEMO || 'false'),
    },
    server: { host: '127.0.0.1', port: 0, strictPort: false, proxy: {} },
  })
  let cdp
  try {
    await server.listen()
    const origin = `http://127.0.0.1:${server.httpServer.address().port}`
    cdp = await launch({ port: Number(process.env.KB_TEST_CDP_PORT || 9348) })
    let role = 'USER'
    let homeFixture = false
    let chatErrorMode = 'json'
    let config = { provider: null, baseUrl: null, chatModel: null, hasApiKey: false,
      apiKeyHint: null, updatedAt: null, configured: false, source: 'deployment' }
    const requests = []
    const unexpected = []
    const interceptionErrors = []
    const runtimeErrors = []
    cdp.onEvent(message => {
      if (message.method === 'Runtime.exceptionThrown') runtimeErrors.push(message.params.exceptionDetails)
      if (message.method !== 'Fetch.requestPaused') return
      const { requestId, request } = message.params
      const url = new URL(request.url)
      const fulfill = async () => {
        if (url.origin !== origin) {
          unexpected.push(request.url)
          await cdp.send('Fetch.failRequest', { requestId, errorReason: 'BlockedByClient' })
          return
        }
        if (!url.pathname.startsWith('/api/') && !url.pathname.startsWith('/actuator')) {
          await cdp.send('Fetch.continueRequest', { requestId })
          return
        }
        const body = request.postData ? JSON.parse(request.postData) : null
        requests.push({ method: request.method, path: url.pathname, body })
        let data = null
        let code = 0
        let messageText = 'ok'
        let responseCode = 200
        if (url.pathname.startsWith('/api/admin/ai-config') && role !== 'KB_ADMIN') {
          responseCode = 403
          code = 10003
          messageText = '无权访问该资源'
        } else if (url.pathname === '/api/auth/me') {
          data = { id: 'offline-user', username: 'offline', nickname: '离线测试', roles: [role] }
        } else if (url.pathname === '/api/auth/login') {
          data = { token: 'offline-test-token', user: {
            id: 'offline-user', username: body.username, nickname: '离线测试', roles: [role],
          } }
        } else if (url.pathname === '/api/admin/ai-config') {
          if (request.method === 'PUT') {
            const changedAddress = config.baseUrl !== body.baseUrl
            const hasApiKey = Boolean(body.apiKey) || (!changedAddress && config.hasApiKey)
            config = { ...config, ...body, hasApiKey, apiKeyHint: hasApiKey ? 'sk-****test' : null,
              configured: true, source: 'platform', updatedAt: '离线测试时间' }
          }
          data = { ...config }
          delete data.apiKey
        } else if (url.pathname === '/api/admin/ai-config/api-key') {
          config = { ...config, hasApiKey: false, apiKeyHint: null }
        } else if (url.pathname === '/api/admin/ai-config/test') {
          data = { models: ['offline-model', 'embedding-model'], baseUrl: body.baseUrl,
            latencyMs: 1, message: '离线桩连接成功' }
        } else if (url.pathname === '/api/kb') {
          data = { list: [{ id: 'offline-kb', name: '离线知识库' }], total: 1 }
        } else if (url.pathname === '/api/doc') {
          data = { list: [], total: 0 }
        } else if (url.pathname === '/api/chat/sessions') {
          // 首页串行加载会话后曾继续读取管理配置，延迟响应可暴露过早断言。
          if (homeFixture) await sleep(250)
          data = { list: [], total: 0 }
        } else if (url.pathname === '/api/ai/chat') {
          code = 40006
          messageText = '旧个人 Key 引导不应显示'
          if (chatErrorMode === 'sse') {
            await cdp.send('Fetch.fulfillRequest', { requestId, responseCode: 200,
              responseHeaders: [{ name: 'Content-Type', value: 'text/event-stream' }],
              body: Buffer.from(`event: error\ndata: ${JSON.stringify({ code, message: messageText })}\n\n`).toString('base64') })
            return
          }
        } else {
          unexpected.push(`${request.method} ${url.pathname}`)
          code = 10004
          messageText = '未声明的离线接口'
        }
        await cdp.send('Fetch.fulfillRequest', { requestId, responseCode,
          responseHeaders: [{ name: 'Content-Type', value: 'application/json' }],
          body: Buffer.from(JSON.stringify({ code, message: messageText, data })).toString('base64') })
      }
      fulfill().catch(error => interceptionErrors.push(error.message))
    })
    await cdp.send('Fetch.enable', { patterns: [{ urlPattern: '*' }] })
    await cdp.send('Page.addScriptToEvaluateOnNewDocument', {
      source: "location.pathname === '/login' ? sessionStorage.removeItem('kb_token') : sessionStorage.setItem('kb_token', 'offline-test-token')",
    })
    const waitFor = async (expression, name) => {
      for (let i = 0; i < 100; i++) {
        if (await cdp.eval(expression)) return
        await sleep(50)
      }
      throw new Error(`等待超时：${name}`)
    }
    const open = async (route, userRole) => {
      role = userRole
      homeFixture = route === '/'
      requests.length = 0
      await cdp.navigate(`${origin}${route}`, 150)
      await waitFor(route.startsWith('/login')
        ? "document.querySelector('.login-page')" : "document.querySelector('.layout-main')", '页面布局')
      await sleep(100)
    }
    const text = () => cdp.eval('document.body.innerText')
    const write = async (selector, value) => cdp.eval(`(() => {
      const input = document.querySelector(${JSON.stringify(selector)});
      input.value = ${JSON.stringify(value)}; input.dispatchEvent(new Event('input', { bubbles: true }));
    })()`)
    const buttonDisabled = selector => cdp.eval(`document.querySelector(${JSON.stringify(selector)})?.disabled`)
    const managed = () => requests.filter(request => /ai-config/.test(request.path))

    const loginCases = [
      ['员工从模型设置登录回概览', 'USER', '/settings/ai', '/'],
      ['员工从用户管理登录回概览', 'USER', '/users', '/'],
      ['员工从部门管理登录回概览', 'USER', '/depts', '/'],
      ['员工从系统自检登录回概览', 'USER', '/system-status', '/'],
      ['管理员登录后保留模型设置目标', 'KB_ADMIN', '/settings/ai?from=login', '/settings/ai?from=login'],
      ['员工登录后保留问答目标', 'USER', '/chat?from=login', '/chat?from=login'],
      ['员工登录后保留文档过滤条件与锚点', 'USER', '/docs?kbId=offline-kb#section', '/docs?kbId=offline-kb#section'],
      ['无跳转参数时登录到概览', 'USER', null, '/'],
      ['多值跳转参数登录到概览', 'USER', ['/chat', '/settings/ai'], '/'],
      ['外部跳转参数登录到概览', 'USER', 'https://example.invalid/', '/'],
      ['协议相对跳转参数登录到概览', 'USER', '//example.invalid/', '/'],
      ['含反斜杠的跳转参数登录到概览', 'USER', '/\\example.invalid/', '/'],
      ['含控制符的跳转参数登录到概览', 'USER', '/chat\n', '/'],
      ['登录页循环目标回概览', 'USER', '/login?redirect=/settings/ai', '/'],
      ['未知路由目标回概览', 'USER', '/missing-page', '/'],
    ]
    for (const [name, userRole, redirect, expected] of loginCases) {
      await t.test(name, async () => {
        const query = new URLSearchParams()
        for (const value of Array.isArray(redirect) ? redirect : redirect === null ? [] : [redirect]) {
          query.append('redirect', value)
        }
        await open(`/login${query.size ? `?${query}` : ''}`, userRole)
        await waitFor("document.querySelector('input[autocomplete=username]')", '登录表单')
        await write('input[autocomplete=username]', userRole === 'KB_ADMIN' ? 'offline-admin' : 'offline-employee')
        await write('input[autocomplete=current-password]', 'offline-password')
        await cdp.click('.submit')
        await waitFor("location.pathname !== '/login'", '登录完成')
        assert.equal(await cdp.eval('location.pathname + location.search + location.hash'), expected)
        await waitFor("document.querySelector('.layout-main')", '登录后布局')
        if (expected === '/') await waitFor("document.querySelector('.home-hero')", '员工概览')
        if (userRole === 'USER') assert.deepEqual(managed(), [])
      })
    }

    for (const userRole of ['USER', 'KB_ADMIN']) {
      await t.test(`${userRole} 首页不读取模型管理配置，不显示个人配置提示`, async () => {
        await open('/', userRole)
        await waitFor("document.querySelector('.home-hero')", '首页')
        await waitFor("[...document.querySelectorAll('.ledger-value')].some(el => el.textContent.includes('1'))", '首页统计')
        await waitFor("document.querySelectorAll('.ledger-value')[1]?.textContent.trim().startsWith('0')", '会话统计加载完成')
        await cdp.eval('new Promise(resolve => setTimeout(resolve, 0))')
        assert.deepEqual(managed(), [], '首页只能读取当前用户可见的业务数据')
        assert.doesNotMatch(await text(), /每个账号独立保存|问答模型还没有配置|待配置/)
        assert.equal(await cdp.exists('.home a[href="/settings/ai"]'), false)
        assert.equal(await cdp.exists('.el-message--error'), false)
        if (artifacts) await cdp.screenshot(path.join(artifacts, `home-${userRole}.png`))
      })
    }

    await t.test('员工直达显示无权限，隐藏菜单，零配置请求', async () => {
      await open('/settings/ai', 'USER')
      assert.match(await text(), /无权限|没有.*权限/)
      assert.equal(await cdp.exists('.menu-ai-settings'), false)
      assert.equal(await cdp.exists('[data-test="ai-save"]'), false)
      assert.deepEqual(managed(), [])
      if (artifacts) await cdp.screenshot(path.join(artifacts, 'employee-settings.png'))
    })

    if (process.env.KB_TEST_DEMO === 'true') {
      await t.test('演示模式管理员也不显示平台设置菜单', async () => {
        await open('/settings/ai', 'KB_ADMIN')
        assert.equal(await cdp.exists('.menu-ai-settings'), false)
      })
      assert.deepEqual(unexpected, [])
      assert.deepEqual(interceptionErrors, [])
      assert.deepEqual(runtimeErrors, [])
      return
    }

    await t.test('管理员显示平台入口与部署兜底，不回填 Key', async () => {
      await open('/settings/ai', 'KB_ADMIN')
      await waitFor("document.body.innerText.includes('尚未保存平台配置')", '部署空态')
      assert.match(await text(), /问答沿用部署环境的系统模型/)
      assert.equal(await cdp.eval("document.querySelector('.menu-ai-settings').textContent.trim()"), '平台模型设置')
      assert.deepEqual(managed().map(({ method, path }) => ({ method, path })), [{ method: 'GET', path: '/api/admin/ai-config' }])
      assert.equal(await cdp.eval("document.querySelector('input[data-test=ai-api-key]').value"), '')
      if (artifacts) await cdp.screenshot(path.join(artifacts, 'admin-deployment.png'))
    })

    await t.test('无 Key 且未选模型时可测试；保存须有模型；免密模型可保存', async () => {
      await write('input[data-test=ai-base-url]', 'http://127.0.0.1:11434/v1')
      assert.equal(await buttonDisabled('[data-test=ai-save]'), true)
      await cdp.click('[data-test=ai-test]')
      await waitFor("document.querySelector('[data-test=ai-test-result]')", '连接探测结果')
      const request = managed().find(request => request.method === 'POST')
      assert.deepEqual(request.body, { baseUrl: 'http://127.0.0.1:11434/v1' })
      await cdp.click('[data-test=ai-model]')
      await waitFor("[...document.querySelectorAll('.el-select-dropdown__item')].some(el => el.textContent === 'offline-model')", '探测模型列表')
      await cdp.eval("[...document.querySelectorAll('.el-select-dropdown__item')].find(el => el.textContent === 'offline-model').click()")
      await sleep(80)
      assert.equal(await buttonDisabled('[data-test=ai-save]'), false)
      await cdp.click('[data-test=ai-save]')
      await waitFor("document.body.innerText.includes('平台配置已生效')", '平台生效状态')
      const saved = managed().find(request => request.method === 'PUT')
      assert.deepEqual(saved.body, { provider: 'deepseek', baseUrl: 'http://127.0.0.1:11434/v1', chatModel: 'offline-model' })
      assert.equal(await cdp.eval("document.querySelector('input[data-test=ai-api-key]').value"), '')
      if (artifacts) await cdp.screenshot(path.join(artifacts, 'admin-local-model.png'))
    })

    await t.test('已有 Key 只显示打码，同地址留空保存不提交 hint，换址提示清除旧 Key', async () => {
      config = { ...config, hasApiKey: true, apiKeyHint: 'sk-****test' }
      await open('/settings/ai', 'KB_ADMIN')
      await waitFor("document.body.innerText.includes('sk-****test')", '密钥打码')
      assert.equal(await cdp.eval("document.querySelector('input[data-test=ai-api-key]').value"), '')
      await cdp.click('[data-test=ai-save]')
      await waitFor("!document.querySelector('[data-test=ai-save]').classList.contains('is-loading')", '保存完成')
      assert.equal(Object.hasOwn(managed().find(request => request.method === 'PUT').body, 'apiKey'), false)
      await write('input[data-test=ai-base-url]', 'http://127.0.0.1:11435/v1')
      assert.match(await text(), /(?:更换|变更|修改)地址.*清除|清除.*(?:更换|变更|修改)地址/)
      await cdp.click('[data-test=ai-save]')
      await waitFor("!document.querySelector('[data-test=ai-clear-key]')", '换址清除旧 Key')
    })

    await t.test('清空 Key 提醒影响共享问答并只调用管理员 DELETE', async () => {
      config = { ...config, hasApiKey: true, apiKeyHint: 'sk-****test' }
      await open('/settings/ai', 'KB_ADMIN')
      await waitFor("document.querySelector('[data-test=ai-clear-key]')", '清空按钮')
      await cdp.click('[data-test=ai-clear-key]')
      await waitFor("document.querySelector('.el-message-box')", '清空确认')
      assert.match(await cdp.eval("document.querySelector('.el-message-box').innerText"), /所有用户|全平台|共享/)
      await cdp.click('.el-message-box__btns .el-button--primary')
      await waitFor("!document.querySelector('[data-test=ai-clear-key]')", '清空结束')
      assert.equal(managed().filter(request => request.method === 'DELETE').length, 1)
      assert.equal(managed().find(request => request.method === 'DELETE').path, '/api/admin/ai-config/api-key')
    })

    await t.test('确认框打开后撤回管理员角色，不发送清空请求', async () => {
      config = { ...config, hasApiKey: true, apiKeyHint: 'sk-****test' }
      await open('/settings/ai', 'KB_ADMIN')
      await waitFor("document.querySelector('[data-test=ai-clear-key]')", '清空按钮')
      await cdp.click('[data-test=ai-clear-key]')
      await waitFor("document.querySelector('.el-message-box')", '清空确认')
      await cdp.eval("document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.get('user').profile.roles = ['USER']")
      await cdp.click('.el-message-box__btns .el-button--primary')
      await waitFor("!document.querySelector('[data-test=ai-save]')", '角色撤回后移除表单')
      assert.equal(managed().some(request => request.method === 'DELETE'), false)
      assert.equal(await cdp.exists('.menu-ai-settings'), false)
    })

    for (const userRole of ['USER', 'KB_ADMIN']) for (const mode of ['json', 'sse']) {
      await t.test(`${userRole} 问答 ${mode} 40006 按角色指引`, async () => {
        chatErrorMode = mode
        await open('/chat', userRole)
        await write('textarea', '离线测试问题')
        await cdp.eval("document.querySelector('textarea').dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))")
        await waitFor("document.querySelector('.answer-error')", '问答错误提示')
        const message = await cdp.eval("document.querySelector('.answer-error').innerText")
        assert.match(message, userRole === 'USER' ? /联系管理员/ : /平台模型设置/)
        assert.doesNotMatch(message, /我的 AI 设置|旧个人 Key/)
        assert.equal(await cdp.exists('[data-test=chat-platform-settings]'), userRole === 'KB_ADMIN')
        assert.deepEqual(managed(), [])
        if (userRole === 'KB_ADMIN') {
          await cdp.click('[data-test=chat-platform-settings]')
          await waitFor("document.querySelector('[data-test=ai-save]')", '问答跳转平台设置')
          assert.equal(managed()[0]?.path, '/api/admin/ai-config')
        }
        if (artifacts) await cdp.screenshot(path.join(artifacts, `chat-${userRole}-${mode}.png`))
      })
    }

    await t.test('登录态移除后访问设置回到登录页，不请求配置', async () => {
      await open('/chat', 'USER')
      await cdp.eval("sessionStorage.removeItem('kb_token'); document.querySelector('#app').__vue_app__.config.globalProperties.$router.push('/settings/ai')")
      await waitFor("location.pathname === '/login'", '匿名跳转登录')
      assert.deepEqual(managed(), [])
    })

    await t.test('窄屏表单保持在视口内，无脚本异常、未声明接口或外网请求', async () => {
      await cdp.send('Emulation.setDeviceMetricsOverride', { width: 390, height: 844, deviceScaleFactor: 1, mobile: false })
      await open('/settings/ai', 'KB_ADMIN')
      await waitFor("document.querySelector('[data-test=ai-save]')", '窄屏表单')
      assert.equal(await cdp.eval('document.documentElement.scrollWidth <= innerWidth'), true)
      if (artifacts) await cdp.screenshot(path.join(artifacts, 'admin-mobile.png'))
      assert.deepEqual(unexpected, [])
      assert.deepEqual(interceptionErrors, [])
      assert.deepEqual(runtimeErrors, [])
    })
  } finally {
    await cdp?.close()
    await server.close()
    await rm(envDir, { recursive: true, force: true })
  }
})
