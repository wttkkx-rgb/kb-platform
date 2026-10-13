/**
 * 浏览器真机验证：未实现的接口在页面上被正确显示为「尚未实现」。
 *
 * 场景（**里程碑相关，接口长起来之后要同步改**）：
 *   登录 → 打开一个"依赖未实现接口"的页面 → 断言提示是对的，
 *   而不是 axios 的英文原话（`Request failed with status code 500`）或「系统繁忙」。
 *
 * 这个场景是从一个真实 bug 来的（2026-10-11）：后端把 Spring 自带状态码的 4xx
 * 兜底成了 500，前端又把 axios 的英文原话直接显示出来，用户看到一条
 * 「Request failed with status code 500」，完全定位不到原因。
 *
 * ★ 2026-10-13 换过观察对象：原来打的是「知识库」页（`/kb` + `GET /api/kb`），
 * 但 #23 已经把 `/api/kb` 实现了，那一页现在是真数据 —— 脚本于是"如期"变红
 * （3 条断言挂掉），而且**这正是它该有的表现**：里程碑推进了，观察对象就得跟着走。
 * 现在指向「智能问答」页（`/chat` + `POST /api/ai/chat`），那是目前唯一
 * 仍然"页面写好了、后端一行没有"的地方（`modules/chat`、`kb-ai` 都还没建）。
 * 等哪天 AI 问答也上线了，**这个脚本还会再红一次** —— 到时候继续换，别把它删了。
 *
 * 跑法：
 *   node tools/verify/ui_check.cjs
 *   KB_APP=http://localhost:5173 node tools/verify/ui_check.cjs
 *   KB_ROUTE=/chat KB_ENDPOINT=/api/ai/chat node tools/verify/ui_check.cjs
 *
 * 环境变量见 tools/verify/README.md。
 */
const path = require('node:path')
const { launch, sleep, createChecker } = require('./lib/cdp')

const START = process.env.KB_APP || 'http://localhost/login'
const ORIGIN = new URL(START).origin
const ROUTE = process.env.KB_ROUTE || '/chat'
const ENDPOINT = process.env.KB_ENDPOINT || '/api/ai/chat'
const USER = process.env.KB_USER || 'admin'
const PASS = process.env.KB_PASS || 'admin123456'
const TAG = process.env.KB_TAG || 'check'
const SHOT_DIR = process.env.KB_SHOT_DIR || path.join(__dirname, '.out')

const { check, log, finish } = createChecker()

async function main() {
  const cdp = await launch()
  try {
    // sessionStorage 按 origin 隔离，先落到目标源再清
    await cdp.navigate(START)
    await cdp.eval('sessionStorage.clear()')
    await cdp.navigate(START)
    log(`\n起始路由: ${await cdp.eval('location.pathname')}`)

    // ---- 登录 ----
    await cdp.type('input[autocomplete="username"]', USER)
    await cdp.type('input[autocomplete="current-password"]', PASS)
    await cdp.click('.submit')
    await sleep(2500)

    const afterLogin = await cdp.eval('location.pathname')
    check('登录成功并跳离 /login', afterLogin !== '/login', afterLogin)
    check('token 已落到 sessionStorage.kb_token',
      (await cdp.eval(`!!sessionStorage.getItem('kb_token')`)) === true)

    // ---- 打开目标页（硬刷，模拟用户真实操作）----
    cdp.apiResponses.length = 0
    await cdp.navigate(ORIGIN + ROUTE, 3500)

    const p = await cdp.eval('location.pathname')
    check(`停在 ${ROUTE} 而不是被踢回 /login`, p === ROUTE, p)

    // ================= ★ 断言集中在下面这一块 =================
    const probe = await cdp.eval(`(() => {
      const body = document.body.innerText
      return {
        hasNotImplemented: !!document.querySelector('.not-implemented'),
        hasErrorAlert: !!document.querySelector('.el-alert--error'),
        saysNotImplemented: body.includes('尚未实现'),
        namesEndpoint: body.includes(${JSON.stringify(ENDPOINT)}),
        mentionsRawAxios: body.includes('Request failed with status code'),
        mentionsBusy: body.includes('系统繁忙'),
        alertText: (document.querySelector('.el-alert--error')?.innerText || '')
                     .replace(/\\s+/g,' ').slice(0,120),
      }
    })()`)
    log('\n页面探针: ' + JSON.stringify(probe, null, 2))

    check('显示了「接口尚未实现」块', probe.hasNotImplemented === true)
    check('文案里说「尚未实现」', probe.saysNotImplemented === true)
    check(`文案里点名了是哪个接口（${ENDPOINT}）`, probe.namesEndpoint === true)
    check('没有红色错误条', probe.hasErrorAlert === false, probe.alertText)
    check('不再出现 axios 英文原话', probe.mentionsRawAxios === false,
      probe.mentionsRawAxios ? '实际红字：' + probe.alertText : '')
    check('不再出现「系统繁忙」', probe.mentionsBusy === false, probe.alertText)

    // 网络层证据：页面文案说得再对，也要有证据说明"这个接口现在真的是 404"。
    //
    // 用页面自己那条路径打一发（同一个 token、同一个入口），而不是另起一个请求 ——
    // 否则测的就不是"这一页依赖的接口"了。
    const resp = await cdp.eval(`fetch(${JSON.stringify(ENDPOINT)}, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: 'Bearer ' + (sessionStorage.getItem('kb_token') || ''),
      },
      body: JSON.stringify({ question: 'probe', topK: 1 }),
    }).then(async (r) => ({ status: r.status, text: await r.text() }))`)

    let bodyCode = null
    try {
      bodyCode = JSON.parse(resp.text).code
    } catch {
      /* 不是统一返回体就算了，下面按 status 判 */
    }
    log(`\n直接打 ${ENDPOINT}: HTTP ${resp.status} code=${bodyCode}`)

    check(`${ENDPOINT} 返回 404（不是 500）`, resp.status === 404, String(resp.status))
    check('业务码是 10004（资源不存在）', bodyCode === 10004, String(bodyCode))
    // ================= ★ 断言集中块结束 =================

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
