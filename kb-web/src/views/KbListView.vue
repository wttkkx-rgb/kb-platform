<script setup>
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { kbApi } from '@/api'
import KbFormDialog from '@/components/KbFormDialog.vue'
import KbDetailDrawer from '@/components/KbDetailDrawer.vue'
import KbAuthorizeDialog from '@/components/KbAuthorizeDialog.vue'

/**
 * 知识库列表（文档 §3.3.1 / §3.3.2）。接口 `GET /api/kb` 已经落地，
 * 所以这里**不再有** #23 之前那套「后端还没实现 → notImplemented」分支。
 *
 * ★ 一处必须先讲清的取舍：**权限按钮一律显示，不按权限隐藏。**
 *
 * `GET /api/kb` 只返回「你有权访问的库」（owner ∪ INTERNAL ∪ USER 授权 ∪ DEPT 授权），
 * 而"你有权**访问**"和"你有权**管理**"是两件事 —— 编辑/删除/授权都要该库的 MANAGE，
 * 但列表项里**根本没有**"我对这个库是什么权限"这个字段（后端 KbVO 没下发）。
 *
 * 也别想用 `ownerName === 当前用户昵称` 去猜：被授到 MANAGE 的人**不是** owner，
 * 这么猜会把合法的管理入口藏掉。
 *
 * 所以两种做法只能选一个：
 *   - 误藏：按猜的权限隐藏按钮 → 真正有管理权的人看不到入口，
 *     会以为"这功能还没做"，这是最糟的一种（他连试都试不了）。
 *   - 误显示：按钮就放在那儿，没权限点了由后端拒（`10003` / HTTP 403），
 *     代价是"点一下、被告知不行"。
 * 这里选**误显示**，并且把权限规则写在表格下方（`.perm-note`）——
 * 让"被拒"变成可预期的事，而不是一次莫名其妙的失败。
 *
 * 注意：错误提示**不在这里再弹一遍**。`api/http.js` 对真实 HTTP 错误
 * （403/404/5xx）已经用后端返回的 message 弹过 toast 了，这里再弹就是两条一样的信息。
 * 唯一自己处理的是业务码 `20002` —— 它不是错误，是"要不要级联删除"的分支条件。
 */
const loading = ref(false)
const rows = ref([])
const total = ref(0)
const errorMessage = ref('')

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
        '继续的话会连这些文档一起级联删除。' +
        '⚠️ 级联目前只覆盖数据库：对象存储里的原始文件、向量库里已经写入的切片都还没有接上清理。',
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
      <el-button type="primary" class="btn-create-kb" @click="openCreate">新建知识库</el-button>
    </div>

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
        empty-text="暂无数据"
      >
        <el-table-column prop="id" label="ID" width="180" show-overflow-tooltip />
        <el-table-column prop="name" label="名称" min-width="180" show-overflow-tooltip />
        <el-table-column prop="code" label="英文标识" min-width="120">
          <template #default="{ row }">
            <span class="mono">{{ row.code || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="可见性" width="110">
          <template #default="{ row }">
            <el-tag :type="row.visibility === 'INTERNAL' ? 'warning' : 'info'" size="small">
              {{ row.visibility === 'INTERNAL' ? '全员可读' : '私有' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="ownerName" label="创建人" width="110">
          <template #default="{ row }">{{ row.ownerName || '—' }}</template>
        </el-table-column>
        <el-table-column prop="docCount" label="文档数" width="90" />
        <el-table-column prop="createdAt" label="创建时间" min-width="170" />
        <el-table-column label="操作" width="240" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" class="btn-kb-detail" @click="openDetail(row)">
              详情
            </el-button>
            <el-button link type="primary" class="btn-kb-auth" @click="openAuthorize(row)">
              授权
            </el-button>
            <el-button link type="primary" class="btn-kb-edit" @click="openEdit(row)">
              编辑
            </el-button>
            <el-button link type="danger" class="btn-kb-delete" @click="onDelete(row)">
              删除
            </el-button>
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

      <p class="muted perm-note">
        列表只显示你有权访问的知识库。「编辑 / 授权 / 删除」需要该库的<b>管理</b>权限 ——
        只有创建人、以及被授到「管理」的人才能操作。接口没有告诉前端"你对每个库是什么权限"，
        所以这里**不按权限隐藏按钮**：点了被拒，说明你在这个库上只有只读权限。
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
  margin-bottom: 14px;
  flex-wrap: wrap;
}

.title {
  margin: 0;
  font-size: 18px;
}

.spacer {
  flex: 1;
}

.pager {
  margin-top: 14px;
  justify-content: flex-end;
}

.perm-note {
  margin: 10px 0 0;
  font-size: 12px;
  line-height: 1.9;
}

.mono {
  font-family: Consolas, Monaco, monospace;
}
</style>
