/**
 * 浏览器真机验证：知识库页 /kb（文档 §3.3）。
 *
 * 为什么要有这个脚本 —— 这一页的核心风险不是"接口能不能调通"（`kb_crud.py` 已经覆盖了），
 * 而是几件**只有在真浏览器里才成立**的事：
 *
 *   1. **两段式删除的顺序**。后端 `DELETE /api/kb/{id}` 的语义是：
 *      `force=false` 且库内还有文档 → 返回业务码 `20002`（**HTTP 200**，什么都不删），
 *      这时前端才该弹"要不要级联"的确认框。而 `20002` 走的是 http.js 的
 *      「HTTP 200 + 业务码非 0」分支 —— 那里默认会弹一条**红色错误 toast**。
 *      所以第一段调用必须带 `silent: true`，否则用户先看到一条"禁止删除"的红字，
 *      紧接着才是询问框。**这条只能靠"数一数屏幕上同时有几个错误提示"来验**，
 *      接口层测不出来。
 *   2. **权限按钮按 `myPermLevel` 显示**（口径 2026-10-14 改过一次，见 KbListView.vue 文件头）。
 *      改之前列表接口不下发"我对这个库是什么权限"，前端只能让没权限的人也看到按钮、
 *      靠后端 403 兜住；现在有了这个字段，就该验**按钮真的不显示了**。
 *      但"按钮藏起来了"**不等于**"越权被拒了"—— 隐藏只是界面提示，
 *      所以这一段同时用页面内的 fetch 直打接口，断言后端照样 403（这条不能删）。
 *      另外还要验：点下去时**恰好弹一条**提示（页面自己再弹一次就会变成两条）。
 *   3. **编辑弹窗的切片参数不是拿列表行糊的**。列表项 `KbVO` 里没有
 *      `chunkSize`/`chunkOverlap`（后端故意的），弹窗必须自己再调一次 `GET /api/kb/{id}`。
 *      "打开编辑框时切片长度是库里的真实值"就是在验这件事。
 *   4. **前端那条跨字段校验真的拦得住**（重叠长度 ≥ 切片长度）。后端 Service 里也有，
 *      但后端报错点离原因很远（会表现为 Python 侧切不出有效切片），所以前端得先拦一次。
 *
 * ★ 这个脚本**会真的建库、真的删库**。两重自我保护：
 *   - 开跑前按名字查一遍，任何一个测试库已存在就直接退出（不猜、不覆盖）。
 *   - KB1 创建没确认成功时，**后面所有"点表格行按钮"的动作全部跳过** ——
 *     否则点空会落到别的行上（`ui_users.cjs` 第一版就这么改过真实用户 lisi 的数据）。
 *   - 收尾时**无论中间怎么挂的**，都按名字前缀把测试库强制删掉。
 *
 * ★ 「库里有文档」这个前置条件没有接口能造（文档模块还没实现），所以直接用
 *   `kb_doc` 插一行夹具。mysql 客户端拿不到时，相关断言打 `SKIP`（**不伪装成 PASS**）。
 *
 * 跑法（需要后端 8081 与 Vite 5173 都在跑，且库是干净的）：
 *   node tools/verify/ui_kb.cjs
 *   KB_APP=http://localhost/login node tools/verify/ui_kb.cjs        # 走 nginx
 */
const fs = require('node:fs')
const path = require('node:path')
const { spawnSync } = require('node:child_process')
const { launch, sleep, createChecker } = require('./lib/cdp')

const START = process.env.KB_APP || 'http://127.0.0.1:5173/login'
const ORIGIN = new URL(START).origin
const ADMIN_USER = process.env.KB_ADMIN_USER || 'admin'
const ADMIN_PASS = process.env.KB_ADMIN_PASS || 'admin123456'
const NORMAL_USER = process.env.KB_USER || 'zhangsan'
const NORMAL_PASS = process.env.KB_PASS || 'admin123456'

const KB_PREFIX = '界面验证库'
const KB_NAME = process.env.KB_NEW_KB || KB_PREFIX + '甲'
const KB_CODE = process.env.KB_NEW_CODE || 'kbui-alpha'
const KB_NAME2 = process.env.KB_NEW_KB2 || KB_PREFIX + '乙'

const MYSQL = process.env.KB_MYSQL || 'D:/MySQL/Server/bin/mysql.exe'
const DB = process.env.KB_DB || 'kb_platform'
const DB_USER = process.env.KB_DB_USER || 'root'
const DB_PASS = process.env.KB_DB_PASS || '1234'

const SHOT_DIR = process.env.KB_SHOT_DIR || path.join(__dirname, '.out')
const DOC_FIXTURE_ID = 9997001

const { check, log, finish } = createChecker()
const q = (s) => JSON.stringify(s)

/* ---------------- 直连库（只在需要时碰，拿不到就 SKIP） ---------------- */

