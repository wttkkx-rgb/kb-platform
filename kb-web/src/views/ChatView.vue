<script setup>
import { computed, nextTick, ref } from 'vue'
import { chatStream } from '@/api/sse'
import { newTraceId } from '@/utils/trace'

/**
 * 智能问答。走 `POST /api/ai/chat` 的 SSE 流（文档 3.6.5）。
 *
 * 后端 `AiProxyController → ChatStreamService` 已实现（2026-10-16），kb-ai 侧 2026-10-17
 * 接上了大模型实现类，所以这一页现在是能真答的 —— 前提是**模型配好了**：
 * 要么管理员配了系统级 `KB_AI_LLM_*`，要么自己在「我的 AI 设置」里填了 Key
 * （后者由 Java 出站时挂 `X-Ai-*` 头代传，待定项 ⑬ 的方案 A）。
 *
 * 两个"看起来成功、其实什么也没有"的分支在这一页要显式处理掉：
 * ① 没配模型 → 有召回的那一轮是**流内 `error(40002)`**（已输出的正文要保留）；
 * ② 没配 Key 且密文解不开 → 是 **HTTP 200 + JSON 的 40006**，不是流。
 *    后者由 `sse.js` 按 Content-Type 挡下来，这里把它翻成"去设置里填 Key"。
 */

const question = ref('')
const kbIds = ref('')
const sending = ref(false)

//: 刚发送出去的问题原文。输入框是"发送即清空"，所以这一轮问的什么
// 由它兜着显示在答案区顶部 —— 否则问题清空后用户看不到自己问了什么。
const asked = ref('')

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
  () => asked.value || answer.value || stages.value.length || citations.value.length || retrieval.value.length,
)

async function send() {
  const q = question.value.trim()
  if (!q || sending.value) return

  // 点发送立即清空输入框（用户明确要的行为）。问题文本已拿进 q，后面全部用 q；
  // 同时把问题记进 `asked` 显示在答案区顶部，输入框空了问题也不"消失"。
  question.value = ''
  asked.value = q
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
    // `auto` = 让服务端挑（待定项 ⑮ 的方案 B：有 embedding 走 hybrid、没有走 bm25）。
    // **不要写死 hybrid**：本机没接 embedding 时它会 503（`embedding_not_configured`），
    // 表现是"每次提问都失败"，而这个失败跟问题本身无关。
    retrievalMode: 'auto',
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
    } else if (e?.code === 40006) {
      // 没配 Key、或配了但那串密文解不开（服务端主密钥换过）。两种情况的动作一样：
      // 去设置里重填一遍。它是一条 **HTTP 200 + JSON**，不是流 —— 由 sse.js 按
      // Content-Type 拦下来；拦不住的话界面会是静默空白，没有任何提示
      errorText.value = `${e?.displayMessage || '尚未配置 API Key'}（可在「我的 AI 设置」里填写）`
    } else if (e?.status === 401) {
      errorText.value = '登录已过期，请重新登录后再问'
    } else if (e?.status === 404 && e?.code === 10004) {
      errorText.value = '会话不存在（可能已在别的标签页被删掉了）'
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

    <div ref="outputRef" class="output">
      <div v-if="!hasOutput && !errorText" class="placeholder muted">
        这里会显示答案。没有召回到任何片段时，后端会直接回一句「未找到相关依据」。
      </div>

      <div v-if="asked" class="block">
        <div class="block-title">我的问题</div>
        <div class="question-text">{{ asked }}</div>
      </div>

      <div v-if="stages.length" class="stages">
        <el-tag v-for="(s, i) in stages" :key="i" size="small" type="info" effect="plain">
          {{ s }}
        </el-tag>
      </div>

      <div v-if="retrieval.length" class="block">
        <div class="block-title">召回片段（{{ retrieval.length }}）</div>
        <!-- `retrieval` 事件**刻意不带切片正文**（kb-ai 侧写死的：正文只经 citation 的
             snippet 出去一次，见 app/chat/pipeline.py 的 _retrieval_item）。
             所以这里显示的是"召回了哪几段"，不是内容本身 -->
        <div v-for="(seg, i) in retrieval" :key="i" class="segment">
          <span class="score">{{ seg.score != null ? Number(seg.score).toFixed(3) : '-' }}</span>
          <span>
            {{ seg.docTitle || seg.docId }}
            <span v-if="seg.headingPath" class="muted">· {{ seg.headingPath }}</span>
            <span v-if="seg.pageNo" class="muted">· 第 {{ seg.pageNo }} 页</span>
          </span>
        </div>
      </div>

      <div v-if="answer" class="answer">{{ answer }}</div>

      <div v-if="citations.length" class="block">
        <div class="block-title">引用来源</div>
        <ol class="citations">
          <!-- 字段名按 §3.6.5 的 citation 契约：index / docId / docTitle / headingPath /
               pageNo / segmentId / snippet。原先这里读的是 docName / documentName，
               那两个键**契约里不存在**，于是永远显示兜底的「文档」 -->
          <li v-for="(c, i) in citations" :key="c.index ?? i">
            {{ c.docTitle || c.docId || '文档' }}
            <span v-if="c.headingPath" class="muted">· {{ c.headingPath }}</span>
            <span v-if="c.pageNo" class="muted">· 第 {{ c.pageNo }} 页</span>
            <div v-if="c.snippet" class="muted snippet">{{ c.snippet }}</div>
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

.answer,
.question-text {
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
