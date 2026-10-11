# tools/verify —— 真机验证脚本

这里放的是**跑在真实环境上、能给出可复现结论**的验证脚本。不是单元测试
（那些在 `kb-java/src/test/`），而是回答「现在这台机器上，服务真的对外表现成什么样」。

## 为什么单独搞一套

这个项目踩过两次「测试全绿但其实是空转」的坑：

1. 断言用整页 `innerText` 匹配，被顶部 toast 蒙对，真正出错的元素没被检查到。
2. 修 500 那个 bug 时，前端那两条断言在**修复前的旧代码上也是绿的** ——
   只跑最终态根本发现不了自己测漏了。

所以这里的脚本遵守两条规矩：
- **断言落在具体元素/具体字段上**，不拿整页文本蒙。
- 关键修复要能**反向回退**证明断言会变红（`static_proxy.py` 就是给这件事用的）。

## 四个脚本 + 一个共用模块

### `http_matrix.py` —— HTTP 状态码 / 业务码矩阵

契约里「HTTP 状态」和「业务码」是两个独立的量，一个接口对不对要看这两个值。
脚本把每条契约写成一行，并且**在两个入口各跑一遍**：直连 8081（证明后端本身对）、
经 nginx :80（证明反代没吃掉状态码）。

```bash
python tools/verify/http_matrix.py
KB_SKIP_NGINX=1 python tools/verify/http_matrix.py     # 只打后端
KB_BACKEND=http://127.0.0.1:9000 python tools/verify/http_matrix.py
```

### `ui_check.cjs` —— 未实现接口的页面提示

登录 → 打开「知识库」页 → 断言未实现接口被显示成「尚未实现」，
而不是 axios 的英文原话（`Request failed with status code 500`）或「系统繁忙」。
这个场景来自一个真实 bug（2026-10-11）。

```bash
node tools/verify/ui_check.cjs
KB_APP=http://localhost:5173 node tools/verify/ui_check.cjs      # 打 Vite 开发服务器
```

### `ui_401.cjs` —— 登录态失效当场跳登录页

覆盖四条：密码错时**必须停在登录页**（登录接口的 401 是"密码错"不是"登录态失效"）、
在登录页广播事件是空操作、正常登录、以及核心那条 ——
**进 `/kb` 后把 token 改坏、不做任何跳转、只点一次「查询」，必须立刻落到 `/login`**。

```bash
node tools/verify/ui_401.cjs
```

> 第 4 条是它存在的理由：它是唯一能抓住「用户停在页面上不动、期间 token 过期」
> 这个场景的用例。这个场景以前要等到下一次点菜单才被发现。

### `lib/cdp.js` —— 共用的 CDP 驱动

用本机已装的 Chrome + Node ≥21 内置的 `WebSocket` 驱动 CDP，
**不装 playwright / puppeteer / agent-browser**（后者首次要下 ~500MB）。
提供 `launch()` 拿到一个对象，带 `navigate / eval / type / click / exists / screenshot / close`，
以及自动收集 `/api/**` 响应状态的 `apiResponses`。

里面沉淀了两条踩过的坑，别改掉：
- 启动参数必须带 **`--no-proxy-server`**（本机把 `HTTP_PROXY` 注入成 `127.0.0.1:10774`，
  不加这个参数浏览器连不上 localhost）；
- `type()` 必须走 CDP 的 `Input.insertText`，**不能**用 `el.value = 'x'` 赋值
  —— Vue/React 的 v-model 依赖真实 input 事件，赋值不会触发，组件 state 还是空串。

### `static_proxy.py` —— 静态站 + `/api` 反代

反向回退验证的配套件。把**旧产物**起成本地站点，让同一个 `ui_check.cjs` / `ui_401.cjs`
打它，看断言是否如期失败。

```bash
cd kb-web && npx vite build --outDir dist-old --emptyOutDir && cd ..
python tools/verify/static_proxy.py --root kb-web/dist-old --port 18081
KB_APP=http://127.0.0.1:18081/ KB_CDP_PORT=9335 node tools/verify/ui_401.cjs
```

⚠️ 入口用根路径 `/`，**不要给 `/index.html`** —— vue-router 不匹配那个 pathname，
登录表单根本不存在，断言会因为错误的原因失败。

反向回退的完整做法（以 401 那次为例）：

```bash
# 1) 备份新文件（git checkout 不会还原未跟踪的新文件，必须手工备份）
# 2) 还原到修复前
git checkout HEAD -- kb-web/src/api/http.js kb-web/src/router/index.js
# 3) 另建旧产物 + 起静态站（上面那两条命令）
# 4) 跑同一个脚本 → 期望「变红」
# 5) 用备份还原（别用 git，未跟踪文件会丢），重新 build dist
```

## 环境变量速查

| 变量 | 脚本 | 默认 | 说明 |
|---|---|---|---|
| `KB_BACKEND` | http_matrix | `http://127.0.0.1:8081` | 后端地址 |
| `KB_NGINX` | http_matrix | `http://127.0.0.1` | nginx 地址 |
| `KB_SKIP_NGINX` | http_matrix | 空 | 置 `1` 只打后端 |
| `KB_ADMIN_USER` / `KB_ADMIN_PASS` | http_matrix, ui_check | `admin` / `admin123456` | 种子账号 |
| `KB_APP` | ui_check, ui_401 | `http://localhost/login` | 应用入口 |
| `KB_CHROME` | lib/cdp | 自动搜索 | Chrome/Edge 可执行文件 |
| `KB_CDP_PORT` | lib/cdp | `9333` | CDP 调试端口（两个脚本同时跑要错开） |
| `KB_SHOT_DIR` | ui_check, ui_401 | `tools/verify/.out` | 截图输出目录 |
| `KB_TAG` | ui_check, ui_401 | `check` / `401` | 截图文件名标签 |
| `KB_ROUTE` | ui_check | `/kb` | 打开哪个路由 |
| `KB_USER` / `KB_PASS` | ui_check, ui_401 | `admin` / `admin123456` | 登录用账号 |

## 维护提醒

这两个脚本里的期望值**是跟着里程碑走的**，接口长起来之后必须同步改：

- `http_matrix.py` 的 `CASES` 里有 3 条断言写的是「`/api/kb`、`/api/doc` 是未实现的接口 → 404/10004」。
  `modules/kb`、`modules/doc` 一落地，这几条就会一直红 ——
  **那时它红得对，是脚本该改，不是代码坏了**。
- `ui_check.cjs` 的断言在 `★ 断言集中在下面这一块` 那一段，同样要跟着改。
- `ui_401.cjs` 依赖「知识库」页上有一个写着「查询」的按钮来现场触发一次请求。
  那一页的工具栏改了，记得回来改 `CLICK_SEARCH`。

改期望值之前先分清：是**契约变了**（改脚本），还是**代码坏了**（改代码）。

## 收尾清单

跑完记得清干净，尤其是**别让静态站占着端口挡住自己起后端**：

```bash
# 1) 停掉 static_proxy（Ctrl+C 或按端口 kill）
# 2) 删掉旧产物与截图
rm -rf kb-web/dist-old tools/verify/.out
# 3) 核对端口释放：18081/18082 应为 closed，8081 与 80 才是该开着的
```