function sqlReady() {
  return fs.existsSync(MYSQL)
}
function sql(statement) {
  const r = spawnSync(
    MYSQL,
    ['-u' + DB_USER, '-p' + DB_PASS, '--default-character-set=utf8mb4', '-N', '-B', DB, '-e', statement],
    { encoding: 'utf8' },
  )
  if (r.status !== 0) {
    const err = (r.stderr || '').split('\n').filter((l) => l && !l.includes('Using a password'))[0]
    log('   [mysql] ' + (err || '执行失败').trim().slice(0, 200))
    return null
  }
  return (r.stdout || '').trim()
}

/* ---------------- 小工具（与 ui_users.cjs 同源，故意各自留一份，保证单文件可跑） ---------------- */

const visibleExpr = (sel) =>
  `(() => { const e = document.querySelector(${q(sel)}); return !!e && e.offsetParent !== null })()`

async function waitFor(cdp, expr, timeoutMs = 8000, label = '') {
  const t0 = Date.now()
  while (Date.now() - t0 < timeoutMs) {
    if (await cdp.eval(expr)) return true
    await sleep(200)
  }
  if (label) log(`（等待超时：${label}）`)
  return false
}

function centerExpr(selector) {
  return `(() => {
    const el = document.querySelector(${q(selector)})
    if (!el) return null
    const r = el.getBoundingClientRect()
    if (r.width === 0 && r.height === 0) return null
    if (el.offsetParent === null) return null
    return { x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) }
  })()`
}

async function clickAt(cdp, box) {
  // 先 mouseMoved 再按下：Element Plus 的弹层/树节点挂着 hover 状态，少了这步有时点不中
  await cdp.send('Input.dispatchMouseEvent', { type: 'mouseMoved', x: box.x, y: box.y, buttons: 0 })
  await sleep(80)
  await cdp.send('Input.dispatchMouseEvent', {
    type: 'mousePressed', x: box.x, y: box.y, button: 'left', clickCount: 1, buttons: 1,
  })
  await cdp.send('Input.dispatchMouseEvent', {
    type: 'mouseReleased', x: box.x, y: box.y, button: 'left', clickCount: 1, buttons: 0,
  })
}

async function mouseClick(cdp, selector, label = selector) {
  const box = await cdp.eval(centerExpr(selector))
  if (!box) throw new Error(`找不到可点的元素：${label}`)
  await clickAt(cdp, box)
  return box
}

/**
 * 覆盖式输入。`Input.insertText` 是"接着往后打"，所以先 select() 再打。
 * 末尾补一次 change + blur —— `el-input-number` 只在 change/blur 时把内部值
 * 提交给 v-model，光打字符不 blur，表单里拿到的还是旧值。
 */
async function retype(cdp, selector, text) {
  await cdp.eval(`(() => {
    const el = document.querySelector(${q(selector)})
    el.focus()
    el.select && el.select()
    return true
  })()`)
  await cdp.send('Input.insertText', { text })
  await cdp.eval(`(() => {
    const el = document.querySelector(${q(selector)})
    el.dispatchEvent(new Event('change', { bubbles: true }))
    el.blur()
    return true
  })()`)
  await sleep(200)
  const got = await cdp.eval(`document.querySelector(${q(selector)}).value`)
  if (got !== text) throw new Error(`改写输入未生效：期望 ${text}，实际 ${got}`)
}

const dialogByTitle = (title) =>
  `[...document.querySelectorAll('.el-dialog')].find((d) => {
     const t = (d.querySelector('.el-dialog__title') || {}).innerText || ''
     return t.trim() === ${q(title)} && d.offsetParent !== null
   })`

/** 标题是「授权 · <库名>」这种拼接串，得按前缀找 */
const dialogByTitlePrefix = (prefix) =>
  `[...document.querySelectorAll('.el-dialog')].find((d) => {
     const t = (d.querySelector('.el-dialog__title') || {}).innerText || ''
     return t.trim().startsWith(${q(prefix)}) && d.offsetParent !== null
   })`

function treeNodeCenterExpr(text) {
  return `(() => {
    const nodes = [...document.querySelectorAll('.el-tree-node__content')]
      .filter((e) => e.offsetParent !== null)
    const hit = nodes.find((e) => ((e.innerText) || '').trim().startsWith(${q(text)}))
    if (!hit) return null
    const r = hit.getBoundingClientRect()
    if (r.width === 0 && r.height === 0) return null
    return { x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) }
  })()`
}

/**
 * 点开下拉并在树里选中一个节点。
 * ⚠️ 弹层有 zoom 动画，节点"动画未结束时" offsetParent 就已经不是 null —— 那时量到的
 * rect 是错位的，按它点会落到弹层外面。所以必须「等出现 → 等动画 → **重新**量一次」。
 */
async function clickTreeOption(cdp, wrapperSelector, nodeText) {
  await mouseClick(cdp, wrapperSelector, wrapperSelector)
  const appeared = await waitFor(cdp, `!!${treeNodeCenterExpr(nodeText)}`, 5000, `树节点 ${nodeText}`)
  if (!appeared) return { ok: false, reason: '节点没出现' }

  await sleep(700) // 等 zoom 动画走完，坐标才准
  const box = await cdp.eval(treeNodeCenterExpr(nodeText))
  if (!box) return { ok: false, reason: '动画结束后节点又量不到坐标' }

  const hitText = await cdp.eval(`(() => {
    const el = document.elementFromPoint(${box.x}, ${box.y})
    return el ? ((el.innerText) || '').trim().slice(0, 30) : null
  })()`)

  await clickAt(cdp, box)
  await sleep(600)
  return { ok: true, hitText, box }
}

