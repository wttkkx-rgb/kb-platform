# kb-web ｜ 企业智能知识库 · 前端

Vue 3 + Vite + Element Plus + vue-router + Pinia + axios；回答与文档预览复用已有 markdown-it。
界面采用白色工作表面、浅灰背景和绿色点缀，覆盖问答、知识库、文档、统计、设置与管理页。

## 快速开始

在仓库根目录打开 PowerShell：

```powershell
Set-Location kb-web
npm.cmd ci
npm.cmd run dev             # http://localhost:5173
```

Vite 把 `/api` 和 `/actuator` 转发到 `http://127.0.0.1:8081`，见 `vite.config.js`。
日常业务使用需先启动后端；未配置 `VITE_REQUIRE_AUTH=false` 时默认校验登录。
隔离界面测试另见下方“验证”，无需启动业务服务。

```powershell
npm.cmd run build           # 产物：kb-web/dist/
```

构建产物可由项目 nginx 托管；当前前端改动未新增依赖或后端 API。

## 设计与产品文档

- [PRODUCT.md](PRODUCT.md)：用户、权限、核心任务、问答流程与产品边界。
- [DESIGN.md](DESIGN.md)：现代办公视觉、真实 tokens、布局、组件与可达性约束。
- [.impeccable/design.json](.impeccable/design.json)：schemaVersion 2 扩展，记录阴影、动效、断点与可独立渲染的组件示例；基础 tokens 以 DESIGN frontmatter 为准。

## 问答流程

1. **按名称选库**：从当前账号可见的知识库中搜索、多选；清空恢复全部可见库。列表有加载、空状态和失败重试，不再要求用户输入库 ID。
2. **阅读格式化回答**：流式内容和历史回答使用 Markdown，支持标题、列表、表格、代码与引用块。禁用原始 HTML，危险链接协议由解析器拦截，外链带 `noopener noreferrer`；表格和代码在各自容器内滚动。
3. **点击来源核对原文**：引用显示文档标题及可用的章节、页码，点击复用 `DocPreviewDialog`。预览和下载继续走带登录凭证的业务接口，由后端校验权限；无文档标识的引用禁用。
4. **按需查看检索详情**：相关度与召回片段默认折叠；正文、来源、加载阶段、拒答、错误和停止状态各自清楚呈现。
5. **保留阅读位置**：靠近底部时跟随生成，上翻后暂停跟随；“回到最新回答”恢复跟随，发送新问题主动回到底部。

会话历史仍是按需弹出面板，支持打开、删除与新建会话。停止生成保留已收到的内容；切换历史、新会话、离开页面和引用切换会忽略过期响应。输入框支持 Enter 发送、Shift+Enter 换行，并处理中文输入法确认候选字时的 Enter。

## 目录

