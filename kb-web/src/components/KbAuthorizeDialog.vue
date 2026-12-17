<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { deptApi, grantApi, userApi } from '@/api'
import { useUserStore } from '@/stores/user'
import { formatTime } from '@/utils/format'

/**
 * 知识库授权（文档 §3.4）：名单 + 批量授权 + 取消。
 *
 * 几处按后端既有语义来的设计，改之前先看这里：
 *
 * 1. **重复授权一律 `20003`，不做 upsert。** 所以把某个部门从 READ 提到 WRITE
 *    **不能靠"再授一次"** —— 界面上必须给"取消后再授"或"用覆盖模式"这两条路，
 *    否则用户会反复点授权、反复看到"该主体已授权"，以为界面坏了。
 * 2. **`includeSubDept` 是请求级的**（`AuthorizeReq` 上就一个布尔），不是每行一个。
 *    所以它放在表单底部当全局开关，不放每一行 —— 放每行会让人以为可以逐条设置。
 * 3. **`replace` 是"先清空再写入"**：它会把这个库现有的全部授权先作废，风险很高。
 *    这里必须二次确认，并且确认文案要说清"不是追加"。
 * 4. **部分失败不是错误**：接口返回 HTTP 200 + `successCount` + `failedItems[]`。
 *    所以提交后要**逐条展示失败原因**，不能只看成功与否 —— 部分成功的场景
 *    （一批里有一条主体不存在）在界面上必须看得见。
 * 5. **名单只要该库 READ 权限就能看**，而 INTERNAL 库的 READ 是人人都有 ——
 *    所以全员可读的库，它的授权名单对所有登录用户可见（文档 §3.4.2 的规定）。
 *
 * 一个真实的契约缺口：授权主体只接受 **ID**，但没有"按名字搜部门/用户"的接口给
 * 非管理员用（`GET /api/users` 整块要 KB_ADMIN）。所以这里分成两种情况：
 * 部门一律用部门树选择器（`/api/depts/tree` 登录即可读，人人能用）；
 * 用户则**管理员**用远程搜索下拉、**非管理员**只能手填用户 ID（并说明去哪儿拿）。
 * 不假装能搜 —— 假装的结果是普通用户点了下拉发现搜不到任何东西。
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  kbId: { type: String, default: '' },
  kbName: { type: String, default: '' },
})
const emit = defineEmits(['update:modelValue'])

const currentUser = useUserStore()
const isAdmin = computed(() => currentUser.isAdmin)

const PERM_LEVELS = [
  { value: 'READ', label: '只读', hint: '能看库、能问答检索' },
  { value: 'WRITE', label: '读写', hint: '能上传/删除文档' },
  { value: 'MANAGE', label: '管理', hint: '能改库配置、能授权给别人、能删库' },
]
const permLabel = (v) => PERM_LEVELS.find((p) => p.value === v)?.label || v

const deptTree = ref([])
const deptProps = { label: 'name', value: 'id', children: 'children' }

/* ---------------- 名单 ---------------- */

const listLoading = ref(false)
const rows = ref([])
const total = ref(0)
const listQuery = reactive({ subjectType: '', pageNum: 1, pageSize: 10 })
const listError = ref('')

async function loadList() {
  if (!props.kbId) return
  listLoading.value = true
  listError.value = ''
  try {
    const page = await grantApi.list(props.kbId, {
      // 空串 = 不过滤（后端 KbGrantQuery 的 @Pattern 特意放行了空串）
      subjectType: listQuery.subjectType || undefined,
      pageNum: listQuery.pageNum,
      pageSize: listQuery.pageSize,
    })
    rows.value = page?.list || []
    total.value = page?.total || 0
  } catch (e) {
    rows.value = []
    total.value = 0
    // 这一条是**常驻**的 inline alert，不是 toast：名单读不出来时表格会是空的，
    // 得让用户知道"是没权限/出错"而不是"本来就没人被授权"。
    // 它和 http.js 那条 toast 是两个渠道，不是重复弹两条。
    listError.value = e?.displayMessage || e?.message || '读授权名单失败'
  } finally {
    listLoading.value = false
  }
}

