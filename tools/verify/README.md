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

## 二十四个脚本 + 两个共用模块

### `http_matrix.py` —— HTTP 状态码 / 业务码矩阵

契约里「HTTP 状态」和「业务码」是两个独立的量，一个接口对不对要看这两个值。
脚本把每条契约写成一行，并且**在两个入口各跑一遍**：直连 8081（证明后端本身对）、
经 nginx :80（证明反代没吃掉状态码）。

```bash
python tools/verify/http_matrix.py
KB_SKIP_NGINX=1 python tools/verify/http_matrix.py     # 只打后端
KB_BACKEND=http://127.0.0.1:9000 python tools/verify/http_matrix.py
```

### `internal_gate.py` —— `/internal/**` 闸门 + `#36`/`#37` 契约（通过 31 / 跳过 1 组）

A~D 组走"两个入口各跑一遍"，但两个入口的**期望结果完全不同**，这正是它单独成篇的理由：

| 入口 | 期望 | 为什么 |
|-|-|-|
| 直连后端 | 不带 `X-Internal-Token` → **401 + `10002`** | 共享密钥闸门（`security/InternalTokenFilter`） |
| 直连后端 | 密钥正确但参数不合法 → **400 + `10001`** | 过了闸门、进了 `@Valid`（**不再是 404**） |
| 直连后端 | 密钥正确、`docId` 查不到 → **HTTP 200 + `accepted: false` / `DOC_NOT_FOUND`** | 未知文档不当异常抛，见下 |
| 经 nginx :80 | 一律 **404**，连 HTML 都是 nginx 自己那份 | 文档 §1.1「网关层禁止外网暴露」，请求根本到不了后端 |

```bash
python tools/verify/internal_gate.py
KB_APP=http://127.0.0.1:8082 python tools/verify/internal_gate.py     # 后端在别的端口
```

它额外钉了几条容易漏的：

- **拿一个合法的用户 JWT 打 `/internal/**` 也必须 401** —— 文档 §1.2 说的是
  "与 JWT 体系隔离"，这条断言就是把那句话变成可执行的东西。
- **401 的响应体必须与 `/api/**` 同构**（`code`/`message`/`data`/`traceId` 四个字段），
  否则 Python 侧拿到的是 Tomcat 的 HTML 错误页，解析直接失败。
- **`#36` 的三条主线**：状态机正常前进（`PENDING→PARSING→EMBEDDING→READY`）、
  非法流转被拒、版本不等即丢弃（拆 `STALE_VERSION` / `UNKNOWN_VERSION`）。
- **`#37` 的降级落库**：非数字 `sessionId`、越界 `topScore`、空 `segmentIds` 一律存 `null`，
  但整条日志照样落库（**不拒收**）—— bad case 恰恰和异常数据相关。

⚠️ 它需要**真数据库**：A~C 组是因为"拿 JWT 要真登录一次"（H2 里没有种子用户）。
D 组要有在跑的 nginx，否则整组判 `SKIP`。**E 组必须连真库**，见下。

> **E 组（真库，10 条）是 2026-10-14 加的**，钉两件 H2 给不出的事：
> ① `kb_doc.updated_at` 会被手写 UPDATE（`KbDocMapper#applyStatus`，`<set>` 里**刻意不列**
> `updated_at`）真的推前；② `ai_retrieval_log.segment_ids` 是合法 JSON
> （`JSON_VALID` / `JSON_LENGTH` / `JSON_EXTRACT` 三条都验）。
> 它**会写库**：自建一行 `kb_doc`（id `9900000000001`）与一条 `ai_retrieval_log`，
> 跑完自己 `DELETE` 并核对剩 0 行 —— 所以这个脚本**不再是只读的**。
>
> ★ 写 E 组时踩过一次：`lib/sqlcli.py` 的 `scalar()` **只返回第一列**，
> 拿它去接多列 `SELECT` 会静默只拿到一个格子（实测打印出 `['9001']`），
> 断言就变成对着残缺数据做判断。E 组改用本地 `cells()`（把首行的 `\t` 全切开）。
>
> ★ nginx 那组（4 条）在沙箱里跑会拿 `SIGTERM`（`nginx.cmd start` 一类的后台动作活不过
> 一次工具调用），所以默认 `KB_SKIP_NGINX=1`；要连着验就把"起 nginx + 跑脚本"塞进同一次调用。

⚠️ 本机联调时后端要起在一个**没被占用的**端口上（脚本默认 8081，
如果 8081 上跑着别人的旧构建，断言会全红而且看不出为什么）。
先 `Get-NetTCPConnection -LocalPort 8081` 看一眼，或直接 `KB_APP` 指到别的端口。

### `kb_ai_live.py` —— kb-ai（Python 侧）的解析 / 切片 / 检索 / 回调 / SSE 问答（通过 42 / 0 失败 / 1 跳过）

**2026-10-16 新增。** 这是目前唯一验 **Python 服务**的脚本，其余十四个都在验 Java 与前端。

| 组 | 验什么 |
|-|-|
| A | `/health` 200，且**如实暴露能力**：`embedding` 与 `llm` 两条各自 `provider=none` / `configured=false` |
| B | 真 md/docx/pdf 进 → 真切片落库 → 真回调。脚本**自己起一个桩 Java 收回调**，断言 `status`/`chunkCount`/`indexVersion`/`X-Internal-Token`/traceId |
| C | 直连检索：bm25 命中、**★ 换个 deptIds 必须查不到**、空 kbIds fail-closed、`vector`/`hybrid` 503、`auto` 400、空 deptIds 400 |
| E | **SSE 问答**（直连 `/ai/chat`）：拒答路径 200 + 六个事件顺序一致 + `code=40003`；**帧以空行结束、每帧单行 `data:`、中文非 `\uXXXX` 转义**；SSE 响应头；**有召回但没模型 → 503**；**★ 换 deptIds → 拒答**（权限反向）；带齐 `X-Ai-*` 头 → 文案变"缺实现类"且**响应体不含明文 Key** |
| D | **打真 Java 后端**：同一份 `#36` 报文 → 200 + `code=0` + `accepted=false/DOC_NOT_FOUND`；错误密钥 → 401 |

```bash
python tools/verify/kb_ai_live.py
KB_AI_APP=http://127.0.0.1:8000 KB_AI_DATA_DIR=/tmp/kbai-data python tools/verify/kb_ai_live.py
KB_SKIP_JAVA=1 python tools/verify/kb_ai_live.py    # 后端没起时跳过 D 组
```

六条要知道的：

- **D 组用不存在的 `docId`**（`999999999999999999`），Java 侧只 `selectById` 后返回，
  **一行都不会写库** —— 所以可以放心打真后端。这条验的是"两边的字段名与请求头真的对得上"，
  对不上时 Java 会给 `10001` 或 401，而那种错不会自己暴露。
- **Java 后端没起时 D 组打印 SKIP 而不是 FAIL**：缺的依赖不是被测对象的问题。
- **`KB_AI_DATA_DIR` 必须显式传给脚本**，否则 B/C 组跳过。理由是 B 组会把测试切片写进
  kb-ai 的库、而 **kb-ai 没有删除接口** —— 不确认"验的是临时库"就不动手。
  它是环境变量而不是从 `/health` 读的：`/health` 无鉴权，"这个实例在用哪个库"属于内部信息，
  服务只把它打在启动日志里。
- **E 组只有第 14~16 条不依赖库里有没有切片**（空 `kbIds` 走的就是拒答路径），
  所以 B/C 被跳过时那三条照跑，第 17~19 条 SKIP 并说明原因。
- **E 组自带一份 SSE 解析器**（不复用 `kb-ai/tests/sse_parse.py`）：真机验收的价值在于**独立**，
  和单测共用一份解析器的话，解析器自身的宽容会让两边一致地"通过"。
  而且它断言的比"能解回来"更硬 —— 帧结尾、`data:` 单行、中文没被转义，
  这三条是**字节层面**的事实，任何宽容的解析器都会替它掩盖掉。
- **E 组第 17 条会把"没有 LLM"这件事当成前提**：先读 `/health` 的 `llm.configured`，
  如果这台实例真的配了模型，这条会 **SKIP**（说明对该实例不适用）而不是假红。

### `embedding_live.py` —— kb-ai 的 embedding / 向量检索（通过 16 / 0 失败 / 0 跳过）

**2026-10-23 新增。** 验的是接上 Ollama 的 `qwen3-embedding:4b` 之后那几条真正跑起来的链路：
ingest 真向量化（`vector` 列非 NULL）、`vector`/`hybrid`/`auto` 三种模式、以及"权限反向 + fail-closed
在向量通道上同样成立。**要 Ollama 已起、kb-ai 带 `KB_AI_EMBEDDING_PROVIDER=openai` 起在临时数据目录。**

| 组 | 验什么 |
|-|-|
| A | `/health` 的 `embedding.provider=openai` 且 `configured=true`；Ollama 的 `/api/tags` 里真有 `qwen3-embedding:4b` |
| B | 真 md 进 → 回调 READY → **直接读 kb-ai 的 sqlite 断言 `chunk.vector` 非 NULL**（不是"bm25-only 半成品"），并报出真实维度（2560） |
| C | 直连检索：`vector` 命中且 `vectorScore` 非空 / `bm25Score` 为 NULL；`hybrid` 两条通道都参与（两个分都非空）；`auto` 仍能召回；**★ 换 deptIds 查不到**；**★ 空 kbIds fail-closed** |
| 清场 | `/ai/purge` 删掉测试切片，收尾 `/health` 的 `chunks` 归零 |

```bash
# 起 kb-ai（带 embedding 配置）+ 跑脚本要同一次工具调用（铁律 10）
export KB_AI_EMBEDDING_PROVIDER=openai KB_AI_EMBEDDING_MODEL=qwen3-embedding:4b KB_AI_EMBEDDING_BASE_URL=http://127.0.0.1:11434/v1
KB_AI_APP=http://127.0.0.1:8123 KB_AI_DATA_DIR=/tmp/kbai-emb KB_INTERNAL_TOKEN=<dev 默认值> \
    EMBED_MODEL=qwen3-embedding:4b python tools/verify/embedding_live.py
```

两条要知道的：

- **`KB_AI_DATA_DIR` 必须显式传给脚本**（同 `kb_ai_live.py` 的理由）—— B 组要直接打开 sqlite 读
  `vector` 列，而且收尾要 `/ai/purge` 清掉，所以必须确认验的是临时库。
- **embedding 请求要经过真 Ollama**：`ingest` 那一下是几十个切片一次批量向量化，
  `retrieve` 每次查一句也要向量化查询，所以脚本的 HTTP 超时给到 120s（本地小模型首字节可慢）。

### `chat_stream.py` —— Java 的 `/api/ai/chat`（SSE 透传 + 落库 + 生成路径）（通过 44 / 0 失败 / 0 跳过）

**2026-10-16 新增；10-17 随 ⑮ 定案改写 B/E 两组（37→41，SKIP 清零），同日接上大模型实现类后又补了 E-20（经 Java 的生成路径）与 E 组的分支断言（41→44）。**
它验的是**三方**联动：浏览器 → Java → kb-ai，外加两张表
（`chat_message` / `ai_retrieval_log`）。所以它要 **kb-ai 与后端都起来**（只起一个就把 B/D/E 组记 SKIP）。

