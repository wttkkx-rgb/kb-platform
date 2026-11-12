# kb-ai —— 文档解析、切片与检索（Python 侧）

Java 管**业务与权限**，这里管**AI 计算**。两边通过 HTTP 说话，没有共享数据库：
Java 出站调 `/ai/ingest`、`/ai/retrieve`、`/ai/chat`；这里回调 Java 的 `/internal/ai/**`。

**服务间鉴权**：所有 `/ai` 业务接口（含 `segment`、`purge`）均要求
`X-Internal-Token: <KB_AI_INTERNAL_TOKEN>`，与 Java 的 `kb.internal.token` 一致。
缺失或错误时返回 HTTP 401 + `unauthorized`，不执行处理任务、检索、生成或切片读写。
`/health` 继续允许匿名访问。密钥只证明调用服务身份，用户与库级权限仍由 Java 检查；
Python 继续仅监听回环地址或受控内网，不向公网开放 8000 端口。


- 现在能真跑通的是：**解析 → 切片 → 落 SQLite → bm25 检索 → 回调 Java**，
  以及 `/ai/chat` 的**整条链路**（`start`/`stage`/`retrieval`/`delta`/`citation`/`done`，
  含拒答）—— 生成需要模型，接上 `KB_AI_LLM_PROVIDER=openai` 或由 Java 在请求头里
  代传管理员配置的平台聊天模型就能生成回答；员工无需配置个人 Key。
- **embedding 已接入（2026-10-23）**：`KB_AI_EMBEDDING_PROVIDER=openai` 走 OpenAI 兼容的
  `/v1/embeddings`（本机 Ollama 的 `qwen3-embedding:4b`，零新依赖），`vector` / `hybrid`
  真正可用、`auto` 自动升级到 `hybrid`；`embedding_provider=none` 时这些模式仍明确报 503（不降级）。
- 凭据怎么来的**两条路**见 `docs/跨服务契约待定项.md` 的 ⑬（方案 A 已在 kb-ai 侧落地）。

## 快速开始

```bash
# 依赖（用隔离 venv，别装到系统 Python）
C:\Users\ASUS\.workbuddy\binaries\python\envs\default\Scripts\python.exe -m pip install -r requirements.txt

# 起服务（三个变量必须给全，缺了会启动失败并说明缺哪个）
export KB_AI_INTERNAL_TOKEN=<与 Java 的 kb.internal.token 逐字相同>
export KB_AI_DATA_DIR=/tmp/kbai-data          # 切片库落在这里
export KB_AI_JAVA_BASE_URL=http://127.0.0.1:8081
C:\Users\ASUS\.workbuddy\binaries\python\envs\default\Scripts\python.exe -m uvicorn app.main:app --port 8000
```

```bash
# 自检
curl http://127.0.0.1:8000/health
curl -X POST http://127.0.0.1:8000/ai/retrieve -H 'Content-Type: application/json' \
  -H "X-Internal-Token: $KB_AI_INTERNAL_TOKEN" \
  -d '{"question":"年假有几天","deptIds":["1001"],"kbIds":["5001"],"retrievalMode":"bm25"}'
```

## 环境变量

| 变量 | 默认 | 说明 |
|-|-|-|
| `KB_AI_HOST` / `KB_AI_PORT` | 127.0.0.1 / 8000 | uvicorn 用命令行参数覆盖时这两个不生效 |
| `KB_AI_DATA_DIR` | `kb-ai/data/` | 切片库（SQLite 单文件）所在目录 |
| `KB_AI_JAVA_BASE_URL` | `http://127.0.0.1:8081` | 回调的 base；`callbackUrl` 给相对路径时用它拼 |
| `KB_AI_INTERNAL_TOKEN` | 无 | **必填，≥16 字节**，与 Java 的 `kb.internal.token` 必须逐字相同 |
| `KB_AI_CALLBACK_TIMEOUT` | 10 | 单次回调超时（秒），连接超时固定 3s |
| `KB_AI_EMBEDDING_PROVIDER` | `none` | `none` 使用 BM25；`openai` 调用兼容的向量接口，模型与地址必填，Key 可选 |
| `KB_AI_INGEST_LEASE_SECONDS` | 60 | 任务处理租约秒数，心跳每三分之一个租约续期，至少 1 秒 |
| `KB_AI_LLM_PROVIDER` | `none` | `none` = 只有请求头带齐 `X-Ai-*` 时才调模型；`openai` = 用系统级 `KB_AI_LLM_*`。两者都没有 → 生成路径 503 |
| `KB_AI_LLM_MODEL` / `KB_AI_LLM_BASE_URL` / `KB_AI_LLM_API_KEY` | 无 | 系统级 LLM 凭据（全站一把）。`PROVIDER=openai` 时**模型与地址必填、Key 可空**（本地推理服务通常不要 Key）。它与"Java 在请求头里传的平台凭据"是**两条路**，规则见下 |
| `KB_AI_LLM_REASONING_EFFORT` | 空（不发这个字段） | 透传给上游的 OpenAI 标准参数，取值 `none` / `minimal` / `low` / `medium` / `high`。**它不是"关思考"的通用开关** —— 本机实测 Ollama + `qwen3:4b` 的六种写法（裸请求、`think:false`、消息里 `/no_think`、`chat_template_kwargs`、`reasoning_effort=none`）**没有一种真的关掉思考**，最后一种只是把思考文本从 `reasoning` 字段搬进 `content`，正文变成"首先，用户的问题是…"。要快就**换一个不思考的模型**（qwen2.5 / llama3.1 这类） |
| `KB_AI_LLM_TIMEOUT` | 60 | 读超时（秒）。它是"两个增量之间的最长间隔"，不是整段回答的总时长 |
| `KB_AI_CHUNK_SIZE` / `KB_AI_CHUNK_OVERLAP` | 500 / 80 | 切片默认值，Java 侧每篇文档可以覆盖 |
| `KB_AI_MAX_DOCUMENT_CHARS` | 5000000 | 单文档正文上限，超了拒收（422） |
| `KB_AI_BM25_K1` / `KB_AI_BM25_B` | 1.5 / 0.75 | BM25 打分参数（原论文口径） |