async function onRevoke(row) {
  const name = row.subjectName || `ID=${row.subjectId}`
  try {
    await ElMessageBox.confirm(
      `确认取消「${name}」对这个知识库的${permLabel(row.permLevel)}权限？取消后立即生效，没有缓存要等。`,
      '取消授权',
      { type: 'warning', confirmButtonText: '取消授权', cancelButtonText: '再想想' },
    )
  } catch {
    return // 点了"再想想"
  }
  try {
    await grantApi.revoke(props.kbId, row.grantId)
    ElMessage.success('已取消授权')
    // 删掉当前页最后一条时页码会越界，往前退一页 —— 否则会看到一个空列表，
    // 而上面还写着"共 N 条"。
    if (rows.value.length === 1 && listQuery.pageNum > 1) listQuery.pageNum -= 1
    await loadList()
  } catch (e) {
    // http.js 已经用后端 message 弹过提示了（见 KbFormDialog 里的同一说明）——
    // 页面只处理业务码分支，不重复弹 toast。
    if (!e?.displayMessage) ElMessage.error(e?.message || '取消授权失败')
  }
}

/* ---------------- 批量授权 ---------------- */
function newRow() {
  return { subjectType: 'DEPT', deptId: '', userId: '', permLevel: 'READ' }
}

const formRows = ref([newRow()])
const includeSubDept = ref(true)
const replace = ref(false)
const submitting = ref(false)
const failedItems = ref([])
const successCount = ref(null)

const userOptions = ref([])
const userSearching = ref(false)

async function searchUsers(keyword) {
  if (!isAdmin.value) return
  const kw = (keyword || '').trim()
  if (!kw) {
    userOptions.value = []
    return
  }
  userSearching.value = true
  try {
    const page = await userApi.page({ keyword: kw, pageNum: 1, pageSize: 20 })
    userOptions.value = page?.list || []
  } catch {
    // 非管理员没有 /api/users 权限（403 已经弹过提示）—— 这里静默，
    // 因为界面上根本不会渲染这个下拉
    userOptions.value = []
  } finally {
    userSearching.value = false
  }
}

function addRow() {
  formRows.value.push(newRow())
}

function removeRow(i) {
  formRows.value.splice(i, 1)
  if (!formRows.value.length) formRows.value.push(newRow())
}

function resetForm() {
  formRows.value = [newRow()]
  includeSubDept.value = true
  replace.value = false
  failedItems.value = []
  successCount.value = null
}

async function onSubmit() {
  const grants = []
  for (const [i, r] of formRows.value.entries()) {
    const id = String(r.subjectType === 'DEPT' ? r.deptId : r.userId).trim()
    if (!id) {
      ElMessage.error(`第 ${i + 1} 行还没选${r.subjectType === 'DEPT' ? '部门' : '用户'}`)
      return
    }
    grants.push({ subjectType: r.subjectType, subjectId: id, permLevel: r.permLevel })
  }

  if (replace.value) {
    try {
      await ElMessageBox.confirm(
        '覆盖模式会**先作废这个知识库现有的全部授权**，再写入下面这几条。' +
          '不是追加，原有授权不会保留。确认继续？',
        '覆盖全部授权',
        { type: 'warning', confirmButtonText: '确认覆盖', cancelButtonText: '取消' },
      )
    } catch {
      return
    }
  }

  submitting.value = true
  failedItems.value = []
  successCount.value = null
  try {
    const res = await grantApi.grant(props.kbId, {
      grants,
      includeSubDept: includeSubDept.value,
      replace: replace.value,
    })
    successCount.value = res?.successCount ?? 0
    failedItems.value = res?.failedItems || []

    if (!failedItems.value.length) {
      ElMessage.success(`授权成功 ${successCount.value} 条`)
      resetForm()
    }
    // 部分失败时**不清空表单**：用户要照着失败的条目改，清空了就得重填一遍
    await loadList()
  } catch (e) {
    // 整请求被拒（400）：permLevel 非法、grants 为空这类。http.js 已弹过提示，
    // 而且**部分失败（HTTP 200 + failedItems）根本不会走到这里**，不用担心被这里吞掉。
    if (!e?.displayMessage) ElMessage.error(e?.message || '授权失败')
  } finally {
    submitting.value = false
  }
}

