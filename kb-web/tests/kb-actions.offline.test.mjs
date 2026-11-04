import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import { mkdtemp, mkdir, rm, writeFile } from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'

const require = createRequire(import.meta.url)
const { launch, sleep } = require('../../tools/verify/lib/cdp.js')
const root = fileURLToPath(new URL('..', import.meta.url))
const artifacts = process.env.KB_ACTIONS_ARTIFACTS
const fixtureRows = [
  { id: '9101', name: '员工制度与公共资料库（用于检查较长名称）', code: 'staff-policy', myPermLevel: 'READ' },
  { id: '9102', name: '协作资料库', code: 'team-documents', myPermLevel: 'WRITE' },
  { id: '9103', name: '研发内部库', code: 'rd-documents', myPermLevel: 'MANAGE' },
  { id: '9104', name: '历史参考库', code: 'reference', myPermLevel: null },
].map(row => ({ ...row, visibility: 'INTERNAL', ownerName: '示例员工', docCount: 3,
  createdAt: '2026-11-04T09:00:00+08:00' }))

// 独立 Vite、浏览器 profile、API 桩；不读取业务库或密钥，不访问真实服务。
test('知识库操作列：分组、权限与菜单交互', { timeout: 120000 }, async t => {
  const envDir = await mkdtemp(path.join(os.tmpdir(), 'kb-actions-env-'))
  const server = await createServer({
    configFile: false, root, envDir, cacheDir: path.join(envDir, '.vite'), plugins: [vue()],
    resolve: { alias: { '@': path.join(root, 'src') } },
    define: { 'import.meta.env.VITE_REQUIRE_AUTH': JSON.stringify('true'),
      'import.meta.env.VITE_DEMO_MODE': JSON.stringify('false') },
    server: { host: '127.0.0.1', port: 0, strictPort: false, proxy: {} },
  })
  let cdp
  try {
    await server.listen()
    const origin = `http://127.0.0.1:${server.httpServer.address().port}`
    cdp = await launch({ port: Number(process.env.KB_ACTIONS_CDP_PORT || 9365) })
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
        requests.push({ method: request.method, path: url.pathname, query: url.search })
        let data = null
        let code = 0
        let messageText = 'OK'
        if (url.pathname === '/api/auth/me') {
          data = { id: '2', username: 'offline-employee', nickname: '示例员工', roles: ['USER'] }
        } else if (url.pathname === '/api/kb' && request.method === 'GET') {
          data = { list: fixtureRows, total: fixtureRows.length }
        } else if (/^\/api\/kb\/\d+\/authorize$/.test(url.pathname) && request.method === 'GET') {
          data = { list: [], total: 0 }
        } else if (url.pathname === '/api/depts/tree') {
          data = []
        } else if (/^\/api\/kb\/\d+$/.test(url.pathname) && request.method === 'GET') {
          const row = fixtureRows.find(row => row.id === url.pathname.split('/').at(-1))
          data = { ...row, chunkSize: 400, chunkOverlap: 60, readyCount: 3,
            description: '离线验证资料；不会写入实际数据库。', embeddingModel: '' }
        } else if (url.pathname === '/api/kb/9103' && request.method === 'DELETE') {
          code = 20002
          messageText = '知识库下仍有文档，禁止删除'
        } else if (url.pathname === '/api/doc') {
          data = { list: [], total: 0 }
        } else {
          unexpected.push(`${request.method} ${url.pathname}`)
          code = 10004
          messageText = '未声明的离线接口'
        }
        await cdp.send('Fetch.fulfillRequest', { requestId, responseCode: 200,
          responseHeaders: [{ name: 'Content-Type', value: 'application/json; charset=utf-8' }],
          body: Buffer.from(JSON.stringify({ code, message: messageText, data })).toString('base64') })
      }
      fulfill().catch(error => interceptionErrors.push(error.message))
    })
    await cdp.send('Fetch.enable', { patterns: [{ urlPattern: '*' }] })
    await cdp.send('Page.addScriptToEvaluateOnNewDocument', {
      source: "sessionStorage.setItem('kb_token', 'offline-actions-token')",
    })
    const waitFor = async (expression, name) => {
      for (let n = 0; n < 120; n++) {
        if (await cdp.eval(expression)) return
        await sleep(50)
      }
      throw new Error(`等待超时：${name}`)
    }
    const rowSelector = index => `.kb-table .el-table__row:nth-child(${index + 1})`
    const menuSelector = '[data-kb-menu-for="9103"]'
    const visible = selector => `(() => {
      const el = document.querySelector(${JSON.stringify(selector)});
      return !!el && el.getBoundingClientRect().width > 0 && el.getBoundingClientRect().height > 0
        && getComputedStyle(el).visibility !== 'hidden';
    })()`
    const key = async (name, keyCode) => {
      for (const type of ['keyDown', 'keyUp']) {
        await cdp.send('Input.dispatchKeyEvent', { type, key: name, code: name, windowsVirtualKeyCode: keyCode })
      }
    }
    const openMenu = async () => {
      await cdp.click(`${rowSelector(2)} .btn-kb-more`)
      await waitFor(visible(`${menuSelector} .btn-kb-edit`), '管理操作菜单')
    }
    const closeDialog = async () => {
      await cdp.eval(`(() => {
        const dialog = [...document.querySelectorAll('.el-dialog')].find(el => el.getBoundingClientRect().height > 0);
        dialog.querySelector('.el-dialog__headerbtn').click();
      })()`)
      await waitFor("![...document.querySelectorAll('.el-dialog')].some(el => el.getBoundingClientRect().height > 0)", '弹窗关闭')
    }
    const openList = async () => {
      await cdp.navigate(`${origin}/kb`, 150)
      await waitFor("document.querySelectorAll('.kb-table .el-table__row').length === 4", '知识库列表')
    }
    await openList()

    await t.test('有管理权的员工拥有更多菜单，其他权限行只保留常用入口', async () => {
      assert.equal(await cdp.exists(`${rowSelector(2)} .btn-kb-more`), true,
        '管理操作应在更多菜单中，不能与常用操作挤成一排')
      for (const index of [0, 1, 3]) {
        assert.equal(await cdp.exists(`${rowSelector(index)} .btn-kb-more`), false)
      }
    })

    await t.test('常用入口与权限标签分开显示，跨行位置对齐且互不重叠', async () => {
      assert.equal(await cdp.eval("document.querySelectorAll('.kb-row-actions').length"), 4)
      for (const index of [0, 1, 2, 3]) {
        assert.equal(await cdp.exists(`${rowSelector(index)} .btn-kb-detail`), true)
        assert.equal(await cdp.exists(`${rowSelector(index)} .btn-kb-docs`), true)
      }
      for (const [index, label] of [[0, '只读'], [1, '读写'], [3, '无管理权']]) {
        assert.equal(await cdp.eval(`document.querySelector(${JSON.stringify(`${rowSelector(index)} .perm-readonly`)}).textContent.trim()`), label)
      }
      const positions = await cdp.eval(`Array.from(document.querySelectorAll('.kb-row-actions'), group => {
        const buttons = [...group.querySelectorAll('.btn-kb-detail,.btn-kb-docs')].map(el => {
          const box = el.getBoundingClientRect(); return { left: box.left, right: box.right, top: box.top, bottom: box.bottom };
        });
        const tail = group.querySelector('.kb-actions-tail').getBoundingClientRect();
        return { buttons, tail: { left: tail.left, top: tail.top, bottom: tail.bottom } };
      })`)
      for (const { buttons, tail } of positions) {
        assert.ok(buttons[1].left - buttons[0].right >= 4, '详情和文档应有可见间距')
        assert.ok(tail.left - buttons[1].right >= 4, '管理区与常用操作应有可见间距')
        assert.ok(buttons.every(box => box.bottom - box.top >= 24), '操作应有可点击面积')
        assert.ok(Math.abs((buttons[0].top + buttons[0].bottom) - (buttons[1].top + buttons[1].bottom)) <= 2)
      }
      for (const index of [0, 1]) {
        const x = positions.map(row => row.buttons[index].left)
        assert.ok(Math.max(...x) - Math.min(...x) <= 1, '不同权限行的常用操作应对齐')
      }
    })

    await t.test('只读行仍可查看详情', async () => {
      await cdp.click(`${rowSelector(0)} .btn-kb-detail`)
      await waitFor(visible('.el-drawer'), '知识库详情抽屉')
      await waitFor("document.querySelector('.el-drawer')?.innerText.includes('员工制度与公共资料库')", '详情内容')
      assert.ok(requests.some(request => request.method === 'GET' && request.path === '/api/kb/9101'))
      await cdp.click('.el-drawer__close-btn')
      await waitFor(`!${visible('.el-drawer')}`, '详情抽屉关闭')
    })

    await t.test('只读行文档入口保留知识库过滤条件', async () => {
      await cdp.click(`${rowSelector(0)} .btn-kb-docs`)
      await waitFor("location.pathname === '/docs'", '文档列表')
      assert.equal(await cdp.eval("new URLSearchParams(location.search).get('kbId')"), '9101')
      await waitFor("document.querySelector('.doc-view')", '文档列表内容')
      await openList()
    })

    await t.test('更多菜单编辑沿用真实详情字段，不使用列表项补假数据', async () => {
      await openMenu()
      await cdp.click(`${menuSelector} .btn-kb-edit`)
      await waitFor(visible('.el-dialog'), '编辑弹窗')
      await waitFor("document.querySelector('[data-test=kb-chunk-size] input')?.value === '400'", '切片参数')
      assert.equal(await cdp.eval("document.querySelector('[data-test=kb-chunk-overlap] input').value"), '60')
      assert.ok(requests.some(request => request.method === 'GET' && request.path === '/api/kb/9103'))
      await closeDialog()
    })

    await t.test('更多菜单授权可打开，普通用户不请求管理员用户搜索', async () => {
      await openMenu()
      await cdp.click(`${menuSelector} .btn-kb-auth`)
      await waitFor("[...document.querySelectorAll('.el-dialog')].some(el => el.getBoundingClientRect().height > 0 && el.innerText.includes('授权 · 研发内部库'))", '授权弹窗')
      assert.ok(requests.some(request => request.path === '/api/kb/9103/authorize' && request.method === 'GET'))
      assert.equal(requests.some(request => request.path === '/api/users'), false)
      await closeDialog()
    })

    await t.test('取消级联删除仅保留首次探测，不发强制删除', async () => {
      const before = requests.filter(request => request.method === 'DELETE').length
      await openMenu()
      await cdp.click(`${menuSelector} .btn-kb-delete`)
      await waitFor(visible('.kb-cascade-confirm'), '级联删除确认')
      assert.equal(await cdp.exists('.el-message--error'), false, '业务探测不应弹错误提示')
      await cdp.click('.kb-cascade-confirm .el-message-box__btns .el-button:first-child')
      await waitFor(`!${visible('.kb-cascade-confirm')}`, '取消删除')
      const deletes = requests.filter(request => request.method === 'DELETE').slice(before)
      assert.equal(deletes.length, 1)
      assert.equal(deletes[0].path, '/api/kb/9103')
      assert.equal(new URLSearchParams(deletes[0].query).get('force'), 'false')
    })

    await t.test('更多按钮含库名且支持键盘打开与关闭', async () => {
      const trigger = `${rowSelector(2)} .btn-kb-more`
      assert.match(await cdp.eval(`document.querySelector(${JSON.stringify(trigger)}).getAttribute('aria-label')`), /研发内部库/)
      await cdp.eval(`document.querySelector(${JSON.stringify(trigger)}).focus()`)
      await key('Enter', 13)
      await waitFor(visible(`${menuSelector} .btn-kb-edit`), '键盘打开菜单')
      await key('Escape', 27)
      await waitFor(`!${visible(menuSelector)}`, '键盘关闭菜单')
    })

    const viewports = []
    for (const width of [1440, 768, 390]) {
      await t.test(`${width}px 视口常用操作可点击、菜单不裁切且页面不撑宽`, async () => {
        await cdp.send('Emulation.setDeviceMetricsOverride', { width, height: 1000, deviceScaleFactor: 1, mobile: false })
        await openList()
        const before = await cdp.eval(`(() => {
          const row = document.querySelector(${JSON.stringify(rowSelector(2))});
          const control = row.querySelector('.btn-kb-more').getBoundingClientRect();
          return { pageWidth: document.documentElement.scrollWidth, viewportWidth: innerWidth,
            control: { left: control.left, right: control.right, top: control.top, bottom: control.bottom } };
        })()`)
        assert.ok(before.pageWidth <= before.viewportWidth, '页面应在视口内，表格独立横向滚动')
        assert.ok(before.control.left >= 0 && before.control.right <= width)
        await openMenu()
        await sleep(200) // 让现有浮层过渡结束后统一采样几何与截图。
        const menu = await cdp.eval(`(() => {
          const box = document.querySelector(${JSON.stringify(menuSelector)}).getBoundingClientRect();
          return { left: box.left, right: box.right, top: box.top, bottom: box.bottom };
        })()`)
        assert.ok(menu.left >= 0 && menu.right <= width, '菜单应完整留在视口内')
        assert.ok(menu.top >= 0 && menu.bottom <= 1000, '菜单不能被固定列或视口裁切')
        viewports.push({ width, ...before, menu })
        if (artifacts) {
          await mkdir(artifacts, { recursive: true })
          await cdp.screenshot(path.join(artifacts, `kb-actions-${width}.png`))
          const clip = await cdp.eval(`(() => {
            const box = document.querySelector('.kb-table').getBoundingClientRect();
            const menu = document.querySelector(${JSON.stringify(menuSelector)}).getBoundingClientRect();
            const x = Math.max(0, box.right - 224);
            return { x, y: box.top, width: box.right - x,
              height: Math.min(Math.max(box.bottom, menu.bottom + 8), innerHeight) - box.top, scale: 1 };
          })()`)
          const cropped = await cdp.send('Page.captureScreenshot', { format: 'png', clip })
          await writeFile(path.join(artifacts, `kb-actions-${width}-column.png`), Buffer.from(cropped.data, 'base64'))
        }
        await key('Escape', 27)
        await waitFor(`!${visible(menuSelector)}`, '菜单关闭')
      })
    }

    if (artifacts) await writeFile(path.join(artifacts, 'viewports.json'), JSON.stringify(viewports, null, 2))

    assert.deepEqual(unexpected, [])
    assert.deepEqual(interceptionErrors, [])
    assert.deepEqual(runtimeErrors, [])
  } finally {
    await cdp?.close()
    await server.close()
    assert.equal(path.dirname(envDir), os.tmpdir())
    assert.match(path.basename(envDir), /^kb-actions-env-/)
    await rm(envDir, { recursive: true, force: true })
  }
})
