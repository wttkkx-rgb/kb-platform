<script setup>
import { nextTick, onMounted, ref } from 'vue'
import { ArrowDown, ChatDotRound, Delete, Plus } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { chatStream } from '@/api/sse'
import { chatApi } from '@/api'

/**
 * 智能问答。走 `POST /api/ai/chat` 的 SSE 流（文档 3.6.5）。
 *
 * 布局是 QQ 式左栏会话列表 + 右边聊天气泡：
 *  - 左栏：最近的会话（§3.6.2），点一个就把它的历史消息回显到右侧（§3.6.3）；
 *    每个会话可删除（§3.6.4）；顶部 + 号开新会话。
 *  - 右侧：气泡列表（我的问题右蓝、回答左灰）+ 输入区。
 *
 * 多轮对话：首问不传 sessionId（后端按 §3.6.5 新建），`start` 事件带回会话号后保存；
 * 后续每问带上，后端把历史装进生成上下文，追问（"那满三年呢"）才有意义。
 * 「历史消息回显」与它是同一套数据：刷新页面后点左栏会话，历史从库 http 拉回来。
 *
 * 两个"看起来成功、其实什么也没有"的分支要显式处理掉：
 * ① 没配模型 → 有召回的那一轮是**流内 `error(40002)`**（已输出的正文要保留）；
 * ② 没配 Key 且密文解不开 → 是 **HTTP 200 + JSON 的 40006**，不是流。
 *    后者由 `sse.js` 按 Content-Type 挡下来，这里把它翻成"去设置里填 Key"。
 */

const question = ref('')
const kbIds = ref('')
const sending = ref(false)

//: 当前对话的会话号。null = 还没开始（下一问由后端新建会话）。
const currentSessionId = ref(null)
//: 左栏会话列表（最新在前，后端已按 lastMessageAt/createdAt 排序）。
const sessions = ref([])
//: 界面标题栏显示的会话名（列表里点选 / 新建后更新）。
const activeTitle = ref('')
//: 「会话历史」弹出面板的开关（点一下弹出来，点选/新建后收起 —— 2026-10-24 用户定的交互）
const sessionPopVisible = ref(false)

//: 右侧消息列表 —— 每一条必是下面两种之一：
//   { kind: 'q', text }                                       用户问题
//   { kind: 'a', content, stages, retrieval, citations,
//     error, rejected, latencyMs, traceId }                   助手回复（流式填充）
const messages = ref([])

let controller = null

function titleOf(session) {
  return session.title || '未命名会话'
}

