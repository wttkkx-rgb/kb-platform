/**
 * 浏览器真机验证：文档页 `/docs`（文档 §3.5.5 ~ §3.5.10）。
 *
 * 为什么要有这个脚本 —— 这一页 2026-10-19 才有，而它之前的状态是
 * "后端全通、界面上一个入口都没有"。所以这里要验的**不是接口**（那由
 * `doc_api.py` / `doc_upload.py` 覆盖），而是几件只有真浏览器里才成立的事：
 *
 *   1. **上传按钮的可用性真的跟着权限走**。`DocVO` 里没有 `myPermLevel`，
 *      这一页的权限只能从知识库列表里查（`kbId → 那个库的 myPermLevel`）。
 *      如果那个查询写错（字段名错、下拉还没加载完就判定），症状是
 *      **按钮永远是灰的** —— 接口全好、功能全废。接口层测不出来。
 *   2. **`.doc` 被拦下时给的是"另存为 docx"那句文案**，不是"不支持该类型"。
 *      用户看到后者只会反复改文件名。
 *   3. **下载真的落地成一个文件**。前端为了带上 JWT 必须走 blob + `a.download`，
 *      这条路径有两种静默失败：`window.open` 那种直接 401；以及后端把失败写成
 *      HTTP 200 + JSON 时，存下来的是一个名叫 `xxx.txt` 的 JSON。
 *      这里断言的是**磁盘上那个文件的字节与源文件完全一致**。
 *   4. **只读用户看不到删除按钮，但接口照样拒**（这条断言永远不许删）。
 *      按钮藏起来只是界面提示，闸门在 `DocServiceImpl#requireWrite`。
 *
 * ★ 这个脚本**会真的建库、真的传文件、真的删**。三重自我保护：
 *   - 开跑前按名字查一遍，测试库已存在就直接退出（不猜、不覆盖）。
 *   - 建库没拿到 id 时，后面所有"点表格行按钮"的动作全部跳过 ——
 *     否则会点到别人的行上（`ui_users.cjs` 第一版就这么改过真实用户的数据）。
 *   - 收尾时**无论中间怎么挂的**，都按名字把测试库 `force=true` 删掉。
 *
 * 跑法（要 kb-ai + 后端 8081 + Vite 5173 都在跑）：
 *   node tools/verify/ui_doc.cjs
 *   KB_APP=http://localhost/login node tools/verify/ui_doc.cjs        # 走 nginx
 */
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { spawnSync } = require('node:child_process')
const { launch, sleep, createChecker } = require('./lib/cdp')

const MYSQL = process.env.KB_MYSQL || 'D:/MySQL/Server/bin/mysql.exe'
const DB = process.env.KB_DB || 'kb_platform'
const DB_USER = process.env.KB_DB_USER || 'root'
const DB_PASS = process.env.KB_DB_PASS || '1234'

const START = process.env.KB_APP || 'http://127.0.0.1:5173/login'
const ADMIN_USER = process.env.KB_ADMIN_USER || 'admin'
const ADMIN_PASS = process.env.KB_ADMIN_PASS || 'admin123456'
const NORMAL_USER = process.env.KB_USER || 'zhangsan'
const NORMAL_PASS = process.env.KB_PASS || 'admin123456'

const KB_NAME = process.env.KB_DOC_KB || '界面验证文档库'
const KB_CODE = process.env.KB_DOC_KB_CODE || 'kbuidoc'
const DEPT_ID = process.env.KB_DEPT_ID || '1001' // zhangsan 所在部门

const SHOT_DIR = process.env.KB_SHOT_DIR || path.join(__dirname, '.out')
const DOWN_DIR = path.join(os.tmpdir(), 'kb-ui-doc-download')
const WORK_DIR = path.join(os.tmpdir(), 'kb-ui-doc-src')

const { check, log, finish } = createChecker()
const q = (s) => JSON.stringify(s)

/**
 * 真鼠标点击（trusted）。`element.click()` 是 untrusted 的，
 * 剪贴板这类 API 只认用户手势 —— 用它点「复制全文」会稳定失败。
 */
