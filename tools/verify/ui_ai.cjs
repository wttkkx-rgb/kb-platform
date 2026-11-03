/**
 * 浏览器真机验证：我的 AI 设置 `/settings/ai`（2026-10-25 的两处交互改动）。
 *
 * 验的是两件"只有真界面才成立"的事：
 *   1. **选「自定义」时 API 根地址必须清空**。用户的原话是"选到自定义的时候，
 *      api 根地址要为空，让用户自己填" —— 之前是"保留上一次的值"，
 *      看起来方便，实际会把 DeepSeek 的地址带进自建网关的保存结果里。
 *   2. **选一个供应商就带出它自己的对话模型清单**，换供应商要换清单；
 *      清单里不能混进 embedding / rerank / 语音这类在聊天里必然 400 的模型。
 *      「测试连接」仍会拿 Key 真打 `/models` 覆盖清单，但这一步不依赖 Key。
 *
 * ★ 这个脚本**不改任何配置**：只切下拉、读地址与选项，不点保存、不点测试连接。
 *   所以它可以在有真实 Key 的环境里反复跑。
 *
 * 跑法：
 *   node tools/verify/ui_ai.cjs
 *   KB_APP=http://127.0.0.1/login node tools/verify/ui_ai.cjs
 */
if (require.main === module) {
  console.error('RETIRED: run node --test tests/platform-model.offline.test.mjs from kb-web instead. No browser or service was accessed.')
  process.exit(2)
}

const path = require('node:path')
const { launch, sleep, createChecker } = require('./lib/cdp')

const START = process.env.KB_APP || 'http://127.0.0.1:5173/login'
const ORIGIN = new URL(START).origin
const USER = process.env.KB_USER || 'admin'
const PASS = process.env.KB_PASS || 'admin123456'
const SHOT_DIR = process.env.KB_SHOT_DIR || path.join(__dirname, '.out')

const { check, log, finish } = createChecker()

