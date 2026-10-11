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

## 三个脚本

### `http_matrix.py` —— HTTP 状态码 / 业务码矩阵

契约里「HTTP 状态」和「业务码」是两个独立的量，一个接口对不对要看这两个值。
脚本把每条契约写成一行，并且**在两个入口各跑一遍**：直连 8081（证明后端本身对）、
经 nginx :80（证明反代没吃掉状态码）。

```bash
python tools/verify/http_matrix.py
KB_SKIP_NGINX=1 python tools/verify/http_matrix.py     # 只打后端
KB_BACKEND=http://127.0.0.1:9000 python tools/verify/http_matrix.py
```

### `ui_check.cjs` —— 浏览器真机验证（CDP，零依赖）

用本机已装的 Chrome + Node ≥21 内置的 `WebSocket` 驱动 CDP，
**不装 playwright / puppeteer / agent-browser**（后者首次要下 ~500MB）。

```bash
node tools/verify/ui_check.cjs
KB_APP=http://localhost:5173 node tools/verify/ui_check.cjs      # 打 Vite 开发服务器
KB_CDP_PORT=9334 KB_TAG=old KB_APP=http://127.0.0.1:18081/ \
  node tools/verify/ui_check.cjs                                 # 反向回退那一轮
```

> 脚本内部已经带了 `--no-proxy-server`。本机把 `HTTP_PROXY` 注入成
> `127.0.0.1:10774`，不加这个参数浏览器连不上 localhost。

### `static_proxy.py` —— 静态站 + `/api` 反代

反向回退验证的配套件。把**旧产物**起成本地站点，让同一个 `ui_check.cjs` 打它，
看断言是否如期失败。

```bash
cd kb-web && npx vite build --outDir dist-old --emptyOutDir && cd ..
python tools/verify/static_proxy.py --root kb-web/dist-old --port 18081
```

⚠️ 入口用根路径 `/`，**不要给 `/index.html`** —— vue-router 不匹配那个 pathname，
登录表单根本不存在，断言会因为错误的原因失败。

## 环境变量速查

| 变量 | 脚本 | 默认 | 说明 |
|---|---|---|---|
| `KB_BACKEND` | http_matrix | `http://127.0.0.1:8081` | 后端地址 |
| `KB_NGINX` | http_matrix | `http://127.0.0.1` | nginx 地址 |
| `KB_SKIP_NGINX` | http_matrix | 空 | 置 `1` 只打后端 |
| `KB_ADMIN_USER` / `KB_ADMIN_PASS` | http_matrix, ui_check | `admin` / `admin123456` | 种子账号 |
| `KB_APP` | ui_check | `http://localhost/login` | 应用入口 |
| `KB_CHROME` | ui_check | 自动搜索 | Chrome/Edge 可执行文件 |
| `KB_CDP_PORT` | ui_check | `9333` | CDP 调试端口 |
| `KB_SHOT_DIR` | ui_check | `tools/verify/.out` | 截图输出目录 |
| `KB_TAG` | ui_check | `check` | 截图文件名标签 |

## 维护提醒

这两个脚本里的期望值**是跟着里程碑走的**，接口长起来之后必须同步改：

- `http_matrix.py` 的 `CASES` 里有 3 条断言写的是「`/api/kb`、`/api/doc` 是未实现的接口 → 404/10004」。
  `modules/kb`、`modules/doc` 一落地，这几条就会一直红 ——
  **那时它红得对，是脚本该改，不是代码坏了**。
- `ui_check.cjs` 的断言在 `★ 断言集中的地方` 那一块，同样要跟着改。

改期望值之前先分清：是**契约变了**（改脚本），还是**代码坏了**（改代码）。