| 组 | 验什么 |
|-|-|
| A | 开流之前就该拒绝的：未登录 401/`10002`、`question` 空 400/`10001`、会话不存在 404/`10004`、拿别人的会话 403/`10003`（**且没往那个会话里写任何消息**） |
| C | ★ **Java 短路**（请求里给一个不在可见集合里的 `kbId`）：四帧 `start→retrieval→delta→done`、**没有 `stage`**；`rejected=true`/`code=40003`；库里 `rejected=1`；★ 流里的 `messageId` == 库里 assistant 那一行的 `id`；★ 再问一轮后 `updated_at` 真的往前走了 |
| B | ★ **B-0（⑮ 的判据、与环境无关）**：直连 kb-ai、不传模式、`kbIds` 传空数组 → **200 + 拒答流**（⑮ 之前这里固定是 503）。之后经 Java 打一轮，断言**结局与落库自洽**：流里拒答→库里 `rejected=1`、流里 `error`→`rejected=0`、检索日志同口径；并把"这一轮走到了哪个结局"打印出来 |
| D | ★ **跨语言契约比对**：直连 kb-ai（空 `kbIds`）拿它自己产的拒答流，与 C 组那条 Java 短路流比 —— 事件名序列是**子序列**、同名事件的 JSON **键集合一致**、文案与 `code` 一致 |
| E | 「有召回」这个前提 + 每条路各是什么结果。**按 `/health` 的 `llm.configured` 分两支**（模型配没配是部署事实，不是契约）：没模型 → bm25 与 auto 都报 `llm_not_configured`、显式 `hybrid` 报 `embedding_not_configured`；有模型 → bm25 与 auto 都拿到 `delta`+`citation`。**E-20 是唯一覆盖「经 Java 真的答出来」的用例**（流 + 库里正文 + 检索日志 `hit=1` 三处都断） |

```bash
# 要 kb-ai 与后端起；kb-ai 必须起在临时数据目录上（E 组要往它库里写切片，而它没有删除接口）
KB_AI_DATA_DIR="C:/Users/ASUS/AppData/Local/Temp/kbai-live-x" python tools/verify/chat_stream.py
KB_AI_APP=http://127.0.0.1:8123 KB_APP=http://127.0.0.1:8081 python tools/verify/chat_stream.py
```

七条要知道的：

- **`Accept: text/event-stream` 是可选的习惯写法**，服务端不依赖它；而**失败时返回的仍是 JSON + 真实
  HTTP 状态码**。这一点是真机踩出来的：客户端带这个头时，走 Spring 的内容协商会让失败响应变成
  500 + 容器默认错误页（响应体里连 `code` 都没有）—— 所以 `/api/ai` 用一个局部异常处理器自己写 JSON。
  A 组那四条断言就是在钉这件事（H2 里由 `ChatStreamApiWebTest` 的
  `failuresAreReadableEvenWithEventStreamAccept` 钉着）。
- **`chat()` 每次都带一个固定的 `X-Trace-Id`**：脚本按它精确清理检索日志，不整表清 ——
  那张表 `kb_stats.py` 也在用。★ 但它同时意味着**按 trace 查会取到别的组的行**，
  凡是"这一组只写了一行"的断言都必须**再按 `session_id` 收窄**（第一版就栽在这里）。
- **会话一律用 `POST /api/chat/sessions` 先建出来**，不靠"不传 sessionId 让后端新建"：
  那样 id 只在成功流的 `start` 帧里出现，而这条链路一旦在开流前失败，脚本就**拿不到 id、也清不掉它**
  （第一次跑真机时正是这么在真库里留了 4 个会话 8 条消息）。F 组另有一条**按 `kb_ids` 反查残留**的
  兜底断言，专抓这种漏网。
- **`KB_AI_DATA_DIR` 必须显式传**（同 `kb_ai_live.py` 的理由：kb-ai 没有删除接口，
  不确认"验的是临时库"就不动手）；不传或不在临时目录上 → E 组 SKIP。
- **★ E 组的两支都必须能跑**：模型配了断言「能答」，没配断言「503 缺模型」。
  只验其中一支的脚本会在换台机器时给出误导性结论（B 组上一版就吃过这个亏）。
  铺两支的办法是用 `/health` 的 `llm.configured` 探一下，而不是靠人去记住「这台机器有没有配模型」。
- **★ B 组不写"必须是拒答 / 必须是 40002"**。⑮ 定案后 `auto` 由 kb-ai 按能力挑，最终结局取决于
  **本机有没有语料、有没有模型**——那是环境事实，不是契约。把它写成断言，换台机器就会无意义地变红
  （上一版正是这么写的，还因此留了一条 SKIP）。真正的契约是"Java 的落库口径与流里的结局一致"。
- **★ 那条老 SKIP 已经删掉了**：以前"经 Java 的真拒答流在本机不可达"，因为 Java 的 `auto` 落到
  kb-ai 写死的 `hybrid`、而没有 embedding 时 `hybrid` 在检索那一步就 503。⑮ 改完后 B 组能拿到
  **六帧拒答流**（`start, stage, retrieval, stage, delta, done`），`rejected=1`、检索日志 `0|1`。
- **它同时覆盖 `kb-ai` 与 `Java` 两端**，所以 D 组是唯一能把"Java 自己产的 SSE"与"Python 产的 SSE"
  放在一起比的地方 —— 两份实现各自漂移（少一个字段、改一个文案）在这里会立刻暴露。



### `doc_api.py` —— `/api/doc` 的五个接口在真 MySQL 上（通过 42 / 0 跳过）

**2026-10-15 新增。** 为什么单开一篇而不是并进 `kb_crud.py`：那个脚本结尾会断言
`kb_doc` 回到 0 行，而文档域的用例需要自己的靶子文档与两个知识库。

```bash
python tools/verify/doc_api.py
KB_APP=http://127.0.0.1:8082 python tools/verify/doc_api.py     # 后端在别的端口
```

六组：**A** 列表（权限过滤、三种排序、status/keyword）、**B** 详情的 JSON 列、
**C** ETag/304、**D** 重建索引、**E** 删除、**F** 权限。其中三条是 H2 给不出来的：

- **★ `extra_meta` 是真 `JSON` 列。** MySQL 取回来的是**规范化之后的文本**
  ——`{"k": 1}`，键与值之间多一个空格；H2 里这列退化成 `VARCHAR`，取回的是原样写进去的
  `{"k":1}`。所以"JSON 列收得下、也能原样取回"只在真库上成立（断言做的是
  `json.loads(extraMeta) == {"k": 1}`，不对字符串形状下结论）。
- **★ `reindex` 之后 `updated_at` 真的被推前。** `KbDocMapper#resetForReindex` 与
  `restoreAfterFailedReindex` 都是手写 UPDATE、`<set>` 里**刻意不列** `updated_at`，
  所以 MySQL 的 `ON UPDATE CURRENT_TIMESTAMP(3)` 会触发。实测
  `2026-10-20 20:02:39.481 -> 2026-10-20 20:02:43.316`。
  H2 对 `ON UPDATE` 的支持与 MySQL 不一致，这条**只有这里能验**。
- **排序并列时靠 `, d.id DESC` 兜底。** 夹具故意留了两组 `updated_at` 相同的行，
  真库给出的次序是 `D4,D3` / `D5,D2`（并列组内 id 大的在前）—— 少了那句兜底，
  翻页时会出现"某一行出现两次、另一行不见了"。

**D 组在 2026-10-20 重写过**（`reindex` 从"只改版本号"变成"真的投递"之后，原来的期望全失效了）：

- 本脚本的前提是**只有 MySQL + Java**，没有 kb-ai。所以它把 D1 的 `oss_key` 指向一个
  **不存在的文件** —— `LocalDiskStorage#fetchableUrl` 会先确认文件在，于是投递必然失败。
  这不是偷懒：**补偿那条路径本来就极难制造**（要凑"Python 已受理但 Java 要回滚"的时机），
  而一次不存在的文件就能稳定走到它。真正"重建成功 → 旧引用失效"的验收在 `doc_upload.py` 的 J 组。
- 两条不同理由的 `30003` 分开验（"没有部门" vs "没有源文件"）。只验一条的话，
  一个把两种拒绝写成同一句兜底话的实现也能过。
- 补"被拒之后那一行一个字没动"：判断顺序必须在改数据之前，否则文档卡在 `PENDING` 上连重试都点不了。
- 补"补偿之后还能再点"：靶子写成"这一次仍然走完整条路（还是 `50002`）"——
  卡在 `PENDING` 的实现会回 `30003`、标 `FAILED` 的实现会回 `200`，两种都过不去。

> ★ **踩到的坑：补 `dept_id` 的 UPDATE 必须把 `updated_at` 显式写回原值。**
> `kb_doc.updated_at` 是 `ON UPDATE CURRENT_TIMESTAMP(3)`，SET 里不出现这一列时 MySQL
> 会自动推成"现在"；而 A/B 组的排序断言全靠种子里那几个固定时间（02-01 / 02-05 / 02-06）。
> 被推成今天之后，红了的现象是"列表次序不对"，跟"加了两列"看起来毫无关系。

⚠️ **会写库，但自建自清**：造 2 个知识库（`99100000001`/`99100000002`）、
6 行文档（`9910000000001`~、`9910000000011`）、1 条授权，
跑完按 id 段 `DELETE` 并核对三张表回到 0 行
（第四张 `kb_doc_segment` 已在 V7 删掉）。

> ★ **第一次跑失败过两条，红的是脚本的期望值、不是代码** —— 记录下来当范例：
> ① `fileSize desc` 忘了加 `status` 过滤，5 行全出（500/400/300/200/100），
> 我按 3 行写了期望；
> ② `updatedAt asc` 我按"三个 READY 的次序"写，忘了夹具里有两组并列、
> 更忘了 id 兜底会把并列组内部再排一次。
> **先分清是"契约变了"还是"代码坏了"，再动刀**：这两条都属于前者（期望写错），
> 真机返回的次序反而是对的。

> ★ **中文 keyword 走 `urllib.parse.urlencode`**：查询串里的中文必须 percent-encode，
> 直接拼进 URL 会让 `urllib` 抛异常。顺带这条也验了 utf8mb4 下的 `LIKE` 能搜到中文。

### `doc_upload.py` —— 上传 → 解析 → 回调 → READY → 检索 → 切片原文 → 重建索引 → 删文档/删库清切片（两个服务串起来，通过 52 / 0 失败 / 3 跳过）

**2026-10-18 新增。** `doc_api.py` 验的是"元数据侧"，它的靶子文档是**直接 INSERT 进库的**，
从不经过 Python。这一篇要验的是**两个服务串起来的那条链路**：上传落盘 → 投递 `/ai/ingest` →
kb-ai 真解析真切片 → `#36` 回调 → Java 把状态推到 `READY` → 检索真的能召回那一段。
中间任何一环断了，症状都是"文档一直 PENDING"或"READY 但搜不到"，
**而这两种现象在 H2 测试里都造不出来**。

```bash
# 先起 kb-ai（KB_AI_INTERNAL_TOKEN 与 Java 的 kb.internal.token 一致、KB_AI_JAVA_BASE_URL 指向 Java）
# 再起 Java（★ 必须显式 --kb.ai.base-url=...，jar 里默认是 8000）
KB_STORAGE_ROOT=F:/temp/kb-e2e/storage KB_AI_DATA_DIR=F:/temp/kb-e2e/data \
  python tools/verify/doc_upload.py
```

十组：**A** 前置（两个服务活着、`dataDir` 是环境变量显式告知的）、
**B** 上传（响应字段 / 真库那一行 / 磁盘上那个文件，三处一致）、
**C** 解析与回调（状态真到 READY、`chunk_count > 0`、kb-ai 的切片数真的涨了）、
**D** 检索（有权的人召回得到 + **无权的人召回不到**，后者两个入口都验）、
**E** 下载（字节逐字一致、Content-Length 精确、RFC 5987 中文名）、
**I** 切片原文（§3.5.11，**实际执行位置在 E 之后**）、
**J** 重建索引（新建的那一组，也在 E 之后）、
**F** 删文档（**kb-ai 那边的切片归零** + 再问同一句话召不回 + 对象文件也没了）、
**G** 删库（先传第二份文档 → 删库 → **整库切片归零**）、
**H** 收尾（真库回到 0 行）。