async function mouseClick(cdp, selector) {
  const box = await cdp.eval(`(() => {
    const e = document.querySelector(${q(selector)})
    if (!e) return null
    e.scrollIntoView({ block: 'center', inline: 'center' })
    const r = e.getBoundingClientRect()
    return { x: r.left + r.width / 2, y: r.top + r.height / 2 }
  })()`)
  if (!box) return false
  await cdp.send('Input.dispatchMouseEvent', { type: 'mouseMoved', x: box.x, y: box.y, buttons: 0 })
  await sleep(60)
  await cdp.send('Input.dispatchMouseEvent', {
    type: 'mousePressed', x: box.x, y: box.y, button: 'left', clickCount: 1, buttons: 1,
  })
  await cdp.send('Input.dispatchMouseEvent', {
    type: 'mouseReleased', x: box.x, y: box.y, button: 'left', clickCount: 1, buttons: 0,
  })
  return true
}

/* ---------------- 直连库（只用于收尾清盘） ---------------- */

function sql(statement) {
  const r = spawnSync(
    MYSQL,
    ['-u' + DB_USER, '-p' + DB_PASS, '--default-character-set=utf8mb4', '-N', '-B', DB, '-e', statement],
    { encoding: 'utf8' },
  )
  if (r.status !== 0) {
    const err = (r.stderr || '').split('\n').filter((l) => l && !l.includes('Using a password'))[0]
    log('   [mysql] ' + (err || '执行失败').trim().slice(0, 300))
    return null
  }
  return (r.stdout || '').trim()
}

/**
 * 把本脚本造的那点数据**物理**清干净。
 *
 * 【为什么加这个】`DELETE /api/kb/{id}?force=true` 是**逻辑**删除（`deleted=1`，
 * 行还在表里），所以每跑一次这里就留下一行 `kb_info`。而 `kb_crud.py` 与
 * `kb_authorize.py` 收尾时是拿**全表计数**当"清干净"的判据的（`SELECT COUNT(*)`
 * 不带 WHERE）。于是跑过几次界面验证之后，那两个元数据脚本会开始报
 * "三张 kb 相关表回到 0 行"失败 —— 现象看着像后端没删干净，真正的原因在这里。
 * 2026-10-19~20 实测：库里积了 10 行 `kbuidoc` / `kbstatui` 的残留，两个脚本因此变红。
 *
 * 【为什么条件写得这么死】只按 `code` 精确匹配 + `deleted = 1`，不按名字前缀、
 * 不带通配。这个脚本会连真实的开发库跑，一条写宽的 DELETE 就能把别人的库删掉。
 */
function purgeRows() {
  const rows = sql(`SELECT id FROM kb_info WHERE code = '${KB_CODE}' AND deleted = 1`)
  if (!rows) return
  const ids = rows.split('\n').map((s) => s.trim()).filter(Boolean).join(',')
  if (!ids) return
  sql(`DELETE FROM kb_grant WHERE kb_id IN (${ids})`)
  sql(`DELETE FROM kb_doc WHERE kb_id IN (${ids})`)
  sql(`DELETE FROM kb_info WHERE id IN (${ids})`)
  log(`   [清理] 物理清掉 code=${KB_CODE} 的 ${ids.split(',').length} 行（连带授权与文档行）`)
}

/* ---------------- 小工具 ---------------- */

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

/**
 * 用**页面内** fetch 打接口：同源、自动带上 sessionStorage 里的 token。
 * 这比在 Node 侧拼 HTTP 更接近真实用户 —— 也顺手验了"登录态在页面里是有效的"。
 */
async function api(cdp, method, url, body) {
  const payload = body === undefined ? 'undefined' : JSON.stringify(JSON.stringify(body))
  return cdp.eval(`(async () => {
    const token = sessionStorage.getItem('kb_token') || ''
    const r = await fetch(${q(url)}, {
      method: ${q(method)},
      headers: Object.assign({ 'Content-Type': 'application/json' },
        token ? { Authorization: 'Bearer ' + token } : {}),
      body: ${payload},
    })
    let j = null
    try { j = await r.json() } catch (e) { /* 可能不是 JSON */ }
    return { status: r.status, body: j }
  })()`)
}

/** 表格行里含某段文字的行的序号（找不到 -1） */
const rowIndexOf = (text) => `(() => {
  const rows = [...document.querySelectorAll('.doc-table .el-table__body .el-table__row')]
  return rows.findIndex((r) => ((r.innerText) || '').includes(${q(text)}))
})()`

/** 当前表格第一行的文字（用来读状态） */
const firstRowText = `(() => {
  const r = document.querySelector('.doc-table .el-table__body .el-table__row')
  return r ? (r.innerText || '').replace(/\\s+/g, ' ').trim() : ''
})()`

