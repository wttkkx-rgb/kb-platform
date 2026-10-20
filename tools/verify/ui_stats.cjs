/**
 * 浏览器真机验证：统计看板 `/stats`（文档 §3.3.6）。
 *
 * 这一页的风险几乎全在**字段语义**上，而不是"接口通不通"（`kb_stats.py` 已经 48 条验过了）：
 * 比率是 0~1 的小数还是百分比、`docCoverage` 到底看不看时间窗口、
 * 分母为 0 时该显示 `0%` 还是 `—`。这些写错了**不会报错**，只会显示成错的数字，
 * 而错数字比白屏更难发现 —— 用户会拿它做决策。
 *
 * 所以要验的是：**页面上那个字 = 接口返回的值 ×100 = 库里那几行的真实统计**。
 * 三方对齐才算过。
 *
 * ★ 夹具怎么造：直接往 `ai_retrieval_log` 插 3 行（id 9901xxx 段）。
 *   不走 `#37` 回调，因为这一步要验的是"展示层会不会算错"，不是回调链路
 *   （后者 `internal_gate.py` 的 E 组已经钉了）。插的行**必须带 `kb_id`** ——
 *   `kb_id IS NULL` 的行不计入任何按库统计（§3.3.6 的刻意设计），插漏了会看到
 *   "接口返 0 但库里有行"这种自相矛盾的现场。
 *
 * ★ 自建自清：建库 → 插日志 → 验 → **删日志 → 验空态 → 删库**。
 *   顺序不能反：空态要用"删掉日志之后"的状态，而库还要留着给空态用。
 *
 * 跑法（要后端 8081 + Vite 5173；mysql 客户端拿不到时 B/C 组 SKIP）：
 *   node tools/verify/ui_stats.cjs
 */
const fs = require('node:fs')
const path = require('node:path')
const { spawnSync } = require('node:child_process')
const { launch, sleep, createChecker } = require('./lib/cdp')

const START = process.env.KB_APP || 'http://127.0.0.1:5173/login'
const ADMIN_USER = process.env.KB_ADMIN_USER || 'admin'
const ADMIN_PASS = process.env.KB_ADMIN_PASS || 'admin123456'

const KB_NAME = process.env.KB_STATS_KB || '界面验证统计库'
const KB_CODE = process.env.KB_STATS_KB_CODE || 'kbstatui'

const MYSQL = process.env.KB_MYSQL || 'D:/MySQL/Server/bin/mysql.exe'
const DB = process.env.KB_DB || 'kb_platform'
const DB_USER = process.env.KB_DB_USER || 'root'
const DB_PASS = process.env.KB_DB_PASS || '1234'

const TRACE_PREFIX = 'ui-stats-'
const LOG_IDS = [9901001, 9901002, 9901003]

const SHOT_DIR = process.env.KB_SHOT_DIR || path.join(__dirname, '.out')

const { check, log, finish } = createChecker()
const q = (s) => JSON.stringify(s)