## 目录

```
app/
  config.py         Settings（dataclass）+ 启动即校验；配置不对就起不来
  tracing.py        traceId：contextvars 存，白名单/长度与 Java 侧同一套规则
  errors.py         ApiError + 三个异常处理器；错误响应是 {error, message, traceId}
  sse.py            SSE 帧化 —— 唯一一处把事件变成字节；那两条"错了不报错"的规则在这里 assert
  schemas.py        四个接口的报文（字段名与 Java 的 DTO 逐字一致）
  retrieval.py      检索核心（search / dedupe）—— /ai/retrieve 与 /ai/chat **共用这一份**
  embedding/        provider：base.py 抽象 + null_provider.py（报 503）+ openai_compat.py（真实现）
  llm/              provider 插槽 + 凭据：base.py 抽象 / credentials.py（X-Ai-* 头）/ null_provider.py
  store/            db.py（SQLite：chunk 表 + visible_rows + purge_kb）+ bm25.py（打分本体）+ vector.py（向量打包/余弦）
  ingest/           parse.py（pdf/docx/md/txt）→ chunk.py（切片）→ service.py（编排 + 回调）
  chat/             pipeline.py：产出 (事件名, payload) 二元组，**不碰字节**（帧化归 sse.py）
  api/              ingest.py / retrieve.py / chat.py / purge.py / segment.py 五个 router
  main.py           create_app()：日志、traceId 中间件、建表、挂路由、/health
tests/              185 条单测（见「测试」）+ llm_stub.py / embedding_stub.py（薄壳与桩）
tools/              mutate_purge.py / mutate_segment.py / mutate_embedding.py：变异脚本
```

> `retrieval.py` 是单独抽出来的一层，理由很具体：抄第二份的代价不是"多几个字"，
> 而是两份会漂移 → **直连 kb-ai 检索得到一个结果、经 Java 打问答得到另一个结果**，
> 而这类不一致不会有任何报错。

## 接口

### `POST /ai/ingest`（§4.1）

立刻返回 `{"accepted": true, "taskId": "..."}`，真正的活在后台跑 —— 解析大文档是几十秒级，
而 Java 侧出站读超时是 60s，做成同步必然撞超时（超时后 Python 还在跑、还会回调，状态就乱了）。

后台跑完调 Java 的 `#36`：

```json
{"docId": "...", "status": "READY", "indexVersion": 1, "chunkCount": 12, "errorMessage": null, "costMs": 1530}
```

- `chunkCount` **只在成功时带**。"不传"与"传 0"语义不同（Java 那边是包装类型 `Integer`），
  失败还带 0 会把库里的值抹掉。
- 失败也要回调（`status=FAILED` + `errorMessage`）：不回调的话文档永远停在 PARSING，
  界面上一直转圈，而 Java 侧不会有任何报错 —— 它只是在等一条永远不来的通知。

任务受理前写入 SQLite 的 `ingest_job` 表。同一 `docId + indexVersion` 复用任务，首次受理的处理参数保持固定，重复投递已完成任务会重发原结果。知识库或部门归属冲突时返回 409。

解析 worker 每秒检查任务，使用租约和心跳保持处理权。进程中断后，租约到期的任务可以被接管，旧 worker 的索引提交会校验处理权。每个任务库串行处理，暂时处理故障最多尝试 3 次，文档格式等永久错误直接报告失败。

最终结果先保存到任务表，再回调 Java。回调通信失败按 2、4、8、16、32、60 秒延后重发，之后保持 60 秒间隔，处理阶段复用已保存结果。`/health` 的 `ingestJobs` 返回各状态的计数。清理知识库或文档时会取消关联的待处理任务。

Java 在开发和部署配置中启用恢复轮询，每分钟重投更新时间超过五分钟的非终态文档，每批最多 20 个。它沿用文档原部门与索引版本，可以恢复旧版遗留的在途记录。缺失源文件或部门信息时记录失败原因，便于重新上传。临时通信故障保留已保存文件和新索引版本，等待再次投递。

### `POST /ai/retrieve`（§4.2）

请求 `{question, deptIds[], kbIds[], topK, retrievalMode, enableRerank}`，响应 `{segments[], costMs}`。

