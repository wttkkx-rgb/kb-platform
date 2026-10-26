<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { docApi, kbApi } from '@/api'
import DocUploadDialog from '@/components/DocUploadDialog.vue'
import DocPreviewDialog from '@/components/DocPreviewDialog.vue'

/**
 * 文档列表（§3.5.5 ~ §3.5.10）。
 *
 * ★ **这一页从 2026-10-19 才有。** 在此之前后端的上传/下载/删除/重试全通，
 *   但界面上一个入口都没有 —— 只能靠 `tools/verify/doc_upload.py` 打接口。
 *   所以这一页的主要价值不是"好看"，是让那批能力真的能被用上。
 *
 * ★ **权限口径**：文档行的 `DocVO` **没有 `myPermLevel`**。
 *   "我能看见这条文档"（库 READ）与"我能删/能传"（库 WRITE）是两件事。
 *   所以权限只能从**知识库列表**拿：`kbId → 那个库的 myPermLevel`。
 *   查不到（库不在我的可见列表里 / 库被删了）一律当无权限 ——
 *   界面往收紧方向退，宁可少给一个入口，也不给后端不认的入口。
 *
 * ★ **轮询的停止条件是后端给的 `finished`，不是我自己比 `status === 'READY'`**。
 *   后者等于把状态机的终态知识在页面上再抄一份，将来后端加一个终态
 *   （比如 `CANCELLED`），这里就会永远转圈。
 *   （例外：`load()` 之后要决定"哪些行需要开始轮询"，那时还没拿到 `finished`，
 *   只能按状态名判 —— 这是列表接口的信息量决定的，不是懒。）
 */
const route = useRoute()
const router = useRouter()

/* ---------------- 知识库下拉（同时是权限来源） ---------------- */

/**
 * 后端 `KbQuery.pageSize` 的上限是 100（`@Max(100)`），所以这里最多列 100 个库。
 * 超过时在页面底部说明一句 —— 静默只显示前 100 个，用户会以为"库没了"。
 */
const kbs = ref([])
const kbsTruncated = ref(false)

async function loadKbs() {
  try {
    const page = await kbApi.page({ pageNum: 1, pageSize: 100 })
    kbs.value = page?.list || []
    kbsTruncated.value = (page?.total || 0) > kbs.value.length
  } catch {
    // 下拉拉不到不影响主流程：文档列表会自己报错。
    kbs.value = []
  }
}

/** 在这个库上我是什么权限；查不到给空串（= 无权限） */
function permOf(kbId) {
  const k = kbs.value.find((x) => String(x.id) === String(kbId))
  return k?.myPermLevel || ''
}

/** 后端 `canWrite` = `[WRITE, MANAGE]`。**READ 不够** */
function canWrite(kbId) {
  const p = permOf(kbId)
  return p === 'WRITE' || p === 'MANAGE'
}

/* ---------------- 查询与列表 ---------------- */

const loading = ref(false)
const rows = ref([])
const total = ref(0)
const errorMessage = ref('')

const query = reactive({
  // 从 URL 拿：/docs?kbId=123 可以收藏、可以从知识库列表直接跳过来
  kbId: typeof route.query.kbId === 'string' ? route.query.kbId : '',
  status: '',
  keyword: '',
  pageNum: 1,
  pageSize: 10,
})

const STATUS_META = {
  PENDING: { text: '排队中', type: 'info' },
  PARSING: { text: '解析中', type: 'warning' },
  EMBEDDING: { text: '向量化中', type: 'warning' },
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
    // 打开页面时可能有一批还在解析的，它们也得跟着刷新，否则用户看到的
    // "解析中"永远是那三个字（第一次进来时没有任何上传动作触发轮询）。
    rows.value.forEach((r) => {
      if (!TERMINAL.has(r.status)) startPolling(String(r.id))
    })
  } catch (e) {
    rows.value = []
    total.value = 0
    // http.js 已经弹过 toast；这里再留一条常驻的，是为了区分
    // "没有数据"和"加载失败"——两者都表现为空表格。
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
  // 把 kbId 写回 URL：刷新、复制链接、从别处跳回来都能保持住当前库。
  // 用 replace 而不是 push —— 切库不是一个值得"后退"的导航动作。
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

/* ---------------- 状态轮询 ---------------- */

/**
 * 一个 docId 一个定时器（2 秒）。为什么用 Map 而不是"一个全局 interval 扫全表"：
 * 上传弹窗关掉之后，用户可能马上又传一批，两种写法在多批并发时容易把
 * 同一个 docId 排进两个循环 —— 定时器按 id 去重最省心。
 */
const timers = new Map()

function startPolling(docId) {
  if (timers.has(docId)) return
  timers.set(
    docId,
    setInterval(() => tick(docId), 2000),
  )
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
    // 文档被删了（10004）、权限被撤（10003）、后端临时不通 —— 一律停。
    // 不停的话 2 秒一次的报错会一直刷屏，而失败原因从第一条 toast 就看得到。
    stopPolling(docId)
  }
}

