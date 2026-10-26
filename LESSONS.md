# 开发踩坑与验证约定（存档）

> 这是原 README.md 后半段的**历史积淀**：真机踩过的坑、验证脚本的约定与反例、
> 以及已知环境注意事项。刻意保留原貌、按时间累积 —— 改代码前值得先在这里搜关键词。
>
> 架构 / 启动 / 功能清单等主文档见 [README.md](README.md)；
> 各验证脚本的完整说明见 [tools/verify/README.md](tools/verify/README.md)。

## 验证脚本

自动化部分：`cd kb-java && mvn test`，**534 条**（含 actuator 暴露面、登录限流、客户端 IP 解析、
改密流程、知识库 CRUD、知识库授权、内部回调闸门、内部回调 `#36`/`#37`（30 条）、
文档接口 `/api/doc`（47 条真 HTTP + 7 条桩）、
**文档分片上传（18 条真 HTTP + 15 条暂存区单测）**、
**文档上传与下载（18 条真 HTTP + 2 条限额 + 10 条存储层单测）**、
**删除时清对象文件（事务提交后，含 5 条 `AfterCommit` 单测）**、
**删文档/删库清 kb-ai 切片（2 条 `AiClient` 契约 + 2 条 Service 接线断言）**、
**重建索引：真的投递 + 缺前置先拒绝 + 投递失败补偿（6 条真 HTTP + 8 条单测）**、
**切片原文 `/api/doc/{id}/segments/{segmentId}`（6 条真 HTTP + 3 条单测 + 2 条 `AiClient` 契约）**、
会话与检索调试 `/api/chat/sessions*`、`POST /api/ai/retrieve`（36 条真 HTTP + 6 条 JSON 编解码 +
10 条代理短路/请求拼装 + 4 条权限方向）、
**SSE 问答 `/api/ai/chat`（23 条真 HTTP + 11 条 tee 单测 + 8 条帧化单测）**、
统计看板 `/api/kb/stats`（20 条真 HTTP + 15 条纯单测）、
每用户 AI 配置 `/api/user/ai-config`（25 条真 HTTP，上游是真起的桩 + 14 条加解密纯单测）、
更新时间字段不被写回、异常映射、分页、MyBatis-Plus 装配、调用 Python 的出站客户端与
`AiClient` 契约），全部走 H2 内存库，不依赖本机 MySQL。**出站契约、会话、AI 配置探测与 SSE 问答那几组会真起 HTTP 桩**
（`com.sun.net.httpserver`，只监听回环地址、端口由系统分配），跑完即关。

真机部分在 `tools/verify/` 下，二十四个零依赖脚本（HTTP 状态码矩阵、改密流程、知识库 CRUD、
知识库授权、内部回调闸门、文档元数据接口、**文档上传与下载（真 kb-ai 串起来跑）**、会话与检索调试、统计看板、每用户 AI 配置、
**kb-ai 的解析/切片/检索/回调/SSE 问答**、**Java 那条 `/api/ai/chat` 的 SSE 透传与落库**、
用户/部门管理页、知识库页、**已上线问答页不再显示「尚未实现」占位**、
401 即时跳转、反向回退用的静态站+反代、**kb-ai 索引对账**），用法见 `tools/verify/README.md`。
有四个脚本要外部服务在线：`kb_ai_live.py` 要 kb-ai 已起、`chat_stream.py` / `doc_upload.py` /
`doc_multipart.py` 要 **kb-ai 与后端都起**。
它们缺依赖时**打印 SKIP 而不是 FAIL**，因为那不是被测对象的问题。

```bash
python tools/verify/http_matrix.py       # 9 条契约 × 直连后端/经 nginx 两个入口
python tools/verify/internal_gate.py     # /internal/** 闸门 + #36/#37 契约，31 条通过 / 1 组跳过，× 直连后端 / 经 nginx
python tools/verify/doc_api.py           # /api/doc 五个接口 42 条（含真库的 ON UPDATE 与 JSON 列），自建自清
python tools/verify/doc_upload.py        # 上传→解析→回调→READY→检索→**切片原文**→**重建索引**→下载→删文档/删库清切片 整条链路 52 条（要 kb-ai 与后端都起），自建自清
python tools/verify/doc_multipart.py     # **分片上传**：init→chunk→断点续传→complete，29 条（要 kb-ai 与后端都起；KB_UPLOAD_STAGING 能数暂存区里那几个 .part），自建自清
python tools/verify/preview_probe.py     # 在线预览 §3.5.12：现场造 docx/txt/pdf + 超大 txt，验四类形态与 20 万字符截断，自建自清
python tools/verify/chat_api.py          # /api/chat/sessions 四件套 + /api/ai/retrieve，39 条通过 / 1 条 SKIP（真库的 JSON 列与 ON UPDATE 在这验）
python tools/verify/kb_stats.py           # §3.3.6 统计看板 + V4 迁移，48 条全通过，自建自清
python tools/verify/user_ai_config.py    # 每用户 AI 配置 + V5 迁移，43 条全通过，自建自清（自己起本地上游桩，不打公网）
python tools/verify/kb_ai_live.py         # kb-ai 直连：解析/切片/检索/回调 + SSE 问答，42 条通过 / 1 条 SKIP
python tools/verify/chat_stream.py        # ★ Java 的 /api/ai/chat：SSE 透传、权限下发、两条消息与检索日志的落库、生成路径，44 条通过 / 0 跳过（要 kb-ai 与后端都起；自建自清）
python tools/verify/password_flow.py     # 改密 29 条（含真库断言 updated_at 真的往前走），跑完自动把种子密码改回去
python tools/verify/kb_crud.py           # 知识库 CRUD 34 条，会真的往 MySQL 插/删几行；收尾只核对自己造的行（有 demo 库也能跑）
python tools/verify/kb_authorize.py      # 授权 50 条，同样会动真库、跑完清干净；收尾只核对自己造的行
python tools/verify/reconcile_index.py   # kb-ai 索引对账：默认只读报告，--apply 才调 /ai/purge；清已删库/已删文档的残留切片
node   tools/verify/ui_users.cjs         # 用户/部门管理页 49 条：真登录、真点、真建一个用户、行操作几何对齐 + 灰按钮可聚焦 + 自检清单不谎报
node   tools/verify/ui_ai.cjs            # 我的 AI 设置 14 条：换供应商换地址/换模型清单、自定义清空地址、恢复默认地址
node   tools/verify/ui_kb.cjs            # 知识库页 60 条：两段式删除、跨字段校验、按权限显示按钮
node   tools/verify/ui_doc.cjs           # 文档页 45 条：真上传（塞真文件）→ 轮询到 READY → 在线预览（Markdown 真渲染 + 源码/复制）→ 真下载（字节逐字比）→ 重建索引入口 → 权限反向（要 kb-ai + 后端 + Vite 都起）
node   tools/verify/ui_stats.cjs         # 统计看板 22 条：自建库 + 直接插 3 行检索日志，断言「页面字 = 接口值×100 = 库里那三行」
node   tools/verify/ui_check.cjs         # 未实现接口在页面上是否被显示成「尚未实现」
node   tools/verify/ui_401.cjs           # token 失效时是否当场跳登录页
python tools/verify/static_proxy.py --root kb-web/dist   # 反向回退用的静态站
```

