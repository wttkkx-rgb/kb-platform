import { ElMessage } from 'element-plus'
import http from './http'

/**
 * 接口清单，方法与路径**严格对齐** `docs/项目二_Java后端接口与工程结构规划.md` 第 2.1 节。
 *
 * 后端**已实现**的（截至 2026-10-16）：
 *   - `/api/health`（自检，免鉴权）
 *   - `/api/auth/**`（登录 / 退出 / 当前用户 / 自助改密）
 *   - `/api/depts/**`（树读接口登录即可；新建需 KB_ADMIN）
 *   - `/api/users/**`（**整块**都要 KB_ADMIN，见 UserController 的类级 @PreAuthorize）
 *   - `/api/kb/**`（列表/详情/新建/编辑/删除 + 授权三件套 + `GET /api/kb/stats` 统计看板）
 *     ⚠️ **没有 move/移动接口**，文档里也没有 —— 知识库没有父子层级，
 *        `KbUpdateReq` 里没有 parentId。别照着"目录树"的直觉去加。
 *   - `/api/doc/**`（列表/详情/状态 ETag/删除/重建索引；上传与下载地址卡对象存储，**不占位**）
 *   - `/api/chat/**` + `/api/ai/retrieve`（会话四件套 + 检索调试）
 *   - `/api/user/ai-config/**`（每用户自己的 API Key 与模型选择，见下面 aiConfigApi）
 *
 * **还没写的是** `/api/ai/chat`（§3.6.5 的 SSE 问答，调它拿 404 + `code=10004`）。
 * 页面里对这种要有明确提示，别把"后端没实现"显示成"系统错误"，否则排查方向会跑偏。
 * （`kb-ai` 那个 Python 服务本身也还没建，所以就算 Java 侧透传就位也答不了。
 *   前端统计页同样还没做，但 `GET /api/kb/stats` 后端是通的。）
 *
 * 另外注意：**404 只在"已登录"时才看得到**。未登录访问这些路径会先被安全链
 * 拦成 HTTP 401 + `code=10002`（安全层在 Spring MVC 之前），
 * 拿 401 要先查登录态，别急着怀疑接口。
 */

/* ---------- 认证 /api/auth（文档 3.1） ---------- */
export const authApi = {
  /** POST /api/auth/login  body: { username, password } -> { token, expiresIn, user } */
  login: (data) => http.post('/api/auth/login', data),
  /** POST /api/auth/logout -> null */
  logout: () => http.post('/api/auth/logout'),
  /** GET /api/auth/me -> { id, username, nickname, deptId, deptName, roles[], accessibleKbIds[] } */
  me: () => http.get('/api/auth/me'),

  /**
   * PUT /api/auth/password  body: { oldPassword, newPassword }  —— 自助改密（要原密码）
   *
   * ⚠️ 200 返回之后**本次请求用的这个 token 也已经作废了**（后端会拉黑该用户的全部 token）。
   * 调用方必须清掉本地 token 并跳登录页，否则用户接着点任何一个按钮都会拿到 401，
   * 看起来像"系统莫名其妙把我踢了"。
   */
  changePassword: (data) => http.put('/api/auth/password', data),
}

/* ---------- 部门 / 用户 /api/depts /api/users（文档 3.2） ---------- */
export const deptApi = {
  /** GET /api/depts/tree —— 授权页与用户表单的选择器数据源。**登录即可读**，全量不分页 */
  tree: () => http.get('/api/depts/tree'),
  /** POST /api/depts  body: { name, parentId, sort }；根部门 parentId 传字符串 "0" */
  create: (data) => http.post('/api/depts', data),
}

export const userApi = {
  /** GET /api/users  params: { keyword, deptId, status, pageNum, pageSize }；deptId 含子部门 */
  page: (params) => http.get('/api/users', { params }),
  /** POST /api/users  body: { username, nickname, password, deptId, roles[] } */
  create: (data) => http.post('/api/users', data),
  /** PUT /api/users/{id}  body: { nickname?, deptId?, roles?, status? } —— 只更新传了的字段 */
  update: (id, data) => http.put(`/api/users/${id}`, data),
  /** DELETE /api/users/{id} —— 禁用（停用，不物理删）。改自己会被后端拒绝 */
  remove: (id) => http.delete(`/api/users/${id}`),

  /**
   * PUT /api/users/{id}/password  body: { newPassword } —— 管理员重置**他人**密码。
   * 不需要原密码，所以后端**直接拒绝用来改自己**（防"偷到管理员 token 就改掉管理员密码"）；
   * 改自己必须走 authApi.changePassword 并出示原密码。
   */
  resetPassword: (id, data) => http.put(`/api/users/${id}/password`, data),

  // 注意：后端**没有** GET /api/users/{id}。编辑弹窗直接用列表行里的数据，
  // 不要写一个调不通的 detail 方法出来。
}

