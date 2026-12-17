<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import MarkdownIt from 'markdown-it'
import { ElMessage } from 'element-plus'
import { docApi } from '@/api'

/**
 * 文档在线预览对话框（§3.5.12，2026-10-25 新增）。
 *
 * ★ **不是"再做一个下载"**：后端把 txt / md / docx 的正文抽好直接回 JSON，
 *   PDF 只回 `mode=pdf` 标记 —— 这里再用下载接口的字节造 Blob URL 交给浏览器
 *   自带的 PDF 阅读器。两条路的权限判定都在后端（`requireRead`），前端不做判断。
 *
 * ★ **必须处理 `truncated`**：后端最多回 20 万字符，静默截断会让用户以为
 *   "文档就这么多"。这里用一条 warning 明说，并保留「下载原文」。
 *
 * ★ **不支持的类型不硬渲染**：`mode=unsupported` 给「下载查看」，
 *   而不是显示一片空白或乱码。
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  doc: { type: Object, default: null },
})
const emit = defineEmits(['update:modelValue'])

const loading = ref(false)
const downloading = ref(false)
const copying = ref(false)
const errorMessage = ref('')
/** 后端返回的 { mode, content, truncated, fileType, size, ... } */
const preview = ref(null)
/** PDF 的 Blob URL；关弹窗/换文档时必须 revoke，否则整份文件会一直占着内存 */
const pdfUrl = ref('')
/** Markdown 默认渲染；切成源码看原始标记（表格/标题在源码下才看得出写错没有） */
const showSource = ref(false)
let previewVersion = 0

/**
 * Markdown 渲染。
 *
 * ★ `html: false` 是安全边界，不是样式选项：文档正文来自用户上传，
 *   允许内联 HTML 就等于允许 `<script>` / `onerror=` 进 `v-html`。
 *   markdown-it 自己会转义 HTML，并拒掉 `javascript:` 链接。
 * ★ 链接一律新窗口打开 —— 弹窗里把整个应用导航走，用户会以为预览坏了。
 */
const md = new MarkdownIt({ html: false, linkify: true, breaks: false })
const renderLinkOpen = md.renderer.rules.link_open
md.renderer.rules.link_open = (tokens, idx, options, env, self) => {
  tokens[idx].attrSet('target', '_blank')
  tokens[idx].attrSet('rel', 'noopener noreferrer')
  return renderLinkOpen
    ? renderLinkOpen(tokens, idx, options, env, self)
    : self.renderToken(tokens, idx, options)
}

const isMarkdown = computed(
  () => preview.value?.mode === 'text' && preview.value?.fileType === 'md',
)
const renderedMarkdown = computed(() =>
  isMarkdown.value ? md.render(preview.value?.content || '') : '',
)

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v),
})

const title = computed(() => props.doc?.title || props.doc?.fileName || '文档预览')

function revokePdf() {
  if (pdfUrl.value) {
    URL.revokeObjectURL(pdfUrl.value)
    pdfUrl.value = ''
  }
}

