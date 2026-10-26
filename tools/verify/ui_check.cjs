/**
 * 浏览器真机验证：**已经上线的接口，页面不再显示「尚未实现」占位**。
 *
 * 历史（这个脚本已经换过两次观察对象，别删）：
 *   2026-10-11 的真实 bug —— 后端把 4xx 兜底成 500，前端把 axios 英文原话
 *   （`Request failed with status code 500`）直接怼给用户。
 *   2026-10-13 `/api/kb` 上线，观察对象从「知识库」页换到「智能问答」页
 *   （`/chat` + `POST /api/ai/chat`），当时 chat 模块与 kb-ai 都还没建。
 *   2026-10-26 AI 问答（SSE）也上线了，脚本"如期"第二次变红；这次不换页面，
 *   而是把断言反过来：**该占位必须消失，接口必须不再是 404**。
 *
 * 所以现在它守的是回归：谁把 `ChatView` 的「尚未实现」块加回来，或者把
 * `/api/ai/chat` 的路由弄丢，这里会红。
 *
 * 为什么用空 question 探网络层：空问题会在参数校验处返回 400 + 10001，
 * 既证明路由存在，又不会新建会话、不往库里写消息（用真问题会造数据）。
 *
 * 跑法：
 *   node tools/verify/ui_check.cjs
 *   KB_APP=http://localhost:5173 node tools/verify/ui_check.cjs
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

    const probe = await cdp.eval(`(() => {
      const body = document.body.innerText
      return {
        hasNotImplemented: !!document.querySelector('.not-implemented'),
        hasErrorAlert: !!document.querySelector('.el-alert--error'),
        saysNotImplemented: body.includes('尚未实现'),
        mentionsRawAxios: body.includes('Request failed with status code'),
        mentionsBusy: body.includes('系统繁忙'),
        alertText: (document.querySelector('.el-alert--error')?.innerText || '')
                     .replace(/\\s+/g,' ').slice(0,120),
      }
    })()`)
    log('\n页面探针: ' + JSON.stringify(probe, null, 2))

    check('不再显示「接口尚未实现」块', probe.hasNotImplemented === false)
    check('文案里不再出现「尚未实现」', probe.saysNotImplemented === false)
    check('没有红色错误条', probe.hasErrorAlert === false, probe.alertText)
    check('不再出现 axios 英文原话', probe.mentionsRawAxios === false,
      probe.mentionsRawAxios ? '实际红字：' + probe.alertText : '')
    check('不再出现「系统繁忙」', probe.mentionsBusy === false, probe.alertText)

    // 网络层证据：空 question -> 参数校验 400 + 10001；绝不能还是 404 + 10004。
    // 这样既证明路由在，又不会新建会话/写消息。
    const resp = await cdp.eval(`fetch(${JSON.stringify(ENDPOINT)}, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json',
        Authorization: 'Bearer ' + (sessionStorage.getItem('kb_token') || ''),
      },
      body: JSON.stringify({ question: '' }),
    }).then(async (r) => ({
      status: r.status,
      contentType: r.headers.get('content-type') || '',
      text: await r.text(),
    }))`)

    let bodyCode = null
    try {
      bodyCode = JSON.parse(resp.text).code
    } catch {
      /* 不是统一返回体就算了，下面按 status 判 */
    }
    log(`\n直接打 ${ENDPOINT}: HTTP ${resp.status} code=${bodyCode} type=${resp.contentType}`)

    check(`${ENDPOINT} 返回 400（不是 404）`, resp.status === 400, String(resp.status))
    check('业务码是 10001（参数错误，不是 10004 资源不存在）',
      bodyCode === 10001, String(bodyCode))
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