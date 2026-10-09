import { defineStore } from 'pinia'
import { authApi } from '@/api'
import { getToken, setToken } from '@/api/http'

/**
 * 登录态。
 *
 * token 按文档 3.1.1 的要求存 **sessionStorage**：关掉标签页就失效。
 * 这不是"安全"的完整方案（XSS 依然读得到），只是把暴露窗口从"永久"缩到"一个标签页会话"。
 * 真正的防线在后端：JWT 验签 + 短有效期 + 退出时把 jti 写黑名单（文档 3.1.2）。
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
    /** 当前用户可访问的知识库 ID 集合 —— 前端据此控制菜单与空态，但**不能当权限用** */
    accessibleKbIds: (state) => state.profile?.accessibleKbIds || [],
  },

  actions: {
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
        // 退出接口失败也必须清本地，否则用户被卡在登录态里出不来
      }
      this.token = ''
      this.profile = null
      setToken('')
    },
  },
})
