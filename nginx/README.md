# nginx ｜ 部署与反代

仓库三个文件夹里的第三个。职责只有两件事：

1. **静态托管** `kb-web/dist`（`npm run build` 的产物）
2. **把 `/api` 反代到** `127.0.0.1:8081`（kb-java）

## 本目录是什么

```
nginx/
├── conf/
│   ├── nginx.conf        主配置：worker、日志格式、gzip、traceId map、反代公共头
│   ├── mime.types        精简版 MIME 表（自带一份，见文件头注释说明原因）
│   └── conf.d/
│       └── kb.conf       唯一站点：静态托管 + 反代 + 缓存 + actuator 隔离
├── logs/                 运行时生成（已 gitignore）
├── temp/                 运行时生成（已 gitignore）
├── nginx.cmd             start / stop / restart / reload / test / status
└── README.md
```

**这里没有 nginx.exe。** 本目录只放配置，可执行文件在别处（见下）。

**`nginx.cmd` 是纯 ASCII（英文提示），别往里加中文，也别加 `chcp`。**
这不是偷懒：实测「`chcp 65001` + 中文」的批处理会让 cmd.exe 读文件时丢字节偏移，
把注释尾巴当命令执行，脚本自己一行都跑不到（几百行 `is not recognized` +
`Maximum setlocal recursion level reached`）。
同一份脚本里还有两个必须避开的坑：**if/else 块内的 `echo` 不能出现裸 `(` `)`**
（那个 `)` 会提前闭合块，后续输出全乱），**不能出现 `!`**（会被
`setlocal EnableDelayedExpansion` 吃掉）。中文说明都写在本文件里。

## 前置：nginx 装在哪

本机已经装好了（2026-10-09 实测）：

```
D:\develop\nginx-1.30.4\nginx-1.30.4\nginx.exe     nginx/1.30.4
```

注意解压出来**多套了一层同名目录**，`nginx.cmd` 里已经把这个路径写进查找列表了。

`nginx.cmd` 的查找顺序：`%NGINX_HOME%` → `D:\develop\nginx-1.30.4\nginx-1.30.4` →
`D:\develop\nginx*`（含多一层）→ `C:\nginx` → `D:\nginx` → 本目录 → `PATH`。
想写死就改文件里 `set "NGINX_EXE=..."` 那一行的注释。

⚠️ **不要把 nginx 发行版解压进本目录** —— 它自带 `conf\nginx.conf` 和 `conf\mime.types`，
会直接覆盖这里的两份配置。

## 启动 / 停止

```cmd
cd F:\AllBigProject\kb-platform\nginx
nginx.cmd                :: 等同 start（双击本文件也行）
nginx.cmd start
nginx.cmd stop
nginx.cmd restart
nginx.cmd reload         :: 改完 conf/ 下的 .conf 后用
nginx.cmd test           :: 只检查语法，不启动
nginx.cmd status
```

打开 <http://localhost/>。

**顺序**：先 `npm run build` 出 `dist/`，再启动 nginx。dist 不存在时脚本会提示，
但照样启动 —— 那种情况下打开页面是 404。

> 重新 `npm run build` **不需要** reload nginx：静态文件是每个请求现读磁盘的，
> 文件名带内容 hash，改名即生效。只有改了 `.conf` 才需要 reload。

## 为什么必须带 `-p`

`nginx.cmd` 实际执行的是：

```cmd
nginx.exe -p F:/AllBigProject/kb-platform/nginx
```

这个 `-p`（prefix）不能省，它决定三件事：

1. `logs/` 和 `temp/` 写到哪儿（不带就写到 nginx 安装目录）
2. `-c` 的默认值：`<prefix>/conf/nginx.conf` —— 正好是我们这份
3. `include mime.types;`、`include conf.d/*.conf;`、以及 `kb.conf` 里的
   `root ../kb-web/dist;` 这些**相对路径的基准**

第 3 条最容易踩：nginx 的 `include` 相对路径是以**主配置文件所在目录**为基准解析的，
而 `root` 这类指令的相对路径是以 **prefix** 为基准。所以目录结构一旦定成这样，
`-p` 就不能变。

## 配置里几个不显眼但关键的地方

