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
   * `force=true`：级联删除，**目前只覆盖数据库**（对象存储里的原文件、向量库里的切片
   * 都还没接），确认文案必须把这件事说清楚，否则用户以为文件也没了。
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
export const docApi = {
  page: (params) => http.get('/api/doc', { params }),
  detail: (id) => http.get(`/api/doc/${id}`),

  /** 小文件直传（≤10MB）。@param {(percent:number)=>void} onProgress */
  upload: (formData, onProgress) =>
    http.post('/api/doc/upload', formData, {
      headers: { 'Content-Type': 'multipart/form-data' },
      timeout: 120000,
      onUploadProgress: (e) => {
        if (!onProgress) return
        onProgress(e.total ? Math.round((e.loaded / e.total) * 100) : 0)
      },
    }),

  /** 大文件分片上传：init（含秒传/续传判定）→ chunk × N → complete */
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
   * 轮询解析/向量化状态。文档建议 **2 秒一次**，`READY`/`FAILED` 后停止。
   * 后端为此做了 Redis 5s 缓存并支持 `If-None-Match`：状态没变会返回 HTTP 304，
   * 304 会走到响应拦截器的错误分支（没有 body），调用方要把它当作"无变化"处理。
   */
  status: (id) => http.get(`/api/doc/${id}/status`),

  remove: (id) => http.delete(`/api/doc/${id}`),
  reindex: (id) => http.post(`/api/doc/${id}/reindex`),
  /** 原始文件预签名下载地址 */
  downloadUrl: (id) => http.get(`/api/doc/${id}/download`),
  /** 单个切片原文，供引用溯源跳转 */
  segment: (id, segmentId) => http.get(`/api/doc/${id}/segments/${segmentId}`),
}

/* ---------- 会话与问答 /api/chat /api/ai（文档 3.6） ---------- */
export const chatApi = {
  createSession: (data) => http.post('/api/chat/sessions', data),
  sessions: () => http.get('/api/chat/sessions'),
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

/* ---------- 骨架自检 ---------- */
export const healthApi = {
  /** GET /api/health —— 免鉴权的存活探针，用来验证前后端接通 */
  check: () => http.get('/api/health'),
  /** 容器与数据库真实健康状态（后端没起时这个请求本身就会失败） */
  actuator: () => http.get('/actuator/health'),
}
