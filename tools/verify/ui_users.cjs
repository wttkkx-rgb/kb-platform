/**
 * 浏览器真机验证：用户管理页 + 部门管理页（文档 §3.2）。
 *
 * 为什么要有这个脚本 —— 这一轮改动的核心不是"接口能不能调通"（那是 http_matrix.py 的事），
 * 而是三件**只有真浏览器才能验**的事：
 *
 *   1. **写操作入口按角色出现/消失**。后端把 @PreAuthorize 打在 UserController 的**类**上，
 *      非管理员连用户列表都读不到。要求「zhangsan 看不到写入口」——
 *      这条断言用在 DOM 上找元素才成立，用接口测不出来。
 *   2. **非管理员进 /users 时一个请求都不许发**。如果漏了 `if (!isAdmin) return`，
 *      页面会照常渲染"无权限"说明（断言还是绿的），但背后会打一条 403，
 *      用户先看到一个红色报错 toast。所以这里必须同时断言**网络层**
 *      —— 这正是"断言不能只看页面文本"的又一次应用。
 *   3. **新建用户的部门选择器真的能选**。el-tree-select 的弹层 teleport 到 body，
 *      `el.value = 'x'` 那套不生效，必须走真实鼠标事件（而且见 clickTreeOption 里的时序坑）。
 *
 * 覆盖：
 *   A. admin：菜单里有「用户管理」「部门管理」、列表能读（200）、
 *      新建用户（含部门选择）→ 编辑昵称 → 禁用 → 重置密码、
 *      以及"自己那一行的禁用按钮必须是灰的"。
 *   B. zhangsan：菜单里**没有**「用户管理」「部门管理」（2026-10-24 部门页一并收口）、
 *      直达 /users 与 /depts 都只看到说明面板、树不再可见，且两页均**零请求、零 403**。
 *
 * ★ 这个脚本**会真的改库**（新建一个用户、改它、禁用它）。所以它做了两件自我保护：
 *   - 开跑前先查 `KB_NEW_USER` 是否已存在，存在就直接报错退出（不猜、不覆盖别人的数据）。
 *   - 创建那一步只要没确认成功，**后面所有"点表格行按钮"的动作全部跳过** ——
 *     否则点空会落到别的行上，把真实用户（比如 lisi）的昵称改掉、状态禁掉。
 *     这个坑真踩过：第一版脚本在部门没选中、创建失败后继续点 `.btn-row-edit`，
 *     结果改的是表格第一行的 lisi。
 *
 * 收尾：跑完请把新建的测试用户物理删掉（后端没有删除用户的接口，只有禁用）。
 *   DELETE FROM kb_platform.sys_user WHERE username = 'kbui_testa';
 *
 * 跑法：
 *   node tools/verify/ui_users.cjs
 *   KB_APP=http://localhost/login node tools/verify/ui_users.cjs     # 走 nginx
 */
const path = require('node:path')
const { launch, sleep, createChecker } = require('./lib/cdp')

const START = process.env.KB_APP || 'http://127.0.0.1:5173/login'
const ORIGIN = new URL(START).origin
const ADMIN_USER = process.env.KB_ADMIN_USER || 'admin'
const ADMIN_PASS = process.env.KB_ADMIN_PASS || 'admin123456'
const NORMAL_USER = process.env.KB_USER || 'zhangsan'
const NORMAL_PASS = process.env.KB_PASS || 'admin123456'
const NEW_USER = process.env.KB_NEW_USER || 'kbui_testa'
const NEW_NICK = '界面测试甲'
const NEW_NICK2 = '界面测试甲改'
const SHOT_DIR = process.env.KB_SHOT_DIR || path.join(__dirname, '.out')

const { check, log, finish } = createChecker()
const q = (s) => JSON.stringify(s)

/* ---------------- 小工具 ---------------- */

/** 元素是否可见（offsetParent 为 null 的隐藏元素不算） */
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

