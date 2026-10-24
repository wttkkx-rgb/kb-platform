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
      <!-- 「会话历史」点开的下拉面板（不再常驻左栏，2026-10-24 用户定的交互） -->
      <el-popover
        v-model:visible="sessionPopVisible"
        placement="bottom-start"
        :width="330"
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
            还没有会话，点右上角「新会话」开始
          </div>
        </div>
        <div class="session-pop-foot">
          <el-button text size="small" type="primary" :disabled="sending" @click="newSession">
            <el-icon><Plus /></el-icon>
            新建会话
          </el-button>
        </div>
      </el-popover>

      <h2 class="title">{{ activeTitle || '智能问答' }}</h2>
      <span v-if="currentSessionId" class="muted mono session-badge">
        会话 {{ currentSessionId }}
      </span>
      <div class="spacer" />
      <el-input
        v-model="kbIds"
        placeholder="限定知识库 ID，逗号分隔，留空=全部可见"
        style="width: 260px"
      />
      <el-button type="primary" plain :disabled="sending" @click="newSession">新会话</el-button>
    </div>

      <div ref="outputRef" class="output">
        <div v-if="!messages.length" class="placeholder muted">
          这里会显示对话。没有召回到任何片段时，后端会直接回一句「未找到相关依据」。
        </div>

        <template v-for="(m, i) in messages" :key="i">
          <!-- QQ 风格：我的问题靠右、蓝底白字气泡；回答靠左、浅灰底气泡 -->
          <div v-if="m.kind === 'q'" class="row right">
            <div class="bubble bubble-q">{{ m.text }}</div>
          </div>

          <div v-else class="row left">
            <div class="bubble bubble-a">
              <div v-if="m.stages.length" class="stages">
                <el-tag v-for="(s, j) in m.stages" :key="j" size="small" type="info" effect="plain">
                  {{ s }}
                </el-tag>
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

              <div v-if="m.rejected" class="muted" style="margin-top: 8px">
                未找到相关依据（业务码 40003，属于正常判断，不是故障）
              </div>

              <div v-if="m.latencyMs != null || m.traceId" class="foot muted">
                <span v-if="m.latencyMs != null">耗时 {{ m.latencyMs }} ms</span>
                <span class="mono">traceId {{ m.traceId }}</span>
              </div>
            </div>
          </div>
        </template>
      </div>

      <div class="composer">
        <el-input
          v-model="question"
          type="textarea"
          :rows="3"
          resize="none"
          placeholder="问点什么…（Enter 发送，Shift+Enter 换行）"
          @keydown.enter.exact.prevent="send"
        />
        <div class="actions">
          <el-button v-if="sending" @click="stop">停止</el-button>
          <el-button type="primary" :loading="sending" :disabled="!question.trim()" @click="send">
            发送
          </el-button>
        </div>
      </div>
  </div>
</template>

<style scoped>
.chat {
  display: block;
}

/* ---- 「会话历史」弹出面板 ---- */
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
  color: #909399;
}

.session-pop-foot {
  margin-top: 6px;
  padding-top: 8px;
  border-top: 1px solid #ebeef5;
  text-align: center;
}

.session-list {
  /* 弹出面板里限高滚动：会话多了在面板内滚，不顶破屏 */
  max-height: 320px;
  overflow-y: auto;
  padding-right: 2px;
}

.session-list::-webkit-scrollbar {
  width: 6px;
}

.session-list::-webkit-scrollbar-thumb {
  background: #dcdfe6;
  border-radius: 3px;
}

.session-list::-webkit-scrollbar-thumb:hover {
  background: #c0c4cc;
}

.session-list::-webkit-scrollbar-track {
  background: transparent;
}

.session-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 8px;
  margin-bottom: 4px;
  border-radius: 6px;
  cursor: pointer;
  color: #303133;
}

.session-item:hover {
  background: #f5f7fa;
}

.session-item.active {
  background: #ecf5ff;
}

.session-item-body {
  flex: 1;
  min-width: 0;
}

.session-title {
  font-size: 13px;
  line-height: 1.5;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.session-meta {
  font-size: 11px;
  margin-top: 2px;
}

.session-del {
  flex: none;
  color: #c0c4cc;
  font-size: 14px;
}

.session-del:hover {
  color: #f56c6c;
}

.session-del.disabled {
  color: #e0e0e0;
  cursor: not-allowed;
}

.session-empty {
  padding: 24px 8px;
  font-size: 12px;
  text-align: center;
}

/* ---- 顶部工具栏 ---- */
.toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 10px;
}

.title {
  margin: 0;
  font-size: 18px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 320px;
}

.spacer {
  flex: 1;
}

.session-badge {
  font-size: 12px;
}

.output {
  min-height: 280px;
  max-height: 52vh;
  overflow: auto;
  padding: 16px;
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 4px;
}

.placeholder {
  padding-top: 90px;
  text-align: center;
}

/* ---- QQ 风格消息行：问题右蓝气泡、回答左灰气泡 ---- */
.row {
  display: flex;
  margin-top: 12px;
}

.row.right {
  justify-content: flex-end;
}

.row.left {
  justify-content: flex-start;
}

.bubble {
  max-width: 76%;
  border-radius: 10px;
  padding: 10px 14px;
  line-height: 1.7;
}

.bubble-q {
  background: #409eff;
  color: #fff;
  white-space: pre-wrap;
  word-break: break-word;
}

.bubble-a {
  background: #f7f8fa;
  border: 1px solid #e4e7ed;
  color: #303133;
}

.stages {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 10px;
}

.block {
  margin-top: 14px;
}

.block-title {
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 6px;
}

.segment {
  display: flex;
  gap: 8px;
  padding: 6px 0;
  border-bottom: 1px dashed #ebeef5;
  font-size: 13px;
  line-height: 1.7;
}

.score {
  flex: none;
  width: 52px;
  color: #409eff;
  font-family: Consolas, Monaco, monospace;
}

.answer {
  margin-top: 12px;
  line-height: 1.9;
  white-space: pre-wrap;
  word-break: break-word;
}

.citations {
  margin: 0;
  padding-left: 20px;
  font-size: 13px;
  line-height: 1.9;
}

.snippet {
  font-size: 12px;
}

.foot {
  display: flex;
  gap: 16px;
  margin-top: 12px;
  padding-top: 8px;
  border-top: 1px solid #ebeef5;
}

.mono {
  font-family: Consolas, Monaco, monospace;
}

.composer {
  margin-top: 12px;
}

.actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 10px;
}
</style>