/** 表格里包含某段文字的那一行 */
const rowExpr = (text) =>
  `[...document.querySelectorAll('.el-table__row')].find((r) => ((r.innerText) || '').includes(${q(text)}))`

const rowTextExpr = (text) =>
  `(() => { const r = ${rowExpr(text)}; return r ? (r.innerText || '').replace(/\\s+/g, ' ').trim() : null })()`

/**
 * 按**表头文字**取某一列的值。
 * 别用行文本 `includes('1')` 去断言"文档数是 1" —— 那一行里还有雪花 ID 和时间戳，
 * 断言必然为真，等于没测（这类"空转断言"只能靠反向回退才能发现）。
 */
function cellExpr(rowText, header) {
  return `(() => {
    const r = ${rowExpr(rowText)}
    if (!r) return null
    const table = r.closest('.el-table')
    if (!table) return null
    const hs = [...table.querySelectorAll('.el-table__header th')]
      .map((th) => ((th.innerText) || '').trim())
    const i = hs.findIndex((t) => t === ${q(header)})
    if (i < 0) return null
    const tds = r.querySelectorAll('td')
    return tds[i] ? ((tds[i].innerText) || '').trim() : null
  })()`
}

/** 点某一行里的按钮；找不到或按钮 disabled 就返回 false（不点空） */
async function clickRowBtn(cdp, rowText, btnClass) {
  const managementAction = ['.btn-kb-auth', '.btn-kb-edit', '.btn-kb-delete'].includes(btnClass)
  let menuFor = null
  if (managementAction) {
    const more = await cdp.eval(`(() => {
      const r = ${rowExpr(rowText)}
      const b = r?.querySelector('.btn-kb-more')
      const group = r?.querySelector('.kb-row-actions')
      if (!b || b.disabled || !group?.dataset.kbId) return null
      const rect = b.getBoundingClientRect()
      if (!rect.width || !rect.height) return null
      return { x: rect.left + rect.width / 2, y: rect.top + rect.height / 2, id: group.dataset.kbId }
    })()`)
    if (!more) return false
    menuFor = more.id
    await clickAt(cdp, more)
    const visible = await waitFor(cdp, `(() => {
      const menu = [...document.querySelectorAll('[data-kb-menu-for]')]
        .find(m => m.dataset.kbMenuFor === ${q(menuFor)})
      const b = menu?.querySelector(${q(btnClass)})
      return !!b && b.getBoundingClientRect().width > 0 && getComputedStyle(b).visibility !== 'hidden'
    })()`, 3000, '本行管理菜单')
    if (!visible) return false
    await sleep(200)
  }
  const sel = `(() => {
    const r = ${rowExpr(rowText)}
    if (!r) return null
    const menu = [...document.querySelectorAll('[data-kb-menu-for]')]
      .find(m => m.dataset.kbMenuFor === ${q(menuFor)})
    const b = ${managementAction ? 'menu' : 'r'}?.querySelector(${q(btnClass)})
    if (!b || b.disabled || b.getAttribute('aria-disabled') === 'true') return null
    const rb = b.getBoundingClientRect()
    if (!rb.width || !rb.height || getComputedStyle(b).visibility === 'hidden') return null
    return { x: Math.round(rb.left + rb.width / 2), y: Math.round(rb.top + rb.height / 2) }
  })()`
  const box = await cdp.eval(sel)
  if (!box) return false
  await clickAt(cdp, box)
  await sleep(400)
  return true
}

/**
 * toast 是否真的在屏幕上。
 *
 * ⚠️ **不能用 `offsetParent !== null`**（实测踩过）：Element Plus 的 `.el-message`
 * 是 `position: fixed`，而按规范 **fixed 元素的 `offsetParent` 恒为 null** ——
 * 用它过滤得到永远是 0 条，于是"没有留下红色提示"这类断言会**静默变成空转**，
 * 明明弹了红字也照样 PASS。只用 rect 尺寸 + opacity 判断。
 */
const TOAST_ALIVE = `((e) => {
  const r = e.getBoundingClientRect()
  return r.width > 0 && r.height > 0 && getComputedStyle(e).opacity !== '0'
})`

/** 屏幕上同时可见的错误 toast 数量 —— 用来验"只弹一条" */
const errorToastCount = () =>
  `[...document.querySelectorAll('.el-message.el-message--error')].filter(${TOAST_ALIVE}).length`

/** 所有可见错误 toast 的文案（断言失败时能直接看出弹了几条、分别是什么） */
const allErrorToastTexts = () =>
  `[...document.querySelectorAll('.el-message.el-message--error')].filter(${TOAST_ALIVE})
     .map((e) => (e.innerText || '').replace(/\\s+/g, ' ').trim())`

