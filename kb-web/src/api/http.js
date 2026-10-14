import axios from 'axios'
import { ElMessage } from 'element-plus'
import { newTraceId } from '@/utils/trace'
import { notifyUnauthorized } from './unauthorized'

/**
 * HTTP 客户端。两条本项目的硬约定都收在这里：
 *
 * 1. **统一返回体**：kb-java 的 `common/result/Result.java` 规定所有 `/api/**` 响应都是
 *    `{ code, message, data, traceId }`，且 `code === 0` 才是成功。
 *    注意**不能看 HTTP 状态判断业务成败** —— 纯业务规则冲突（如"知识库名称已存在"）
 *    后端刻意返回 HTTP 200 + 业务码，协议层/安全层才用真实的 400/401/403/404/500。
 *    所以拦截器里先看 code，再看 HTTP 状态。
 *
 * 2. **traceId**：每个请求带一个 `X-Trace-Id`（16 位十六进制）。
 *    后端 TraceIdFilter 会把它写进 MDC，于是日志、响应体、nginx 日志里是同一个值。
 *    出错时把它显示给用户 —— 用户报一个 16 位串，就能在日志里捞到整条链路。
 */

const TOKEN_KEY = 'kb_token'

export function getToken() {
  return sessionStorage.getItem(TOKEN_KEY) || ''
}

export function setToken(token) {
  if (token) sessionStorage.setItem(TOKEN_KEY, token)
  else sessionStorage.removeItem(TOKEN_KEY)
}

const http = axios.create({
  baseURL: '/',
  timeout: 20000,
})

http.interceptors.request.use((config) => {
  config.headers['X-Trace-Id'] = config.headers['X-Trace-Id'] || newTraceId()
  const token = getToken()
  // 文档全局约定：/api/** 需要 Authorization: Bearer <jwt>
  if (token && !config.headers.Authorization) {
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

http.interceptors.response.use(
  (response) => {
    const body = response.data

    // 不是统一返回体（静态资源、第三方接口）就原样透传
    if (!body || typeof body !== 'object' || !('code' in body)) {
      return body
    }

    if (body.code === 0) {
      return body.data
    }

    // 调用方可以把请求标成 `silent: true`，表示**这个业务码它自己处理**，
    // 不要弹 toast。目前只有一处用它：KbListView 的「两段式删除」——
    // 先不带 force 试一次，拿到 20002（库内还有文档）本来就是预期的一步，
    // 再弹一次红色错误只会让人以为系统坏了。
    //
    // ⚠️ 只抑制这**一条**路径（HTTP 200 + 业务码非 0）。下面那个 error 分支
    // 不认 silent：403/404/5xx 一定是异常，静默会让用户以为"按钮点了没反应"。
    if (!response.config?.silent) {
      notifyError(body.message, body.traceId, body.code)
    }
    // 业务失败也是 reject，所以要把 HTTP 状态一并挂上。
    // 业务码 code 在 body 里已经带了（不会被 Object.assign 丢掉），这里补的是 status：
    // 调用方靠 `e.code === 10004` / `e.status === 404` 区分「后端还没实现」和「真出错」。
    return Promise.reject(
      Object.assign(new Error(body.message || '请求失败'), body, {
        status: response.status,
        displayMessage: body.message || '请求失败',
      }),
    )
  },

  (error) => {
    const status = error.response?.status
    const body = error.response?.data
    const traceId = body?.traceId || error.config?.headers?.['X-Trace-Id']

    // 401 = 登录态没了，本地 token 必须先清掉。
    //
    // ⚠️ 这一句**不能**写进下面按 message 分支的 else 里去（原先就是那么写的，
    // 是个能骗过眼睛的坑）：kb-java 每次 401 都会带统一返回体，
    // 也就是 `body.message` 一定存在 → 第一个 if 永远命中 → else 里的清理是死代码。
    // 实测后果（2026-10-11）：token 失效后刷新页面，人还留在首页，根本没被踢出去；
    // 只有把 token 清掉，路由守卫的 syncToken() 才会把人送回登录页。
    if (status === 401) {
      setToken('')

      // 清掉 storage 只是第一步，还要让界面**当场**反应：
      // 停在页面上不动的用户，在下一次路由跳转前原本是没有任何感知的。
      // 接收方在 router/index.js（那里才知道"该去哪个页面"）。
      //
      // 但登录接口自己的 401 是「密码错了」，不是「登录态失效」：
      // 这时人本来就在登录页，广播出去只会让他没机会看清错误提示。
      const url = error.config?.url || ''
      if (!url.includes('/api/auth/login')) {
        notifyUnauthorized({ url, reason: 'http-401' })
      }
    }

    let message
    if (body?.message) {
      message = body.message
    } else if (status === 401) {
      message = '登录已过期，请重新登录'
    } else if (status === 403) {
      message = '无权访问该资源'
    } else if (status === 404) {
      message = '接口不存在'
    } else if (status >= 500) {
      message = '服务异常，请稍后重试'
    } else if (error.code === 'ECONNABORTED') {
      message = '请求超时'
    } else {
      message = '网络异常：后端没起来？先确认 127.0.0.1:8081 的 /actuator/health 是 UP'
    }

    notifyError(message, traceId, status)
    // code / status 必须挂上去：调用方普遍用它们做分支
    // （KbListView 判 e.code === 10004，ChatView 判 404），
    // 2026-10-11 之前这里只挂了 displayMessage，那些判断全是死代码，
    // 结果「后端没实现」被显示成 axios 的英文原话。
    return Promise.reject(
      Object.assign(error, {
        code: body?.code,
        status,
        displayMessage: message,
        traceId,
      }),
    )
  },
)

/**
 * 同一个错误短时间内只弹一次。
 * 列表和详情同时失败时，用户不需要看两遍一模一样的红条。
 */
let recentlyShown = ''
function notifyError(message, traceId, code) {
  const key = `${code}|${message}`
  if (key === recentlyShown) return
  recentlyShown = key
  setTimeout(() => {
    recentlyShown = ''
  }, 2000)

  const suffix = traceId ? `（traceId ${traceId}）` : ''
  ElMessage.error(`${message}${suffix}`)
}

export default http
