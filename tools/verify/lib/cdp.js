/**
 * 极简 CDP 客户端 —— 用 Node ≥21 内置的全局 `WebSocket`，不依赖任何 npm 包。
 *
 * 为什么不直接用 agent-browser / playwright：它们首次要下 ~500MB，而本机磁盘很紧；
 * 而这里需要的只是「打开页面 / 执行 JS / 真发鼠标键盘事件 / 截图 / 看网络响应」，
 * 三十来行的请求-响应配对就够了。
 *
 * 用法：
 *   const { launch, sleep } = require('./lib/cdp')
 *   const cdp = await launch()
 *   try {
 *     await cdp.navigate('http://localhost/login')
 *     await cdp.type('input[autocomplete="username"]', 'admin')
 *     console.log(await cdp.eval('location.pathname'))
 *   } finally { await cdp.close() }
 */
const { spawn } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

/** 本机常见安装位置。装了哪个用哪个；找不到就报错让调用方设 KB_CHROME。 */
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
  for (const c of cands) if (fs.existsSync(c)) return c
  throw new Error('找不到 Chrome/Edge，请用 KB_CHROME=<可执行文件路径> 指定')
}

class Cdp {
  constructor(ws, chrome, userDataDir) {
    this.ws = ws
    this.chrome = chrome
    this.userDataDir = userDataDir
    this._nextId = 1
    this._pending = new Map()
    /** /api/** 的真实响应，供「网络层证据」使用 */
    this.apiResponses = []
    this._listeners = []

    ws.onmessage = (ev) => {
      const msg = JSON.parse(ev.data)
      if (msg.id && this._pending.has(msg.id)) {
        const { resolve, reject } = this._pending.get(msg.id)
        this._pending.delete(msg.id)
        if (msg.error) reject(new Error(JSON.stringify(msg.error)))
        else resolve(msg.result)
        return
      }
      if (!msg.method) return
      if (msg.method === 'Network.responseReceived') {
        const u = msg.params.response.url
        if (u.includes('/api/')) {
          this.apiResponses.push({ url: u, status: msg.params.response.status })
        }
      }
      for (const fn of this._listeners) fn(msg)
    }
  }

  send(method, params = {}) {
    return new Promise((resolve, reject) => {
      const id = this._nextId++
      this._pending.set(id, { resolve, reject })
      this.ws.send(JSON.stringify({ id, method, params }))
    })
  }

  /** 执行 JS 并取回值。`returnByValue` 必须有，否则拿到的是对象引用句柄。 */
  async eval(expression) {
    const r = await this.send('Runtime.evaluate', {
      expression,
      returnByValue: true,
      awaitPromise: true,
    })
    if (r.exceptionDetails) {
      throw new Error('eval 抛错（多半是选择器没命中）: ' + JSON.stringify(r.exceptionDetails))
    }
    return r.result.value
  }

  onEvent(fn) {
    this._listeners.push(fn)
  }

  async navigate(url, settleMs = 2500) {
    const res = await this.send('Page.navigate', { url })
    await sleep(settleMs)

    // 打开失败时必须在这里点破，别让脚本继续往下跑。
    //
    // 踩过（2026-10-14）：目标入口没起（比如默认的 `http://localhost/login` 走 80 端口，
    // 而 nginx 没开），页面会停在错误页/空白页上，此时脚本里第一句
    // `sessionStorage.clear()` 就抛 `SecurityError: Failed to read the 'sessionStorage'
    // property from 'Window': Access is denied` —— 报错看着像前端代码坏了，其实只是
    // 服务没起。`Page.navigate` 的返回值里带 `errorText`（如 `net::ERR_CONNECTION_REFUSED`），
    // 用它判断最准。
    if (res && res.errorText) {
      throw new Error(
        `打开 ${url} 失败：${res.errorText}\n` +
          `        服务起来了吗？入口不对就用 KB_APP=<url> 指定（例如 ` +
          `KB_APP=http://127.0.0.1:5173/login 走 Vite，KB_APP=http://localhost/login 走 nginx:80）`,
      )
    }
  }

  /**
   * 往输入框里打字。
   *
   * **不能用 `el.value = 'x'`**：Vue/React 的 v-model 依赖真实的 input 事件，
   * 直接赋值不会触发，组件 state 仍是空串，后面点提交等于没输入。
   * CDP 的 `Input.insertText` 会走真实的输入路径。
   */
  async type(selector, text) {
    await this.eval(`document.querySelector(${JSON.stringify(selector)}).focus()`)
    await this.send('Input.insertText', { text })
    const got = await this.eval(`document.querySelector(${JSON.stringify(selector)}).value`)
    if (got !== text) throw new Error(`输入未写入：期望 ${text}，实际 ${got}`)
  }

  async click(selector) {
    await this.eval(`document.querySelector(${JSON.stringify(selector)}).click()`)
  }

  /** 元素是否存在 */
  exists(selector) {
    return this.eval(`!!document.querySelector(${JSON.stringify(selector)})`)
  }

