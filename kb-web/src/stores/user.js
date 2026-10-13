import { defineStore } from 'pinia'
import { authApi } from '@/api'
import { getToken, setToken } from '@/api/http'

/**
 * 登录态。
 *
 * token 按文档 3.1.1 的要求存 **sessionStorage**：关掉标签页就失效。
 * 这不是"安全"的完整方案（XSS 依然读得到），只是把暴露窗口从"永久"缩到"一个标签页会话"。
 * 真正的防线在后端：JWT 验签 + 短有效期 + 退出时把 jti 写黑名单（文档 3.1.2）。
 *
 * ⚠️ **token 有两个副本**：sessionStorage（权威）和这里的 state.token。
 * 两者会在一种情况下分叉：`api/http.js` 收到 401 时只能清 sessionStorage ——
 * 它拿不到 store（`http -> store -> api -> http` 是循环依赖），
 * 于是 Pinia 里还留着旧 token，守卫会以为"这个人还登录着"，
 * 放进去却是个没有身份的空壳页面（2026-10-11 实测到的 bug）。
 * 所以：**凡是要判断登录态的地方，先进守卫补一次 {@link syncToken}**。
 */
export const useUserStore = defineStore('user', {
  state: () => ({
    token: getToken(),
    /** { id, username, nickname, deptId, deptName, roles[], accessibleKbIds[] } */
    profile: null,
    loading: false,
  }),

  getters: {
    isLoggedIn: (state) => Boolean(state.token),
    displayName: (state) => state.profile?.nickname || state.profile?.username || '未登录',
    roles: (state) => state.profile?.roles || [],
    /**
     * 是否为知识库管理员（角色码 `KB_ADMIN`）。
     *
     * <p>⚠️ **只用来决定"显不显示入口"**，不是权限本身。真正的拦截在后端
     * `@PreAuthorize("hasRole('KB_ADMIN')")` 与安全过滤器上。前端把这个当权限用，
     * 等于把"藏起按钮"当成"禁止操作" —— 手改一下 URL 或伪造请求就绕过去了。
     */
    isAdmin: (state) => (state.profile?.roles || []).includes('KB_ADMIN'),
    /** 当前用户可访问的知识库 ID 集合 —— 前端据此控制菜单与空态，但**不能当权限用** */
    accessibleKbIds: (state) => state.profile?.accessibleKbIds || [],
  },

  actions: {
    /**
     * 用 sessionStorage 里的值同步本地 token。
     * 这是解决上面那条分叉的**唯一**手段：storage 是权威，store 是缓存。
     * token 被清掉时顺手清 profile —— 否则会剩一个"没有 token 但有身份"的中间态。
     */
    syncToken() {
      const latest = getToken()
      if (this.token === latest) return
      this.token = latest
      if (!latest) this.profile = null
    },

    async login({ username, password }) {
      this.loading = true
      try {
        const data = await authApi.login({ username, password })
        this.token = data?.token || ''
        setToken(this.token)
        this.profile = data?.user || null
        return data
      } finally {
        this.loading = false
      }
    },

    async loadProfile() {
      this.profile = await authApi.me()
      return this.profile
    },

    async logout() {
      try {
        await authApi.logout()
      } catch {
        // 退出接口失败也必须清本地，否则用户被卡在登录态里出不来。
        // 后端那边本来就是幂等的（重复调也返回 200），这里更不该因为一次失败挡住人。
      }
      this.token = ''
      this.profile = null
      setToken('')
    },
  },
})
