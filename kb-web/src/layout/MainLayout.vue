<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/stores/user'
import ChangePasswordDialog from '@/components/ChangePasswordDialog.vue'

const route = useRoute()
const router = useRouter()
const user = useUserStore()

// 与 router/index.js 的 REQUIRE_AUTH 保持同一口径（!== 'false'，默认开）。
const requireAuth = import.meta.env.VITE_REQUIRE_AUTH !== 'false'
const demoMode = import.meta.env.VITE_DEMO_MODE === 'true'

const isAdmin = computed(() => user.isAdmin)
const pwdVisible = ref(false)
const navOpen = ref(false)
const userMenuOpen = ref(false)
const mainRef = ref()

// 侧栏按“我现在在做什么”分组，而不是按开发模块分组。
const navGroups = computed(() => [
  {
    label: '工作台',
    items: [
      { to: '/', name: '概览', icon: 'HomeFilled', cls: 'menu-home' },
      { to: '/chat', name: '智能问答', icon: 'ChatDotRound', cls: 'menu-chat' },
    ],
  },
  {
    label: '知识资产',
    items: [
      { to: '/kb', name: '知识库', icon: 'Collection', cls: 'menu-kb' },
      { to: '/docs', name: '文档', icon: 'Document', cls: 'menu-docs' },
      { to: '/stats', name: '统计看板', icon: 'DataLine', cls: 'menu-stats' },
    ],
  },
  {
    label: '管理',
    admin: true,
    items: [
      { to: '/depts', name: '部门管理', icon: 'OfficeBuilding', cls: 'menu-depts' },
      { to: '/users', name: '用户管理', icon: 'User', cls: 'menu-users' },
      { to: '/system-status', name: '系统自检', icon: 'Monitor', cls: 'menu-system-status' },
    ],
  },
  {
    label: '平台设置',
    admin: true,
    hiddenInDemo: true,
    items: [{ to: '/settings/ai', name: '平台模型设置', icon: 'Setting', cls: 'menu-ai-settings' }],
  },
])

const visibleGroups = computed(() =>
  navGroups.value.filter((g) => (!g.admin || isAdmin.value) && (!demoMode || !g.hiddenInDemo)),
)

function isActive(path) {
  return route.path === path
}

const displayRoles = computed(() =>
  (user.roles || []).map((r) => (r === 'KB_ADMIN' ? '知识库管理员' : r)).join('、') || '普通用户',
)
const initial = computed(() => (user.displayName || user.username || '?').trim().slice(0, 1))

