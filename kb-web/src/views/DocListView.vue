<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { docApi, kbApi } from '@/api'
import DocUploadDialog from '@/components/DocUploadDialog.vue'
import DocPreviewDialog from '@/components/DocPreviewDialog.vue'
import { formatTime, useNarrowScreen } from '@/utils/format'

const route = useRoute()
const router = useRouter()

const kbs = ref([])
const kbsTruncated = ref(false)

async function loadKbs() {
  try {
    const page = await kbApi.page({ pageNum: 1, pageSize: 100 })
    kbs.value = page?.list || []
    kbsTruncated.value = (page?.total || 0) > kbs.value.length
  } catch {
    kbs.value = []
  }
}

function permOf(kbId) {
  const k = kbs.value.find((x) => String(x.id) === String(kbId))
  return k?.myPermLevel || ''
}

function canWrite(kbId) {
  const p = permOf(kbId)
  return p === 'WRITE' || p === 'MANAGE'
}

const loading = ref(false)
const rows = ref([])
const total = ref(0)
const errorMessage = ref('')

const query = reactive({
  kbId: typeof route.query.kbId === 'string' ? route.query.kbId : '',
  status: '',
  keyword: '',
  pageNum: 1,
  pageSize: 10,
})

const STATUS_META = {
  PENDING: { text: '排队中', type: 'info' },
  PARSING: { text: '解析中', type: 'warning', pulsing: true },
  EMBEDDING: { text: '向量化中', type: 'warning', pulsing: true },
  READY: { text: '已就绪', type: 'success' },
  FAILED: { text: '失败', type: 'danger' },
}

const TERMINAL = new Set(['READY', 'FAILED'])

async function load() {
  loading.value = true
  errorMessage.value = ''
  try {
    const page = await docApi.page({
      kbId: query.kbId || undefined,
      status: query.status || undefined,
      keyword: query.keyword || undefined,
      pageNum: query.pageNum,
      pageSize: query.pageSize,
    })
    rows.value = page?.list || []
    total.value = page?.total || 0
    rows.value.forEach((r) => {
      if (!TERMINAL.has(r.status)) startPolling(String(r.id))
    })
  } catch (e) {
    rows.value = []
    total.value = 0
    errorMessage.value = e?.displayMessage || e?.message || '加载失败'
  } finally {
    loading.value = false
  }
}

function onSearch() {
  query.pageNum = 1
  load()
}

function onKbChange() {
  router.replace({ query: { ...route.query, kbId: query.kbId || undefined } })
  query.pageNum = 1
  load()
}

function onReset() {
  query.kbId = ''
  query.status = ''
  query.keyword = ''
  query.pageNum = 1
  router.replace({ query: { ...route.query, kbId: undefined } })
  load()
}

async function afterMutate(removedOne = false) {
  if (removedOne && rows.value.length === 1 && query.pageNum > 1) query.pageNum -= 1
  await load()
}

const timers = new Map()

function startPolling(docId) {
  if (timers.has(docId)) return
  timers.set(docId, setInterval(() => tick(docId), 2000))
}

function stopPolling(docId) {
  const t = timers.get(docId)
  if (t) clearInterval(t)
  timers.delete(docId)
}

async function tick(docId) {
  try {
    const s = await docApi.status(docId)
    const row = rows.value.find((r) => String(r.id) === docId)
    if (row) {
      row.status = s.status
      row.chunkCount = s.chunkCount
      row.errorMessage = s.errorMessage
    }
    if (s.finished) stopPolling(docId)
  } catch {
    stopPolling(docId)
  }
}

onBeforeUnmount(() => {
  timers.forEach((t) => clearInterval(t))
  timers.clear()
})

const uploadVisible = ref(false)
const isNarrow = useNarrowScreen(640)
const writableKbs = computed(() => kbs.value.filter((k) => canWrite(k.id)))

const uploadTarget = computed(() => {
  if (!query.kbId || !canWrite(query.kbId)) return { id: '', name: '' }
  const k = kbs.value.find((x) => String(x.id) === String(query.kbId))
  return { id: String(query.kbId), name: k?.name || '' }
})

function onUploaded(ids) {
  query.pageNum = 1
  load().then(() => (ids || []).forEach((id) => startPolling(id)))
}