| `retrievalMode` | 行为 |
|-|-|
| `bm25` | 可用（纯关键词通道，不需要 embedding） |
| `vector` / `hybrid` | **已接入**：embedding 配了就走余弦 / RRF 融合；`embedding_provider=none` 时仍 **503 + `embedding_not_configured`**（点名要了就必须给或者报错，不降级） |
| `auto` 或不传 | **按本服务的能力挑**：有 embedding → `hybrid`，没有 → `bm25`，并记一条 INFO 说明挑了哪条、为什么（待定项 ⑮ 的方案 B，2026-10-17 定案） |

**为什么 `auto` 不 503**：`auto` 的字面语义就是"我不管你怎么做"。在 `auto` 上抛
"缺 embedding"等于把"我懒得挑"翻译成"不可用"，而这台机器上 bm25 明明是可用的。
"没有的能力就报错、不降级"约束的是**显式点名**的情形，两者不冲突。
判据见 `tools/verify/chat_stream.py` 的 B-0 与 E-19。

`enableRerank=true` 时（2026-10-24 起已实现）：粗排先进一个 ≥50 的精排池
（`RERANK_POOL_FACTOR`/`RERANK_POOL_MIN`），再对池内候选做 **query×候选块的独立余弦重排**，
`rerankScore` 如实填、最终排序按它走；候选块没有向量（embedding 未配置时期建的）垫底、
分保持 `null`。没有 embedding 能力时仍是可选增强：不报错、`rerankScore` 保持 `null` 并记 WARN。
**诚实边界：这不是交叉编码器（cross-encoder）精排** —— 交叉编码器要专门的重排模型
（torch/onnx 级依赖，requirements 刻意不引）；余弦重排能把"词面命中、语义无关"的候选
踢下去，但区分度弱于真正的 cross-encoder。要上 cross-encoder 时再引入模型，
`_rerank` 就是这个扩展点。行为约定见 `tests/test_rerank.py`（4 条，含"RRF 冠军被翻案"）。

### `POST /ai/chat`（§4.3 → §3.6.5 的 SSE 事件流）

请求 `{question, deptIds[], kbIds[], sessionId, messageId, history[], topK, retrievalMode, enableRerank, temperature}`。
响应是 `text/event-stream`，事件与 §3.6.5 一致：

```
event: start      data: {"sessionId":"...","messageId":"...","traceId":"..."}
event: stage      data: {"stage":"retrieving","text":"正在检索知识库…"}
event: retrieval  data: {"segments":[{segmentId,docId,docTitle,headingPath,pageNo,score}]}
event: delta      data: {"text":"..."}          ← 多个
event: citation   data: {"citations":[...]}     ← 在 delta 之后（编号要等生成完才确定）
event: done       data: {"messageId":"...","latencyMs":12,"rejected":false,"finishReason":"stop"}
```

**顺序是刻意的：校验 → 检索 → 检查能力 → 才开流。** SSE 一旦开始发，HTTP 状态码就固定成 `200`，
之后任何失败都只能变成流里的 `error` 事件 —— 而"本服务没有模型"应该体现在**状态码**上。
代价是 `stage: retrieving` 出现在流里时检索其实已完成（它成了过程提示）。

| 情形 | 结果 |
|-|-|
| 空 `kbIds` / 权限过滤后没命中 | **`200` + 拒答流**：`delta:"未找到相关依据"` + `done.rejected=true` + **`code=40003`** |
| 有召回，但模型答「未找到相关依据」且没引用任何片段 | **`done.rejected=true` + `code=40003`**（2026-10-23 补的第二拒答臂） |
| 有召回，但没配模型 | **`503` + `llm_not_configured`**，连流都不开 |
| 生成中途上游失败 | 流内 `error` 事件（`40001` 超时 / `40002` 不可用），**保留已输出的 delta** |

几条口径：

- **`40003` 一个字都不能改**：统计看板的 `rejectRate` 拿它算，改错了不报错、只让那个指标静默变成 0。
- **拒答有两个臂，都记 `40003`**：
  - 臂一（确定性，不碰模型）：一个片段都没召回 → 依据不足。
  - 臂二（2026-10-23 补）：召回到了、模型也说了话，但它说的是「未找到相关依据」
    **并且没有引用任何片段**。缺了这一臂的后果是真机验出来的：问「公司的股票代码是多少」，
    模型明明答「未找到相关依据」，`done.rejected` 却是 `false` —— 用户看到的文案是对的，
    只有统计看板知道，而拒答率是 §6 的验收指标之一。
  - **两个臂都不是语义级 grade**：臂二读的是模型的输出文本，不是它对"依据够不够"的判断。
    模型编一个带 `[1]` 的假答案时，臂二判不出来（也不该判）。
- **`retrieval` 事件刻意不带 `content`**：§3.6.5 的结构里没有它。带上等于每次问答都把每段切片正文
  塞进流，而且把"检索命中什么"和"答案依据什么"混成一件。
- **`citation` 只列答案真正引用到的**片段（按 `[n]` 标记去重）。越界编号（`[9]` 而只召回 5 条）
  **安静丢弃**：模型会编编号，为它抛错会把一次可用回答变成失败。
- **`retrieval` 的片段结构里没有 `content`，`citation` 有 `snippet`**（截断 200 字）——
  两者用途不同：前者是"命中了什么"，后者是"答案依据了哪一小段"。