```text
kb-web/
├─ index.html                 Vite 入口
├─ vite.config.js             @ 别名、开发代理、构建输出
├─ .env.example               登录开关与 API 基地址示例
├─ PRODUCT.md                 产品事实与边界
├─ DESIGN.md                  视觉系统与基础 tokens
├─ .impeccable/design.json     设计扩展与组件预览
└─ src/
   ├─ main.js                 Vue + Pinia + Router + Element Plus
   ├─ App.vue                 路由出口
   ├─ router/index.js         路由表与登录守卫
   ├─ layout/MainLayout.vue   白色侧栏、顶栏与内容区；移动端抽屉
   ├─ views/
   │   ├─ HomeView.vue        概览：提问入口、知识库与最近资料
   │   ├─ LoginView.vue       账号密码登录
   │   ├─ KbListView.vue      知识库列表、建库、授权、详情
   │   ├─ DocListView.vue     文档列表、上传、预览、下载、重建索引
   │   ├─ ChatView.vue        名称选库、SSE、引用、滚动与会话历史
   │   ├─ StatsView.vue       当前可见范围内的统计
   │   ├─ AiSettingsView.vue  当前用户的模型与 Key 配置
   │   ├─ UserListView.vue    用户管理（KB_ADMIN）
   │   ├─ DeptManageView.vue  部门管理（KB_ADMIN）
   │   ├─ StatusView.vue      系统自检（KB_ADMIN）
   │   └─ NotFoundView.vue    404
   ├─ components/
   │   ├─ chat/AnswerMarkdown.vue      回答排版与内部滚动样式
   │   ├─ chat/answerMarkdown.js       安全 Markdown 渲染
   │   ├─ chat/answerMarkdown.test.mjs Markdown 回归测试
   │   ├─ DocPreviewDialog.vue        文档预览与下载
   │   └─ …                          授权、表单、上传等复用组件
   ├─ api/
   │   ├─ http.js             axios、业务返回体、错误、trace 与凭证
   │   ├─ index.js            业务接口封装
   │   └─ sse.js              fetch + ReadableStream 解析 SSE
   ├─ stores/user.js          登录态
   ├─ styles/index.css        共享 tokens 与 Element Plus 覆盖
   └─ utils/trace.js          16 位十六进制 traceId
```

## 接口约定

- 前端业务接口使用相对路径 `/api/**`，开发期走 Vite 代理，部署时走 nginx 反代。
- 普通业务响应按 `{code, message, data, traceId}` 判断成败；同时处理认证等协议层的 4xx/5xx，不能仅看 HTTP 200。
- 请求携带 `X-Trace-Id` 供前后端日志关联。知识库和文档 ID 保持字符串，避免大整数精度丢失。
- 前端隐藏入口不构成授权。选库列表、问答、预览和下载均依赖后端的身份与权限校验。

## 验证

### 构建与 Markdown 测试

在 `kb-web` 目录执行：

```powershell
node --test src/components/chat/answerMarkdown.test.mjs
npm.cmd run build
```

Markdown 测试覆盖 HTML 转义、危险链接与外链属性、表格容器；不会调用模型。

### 隔离浏览器回归与布局检查

需要 Node.js 21 或以上及本机 Chrome / Edge，使用仓库已有 CDP 工具，无需安装 Playwright。
先在 `kb-web` 启动独立 Vite 端口并保持运行：

```powershell
npm.cmd run dev -- --host 127.0.0.1 --port 5174
```

另开 PowerShell，在**仓库根目录**执行：

```powershell
$env:KB_APP='http://127.0.0.1:5174'  # 两个脚本的默认地址
node tools/verify/ui_chat_modern.cjs
node tools/verify/ui_modern_capture.cjs
```

找不到浏览器时用 `KB_CHROME` 指定可执行文件路径。截图脚本默认输出到
`kb-web/.impeccable/review/`，可通过 `KB_SHOT_DIR` 改写；这些是本地验收产物，不作为文档图片资产提交。

- `ui_chat_modern.cjs` 验证选库参数、流式 Markdown、安全属性、来源预览、默认折叠、滚动、停止、输入法、历史切换、错误与请求竞态。
- `ui_modern_capture.cjs` 检查问答、概览、文档、设置、登录及预览、移动导航，覆盖 1440×1000、1366×900、390×844；截图仍需人工查看。

两份脚本通过 `modern-ui-fixture.cjs` 拦截全部业务 API，并注入隔离 SSE 与登录样例，不访问真实模型或业务数据库，不需要启动 Java、Python 或数据库。它们验证前端交互与布局，**不能证明真实模型、检索质量或后端联调成功**；结果以每次脚本输出和退出码为准。

原有 `ui_check.cjs`、`ui_401.cjs`、`ui_users.cjs`、`ui_doc.cjs`、`ui_ai.cjs` 等属于真实后端集成验证，部分脚本会登录并写入测试账号、知识库。使用前查阅仓库的 [tools/verify/README.md](../tools/verify/README.md)，与上述隔离检查区分。