  /**
   * 给 `<input type="file">` 塞一个真实文件（上传类页面专用）。
   *
   * 为什么不能 `input.files = [file]`：`files` 是只读的 `FileList`，浏览器
   * 从安全角度不允许 JS 构造它（能构造就等于能让网页悄悄读用户磁盘）。
   * `DOM.setFileInputFiles` 是 CDP 里唯一能绕过这个限制的入口，
   * 而且它会**真的派发 `change` 事件** —— `el-upload` 的 `on-change`
   * 正是靠这个事件触发的，不派发的话文件塞进去了，界面上一片空白。
   *
   * 传 `objectId` 而不是 selector：DOM 域要的是**节点句柄**，
   * selector 是 Runtime 域的概念。
   */
  async setFileInput(selector, absPath) {
    if (!fs.existsSync(absPath)) throw new Error(`待上传文件不存在：${absPath}`)
    const r = await this.send('Runtime.evaluate', {
      expression: `document.querySelector(${JSON.stringify(selector)})`,
    })
    if (!r.result?.objectId) throw new Error(`找不到文件输入框：${selector}`)
    await this.send('DOM.setFileInputFiles', { files: [absPath], objectId: r.result.objectId })
  }

  /**
   * 允许并接管下载（`Page.setDownloadBehavior`）。
   *
   * 为什么不用 `Browser.setDownloadBehavior`：那是 **browser target** 的域，
   * 挂在 page 的 websocket 上调会报 "not found"。`Page.setDownloadBehavior`
   * 虽然在协议里标了 deprecated，但 page 级会话上一直可用，也用不着切 target。
   *
   * @returns {string} 下载目录的绝对路径，调用方负责等文件落盘
   */
  async allowDownloads(dir) {
    fs.mkdirSync(dir, { recursive: true })
    await this.send('Page.setDownloadBehavior', { behavior: 'allow', downloadPath: dir })
    return dir
  }

  async screenshot(outPath) {
    fs.mkdirSync(path.dirname(outPath), { recursive: true })
    const shot = await this.send('Page.captureScreenshot', { format: 'png' })
    fs.writeFileSync(outPath, Buffer.from(shot.data, 'base64'))
    return outPath
  }

  async close() {
    try {
      this.ws.close()
    } catch {
      /* 已经断了 */
    }
    this.chrome.kill()
    await sleep(800)
    fs.rmSync(this.userDataDir, { recursive: true, force: true })
  }
}

/**
 * 启动一个无头浏览器并连上 CDP。
 * @param {object} [opts]
 * @param {number} [opts.port]    调试端口，默认 9333（冷门端口，避开 9222）
 * @param {string} [opts.url]     初始页面
 */
async function launch(opts = {}) {
  const port = Number(opts.port || process.env.KB_CDP_PORT || 9333)
  const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'kb-cdp-'))

  const chrome = spawn(
    findBrowser(),
    [
      '--headless=new',
      `--remote-debugging-port=${port}`,
      // 必须独立 profile，否则会连到用户正在用的那个浏览器实例
      `--user-data-dir=${userDataDir}`,
      '--no-first-run',
      '--no-default-browser-check',
      '--disable-gpu',
      // 本机把 HTTP_PROXY 注入成 127.0.0.1:10774；不加这个参数浏览器连不上 localhost
      '--no-proxy-server',
      '--window-size=1440,1000',
      opts.url || 'about:blank',
    ],
    { stdio: 'ignore' },
  )

  // 轮询 /json/list 等它就绪 —— 别用固定 sleep，冷启动时长不稳定
  let target = null
  for (let i = 0; i < 60 && !target; i++) {
    await sleep(500)
    try {
      const list = await (await fetch(`http://127.0.0.1:${port}/json/list`)).json()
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

  const cdp = new Cdp(ws, chrome, userDataDir)
  await cdp.send('Page.enable')
  await cdp.send('Runtime.enable')
  await cdp.send('Network.enable')
  return cdp
}

/** 极简断言器：打印 PASS/FAIL 并在结尾给出总数与退出码。 */
function createChecker() {
  const state = { failures: 0, total: 0 }
  const log = (...a) => console.log(...a)
  return {
    log,
    check(name, ok, extra = '') {
      state.total++
      if (!ok) state.failures++
      log(`${ok ? 'PASS' : 'FAIL'}  ${name}${extra ? '  | ' + extra : ''}`)
    },
    finish() {
      // 把总条数打出来：README 里每个脚本标注的"（N 条）"就是抄这一行，
      // 以前只打 failed，每次都要人工数 PASS 行，容易写错。
      log(`\n${state.failures === 0 ? 'ALL PASS' : 'HAS FAILURES'}`
        + ` (${state.total} 条, failed=${state.failures})`)
      return state.failures === 0 ? 0 : 1
    },
    get failures() {
      return state.failures
    },
    get total() {
      return state.total
    },
  }
}

module.exports = { launch, sleep, findBrowser, createChecker }