> H2 测不出 MySQL 特有点（`utf8mb4_0900_ai_ci` 排序、JSON 列、全文索引，
> 以及 `ON UPDATE CURRENT_TIMESTAMP` 的行为），所以业务接口改动**必须**用
> `kb_crud.py` / `kb_authorize.py` 在真库上再跑一遍 —— 前者的第 4 节就专门断言
> "编辑后 `updated_at` 真的往前走了"，后者专门验手写 SQL 里的 `deleted = 0` 有没有漏。
> 内部回调那两节同理：`internal_gate.py` 的 E 组（10 条）只有在能连上真库时才跑，
> 钉的是两件 H2 给不出的事 —— **`kb_doc.updated_at` 会被手写 UPDATE 推前**
> （`applyStatus` 的 `<set>` 里刻意不列 `updated_at`，`ON UPDATE` 这才真的生效），
> 以及 **`ai_retrieval_log.segment_ids` 是合法 JSON**（`JSON_VALID` / `JSON_LENGTH` / `JSON_EXTRACT`
> 三条都验）。拿不到 mysql 客户端时整组打 `SKIP`，不伪装成 PASS。
>
> 2026-10-15 起同样的话适用于 **`doc_api.py`**：它跑的是 `/api/doc` 的五个接口，
> 40 条里有三条只有真库能给 —— `extra_meta` 是真 `JSON` 列（MySQL 取回来是
> 规范化后的 `{"k": 1}`，H2 里那列是 `VARCHAR`，给的是原样 `{"k":1}`）、
> `resetForReindex` 之后 `updated_at` 真的被推前（`2026-02-06 10:00:00.000 -> 2026-10-15 20:16:22.287`）、
> 以及 `ORDER BY ..., id DESC` 兜底在真库上确实生效。它自建 2 个知识库 + 6 行文档 +
> 3 行切片 + 1 条授权，跑完按 id 段清干净并核对四张表都回到 0 行。
>
> 2026-10-16 起同样适用于 **`kb_stats.py`**：它验 `GET /api/kb/stats` 与 `V4` 迁移，
> 48 条全通过。真库独有、H2 给不出的四件事：① `V4` 真的落了地（`kb_id` 是 `bigint` 且可空、
> 复合索引 `idx_kb_created` 列序是 `(kb_id, created_at)`、`flyway_schema_history` 到 4）——
> H2 的 `schema-kbdemo.sql` 是按最终形态直接建表的，既不跑 Flyway 也不认 MySQL 的
> `KEY name (col)` 语法；② `created_at` 是 `DATETIME(3)`，**毫秒真的存得住**
> （夹具里那条 `2023-05-03 23:59:59.999` 取回来还是 `.999`），且 `CAST(created_at AS DATE)`
> 把同一天里毫秒不同的行归到一组；③ 真库 `utf8mb4_0900_ai_ci` 下 `ORDER BY question ASC`
> 的实际顺序 —— 期望值由 SQL 自己算，所以中文怎么排都对得上；④ MySQL 的 `AVG(int)` 返回
> `DECIMAL` 时的取整与 Java 的 `Math.round` 一致。另外它的 B/C 两组是
> "拿 SQL 独立重算一遍再比"，C 组还额外断言**统计的范围必须等于 `GET /api/kb` 返回的范围**。
>
> 2026-10-16 起同样适用于 **`user_ai_config.py`**：它验 `/api/user/ai-config` 与 `V5` 迁移，
> 43 条全通过。真库独有、H2 一律给不出的几件事：① `V5` 真的落了地（`flyway_schema_history`
> 到 5、9 列、`api_key_cipher` 宽度真的是 1024、**真的没有 `deleted` 列**、`idx_user` 在）——
> H2 的 `schema-kbdemo.sql` 是按最终形态直接建表、不走 Flyway，也不认 MySQL 的 `KEY name (col)`；
> ② **`updated_at` 真的被推前**（`UPDATE` 的 SET 里刻意不含它 → 靠 `ON UPDATE CURRENT_TIMESTAMP(3)`
> 填），外加对照组「一行所有列都没变时它**不动**」（MySQL 的既定语义：有别的列真的变了才更新）；
> ③ 真库读出来的密文与写进去的是同一串（探测时上游收到的 `Authorization` 就是最初那把明文）。
> 它的上游是**脚本自己起的本地上游桩** —— 既不受外网影响，也不会把测试用的假 Key 发到真实厂商
> 的服务器上。靶子行按真实账号的 `user_id` 删干净并核对回到 0 行；拿不到 mysql 客户端时**整脚本 SKIP**。
>
> 2026-10-15 起同样适用于 **`chat_api.py`**：跑 `/api/chat/sessions*` 四件套与
> `POST /api/ai/retrieve`，39 条通过 / 1 条 SKIP。SKIP 的那条是"下发到 Python 的
> `kbIds` / `deptIds` 内容" —— `kb-ai` 没建，真机上没有对象可断言，这条由 H2 的桩测试覆盖
> （`ChatApiWebTest` 断言下发的是 `deptIds=["1001","1000"]`、`kbIds=["9001","9002","9004"]`）。
> 真库独有、H2 给不出的三件事：① `chat_session.kb_ids` 是真 `JSON` 列（写进去
> `["9002","9004"]`，取回来是 MySQL **规范化后**的文本 `["9002", "9004"]` —— 逗号后多一个空格，
> H2 里那列退化成 `VARCHAR`，给的是原样）；② 删会话时 `chat_session.updated_at` 真的被推前
> （逻辑删除是 `UPDATE ... SET deleted = 1`，语句里**不含** `updated_at`，所以
> `ON UPDATE CURRENT_TIMESTAMP(3)` 生效 —— 注意这与 `chat_message` 那张表**根本没有**
> `updated_at` 是两件事）；③ `ORDER BY COALESCE(...)` 在真库上确实把"没有消息但创建时间很新"
> 的会话排在**有消息**的会话之上。
> 它的判据是**拿 SQL 自己算一遍再和接口比**，不写死"列表应该就是这几条" —— 会话表是应用
> 自己的表，真机上随时有别的会话（第一版就撞上了自己上一次留下的 2 条，把硬编码的 `total=4`
> 打翻）。失败信息里会并排打出"裸用 `last_message_at` 会得到什么顺序"当对照组。
> 它自建 1 个知识库 + 6 个会话 + 4 条消息（id 都在 `992*` 段），中途经 HTTP 建的会话按 id
> 记下来逐一删掉，跑完核对 `chat_session` / `chat_message` / `kb_info` 三张表都回到 0 行。
>
> `ui_users.cjs` 会**真的建一个用户并改他**（后端没有删除用户的接口，只有禁用），
> 跑完要按脚本头部注释里那行 SQL 把它物理删掉。它自带一条保护：
> 测试账号若已存在就直接退出、什么都不写；创建那一步没确认成功，
> **后面所有"点表格行按钮"的动作全部跳过** —— 否则点空会落到别的行上，
> 把真实用户的昵称和状态改掉（第一版脚本就这么污染过 `lisi`）。
>
> `ui_kb.cjs` 同样会**真的建两个知识库再删掉**，用同样的两层保护，收尾时还按
> **名字前缀**兜底强删一遍。它有一条前置条件没法靠接口造出来 ——
> "库里有文档"（文档模块还没实现），所以直接用 `kb_doc` 插一行夹具；
> 拿不到 mysql 客户端时那几条会打 `SKIP`，**不会伪装成 PASS**。
>
> `internal_gate.py` 会登一次 `admin`（登录不落任何行），A~C 组**只发请求、不写库**；
> 但 2026-10-14 起多了个 **E 组**：它必须连真库，会自建一行 `kb_doc` 靶子（id `9900000000001`）
> 和一条 `ai_retrieval_log`，跑完自己 `DELETE` 掉并核对剩 0 行。所以它现在**不是**只读脚本了。
> 它需要真库是因为两组证据 H2 给不出：状态机的版本 / 幂等行为要真的写进 MySQL 才看得见，
> 以及上面那条 `ON UPDATE` 与 JSON 列。拿不到 mysql 客户端时 E 组整组打 `SKIP`。

