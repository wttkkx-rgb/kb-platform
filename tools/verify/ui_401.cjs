/**
 * 浏览器真机验证：登录态失效时**当场**把人送回登录页。
 *
 * 起因（2026-10-11）：原先 401 只清掉 sessionStorage 里的 token，界面不会有任何反应。
 * 用户停在一个页面上不动、期间 token 过期（或被管理员踢下线、被禁用），
 * 他会继续对着一个「看起来还在线、但所有请求都失败」的页面干等，
 * 直到下一次点菜单跳路由才被踢出去。修复见 `src/api/unauthorized.js`。
 *
 * 覆盖四条：
 *   1. 密码错 → **必须停在登录页**（登录接口的 401 是"密码错"，不是"登录态失效"，
 *      广播出去会让人没机会看清错误提示）
 *   2. 已经在登录页时广播该事件 → 什么都不做（不重定向、不死循环）
 *   3. 正常登录 → 进首页
 *   4. ★ 进 /kb 后把 token 改坏，**不做任何跳转**，只点一次「查询」
 *      → 必须立刻落到 /login?redirect=/kb，且本地 token 被清空
 *
 * 第 4 条是这个脚本存在的理由：它是唯一能抓住「停在页面上不动」这个场景的用例。
 *
 * 跑法：node tools/verify/ui_401.cjs
 */
const path = require('node:path')
const { launch, sleep, createChecker } = require('./lib/cdp')

const START = process.env.KB_APP || 'http://localhost/login'
const ORIGIN = new URL(START).origin
const USER = process.env.KB_USER || 'admin'
const PASS = process.env.KB_PASS || 'admin123456'
const TAG = process.env.KB_TAG || '401'
const SHOT_DIR = process.env.KB_SHOT_DIR || path.join(__dirname, '.out')

const { check, log, finish } = createChecker()

/** 点「查询」按钮 —— 它会走 axios 调 /api/kb，是我们需要的"现场触发一次请求"。 */
const CLICK_SEARCH = `(() => {
  const btn = [...document.querySelectorAll('button')]
    .find((b) => (b.innerText || '').trim() === '查询')
  if (!btn) throw new Error('找不到「查询」按钮，页面结构可能变了')
  btn.click()
  return true
})()`

async function main() {
  const cdp = await launch()
  try {
    await cdp.navigate(START)
    await cdp.eval('sessionStorage.clear()')
    await cdp.navigate(START)

    // ---- 1. 密码错：必须停在登录页 ----
    await cdp.type('input[autocomplete="username"]', USER)
    await cdp.type('input[autocomplete="current-password"]', 'this-is-wrong-password')
    await cdp.click('.submit')
    await sleep(2500)

    const afterBadPass = await cdp.eval('location.pathname')
    check('密码错时仍停在 /login（没有被重定向走）', afterBadPass === '/login', afterBadPass)

    const failText = await cdp.eval(
      `(document.querySelector('.fail')?.innerText || '').replace(/\\s+/g,' ').trim()`)
    check('登录页显示出失败原因', failText.length > 0, failText)
    check('失败原因是中文，不是 axios 英文原话',
      failText.length > 0 && !failText.includes('Request failed with status code'), failText)

    // ---- 2. 已经在登录页时广播事件：应当是空操作 ----
    await cdp.eval(`window.dispatchEvent(new CustomEvent('kb:unauthorized'))`)
    await sleep(800)
    const afterNoop = await cdp.eval('location.pathname')
    check('在登录页广播 401 事件 → 仍是 /login（空操作）', afterNoop === '/login', afterNoop)

    // ---- 3. 正常登录 ----
    await cdp.eval(`document.querySelector('input[autocomplete="current-password"]').select?.()`)
    await cdp.navigate(START) // 重新加载，清掉上一次的输入与错误提示
    await cdp.type('input[autocomplete="username"]', USER)
    await cdp.type('input[autocomplete="current-password"]', PASS)
    await cdp.click('.submit')
    await sleep(2500)
    check('正常登录后跳离 /login',
      (await cdp.eval('location.pathname')) !== '/login', await cdp.eval('location.pathname'))

    // ---- 4. ★ 核心场景：停在页面上不动，token 失效 ----
    await cdp.navigate(ORIGIN + '/kb', 3500)
    check('已进入 /kb', (await cdp.eval('location.pathname')) === '/kb')

    // 把 token 改坏。**注意这里不做任何路由跳转** —— 这正是要复现的场景。
    // 拦截器是从 sessionStorage 读 token 的（见 http.js 的 getToken），
    // 所以改这里足以让下一个请求变成 401。
    await cdp.eval(`sessionStorage.setItem('kb_token', 'broken-token-for-test')`)
    cdp.apiResponses.length = 0

    await cdp.eval(CLICK_SEARCH)
    await sleep(2500)

    const path401 = await cdp.eval('location.pathname')
    const search401 = await cdp.eval('location.search')
    const tokenLeft = await cdp.eval(`sessionStorage.getItem('kb_token')`)

    log('\n触发请求后的 /api 响应: ' + JSON.stringify(cdp.apiResponses, null, 2))

    check('点一次「查询」后立刻被送回 /login', path401 === '/login', path401)
    check('保留了来源，登录后能回到原页面', search401.includes('redirect'), search401)
    check('本地 token 已被清空', !tokenLeft, String(tokenLeft))

    const got401 = cdp.apiResponses.some((r) => r.status === 401)
    check('确实发生了 401（不是网络错误之类）', got401 === true,
      JSON.stringify(cdp.apiResponses.map((r) => r.status)))

    log('\n截图: ' + (await cdp.screenshot(path.join(SHOT_DIR, `ui-${TAG}.png`))))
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
