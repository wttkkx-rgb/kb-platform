<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { kbApi } from '@/api'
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
const railCollapsed = ref(false)
const scrolled = ref(false)
const userMenuOpen = ref(false)
const mainRef = ref()
const navToggleRef = ref()
const railRef = ref()

// 全局 Ctrl+K 命令面板（懒加载授权知识库，不在首页首屏额外发起请求）
const cmdOpen = ref(false)
const cmdQuery = ref('')
const cmdIndex = ref(0)
const cmdInputRef = ref()
const cmdKbs = ref([])
const cmdKbsLoaded = ref(false)

// 侧栏按“我现在在做什么”分组（不超过 3 组，每组 ≤4 项）。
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
      ...(!demoMode
        ? [{ to: '/settings/ai', name: '平台模型设置', icon: 'Setting', cls: 'menu-ai-settings' }]
        : []),
    ],
  },
])

const visibleGroups = computed(() =>
  navGroups.value.filter((g) => !g.admin || isAdmin.value),
)

const cmdItems = computed(() => {
  const q = cmdQuery.value.trim()
  const lower = q.toLowerCase()
  const items = []

  if (q) {
    items.push({
      id: 'ask-direct',
      group: '智能问答',
      icon: 'ChatDotRound',
      title: `提问：「${q}」`,
      meta: '打开智能问答并立即检索',
      badge: '直达回答',
      run: () => router.push({ path: '/chat', query: { q } }),
    })
  }

  for (const group of visibleGroups.value) {
    for (const item of group.items) {
      if (!lower || item.name.toLowerCase().includes(lower) || group.label.toLowerCase().includes(lower)) {
        items.push({
          id: `nav-${item.to}`,
          group: '前往页面',
          icon: item.icon,
          title: item.name,
          meta: group.label,
          badge: route.path === item.to ? '当前' : '跳转',
          run: () => router.push(item.to),
        })
      }
    }
  }

  for (const kb of cmdKbs.value) {
    const name = kb.name || '未命名知识库'
    if (!lower || name.toLowerCase().includes(lower)) {
      items.push({
        id: `kb-${kb.id}`,
        group: '知识库快捷入口',
        icon: 'FolderOpened',
        title: name,
        meta: `${kb.docCount || 0} 篇文档 · ${kb.visibility === 'INTERNAL' ? '全员可读' : '私有'}`,
        badge: '查看文档',
        run: () => router.push({ name: 'docs', query: { kbId: String(kb.id) } }),
      })
    }
  }

  if (!lower || '侧边栏'.includes(lower) || '收起'.includes(lower) || '展开'.includes(lower)) {
    items.push({
      id: 'toggle-rail',
      group: '工作台动作',
      icon: railCollapsed.value ? 'Expand' : 'Fold',
      title: railCollapsed.value ? '展开左侧导航栏' : '收起左侧导航栏',
      meta: '调整工作区布局宽度',
      badge: '切换',
      run: () => { railCollapsed.value = !railCollapsed.value },
    })
  }

  return items
})

watch(cmdQuery, () => {
  cmdIndex.value = 0
})

function isActive(path) {
  return route.path === path
}

const displayRoles = computed(() =>
  (user.roles || []).map((r) => (r === 'KB_ADMIN' ? '知识库管理员' : r === 'USER' ? '普通员工' : r)).join('、') || '普通用户',
)
const initial = computed(() => (user.displayName || user.username || '?').trim().slice(0, 1))