/** 取元素中心的坐标（拿不到返回 null） */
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
  // 先 mouseMoved 再按下：Element Plus 的弹层/树节点上挂着 hover 状态，
  // 少了这一步有时点不中（探针脚本对比过）。
  await cdp.send('Input.dispatchMouseEvent', { type: 'mouseMoved', x: box.x, y: box.y, buttons: 0 })
  await sleep(80)
  await cdp.send('Input.dispatchMouseEvent', {
    type: 'mousePressed', x: box.x, y: box.y, button: 'left', clickCount: 1, buttons: 1,
  })
  await cdp.send('Input.dispatchMouseEvent', {
    type: 'mouseReleased', x: box.x, y: box.y, button: 'left', clickCount: 1, buttons: 0,
  })
}

/**
 * 真鼠标点击。`element.click()` 只对"监听 click 的普通元素"有效，
 * Element Plus 的弹层（el-dropdown hover 触发、el-select 的 popover）需要真实鼠标事件。
 */
async function mouseClick(cdp, selector, label = selector) {
  const box = await cdp.eval(centerExpr(selector))
  if (!box) throw new Error(`找不到可点的元素：${label}`)
  await clickAt(cdp, box)
  return box
}

/** 鼠标移到某元素上（hover 触发的下拉菜单要用） */
async function mouseMove(cdp, selector) {
  const box = await cdp.eval(centerExpr(selector))
  if (!box) throw new Error('找不到要 hover 的元素：' + selector)
  await cdp.send('Input.dispatchMouseEvent', { type: 'mouseMoved', x: box.x, y: box.y, buttons: 0 })
}

/** 覆盖式输入：先全选再 insertText，否则 Input.insertText 是"接着往后打" */
async function retype(cdp, selector, text) {
  await cdp.eval(`(() => {
    const el = document.querySelector(${q(selector)})
    el.focus()
    el.select && el.select()
    return true
  })()`)
  await cdp.send('Input.insertText', { text })
  const got = await cdp.eval(`document.querySelector(${q(selector)}).value`)
  if (got !== text) throw new Error(`改写输入未生效：期望 ${text}，实际 ${got}`)
}

/** 弹窗可见性：按标题找 .el-dialog，避免依赖自定义 class 落到哪一层 */
const dialogByTitle = (title) =>
  `[...document.querySelectorAll('.el-dialog')].find((d) => {
     const t = (d.querySelector('.el-dialog__title') || {}).innerText || ''
     return t.trim() === ${q(title)} && d.offsetParent !== null
   })`

/** 可见的树节点（返回中心坐标） */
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

/** 可见的下拉菜单项（返回中心坐标） */
function dropdownItemCenterExpr(text) {
  return `(() => {
    const items = [...document.querySelectorAll('.el-dropdown-menu__item')]
      .filter((e) => e.offsetParent !== null)
    const hit = items.find((e) => ((e.innerText) || '').trim() === ${q(text)})
    if (!hit) return null
    const r = hit.getBoundingClientRect()
    return { x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) }
  })()`
}

/**
 * 点开下拉并在树里选中一个节点。
 *
 * ⚠️ 坑（实测，2026-10-13）：弹层有 zoom 动画，节点**动画还没结束**时
 * `offsetParent` 就已经不是 null 了 —— 这时候量出来的 rect 是错位的，
 * 点下去落在弹层外面，弹层直接关掉、什么都没选中。
 * 所以这里必须「等节点出现 → 再等动画结束 → **重新**量一次坐标」，
 * 不能复用等待阶段那次探测拿到的值。
 */