## 服务守护与日志（2026-10-26）

以前四个服务（Ollama 11434 / kb-ai 8000 / Java 8081 / nginx 80）各开一个黑窗口，
重启机器全停、窗口一关日志也没了。现在统一用 `tools/ops/kb-services.ps1`：

- `start` 幂等（端口在监听就跳过）、`stop` 用 `taskkill /T` 杀整棵 `cmd -> mvn -> java` 树、
  `status` 有 DOWN 时退出码 1、`logs -Name java -Tail 100` 直接看；
- 日志在 `logs\`（已 gitignore），单文件 10MB 轮转成 `.log.1`；nginx 仍写自己的 `nginx\logs\`；
- 登录自启写当前用户的 Startup 文件夹（**不需要管理员**，也不是 Windows 服务）；
  MySQL84 是系统服务（Automatic），守护脚本只等 3306，不负责启停它；
- `watch` 只按“端口是否在监听”判死，不拿健康检查判 —— Maven 冷启动要几十秒，
  健康检查暂时 503 是正常的，按它判会反复重启。

两个踩过的坑，改脚本前先看：

- **`Start-Process -Wait` 会等整棵进程树**。`nginx.cmd start` 拉起的 nginx 是常驻 daemon，
  用 `-Wait` 会永远不返回；改成 `-PassThru` + `WaitForExit(10s)`，再 `Wait-Port`。
  同理，nginx 启动器的 stdout/stderr 必须重定向到文件，否则 daemon 继承调用方的管道句柄，
  `script start | Out-String` 这种写法会一直等 EOF（脚本本身早退出了）。看日志用 `logs` 子命令。
- **`.cmd` 里 `chcp 65001` + 中文注释会被 cmd 当命令执行**。`run-dev.cmd` 原来就是
  UTF-8 + 中文 REM，重定向后 `java.err.log` 里出现 `'系统属性兜底，' 不是内部或外部命令`。
  **`.cmd` 一律 ASCII、CRLF**；中文说明放 README。Git 的 `eol=crlf` 只在重新 checkout 时生效，
  老工作区可能还是 LF（`git ls-files --eol` 能看到 `w/lf`），要手动转。

## 已知环境注意事项

- **Windows 控制台是 GBK，验收脚本的 `print` 不要用 ✅ / ✗ / ⚠️ 这类符号**：
  `reconcile_index.py` 就因此在默认控制台抛 `UnicodeEncodeError: 'gbk' codec can't encode
  character '\u2705'`，对账本身成功了却以退出码 1 结束。用 `[OK]` / `[FAIL]` / `[WARN]`
  这类纯 ASCII 前缀；中文本身 GBK 能编码，不受影响。

- `spring-boot-starter-web` 在 Spring Boot 4 中**已改名**为 `spring-boot-starter-webmvc`，不要照抄 Boot 3 的依赖。
- MyBatis-Plus 在 Boot 4 下必须使用专用 starter：`mybatis-plus-spring-boot4-starter`。
- JDBC URL 的 `characterEncoding` 参数要写 Java 字符集名 `UTF-8`，**不能**写 `utf8mb4`（会抛
  `UnsupportedEncodingException`，且因为连接池懒加载，启动日志看不出异常）。
- **Spring 7 的 `HttpHeaders` 已经不再实现 `MultiValueMap` / `Map`**：`containsKey`、`get`
  这些方法一个都没有了，换成 `containsHeader` / `getFirst` / `headerSet`。照抄 Spring 6 的写法
  编译直接不过。头名匹配仍然是大小写不敏感的（有断言钉住，因为出站拦截器就靠这个前提判断
  「调用方是不是已经放过 `X-Trace-Id`」）。
- **`kb.ai.base-url` 缺失会直接启动失败**（校验在 `config/RestClientConfig` 装配时，与
  `kb.jwt.secret`、`kb.internal.token` 同一套思路）。开发默认值在 `application-dev.yml`，
  指向 `127.0.0.1:8000`；**`kb-ai` 已经建好了**（2026-10-16），它没启动时这个地址打不通是正常的 ——
  出站失败会被收敛成 `40002 知识库服务暂不可用`，那不是 bug。真部署覆盖 `KB__AI__BASE_URL`。
- **出站调用的 120s（SSE）只约束「等到 Python 开始响应」**，不是整条流的硬上限。
  实测依据：JDK 的 request timeout 从发出请求算到收到响应头（`JdkClientHttpRequestFactory`
  把它映射成 `HttpRequest.timeout`），body 是拿到流之后惰性读的 —— 一次回答生成三分钟
  不会被掐断，这正是 SSE 要的行为。**代价**：Python 若在流中途彻底卡死且不再发任何字节，
  Java 侧这次调用会一直挂着；要治它得另做一套带读超时的流实现，目前记为已知缺口。
- 本服务默认端口 `8081`；前端开发服务器 `5173`；nginx `80`。
- **`8081` 与接口文档里的 `8080` 不冲突，两边都不要改。** 文档 §1.1 那一行是
  `| 默认端口 | Java 8080，Python 8000 | Docker Compose 内网互通 |`，
  同一节的 Python 侧写的是 `http://kb-ai:8000/ai/**` —— `kb-ai` 是**容器主机名**。
  也就是说 8080 指的是 compose 网络**内部**的端口；本机没有 Docker，它从未生效过。
  8081 是 2026-09-23 定的：当时沙箱会话注入了 `SERVER__PORT=5114`，5114 恰好被占用，
  Tomcat 绑定失败、进程直接退出（且失败日志没 flush，界面上像"启动到一半就没了"），
  于是加了 `KbApplication#workaroundHostInjectedServerPort()` 的兜底值 `8081`，
  `application.yml` 里也是同一个值。
  这个值现在散落在**三十来个文件、近百处**（`application.yml`、`KbApplication`、
  `start-all.cmd`、`nginx/*`、`vite.config.js`、`kb-web/.env.example`、
  `HealthController`、`SecurityConfig`、`tools/verify/*`、`kb-ai/*` …）。
  （原先这里写的是"18 个文件、51 处"—— 那个数字是 2026-09-23 数的，之后每加一个模块或
  一个脚本它就烂一次。硬编码的计数不值得维护，真要数就现跑 `git grep -c 8081 | wc -l`。）
  真要换成 8080，`git grep -n 8081` 就是改动清单，改完还得重跑 nginx 反代、Vite 代理、
  CDP 验证三套东西，收益为零，所以维持 8081。
  （接口文档是飞书云文档的转录稿，源头不在本仓库，**不要为了对齐端口去改它**；
  真要改，应该改飞书那份原件。）