/* ---------- 知识库 /api/kb（文档 3.3） ---------- */
export const kbApi = {
  /** GET /api/kb  params: { keyword, visibility, pageNum, pageSize }
   *  只返回**当前用户有权访问**的库（owner ∪ INTERNAL ∪ USER 授权 ∪ DEPT 授权）。
   *  列表项里带 `myPermLevel`（READ/WRITE/MANAGE）= 当前人对这个库的有效权限，
   *  由后端按「创建人 → MANAGE；命中授权 → 该条 perm_level；INTERNAL → READ；
   *  多条取最高」算好下发，前端**不要**自己再推算一遍（口径分叉必然不一致）。 */
  page: (params) => http.get('/api/kb', { params }),
  /** GET /api/kb/{id} —— 需该库 READ；比列表项多出 chunkSize 等切片参数 */
  detail: (id) => http.get(`/api/kb/${id}`),
  /** POST /api/kb —— 任何登录用户都能建，建出来归自己 */
  create: (data) => http.post('/api/kb', data),
  /** PUT /api/kb/{id} —— 需该库 MANAGE。响应 { needReindex } 表示
   *  "切片参数真的改了、且库内还有文档"，前端要提示去重建索引 */
  update: (id, data) => http.put(`/api/kb/${id}`, data),
  /**
   * DELETE /api/kb/{id} —— 需该库 MANAGE。
   * `force=false`（默认）：库内还有文档时返回业务码 `20002`「知识库下仍有文档，禁止删除」，
   * 什么都不删。所以前端不该先查 docCount 再决定 —— 那个计数可能已经过期，
   * 直接让后端拒、再弹"要不要级联删除"的二次确认才是可靠顺序。
   * `force=true`：级联删除。**元数据、磁盘原始文件与 Python 侧的切片/向量都会清理**
   * （文件与切片都走 `AfterCommit`，事务真的提交之后才动 —— 删了撤不回）。
   * 切片清理调 kb-ai 的 `POST /ai/purge`（§4.6），失败只记 ERROR、不回滚删除，
   * 必要时可重跑同一删除动作（purge 幂等）。
   *
   * @param {boolean} silent 只作用于「HTTP 200 + 业务码非 0」这条路径 ——
   *   两段式删除第一次探测必须传 true，否则 20002 会先弹一条红色错误提示。
   */
  remove: (id, force = false, silent = false) =>
    http.delete(`/api/kb/${id}`, { params: { force }, silent }),
}

/* ---------- 授权 /api/kb/{id}/authorize（文档 3.4） ---------- */
export const grantApi = {
  /**
   * GET /api/kb/{id}/authorize  params: { subjectType, pageNum, pageSize } —— 分页返回名单。
   * 只要该库 READ 权限就能读，而 INTERNAL 库的 READ 是人人都有 → 全员可读的库，
   * 它这份名单对全体登录用户可见（§3.4.2 的规定，不是漏洞）。
   * `subjectType` 不传/空串 = 不过滤（后端 KbGrantQuery 的 @Pattern 特意放行了空串）。
   */
  list: (kbId, params) => http.get(`/api/kb/${kbId}/authorize`, { params }),
  /** 批量授权给部门/用户 */
  grant: (kbId, data) => http.post(`/api/kb/${kbId}/authorize`, data),
  revoke: (kbId, grantId) => http.delete(`/api/kb/${kbId}/authorize/${grantId}`),
}

/* ---------- 文档 /api/doc（文档 3.5） ---------- */

/**
 * `responseType: 'blob'` 让**错误响应体也变成 Blob** —— `http.js` 里
 * `body?.message` 一律是 undefined（Blob 上没有这个属性），
 * 只能退化成按 HTTP 状态给的通用中文。这里补一次解析，把后端原文捞回来。
 */
async function readBlobJson(blob) {
  if (!(blob instanceof Blob)) return null
  try {
    return JSON.parse(await blob.text())
  } catch {
    return null
  }
}