const today = (() => {
  const d = new Date()
  const p = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}.${p(d.getMonth() + 1)}.${p(d.getDate())}`
})()

watch(() => route.fullPath, () => {
  navOpen.value = false
  // 内容区自己滚（不是 window），路由切换后要回到页首。
  nextTick(() => mainRef.value?.scrollTo({ top: 0 }))
})

function openPassword() {
  userMenuOpen.value = false
  pwdVisible.value = true
}

async function onLogout() {
  userMenuOpen.value = false
  try {
    await ElMessageBox.confirm('确认退出登录？', '退出登录', { type: 'warning' })
  } catch {
    return
  }
  await user.logout()
  ElMessage.success('已退出')
  router.push({ name: 'login' })
}
</script>

<template>
  <div class="layout-shell">
    <aside class="rail" :class="{ 'rail-open': navOpen }">
      <div class="brand">
        <span class="brand-mark" aria-hidden="true">知</span>
        <span class="brand-copy">
          <strong>企业知识库</strong>
          <small>{{ demoMode ? '项目演示' : '内部知识工作台' }}</small>
        </span>
      </div>

      <nav class="rail-nav" aria-label="主导航">
        <section v-for="group in visibleGroups" :key="group.label" class="nav-group">
          <h3 class="nav-label">{{ group.label }}</h3>
          <router-link
            v-for="item in group.items"
            :key="item.to"
            :to="item.to"
            class="nav-item"
            :class="[item.cls, { active: isActive(item.to) }]"
            :aria-current="isActive(item.to) ? 'page' : undefined"
          >
            <el-icon class="nav-icon"><component :is="item.icon" /></el-icon>
            <span>{{ item.name }}</span>
            <i class="nav-dot" aria-hidden="true" />
          </router-link>
        </section>
      </nav>

      <div class="rail-foot">
        <el-popover
          v-model:visible="userMenuOpen"
          placement="top-start"
          :width="196"
          trigger="click"
          :teleported="false"
        >
          <template #reference>
            <button
              class="user"
              type="button"
              data-test="user-menu"
              aria-haspopup="menu"
              :aria-expanded="userMenuOpen"
              @mouseenter="userMenuOpen = true"
            >
              <span class="avatar" aria-hidden="true">{{ initial }}</span>
              <span class="user-copy">
                <strong>{{ user.displayName || user.username }}</strong>
                <small>{{ displayRoles }}</small>
              </span>
              <el-icon class="user-caret"><ArrowDown /></el-icon>
            </button>
          </template>
          <div class="account-menu" role="menu">
            <button
              v-if="!demoMode"
              class="el-dropdown-menu__item"
              type="button"
              role="menuitem"
              @click="openPassword"
            >
              修改密码
            </button>
            <button
              class="el-dropdown-menu__item account-danger"
              type="button"
              role="menuitem"
              @click="onLogout"
            >
              退出登录
            </button>
          </div>
        </el-popover>
      </div>
    </aside>

    <button
      v-if="navOpen"
      class="rail-scrim"
      type="button"
      aria-label="关闭导航"
      @click="navOpen = false"
    />

    <section class="content">
      <header class="layout-header">
        <button
          class="nav-toggle"
          type="button"
          aria-label="打开导航"
          :aria-expanded="navOpen"
          @click="navOpen = !navOpen"
        >
          <el-icon><Menu /></el-icon>
        </button>

        <div class="crumb">
          <span class="crumb-root">企业知识库</span>
          <span class="crumb-sep" aria-hidden="true">/</span>
          <strong>{{ route.meta.title || '概览' }}</strong>
        </div>
        <el-tag v-if="demoMode" size="small" type="info" effect="plain">
          只读演示 · 可问答、预览与下载
        </el-tag>

        <div class="spacer" />

        <span class="header-date">{{ today }}</span>
        <el-tag v-if="!requireAuth" size="small" type="info" effect="plain">
          未开启登录校验
        </el-tag>
        <el-tag v-if="isAdmin" size="small" type="success" effect="plain">管理员</el-tag>
      </header>

      <main ref="mainRef" class="layout-main">
        <div class="main-inner">
          <router-view />
        </div>
      </main>
    </section>

    <ChangePasswordDialog v-if="!demoMode" v-model="pwdVisible" />
  </div>
</template>

<style scoped>
.layout-shell {
  display: flex;
  height: 100%;
  min-height: 100%;
  background: var(--paper);
}

/* ------------------------------------------------------------------ */
/* 侧栏                                                               */
/* ------------------------------------------------------------------ */

.rail {
  position: relative;
  z-index: 20;
  display: flex;
  flex-direction: column;
  flex: none;
  width: 232px;
  height: 100%;
  overflow: hidden;
  color: var(--ink-2);
  background: var(--surface);
  border-right: 1px solid var(--line);
}

.brand {
  display: flex;
  align-items: center;
  gap: 12px;
  height: 80px;
  flex: none;
  padding: 0 20px;
  border-bottom: 1px solid var(--line-soft);
}

.brand-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 36px;
  height: 36px;
  border-radius: var(--radius);
  background: var(--pine);
  color: #ffffff;
  font-family: var(--font-ui);
  font-size: 19px;
  font-weight: 600;
  line-height: 1;
}

.brand-copy {
  display: flex;
  flex-direction: column;
  min-width: 0;
  gap: 2px;
}

.brand-copy strong {
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 16px;
  font-weight: 600;
  white-space: nowrap;
}

.brand-copy small {
  color: var(--ink-3);
  font-size: 12px;
  white-space: nowrap;
}

.rail-nav {
  flex: 1;
  min-height: 0;
  padding: 22px 12px 20px;
  overflow-y: auto;
}

.nav-group + .nav-group {
  margin-top: 24px;
}

.nav-label {
  margin: 0 0 8px;
  padding: 0 10px;
  color: var(--ink-3);
  font-size: 12px;
  font-weight: 500;
  line-height: 1.8;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 10px;
  height: 42px;
  margin-top: 3px;
  padding: 0 12px;
  border-radius: var(--radius);
  color: var(--ink-2);
  font-size: 14px;
  transition:
    color 0.16s ease,
    background-color 0.16s ease;
}

.nav-item:hover {
  color: var(--pine);
  background: var(--paper-soft);
}

.nav-item.active {
  color: var(--pine);
  background: var(--pine-soft);
  font-weight: 600;
}

.nav-icon {
  flex: none;
  font-size: 18px;
  color: var(--ink-3);
}

.nav-item.active .nav-icon {
  color: var(--pine);
}

.nav-dot {
  width: 4px;
  height: 4px;
  margin-left: auto;
  border-radius: 50%;
  background: transparent;
}

.nav-item.active .nav-dot {
  background: var(--pine);
}

.rail-foot {
  flex: none;
  padding: 12px;
  border-top: 1px solid var(--line-soft);
}

.user {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  padding: 8px;
  border: 0;
  border-radius: var(--radius);
  background: transparent;
  color: var(--ink-2);
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.user:hover {
  background: var(--paper-soft);
}

.avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 34px;
  height: 34px;
  border: 1px solid #d9e9df;
  border-radius: var(--radius);
  background: var(--pine-soft);
  color: var(--pine);
  font-family: var(--font-ui);
  font-size: 15px;
  line-height: 1;
}

.user-copy {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  gap: 1px;
}

.user-copy strong {
  overflow: hidden;
  color: var(--ink);
  font-size: 13px;
  font-weight: 500;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-copy small {
  overflow: hidden;
  color: var(--ink-3);
  font-size: 12px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-caret {
  flex: none;
  font-size: 11px;
  color: var(--ink-3);
}

.account-menu {
  padding: 4px;
}

.account-menu .el-dropdown-menu__item {
  display: flex;
  align-items: center;
  width: 100%;
  height: 32px;
  padding: 0 10px;
  border: 0;
  border-radius: var(--radius);
  background: transparent;
  color: var(--ink-2);
  font-family: var(--font-ui);
  font-size: 12px;
  text-align: left;
  cursor: pointer;
}

.account-menu .el-dropdown-menu__item:hover {
  background: var(--paper-soft);
  color: var(--pine);
}

.account-menu .account-danger {
  margin-top: 2px;
  border-top: 1px solid var(--line-soft);
  border-radius: 0 0 var(--radius) var(--radius);
  color: var(--danger);
}

.account-menu .account-danger:hover {
  color: var(--danger);
  background: var(--danger-soft);
}

/* ------------------------------------------------------------------ */
/* 顶部导航与内容区 */
/* ------------------------------------------------------------------ */

.content {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
  height: 100%;
  overflow: hidden;
}

.layout-header {
  display: flex;
  align-items: center;
  gap: 12px;
  flex: none;
  height: 64px;
  padding: 0 32px;
  border-bottom: 1px solid var(--line);
  background: var(--surface);
}

.nav-toggle {
  display: none;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  flex: none;
  padding: 0;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  color: var(--ink-2);
  cursor: pointer;
}

.crumb {
  display: flex;
  align-items: baseline;
  gap: 8px;
  min-width: 0;
  font-size: 13px;
  color: var(--ink-3);
}

.crumb-root {
  letter-spacing: 0.04em;
}

.crumb-sep {
  color: var(--line-strong);
}

.crumb strong {
  overflow: hidden;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 14px;
  font-weight: 600;
  letter-spacing: 0.01em;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.spacer {
  flex: 1;
}

.header-date {
  color: var(--ink-3);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

.layout-main {
  flex: 1;
  min-height: 0;
  padding: 30px 32px 48px;
  overflow: auto;
}

.main-inner {
  width: 100%;
  max-width: 1320px;
  margin: 0 auto;
}

.rail-scrim {
  display: none;
}

/* ------------------------------------------------------------------ */
/* 响应式：平板以下侧栏变抽屉                                          */
/* ------------------------------------------------------------------ */

@media (max-width: 1080px) {
  .rail {
    position: fixed;
    top: 0;
    bottom: 0;
    left: 0;
    transform: translateX(-100%);
    transition: transform 0.22s cubic-bezier(0.2, 0.8, 0.2, 1);
  }

  .rail.rail-open {
    transform: translateX(0);
  }

  .rail-scrim {
    position: fixed;
    inset: 0;
    z-index: 19;
    display: block;
    border: 0;
    background: var(--el-mask-color);
  }

  .nav-toggle {
    display: inline-flex;
  }

  .layout-header {
    padding: 0 22px;
  }

  .layout-main {
    padding: 26px 22px 44px;
  }
}

@media (max-width: 640px) {
  .layout-header {
    height: 60px;
    padding: 0 16px;
    gap: 8px;
  }

  .header-date {
    display: none;
  }

  .layout-main {
    padding: 20px 16px 36px;
  }

  .crumb-root,
  .crumb-sep {
    display: none;
  }
}
</style>