// 组件卸载必须清干净：不然后台会一直在打接口，
// 而且路由切走之后 `rows` 已经没人看了，纯浪费。
onBeforeUnmount(() => {
  timers.forEach((t) => clearInterval(t))
  timers.clear()
})

/* ---------------- 上传 ---------------- */

const uploadVisible = ref(false)

const uploadTarget = computed(() => {
  const k = kbs.value.find((x) => String(x.id) === String(query.kbId))
  return { id: query.kbId, name: k?.name || '' }
})

function onUploaded(ids) {
  // 回到第一页：上传的文档按 `createdAt desc` 排，一定在第一条，
  // 这样用户传完就能立刻看到它从 PENDING 开始动。
  query.pageNum = 1
  load().then(() => (ids || []).forEach((id) => startPolling(id)))
}

/* ---------------- 在线预览 ---------------- */

/**
 * 点标题直接在当前页打开（§3.5.12）。预览只需要该库 READ ——
 * 能看见这条文档的人就能看，下载入口仍然保留在操作列。
 * 弹窗自己负责拉数据、PDF 的 Blob URL 与释放。
 */
const previewVisible = ref(false)
const previewDoc = ref(null)

function openPreview(row) {
  previewDoc.value = row
  previewVisible.value = true
}

/* ---------------- 下载 ---------------- */

/**
 * 为什么不是 `window.open('/api/doc/1/download')`：JWT 在 `Authorization` 头里，
 * 浏览器原生导航带不上 → 401 + 空白页。必须拿 blob 再自己造一次点击。
 */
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
    // 文件名直接用列表里的原始文件名：`http.js` 的拦截器把响应头丢掉了
    // （它 return 的是 body），拿不到 Content-Disposition；
    // 而这两个值本来就来自同一个字段，没必要为它改拦截器。
    a.download = row.fileName || row.title || 'download'
    document.body.appendChild(a)
    a.click()
    a.remove()
    // 立刻 revoke 会让部分浏览器在真正开始读之前就把 URL 失效掉，
    // 推到下一轮事件循环再放。
    setTimeout(() => URL.revokeObjectURL(url), 0)
  } catch {
    // HTTP 错误的 toast 由 http.js 弹（并把后端原文补进了 displayMessage），
    // "200 + JSON" 那种由 docApi.download 自己弹 —— 这里都不重复。
  } finally {
    downloading.delete(id)
  }
}

/* ---------------- 重建索引 ---------------- */

/**
 * §3.5.9。后端已完整实现（2026-10-20 起）：校验 dept_id/oss_key 前置 →
 * indexVersion +1 → **真的投递**给 kb-ai 重新解析 → 旧版切片随回调被清理
 * （旧 segmentId 失效 10004）。所以入口只给终态行：READY 重建=更新解析结果
 * （比如改了切片参数后）、FAILED 重建=重试。
 */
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
    // 30003（非终态不允许重建）/ 10003（无权限）都由拦截器弹过了
  }
}

/* ---------------- 删除 ---------------- */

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
        // 文案里拼了文档标题（用户可控），所以不能开 HTML 渲染。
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
    // 30003（解析中不允许删）/ 10003（无权限）都由拦截器弹过了
  }
}

/* ---------------- 小工具 ---------------- */