| 配置 | 为什么 |
|---|---|
| `try_files $uri $uri/ /index.html` | 前端用 history 模式路由，刷新 `/kb` 会真的打到 nginx。少了这行 F5 就是 404 |
| `client_max_body_size 200m` | nginx 默认只有 1m。不改的话上传大文件会被 nginx 用 413 先拦掉，**后端日志里什么都看不到**，很容易误判成前端 bug |
| `location /assets/` 长缓存 + `index.html` no-store | 构建产物名带 hash 可以永久缓存；index.html 缓存住就会去请求已删除的旧 chunk，页面白屏 |
| `proxy_buffering off`（仅 `/api/ai/chat`） | SSE 流式问答必须关缓冲，否则「逐字输出」会变成「等全部生成完一次性吐出」 |
| `map $http_x_trace_id $trace_id` | 前端没带 traceId 时用 `$request_id` 兜底，并对客户端传来的值做格式白名单校验（与 kb-java 的 TraceIdFilter 同一套规则） |
| `log_format ... trace=$trace_id` | 用 `$trace_id` 而不是 `$http_x_trace_id`：前者是**实际发给后端的值**，后者只是客户端原样传来的头，前端没带时会记成 `-`，两边就对不上号了 |
| `proxy_set_header X-Real-IP $remote_addr`（`/api/` 与 `/api/ai/chat`） | 登录限流的 IP 维度靠它。**用 `X-Real-IP` 而不是 `X-Forwarded-For`**：前者是**替换**语义，客户端伪造的同名头会被覆盖掉；而 `$proxy_add_x_forwarded_for` 会把客户端传来的值拼在最左边，那一段正是攻击者可控的。实测：客户端带 `X-Real-IP: 198.51.100.9` 经 nginx 进来，后端日志记的是 `127.0.0.1`；直连 8081 带同样的头则被采信（见 kb-java 的 `security/ClientIp`） |
| `/actuator/` 只 `allow 127.0.0.1` | **纵深防御的第二层**。里层（SecurityConfig）2026-10-11 已收口：只放行 `/actuator/health`，其余 `/actuator/**` 匿名 401、已登录 403，且 health 的 `components` 明细限 `KB_ADMIN`。nginx 这层不依赖应用状态，所以留着；副作用是从别的机器访问本站时 `/actuator/*` 会 403 |
| `server_tokens off` | 错误页不暴露 nginx 版本号 |

## 端口

默认 `listen 80`（本机实测空闲）。

如果 80 被占（比如 `D:\develop\nginx-1.22.0-tlias` 那个为别的项目配的 nginx 正在跑），
有两种处理：

```cmd
:: 先看是谁占了
netstat -ano | findstr ":80 "
```

- **改端口**：编辑 `conf/conf.d/kb.conf`，把 `listen 80 default_server;` 改成 `listen 8080;`，
  然后 `nginx.cmd reload`。访问地址相应变成 <http://localhost:8080/>
- **或者**把那个 nginx 停掉。注意同一个 nginx 只有一份 `conf`，两个项目**不可能**
  共用同一个 nginx 实例的 80 端口 —— 本项目是靠 `-p` 把 prefix 指到本目录，
  和它完全隔离的，各起各的进程互不干扰（但同一端口只能有一个）。

## 排错

| 现象 | 原因 |
|---|---|
| 打开是 404，且页面很朴素 | `kb-web/dist` 不存在或为空，先 `npm run build` |
| 页面能开，接口报「网络异常」 | 后端没起。看 `kb-java/run-dev.cmd`；此时 `/api` 会返回 502 |
| 刷新子路径 404 | `try_files` 那行被删了 |
| `nginx.cmd` 报「没找到 nginx.exe」 | 路径不在查找列表里，改脚本里的 `NGINX_EXE` |
| 启动后立刻退出 | 看 `logs\error.log`，一般是 80 被占或 conf 有语法错 |
| 中文日志乱码 | 控制台代码页问题，不影响功能；`logs\` 里的日志文件是 UTF-8 |
| 上传大文件报 413 | `client_max_body_size` 被改小了 |

## 实测记录（2026-10-09）

用「桩后端」（监听 8081 并把收到的 `X-Trace-Id` 原样回显）跑过一轮，结果：

| 检查 | 结果 |
|---|---|
| `nginx -t` | syntax ok / test successful，**零警告** |
| `GET /` | 200 `text/html; charset=utf-8`，408 字节 |
| `GET /kb`、`/chat`（history 深链） | 200，回落 index.html |
| `GET /does-not-exist` | 200（SPA 兜底的必然结果，未知路径由前端 `NotFoundView` 显示 404，**不要拿 HTTP 状态判断页面是否存在**） |
| `GET /assets/index-*.js` | `Cache-Control: public, max-age=31536000, immutable` |
| `GET /index.html` | `Cache-Control: no-store, must-revalidate` |
| `GET /api/health` 带 `X-Trace-Id: 7d63252215f84b19` | 后端收到同值；access.log `trace=7d63252215f84b19` |
| `GET /api/health` 不带 traceId | 后端收到 `$request_id`（32 位十六进制），access.log 同值 |
| `GET /api/health` 带非法字符 / 100 字符超长 | 被 nginx 白名单拦下，换成新生成的 32 位；access.log 与后端所见一致 |
| `GET /actuator/health`（本机） | 200；匿名只有 `status`，带 `KB_ADMIN` 的 token 才有 `components` |
| 开发态 `npm run dev` | 5173 起来，`/api/health` 经 Vite 代理到 8081，traceId 同样透传 |

另外把 `nginx.cmd` 的每个子命令都跑过一遍（2026-10-09，重写为纯 ASCII 之后）：
`test` / `start` / `status` / `stop` 全部 `exit=0`，输出零乱码；
`start` 之后 80 端口在听、`GET /` 返回 200，`stop` 之后 80 立刻释放。

再用**真 kb-java + 真 nginx**跑了一遍完整链路：`/api/health` 经 80 返回
`{"app":"kb-java","port":"8081",...}`，`/actuator/health` 的 `status=UP`
（概览页是用 admin 登录态去调的，所以带 `KB_ADMIN` 身份、能看到
`components.db.status=UP`；换成匿名 curl 就只有 `status`），浏览器打开 <http://localhost/> 概览页显示的正是这份真实数据，
且页面里「前端发送 / 响应头返回 / 响应体」三处 traceId 一致。
