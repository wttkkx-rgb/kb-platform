<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { deptApi } from '@/api'
import { useUserStore } from '@/stores/user'

/**
 * 部门管理（文档 §3.2.1、§3.2.2）。
 *
 * 这一页的权限口径与「用户管理」**不同**，是照后端来的，不是随手定的：
 *   - `GET /api/depts/tree` 只要求登录 —— 所以**普通用户也看得到这棵树**。
 *     部门树是很多地方的公共数据（授权时选部门、用户表单里选所属部门），
 *     把它锁成管理员专属会把普通用户的功能一起锁死。
 *   - `POST /api/depts` 要求 KB_ADMIN —— 所以**新建入口只对管理员显示**。
 *
 * 也就是说，非管理员进这一页看到的是"能看的树 + 没有写按钮"，
 * 而不是"整页不可用"。这跟 UserListView 的处理是刻意不一样的。
 *
 * `userCount` 是<b>直属人数</b>（不含子部门），与文档 §3.2.1 的示例一致
 * （那个例子里总公司是 0、技术部是 12）。想看总数得递归加子节点。
 */

const currentUser = useUserStore()
const isAdmin = computed(() => currentUser.isAdmin)

const loading = ref(false)
const tree = ref([])
const errorMessage = ref('')

const treeProps = { label: 'name', children: 'children' }

async function load() {
  loading.value = true
  errorMessage.value = ''
  try {
    tree.value = (await deptApi.tree()) || []
  } catch (e) {
    tree.value = []
    errorMessage.value = e?.displayMessage || e?.message || '加载失败'
  } finally {
    loading.value = false
  }
}

/* ---------------- 新建部门 ---------------- */

const dialogVisible = ref(false)
const formRef = ref()
const submitting = ref(false)
const form = reactive({ name: '', parentId: '0', sort: 0 })

const rules = {
  name: [
    { required: true, message: '请输入部门名称', trigger: 'blur' },
    { max: 32, message: '部门名称不能超过 32 个字符', trigger: 'blur' },
  ],
  parentId: [{ required: true, message: '请选择上级部门', trigger: 'change' }],
}

// 上级部门的下拉数据要带一个"作为根部门"的选项：后端约定根节点的 parentId 是字符串 "0"。
// 这个 0 不是"某个部门"，所以不能在树里找，必须自己造一个节点。
const parentOptions = computed(() => [
  { id: '0', name: '（作为根部门）', children: [] },
  ...tree.value,
])

function openCreate(parent) {
  form.name = ''
  // 从某一行的「新建子部门」点进来时，默认上级就是那一行
  form.parentId = parent?.id || '0'
  form.sort = 0
  dialogVisible.value = true
  formRef.value?.clearValidate()
}

async function onSubmit() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  submitting.value = true
  try {
    await deptApi.create({
      name: form.name.trim(),
      parentId: form.parentId,
      sort: Number(form.sort) || 0,
    })
    dialogVisible.value = false
    ElMessage.success('部门已创建')
    await load()
  } catch (e) {
    // http.js 已经用后端 message 弹过提示了 —— 这里再弹一次会变成两条一样的红字
    // （同 UserListView 里的说明）
    if (!e?.displayMessage) ElMessage.error(e?.message || '创建失败')
  } finally {
    submitting.value = false
  }
}

onMounted(load)
</script>

<template>
  <div>
    <div class="toolbar">
      <h2 class="title">部门管理</h2>
      <div class="spacer" />
      <el-button :loading="loading" @click="load">
        <el-icon><Refresh /></el-icon>
        <span>刷新</span>
      </el-button>
      <!-- 写入口只对 KB_ADMIN 显示；后端 POST /api/depts 也有 @PreAuthorize 兜底 -->
      <el-button v-if="isAdmin" type="primary" class="btn-create-dept" @click="openCreate(null)">
        <el-icon><Plus /></el-icon>
        <span>新建部门</span>
      </el-button>
    </div>

    <el-alert
      v-if="errorMessage"
      type="error"
      show-icon
      :closable="false"
      :title="errorMessage"
      style="margin-bottom: 12px"
    />

    <div class="muted tip">
      部门树是公共数据，登录即可查看；新建部门需要知识库管理员（KB_ADMIN）角色。
      <template v-if="!isAdmin">当前账号没有该角色。</template>
    </div>

    <div v-loading="loading" class="page-card tree-card">
      <el-tree
        class="dept-tree"
        :data="tree"
        node-key="id"
        default-expand-all
        :expand-on-click-node="false"
        :props="treeProps"
        empty-text="还没有任何部门"
      >
        <template #default="{ data }">
          <span class="dept-node">
            <span class="dept-name">{{ data.name }}</span>
            <span class="muted dept-count">直属 {{ data.userCount }} 人</span>
            <!-- 只对管理员显示：非管理员的树是只读的 -->
            <el-button
              v-if="isAdmin"
              link
              type="primary"
              size="small"
              class="dept-add-child"
              @click.stop="openCreate(data)"
            >
              新建子部门
            </el-button>
          </span>
        </template>
      </el-tree>
    </div>

    <el-dialog
      class="dept-dialog"
      v-model="dialogVisible"
      title="新建部门"
      width="480px"
      :close-on-click-modal="false"
    >
      <el-form ref="formRef" :model="form" :rules="rules" label-width="90px" @submit.prevent>
        <el-form-item label="部门名称" prop="name">
          <el-input v-model="form.name" data-test="dept-name" placeholder="不超过 32 个字符" />
        </el-form-item>
        <el-form-item label="上级部门" prop="parentId">
          <el-tree-select
            v-model="form.parentId"
            data-test="dept-parent"
            :data="parentOptions"
            :props="treeProps"
            node-key="id"
            check-strictly
            default-expand-all
            :render-after-expand="false"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="排序" prop="sort">
          <el-input-number v-model="form.sort" :min="0" :max="9999" />
          <span class="muted" style="margin-left: 8px">同级按它升序排列，不填按 0</span>
        </el-form-item>
      </el-form>

      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" class="dept-submit" :loading="submitting" @click="onSubmit">
          确定
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.title {
  margin: 0;
  font-size: 18px;
}

.tip {
  margin-bottom: 10px;
}

.tree-card {
  min-height: 200px;
}

.dept-node {
  display: flex;
  align-items: center;
  gap: 10px;
}

.dept-name {
  font-size: 14px;
}

.dept-count {
  font-size: 12px;
}
</style>
