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
    label: '个人',
    items: [{ to: '/settings/ai', name: '我的 AI 设置', icon: 'Setting', cls: 'menu-ai-settings' }],
  },
])

const visibleGroups = computed(() => navGroups.value.filter((g) => !g.admin || isAdmin.value))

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
          <small>知识档案 · 内部</small>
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
            <button class="el-dropdown-menu__item" type="button" role="menuitem" @click="openPassword">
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
          <span class="crumb-root">知识档案</span>
          <span class="crumb-sep" aria-hidden="true">/</span>
          <strong>{{ route.meta.title || '概览' }}</strong>
        </div>

        <div class="spacer" />

        <span class="header-date">{{ today }}</span>
        <el-tag v-if="!requireAuth" size="small" type="info" effect="plain">
          未开启登录校验
        </el-tag>
        <el-tag v-if="isAdmin" size="small" type="warning" effect="plain">KB_ADMIN</el-tag>
      </header>

      <main ref="mainRef" class="layout-main">
        <div class="main-inner">
          <router-view />
        </div>
      </main>
    </section>

    <ChangePasswordDialog v-model="pwdVisible" />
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
  width: 244px;
  height: 100%;
  overflow: hidden;
  color: #cbd1c5;
  background: #1f2a24;
  border-right: 1px solid #2c3a30;
}

.brand {
  display: flex;
  align-items: center;
  gap: 12px;
  height: 88px;
  padding: 0 22px;
  border-bottom: 1px solid #2c3a30;
}

.brand-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 34px;
  height: 34px;
  border-radius: var(--radius);
  background: var(--cinnabar);
  color: #f8f2e6;
  font-family: var(--font-display);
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
  color: #f4efe3;
  font-family: var(--font-display);
  font-size: 16px;
  font-weight: 600;
  letter-spacing: 0.02em;
  white-space: nowrap;
}

.brand-copy small {
  color: #8f9b8e;
  font-size: 11px;
  letter-spacing: 0.14em;
  white-space: nowrap;
}

.rail-nav {
  flex: 1;
  min-height: 0;
  padding: 10px 12px 20px;
  overflow-y: auto;
}

.nav-group + .nav-group {
  margin-top: 20px;
}

.nav-label {
  margin: 0 0 6px;
  padding: 0 10px;
  color: #9faa9c;
  font-size: 11px;
  font-weight: 500;
  letter-spacing: 0.18em;
  line-height: 1.8;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 10px;
  height: 38px;
  padding: 0 10px;
  border-radius: var(--radius);
  color: #c9d0c4;
  font-size: 13px;
  letter-spacing: 0.01em;
  transition:
    color 0.16s ease,
    background-color 0.16s ease;
}

.nav-item:hover {
  color: #f4efe3;
  background: #26342b;
}

.nav-item.active {
  color: #fcfbf4;
  background: #2a3a2f;
}

.nav-icon {
  flex: none;
  font-size: 16px;
  color: #93a091;
}

.nav-item.active .nav-icon {
  color: #d7b47e;
}

.nav-dot {
  width: 4px;
  height: 4px;
  margin-left: auto;
  border-radius: 50%;
  background: transparent;
}

.nav-item.active .nav-dot {
  background: var(--cinnabar);
}

.rail-foot {
  flex: none;
  padding: 12px;
  border-top: 1px solid #2c3a30;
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
  color: #d7dccf;
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.user:hover {
  background: #26342b;
}

.avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 30px;
  height: 30px;
  border: 1px solid #465449;
  border-radius: var(--radius);
  background: #2a382f;
  color: #e8ddc4;
  font-family: var(--font-display);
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
  color: #f1ecdf;
  font-size: 12px;
  font-weight: 500;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-copy small {
  overflow: hidden;
  color: #8f9b8e;
  font-size: 11px;
  letter-spacing: 0.02em;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-caret {
  flex: none;
  font-size: 11px;
  color: #9faa9c;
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
/* 右侧：细顶栏 + 内容                                                 */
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
  height: 56px;
  padding: 0 40px;
  border-bottom: 1px solid var(--line);
  background: rgba(241, 236, 225, 0.92);
}

.nav-toggle {
  display: none;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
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
  font-size: 12px;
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
  font-family: var(--font-display);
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
  font-family: var(--font-mono);
  font-size: 11px;
  letter-spacing: 0.05em;
}

.layout-main {
  flex: 1;
  min-height: 0;
  padding: 36px 40px 56px;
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
    background: rgba(24, 28, 24, 0.42);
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
    height: 52px;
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