- 本机可能注入临时环境变量 `SERVER__PORT`，它的优先级高于 `application.yml`；
  `KbApplication` 里已做系统属性兜底，不必手动传 `--server.port`。
- **登录限流是进程内实现，不是 Redis**（文档 §1.4 标的是「Redis 限流命中」，本机没装 Redis）。
  三个后果都要知道：①**多实例部署时阈值变成 N 倍**，攻击者轮流打就绕过了；
  ②**重启后计数清零**，正在生效的锁定会消失；③扩容不会共享计数。
  这是刻意先堵「登录接口可被无限爆破」这个更严重的问题，代价是单实例语义。
  将来上 Redis 只需替换 `security/LoginRateLimiter` 的实现，调用方不用改。
  参数在 `application-dev.yml` 的 `kb.login-rate-limit.*`。
- **`/api/auth/login` 上两种失败对应两种 HTTP 状态**：`10002 用户名或密码错误` → **401**，
  `10005 请求过于频繁` → **200**。这不是笔误，是文档 §1.4 的原样规定
  （前端 `http.js` 因此特意把登录接口自己的 401 排除在"登录态失效"之外，
  否则用户输错密码会被当场踢回登录页、看不到错误提示）。
- **改密码失败返回 `10001` / HTTP 400，不是 `10002` / HTTP 401**，哪怕失败原因是"原密码错"。
  401 会被前端当成登录态失效而清 token + 跳登录页 —— 用户只是敲错一个字就被踢出去、
  还不知道为什么。改密码成功则相反：`200` 但**当前这个 token 也立即作废**，
  前端拿到 200 之后必须提示"请重新登录"（前端已接：顶栏账号 →「修改密码」，
  见 `kb-web/src/components/ChangePasswordDialog.vue`，成功后清 token 跳登录页）。