function formatSize(bytes) {
  if (bytes == null) return '—'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

/**
 * `2026-10-19T00:32:58.164+08:00` → `2026-10-19 00:32:58`。
 *
 * 后端下发的是带时区的 ISO 串（`OffsetDateTime`），直接显示会带 `T` 和毫秒，
 * 在 170px 的列里还会折成两行。**不做时区换算** —— 那个 `+08:00` 就是本机时区，
 * 截取即可；真要做多时区展示，该由后端带上用户偏好，不该在前端猜。
 */
function formatTime(iso) {
  if (!iso) return '—'
  const s = String(iso)
  const i = s.indexOf('T')
  return i > 0 ? `${s.slice(0, i)} ${s.slice(i + 1, i + 9)}` : s
}

function statusMeta(s) {
  return STATUS_META[s] || { text: s || '—', type: 'info' }
}

onMounted(async () => {
  await loadKbs()
  await load()
})
</script>

<template>
  <div class="doc-view">
    <div class="toolbar">
      <h2 class="title">文档</h2>
      <div class="spacer" />

      <el-select
        v-model="query.kbId"
        class="doc-kb-select"
        placeholder="全部知识库"
        style="width: 200px"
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
        style="width: 130px"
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
        clearable
        style="width: 180px"
        @keyup.enter="onSearch"
      />
      <el-button class="btn-search-doc" @click="onSearch">查询</el-button>
      <el-button class="btn-reset-doc" @click="onReset">重置</el-button>

      <!--
        上传需要目标库的 WRITE：没有选中库就没法传（上传表单必须带 kbId），
        选中的库只有 READ 时也不给入口。这些都是界面提示，
        真正的闸门在 `DocServiceImpl#requireWrite`。
      -->
      <el-button
        type="primary"
        class="btn-upload-doc"
        :disabled="!query.kbId || !canWrite(query.kbId)"
        :title="
          !query.kbId
            ? '先在左边选一个知识库，再上传（上传必须指定目标库）'
            : canWrite(query.kbId)
              ? ''
              : `你对这个库的权限是 ${permOf(query.kbId) || '未知'}，上传需要 WRITE`
        "
        @click="uploadVisible = true"
      >
        上传文档
      </el-button>
    </div>

    <p class="page-lede">
      只列出你有权访问的文档。点标题可在线预览，需要原件时再用「下载」。
    </p>

    <el-alert
      v-if="errorMessage"
      type="error"
      show-icon
      :closable="false"
      :title="errorMessage"
      style="margin-bottom: 12px"
    />

    <div class="page-card">
      <el-table
        v-loading="loading"
        class="doc-table"
        :data="rows"
        size="default"
        empty-text="还没有文档。选一个你有写权限的知识库上传。"
      >
        <el-table-column label="标题 / 文件名" min-width="190">
          <template #default="{ row }">
            <div class="doc-title">
              <!-- 点标题＝在线预览（§3.5.12）。下载仍在操作列，需要时再下 -->
              <span
                class="doc-link"
                role="button"
                tabindex="0"
                :title="`在线预览「${row.title || row.fileName || ''}」`"
                @click="openPreview(row)"
                @keyup.enter="openPreview(row)"
              >
                {{ row.title || row.fileName || '—' }}
              </span>
            </div>
            <!--
              标题默认就是文件名（后端 title 为空时取 fileName），所以大多数行这里是空字符串。
              以前不加判断地渲染第二行，效果是同一个名字上下各显示一遍 —— 看着像没渲染完。
            -->
            <div v-if="row.title && row.fileName && row.title !== row.fileName" class="doc-file muted">
              {{ row.fileName }}
            </div>
          </template>
        </el-table-column>
        <el-table-column label="知识库" min-width="100" show-overflow-tooltip>
          <template #default="{ row }">
            <span :class="{ muted: !row.kbName }">{{ row.kbName || '（库已删除）' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="类型" width="60">
          <template #default="{ row }">
            <el-tag size="small" effect="plain">{{ row.fileType || '—' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="大小" width="68">
          <template #default="{ row }">{{ formatSize(row.fileSize) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="100">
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
            <el-tag v-else :type="statusMeta(row.status).type" size="small">
              {{ statusMeta(row.status).text }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="chunkCount" label="切片" width="52" />
        <el-table-column label="上传人" width="104" show-overflow-tooltip>
          <template #default="{ row }">
            <span :class="{ muted: !row.uploadedByName }">
              {{ row.uploadedByName || '—' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="上传时间" min-width="135">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="160" fixed="right">
          <template #default="{ row }">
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
            <span v-else-if="!canWrite(row.kbId)" class="perm-readonly muted" title="删除需要该库的 WRITE 权限">
              只读
            </span>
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
          上传与删除需要目标知识库的<b>写权限</b>，重建索引也会重新解析源文件并生成新版本索引。
          按钮只是界面提示，后端仍会逐次校验。
        </p>
        <p v-if="kbsTruncated">
          知识库下拉最多列出 100 个。更多时，从「知识库」页对应行的「文档」入口进入。
        </p>
      </div>
    </div>

    <DocUploadDialog
      v-model="uploadVisible"
      :kb-id="uploadTarget.id"
      :kb-name="uploadTarget.name"
      @uploaded="onUploaded"
    />

    <DocPreviewDialog v-model="previewVisible" :doc="previewDoc" />
  </div>
</template>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}

.title {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 30px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -0.01em;
}

.spacer {
  flex: 1;
}

.page-lede {
  max-width: 66ch;
  margin: 0 0 18px;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.8;
}

.pager {
  margin: 0;
  padding: 13px 16px;
  border-top: 1px solid var(--line-soft);
  justify-content: flex-end;
}

.doc-title {
  overflow: hidden;
  color: var(--ink);
  font-size: 13px;
  line-height: 1.55;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.doc-link {
  color: var(--pine);
  cursor: pointer;
  text-underline-offset: 3px;
}

.doc-link:hover,
.doc-link:focus-visible {
  text-decoration: underline;
}

.doc-file {
  overflow: hidden;
  margin-top: 2px;
  font-size: 11px;
  line-height: 1.5;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.notes {
  margin: 0;
  padding: 11px 16px;
  border-top: 1px solid var(--line-soft);
  background: var(--paper-soft);
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.8;
}

.notes p {
  margin: 3px 0;
}

.notes b {
  color: var(--ink-2);
  font-weight: 600;
}

.notes code {
  background: var(--surface-strong);
  font-size: 12px;
}

.perm-readonly {
  font-size: 11px;
}

@media (max-width: 640px) {
  .title {
    font-size: 26px;
  }

  .toolbar .el-input,
  .toolbar .el-select {
    width: 100% !important;
  }

  .toolbar .btn-upload-doc {
    width: 100%;
  }

  .pager {
    justify-content: center;
    overflow-x: auto;
  }
}
</style>