> 直接调它调试：`curl -N -X POST http://127.0.0.1:8000/ai/chat -H "X-Internal-Token: $KB_AI_INTERNAL_TOKEN" -H 'Content-Type: application/json' -d '{...}'`
> （`-N` 关掉 curl 自己的缓冲，否则你会以为"不流式"）。

### `POST /ai/purge`（§4.6，2026-10-19）

删文档 / 删库时清切片。**这是清理切片的接口；与其余 `/ai` 业务接口一样，要求 `X-Internal-Token`。**

```
POST /ai/purge
X-Internal-Token: <与 Java 的 kb.internal.token / KB_AI_INTERNAL_TOKEN 一致>
{"kbId": "2111…", "docIds": ["2111…"]}     ← 省略 docIds = 清整库
→ 200 {"deletedChunks": 37, "matchedDocs": 2}
```

| 口径 | 为什么 |
|-|-|
| `kbId` **必填**，即使只删一个文档 | 双条件收窄。原先只有 `purge_document(db_path, doc_id)`（只按 doc_id），那是个跨库口子 —— 同一个 docId 出现在两个库里会一起清掉。docId 是雪花号、眼下全库唯一，但"目前撞不上"不能写进契约 |
| `docIds` **省略 ≠ 空数组** | 省略 = 整库；`[]` = **一行都不删**。反了就是"Java 传个空数组，把那个库还活着的文档一起清掉"，症状是"删一个文档，整个库都搜不到了"，而接口 200、日志一句正常 |
| **幂等** | 删不到任何行也是 `0/0` + `200`，不报 404。调用点在 Java 的 `AfterCommit` 里、失败只记日志，重试是唯一补救手段 —— 报 404 会让每轮重试都失败一次，把真故障埋掉 |
| 统一鉴权 | 与其他 `/ai` 接口共用路由组的内部密钥校验，读取与写入都要求可信服务身份 |
| 40001 之外不降级 | 查库出错照常 500，让 Java 记一条能搜到的 ERROR。吞掉只会得到"文档删了、切片还在、日志一个字都没有" |

删库为什么也调它：库在 Java 侧被逻辑删除后不在 `accessibleKbIds` 里，切片天然被
`kb_id IN (...)` 过滤 —— 检索上确实不漏，但那是靠另一处条件碰巧挡住，行还占着磁盘。
两种删除都清，代价只是一次 HTTP。

### `GET /ai/segment/{segmentId}`（§4.7，2026-10-20）

按 ID 取单个切片原文。补的是"Java 侧没有切片表了"之后那个洞（`kb_doc_segment` 在 V7 删掉）。

```
GET /ai/segment/2112514461881671682-2-0
X-Internal-Token: <KB_AI_INTERNAL_TOKEN>
→ 200 {"segmentId":"…-2-0","docId":"…","docTitle":"E2E-年假制度",
       "headingPath":"员工手册 > 第二章 休假","pageNo":null,
       "content":"员工每年享有五天带薪年假，工作满三年后增加到十天。…"}
→ 404 {"error":"segment_not_found","message":"切片不存在：…（可能已被重建索引或删除）","traceId":"…"}
```

| 口径 | 为什么 |
|-|-|
| **不做权限过滤** | 可见性判定只能有**一个入口**，在 Java 的 `VisibleScopeResolver`。这里再判一次 = 两套规则迟早漂移，而且它手上没有 `kb_grant`（那是 Java 的表） |
| **不做可见性二次筛选** | `visible_rows` 会把候选集先建再筛，那是检索的路径。按主键取一行没有"候选集"这回事，套上去等于为一条记录扫十万行 |
| **404，不回空正文** | 回 `content: ""` 会让前端显示"这段是空的"，用户以为文档没内容；真相是这条引用已经过期（重建索引或删除都会让旧 ID 失效） |
| **只按 `segment_id` 精确查** | 不做前缀 / LIKE。`doc-1-1-0` 与 `doc-1-1-01` 是两段，`LIKE 'doc-1-1-0%'` 两条都命中 —— 而 Java 那边是拿前缀判归属的，两边规则必须对得上：Java 判"前缀带横杠"，这里判"完全相等" |
| 要求 `X-Internal-Token` | 原文属于受保护数据；Java 先检查用户 READ 权限，再携带内部密钥获取原文 |

`score` / `pageNo` 都不填假值：前者要检索上下文，后者 md / docx 本来就没有页。

### `GET /health`

带 `embedding.provider / configured`、`llm.provider / configured`、`store`（切片/文档/知识库数）、`bm25TokenCache`。
能力状态放在健康检查里，是为了让"现在到底能不能用 vector / 能不能生成答案"一眼可查，而不是靠猜 ——
`embedding` 与 `llm` 是**两件独立的事**（前者影响检索模式，后者影响"要不要生成"），合成一个字段会让
"为什么检索能用但问答不行"变成要翻代码才知道的问题。

## 三件容易被做错的事

### 1. 权限过滤落在检索层，而且 BM25 的 IDF 让这件事比"内容泄漏"更硬

§4.2 的要求是「先按 `kbIds` + `deptIds` 取可见候选集，**索引只建在候选集上**」。
不能"全库建索引、查完再筛"——除了内容会进内存/日志，更关键的是 IDF 是**语料统计量**：
"只有别的部门才有的词"会把 IDF 压低，从而改变可见文档的得分与排名。
也就是说过滤不是"事后丢掉几条"能等价的东西。

