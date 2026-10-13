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

## 七个脚本 + 一个共用模块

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

### `password_flow.py` —— 改密流程（自助 + 管理员重置）

`http_matrix.py` 是**无状态**矩阵，每条用例互不影响，所以能对两个入口各跑一遍。
改密是**有状态**的：写库、作废 token，跑完必须还原，中途失败也必须还原 ——
两种形态混在一个文件里，还原逻辑会缠住矩阵，所以单开一个。

25 条断言，覆盖 `PUT /api/auth/password`（须验原密码）与
`PUT /api/users/{id}/password`（管理员重置他人、**不许改自己**），
直连 8081 与经 nginx :80 各跑一遍。

```bash
python tools/verify/password_flow.py
KB_SKIP_NGINX=1 python tools/verify/password_flow.py
```

它会在 `finally` 里把 admin / zhangsan / lisi 的密码改回 `admin123456`，
结尾再自检三个账号都能登录。**跑完务必看结尾那段自检**，它绿了才算还原成功。

> 还原是「值」还原，不是「哈希串」还原 —— BCrypt 每次加盐不同，哈希必然变，
> 别拿哈希串去对比。

几条断言看着多余，其实都是钉具体语义的，改动前先看文件头的说明：
「失败后原 token 仍可用」「成功后**本次这个** token 也 401」「管理员不能重置自己」
「非管理员调用的目标 ID 故意取成登录人自己」（这样 `@PreAuthorize` 若没在方法体
之前执行，会先撞上"不能改自己"的 10001 而变红）。

### `kb_crud.py` —— 知识库 CRUD 与权限边界（真库）

34 条断言，覆盖 `POST/GET/PUT/DELETE /api/kb`：未登录与参数层、默认值与自动生成 `code`、
重名 `20001`、四路可见性（INTERNAL / owner / USER 授权 / DEPT 授权含子部门）、
`MANAGE` 边界、文档统计、`20002`、`force` 级联删除，直连 8081 与经 nginx :80 各跑一遍。

```bash
python tools/verify/kb_crud.py
KB_SKIP_NGINX=1 python tools/verify/kb_crud.py
```

**它和 `password_flow.py` 一样是有状态的**，而且比它更脏一点：会真的往 MySQL 插/删行。
所以它需要 mysql 客户端，拿不到就把第 4/5/6/8 节判成 `SKIP`（**不会伪装成 PASS**）。

结尾分两步收尾，两步都要看：
1. `force` 删除是**逻辑**删除，所以先断言四张表的 `deleted = 0` 计数全为 0（业务上不可见）；
2. 再把本次造的行**物理**删掉，断言四张表回到 0 行（回到验证前的样子）。
   只要看到结尾打出 `四张 kb 相关表回到 0 行`，就说明没给你的库留垃圾。

几个刻意写死的点，改之前先看文件头：
- **INTERNAL 库故意用 `lisi` 的 token 建**。用 admin 建就坏事了 —— admin 是 owner，
  owner 天然有 MANAGE，"INTERNAL 只给 READ、不给 MANAGE"那条断言会永远绿（空转）。
- 第 6 节的 DEPT 授权是**临时夹具，用完当场撤**，并顺带断言"撤掉后 admin 又读不到了"。
  不撤的话第 7 节"经反代的越权详情"会因为 admin 已经合法可读而永远 200。
- 第 4 节的 `编辑后 updated_at 变化` 是**这个脚本在 H2 之外唯一能提供的价值** ——
  H2 没有 `ON UPDATE CURRENT_TIMESTAMP`，这条只有真库能验。

### `kb_authorize.py` —— 知识库授权（真库）

50 条断言，覆盖 `POST/GET /api/kb/{id}/authorize` 与
`DELETE /api/kb/{id}/authorize/{grantId}`：认证与库不存在、MANAGE/READ 边界、
批量授权、`includeSubDept` 真假、重复 `20003`、部分成功、主体不存在 `20004`、
逐条参数错 `10001`（HTTP 200）与整批参数错 `10001`（HTTP 400）的区别、
`replace` 全量覆盖、名单字段回填与分页、取消授权立即失效、跨库删授权被拒。

```bash
python tools/verify/kb_authorize.py
KB_SKIP_NGINX=1 python tools/verify/kb_authorize.py
```

**真库的种子与 H2 测试库不一样，别照搬**：真库只有部门 `1000` 总公司 /
`1001` 技术部 / `1002` 人力资源部，用户只有 `admin(1000)` / `zhangsan(1001)` /
`lisi(1002)` —— **没有 `wangwu`、也没有 `1003`**（那是 H2 那边为了验"严格祖先"
额外造的）。所以这里所有"非 owner 验证"都靠 admin 与 zhangsan 两个人。

