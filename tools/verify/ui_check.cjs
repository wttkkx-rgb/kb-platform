/**
 * 浏览器真机验证：未实现的接口在页面上被正确显示为「尚未实现」。
 *
 * 场景（**里程碑相关，接口长起来之后要同步改**）：
 *   登录 → 打开「知识库」页 → 断言未实现接口的提示是对的，
 *   而不是 axios 的英文原话（`Request failed with status code 500`）或「系统繁忙」。
 *
 * 这个场景是从一个真实 bug 来的（2026-10-11）：后端把 Spring 自带状态码的 4xx
 * 兜底成了 500，前端又把 axios 的英文原话直接显示出来，用户看到一条
 * 「Request failed with status code 500」，完全定位不到原因。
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
const ROUTE = process.env.KB_ROUTE || '/kb'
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
        mentionsRawAxios: body.includes('Request failed with status code'),
        mentionsBusy: body.includes('系统繁忙'),
        alertText: (document.querySelector('.el-alert--error')?.innerText || '')
                     .replace(/\\s+/g,' ').slice(0,120),
      }
    })()`)
    log('\n页面探针: ' + JSON.stringify(probe, null, 2))

    check('显示了「接口尚未实现」块', probe.hasNotImplemented === true)
    check('文案里说「尚未实现」', probe.saysNotImplemented === true)
    check('没有红色错误条', probe.hasErrorAlert === false, probe.alertText)
    check('不再出现 axios 英文原话', probe.mentionsRawAxios === false,
      probe.mentionsRawAxios ? '实际红字：' + probe.alertText : '')
    check('不再出现「系统繁忙」', probe.mentionsBusy === false, probe.alertText)

    // 网络层证据：页面文案说得再对，也要有证据说明它是因为拿到了什么才那么显示的
    log('\n本页 /api 响应: ' + JSON.stringify(cdp.apiResponses, null, 2))
    const kbResp = cdp.apiResponses.find((r) => r.url.includes('/api/kb'))
    check('GET /api/kb 返回 404（不是 500）',
      kbResp?.status === 404, kbResp ? String(kbResp.status) : '没抓到请求')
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
