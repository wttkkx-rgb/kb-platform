<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { deptApi } from '@/api'
import { useUserStore } from '@/stores/user'

/**
 * 部门管理（文档 §3.2.1、§3.2.2）。
 *
 * <p><b>2026-10-24 起按「管理入口收口」处理，与用户管理同一口径</b>：
 *   - 非管理员<b>看不到菜单</b>；直达 URL 只看到无权限说明面板，
 *     并且**不发任何 {@code /api/depts} 请求**（load 里第一行就 return）；
 *   - {@code GET /api/depts/tree} 后端仍只要求登录 —— 那是给<b>授权弹窗</b>
 *     （选授权部门）用的公共数据源：弹窗只对有 MANAGE 权限的人可点，
 *     普通员工走不到那个入口。所以"接口放开、页面收紧"，两件事不冲突；
 *   - {@code POST /api/depts} 要求 KB_ADMIN（后端 {@code @PreAuthorize} 兜底）。
 *
 * <p>本页的管理区（树 / 新建按钮 / 新建弹窗）整体只对管理员渲染。

 * <p>{@code userCount} 是<b>直属人数</b>（不含子部门），与文档 §3.2.1 的示例一致
 * （那个例子里总公司是 0、技术部是 12）。想看总数得递归加子节点。
 */

const currentUser = useUserStore()
const isAdmin = computed(() => currentUser.isAdmin)

const loading = ref(false)
const tree = ref([])
const errorMessage = ref('')

const treeProps = { label: 'name', children: 'children' }

async function load() {
  // 非管理员不发请求：页面只显示无权限说明（与 UserListView 的 load 同一口径）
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
    <!-- 非管理员：和用户管理同款的说明面板，不发任何请求 -->
    <div v-if="!isAdmin" class="no-perm">
      <p class="no-perm-title">你没有查看部门管理的权限</p>
      <p>
        部门的查看与新建属于<b>知识库管理员（KB_ADMIN）</b>的职责，
        普通账号没有查看入口。
      </p>
      <p>
        当前账号的角色：<el-tag v-for="r in currentUser.roles" :key="r" size="small" effect="plain" style="margin-right: 6px">{{ r }}</el-tag>
      </p>
      <p class="muted">
        你平时用不到这一页：问答、知识库、文档的使用都不需要知道部门怎么建的。
        需要别人帮你开权限，找知识库管理员。
      </p>
    </div>

    <template v-else>
      <div class="toolbar">
        <h2 class="title">部门管理</h2>
        <div class="spacer" />
        <el-button :loading="loading" @click="load">
          <el-icon><Refresh /></el-icon>
          <span>刷新</span>
        </el-button>
        <!-- 写入口只对 KB_ADMIN 显示；后端 POST /api/depts 也有 @PreAuthorize 兜底 -->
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
        style="margin-bottom: 12px"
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
              <span class="muted dept-count">直属 {{ data.userCount }} 人</span>
              <el-button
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
    </template>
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

.tree-card {
  min-height: 220px;
  padding: 14px 16px;
}

.dept-tree :deep(.el-tree-node__content) {
  height: 42px;
}

.dept-node {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.dept-name {
  color: var(--ink);
  font-size: 13px;
  font-weight: 500;
}

.dept-count {
  font-size: 12px;
}

.dept-add-child {
  opacity: 0;
  transition: opacity 0.16s ease;
}

.dept-tree :deep(.el-tree-node__content:hover) .dept-add-child,
.dept-add-child:focus-visible {
  opacity: 1;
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

@media (max-width: 640px) {
  .title {
    font-size: 26px;
  }

  .dept-add-child {
    opacity: 1;
  }
}
</style>