> ★ **编号不是执行顺序**：I / J 两组必须赶在 F 之前跑 —— F 会把这份文档删掉，
> 删完就没有原文可查、也没法重建索引了。改脚本时别按字母序搬代码。

> ★ **I 组（2026-10-20 新增，9 条）**：拿**检索真实召回的**那个 `segmentId` 去回查，
> 不是脚本照格式拼一个 —— 拼出来的 ID 就算格式对，也可能压根不是这次命中的那一片。
> 断的是：正文与检索时给的**逐字相同**、`headingPath` 等于 md 里那两级标题
> （`员工手册 > 第二章 休假`，不是"某个非空字符串"）、`pageNo` 与 `score` 都是 `null`
> （md 没有页；单独取原文没有检索上下文，填 0 会被显示成"相似度 0"）、
> 串号 ID 给 `10001`、失效版本给 `10004` **而不是 40002**、无权账号给 `10003`。
>
> 为此把正文夹具改成了带两级 `#` 标题的 md —— `heading_path` 只有真解析过带层级的文件
> 才有值，纯正文的 md 它恒为 `NULL`，那时断言"非空"必然红、断言"可以为空"什么都没验。

> ★ **J 组（2026-10-20 新增，5 条）**：重建索引**真的重新解析了一遍**（又推到 READY）、
> 新 `segmentId` 里带新版本号（`…-1-0` → `…-2-0`）、**上一版的 `segmentId` 失效**、
> 新版本原文能回查。这是"删表 + reindex 真的投递"的**正面证据** ——
> `doc_api.py` 那边故意让投递失败去验补偿，成功那条路只能在有真接缝的地方验。

> ★ **B7 从 `status == "PENDING"` 改成了 `status in (PENDING, READY)`**（2026-10-20）。
> 本机 kb-ai 快到在脚本查库之前就回调完了 —— "刚上传那一行还是 PENDING"是个
> **观察不到的中间态**，断言它只会随机器快慢时红时绿（实测这一轮查到的是 READY，
> 上一轮是 PENDING）。"上传返回时确实还没解析完"由 B2 钉住，那是**接口返回值**，没有竞态。

> ★ `F2/F3` 补的是"用户以为删干净了、其实还能被召回"（2026-10-19，配套 kb-ai 的 `POST /ai/purge`）。
> **切片数直接读 kb-ai 的 sqlite**（`SELECT COUNT(*) FROM chunk WHERE doc_id = ?`），
> 不走 `/health` 的 `store.chunks` —— 那个是**全局**计数，多人共用一个 kb-ai 时没有区分度，
> "删了之后还是原来的数字"这种失败它根本看不出来。
> 读不到库时返回 `None` 并 **SKIP 而不是 FAIL**：不猜路径、不编数字。

> ★ `G` 组**必须先传第二份文档**。F 组已经把第一份删了，此时那个库的切片是 0；
> 直接删库的话 `G3` 恒绿 —— 那种断言只是在看自己造出来的 0，
> **一个根本不调 `/ai/purge` 的实现也能通过**。这是本脚本里最容易写假的一处。

> ★ 对象文件的断言从"清理段的 `F2`"拆成了 `F4`（删文档这条路径）与 `G4`（删库这条路径）。
> 拆之前两条路径混在一条断言里 —— **"删文档不删文件、删库才删文件"这种缺陷会照样绿**。
> `H` 段现在只做兜底清盘（防垃圾），成功与否不影响任何断言结果。
> 判据还是那条：**清理动作必须与被测行为分开**，脚本自己 `os.remove` 的话断言永远绿。

几个只有这里能验的点：

- **`fileUrl` 是 `file://` 且指向刚写的对象键。** 这是 Java 与 kb-ai 之间
  "本机没有对象存储也能验通"的接缝 —— 换成 MinIO 之后这一条会变，其余不变。
- **`C1` 才是"投递链路接上了"的证据。** 上传这条链在单元测试里没有替代品。
  §3.5.9 的 `reindex` 自 2026-10-20 起也已真投递（J 组钉住），前端「重建索引」按钮随之放出。
- **`D4/D5` 钉的是 Java 侧的 fail-closed**（zhangsan 没有可见库 → 可见范围为空 →
  短路、根本不给 Python 发请求）。**别把它读成"kb-ai 的跨库过滤生效"** ——
  那一条由 kb-ai 自己的测试覆盖（它那边是 131 条单测 + 33 个变异）。
  想在这里直验 Python 侧过滤，得先给第二个账号授一个别的库，本脚本不做（授权归 `kb_authorize.py`）。
- **`F1/F2` 之外还有一条只能在这里看的**：清理是**在事务提交之后**发生的
  （`AfterCommit`），而 `DELETE` 返回 200 时它已经跑完了 —— 所以 F2 不需要轮询、
  也不能"多等一会儿就好了"。它要是红的，就是真的没清。
- **`G3` 是唯一能证明"删库那条路也接了 purge"的断言**。Java 侧的单元测试只能 verify
  "`purgeKbAfterCommit` 被调了、参数是 kbId"，调不通 / 参数被 kb-ai 拒掉都测不出来。

> ★ **第一次跑红了 3 条，只有 1 条是产品 bug** —— 记下来当范例：
> ① `A3` 断言 `/actuator/health` 里有 `"db"`：匿名**拿不到明细分**（`show-details: when-authorized`
> 是刻意的，为了不暴露磁盘绝对路径），所以这条红描述的是权限设计、不是故障。
> **别把环境事实写成断言**（LESSONS 87）。
> ② `B1` 拿到 `10002 登录已过期`：脚本的上传走了 `call_raw`，而它当时**没有 token 参数** ——
> 一个看起来像"对话过期"、实际是"脚本没带鉴权头"的假象。
> ③ `D1` 拿到 `10001 retrievalMode 只能是 vector 或 hybrid`：**这条是真 bug**，
> 见提交 `fix(chat): §3.6.6 检索调试收 auto`。没有向量检索时，那个接口的两个合法值
> 全被 kb-ai 503，等于调试工具在开发机上完全不可用。

> ★ 另一个坑：`sqlcli.sql()` 返回的是**行列表**，不是字符串。对它调 `.strip()` 会
> `AttributeError`；用 `scalar()` 取多列 `SELECT` 则只会**静默**拿到第一列。
> 多列一律用本脚本里的 `cells()`，并且 `NULL` 要归一化（`mysql -N -B` 把它打成字面量
> `NULL`，`bool("NULL")` 为真 —— 一条"字段非空"的断言会在空值上假绿）。

### `doc_multipart.py` —— 分片上传：init → chunk → 断点续传 → complete（通过 29 / 0 跳过）

**2026-10-20 新增。** 为什么不并进 `doc_upload.py`：那边验的是**直传**（一次 multipart 收完），
而分片这条路要验的东西完全不一样 ——

- 会话是**跨请求**的（init 拿 `uploadId`、chunk 用另一个请求、complete 又是一个），
  "服务端真的把这个会话记住了"只有多请求才验得到；
- **断点续传**是这条路唯一的存在理由，单请求的脚本结构里根本表达不出来
  （D 组：只传两片就合并 → `10001` 且说清"还缺 [3]" → 补传 → 成功）；
- 分片落在**磁盘**上，所以要能数那几个文件（`KB_UPLOAD_STAGING`）。

```bash
# kb-ai 必须在跑（complete 会真的投 /ai/ingest）；Java 要用同一个 staging-root 起
KB_STORAGE_ROOT=F:/temp/kb-e2e/storage KB_UPLOAD_STAGING=F:/temp/kb-e2e/uploads \
  python tools/verify/doc_multipart.py
```

八组：**A** 前置、**B** init（五条拒绝路径：片数算错 / `.doc` / MD5 形态 / 空文件 / 只读库）、
**C** chunk（含序号越界、字节数不符）、**D** ★ 断点续传、**E** 真库那一行 + 磁盘字节、
**F** ★ MD5 不符保留分片、**G** 越权 `10003`、**H** 收尾。

> ★ **`KB_UPLOAD_STAGING` 猜不到就 SKIP，不猜**。`staging_of()` 返回 `None` 而不是一个
> 不存在的路径 —— 后者会让 `os.path.isdir(...)` 为假，于是"分片真的落了盘"这条断言
> 在**根本配错目录**的时候也是绿的（LESSONS 107 同一个坑）。
>
> ★ **E1 不能断言 `status == "PENDING"`**：complete 返回时解析任务已经投出去了，
> 本机 kb-ai 快到在脚本查库之前就回调完（实测查到的是 READY）。这是"观察不到的中间态"，
> 断言它只会随机器快慢时红时绿（LESSONS 109）。"合并返回时还没解析完"由 D3 钉住 ——
> 那是响应体，没有竞态。
>
> ★ **F2 断言"分片还在"是这个功能的灵魂**：MD5 不符说明某一片传坏了，重传那一片再合并
> 就行；把会话删掉等于让人重传整份 50MB，而"不用重传整份"正是分片上传存在的意义。

### `chat_api.py` —— 会话四件套 + 检索调试在真 MySQL 上（通过 39 / 1 跳过）

**2026-10-15 新增。** 为什么单开一篇：会话域需要自己的会话与消息（`992*` 段），
而 `doc_api.py` 那套靶子是知识库与文档（`991*` 段）。两套 id 段、两套清理范围，
混在一起的话"清干净了没有"这条断言写不清楚。

```bash
python tools/verify/chat_api.py
KB_APP=http://127.0.0.1:8083 python tools/verify/chat_api.py     # 后端在别的端口
```

四组：**A** 会话四件套（创建 / 列表 / 历史消息 / 归属校验 / 参数）、
**B** `kb_ids` 是 `JSON` 列、**C** 删除（含 `updated_at` 的 `ON UPDATE`）、
**D** 检索调试。真库独有、H2 给不出的三件：

- **★ `chat_session.kb_ids` 是真 `JSON` 列。** 写进去 `["9002","9004"]`，取回来是 MySQL
  **规范化之后**的 `["9002", "9004"]`（逗号后多一个空格）。H2 里这列退化成 `VARCHAR`，
  取回的是原样 —— 所以"JSON 列真的收得下、也能取回"只有这里能验。
- **★ 删会话时 `updated_at` 真的被推前。** 逻辑删除生成的是 `UPDATE ... SET deleted = 1`，
  语句里**不含** `updated_at`，所以 `ON UPDATE CURRENT_TIMESTAMP(3)` 会触发。
  实测 `2026-02-01 10:00:00.000 -> 2026-10-15 20:46:45.717`。
  （反面记一笔：`chat_message` 那张表**根本没有** `updated_at` 列，别把两件事混一起。）
- **★ `ORDER BY COALESCE(last_message_at, created_at)` 在真库上确实生效。**
  夹具里 `9920000000006` 是"没有消息、但 `created_at` 很新（03-01）"的会话，
  它必须排在**有消息**的 `9920000000001`（02-05）之上。裸用 `last_message_at`
  （MySQL 里 `NULL` 在 `DESC` 中排最后）它就会掉到整个列表的末尾。

⚠️ **会写库，但自建自清**：造 1 个知识库（`99200000001`）、6 个会话
（`9920000000001`~`9920000000006`）、4 条消息（`9920000000011`~`9920000000014`）；
中途经 HTTP 创建的会话按 id 记下来逐一删掉，跑完核对 `chat_session` /
`chat_message` / `kb_info` 三张表都回到 0 行。

