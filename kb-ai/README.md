# kb-ai —— 文档解析、切片与检索（Python 侧）

Java 管**业务与权限**，这里管**AI 计算**。两边通过 HTTP 说话，没有共享数据库：
Java 出站调 `/ai/ingest`、`/ai/retrieve`；这里回调 Java 的 `/internal/ai/**`。

- 现在能真跑通的是：**解析 → 切片 → 落 SQLite → bm25 检索 → 回调 Java**。
- 向量检索是**插槽**：`embedding_provider=none` 时 `vector` / `hybrid` 明确返回 **503**，
  而不是悄悄用 BM25 顶替（理由见下）。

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
| `KB_AI_EMBEDDING_PROVIDER` | `none` | 目前只认 `none`；非 `none` 时必须同时给 model / base_url / api_key |
| `KB_AI_CHUNK_SIZE` / `KB_AI_CHUNK_OVERLAP` | 500 / 80 | 切片默认值，Java 侧每篇文档可以覆盖 |
| `KB_AI_MAX_DOCUMENT_CHARS` | 5000000 | 单文档正文上限，超了拒收（422） |
| `KB_AI_BM25_K1` / `KB_AI_BM25_B` | 1.5 / 0.75 | BM25 打分参数（原论文口径） |

## 目录

```
app/
  config.py         Settings（dataclass）+ 启动即校验；配置不对就起不来
  tracing.py        traceId：contextvars 存，白名单/长度与 Java 侧同一套规则
  errors.py         ApiError + 三个异常处理器；错误响应是 {error, message, traceId}
  schemas.py        两个接口的报文（字段名与 Java 的 DTO 逐字一致）
  embedding/        provider 插槽：base.py 抽象 + null_provider.py（唯一实现，负责报 503）
  store/            db.py（SQLite：chunk 表 + visible_rows）+ bm25.py（打分本体）
  ingest/           parse.py（pdf/docx/md/txt）→ chunk.py（切片）→ service.py（编排 + 回调）
  api/              ingest.py / retrieve.py 两个 router
  main.py           create_app()：日志、traceId 中间件、建表、挂路由、/health
tests/              52 条单测（见「测试」）
```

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

### `POST /ai/retrieve`（§4.2）

请求 `{question, deptIds[], kbIds[], topK, retrievalMode, enableRerank}`，响应 `{segments[], costMs}`。

| `retrievalMode` | 本轮行为 |
|-|-|
| `bm25` | 可用（纯关键词通道，不需要 embedding） |
| `vector` / `hybrid` | **503 + `embedding_not_configured`**（没接就是不接，不降级） |
| 不传 | 默认 `hybrid` —— **与 Java 保持一致**，代价是现在不传模式也会 503 |
| `auto` | 400（与 Java 的 `ChatProxyServiceImpl` 同一口径：`auto` 是问答接口的值，这里不收） |

`enableRerank=true` 只记一条 WARN、`rerankScore` 保持 `null`：精排是可选增强，
报错会让检索调试页一勾选就失败。

### `GET /health`

带 `embedding.provider / configured`、`store`（切片/文档/知识库数）、`bm25TokenCache`。
能力状态放在健康检查里，是为了让"现在到底能不能用 vector"一眼可查，而不是靠猜。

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

1. 装依赖：`onnxruntime` + `tokenizers`（bge-small-zh 的 ONNX 版约 95MB）。
   **不需要 torch**（CPU 轮子 200MB+，默认 pypi 还给 CUDA 版 2GB+）。
   本机实测：pip 可联网；HF 官网 502 但 `hf-mirror.com` 与 ModelScope 都通。
2. 实现 `app/embedding/base.py` 的 `EmbeddingProvider`，把 `configured` 返回 `True`。
   **两个 embed 方法要分开**：bge 系列要求查询侧加指令前缀，否则召回会悄悄变差。
3. 在 `build_provider()` 里挂上，并改 `KNOWN_EMBEDDING_PROVIDERS`。
4. 向量检索的候选集**同样必须是可见集合**：在 `api/retrieve.py` 标着"本轮不可达"的那个分支里
   填 `vector_rank` / `vector_scores`，不要把全量向量拿进来。
5. `hybrid` 的融合用 **RRF**（`1/(60+rank)`），不直接相加分数：BM25 分无上界、随语料漂移，
   余弦相似度在 0~1，相加等于让量纲大的通道说话。

## 已验收 / 已知缺口

**验收**（2026-10-16，`tools/verify/kb_ai_live.py`，起真 Java 后端跑）：真 md/docx/pdf 进 →
真切片落库 → 真 `#36` 回调（对真 Java 用不存在的 docId → 200 + `accepted:false` / `DOC_NOT_FOUND`，
一行都不写库；错误密钥 → 401）。

**缺口，都不藏着：**

| 缺口 | 后果 | 什么时候必须补 |
|-|-|-|
| 后台任务用 `BackgroundTasks`，跑在同一进程 | 进程重启/崩溃 → 在途任务丢失，**文档永远 PARSING 且无痕迹** | 上生产前换持久队列（Celery/RQ/自己的任务表） |
| 没有 OCR | 扫描件解析出 0 正文 → 422 而不是"就绪却搜不到" | 需要扫描件时 |
| 没有 embedding / 向量检索 | `vector` / `hybrid` 503 | 下一个迭代 |
| 没有精排 | `enableRerank=true` 时 `rerankScore` 恒为 `null` | 需要精排时 |
| SQLite 单文件、单进程写 | 多实例部署会互抢 | 上生产前换 PG/MySQL |
| `/ai/chat`（§3.6.5 的 SSE 问答）未实现 | Java 侧那条路径 404 | 下一块工作 |
| 切片没有删除接口 | 只能靠 `purge_document`（内部函数）或换库目录 | 补一个删除/重建的入口 |

**待定**（与 Java 侧一并定，见工作区 `docs/跨服务契约待定项.md`）：
`aclDeptIds` 到底怎么算（现在只存不用于过滤，按 §4.2 原文用 `dept_id in [...]`）、
segments 的 `segmentId` 归属（现在是 Python 生成的确定性 `docId-版本-序号`）、
`#36` 的 `costMs` 落点（Java 的 `kb_doc` 没有对应列）。

## 测试

```bash
# 单测（52 条，走真实 FastAPI TestClient + 本地桩 Java，不 mock 被测代码）
C:\Users\ASUS\.workbuddy\binaries\python\envs\default\Scripts\python.exe -m pytest -q

# 真机验收（要 kb-ai 已起；D 组要真 Java 后端，缺了就 SKIP 不算失败）
python tools/verify/kb_ai_live.py
```

写测试时守住的两条：

- **断言要能变红**。每条关键断言都配了一个"把实现改坏一处"的变异，改坏后它必须红。
  写新断言时先问"改成什么它会红"——答不上来就说明它只是一句注释。
- **别只断言结果，要断言机制**。例如 fail-closed 有 api 与存储两层，
  变异验证发现"只破坏一层时端到端断言照样绿"（SQLite 容忍 `IN ()`，自己就返回 0 行），
  所以两层各自有一条直接断言（`test_empty_kb_ids_does_not_even_touch_the_store`、
  `test_visible_rows_does_not_query_when_scope_is_empty`）。
