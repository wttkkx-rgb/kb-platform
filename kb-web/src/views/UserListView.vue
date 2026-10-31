<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { deptApi, userApi } from '@/api'
import { useUserStore } from '@/stores/user'

/**
 * 用户管理（文档 §3.2.3 ~ §3.2.6）。
 *
 * 这一页有一个**和别的页面不一样的地方，值得先说清楚**：
 * 后端 `UserController` 的 `@PreAuthorize("hasRole('KB_ADMIN')")` 打在**类**上，
 * 也就是 `/api/users/**` 整块都要求管理员 —— 连"列表"都读不到。
 * 所以这里不是"隐藏几个写操作按钮"，而是整页对非管理员不可用。
 *
 * 由此带来一条实现要求：**非管理员进来时一个请求都不许发**。
 * 否则页面一挂载就是一条 403，http 拦截器会弹一个红色 toast，
 * 用户看到的是"系统报错了"，而不是"你没有这个权限、去找管理员"。
 * 见 {@link load} 里的第一行 `if (!isAdmin.value) return`。
 *
 * 另外两处"后端会拒绝、所以前端也得挡住"的地方：
 *   - 禁用自己、重置自己的密码 —— 后端 `guardNotSelf` 直接拒（防夺权）。
 *     按钮对本人置灰并给出原因，别让用户点了才知道不行。
 */

const currentUser = useUserStore()
const isAdmin = computed(() => currentUser.isAdmin)
const myId = computed(() => currentUser.profile?.id || '')

const ROLE_OPTIONS = [
  { value: 'USER', label: '普通用户', hint: '能看被授权的知识库、能问答' },
  { value: 'KB_ADMIN', label: '知识库管理员', hint: '另外能建/删知识库、管用户与部门' },
]
const roleLabel = (code) => ROLE_OPTIONS.find((r) => r.value === code)?.label || code

const loading = ref(false)
const rows = ref([])
const total = ref(0)
const errorMessage = ref('')

// 部门树：既是列表的筛选条件，也是用户表单里"所属部门"的下拉数据源。
// 读接口只要登录，所以非管理员也能拿到 —— 只是这一页对非管理员整页不渲染内容。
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
    // 树拉不到不该让整页报错：用户列表本身还能用，只是筛选和下拉是空的。
    // 这里刻意不弹提示，打扰用户又解决不了问题。
    deptTree.value = []
  }
}