- **`/internal/**` 走共享密钥而不是 JWT，并且有两层**（文档 §1.1、§1.2、§3.7）：
  那是 Python（`kb-ai`）的回调入口，鉴权头是 `X-Internal-Token`。
  `kb.internal.token` 配在 `application-dev.yml`（**公开的开发默认值**），
  缺失或短于 16 字节会**直接启动失败**，仍等于仓库默认值时启动打一条 WARN ——
  与 `kb.jwt.secret` 同一套处理逻辑，理由也一样：放行等于谁都能伪造回调，
  一律拒绝又退化成不可用，所以宁可起不来。
  被拒时返回 **401 + `10002`**，文案覆盖成「内部接口凭据缺失或无效」：
  按 RFC 7235，缺凭据＝没通过认证，用 403（"知道你是谁但不能干"）不准确。
  代价要记住：前端一旦去调 `/internal/**`，`http.js` 会把它当成登录态失效而清 token，
  **前端不许调它**（它只走 `/api/**`）。
  第二层在 nginx：`location ^~ /internal/` 一律 `return 404`（落实文档 §1.1
  "网关层禁止外网暴露"），请求根本到不了后端，**即使带着正确密钥也照样 404**。
  本机联调时 Python 应直连 `http://127.0.0.1:8081/internal/...`，不要走 80 端口。
  `#36`/`#37` 两个回调 Controller 2026-10-14 已落地（`modules/internal`），
  **响应体仍走统一返回体**（`{code, message, data, traceId}`）、不是裸 `{"accepted": true}` ——
  这条在《跨服务契约待定项》的 ⑥ 里挂着，**2026-10-16 真机联调确认按统一返回体解析通了**
  （`kb_ai_live.py` 的 D 组：Python 打真后端拿到 `code=0` + `data.accepted=false/DOC_NOT_FOUND`）。
  另外 `#36` 的 `data` 除 `accepted` 外还多了 `applied` / `reason`（见下面那条），
  这三个字段的分工不一样：**只看 `applied` 会把"不受理"当成功**——
  `accepted=false` 才是"调用方数据有问题，应当告警排查"（Python 侧已按这个改）。
- **授权接口的三条既定语义，改之前先看这里**（文档 §3.4）：
  ①**重复授权一律 `20003`，不做 upsert** —— 判定口径是"同一主体"
  （`kbId + subjectType + subjectId` 相同），**不看 `permLevel`**。
  也就是说把某个部门从 READ 提到 WRITE **不能靠"再授一次"完成**，
  必须先 `DELETE` 掉那条再授，或者用 `replace=true` 整批覆盖。
  ②**`Idempotency-Key` 只收下并记日志，不产生任何效果**（要真做需要幂等表或 Redis，
  本机没有 Redis）。同一批重复提交，第一次全成功、第二次全是 `20003` ——
  **不要以为带上它就安全了**。③**授权名单只要该库 READ 权限就能看**，
  而 INTERNAL 库的 READ 是全公司都有，所以 INTERNAL 库的授权名单对全体登录用户可见。
  这是文档 §3.4.2 的规定，属已知的信息暴露面，不是 bug。
- **`@Valid` 不会自动级联到集合元素**：`AuthorizeReq.grants` 是 `List<GrantItemReq>`，
  字段上不加 `@Valid` 的话，`GrantItemReq` 里那些 `@NotBlank` / `@Pattern`
  **一条都不会执行** —— 请求照样 200，非法值一路进到 Service。这类静默失效很难在
  接口层面发现（只有落库数据看着不对），所以写嵌套校验时务必回头确认。
- **Element Plus 的弹层"可见"不等于"可以点"**（真机验证脚本的坑，2026-10-13 实测）：
  `el-tree-select` 的下拉有 zoom 动画，节点在**动画还没结束**时 `offsetParent` 就已经不是
  `null` 了 —— 这时量出来的 `getBoundingClientRect()` 是错位的，按它去点会落在弹层外面，
  弹层直接关掉、什么都没选中。正确顺序是「等节点出现 → 再等动画结束（~700ms）→
  **重新量一次**坐标」，并且点之前先发一次 `mouseMoved`。判断有没有点空的办法：
  `document.elementFromPoint(x, y)` 看看那一点上到底是谁。