export const docApi = {
  /**
   * 文档列表（§3.5.5）。`kbId` 不传 = "当前用户能看到的全部库"。
   *
   * 列表项**没有 `myPermLevel`** —— 它只说明"这条文档我能看见"。
   * 要知道自己能不能删/重试，得拿 `kbId` 去知识库列表里查那个库的权限
   * （见 DocListView 的 `permOf`）。别在文档行上找一个不存在的字段。
   */
  page: (params) => http.get('/api/doc', { params }),

  /** 详情（§3.5.6）。比列表项多 indexVersion / pageCount / ocr / headingPathCount / tags / extraMeta */
  detail: (id) => http.get(`/api/doc/${id}`),

  /**
   * 上传（§3.5.1，multipart）。表单字段固定 `kbId` + `file`，可选 `title` / `tags` / `extraMeta`。
   *
   * ⚠️ **不要自己设 `Content-Type`**。交给 axios 按 FormData 判定，它会补上带
   * `boundary=...` 的完整头；手写 `'multipart/form-data'` 少了 boundary，
   * 服务端解析不出任何字段，报的还是"缺少 kbId"这种看不出根因的错。
   *
   * ⚠️ 上限是**两层**：容器层 50MB（`max-request-size` 52MB）+ 业务层
   * `kb.storage.max-file-size`。超限是 `30002`，而**请求根本没进业务代码** ——
   * 所以那条错误里不会有 traceId 对应的业务日志，别拿 traceId 去 grep 业务包。
   *
   * 响应 `status` 恒为 PENDING，**不能当"解析完了"**，必须轮询 status。
   * 失败（`50002`）时那条记录已被撤回，正确动作是提示重传，
   * 不是去列表里找它。
   */
  upload: (formData, onProgress, options = {}) =>
    http.post('/api/doc/upload', formData, {
      timeout: 120000,
      // 上传弹窗自己处理「重复文件提醒」（30006 要弹确认框，而不是默认的红 toast），
      // 所以那个场景传 silent: true；也有对数场景用默认弹。
      silent: options.silent === true,
      onUploadProgress: (e) => {
        if (!onProgress) return
        onProgress(e.total ? Math.round((e.loaded / e.total) * 100) : 0)
      },
    }),

  /**
   * 轮询解析/向量化状态（§3.5.7）。建议 **2 秒一次**，`finished === true` 后停止。
   *
   * ⚠️ **不要自己往这个请求上挂 `If-None-Match`**，也不要在页面上判 304。
   * 304 落在 axios 的 `validateStatus`（默认只认 2xx）之外会被当成错误弹提示。
   * 正确做法是什么都不做：`ETag` 交给浏览器，命中 304 时它会把缓存的 200
   * 透明地交给 JS，带宽一样省下来了，而 JS 永远看不到 304。
   */
  status: (id) => http.get(`/api/doc/${id}/status`),

  /** 删除（§3.5.8）。需该库 WRITE；文档处于非终态时 `30003`，**没有 force 旁路** */
  remove: (id) => http.delete(`/api/doc/${id}`),

  /**
   * 下载原始文件（§3.5.10）。**拿的是字节流，不是预签名 URL**（后端那个
   * 方法名虽然叫 downloadUrl，实际一直在流字节；契约 §3.5.10 原本写"返回 URL"，
   * 但本机没有对象存储，给浏览器一个 `file://` 地址它打不开）。
   *
   * 为什么必须 `responseType: 'blob'` 而不是 `window.open('/api/doc/1/download')`：
   * JWT 在 `Authorization` 头里，浏览器原生导航带不上 → 先被安全链拦成 401，
   * 用户看到的是一个空白页，还以为是文件坏了。
   *
   * 这里挡住两种**看不见的失败**：
   *   1. 真 HTTP 错误（10003/10004）：错误体是 Blob，拦截器读不到 message → 补解析。
   *   2. 后端把业务失败写成 **HTTP 200 + JSON**（`ResultCode` 里不少码的 httpStatus
   *      就是 200）：拦截器看 Blob 里没有 `code` 字段，会**当成成功原样返回** ——
   *      结果是存下一个名叫 `xxx.docx` 的 JSON 文件。所以必须查 `blob.type`。
   *
   * @returns {Promise<Blob>} 调用方负责 `createObjectURL` ↔ `revokeObjectURL` 成对使用
   */
  download: async (id) => {
    let blob
    try {
      blob = await http.get(`/api/doc/${id}/download`, {
        responseType: 'blob',
        timeout: 120000,
      })
    } catch (e) {
      const payload = await readBlobJson(e?.response?.data)
      if (payload?.message) {
        // 拦截器已经用 HTTP 状态对应的通用中文弹过一条 toast 了，
        // 这里只把**后端原文**补进错误对象，供页面做更准确的说明，
        // 不再弹第二条 —— 用户不需要同一件事看两遍。
        e.displayMessage = payload.message
        e.code = payload.code
      }
      throw e
    }

    if (!(blob instanceof Blob) || (blob.type || '').includes('json')) {
      const payload = await readBlobJson(blob)
      const message = payload?.message || '下载失败：服务端返回的不是文件'
      // 这条错误拦截器**永远不会弹**（它走的是成功分支），所以由发现者报告。
      ElMessage.error(message)
      throw Object.assign(new Error(message), payload || {}, {
        displayMessage: message,
        code: payload?.code,
      })
    }
    return blob
  },

  /**
   * 在线预览（§3.5.12，2026-10-25 新增）。需所属库 READ 权限。
   *
   * 返回 `{ docId, fileName, fileType, mode, content, truncated, size }`：
   *  - `mode = text`：txt / md / docx 的正文已抽好，直接渲染 `content`；
   *  - `mode = pdf`：后端只给标记，调用方拿 {@link docApi.download} 的字节
   *    造 Blob URL 交给浏览器渲染（`window.open` 带不上 JWT，见下载那段注释）；
   *  - `mode = unsupported`：提示下载查看，别硬渲染。
   *
   * `truncated = true` 表示只回了前 20 万字符，必须把"内容不完整"显示给用户。
   */
  preview: (id) => http.get(`/api/doc/${id}/preview`),

  /**
   * 分片上传三件套（§3.5.2~3.5.4）。**2026-10 已是完整实现**，不是占位：
   * `init` 建会话 → `PUT chunk` 可断点续传 → `complete` 合并并投递解析。
   * 真机覆盖见 `doc_multipart.py`（29 条，含断点续传与暂存区核对）。
   * 页面目前仍走直传；这组方法留给大文件入口，别当"未实现"删掉。
   */
  initChunkedUpload: (data) => http.post('/api/doc/upload/init', data),
  uploadChunk: (uploadId, chunkIndex, blob) => {
    const fd = new FormData()
    fd.append('chunkIndex', chunkIndex)
    fd.append('file', blob)
    return http.put(`/api/doc/upload/${uploadId}/chunk`, fd, { timeout: 120000 })
  },
  completeChunkedUpload: (uploadId, data) =>
    http.post(`/api/doc/upload/${uploadId}/complete`, data),

  /**
   * 重建索引（§3.5.9）。需该库 WRITE；非终态（PENDING/PARSING/EMBEDDING）时 `30003`。
   *
   * 2026-10-20 起后端是**完整实现**：校验 dept_id / oss_key 两样前置（缺一拒并说清，
   * V6 之前的历史文档会被要求重新上传）→ `indexVersion + 1` → **真的投递**给 kb-ai
   * 重新解析 → 旧版切片随回调清理（旧 segmentId 引用失效 `10004`）。
   * 前端按钮只对 READY/FAILED + WRITE 的行显示（DocListView#onReindex）。
   */
  reindex: (id) => http.post(`/api/doc/${id}/reindex`),

  /**
   * 单个切片原文（§3.5.11）。已实现：Java 调 Python `/ai/segment` 回查，
   * 权限同文档（需库 READ）；切片不存在或属于别的文档 → `10004`。
   */
  segment: (id, segmentId) => http.get(`/api/doc/${id}/segments/${segmentId}`),
}

