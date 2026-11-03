<script setup>
import { nextTick, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { ArrowDown, ChatDotRound, Delete, Document, Plus } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { chatStream } from '@/api/sse'
import { chatApi, kbApi } from '@/api'
import { useUserStore } from '@/stores/user'
import DocPreviewDialog from '@/components/DocPreviewDialog.vue'
import AnswerMarkdown from '@/components/chat/AnswerMarkdown.vue'

const user = useUserStore()
const modelConfigMessage = () => user.isAdmin
  ? '聊天模型尚未就绪，请前往「平台模型设置」检查配置。'
  : '聊天模型尚未就绪，请联系管理员检查平台模型配置。'

const question = ref('')
const selectedKbIds = ref([])
const knowledgeBases = ref([])
const scopeLoading = ref(false)
const scopeError = ref('')
const sending = ref(false)
const composing = ref(false)
const currentSessionId = ref(null)
const sessions = ref([])
const sessionsLoading = ref(false)
const sessionsError = ref('')
const activeTitle = ref('')
const sessionPopVisible = ref(false)
const historyLoading = ref(false)
const historyError = ref('')
const messages = ref([])
const previewVisible = ref(false)
const previewDoc = ref(null)
const outputRef = ref()
const following = ref(true)
const nearBottom = ref(true)

let disposed = false
let viewVersion = 0
let scopeRequest = 0
let sessionsRequest = 0
let activeStream = null

function titleOf(session) {
  return session.title || '未命名会话'
}

function fmtTime(iso) {
  if (!iso) return ''
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return ''
  const time = `${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}`
  return date.toDateString() === new Date().toDateString()
    ? time : `${date.getMonth() + 1}/${date.getDate()} ${time}`
}

async function loadKnowledgeBases() {
  const request = ++scopeRequest
  scopeLoading.value = true
  scopeError.value = ''
  try {
    const rows = []
    const seen = new Set()
    const pageSize = 100
    let loaded = 0
    // 此接口已经按当前账号权限过滤；不能用全局库列表或客户端权限推断代替。
    for (let pageNum = 1; ; pageNum++) {
      const data = await kbApi.page({ pageNum, pageSize })
      if (disposed || request !== scopeRequest) return
      const list = data?.list || []
      for (const item of list) {
        if (item.id == null) continue
        const id = String(item.id)
        if (!seen.has(id)) {
          rows.push({ id, name: item.name || '未命名知识库' })
          seen.add(id)
        }
      }
      loaded += list.length
      if (!list.length || (data?.total != null
        ? loaded >= Number(data.total) : list.length < pageSize)) break
    }
    knowledgeBases.value = rows
    selectedKbIds.value = selectedKbIds.value.filter(id => seen.has(id))
  } catch (error) {
    if (!disposed && request === scopeRequest) {
      scopeError.value = error?.displayMessage || '知识库列表加载失败'
    }
  } finally {
    if (!disposed && request === scopeRequest) scopeLoading.value = false
  }
}

async function refreshSessions() {
  const request = ++sessionsRequest
  sessionsLoading.value = true
  sessionsError.value = ''
  try {
    const data = await chatApi.sessions({ pageNum: 1, pageSize: 100 })
    if (!disposed && request === sessionsRequest) sessions.value = data?.list || []
  } catch (error) {
    if (!disposed && request === sessionsRequest) {
      sessionsError.value = error?.displayMessage || '会话列表加载失败'
    }
  } finally {
    if (!disposed && request === sessionsRequest) sessionsLoading.value = false
  }
}

function toMessage(message) {
  if (message.role === 'user') return { kind: 'q', text: message.content || '' }
  return {
    kind: 'a', content: message.content || '', stages: [], retrieval: [],
    citations: message.citations || [], error: '', rejected: Boolean(message.rejected),
    latencyMs: message.latencyMs ?? null, traceId: '', pending: false, stopped: false,
  }
}

function scrollToEnd(force = false) {
  if (force) {
    following.value = true
    nearBottom.value = true
  }
  const version = viewVersion
  nextTick(() => {
    if (disposed || version !== viewVersion || !following.value) return
    const output = outputRef.value
    if (output) output.scrollTop = output.scrollHeight
  })
}

function onOutputScroll() {
  const output = outputRef.value
  if (!output) return
  nearBottom.value = output.scrollHeight - output.scrollTop - output.clientHeight <= 72
  following.value = nearBottom.value
}

function onOutputWheel(event) {
  if (event.deltaY < 0) following.value = false
}

function cancelStream() {
  const stream = activeStream
  activeStream = null
  sending.value = false
  if (!stream) return
  stream.reply.pending = false
  stream.reply.stopped = true
  stream.controller.abort()
}

async function openSession(session) {
  const version = ++viewVersion
  cancelStream()
  currentSessionId.value = session.sessionId
  activeTitle.value = titleOf(session)
  sessionPopVisible.value = false
  messages.value = []
  historyLoading.value = true
  historyError.value = ''
  try {
    const list = await chatApi.messages(session.sessionId)
    // 旧会话的慢响应不能覆盖用户刚选择的新会话，也不能覆盖新建会话。
    if (disposed || version !== viewVersion) return
    messages.value = (list || []).map(toMessage)
    scrollToEnd(true)
  } catch (error) {
    if (!disposed && version === viewVersion) {
      historyError.value = error?.displayMessage || '历史消息加载失败，请重试'
    }
  } finally {
    if (!disposed && version === viewVersion) historyLoading.value = false
  }
}

function retryHistory() {
  if (currentSessionId.value != null) {
    openSession({ sessionId: currentSessionId.value, title: activeTitle.value })
  }
}

async function send() {
  const text = question.value.trim()
  if (!text || sending.value || historyLoading.value || composing.value) return
  const version = ++viewVersion
  question.value = ''
  historyError.value = ''
  sending.value = true
  // 回调必须修改 Vue 代理对象，不能继续持有 push 前的原始对象。
  const reply = reactive({
    kind: 'a', content: '', stages: [], retrieval: [], citations: [], error: '',
    rejected: false, latencyMs: null, traceId: '', pending: true, stopped: false, modelConfigError: false,
  })
  const stream = { controller: new AbortController(), reply, version }
  activeStream = stream
  const isCurrent = () => !disposed && activeStream === stream
    && version === viewVersion && !stream.controller.signal.aborted
  messages.value.push({ kind: 'q', text }, reply)
  scrollToEnd(true)
  let completed = false
  const payload = {
    question: text,
    sessionId: currentSessionId.value,
    kbIds: selectedKbIds.value.length ? [...selectedKbIds.value] : undefined,
    topK: 5,
    // 不强制 hybrid：未配置 embedding 时服务端仍可选择 BM25。
    retrievalMode: 'auto',
    enableRerank: true,
  }
  try {
    const traceId = await chatStream(payload, {
      signal: stream.controller.signal,
      onStart: data => {
        if (!isCurrent()) return
        if (data?.sessionId != null) {
          const firstInSession = currentSessionId.value == null
          currentSessionId.value = data.sessionId
          if (firstInSession && !activeTitle.value) activeTitle.value = text.slice(0, 20)
        }
        if (data?.traceId) reply.traceId = data.traceId
      },
      onStage: data => {
        if (!isCurrent()) return
        const stage = data?.text || data?.stage
        if (stage) reply.stages.push(stage)
        scrollToEnd()
      },
      onRetrieval: data => {
        if (!isCurrent()) return
        reply.retrieval = data?.segments || []
        scrollToEnd()
      },
      onDelta: data => {
        if (!isCurrent()) return
        reply.content += data?.text || ''
        scrollToEnd()
      },
      onCitation: data => {
        if (!isCurrent()) return
        reply.citations = data?.citations || []
        scrollToEnd()
      },
      onDone: data => {
        if (!isCurrent()) return
        completed = true
        reply.pending = false
        reply.latencyMs = data?.latencyMs ?? null
        reply.rejected = Boolean(data?.rejected)
        scrollToEnd()
      },
      onError: data => {
        if (!isCurrent()) return
        reply.pending = false
        reply.modelConfigError = data?.code === 40006
        reply.error = reply.modelConfigError ? modelConfigMessage() : data?.message || '问答中断，请稍后重试'
        scrollToEnd()
      },
    })
    if (isCurrent() && !reply.traceId) reply.traceId = traceId
    if (isCurrent() && !completed && !reply.error) {
      reply.error = reply.content ? '连接已结束，回答可能不完整，请重新提问。' : '没有收到回答，请重试。'
    }
  } catch (error) {
    if (!isCurrent()) return
    if (error?.name === 'AbortError') {
      reply.stopped = true
    } else if (error?.code === 40006) {
      reply.modelConfigError = true
      reply.error = modelConfigMessage()
    } else if (error?.status === 401) {
      reply.error = '登录已过期，请重新登录后再问'
    } else if (error?.status === 404 && error?.code === 10004) {
      reply.error = '会话不存在，可能已被删除；请新建会话后再问'
    } else {
      reply.error = error?.displayMessage || error?.message || '问答失败，请稍后重试'
    }
    if (error?.traceId) reply.traceId = error.traceId
  } finally {
    if (isCurrent()) {
      reply.pending = false
      sending.value = false
      activeStream = null
      scrollToEnd()
      await refreshSessions()
      if (!disposed && version === viewVersion) {
        const session = sessions.value.find(item => String(item.sessionId) === String(currentSessionId.value))
        if (session) activeTitle.value = titleOf(session)
      }
    }
  }
}

function stop() {
  cancelStream()
  refreshSessions()
}

function newSession() {
  ++viewVersion
  cancelStream()
  currentSessionId.value = null
  activeTitle.value = ''
  sessionPopVisible.value = false
  historyLoading.value = false
  historyError.value = ''
  messages.value = []
  question.value = ''
  scrollToEnd(true)
}

function onInputKeydown(event) {
  if (event.key !== 'Enter' || event.shiftKey || event.ctrlKey || event.metaKey || event.altKey) return
  // 中文输入法确认候选字时的 Enter 不能触发发送；兼容浏览器的 229 键码。
  if (composing.value || event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  send()
}

function openCitation(citation) {
  if (citation.docId == null || citation.docId === '') return
  previewDoc.value = {
    id: String(citation.docId),
    title: citation.docTitle || '引用文档',
    fileName: citation.fileName || citation.docTitle || '引用文档',
  }
  previewVisible.value = true
}

function scoreText(score) {
  return score != null && Number.isFinite(Number(score)) ? Number(score).toFixed(3) : '—'
}

async function removeSession(session) {
  try {
    await ElMessageBox.confirm(`删除会话「${titleOf(session)}」及其全部消息？`, '删除会话', {
      type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消',
    })
  } catch { return }
  try {
    await chatApi.removeSession(session.sessionId)
    if (disposed) return
    ElMessage.success('会话已删除')
    if (String(currentSessionId.value) === String(session.sessionId)) newSession()
    await refreshSessions()
  } catch { /* http.js 已显示请求错误，保留列表供用户重试。 */ }
}

onMounted(() => {
  loadKnowledgeBases()
  const version = viewVersion
  refreshSessions().then(() => {
    if (!disposed && version === viewVersion && !question.value.trim() && sessions.value.length) {
      openSession(sessions.value[0])
    }
  })
})

onBeforeUnmount(() => {
  disposed = true
  ++viewVersion
  cancelStream()
})
</script>

<template>
  <div class="chat">
    <div class="toolbar">
      <div class="chat-heading">
        <h2 class="title">{{ activeTitle || '智能问答' }}</h2>
        <p class="chat-sub">向有权限的知识库提问，结合引用核对原文。</p>
      </div>
      <div class="toolbar-actions">
        <!-- 用户定制：历史按需弹出，保留完整的回答阅读空间。 -->
        <el-popover v-model:visible="sessionPopVisible" placement="bottom-end"
          :width="320" trigger="click" popper-class="chat-history-popover">
          <template #reference>
            <el-button plain data-test="chat-history" class="btn-sessions">
              <el-icon><ChatDotRound /></el-icon><span>会话历史</span>
              <el-icon class="arrow"><ArrowDown /></el-icon>
            </el-button>
          </template>
          <div class="session-pop-head"><strong>最近的会话</strong><span>{{ sessions.length }} 个</span></div>
          <div class="session-list">
            <div v-if="sessionsLoading" class="session-empty" role="status">正在加载会话…</div>
            <div v-else-if="sessionsError" class="session-empty">
              <span>{{ sessionsError }}</span>
              <el-button text type="primary" @click="refreshSessions">重试</el-button>
            </div>
            <template v-else>
              <div v-for="session in sessions" :key="session.sessionId" class="session-item"
                :class="{ active: String(session.sessionId) === String(currentSessionId) }">
                <button type="button" class="session-select" data-test="chat-session"
                  :title="titleOf(session)" @click="openSession(session)">
                  <span class="session-title">{{ titleOf(session) }}</span>
                  <span class="session-meta">{{ session.messageCount }} 条 · {{ fmtTime(session.lastMessageAt || session.createdAt) }}</span>
                </button>
                <button type="button" class="session-del" :disabled="sending"
                  :aria-label="`删除会话：${titleOf(session)}`" @click="removeSession(session)">
                  <el-icon><Delete /></el-icon>
                </button>
              </div>
              <div v-if="!sessions.length" class="session-empty">还没有会话，点「新会话」开始</div>
            </template>
          </div>
          <div class="session-pop-foot">
            <el-button text size="small" type="primary" @click="newSession"><el-icon><Plus /></el-icon>新建会话</el-button>
          </div>
        </el-popover>
        <el-button type="primary" data-test="chat-new" @click="newSession"><el-icon><Plus /></el-icon>新会话</el-button>
      </div>
    </div>

    <div class="scope-bar">
      <label for="chat-scope-input" class="scope-label">提问范围</label>
      <el-select id="chat-scope-input" v-model="selectedKbIds" data-test="chat-scope" class="scope-select"
        multiple filterable clearable collapse-tags collapse-tags-tooltip :max-collapse-tags="2"
        :loading="scopeLoading" :disabled="sending" placeholder="全部可见知识库"
        no-match-text="没有匹配的知识库" no-data-text="暂无可访问的知识库" aria-label="选择提问的知识库">
        <el-option v-for="kb in knowledgeBases" :key="kb.id" :label="kb.name" :value="kb.id" />
      </el-select>
      <span v-if="scopeLoading" class="scope-hint" role="status">正在加载知识库…</span>
      <span v-else-if="scopeError" class="scope-error" role="alert">
        知识库列表加载失败
        <el-button text type="primary" size="small" data-test="chat-scope-retry" @click="loadKnowledgeBases">重试</el-button>
      </span>
      <span v-else-if="!knowledgeBases.length" class="scope-hint">暂无可访问的知识库，请联系管理员授权。</span>
      <span v-else class="scope-hint">{{ selectedKbIds.length ? `已选 ${selectedKbIds.length} 个知识库；清空后检索全部可见库` : '可按名称搜索、多选；默认检索全部可见库' }}</span>
    </div>

    <div class="conversation">
      <div ref="outputRef" class="output" aria-label="问答记录" tabindex="0"
        @scroll.passive="onOutputScroll" @wheel.passive="onOutputWheel">
        <div v-if="historyLoading" class="conversation-state" role="status">正在加载历史消息…</div>
        <div v-else-if="historyError" class="conversation-state" role="alert">
          <p>{{ historyError }}</p><el-button @click="retryHistory">重新加载</el-button>
        </div>
        <div v-else-if="!messages.length" class="placeholder">
          <el-icon class="placeholder-mark" aria-hidden="true"><ChatDotRound /></el-icon>
          <h3>从一个具体问题开始</h3>
          <p>询问制度、流程或项目资料，回答中的引用可直接打开原文。</p>
          <div class="suggestions">
            <button type="button" @click="question = '公司的年假怎么休？'">公司的年假怎么休？</button>
            <button type="button" @click="question = '报销流程怎么走？'">报销流程怎么走？</button>
            <button type="button" @click="question = '新人入职需要准备哪些材料？'">新人入职需要准备哪些材料？</button>
          </div>
        </div>

        <template v-for="(message, index) in messages" :key="index">
          <div v-if="message.kind === 'q'" class="row right">
            <div class="message-wrap message-wrap-q"><span class="message-label">你的问题</span><div class="bubble-q">{{ message.text }}</div></div>
          </div>
          <div v-else class="row left">
            <div class="message-wrap message-wrap-a">
              <span class="message-label answer-label">回答</span>
              <AnswerMarkdown v-if="message.content" :content="message.content" />
              <div v-if="message.pending" class="stream-status" role="status">
                <span class="status-dot" aria-hidden="true" />
                {{ message.content ? '正在生成回答…' : (message.stages[message.stages.length - 1] || '正在查找相关资料…') }}
              </div>
              <div v-if="message.citations.length" class="sources">
                <h3 class="block-title">引用来源</h3>
                <div class="citations">
                  <button v-for="(citation, citationIndex) in message.citations" :key="citation.index ?? citationIndex"
                    type="button" class="citation" data-test="chat-citation"
                    :disabled="citation.docId == null || citation.docId === ''" @click="openCitation(citation)">
                    <el-icon aria-hidden="true"><Document /></el-icon>
                    <span class="citation-body">
                      <span class="citation-title">[{{ citation.index ?? citationIndex + 1 }}] {{ citation.docTitle || '引用文档' }}</span>
                      <span v-if="citation.headingPath || citation.pageNo" class="citation-meta">{{ citation.headingPath }}{{ citation.headingPath && citation.pageNo ? ' · ' : '' }}{{ citation.pageNo ? `第 ${citation.pageNo} 页` : '' }}</span>
                    </span>
                    <span class="citation-action">查看原文</span>
                  </button>
                </div>
              </div>

              <details v-if="message.retrieval.length || message.citations.some(item => item.snippet)"
                class="retrieval" data-test="chat-retrieval">
                <summary>检索详情<span v-if="message.retrieval.length"> · {{ message.retrieval.length }} 条片段</span></summary>
                <div class="retrieval-body">
                  <div v-for="(segment, segmentIndex) in message.retrieval" :key="segmentIndex" class="segment">
                    <div class="segment-heading"><span>{{ segment.docTitle || '引用文档' }}<span v-if="segment.headingPath"> · {{ segment.headingPath }}</span><span v-if="segment.pageNo"> · 第 {{ segment.pageNo }} 页</span></span><span class="score">相关度 {{ scoreText(segment.score) }}</span></div>
                    <p v-if="segment.snippet" class="snippet">{{ segment.snippet }}</p>
                  </div>
                  <template v-for="(citation, citationIndex) in message.citations" :key="`snippet-${citationIndex}`">
                    <div v-if="citation.snippet" class="segment"><span>[{{ citation.index ?? citationIndex + 1 }}] {{ citation.docTitle || '引用文档' }}</span><p class="snippet">{{ citation.snippet }}</p></div>
                  </template>
                </div>
              </details>
              <el-alert v-if="message.error" class="answer-error" type="error" show-icon :closable="false" :title="message.error">
                <router-link v-if="message.modelConfigError && user.isAdmin" data-test="chat-platform-settings" :to="{ name: 'ai-settings' }">前往平台模型设置</router-link>
              </el-alert>
              <p v-if="message.stopped" class="answer-note" role="status">已停止生成，已收到的内容保留在此。</p>
              <p v-if="message.rejected" class="rejected">没有找到足够相关的依据。可以换一种说法，或缩小到具体知识库再试。</p>
              <div v-if="message.latencyMs != null" class="answer-foot">耗时 {{ message.latencyMs }} ms</div>
            </div>
          </div>
        </template>
      </div>
      <button v-if="!nearBottom && messages.length" type="button" class="scroll-latest"
        data-test="chat-scroll-latest" @click="scrollToEnd(true)"><el-icon><ArrowDown /></el-icon>回到最新回答</button>
    </div>

    <div class="composer">
      <textarea v-model="question" data-test="chat-input" class="composer-input" rows="3"
        aria-label="输入你的问题" placeholder="输入问题，例如：出差住宿标准是多少？"
        @keydown="onInputKeydown" @compositionstart="composing = true" @compositionend="composing = false" />
      <div class="composer-foot">
        <span class="hint">Enter 发送 · Shift+Enter 换行</span>
        <div class="actions">
          <el-button v-if="sending" data-test="chat-stop" @click="stop">停止生成</el-button>
          <el-button type="primary" data-test="chat-send" :loading="sending"
            :disabled="!question.trim() || historyLoading" @click="send">发送</el-button>
        </div>
      </div>
    </div>
    <DocPreviewDialog v-model="previewVisible" :doc="previewDoc" />
  </div>
</template>

<style scoped>
.chat {
  display: flex;
  flex-direction: column;
  height: calc(100vh - 142px);
  height: calc(100dvh - 142px);
  min-height: 520px;
  min-width: 0;
}
.toolbar { display: flex; flex: none; align-items: center; justify-content: space-between; gap: 18px; margin-bottom: 18px; }
.chat-heading { min-width: 0; }
.title { max-width: 540px; margin: 0; overflow: hidden; color: var(--ink); font-family: var(--font-ui); font-size: 26px; font-weight: 600; line-height: 1.4; text-overflow: ellipsis; white-space: nowrap; }
.chat-sub { margin: 4px 0 0; color: var(--ink-3); font-size: 13px; line-height: 1.6; }
.toolbar-actions { display: flex; flex: none; gap: 10px; align-items: center; }
.toolbar-actions > .el-button { margin-left: 0; }
.btn-sessions { gap: 5px; }
.arrow { color: var(--ink-3); font-size: 12px; }
.scope-bar { display: flex; flex: none; align-items: center; flex-wrap: wrap; gap: 10px 12px; margin-bottom: 16px; }
.scope-label { color: var(--ink-2); font-size: 13px; font-weight: 500; }
.scope-select { width: 330px; max-width: 100%; }
.scope-hint { color: var(--ink-3); font-size: 12px; }
.scope-error { display: inline-flex; gap: 4px; align-items: center; color: var(--danger); font-size: 12px; }
.session-pop-head { display: flex; align-items: center; justify-content: space-between; padding: 2px 4px 10px; border-bottom: 1px solid var(--line); color: var(--ink); font-size: 14px; }
.session-pop-head > span { color: var(--ink-3); font-size: 12px; }
.session-list { max-height: 320px; overflow-y: auto; padding: 6px 0; }
.session-item { display: flex; align-items: center; border-radius: var(--radius); }
.session-item:hover { background: var(--paper-soft); }
.session-item.active { background: var(--pine-soft); }
.session-select { flex: 1; min-width: 0; padding: 10px 8px; border: 0; background: transparent; color: var(--ink); text-align: left; cursor: pointer; }
.session-title { display: block; overflow: hidden; font-size: 13px; line-height: 1.6; text-overflow: ellipsis; white-space: nowrap; }
.session-meta { display: block; margin-top: 3px; color: var(--ink-3); font-size: 12px; }
.session-del { display: inline-flex; flex: none; align-items: center; justify-content: center; width: 32px; height: 32px; margin-right: 4px; padding: 0; border: 0; border-radius: var(--radius); background: transparent; color: var(--ink-3); cursor: pointer; }
.session-del:hover { background: var(--danger-soft); color: var(--danger); }
.session-del:disabled { opacity: 0.45; cursor: not-allowed; }
.session-empty { padding: 24px 8px; color: var(--ink-3); font-size: 13px; line-height: 1.7; text-align: center; }
.session-pop-foot { padding-top: 6px; border-top: 1px solid var(--line); text-align: center; }
.conversation { position: relative; display: flex; flex: 1; min-height: 0; }
.output { flex: 1; min-width: 0; min-height: 0; padding: 26px 34px 32px; overflow: auto; border: 1px solid var(--line); border-radius: var(--radius-surface); background: var(--surface); overflow-anchor: none; overscroll-behavior: contain; }
.conversation-state { padding: 50px 16px; color: var(--ink-3); font-size: 14px; line-height: 1.7; text-align: center; }
.placeholder { display: flex; flex-direction: column; align-items: center; justify-content: center; min-height: 100%; padding: 24px 12px; text-align: center; }
.placeholder-mark { color: var(--pine); font-size: 32px; }
.placeholder h3 { margin: 16px 0 8px; color: var(--ink); font-size: 22px; font-weight: 600; line-height: 1.5; }
.placeholder p { max-width: 44ch; margin: 0; color: var(--ink-3); font-size: 14px; line-height: 1.8; }
.suggestions { display: flex; flex-wrap: wrap; justify-content: center; gap: 8px; margin-top: 22px; }
.suggestions button { padding: 8px 12px; border: 1px solid var(--line); border-radius: var(--radius); background: var(--paper-soft); color: var(--ink-2); font-size: 13px; cursor: pointer; }
.suggestions button:hover { border-color: var(--pine); color: var(--pine); }
.row { display: flex; margin-bottom: 28px; }
.row:last-child { margin-bottom: 0; }
.right { justify-content: flex-end; }
.left { justify-content: flex-start; }
.message-wrap { min-width: 0; }
.message-wrap-q { max-width: 80%; }
.message-wrap-a { width: 100%; max-width: 74ch; }
.message-label { display: block; margin-bottom: 8px; color: var(--ink-3); font-size: 12px; line-height: 1.5; }
.message-wrap-q .message-label { text-align: right; }
.answer-label { color: var(--pine); font-weight: 600; }
.bubble-q { padding: 11px 16px; border-radius: var(--radius); background: var(--paper-soft); color: var(--ink); font-size: 15px; line-height: 1.8; white-space: pre-wrap; overflow-wrap: anywhere; }
.stream-status { display: flex; gap: 8px; align-items: center; margin-top: 10px; color: var(--ink-3); font-size: 13px; line-height: 1.7; }
.status-dot { width: 6px; height: 6px; flex: none; border-radius: 50%; background: var(--pine); }
.sources { margin-top: 20px; padding-top: 14px; border-top: 1px solid var(--line-soft); }
.block-title { margin: 0 0 10px; color: var(--ink-2); font-size: 12px; font-weight: 600; line-height: 1.6; }
.citations { display: flex; flex-direction: column; gap: 7px; }
.citation { display: flex; gap: 9px; align-items: flex-start; width: 100%; padding: 10px 12px; border: 1px solid var(--line); border-radius: var(--radius); background: var(--surface); color: var(--pine); text-align: left; cursor: pointer; }
.citation > .el-icon { flex: none; margin-top: 2px; font-size: 16px; }
.citation:hover { border-color: var(--pine); background: var(--pine-soft); }
.citation:disabled { opacity: 0.55; cursor: not-allowed; }
.citation-body { flex: 1; min-width: 0; }
.citation-title { display: block; font-size: 13px; font-weight: 500; line-height: 1.6; overflow-wrap: anywhere; }
.citation-meta { display: block; margin-top: 3px; color: var(--ink-3); font-size: 12px; line-height: 1.5; overflow-wrap: anywhere; }
.citation-action { flex: none; padding-top: 1px; font-size: 12px; line-height: 1.6; }
.retrieval { margin-top: 14px; color: var(--ink-3); font-size: 12px; line-height: 1.8; }
.retrieval summary { width: fit-content; padding: 3px 0; cursor: pointer; }
.retrieval summary:hover { color: var(--pine); }
.retrieval-body { margin-top: 8px; padding: 0 12px; border: 1px solid var(--line); border-radius: var(--radius); background: var(--paper-soft); }
.segment { padding: 10px 0; border-bottom: 1px solid var(--line); overflow-wrap: anywhere; }
.segment:last-child { border-bottom: 0; }
.segment-heading { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 6px 14px; }
.score { flex: none; font-family: var(--font-mono); font-size: 11px; font-variant-numeric: tabular-nums; }
.snippet { margin: 5px 0 0; color: var(--ink-2); }
.answer-error { margin-top: 14px; }
.answer-note, .rejected { margin: 12px 0 0; color: var(--ink-3); font-size: 13px; line-height: 1.8; }
.rejected { color: var(--gold); }
.answer-foot { margin-top: 14px; color: var(--ink-3); font-size: 12px; font-variant-numeric: tabular-nums; }
.scroll-latest { position: absolute; right: 24px; bottom: 16px; display: inline-flex; gap: 6px; align-items: center; padding: 9px 14px; border: 1px solid var(--line-strong); border-radius: var(--radius); background: var(--surface); color: var(--pine); box-shadow: 0 4px 16px rgba(31, 41, 55, 0.1); font-size: 13px; cursor: pointer; }
.scroll-latest:hover { border-color: var(--pine); background: var(--pine-soft); }
.composer { flex: none; margin-top: 14px; padding: 12px 16px; border: 1px solid var(--line); border-radius: var(--radius-surface); background: var(--surface); transition: border-color 0.16s ease; }
.composer:focus-within { border-color: var(--pine); }
.composer-input { display: block; width: 100%; padding: 0 0 8px; resize: none; border: 0; outline: 0; background: transparent; color: var(--ink); font-family: var(--font-ui); font-size: 15px; line-height: 1.7; caret-color: var(--pine); }
.composer-input::placeholder { color: var(--ink-3); opacity: 1; }
.composer-foot { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding-top: 9px; border-top: 1px solid var(--line-soft); }
.hint { color: var(--ink-3); font-size: 12px; }
.actions { display: flex; justify-content: flex-end; gap: 8px; }
.actions .el-button { margin-left: 0; }

@media (max-width: 1080px) {
  .chat { height: calc(100dvh - 134px); }
  .output { padding: 24px; }
  .scope-select { width: 300px; }
}
@media (max-width: 740px) {
  .toolbar { flex-wrap: wrap; gap: 12px; margin-bottom: 14px; }
  .chat-heading { width: 100%; }
  .title { font-size: 23px; }
  .toolbar-actions { width: 100%; justify-content: flex-end; }
  .scope-select { flex: 1; min-width: 0; }
  .scope-hint, .scope-error { width: 100%; }
}
@media (max-width: 640px) {
  .chat { height: calc(100dvh - 116px); min-height: 560px; }
  .title { max-width: 100%; font-size: 22px; }
  .chat-sub { font-size: 12px; }
  .toolbar-actions { gap: 8px; }
  .scope-bar { gap: 8px; margin-bottom: 12px; }
  .output { padding: 20px 16px 26px; }
  .placeholder { padding: 10px 0; }
  .placeholder h3 { font-size: 19px; }
  .placeholder p { font-size: 13px; }
  .suggestions { margin-top: 16px; }
  .suggestions button { padding: 7px 10px; font-size: 12px; }
  .message-wrap-q { max-width: 92%; }
  .row { margin-bottom: 24px; }
  .citation { padding: 9px; gap: 7px; }
  .citation-action { display: none; }
  .composer { margin-top: 10px; padding: 10px 12px; }
  .composer-input { font-size: 14px; }
  .hint { max-width: 132px; font-size: 11px; line-height: 1.5; }
  .scroll-latest { right: 12px; bottom: 12px; }
}
</style>
