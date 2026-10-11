/**
 * 「登录态失效」这件事的**唯一出口**。
 *
 * ## 为什么需要它
 *
 * 原先 401 的处理只做到「清掉 sessionStorage 里的 token」。这不够：
 * 用户停在某个页面上不动、期间 token 过期（或被管理员踢下线、被禁用），
 * 那么在下一次**路由跳转**之前，界面上不会有任何反应 ——
 * 他会继续看到一个「看起来还在线、但所有请求都失败」的页面。
 *
 * ## 为什么用事件，而不是直接 import router
 *
 * `api/http.js` 是被 `stores/user.js` 依赖的，而 `router/index.js` 又依赖 store，
 * 三者构成 `http -> store -> api -> http` 的环。拦截器里直接 import router
 * 会把环闭死（Vite 会在运行时报初始化顺序问题，而不是编译期报错，很难查）。
 *
 * 事件把这个环拆开：**发送方不需要知道谁在听，接收方不需要知道谁发的**。
 * 接收方注册在 `router/index.js` —— 那里本来就是唯一处理「该去哪个页面」的地方。
 *
 * ## 附带的好处：可以直接测
 *
 * 因为只是一个 DOM 事件，浏览器里 `window.dispatchEvent(new CustomEvent('kb:unauthorized'))`
 * 就能单独验证接收方的行为，不必真的去伪造一个 401 响应。
 * 这比「只能通过发真实请求来触发」好测得多。
 */

/** 事件名。加 `kb:` 前缀是为了不和第三方库的事件撞名。 */
export const UNAUTHORIZED_EVENT = 'kb:unauthorized'

/**
 * 广播「登录态失效」。
 *
 * @param {object} [detail]
 * @param {string} [detail.reason]  仅用于日志/排查，不参与跳转逻辑
 * @param {string} [detail.url]     触发这次失效的请求地址
 */
export function notifyUnauthorized(detail = {}) {
  window.dispatchEvent(new CustomEvent(UNAUTHORIZED_EVENT, { detail }))
}
