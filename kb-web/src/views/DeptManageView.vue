<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { deptApi } from '@/api'
import { useUserStore } from '@/stores/user'
import NoPermissionState from '@/components/NoPermissionState.vue'

const currentUser = useUserStore()
const isAdmin = computed(() => currentUser.isAdmin)

const loading = ref(false)
const tree = ref([])
const errorMessage = ref('')

const treeProps = { label: 'name', children: 'children' }

async function load() {
  if (!isAdmin.value) return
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

const parentOptions = computed(() => [
  { id: '0', name: '（作为根部门）', children: [] },
  ...tree.value,
])

function openCreate(parent) {
  form.name = ''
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
    if (!e?.displayMessage) ElMessage.error(e?.message || '创建失败')
  } finally {
    submitting.value = false
  }
}

onMounted(load)
</script>

<template>
  <div>
    <NoPermissionState
      v-if="!isAdmin"
      page-title="部门管理"
      title="你没有查看部门管理的权限"
      reason="部门的查看与维护属于知识库管理员职责，普通账号没有管理入口"
      hint="日常使用问答、知识库与文档无需了解部门结构；如需调整所属部门或权限，请联系知识库管理员。"
    />

    <template v-else>
      <div class="toolbar">
        <h1 class="title">部门管理</h1>
        <div class="spacer" />
        <el-button :loading="loading" @click="load">
          <el-icon><Refresh /></el-icon>
          <span>刷新</span>
        </el-button>
        <el-button type="primary" class="btn-create-dept" @click="openCreate(null)">
          <el-icon><Plus /></el-icon>
          <span>新建部门</span>
        </el-button>
      </div>

      <p class="page-lede">
        组织架构决定知识库的默认可见范围。部门树登录即可查看，新增部门只对管理员开放。
      </p>

      <el-alert
        v-if="errorMessage"
        type="error"
        show-icon
        :closable="false"
        :title="errorMessage"
        style="margin-bottom: 14px"
      />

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
              <span class="dept-count">直属 {{ data.userCount }} 人</span>
              <el-button
                link
                type="primary"
                size="small"
                class="dept-add-child"
                @click.stop="openCreate(data)"
              >
                <el-icon><Plus /></el-icon>
                <span>新建子部门</span>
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
    </template>
  </div>
</template>

<style scoped>
.toolbar {
  margin-bottom: 10px;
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

.tree-card {
  min-height: 220px;
  padding: 18px 20px;
}

.dept-tree :deep(.el-tree-node__content) {
  height: 44px;
  margin-bottom: 2px;
  padding-right: 10px;
}

.dept-node {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: 1;
  min-width: 0;
}

.dept-name {
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
}

.dept-count {
  color: var(--ink-3);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

.dept-add-child {
  margin-left: auto;
  min-height: 28px;
  padding: 3px 10px;
  border-radius: 8px;
  opacity: 0.68;
  transition: opacity 0.16s ease, background-color 0.14s ease;
}

.dept-add-child :deep(span) {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.dept-tree :deep(.el-tree-node__content:hover) .dept-add-child,
.dept-add-child:hover,
.dept-add-child:focus-visible {
  opacity: 1;
  background: var(--pine-soft);
}

@media (max-width: 640px) {
  .title {
    font-size: 25px;
  }

  .dept-add-child {
    opacity: 1;
  }
}
</style>
