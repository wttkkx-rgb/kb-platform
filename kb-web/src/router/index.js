import { createRouter, createWebHistory } from 'vue-router'
import { useUserStore } from '@/stores/user'

/**
 * 是否强制登录。
 *
 * **默认 true**：kb-java 的认证链路已经在 2026-10-11 落地（`security/` 包 + JWT +
 * `/api/auth/login` 真实可用），所以守卫默认打开。
 *
 * 用 `!== 'false'` 而不是 `=== 'true'`：这样"没配 .env"的新克隆也能走强制登录，
 * 想临时跳过必须显式写 VITE_REQUIRE_AUTH=false —— 认证这种东西，
 * 默认关闭比默认打开危险得多（前者会让"忘了配"变成"没有鉴权"）。
 *
 * 什么时候需要显式关掉：只想看页面骨架、而后端没起或数据库没通的时候。
 * 那时开强制登录会把「后端还没做」显示成「系统坏了」，排查方向立刻跑偏。
 */
const REQUIRE_AUTH = import.meta.env.VITE_REQUIRE_AUTH !== 'false'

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

router.beforeEach(async (to) => {
  if (!REQUIRE_AUTH) return true

  const user = useUserStore()

  // 先以 sessionStorage 为准同步一次本地 token（见 stores/user.js 的说明）。
  // 必须有这一步：401 时 http 拦截器只清了 storage，Pinia 里还是旧 token，
  // 不同步的话守卫会放一个"没有 token 的人"进去，页面变成空壳
  // —— 实测过：把 token 改坏再刷新，人还留在首页，没被踢出去。
  user.syncToken()

  if (!to.meta.public && !user.isLoggedIn) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }

  // 刷新页面（含 F5、新标签页粘贴 URL）后：token 从 sessionStorage 读回来了，
  // 但 profile 只存在内存里，是 null。这时如果不补一次，顶栏会显示"未登录"、
  // accessibleKbIds 是空的 —— 看起来像登录掉了，其实没有。
  // 顺便这一下也是最好的"token 还有效吗"探针：token 若已过期/已作废
  // （被退出登录或被管理员踢下线），/api/auth/me 会返回 401，
  // http 拦截器清掉 storage，下面再同步一次就会把人送回登录页。
  if (!to.meta.public && user.isLoggedIn && !user.profile) {
    try {
      await user.loadProfile()
    } catch {
      // 失败原因已经由 http 拦截器弹过提示了
    }
    user.syncToken()
    if (!user.isLoggedIn) {
      return { name: 'login', query: { redirect: to.fullPath } }
    }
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