空集合一律 fail-closed（空结果），**两层各挡一次**：`api/retrieve.py` 短路 + `store/db.py` 显式特判。
不能指望 SQL 的 `IN ()` 兜住：SQLite 容忍它（返回 0 行）而 MySQL 报语法错误 1064 ——
同一个空集合在 SQLite 上是安静的空结果、在 MySQL 上是 500。

### 2. BM25 是自己算的，没用 `rank_bm25`

`rank_bm25.BM25Okapi` 的 IDF 是 `ln((N-df+0.5)/(df+0.5))`，`df == N` 时为负，
而它的兜底 `epsilon * average_idf` 在 `average_idf` 本身为负时**兜出来还是负的**。
实测（查询与文档同文、jieba 分词后）：

| 语料 | BM25Okapi | 本实现（Lucene 口径） |
|-|-|-|
| N=1 | -1.9226 | 1.7261 |
| N=2 两篇相同 | -2.8165 / -2.8165 | 1.0939 / 1.0939 |
| N=2 一命中一不命中 | -0.0254（命中）/ **-0.02（不命中）** | 4.7933（命中）/ 0.0（不命中） |

最后一行是重点：**命中的排在后面**（查询词带负 IDF，命中的词越多扣得越狠）。
而"某个词出现在全部候选文档里"在我们的场景里是常态不是特例（候选集 = 一个部门的切片）。
改用 `IDF = ln(1 + (N-n+0.5)/(n+0.5))`（恒为正），于是 `score == 0 ⟺ 一个查询词都没命中`，
`score > 0` 才是可靠的召回判据。

另外：**纯标点不能当词项**。jieba 会把 `。` 切出来，留着它的话"都带句号"就成了共同词项 ——
实测一篇无关的报销文档会因为句号相同拿到 0.163 分被召回。

### 3. 降级是危险的，不是友好的

embedding 没接就报 503，不悄悄用 BM25 顶替：后者会让"我要的是混合检索、为什么结果这么差"
变成一个查不出来的问题（调用方拿到 200，无从知道排序来自另一条通道）。
同理 `vectorScore` / `rerankScore` **没算就是 `null` 而不是 `0`** —— `0` 会被读成"算过、结果是 0 分"。

## 接入 embedding

**现状（2026-10-23）：`KB_AI_EMBEDDING_PROVIDER=openai` 是一个能真跑的实现**
（`app/embedding/openai_compat.py`，OpenAI 兼容的 `POST {base_url}/v1/embeddings`）。
一处实现覆盖 OpenAI / 通义 / 火山 / vLLM / Ollama。本机用 Ollama 的 `qwen3-embedding:4b`（2560 维），
**零新依赖**（复用已有的 `httpx`）。

```bash
export KB_AI_EMBEDDING_PROVIDER=openai
export KB_AI_EMBEDDING_MODEL=qwen3-embedding:4b
export KB_AI_EMBEDDING_BASE_URL=http://127.0.0.1:11434/v1
# KB_AI_EMBEDDING_API_KEY 可空 —— 本地推理服务（Ollama）通常不要 Key
```

要点（都写进了代码注释与变异脚本 `tools/mutate_embedding.py`）：

1. **向量落在 `chunk.vector` 一列（BLOB）」**，不单独建表/不引向量库：本机量级下暴力余弦
   毫秒级完成，同库同事务保证"切片 + 向量"一起进一起出。老库的 `chunk` 表没有这一列，
   `init_schema` 用 `_ensure_vector_column` 补上（`vector` 为 NULL = 未配置时期建的切片）。
2. **ingest 的向量化在落库之前**：embedding 失败 → 整篇 FAILED、一行切片都不写，
   不留"切片进库了、向量却没有"的半成品。
3. **两个 embed 方法分开**（`embed_documents` / `embed_query`）：bge 系列要求查询侧加指令前缀。
4. 向量检索的候选集**同样必须是可见集合**（`db.visible_rows` 的结果），不把全量向量拿进来。
5. **vector 的 score 是绝对余弦（截断到 [0,1]），不 min-max**：余弦本身跨查询可比，
   bm25 才需要归一化（它的分无上界）。`sim <= 0` 不算命中，与 bm25 的"score > 0"同一口径。
6. `hybrid` 的融合用 **RRF**（`1/(60+rank)`），不直接相加分数：BM25 分无上界、随语料漂移，
   余弦相似度在 0~1，相加等于让量纲大的通道说话。

**接一个别的 provider**（比如 bge 的 onnxruntime 本地跑法）时要改的清单写在
`app/embedding/base.py` 的模块注释里（ingest 与 retrieve 两侧一行都不用改）。

## 接入大模型（LLM）

**现状（2026-10-17）：`KB_AI_LLM_PROVIDER=openai` 是一个能真跑的实现**
（`app/llm/openai_compat.py`，OpenAI 兼容的 `POST {base_url}/chat/completions` + `stream: true`）。
一处实现覆盖 OpenAI / DeepSeek / 通义 / 火山 / vLLM / Ollama —— 因为管理员维护的平台共享配置
本来就是 `base_url` + `model` + `api_key` 那套形状（"测试连接"打的是 `GET /models`）。