function fmtTime(iso) {
  if (!iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  const hhmm = `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
  const now = new Date()
  const sameDay = d.toDateString() === now.toDateString()
  return sameDay ? hhmm : `${d.getMonth() + 1}/${d.getDate()} ${hhmm}`
}

async function refreshSessions() {
  try {
    const data = await chatApi.sessions({ pageNum: 1, pageSize: 100 })
    sessions.value = data?.list || []
  } catch (e) {
    // http.js 已经弹过提示；这里只保证界面不炸
  }
}

/** 历史消息（§3.6.3 的 MessageVO）→ 右侧气泡结构 */
function toMessage(m) {
  if (m.role === 'user') {
    return { kind: 'q', text: m.content || '' }
  }
  return {
    kind: 'a',
    content: m.content || '',
    stages: [],
    retrieval: [],
    citations: m.citations || [],
    error: '',
    rejected: Boolean(m.rejected),
    latencyMs: m.latencyMs ?? null,
    traceId: '',
  }
}

async function openSession(session) {
  if (sending.value) return
  currentSessionId.value = session.sessionId
  activeTitle.value = titleOf(session)
  sessionPopVisible.value = false
  messages.value = []
  try {
    const list = (await chatApi.messages(session.sessionId)) || []
    messages.value = list.map(toMessage)
  } catch (e) {
    // http.js 已弹；保留"会话已选"状态，方便重试
  }
  scrollToEnd()
}

async function send() {
  const q = question.value.trim()
  if (!q || sending.value) return

  // 点发送立即清空输入框（用户明确要的行为）。问题文本已拿进 q，后面全部用 q。
  question.value = ''
  sending.value = true
  controller = new AbortController()

  const reply = {
    kind: 'a',
    content: '',
    stages: [],
    retrieval: [],
    citations: [],
    error: '',
    rejected: false,
    latencyMs: null,
    traceId: '',
  }
  messages.value.push({ kind: 'q', text: q }, reply)
  scrollToEnd()

  const payload = {
    question: q,
    // null = 本轮新建会话；有值 = 追问（后端会把历史装进生成上下文）
    sessionId: currentSessionId.value,
    // 留空 = 让后端按用户可见范围检索；填了就是指定知识库
    kbIds: kbIds.value
      ? kbIds.value.split(',').map((s) => s.trim()).filter(Boolean)
      : undefined,
    topK: 5,
    // `auto` = 让服务端挑（待定项 ⑮ 的方案 B：有 embedding 走 hybrid、没有走 bm25）。
    // **不要写死 hybrid**：本机没接 embedding 时它会 503（`embedding_not_configured`），
    // 表现是"每次提问都失败"，而这个失败跟问题本身无关。
    retrievalMode: 'auto',
    enableRerank: true,
  }

  try {
    reply.traceId = await chatStream(payload, {
      signal: controller.signal,
      onStart: (d) => {
        // 首问时 start 事件带回新建的会话号，追问时带回的仍是同一个号 —— 一律认下。
        if (d?.sessionId) {
          const firstInSession = !currentSessionId.value
          currentSessionId.value = d.sessionId
          // 新会话第一次发送：会话还没进左栏列表，先用问题文字顶着标题
          if (firstInSession && !activeTitle.value) activeTitle.value = q.slice(0, 20)
        }
        if (d?.traceId) reply.traceId = d.traceId
      },
      onStage: (d) => reply.stages.push(d?.text || d?.stage || ''),
      onRetrieval: (d) => (reply.retrieval = d?.segments || []),
      onDelta: (d) => {
        reply.content += d?.text || ''
        scrollToEnd()
      },
      onCitation: (d) => (reply.citations = d?.citations || []),
      onDone: (d) => {
        reply.latencyMs = d?.latencyMs ?? null
        reply.rejected = Boolean(d?.rejected)
      },
      onError: (d) => {
        // 错误结束：**已输出的内容要保留**，用户可能已经读到一半了
        reply.error = d?.message || '问答中断'
      },
    })
  } catch (e) {
    if (e?.name === 'AbortError') {
      reply.error = '已手动停止'
    } else if (e?.code === 40006) {
      // 没配 Key、或配了但那串密文解不开（服务端主密钥换过）。两种情况的动作一样：
      // 去设置里重填一遍。它是一条 **HTTP 200 + JSON**，不是流 —— 由 sse.js 按
      // Content-Type 拦下来；拦不住的话界面会是静默空白，没有任何提示
      reply.error = `${e?.displayMessage || '尚未配置 API Key'}（可在「我的 AI 设置」里填写）`
    } else if (e?.status === 401) {
      reply.error = '登录已过期，请重新登录后再问'
    } else if (e?.status === 404 && e?.code === 10004) {
      reply.error = '会话不存在（可能已在别的标签页被删掉了）'
    } else {
      reply.error = e?.displayMessage || e?.message || '问答失败'
    }
  } finally {
    sending.value = false
    controller = null
    // 无论成败都刷新左栏：新会话要冒到顶部、条数与时间也要跟着走
    await refreshSessions()
    const s = sessions.value.find((x) => x.sessionId === currentSessionId.value)
    if (s) activeTitle.value = titleOf(s)
  }
}

function stop() {
  controller?.abort()
}

function newSession() {
  // 正在生成的这一轮先掐掉，再清零 —— 后端侧旧会话还在（历史在那儿，不影响）
  controller?.abort()
  currentSessionId.value = null
  activeTitle.value = ''
  sessionPopVisible.value = false
  messages.value = []
  question.value = ''
}

async function removeSession(session) {
  try {
    await ElMessageBox.confirm(
      `删除会话「${titleOf(session)}」及其全部消息？`,
      '删除会话',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return // 用户取消
  }
  try {
    await chatApi.removeSession(session.sessionId)
    ElMessage.success('会话已删除')
    if (currentSessionId.value === session.sessionId) {
      currentSessionId.value = null
      activeTitle.value = ''
      messages.value = []
    }
    await refreshSessions()
  } catch (e) {
    // http.js 已弹
  }
}

onMounted(async () => {
  await refreshSessions()
  // 打开页面默认回显最新一条会话 —— "历史回显"要一眼可见，而不是先空着
  if (sessions.value.length) openSession(sessions.value[0])
})

const outputRef = ref()
function scrollToEnd() {
  nextTick(() => {
    const el = outputRef.value
    if (el) el.scrollTop = el.scrollHeight
  })
}
</script>

<template>
  <div class="chat">
    <div class="toolbar">
      <div class="chat-heading">
        <h2 class="title">{{ activeTitle || '智能问答' }}</h2>
        <p class="chat-sub">向你有权限的知识库提问，回答会标注引用来源。</p>
      </div>

      <div class="spacer" />

      <el-input
        v-model="kbIds"
        class="scope-input"
        placeholder="全部可见知识库"
        title="可选：限定知识库 ID，多个用逗号分隔；留空检索全部可见库"
      />

      <!-- 「会话历史」点开的下拉面板（不再常驻左栏，2026-10-24 用户定的交互） -->
      <el-popover
        v-model:visible="sessionPopVisible"
        placement="bottom-end"
        :width="340"
        trigger="click"
        :teleported="false"
      >
        <template #reference>
          <el-button plain class="btn-sessions" title="会话历史">
            <el-icon><ChatDotRound /></el-icon>
            <span class="btn-sessions-text">会话历史</span>
            <el-icon class="arrow"><ArrowDown /></el-icon>
          </el-button>
        </template>

        <div class="session-pop-head">
          <strong>最近的会话</strong>
          <span>{{ sessions.length }} 个</span>
        </div>
        <div class="session-list">
          <div
            v-for="s in sessions"
            :key="s.sessionId"
            class="session-item"
            :class="{ active: s.sessionId === currentSessionId }"
            :title="titleOf(s)"
            @click="openSession(s)"
          >
            <div class="session-item-body">
              <div class="session-title">{{ titleOf(s) }}</div>
              <div class="session-meta muted">
                {{ s.messageCount }} 条 · {{ fmtTime(s.lastMessageAt || s.createdAt) }}
              </div>
            </div>
            <el-icon
              class="session-del"
              :class="{ disabled: sending }"
              title="删除会话"
              @click.stop="sending || removeSession(s)"
            >
              <Delete />
            </el-icon>
          </div>
          <div v-if="!sessions.length" class="session-empty muted">
            还没有会话，点「新会话」开始
          </div>
        </div>
        <div class="session-pop-foot">
          <el-button text size="small" type="primary" :disabled="sending" @click="newSession">
            <el-icon><Plus /></el-icon>
            新建会话
          </el-button>
        </div>
      </el-popover>

      <el-button type="primary" :disabled="sending" @click="newSession">新会话</el-button>
    </div>

      <div ref="outputRef" class="output">
        <div v-if="!messages.length" class="placeholder">
          <span class="placeholder-mark" aria-hidden="true">问</span>
          <h3>从一个具体问题开始</h3>
          <p>
            可以直接问制度、流程或项目资料。回答会附上引用的文档与段落，
            方便你回到原文核对。
          </p>
          <div class="suggestions">
            <button type="button" @click="question = '公司的年假怎么休？'">
              公司的年假怎么休？
            </button>
            <button type="button" @click="question = '报销流程怎么走？'">
              报销流程怎么走？
            </button>
            <button type="button" @click="question = '新人入职需要准备哪些材料？'">
              新人入职需要准备哪些材料？
            </button>
          </div>
        </div>

        <template v-for="(m, i) in messages" :key="i">
          <div v-if="m.kind === 'q'" class="row right">
            <div class="message-wrap message-wrap-q">
              <span class="message-label">你的问题</span>
              <div class="bubble bubble-q">{{ m.text }}</div>
            </div>
          </div>

          <div v-else class="row left">
            <div class="message-wrap message-wrap-a">
              <span class="message-label">回答</span>
              <div class="bubble bubble-a">
                <div v-if="m.stages.length" class="stages">
                  <span v-for="(s, j) in m.stages" :key="j">{{ s }}</span>
                </div>

                <div v-if="m.retrieval.length" class="block">
                  <div class="block-title">召回片段（{{ m.retrieval.length }}）</div>
                  <!-- `retrieval` 事件**刻意不带切片正文**（kb-ai 侧写死的：正文只经 citation 的
                       snippet 出去一次，见 app/chat/pipeline.py 的 _retrieval_item）。
                       所以这里显示的是"召回了哪几段"，不是内容本身 -->
                  <div v-for="(seg, j) in m.retrieval" :key="j" class="segment">
                    <span class="score">{{ seg.score != null ? Number(seg.score).toFixed(3) : '-' }}</span>
                    <span>
                      {{ seg.docTitle || seg.docId }}
                      <span v-if="seg.headingPath" class="muted">· {{ seg.headingPath }}</span>
                      <span v-if="seg.pageNo" class="muted">· 第 {{ seg.pageNo }} 页</span>
                    </span>
                  </div>
                </div>

                <div v-if="m.content" class="answer">{{ m.content }}</div>

                <div v-if="m.citations.length" class="block">
                  <div class="block-title">引用来源</div>
                  <ol class="citations">
                    <!-- 字段名按 §3.6.5 的 citation 契约：index / docId / docTitle / headingPath /
                         pageNo / segmentId / snippet。原先这里读的是 docName / documentName，
                         那两个键**契约里不存在**，于是永远显示兜底的「文档」 -->
                    <li v-for="(c, j) in m.citations" :key="c.index ?? j">
                      {{ c.docTitle || c.docId || '文档' }}
                      <span v-if="c.headingPath" class="muted">· {{ c.headingPath }}</span>
                      <span v-if="c.pageNo" class="muted">· 第 {{ c.pageNo }} 页</span>
                      <div v-if="c.snippet" class="muted snippet">{{ c.snippet }}</div>
                    </li>
                  </ol>
                </div>

                <el-alert
                  v-if="m.error"
                  type="error"
                  show-icon
                  :closable="false"
                  :title="m.error"
                  style="margin-top: 12px"
                />

                <div v-if="m.rejected" class="rejected">
                  没有找到足够相关的依据。可以换一种说法，或缩小到具体知识库再试。
                </div>

                <div v-if="m.latencyMs != null" class="foot muted">
                  <span>耗时 {{ m.latencyMs }} ms</span>
                </div>
              </div>
            </div>
          </div>
        </template>
      </div>

      <div class="composer">
        <el-input
          v-model="question"
          class="composer-input"
          type="textarea"
          :rows="3"
          resize="none"
          placeholder="问点什么… 例如：出差住宿标准是多少？"
          @keydown.enter.exact.prevent="send"
        />
        <div class="composer-foot">
          <span class="hint">Enter 发送 · Shift+Enter 换行</span>
          <div class="actions">
            <el-button v-if="sending" @click="stop">停止</el-button>
            <el-button type="primary" :loading="sending" :disabled="!question.trim()" @click="send">
              发送
            </el-button>
          </div>
        </div>
      </div>
  </div>
</template>

<style scoped>
.chat {
  display: flex;
  flex-direction: column;
  /* 顶栏 56 + 内容区上下 padding 92：正好填满可视区，输入框不落到折叠线下面 */
  height: calc(100vh - 148px);
  min-height: 520px;
}

/* ---- 顶部：标题与工具 ---- */
.toolbar {
  display: flex;
  align-items: flex-end;
  gap: 10px;
  margin-bottom: 20px;
  flex-wrap: wrap;
}

.chat-heading {
  min-width: 220px;
}

.title {
  max-width: 520px;
  margin: 0;
  overflow: hidden;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 30px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -0.01em;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.chat-sub {
  margin: 4px 0 0;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.6;
}

.spacer {
  flex: 1;
}

.scope-input {
  width: 180px;
}

.scope-input :deep(.el-input__wrapper) {
  background: transparent;
}

.btn-sessions {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.btn-sessions-text {
  max-width: 160px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.btn-sessions .arrow {
  font-size: 12px;
  color: var(--ink-3);
}

/* ---- 会话历史弹出面板 ---- */
.session-pop-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  padding: 0 4px 8px;
  border-bottom: 1px solid var(--line);
}

.session-pop-head strong {
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 15px;
  font-weight: 600;
}

.session-pop-head span {
  color: var(--ink-3);
  font-size: 11px;
}

.session-list {
  max-height: 320px;
  overflow-y: auto;
  padding: 4px 0;
}

.session-item {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 2px;
  padding: 8px 8px;
  border-radius: var(--radius);
  color: var(--ink);
  cursor: pointer;
}

.session-item:hover {
  background: var(--paper-soft);
}

.session-item.active {
  background: var(--pine-soft);
}

.session-item-body {
  flex: 1;
  min-width: 0;
}

.session-title {
  overflow: hidden;
  font-size: 12px;
  line-height: 1.5;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.session-meta {
  margin-top: 2px;
  font-size: 11px;
}

.session-del {
  flex: none;
  color: var(--line-strong);
  font-size: 13px;
}

.session-del:hover {
  color: var(--danger);
}

.session-del.disabled {
  color: var(--line);
  cursor: not-allowed;
}

.session-empty {
  padding: 28px 8px;
  font-size: 12px;
  text-align: center;
}

.session-pop-foot {
  margin-top: 2px;
  padding-top: 8px;
  border-top: 1px solid var(--line-soft);
  text-align: center;
}

/* ---- 对话纸面 ---- */
.output {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 10px 34px 26px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  scroll-behavior: smooth;
}

.placeholder {
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 74px 18px 58px;
  text-align: center;
}

.placeholder-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 38px;
  height: 38px;
  border-radius: var(--radius);
  background: var(--cinnabar);
  color: #f8f2e6;
  font-family: var(--font-display);
  font-size: 20px;
  line-height: 1;
}

.placeholder h3 {
  margin: 16px 0 0;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 22px;
  font-weight: 600;
}

.placeholder p {
  max-width: 46ch;
  margin: 7px 0 0;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.9;
}

.suggestions {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 0;
  margin-top: 20px;
}

.suggestions button {
  padding: 8px 2px;
  border: 0;
  border-bottom: 1px solid var(--line-soft);
  background: transparent;
  color: var(--ink-2);
  font-family: var(--font-ui);
  font-size: 12px;
  line-height: 1.6;
  cursor: pointer;
}

.suggestions button:hover {
  color: var(--pine);
  border-color: var(--pine);
}

/* ---- 一问一答 ---- */
.row {
  display: flex;
  padding: 18px 0;
  border-bottom: 1px solid var(--line-soft);
}

.row:last-child {
  border-bottom: 0;
}

.row.right {
  justify-content: flex-end;
}

.row.left {
  justify-content: flex-start;
}

.message-wrap {
  min-width: 0;
}

.message-wrap-q {
  max-width: 76%;
}

.message-wrap-a {
  width: 100%;
}

.message-label {
  display: block;
  margin-bottom: 6px;
  color: var(--ink-3);
  font-size: 11px;
  font-weight: 500;
  letter-spacing: 0.14em;
  line-height: 1.6;
}

.message-wrap-q .message-label {
  text-align: right;
}

.bubble {
  font-size: 14px;
}

.bubble-q {
  padding: 11px 14px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--paper-soft);
  color: var(--ink);
  line-height: 1.8;
  white-space: pre-wrap;
  word-break: break-word;
}

.bubble-a {
  max-width: 76ch;
  color: var(--ink);
  line-height: 1.95;
}

/* 过程状态不抢正文：一行细字，用间隔号分开 */
.stages {
  display: flex;
  flex-wrap: wrap;
  margin-bottom: 10px;
  color: var(--ink-3);
  font-family: var(--font-mono);
  font-size: 11px;
  letter-spacing: 0.02em;
}

.stages span + span::before {
  content: '·';
  margin: 0 7px;
  color: var(--line-strong);
}

.block {
  margin-top: 16px;
  padding-top: 12px;
  border-top: 1px solid var(--line-soft);
}

.block-title {
  margin-bottom: 6px;
  color: var(--ink-3);
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.12em;
}

.segment {
  display: flex;
  gap: 10px;
  padding: 6px 0;
  border-bottom: 1px dotted var(--line-soft);
  color: var(--ink-2);
  font-size: 12px;
  line-height: 1.7;
}

.segment:last-child {
  border-bottom: 0;
}

.score {
  flex: none;
  width: 46px;
  color: var(--pine);
  font-family: var(--font-mono);
  font-size: 11px;
  line-height: 1.9;
}

.answer {
  margin-top: 2px;
  color: var(--ink);
  font-size: 14px;
  line-height: 1.95;
  white-space: pre-wrap;
  word-break: break-word;
}

.citations {
  margin: 0;
  padding-left: 20px;
  color: var(--ink-2);
  font-size: 12px;
  line-height: 1.9;
}

.citations li {
  padding: 3px 0;
}

.citations li::marker {
  color: var(--pine);
  font-family: var(--font-mono);
  font-size: 11px;
}

.snippet {
  margin-top: 2px;
  padding-left: 10px;
  border-left: 1px solid var(--line);
  color: var(--ink-3);
  font-size: 11px;
  line-height: 1.8;
}

.rejected {
  margin-top: 12px;
  padding: 10px 12px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--paper-soft);
  color: var(--ink-2);
  font-size: 12px;
  line-height: 1.8;
}

.foot {
  display: flex;
  gap: 16px;
  margin-top: 14px;
  padding-top: 8px;
  border-top: 1px solid var(--line-soft);
  font-size: 11px;
}

.mono {
  font-family: var(--font-mono);
}

/* ---- 输入区：一张待写的纸 ---- */
.composer {
  margin-top: 14px;
  padding: 10px 14px 10px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  transition: border-color 0.16s ease;
}

.composer:focus-within {
  border-color: var(--pine);
}

.composer :deep(.el-textarea__inner) {
  padding: 2px 2px 8px;
  border: 0;
  background: transparent;
  box-shadow: none;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 15px;
  line-height: 1.8;
}

.composer :deep(.el-textarea__inner:focus) {
  box-shadow: none;
}

.composer-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding-top: 8px;
  border-top: 1px solid var(--line-soft);
}

.hint {
  color: var(--ink-3);
  font-size: 12px;
  letter-spacing: 0.02em;
}

.actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

/* ---- 响应式 ---- */
@media (max-height: 800px) {
  .placeholder {
    padding: 36px 18px 30px;
  }
}

@media (max-width: 900px) {
  .chat-heading {
    width: 100%;
    flex: 1 0 100%;
  }

  .toolbar .spacer {
    display: none;
  }

  .scope-input {
    flex: 1;
    width: auto;
    min-width: 160px;
  }

  .output {
    padding: 8px 22px 22px;
  }
}

@media (max-width: 640px) {
  .chat {
    height: auto;
    min-height: 0;
  }

  .title {
    max-width: 100%;
    font-size: 26px;
  }

  .scope-input {
    flex: 1 0 100%;
    width: 100%;
  }

  .btn-sessions-text {
    display: none;
  }

  .output {
    flex: none;
    min-height: 320px;
    max-height: none;
    padding: 6px 16px 18px;
  }

  .placeholder {
    padding: 48px 4px 40px;
  }

  .message-wrap-q {
    max-width: 88%;
  }

  .bubble-a {
    max-width: 100%;
  }

  .composer {
    padding: 8px 12px;
  }

  .composer-foot {
    flex-wrap: wrap;
    gap: 8px;
  }

  .hint {
    display: none;
  }

  .actions {
    width: 100%;
  }

  .actions .el-button {
    flex: 1;
  }
}
</style>