> ★ **判据不写死"列表应该就是这几条"。** 会话表是**应用自己的表**，真机上随时有别的会话。
> 第一版就撞上了自己上一次留下的 2 条雪花 ID 会话，把硬编码的 `total=4` 打翻 ——
> 而那两条其实**是本脚本 A 组自己建的第二个会话**，是断言漏算了（不是代码坏了）。
> 现在的做法是**拿 SQL 自己算一遍期望顺序再和接口比**（`db_alive_order` / `db_alive_total`），
> 失败信息里还会并排打出 `db_order_without_coalesce` —— 即"裸用 `last_message_at`
> 会得到什么顺序"，报错本身就说明了判据。

> ★ **这条排序判据在真机上做过变异**：把 mapper 的 `COALESCE` 去掉、重建 jar 再跑，
> 如期红 2 条（排序比对 + "NULL 不沉底"），还原后 39 条全绿。
> **H2 那 7 次变异另记**（列表归属 / 排序 / `messageCount` 的软删 / 消息软删 /
> 归属校验 / `deptIds` 方向 / 空集合短路），全部如期变红并还原。

> 跑真机时**别写死端口**：沙箱进程 `bbservice.exe` 会静默抢一批端口，状态是 `Bound`
> 而不是 `Listen` —— 所以 `connect()` 得到的是 `ECONNREFUSED`（看着像空闲），
> 真正 `bind` 时才报 "already in use"。2026-10-15 实测 8082 就是这样被占着的。
> 先 `netstat -ano` 排一遍再挑端口。

> 唯一一条 **SKIP** 是"下发到 Python 的 `kbIds` / `deptIds` 内容" —— `kb-ai` 目录还没建，
> 真机上没有对象可断言。这条由 H2 的桩测试覆盖（`ChatApiWebTest` 断言下发的是
> `deptIds=["1001","1000"]`、`kbIds=["9001","9002","9004"]`）。

### `kb_stats.py` —— 统计看板 `GET /api/kb/stats`（真库 + V4 迁移产物）（通过 48 / 0 跳过）

**2026-10-16 新增。** 它跟前面几个的差别在于：**它验的一半是"迁移做对了没有"、
另一半才是"接口算对了没有"**。看板的数字都是从 `ai_retrieval_log` 聚合出来的，
而"按知识库聚合"这件事在前置迁移 V4 之前**根本写不出来**（那张表原先是 `kb_id` 无、只能靠
`segment_ids` 反查，且反查会漏掉 `hit=0` 的行 → `rejectRate` 系统性偏低）。
所以 A 组第一件事是去 `information_schema` 里确认那个列和那个索引**真的在真库上**。

```bash
python tools/verify/kb_stats.py
KB_APP=http://127.0.0.1:8091 python tools/verify/kb_stats.py     # 后端在别的端口
```

六组 + 一次清理复查：

| 组 | 验什么 |
|-|-|
| **A** | V4 产物：`ai_retrieval_log.kb_id` 存在且**允许 NULL**、`idx_kb_created (kb_id, created_at)` 存在、`flyway_schema_history` 里 V4 已 success |
| **B** | 单库七字段逐一对账（`totalRequests` / `hitRate` / `rejectRate` / `avgLatencyMs` / `p95LatencyMs` / `docCoverage` / `trend` / `topQueries`），**期望值全拿 SQL 现算** |
| **C** | 统计的范围**等于** `GET /api/kb` 返回的范围（同一个用户，两个接口必须给同一批库） |
| **D** | 默认窗口（不传 `from`/`to`）与显式窗口一致；窗口外 / `kb_id` 为 NULL 的行**都不计** |
| **E** | `#37` 回调带 `kbId` 落库后**立刻**能在 `/api/kb/stats` 里查到（端到端，实测 7ms） |
| **F** | 失败码：无权 / 不存在的 `kbId` 都是 `10003`；`from > to` 与超 366 天都是 `10001` |
| **尾** | 按 id 段 `DELETE` 后核对 `ai_retrieval_log` 剩 0 行 |

真库独有、H2 给不出来的四件（前三件是"只有真库能验"，第四件是"H2 会给出**错的**答案"）：

- **★ V4 那个列与索引真的建出来了。** H2 用的是 `schema-kbdemo.sql` 手工加列，
  **模拟不了索引**；"迁移文件写对了"与"真库上真的多了这一列"是两件事。
- **★ `created_at` 是 `DATETIME(3)`，毫秒真的留下了。** 夹具刻意放了
  `... 23:59:59.999` 与次日 `00:00:00.000` 两条 —— 它们必须分属两天；
  同秒不同毫秒的两条必须归同一天。半开区间 `[from 00:00, to+1天 00:00)` 这条口径
  只有在这种数据上才验得出来。
- **★ `CAST(created_at AS DATE)` 在真库上按天归组是对的**（H2 2.x 已经删掉了 MySQL 的
  `DATE()` 函数，所以聚合只能写 `CAST`；这里的价值是确认它在真库上不是"能跑但分组错"）。
- **★ `utf8mb4` 下 `topQueries` 的排序与 SQL 一致。** 夹具里刻意放了两组**同频次**、
  且**中文顺序与二进制顺序不一致**的问题文本 —— 少了 `ORDER BY count DESC, question ASC`
  的第二排序键，刷新一次换一个顺序。这条断言就是钉那个第二键的。

> ★ **期望值一律拿 SQL 自己算**（`exp_scalars` / `exp_trend` / `exp_top` / `exp_doc_coverage`），
> 脚本内部独立实现了 `rnd4()`（4 位小数 half-up）与 `nearest_rank()`（升序第 `ceil(95n/100)` 个，
> 不插值），而不是照抄应用里的算法 —— 两边算法都错了才会绿，所以这两份是**独立实现**。
> 这一条沿用了 `chat_api.py` 的教训：写死"列表就该是这几条"在真库上一定会被别处的数据打翻。
>
> ★ 排序键里的 `id` 兜底在这里也要验：P95 走的是 `ORDER BY latency_ms, id LIMIT 1 OFFSET n`，
> 同分行的先后若由数据库决定，同一个数据集能算出两个 P95。

⚠️ **会写库，但自建自清**：3 个知识库 + 5 篇文档 + 11 条检索日志，id 段 `993000000x1`；
经 HTTP 建的东西按返回的 id 记下来逐一删；问题文本统一前缀 `真机统计`，
**雪花号 id 的回调行也按这个前缀清**（`#37` 那条是 E 组自己发出去的）。跑完核对剩 0 行。

> ★ **`EXPLAIN` 只留档、不当断言。** 表里只有 8 行，优化器选不选 `idx_kb_created`
> 由统计信息决定，不是契约。这次实测选中了（`key=idx_kb_created` + `Using index`），
> 如实记在文件头。**硬断言的是列序**（`(kb_id, created_at)`：等值在前、范围在后），
> 因为列序写反了索引就用不上，而这件事与环境无关。

> ★ 跑它要**起一个后端**，而沙箱会在两次工具调用之间回收游离进程 ——
> **"起服务"和"跑脚本"必须塞进同一次调用**。这次用一个 Python driver 干完整条链：
> `netstat` 排端口（`Bound` 也算占，见 `chat_api.py` 那段的说明）→ 起 jar
> （`--server.port` 顶掉配置文件里的 8081）→ 轮询 `/actuator/health` →
> 跑脚本 → `taskkill /F /T` → 复查端口已释放。
> **全程没碰 8081**（用户自己的后端跑在那里），用的是 8091/8092。

### `preview_probe.py` —— 在线预览 `/api/doc/{id}/preview`（真上传四类文件）

**2026-10-25 新增**（§3.5.12）。预览的四种形态只有真传对应格式才验得出来，
所以脚本用标准库**现场生成** docx / pdf，不动 `tools/verify/fixtures`：

```bash
F:\python\python.exe tools/verify/preview_probe.py
KB_API=http://127.0.0.1:8081 python tools/verify/preview_probe.py
```

- 现有文档**全部预览一遍**（真实 md 数据，顺带验超长文档的 `truncated`）；
- docx：自建 zip + `word/document.xml`，断言段落换行、`& < >` 实体还原正确；
- txt：CRLF 统一成 LF、中文正常；
- 超大 txt（25 万字符，刻意全是换行）：断言 `truncated=true` 且正文恰好 20 万字符 ——
  这样 kb-ai 侧几乎没有可切片内容，收尾不用等几分钟的向量化；
- pdf：只回 `mode=pdf` + `content=null`，并复查下载接口给的是字节不是 JSON；
- 边界：匿名 401 / 非法 id 10001 / 不存在 10004；
- 收尾把本轮上传的文档逐个等终态再删除（解析没完成时删除是 `30003`）。

输出写 `tools/verify/.out/preview_probe.out.txt`（UTF-8）—— Windows 控制台默认 GBK，
直接 print 中文会乱码，所以脚本不靠 stdout 给证据。

### `user_ai_config.py` —— 每用户 AI 配置 `/api/user/ai-config`（真库 + V5 迁移产物）（通过 43 / 0 跳过）

**2026-10-16 新增。** 它跟别的脚本的靶子完全不重叠：`user_ai_config` 是**唯一一张没有
`deleted` 列**的业务表，而且它验的两件核心事（密文怎么落库、时间戳怎么动）H2 一律给不出答案。

```bash
python tools/verify/user_ai_config.py
KB_APP=http://127.0.0.1:8091 python tools/verify/user_ai_config.py     # 后端在别的端口
```

七组 + 一次清理复查：

| 组 | 验什么 |
|-|-|
| **A** | V5 产物：`flyway_schema_history` 到 5、9 列、`api_key_cipher` 宽度 = 1024、**没有** `deleted` 列、`idx_user` 在 |
| **B** | 密文落库：不等于明文、长度 = `base64(12 + 明文字节数 + 16)`、同一把 Key 存两次得到**两段不同密文**、读接口只回打码值 |
| **C** | ★ `updated_at` 真的被推前 + 对照组「整行没变时它**不动**」 |
| **D** | 归属：每人一行、请求体里塞 `userId` 也改不了别人、管理员读自己的也是空的 |
| **E** | 探测链路：不带请求体时用库里那份、**上游收到的 `Authorization` 就是最初那把明文**、模型去重保序、探测不写库、200 但结构对不上仍算成功 |
| **F** | 错误码：401 → `40004`（且原文回显的 Key 已打码）、404/405/302 → `40005`、500/429 → `40002`、没配 → `40006`、连不上 → `40002` 且点名主机端口 |
| **G** | 清空 Key（只清凭据、保留地址与模型、幂等）+ 参数校验（超 255 / 形状非法 / 只剩 scheme / 尾斜杠被去掉） |
| **尾** | 按真实账号的 `user_id` `DELETE` 后核对这张表剩 0 行 |

真库独有、H2 给不出来的几件：

- **★ V5 真的落地了。** `schema-kbdemo.sql` 是按**最终形态**直接建表的、且测试 profile 里
  `spring.flyway.enabled: false` —— 所以"迁移文件写对了"和"真库上真的有这张表、这一列、
  这个宽度"是两件事，只有这里能验。**`api_key_cipher` 的宽度尤其值得钉**：它原来写成 512
  （只够 384 字节密文），算错了而校验层看着是放行的，属于"写入时才炸"的那一类。
- **★ `updated_at` 真的被推前**（`UPDATE` 的 SET 里刻意不含它 → 靠 MySQL 的
  `ON UPDATE CURRENT_TIMESTAMP(3)` 填）。这是本脚本存在的主要理由。
  外加**对照组**：一行所有列都没变时它**不动** —— 这是 MySQL 的既定语义
  （"有**别的**列的值真的变了才更新"），也是这套写法能成立的前提之一；
  如果哪天有人把 `updated_at` 显式写进 SET 子句，对照组就会红。