和 `kb_crud.py` 一样会动真库（自己建库、加授权），结尾用
`DELETE ...?force=true` 删掉自己建的库再物理清掉测试行，并核对四张表回到 0 行。
没装 mysql 客户端时依赖 SQL 的那几条会 `SKIP`，不会伪装成 PASS。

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
| `KB_BACKEND` | http_matrix, password_flow, kb_crud, kb_authorize | `http://127.0.0.1:8081` | 后端地址 |
| `KB_NGINX` | http_matrix, password_flow, kb_crud, kb_authorize | `http://127.0.0.1` | nginx 地址 |
| `KB_SKIP_NGINX` | http_matrix, password_flow, kb_crud, kb_authorize | 空 | 置 `1` 只打后端 |
| `KB_ADMIN_USER` / `KB_ADMIN_PASS` | http_matrix, ui_check, password_flow, kb_crud, kb_authorize | `admin` / `admin123456` | 种子账号 |
| `KB_MYSQL` | kb_crud, kb_authorize | `D:/MySQL/Server/bin/mysql.exe` | mysql 客户端路径 |
| `KB_DB` / `KB_DB_USER` / `KB_DB_PASS` | kb_crud, kb_authorize | `kb_platform` / `root` / `1234` | 直连库用的凭据 |
| `KB_USER2_USER` / `KB_USER2_PASS` | password_flow | `zhangsan` / `admin123456` | 被重置的目标账号 |
| `KB_USER3_USER` / `KB_USER3_PASS` | password_flow | `lisi` / `admin123456` | 收尾自检用的第三个账号 |
| `KB_APP` | ui_check, ui_401 | `http://localhost/login` | 应用入口 |
| `KB_CHROME` | lib/cdp | 自动搜索 | Chrome/Edge 可执行文件 |
| `KB_CDP_PORT` | lib/cdp | `9333` | CDP 调试端口（两个脚本同时跑要错开） |
| `KB_SHOT_DIR` | ui_check, ui_401 | `tools/verify/.out` | 截图输出目录 |
| `KB_TAG` | ui_check, ui_401 | `check` / `401` | 截图文件名标签 |
| `KB_ROUTE` | ui_check | `/kb` | 打开哪个路由 |
| `KB_USER` / `KB_PASS` | ui_check, ui_401 | `admin` / `admin123456` | 登录用账号 |

## 维护提醒

脚本里的期望值**是跟着里程碑走的**，接口长起来之后必须同步改：

- `http_matrix.py` 的 `CASES` 里还有 1 条断言写的是「`/api/doc` 是未实现的接口 → 404/10004」。
  `modules/doc` 一落地它就会一直红 —— **那时它红得对，是脚本该改，不是代码坏了**。
  （2026-10-12：`/api/kb` 已经被 `modules/kb` 实现，原来那条 404 断言已换成正面断言 200/0。）
- `kb_crud.py` 依赖四件事，任一条变了它就会在**第 0 步基线**就红：
  ①V3 种子里的 `admin` / `zhangsan` / `lisi` 还在且密码是 `admin123456`；
  ②`/api/kb` 的五个路径与 `ResultCode` 映射没改；
  ③`kb_info` / `kb_grant` / `kb_doc` / `kb_doc_segment` 四张表**开着头是 0 行**
  （不是 0 行说明上次没清干净，或有人在用这个库）；
  ④本机能起 nginx。第 ⑦⑧ 节会自动判 `SKIP` 而不是 FAIL。
- `kb_authorize.py` 依赖三件事，任一条变了它就会在**第 0 步基线**或**第 1 步建库**就红：
  ①V3 种子里的 `admin` / `zhangsan` / `lisi` 还在且密码是 `admin123456`；
  ②V2 种子的部门还是 `1000 / 1001 / 1002`，且三人的 `dept_id` 分别是 `1000 / 1001 / 1002`
  （脚本里那几个 `DEPT_*` 常量是写死的）；
  ③`/api/kb/{id}/authorize` 的三个路径没改。
  第 ⑨ 节会自动判 `SKIP` 而不是 FAIL。
- `password_flow.py` 依赖三件事，任一条变了它就会在**第 0 步基线**就红：
  ①V3 种子里的 `admin` / `zhangsan` / `lisi` 还在且能登录；②他们的密码仍是 `admin123456`；
  ③`PUT /api/auth/password` 与 `PUT /api/users/{id}/password` 的路径没改。
  它红在第 0 步时，先怀疑这三个前提，别急着怀疑改密逻辑 —— 逻辑的断言都在第 1、2 步。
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
