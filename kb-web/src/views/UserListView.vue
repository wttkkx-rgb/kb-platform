<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { deptApi, userApi } from '@/api'
import { useUserStore } from '@/stores/user'
import { formatTime, useNarrowScreen } from '@/utils/format'
import NoPermissionState from '@/components/NoPermissionState.vue'

const currentUser = useUserStore()
const isAdmin = computed(() => currentUser.isAdmin)
const myId = computed(() => currentUser.profile?.id || '')
const isNarrow = useNarrowScreen(640)

const ROLE_OPTIONS = [
  { value: 'USER', label: '普通用户', hint: '能看被授权的知识库、能问答' },
  { value: 'KB_ADMIN', label: '知识库管理员', hint: '另外能建/删知识库、管用户与部门' },
]
const roleLabel = (code) => ROLE_OPTIONS.find((r) => r.value === code)?.label || code

const loading = ref(false)
const rows = ref([])
const total = ref(0)
const errorMessage = ref('')

const deptTree = ref([])
const deptProps = { label: 'name', value: 'id', children: 'children' }

const query = reactive({
  keyword: '',
  deptId: '',
  status: null,
  pageNum: 1,
  pageSize: 10,
})

async function loadDeptTree() {
  try {
    deptTree.value = (await deptApi.tree()) || []
  } catch {
    deptTree.value = []
  }
}