/** 点表格里某一行的某个按钮 */
const clickRowButton = (text, cls) => `(() => {
  const rows = [...document.querySelectorAll('.doc-table .el-table__body .el-table__row')]
  const row = rows.find((r) => ((r.innerText) || '').includes(${q(text)}))
  if (!row) return 'no-row'
  const btn = row.querySelector(${q(cls)})
  if (!btn) return 'no-btn'
  btn.click()
  return 'ok'
})()`

/** 等目录里出现一个完整文件（排除下载中的 .crdownload） */
async function waitForDownload(dir, timeoutMs = 20000) {
  const t0 = Date.now()
  while (Date.now() - t0 < timeoutMs) {
    const files = fs.existsSync(dir)
      ? fs.readdirSync(dir).filter((f) => !f.endsWith('.crdownload') && !f.startsWith('.'))
      : []
    if (files.length) return files
    await sleep(300)
  }
  return []
}

function shot(cdp, name) {
  return cdp.screenshot(path.join(SHOT_DIR, name)).catch(() => null)
}

/* ---------------- 主流程 ---------------- */

let kbId = ''
let createdKb = false

async function main() {
  for (const d of [SHOT_DIR, DOWN_DIR, WORK_DIR]) fs.mkdirSync(d, { recursive: true })
  // 下载目录每轮清空：否则上一次跑剩的文件会让"下载成功了"永远为真
  for (const f of fs.readdirSync(DOWN_DIR)) fs.rmSync(path.join(DOWN_DIR, f), { force: true })

  const cdp = await launch({ url: START })
  // 剪贴板权限：`writeText` 在无头 Chrome 里可能被权限层直接拒掉。
  // 真实用户点按钮时有手势、浏览器会允许；测试里先把权限授给本站点，别让断言测到环境差异。
  try {
    await cdp.send('Browser.grantPermissions', {
      origin: new URL(START).origin,
      permissions: ['clipboardReadWrite', 'clipboardSanitizedWrite'],
    })
  } catch {
    // 旧版 Chrome / 受限会话没有这条命令，走组件的 execCommand 兜底
  }
  try {
    /* ===== A 登录与入口 ===== */

    const where = await login(cdp, ADMIN_USER, ADMIN_PASS)
    check('A1 admin 登录后离开 /login', where !== '/login', `pathname=${where}`)

    const hasMenu = await cdp.exists('.menu-docs')
    check('A2 侧边栏有「文档」入口', hasMenu)

    await cdp.click('.menu-docs')
    await sleep(1500)
    const onDocs = await cdp.eval('location.pathname')
    check('A3 点菜单进到 /docs', onDocs === '/docs', `pathname=${onDocs}`)

    const titleOk = await cdp.eval(
      `(() => { const h = document.querySelector('.doc-view .title'); return h ? h.innerText.trim() : '' })()`,
    )
    check('A4 页面标题是「文档」', titleOk === '文档', `title=${titleOk}`)

    /* ===== B 前置数据：一个库 + 一个待上传文件 ===== */

    const existed = await api(cdp, 'GET', `/api/kb?keyword=${encodeURIComponent(KB_NAME)}&pageNum=1&pageSize=10`)
    const dup = (existed.body?.data?.list || []).some((k) => k.name === KB_NAME)
    if (dup) {
      check('B1 测试库不存在（残留了就先手工清掉再跑）', false, `已存在「${KB_NAME}」`)
      return
    }
    check('B1 测试库不存在', true)

    const created = await api(cdp, 'POST', '/api/kb', {
      name: KB_NAME,
      code: KB_CODE,
      visibility: 'PRIVATE',
      description: 'ui_doc.cjs 自建自清',
    })
    kbId = String(created.body?.data?.id || '')
    createdKb = !!kbId
    check('B2 建库成功（拿到 kbId）', !!kbId, `code=${created.body?.code} kbId=${kbId}`)
    if (!kbId) return

    // 一个带中文 + 唯一串的小文件：内容必须"有词可切"，
    // 纯标点会让 kb-ai 切不出切片（LESSONS 69），那样 READY 但 chunkCount=0，
    // 后面的断言会莫名其妙地红。
    // 用 .md 而不是 .txt：顺手验 2026-10-26 的 Markdown 渲染（标题真的变成 h1，
    // 切「源码」能看到原始 `#`）。纯 txt 的预览形态由 preview_probe.py 覆盖。
    const stamp = Date.now().toString(36)
    const srcName = `ui-doc-${stamp}.md`
    const srcPath = path.join(WORK_DIR, srcName)
    const srcBody =
      `# 界面验证文档 ${stamp}\n\n` +
      '本文件由 ui_doc.cjs 自动生成，用来验证上传与**在线预览**链路。\n\n' +
      '- 上传要过权限校验、落盘、投递解析、回调四个环节\n' +
      '- 解析完成后文档状态会变成已就绪，切片数应当大于零\n'
    fs.writeFileSync(srcPath, srcBody, 'utf8')
    check('B3 源文件已生成', fs.existsSync(srcPath), srcName)

    /* ===== C 入口与上传按钮的可用性 ===== */

    // 直接带 kbId 进：顺带验了"从知识库页跳过来能保持在那个库上"
    await cdp.navigate(`${new URL(START).origin}/docs?kbId=${kbId}`)
    await sleep(2000)

    // ⚠️ **不能读 `.doc-kb-select input` 的 value**：Element Plus 2.7 的 el-select
    // 那个 input 是给"可搜索"模式用的，单选且非 filterable 时它的 value 恒为空，
    // 选中项渲染在 `.el-select__selected-item` 的文本里。
    // 第一版就是读 input.value，报了一个"显示为空"的假 FAIL ——
    // 而同一组的 C2（按钮可用）是过的，说明功能本来就对，是断言挑错了元素。
    const kbSelected = await cdp.eval(`(() => {
      const el = document.querySelector('.doc-kb-select')
      return el ? (el.innerText || '').replace(/\\s+/g, ' ').trim() : ''
    })()`)
    check('C1 URL 里的 kbId 被下拉框接住', kbSelected.includes(KB_NAME), `显示=${kbSelected}`)

    const btnDisabled = () =>
      cdp.eval(`(() => {
        const b = document.querySelector('.btn-upload-doc')
        return b ? b.disabled === true || b.classList.contains('is-disabled') : null
      })()`)

    const disabledWithManage = await btnDisabled()
    check(
      'C2 MANAGE 的库上「上传文档」可用',
      disabledWithManage === false,
      `disabled=${disabledWithManage}`,
    )

    /* ===== D 上传 ===== */

    await cdp.click('.btn-upload-doc')
    const dialogOpen = await waitFor(cdp, visibleExpr('.el-dialog'), 5000, '上传弹窗')
    check('D1 上传弹窗打开', dialogOpen)

    const dialogTitle = await cdp.eval(
      `(() => {
         const d = [...document.querySelectorAll('.el-dialog')].find((x) => x.offsetParent !== null)
         const t = d && d.querySelector('.el-dialog__title')
         return t ? t.innerText.trim() : ''
       })()`,
    )
    check('D2 弹窗标题是「上传文档」', dialogTitle === '上传文档', `title=${dialogTitle}`)

    // ① 先验"该拦的拦住了"：`.doc` 必须给**「另存为 .docx」**这句，
    //    而不是一句笼统的"不支持该类型" —— 后者只会让人去反复改文件名。
    const docPath = path.join(WORK_DIR, `ui-doc-${stamp}.doc`)
    fs.writeFileSync(docPath, 'not a real doc', 'utf8')
    await cdp.setFileInput('.el-dialog input[type=file]', docPath)
    await sleep(600)
    const docText = await cdp.eval(
      `(() => {
         const ul = document.querySelector('.picked')
         return ul ? ul.innerText.replace(/\\s+/g, ' ').trim() : ''
       })()`,
    )
    check(
      'D3 .doc 被拦下，且文案指向「另存为 .docx」',
      docText.includes('另存为') && docText.includes('.docx'),
      docText.slice(0, 140),
    )

    // 把它从待传列表里摘掉：它 status 已经是 fail，留着会进循环被算成"1 个失败"，
    // 让"全部成功"那条提示消失，看起来像正经文件也没传上去。
    await cdp.eval(
      `(() => { const b = document.querySelector('.picked-item .btn-drop-file'); if (b) b.click(); return true })()`,
    )
    await sleep(400)

    // ② 再塞正经文件。
    // el-upload 的 input 是隐藏的（display:none），但 DOM.setFileInputFiles
    // 不要求它可见 —— 它直接改的是 input.files，然后派发 change。
    await cdp.setFileInput('.el-dialog input[type=file]', srcPath)
    await sleep(600)
    const pickedText = await cdp.eval(
      `(() => {
         const ul = document.querySelector('.picked')
         return ul ? ul.innerText.replace(/\\s+/g, ' ').trim() : ''
       })()`,
    )
    check('D4 选中的文件出现在待传列表里', pickedText.includes(srcName), pickedText.slice(0, 80))

    // ③ 同一个文件再选一次（2026-10-24 修的回归位）：
    // 前端按「同名 + 同大小」判重拦截 —— 重复选择不得在待传列表里插出第二条。
    // el-upload 每次选择都是新 uid，所以这条只能用"文件名出现次数"来断言。
    await cdp.setFileInput('.el-dialog input[type=file]', srcPath)
    await sleep(600)
    const dupPickedText = await cdp.eval(
      `(() => {
         const ul = document.querySelector('.picked')
         return ul ? ul.innerText.replace(/\\s+/g, ' ').trim() : ''
       })()`,
    )
    const escapedName = srcName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
    const appearances = (dupPickedText.match(new RegExp(escapedName, 'g')) || []).length
    check(
      'D4b 重复选择同一文件被拦截（待传列表里只出现一次）',
      appearances === 1,
      `出现 ${appearances} 次 / ${dupPickedText.slice(0, 80)}`,
    )

    await cdp.eval(`(() => {
      const btn = document.querySelector('.btn-do-upload')
      if (btn) btn.click()
      return true
    })()`)
    const uploadedOk = await waitFor(
      cdp,
      `(() => {
         const t = document.body.innerText || ''
         return t.includes('正在解析')
       })()`,
      20000,
      '上传成功提示',
    )
    check('D5 点「开始上传」后提示「正在解析」（说明已收下）', uploadedOk)
    await shot(cdp, 'ui_doc_1_uploaded.png')

    await waitFor(cdp, `!document.querySelector('.el-dialog') || !${visibleExpr('.el-dialog')}`, 5000)
    await sleep(800)

    const inTable = await waitFor(cdp, `${rowIndexOf(srcName)} >= 0`, 10000, '列表出现该文档')
    check('D6 传完的文件出现在表格里', inTable)

    /* ===== E 轮询到 READY ===== */

    // 前端是 2 秒一轮；kb-ai 解析这个小 txt 通常几秒。给 120 秒是给冷启动留余量。
    const becameReady = await waitFor(
      cdp,
      `(() => {
         const rows = [...document.querySelectorAll('.doc-table .el-table__body .el-table__row')]
         const row = rows.find((r) => ((r.innerText) || '').includes(${q(srcName)}))
         if (!row) return false
         const t = (row.innerText || '')
         return t.includes('已就绪') || t.includes('失败')
       })()`,
      120000,
      '状态到终态',
    )
    const readyRow = await cdp.eval(`(() => {
      const rows = [...document.querySelectorAll('.doc-table .el-table__body .el-table__row')]
      const row = rows.find((r) => ((r.innerText) || '').includes(${q(srcName)}))
      return row ? (row.innerText || '').replace(/\\s+/g, ' ').trim() : ''
    })()`)
    check('E1 状态轮询把它推到终态', becameReady, readyRow.slice(0, 120))
    check('E2 终态是「已就绪」而不是「失败」', readyRow.includes('已就绪'), readyRow.slice(0, 120))
    await shot(cdp, 'ui_doc_2_ready.png')

    // 切片数在表格里单独一列。取该行的第 6 个单元格（切片）。
    const chunkCell = await cdp.eval(`(() => {
      const rows = [...document.querySelectorAll('.doc-table .el-table__body .el-table__row')]
      const row = rows.find((r) => ((r.innerText) || '').includes(${q(srcName)}))
      if (!row) return ''
      const cells = [...row.querySelectorAll('td')]
      return cells.length > 5 ? (cells[5].innerText || '').trim() : ''
    })()`)
    check('E3 切片数 > 0（说明真的解析切片了）', Number(chunkCell) > 0, `chunkCount=${chunkCell}`)

    /* ===== E4 在线预览（2026-10-25 新增：点标题直接在当前页打开） ===== */

    const clickedTitle = await cdp.eval(`(() => {
      const rows = [...document.querySelectorAll('.doc-table .el-table__body .el-table__row')]
      const row = rows.find((r) => ((r.innerText) || '').includes(${q(srcName)}))
      const link = row && row.querySelector('.doc-link')
      if (!link) return 'missing'
      link.click()
      return 'ok'
    })()`)
    check('E4 该行标题是可点的预览入口', clickedTitle === 'ok', clickedTitle)

    const previewOpen = await waitFor(cdp, visibleExpr('.doc-preview-dialog'), 8000, '预览弹窗')
    check('E5 点标题后预览弹窗打开（不跳页）', previewOpen)

    await waitFor(
      cdp,
      `(() => {
        const p = document.querySelector('[data-test="preview-markdown"]')
        return !!p && p.innerText.trim().length > 0
      })()`,
      8000,
      '预览正文',
    )
    const markdownState = await cdp.eval(`(() => {
      const p = document.querySelector('[data-test="preview-markdown"]')
      return {
        text: p ? p.innerText.replace(/\\s+/g, ' ').trim() : '',
        hasH1: !!document.querySelector('[data-test="preview-markdown"] h1'),
        hasBold: !!document.querySelector('[data-test="preview-markdown"] strong'),
      }
    })()`)
    check(
      'E6 预览正文真的来自文档内容，且 Markdown 已渲染成标题/加粗',
      markdownState.text.includes('界面验证文档') && markdownState.hasH1 && markdownState.hasBold,
      JSON.stringify(markdownState).slice(0, 140),
    )

    // 切「源码」：看到的是原始 `#` 标记，而不是再渲染一遍
    const toSource = await cdp.eval(`(() => {
      const btns = [...document.querySelectorAll('[data-test="preview-mode-toggle"] .el-button')]
      if (btns.length < 2) return 'missing'
      btns[1].click()
      return 'ok'
    })()`)
    const sourceShown = toSource === 'ok'
      ? await waitFor(
        cdp,
        `(() => {
          const p = document.querySelector('[data-test="preview-source"]')
          return !!p && (p.innerText || '').includes('# 界面验证文档')
        })()`,
        4000,
        '源码视图',
      )
      : false
    check('E6b 切「源码」能看到原始 Markdown 标记（说明不是假渲染）', sourceShown)

    // 复制全文：读剪贴板/兜底都算成功，页面上必须出现成功提示
    const copyClicked = (await mouseClick(cdp, '[data-test="preview-copy"]')) ? 'ok' : 'missing'
    const copiedToast = copyClicked === 'ok'
      ? await waitFor(
        cdp,
        `([...document.querySelectorAll('.el-message')].some((m) =>
          (m.innerText || '').includes('已复制全文')))`,
        4000,
        '复制成功提示',
      )
      : false
    check('E6c 「复制全文」有成功反馈', copiedToast)

    const previewDl = await cdp.eval(
      `(() => { const b = document.querySelector('.btn-preview-download'); return !!(b && b.offsetParent !== null) })()`,
    )
    check('E7 预览里保留「下载原文」入口', previewDl === true)

    await cdp.eval(`(() => {
      const d = document.querySelector('.doc-preview-dialog')
      const b = d && d.querySelector('.el-dialog__footer .el-button--primary')
      if (b) b.click()
      return true
    })()`)
    const previewClosed = await waitFor(
      cdp,
      `!${visibleExpr('.doc-preview-dialog')}`,
      5000,
      '预览弹窗关闭',
    )
    check('E8 关闭后回到列表（弹窗消失）', previewClosed)
    await shot(cdp, 'ui_doc_2b_preview.png')

    /* ===== F 下载 ===== */

    await cdp.allowDownloads(DOWN_DIR)
    const clicked = await cdp.eval(clickRowButton(srcName, '.btn-doc-download'))
    check('F1 点得到该行的「下载」', clicked === 'ok', clicked)

    const files = await waitForDownload(DOWN_DIR)
    check('F2 磁盘上真的落了一个文件', files.length === 1, files.join(',') || '（目录是空的）')

    if (files.length === 1) {
      const gotPath = path.join(DOWN_DIR, files[0])
      const want = fs.readFileSync(srcPath)
      const got = fs.readFileSync(gotPath)
      check(
        'F3 下载到的字节与源文件完全一致',
        want.length === got.length && want.equals(got),
        `源 ${want.length}B / 下载 ${got.length}B`,
      )
      // ⚠️ **这条在当前后端上恒绿，它不是"这次运行验证出来"的** —— 别把它当证据。
      // 现在的下载失败走的是真 HTTP 4xx/5xx（Service 抛异常 → 全局处理器），
      // 不会出现"200 + JSON"。它是一条**护栏**，防的是将来的变动：
      // `ResultCode` 里不少码的 httpStatus 就是 200，一旦哪天"文件读不到"
      // 被写成 200 + JSON，`docApi.download` 里那句 `blob.type.includes('json')`
      // 就是唯一的拦网 —— 少了它，用户会得到一个名叫 `xxx.txt` 的 JSON 文件，
      // 打开一看是 `{"code":10004,...}`，比报错更难看出问题。
      // 要验证它能红：删掉那句判断 **且** 让后端返回 200+JSON（两个条件缺一不可）。
      check(
        'F4 落地的不是一段 JSON 错误体（护栏，当前后端不会触发）',
        !got.toString('utf8').trimStart().startsWith('{'),
        got.toString('utf8').slice(0, 60).replace(/\s+/g, ' '),
      )
      check('F5 文件名沿用原始文件名', files[0] === srcName, files[0])
    }

    // 重建索引入口（2026-10-24 放出）：READY 行上可见；只读账号那边必须没有（G5 之后顺带）
    const reindexVisible = await cdp.eval(
      `(() => { const e = document.querySelector('.btn-doc-reindex'); return !!(e && e.offsetParent !== null) })()`,
    )
    check('F6 READY 行上有「重建索引」按钮（WRITE + 终态才给）', reindexVisible === true)

    /* ===== G 权限反向：授 READ 给 zhangsan 的部门 ===== */

    const granted = await api(cdp, 'POST', `/api/kb/${kbId}/authorize`, {
      grants: [{ subjectType: 'DEPT', subjectId: DEPT_ID, permLevel: 'READ' }],
      includeSubDept: false,
      replace: false,
    })
    check('G1 授权 READ 给部门 ' + DEPT_ID, granted.body?.code === 0, `code=${granted.body?.code}`)

    const where2 = await login(cdp, NORMAL_USER, NORMAL_PASS)
    check('G2 切换成只读账号登录', where2 !== '/login', `pathname=${where2}`)

    await cdp.navigate(`${new URL(START).origin}/docs?kbId=${kbId}`)
    await sleep(2000)

    const visibleRows = await cdp.eval(
      `document.querySelectorAll('.doc-table .el-table__body .el-table__row').length`,
    )
    check('G3 只读账号也能看见这个库的文档（READ 够看列表）', visibleRows >= 1, `rows=${visibleRows}`)

    // 预览与下载同一条 READ 判定：只读账号必须也能点开，不能只有管理员能看。
    const readonlyPreview = await cdp.eval(`(() => {
      const rows = [...document.querySelectorAll('.doc-table .el-table__body .el-table__row')]
      const row = rows.find((r) => ((r.innerText) || '').includes(${q(srcName)}))
      const link = row && row.querySelector('.doc-link')
      if (!link) return 'missing'
      link.click()
      return 'ok'
    })()`)
    const readonlyOpen = await waitFor(cdp, visibleExpr('.doc-preview-dialog'), 8000, '只读账号预览弹窗')
    check('G3+ ★ 只读账号也能在线预览（预览只要 READ）', readonlyPreview === 'ok' && readonlyOpen)
    if (readonlyOpen) {
      await cdp.eval(`(() => {
        const d = document.querySelector('.doc-preview-dialog')
        const b = d && d.querySelector('.el-dialog__footer .el-button--primary')
        if (b) b.click()
        return true
      })()`)
      await waitFor(cdp, `!${visibleExpr('.doc-preview-dialog')}`, 5000, '预览弹窗关闭')
    }

    const disabledRead = await btnDisabled()
    check(
      'G4 ★ 只读账号的「上传文档」是禁用的（READ < WRITE）',
      disabledRead === true,
      `disabled=${disabledRead}`,
    )

    const deleteBtnThere = await cdp.eval(`(() => {
      const rows = [...document.querySelectorAll('.doc-table .el-table__body .el-table__row')]
      const row = rows.find((r) => ((r.innerText) || '').includes(${q(srcName)}))
      return row ? !!row.querySelector('.btn-doc-delete') : null
    })()`)
    check('G5 ★ 只读账号看不到「删除」按钮（显示「只读」占位）', deleteBtnThere === false, `存在=${deleteBtnThere}`)

    const reindexBtnThere = await cdp.eval(`(() => {
      const rows = [...document.querySelectorAll('.doc-table .el-table__body .el-table__row')]
      const row = rows.find((r) => ((r.innerText) || '').includes(${q(srcName)}))
      return row ? !!row.querySelector('.btn-doc-reindex') : null
    })()`)
    check('G5+ ★ 只读账号也看不到「重建索引」（同样要 WRITE）', reindexBtnThere === false,
      `存在=${reindexBtnThere}`)

    // ★ 这条永远不许删：按钮藏起来只是界面提示，闸门在后端。
    // 少了它，"G5 通过"就变成了"界面巧合"，而不是"越权被拒"。
    const docId = await cdp.eval(`(async () => {
      const r = await fetch('/api/doc?kbId=${kbId}&pageNum=1&pageSize=10', {
        headers: { Authorization: 'Bearer ' + (sessionStorage.getItem('kb_token') || '') },
      })
      const j = await r.json()
      const row = (j.data && j.data.list || []).find((d) => (d.fileName || '').includes(${q(srcName)}))
      return row ? String(row.id) : ''
    })()`)
    check('G6 拿到该文档 id 用于越权验证', !!docId, `docId=${docId}`)

    if (docId) {
      const denied = await api(cdp, 'DELETE', `/api/doc/${docId}`)
      check(
        'G7 ★★ 绕过按钮直打删除接口仍然被拒（10003）',
        denied.body?.code === 10003,
        `HTTP ${denied.status} code=${denied.body?.code} ${denied.body?.message || ''}`,
      )
    }
    await shot(cdp, 'ui_doc_3_readonly.png')

    /* ===== H 用回管理员：删文档 ===== */

    await login(cdp, ADMIN_USER, ADMIN_PASS)
    await cdp.navigate(`${new URL(START).origin}/docs?kbId=${kbId}`)
    await sleep(2000)

    await cdp.eval(clickRowButton(srcName, '.btn-doc-delete'))
    const boxOpen = await waitFor(cdp, visibleExpr('.el-message-box'), 5000, '删除确认框')
    check('H1 删文档弹了确认框', boxOpen)

    // 文案要与实现一致：kb-ai 的 /ai/purge 早已落地，删除会同步清切片，
    // 不能再吓唬用户"向量清不掉、还会被检索到"。
    const deleteCopy = await cdp.eval(`(() => {
      const m = document.querySelector('.el-message-box__message')
      return m ? (m.innerText || '').replace(/\\s+/g, ' ').trim() : ''
    })()`)
    check(
      'H1+ 删除确认文案与实现一致（切片会清，不再说"清不掉"）',
      deleteCopy.includes('切片') && !deleteCopy.includes('清不掉') &&
        !deleteCopy.includes('还没有删除接口'),
      deleteCopy,
    )

    await cdp.eval(`(() => {
      const b = document.querySelector('.el-message-box__btns .el-button--primary')
      if (b) b.click()
      return true
    })()`)
    const gone = await waitFor(cdp, `${rowIndexOf(srcName)} < 0`, 10000, '该行消失')
    check('H2 删除后表格里不再有它', gone)
    await shot(cdp, 'ui_doc_4_deleted.png')
  } finally {
    /* ===== I 清理：不管中间挂在哪，测试库必须删掉 ===== */
    try {
      if (createdKb) {
        // 中途可能停在 zhangsan 那个身份上（G 组之后），而删库要 MANAGE。
        // 先尝试换回管理员；换不回来就让这次删除失败并在输出里看见 ——
        // **不要**用 `catch {}` 把"没删掉"伪装成干净。
        try {
          await login(cdp, ADMIN_USER, ADMIN_PASS)
        } catch {
          /* 浏览器已经坏了，下面的删除会自己报 code */
        }
        const del = await api(cdp, 'DELETE', `/api/kb/${kbId}?force=true`)
        check('I1 测试库已级联删除', del.body?.code === 0, `code=${del.body?.code}`)
      }
      // 接口删是逻辑删除，行还留在表里 —— 不物理清掉会让 kb_crud.py / kb_authorize.py
      // 那条"三张表回到 0 行"开始报红（原因见 purgeRows 的注释）。
      purgeRows()
    } catch (e) {
      log('   [清理失败] ' + (e && e.message))
    }
    await cdp.close()
  }
}

main()
  .then(() => process.exit(finish()))
  .catch((e) => {
    log('\n脚本异常：' + (e && e.stack ? e.stack : e))
    process.exit(finish() || 1)
  })
