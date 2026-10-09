import { createRouter, createWebHistory } from 'vue-router'
import { useUserStore } from '@/stores/user'

/**
 * 是否强制登录。
 *
 * 默认 **false**，原因是 kb-java 目前**没有鉴权层**：pom 里没有 spring-security，
 * 全仓搜不到 SecurityFilterChain，`/api/auth/login` 调下去是 404。
 * 这时候开强制登录，整个前端会卡在登录页进不去 —— 把「后端还没做」
 * 显示成「系统坏了」，排查方向立刻跑偏。
 *
 * 认证模块落地后，改 `kb-web/.env` 里的 VITE_REQUIRE_AUTH=true 即可，
 * 守卫和 LoginView 都已经准备好，**不用改代码**。
 */
const REQUIRE_AUTH = import.meta.env.VITE_REQUIRE_AUTH === 'true'

const routes = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/LoginView.vue'),
    meta: { public: true, title: '登录' },
  },
  {
    path: '/',
    component: () => import('@/layout/MainLayout.vue'),
    children: [
      {
        path: '',
        name: 'home',
        component: () => import('@/views/HomeView.vue'),
        meta: { title: '概览' },
      },
      {
        path: 'kb',
        name: 'kb',
        component: () => import('@/views/KbListView.vue'),
        meta: { title: '知识库' },
      },
      {
        path: 'chat',
        name: 'chat',
        component: () => import('@/views/ChatView.vue'),
        meta: { title: '智能问答' },
      },
    ],
  },
  {
    path: '/:pathMatch(.*)*',
    name: 'not-found',
    component: () => import('@/views/NotFoundView.vue'),
    meta: { public: true, title: '页面不存在' },
  },
]

const router = createRouter({
  // history 模式（不是 hash）。这意味着刷新 /kb 这种子路径时，请求真的会打到
  // nginx 的 /kb —— nginx 必须用 `try_files $uri $uri/ /index.html` 兜回 SPA，
  // 否则 F5 直接 404。配置见 nginx/conf.d/kb.conf。
  history: createWebHistory(),
  routes,
  scrollBehavior: () => ({ top: 0 }),
})

router.beforeEach((to) => {
  if (!REQUIRE_AUTH) return true

  const user = useUserStore()
  if (!to.meta.public && !user.isLoggedIn) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  if (to.name === 'login' && user.isLoggedIn) {
    return { name: 'home' }
  }
  return true
})

router.afterEach((to) => {
  document.title = to.meta.title ? `${to.meta.title} · 企业智能知识库` : '企业智能知识库'
})

export default router