const previewVisible = ref(false)
const previewDoc = ref(null)

function openPreview(row) {
  previewDoc.value = row
  previewVisible.value = true
}

const downloading = reactive(new Set())

async function onDownload(row) {
  const id = String(row.id)
  if (downloading.has(id)) return
  downloading.add(id)
  try {
    const blob = await docApi.download(id)
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = row.fileName || row.title || 'download'
    document.body.appendChild(a)
    a.click()
    a.remove()
    setTimeout(() => URL.revokeObjectURL(url), 0)
  } catch {
    // http.js 已提示
  } finally {
    downloading.delete(id)
  }
}

async function onReindex(row) {
  const name = row.title || row.fileName || row.id
  try {
    await ElMessageBox.confirm(
      `重建「${name}」的索引？会重新下载源文件、解析并重新向量化，` +
        '期间显示为「排队中」，完成后旧版的引用会失效。',
      '重建索引',
      {
        type: 'warning',
        confirmButtonText: '重建',
        cancelButtonText: '取消',
        customClass: 'doc-reindex-confirm',
      },
    )
  } catch {
    return
  }

  try {
    await docApi.reindex(row.id)
    stopPolling(String(row.id))
    ElMessage.success('已提交重建，稍后自动刷新状态')
    await load()
  } catch {
    // http.js 已提示
  }
}

async function onDelete(row) {
  const name = row.title || row.fileName || row.id
  try {
    await ElMessageBox.confirm(
      `删除「${name}」？元数据与磁盘上的原始文件都会被清掉，` +
        'Python 侧的切片与向量索引也会一并清理（清理失败会记入后端日志）。',
      '删除文档',
      {
        type: 'warning',
        confirmButtonText: '删除',
        cancelButtonText: '取消',
        customClass: 'doc-delete-confirm',
      },
    )
  } catch {
    return
  }

  try {
    await docApi.remove(row.id)
    stopPolling(String(row.id))
    ElMessage.success('已删除')
    await afterMutate(true)
  } catch {
    // http.js 已提示
  }
}

