"""跨语言契约的请求/响应模型（文档 §4.1、§4.2）。

【字段名一律用 camelCase，不守 Python 的 snake_case】
这不是风格问题：Java 侧的 `AiRetrieveReq` / `AiIngestReq` 就是这些名字，
pydantic 默认拿字段名当 JSON key，所以照抄是最省事也最不容易错的做法。
改一个字母**不会**报错，只会安静地少做一件事（比如少拿到 deptId，
切片元数据里就没有权限字段，检索时的部门过滤形同虚设，且不产生任何一条错误日志）。
所以：**这里的字段名与文档 §4 逐字一致，不要"顺手美化"成 snake_case。**

【`extra="ignore"` 是刻意的】
Java 以后往请求体里加字段时，kb-ai 应当照常工作（而不是 400）。反过来，
kb-ai 的响应里**只放契约字段** —— 响应多字段是危险方向：
Java 的 Jackson 默认忽略未知属性，但那是 Boot 的默认配置给的，
依赖一个"配置碰巧是这样"的行为不如压根不加字段。
"""

from __future__ import annotations

from pydantic import BaseModel, ConfigDict, Field

_CAMEL = ConfigDict(extra="ignore")


# ============================ §4.1 POST /ai/ingest ============================

class IngestReq(BaseModel):
    """§4.1 的请求体。文档字段表里标「是」的，这里一律必填 —— 见 `deptId` 的注释。"""

    model_config = _CAMEL

    docId: str = Field(..., description="文档 ID（kb_doc.id 的字符串形式）")
    kbId: str = Field(..., description="知识库 ID")
    fileUrl: str = Field(..., description="文件地址。文档要求是预签名地址、带短期有效期")

    fileType: str = Field(..., description="pdf / docx / md / txt")
    docTitle: str = Field(..., description="标题")

    # 【这个字段空了必须拒收，不能"没事，少个权限字段而已"】
    # §4.1 用加粗标了它是「权限过滤字段」，§4.2 的部门过滤依赖它下推到检索层。
    # 少了它的后果不是报错，而是**检索层再也过滤不了部门** —— 那时唯一的选择是
    # 全量召回再回 Java 过滤，而 §4.2 明确禁止这条路（取出来的那一瞬间就已经泄漏了）。
    # 所以这里把"安静的失败"变成"响亮的 400"。
    deptId: str = Field(..., description="权限过滤字段，必须写入每个切片的元数据")

    aclDeptIds: list[str] = Field(default_factory=list, description="可见部门列表")
    chunkSize: int | None = None
    chunkOverlap: int | None = None
    indexVersion: int = Field(..., ge=1, description="索引版本，重建索引时递增")
    callbackUrl: str = Field(..., description="处理完成后回调 Java 的地址")
    traceId: str | None = None


class IngestResp(BaseModel):
    """§4.1 的响应体。**异步受理**：accepted 只代表收下了，进度靠回调。"""

    model_config = _CAMEL

    accepted: bool
    taskId: str


# =========================== §4.2 POST /ai/retrieve ===========================

class RetrieveReq(BaseModel):
    """§4.2 的请求体。只检索不生成。"""

    model_config = _CAMEL

    question: str = Field(..., min_length=1)

    # 必填且不能为空 —— 与 Java 侧 `AiRetrieveReq` 的注释同一条理由。
    # Java 已经在空集合时短路、根本不调这里（fail-closed）；kb-ai 这一层再挡一次，
    # 是因为"Java 是唯一防线"这件事本身就是风险（§4.2 的硬性要求要两侧都成立）。
    deptIds: list[str] = Field(..., min_length=1)
    kbIds: list[str] = Field(default_factory=list)

    # Java 侧调试接口默认 10、问答默认 5。这里给的是**兜底上限**，比 Java 宽 ——
    # 两侧各写一套严格阈值，最后必然出现"Java 放行、python 拒绝"这种只在特定参数下复现的错。
    topK: int | None = Field(default=None, ge=1, le=100)

    retrievalMode: str | None = None
    enableRerank: bool | None = None


class Segment(BaseModel):
    """一个召回片段。字段与 Java 的 `AiSegment` 逐字一致。"""

    model_config = _CAMEL

    segmentId: str
    docId: str
    docTitle: str | None = None
    headingPath: str | None = None
    pageNo: int | None = None
    content: str = ""
    score: float | None = None
    vectorScore: float | None = None
    bm25Score: float | None = None
    rerankScore: float | None = None


class RetrieveResp(BaseModel):
    """§4.2 的响应体。

    `segments` 没召回到就是空列表，**不是 null、也不是错误**（Java 侧 `AiRetrieveResp`
    的注释写着同一条）。
    """

    model_config = _CAMEL

    segments: list[Segment] = Field(default_factory=list)
    costMs: int = 0