watch(
  () => props.modelValue,
  async (open) => {
    if (!open) return
    listQuery.subjectType = ''
    listQuery.pageNum = 1
    resetForm()
    userOptions.value = []
    await loadList()
    if (!deptTree.value.length) {
      try {
        deptTree.value = (await deptApi.tree()) || []
      } catch {
        deptTree.value = []
      }
    }
  },
)
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="kbName ? `授权 · ${kbName}` : '授权'"
    width="860px"
    top="6vh"
    :close-on-click-modal="false"
    @update:model-value="(v) => emit('update:modelValue', v)"
  >
    <!-- 批量授权 -->
    <div class="section">
      <div class="section-head">
        <strong>新增授权</strong>
        <span class="muted">可混合添加部门和用户；同一主体重复授权会自动跳过</span>
      </div>

      <div v-for="(r, i) in formRows" :key="i" class="grant-row">
        <el-select
          v-model="r.subjectType"
          class="col-type"
          @change="() => { r.deptId = ''; r.userId = '' }"
        >
          <el-option label="部门" value="DEPT" />
          <el-option label="用户" value="USER" />
        </el-select>

        <el-tree-select
          v-if="r.subjectType === 'DEPT'"
          v-model="r.deptId"
          class="col-subject"
          :data="deptTree"
          :props="deptProps"
          node-key="id"
          check-strictly
          default-expand-all
          :render-after-expand="false"
          placeholder="选择部门"
        />
        <el-select
          v-else-if="isAdmin"
          v-model="r.userId"
          class="col-subject"
          filterable
          remote
          reserve-keyword
          :remote-method="searchUsers"
          :loading="userSearching"
          placeholder="输入昵称或登录名搜索"
        >
          <el-option
            v-for="u in userOptions"
            :key="u.id"
            :label="`${u.nickname || u.username}（${u.username}）`"
            :value="u.id"
          />
        </el-select>
        <el-input
          v-else
          v-model="r.userId"
          class="col-subject"
          placeholder="填用户 ID（雪花 ID，一串数字）"
        />

        <el-select v-model="r.permLevel" class="col-level">
          <el-option v-for="p in PERM_LEVELS" :key="p.value" :label="p.label" :value="p.value">
            <span>{{ p.label }}</span>
            <span class="muted opt-hint">{{ p.hint }}</span>
          </el-option>
        </el-select>

        <el-button link type="danger" class="btn-del-row" @click="removeRow(i)">删除</el-button>
      </div>

      <el-button link type="primary" class="btn-add-row" @click="addRow">+ 再加一条</el-button>

      <div class="switches">
        <el-checkbox v-model="includeSubDept" data-test="grant-include-sub">
          含子部门（只对部门授权有意义，用户授权恒为是）
        </el-checkbox>
        <el-checkbox v-model="replace" data-test="grant-replace">
          <span class="danger-text">覆盖模式：先清空该库现有全部授权</span>
        </el-checkbox>
        <p v-if="replace" class="replace-warn" role="status">
          注意：提交后将移除该知识库当前全部已有授权，仅保留上方列表。
        </p>
      </div>

      <div class="actions">
        <el-button
          type="primary"
          class="grant-submit"
          :loading="submitting"
          @click="onSubmit"
        >
          提交授权
        </el-button>
      </div>

      <!-- 部分失败：HTTP 200 但逐条有原因，必须看得见 -->
      <el-alert
        v-if="failedItems.length"
        type="warning"
        show-icon
        :closable="false"
        class="fail-alert"
        :title="`部分成功：成功 ${successCount} 条，失败 ${failedItems.length} 条`"
      >
        <ul class="fail-list">
          <li v-for="(f, i) in failedItems" :key="i">
            <span class="mono">{{ f.subjectId }}</span>
            <span class="muted">（错误编号 {{ f.code }}）</span>
            {{ f.message }}
          </li>
        </ul>
        <div class="muted">
          这条请求整体是成功的（HTTP 200）—— 逐条失败是业务语义，不是系统故障。
        </div>
      </el-alert>
    </div>

    <el-divider />

    <!-- 名单 -->
    <div class="section">
      <div class="section-head">
        <strong>已有授权</strong>
        <span class="muted">共 {{ total }} 条</span>
        <div class="spacer" />
        <el-select
          v-model="listQuery.subjectType"
          class="filter-type"
          clearable
          placeholder="全部主体"
          @change="() => { listQuery.pageNum = 1; loadList() }"
        >
          <el-option label="只看部门" value="DEPT" />
          <el-option label="只看用户" value="USER" />
        </el-select>
        <el-button :loading="listLoading" @click="loadList">刷新</el-button>
      </div>

      <el-alert
        v-if="listError"
        type="error"
        show-icon
        :closable="false"
        :title="listError"
        style="margin-bottom: 10px"
      />

      <el-table v-loading="listLoading" :data="rows" size="small" empty-text="还没有任何授权">
        <el-table-column label="主体类型" width="90">
          <template #default="{ row }">
            <el-tag size="small" :type="row.subjectType === 'DEPT' ? 'warning' : 'info'" effect="plain">
              {{ row.subjectType === 'DEPT' ? '部门' : '用户' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="主体" min-width="160">
          <template #default="{ row }">
            <!-- subjectName 为 null 是真实状态（主体被停用/删除），显示 ID 而不是空白 -->
            <span v-if="row.subjectName">{{ row.subjectName }}</span>
            <span v-else class="muted">已失效主体（ID={{ row.subjectId }}）</span>
          </template>
        </el-table-column>
        <el-table-column label="权限" width="90">
          <template #default="{ row }">{{ permLabel(row.permLevel) }}</template>
        </el-table-column>
        <el-table-column label="含子部门" width="94">
          <template #default="{ row }">
            <span v-if="row.subjectType === 'USER'" class="muted">—</span>
            <span v-else>{{ row.includeSubDept ? '是' : '否' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="授权人" width="110">
          <template #default="{ row }">{{ row.grantedByName || '—' }}</template>
        </el-table-column>
        <el-table-column label="授权时间" min-width="160">
          <template #default="{ row }">{{ formatTime(row.grantedAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="90" fixed="right">
          <template #default="{ row }">
            <el-button link type="danger" class="btn-revoke" @click="onRevoke(row)">取消</el-button>
          </template>
        </el-table-column>
      </el-table>

      <el-pagination
        class="pager"
        background
        layout="total, prev, pager, next"
        :total="total"
        :current-page="listQuery.pageNum"
        :page-size="listQuery.pageSize"
        @current-change="(v) => { listQuery.pageNum = v; loadList() }"
      />

      <p class="muted foot">
        具备该库只读及以上权限的成员均可查看授权名单（全员可读库对全体登录用户可见）；取消授权需要管理权限。
      </p>
    </div>

    <template #footer>
      <el-button @click="emit('update:modelValue', false)">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.section-head {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}

.section-head .spacer {
  flex: 1;
}

.grant-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.col-type {
  width: 92px;
  flex: none;
}

.col-subject {
  flex: 1;
  min-width: 180px;
}

.col-level {
  width: 104px;
  flex: none;
}

.opt-hint {
  margin-left: 8px;
  font-size: 12px;
}

.switches {
  margin: 12px 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.danger-text {
  color: var(--danger);
}

.replace-warn {
  margin: 4px 0 0 24px;
  color: var(--danger);
  font-size: 12px;
  line-height: 1.6;
}

.actions {
  display: flex;
  justify-content: flex-end;
}

.fail-alert {
  margin-top: 12px;
}

.fail-list {
  margin: 6px 0;
  padding-left: 20px;
  line-height: 1.9;
}

.filter-type {
  width: 140px;
}

.pager {
  margin-top: 12px;
  justify-content: flex-end;
}

.mono {
  font-family: var(--font-mono);
}

.foot {
  margin-top: 12px;
  line-height: 1.8;
}

@media (max-width: 640px) {
  .grant-row {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
    gap: 10px;
    padding-bottom: 14px;
    margin-bottom: 14px;
    border-bottom: 1px solid var(--line-soft);
  }

  .col-type,
  .col-subject,
  .col-level {
    min-width: 0;
    width: 100%;
  }

  .col-subject {
    grid-column: 1 / -1;
    grid-row: 2;
  }

  .col-type {
    grid-column: 1;
    grid-row: 1;
  }

  .col-level {
    grid-column: 2;
    grid-row: 1;
  }

  .btn-del-row {
    grid-column: 2;
    grid-row: 3;
    justify-self: end;
    margin-left: 0;
  }

  .filter-type {
    width: 100%;
  }

  .pager {
    justify-content: flex-start;
    overflow-x: auto;
  }
}
</style>
