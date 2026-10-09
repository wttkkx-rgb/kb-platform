# kb-web ｜ 企业智能知识库 · 前端

Vue 3 + Vite + Element Plus + vue-router + Pinia + axios。

## 快速开始

```bash
cd kb-web
npm install
npm run dev          # http://localhost:5173
```

开发服务器会把 `/api` 和 `/actuator` 转发到 `http://127.0.0.1:8081`（见 `vite.config.js`）。
所以**先起后端**，否则概览页会报「后端没连上」：

```cmd
F:\AllBigProject\kb-platform\kb-java\run-dev.cmd
```

构建产物给 nginx 用：

```bash
npm run build        # 输出到 kb-web/dist/
```

## 目录

```
kb-web/
├─ index.html                 Vite 入口
├─ vite.config.js             @ 别名、dev 代理、构建输出
├─ .env                       本机开关，**不进仓库**（根 .gitignore 里的 `*.env` 会拦）
├─ .env.example               同一份内容的模板，提交；要改就 `cp .env.example .env`
└─ src/
   ├─ main.js                 createApp + Pinia + Router + Element Plus
   ├─ App.vue                 只有 <router-view />
   ├─ router/index.js         路由表 + 登录守卫（受 VITE_REQUIRE_AUTH 控制）
   ├─ layout/MainLayout.vue   顶栏 + 侧边菜单
   ├─ views/
   │   ├─ HomeView.vue        概览：直连探测 /api/health 与 /actuator/health，显示 traceId
   │   ├─ LoginView.vue       登录（后端还没实现）
   │   ├─ KbListView.vue      知识库列表（后端还没实现）
   │   ├─ ChatView.vue        SSE 流式问答（后端还没实现）
   │   └─ NotFoundView.vue    404
   ├─ api/
   │   ├─ http.js             axios 实例：统一返回体解包、错误提示、X-Trace-Id、Bearer token
   │   ├─ index.js            接口清单，逐条对齐接口文档第 2.1 节
   │   └─ sse.js              fetch + ReadableStream 手动解析 SSE 帧
   ├─ stores/user.js          Pinia 登录态
   ├─ styles/index.css        全局基础样式
   └─ utils/trace.js          生成 16 位十六进制 traceId
```

## 三条和这个项目强相关的约定

**1. 前端只写相对路径 `/api/**`。**
不要写成 `http://127.0.0.1:8081/api/**`。开发期走 Vite 代理、生产期走 nginx 反代，
前端代码一个字都不用改；写成绝对地址就把同源请求变成跨域请求，白白多一层 CORS。

**2. 判断业务成败看 `code`，不看 HTTP 状态。**
后端规定所有 `/api/**`（含业务失败）都是 HTTP 200 + `{code, message, data, traceId}`，
只有协议层/安全层异常才用真实 4xx/5xx。`api/http.js` 的响应拦截器已经按这个顺序处理。

**3. 每个请求都带 `X-Trace-Id`。**
后端 `TraceIdFilter` 会把它写进日志 MDC 并原样回写到响应头。出错时把 traceId 显示给用户，
用户报一个 16 位串就能在 `kb-java` 的日志里捞到整条链路。

## 关于 `VITE_REQUIRE_AUTH`

默认 `false`，也就是**不校验登录直接进页面**。原因是 kb-java 目前没有鉴权层
（pom 里没有 `spring-security`），`POST /api/auth/login` 是 404；
开强制登录会让整个前端卡死在登录页，把「后端还没做」显示成「系统坏了」。

认证模块落地后，在 `kb-web/.env` 里改成 `true` 即可，守卫和 `LoginView` 都已经写好，
不用改代码。

## 后端进度（写页面前先看一眼）

| 能力 | 状态 |
|-|-|
| `GET /api/health` | ✅ 已实现 |
| `/actuator/health` | ✅ 已实现（nginx 下只放行本机） |
| 业务表 / 数据库迁移 | ❌ `kb_platform` 库里零张表，也没引 Flyway |
| 鉴权 / JWT | ❌ |
| 知识库 / 文档 / 问答接口 | ❌ 全部未实现 |
| `kb-ai`（Python AI 服务） | ❌ 目录还没建 |

概览页（`/`）有一张同内容的实时表，并且会真发请求探测。

## 后端接口一上线，前端要改什么

基本不用改。`src/api/index.js` 里的路径、方法、参数都是照接口文档第 2.1 节逐条写的，
`ChatView` 的 SSE 事件名（`start` / `stage` / `retrieval` / `delta` / `citation` / `done` / `error`）
也是照 3.6.5 节写的。接口通了就能直接用，最多调一下字段名。