- **密文读回来是同一串**：E 组断言上游真实收到的 `Authorization` 就是最初写进去的明文，
  等于把"加密入库 → 解密 → 用"整条链在真库上走了一遍（H2 那套只是同一个逻辑的副本）。

> ★ **上游是脚本自己起的本地上游桩**（`ThreadingHTTPServer`，端口由系统分配）。
> 既不受外网影响，也**不会把测试用的假 Key 发到真实厂商的服务器上** ——
> 这一点比"少一个依赖"重要。桩按 `mode` 切换响应（ok / 401 原文回显 Key / 404 / 302 /
> 500 / 429 / 语法对不上），并把收到的每一个请求记下来（方法、路径、`Authorization`）。

> ★ **`token` 与 `user_id` 都是裸字符串，混起来编译器不会拦。** 这个脚本第一版就在这上面
> 连栽两次：一次把 id 当 token 传（报错在 20 行之后一个 `"Bearer " + token` 上，
> `TypeError: can only concatenate str (not "int")`），一次把 token 当 id 传
> （`%d format: a real number is required`）。**两次的报错点都离写错的地方很远**。
> 现在的结构是：各组只拿 token，要查库就 `uid("zhangsan")` 从模块级的 `USER_IDS` 里取。

> ★ 跑它要**起一个后端**，而沙箱会在两次工具调用之间回收游离进程 ——
> **"起服务"和"跑脚本"必须塞进同一次调用**。这次的 driver 还多做了两件事：
> 去掉 `SERVER__PORT` / `SERVER__HOST`（WorkBuddy 会话注入的，会顶掉 `server.port`），
> 以及每跑一次都**重新 `mvn package`** —— 因为要验的正是刚改的 `V5` 迁移文件，
> 跑旧 jar 等于什么都没验（第一次就是拿改前的 jar 跑的，白跑一轮）。
> 全程没碰 8081。

### `reconcile_index.py` —— kb-ai 索引对账（默认只读，`--apply` 才清）

**2026-10-26 新增。** 删文档 / 删库会在 `AfterCommit` 里调 `POST /ai/purge`，
但那条链路**失败只记 ERROR、不重试**：删库时文档还在 PENDING、kb-ai 刚好重启，
切片就留在 `kb.sqlite3` 里了。后果不是"已删文档还能被检索"（候选集按可见库过滤），
而是占磁盘、让 `/health` 的 `store` 与 MySQL 对不上。

真源是 MySQL：`kb_info.deleted=0` 是活库，`kb_doc.deleted=0` 是活文档；
kb-ai 的 `chunk` 表只回答"实际存了哪些 kb_id / doc_id"。

```bash
# 只报告（不写任何数据，不需要 token）
python tools/verify/reconcile_index.py

# 确认后清理；调 /ai/purge，幂等
set KB_AI_INTERNAL_TOKEN=<与 Java 的 kb.internal.token 一致>
python tools/verify/reconcile_index.py --apply
```

| 分类 | 判据 | 清理方式 |
|-|-|-|
| **整库孤儿** | `chunk.kb_id` 不在活库集合 | `{"kbId": ...}` 清整库 |
| **文档孤儿** | 库还活着，`doc_id` 已删 / 不存在 / 挂在别的库 | `{"kbId": ..., "docIds": [...]}` |
| **缺索引** | 活文档在 `chunk` 里一条都没有 | 只告警，不删（可能还在解析） |

- 退出码：`0` 一致 / `1` 有孤儿（dry-run）或清理后仍不一致 / `2` 环境失败。
- 自测（2026-10-26）：往 `chunk` 插一条假切片 → 报告 `3 kbs / 8 docs / 61 chunks`
  并列出孤儿；`--apply` 返回 `matchedDocs=1 deletedChunks=1`，复查回到
  `2 kbs / 7 docs / 60 chunks`。
- **不直接写 kb-ai 的 sqlite**：清理统一走 `/ai/purge`，否则会绕过它丢分词缓存的逻辑。



### `ui_check.cjs` —— 未实现接口的页面提示

登录 → 打开一个**依赖未实现接口**的页面 → 断言它被显示成「尚未实现」，
而不是 axios 的英文原话（`Request failed with status code 500`）或「系统繁忙」。
这个场景来自一个真实 bug（2026-10-11）。除了页面文案，它还**拿页面自己那条路径打一发**
（`POST /api/ai/chat`）取网络层证据：HTTP 404 + `code=10004`。

★ 观察对象换过一次：原先是「知识库」页 + `GET /api/kb`，等 #23 把 `/api/kb` 实现掉之后，
那三条断言就"如期"变红了。**红得对 —— 是里程碑推进了，脚本该跟着换，不是删掉它。**
现在盯的是 `/chat` + `POST /api/ai/chat`（`modules/chat` 与 `kb-ai` 都还没建）。
哪天 AI 问答也上线，这个脚本还会再红一次，继续换观察对象。

```bash
node tools/verify/ui_check.cjs
KB_APP=http://localhost:5173 node tools/verify/ui_check.cjs      # 打 Vite 开发服务器
KB_ROUTE=/chat KB_ENDPOINT=/api/ai/chat node tools/verify/ui_check.cjs   # 换观察对象（两个要一起换）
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

### `ui_users.cjs` —— 用户/部门管理收口 + 首页门户 + 系统自检（49 条）

这一轮改动的重点不是"接口通不通"，而是几件**只有真浏览器才验得了**的事，
所以断言全落在 DOM 和网络事件上：

1. **管理入口按角色出现/消失** —— 后端把 `@PreAuthorize` 打在 `UserController` 的**类**上，
   非管理员连用户列表都读不到。`zhangsan` 必须看不到「用户管理」「部门管理」「系统自检」
   三个菜单、直达 `/users`、`/depts`、`/system-status` 都只看到"无权限"说明面板
   （2026-10-24 起部门页与自检页收口为管理员专属，组织架构与自检信息对普通员工不再可见）。
   同时 `zhangsan` 的 `/` 首页**是业务门户**（欢迎卡在、探针卡不在）。
2. **非管理员进这三页时一个请求都不许发** —— 漏了 `if (!isAdmin) return` 的话，
   页面照样渲染"无权限"说明（DOM 断言还是绿的），但背后会打一条 403，
   用户先看到红色报错 toast。所以必须同时卡**网络层**：零 `/api/users`、零 `/api/depts`、
   零 `/api/health`、`/actuator` 请求、零 403。
3. **新建用户的部门选择器真能选中** —— `el-tree-select` 的弹层 teleport 到 body，
   必须真鼠标事件，而且有个动画时序坑（见下面「维护提醒」）。

admin 那一半走完整流程：读列表 → 新建（含选部门）→ 改昵称 → 禁用 → 重置密码，
外加"自己那一行的禁用按钮必须是灰的"（后端 `guardNotSelf` 的界面表现）。
自助改密只验**能打开**、不提交 —— 提交会把 `admin` 的密码改掉，后面所有脚本都连不上。

> ★ **2026-10-25 补的行操作对齐断言**：用户反馈"管理员后面三个操作的位置和其他两个用户
> 不一致"。根因是本人那行的「禁用 / 重置密码」外面包了 `el-tooltip` 的 `<span>`，
> 而 Element Plus 的 `.el-button + .el-button` 间距只看**相邻兄弟** —— 中间隔了 span，
> 间距和垂直对齐就变了。修法是三个按钮统一进 `.row-actions` flex 容器、间距交给 `gap`。
> 断言量的是几何：两行三个按钮的间隙都必须 ≈12、垂直中心在一条线上、容器左边界相同。
> 2026-10-26 又补了一条可访问性：灰按钮本身 `disabled`、Tab 不到，焦点必须落在外面那层
> `span`（`tabindex=0` + `aria-label`），键盘/读屏用户才知道"为什么不能点"。
> 同一天还加了**系统自检清单不谎报**：重排 rerank / CI / 在线预览必须标「已实现」，
> 页面上不能残留"尚未搭 / V1~V5 / 还没有删除接口"这些过期文案。

```bash
node tools/verify/ui_users.cjs
KB_APP=http://localhost:5173/login node tools/verify/ui_users.cjs   # 打 Vite（默认就是这个）
```

> ★ 它会**真的建一个用户并改他**。后端没有删除用户的接口（只有禁用），
> 所以跑完要按脚本头部那行 SQL 物理删掉。它自带两层保护：
> ①测试账号已存在就立刻退出、什么都不写；②创建那一步没确认成功，
> **后面所有"点表格行按钮"的动作全部跳过**。
> 第 ② 条是被真实事故逼出来的：第一版脚本在部门没选中、创建失败之后，
> 继续点了 `.btn-row-edit` / `.btn-row-disable` —— 点空落到表格第一行，
> 把真实用户 `lisi` 的昵称改掉、状态也禁掉了。

### `ui_ai.cjs` —— 我的 AI 设置（14 条：换供应商 = 换地址 + 换模型清单）

**2026-10-25 新增**，对应两条用户需求：「供应商选到自定义时 API 根地址要为空」、
「选一个供应商要带出它旗下的对话模型」。这两条都只能验界面 —— 后端只存 slug / 地址 /
模型名，不关心下拉里有什么。

```bash
node tools/verify/ui_ai.cjs
KB_APP=http://127.0.0.1/login node tools/verify/ui_ai.cjs     # 走 nginx
```

它只切下拉、读地址与选项，**不点保存、不点测试连接**，所以有真实 Key 的环境也能反复跑：

- 切到 DeepSeek：地址自动变 `https://api.deepseek.com/v1`，模型清单含
  `deepseek-chat` / `deepseek-reasoner`，且没有 embedding / 语音这类非对话项；
- 切到「自定义 / 自建网关」：地址**被清空**（不是保留上一家），模型下拉**没有预置项**；
- 手改预设地址后出现「恢复默认地址」，点一下回到该供应商的预设值（2026-10-26 补）；
- 再切到通义千问：地址换成 DashScope 兼容模式，清单换成 qwen 系列、没有 DeepSeek 残留。

> ★ 有个时序坑：页面初始供应商是**库里存的那个**，如果它正好就是你要选的，
> `@change` 不会触发（值没变），断言会测到"载入时的旧状态"。所以脚本先跳到智谱
> 再跳回来，保证每次都是真的 change。

### `ui_kb.cjs` —— 知识库页（60 条）

`kb_crud.py` 已经证明了 `/api/kb` 的接口契约，所以这个脚本只测**真浏览器里才成立**的四件事：

1. **两段式删除的顺序**。不带 `force` 且库内还有文档 → `20002`（**HTTP 200**，什么都不删），
   前端这时才该弹"要不要级联"的确认框。而 `20002` 走的是 `http.js` 的
   「HTTP 200 + 业务码非 0」分支，那里**默认会弹一条红色 toast** ——
   所以第一段调用必须带 `silent: true`。断言方式是**数屏幕上同时有几个错误提示**：
   这一段结束后必须是 0 条。接口层测不出这件事。
2. **权限按钮按后端下发的 `myPermLevel` 显示，并且"藏起来 ≠ 拦住了"**。
   口径在 2026-10-14 翻过一次：改之前列表接口不下发"我对这个库是什么权限"，
   前端只能让没权限的人也看到按钮、靠后端 403 兜住；现在有了这个字段，
   没权限的行**不该出现**「编辑 / 授权 / 删除」（操作列显示「只读」占位，不留空白）。
   **但这两条要一起验，缺一个都不算数**：
   - UI 侧：`edit/auth/del` 三个按钮的可见性全为 false，「详情」必须还在；
   - 后端侧：用页面内的 `fetch` **绕过按钮**直接 PUT / DELETE，
     必须照样 `403 / 10003`，且库真的没被改动。
     少了这一条，一个"只改前端隐藏按钮"的改动就能让整套权限断言变成装饰。
