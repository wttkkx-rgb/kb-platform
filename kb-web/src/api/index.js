import http from './http'

/**
 * 接口清单，方法与路径**严格对齐** `docs/项目二_Java后端接口与工程结构规划.md` 第 2.1 节。
 *
 * ⚠️ 后端**已实现**的只有下面这三块（截至 2026-10-11，提交 33e82b8）：
 *   - `/api/health`（自检，免鉴权）
 *   - `/api/auth/**`（登录 / 退出 / 当前用户）
 *   - `/api/depts/**`、`/api/users/**`（写接口需 KB_ADMIN 角色）
 * 其余（`/api/kb`、`/api/doc`、`/api/chat`、`/api/ai`）**一个都还没写**，
 * 调它们会拿到 HTTP 404 + `code=10004`。页面里对此要有明确提示，
 * 别把"后端没实现"显示成"系统错误"，否则排查方向会跑偏。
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
}

/* ---------- 部门 / 用户 /api/depts /api/users（文档 3.2） ---------- */
export const deptApi = {
  /** GET /api/depts/tree —— 授权页面的选择器数据源 */
  tree: () => http.get('/api/depts/tree'),
  create: (data) => http.post('/api/depts', data),
}

export const userApi = {
  page: (params) => http.get('/api/users', { params }),
  create: (data) => http.post('/api/users', data),
  update: (id, data) => http.put(`/api/users/${id}`, data),
  /** 禁用（软删） */
  remove: (id) => http.delete(`/api/users/${id}`),
}

/* ---------- 知识库 /api/kb（文档 3.3） ---------- */
export const kbApi = {
  page: (params) => http.get('/api/kb', { params }),
  detail: (id) => http.get(`/api/kb/${id}`),
  create: (data) => http.post('/api/kb', data),
  update: (id, data) => http.put(`/api/kb/${id}`, data),
  /** @param {boolean} force true 时级联删除文档与向量（高风险，前端要二次确认） */
  remove: (id, force = false) => http.delete(`/api/kb/${id}`, { params: { force } }),
  stats: () => http.get('/api/kb/stats'),
}

/* ---------- 授权 /api/kb/{id}/authorize（文档 3.4） ---------- */
export const grantApi = {
  list: (kbId) => http.get(`/api/kb/${kbId}/authorize`),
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

/* ---------- 骨架自检 ---------- */
export const healthApi = {
  /** GET /api/health —— 目前**唯一**已实现的接口，用来验证前后端接通 */
  check: () => http.get('/api/health'),
  /** 容器与数据库真实健康状态（后端没起时这个请求本身就会失败） */
  actuator: () => http.get('/actuator/health'),
}