# ============================ §4.3 POST /ai/chat ============================

class ChatHistoryItem(BaseModel):
    """§4.3 的 `history` 元素。历史轮次由 **Java 从库里的消息记录**组装后传下来 ——
    kb-ai 不读会话表（它连不上 Java 的库，也不该连），所以"上一轮说了什么"
    必须由调用方带过来。少了它，多轮追问（"那它呢？"）会退化成单轮。"""

    model_config = _CAMEL

    role: str = Field(..., description="user / assistant")
    content: str = ""


class ChatReq(BaseModel):
    """§4.3 的请求体。

    【两处对 §4.3 字段表的**补充**，都写在 docstring 里而不是偷偷加】
    文档 §4.3 列的字段是：`question`、`sessionId`、`history`、`deptIds`、`kbIds`、
    `topK`、`retrievalMode`、`enableRerank`、`stream`。下面两个不在那张表里：

      - `messageId`：§3.6.5 的 `start` 事件必须带 `messageId`，但 §4.3 没有让它下来的
        通道 —— 也就是说**按现在的字段表，Python 只能自己造一个**。
        Java 的消息主键是雪花 ID（`Long`），Python 造不出同一空间的号。
        所以这里收下可选的 `messageId`：**Java 传了就原样回显**（推荐，见待定项 ⑭）；
        不传才由 kb-ai 生成一个十进制数（形状上能进 `Long` 列），并记一条 WARNING。
      - `temperature`：§3.6.5 给了前端这个参数，§4.3 却没往下传 ——
        照现在的契约，Java 收到的 `temperature` 传不到 kb-ai，也就是**对用户撒了谎**
        （界面上调了温度，实际不生效）。收下它，让这条路有地方可走。
    """

    model_config = _CAMEL

    question: str = Field(..., min_length=1, max_length=8000)
    # 必填且不能为空 —— 与 retrieve 同一条理由（权限过滤依赖它）。
    deptIds: list[str] = Field(..., min_length=1)
    kbIds: list[str] = Field(default_factory=list)

    sessionId: str | None = None
    messageId: str | None = None
    history: list[ChatHistoryItem] = Field(default_factory=list)

    # Java 侧问答默认 5、范围 1~20（§3.6.5）；这里给**兜底上限** 100，比 Java 宽 ——
    # 两侧各写一套严格阈值，最后必然出现"Java 放行、kb-ai 拒绝"这种只在特定参数下复现的错。
    topK: int | None = Field(default=None, ge=1, le=100)

    retrievalMode: str | None = None
    enableRerank: bool | None = None
    temperature: float | None = None

    # §4.3 列了 `stream=true`。本轮**只支持流式**（SSE 就是这个接口的形态），
    # 收下它只为"传了不报错"；传 false 不改变行为，也不额外实现一条非流式路径 ——
    # 非流式的答案生成在这个项目里没有任何调用方。
    stream: bool | None = None


# ============================ §4.6 POST /ai/purge ============================

class PurgeReq(BaseModel):
    """§4.6 的请求体。

    【`docIds` 省略与给空数组是两件事】
      - 省略 / null → 清整个库（对应 Java 的「删知识库」）；
      - `[]` → 一行都不删（fail-safe：Java 侧传错一个空数组，
        绝不能变成"把库里还活着的文档也清了"）。
    这个区分只在**服务端**有意义，所以理由写在 `store/db.py#purge_kb` 的 docstring 里，
    这里只保证字段能表达出这个区别 —— 所以是 `list[str] | None`，**不是** `default_factory=list`。
    """

    model_config = _CAMEL

    kbId: str = Field(..., min_length=1, description="知识库 ID。必填，双条件收窄用，见 store/db.py")
    docIds: list[str] | None = Field(
        default=None,
        description="要删的文档 ID；省略/null = 清整库，空数组 = 什么都不删",
    )


class PurgeResp(BaseModel):
    """§4.6 的响应体。

    两个计数都**只增语义、不带 ID**：Java 拿它记日志就够了，
    回一堆 segmentId 没有用处（清整库时可能有几千个），而响应体越大越容易两边理解不一致。

    `matchedDocs` 是"实际删到切片的文档数"，不是"请求里 docIds 的个数" ——
    后者对不上时才需要人去看（比如 Java 删了 3 篇、这里只匹配到 2 篇，
    说明有一篇从没成功 ingest 过，那正是排查的入口）。
    """

    model_config = _CAMEL

    deletedChunks: int = 0
    matchedDocs: int = 0