async function clickTreeOption(cdp, wrapperSelector, nodeText) {
  await mouseClick(cdp, wrapperSelector, wrapperSelector)
  const appeared = await waitFor(cdp, `!!${treeNodeCenterExpr(nodeText)}`, 5000, `树节点 ${nodeText}`)
  if (!appeared) return { ok: false, reason: '节点没出现' }

  await sleep(700) // 等 zoom 动画走完，坐标才准
  const box = await cdp.eval(treeNodeCenterExpr(nodeText))
  if (!box) return { ok: false, reason: '动画结束后节点又量不到坐标' }

  // 点的位置到底是不是那个节点 —— 量错坐标时这一步能立刻发现
  const hitText = await cdp.eval(`(() => {
    const el = document.elementFromPoint(${box.x}, ${box.y})
    return el ? ((el.innerText) || '').trim().slice(0, 30) : null
  })()`)

  await clickAt(cdp, box)
  await sleep(600)
  return { ok: true, hitText, box }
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

/** 表格第一行的登录名 */
const ROW1_USERNAME = `(() => {
  const r = document.querySelector('.el-table__row')
  return r ? ((r.querySelector('td') || {}).innerText || '').trim() : null
})()`

/** 表格第一行的状态列文本 */
const ROW1_STATUS = `(() => {
  const r = document.querySelector('.el-table__row')
  if (!r) return null
  const hit = [...r.querySelectorAll('td')].find((td) => {
    const t = ((td.innerText) || '').trim()
    return t === '启用' || t === '已禁用'
  })
  return hit ? (hit.innerText || '').trim() : null
})()`

async function main() {
  const cdp = await launch()
  try {
    /* ================= A. 管理员 ================= */

    const afterLogin = await login(cdp, ADMIN_USER, ADMIN_PASS)
    check('admin 登录成功', afterLogin !== '/login', afterLogin)

    const headerTags = await cdp.eval(
      `[...document.querySelectorAll('.layout-header .el-tag')].map((e) => (e.innerText || '').trim())`)
    check('顶栏显示 KB_ADMIN 身份标签', headerTags.includes('KB_ADMIN'), JSON.stringify(headerTags))
    check('admin 菜单里有「用户管理」', (await cdp.eval(visibleExpr('.menu-users'))) === true)
    check('菜单里有「部门管理」', (await cdp.eval(visibleExpr('.menu-depts'))) === true)
    check('菜单里有「系统自检」（管理员专属）',
      (await cdp.eval(visibleExpr('.menu-system-status'))) === true)

    /* ---- 开跑前的自我保护：测试账号不能已经存在 ---- */
    const preexisting = await cdp.eval(
      `fetch('/api/users?keyword=${encodeURIComponent(NEW_USER)}', {
         headers: { Authorization: 'Bearer ' + (sessionStorage.getItem('kb_token') || '') }
       }).then((r) => r.json()).then((b) => (b && b.data && b.data.total) || 0)`)
    if (preexisting > 0) {
      check(`测试账号 ${NEW_USER} 已存在于库里 —— 请先删掉再跑，本次不做任何写操作`, false,
        `已存在 ${preexisting} 条`)
      return
    }
    check(`测试账号 ${NEW_USER} 不在库里（不会覆盖任何真实数据）`, preexisting === 0)

    /* ---- 用户列表 ---- */
    cdp.apiResponses.length = 0
    await cdp.navigate(ORIGIN + '/users', 3000)

    check('停在 /users（没被重定向走）', (await cdp.eval('location.pathname')) === '/users',
      await cdp.eval('location.pathname'))
    check('没有出现"无权限"面板', (await cdp.eval(visibleExpr('.no-perm'))) === false)

    const rowCount = await cdp.eval(`document.querySelectorAll('.el-table__row').length`)
    check('用户列表真的读到了数据（≥3 行种子用户）', rowCount >= 3, `行数=${rowCount}`)

    const listResp = cdp.apiResponses.find((r) => r.url.includes('/api/users?'))
    check('GET /api/users 返回 200', listResp?.status === 200, `实际=${listResp?.status}`)

    /* ---- 新建用户（含部门选择器） ---- */
    await cdp.click('.btn-create-user')
    check('「新建用户」弹窗打开了',
      await waitFor(cdp, `!!(${dialogByTitle('新建用户')})`, 5000, '新建用户弹窗'))

    await cdp.type('[data-test="user-username"]', NEW_USER)
    await cdp.type('[data-test="user-nickname"]', NEW_NICK)
    await cdp.type('[data-test="user-password"]', 'Test123456')

    const pick = await clickTreeOption(cdp, '.field-dept .el-select__wrapper', '技术部')
    check('部门下拉里出现了「技术部」节点', pick.ok, pick.reason || '')
    if (pick.ok) {
      check('点击坐标确实落在「技术部」上（不是点空）',
        String(pick.hitText).includes('技术部'), String(pick.hitText))
    }

    const deptPicked = await cdp.eval(
      `((document.querySelector('.field-dept') || {}).innerText || '').trim()`)
    check('部门已经选中（v-model 真的收到了值）', deptPicked.includes('技术部'), deptPicked)

    await cdp.click('.user-submit')
    const createClosed = await waitFor(cdp, `!(${dialogByTitle('新建用户')})`, 8000, '新建弹窗关闭')
    check('提交后弹窗关闭（说明接口返回成功）', createClosed)

    await sleep(1200)
    const first = await cdp.eval(ROW1_USERNAME)
    const created = createClosed && first === NEW_USER
    check('列表第一行就是刚建的用户（按创建时间倒序）', created, String(first))

    if (!created) {
      // 关键保护：创建没成功就不再点表格按钮。否则点空会落到别的行，
      // 把真实用户的昵称/状态改掉（第一版脚本就这么污染过 lisi）。
      check('创建未确认成功 → 跳过后续所有行操作（避免误改真实用户数据）', false,
        '这是脚本的自我保护，不是产品缺陷；请修掉创建失败的原因后重跑')
      await cdp.screenshot(path.join(SHOT_DIR, 'ui-users-create-failed.png'))
    } else {
      /* ---- 编辑昵称 ---- */
      cdp.apiResponses.length = 0
      await cdp.click('.btn-row-edit')
      check('「编辑用户」弹窗打开了',
        await waitFor(cdp, `!!(${dialogByTitle('编辑用户')})`, 5000, '编辑用户弹窗'))
      await retype(cdp, '[data-test="user-nickname"]', NEW_NICK2)
      await cdp.click('.user-submit')
      await waitFor(cdp, `!(${dialogByTitle('编辑用户')})`, 8000, '编辑弹窗关闭')
      await sleep(1200)

      const row1Text = await cdp.eval(
        `((document.querySelector('.el-table__row') || {}).innerText || '').replace(/\\s+/g,' ')`)
      check(`昵称已改成「${NEW_NICK2}」`, row1Text.includes(NEW_NICK2), row1Text.slice(0, 100))
      check('改的是刚建的那个用户（第一行还是它）',
        (await cdp.eval(ROW1_USERNAME)) === NEW_USER)

      /* ---- 禁用 ---- */
      await cdp.click('.btn-row-disable')
      check('点禁用后弹出二次确认',
        await waitFor(cdp, `!!document.querySelector('.el-message-box__btns .el-button--primary')`,
          5000, '确认框'))
      await cdp.click('.el-message-box__btns .el-button--primary')
      await sleep(2000)
      const st = await cdp.eval(ROW1_STATUS)
      check('禁用后第一行状态变成「已禁用」', st === '已禁用', String(st))

      /* ---- 自己那一行：禁用按钮必须是灰的 ---- */
      const selfDisable = await cdp.eval(`(() => {
        const rows = [...document.querySelectorAll('.el-table__row')]
        const r = rows.find((x) => (((x.querySelector('td') || {}).innerText) || '').trim() === ${q(ADMIN_USER)})
        if (!r) return 'row-not-found'
        const b = r.querySelector('.btn-row-disable')
        if (!b) return 'button-not-found'
        return b.disabled ? 'disabled' : 'enabled'
      })()`)
      check('管理员自己那一行的「禁用」按钮是灰的（后端 guardNotSelf 的界面表现）',
        selfDisable === 'disabled', selfDisable)

      // 灰按钮本身 disabled、键盘 Tab 不到，焦点得落在外面那层 span 上，
      // 否则键盘/读屏用户永远看不到"为什么不能点"。
      const wrapFocusable = await cdp.eval(`(() => {
        const rows = [...document.querySelectorAll('.el-table__row')]
        const r = rows.find((x) => (((x.querySelector('td') || {}).innerText) || '').trim() === ${q(ADMIN_USER)})
        const s = r && r.querySelector('.row-action-wrap')
        if (!s) return 'wrap-not-found'
        return { tabIndex: s.tabIndex, label: s.getAttribute('aria-label') || '' }
      })()`)
      check('置灰操作外层可聚焦且带 aria-label（键盘用户也能看到原因）',
        wrapFocusable?.tabIndex === 0 && String(wrapFocusable?.label).includes('不能禁用自己'),
        JSON.stringify(wrapFocusable))

      /* ---- 行操作对齐（2026-10-25 用户反馈） ----
         自己那行的「禁用 / 重置密码」外面包了 el-tooltip 的 <span>，
         而 Element Plus 的 `.el-button + .el-button` 间距只看相邻兄弟 ——
         一旦中间隔了 span，间距和垂直对齐就和别人不一样。
         这里直接量几何：三个按钮的间隙是不是都 12、垂直中心是不是一条线、
         与别人那一行的起点是否一致。 */
      const align = await cdp.eval(`(() => {
        const rows = [...document.querySelectorAll('.el-table__row')]
        const nameOf = (r) => (((r.querySelector('td') || {}).innerText) || '').trim()
        const own = rows.find((r) => nameOf(r) === ${q(ADMIN_USER)})
        const other = rows.find((r) => r !== own && nameOf(r) === ${q(NEW_USER)})
        const measure = (r) => {
          if (!r) return null
          const box = r.querySelector('.row-actions')
          if (!box) return null
          const bs = [...box.querySelectorAll('.el-button')]
          const rects = bs.map((b) => b.getBoundingClientRect())
          return {
            count: bs.length,
            gaps: rects.slice(1).map((rc, i) =>
              Math.round((rc.left - rects[i].right) * 10) / 10),
            centers: rects.map((rc) =>
              Math.round((rc.top + rc.height / 2) * 10) / 10),
            left: Math.round(box.getBoundingClientRect().left),
            withoutBox: rows.filter((x) => !x.querySelector('.row-actions')).length,
          }
        }
        return { own: measure(own), other: measure(other) }
      })()`)
      log('   [对齐] ' + JSON.stringify(align))
      const a = align?.own
      const b = align?.other
      const gapsOk = (g) => Array.isArray(g) && g.length === 2 && g.every((x) => Math.abs(x - 12) <= 1)
      const centersOk = (c) => Array.isArray(c) && c.length === 3 && new Set(c).size === 1
      check(
        '★ 自己那行与别人的行：三个操作同一行、间距 12、垂直中心一致（2026-10-25 修复）',
        !!a && !!b && a.count === 3 && b.count === 3 &&
          gapsOk(a.gaps) && gapsOk(b.gaps) &&
          JSON.stringify(a.gaps) === JSON.stringify(b.gaps) &&
          centersOk(a.centers) && centersOk(b.centers) &&
          // 两行在表格里的垂直位置本来就不同，跨行比 y 没有意义；
          // 要的是「每一行内部三个按钮共线」+「两行的容器左边界一致」。
          a.left === b.left && a.withoutBox === 0,
        JSON.stringify(align),
      )

      /* ---- 管理员重置他人密码 ---- */
      await cdp.click('.btn-row-pwd')
      check('「重置密码」弹窗打开了',
        await waitFor(cdp, `!!(${dialogByTitle('重置密码')})`, 5000, '重置密码弹窗'))
      await cdp.type('[data-test="reset-new-password"]', 'Reset654321')
      await cdp.type('[data-test="reset-confirm-password"]', 'Reset654321')
      await cdp.click('.reset-pwd-submit')
      check('重置密码成功（弹窗关闭）',
        await waitFor(cdp, `!(${dialogByTitle('重置密码')})`, 8000, '重置弹窗关闭'))
    }

    /* ---- 自助改密入口（只验能打开，不提交 —— 提交会把 admin 的密码改掉，
            后面所有脚本和用户自己的验收都会连不上） ---- */
    await mouseMove(cdp, '[data-test="user-menu"]')
    await sleep(800)
    const pwdItem = await waitFor(cdp, `!!${dropdownItemCenterExpr('修改密码')}`, 4000,
      '下拉里的「修改密码」')
    check('账号下拉里有「修改密码」', pwdItem)
    if (pwdItem) {
      await clickAt(cdp, await cdp.eval(dropdownItemCenterExpr('修改密码')))
      await sleep(800)
      check('自助改密弹窗打开',
        await waitFor(cdp, `!!(${dialogByTitle('修改密码')})`, 4000, '改密弹窗'))
      // 关掉它。取消按钮是 footer 里的第一个（第二个才是「确定」）
      await cdp.eval(`(() => {
        const d = ${dialogByTitle('修改密码')}
        const btns = [...d.querySelectorAll('.el-dialog__footer .el-button')]
        if (btns[0]) btns[0].click()
        return true
      })()`)
      await sleep(600)
      check('取消后改密弹窗关闭（没有真的改掉密码）',
        (await cdp.eval(`!!(${dialogByTitle('修改密码')})`)) === false)
    }

    await cdp.screenshot(path.join(SHOT_DIR, 'ui-users-admin.png'))

    /* ---- 系统自检清单不能"谎报"（这张表存在的意义就是让排查不跑偏） ----
       2026-10-24 之前它写着「重排 / CI 未实现」，实际两者都已落地；
       用户看到的每一行都该与代码一致，所以用真实页面文本钉住。 */
    await cdp.navigate(ORIGIN + '/system-status', 3000)
    const caps = await cdp.eval(`(() => {
      const rows = [...document.querySelectorAll('.el-table__row')]
      const find = (k) => rows.find((r) => ((r.innerText) || '').includes(k))
      const rowText = (k) => {
        const r = find(k)
        return r ? (r.innerText || '').replace(/\\s+/g, ' ').trim() : ''
      }
      return {
        rerank: rowText('重排 rerank'),
        ci: rowText('CI'),
        preview: rowText('文档在线预览'),
        body: (document.body.innerText || ''),
      }
    })()`)
    check(
      '系统自检清单与实现一致：重排 / CI / 在线预览都标「已实现」，没有旧文案"尚未搭"',
      caps.rerank.includes('已实现') &&
        caps.ci.includes('已实现') &&
        caps.preview.includes('已实现') &&
        !caps.body.includes('尚未搭') &&
        !caps.body.includes('还没有删除接口') &&
        !caps.body.includes('V1~V5'),
      JSON.stringify(caps).slice(0, 240),
    )

    /* ================= B. 普通用户 ================= */

    const normalPath = await login(cdp, NORMAL_USER, NORMAL_PASS)
    check(`${NORMAL_USER} 登录成功`, normalPath !== '/login', normalPath)

    check('non-admin 菜单里**没有**「用户管理」',
      (await cdp.eval(visibleExpr('.menu-users'))) === false)
    check('non-admin 菜单里也**没有**「部门管理」（2026-10-24 起收口为管理员专属）',
      (await cdp.eval(visibleExpr('.menu-depts'))) === false)
    check('non-admin 菜单里也**没有**「系统自检」',
      (await cdp.eval(visibleExpr('.menu-system-status'))) === false)

    // 业务首页（2026-10-24 起 / 不再是自检页）：有欢迎区与入口，没有探针卡
    await cdp.navigate(ORIGIN + '/', 3000)
    check('non-admin 首页是业务门户（欢迎区在，探针卡不在）',
      (await cdp.eval(visibleExpr('.home-hero'))) === true
      && (await cdp.eval(visibleExpr('.probe-card'))) === false)

    // 直达 /users：既要看到说明，又**不能有任何 /api/users 请求**
    cdp.apiResponses.length = 0
    await cdp.navigate(ORIGIN + '/users', 3000)

    const noPerm = await cdp.eval(`(() => {
      const e = document.querySelector('.no-perm')
      return e ? (e.innerText || '').replace(/\\s+/g, ' ').trim() : null
    })()`)
    check('non-admin 直达 /users 看到"没有权限"的说明面板', Boolean(noPerm),
      noPerm ? noPerm.slice(0, 60) : 'null')
    check('说明里点破了原因（KB_ADMIN）', String(noPerm).includes('KB_ADMIN'))
    check('说明里没有 axios 英文原话 / 系统繁忙',
      !String(noPerm).includes('Request failed') && !String(noPerm).includes('系统繁忙'))

    const userCalls = cdp.apiResponses.filter((r) => r.url.includes('/api/users'))
    check('★ non-admin 打开 /users 时**一个 /api/users 请求都没发**',
      userCalls.length === 0, JSON.stringify(userCalls))
    const any403 = cdp.apiResponses.filter((r) => r.status === 403)
    check('也没有任何 403（不是"发了请求被拒"）', any403.length === 0, JSON.stringify(any403))

    await cdp.screenshot(path.join(SHOT_DIR, 'ui-users-noperm.png'))

    // 部门页：2026-10-24 起收口为管理员专属 —— 直达只有说明面板，且零请求、零 403
    cdp.apiResponses.length = 0
    await cdp.navigate(ORIGIN + '/depts', 3000)
    const deptNoPerm = await cdp.eval(`(() => {
      const e = document.querySelector('.no-perm')
      return e ? (e.innerText || '').replace(/\\s+/g, ' ').trim() : null
    })()`)
    check('non-admin 直达 /depts 看到"没有权限"的说明面板', Boolean(deptNoPerm),
      deptNoPerm ? deptNoPerm.slice(0, 60) : 'null')
    check('说明里点破了原因（KB_ADMIN）', String(deptNoPerm).includes('KB_ADMIN'))
    check('non-admin 看不到部门树',
      (await cdp.eval(visibleExpr('.dept-tree'))) === false)
    check('non-admin 也看不到「新建部门」按钮',
      (await cdp.eval(visibleExpr('.btn-create-dept'))) === false)
    const deptCalls = cdp.apiResponses.filter((r) => r.url.includes('/api/depts'))
    check('★ non-admin 打开 /depts 时**一个 /api/depts 请求都没发**',
      deptCalls.length === 0, JSON.stringify(deptCalls.map((r) => r.url)))
    const dept403 = cdp.apiResponses.filter((r) => r.status === 403)
    check('也没有任何 403（不是"发了请求被拒"）', dept403.length === 0,
      JSON.stringify(dept403.map((r) => r.url)))

    // 系统自检页：管理员专属，直达也只有说明面板，且一个探针请求都不打
    cdp.apiResponses.length = 0
    await cdp.navigate(ORIGIN + '/system-status', 3000)
    const statusNoPerm = await cdp.eval(`(() => {
      const e = document.querySelector('.no-perm')
      return e ? (e.innerText || '').replace(/\\s+/g, ' ').trim() : null
    })()`)
    check('non-admin 直达 /system-status 看到"没有权限"的说明面板', Boolean(statusNoPerm),
      statusNoPerm ? statusNoPerm.slice(0, 50) : 'null')
    const probeCalls = cdp.apiResponses.filter((r) =>
      r.url.includes('/api/health') || r.url.includes('/actuator'))
    check('★ non-admin 打开 /system-status 时自检探针一个都没发',
      probeCalls.length === 0, JSON.stringify(probeCalls.map((r) => r.url)))
    const status403 = cdp.apiResponses.filter((r) => r.status === 403)
    check('也没有任何 403', status403.length === 0, JSON.stringify(status403.map((r) => r.url)))

    await cdp.screenshot(path.join(SHOT_DIR, 'ui-users-normal.png'))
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