- **验证脚本"如期变红"不一定是坏事，要分清是代码退化还是里程碑推进**：
  `ui_check.cjs` 原本盯的是「知识库」页 + `GET /api/kb`，等 #23 把 `/api/kb` 实现掉之后
  它必然失败（3 条断言挂在"页面里不该有真数据"上）。2026-10-13 换到 `/chat` +
  `POST /api/ai/chat`；2026-10-26 SSE 问答也上线，它第二次变红 —— 这次把断言整体反过来：
  占位必须消失、空 question 必须返回 400 + 10001（不是 404 + 10004），不再需要成对换
  `KB_ROUTE` / `KB_ENDPOINT`。别把脚本删了，它防的那个 bug（后端把 4xx 兜底成 500、
  前端把 axios 英文原话显示出来）依然存在，只是换了个地方发生。同一件事在
  `http_matrix.py` 上也发生过一次，脚本头部都留了记录。
- **`20003` / `20004` 是 HTTP 200 + 业务码，不是 4xx**：它们表示"这一条不行"，
  整批整体仍是 200，具体哪条失败看 `data.failedItems`。
  同样是 `10001`，出现在 `failedItems` 里（逐条参数错，如 `subjectId` 不是数字）
  时 HTTP 是 **200**；作为整个请求被拒（如 `permLevel` 非法、`grants` 为空）
  时 HTTP 才是 **400**。这两处别混。
- **知识库页的「编辑 / 授权 / 删除」按权限显示 —— 但界面上的隐藏不是权限本身**
  （2026-10-14 先选了"全部显示"，2026-10-15 起改为按权限隐藏，这段是更新后的口径）：
  `GET /api/kb` 的列表项现在带 `myPermLevel`（由后端按「创建人 → `MANAGE`；命中授权 →
  该条 `perm_level`；`INTERNAL` → `READ`；多条取最高」算好下发，前端**不要**自己再推一遍，
  口径分叉必然不一致），前端据此隐藏无权限的按钮，没权限的行显示「只读」。
  为什么当初先选"全部显示"：那时列表项里没有这个字段，也不能拿 `ownerName` 去猜
  （被授到 `MANAGE` 的人不是 owner，这么猜会把合法的管理入口藏掉），
  而**误藏**（真正有管理权的人看不到入口，以为功能没做）比**误显示**（点了被后端 403 拒）更糟。
  两件事现在同时存在、缺一不可：① UI 上按钮不显示；② **绕过按钮直接打接口仍然 403 / `10003`**
  —— 后者才是安全边界，**不能因为"按钮已经藏了"而删掉那条断言**，
  否则就是把一个安全边界换成了一段 UI 巧合。
- **删除是两段式的，第一段必须静音**：`DELETE /api/kb/{id}` 不带 `force` 时，
  若库内还有文档就返回 `20002`（**HTTP 200**，什么都不删），前端这时才问"要不要级联"。
  `20002` 走的是 `http.js` 的「HTTP 200 + 业务码非 0」分支，那里**默认会弹一条红色 toast** ——
  不处理的话，用户会先看到一条"禁止删除"的红字，紧接着才是询问框，像出错了。
  做法是给这次请求挂 `silent: true`，而且**只静音这一条路径**：
  `403/404/5xx` 走的是另一个分支、不认 `silent` —— 那些一定是异常，
  静默会让用户以为"按钮点了没反应"。反向回退验过：去掉这个透传，只有那一条断言变红，
  且红色文案正是 `知识库下仍有 1 个文档，禁止删除…`。
- **别在页面上对错误"再弹一次"**：`api/http.js` 对**所有**被拒的请求已经用后端 message
  弹过 toast 了，它挂在错误对象上的 `displayMessage` 就是那句中文。页面再
  `ElMessage.error(e?.displayMessage || ...)` 一次，屏幕上会同时出现**两条一模一样的红字**
  （实测确认：重名建库时真的是 2 条，一条带 traceId、一条不带）。
  正确写法是 `if (!e?.displayMessage) ElMessage.error(e?.message || '…')` ——
  只在"不是 axios 拒绝、而是本组件自己抛的错"时才自己提示。
  页面真正该管的是**业务码分支**（如 `20002`），不是把后端的话再说一遍。
- **断言 toast 不能用 `offsetParent` 判可见性**（验证脚本的坑，2026-10-14 实测）：
  Element Plus 的 `.el-message` 是 `position: fixed`，而按规范 **fixed 元素的
  `offsetParent` 恒为 `null`** —— 用 `e.offsetParent !== null` 过滤得到永远是 0 条，
  于是"这一步不该有红色提示"这类断言会**静默变成空转**，明明弹了红字也照样 PASS。
  改用 `getBoundingClientRect()` 的宽高 + `getComputedStyle(e).opacity`。
  另外也别去 `document.querySelectorAll('.el-message').forEach(e => e.remove())` 清屏 ——
  那些节点是 message 实例持有的，直接摘 DOM 会让它记的引用变孤儿；
  等它自然过期（默认 3s）更稳。
- **还原源码后要 `touch` 一下再编译**：用 `shutil.copy2` / 从压缩包解出来还原文件时
  mtime 是旧值，Maven 增量编译会据此认为 class 没过期，于是**继续跑带旧逻辑的 class**。
  症状是"改了代码但行为没变"，或反向回退时"还原了却还是红的"。
  验证某个改动是否真的生效，最省事的办法是 `mvn -o clean test` 或先 `touch`。