| 配置 | 谁在用 | 结果 |
|-|-|-|
| `KB_AI_LLM_PROVIDER=openai` + `KB_AI_LLM_MODEL` + `KB_AI_LLM_BASE_URL` | 系统级一把 Key | 所有请求都能生成 |
| `KB_AI_LLM_PROVIDER=none`（默认）+ 请求头带齐 `X-Ai-*` | Java 传递的管理员平台配置 | **也能生成** —— `none` 的含义是"没有系统级默认"，不是"禁止用模型" |
| 两者都没有 | —— | 生成路径 `503 + llm_not_configured`，拒答/检索/ingest 不受影响 |

> ⚠️ 第三行那个 503 是**开流之前**抛的（`api/chat.py` 先检查 `configured` 再开流），
> 因为"我没有模型"应该体现在 HTTP 状态码上；而生成**中途**失败只能变成流内 `error`
> （`40001` 超时 / `40002` 其它），并保留已输出的正文。

### 一次生成做了什么

`prompt.py` 拼 messages（system → 历史 → 本轮）→ `openai_compat.py` 流式读 SSE →
`chat/pipeline.py` 攒增量、解析 `[n]` 成 `citation`、发 `done`。

两条**必须记住**的口径：

- **片段编号是跨文件契约**：`prompt.py` 把片段编成 `1..N` 并要求模型标注 `[n]`，
  `chat/pipeline.py::_citations` 按 `segments[n-1]` 反查。跳号或从 0 开始都会让
  "引用指到错的那一条"——而**不会报错**。片段正文可以截断（`MAX_SEGMENT_CHARS`），
  但**绝不能少给某一条**。
- **一律不重试**：走到这里时 SSE 已经开给浏览器，部分正文可能已经在用户眼前。
  重发会把两段答案拼在一起，用户看到的是"说到一半突然从头开始"。
  （`#36` 回调能重试是因为那边重发幂等 —— 判据始终是"重发安不安全"。）

### 凭据从哪来 —— 两条路，谁优先写死在一处

| 路 | 来源 | 形态 |
|-|-|-|
| ① 平台配置（**优先**） | 管理员统一配置，Java 在出站请求头里代传 | `X-Ai-Api-Key` / `X-Ai-Base-Url` / `X-Ai-Model` |
| ② 系统级（兜底） | kb-ai 进程环境变量 | `KB_AI_LLM_API_KEY` / `KB_AI_LLM_BASE_URL` / `KB_AI_LLM_MODEL` |

规则在 `app/api/chat.py` 的 `_resolve_credential`：**请求头优先，系统级兜底**。
请求头只带了一部分（比如给了 Key 没给 base-url）时**整体回落**到系统级，并记一条 WARNING ——
"平台 Key + 系统级的 base_url"这种混用会得到一个没人能解释的失败。

这条规则就是**待定项 ⑬ 的方案 A**，而整个"凭据从哪来"被隔离在 `app/llm/credentials.py`：
换方案 B（kb-ai 拿 `userId` 反查 Java）**只需要改这一个文件的 `from_headers`**，
`chat/pipeline.py` 与 `llm/base.py` 一行不动。

### 再加一个实现类要动什么

1. 在 `app/llm/` 新建一个类继承 `LlmProvider`，实现 `configured` 与 `stream_answer`。
   `stream_answer` 是**生成器**，逐块 `yield` 文本；失败时抛 `ApiError`
   （`upstream_failed(...)` 或超时那个），`chat/pipeline.py` 会把它翻成 `error` 事件的
   `40002` / `40001` 并**保留已输出的内容**。
2. 在 `build_provider()` 里按 `settings.llm_provider` 挂上，并把取值加进
   `config.py` 的 `KNOWN_LLM_PROVIDERS`（不加的话 `validate()` 会拒绝启动 —— 这是故意的）。
3. 在 `config.py` 的 `validate()` 里加"非 `none` 时必须给哪些配置"。
   **注意 `LlmCredential.configured` 只要求 `base_url` + `model`**：
   本地推理服务（vLLM / Ollama 的 OpenAI 兼容口）通常不要 Key，要求 Key 必填会把
   这条合法路径判成"未配置"。`validate()` 必须与它同一口径（原先不一致，2026-10-17 修）。
4. 补一条真机证据：`tools/verify/chat_stream.py` 的 E 组已经按"模型配没配"分两支
   （`/health` 的 `llm.configured` 决定），加了新实现后它照样适用 —— 不需要再改脚本。
5. 如果新协议**不是** OpenAI 兼容，先改 `/health` 的 `llm.provider` 语义说明，
   否则排查的人会以为 `name` 就是协议名。

### 不许泄露明文 Key（三处，少一个等于没管）

1. `LlmCredential.__repr__` 被显式覆写成只打码的值 —— 默认 `repr` 会打出 `api_key`，
   只要它出现在任何一次 `logger.warning` / `logger.exception` 的堆栈里，Key 就落盘了。
2. 打码口径 **前 3 后 4**（短于 12 字符整体隐去），与 Java 侧 §3.8.4 一致 ——
   不一致的代价是排查时要记两套规则（"Java 日志里那 7 个字符是同一把 Key 吗"）。