const anyErrorToastText = () =>
  `(() => {
    const es = [...document.querySelectorAll('.el-message.el-message--error')].filter(${TOAST_ALIVE})
    return es.length ? (es[0].innerText || '').replace(/\\s+/g, ' ').trim() : null
  })()`

/**
 * 等屏幕上的 toast 自己消失。
 *
 * 别用 `document.querySelectorAll('.el-message').forEach((e) => e.remove())` 去清 ——
 * 那些节点是 Vue（Element Plus 的 message 实例）持有的，直接摘掉 DOM 会让它记的
 * 引用变成孤儿，之后再弹新提示行为不可预期。等它自然过期（默认 3s）最稳。
 */
async function waitToastsGone(cdp, timeoutMs = 6000) {
  const t0 = Date.now()
  while (Date.now() - t0 < timeoutMs) {
    if ((await cdp.eval(`document.querySelectorAll('.el-message').length`)) === 0) return true
    await sleep(250)
  }
  return false
}

/* ---------------- 页面内的接口调用（网络层证据） ---------------- */

const authHeader = `{ Authorization: 'Bearer ' + (sessionStorage.getItem('kb_token') || '') }`

async function apiGet(cdp, url) {
  return cdp.eval(
    `fetch(${q(url)}, { headers: ${authHeader} }).then(async (r) => ({ status: r.status, body: await r.json() }))`,
  )
}
async function apiDelete(cdp, url) {
  return cdp.eval(
    `fetch(${q(url)}, { method: 'DELETE', headers: ${authHeader} }).then(async (r) => ({ status: r.status, body: await r.json() }))`,
  )
}
/**
 * 页面内 PUT。用来验"按钮藏起来了，但后端照样拒"——
 * 这是**当前登录用户**发出去的请求（带他自己的 token），不是脚本伪造身份。
 */
async function apiPut(cdp, url, payload) {
  return cdp.eval(
    `fetch(${q(url)}, { method: 'PUT', headers: Object.assign({ 'Content-Type': 'application/json' }, ${authHeader}), body: ${q(JSON.stringify(payload))} })`
      + `.then(async (r) => ({ status: r.status, body: await r.json() }))`,
  )
}

/** 按名字找库；顺带返回全部可见库，方便排查 */
async function findKb(cdp, name) {
  const r = await apiGet(cdp, '/api/kb?pageSize=100')
  const list = (r.body && r.body.data && r.body.data.list) || []
  return { hit: list.find((k) => k.name === name) || null, all: list }
}

async function login(cdp, user, pass) {
  await cdp.navigate(START)
  await cdp.eval('sessionStorage.clear()')
  await cdp.navigate(START)
  await cdp.type('input[autocomplete="username"]', user)
  await cdp.type('input[autocomplete="current-password"]', pass)
  await cdp.click('.submit')
  await sleep(2500)
  return cdp.eval('location.pathname')
}

/** 关掉当前可见的弹窗（footer 第一个按钮通常是「取消」） */
async function closeDialog(cdp, finder) {
  await cdp.eval(`(() => {
    const d = ${finder}
    if (!d) return false
    const btns = [...d.querySelectorAll('.el-dialog__footer .el-button')]
    if (btns[0]) { btns[0].click(); return true }
    const x = d.querySelector('.el-dialog__headerbtn')
    if (x) { x.click(); return true }
    return false
  })()`)
  await sleep(600)
}

/* ---------------- 主流程 ---------------- */

