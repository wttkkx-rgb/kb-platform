<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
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
const errorMessage = ref('')
/** 后端返回的 { mode, content, truncated, fileType, size, ... } */
const preview = ref(null)
/** PDF 的 Blob URL；关弹窗/换文档时必须 revoke，否则整份文件会一直占着内存 */
const pdfUrl = ref('')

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
  revokePdf()
  preview.value = null
  errorMessage.value = ''
  if (!props.doc) return

  loading.value = true
  try {
    const data = await docApi.preview(props.doc.id)
    preview.value = data
    if (data?.mode === 'pdf') {
      // 下载接口要 `responseType: 'blob'` + 手动造 URL：window.open 带不上 JWT。
      const blob = await docApi.download(props.doc.id)
      pdfUrl.value = URL.createObjectURL(blob)
    }
  } catch (e) {
    // HTTP 错误由 http.js 弹过 toast（并把后端原文补进 displayMessage），
    // 这里只把同样的文案留在弹窗里，方便用户对照着点「下载原文」。
    errorMessage.value = e?.displayMessage || e?.message || '预览失败，请下载查看'
  } finally {
    loading.value = false
  }
}

// 打开时加载；同一个弹窗里换了一条文档也要重新拉。
// 关闭时立刻释放 PDF 的 Blob URL —— destroy-on-close 只销毁 DOM，
// URL 还挂在 window 上，一份几十 MB 的 PDF 会一直占内存到组件卸载。
watch(
  () => [props.modelValue, props.doc?.id],
  ([open]) => {
    if (open) load()
    else revokePdf()
  },
)

onBeforeUnmount(revokePdf)

async function onDownload() {
  if (!props.doc || downloading.value) return
  downloading.value = true
  try {
    const blob = await docApi.download(props.doc.id)
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = props.doc.fileName || props.doc.title || 'download'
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

    <div v-loading="loading" class="preview-body">
      <el-alert
        v-if="errorMessage"
        class="preview-alert"
        type="error"
        :closable="false"
        show-icon
        :title="errorMessage"
      >
        <template #default>可以先下载原文，用本机软件打开。</template>
      </el-alert>

      <template v-else-if="preview">
        <el-alert
          v-if="preview.truncated"
          class="preview-alert"
          type="warning"
          :closable="false"
          show-icon
          title="内容较长，这里只显示前 20 万字符；完整内容请点「下载原文」"
        />

        <pre v-if="preview.mode === 'text'" class="preview-text">{{ preview.content || '（没有可显示的文本内容）' }}</pre>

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
  padding-right: 24px;
}

.preview-title {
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
  background: var(--el-fill-color-lighter, #fafafa);
  border: 1px solid var(--el-border-color-lighter, #ebeef5);
  border-radius: 4px;
  font-family: inherit;
  font-size: 13px;
  line-height: 1.8;
  white-space: pre-wrap;
  word-break: break-word;
}

.preview-pdf {
  display: block;
  width: 100%;
  height: 70vh;
  border: 1px solid var(--el-border-color-lighter, #ebeef5);
  border-radius: 4px;
  background: #fff;
}
</style>