/* ---------- 会话与问答 /api/chat /api/ai（文档 3.6） ---------- */
export const chatApi = {
  createSession: (data) => http.post('/api/chat/sessions', data),
  /** 会话列表（§3.6.2）。默认每页 10 条，拉全部最近会话时传 { pageNum:1, pageSize:100 } */
  sessions: (params) => http.get('/api/chat/sessions', { params }),
  messages: (sessionId) => http.get(`/api/chat/sessions/${sessionId}/messages`),
  removeSession: (sessionId) => http.delete(`/api/chat/sessions/${sessionId}`),
  /** 非流式的检索调试：直接看召回片段与相似度分数 */
  retrieve: (data) => http.post('/api/ai/retrieve', data),
  // 流式问答在 ./sse.js 的 chatStream（EventSource 不支持 POST）
}

/* ---------- 我的 AI 设置 /api/user/ai-config（2026-10-16 新增） ---------- */
export const aiConfigApi = {
  /**
   * GET /api/user/ai-config -> { provider, baseUrl, chatModel, hasApiKey, apiKeyHint, updatedAt }
   *
   * 从未配置过返回**全空的 200**，不是 404 —— 空态是正常态。
   * 响应里**没有明文 Key**，只有打码值 `apiKeyHint`（如 `sk-****3f2a`）。
   */
  get: () => http.get('/api/user/ai-config'),

  /**
   * PUT /api/user/ai-config  body: { provider, baseUrl, chatModel?, apiKey? }
   *
   * ⚠️ `apiKey` 为空（不传 / null / 空串 / 全空白）表示**不改**，不是清空。
   * 清空必须走下面的 clearApiKey。这样"只改模型名"的保存不会顺手把 Key 抹掉。
   * 也**不要**把回显的打码值当 Key 回传 —— 它会被当成新 Key 存起来（存的是星号串）。
   */
  save: (data) => http.put('/api/user/ai-config', data),

  /** DELETE /api/user/ai-config/api-key —— 只清凭据，保留地址与模型选择。幂等 */
  clearApiKey: () => http.delete('/api/user/ai-config/api-key'),

  /**
   * POST /api/user/ai-config/test  body: { baseUrl?, apiKey? }（都可省）-> 
   *   { models: string[], latencyMs, baseUrl, message }
   *
   * 后端拿这份配置去真打一次上游 `GET /models`，把可用模型清单带回来给下拉框用。
   * 两个字段都是"有值就用请求里的，空则用库里已保存的" —— 所以支持**先测再存**。
   *
   * 失败一律是业务码，会走 http.js 的 reject 分支（`e.code` / `e.displayMessage`）：
   * `40004` 凭据被上游拒 / `40005` 该地址没有 /models（≠ Key 有问题！）/ 
   * `40002` 不通或上游 5xx / `40001` 超时 / `40006` 还没配。
   */
  test: (data) => http.post('/api/user/ai-config/test', data),
}

