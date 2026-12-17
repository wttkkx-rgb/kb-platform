<script setup>
import { onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { kbApi } from '@/api'
import KbFormDialog from '@/components/KbFormDialog.vue'
import KbDetailDrawer from '@/components/KbDetailDrawer.vue'
import KbAuthorizeDialog from '@/components/KbAuthorizeDialog.vue'
import { formatTime } from '@/utils/format'

/**
 * 知识库列表（文档 §3.3.1 / §3.3.2）。
 * 操作权限按后端下发 `myPermLevel` 精确控制，后端权限校验兜底。
 */
const loading = ref(false)
const rows = ref([])
const total = ref(0)
const errorMessage = ref('')
const router = useRouter()
const demoMode = import.meta.env.VITE_DEMO_MODE === 'true'

const query = reactive({ keyword: '', visibility: '', pageNum: 1, pageSize: 10 })

const formVisible = ref(false)
const formMode = ref('create')
const formKbId = ref('')

const detailVisible = ref(false)
const detailKbId = ref('')

const authVisible = ref(false)
const authKb = ref({ id: '', name: '' })

function openCreate() {
  formMode.value = 'create'
  formKbId.value = ''
  formVisible.value = true
}

function openEdit(row) {
  formMode.value = 'edit'
  formKbId.value = String(row.id)
  formVisible.value = true
}

function openDetail(row) {
  detailKbId.value = String(row.id)
  detailVisible.value = true
}

function openAuthorize(row) {
  authKb.value = { id: String(row.id), name: row.name || '' }
  authVisible.value = true
}

function openDocs(row) {
  router.push({ name: 'docs', query: { kbId: String(row.id) } })
}

function canManage(row) {
  return row?.myPermLevel === 'MANAGE'
}

async function load() {
  loading.value = true
  errorMessage.value = ''
  try {
    const page = await kbApi.page({
      keyword: query.keyword || undefined,
      visibility: query.visibility || undefined,
      pageNum: query.pageNum,
      pageSize: query.pageSize,
    })
    rows.value = page?.list || []
    total.value = page?.total || 0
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

function onReset() {
  query.keyword = ''
  query.visibility = ''
  query.pageNum = 1
  load()
}

async function afterMutate(removedOne = false) {
  if (removedOne && rows.value.length === 1 && query.pageNum > 1) query.pageNum -= 1
  await load()
}

async function onDelete(row) {
  try {
    await kbApi.remove(row.id, false, true)
    ElMessage.success(`已删除「${row.name}」`)
    await afterMutate(true)
    return
  } catch (e) {
    if (e?.code !== 20002) return
  }

  const hasDocs = Number(row.docCount) > 0
  try {
    await ElMessageBox.confirm(
      `「${row.name}」下面${hasDocs ? `还有 ${row.docCount} 个文档` : '还有文档'}，不能直接删。` +
        '继续的话会连这些文档一起级联删除：元数据、磁盘上的原始文件，' +
        '以及 Python 侧的切片与向量索引都会一并清理（清理失败会记入后端日志）。',
      '库里还有文档',
      {
        type: 'warning',
        confirmButtonText: '级联删除',
        cancelButtonText: '取消',
        customClass: 'kb-cascade-confirm',
      },
    )
  } catch {
    return
  }

  try {
    await kbApi.remove(row.id, true)
    ElMessage.success(`已级联删除「${row.name}」`)
    await afterMutate(true)
  } catch {
    // http.js 已提示
  }
}

onMounted(load)
</script>

<template>
  <div class="kb-view">
    <div class="toolbar">
      <div class="title-group">
        <h1 class="title">知识库</h1>
        <span class="page-count">{{ total }} 个</span>
      </div>
      <div class="spacer" />

      <div class="toolbar-filters">
        <el-input
          v-model="query.keyword"
          class="kb-keyword"
          placeholder="按名称搜索"
          prefix-icon="Search"
          clearable
          style="width: 210px"
          @keyup.enter="onSearch"
        />
        <el-select
          v-model="query.visibility"
          class="kb-visibility"
          clearable
          placeholder="全部可见性"
          style="width: 140px"
        >
          <el-option label="私有" value="PRIVATE" />
          <el-option label="全员可读" value="INTERNAL" />
        </el-select>
        <el-button class="btn-search-kb" @click="onSearch">查询</el-button>
        <el-button class="btn-reset-kb" @click="onReset">重置</el-button>
        <el-button v-if="!demoMode" type="primary" class="btn-create-kb" @click="openCreate">
          <el-icon><Plus /></el-icon>
          <span>新建知识库</span>
        </el-button>
      </div>
    </div>

    <p class="page-lede">
      按部门与角色授权，知识库、文档和问答共用同一套可见范围。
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
        class="kb-table"
        :data="rows"
        size="default"
        empty-text="还没有知识库。新建一个，或让管理员给你授权。"
      >
        <el-table-column prop="name" label="名称" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">
            <div class="kb-name-copy">
              <span class="kb-name">{{ row.name }}</span>
              <div class="kb-mobile-meta muted">
                <span>{{ row.visibility === 'INTERNAL' ? '全员可读' : '私有' }}</span>
                <span>· {{ row.docCount ?? 0 }} 篇</span>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column prop="code" label="英文标识" min-width="168">
          <template #default="{ row }">
            <code class="mono">{{ row.code || '—' }}</code>
          </template>
        </el-table-column>
        <el-table-column label="可见性" width="104">
          <template #default="{ row }">
            <el-tag :type="row.visibility === 'INTERNAL' ? 'success' : 'info'" size="small" effect="plain">
              {{ row.visibility === 'INTERNAL' ? '全员可读' : '私有' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="ownerName" label="创建人" width="110" show-overflow-tooltip>
          <template #default="{ row }">{{ row.ownerName || '—' }}</template>
        </el-table-column>
        <el-table-column prop="docCount" label="文档数" width="84">
          <template #default="{ row }">
            <span class="doc-count-num">{{ row.docCount ?? 0 }}</span>
          </template>
        </el-table-column>
        <el-table-column label="创建时间" min-width="150">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="218" fixed="right">
          <template #default="{ row }">
            <div class="kb-row-actions" :data-kb-id="String(row.id)">
              <el-button link type="primary" size="small" class="btn-kb-detail" @click="openDetail(row)">
                详情
              </el-button>
              <el-button link type="primary" size="small" class="btn-kb-docs" @click="openDocs(row)">
                文档
              </el-button>
              <div class="kb-actions-tail">
                <el-dropdown v-if="canManage(row)" trigger="click" placement="bottom-end">
                  <el-button text size="small" class="btn-kb-more" :aria-label="`${row.name}：更多操作`">
                    更多 <el-icon aria-hidden="true"><ArrowDown /></el-icon>
                  </el-button>
                  <template #dropdown>
                    <el-dropdown-menu class="kb-actions-menu" :data-kb-menu-for="String(row.id)">
                      <el-dropdown-item class="btn-kb-auth" @click="openAuthorize(row)">授权</el-dropdown-item>
                      <el-dropdown-item class="btn-kb-edit" @click="openEdit(row)">编辑</el-dropdown-item>
                      <el-dropdown-item divided class="btn-kb-delete" @click="onDelete(row)">删除</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
                <el-tag
                  v-else
                  class="perm-readonly"
                  type="info"
                  size="small"
                  effect="plain"
                  title="可查看详情和文档；编辑、授权、删除需要管理权限"
                >{{ row.myPermLevel === 'WRITE' ? '读写' : row.myPermLevel === 'READ' ? '只读' : '无管理权' }}</el-tag>
              </div>
            </div>
          </template>
        </el-table-column>
      </el-table>

      <el-pagination
        class="pager"
        background
        layout="total, sizes, prev, pager, next"
        :total="total"
        :current-page="query.pageNum"
        :page-size="query.pageSize"
        :page-sizes="[10, 20, 50, 100]"
        @current-change="(v) => { query.pageNum = v; load() }"
        @size-change="(v) => { query.pageSize = v; query.pageNum = 1; load() }"
      />

      <p class="perm-note">
        仅有管理权限的知识库可在「更多」中授权、编辑或删除。
      </p>
    </div>

    <KbFormDialog
      v-model="formVisible"
      :mode="formMode"
      :kb-id="formKbId"
      @saved="afterMutate(false)"
    />
    <KbDetailDrawer v-model="detailVisible" :kb-id="detailKbId" />
    <KbAuthorizeDialog v-model="authVisible" :kb-id="authKb.id" :kb-name="authKb.name" />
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

.perm-note {
  margin: 0;
  padding: 12px 18px;
  border-top: 1px solid var(--line-soft);
  background: var(--paper-soft);
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.75;
}

.kb-name-copy {
  min-width: 0;
  flex: 1;
}

.kb-name {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--ink);
  font-weight: 600;
}

.kb-mobile-meta {
  display: none;
}

.doc-count-num {
  font-family: var(--font-ui);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
  color: var(--ink);
  font-weight: 500;
}

.kb-row-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  white-space: nowrap;
}

.kb-row-actions .el-button {
  min-width: 40px;
  min-height: 32px;
  margin: 0;
  padding: 0 6px;
}

.kb-actions-tail {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 76px;
  min-height: 32px;
  flex: 0 0 76px;
  padding-left: 8px;
  border-left: 1px solid var(--line);
}

.kb-row-actions .btn-kb-more {
  gap: 4px;
  padding: 0 8px;
}

.kb-actions-menu {
  min-width: 128px;
}

.kb-actions-menu :deep(.el-dropdown-menu__item) {
  min-height: 32px;
}

.kb-actions-menu :deep(.btn-kb-delete) {
  color: var(--danger);
}

.perm-readonly {
  --el-tag-bg-color: var(--paper-soft);
  --el-tag-border-color: var(--line);
  --el-tag-text-color: var(--ink-3);
  font-size: 12px;
}

.mono {
  color: var(--ink-3);
  font-family: var(--font-mono);
  font-size: 12.5px;
  white-space: nowrap;
}

@media (max-width: 640px) {
  .kb-actions-tail {
    min-height: 40px;
  }

  .kb-row-actions .el-button,
  .kb-actions-menu :deep(.el-dropdown-menu__item) {
    min-height: 40px;
  }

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

  .toolbar-filters .btn-create-kb {
    width: 100%;
  }

  .pager {
    justify-content: flex-start;
    overflow-x: auto;
  }

  .kb-mobile-meta {
    display: flex;
    gap: 4px;
    margin-top: 2px;
    font-size: 12px;
  }
}
</style>
