import { createRouter, createWebHistory } from 'vue-router'
import { useUserStore } from '@/stores/user'
import { UNAUTHORIZED_EVENT } from '@/api/unauthorized'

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
        // 文档列表。`?kbId=` 是可选过滤：不带 = 我能看到的全部库，
        // 带了就从「知识库」页那一行直接跳过来（见 KbListView 的「文档」按钮）。
        //
        // 为什么不放在 /kb/:id/docs 这种子路径下：文档查询接口本来就是
        // `GET /api/doc?kbId=` 这个形状（kbId 是可选的过滤条件，不是必填的父资源），
        // 而且"全部文档"是个真实存在的视图 —— 做成子资源会让那个视图没有 URL。
        path: 'docs',
        name: 'docs',
        component: () => import('@/views/DocListView.vue'),
        meta: { title: '文档' },
      },
      {
        // 统计看板（§3.3.6）。后端的 `GET /api/kb/stats` 早就通了，
        // 界面上一直没有入口 —— 和文档页同一类缺口。
        // 范围永远是"我能看见的库"，`?kbId=` 只是再收窄一次（不做 URL 同步：
        // 这一页的核心是看趋势，切库不构成一个值得收藏/后退的导航动作）。
        path: 'stats',
        name: 'stats',
        component: () => import('@/views/StatsView.vue'),
        meta: { title: '统计看板' },
      },
      {
        path: 'chat',
        name: 'chat',
        component: () => import('@/views/ChatView.vue'),
        meta: { title: '智能问答' },
      },
      {
        // 「我的 AI 设置」：每人填自己的 API Key 与模型（后端 /api/user/ai-config）。
        // 登录即可，**没有角色限制** —— 管理员在这里也没有特权，他看得到的是自己那份。
        // 路径放在 /settings 下面而不是 /users 下面，是为了在 URL 上就与
        // 「管理员管别人」区分开（/api/users/** 整块要 KB_ADMIN，见下面 users 路由的说明）。
        path: 'settings/ai',
        name: 'ai-settings',
        component: () => import('@/views/AiSettingsView.vue'),
        meta: { title: '我的 AI 设置' },
      },
      {
        // 部门管理已收口为管理员专属（2026-10-24）：菜单按 KB_ADMIN 隐藏、
        // 非管理员直达只看到无权限说明且零请求。路由本身不加角色守卫，
        // 由页面决定渲染什么 —— 与 users 路由同一个口径。
        // `GET /api/depts/tree` 后端仍只要求登录（授权弹窗的部门选择数据源）。
        path: 'depts',
        name: 'depts',
        component: () => import('@/views/DeptManageView.vue'),
        meta: { title: '部门管理' },
      },
      {
        // 系统自检（2026-10-24 起）：原「概览」里的探针 + 能力清单搬到这里，
        // 只对 KB_ADMIN 显示菜单；非管理员直达显示无权限说明且零请求。
        path: 'system-status',
        name: 'system-status',
        component: () => import('@/views/StatusView.vue'),
        meta: { title: '系统自检' },
      },
      {
        // 反过来，/api/users/** 整块都要 KB_ADMIN，**连列表都读不到**，
        // 所以非管理员进来这一页是"什么都做不了"。
        //
        // 这里**故意不做守卫重定向**：直接跳走的话，用户只看到自己"被弹回首页"，
        // 不知道为什么。让页面自己渲染一段说明（当前角色是什么、为什么看不了、
        // 该找谁），比一个静默重定向有用得多。菜单项也已经按角色隐藏了。
        path: 'users',
        name: 'users',
        component: () => import('@/views/UserListView.vue'),
        meta: { title: '用户管理' },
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

/**
 * 401 的唯一落地点。发送方见 `api/unauthorized.js`（那里解释了为什么用事件而不是直接 import）。
 *
 * **和上面那个守卫的分工**：
 * - 守卫管「**进**某个路由之前要不要拦」—— 刷新页面、直接敲 URL、点菜单。
 * - 这里管「人**已经在**页面上，突然没登录态了」—— token 到期、
 *   被管理员踢下线、账号被禁用、在别处退出登录。
 *   原先这种情况要等到用户下一次点击导航才有反应，他可能已经对着
 *   一个"看起来还在线、点什么都失败"的页面干等很久。
 *
 * 放在这个文件而不是 main.js，是因为这里已经具备两样东西：
 * `router`（跳转能力）和 `useUserStore`（判断登录态的口径）——
 * 散到别处会出现两套口径，迟早不一致。
 */
window.addEventListener(UNAUTHORIZED_EVENT, () => {
  const user = useUserStore()
  // storage 已经被拦截器清掉了，但 store 里还是旧 token。
  // 不同步的话下面的判断会认为"还登录着"，人就永远踢不出去（这个坑踩过一次）。
  user.syncToken()

  const current = router.currentRoute.value
  // 已经在登录页就什么都不做：既避免"错误提示还没看清就被重定向"，
  // 也避免登录接口失败时的重定向死循环。
  if (current.name === 'login') return

  router.replace({ name: 'login', query: { redirect: current.fullPath } })
})

export default router
