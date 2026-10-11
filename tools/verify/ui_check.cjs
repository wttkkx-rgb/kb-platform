/**
 * 浏览器真机验证（CDP，零依赖）。
 *
 * 用**本机已装的 Chrome** + Node ≥21 内置的全局 `WebSocket` 驱动 CDP，
 * 不装 playwright / puppeteer / agent-browser（后者首次要下 ~500MB）。
 *
 * 当前脚本覆盖的场景（**里程碑相关，接口长起来之后要同步改**）：
 *   登录 → 打开「知识库」页 → 断言未实现接口被正确显示为"尚未实现"，
 *   而不是 axios 的英文原话或「系统繁忙」。
 *
 * 跑法：
 *   node tools/verify/ui_check.cjs
 *   KB_APP=http://localhost:5173 node tools/verify/ui_check.cjs   # 打 Vite 开发服务器
 *   KB_SHOT_DIR=./out node tools/verify/ui_check.cjs
 *
 * 环境变量：
 *   KB_APP        应用地址（默认 http://localhost/login）
 *   KB_CHROME     Chrome/Edge 可执行文件路径（默认自动搜索）
 *   KB_CDP_PORT   CDP 调试端口（默认 9333）
 *   KB_SHOT_DIR   截图输出目录（默认 tools/verify/.out）
 *   KB_TAG        截图文件名里的标签（默认 check）
 */
const { spawn } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

const CDP_PORT = Number(process.env.KB_CDP_PORT || 9333)
const START = process.env.KB_APP || 'http://localhost/login'
const ORIGIN = new URL(START).origin
const TAG = process.env.KB_TAG || 'check'
const SHOT_DIR = process.env.KB_SHOT_DIR || path.join(__dirname, '.out')
const ROUTE = process.env.KB_ROUTE || '/kb'

