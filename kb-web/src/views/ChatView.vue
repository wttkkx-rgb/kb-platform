<script setup>
import { nextTick, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowDown, ChatDotRound, Check, CopyDocument, Delete, Document, Plus } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { chatStream } from '@/api/sse'
import { chatApi, kbApi } from '@/api'
import { useUserStore } from '@/stores/user'
import DocPreviewDialog from '@/components/DocPreviewDialog.vue'
import AnswerMarkdown from '@/components/chat/AnswerMarkdown.vue'

const route = useRoute()
const router = useRouter()
const user = useUserStore()
const modelConfigMessage = () => user.isAdmin
  ? '聊天模型尚未就绪，请前往「平台模型设置」检查配置。'
  : '聊天模型尚未就绪，请联系管理员检查平台模型配置。'

const question = ref('')
const inputRef = ref()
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
const copiedIndex = ref(-1)

let disposed = false
let viewVersion = 0
let scopeRequest = 0
let sessionsRequest = 0
let activeStream = null
let copyTimer = null

async function copyAnswer(text, index) {
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
    copiedIndex.value = index
    clearTimeout(copyTimer)
    copyTimer = setTimeout(() => {
      if (copiedIndex.value === index) copiedIndex.value = -1
    }, 1600)
  } catch {
    ElMessage.info('请直接选中回答文本复制')
  }
}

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