/* ---------- 统计看板 /api/kb/stats（文档 3.3.6，2026-10-19 接入前端） ---------- */

/**
 * 这个接口的字段语义有几处**反直觉**，页面写错了不会报错、只会显示成错的数字：
 *
 * - `docCoverage / hitRate / rejectRate` 都是 **0~1 的小数**，不是百分比
 *   （后端统一"四舍五入到 4 位小数"）。要显示就自己 ×100。
 * - **`docCoverage` 与时间窗口无关**：它算的是"当前有多少文档是 READY"，
 *   不是"这段时间里处理了多少"。所以换窗口时它不动是**对的**，别当成 bug 去"修"。
 *   真正按窗口算的是 `hitRate / rejectRate / avgLatencyMs / p95LatencyMs / trend / topQueries`。
 * - **范围永远是"我能看见的库"**：`kbId` 只是在这个范围里再收窄一次。
 *   传一个无权访问的 `kbId` 拿到的是 `10003`（不是空数据）—— 空数据会让前端
 *   分不清"这个库真没数据"和"我没权限"。
 * - **没有任何可见库时是 `200` + 全 0 + 补零的 trend**，不是错误。
 *   `docCoverage` 的分母为 0 时后端返回 `0` 而不是 `NaN`，所以页面上要把它显示成
 *   "—/暂无文档"而不是"0%"（0% 会被读成"有文档但一篇没就绪"）。
 */
export const statsApi = {
  /**
   * GET /api/kb/stats  params: { kbId?, from?, to? }
   * `from` / `to` 是 `yyyy-MM-dd`，**`to` 含当天**；都不传 = 近 7 天。
   */
  get: (params) => http.get('/api/kb/stats', { params }),
}

/* ---------- 骨架自检 ---------- */
export const healthApi = {
  /** GET /api/health —— 免鉴权的存活探针，用来验证前后端接通 */
  check: () => http.get('/api/health'),
  /** 容器与数据库真实健康状态（后端没起时这个请求本身就会失败） */
  actuator: () => http.get('/actuator/health'),
}
