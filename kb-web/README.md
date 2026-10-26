# kb-web ｜ 企业智能知识库 · 前端

Vue 3 + Vite + Element Plus + vue-router + Pinia + axios。
生产构建由 nginx 托管（`http://127.0.0.1/`），开发模式跑 Vite（5173）。

## 快速开始

```cmd
cd kb-web
npm install
npm run dev          # http://localhost:5173
```

开发服务器把 `/api` 和 `/actuator` 转发到 `http://127.0.0.1:8081`（见 `vite.config.js`）。
先起后端，否则登录和列表都会失败。开发模式默认也开启登录校验（`.env` 里的
`VITE_REQUIRE_AUTH=true`）。

构建产物给 nginx 用：

```cmd
npm run build        # 输出到 kb-web/dist/
```

## 设计与产品文档

- **[PRODUCT.md](PRODUCT.md)**：用户、权限、核心任务、文案口径、不做什么。
- **[DESIGN.md](DESIGN.md)**：纸本档案馆方向、token、字号、布局、组件规则、验证清单。

改界面前先看这两份。它们不是装饰：页面里的颜色、字号、圆角、断点都应能在
`DESIGN.md` 找到依据；用户能看到什么、不能看到什么以 `PRODUCT.md` 为准。

## 目录

```
kb-web/
├─ index.html                 Vite 入口
├─ vite.config.js             @ 别名、dev 代理、构建输出
├─ .env / .env.example        登录开关与 API 基地址（无密钥）
├─ PRODUCT.md                 产品事实
├─ DESIGN.md                  视觉系统
└─ src/
   ├─ main.js                 createApp + Pinia + Router + Element Plus
   ├─ App.vue                 只有 <router-view />
   ├─ router/index.js         路由表 + 登录守卫（VITE_REQUIRE_AUTH）
   ├─ layout/MainLayout.vue   档案栏 + 细顶栏 + 内容区（移动端抽屉）
   ├─ views/
   │   ├─ HomeView.vue        概览：提问入口、我的档案、最近知识库
   │   ├─ LoginView.vue       登录（账号密码 + 开发种子账号）
   │   ├─ KbListView.vue      知识库列表、建库、授权、详情
   │   ├─ DocListView.vue     文档列表、上传、预览、下载、重建索引
   │   ├─ ChatView.vue        SSE 流式问答、会话历史
   │   ├─ StatsView.vue       统计看板
   │   ├─ AiSettingsView.vue  每用户独立的模型 / Key 配置
   │   ├─ UserListView.vue    用户管理（KB_ADMIN）
   │   ├─ DeptManageView.vue  部门管理（KB_ADMIN）
   │   ├─ StatusView.vue      系统自检（KB_ADMIN）
   │   └─ NotFoundView.vue    404
   ├─ components/             弹窗、抽屉、上传/预览等复用件
   ├─ api/
   │   ├─ http.js             axios 实例：统一返回体、错误提示、X-Trace-Id、Bearer token
   │   ├─ index.js            接口清单
   │   └─ sse.js              fetch + ReadableStream 手动解析 SSE 帧
   ├─ stores/user.js          Pinia 登录态
   ├─ styles/index.css        token、Element Plus 覆盖、跨页面规则
   └─ utils/trace.js          生成 16 位十六进制 traceId
```

## 三条强约定

**1. 前端只写相对路径 `/api/**`。**
不要写成 `http://127.0.0.1:8081/api/**`。开发期走 Vite 代理、生产期走 nginx 反代；
写成绝对地址会把同源请求变成跨域请求，白多一层 CORS。

**2. 判断业务成败看 `code`，不看 HTTP 状态。**
后端规定所有 `/api/**`（含业务失败）都是 HTTP 200 + `{code, message, data, traceId}`，
只有协议层/安全层异常才用真实 4xx/5xx。`api/http.js` 的响应拦截器按这个顺序处理。

**3. 每个请求都带 `X-Trace-Id`。**
后端 `TraceIdFilter` 会把它写进日志 MDC 并回写响应头。排查时用 16 位串在
`logs\java*.log` 里捞整条链路。

## 验证

```cmd
cd kb-web && npm run build

set KB_APP=http://127.0.0.1/login
node tools\verify\ui_check.cjs   :: 10
node tools\verify\ui_401.cjs     :: 10
node tools\verify\ui_users.cjs   :: 49
node tools\verify\ui_doc.cjs     :: 45
node tools\verify\ui_ai.cjs      :: 14
```

测试会真实登录并写库：`ui_users` 会建 `kbui_testa`，`ui_doc` 会建 `kbuidoc` 测试库；
`ui_doc` 结束会清理自己的库，`ui_users` 的测试账号若有残留需手工删掉再跑。
浏览器验证统一用 CDP，不依赖 Playwright。