const today = (() => {
  const d = new Date()
  const p = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}.${p(d.getMonth() + 1)}.${p(d.getDate())}`
})()

function onMainScroll() {
  scrolled.value = (mainRef.value?.scrollTop || 0) > 6
}

watch(() => route.fullPath, () => {
  navOpen.value = false
  cmdOpen.value = false
  scrolled.value = false
  // 内容区自己滚（不是 window），路由切换后要回到页首。
  nextTick(() => mainRef.value?.scrollTo({ top: 0 }))
})

function closeDrawer(restoreFocus = false) {
  navOpen.value = false
  if (restoreFocus) nextTick(() => navToggleRef.value?.focus())
}

async function openCommandPalette() {
  cmdQuery.value = ''
  cmdIndex.value = 0
  cmdOpen.value = true
  if (!cmdKbsLoaded.value) {
    try {
      const res = await kbApi.page({ pageNum: 1, pageSize: 12 })
      cmdKbs.value = res?.list || []
      cmdKbsLoaded.value = true
    } catch {
      // 命令面板拉库失败不影响本地路由导航与直接提问
    }
  }
}

function focusCmdInput() {
  nextTick(() => cmdInputRef.value?.focus())
}

function executeCmdItem(item) {
  if (!item) return
  cmdOpen.value = false
  item.run()
}

function onCmdInputKeydown(event) {
  const total = cmdItems.value.length
  if (!total) return
  if (event.key === 'ArrowDown') {
    event.preventDefault()
    cmdIndex.value = (cmdIndex.value + 1) % total
  } else if (event.key === 'ArrowUp') {
    event.preventDefault()
    cmdIndex.value = (cmdIndex.value - 1 + total) % total
  } else if (event.key === 'Enter') {
    event.preventDefault()
    executeCmdItem(cmdItems.value[cmdIndex.value] || cmdItems.value[0])
  }
}

function onGlobalKeydown(event) {
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k') {
    event.preventDefault()
    if (cmdOpen.value) cmdOpen.value = false
    else openCommandPalette()
    return
  }
  if (event.key === 'Escape' && navOpen.value) {
    closeDrawer(true)
  }
}

watch(navOpen, (open) => {
  if (open) {
    nextTick(() => {
      const firstLink = railRef.value?.querySelector('a.nav-item')
      firstLink?.focus()
    })
  }
})

onMounted(() => window.addEventListener('keydown', onGlobalKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', onGlobalKeydown))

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
  <div class="layout-shell" :class="{ 'is-collapsed': railCollapsed }">
    <aside ref="railRef" class="rail" :class="{ 'rail-open': navOpen, 'rail-collapsed': railCollapsed }">
      <div class="brand">
        <router-link to="/" class="brand-link" :title="railCollapsed ? '企业知识库 · 回到概览' : undefined">
          <span class="brand-mark" aria-hidden="true">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round">
              <path d="M4 19.5v-15A2.5 2.5 0 0 1 6.5 2H20v20H6.5a2.5 2.5 0 0 1 0-5H20" />
              <path d="M9 7.5h6M9 11.5h4" />
            </svg>
          </span>
          <span v-show="!railCollapsed" class="brand-copy">
            <strong>企业知识库</strong>
            <small>{{ demoMode ? '项目演示' : '智能知识空间' }}</small>
          </span>
        </router-link>

        <button
          class="rail-collapse-btn"
          type="button"
          :aria-label="railCollapsed ? '展开侧边栏' : '收起侧边栏'"
          :title="railCollapsed ? '展开侧边栏' : '收起侧边栏'"
          @click="railCollapsed = !railCollapsed"
        >
          <el-icon><component :is="railCollapsed ? 'Expand' : 'Fold'" /></el-icon>
        </button>
      </div>

      <nav class="rail-nav" aria-label="主导航">
        <section v-for="group in visibleGroups" :key="group.label" class="nav-group">
          <p v-show="!railCollapsed" class="nav-label">{{ group.label }}</p>
          <el-tooltip
            v-for="item in group.items"
            :key="item.to"
            :content="item.name"
            placement="right"
            :disabled="!railCollapsed"
            :show-after="120"
          >
            <router-link
              :to="item.to"
              class="nav-item"
              :class="[item.cls, { active: isActive(item.to) }]"
              :aria-current="isActive(item.to) ? 'page' : undefined"
            >
              <span class="nav-icon-wrap" aria-hidden="true">
                <el-icon class="nav-icon"><component :is="item.icon" /></el-icon>
              </span>
              <span v-show="!railCollapsed" class="nav-text">{{ item.name }}</span>
            </router-link>
          </el-tooltip>
        </section>
      </nav>

      <div class="rail-foot">
        <el-popover
          v-model:visible="userMenuOpen"
          placement="top-start"
          :width="210"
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
              :title="railCollapsed ? (user.displayName || user.username) : undefined"
            >
              <span class="avatar" aria-hidden="true">{{ initial }}</span>
              <span v-show="!railCollapsed" class="user-copy">
                <strong>{{ user.displayName || user.username }}</strong>
                <small>{{ displayRoles }}</small>
              </span>
              <el-icon v-show="!railCollapsed" class="user-caret" :class="{ 'is-open': userMenuOpen }"><ArrowDown /></el-icon>
            </button>
          </template>
          <div class="account-menu" role="menu">
            <div class="account-meta">
              <strong>{{ user.displayName || user.username }}</strong>
              <small>{{ displayRoles }}</small>
            </div>
            <button
              v-if="!demoMode"
              class="el-dropdown-menu__item"
              type="button"
              role="menuitem"
              @click="openPassword"
            >
              <el-icon><Key /></el-icon>
              <span>修改密码</span>
            </button>
            <button
              class="el-dropdown-menu__item account-danger"
              type="button"
              role="menuitem"
              @click="onLogout"
            >
              <el-icon><SwitchButton /></el-icon>
              <span>退出登录</span>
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
      @click="closeDrawer(true)"
    />

    <section class="content">
      <header class="layout-header" :class="{ 'is-scrolled': scrolled }">
        <button
          ref="navToggleRef"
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

        <button
          type="button"
          class="header-cmd"
          data-test="command-palette-trigger"
          aria-label="打开命令面板（Ctrl+K）"
          @click="openCommandPalette"
        >
          <el-icon aria-hidden="true"><Search /></el-icon>
          <span class="header-cmd-label">快速跳转或提问…</span>
          <span class="header-cmd-kbd" aria-hidden="true">Ctrl K</span>
        </button>

        <router-link
          v-if="route.path !== '/chat'"
          to="/chat"
          class="header-ask-link"
        >
          <el-icon><ChatDotRound /></el-icon>
          <span>去提问</span>
        </router-link>

        <span class="header-meta">
          <span>{{ today }}</span>
          <template v-if="isAdmin"> · 管理员</template>
        </span>
        <el-tag v-if="!requireAuth" size="small" type="info" effect="plain">
          未开启登录校验
        </el-tag>
      </header>

      <main ref="mainRef" class="layout-main" @scroll.passive="onMainScroll">
        <div class="main-inner">
          <router-view v-slot="{ Component }">
            <Transition name="page-fade" mode="out-in">
              <component :is="Component" />
            </Transition>
          </router-view>
        </div>
      </main>
    </section>

    <el-dialog
      v-model="cmdOpen"
      width="560px"
      :show-close="false"
      class="cmd-dialog"
      aria-label="全局命令与快速搜索"
      @opened="focusCmdInput"
    >
      <div class="cmd-wrap">
        <div class="cmd-head">
          <el-icon class="cmd-search-icon" aria-hidden="true"><Search /></el-icon>
          <input
            ref="cmdInputRef"
            v-model="cmdQuery"
            type="text"
            class="cmd-input"
            placeholder="输入页面名称、知识库名，或直接键入想提问的问题…"
            @keydown="onCmdInputKeydown"
          />
          <kbd class="cmd-esc">ESC</kbd>
        </div>

        <div class="cmd-list" role="listbox" aria-label="快捷指令列表">
          <button
            v-for="(item, idx) in cmdItems"
            :key="item.id"
            type="button"
            role="option"
            class="cmd-row"
            :class="{ 'is-active': idx === cmdIndex }"
            :aria-selected="idx === cmdIndex"
            @mouseenter="cmdIndex = idx"
            @click="executeCmdItem(item)"
          >
            <span class="cmd-row-icon" aria-hidden="true">
              <el-icon><component :is="item.icon" /></el-icon>
            </span>
            <span class="cmd-row-body">
              <strong>{{ item.title }}</strong>
              <small>{{ item.meta }}</small>
            </span>
            <span class="cmd-row-badge">{{ item.badge }}</span>
          </button>

          <p v-if="!cmdItems.length" class="cmd-empty">没有匹配结果，直接按回车可去提问。</p>
        </div>

        <div class="cmd-foot">
          <span><kbd>↑</kbd><kbd>↓</kbd> 选择</span>
          <span><kbd>Enter</kbd> 执行</span>
          <span><kbd>Ctrl + K</kbd> 呼出 / 关闭</span>
        </div>
      </div>
    </el-dialog>

    <ChangePasswordDialog v-if="!demoMode" v-model="pwdVisible" />
  </div>
</template>

<style scoped>
.layout-shell {
  display: flex;
  gap: 0;
  height: 100%;
  min-height: 100%;
  padding: 0;
  background: var(--paper);
}

/* ------------------------------------------------------------------ */
/* 固定导览侧栏                                                        */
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
  background: var(--rail-bg);
  border-right: 1px solid var(--line);
  transition: width 0.2s var(--ease-out-expo);
}

.rail.rail-collapsed {
  width: 74px;
}

.brand {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  height: 66px;
  flex: none;
  padding: 0 12px 0 16px;
  border-bottom: 1px solid var(--line-soft);
}

.rail-collapsed .brand {
  flex-direction: column;
  justify-content: center;
  height: auto;
  gap: 8px;
  padding: 12px 8px 10px;
}

.brand-link {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  flex: 1;
}

.rail-collapsed .brand-link {
  flex: none;
}

.brand-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 32px;
  height: 32px;
  padding: 6px;
  border-radius: var(--radius);
  background: var(--obsidian);
  color: #ffffff;
}

.brand-mark svg {
  width: 100%;
  height: 100%;
}

.brand-copy {
  display: flex;
  flex-direction: column;
  min-width: 0;
  gap: 1px;
}

.brand-copy strong {
  color: var(--ink);
  font-size: 16px;
  font-weight: 700;
  letter-spacing: -0.02em;
  white-space: nowrap;
}

.brand-copy small {
  color: var(--ink-3);
  font-size: 12px;
  white-space: nowrap;
}

.rail-collapse-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 28px;
  height: 28px;
  padding: 0;
  border: 1px solid transparent;
  border-radius: var(--radius);
  background: transparent;
  color: var(--ink-3);
  cursor: pointer;
  transition: background-color 0.16s ease, color 0.16s ease, border-color 0.16s ease;
}

.rail-collapse-btn:hover {
  border-color: var(--line);
  background: var(--surface);
  color: var(--ink);
}

.rail-collapsed .rail-collapse-btn {
  width: 36px;
  height: 26px;
  border-color: var(--line);
  background: var(--surface);
}

.rail-nav {
  flex: 1;
  min-height: 0;
  padding: 12px 10px 14px;
  overflow-y: auto;
}

.nav-group + .nav-group {
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--line-soft);
}

.rail-collapsed .nav-group + .nav-group {
  margin-top: 10px;
  padding-top: 10px;
}

.nav-label {
  margin: 0 0 4px;
  padding: 0 10px;
  color: var(--ink-4);
  font-size: 12px;
  font-weight: 500;
  line-height: 1.7;
}

.nav-item {
  position: relative;
  display: flex;
  align-items: center;
  gap: 9px;
  height: 36px;
  margin-top: 2px;
  padding: 0 10px;
  border: 1px solid transparent;
  border-radius: var(--radius);
  color: var(--ink-2);
  font-size: 14px;
  font-weight: 500;
  transition:
    color 0.15s ease,
    background-color 0.15s ease,
    border-color 0.15s ease;
}

.rail-collapsed .nav-item {
  justify-content: center;
  padding: 0;
}

.nav-item:hover {
  color: var(--ink);
  background: var(--sunken);
}

.nav-item:hover .nav-icon-wrap {
  color: var(--ink);
}

.nav-item:active {
  opacity: 0.9;
}

.nav-item.active {
  color: var(--pine);
  border-color: var(--pine-border);
  background: var(--pine-soft);
  font-weight: 600;
}

.nav-item.active::before {
  display: none;
}

.rail-collapsed .nav-item.active::before {
  display: none;
}

.nav-icon-wrap {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 20px;
  height: 20px;
  color: var(--ink-3);
  transition: color 0.15s ease;
}

.nav-item.active .nav-icon-wrap {
  background: transparent;
  color: var(--pine);
}

.nav-icon {
  font-size: 16px;
}

.nav-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rail-foot {
  flex: none;
  padding: 10px;
  border-top: 1px solid var(--line-soft);
}

.user {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  padding: 7px 8px;
  border: 1px solid transparent;
  border-radius: 12px;
  background: transparent;
  color: var(--ink-2);
  font: inherit;
  text-align: left;
  cursor: pointer;
  transition: background-color 0.16s ease, border-color 0.16s ease, box-shadow 0.16s ease;
}

.rail-collapsed .user {
  justify-content: center;
  padding: 6px;
}

.user:hover {
  background: var(--sunken);
  border-color: transparent;
  box-shadow: none;
}

.avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 32px;
  height: 32px;
  border-radius: var(--radius);
  background: var(--obsidian);
  color: #ffffff;
  font-size: 13px;
  font-weight: 600;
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
  font-weight: 600;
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
  transition: transform 0.18s var(--ease-out-expo), color 0.16s ease;
}

.user-caret.is-open {
  transform: rotate(180deg);
  color: var(--pine);
}

.account-menu {
  padding: 4px;
}

.account-meta {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 6px 10px 8px;
  margin-bottom: 4px;
  border-bottom: 1px solid var(--line-soft);
}

.account-meta strong {
  color: var(--ink);
  font-size: 13px;
  font-weight: 600;
}

.account-meta small {
  color: var(--ink-3);
  font-size: 11.5px;
}

.account-menu .el-dropdown-menu__item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  height: 34px;
  padding: 0 10px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--ink-2);
  font-family: var(--font-ui);
  font-size: 12.5px;
  text-align: left;
  cursor: pointer;
}

.account-menu .el-dropdown-menu__item:hover {
  background: var(--pine-soft);
  color: var(--pine);
}

.account-menu .account-danger {
  margin-top: 2px;
  color: var(--danger);
}

.account-menu .account-danger:hover {
  color: var(--danger);
  background: var(--danger-soft);
}

/* ------------------------------------------------------------------ */
/* 顶栏与主内容区                                                      */
/* ------------------------------------------------------------------ */

.content {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 0;
  min-width: 0;
  height: 100%;
  overflow: hidden;
  position: relative;
}

.layout-header {
  position: relative;
  z-index: 15;
  display: flex;
  align-items: center;
  gap: 10px;
  flex: none;
  height: 54px;
  padding: 0 28px;
  border-bottom: 1px solid var(--line);
  background: var(--surface);
  transition: box-shadow 0.2s ease;
}

.layout-header.is-scrolled {
  box-shadow: 0 1px 4px rgba(17, 24, 39, 0.06);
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
  border-radius: 10px;
  background: var(--surface-strong);
  color: var(--ink-2);
  cursor: pointer;
  transition: border-color 0.16s ease, color 0.16s ease;
}

.nav-toggle:hover {
  border-color: var(--pine);
  color: var(--pine);
}

.crumb {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  font-size: 13px;
  color: var(--ink-3);
}

.crumb-root {
  letter-spacing: 0.02em;
}

.crumb-sep {
  color: var(--line-strong);
}

.crumb strong {
  overflow: hidden;
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
  letter-spacing: -0.005em;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.spacer {
  flex: 1;
}

.header-cmd {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  height: 32px;
  padding: 0 10px 0 11px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--paper-soft);
  color: var(--ink-3);
  font: inherit;
  font-size: 13px;
  cursor: pointer;
  transition: border-color 0.16s ease, background-color 0.16s ease, color 0.16s ease;
}

.header-cmd:hover {
  border-color: var(--line-strong);
  background: var(--surface);
  color: var(--ink);
}

.header-cmd-label {
  white-space: nowrap;
}

.header-cmd-kbd {
  color: var(--ink-4);
  font-size: 12px;
  font-weight: 500;
  white-space: nowrap;
}

.header-ask-link {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 32px;
  padding: 0 12px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  color: var(--ink);
  font-size: 13px;
  font-weight: 500;
  transition: background-color 0.16s ease, border-color 0.16s ease, color 0.16s ease;
}

.header-ask-link:hover {
  background: var(--paper-soft);
  border-color: var(--line-strong);
  color: var(--pine);
}

.header-meta {
  color: var(--ink-3);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.layout-main {
  flex: 1;
  min-height: 0;
  padding: 24px 28px 40px;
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
/* Ctrl+K 命令面板                                                    */
/* ------------------------------------------------------------------ */

:deep(.cmd-dialog .el-dialog__header) {
  display: none;
}

:deep(.cmd-dialog .el-dialog__body) {
  padding: 0;
}

.cmd-wrap {
  display: flex;
  flex-direction: column;
}

.cmd-head {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 14px 18px;
  border-bottom: 1px solid var(--line-soft);
}

.cmd-search-icon {
  color: var(--pine);
  font-size: 17px;
  flex: none;
}

.cmd-input {
  flex: 1;
  min-width: 0;
  border: 0;
  outline: 0;
  background: transparent;
  color: var(--ink);
  font: inherit;
  font-size: 14.5px;
}

.cmd-input::placeholder {
  color: var(--ink-3);
}

.cmd-esc {
  flex: none;
}

.cmd-list {
  max-height: 360px;
  overflow-y: auto;
  padding: 8px;
}

.cmd-row {
  display: flex;
  align-items: center;
  gap: 11px;
  width: 100%;
  padding: 9px 11px;
  border: 1px solid transparent;
  border-radius: 10px;
  background: transparent;
  color: var(--ink);
  font: inherit;
  text-align: left;
  cursor: pointer;
  transition: background-color 0.12s ease, border-color 0.12s ease;
}

.cmd-row.is-active {
  border-color: var(--line);
  background: var(--paper-soft);
}

.cmd-row-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 24px;
  height: 24px;
  color: var(--ink-3);
  font-size: 15px;
}

.cmd-row.is-active .cmd-row-icon {
  color: var(--pine);
}

.cmd-row-body {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  gap: 1px;
}

.cmd-row-body strong {
  overflow: hidden;
  font-size: 13.5px;
  font-weight: 600;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cmd-row-body small {
  color: var(--ink-3);
  font-size: 11.5px;
}

.cmd-row-badge {
  flex: none;
  padding: 2px 8px;
  border-radius: 99px;
  border: 1px solid var(--line);
  background: var(--surface-strong);
  color: var(--ink-3);
  font-size: 11px;
  font-weight: 500;
}

.cmd-row.is-active .cmd-row-badge {
  border-color: transparent;
  background: var(--obsidian-gradient);
  color: #ffffff;
}

.cmd-empty {
  margin: 18px 0;
  color: var(--ink-3);
  font-size: 13px;
  text-align: center;
}

.cmd-foot {
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 9px 18px;
  border-top: 1px solid var(--line-soft);
  background: var(--paper-soft);
  color: var(--ink-3);
  font-size: 11.5px;
}

.cmd-foot span {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

/* ------------------------------------------------------------------ */
/* 响应式：平板以下侧栏变抽屉                                          */
/* ------------------------------------------------------------------ */

@media (max-width: 1080px) {
  .layout-shell {
    gap: 0;
    padding: 0;
  }

  .rail {
    position: fixed;
    top: 0;
    bottom: 0;
    left: 0;
    width: 244px;
    border-radius: 0;
    background: var(--surface);
    box-shadow: var(--shadow-dialog);
    transform: translateX(-100%);
    transition: transform 0.22s var(--ease-out-expo);
  }

  .rail.rail-collapsed {
    width: 244px;
  }

  .rail-collapse-btn {
    display: none;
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

  .content {
    gap: 0;
  }

  .layout-header {
    padding: 0 20px;
    border-radius: 0;
    border-top: 0;
    border-right: 0;
    border-left: 0;
  }

  .layout-main {
    padding: 20px 20px 36px;
  }
}

@media (max-width: 640px) {
  .layout-header {
    height: 56px;
    padding: 0 14px;
    gap: 8px;
  }

  .header-meta,
  .header-cmd-label,
  .header-cmd-kbd,
  .header-ask-link span {
    display: none;
  }

  .header-cmd,
  .header-ask-link {
    padding: 0 9px;
  }

  .layout-main {
    padding: 16px 14px 32px;
  }

  .crumb-root,
  .crumb-sep {
    display: none;
  }
}
</style>