3. **编辑弹窗的切片参数不是拿列表行糊的**。列表项 `KbVO` 里没有 `chunkSize`/`chunkOverlap`
   （后端故意的），弹窗必须自己再调一次 `GET /api/kb/{id}`。
   断言"打开编辑框时切片长度是库里的真实值、改完重开能读回"。
4. **前端那条跨字段校验真的拦得住**（重叠长度 ≥ 切片长度）。后端 Service 里也有，
   但后端报错点离原因很远（会表现为 Python 侧切不出有效切片），所以前端先拦一次。

反向回退（证明第 2 条不是空转）：把 `KbListView.vue` 还原成改前的版本另建产物
（`npx vite build --outDir dist-old --emptyOutDir`），用 `static_proxy.py` 起在另一个端口、
`/api` 仍指向**同一个后端**，再跑**同一份**脚本：

    改前产物：57 PASS / 3 FAIL   ← 红的正是按钮可见性、只读占位、页面口径文案
    改后产物：60 PASS / 0 FAIL
    两次都绿的两条：绕过按钮直打接口仍被 403 ← 后端闸门没动过，所以它不该红

```bash
node tools/verify/ui_kb.cjs
KB_APP=http://localhost/login node tools/verify/ui_kb.cjs     # 走 nginx
KB_APP=http://127.0.0.1:18081/ node tools/verify/ui_kb.cjs    # 走 static_proxy（本机没有 nginx 时）
```

> ★ 它会**真的建两个知识库再删掉**。两层保护同 `ui_users.cjs`，另外收尾时还按
> **名字前缀**（`界面验证库`）兜底强删一遍 —— 万一某一步把库改了名，精确匹配会漏。
>
> ★ 「库里有文档」这个前置条件**没有接口能造**（`modules/doc` 还没实现），
> 所以直接用 `kb_doc` 插一行夹具（`id=9997001`）。拿不到 mysql 客户端时，
> 第 F 节那几条会打 `SKIP` 并打印原因，**不会伪装成 PASS**。

### `password_flow.py` —— 改密流程（自助 + 管理员重置）

`http_matrix.py` 是**无状态**矩阵，每条用例互不影响，所以能对两个入口各跑一遍。
改密是**有状态**的：写库、作废 token，跑完必须还原，中途失败也必须还原 ——
两种形态混在一个文件里，还原逻辑会缠住矩阵，所以单开一个。

29 条断言（直连后端；经 nginx :80 再跑 4 条 → 33 条），覆盖
`PUT /api/auth/password`（须验原密码）与
`PUT /api/users/{id}/password`（管理员重置他人、**不许改自己**），
直连 8081 与经 nginx :80 各跑一遍。
（2026-10-14 从 26 条涨到 29 条：多了两条 `sys_user.updated_at` 真库断言
和一条"三次失败的改密都没写库"。）

```bash
python tools/verify/password_flow.py
KB_SKIP_NGINX=1 python tools/verify/password_flow.py
```

它会在 `finally` 里把 admin / zhangsan / lisi 的密码改回 `admin123456`，
结尾再自检三个账号都能登录。**跑完务必看结尾那段自检**，它绿了才算还原成功。

**这个脚本是唯一一个不碰知识库、却需要 mysql 客户端的**（2026-10-14 起）：它直连库
查 `sys_user.updated_at`，验"改完密码这个字段真的往前走了"。原因见
`UpdatedAtNotWrittenOnUpdateTest` 的类注释 —— H2 没有 `ON UPDATE CURRENT_TIMESTAMP`
语义，只能断言"拼出来的 SQL 不含 `updated_at`"，至于数据库会不会真的填上，只有真库能答。
拿不到客户端时这几条打 `SKIP` 并计入跳过数，**不会伪装成 PASS**。

> 只覆盖四条受影响路径里的两条（自助改密、管理员重置他人密码）。另外两条
> （编辑用户、禁用）不给单独断言，因为它们和这两条调的是同一个 `SysUser#updateById`，
> 而 H2 那条测试已经在 SQL 层面把实体本身按住了。再补只是把同一次往返重做一遍，
> 却要多出 nickname / status 的还原逻辑 —— 还原越多，跑挂时留脏数据的概率越大。

> 还原是「值」还原，不是「哈希串」还原 —— BCrypt 每次加盐不同，哈希必然变，
> 别拿哈希串去对比。

几条断言看着多余，其实都是钉具体语义的，改动前先看文件头的说明：
「失败后原 token 仍可用」「成功后**本次这个** token 也 401」「管理员不能重置自己」
「非管理员调用的目标 ID 故意取成登录人自己」（这样 `@PreAuthorize` 若没在方法体
之前执行，会先撞上"不能改自己"的 10001 而变红）。
还有一条顺手的：「三次失败的改密都没写库」—— 三条校验失败的请求都在 `updateById`
之前抛异常，所以 `updated_at` 一动也不该动。没有这条的话，将来把校验挪到写库之后，
"失败的请求也改库"这种脏事从返回码上是看不出来的。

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
- 第 4 节的 `编辑后 updated_at 变化` 是**这个脚本在 H2 之外的核心价值** ——
  H2 没有 `ON UPDATE CURRENT_TIMESTAMP`，这条只有真库能验。
  （`password_flow.py` 从 2026-10-14 起也有一条同类断言，验的是 `sys_user`。）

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

### `lib/sqlcli.py` —— 共用的 mysql 命令行客户端

`kb_crud.py` / `kb_authorize.py` / `password_flow.py` / `internal_gate.py`（E 组）/
`kb_stats.py` 都有一两句"直查库里那一行"的需求（`updated_at` 变没变、`deleted` 是 0 还是 1）。
这台机器上没有装 mysql-connector / PyMySQL，但 `D:/MySQL/Server/bin/mysql.exe` 一直在 ——
所以走命令行客户端 + `-N -B`（不输出列名、制表符分隔），拿回来就是好解析的纯文本。

```python
from lib.sqlcli import scalar, sql, sql_ready
if sql_ready():
    before = scalar("SELECT updated_at FROM kb_info WHERE id = %s;" % kb_id)
```

★ **`scalar()` 只返回第一列的第一个格子**。要一次取多列，得自己把首行按 `\t` 切开
（`internal_gate.py` 的 E 组为此写了个本地 `cells()`）。踩过的现场：脚本对着一句
多列 `SELECT` 用 `scalar()`，结果打印出 `['9001']`，看着像"库里只有一列"，
实际是解析方式错了 —— 当时那两条 FAIL 全是脚本自己造的，不是代码坏了。

**规矩是"拿不到客户端就 SKIP，不许 FAIL 也不许 PASS"**：`sql_ready()` 为假时调用方
打印 `SKIP` 并计入跳过数（各脚本结尾都会把跳过数写出来）。理由是这类断言验的是
**MySQL 特有行为**，换台没装客户端的机器不代表代码有问题 —— 但也绝不能算通过，
否则"全绿"两个字的含义就被稀释了。

> 2026-10-14 之前这三个函数在两个脚本里各抄了一份完全相同的实现，
> `password_flow.py` 要用的时候才抽出来（重构与新增断言分成了两个提交）。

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

`navigate()` 会检查 `Page.navigate` 返回的 `errorText`，打开失败就直接抛错并提示用
`KB_APP` 换入口。这是被一次真事故逼出来的（2026-10-14）：`ui_401.cjs` 的默认入口是
`http://localhost/login`（80 端口），当时 nginx 没起，页面停在空白页上，
脚本第一句 `sessionStorage.clear()` 就抛
`SecurityError: Failed to read the 'sessionStorage' property ... Access is denied` ——
**报错看着像前端代码坏了，其实只是服务没起**，白查了半天。

### `ui_doc.cjs` —— 文档页（45 条：真上传 → 真解析 → 在线预览 → 真下载 → 重建索引入口）

**2026-10-19 新增。** 这一页之前的状态是「后端全通、界面上一个入口都没有」——
上传/下载/删除只能靠 `doc_upload.py` 打接口。所以这一篇验的不是接口，是
**只有真浏览器里才成立的那几件事**。

```bash
# kb-ai + 后端 8081 + Vite 5173 三个都要在跑（同一次工具调用里起，见下）
node tools/verify/ui_doc.cjs
KB_APP=http://localhost/login node tools/verify/ui_doc.cjs     # 走 nginx
```

A 入口 / B 自建库与源文件 / C URL 带 `kbId` 与按钮可用性 / D 上传（含 `.doc` 拦截）/
E 轮询到终态 + E4~E8 在线预览（管理员点标题打开、Markdown 渲染、源码切换、复制、下载入口、关闭）/
F 下载与「重建索引」入口（`F6`）/
G 权限反向（只读账号，含 `G3+` 也能预览、`G5+` 看不到重建索引）/ H 删除（含 `H1+` 删除文案
与 `/ai/purge` 实现一致）/ I 清理。

这里才有、别处验不到的五条：

- **上传要真的塞一个文件进去**：`input.files` 是只读的 `FileList`，JS 构造不了，
  只能用 CDP 的 `DOM.setFileInputFiles`（`lib/cdp.js#setFileInput`）。它会**真的派发
  `change` 事件** —— `el-upload` 的 `on-change` 靠这个事件，不派发的话文件塞进去了、
  界面一片空白。
- **在线预览要真的在当前页打开**（2026-10-25 新增）：点标题 → 弹窗 → 正文里必须
  出现上传文件里的那句话。这条能抓住"预览接口写好了、标题没接上"和"弹窗打开了、
  内容没渲染"两类问题，接口层都看不出来。只读账号同样要能打开（预览只要 `READ`）。
- **Markdown 必须是"真渲染"**（2026-10-26）：上传的夹具改成 `.md`，断言预览区里有
  真正的 `<h1>` / `<strong>`，再切「源码」必须看到原始 `#` 标记，「复制全文」要有成功
  提示。只断言"字符串出现"的话，把渲染关掉、直接显示原文也能绿 —— 这条就是防这个的。
- **下载要真的落成一个文件**：开 `Page.setDownloadBehavior` 指定目录，点完下载等文件
  落盘，再**逐字节比**（`F3`）。这条路径的两种静默失败（`window.open` 被 401、
  "200 + JSON" 存成假文件）都会在这里现形。
- **权限按钮跟着权限走**：`DocVO` 不下发 `myPermLevel`，这一页的权限是
  `kbId → 知识库列表里的 myPermLevel` 推出来的。写错字段名 / 下拉没加载完就判定，
  症状是**按钮永远灰的**（接口全好、功能全废），接口层测不出来。
- **`.doc` 的文案是「另存为 .docx」**，不是一句笼统的"不支持该类型"（`D3`）。

> ★ **第一次跑红了 2 条，只有 1 条是产品 bug** —— 又一个范例：
> ① `C1` 读 `.doc-kb-select input` 的 `value`：Element Plus 2.7 那个 input 是给
> 「可搜索」模式用的，单选非 filterable 时恒为空。报了个"显示为空"的假 FAIL，
> 而同一组 `C2`（按钮可用）是过的 —— **功能本来就对，是断言挑错了元素**。
> ② `D5` 等"正在解析"的提示超时：**这条是真 bug**。上传弹窗的「移除」只清了进度、
> 没从 `fileList` 数组里删，于是 `.doc` 留在待传列表里跟着一起提交，
> 结果从"1 个成功"变成"1 成功 1 失败"，提示自然不是"正在解析"。
> 更隐蔽的是 `onChange` 用了 el-upload 传进来的第二个参数（组件内部列表）——
> 我这边删掉的文件，下一次 `change` 时又被它原样带回来了。

**变异验证**（都变红并已还原，`git diff -- kb-web | grep -aE '^\+.*(v-if="true"|return !!p|kbId: ..,)'` 反查无残留）：