- **`updated_at` 不会自己往前走，除非你主动放它走**（2026-10-12 首次实测，2026-10-14 补全）：
  MySQL 的 `ON UPDATE CURRENT_TIMESTAMP` 只在**该列不出现在 UPDATE 的 SET 子句里**时才触发，
  而 MyBatis-Plus 的 `updateById(entity)` 会把实体上每个非空字段都拼进 SET ——
  于是"查出来 → 改一个字段 → 整个存回去"这个最常见写法，会把**查出来的那个陈旧的 `updatedAt`**
  一起写回去，`ON UPDATE` 永不生效。
  修法是在实体上标 `@TableField(updateStrategy = FieldStrategy.NEVER)`，
  让 MP 不把这一列写进 SET。**四个有 `updatedAt` 的实体现在都标了**
  （`KbInfo` 2026-10-12、`SysUser`/`SysDept`/`KbGrant` 2026-10-14）。
  其中 `SysUser` 是**真的会踩**：编辑用户、禁用、管理员重置密码、自助改密四条路径
  都是"先查出来再 `updateById`"；另外两个眼下没有 UPDATE 路径，属于潜伏位。
  这个坑**H2 测不出来**（H2 没有 `ON UPDATE` 语义），H2 只能断言"拼出来的 SQL 里不含
  `updated_at`"（`UpdatedAtNotWrittenOnUpdateTest`），"不含之后数据库是否真的会填"
  必须由真库回答 —— `password_flow.py` 里那两条断言就是干这个的。
  反面证据留档：同一份 `password_flow.py` 在**加注解之前构建**的 8081 上跑，
  两次改密之后 `updated_at` 都还是种子值 `2026-10-11 13:18:52.346`（红）；
  在带注解的新构建上跑同一份脚本，变成 `2026-10-14 17:43:50.558`（绿）。
  **反向也要记一笔**：不是所有表都得这么防。`kb_doc` 的更新只有一条手写 SQL
  （`KbDocMapper#applyStatus`），`<set>` 里刻意不列 `updated_at` → `ON UPDATE` 会**真的**推进它。
  这两件事只能在真库上分别验（`password_flow.py` 管前者、`internal_gate.py` 的 E 组管后者），
  H2 两边都测不出来。
- **`accepted: true` 不能证明「改了」**（2026-10-14）：`#36` 回调最初按文档只返回 `accepted`，
  于是「幂等被吞掉」和「真的流转了」在响应里长得一模一样，联调时只能靠猜。
  现在 `data` 多两个字段：`applied`（这次到底改没改）与 `reason`（没改的原因：
  `DUPLICATE` / `STALE_VERSION` / `UNKNOWN_VERSION` / `ILLEGAL_TRANSITION` / `CONCURRENT_UPDATE` / `DOC_NOT_FOUND`）。
  **踩过的坑**：给 `applied` 写的测试第一版是假绿 —— 用例只验"没传 `errorMessage` 时它没被写坏"，
  而当时的变异（把 `errorMessage` 无条件透传）恰好不动那条路径，于是 30 条全绿、
  看着像"修好了"。改成在一个**非 `FAILED`** 的请求里明确塞一个 `errorMessage`
  （断言它不该被写进 `READY` 的文档），变异才如期变红、且只红那一条。
  **代码注释描述的意图不是测试** —— 断言必须落到"能观测到的差异"上。
- **写 H2 夹具别随手挑 ID**（2026-10-14）：测试共用一个内存库，同一个 ID 被两个测试类
  各插一行就会 `DuplicateKey`，而且报错出现在**先写好的那个测试**里，看着像它坏了。
  现在按用途划段（种子库 9001~9004、用例自造库 910x/920x、授权 950x、种子文档 9601~9602、
  种子切片 9701~9703、级联用例 9801/9901、回调用例 9810~9819），每个夹具文件头都写着这张表。
  同理，`schema-kbdemo.sql` 的建表列必须**覆盖实体映射的每一列** —— `selectById` 会 SELECT
  全部映射列，少一列就是运行时 `Column not found`，而这条只在真跑到那条语句时才炸。
- **前端"看不见"不是权限**（2026-10-14）：`GET /api/kb` 的列表项现在多一个
  `myPermLevel`（对文档 §3.3.2 的契约补充），前端据此隐藏「编辑 / 授权 / 删除」按钮。
  但**隐藏按钮只是界面提示** —— 谁都能直接发请求，真正的闸门是后端的
  `KbPermissionService#requireManage`。所以两件事必须同时存在，缺一不可：
  ① UI 上按钮不显示（`ui_kb.cjs` 断言 `edit/auth/del` 三项的可见性为 false）；
  ② **绕过按钮直接打接口仍然 403 / `10003`**（同一段脚本用页面内的 `fetch` 验，
    这条**不能因为"按钮已经藏了"而删掉**，否则就是把一个安全边界换成了一段 UI 巧合）。
  反向回退留档：用改前的 `KbListView.vue` 另建一份产物、跑**同一份**脚本 →
  红了 3 条（按钮可见性、只读占位、页面口径文案），
  而"绕过按钮仍被拒"那两条**两边都是绿的** —— 红的方向对，说明断言量的是前端改动。
- **nginx 在 Windows 是前台进程，而且会被沙箱在两次工具调用之间回收**：
  从工具里直接跑 `nginx.exe` 会被 SIGTERM（"启动成功"只是假象），
  用普通 `subprocess.run` 也一样。可行的做法是
  `subprocess.Popen(..., creationflags=DETACHED_PROCESS|CREATE_NEW_PROCESS_GROUP, stdin=DEVNULL, close_fds=True)`，
  **并且把"起 nginx"和"跑验证脚本"放进同一次工具调用** ——
  分两次调用的话，第二次开始时 nginx 已经被回收了，
  于是经反代那几条会全部失败（或者被脚本判成 SKIP），看起来像代码坏了，其实只是进程没了。
  另外 Git Bash 会把 `taskkill /F /PID x` 里的 `/F` 改写成路径 `F:/`，
  要用 Python 的 `subprocess.run(['taskkill','/F',...])` 绕开。
