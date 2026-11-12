<script setup>
import { onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { kbApi } from '@/api'
import KbFormDialog from '@/components/KbFormDialog.vue'
import KbDetailDrawer from '@/components/KbDetailDrawer.vue'
import KbAuthorizeDialog from '@/components/KbAuthorizeDialog.vue'

/**
 * 知识库列表（文档 §3.3.1 / §3.3.2）。接口 `GET /api/kb` 已经落地，
 * 所以这里**不再有** #23 之前那套「后端还没实现 → notImplemented」分支。
 *
 * ★ 权限按钮：**按后端下发的 `myPermLevel` 显示，不再一律显示。**
 *
 * 这里改过一次口径，过程值得留着：
 *
 *   - 之前列表项里**没有**"我对这个库是什么权限"这个字段，只有"我有权访问的库"。
 *     「有权访问」和「有权管理」是两件事 —— 编辑/删除/授权都要该库的 MANAGE。
 *     当时只有两个选择：按 `ownerName` 猜（会**误藏**：被授到 MANAGE 但不是创建人的人
 *     看不到入口，连试都试不了），或者一律显示（会**误显示**：点了才被 403 拒）。
 *     选了后者，理由写在页面底的 `.perm-note` 里。
 *   - 现在后端在列表项里加了 `myPermLevel`（`MANAGE` / `WRITE` / `READ`），
 *     这是个**契约补充**（文档 §3.3.2 的字段表里没有它），
 *     于是两种误判都不用再选 —— 直接按真实权限显示。
 *
 * 但要注意：**隐藏按钮只是界面提示，不是安全措施。**
 * 真正的闸门在后端（`KbPermissionService#requireManage` → 10003），
 * 谁都能直接发请求。所以后端那侧"越权必须被拒"的断言一条都不能因为
 * "按钮已经藏了"而删掉 —— 那会把一个真实的安全边界换成一段 UI 巧合。
 *
 * 另外，`myPermLevel` 为 null 时按"无管理权"处理（正常不会有，见 KbVO 的说明）。
 *
 * 注意：错误提示**不在这里再弹一遍**。`api/http.js` 对真实 HTTP 错误
 * （403/404/5xx）已经用后端返回的 message 弹过 toast 了，这里再弹就是两条一样的信息。
 * 唯一自己处理的是业务码 `20002` —— 它不是错误，是"要不要级联删除"的分支条件。
 */
const loading = ref(false)
const rows = ref([])
const total = ref(0)
const errorMessage = ref('')
const router = useRouter()
const demoMode = import.meta.env.VITE_DEMO_MODE === 'true'

const query = reactive({ keyword: '', visibility: '', pageNum: 1, pageSize: 10 })

/* ---------------- 三个子弹窗 ---------------- */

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
  // 编辑弹窗自己会去调 detail 拉切片参数 —— 列表项 KbVO 里没有这些字段，
  // 拿 row 填表会把已有配置显示成空。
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

/**
 * 跳到文档列表并带上这个库（§3.5.5 的 `kbId` 过滤）。
 *
 * **不需要管理权**：看文档只要该库 READ，而列表里出现的每个库我都至少是 READ ——
 * 所以这个入口对所有人都显示。能不能上传/删除由文档页自己按权限再判一次。
 */
function openDocs(row) {
  router.push({ name: 'docs', query: { kbId: String(row.id) } })
}

/**
 * 我对这个库有没有管理权（改配置 / 删除 / 加授权）。
 *
 * 只认 `MANAGE`。`WRITE` 现在和 `READ` 在管理动作上是同一档
 * （后端 `canManage` 只放 MANAGE 过），但它不是没意义 —— 文档 §3.5 的
 * 文档上传/编辑要求 WRITE，等那批接口落地时，这里的判断要跟着拆成两个。
 * 所以**不要**把条件写成 `!== 'READ'` 之类"反向排除"，那种写法在加了新级别之后会静默放宽。
 *
 * `myPermLevel` 缺失（null/undefined）一律当无权限 —— 界面往收紧方向退，
 * 宁可少显示一个按钮，也别给一个后端不认的入口。
 */
function canManage(row) {
  return row?.myPermLevel === 'MANAGE'
}

/* ---------------- 列表 ---------------- */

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
    // http.js 已经弹过 toast，这里再放一条常驻的，是为了让用户知道
    // "表格是空的"是因为加载失败，不是因为没有数据。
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

/** 增删改之后刷新。当前页只剩最后一条被删掉时要往前退一页，否则会停在空列表上。 */
async function afterMutate(removedOne = false) {
  if (removedOne && rows.value.length === 1 && query.pageNum > 1) query.pageNum -= 1
  await load()
}

/* ---------------- 删除：两段式 ---------------- */

/**
 * 后端 `DELETE /api/kb/{id}` 的语义是两段的，前端必须照它的顺序来：
 *
 *   1. `force=false`：库内还有文档 → 返回业务码 `20002`（**HTTP 200**，什么都不删）。
 *   2. 这时**才**问用户要不要级联，确认后 `force=true`。
 *
 * 为什么不在点删除之前先看 `row.docCount` 决定？因为那个计数可能已经过期
 * （别人刚上传了文档），拿旧数据决定要不要弹级联框，会出现"明明有文档却没问"。
 * 让服务端当唯一判据，前端只负责解释它给的码。
 *
 * 第一次调用要 `silent`：`20002` 是预期内的一步，不 silent 的话
 * http.js 会先弹一条红色「知识库下仍有文档，禁止删除」，紧接着才是询问框 ——
 * 用户会以为出错了。
 */
async function onDelete(row) {
  try {
    await kbApi.remove(row.id, false, true)
    ElMessage.success(`已删除「${row.name}」`)
    await afterMutate(true)
    return
  } catch (e) {
    // 不是 20002 的都是真错误（10003 无权限、10004 不存在…），http.js 已经弹过了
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
        // 故意不用 dangerouslyUseHTMLString：这段文案里拼了 row.name（用户可控），
        // 开 HTML 渲染就等于开一个 XSS 面。customClass 只是给验证脚本一个抓手。
        customClass: 'kb-cascade-confirm',
      },
    )
  } catch {
    return // 用户点了取消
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
      <h2 class="title">知识库</h2>
      <div class="spacer" />

      <el-input
        v-model="query.keyword"
        class="kb-keyword"
        placeholder="按名称搜索"
        clearable
        style="width: 200px"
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
        新建知识库
      </el-button>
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
      style="margin-bottom: 12px"
    />

    <div class="page-card">
      <el-table
        v-loading="loading"
        class="kb-table"
        :data="rows"
        size="default"
        empty-text="还没有知识库。新建一个，或让管理员给你授权。"
      >
        <el-table-column prop="name" label="名称" min-width="170" show-overflow-tooltip>
          <template #default="{ row }">
            <span class="kb-name">{{ row.name }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="code" label="英文标识" min-width="100">
          <template #default="{ row }">
            <span class="mono">{{ row.code || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="可见性" width="96">
          <template #default="{ row }">
            <el-tag :type="row.visibility === 'INTERNAL' ? 'success' : 'info'" size="small" effect="plain">
              {{ row.visibility === 'INTERNAL' ? '全员可读' : '私有' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="ownerName" label="创建人" width="104" show-overflow-tooltip>
          <template #default="{ row }">{{ row.ownerName || '—' }}</template>
        </el-table-column>
        <el-table-column prop="docCount" label="文档数" width="70" />
        <el-table-column prop="createdAt" label="创建时间" min-width="145" />
        <el-table-column label="操作" width="216" fixed="right">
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
        列表只包含你有权访问的知识库。「更多」中的授权、编辑、删除需要该库的管理权限。
        按钮只是界面提示，后端仍会逐次校验。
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
  gap: 8px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}

.title {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 28px;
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
  font-size: 13px;
  line-height: 1.8;
}

.pager {
  margin: 0;
  padding: 13px 16px;
  border-top: 1px solid var(--line-soft);
  justify-content: flex-end;
}

.perm-note {
  margin: 0;
  padding: 11px 16px;
  border-top: 1px solid var(--line-soft);
  background: var(--paper-soft);
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.8;
}

.perm-note b {
  color: var(--ink-2);
  font-weight: 600;
}

.kb-name {
  color: var(--ink);
  font-weight: 500;
}

.id-cell {
  color: var(--ink-3);
  font-size: 11px;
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
  font-family: var(--font-mono);
  font-size: 11px;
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
    font-size: 26px;
  }

  .toolbar .el-input,
  .toolbar .el-select {
    width: 100% !important;
  }

  .toolbar .btn-create-kb {
    width: 100%;
  }

  .pager {
    justify-content: flex-start;
    overflow-x: auto;
  }
}
</style>
