/** 现代界面截图与布局验收。所有数据由 modern-ui-fixture 隔离提供。 */
const path = require('node:path')
const { launch, sleep, createChecker } = require('./lib/cdp')
const { installFixture } = require('./lib/modern-ui-fixture.cjs')
const base = process.env.KB_APP || 'http://127.0.0.1:5174'
const out = process.env.KB_SHOT_DIR || path.resolve(__dirname, '../../kb-web/.impeccable/review')
const { check, finish } = createChecker()

async function main() {
  const cdp = await launch({ port: Number(process.env.KB_CDP_PORT || 9343) })
  try {
    const fixture = await installFixture(cdp, new URL(base).origin)
    fixture.cleanAnswers = true
    for (const [width, height, label] of [[1440, 1000, 'desktop'], [1366, 900, 'laptop'], [390, 844, 'mobile']]) {
      await cdp.send('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: 1, mobile: false })
      for (const [route, name] of [['/chat', 'chat'], ['/', 'home'], ['/docs', 'docs'], ['/settings/ai', 'settings']]) {
        await cdp.navigate(base + route, 600)
        await cdp.eval(`document.querySelectorAll('*').forEach(e => { e.style.animationDuration = '0s'; e.style.transitionDuration = '0s' })`)
        const metrics = await cdp.eval(`(() => {
          const body = document.documentElement
          const main = document.querySelector('.layout-main')
          const text = document.body.innerText
          const input = document.querySelector('[data-test="chat-input"]')
          const rect = input?.getBoundingClientRect()
          return { bodyWidth: body.scrollWidth, viewport: innerWidth, mainWidth: main?.clientWidth, mainScrollWidth: main?.scrollWidth, title: document.title, text: text.length, inputBottom: rect?.bottom, inputTop: rect?.top, height: innerHeight, background: getComputedStyle(document.documentElement).getPropertyValue('--paper').trim(), font: getComputedStyle(document.querySelector('h1,h2') || document.body).fontFamily }
        })()`)
        check(`${name} ${label} 页面有内容`, metrics.text > 60)
        check(`${name} ${label} 页面无横向溢出`, metrics.bodyWidth <= metrics.viewport + 1 && (!metrics.mainWidth || metrics.mainScrollWidth <= metrics.mainWidth + 1), JSON.stringify(metrics))
        check(`${name} ${label} 使用现代浅灰背景`, metrics.background === '#f5f7fa')
        if (name === 'chat') check(`chat ${label} 输入区始终在视口内`, metrics.inputTop >= 0 && metrics.inputBottom <= metrics.height + 1, `bottom=${metrics.inputBottom}, height=${metrics.height}`)
        await cdp.screenshot(path.join(out, `${name}-${label}.png`))
        if (name === 'chat' && label !== 'laptop') {
          await cdp.click('[data-test="chat-citation"]')
          for (let i = 0; i < 50; i++) {
            if (await cdp.eval(`document.querySelector('.el-dialog')?.textContent.includes('累计工作已满一年')`)) break
            await sleep(50)
          }
          const dialog = await cdp.eval(`(() => { const d = document.querySelector('.el-dialog'); const r = d.getBoundingClientRect(); return {left:r.left, right:r.right, top:r.top, bottom:r.bottom, width:innerWidth, height:innerHeight, scroll:d.scrollWidth, client:d.clientWidth} })()`)
          check(`preview ${label} 对话框在视口内且可读`, dialog.left >= 0 && dialog.right <= dialog.width + 1 && dialog.top >= 0 && dialog.bottom <= dialog.height + 1 && dialog.scroll <= dialog.client + 1, JSON.stringify(dialog))
          await cdp.screenshot(path.join(out, `preview-${label}.png`))
          await cdp.click('.el-dialog__headerbtn')
          await sleep(100)
        }
        if (name === 'chat' && label === 'mobile') {
          await cdp.click('.nav-toggle')
          await sleep(80)
          check('移动导航可以展开', await cdp.eval(`document.querySelector('.rail').getBoundingClientRect().left >= 0`))
          await cdp.screenshot(path.join(out, 'navigation-mobile.png'))
          await cdp.click('.rail-scrim')
        }
      }
    }
    // 登录页使用无登录态的新文档，仍保留 API 拦截。
    await cdp.send('Page.addScriptToEvaluateOnNewDocument', { source: `sessionStorage.removeItem('kb_token')` })
    for (const [width, height, label] of [[1440, 1000, 'desktop'], [390, 844, 'mobile']]) {
      await cdp.send('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: 1, mobile: false })
      await cdp.navigate(base + '/login', 500)
      check(`login ${label} 登录表单存在`, await cdp.exists('input[autocomplete="username"]'))
      check(`login ${label} 页面无横向溢出`, await cdp.eval('document.documentElement.scrollWidth <= innerWidth + 1'))
      await cdp.screenshot(path.join(out, `login-${label}.png`))
    }
    check('布局检查无未捕获异常', fixture.errors.length === 0, fixture.errors.join('; '))
    check('布局检查未调用未声明API', fixture.unexpected.length === 0, fixture.unexpected.join('; '))
    process.exitCode = finish()
    console.log('截图目录:', out)
  } finally { await cdp.close() }
}
main().catch(e => { console.error(e); process.exitCode = 1 })