- **本仓库的 `.cmd` 脚本一律纯 ASCII（英文提示），这没有偷懒，是必须的**：
  实测过一次「`chcp 65001` + 中文」的批处理，cmd.exe 读文件时丢了字节偏移，
  把注释的尾巴当命令执行，脚本自己根本没跑到（几百行 `is not recognized` +
  `Maximum setlocal recursion level reached`）。
  另外批处理还有两个坑：**块内的 `echo` 不能出现裸 `(` `)`**（那个 `)` 会提前闭合 if/else 块），
  **不能出现 `!`**（会被 `setlocal EnableDelayedExpansion` 吃掉）。
  中文说明都放在 `.md` 里（UTF-8，各编辑器/网页都正常）。
- **MySQL 不会在 `COMMENT` 子句里拼接相邻字符串字面量**（2026-10-16 真机上踩到，可 3 行复现）：
  `SELECT 'a' 'b'` 得 `ab`（值上下文里会拼），但
  `CREATE TABLE t (x INT COMMENT 'aa' 'bb')` 直接 **1064 语法错误**。
  `V5` 迁移里有一列注释写成了跨行两个字符串（想说清 `VARCHAR(1024)` 那个宽度算式），
  于是**后端在真库上根本起不来** —— `Migration of schema kb_platform to version "5" failed`。
  报错信息把错处指在第二行那个字符串上（`near ''宽度按最坏情况算：…'`），
  看起来像"中文或全角括号有问题"，跟真正的原因差着十万八千里。
  **H2 也不走 Flyway**（测试 profile 里 `spring.flyway.enabled: false`，
  `schema-kbdemo.sql` 是按最终形态直接建表），所以 `mvn test` 全绿照样发现不了。
  规矩：**迁移脚本里的 `COMMENT` 一律写成一个字面量、一行内写完**，长说明放到文件头的注释块里。
- **Flyway 迁移失败会留下"失败记账"，不清掉下次启动直接拒绝**（承接上一条）：
  MySQL 的 DDL 不是事务性的，飞了一半失败时 `flyway_schema_history` 里会留下
  `version=5, success=0` 那一行，之后每次启动都会 `Detected failed migration to version 5`。
  修法是 `DELETE FROM flyway_schema_history WHERE version = '5' AND success = 0;` ——
  这**不是**"手工改库"（§5.2 禁的是绕过迁移去改业务表结构），改的是迁移工具自己的记账，
  而且那次迁移实际什么都没建成（`user_ai_config` 不存在，已核对）。
  更稳的排查顺序：**先拿 `mysql.exe` 把修好的 `.sql` 整个喂一遍**（`subprocess` 的 `input=`），
  确认能过再去 `mvn package` + 起服务 —— 省掉一轮一分半的打包。
- **`kb.ai.crypto-key` 缺失或不是 32 字节 → 直接启动失败**（2026-10-16，与 `kb.jwt.secret`、
  `kb.internal.token` 同一口径，绝不降级成明文存储 —— 那种降级没有任何外部症状）。
  开发默认值在 `application-dev.yml`（**公开的丢弃式值**），生成方式 `openssl rand -base64 32`，
  覆盖用 `KB__AI__CRYPTO_KEY`。校验是**独立方法** `AiProperties#validateCryptoKey()`，
  **刻意不挂在 `validate()` 里**：`validate()` 由 `RestClientConfig` 调用，
  两者绑一起会让"只想测出站超时"的最小装配（`ApplicationContextRunner` 只挂
  `RestClientConfig` 的那些测试）也得凭空配一个密钥 —— 这么写一次打红了 15 条无关测试。
  现在失败点落在真正用它的 `ApiKeyCipher` 构造函数上（它也是 `@Component`，
  「缺密钥就起不来」这条性质不变，报错栈更好读）。
  **换掉主密钥的后果**：库里所有密文都解不开，表现为"用户明明配了 Key，测试连接却说没配置"
  （`40006`）—— 不用清表，让用户重填一次即可。
- **用户 API Key 那层加密的边界要说清楚，别夸大**：`AES-256-GCM` + 每条随机 12 字节 IV +
  `AAD` 绑 `user_id`（防"密文搬到别人那一行"）。它防的是**读侧**泄漏 ——
  库被备份/导出、有人顺手 `SELECT` 那张表、异常堆栈或 SQL 日志把凭据带出去。
  它**不防**已经能读到应用配置（拿到 `kb.ai.crypto-key`）的人；要更进一步得把密钥交给 KMS，
  那是部署阶段的决定。另外 `cryptoKey` 与 `apiKey` 字段都标了 `@ToString.Exclude`：
  它们是 `@Data` 类，不标就会跟着 `log.debug("row={}", row)` 进日志。
- **「我的 AI 设置」页的三条约定，改页面之前先看这里**（2026-10-16）：
  ①**Key 输入框永远是空的**。后端只回打码值（`sk-****3f2a`），明文谁都拿不到（`GET` 连解密都不做），
  所以刷新/重新打开后这个框一定是空的；**不要把 `apiKeyHint` 回填进去** ——
  那会把一串星号当成新 Key 存进库。②**空值 = 不改**，清空必须点「清空已保存的 Key」
  （走独立的 `DELETE /api/user/ai-config/api-key`）。③模型清单来自「测试连接」
  （后端代发一次上游 `GET /models`），下拉可搜索可手填；
  **`40005` 说的是"这个地址没有 `/models`"，不是"Key 无效"** —— 这条码与 `40004` 分开就是为了
  避免用户去换一把本来没问题的 Key（万一把两个码合并，前端那支"先核对地址"的提示也就没了）。
