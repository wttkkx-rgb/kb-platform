<script setup>
import { nextTick, ref } from 'vue'
import { chatStream } from '@/api/sse'

/**
 * 智能问答。走 `POST /api/ai/chat` 的 SSE 流（文档 3.6.5）。
 *
 * 多轮对话（2026-10-24）：页面记住当前会话的 sessionId —— **首问不传**（后端按
 * §3.6.5「不传 sessionId 就新建」），`start` 事件带回新会话号后存下；后续每问带上，
 * 后端把历史轮次装进 kb-ai 的上下文，于是追问（"那满三年呢"）才有意义。
 * 「新会话」按钮清掉本地会话号与页面上的消息 —— 下一次发送又从"首问"开始。
 *
 * 页面不做"历史消息回显"（进页面时拉老会话的历史）——那属于另一件事，见会话接口。
 *
 * 两个"看起来成功、其实什么也没有"的分支在这一页要显式处理掉：
 * ① 没配模型 → 有召回的那一轮是**流内 `error(40002)`**（已输出的正文要保留）；
 * ② 没配 Key 且密文解不开 → 是 **HTTP 200 + JSON 的 40006**，不是流。
 *    后者由 `sse.js` 按 Content-Type 挡下来，这里把它翻成"去设置里填 Key"。
 */

const question = ref('')
const kbIds = ref('')
const sending = ref(false)

//: 当前会话号。null = 还没开始（下一问由后端新建会话）。
const currentSessionId = ref(null)

//: 页面内的消息列表 —— 每一条必是下面两种之一：
//   { kind: 'q', text }                                       用户问题
//   { kind: 'a', content, stages, retrieval, citations,
//     error, rejected, latencyMs, traceId }                   助手回复（流式填充）
const messages = ref([])

let controller = null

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
        if (d?.sessionId) currentSessionId.value = d.sessionId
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
  }
}

function stop() {
  controller?.abort()
}

function newSession() {
  // 正在生成的这一轮先掐掉，再清零 —— 后端侧旧会话还在（历史在那儿，不影响）
  controller?.abort()
  currentSessionId.value = null
  messages.value = []
  question.value = ''
}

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
      <h2 class="title">智能问答</h2>
      <div class="spacer" />
      <span v-if="currentSessionId" class="muted mono session-badge">
        会话 {{ currentSessionId }}
      </span>
      <el-input
        v-model="kbIds"
        placeholder="限定知识库 ID，逗号分隔，留空=全部可见"
        style="width: 300px"
      />
      <el-button plain :disabled="sending" @click="newSession">新会话</el-button>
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
.title {
  margin: 0;
  font-size: 18px;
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