function formatSize(bytes) {
  if (bytes == null) return '—'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

function statusMeta(s) {
  return STATUS_META[s] || { text: s || '—', type: 'info' }
}

function typeClass(type) {
  const t = String(type || '').toLowerCase()
  if (t === 'pdf' || t === 'docx' || t === 'md' || t === 'markdown' || t === 'txt') {
    return `is-${t}`
  }
  return ''
}

onMounted(async () => {
  await loadKbs()
  await load()
})
</script>

<template>
  <div class="doc-view">
    <div class="toolbar">
      <div class="title-group">
        <h1 class="title">文档</h1>
        <span class="page-count">{{ total }} 篇</span>
      </div>
      <div class="spacer" />

      <div class="toolbar-filters">
        <el-select
          v-model="query.kbId"
          class="doc-kb-select"
          placeholder="全部知识库"
          style="width: 196px"
          @change="onKbChange"
        >
          <el-option label="全部知识库" value="" />
          <el-option
            v-for="k in kbs"
            :key="k.id"
            :label="k.name"
            :value="String(k.id)"
          />
        </el-select>

        <el-select
          v-model="query.status"
          class="doc-status-select"
          clearable
          placeholder="全部状态"
          style="width: 126px"
          @change="onSearch"
        >
          <el-option
            v-for="(m, k) in STATUS_META"
            :key="k"
            :label="m.text"
            :value="k"
          />
        </el-select>

        <el-input
          v-model="query.keyword"
          class="doc-keyword"
          placeholder="按标题搜索"
          prefix-icon="Search"
          clearable
          style="width: 185px"
          @keyup.enter="onSearch"
        />
        <el-button class="btn-search-doc" @click="onSearch">查询</el-button>
        <el-button class="btn-reset-doc" @click="onReset">重置</el-button>

        <el-button
          type="primary"
          class="btn-upload-doc"
          :disabled="!writableKbs.length"
          :title="
            !writableKbs.length
              ? '当前没有可上传的知识库（需要编辑或管理权限）'
              : query.kbId && !canWrite(query.kbId)
                ? '当前筛选的知识库仅有只读权限，点击后可选择其他有权限的库上传'
                : ''
          "
          @click="uploadVisible = true"
        >
          <el-icon><Upload /></el-icon>
          <span>上传文档</span>
        </el-button>
      </div>
    </div>

    <p class="page-lede">
      点击文档标题可在线预览正文，支持按知识库与状态筛选。
    </p>

    <el-alert
      v-if="errorMessage"
      type="error"
      show-icon
      :closable="false"
      :title="errorMessage"
      style="margin-bottom: 14px"
    />

    <div class="page-card">
      <el-table
        v-loading="loading"
        class="doc-table"
        :data="rows"
        size="default"
        empty-text="还没有文档。选一个你有写权限的知识库上传。"
      >
        <el-table-column label="标题 / 文件名" min-width="210">
          <template #default="{ row }">
            <div class="doc-title">
              <button
                type="button"
                class="doc-link"
                :title="`在线预览「${row.title || row.fileName || ''}」`"
                @click="openPreview(row)"
              >
                <span class="doc-link-text">{{ row.title || row.fileName || '—' }}</span>
                <el-icon class="doc-preview-hint" aria-hidden="true"><View /></el-icon>
              </button>
            </div>
            <div v-if="row.title && row.fileName && row.title !== row.fileName" class="doc-file muted">
              {{ row.fileName }}
            </div>
            <div class="doc-mobile-meta muted">
              <span>{{ row.kbName || '（库已删除）' }}</span>
              <span>· {{ statusMeta(row.status).text }}</span>
              <span>· {{ formatSize(row.fileSize) }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="知识库" min-width="148" show-overflow-tooltip>
          <template #default="{ row }">
            <span :class="{ muted: !row.kbName }">{{ row.kbName || '（库已删除）' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="68">
          <template #default="{ row }">
            <span class="kb-type-pill" :class="typeClass(row.fileType)">{{ row.fileType || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="大小" width="70">
          <template #default="{ row }"><span class="mono-num">{{ formatSize(row.fileSize) }}</span></template>
        </el-table-column>
        <el-table-column label="状态" width="88">
          <template #default="{ row }">
            <el-tooltip
              v-if="row.status === 'FAILED' && row.errorMessage"
              :content="row.errorMessage"
              placement="top"
            >
              <el-tag :type="statusMeta(row.status).type" size="small">
                {{ statusMeta(row.status).text }}
              </el-tag>
            </el-tooltip>
            <el-tag v-else :type="statusMeta(row.status).type" size="small" class="status-tag">
              <i v-if="statusMeta(row.status).pulsing" class="pulse-dot" aria-hidden="true" />
              <span>{{ statusMeta(row.status).text }}</span>
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="chunkCount" label="切片" width="56">
          <template #default="{ row }">
            <span class="mono-num">{{ row.chunkCount ?? 0 }}</span>
          </template>
        </el-table-column>
        <el-table-column label="上传人" width="104" show-overflow-tooltip>
          <template #default="{ row }">
            <span :class="{ muted: !(row.uploadedByName || row.uploaderName) }">
              {{ row.uploadedByName || row.uploaderName || '—' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="上传时间" width="160">
          <template #default="{ row }"><span class="mono-num time-cell">{{ formatTime(row.createdAt) }}</span></template>
        </el-table-column>
        <el-table-column label="操作" :width="isNarrow ? 150 : 176" :fixed="isNarrow ? false : 'right'">
          <template #default="{ row }">
            <div class="doc-row-actions">
              <el-button
                link
                type="primary"
                class="btn-doc-download"
                :loading="downloading.has(String(row.id))"
                @click="onDownload(row)"
              >
                下载
              </el-button>
              <el-button
                v-if="canWrite(row.kbId) && (row.status === 'READY' || row.status === 'FAILED')"
                link
                type="primary"
                class="btn-doc-reindex"
                @click="onReindex(row)"
              >
                重建索引
              </el-button>
              <el-button
                v-if="canWrite(row.kbId)"
                link
                type="danger"
                class="btn-doc-delete"
                @click="onDelete(row)"
              >
                删除
              </el-button>
              <span v-else-if="!canWrite(row.kbId)" class="perm-readonly muted" title="需要该库的编辑或管理权限才能操作">
                只读
              </span>
            </div>
          </template>
        </el-table-column>
      </el-table>

      <el-pagination
        class="pager"
        background
        layout="total, sizes, prev, pager, next, jumper"
        :total="total"
        :current-page="query.pageNum"
        :page-size="query.pageSize"
        :page-sizes="[10, 20, 50, 100]"
        @current-change="(v) => { query.pageNum = v; load() }"
        @size-change="(v) => { query.pageSize = v; query.pageNum = 1; load() }"
      />

      <div class="notes">
        <p>
          上传、重建索引与删除仅对拥有<b>写权限</b>的知识库开放。
        </p>
        <p v-if="kbsTruncated">
          知识库筛选最多列出前 100 个，可在「知识库」页直接进入目标文档列表。
        </p>
      </div>
    </div>

    <DocUploadDialog
      v-model="uploadVisible"
      :kb-id="uploadTarget.id"
      :kb-name="uploadTarget.name"
      :kbs="writableKbs"
      @uploaded="onUploaded"
    />

    <DocPreviewDialog v-model="previewVisible" :doc="previewDoc" />
  </div>
</template>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: 10px 14px;
  margin-bottom: 10px;
  flex-wrap: wrap;
}

.title-group {
  display: flex;
  align-items: center;
  gap: 10px;
}

.toolbar-filters {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.toolbar-filters > .el-button + .el-button {
  margin-left: 0;
}

.title {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 24px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -0.02em;
}

.spacer {
  flex: 1;
}

.page-lede {
  max-width: 65ch;
  margin: 0 0 18px;
  color: var(--ink-3);
  font-size: 13.5px;
  line-height: 1.75;
}

.pager {
  margin: 0;
  padding: 14px 18px;
  border-top: 1px solid var(--line-soft);
  justify-content: flex-end;
}

.doc-title {
  overflow: hidden;
  color: var(--ink);
  font-size: 13.5px;
  line-height: 1.5;
}

.doc-link {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
  min-height: 28px;
  padding: 2px 0;
  border: 0;
  background: transparent;
  color: var(--pine);
  font: inherit;
  font-weight: 600;
  text-align: left;
  cursor: pointer;
  text-underline-offset: 3px;
}

.doc-link-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.doc-preview-hint {
  flex: none;
  font-size: 13px;
  opacity: 0;
  transition: opacity 0.14s ease, transform 0.16s var(--ease-out-expo);
}

.doc-link:hover .doc-preview-hint,
.doc-link:focus-visible .doc-preview-hint {
  opacity: 1;
  transform: translateX(3px);
}

.doc-link:hover,
.doc-link:focus-visible {
  text-decoration: underline;
}

.mono-num {
  font-family: var(--font-ui);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

.time-cell {
  white-space: nowrap;
}

.doc-table :deep(.cell) {
  padding: 0 12px;
}

.status-tag :deep(.el-tag__content) {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.pulse-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
  animation: kb-pulse 1.3s ease-in-out infinite;
}

.doc-mobile-meta {
  display: none;
}

.doc-row-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}

.doc-row-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.doc-file {
  overflow: hidden;
  margin-top: 2px;
  font-size: 12px;
  line-height: 1.5;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.notes {
  margin: 0;
  padding: 12px 18px;
  border-top: 1px solid var(--line-soft);
  background: var(--paper-soft);
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.75;
}

.notes p {
  margin: 3px 0;
}

.notes b {
  color: var(--ink-2);
  font-weight: 600;
}

.perm-readonly {
  font-size: 11px;
}

@media (max-width: 640px) {
  .title {
    font-size: 22px;
  }

  .toolbar-filters {
    width: 100%;
  }

  .toolbar-filters .el-input,
  .toolbar-filters .el-select {
    width: 100% !important;
  }

  .toolbar-filters .btn-upload-doc {
    width: 100%;
  }

  .pager {
    justify-content: flex-start;
    overflow-x: auto;
  }

  .doc-mobile-meta {
    display: flex;
    flex-wrap: wrap;
    gap: 4px;
    margin-top: 3px;
    font-size: 12px;
  }
}
</style>