async function main() {
  const cdp = await launch()

  try {
    /* ================= A. 管理员：进入页面 ================= */

    const afterLogin = await login(cdp, ADMIN_USER, ADMIN_PASS)
    check('admin 登录成功', afterLogin !== '/login', afterLogin)

    await cdp.navigate(ORIGIN + '/kb', 3000)

    check('停在 /kb', (await cdp.eval('location.pathname')) === '/kb')
    check('「新建知识库」按钮可见且**不是禁用**（#23 之后它就该能点了）',
      (await cdp.eval(`(() => {
        const b = document.querySelector('.btn-create-kb')
        return !!b && b.offsetParent !== null && !b.disabled
      })()`)) === true)
    check('没有误报"接口不存在"的错误条', (await cdp.eval(visibleExpr('.el-alert--error'))) === false)
    const note = await cdp.eval(`(() => {
      const e = document.querySelector('.perm-note')
      return e ? (e.innerText || '').replace(/\\s+/g, ' ').trim() : null
    })()`)
    check('页面写明了"按权限显示按钮、后端才是闸门"的口径',
      Boolean(note) && String(note).includes('管理权限') && String(note).includes('逐次校验'),
      note ? note.slice(0, 80) : 'null')

    /* ---- 开跑前的自我保护：测试库不能已经存在 ---- */
    const pre1 = await findKb(cdp, KB_NAME)
    const pre2 = await findKb(cdp, KB_NAME2)
    if (pre1.hit || pre2.hit) {
      check(`测试库「${KB_NAME}」/「${KB_NAME2}」已存在于库里 —— 请先删掉再跑，本次不做任何写操作`,
        false, `${pre1.hit ? '甲存在 ' : ''}${pre2.hit ? '乙存在' : ''}`.trim())
      return
    }
    check('两个测试库都不在库里（不会覆盖任何真实数据）', !pre1.hit && !pre2.hit,
      `当前库内共 ${pre1.all.length} 个可见知识库`)

    /* ================= B. 新建 ================= */

    await cdp.click('.btn-create-kb')
    check('「新建知识库」弹窗打开了',
      await waitFor(cdp, `!!(${dialogByTitle('新建知识库')})`, 5000, '新建知识库弹窗'))

    await cdp.type('[data-test="kb-name"]', KB_NAME)
    await cdp.type('[data-test="kb-code"]', KB_CODE)
    await cdp.type('[data-test="kb-desc"]', '由 tools/verify/ui_kb.cjs 创建的验证库')
    await cdp.click('.kb-form-submit')

    const createClosed = await waitFor(cdp, `!(${dialogByTitle('新建知识库')})`, 8000, '新建弹窗关闭')
    check('提交后弹窗关闭（说明接口返回成功）', createClosed)
    await sleep(1500)

    const kb1 = (await findKb(cdp, KB_NAME)).hit
    const created = createClosed && Boolean(kb1)
    check('库里真的多了这个知识库（按名字查得到）', created, kb1 ? `id=${kb1.id}` : '查不到')

    if (!created) {
      // 关键保护：创建没成功就绝不再点表格行按钮 —— 点空会落到别的行上。
      check('创建未确认成功 → 跳过后续所有行操作（避免误删/误改真实知识库）', false,
        '这是脚本的自我保护，不是产品缺陷；请先修好创建失败的原因')
      await cdp.screenshot(path.join(SHOT_DIR, 'ui-kb-create-failed.png'))
    } else {
      const kb1Id = String(kb1.id)
      check('列表里那行的可见性列是「私有」',
        (await cdp.eval(cellExpr(KB_NAME, '可见性'))) === '私有',
        String(await cdp.eval(cellExpr(KB_NAME, '可见性'))))
      check('新建库的文档数=0', (await cdp.eval(cellExpr(KB_NAME, '文档数'))) === '0',
        String(await cdp.eval(cellExpr(KB_NAME, '文档数'))))
      check('英文标识列显示的是建库时填的 code',
        (await cdp.eval(cellExpr(KB_NAME, '英文标识'))) === KB_CODE,
        String(await cdp.eval(cellExpr(KB_NAME, '英文标识'))))

      /* ================= C. 详情抽屉 ================= */

      check('点到「详情」按钮', await clickRowBtn(cdp, KB_NAME, '.btn-kb-detail'))
      check('详情抽屉打开了',
        await waitFor(cdp, `!!document.querySelector('.el-drawer')`, 5000, '详情抽屉'))

      const drawerText = await cdp.eval(
        `((document.querySelector('.el-drawer') || {}).innerText || '').replace(/\\s+/g, ' ')`)
      check('抽屉里有库名', drawerText.includes(KB_NAME))
      check('抽屉里有「切片参数」小节（列表项没有这些字段，必须真的再调一次详情）',
        drawerText.includes('切片参数'))
      check('抽屉里有「文档与切片」小节', drawerText.includes('文档与切片'))
      check('没传切片参数时回显服务端默认值 500/75（不是 0，也不是 undefined）',
        drawerText.includes('切片长度 500') && drawerText.includes('重叠长度 75'),
        drawerText.slice(0, 140))

      await cdp.click('.el-drawer__close-btn')
      await sleep(700)

      /* ================= D. 编辑（含前端跨字段校验） ================= */

      check('点到「编辑」按钮', await clickRowBtn(cdp, KB_NAME, '.btn-kb-edit'))
      check('「编辑知识库」弹窗打开了',
        await waitFor(cdp, `!!(${dialogByTitle('编辑知识库')})`, 6000, '编辑弹窗'))

      const prefilledName = await cdp.eval(`document.querySelector('[data-test="kb-name"]').value`)
      check('编辑框里的名称是刚拉回来的真实值（不是空表）', prefilledName === KB_NAME, String(prefilledName))

      // 先故意填"重叠 ≥ 切片"：前端必须自己拦住，不能等后端
      await waitToastsGone(cdp)
      await retype(cdp, '[data-test="kb-chunk-size"] input', '500')
      await retype(cdp, '[data-test="kb-chunk-overlap"] input', '600')
      await cdp.click('.kb-form-submit')
      await sleep(1000)

      check('★ 重叠长度 ≥ 切片长度时前端自己拦住了（弹窗没关）',
        (await cdp.eval(`!!(${dialogByTitle('编辑知识库')})`)) === true)
      const guardMsg = await cdp.eval(anyErrorToastText())
      check('  拦截理由是中文，且把两个值都说了出来',
        Boolean(guardMsg) && String(guardMsg).includes('必须小于'), String(guardMsg))

      // 改成合法值再提交
      await retype(cdp, '[data-test="kb-chunk-overlap"] input', '100')
      await cdp.click('.kb-form-submit')
      check('改成合法值后提交成功（弹窗关闭）',
        await waitFor(cdp, `!(${dialogByTitle('编辑知识库')})`, 8000, '编辑弹窗关闭'))
      await sleep(1500)

      // 重开编辑框读回真实值 —— 证明参数真的落库了，不是只改了界面
      await cdp.navigate(ORIGIN + '/kb', 2500)
      await clickRowBtn(cdp, KB_NAME, '.btn-kb-edit')
      await waitFor(cdp, `!!(${dialogByTitle('编辑知识库')})`, 6000, '编辑弹窗')
      await sleep(900)
      const sizeBack = await cdp.eval(`document.querySelector('[data-test="kb-chunk-size"] input').value`)
      const overlapBack = await cdp.eval(`document.querySelector('[data-test="kb-chunk-overlap"] input').value`)
      check('切片参数真的存进去了（重开后读回 500 / 100）',
        sizeBack === '500' && overlapBack === '100', `size=${sizeBack} overlap=${overlapBack}`)
      await closeDialog(cdp, dialogByTitle('编辑知识库'))

      /* ================= E. 授权：名单 + 授 + 撤 ================= */

      cdp.apiResponses.length = 0
      check('点到「授权」按钮', await clickRowBtn(cdp, KB_NAME, '.btn-kb-auth'))
      check('授权弹窗打开了',
        await waitFor(cdp, `!!(${dialogByTitlePrefix('授权')})`, 6000, '授权弹窗'))

      const roster0 = await cdp.eval(
        `(() => { const d = ${dialogByTitlePrefix('授权')}; return d ? (d.innerText || '').replace(/\\s+/g,' ') : '' })()`)
      check('名单初始为「共 0 条」', roster0.includes('共 0 条'), roster0.slice(0, 80))

      const listResp = cdp.apiResponses.find((r) => /\/api\/kb\/\d+\/authorize/.test(r.url))
      check('GET 授权名单返回 200', listResp?.status === 200, `实际=${listResp?.status}`)

      const pick = await clickTreeOption(cdp, '.grant-row .col-subject .el-select__wrapper', '技术部')
      check('部门下拉里出现了「技术部」节点', pick.ok, pick.reason || '')
      if (pick.ok) {
        check('点击坐标确实落在「技术部」上（不是点空）',
          String(pick.hitText).includes('技术部'), String(pick.hitText))
      }
      const picked = await cdp.eval(
        `((document.querySelector('.grant-row .col-subject') || {}).innerText || '').trim()`)
      check('部门已经选中（v-model 真的收到了值）', picked.includes('技术部'), picked)

      await cdp.click('.grant-submit')
      await sleep(2200)
      const roster1 = await cdp.eval(
        `(() => { const d = ${dialogByTitlePrefix('授权')}; return d ? (d.innerText || '').replace(/\\s+/g,' ') : '' })()`)
      check('名单里出现了「技术部」且变成「共 1 条」',
        roster1.includes('技术部') && roster1.includes('共 1 条'),
        roster1.slice(Math.max(0, roster1.indexOf('已有授权')), roster1.indexOf('已有授权') + 140))

      check('点到「取消授权」按钮', await cdp.eval(`(() => {
        const b = document.querySelector('.btn-revoke')
        if (!b) return false
        b.click(); return true
      })()`))
      check('撤销前弹了二次确认',
        await waitFor(cdp, `!!document.querySelector('.el-message-box__btns .el-button--primary')`,
          5000, '撤销确认框'))
      await cdp.click('.el-message-box__btns .el-button--primary')
      await sleep(2200)
      const roster2 = await cdp.eval(
        `(() => { const d = ${dialogByTitlePrefix('授权')}; return d ? (d.innerText || '').replace(/\\s+/g,' ') : '' })()`)
      check('撤销后名单回到「共 0 条」', roster2.includes('共 0 条'), roster2.slice(0, 100))

      await closeDialog(cdp, dialogByTitlePrefix('授权'))

      /* ================= F. 两段式删除（需要 kb_doc 里有一行） ================= */

      if (!sqlReady()) {
        log('SKIP  两段式删除（库内有文档 → 20002 → 级联确认）  | 拿不到 mysql 客户端，造不出"有文档"这个前置条件')
      } else {
        const ins = sql(
          `INSERT INTO kb_doc (id, kb_id, title, file_name, file_type, status, chunk_count, uploaded_by)` +
            ` VALUES (${DOC_FIXTURE_ID}, ${kb1Id}, '验证用文档', 'verify.pdf', 'pdf', 'READY', 3, 1);`,
        )
        check('夹具：往 kb_doc 插了一行（造出"库内有文档"）', ins !== null)

        // 先证明接口层契约：不带 force → 20002 + HTTP 200，且什么都没删
        const probe = await apiDelete(cdp, `/api/kb/${kb1Id}`)
        check('★ 不带 force 删除 → 业务码 20002 且 HTTP 是 200（不是 4xx/5xx）',
          probe.body?.code === 20002 && probe.status === 200,
          `status=${probe.status} code=${probe.body?.code}`)
        check('  被拒后库还在', Boolean((await findKb(cdp, KB_NAME)).hit))

        // 再证明界面层：点删除 → 弹级联确认框，且**一个红色错误提示都不该留**
        await cdp.navigate(ORIGIN + '/kb', 2500)
        check('列表上的文档数已经变成 1（统计是活的，不是缓存）',
          (await cdp.eval(cellExpr(KB_NAME, '文档数'))) === '1',
          String(await cdp.eval(cellExpr(KB_NAME, '文档数'))))

        await waitToastsGone(cdp)
        await clickRowBtn(cdp, KB_NAME, '.btn-kb-delete')
        const cascadeUp = await waitFor(
          cdp, `!!document.querySelector('.kb-cascade-confirm')`, 6000, '级联确认框')
        check('★ 有文档时点「删除」→ 弹出级联确认框', cascadeUp)
        await cdp.screenshot(path.join(SHOT_DIR, 'ui-kb-cascade.png'))

        const boxText = await cdp.eval(`(() => {
          const b = document.querySelector('.kb-cascade-confirm')
          return b ? (b.innerText || '').replace(/\\s+/g, ' ') : null
        })()`)
        check('确认框说清了这是"级联"删除，没有只说一句"失败"',
          Boolean(boxText) && String(boxText).includes('级联'), String(boxText).slice(0, 90))
        check('确认框点破了"磁盘原始文件 / 切片与向量索引一起清"这件事',
          Boolean(boxText) && String(boxText).includes('向量索引'), String(boxText).slice(0, 130))

        const toasts = await cdp.eval(errorToastCount())
        check('★ 第一段探测没有留下红色错误提示（20002 走了 silent，不是错误）',
          toasts === 0,
          `同时可见的错误 toast=${toasts}；文案=${JSON.stringify(await cdp.eval(allErrorToastTexts()))}`)

        const delResps = cdp.apiResponses.filter((r) => /\/api\/kb\/\d+(\?|$)/.test(r.url))
        check('  第一段走的是 HTTP 200（业务码拒绝，而不是协议层错误）',
          delResps.length > 0 && delResps.every((r) => r.status === 200), JSON.stringify(delResps))

        // 确认级联
        await cdp.click('.el-message-box__btns .el-button--primary')
        await sleep(2500)
        check('★ 确认级联后库从列表里消失了', !(await findKb(cdp, KB_NAME)).hit)
        check('  （再查一次，确认不是前端缓存造成的假象）', !(await findKb(cdp, KB_NAME)).hit)

        const docGone = sql(
          `SELECT CONCAT(COALESCE((SELECT deleted FROM kb_info WHERE id = ${kb1Id}), 'x'), '/',` +
            ` COALESCE((SELECT deleted FROM kb_doc WHERE id = ${DOC_FIXTURE_ID}), 'x'));`,
        )
        check('★ 库里那行 kb_info 和夹具 kb_doc 都是逻辑删（deleted=1）', docGone === '1/1',
          `kb_info/kb_doc deleted = ${docGone}`)
      }

      /* ============ G. 非管理员：按钮不显示；绕过按钮直打接口仍被拒 ============ */

      await cdp.navigate(ORIGIN + '/kb', 2000)
      await cdp.click('.btn-create-kb')
      await waitFor(cdp, `!!(${dialogByTitle('新建知识库')})`, 5000, '新建知识库弹窗')
      await cdp.type('[data-test="kb-name"]', KB_NAME2)
      // 可见性选「全员可读」—— 这样 zhangsan 才看得见它，才谈得上"看得见但管不了"
      await mouseClick(cdp, '[data-test="kb-visibility"] .el-radio:nth-child(2)', '全员可读')
      await sleep(400)
      await cdp.click('.kb-form-submit')
      check('建出第二个库（全员可读）',
        await waitFor(cdp, `!(${dialogByTitle('新建知识库')})`, 8000, '新建弹窗关闭'))
      await sleep(1500)
      const kb2 = (await findKb(cdp, KB_NAME2)).hit
      check('第二个库建好了，可见性是 INTERNAL', kb2?.visibility === 'INTERNAL',
        kb2 ? `id=${kb2.id} visibility=${kb2.visibility}` : '查不到')

      if (!kb2) {
        check('第二个库没建出来 → 跳过非管理员那一段', false, '脚本自我保护')
      } else {
        const p2 = await login(cdp, NORMAL_USER, NORMAL_PASS)
        check(`${NORMAL_USER} 登录成功`, p2 !== '/login', p2)

        await cdp.navigate(ORIGIN + '/kb', 3000)
        check(`INTERNAL 库对 ${NORMAL_USER} 可见（而他并没有管理权）`,
          Boolean(await cdp.eval(rowTextExpr(KB_NAME2))))
        check('  可见性列显示「全员可读」',
          (await cdp.eval(cellExpr(KB_NAME2, '可见性'))) === '全员可读',
          String(await cdp.eval(cellExpr(KB_NAME2, '可见性'))))

        // ---- 里程碑推进（2026-10-14）：口径从「一律显示」改成「按 myPermLevel 显示」----
        // 之前这几条断言写的是"他照样能看到编辑按钮（故意的：误藏比误显示更糟）"。
        // 现在列表接口下发了 myPermLevel，误藏的根因没了，所以断言要翻过来 ——
        // 不是删掉，是换成新口径。三个写操作按钮都不该出现，而「详情」必须还在。
        const btnState = await cdp.eval(`(() => {
          const r = ${rowExpr(KB_NAME2)}
          if (!r) return { row: false }
          const vis = (sel) => {
            const b = r.querySelector(sel)
            return !!b && b.offsetParent !== null
          }
          return {
            row: true,
            detail: vis('.btn-kb-detail'),
            edit: vis('.btn-kb-edit'),
            auth: vis('.btn-kb-auth'),
            del: vis('.btn-kb-delete'),
            more: vis('.btn-kb-more'),
            readonly: vis('.perm-readonly'),
          }
        })()`)
        check('★ 非管理员看不到「编辑 / 授权 / 删除」三个按钮（后端下发的 myPermLevel 不是 MANAGE）',
          btnState.row && !btnState.edit && !btnState.auth && !btnState.del && !btnState.more,
          JSON.stringify(btnState))
        check('  └ 但「详情」还在（READ 也要能看内容）', btnState.detail === true,
          JSON.stringify(btnState))
        check('  └ 操作列显示「只读」占位，而不是留一片空白', btnState.readonly === true,
          JSON.stringify(btnState))

        // ★ 按钮藏起来**不是**安全措施 —— 直接打接口，后端必须照样拒。
        //   少了这一条，一个"只改前端隐藏按钮"的改动会让整套权限断言变成装饰。
        const kb2Id = String(kb2.id)
        const descBefore = kb2.description ?? null
        const putResp = await apiPut(cdp, `/api/kb/${kb2Id}`, { description: 'zhangsan 绕过按钮直接改' })
        check('★ 绕过按钮直打接口 → 后端照样 403 / 10003（隐藏按钮只是界面提示）',
          putResp.status === 403 && putResp.body && putResp.body.code === 10003,
          `status=${putResp.status} code=${putResp.body && putResp.body.code}`)
        check('  库没被改（描述与改之前一致）',
          ((await findKb(cdp, KB_NAME2)).hit || {}).description === descBefore,
          `before=${JSON.stringify(descBefore)} after=${JSON.stringify(((await findKb(cdp, KB_NAME2)).hit || {}).description)}`)

        // 删除同理：直接打接口也必须被拒，且不能走进"级联确认"分支
        const delResp = await apiDelete(cdp, `/api/kb/${kb2Id}?force=true`)
        check('★ 绕过按钮直打删除接口 → 同样被拒（403，不是 20002）',
          delResp.status === 403 && delResp.body && delResp.body.code === 10003,
          `status=${delResp.status} code=${delResp.body && delResp.body.code}`)
        check('  库还在', Boolean((await findKb(cdp, KB_NAME2)).hit))

        await cdp.screenshot(path.join(SHOT_DIR, 'ui-kb-noperm.png'))
      }
    }
  } finally {
    /* ================= H. 收尾：不管中间怎么挂的，都把测试数据清掉 ================= */

    let cleaned = []
    try {
      await login(cdp, ADMIN_USER, ADMIN_PASS)
      // 按**前缀**找，而不是按精确名字 —— 万一某一步把库改了名，精确匹配就漏了
      const all = (await findKb(cdp, KB_NAME)).all || []
      const mine = all.filter((k) => String(k.name).startsWith(KB_PREFIX))
      for (const k of mine) {
        const r = await apiDelete(cdp, `/api/kb/${k.id}?force=true`)
        cleaned.push(`${k.name}(HTTP ${r.status}/code ${r.body?.code})`)
      }
      log(`   [清理] 强制删除：${cleaned.length ? cleaned.join('、') : '（没有残留）'}`)
      const left = (await findKb(cdp, KB_NAME)).all || []
      log(`   [清理] 现在库里可见的知识库：${left.map((k) => k.name).join('、') || '（空）'}`)
      if (sqlReady()) {
        sql(`DELETE FROM kb_doc WHERE id = ${DOC_FIXTURE_ID};`)
        // 原来这里还有一句 DELETE FROM kb_doc_segment WHERE id IN (9991001) ——
        // 那张表在 V7 删掉了，而且这一行本来就是别的脚本留下的孤儿夹具，这里只是顺手捡。
        // 现在删表以后它会变成一条必然失败的 SQL，除了往日志里塞一句
        // "Table ... doesn't exist" 没有任何作用。
        const rows = sql(
          `SELECT COUNT(*) FROM kb_info WHERE name LIKE '${KB_PREFIX}%' AND deleted = 0;`)
        log(`   [清理] 库内还剩同前缀且未删除的 kb_info 行数：${rows}`)
      }
    } catch (e) {
      log('   [清理] 出错：' + (e && e.message ? e.message : e))
    }

    await cdp.close()
  }
}

main()
  .then(() => process.exit(finish()))
  .catch((e) => {
    log('\n脚本异常: ' + (e && e.stack ? e.stack : e))
    process.exit(2)
  })