3. `app/llm/` 下**不打任何日志**。"收到凭据了"这种日志收益极低，而它一旦写成
   `logger.debug("key=%s", key)` 就永久留在代码里了。要判断"有没有收到"看 `source` 字段即可。

## 已验收 / 已知缺口

**验收**（2026-10-17，`tools/verify/chat_stream.py` 更新为 **44 通过 / 0 失败 / 0 跳过**；
`tools/verify/kb_ai_live.py` 仍是 2026-10-16 的 **42 通过 / 0 失败 / 1 跳过**）。

- B 组（ingest）：真 md/docx/pdf 进 → 真切片落库 → 真 `#36` 回调。
- C 组（检索）：bm25 命中、**换部门查不到**、空 `kbIds` 200 + 空列表、`vector`/`hybrid` 503、
  `auto` 按能力落到 bm25（改之前是 400）。
- E 组（`/ai/chat` 真 SSE）：帧被客户端解析器还原、**帧以空行结束且每帧只有一行 `data:`**、
  **中文非 `\uXXXX` 转义**、拒答 `done.rejected=true` + `code=40003`、
  **有召回时按能力分两支**（没模型 → 503；有模型 → 真 `delta` + `citation`）、
  **换个 `deptIds` 就拒答**（权限过滤在 chat 里同样生效）、
  上游拒绝时**响应体不含明文 Key**。
- **生成路径的真机证据**（2026-10-17）：用一个本地 OpenAI 兼容桩当上游，
  经 Java 的 `/api/ai/chat` 问一句 → 流里 `delta`×2 + `citation` + `done(rejected=false)`，
  库里 assistant 正文是真实答案、`rejected=0`、`latency_ms=69`，检索日志 `hit=1`。
  **这一轮之前"经 Java 的真答案"从未跑通过**。
- 跳过的那 1 条是 `kb_ai_live.py` 的 D 组（要真 Java 后端）—— 那次 8081 没起，**如实 SKIP 而不是 PASS**。
- **`/ai/purge` 的真机证据**（2026-10-19，走 Java 的 `doc_upload.py`）：上传 → READY →
  真库 `chunk_count>0` 且本服务 sqlite 里有那一条 → 经 Java 删文档 → **本服务里该 doc 的切片归零**、
  再问同一句话召不回；再传第二份 → 删库（force）→ **整库切片归零**。
  两侧日志的 traceId 对得上（`/ai/purge` 两次都是 `200 OK`）。

**缺口，都不藏着：**

| 缺口 | 后果 | 什么时候必须补 |
|-|-|-|
| 任务库采用 SQLite 串行处理 | 处理吞吐受单任务并发上限约束 | 业务量增长后可扩展 worker 并发或独立队列 |
| 生成**没有重试**（刻意） | 上游偶发 429/5xx 时这一轮直接失败，用户要手动再问一次 | 要自动重试就得先解决"重发不幂等"——见下方"一律不重试" |
| **开流前失败时检索日志 `hit` 记 0** | Java 一帧都没收到，不知道有没有召回；统计看板会把这种轮次算成"未命中"，**系统性低估命中率** | 有模型之后这种轮次会很少；真要修得让 kb-ai 在 503 的响应头/体里回传候选数 |
| 没有 OCR | 扫描件解析出 0 正文 → 422 而不是"就绪却搜不到" | 需要扫描件时 |
| ~~没有 embedding / 向量检索~~ | **已接入（2026-10-23）**：`openai` provider 走 Ollama `qwen3-embedding:4b`，`vector`/`hybrid`/`auto` 都可用 | 已闭环。换别的 provider 见「接入 embedding」 |
| ~~没有精排~~ | **已补（2026-10-24）**：`enableRerank=true` 时粗排池（≥50）→ 候选**余弦重排**，`rerankScore` 有值、排序按它走。**非交叉编码器**（无 torch/onnx），区分度弱于真 cross-encoder | 想要 cross-encoder 级区分度时，在 `_rerank` 处接入重排模型 |
| ~~语义级 `grade` 未实现~~ | 已补一半：模型自己说「未找到相关依据」且没有引用 → 记拒答（2026-10-23）。**仍然判不出**"模型编了个带 `[1]` 的假答案" | 真要做需要一次独立的结构化调用，只让它回答"依据是否充分" |
| **`route` 节点未实现** | 永远走检索（与 §3.6.5 的默认一致，但"闲聊类问题也要检索一轮"） | 需要省这份开销时 |
| **`ApiError`（400 / 503 等）不打日志** | 拿 traceId 去 grep kb-ai 日志**一无所获**，只能看 Java 侧 `AiFallbackHandler` 记的片断 | 待定 —— 它会同时影响已提交的 `retrieve` 路径，所以不在这轮顺手改 |
| SSE 读超时只覆盖"等到开始响应" | **流中途卡死不设防**（Java 侧 120s 只管到响应头） | 需要时加心跳（`sse.comment()` 已经写好） |
| SQLite 单文件、单进程写 | 多实例部署会互抢 | 上生产前换 PG/MySQL |
| ~~切片没有删除接口~~ | **已于 2026-10-19 补上** `POST /ai/purge`（§4.6） | 已闭环。注意它**不会自动触发** —— 只有 Java 删文档/删库时才调；谁在外面直接删了文件或改了 SQL，切片还是孤儿 |

**待定**（与 Java 侧一并定，见工作区 `docs/跨服务契约待定项.md`）：