function sizeText(bytes) {
  if (bytes == null) return '—'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(2)} MB`
}

async function load() {
  const version = ++previewVersion
  const docId = props.doc?.id
  const isCurrent = () => version === previewVersion && props.modelValue
    && String(props.doc?.id) === String(docId)
  revokePdf()
  preview.value = null
  errorMessage.value = ''
  showSource.value = false
  if (docId == null) return

  loading.value = true
  try {
    const data = await docApi.preview(docId)
    // 用户可能已关闭预览或切到另一份引用，旧响应不能覆盖当前文档。
    if (!isCurrent()) return
    preview.value = data
    if (data?.mode === 'pdf') {
      // 下载接口要 `responseType: 'blob'` + 手动造 URL：window.open 带不上 JWT。
      const blob = await docApi.download(docId)
      if (!isCurrent()) return
      pdfUrl.value = URL.createObjectURL(blob)
    }
  } catch (e) {
    // HTTP 错误由 http.js 弹过 toast（并把后端原文补进 displayMessage），
    // 这里只把同样的文案留在弹窗里，方便用户对照着点「下载原文」。
    if (isCurrent()) errorMessage.value = e?.displayMessage || e?.message || '预览失败，请下载查看'
  } finally {
    if (isCurrent()) loading.value = false
  }
}

// 打开时加载；同一个弹窗里换了一条文档也要重新拉。
// 关闭时立刻释放 PDF 的 Blob URL —— destroy-on-close 只销毁 DOM，
// URL 还挂在 window 上，一份几十 MB 的 PDF 会一直占内存到组件卸载。
watch(
  () => [props.modelValue, props.doc?.id],
  ([open]) => {
    if (open) load()
    else {
      ++previewVersion
      revokePdf()
    }
  },
)

onBeforeUnmount(() => {
  ++previewVersion
  revokePdf()
})

async function onDownload() {
  if (!props.doc || downloading.value) return
  // 下载期间可能已切换引用；文件内容与名称都固定为点击时的文档。
  const docId = props.doc.id
  const fileName = preview.value?.fileName || props.doc.fileName || props.doc.title || 'download'
  downloading.value = true
  try {
    const blob = await docApi.download(docId)
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = fileName
    document.body.appendChild(a)
    a.click()
    a.remove()
    // 立刻 revoke 会让部分浏览器在真正开始读之前就失效，推到下一轮事件循环。
    setTimeout(() => URL.revokeObjectURL(url), 0)
  } catch {
    // docApi.download 内部已经弹过错误提示
  } finally {
    downloading.value = false
  }
}

/** 复制走兜底：headless / 非安全上下文里 clipboard 可能直接抛错 */
function fallbackCopy(text) {
  const ta = document.createElement('textarea')
  ta.value = text
  ta.setAttribute('readonly', '')
  ta.style.position = 'fixed'
  ta.style.top = '-9999px'
  ta.style.opacity = '0'
  document.body.appendChild(ta)
  ta.select()
  let ok = false
  try {
    ok = document.execCommand('copy')
  } catch {
    ok = false
  }
  ta.remove()
  return ok
}

async function onCopy() {
  const text = preview.value?.content || ''
  if (!text) return
  copying.value = true
  try {
    if (navigator.clipboard?.writeText) {
      try {
        await navigator.clipboard.writeText(text)
      } catch {
        if (!fallbackCopy(text)) throw new Error('copy failed')
      }
    } else if (!fallbackCopy(text)) {
      throw new Error('copy failed')
    }
    ElMessage.success('已复制全文')
  } catch {
    ElMessage.error('复制失败，请切到「源码」手动选择')
  } finally {
    copying.value = false
  }
}

/** PDF 的新窗口地址就是那个 Blob URL（同一页面里仍受 JWT 保护，没有裸链接外泄） */
function openPdf() {
  if (pdfUrl.value) window.open(pdfUrl.value, '_blank', 'noopener,noreferrer')
}
</script>

<template>
  <el-dialog
    v-model="visible"
    class="doc-preview-dialog"
    width="min(1000px, 94vw)"
    top="4vh"
    destroy-on-close
    append-to-body
  >
    <template #header>
      <div class="preview-head">
        <span class="preview-title" :title="title">{{ title }}</span>
        <el-tag v-if="doc?.fileType" size="small" effect="plain">{{ doc.fileType }}</el-tag>
        <span class="muted preview-meta">
          {{ doc?.fileName || '' }}
          <template v-if="preview?.size != null"> · {{ sizeText(preview.size) }}</template>
        </span>
      </div>
    </template>

    <div v-loading="loading" element-loading-text="正在读取文档…" class="preview-body">
      <el-alert
        v-if="errorMessage"
        class="preview-alert"
        type="error"
        :closable="false"
        show-icon
        :title="errorMessage"
      >
        <template #default>
          <div class="preview-error">
            <span>可以先下载原文，用本机软件打开。</span>
            <el-button size="small" text type="primary" data-test="preview-retry" @click="load">
              重试
            </el-button>
          </div>
        </template>
      </el-alert>

      <template v-else-if="preview">
        <div v-if="preview.mode !== 'unsupported'" class="preview-tools">
          <el-button-group v-if="isMarkdown" data-test="preview-mode-toggle">
            <el-button size="small" :type="!showSource ? 'primary' : ''" @click="showSource = false">
              预览
            </el-button>
            <el-button size="small" :type="showSource ? 'primary' : ''" @click="showSource = true">
              源码
            </el-button>
          </el-button-group>
          <span v-if="preview.mode === 'text'" class="muted">
            {{ (preview.content || '').length }} 字符
          </span>
          <el-button
            v-if="preview.mode === 'text'"
            size="small"
            text
            :loading="copying"
            data-test="preview-copy"
            @click="onCopy"
          >
            复制全文
          </el-button>
          <el-button
            v-if="preview.mode === 'pdf' && pdfUrl"
            size="small"
            text
            data-test="preview-pdf-open"
            @click="openPdf"
          >
            新窗口打开
          </el-button>
        </div>

        <el-alert
          v-if="preview.truncated"
          class="preview-alert"
          type="warning"
          :closable="false"
          show-icon
          title="内容较长，这里只显示前 20 万字符；完整内容请点「下载原文」"
        />

        <!-- Markdown：默认渲染；切「源码」看原始标记。两个分支都只吃纯文本，不执行 HTML。 -->
        <div
          v-if="preview.mode === 'text' && isMarkdown && !showSource"
          class="preview-markdown"
          data-test="preview-markdown"
          v-html="renderedMarkdown"
        />

        <pre
          v-else-if="preview.mode === 'text'"
          class="preview-text"
          :data-test="isMarkdown ? 'preview-source' : 'preview-text'"
        >{{ preview.content || '（没有可显示的文本内容）' }}</pre>

        <iframe
          v-else-if="preview.mode === 'pdf' && pdfUrl"
          class="preview-pdf"
          :src="pdfUrl"
          title="PDF 预览"
        />

        <el-empty
          v-else-if="preview.mode === 'pdf'"
          description="PDF 加载失败，请下载原文查看"
        />
        <el-empty
          v-else-if="preview.mode === 'unsupported'"
          description="该格式暂不支持在线预览，请下载原文查看"
        />
        <el-empty v-else description="预览内容加载失败，请下载原文查看" />
      </template>
    </div>

    <template #footer>
      <el-button class="btn-preview-download" :loading="downloading" @click="onDownload">
        下载原文
      </el-button>
      <el-button type="primary" @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.preview-head {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex-wrap: wrap;
  padding-right: 24px;
}

.preview-title {
  min-width: 0;
  max-width: 100%;
  font-size: 16px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.preview-meta {
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.preview-body {
  min-height: 240px;
}

.preview-alert {
  margin-bottom: 10px;
}

.preview-tools {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 12px;
  padding: 8px 12px;
  border: 1px solid var(--line-soft);
  border-radius: var(--radius);
  background: var(--paper-soft);
  min-height: 24px;
}

.preview-tools .muted {
  font-size: 12px;
}

.preview-error {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

/*
 * 文本预览：`pre-wrap` 保留源文件里的换行，同时让超长行自动折行 ——
 * 纯文本里一行几千字很常见，不折行会横向撑出一条滚动条。
 */
.preview-text {
  margin: 0;
  padding: 14px 16px;
  height: 62vh;
  overflow: auto;
  box-sizing: border-box;
  background: var(--paper-soft);
  border: 1px solid var(--line-soft);
  border-radius: var(--radius);
  font-family: inherit;
  font-size: 13px;
  line-height: 1.8;
  white-space: pre-wrap;
  word-break: break-word;
}

/* Markdown 渲染区：只做"能舒服地读"，不追求和编辑器像素一致 */
.preview-markdown {
  height: 62vh;
  overflow: auto;
  box-sizing: border-box;
  padding: 18px 22px;
  background: var(--surface-strong);
  border: 1px solid var(--line-soft);
  border-radius: var(--radius);
  font-size: 14px;
  line-height: 1.75;
  color: var(--el-text-color-primary, var(--ink));
  overflow-wrap: break-word;
}

.preview-markdown :deep(h1),
.preview-markdown :deep(h2),
.preview-markdown :deep(h3),
.preview-markdown :deep(h4) {
  margin: 18px 0 10px;
  line-height: 1.35;
  font-weight: 600;
}

.preview-markdown :deep(h1) {
  margin-top: 0;
  font-size: 22px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--el-border-color-lighter, var(--line-soft));
}

.preview-markdown :deep(h2) {
  font-size: 18px;
}

.preview-markdown :deep(h3) {
  font-size: 16px;
}

.preview-markdown :deep(p) {
  margin: 10px 0;
}

.preview-markdown :deep(ul),
.preview-markdown :deep(ol) {
  margin: 10px 0;
  padding-left: 24px;
}

.preview-markdown :deep(li) {
  margin: 4px 0;
}

.preview-markdown :deep(blockquote) {
  margin: 12px 0;
  padding: 10px 14px;
  border: 1px solid var(--pine-border);
  border-radius: var(--radius);
  background: var(--pine-soft);
  color: var(--ink-2);
}

.preview-markdown :deep(table) {
  width: 100%;
  margin: 12px 0;
  border-collapse: collapse;
  font-size: 13px;
}

.preview-markdown :deep(th),
.preview-markdown :deep(td) {
  padding: 6px 10px;
  border: 1px solid var(--el-border-color-lighter, var(--line-soft));
  text-align: left;
  vertical-align: top;
}

.preview-markdown :deep(th) {
  background: var(--el-fill-color-light, var(--paper-soft));
  font-weight: 600;
}

.preview-markdown :deep(code) {
  padding: 1px 5px;
  border-radius: var(--radius);
  background: var(--paper-soft);
  font-family: var(--font-mono);
  font-size: 12.5px;
}

.preview-markdown :deep(pre) {
  margin: 12px 0;
  padding: 12px 14px;
  overflow: auto;
  border-radius: var(--radius);
  background: var(--paper-soft);
  line-height: 1.6;
}

.preview-markdown :deep(pre code) {
  padding: 0;
  border: 0;
  background: transparent;
}

.preview-markdown :deep(hr) {
  margin: 18px 0;
  border: 0;
  border-top: 1px solid var(--el-border-color-lighter, var(--line-soft));
}

.preview-markdown :deep(a) {
  color: var(--el-color-primary, var(--pine));
  text-decoration: none;
}

.preview-markdown :deep(a:hover) {
  text-decoration: underline;
}

.preview-markdown :deep(img) {
  max-width: 100%;
}

.preview-pdf {
  display: block;
  width: 100%;
  height: 70vh;
  border: 1px solid var(--line-soft);
  border-radius: var(--radius);
  background: var(--surface-strong);
}

@media (max-width: 640px) {
  .preview-text,
  .preview-markdown {
    padding: 14px;
    height: 54dvh;
  }

  .preview-pdf {
    height: 58dvh;
  }

  .preview-meta {
    width: 100%;
  }
}
</style>