async function main() {
  const cdp = await launch()
  try {
    await cdp.navigate(START)
    await cdp.eval('sessionStorage.clear()')
    await cdp.navigate(START)
    await cdp.type('input[autocomplete="username"]', USER)
    await cdp.type('input[autocomplete="current-password"]', PASS)
    await cdp.click('.submit')
    await sleep(2000)

    const where = await cdp.eval('location.pathname')
    check('登录成功并离开 /login', where !== '/login', where)

    await cdp.navigate(ORIGIN + '/settings/ai', 3000)
    const onPage = await cdp.eval(`!!document.querySelector('[data-test="ai-provider"]')`)
    check('打开「我的 AI 设置」页', onPage === true)

    /** 打开某个 el-select 并点中一项；返回 'ok' / 'missing' / 'no-select' */
    async function pick(selectSel, optionText) {
      const opened = await cdp.eval(`(() => {
        const el = document.querySelector(${JSON.stringify(selectSel)})
        if (!el) return 'no-select'
        const w = el.querySelector('.el-select__wrapper') || el
        w.click()
        return 'ok'
      })()`)
      if (opened !== 'ok') return opened

      // 下拉是 teleport 到 body 的；同时可能有多个 popper 留在 DOM 里，
      // 只认 offsetParent 不为 null 的那一份。
      await sleep(500)
      const clicked = await cdp.eval(`(() => {
        const items = [...document.querySelectorAll('.el-select-dropdown__item')]
          .filter((e) => e.offsetParent !== null)
        const it = items.find((e) => (e.innerText || '').trim() === ${JSON.stringify(optionText)})
        if (!it) return 'missing'
        it.click()
        return 'ok'
      })()`)
      await sleep(600)
      return clicked
    }

    const baseUrl = () =>
      cdp.eval(`(() => {
        const el = document.querySelector('[data-test="ai-base-url"]')
        if (!el) return ''
        // Element Plus 的 el-input 会把非 prop 属性透传到内层 <input>，
        // 所以 data-test 可能落在 input 上、也可能落在包一层的根节点上 —— 两种都认。
        const input = el.tagName === 'INPUT' ? el : el.querySelector('input')
        return input ? input.value.trim() : ''
      })()`)

    /** 打开模型下拉，读出可见选项；读完按 Esc 收起 */
    async function modelOptions() {
      const opened = await cdp.eval(`(() => {
        const el = document.querySelector('[data-test="ai-model"]')
        if (!el) return 'no-select'
        const w = el.querySelector('.el-select__wrapper') || el
        w.click()
        return 'ok'
      })()`)
      if (opened !== 'ok') return []
      await sleep(500)
      const items = await cdp.eval(`(() => {
        const list = [...document.querySelectorAll('.el-select-dropdown__item')]
          .filter((e) => e.offsetParent !== null)
        return list.map((e) => (e.innerText || '').trim())
      })()`)
      await cdp.eval(`(() => { document.body.click(); return true })()`)
      await sleep(300)
      return items
    }

    /* ---------- 1. 预设供应商：地址 + 模型清单 ---------- */

    // ★ 先切到第三个供应商再切 DeepSeek：页面的初始供应商是**库里存的那个**
    //   （可能就是 custom），直接点同名选项不会触发 change，检测不到"换供应商"。
    //   先跳到智谱再跳回来，保证后面每一步都是真的 change。
    await pick('[data-test="ai-provider"]', '智谱 GLM')
    check('切到 DeepSeek 成功', (await pick('[data-test="ai-provider"]', 'DeepSeek')) === 'ok')
    const dsUrl = await baseUrl()
    check(
      'DeepSeek 自动填了官方根地址',
      dsUrl === 'https://api.deepseek.com/v1',
      `baseUrl=${dsUrl}`,
    )

    /* ---- 手改地址 → 出现「恢复默认地址」→ 点一下回到预设 ---- */
    await cdp.eval(`(() => {
      const el = document.querySelector('[data-test="ai-base-url"]')
      const i = el && (el.tagName === 'INPUT' ? el : el.querySelector('input'))
      if (!i) return false
      i.value = 'https://edited.example.com/v1'
      i.dispatchEvent(new Event('input', { bubbles: true }))
      return true
    })()`)
    await sleep(400)
    const restoreVisible = await cdp.eval(
      `(() => { const b = document.querySelector('[data-test="ai-base-url-restore"]'); return !!(b && b.offsetParent !== null) })()`,
    )
    check('手改地址后出现「恢复默认地址」', restoreVisible === true)

    await cdp.eval(`(() => {
      const b = document.querySelector('[data-test="ai-base-url-restore"]')
      if (b) b.click()
      return true
    })()`)
    await sleep(400)
    const restoredUrl = await baseUrl()
    check(
      '点「恢复默认地址」回到该供应商预设（不用手动抄）',
      restoredUrl === 'https://api.deepseek.com/v1',
      `baseUrl=${restoredUrl}`,
    )

    const dsModels = await modelOptions()
    check(
      'DeepSeek 的模型清单带出 deepseek-chat / deepseek-reasoner',
      dsModels.includes('deepseek-chat') && dsModels.includes('deepseek-reasoner'),
      dsModels.join(', '),
    )
    check(
      '清单里没有 embedding / 语音这类非对话模型',
      dsModels.every((m) => !/embedding|rerank|whisper|tts|dall-e/i.test(m)),
      dsModels.join(', '),
    )

    /* ---------- 2. 自定义：地址必须清空 ---------- */

    check('切到「自定义 / 自建网关」成功', (await pick('[data-test="ai-provider"]', '自定义 / 自建网关')) === 'ok')
    const customUrl = await baseUrl()
    check('★ 选「自定义」时 API 根地址被清空（留给用户自己填）', customUrl === '', `baseUrl="${customUrl}"`)

    const customModels = await modelOptions()
    check('★ 选「自定义」时模型下拉没有预置项', customModels.length === 0, customModels.join(', '))

    /* ---------- 3. 再换一家：地址与清单都要跟着换 ---------- */

    check('切到「通义千问」成功', (await pick('[data-test="ai-provider"]', '通义千问（DashScope 兼容模式）')) === 'ok')
    const qwenUrl = await baseUrl()
    check(
      '通义千问填的是 DashScope 兼容模式地址',
      qwenUrl === 'https://dashscope.aliyuncs.com/compatible-mode/v1',
      `baseUrl=${qwenUrl}`,
    )

    const qwenModels = await modelOptions()
    check(
      '通义千问的清单换成了 qwen 系列（没有残留 DeepSeek 的项）',
      qwenModels.includes('qwen-max') && !qwenModels.includes('deepseek-chat'),
      qwenModels.join(', '),
    )

    await cdp.screenshot(path.join(SHOT_DIR, 'ui-ai-settings.png'))
    log('\n截图: ' + path.join(SHOT_DIR, 'ui-ai-settings.png'))
  } finally {
    await cdp.close()
  }
}

main()
  .then(() => process.exit(finish()))
  .catch((e) => {
    log('\n脚本异常: ' + (e && e.stack ? e.stack : e))
    process.exit(2)
  })