function scrollToLastQuestion() {
  following.value = false
  const version = viewVersion
  nextTick(() => {
    if (disposed || version !== viewVersion) return
    const output = outputRef.value
    if (!output) return
    const qRows = output.querySelectorAll('.row.right')
    const lastQ = qRows[qRows.length - 1]
    if (lastQ) {
      const top = lastQ.getBoundingClientRect().top - output.getBoundingClientRect().top + output.scrollTop - 16
      output.scrollTop = Math.max(0, top)
    } else {
      output.scrollTop = 0
    }
    onOutputScroll()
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
    scrollToLastQuestion()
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
    fileName: citation.fileName || '',
  }
  previewVisible.value = true
}

function pickSuggestion(text) {
  question.value = text
  nextTick(() => inputRef.value?.focus())
}

function scoreText(score) {
  return score != null && Number.isFinite(Number(score)) ? Number(score).toFixed(3) : '—'
}

function scorePct(score) {
  const n = Number(score)
  if (!Number.isFinite(n) || n <= 0) return '0%'
  return `${Math.min(100, Math.max(8, Math.round(n * 100)))}%`
}

/** 检索片段常包含 Markdown 表格竖线与标题符号，展开预览前先整理为易读纯文本。 */
function formatSnippet(raw) {
  const text = String(raw || '').trim()
  if (!text) return ''
  return text
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line && !(/^[|\s:-]+$/.test(line) && line.includes('-')))
    .map((line) => {
      if (line.startsWith('|') && line.endsWith('|')) {
        return line.slice(1, -1).split('|').map((cell) => cell.trim()).filter(Boolean).join(' · ')
      }
      return line
        .replace(/^#{1,6}\s+/, '')
        .replace(/\*\*([^*]+)\*\*/g, '$1')
        .replace(/__([^_]+)__/g, '$1')
        .replace(/`([^`]+)`/g, '$1')
    })
    .filter(Boolean)
    .join('\n')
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
  const initialQuery = typeof route.query.q === 'string' ? route.query.q.trim() : ''
  const initialKbId = typeof route.query.kbId === 'string' ? route.query.kbId.trim() : ''
  if (initialKbId) selectedKbIds.value = [initialKbId]
  loadKnowledgeBases()
  if (initialQuery || initialKbId) {
    router.replace({ path: '/chat', query: {} })
    refreshSessions()
    if (initialQuery) {
      question.value = initialQuery
      nextTick(() => send())
    } else {
      nextTick(() => inputRef.value?.focus())
    }
    return
  }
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
  clearTimeout(copyTimer)
  cancelStream()
})
</script>

<template>
  <div class="chat">
    <div class="toolbar">
      <div class="chat-heading">
        <h1 class="title">{{ activeTitle || '智能问答' }}</h1>
        <p class="chat-sub">基于已授权知识库检索并附原文出处</p>
      </div>
      <div class="toolbar-actions">
        <!-- 用户定制：历史按需弹出，保留完整的回答阅读空间。 -->
        <el-popover v-model:visible="sessionPopVisible" placement="bottom-end"
          :width="336" trigger="click" popper-class="chat-history-popover">
          <template #reference>
            <el-button plain data-test="chat-history" class="btn-sessions">
              <el-icon><ChatDotRound /></el-icon><span>会话历史</span>
              <span v-if="sessions.length" class="session-count">{{ sessions.length }}</span>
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

    <div class="chat-workbench">
      <div class="scope-bar">
        <label for="chat-scope-input" class="scope-label">
          <el-icon aria-hidden="true"><Collection /></el-icon>
          <span>提问范围</span>
        </label>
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
        <span v-else class="scope-hint">{{ selectedKbIds.length ? `已限定 ${selectedKbIds.length} 个知识库` : `覆盖全部 ${knowledgeBases.length} 个可见库` }}</span>
      </div>

      <div class="conversation">
        <div ref="outputRef" class="output" aria-label="问答记录" tabindex="0"
          @scroll.passive="onOutputScroll" @wheel.passive="onOutputWheel">
          <div v-if="historyLoading" class="conversation-state" role="status">
            <el-skeleton :rows="4" animated />
          </div>
          <div v-else-if="historyError" class="conversation-state" role="alert">
            <p>{{ historyError }}</p><el-button @click="retryHistory">重新加载</el-button>
          </div>
          <div v-else-if="!messages.length" class="placeholder">
            <h2>从一个具体问题开始</h2>
            <p>检索已授权知识库，支持随时点击核对原文。</p>
            <div class="suggestions">
              <button type="button" class="suggestion-card" @click="pickSuggestion('公司的年假怎么休？')">
                <span class="suggestion-text">公司的年假怎么休？</span>
                <span class="suggestion-go" aria-hidden="true"><el-icon><ArrowRight /></el-icon></span>
              </button>
              <button type="button" class="suggestion-card" @click="pickSuggestion('报销流程怎么走？')">
                <span class="suggestion-text">报销流程怎么走？</span>
                <span class="suggestion-go" aria-hidden="true"><el-icon><ArrowRight /></el-icon></span>
              </button>
              <button type="button" class="suggestion-card" @click="pickSuggestion('新人入职需要准备哪些材料？')">
                <span class="suggestion-text">新人入职需要准备哪些材料？</span>
                <span class="suggestion-go" aria-hidden="true"><el-icon><ArrowRight /></el-icon></span>
              </button>
            </div>
          </div>

        <div v-else class="output-track">
        <template v-for="(message, index) in messages" :key="index">
          <div v-if="message.kind === 'q'" class="row right">
            <div class="message-wrap message-wrap-q">
              <span class="message-label">你的问题</span>
              <div class="bubble-q">{{ message.text }}</div>
            </div>
          </div>
          <div v-else class="row left">
            <div class="message-wrap message-wrap-a">
              <div class="answer-head">
                <span class="message-label answer-label">回答</span>
                <div class="answer-meta">
                  <span v-if="message.latencyMs != null" class="answer-latency">{{ message.latencyMs }} ms</span>
                  <button
                    v-if="message.content && !message.pending"
                    type="button"
                    class="btn-copy-answer"
                    :class="{ 'is-copied': copiedIndex === index }"
                    :aria-label="copiedIndex === index ? '已复制回答' : '复制回答内容'"
                    @click="copyAnswer(message.content, index)"
                  >
                    <el-icon aria-hidden="true">
                      <Check v-if="copiedIndex === index" />
                      <CopyDocument v-else />
                    </el-icon>
                    <span>{{ copiedIndex === index ? '已复制' : '复制' }}</span>
                  </button>
                </div>
              </div>
              <AnswerMarkdown v-if="message.content" :content="message.content" />
              <div v-if="message.pending" class="stream-status" role="status">
                <span class="typing-dots" aria-hidden="true"><i /><i /><i /></span>
                <span>{{ message.content ? '正在生成回答…' : (message.stages[message.stages.length - 1] || '正在查找相关资料…') }}</span>
              </div>
              <div v-if="message.citations.length" class="sources">
                <h2 class="block-title">引用来源（{{ message.citations.length }}）</h2>
                <div class="citations">
                  <button v-for="(citation, citationIndex) in message.citations" :key="citation.index ?? citationIndex"
                    type="button" class="citation" data-test="chat-citation"
                    :disabled="citation.docId == null || citation.docId === ''" @click="openCitation(citation)">
                    <span class="citation-num" aria-hidden="true">{{ citation.index ?? citationIndex + 1 }}</span>
                    <span class="citation-body">
                      <span class="citation-title">[{{ citation.index ?? citationIndex + 1 }}] {{ citation.docTitle || '引用文档' }}</span>
                      <span v-if="citation.headingPath || citation.pageNo" class="citation-meta">{{ citation.headingPath }}{{ citation.headingPath && citation.pageNo ? ' · ' : '' }}{{ citation.pageNo ? `第 ${citation.pageNo} 页` : '' }}</span>
                    </span>
                    <span class="citation-action">
                      <el-icon aria-hidden="true"><Document /></el-icon>
                      <span>查看原文</span>
                    </span>
                  </button>
                </div>
              </div>

              <details v-if="message.retrieval.length || message.citations.some(item => item.snippet)"
                class="retrieval" data-test="chat-retrieval">
                <summary>
                  <el-icon aria-hidden="true"><Collection /></el-icon>
                  <span>检索详情<span v-if="message.retrieval.length"> · {{ message.retrieval.length }} 条片段</span></span>
                  <el-icon class="retrieval-chevron" aria-hidden="true"><ArrowRight /></el-icon>
                </summary>
                <div class="retrieval-body">
                  <div v-for="(segment, segmentIndex) in message.retrieval" :key="segmentIndex" class="segment">
                    <div class="segment-heading">
                      <span class="segment-doc">{{ segment.docTitle || '引用文档' }}<span v-if="segment.headingPath"> · {{ segment.headingPath }}</span><span v-if="segment.pageNo"> · 第 {{ segment.pageNo }} 页</span></span>
                      <span class="score-wrap">
                        <span class="score">相关度 {{ scoreText(segment.score) }}</span>
                        <span class="score-track" aria-hidden="true">
                          <span class="score-fill" :style="{ width: scorePct(segment.score) }" />
                        </span>
                      </span>
                    </div>
                    <p v-if="segment.snippet" class="snippet">{{ formatSnippet(segment.snippet) }}</p>
                  </div>
                  <template v-if="!message.retrieval.length">
                    <template v-for="(citation, citationIndex) in message.citations" :key="`snippet-${citationIndex}`">
                      <div v-if="citation.snippet" class="segment"><span>[{{ citation.index ?? citationIndex + 1 }}] {{ citation.docTitle || '引用文档' }}</span><p class="snippet">{{ formatSnippet(citation.snippet) }}</p></div>
                    </template>
                  </template>
                </div>
              </details>
              <el-alert v-if="message.error" class="answer-error" type="error" show-icon :closable="false" :title="message.error">
                <router-link v-if="message.modelConfigError && user.isAdmin" data-test="chat-platform-settings" :to="{ name: 'ai-settings' }">前往平台模型设置</router-link>
              </el-alert>
              <p v-if="message.stopped" class="answer-note" role="status">已停止生成，已收到的内容保留在此。</p>
              <p v-if="message.rejected" class="rejected">没有找到足够相关的依据。可以换一种说法，或缩小到具体知识库再试。</p>
            </div>
          </div>
        </template>
        </div>
      </div>
      <button v-if="!nearBottom && messages.length" type="button" class="scroll-latest"
        data-test="chat-scroll-latest" @click="scrollToEnd(true)"><el-icon><ArrowDown /></el-icon>回到最新回答</button>
      </div>

      <div class="composer">
        <textarea ref="inputRef" v-model="question" data-test="chat-input" class="composer-input" rows="3"
          aria-label="输入你的问题" placeholder="输入问题，例如：出差住宿标准是多少？"
          @keydown="onInputKeydown" @compositionstart="composing = true" @compositionend="composing = false" />
        <div class="composer-foot">
          <span class="hint">Enter 发送 · Shift + Enter 换行</span>
          <div class="actions">
            <el-button v-if="sending" data-test="chat-stop" @click="stop">停止生成</el-button>
            <el-button type="primary" data-test="chat-send" :loading="sending"
              :disabled="!question.trim() || historyLoading" @click="send">
              <el-icon v-if="!sending"><Promotion /></el-icon>
              <span>发送</span>
            </el-button>
          </div>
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
  height: calc(100vh - 138px);
  height: calc(100dvh - 138px);
  min-height: 520px;
  min-width: 0;
}

.toolbar {
  display: flex;
  flex: none;
  align-items: center;
  justify-content: space-between;
  gap: 18px;
  margin-bottom: 14px;
}

.chat-heading {
  min-width: 0;
}

.title {
  max-width: 560px;
  margin: 0;
  overflow: hidden;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 26px;
  font-weight: 600;
  line-height: 1.35;
  letter-spacing: -0.015em;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.chat-sub {
  margin: 4px 0 0;
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.6;
}

.toolbar-actions {
  display: flex;
  flex: none;
  gap: 10px;
  align-items: center;
}

.toolbar-actions > .el-button {
  margin-left: 0;
}

.btn-sessions {
  gap: 6px;
}

.session-count {
  margin: 0 2px 0 5px;
  color: var(--ink-3);
  font-size: 12px;
  font-weight: 500;
  font-variant-numeric: tabular-nums;
}

.arrow {
  color: var(--ink-3);
  font-size: 12px;
}

.chat-workbench {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  background: var(--surface);
  box-shadow: var(--shadow-card);
}

.scope-bar {
  display: flex;
  flex: none;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
  padding: 10px 18px;
  border-bottom: 1px solid var(--line-soft);
  background: var(--paper-soft);
}

.scope-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--ink-2);
  font-size: 13px;
  font-weight: 600;
}

.scope-label .el-icon {
  color: var(--pine);
}

.scope-select {
  width: 330px;
  max-width: 100%;
}

.scope-hint {
  color: var(--ink-3);
  font-size: 13px;
}

.scope-error {
  display: inline-flex;
  gap: 4px;
  align-items: center;
  color: var(--danger);
  font-size: 12px;
}

.session-pop-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 2px 4px 10px;
  border-bottom: 1px solid var(--line-soft);
  color: var(--ink);
  font-size: 13.5px;
}

.session-pop-head > span {
  color: var(--ink-3);
  font-size: 12px;
}

.session-list {
  max-height: 320px;
  overflow-y: auto;
  padding: 6px 0;
}

.session-item {
  display: flex;
  align-items: center;
  border-radius: 9px;
  transition: background-color 0.14s ease, transform 0.16s var(--ease-out-expo);
}

.session-item:hover {
  background: var(--paper-soft);
  transform: translateX(2px);
}

.session-item.active {
  background: var(--pine-soft);
}

.session-select {
  flex: 1;
  min-width: 0;
  padding: 9px 10px;
  border: 0;
  background: transparent;
  color: var(--ink);
  text-align: left;
  cursor: pointer;
}

.session-title {
  display: block;
  overflow: hidden;
  font-size: 13px;
  font-weight: 500;
  line-height: 1.5;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.session-item.active .session-title {
  color: var(--pine);
  font-weight: 600;
}

.session-meta {
  display: block;
  margin-top: 2px;
  color: var(--ink-3);
  font-size: 11.5px;
}

.session-del {
  display: inline-flex;
  flex: none;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  margin-right: 4px;
  padding: 0;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--ink-3);
  cursor: pointer;
  transition: background-color 0.14s ease, color 0.14s ease;
}

.session-del:hover {
  background: var(--danger-soft);
  color: var(--danger);
}

.session-del:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.session-empty {
  padding: 24px 8px;
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.7;
  text-align: center;
}

.session-pop-foot {
  padding-top: 6px;
  border-top: 1px solid var(--line-soft);
  text-align: center;
}

.conversation {
  position: relative;
  display: flex;
  flex: 1;
  min-height: 0;
}

.output {
  position: relative;
  flex: 1;
  min-width: 0;
  min-height: 0;
  padding: 26px 34px 68px;
  overflow: auto;
  overflow-anchor: none;
  overscroll-behavior: contain;
}

.output-track {
  width: 100%;
  max-width: 820px;
  margin: 0 auto;
}

.conversation-state {
  padding: 40px 16px;
  color: var(--ink-3);
  font-size: 14px;
  line-height: 1.7;
  text-align: center;
}

.placeholder {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: 100%;
  padding: 24px 12px;
  text-align: center;
}

.placeholder h2 {
  margin: 0 0 8px;
  color: var(--ink);
  font-size: 22px;
  font-weight: 600;
  line-height: 1.35;
  letter-spacing: -0.02em;
}

.placeholder p {
  max-width: 48ch;
  margin: 0;
  color: var(--ink-3);
  font-size: 14px;
  line-height: 1.7;
}

.suggestions {
  display: flex;
  flex-direction: column;
  width: 100%;
  max-width: 480px;
  margin-top: 22px;
  border-top: 1px solid var(--line);
}

.suggestion-card {
  display: flex;
  flex-direction: row;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 13px 6px;
  border: 0;
  border-bottom: 1px solid var(--line-soft);
  background: transparent;
  color: var(--ink-2);
  font-family: inherit;
  font-size: 13.5px;
  text-align: left;
  cursor: pointer;
  transition: color 0.15s ease, background-color 0.15s ease;
}

.suggestion-card:hover {
  background: var(--paper-soft);
  color: var(--ink);
}

.suggestion-text {
  font-weight: 500;
  line-height: 1.5;
}

.suggestion-go {
  display: inline-flex;
  align-items: center;
  color: var(--ink-4);
  font-size: 13px;
  transition: color 0.15s ease, transform 0.16s var(--ease-out-expo);
}

.suggestion-card:hover .suggestion-go {
  color: var(--pine);
  transform: translateX(3px);
}

.row {
  display: flex;
  margin-bottom: 28px;
}

.row:last-child {
  margin-bottom: 0;
}

.right {
  justify-content: flex-end;
}

.left {
  justify-content: flex-start;
}

.message-wrap {
  min-width: 0;
}

.message-wrap-q {
  max-width: 78%;
}

.message-wrap-a {
  width: 100%;
  max-width: 74ch;
}

.message-label {
  display: block;
  margin-bottom: 6px;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.5;
}

.message-wrap-q .message-label {
  text-align: right;
}

.answer-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
}

.answer-label {
  margin-bottom: 0;
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
}

.answer-meta {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  margin-left: auto;
}

.answer-latency {
  color: var(--ink-3);
  font-family: var(--font-ui);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

.btn-copy-answer {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 26px;
  padding: 0 9px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--paper-soft);
  color: var(--ink-2);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: border-color 0.15s ease, color 0.15s ease, background-color 0.15s ease;
}

.btn-copy-answer:hover {
  border-color: var(--pine-border);
  background: var(--pine-soft);
  color: var(--pine);
}

.btn-copy-answer.is-copied {
  border-color: var(--emerald-border);
  background: var(--emerald-soft);
  color: var(--emerald);
}

.bubble-q {
  padding: 12px 16px;
  border: 0;
  border-radius: 10px 10px 2px 10px;
  background: var(--obsidian);
  color: #ffffff;
  font-size: 15px;
  line-height: 1.75;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.stream-status {
  display: inline-flex;
  gap: 10px;
  align-items: center;
  margin-top: 12px;
  padding: 7px 12px;
  border: 1px solid var(--pine-border);
  border-radius: 99px;
  background: var(--pine-soft);
  color: var(--pine);
  font-size: 12.5px;
  font-weight: 500;
}

.typing-dots {
  display: inline-flex;
  align-items: center;
  gap: 3px;
}

.typing-dots i {
  display: block;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--pine);
  animation: kb-pulse 1.2s ease-in-out infinite;
}

.typing-dots i:nth-child(2) {
  animation-delay: 0.2s;
}

.typing-dots i:nth-child(3) {
  animation-delay: 0.4s;
}

.sources {
  margin-top: 20px;
  padding-top: 16px;
  border-top: 1px solid var(--line-soft);
}

.block-title {
  margin: 0 0 10px;
  color: var(--ink-2);
  font-size: 12.5px;
  font-weight: 600;
  line-height: 1.6;
}

.citations {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.citation {
  display: flex;
  gap: 11px;
  align-items: center;
  width: 100%;
  padding: 11px 14px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--paper-soft);
  color: var(--ink);
  text-align: left;
  cursor: pointer;
  transition:
    border-color 0.16s ease,
    background-color 0.16s ease;
}

.citation:hover:not(:disabled) {
  border-color: var(--pine-border);
  background: var(--pine-soft);
}

.citation:active:not(:disabled) {
  transform: translateY(0) scale(0.99);
}

.citation:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.citation-num {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 26px;
  height: 26px;
  border-radius: 8px;
  border: 1px solid var(--pine-border);
  background: var(--surface-strong);
  color: var(--pine);
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
}

.citation-body {
  flex: 1;
  min-width: 0;
}

.citation-title {
  display: block;
  color: var(--ink);
  font-size: 13px;
  font-weight: 600;
  line-height: 1.5;
  overflow-wrap: anywhere;
}

.citation:hover:not(:disabled) .citation-title {
  color: var(--pine);
}

.citation-meta {
  display: block;
  margin-top: 2px;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.5;
  overflow-wrap: anywhere;
}

.citation-action {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  flex: none;
  padding: 5px 10px;
  border-radius: 8px;
  border: 1px solid var(--pine-border);
  background: var(--surface-strong);
  color: var(--pine);
  font-size: 12px;
  font-weight: 600;
  transition: background 0.16s ease, color 0.15s ease, border-color 0.15s ease;
}

.citation:hover:not(:disabled) .citation-action {
  border-color: var(--pine);
  background: var(--pine);
  color: #ffffff;
}

.retrieval {
  margin-top: 14px;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.8;
}

.retrieval summary {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  width: fit-content;
  padding: 5px 11px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--paper-soft);
  color: var(--ink-2);
  font-weight: 500;
  cursor: pointer;
  list-style: none;
  transition: border-color 0.15s ease, color 0.15s ease, background-color 0.15s ease;
}

.retrieval-chevron {
  font-size: 11px;
  opacity: 0.7;
  transition: transform 0.18s var(--ease-out-expo);
}

.retrieval[open] .retrieval-chevron {
  transform: rotate(90deg);
}

.retrieval summary::-webkit-details-marker {
  display: none;
}

.retrieval summary:hover {
  border-color: var(--pine-border);
  background: var(--pine-soft);
  color: var(--pine);
}

.retrieval-body {
  margin-top: 10px;
  padding: 2px 14px;
  border: 1px solid var(--line);
  border-radius: 12px;
  background: var(--paper-soft);
}

.segment {
  padding: 12px 0;
  border-bottom: 1px solid var(--line-soft);
  overflow-wrap: anywhere;
}

.segment:last-child {
  border-bottom: 0;
}

.segment-heading {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 6px 14px;
}

.segment-doc {
  color: var(--ink);
  font-weight: 600;
}

.score-wrap {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex: none;
}

.score {
  font-family: var(--font-ui);
  font-size: 12.5px;
  font-variant-numeric: tabular-nums;
  color: var(--pine);
}

.score-track {
  width: 56px;
  height: 5px;
  border-radius: 99px;
  background: var(--sunken);
  overflow: hidden;
}

.score-fill {
  display: block;
  height: 100%;
  border-radius: 99px;
  background: var(--pine);
}

.snippet {
  margin: 6px 0 0;
  color: var(--ink-2);
  line-height: 1.7;
  white-space: pre-line;
}

.answer-error {
  margin-top: 14px;
}

.answer-note,
.rejected {
  margin: 12px 0 0;
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.8;
}

.rejected {
  padding: 10px 12px;
  border-radius: var(--radius);
  border: 1px solid var(--gold-border);
  background: var(--gold-soft);
  color: var(--gold);
}

.scroll-latest {
  position: absolute;
  left: 50%;
  bottom: 14px;
  z-index: 4;
  transform: translateX(-50%);
  display: inline-flex;
  gap: 6px;
  align-items: center;
  padding: 7px 14px;
  border: 1px solid var(--pine-border);
  border-radius: 99px;
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(8px);
  color: var(--pine);
  box-shadow: var(--shadow-pop);
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
  cursor: pointer;
  transition: background-color 0.16s ease, border-color 0.16s ease, color 0.16s ease;
}

.scroll-latest:hover {
  border-color: var(--obsidian);
  background: var(--obsidian);
  color: #ffffff;
}

.composer {
  flex: none;
  padding: 12px 18px 11px;
  border-top: 1px solid var(--line);
  background: var(--paper-soft);
  transition: border-color 0.18s ease, background-color 0.18s ease;
}

.composer:focus-within {
  border-top-color: var(--pine);
  background: var(--surface);
}

.composer-input {
  display: block;
  width: 100%;
  padding: 0 0 8px;
  resize: none;
  border: 0;
  outline: 0;
  background: transparent;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 15px;
  line-height: 1.7;
  caret-color: var(--pine);
}

.composer-input::placeholder {
  color: var(--ink-3);
  opacity: 1;
}

.composer-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--line-soft);
}

.hint {
  color: var(--ink-4);
  font-size: 12px;
}

.actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.actions .el-button {
  margin-left: 0;
}

@media (max-width: 1080px) {
  .chat {
    height: calc(100dvh - 134px);
  }

  .output {
    padding: 24px;
  }

  .scope-select {
    width: 300px;
  }

  .suggestions {
    max-width: 440px;
  }
}

@media (max-width: 740px) {
  .toolbar {
    flex-wrap: wrap;
    gap: 12px;
    margin-bottom: 12px;
  }

  .chat-heading {
    width: 100%;
  }

  .title {
    font-size: 23px;
  }

  .toolbar-actions {
    width: 100%;
    justify-content: flex-end;
  }

  .scope-select {
    flex: 1;
    min-width: 0;
  }

  .scope-hint,
  .scope-error {
    width: 100%;
  }
}

@media (max-width: 640px) {
  .chat {
    height: calc(100dvh - 116px);
    min-height: 440px;
  }

  .title {
    max-width: 100%;
    font-size: 22px;
  }

  .chat-sub {
    display: none;
  }

  .toolbar-actions {
    gap: 8px;
  }

  .scope-bar {
    gap: 8px;
    padding: 9px 12px;
  }

  .output {
    padding: 18px 16px 24px;
  }

  .placeholder {
    padding: 10px 14px;
  }

  .placeholder h2 {
    font-size: 19px;
  }

  .placeholder p {
    font-size: 13px;
  }

  .suggestions {
    margin-top: 16px;
  }

  .message-wrap-q {
    max-width: 92%;
  }

  .row {
    margin-bottom: 24px;
  }

  .citation {
    padding: 10px;
    gap: 8px;
  }

  .citation-action span {
    display: none;
  }

  .composer {
    padding: 10px 12px;
  }

  .composer-input {
    font-size: 14px;
    line-height: 1.55;
    max-height: 88px;
  }

  .composer-foot {
    justify-content: flex-end;
  }

  .hint {
    display: none;
  }

  .scroll-latest {
    bottom: 12px;
  }
}
</style>