- ⑬ **平台模型凭据已接通**：管理员在平台设置维护共享配置，Java 出站代传 `X-Ai-*` 头；没有平台配置时继续使用部署级系统配置，旧个人配置不再参与问答。
- ⑭ **`§3.6.5` 的 `start.messageId` 没有下来的通道** —— kb-ai 已按"可选 `messageId`"实现
  （传了就回显、不传才自己造一个并记 WARNING），等 `§4.3` 补这个字段。同类的还有 `temperature`。
- `aclDeptIds` 到底怎么算（现在只存不用于过滤，按 §4.2 原文用 `dept_id in [...]`）。
- ~~segments 的 `segmentId` 归属~~ → **已定案（2026-10-20）**：就是 Python 生成的
  确定性 `docId-版本-序号`，Java 侧不再有自己的切片 ID（`kb_doc_segment` 已删）。
- `#36` 的 `costMs` 落点（Java 的 `kb_doc` 没有对应列）。
- ~~`#36` 要不要回传 `segmentId` 列表（取决于① `kb_doc_segment` 由谁写）~~ → **不需要了**：
  ① 走的是"删表"那条路，Java 不再写切片元数据；要正文时按 ID 单独取（§4.7 `/ai/segment`）。

## 测试

```bash
# 单测（185 条，走真实 FastAPI TestClient + 本地桩 Java + 本地 OpenAI 兼容桩，不 mock 被测代码）
C:\Users\ASUS\.workbuddy\binaries\python\envs\default\Scripts\python.exe -m pytest -q
# 注意：pytest.ini 里已经有 -q，命令行再加一个 -q 就是 -qq，**汇总行会被吞掉**
# （表现是"只有一排点、不知道过了几条"）。要计数就别再传 -q。

# 变异验证（各 5 个）。脚本自己改一处、跑指定用例、还原并逐字节比对原文
C:\Users\ASUS\.workbuddy\binaries\python\envs\default\Scripts\python.exe tools/mutate_purge.py
C:\Users\ASUS\.workbuddy\binaries\python\envs\default\Scripts\python.exe tools/mutate_segment.py

# 真机验收（要 kb-ai 已起；D 组要真 Java 后端，缺了就 SKIP 不算失败）
python tools/verify/kb_ai_live.py
```

写测试时守住的两条：

- **断言要能变红**。每条关键断言都配了一个"把实现改坏一处"的变异，改坏后它必须红。
  写新断言时先问"改成什么它会红"——答不上来就说明它只是一句注释。
  `/ai/chat` 那一轮造了 **15 个变异**，⑮（`auto` 由谁挑）**5 个**，
  LLM 实现类那一轮 **8 个**，`/ai/purge` **5 个**，`/ai/segment` **5 个**；
  每个都有对应用例变红、还原后 **136/136** 全绿。
  其中"能力齐了之后 `auto` 自动改走 `hybrid`"那一条，靠的是**分支特有的错误码**
  （`vector_not_implemented`）而不是看日志 —— 响应体里看不出版本用了哪条通道，
  但两条路的失败长得完全不一样。
  `purge` 那 5 个是：去掉 `kb_id` 条件 / 空数组退化成整库 / 摘掉 token 闸门 /
  不做 `encode`（非 ASCII 头会 500）/ 不丢分词缓存。脚本在 `tools/mutate_purge.py`，
  **它自己还原整份快照** —— 跑的时候别同时改被测文件，会被静默冲掉（LESSONS 82）。
  `segment` 那 5 个是：`= ?` 改成前缀 `LIKE ? || '%'` / `if row is None` 恒假 /
  `headingPath` 填成 docTitle / `pageNo` 填成 1 / 分数填 0.0。
  **其中第一个第一次跑没变红**，原因是夹具顺序：SQLite 全表扫按 rowid（插入顺序）返回，
  先插短 ID 时前缀匹配碰巧命中正确那一行。改的是**用例**（先插长的），不是变异 ——
  这条记在这里，因为它说明"变红"这件事本身也要被验证。
- **别只断言结果，要断言机制**。例如 fail-closed 有 api 与存储两层，
  变异验证发现"只破坏一层时端到端断言照样绿"（SQLite 容忍 `IN ()`，自己就返回 0 行），
  所以两层各自有一条直接断言（`test_empty_kb_ids_does_not_even_touch_the_store`、
  `test_visible_rows_does_not_query_when_scope_is_empty`）。

**SSE 那块的变异，记两条最容易写错的**：

- **`ensure_ascii=False` 必须单独钉一条断言**：round-trip 的用例在 `ensure_ascii=True` 时**也是绿的**
  （`\u5e74\u5047` 照样能解回"年假"），所以"能解回来"**不能**证明"发出去的中文可读"。
- **`traceId` 必须每轮 `next()` 重新 bind**：`StreamingResponse` 拿的是**同步**生成器、由线程池逐块推进，
  `contextvars` 的绑定**不跨 `next()` 保留**，而在别的 Context 里 reset 会直接抛
  `ValueError: <Token ...> was created in a different Context`。所以绑定、推进、解绑三步在同一轮里
  （`api/chat.py` 的 `_sse_stream`），并有一条机制断言 `test_trace_id_is_bound_inside_the_stream`。