async function load() {
  // 见文件头：非管理员一个请求都不发
  if (!isAdmin.value) return

  loading.value = true
  errorMessage.value = ''
  try {
    const page = await userApi.page({
      // 空串会被后端当成"没传"吗？不会 —— 所以这里自己转成 undefined，别把 "" 发出去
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
    // 403 的 toast 拦截器已经弹过一次了，这里只是把"整页用不了"的原因留在页面上，
    // 免得用户只看到一个空表格、以为"系统里就没有用户"。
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

/* ---------------- 新建 / 编辑 ---------------- */

const dialogVisible = ref(false)
/** 'create' | 'edit' —— 只影响"哪些字段可编辑/必填"，不影响提交路径 */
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

// 规则随模式变：编辑时不该出现"密码必填"（编辑接口根本没有密码字段，
// 改密码要走重置密码那个独立入口）。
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
    // 复制一份再塞进表单：直接引用 row.roles 的话，用户在弹窗里改完点取消，
    // 表格上那一行也会跟着变（同一个数组对象）。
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
      // 只提交"可能改了的"字段。全量提交也没错（后端按字段可选处理），
      // 但把 username 一起发过去会让人以为能改登录名 —— 实际后端根本不读它。
      await userApi.update(editingId.value, {
        nickname: form.nickname.trim(),
        deptId: form.deptId,
        roles: form.roles,
        status: form.status,
      })
      // 改部门/改角色/停用都会让后端作废该用户的 token，这是有意为之（旧 token 里带旧部门）
      ElMessage.success('已保存。若改了部门或角色，该用户需要重新登录')
    }
    dialogVisible.value = false
    await load()
  } catch (e) {
    // ⚠️ 这个文件里 4 处 catch 都是同一个写法，别改回 `ElMessage.error(e?.displayMessage || ...)`：
    // `api/http.js` 对**所有**被拒的请求已经用后端 message 弹过 toast 了，而它挂上来的
    // `displayMessage` 就是那句中文译稿。页面再弹一次，屏幕上会同时出现两条一样的红字
    // （实测确认过同类场景），看起来像撞了两个错误。
    // 只有拿不到 `displayMessage`（说明不是 axios 拒绝、而是本组件自己抛的）才自己提示。
    if (!e?.displayMessage) ElMessage.error(e?.message || '保存失败')
  } finally {
    submitting.value = false
  }
}

/* ---------------- 禁用 ---------------- */

async function onDisable(row) {
  try {
    await ElMessageBox.confirm(
      `确认禁用「${row.nickname || row.username}」？禁用后该账号无法登录，手上已签发的 token 立即失效。记录不会删除，可以再启用。`,
      '禁用用户',
      { type: 'warning', confirmButtonText: '禁用', cancelButtonText: '取消' },
    )
  } catch {
    return // 点了取消，ElMessageBox 会 reject，吞掉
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
    // 启用走的是"编辑"接口（status=1），没有单独的启用端点
    await userApi.update(row.id, { status: 1 })
    ElMessage.success('已启用')
    await load()
  } catch (e) {
    if (!e?.displayMessage) ElMessage.error(e?.message || '启用失败')
  }
}

/* ---------------- 重置他人密码 ---------------- */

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
    <div class="toolbar">
      <h2 class="title">用户管理</h2>
      <div class="spacer" />
      <template v-if="isAdmin">
        <el-button class="btn-create-user" type="primary" @click="openCreate">
          <el-icon><Plus /></el-icon>
          <span>新建用户</span>
        </el-button>
      </template>
    </div>

    <p v-if="isAdmin" class="page-lede">
      账号、部门与角色。停用或改动角色后，该用户当前的登录凭证会立即作废。
    </p>

    <!-- 非管理员：给出明确原因和下一步，而不是一个红色报错 -->
    <div v-if="!isAdmin" class="no-perm">
      <p class="no-perm-title">你没有查看用户管理的权限</p>
      <p>
        用户的新建、编辑、禁用与改密都属于<b>知识库管理员（KB_ADMIN）</b>的职责。
        普通账号没有查看入口，也读不到用户列表，所以这一页不提供任何内容。
      </p>
      <p>
        当前账号的角色：<el-tag v-for="r in currentUser.roles" :key="r" size="small" effect="plain" style="margin-right: 6px">{{ r }}</el-tag>
      </p>
      <p class="muted">
        需要改自己的密码？点左下角账号名 →「修改密码」。需要别人帮你开权限，找知识库管理员。
      </p>
    </div>

    <template v-else>
      <div class="page-card">
        <div class="filters">
          <el-input
            v-model="query.keyword"
            data-test="user-keyword"
            placeholder="按登录名 / 昵称搜索"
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
          <el-button type="primary" class="btn-search-user" @click="onSearch">查询</el-button>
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
          <el-table-column prop="username" label="登录名" min-width="110" />
          <el-table-column prop="nickname" label="昵称" min-width="110">
            <template #default="{ row }">{{ row.nickname || '—' }}</template>
          </el-table-column>
          <el-table-column prop="deptName" label="部门" min-width="110">
            <template #default="{ row }">{{ row.deptName || '—' }}</template>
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
          <el-table-column label="状态" width="80">
            <template #default="{ row }">
              <el-tag :type="row.status === 1 ? 'success' : 'danger'" size="small">
                {{ row.status === 1 ? '启用' : '已禁用' }}
              </el-tag>
            </template>
          </el-table-column>
          <!-- 210 而不是 170：ISO-8601 带时区的时间串有 29 个字符，
               给窄了会在单元格里折成两行，看起来像渲染出错 -->
          <el-table-column prop="createdAt" label="创建时间" min-width="160" />
          <el-table-column label="操作" width="220" fixed="right">
            <template #default="{ row }">
              <!--
                三个操作放进同一个 flex 容器：本人那行的「禁用 / 重置密码」外面包了
                el-tooltip 的 <span>（要显示"为什么置灰"），而 Element Plus 的
                `.el-button + .el-button` 间距只看相邻兄弟 —— 一旦中间隔了 span，
                间距和垂直对齐就和别人不一样了（2026-10-25 用户反馈"管理员后面三个操作
                和其他两个用户位置不一致"）。用 flex + gap 统一，间距不再依赖兄弟选择器。
              -->
              <div class="row-actions">
                <el-button link type="primary" class="btn-row-edit" @click="openEdit(row)">编辑</el-button>

                <!-- 后端 guardNotSelf 会拒绝"禁用自己"，按钮先置灰并说明原因 -->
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

    <!-- 新建 / 编辑 -->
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
          <!-- 外面这层 div 不是样式需要，是为了真机验证脚本能稳定点中它。
               el-tree-select 的 $attrs 会落到内层 input 上，而弹层要触发的是
               `.el-select__wrapper` 上的点击 —— 直接给组件加 class 定位不可靠。 -->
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
          <!-- 自己那一行禁用后会永久锁死（管理端接口全要 KB_ADMIN，
               唯一的那个管理员把自己禁了，接口层再也救不回来），
               所以后端 guardNotSelf 直接拒。前端也一起禁掉，别让人点了才知道不行。 -->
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

    <!-- 管理员重置他人密码 -->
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
  margin-bottom: 12px;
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

.page-lede {
  max-width: 66ch;
  margin: 0 0 18px;
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.8;
}

.filters {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin: 0;
  padding: 13px 16px;
  border-bottom: 1px solid var(--line-soft);
}

.pager {
  margin: 0;
  padding: 13px 16px;
  border-top: 1px solid var(--line-soft);
  justify-content: flex-end;
}

/* 行操作统一容器：见模板里的注释（本人行的 tooltip <span> 会打断 el-button 相邻间距） */
.row-actions {
  display: inline-flex;
  align-items: center;
  gap: 12px;
  white-space: nowrap;
}

/* 间距交给 gap，别再让 Element Plus 的「相邻兄弟 margin-left: 12px」叠一层 */
.row-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

/* 置灰按钮外面那层 span 只负责挂 tooltip，不参与布局尺寸 */
.row-action-wrap {
  display: inline-flex;
  align-items: center;
}

/* 键盘用户 Tab 到置灰操作时给个可见焦点（按钮本身 disabled，焦点落在 span 上） */
.row-action-wrap:focus-visible {
  outline: 2px solid var(--pine);
  outline-offset: 2px;
  border-radius: var(--radius);
}

.no-perm {
  max-width: 760px;
  padding: 22px 24px;
  border: 1px solid var(--line);
  border-radius: var(--radius-surface);
  background: var(--surface);
  line-height: 1.9;
}

.no-perm-title {
  margin: 0 0 8px;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 20px;
  font-weight: 600;
}

.no-perm p {
  margin: 6px 0;
  color: var(--ink-2);
  font-size: 12px;
}

.no-perm code {
  background: var(--paper-soft);
  padding: 1px 5px;
  font-size: 11px;
}

@media (max-width: 640px) {
  .title {
    font-size: 26px;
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