async function load() {
  if (!isAdmin.value) return

  loading.value = true
  errorMessage.value = ''
  try {
    const page = await userApi.page({
      keyword: query.keyword || undefined,
      deptId: query.deptId || undefined,
      status: query.status === null ? undefined : query.status,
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

function onResetSearch() {
  query.keyword = ''
  query.deptId = ''
  query.status = null
  query.pageNum = 1
  load()
}

const dialogVisible = ref(false)
const dialogMode = ref('create')
const dialogTitle = computed(() => (dialogMode.value === 'create' ? '新建用户' : '编辑用户'))
const formRef = ref()
const submitting = ref(false)
const editingId = ref('')
const form = reactive({
  username: '',
  nickname: '',
  password: '',
  deptId: '',
  roles: ['USER'],
  status: 1,
})

const rules = computed(() => ({
  username:
    dialogMode.value === 'create'
      ? [
          { required: true, message: '请输入登录名', trigger: 'blur' },
          { min: 2, max: 32, message: '登录名长度需在 2~32 个字符之间', trigger: 'blur' },
        ]
      : [],
  nickname: [
    { required: true, message: '请输入昵称', trigger: 'blur' },
    { max: 32, message: '昵称不能超过 32 个字符', trigger: 'blur' },
  ],
  password:
    dialogMode.value === 'create'
      ? [
          { required: true, message: '请输入密码', trigger: 'blur' },
          { min: 6, max: 64, message: '密码长度需在 6~64 个字符之间', trigger: 'blur' },
        ]
      : [],
  deptId: [{ required: true, message: '请选择所属部门', trigger: 'change' }],
}))

function openCreate() {
  dialogMode.value = 'create'
  editingId.value = ''
  Object.assign(form, {
    username: '',
    nickname: '',
    password: '',
    deptId: '',
    roles: ['USER'],
    status: 1,
  })
  dialogVisible.value = true
  formRef.value?.clearValidate()
}

function openEdit(row) {
  dialogMode.value = 'edit'
  editingId.value = row.id
  Object.assign(form, {
    username: row.username,
    nickname: row.nickname || '',
    password: '',
    deptId: row.deptId || '',
    roles: [...(row.roles || [])],
    status: row.status ?? 1,
  })
  dialogVisible.value = true
  formRef.value?.clearValidate()
}

async function onSubmitForm() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  submitting.value = true
  try {
    if (dialogMode.value === 'create') {
      await userApi.create({
        username: form.username.trim(),
        nickname: form.nickname.trim(),
        password: form.password,
        deptId: form.deptId,
        roles: form.roles,
      })
      ElMessage.success('用户已创建')
    } else {
      await userApi.update(editingId.value, {
        nickname: form.nickname.trim(),
        deptId: form.deptId,
        roles: form.roles,
        status: form.status,
      })
      ElMessage.success('已保存。若改了部门或角色，该用户需要重新登录')
    }
    dialogVisible.value = false
    await load()
  } catch (e) {
    if (!e?.displayMessage) ElMessage.error(e?.message || '保存失败')
  } finally {
    submitting.value = false
  }
}

async function onDisable(row) {
  try {
    await ElMessageBox.confirm(
      `确认禁用「${row.nickname || row.username}」？禁用后该账号无法登录，手上已签发的 token 立即失效。记录不会删除，可以再启用。`,
      '禁用用户',
      { type: 'warning', confirmButtonText: '禁用', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    await userApi.remove(row.id)
    ElMessage.success('已禁用')
    await load()
  } catch (e) {
    if (!e?.displayMessage) ElMessage.error(e?.message || '禁用失败')
  }
}

async function onEnable(row) {
  try {
    await userApi.update(row.id, { status: 1 })
    ElMessage.success('已启用')
    await load()
  } catch (e) {
    if (!e?.displayMessage) ElMessage.error(e?.message || '启用失败')
  }
}

const pwdVisible = ref(false)
const pwdFormRef = ref()
const pwdSubmitting = ref(false)
const pwdTarget = ref(null)
const pwdForm = reactive({ newPassword: '', confirmPassword: '' })
const pwdRules = {
  newPassword: [
    { required: true, message: '请输入新密码', trigger: 'blur' },
    { min: 6, max: 64, message: '新密码长度需在 6~64 个字符之间', trigger: 'blur' },
  ],
  confirmPassword: [
    { required: true, message: '请再输入一次', trigger: 'blur' },
    {
      validator: (_rule, value, callback) =>
        value === pwdForm.newPassword ? callback() : callback(new Error('两次输入的新密码不一致')),
      trigger: 'blur',
    },
  ],
}

function openResetPwd(row) {
  pwdTarget.value = row
  pwdForm.newPassword = ''
  pwdForm.confirmPassword = ''
  pwdVisible.value = true
  pwdFormRef.value?.clearValidate()
}

async function onResetPwd() {
  const valid = await pwdFormRef.value?.validate().catch(() => false)
  if (!valid) return

  pwdSubmitting.value = true
  try {
    await userApi.resetPassword(pwdTarget.value.id, { newPassword: pwdForm.newPassword })
    pwdVisible.value = false
    ElMessage.success('密码已重置，请把新密码告知该用户')
  } catch (e) {
    if (!e?.displayMessage) ElMessage.error(e?.message || '重置失败')
  } finally {
    pwdSubmitting.value = false
  }
}

onMounted(async () => {
  if (!isAdmin.value) return
  await loadDeptTree()
  await load()
})
</script>

<template>
  <div>
    <NoPermissionState
      v-if="!isAdmin"
      page-title="用户管理"
      title="你没有查看用户管理的权限"
      reason="用户的新建、编辑、禁用与重置密码属于知识库管理员职责，普通账号无法读取用户列表"
      hint="需要改自己的密码？点左下角账号名 →「修改密码」。需要别人帮你开权限，找知识库管理员。"
    />

    <template v-else>
      <div class="toolbar">
        <div class="title-group">
          <h1 class="title">用户管理</h1>
          <span class="page-count">{{ total }} 人</span>
        </div>
        <div class="spacer" />
        <el-button class="btn-create-user" type="primary" @click="openCreate">
          <el-icon><Plus /></el-icon>
          <span>新建用户</span>
        </el-button>
      </div>

      <p class="page-lede">
        账号、部门与角色。停用或改动角色后，该用户当前的登录凭证会立即作废。
      </p>
      <div class="page-card">
        <div class="filters">
          <el-input
            v-model="query.keyword"
            data-test="user-keyword"
            placeholder="按登录名 / 昵称搜索"
            prefix-icon="Search"
            clearable
            style="width: 220px"
            @keyup.enter="onSearch"
          />
          <el-tree-select
            v-model="query.deptId"
            data-test="user-dept-filter"
            :data="deptTree"
            :props="deptProps"
            node-key="id"
            check-strictly
            clearable
            :render-after-expand="false"
            placeholder="按部门筛选（含子部门）"
            style="width: 220px"
          />
          <el-select
            v-model="query.status"
            data-test="user-status-filter"
            placeholder="状态"
            clearable
            style="width: 130px"
          >
            <el-option label="启用" :value="1" />
            <el-option label="已禁用" :value="0" />
          </el-select>
          <el-button class="btn-search-user" @click="onSearch">查询</el-button>
          <el-button @click="onResetSearch">重置</el-button>
        </div>

        <el-alert
          v-if="errorMessage"
          type="error"
          show-icon
          :closable="false"
          :title="errorMessage"
          style="margin-bottom: 12px"
        />

        <el-table v-loading="loading" :data="rows" size="default" empty-text="没有符合条件的用户">
          <el-table-column prop="username" label="登录名" min-width="140" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="user-login">{{ row.username }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="nickname" label="昵称" min-width="124" show-overflow-tooltip>
            <template #default="{ row }"><span class="cell-nowrap">{{ row.nickname || '—' }}</span></template>
          </el-table-column>
          <el-table-column prop="deptName" label="部门" min-width="116" show-overflow-tooltip>
            <template #default="{ row }"><span class="cell-nowrap">{{ row.deptName || '—' }}</span></template>
          </el-table-column>
          <el-table-column label="角色" min-width="150">
            <template #default="{ row }">
              <el-tag
                v-for="r in row.roles"
                :key="r"
                :type="r === 'KB_ADMIN' ? 'warning' : 'info'"
                size="small"
                effect="plain"
                style="margin-right: 6px"
              >
                {{ roleLabel(r) }}
              </el-tag>
              <span v-if="!row.roles || !row.roles.length" class="muted">无</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="96">
            <template #default="{ row }">
              <el-tag :type="row.status === 1 ? 'success' : 'danger'" size="small">
                {{ row.status === 1 ? '启用' : '已禁用' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="创建时间" width="162">
            <template #default="{ row }"><span class="cell-nowrap">{{ formatTime(row.createdAt) }}</span></template>
          </el-table-column>
          <el-table-column label="操作" width="220" :fixed="isNarrow ? false : 'right'">
            <template #default="{ row }">
              <div class="row-actions">
                <el-button link type="primary" class="btn-row-edit" @click="openEdit(row)">编辑</el-button>

                <el-tooltip
                  v-if="row.id === myId"
                  content="不能禁用自己，请让另一位管理员操作"
                  placement="top"
                >
                  <span class="row-action-wrap" tabindex="0" aria-label="不能禁用自己，请让另一位管理员操作">
                    <el-button link type="danger" class="btn-row-disable" disabled>禁用</el-button>
                  </span>
                </el-tooltip>
                <el-button
                  v-else-if="row.status === 1"
                  link
                  type="danger"
                  class="btn-row-disable"
                  @click="onDisable(row)"
                >
                  禁用
                </el-button>
                <el-button
                  v-else
                  link
                  type="success"
                  class="btn-row-enable"
                  @click="onEnable(row)"
                >
                  启用
                </el-button>

                <el-tooltip
                  v-if="row.id === myId"
                  content="重置密码只能对他人使用；改自己的密码请点左下角账号名"
                  placement="top"
                >
                  <span
                    class="row-action-wrap"
                    tabindex="0"
                    aria-label="重置密码只能对他人使用；改自己的密码请点左下角账号名"
                  >
                    <el-button link type="primary" class="btn-row-pwd" disabled>重置密码</el-button>
                  </span>
                </el-tooltip>
                <el-button
                  v-else
                  link
                  type="primary"
                  class="btn-row-pwd"
                  @click="openResetPwd(row)"
                >
                  重置密码
                </el-button>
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
      </div>
    </template>

    <el-dialog
      class="user-dialog"
      v-model="dialogVisible"
      :title="dialogTitle"
      width="520px"
      :close-on-click-modal="false"
    >
      <el-form ref="formRef" :model="form" :rules="rules" label-width="90px" @submit.prevent>
        <el-form-item label="登录名" prop="username">
          <el-input
            v-model="form.username"
            data-test="user-username"
            :disabled="dialogMode === 'edit'"
            placeholder="2~32 个字符，登录用"
          />
        </el-form-item>
        <el-form-item label="昵称" prop="nickname">
          <el-input v-model="form.nickname" data-test="user-nickname" placeholder="显示名" />
        </el-form-item>
        <el-form-item v-if="dialogMode === 'create'" label="初始密码" prop="password">
          <el-input
            v-model="form.password"
            data-test="user-password"
            type="password"
            show-password
            placeholder="6~64 个字符，创建后请告知本人"
          />
        </el-form-item>
        <el-form-item label="所属部门" prop="deptId">
          <div class="field-dept">
            <el-tree-select
              v-model="form.deptId"
              data-test="user-dept"
              :data="deptTree"
              :props="deptProps"
              node-key="id"
              check-strictly
              default-expand-all
              :render-after-expand="false"
              placeholder="选择部门"
              style="width: 100%"
            />
          </div>
        </el-form-item>
        <el-form-item label="角色" prop="roles">
          <el-select
            v-model="form.roles"
            data-test="user-roles"
            multiple
            placeholder="不选表示只给默认的「普通用户」"
            style="width: 100%"
          >
            <el-option
              v-for="r in ROLE_OPTIONS"
              :key="r.value"
              :label="r.label"
              :value="r.value"
            >
              <span>{{ r.label }}</span>
              <span class="muted" style="margin-left: 8px">{{ r.hint }}</span>
            </el-option>
          </el-select>
        </el-form-item>
        <el-form-item v-if="dialogMode === 'edit'" label="状态">
          <el-radio-group v-model="form.status" :disabled="editingId === myId">
            <el-radio :value="1">启用</el-radio>
            <el-radio :value="0">禁用</el-radio>
          </el-radio-group>
          <span v-if="editingId === myId" class="muted" style="margin-left: 10px">
            不能禁用自己，请让另一位管理员操作
          </span>
        </el-form-item>
      </el-form>

      <el-alert
        v-if="dialogMode === 'edit'"
        type="info"
        :closable="false"
        title="改动部门、角色或状态后，该用户的登录凭证会立即作废，需要重新登录。"
        style="margin-top: 4px"
      />

      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button
          type="primary"
          class="user-submit"
          :loading="submitting"
          @click="onSubmitForm"
        >
          确定
        </el-button>
      </template>
    </el-dialog>

    <el-dialog
      class="reset-pwd-dialog"
      v-model="pwdVisible"
      title="重置密码"
      width="460px"
      :close-on-click-modal="false"
    >
      <el-alert
        type="warning"
        show-icon
        :closable="false"
        :title="`将重置「${pwdTarget?.nickname || pwdTarget?.username || ''}」的密码`"
        description="不需要对方原密码（管理员也拿不到）。重置不会把该用户踢下线，但新密码立即生效。"
        style="margin-bottom: 16px"
      />
      <el-form ref="pwdFormRef" :model="pwdForm" :rules="pwdRules" label-width="90px" @submit.prevent>
        <el-form-item label="新密码" prop="newPassword">
          <el-input
            v-model="pwdForm.newPassword"
            data-test="reset-new-password"
            type="password"
            show-password
            placeholder="6~64 个字符"
          />
        </el-form-item>
        <el-form-item label="确认新密码" prop="confirmPassword">
          <el-input
            v-model="pwdForm.confirmPassword"
            data-test="reset-confirm-password"
            type="password"
            show-password
            placeholder="再输入一次"
          />
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="pwdVisible = false">取消</el-button>
        <el-button
          type="primary"
          class="reset-pwd-submit"
          :loading="pwdSubmitting"
          @click="onResetPwd"
        >
          确定重置
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.toolbar {
  margin-bottom: 10px;
}

.title-group {
  display: flex;
  align-items: center;
  gap: 10px;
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

.page-lede {
  max-width: 65ch;
  margin: 0 0 18px;
  color: var(--ink-3);
  font-size: 13.5px;
  line-height: 1.75;
}

.filters {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin: 0;
  padding: 14px 18px;
  border-bottom: 1px solid var(--line-soft);
  background: var(--paper-soft);
}

.user-login {
  color: var(--ink);
  font-weight: 600;
  white-space: nowrap;
}

.cell-nowrap {
  white-space: nowrap;
}

.pager {
  margin: 0;
  padding: 14px 18px;
  border-top: 1px solid var(--line-soft);
  justify-content: flex-end;
}

.row-actions {
  display: inline-flex;
  align-items: center;
  gap: 12px;
  white-space: nowrap;
}

.row-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.row-action-wrap {
  display: inline-flex;
  align-items: center;
}

.row-action-wrap:focus-visible {
  outline: 2px solid var(--pine);
  outline-offset: 2px;
  border-radius: var(--radius);
}

@media (max-width: 640px) {
  .title {
    font-size: 25px;
  }

  .filters .el-input,
  .filters .el-select,
  .filters .el-tree-select {
    width: 100% !important;
  }

  .filters .el-button {
    flex: 1;
  }

  .pager {
    justify-content: flex-start;
    overflow-x: auto;
  }
}
</style>
