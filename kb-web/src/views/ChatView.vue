<script setup>
import { computed, nextTick, ref } from 'vue'
import { chatStream } from '@/api/sse'
import { newTraceId } from '@/utils/trace'

/**
 * 智能问答。走 `POST /api/ai/chat` 的 SSE 流（文档 3.6.5），**后端还没实现**。
 *
 * 这一页照样把流式渲染写完整，原因：SSE 的解析逻辑（sse.js）是最容易写错的部分，
 * 先把它和 UI 一起落下来，后端接口一上线就能真跑，不用回头再补。
 * 现在点发送会拿到 404，界面上会明说"接口没实现"。
 */

const question = ref('')
const kbIds = ref('')
const sending = ref(false)

const answer = ref('')
const stages = ref([])
const citations = ref([])
const retrieval = ref([])
const traceId = ref('')
const errorText = ref('')
const latencyMs = ref(null)
const rejected = ref(false)

let controller = null

const hasOutput = computed(
  () => answer.value || stages.value.length || citations.value.length || retrieval.value.length,
)

async function send() {
  const q = question.value.trim()
  if (!q || sending.value) return

  sending.value = true
  answer.value = ''
  stages.value = []
  citations.value = []
  retrieval.value = []
  errorText.value = ''
  latencyMs.value = null
  rejected.value = false
  traceId.value = newTraceId()
  controller = new AbortController()

  const payload = {
    question: q,
    sessionId: null,
    // 留空 = 让后端按用户可见范围检索；填了就是指定知识库
    kbIds: kbIds.value
      ? kbIds.value.split(',').map((s) => s.trim()).filter(Boolean)
      : undefined,
    topK: 5,
    retrievalMode: 'hybrid',
    enableRerank: true,
  }

  try {
    traceId.value = await chatStream(payload, {
      signal: controller.signal,
      onStart: (d) => {
        if (d?.traceId) traceId.value = d.traceId
      },
      onStage: (d) => stages.value.push(d?.text || d?.stage || ''),
      onRetrieval: (d) => (retrieval.value = d?.segments || []),
      onDelta: (d) => {
        answer.value += d?.text || ''
        scrollToEnd()
      },
      onCitation: (d) => (citations.value = d?.citations || []),
      onDone: (d) => {
        latencyMs.value = d?.latencyMs ?? null
        rejected.value = Boolean(d?.rejected)
      },
      onError: (d) => {
        // 错误结束：**已输出的内容要保留**，用户可能已经读到一半了
        errorText.value = d?.message || '问答中断'
      },
    })
  } catch (e) {
    if (e?.name === 'AbortError') {
      errorText.value = '已手动停止'
    } else if (e?.status === 404 || e?.code === 10004) {
      // 用状态码判，不用字符串匹配（sse.js 会把 status / code 挂出来）
      errorText.value = 'POST /api/ai/chat 尚未实现（后端返回 404）'
    } else if (e?.status === 401) {
      errorText.value = '登录已过期，请重新登录后再问'
    } else {
      errorText.value = e?.displayMessage || e?.message || '问答失败'
    }
  } finally {
    sending.value = false
    controller = null
  }
}

function stop() {
  controller?.abort()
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
      <el-input
        v-model="kbIds"
        placeholder="限定知识库 ID，逗号分隔，留空=全部可见"
        style="width: 320px"
      />
    </div>

    <div class="not-implemented">
      <code>POST /api/ai/chat</code>（SSE 流式）尚未实现，且它依赖的 <code>kb-ai</code>
      （Python AI 服务）目录还没建。现在点发送只会拿到 404。前端这一页是按文档 3.6.5 的事件协议
      （<code>start</code> / <code>stage</code> / <code>retrieval</code> / <code>delta</code> /
      <code>citation</code> / <code>done</code> / <code>error</code>）写好的，接口上线即可直接用。
    </div>

    <div ref="outputRef" class="output">
      <div v-if="!hasOutput && !errorText" class="placeholder muted">
        这里会显示答案。没有输出的时候，说明后端接口还没实现。
      </div>

      <div v-if="stages.length" class="stages">
        <el-tag v-for="(s, i) in stages" :key="i" size="small" type="info" effect="plain">
          {{ s }}
        </el-tag>
      </div>

      <div v-if="retrieval.length" class="block">
        <div class="block-title">召回片段（{{ retrieval.length }}）</div>
        <div v-for="(seg, i) in retrieval" :key="i" class="segment">
          <span class="score">{{ seg.score != null ? Number(seg.score).toFixed(3) : '-' }}</span>
          <span>{{ seg.content || seg.text }}</span>
        </div>
      </div>

      <div v-if="answer" class="answer">{{ answer }}</div>

      <div v-if="citations.length" class="block">
        <div class="block-title">引用来源</div>
        <ol class="citations">
          <li v-for="(c, i) in citations" :key="i">
            {{ c.docName || c.documentName || '文档' }}
            <span v-if="c.segmentId" class="muted">#{{ c.segmentId }}</span>
          </li>
        </ol>
      </div>

      <el-alert
        v-if="errorText"
        type="error"
        show-icon
        :closable="false"
        :title="errorText"
        style="margin-top: 12px"
      />

      <div v-if="rejected" class="muted" style="margin-top: 8px">
        未找到相关依据（业务码 40003，属于正常判断，不是故障）
      </div>

      <div v-if="latencyMs != null || traceId" class="foot muted">
        <span v-if="latencyMs != null">耗时 {{ latencyMs }} ms</span>
        <span class="mono">traceId {{ traceId }}</span>
      </div>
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