| 变异 | 变红的断言 |
|-|-|
| `canWrite` 改成"有任何权限就行" | `G4` 只读账号的上传按钮变成可用 |
| 删除按钮 `v-if="canWrite(row.kbId)"` → `v-if="true"` | `G5` 只读账号看见了删除按钮 |
| `query.kbId` 不读 `route.query` | `C1` 显示"全部知识库"，并连带 `C2`/`D1`/`D2` |

值得记一笔：**`G7`（绕过按钮直打接口仍返回 `10003`）在上面三个变异下始终是绿的** ——
这正是它存在的意义。按钮藏不藏只是界面，闸门在后端。

> ⚠️ **`F4`（落地的不是一段 JSON）在当前后端上恒绿，它不是这次跑出来的证据。**
> 下载失败走的是真 HTTP 4xx/5xx，不会出现"200 + JSON"。它是一条护栏，防的是
> `ResultCode` 里那些 `httpStatus = 200` 的码哪天被用到下载路径上 ——
> 少了 `docApi.download` 里那句 `blob.type.includes('json')`，用户会得到一个
> 名叫 `xxx.txt`、内容是 `{"code":10004,...}` 的假文件。要让它变红，
> 得同时删掉那句判断**且**让后端返回 200+JSON，缺一不可。

> ★ **收尾必须物理清盘（2026-10-20 补的 `purgeRows`）**：`DELETE /api/kb/{id}?force=true`
> 是**逻辑**删除（`deleted=1`，行还在），所以每跑一次这里就留一行 `kb_info`。
> 而 `kb_crud.py` / `kb_authorize.py` 收尾是拿**全表计数**当"清干净"的判据的，
> 于是跑过几次界面验证之后那两个脚本开始报"三张 kb 相关表回到 0 行"失败 ——
> 现象像"后端删除坏了"，真正的原因在这里。实测积了 **10 行** `kbuidoc` / `kbstatui`。
> 清理条件写死为 `code` 精确匹配 + `deleted = 1`，**不按名字前缀删**（这个脚本连的是开发库）。

### `ui_stats.cjs` —— 统计看板（22 条：页面 = 接口 = 库，三方对齐）

**2026-10-19 新增。** `kb_stats.py` 已经把后端 48 条验穿了，这一篇不重复验接口，
只验**展示层会不会把数字显示错** —— 比率是 0~1 还是百分比、`docCoverage` 看不看窗口、
分母为 0 时显示 `0%` 还是空。这类错误**不报错、只显示成错的数字**，比白屏更难发现。

```bash
node tools/verify/ui_stats.cjs      # 要后端 8081 + Vite 5173；mysql 客户端拿不到时 B/C 组 SKIP
```

A 入口 / B 夹具（自建库 + 插 3 行日志）/ C 三方对齐 / D 窗口切换 / E 空态 / F 清理。

- **夹具直接插 `ai_retrieval_log`**（id `9901xxx` 段，`trace_id` 前缀 `ui-stats-`），
  不走 `#37` 回调 —— 那一步要验的是回调链路，`internal_gate.py` 的 E 组已经钉了。
  插的行**必须带 `kb_id`**：`kb_id IS NULL` 的行不计入任何按库统计，
  插漏了会看到"库里有行、接口返 0"这种自相矛盾的现场。
- **数字是三方对齐的**：`C2~C4` 同时断言「接口返回的值」「页面文本」，
  而这两个又和插进去的 1200/800/400 对得上（均值 800、P95 nearest-rank = 1200）。
  只断言页面非空是没有意义的。
- **顺序不能反**：删日志 → 验空态 → 删库。空态要用"删掉日志之后"的状态，而库还得留着。

> ★ **`D3` 是一条弱断言，得说清楚**：它验"换窗口后 `docCoverage` 文本没变"，
> 但这个库一篇文档都没有，前后都是 `0.0%` —— 它只能证明"没变成 NaN/空白"。
> `docCoverage` 与窗口无关这个**语义**由 `kb_stats.py` 的 E 组钉住
> （它用「READY 篇数 / 未删篇数」重算再和接口比）。别把 D3 当证据。

**变异验证**（都变红并已还原）：

| 变异 | 变红的断言 |
|-|-|
| `pct()` 去掉 `× 100` | `C2` 显示 `0.7%`、`C3` 显示 `0.3%` |
| 默认窗口 `daysAgo(6)` → `daysAgo(7)` | `C6` 按天明细变成 8 行 |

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
| `KB_SKIP_NGINX` | http_matrix, password_flow, kb_crud, kb_authorize, internal_gate | 空 | 置 `1` 只打后端 |
| `KB_APP` | internal_gate, kb_stats, user_ai_config | `http://127.0.0.1:8081` | 后端直连地址（**不是**前端入口，同名不同义，注意区分） |
| `KB_GATEWAY` | internal_gate | `http://127.0.0.1` | 网关地址（验 `/internal/**` 被 nginx 挡） |
| `KB_INTERNAL_TOKEN` | internal_gate, kb_stats | `application-dev.yml` 里那个公开开发默认值 | 内部共享密钥，改过 dev 配置就要跟着改 |
| `KB_ADMIN_USER` / `KB_ADMIN_PASS` | http_matrix, ui_check, ui_users, password_flow, kb_crud, kb_authorize, internal_gate, user_ai_config | `admin` / `admin123456` | 种子账号（`user_ai_config.py` 只借它那个密码，账号名写死 `admin`/`zhangsan`/`lisi`） |
| `KB_MYSQL` | kb_crud, kb_authorize, password_flow, ui_kb, internal_gate, kb_stats, user_ai_config | `D:/MySQL/Server/bin/mysql.exe` | mysql 客户端路径（`lib/sqlcli.py` 读它） |
| `KB_DB` / `KB_DB_USER` / `KB_DB_PASS` | kb_crud, kb_authorize, password_flow, ui_kb, internal_gate, kb_stats, user_ai_config | `kb_platform` / `root` / `1234` | 直连库用的凭据 |
| `KB_USER2_USER` / `KB_USER2_PASS` | password_flow | `zhangsan` / `admin123456` | 被重置的目标账号 |
| `KB_USER3_USER` / `KB_USER3_PASS` | password_flow | `lisi` / `admin123456` | 收尾自检用的第三个账号 |
| `KB_APP` | ui_check, ui_401, ui_users, ui_kb | ui_check/ui_401: `http://localhost/login`；ui_users/ui_kb: `http://127.0.0.1:5173/login` | 应用入口 |
| `KB_CHROME` | lib/cdp | 自动搜索 | Chrome/Edge 可执行文件 |
| `KB_CDP_PORT` | lib/cdp | `9333` | CDP 调试端口（两个脚本同时跑要错开） |
| `KB_SHOT_DIR` | ui_check, ui_401, ui_users, ui_kb | `tools/verify/.out` | 截图输出目录 |
| `KB_TAG` | ui_check, ui_401 | `check` / `401` | 截图文件名标签 |
| `KB_ROUTE` | ui_check | `/chat` | 打开哪个路由（换观察对象时和 `KB_ENDPOINT` 一起换） |
| `KB_ENDPOINT` | ui_check | `/api/ai/chat` | 该页依赖的、当前仍未实现的接口（用来取 404/10004 证据） |
| `KB_USER` / `KB_PASS` | ui_check, ui_401 | `admin` / `admin123456` | 登录用账号 |
| `KB_USER` / `KB_PASS` | ui_users | `zhangsan` / `admin123456` | **非管理员**账号（验"看不到写入口"那一半） |
| `KB_NEW_USER` | ui_users | `kbui_testa` | 脚本要新建的测试账号；**跑完必须手工删掉**，见「收尾清单」 |
| `KB_NEW_KB` / `KB_NEW_KB2` | ui_kb | `界面验证库甲` / `界面验证库乙` | 脚本要新建的两个知识库名；收尾按**前缀 `界面验证库`** 兜底强删 |
| `KB_NEW_CODE` | ui_kb | `kbui-alpha` | 建库时填的英文标识（列表里会断言这一列） |

## 维护提醒

脚本里的期望值**是跟着里程碑走的**，接口长起来之后必须同步改：

- `http_matrix.py` 的 `CASES` 里还有 1 条断言写的是「`/api/doc` 是未实现的接口 → 404/10004」。
  `modules/doc` 一落地它就会一直红 —— **那时它红得对，是脚本该改，不是代码坏了**。
  （2026-10-12：`/api/kb` 已经被 `modules/kb` 实现，原来那条 404 断言已换成正面断言 200/0。）
  （2026-10-14：`#36`/`#37` 落地后，`internal_gate.py` 里原来那两条"密钥带对 → 404/10004"
  也已换成真实结果：参数错 → 400/10001、未知 `docId` → 200 + `accepted:false`。）
- `internal_gate.py` 依赖四件事，任一条变了就会红：
  ①`admin` / `admin123456` 还能登录（拿 JWT 用）；②`kb.internal.token` 还是
  `application-dev.yml` 里那个公开默认值（改过就要同步 `KB_INTERNAL_TOKEN`）；
  ③`#36`/`#37` 的路径与返回体字段名没改（改了要同步 A~C 组）；
  ④E 组要真库，且 `kb_doc` / `ai_retrieval_log` 里没有 id `9900000000001` 的残留
  （有就说明上次没收干净）。它现在**不再是只读脚本** —— E 组自建自清，
  跑完请确认它打出"剩 0 行"。
- `kb_crud.py` 依赖四件事，任一条变了它就会在**第 0 步基线**就红：
  ①V3 种子里的 `admin` / `zhangsan` / `lisi` 还在且密码是 `admin123456`；
  ②`/api/kb` 的五个路径与 `ResultCode` 映射没改；
  ③`kb_info` / `kb_grant` / `kb_doc` 三张表**开着头是 0 行**
  （不是 0 行说明上次没清干净，或有人在用这个库）；
  ④本机能起 nginx。第 ⑦⑧ 节会自动判 `SKIP` 而不是 FAIL。
- `kb_authorize.py` 依赖三件事，任一条变了它就会在**第 0 步基线**或**第 1 步建库**就红：
  ①V3 种子里的 `admin` / `zhangsan` / `lisi` 还在且密码是 `admin123456`；
  ②V2 种子的部门还是 `1000 / 1001 / 1002`，且三人的 `dept_id` 分别是 `1000 / 1001 / 1002`
  （脚本里那几个 `DEPT_*` 常量是写死的）；
  ③`/api/kb/{id}/authorize` 的三个路径没改。
  第 ⑨ 节会自动判 `SKIP` 而不是 FAIL。
- `password_flow.py` 依赖四件事，前三条任一条变了它就会在**第 0 步基线**就红：
  ①V3 种子里的 `admin` / `zhangsan` / `lisi` 还在且能登录；②他们的密码仍是 `admin123456`；
  ③`PUT /api/auth/password` 与 `PUT /api/users/{id}/password` 的路径没改；
  ④本机能连 MySQL（这条**只是让 `updated_at` 那几条 SKIP**，不会变红）。
  它红在第 0 步时，先怀疑这三个前提，别急着怀疑改密逻辑 —— 逻辑的断言都在第 1、2 步。
  > **第 0 步红在 `lisi` 上，先去看 `ui_users.cjs`。** 2026-10-13 那版 `ui_users.cjs`
  > 在表格行按钮上点空过，把 `lisi` 的密码重置成了 `Reset654321` 且没还原；
  > 一直留到 2026-10-14 才发现（`sys_user.updated_at` 也停在那一晚，是这次查
  > `updated_at` 缺陷时顺带看出来的）。现在的 `ui_users.cjs` 加了"第一行必须是自己刚建的
  > 用户"这道闸，但**历史污染不会自己消失**，只能靠 `PUT /api/users/3/password` 改回来。