/** 本机常见安装位置。用户机器上装哪个用哪个，找不到就报错让他设 KB_CHROME。 */
function findBrowser() {
  if (process.env.KB_CHROME) return process.env.KB_CHROME
  const cands = [
    'C:/Program Files/Google/Chrome/Application/chrome.exe',
    'C:/Program Files (x86)/Google/Chrome/Application/chrome.exe',
    'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',
    'C:/Program Files/Microsoft/Edge/Application/msedge.exe',
    '/usr/bin/google-chrome',
    '/usr/bin/chromium',
    '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  ]
  for (const c of cands) {
    if (fs.existsSync(c)) return c
  }
  throw new Error('找不到 Chrome/Edge，请用 KB_CHROME=<exe 路径> 指定')
}

let failures = 0
const log = (...a) => console.log(...a)
function check(name, ok, extra = '') {
  if (!ok) failures++
  log(`${ok ? 'PASS' : 'FAIL'}  ${name}${extra ? '  | ' + extra : ''}`)
}

const USER_DATA = fs.mkdtempSync(path.join(os.tmpdir(), 'kb-cdp-'))

async function main() {
  const chrome = spawn(
    findBrowser(),
    [
      '--headless=new',
      `--remote-debugging-port=${CDP_PORT}`,
      `--user-data-dir=${USER_DATA}`,
      '--no-first-run',
      '--no-default-browser-check',
      '--disable-gpu',
      // 本机把 HTTP_PROXY 注入成 127.0.0.1:10774，不加这个连不上 localhost
      '--no-proxy-server',
      '--window-size=1440,1000',
      'about:blank',
    ],
    { stdio: 'ignore' },
  )

  // 轮询 /json/list 等它就绪 —— 别用固定 sleep，冷启动时长不稳定
  let target = null
  for (let i = 0; i < 60 && !target; i++) {
    await sleep(500)
    try {
      const list = await (await fetch(`http://127.0.0.1:${CDP_PORT}/json/list`)).json()
      target = list.find((t) => t.type === 'page')
    } catch {
      /* 还没起来 */
    }
  }
  if (!target) throw new Error('Chrome CDP 端点没起来')

  const ws = new WebSocket(target.webSocketDebuggerUrl)
  await new Promise((res, rej) => {
    ws.onopen = res
    ws.onerror = rej
  })

  let nextId = 1
  const pending = new Map()
  ws.onmessage = (ev) => {
    const msg = JSON.parse(ev.data)
    if (msg.id && pending.has(msg.id)) {
      const { resolve, reject } = pending.get(msg.id)
      pending.delete(msg.id)
      if (msg.error) reject(new Error(JSON.stringify(msg.error)))
      else resolve(msg.result)
    }
  }
  const send = (method, params = {}) =>
    new Promise((resolve, reject) => {
      const id = nextId++
      pending.set(id, { resolve, reject })
      ws.send(JSON.stringify({ id, method, params }))
    })

  const evalJs = async (expr) => {
    const r = await send('Runtime.evaluate', {
      expression: expr,
      returnByValue: true,
      awaitPromise: true,
    })
    if (r.exceptionDetails) {
      throw new Error('eval 抛错（多半是选择器没命中）: ' + JSON.stringify(r.exceptionDetails))
    }
    return r.result.value
  }

  await send('Page.enable')
  await send('Runtime.enable')
  await send('Network.enable')

  // 收集 /api/** 的真实响应状态 —— 页面文案说得再对，
  // 也要有网络层证据说明它是因为拿到了什么才那么显示的
  const apiResponses = []
  ws.addEventListener('message', (ev) => {
    const m = JSON.parse(ev.data)
    if (m.method === 'Network.responseReceived') {
      const u = m.params.response.url
      if (u.includes('/api/')) apiResponses.push({ url: u, status: m.params.response.status })
    }
  })

  try {
    // sessionStorage 按 origin 隔离，先落到目标源再清
    await send('Page.navigate', { url: START })
    await sleep(2500)
    await evalJs('sessionStorage.clear()')
    await send('Page.navigate', { url: START })
    await sleep(2500)

    const startPath = await evalJs('location.pathname')
    log(`\n起始路由: ${startPath}`)

    // ---- 登录 ----
    await evalJs(`document.querySelector('input[autocomplete="username"]').focus()`)
    await send('Input.insertText', { text: process.env.KB_USER || 'admin' })
    await evalJs(`document.querySelector('input[autocomplete="current-password"]').focus()`)
    await send('Input.insertText', { text: process.env.KB_PASS || 'admin123456' })

    const filled = await evalJs(`(() => {
      const u = document.querySelector('input[autocomplete="username"]').value
      const p = document.querySelector('input[autocomplete="current-password"]').value
      return u + '/' + p
    })()`)
    check('登录表单真的写进去了（v-model 收到 input 事件）',
      filled === `${process.env.KB_USER || 'admin'}/${process.env.KB_PASS || 'admin123456'}`, filled)

    await evalJs(`document.querySelector('.submit').click()`)
    await sleep(2500)
    check('登录成功并跳离 /login', (await evalJs('location.pathname')) !== '/login',
      await evalJs('location.pathname'))
    check('token 已落到 sessionStorage.kb_token',
      (await evalJs(`!!sessionStorage.getItem('kb_token')`)) === true)

    // ---- 打开目标页（硬刷，模拟用户真实操作）----
    apiResponses.length = 0
    await send('Page.navigate', { url: ORIGIN + ROUTE })
    await sleep(3500)
    check(`停在 ${ROUTE} 而不是被踢回 /login`,
      (await evalJs('location.pathname')) === ROUTE, await evalJs('location.pathname'))

    // ★ 断言集中的地方：改契约改这里
    const probe = await evalJs(`(() => {
      const body = document.body.innerText
      return {
        hasNotImplemented: !!document.querySelector('.not-implemented'),
        hasErrorAlert: !!document.querySelector('.el-alert--error'),
        saysNotImplemented: body.includes('尚未实现'),
        mentionsRawAxios: body.includes('Request failed with status code'),
        mentionsBusy: body.includes('系统繁忙'),
        alertText: (document.querySelector('.el-alert--error')?.innerText || '').replace(/\\s+/g,' ').slice(0,120),
      }
    })()`)
    log('\n页面探针: ' + JSON.stringify(probe, null, 2))

    check('显示了「接口尚未实现」块', probe.hasNotImplemented === true)
    check('文案里说「尚未实现」', probe.saysNotImplemented === true)
    check('没有红色错误条', probe.hasErrorAlert === false, probe.alertText)
    check('不再出现 axios 英文原话', probe.mentionsRawAxios === false,
      probe.mentionsRawAxios ? '实际红字：' + probe.alertText : '')
    check('不再出现「系统繁忙」', probe.mentionsBusy === false, probe.alertText)

    log('\n本页 /api 响应: ' + JSON.stringify(apiResponses, null, 2))
    const kbResp = apiResponses.find((r) => r.url.includes('/api/kb'))
    check('GET /api/kb 返回 404（不是 500）',
      kbResp?.status === 404, kbResp ? String(kbResp.status) : '没抓到请求')

    fs.mkdirSync(SHOT_DIR, { recursive: true })
    const shot = await send('Page.captureScreenshot', { format: 'png' })
    const shotPath = path.join(SHOT_DIR, `ui-${TAG}.png`)
    fs.writeFileSync(shotPath, Buffer.from(shot.data, 'base64'))
    log('\n截图: ' + shotPath)
  } finally {
    ws.close()
    chrome.kill()
    await sleep(800)
    fs.rmSync(USER_DATA, { recursive: true, force: true })
  }
}

main()
  .then(() => {
    log(`\n${failures === 0 ? 'ALL PASS' : 'HAS FAILURES'} (failed=${failures})`)
    process.exit(failures === 0 ? 0 : 1)
  })
  .catch((e) => {
    log('\n脚本异常: ' + (e && e.stack ? e.stack : e))
    process.exit(2)
  })
