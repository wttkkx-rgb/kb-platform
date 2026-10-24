<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { kbApi, chatApi, aiConfigApi } from '@/api'
import { useUserStore } from '@/stores/user'

/**
 * 业务首页（2026-10-24 由「概览自检页」改造而来）。
 *
 * 原来这页是开发期的骨架自检（连通性探针 + 能力清单），对普通员工毫无意义。
 * 自检内容已迁到**管理员专属**的「系统自检」页（/system-status，见 StatusView）。
 * 这一页现在做员工真正用得上的三件事：
 *   1. 一行欢迎语（名字 + 角色 + 今天日期）；
 *   2. 三张数据卡：「我能看到的知识库」「我的历史会话」「AI 是否已配置」（引导模型配置）；
 *   3. 快捷入口卡片（问答 / 文档 / 知识库），管理员多一张「系统自检」。
 *
 * 数据全部来自对当前登录人**已经做过权限过滤**的只读接口，不暴露任何管理数据。
 */
const router = useRouter()
const user = useUserStore()

const today = (() => {
  const d = new Date()
  const week = ['日', '一', '二', '三', '四', '五', '六'][d.getDay()]
  return `${d.getMonth() + 1} 月 ${d.getDate()} 日 星期${week}`
})()

const kbTotal = ref(null)
const sessionTotal = ref(null)
const aiConfigured = ref(false)
const loaded = ref(false)

const isAdmin = computed(() => user.isAdmin)
const displayRoles = computed(() =>
  (user.roles || []).map((r) => (r === 'KB_ADMIN' ? '知识库管理员' : r)).join('、') || '普通用户')

onMounted(async () => {
  // 首页的数据卡是"锦上添花"，任何一张拿不到都不该把首页打成错误页
  try {
    const kbs = await kbApi.page({ pageNum: 1, pageSize: 5 })
    kbTotal.value = typeof kbs?.total === 'number' ? kbs.total : 0
  } catch {
    kbTotal.value = null
  }
  try {
    const sessions = await chatApi.sessions({ pageNum: 1, pageSize: 5 })
    sessionTotal.value = typeof sessions?.total === 'number' ? sessions.total : 0
  } catch {
    sessionTotal.value = null
  }
  try {
    const cfg = await aiConfigApi.get()
    // 后端返回「已配置过」= 有 chatModel 且有 Key（hasApiKey 为 true）
    aiConfigured.value = Boolean(cfg?.chatModel && cfg?.hasApiKey)
  } catch {
    aiConfigured.value = false
  }
  loaded.value = true
})

function go(name) {
  router.push({ name })
}
</script>

<template>
  <div class="home">
    <div class="hero home-hero">
      <h2 class="greeting">你好，{{ user.displayName || user.username }}</h2>
      <p class="muted">
        今天是 {{ today }} · 你的角色：{{ displayRoles }}
        <el-tag v-if="isAdmin" size="small" type="warning" effect="plain" style="margin-left: 6px">KB_ADMIN</el-tag>
      </p>
      <p class="hint">
        在这里，你可以直接向公司的知识库提问（含你在的部门能看的内容），
        也可以自己维护有权限的知识库与文档。不会用的地方点着看就行，改不坏数据。
      </p>
    </div>

    <el-alert
      v-if="loaded && !aiConfigured"
      type="info"
      show-icon
      :closable="false"
      class="config-hint"
      title="问答前先配一次模型，各账号独立，配完永久有效"
    >
      <template #default>
        <el-button link type="primary" @click="go('ai-settings')">去「我的 AI 设置」配置</el-button>
      </template>
    </el-alert>

    <el-row :gutter="16" class="stat-row">
      <el-col :xs="24" :sm="8">
        <el-card shadow="never" class="stat-card stat-kb" @click="go('kb')">
          <div class="stat-num">{{ kbTotal === null ? '—' : kbTotal }}</div>
          <div class="stat-label">我能看到的知识库</div>
        </el-card>
      </el-col>
      <el-col :xs="24" :sm="8">
        <el-card shadow="never" class="stat-card stat-session" @click="go('chat')">
          <div class="stat-num">{{ sessionTotal === null ? '—' : sessionTotal }}</div>
          <div class="stat-label">我的历史会话</div>
        </el-card>
      </el-col>
      <el-col :xs="24" :sm="8">
        <el-card shadow="never" class="stat-card" @click="go('ai-settings')">
          <div class="stat-num">
            <el-tag :type="aiConfigured ? 'success' : 'warning'" size="small" effect="light">
              {{ aiConfigured ? '已配置' : '未配置' }}
            </el-tag>
          </div>
          <div class="stat-label">我的 AI 模型</div>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="entry-card">
      <template #header><strong>快捷入口</strong></template>
      <div class="entries">
        <div class="entry entry-chat" @click="go('chat')">
          <el-icon><ChatDotRound /></el-icon>
          <div class="entry-body">
            <div class="entry-title">智能问答</div>
            <div class="entry-sub muted">向公司知识库提问，答案带引用</div>
          </div>
        </div>
        <div class="entry entry-docs" @click="go('docs')">
          <el-icon><Document /></el-icon>
          <div class="entry-body">
            <div class="entry-title">文档</div>
            <div class="entry-sub muted">浏览与下载你有权限看到的文档</div>
          </div>
        </div>
        <div class="entry entry-kb" @click="go('kb')">
          <el-icon><Collection /></el-icon>
          <div class="entry-body">
            <div class="entry-title">知识库</div>
            <div class="entry-sub muted">建库、传文档、授权给部门</div>
          </div>
        </div>
        <div v-if="isAdmin" class="entry entry-status" @click="go('system-status')">
          <el-icon><Monitor /></el-icon>
          <div class="entry-body">
            <div class="entry-title">系统自检</div>
            <div class="entry-sub muted">连通性探针与平台进度清单（管理员）</div>
          </div>
        </div>
      </div>
    </el-card>
  </div>
</template>

<style scoped>
.hero {
  margin-bottom: 16px;
}

.greeting {
  margin: 0 0 6px;
  font-size: 22px;
}

.hint {
  margin: 10px 0 0;
  color: #606266;
  line-height: 1.8;
}

.config-hint {
  margin-bottom: 16px;
}

.stat-row {
  margin-bottom: 16px;
}

.stat-card {
  cursor: pointer;
  text-align: center;
  transition: box-shadow 0.15s ease;
}

.stat-card:hover {
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.08);
}

.stat-num {
  font-size: 30px;
  font-weight: 600;
  line-height: 1.4;
}

.stat-label {
  color: #909399;
  font-size: 13px;
}

.entries {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(230px, 1fr));
  gap: 12px;
}

.entry {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px;
  border: 1px solid #ebeef5;
  border-radius: 6px;
  cursor: pointer;
  transition: background 0.15s ease, border-color 0.15s ease;
}

.entry:hover {
  background: #f5f7fa;
  border-color: #409eff;
}

.entry .el-icon {
  font-size: 26px;
  color: #409eff;
}

.entry-body {
  min-width: 0;
}

.entry-title {
  font-size: 15px;
  font-weight: 600;
}

.entry-sub {
  font-size: 12px;
  margin-top: 2px;
}
</style>