- `ui_check.cjs` 的断言在 `★ 断言集中在下面这一块` 那一段，要跟着里程碑改。
  **注意 `KB_ROUTE` 和 `KB_ENDPOINT` 必须一起换**：前者是"打开哪一页"，
  后者是"这一页依赖的、目前还没实现的接口"。只换一个会出现"页面里根本没有这个接口
  的提示、但脚本还在拿它当证据"的四不像。
  2026-10-13 就是这一次：`/kb` + `GET /api/kb` → `/chat` + `POST /api/ai/chat`。
- `ui_users.cjs` 依赖四件事：
  ①V3 种子里的 `admin`（`KB_ADMIN`）、`zhangsan` 还在且密码是 `admin123456`；
  ②V2 种子的部门树里有 `1001 技术部`（脚本内写死了要点这个节点）；
  ③`KB_NEW_USER` 账号**不在库里**（在就会直接退出，不写任何数据）；
  ④路由与菜单类是 `.menu-users` / `.menu-depts` / `.menu-system-status`，页面钩子是
  `.no-perm` / `.btn-create-user` / `.btn-row-edit` / `.btn-row-disable` / `.btn-row-pwd` /
  `.btn-create-dept` / `.dept-add-child` / `.home-hero` / `.probe-card` —— 改名了记得同步。
- `ui_kb.cjs` 依赖六件事：
  ①`admin` / `zhangsan` 还在且密码是 `admin123456`；
  ②V2 部门树里有 `1001 技术部`（授权那一步要点这个节点）；
  ③两个 `KB_NEW_KB*` 名字**都不在库里**（在就直接退出，不写任何数据）；
  ④`kb_info` / `kb_doc` 开头是 0 行（否则第 F 节"文档数=1"那条断言会被别处的文档搅乱）；
  ⑤后端**必须是带 `myPermLevel` 的那一版**（2026-10-14 起）—— 老后端不下发这个字段，
   非管理员那一段会看不到按钮而"假通过"（其实是因为前端拿不到级别）。
   验的时候注意：前端页面走哪个后端由 `KB_APP` 指向的站点决定，
   而 Vite dev server 的 `/api` 是**写死 8081** 的，所以对着 5173 跑的时候，
   8081 上跑的必须是新构建，否则要用 `static_proxy.py` 把 `/api` 指到新后端；
  ⑥页面钩子：`.btn-create-kb` / `.btn-search-kb` / `.btn-reset-kb` / `.btn-kb-detail` /
  `.btn-kb-auth` / `.btn-kb-edit` / `.btn-kb-delete` / `.kb-form-submit` / `.grant-submit` /
  `.btn-revoke` / `.perm-note` / `.perm-readonly` / `.kb-cascade-confirm` —— 改名了记得同步。
  第 F 节拿不到 mysql 客户端时会判 `SKIP` 而不是 FAIL。
- **`el-tree-select` 的弹层要"等动画结束再量坐标"**（`ui_users.cjs` 踩过）：
  节点在 zoom 动画还没结束时就 `offsetParent !== null` 了，此时
  `getBoundingClientRect()` 是错位的，按它点会落在弹层外面、什么都没选中。
  正确顺序：等节点出现 → `sleep(700)` → **重新量一次**坐标 → 先 `mouseMoved` 再点。
  验证有没有点空用 `document.elementFromPoint(x, y)`。
- **断言 toast 不能用 `offsetParent` 判可见性**（`ui_kb.cjs` 踩过，代价是三条断言空转）：
  Element Plus 的 `.el-message` 是 `position: fixed`，而按规范 **fixed 元素的
  `offsetParent` 恒为 `null`** —— 拿它过滤的话，"这一步不该有红色提示"这类断言
  **永远为真**，明明弹了红字也照样 PASS。改用 `getBoundingClientRect()` 的宽高 +
  `getComputedStyle(e).opacity`。反向回退验过：把 `silent` 透传去掉，那条断言立刻变红，
  红色文案正是 `知识库下仍有 1 个文档，禁止删除…`。
- **别用 `document.querySelectorAll('.el-message').forEach(e => e.remove())` 清屏**：
  那些节点是 message 实例持有的，直接摘 DOM 会让它内部记的引用变孤儿。
  要"确保只剩本轮弹的提示"，就轮询等它自然过期（默认 3s，见 `waitToastsGone`）。
- `ui_401.cjs` 依赖「知识库」页上有一个写着「查询」的按钮来现场触发一次请求。
  那一页的工具栏改了，记得回来改 `CLICK_SEARCH`（`ui_kb.cjs` 里点的是同一个按钮）。

- `kb_stats.py` 依赖五件事，任一条变了它就会红：
  ①**V4 迁移已应用**且 `ai_retrieval_log.kb_id`（bigint / 可空）与 `idx_kb_created`
  还在 —— 有人手工改库它就在 A 组红；
  ②种子账号 `admin` / `zhangsan` / `lisi` 还在、密码是 `admin123456`
  （脚本里 `zhangsan` 是**写死**的，不走环境变量，比别的脚本更硬）；
  ③`kb.internal.token` 还是 `application-dev.yml` 里那个公开默认值
  （E 组和 F 组要拿它打 `/internal/**`，改过就要同步 `KB_INTERNAL_TOKEN`）；
  ④`ai_retrieval_log` / `kb_info` / `kb_doc` 开头是 0 行 —— 它自建 `993000000x1` 段、
  自清，但 C/D 两组是"不传 kbId 算全部可见库"，真库里别人留的数据会进分子；
  ⑤本机能连 MySQL。**拿不到客户端时整个脚本判 SKIP**（约 40 条），
  不是 FAIL 也不是 PASS：靶子要自己造，造不出来就不该给结论。
- `user_ai_config.py` 依赖六件事，任一条变了它就会红：
  ①**V5 迁移已应用**且 `user_ai_config` 的 9 列、`api_key_cipher` 宽度 1024、
  `idx_user` 索引、**没有 `deleted` 列**都还在 —— 有人手工改表它就在 A 组红；
  ②种子账号 `admin` / `zhangsan` / `lisi` 还在、密码 `admin123456`（账号名写死，
  不走环境变量）；③`kb.ai.crypto-key` 配着且是合法 32 字节 —— **它缺失时后端根本起不来**，
  这时整脚本第一步（健康检查）就红；④`user_ai_config` 开头是 0 行：它虽然自建自清，
  但"库里只有 zhangsan 那一行"这条断言是真的查全表；
  ⑤**跑之前要重新打包**（`mvn package -DskipTests`）—— 它验的就是你刚改的那份迁移脚本，
  拿着旧 jar 跑等于什么都没验（第一次就这么白跑了一轮）；
  ⑥本机能连 MySQL。**拿不到客户端时整个脚本判 SKIP**（43 条），不是 FAIL 也不是 PASS。
- 上面那一堆脚本里，**只有 `kb_stats.py` 与 `user_ai_config.py` 需要"先起后端再跑"**，
  而沙箱会在两次工具调用之间回收游离进程 —— 起服务和跑脚本要放同一次调用里
  （它们自己的 `KB_APP` 默认 8081，联调时建议显式换成别的端口，别顶着用户正在跑的那个）。
  `user_ai_config.py` 的 driver 还要顺手做两件事：去掉会话注入的
  `SERVER__PORT` / `SERVER__HOST`（会顶掉 `server.port`），以及确认 809x 端口空闲
  （`Bound` 状态也算被占）。

改期望值之前先分清：是**契约变了**（改脚本），还是**代码坏了**（改代码）。

## 收尾清单

跑完记得清干净，尤其是**别让静态站占着端口挡住自己起后端**：

```bash
# 1) 停掉 static_proxy（Ctrl+C 或按端口 kill）
# 2) 删掉旧产物与截图
rm -rf kb-web/dist-old tools/verify/.out
# 3) 核对端口释放：18081/18082 应为 closed，8081 与 80 才是该开着的
```

`ui_users.cjs` 跑完还要删掉它建的那个测试账号（后端没有删除用户的接口）：

```bash
"D:/MySQL/Server/bin/mysql.exe" -uroot -p1234 --default-character-set=utf8mb4 \
  -e "DELETE FROM kb_platform.sys_user WHERE username LIKE 'kbui_%'; \
      SELECT username, nickname, status FROM kb_platform.sys_user;"
```

最后那条 `SELECT` 应该只剩 `admin` / `zhangsan` / `lisi` 三行、`status` 全为 1。
如果多出别的行、或三人的昵称/状态不对，说明有脚本改到了真实数据 ——
**先还原数据，再去查是哪个脚本的哪一步越界了**，别直接往下走。

`ui_kb.cjs` / `kb_crud.py` / `kb_authorize.py` 跑完，`kb_info` 等表里会残留
**逻辑删**（`deleted=1`）的行 —— 业务上已经看不见，但为了回到"干净基线"
（下次跑脚本第 0 步会检查表是不是 0 行），还要物理删一次：

```bash
"D:/MySQL/Server/bin/mysql.exe" -uroot -p1234 --default-character-set=utf8mb4 -N -B \
  -e "DELETE FROM kb_platform.kb_doc; \
      DELETE FROM kb_platform.kb_grant; DELETE FROM kb_platform.kb_info; \
      DELETE FROM kb_platform.ai_retrieval_log; DELETE FROM kb_platform.chat_message; \
      DELETE FROM kb_platform.chat_session; \
      SELECT 'kb_info', COUNT(*) FROM kb_platform.kb_info; \
      SELECT 'kb_doc', COUNT(*) FROM kb_platform.kb_doc;"
```

两条 `SELECT` 都应该是 0。**不要**顺手删 `sys_dept` / `sys_user` —— 那两张是
Flyway 的种子数据，删了之后所有脚本的第 0 步都会红。

`internal_gate.py` 的 E 组是**物理** `DELETE`（`kb_doc` 里那行 `9900000000001` +
`ai_retrieval_log` 里它自己写的那条），不留逻辑删的行；它跑完自己核对"剩 0 行"，
看到那句就说明没给你留垃圾。`internal_gate.py` 的 D 组若跑了，记得把 nginx 停掉。

`kb_stats.py` 同理自建自清（`993000000x1` 段 + 回调写进去的雪花号行），
结尾会说一句"清理：靶子日志/文档/知识库都清干净了" —— 看到它就算干净。
另外它是**起后端 + 跑脚本一次做完**的，跑完记得确认那个临时端口的 java 进程已经退出。

`user_ai_config.py` 也自建自清（`user_ai_config` 里按真实账号 `user_id` 建的行，
跑完 `DELETE` 并核对回到 0 行 —— 那张表本来就没有种子数据，该是空的）。
它同样**起后端 + 跑脚本一次做完**，收尾要确认 `8092` 端口的 java 进程已经退出：

```bash
netstat -ano | findstr :8092        # 不该有输出
```

另外 `user_ai_config` 的靶子是**真账号的行**（`admin`/`zhangsan`/`lisi`），
所以万一脚本中途被强杀，下次跑之前先手工清一次：
`DELETE FROM kb_platform.user_ai_config;`（这张表没有种子数据，清空是安全的）。

## CI（2026-10-24 起）

`.github/workflows/ci.yml`：push 到 `main` / 开 PR 自动跑三个 job（并行）——
**kb-java** `mvn test`（H2 全量约 550 条，不依赖 MySQL）、**kb-ai** `pytest`、
**kb-web** `npm ci + build`。三件套都刻意离线可跑（H2 / sqlite / StubHttpServer /
mock 上游），所以 CI 里**不**起 MySQL/Ollama/nginx。

真正的"双服务接缝"（上传→解析→回调→检索）在 CI 里跑不了 —— 那部分靠本地
`doc_upload.py` 52 条真机验收。**分工：CI 管"改过就不该绿的东西"，真机脚本管
"只有两台服务都在时才有的行为"。**