/* ---------------- 直连库 ---------------- */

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
    log('   [mysql] ' + (err || '执行失败').trim().slice(0, 300))
    return null
  }
  return (r.stdout || '').trim()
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
    try { j = await r.json() } catch (e) { /* 非 JSON */ }
    return { status: r.status, body: j }
  })()`)
}

/** 某张卡片的数值文本（去掉空白，`800` + `ms` 会拼成 `800ms`） */
const cardText = (cls) => `(() => {
  const e = document.querySelector(${q(cls)})
  return e ? (e.innerText || '').replace(/\\s+/g, '') : ''
})()`

const rowCount = (tableCls) =>
  `document.querySelectorAll(${q(tableCls)} + ' .el-table__body .el-table__row').length`

function shot(cdp, name) {
  return cdp.screenshot(path.join(SHOT_DIR, name)).catch(() => null)
}

/** 点某个预设窗口按钮（按文字找，避免依赖顺序） */
const clickPreset = (text) => `(() => {
  const b = [...document.querySelectorAll('.btn-preset')].find((x) => (x.innerText || '').includes(${q(text)}))
  if (!b) return false
  b.click()
  return true
})()`

/* ---------------- 主流程 ---------------- */

let kbId = ''
let createdKb = false
let inserted = false

async function main() {
  fs.mkdirSync(SHOT_DIR, { recursive: true })

  const cdp = await launch({ url: START })
  try {
    /* ===== A 登录与入口 ===== */

    const where = await login(cdp, ADMIN_USER, ADMIN_PASS)
    check('A1 admin 登录后离开 /login', where !== '/login', `pathname=${where}`)

    check('A2 侧边栏有「统计看板」入口', await cdp.exists('.menu-stats'))

    await cdp.click('.menu-stats')
    await sleep(1800)
    const onStats = await cdp.eval('location.pathname')
    check('A3 点菜单进到 /stats', onStats === '/stats', `pathname=${onStats}`)

    const titleOk = await cdp.eval(
      `(() => { const h = document.querySelector('.stats-view .title'); return h ? h.innerText.trim() : '' })()`,
    )
    check('A4 页面标题是「统计看板」', titleOk === '统计看板', `title=${titleOk}`)

    const cardsOk = await waitFor(
      cdp,
      `['.metric-doc-coverage', '.metric-hit-rate', '.metric-reject-rate', '.metric-latency']
         .every((s) => !!document.querySelector(s + ' .card-value'))`,
      8000,
      '四张指标卡',
    )
    check('A5 四张指标卡都渲染了', cardsOk)

    /* ===== B 夹具：一个库 + 三行检索日志 ===== */

    // 先清一次自己可能残留的夹具：上一轮要是崩在写入之后、清理之前，
    // 同 id 会让这次的 INSERT 撞主键，报出来的却是"mysql 执行失败"这种不像原因的原因。
    if (sqlReady()) {
      sql(`DELETE FROM ai_retrieval_log WHERE trace_id LIKE '${TRACE_PREFIX}%'`)
    }

    const existed = await api(cdp, 'GET', `/api/kb?keyword=${encodeURIComponent(KB_NAME)}&pageNum=1&pageSize=10`)
    if ((existed.body?.data?.list || []).some((k) => k.name === KB_NAME)) {
      check('B1 测试库不存在（残留了就先手工清掉再跑）', false, `已存在「${KB_NAME}」`)
      return
    }
    check('B1 测试库不存在', true)

    const created = await api(cdp, 'POST', '/api/kb', {
      name: KB_NAME,
      code: KB_CODE,
      visibility: 'PRIVATE',
      description: 'ui_stats.cjs 自建自清',
    })
    kbId = String(created.body?.data?.id || '')
    createdKb = !!kbId
    check('B2 建库成功', !!kbId, `code=${created.body?.code} kbId=${kbId}`)
    if (!kbId) return

    if (!sqlReady()) {
      log('SKIP  B3~C 组：拿不到 mysql 客户端（KB_MYSQL 指向 mysql.exe）')
      return
    }

    // 2 条命中、1 条拒答；延迟 1200/800/400 → 均值 800、P95（nearest-rank）= 1200
    const ins = sql(
      'INSERT INTO ai_retrieval_log (id, trace_id, question, hit, rejected, latency_ms, kb_id, created_at) VALUES ' +
        `(${LOG_IDS[0]}, '${TRACE_PREFIX}1', '年假怎么申请', 1, 0, 1200, ${kbId}, NOW(3)), ` +
        `(${LOG_IDS[1]}, '${TRACE_PREFIX}2', '报销流程是什么', 1, 0, 800, ${kbId}, NOW(3)), ` +
        `(${LOG_IDS[2]}, '${TRACE_PREFIX}3', '今天天气怎么样', 0, 1, 400, ${kbId}, NOW(3))`,
    )
    inserted = ins !== null
    const cnt = inserted
      ? sql(`SELECT COUNT(*) FROM ai_retrieval_log WHERE trace_id LIKE '${TRACE_PREFIX}%'`)
      : null
    check('B3 三行检索日志已插入真库（带 kb_id）', cnt === '3', `count=${cnt}`)

    /* ===== C 数字对齐：页面 = 接口 = 库 ===== */

    await cdp.navigate(`${new URL(START).origin}/stats?kbId=${kbId}`)
    await sleep(2200)

    const raw = await api(cdp, 'GET', `/api/kb/stats?kbId=${kbId}`)
    const d = raw.body?.data || {}
    check('C1 接口本身返回成功', raw.body?.code === 0, `code=${raw.body?.code}`)

    const hitText = await cdp.eval(cardText('.metric-hit-rate'))
    const rejectText = await cdp.eval(cardText('.metric-reject-rate'))
    const latText = await cdp.eval(cardText('.metric-latency'))
    const docText = await cdp.eval(cardText('.metric-doc-coverage'))

    check(
      'C2 命中率：页面 = 接口 2/3',
      Math.abs((d.hitRate ?? -1) - 0.6667) < 1e-6 && hitText.includes('66.7'),
      `接口=${d.hitRate} 页面=${hitText}`,
    )
    check(
      'C3 拒答率：页面 = 接口 1/3',
      Math.abs((d.rejectRate ?? -1) - 0.3333) < 1e-6 && rejectText.includes('33.3'),
      `接口=${d.rejectRate} 页面=${rejectText}`,
    )
    check(
      'C4 平均延迟 800 与 P95 1200（与库里那三行 1200/800/400 对得上）',
      d.avgLatencyMs === 800 && d.p95LatencyMs === 1200 && latText.includes('800') && latText.includes('1200'),
      `接口 avg=${d.avgLatencyMs} p95=${d.p95LatencyMs} 页面=${latText}`,
    )
    // 这个库一篇文档都没有 → docCoverage 的分母是 0，后端返回 0。
    // 页面显示 0.0%（不是空、不是 NaN）—— "0% 也可能是没文档"这层歧义在页面底部写明了。
    check(
      'C5 文档就绪率：没有文档时显示 0.0%（不是 NaN / 空白）',
      d.docCoverage === 0 && docText.includes('0.0%'),
      `接口=${d.docCoverage} 页面=${docText}`,
    )

    const trendRows = await cdp.eval(rowCount('.trend-table'))
    check('C6 按天明细默认 7 行（窗口内按天补零）', trendRows === 7, `rows=${trendRows}`)

    const todayCount = await cdp.eval(`(() => {
      const rows = [...document.querySelectorAll('.trend-table .el-table__body .el-table__row')]
      const last = rows[rows.length - 1]
      if (!last) return ''
      const cells = [...last.querySelectorAll('td')]
      return cells.length > 1 ? (cells[1].innerText || '').trim() : ''
    })()`)
    check('C7 今天那一行的请求数是 3', todayCount === '3', `requestCount=${todayCount}`)

    const topRows = await cdp.eval(rowCount('.top-table'))
    const noHit = await cdp.eval(
      `document.querySelectorAll('.top-table .el-tag--danger').length`,
    )
    check('C8 高频问题 3 行', topRows === 3, `rows=${topRows}`)
    check('C9 其中 1 行标成「没召回」', noHit === 1, `dangerTags=${noHit}`)
    await shot(cdp, 'ui_stats_1_with_data.png')

    /* ===== D 窗口切换 ===== */

    const docBefore = docText
    await cdp.eval(clickPreset('30'))
    await sleep(1800)

    const trendRows30 = await cdp.eval(rowCount('.trend-table'))
    check('D1 「近 30 天」后按天明细变成 30 行', trendRows30 === 30, `rows=${trendRows30}`)

    const sum30 = await cdp.eval(`(() => {
      const rows = [...document.querySelectorAll('.trend-table .el-table__body .el-table__row')]
      return rows.reduce((s, r) => {
        const cells = [...r.querySelectorAll('td')]
        return s + (Number((cells[1] || {}).innerText) || 0)
      }, 0)
    })()`)
    check('D2 30 天窗口内请求总数仍是 3（数据都在今天）', sum30 === 3, `sum=${sum30}`)

    const docAfter = await cdp.eval(cardText('.metric-doc-coverage'))
    // ⚠️ **这条区分度不高**：该库没有文档，换窗口前后都是 `0.0%`。
    // 它只能证明"没变成 NaN/空白"，真正的语义（docCoverage 与窗口无关）
    // 由 `kb_stats.py` 的 E 组用"READY 篇数 / 未删篇数"重算来钉住。
    check(
      'D3 文档就绪率不随窗口变化（弱断言，见注释）',
      docBefore === docAfter,
      `${docBefore} -> ${docAfter}`,
    )

    /* ===== E 空态：删掉三行日志再看 ===== */

    if (inserted) {
      sql(`DELETE FROM ai_retrieval_log WHERE trace_id LIKE '${TRACE_PREFIX}%'`)
      const left = sql(`SELECT COUNT(*) FROM ai_retrieval_log WHERE trace_id LIKE '${TRACE_PREFIX}%'`)
      check('E1 夹具日志已删干净', left === '0', `count=${left}`)
    }

    await cdp.eval(clickPreset('7'))
    await sleep(1800)

    const hitEmpty = await cdp.eval(cardText('.metric-hit-rate'))
    check('E2 没有数据时命中率显示 0.0%（不是空白/NaN）', hitEmpty.includes('0.0%'), `页面=${hitEmpty}`)

    const topEmpty = await cdp.eval(`(() => {
      const e = document.querySelector('.top-table .el-table__empty-block')
      return e ? (e.innerText || '').trim() : ''
    })()`)
    check(
      'E3 高频问题表显示空态文案（不是一直转圈）',
      topEmpty.includes('没有提问记录'),
      topEmpty.slice(0, 60),
    )
    check('E4 空态下高频问题 0 行', (await cdp.eval(rowCount('.top-table'))) === 0)
    await shot(cdp, 'ui_stats_2_empty.png')
  } finally {
    /* ===== F 清理 ===== */
    try {
      if (inserted) {
        sql(`DELETE FROM ai_retrieval_log WHERE trace_id LIKE '${TRACE_PREFIX}%'`)
      }
      if (createdKb) {
        try {
          await login(cdp, ADMIN_USER, ADMIN_PASS)
        } catch {
          /* 浏览器坏了就让下面的删除自己报 code */
        }
        const del = await api(cdp, 'DELETE', `/api/kb/${kbId}?force=true`)
        check('F1 测试库已级联删除', del.body?.code === 0, `code=${del.body?.code}`)
        // 逻辑删除（deleted=1）行还在表里，再物理清一遍。不这么做，每跑一次就积
        // 一行 kb_info，而 kb_crud.py / kb_authorize.py 收尾用的是**全表计数**
        // （SELECT COUNT(*) 不带 WHERE）—— 跑到几轮之后它们会开始报"没清干净"，
        // 看着像后端删除坏了，其实是这里漏了（2026-10-20 实测积了 10 行）。
        // 条件写死：code 精确匹配 + deleted=1，绝不按名字前缀删。
        const rows = sql(`SELECT id FROM kb_info WHERE code = '${KB_CODE}' AND deleted = 1`)
        const ids = (rows || '').split('\n').map((s) => s.trim()).filter(Boolean).join(',')
        if (ids) {
          sql(`DELETE FROM kb_grant WHERE kb_id IN (${ids})`)
          sql(`DELETE FROM kb_doc WHERE kb_id IN (${ids})`)
          sql(`DELETE FROM kb_info WHERE id IN (${ids})`)
          log(`   [清理] 物理清掉 code=${KB_CODE} 的 ${ids.split(',').length} 行`)
        }
      }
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
