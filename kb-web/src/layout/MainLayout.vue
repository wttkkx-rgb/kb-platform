<script setup>
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/stores/user'
import ChangePasswordDialog from '@/components/ChangePasswordDialog.vue'

const route = useRoute()
const router = useRouter()
const user = useUserStore()

// 判断口径必须与 router/index.js 的 REQUIRE_AUTH 完全一致（!== 'false'，即默认开）。
// 两边写成不同口径时会出现一种很别扭的状态：守卫在拦人，顶栏却显示"未开启登录校验"。
const requireAuth = import.meta.env.VITE_REQUIRE_AUTH !== 'false'

// el-menu 的 index 就是路由 path，:default-active 会跟着路由变
const activeMenu = computed(() => route.path)

// 「用户管理」「部门管理」是管理员专属菜单（后端 /api/users/** 整块要 KB_ADMIN；
// 部门页 2026-10-24 起也按管理员入口收口 —— 普通员工只看问答/知识库，不管平台）。
// 这里只负责"藏起来"；真拦截在后端。直达 URL 时由页面自己给说明，
// 不做静默重定向 —— 见 router/index.js 里 users 路由上的注释。
const isAdmin = computed(() => user.isAdmin)

// 自助改密对话框（PUT /api/auth/password）
const pwdVisible = ref(false)

async function onCommand(command) {
  if (command === 'password') {
    pwdVisible.value = true
    return
  }
  if (command !== 'logout') return

  try {
    await ElMessageBox.confirm('确认退出登录？', '提示', { type: 'warning' })
  } catch {
    return // 用户点了取消，ElMessageBox 会 reject，这里吞掉即可
  }
  await user.logout()
  ElMessage.success('已退出')
  router.push({ name: 'login' })
}
</script>

<template>
  <el-container class="layout">
    <el-header class="layout-header">
      <div class="brand">
        <span class="brand-mark">KB</span>
        <span class="brand-text">企业智能知识库</span>
        <el-tag size="small" type="warning" effect="plain">骨架版</el-tag>
      </div>

      <div class="spacer" />

      <el-tag v-if="!requireAuth" size="small" type="info" effect="plain">
        未开启登录校验
      </el-tag>

      <el-tag v-if="isAdmin" size="small" type="warning" effect="plain">KB_ADMIN</el-tag>

      <el-dropdown @command="onCommand">
        <span class="user" data-test="user-menu">
          {{ user.displayName }}
          <el-icon><ArrowDown /></el-icon>
        </span>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="password">修改密码</el-dropdown-item>
            <el-dropdown-item command="logout" divided>退出登录</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </el-header>

    <el-container>
      <el-aside width="200px" class="layout-aside">
        <el-menu :default-active="activeMenu" router>
          <el-menu-item index="/" class="menu-home">
            <el-icon><HomeFilled /></el-icon>
            <span>概览</span>
          </el-menu-item>
          <el-menu-item index="/kb" class="menu-kb">
            <el-icon><Collection /></el-icon>
            <span>知识库</span>
          </el-menu-item>
          <el-menu-item index="/docs" class="menu-docs">
            <el-icon><Document /></el-icon>
            <span>文档</span>
          </el-menu-item>
          <el-menu-item index="/stats" class="menu-stats">
            <el-icon><DataLine /></el-icon>
            <span>统计看板</span>
          </el-menu-item>
          <el-menu-item index="/chat" class="menu-chat">
            <el-icon><ChatDotRound /></el-icon>
            <span>智能问答</span>
          </el-menu-item>
          <el-menu-item v-if="isAdmin" index="/depts" class="menu-depts">
            <el-icon><OfficeBuilding /></el-icon>
            <span>部门管理</span>
          </el-menu-item>
          <el-menu-item index="/settings/ai" class="menu-ai-settings">
            <el-icon><Setting /></el-icon>
            <span>我的 AI 设置</span>
          </el-menu-item>
          <el-menu-item v-if="isAdmin" index="/users" class="menu-users">
            <el-icon><User /></el-icon>
            <span>用户管理</span>
          </el-menu-item>
          <el-menu-item v-if="isAdmin" index="/system-status" class="menu-system-status">
            <el-icon><Monitor /></el-icon>
            <span>系统自检</span>
          </el-menu-item>
        </el-menu>
      </el-aside>

      <el-main class="layout-main">
        <router-view />
      </el-main>
    </el-container>

    <ChangePasswordDialog v-model="pwdVisible" />
  </el-container>
</template>

<style scoped>
.layout {
  height: 100%;
}

.layout-header {
  display: flex;
  align-items: center;
  gap: 12px;
  background: #fff;
  border-bottom: 1px solid #e4e7ed;
}

.brand {
  display: flex;
  align-items: center;
  gap: 10px;
}

.brand-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: 4px;
  background: #409eff;
  color: #fff;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.5px;
}

.brand-text {
  font-size: 16px;
  font-weight: 600;
}

.spacer {
  flex: 1;
}

.user {
  display: flex;
  align-items: center;
  gap: 4px;
  cursor: pointer;
  outline: none;
  font-size: 14px;
}

.layout-aside {
  background: #fff;
  border-right: 1px solid #e4e7ed;
}

.layout-aside :deep(.el-menu) {
  border-right: none;
}

.layout-main {
  padding: 16px;
  overflow: auto;
}
</style>
