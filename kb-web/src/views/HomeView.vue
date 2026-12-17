<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { kbApi, chatApi } from '@/api'
import { useUserStore } from '@/stores/user'

/**
 * 业务首页。
 *
 * 这一页只做员工真正用得上的事：
 *   1. 简洁问候与快捷入口；
 *   2. 可选知识库范围的聚焦提问工作台；
 *   3. 最近的知识库（看文档 / 问此库）与我的知识空间统计。
 */
const user = useUserStore()
const router = useRouter()

const kbLoading = ref(true)
const kbTotal = ref(null)
const kbRecent = ref([])
const sessionTotal = ref(null)
const quickQuestion = ref('')
const selectedKbId = ref('')
const askInputRef = ref()

const SAMPLE_PROMPTS = [
  { text: '公司的年假怎么休？', icon: 'Calendar' },
  { text: '报销流程怎么走？', icon: 'Tickets' },
  { text: '新人入职需要准备哪些材料？', icon: 'UserFilled' },
]

const greeting = computed(() => {
  const hour = new Date().getHours()
  if (hour < 6) return '凌晨好'
  if (hour < 12) return '上午好'
  if (hour < 14) return '中午好'
  if (hour < 18) return '下午好'
  return '晚上好'
})

const maxRecentDocCount = computed(() => {
  const counts = kbRecent.value.map((item) => Number(item.docCount || 0))
  return Math.max(1, ...counts)
})

function docRatio(row) {
  const count = Number(row?.docCount || 0)
  if (count <= 0) return '8%'
  return `${Math.max(14, Math.round((count / maxRecentDocCount.value) * 100))}%`
}

function visibilityLabel(row) {
  return row.visibility === 'INTERNAL' ? '全员可读' : '私有'
}

function askQuery(qText, explicitKbId) {
  const query = {}
  if (qText) query.q = qText
  const scopeId = explicitKbId !== undefined ? explicitKbId : selectedKbId.value
  if (scopeId) query.kbId = String(scopeId)
  return Object.keys(query).length ? { path: '/chat', query } : '/chat'
}

function submitQuickAsk() {
  router.push(askQuery(quickQuestion.value.trim()))
}

function askPreset(prompt) {
  router.push(askQuery(prompt))
}

let pendingSlashFocus = false

function onShortcutKeydown(event) {
  if (event.key !== '/' || event.ctrlKey || event.metaKey || event.altKey) return
  const target = event.target
  const tag = target?.tagName
  if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || target?.isContentEditable) return
  event.preventDefault()
  pendingSlashFocus = true
}

function onShortcutKeyup(event) {
  if (!pendingSlashFocus || event.key !== '/') return
  pendingSlashFocus = false
  askInputRef.value?.focus()
}

onMounted(async () => {
  window.addEventListener('keydown', onShortcutKeydown)
  window.addEventListener('keyup', onShortcutKeyup)
  // 首页的数据是“锦上添花”，任何一块拿不到都不该把首页打成错误页。
  try {
    const kbs = await kbApi.page({ pageNum: 1, pageSize: 5 })
    kbTotal.value = typeof kbs?.total === 'number' ? kbs.total : 0
    kbRecent.value = (kbs?.list || []).slice(0, 4)
  } catch {
    kbTotal.value = null
  } finally {
    kbLoading.value = false
  }
  try {
    const sessions = await chatApi.sessions({ pageNum: 1, pageSize: 5 })
    sessionTotal.value = typeof sessions?.total === 'number' ? sessions.total : 0
  } catch {
    sessionTotal.value = null
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onShortcutKeydown)
  window.removeEventListener('keyup', onShortcutKeyup)
})
</script>

<template>
  <div class="home">
    <header class="home-hero">
      <div class="hero-copy">
        <h1>{{ greeting }}，{{ user.displayName || user.username }}</h1>
        <p>制度、手册与项目资料统一沉淀，按部门及角色授权检索。</p>
      </div>
      <div class="hero-actions">
        <router-link to="/kb" class="hero-link">浏览知识库</router-link>
        <router-link to="/docs" class="hero-link">查看文档</router-link>
      </div>
    </header>

    <section class="ask-studio" :class="{ 'has-input': Boolean(quickQuestion.trim()) }">
      <div class="ask-head">
        <div class="ask-copy">
          <h2>从一句问题开始</h2>
        </div>
      </div>

      <form class="ask-form" @submit.prevent="submitQuickAsk">
        <el-input
          ref="askInputRef"
          v-model="quickQuestion"
          class="ask-input"
          size="large"
          placeholder="输入你想查找的制度、流程或项目问题…"
          prefix-icon="Search"
          clearable
        />
        <el-button type="primary" size="large" native-type="submit" class="ask-action">
          <span>{{ quickQuestion.trim() ? '立即提问' : '进入问答' }}</span>
          <el-icon aria-hidden="true"><ArrowRight /></el-icon>
        </el-button>
      </form>

      <div class="ask-bottom">
        <div v-if="kbRecent.length" class="ask-scope" role="group" aria-label="限定提问知识库范围">
          <span class="ask-bar-label">范围：</span>
          <button
            type="button"
            class="scope-pill"
            :class="{ 'is-active': !selectedKbId }"
            @click="selectedKbId = ''"
          >
            全部可见库
          </button>
          <button
            v-for="kb in kbRecent.slice(0, 3)"
            :key="kb.id"
            type="button"
            class="scope-pill"
            :class="{ 'is-active': selectedKbId === String(kb.id) }"
            @click="selectedKbId = String(kb.id)"
          >
            {{ kb.name }}
          </button>
        </div>

        <div class="ask-presets">
          <span class="ask-bar-label">试试这样问：</span>
          <button
            v-for="prompt in SAMPLE_PROMPTS"
            :key="prompt.text"
            type="button"
            class="preset-chip"
            @click="askPreset(prompt.text)"
          >
            {{ prompt.text }}
          </button>
        </div>
      </div>
    </section>

    <div class="workspace-grid">
      <section class="recent">
        <div class="section-head">
          <h2>最近的知识库</h2>
          <router-link to="/kb" class="section-link">
            <span>全部知识库</span>
            <el-icon aria-hidden="true"><ArrowRight /></el-icon>
          </router-link>
        </div>

        <el-skeleton v-if="kbLoading" :rows="3" animated class="recent-skeleton" />

        <template v-else-if="kbRecent.length">
          <ul class="recent-list">
            <li v-for="kb in kbRecent" :key="kb.id" class="recent-item">
              <router-link :to="{ name: 'docs', query: { kbId: String(kb.id) } }" class="recent-hit">
                <div class="recent-top">
                  <span class="recent-name">{{ kb.name }}</span>
                </div>
                <div class="recent-meta">
                  <span>{{ kb.docCount || 0 }} 篇文档</span>
                  <i aria-hidden="true">·</i>
                  <span>{{ visibilityLabel(kb) }}</span>
                  <i aria-hidden="true">·</i>
                  <span>创建人 {{ kb.ownerName || '—' }}</span>
                </div>
                <span class="recent-bar" aria-hidden="true">
                  <span class="recent-bar-fill" :style="{ width: docRatio(kb) }" />
                </span>
              </router-link>

              <div class="recent-actions">
                <router-link :to="{ name: 'docs', query: { kbId: String(kb.id) } }" class="recent-btn">
                  看文档
                </router-link>
                <router-link :to="askQuery('', String(kb.id))" class="recent-btn is-ask">
                  <span>问此库</span>
                  <el-icon aria-hidden="true"><ArrowRight /></el-icon>
                </router-link>
              </div>
            </li>
          </ul>

          <router-link v-if="kbRecent.length < 3" to="/kb" class="recent-more">
            <span>共有 {{ kbTotal ?? kbRecent.length }} 个可访问知识库，前往管理与上传文档</span>
            <el-icon aria-hidden="true"><ArrowRight /></el-icon>
          </router-link>
        </template>
        <div v-else class="recent-empty">
          <p>暂无可访问的知识库。</p>
          <router-link to="/kb" class="empty-cta">前往知识库页</router-link>
        </div>
      </section>

      <section class="ledger">
        <div class="section-head">
          <h2>我的知识空间</h2>
        </div>

        <div class="metric-pair">
          <router-link to="/kb" class="metric-tile">
            <div class="ledger-value">{{ kbTotal === null ? '—' : kbTotal }}<small>个</small></div>
            <div class="metric-label">可访问知识库</div>
          </router-link>

          <router-link to="/chat" class="metric-tile">
            <div class="ledger-value">{{ sessionTotal === null ? '—' : sessionTotal }}<small>个</small></div>
            <div class="metric-label">历史会话</div>
          </router-link>
        </div>

        <div class="space-service">
          <div class="service-head">
            <span class="service-title">平台问答服务</span>
            <span class="ledger-state">管理员统一配置</span>
          </div>
          <p class="service-desc">
            全员共用平台对话与向量模型，检索范围随账号权限自动生效。
          </p>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.home {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

/* ------------------------------------------------------------------ */
/* 抬头                                                               */
/* ------------------------------------------------------------------ */

.home-hero {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 18px;
}

.hero-copy h1 {
  margin: 0;
  color: var(--ink);
  font-size: 26px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -0.025em;
}

.hero-copy p {
  max-width: 65ch;
  margin: 6px 0 0;
  color: var(--ink-3);
  font-size: 14px;
  line-height: 1.6;
}

.hero-actions {
  display: flex;
  align-items: center;
  gap: 18px;
  flex: none;
}

.hero-link {
  color: var(--ink-2);
  font-size: 13.5px;
  font-weight: 500;
  text-underline-offset: 4px;
  transition: color 0.15s ease;
}

.hero-link:hover {
  color: var(--pine);
  text-decoration: underline;
}

/* ------------------------------------------------------------------ */
/* 提问工作台                                                          */
/* ------------------------------------------------------------------ */

.ask-studio {
  padding: 20px 22px 16px;
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  background: var(--surface);
  box-shadow: var(--shadow-card);
  transition: border-color 0.18s ease;
}

.ask-studio:focus-within,
.ask-studio.has-input {
  border-color: var(--line-strong);
}

.ask-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
}

.ask-copy {
  min-width: 0;
}

.ask-copy h2 {
  margin: 0;
  color: var(--ink);
  font-size: 17px;
  font-weight: 600;
  line-height: 1.35;
}

.ask-copy p {
  margin: 4px 0 0;
  color: var(--ink-3);
  font-size: 13.5px;
  line-height: 1.55;
}

.ask-form {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 12px;
  padding: 4px 4px 4px 8px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--paper-soft);
  transition: border-color 0.18s ease, background-color 0.18s ease, box-shadow 0.18s var(--ease-out-expo);
}

.ask-form:focus-within {
  border-color: var(--pine);
  background: var(--surface);
  box-shadow: 0 0 0 3px var(--pine-glow);
}

.ask-input {
  flex: 1;
  min-width: 0;
}

.ask-input :deep(.el-input__wrapper) {
  min-height: 40px;
  padding: 0 8px;
  background: transparent;
  box-shadow: none !important;
}

.ask-action {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex: none;
  height: 40px;
  padding: 0 18px;
  border-radius: var(--radius);
  font-weight: 600;
}

.ask-action:not(.is-disabled):hover .el-icon {
  transform: translateX(2px);
}

.ask-action .el-icon {
  transition: transform 0.16s var(--ease-out-expo);
}

.ask-bottom {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px 20px;
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--line-soft);
}

.ask-scope {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}

.ask-presets {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 14px;
}

.ask-bar-label {
  color: var(--ink-3);
  font-size: 13px;
}

.scope-pill {
  max-width: 170px;
  overflow: hidden;
  padding: 4px 10px;
  border: 1px solid transparent;
  border-radius: var(--radius);
  background: transparent;
  color: var(--ink-3);
  font: inherit;
  font-size: 13px;
  font-weight: 500;
  text-overflow: ellipsis;
  white-space: nowrap;
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease, border-color 0.15s ease;
}

.scope-pill:hover {
  background: var(--paper-soft);
  color: var(--ink);
}

.scope-pill.is-active {
  border-color: var(--pine-border);
  background: var(--pine-soft);
  color: var(--pine);
  font-weight: 600;
}

.preset-chip {
  padding: 2px 0;
  border: 0;
  background: transparent;
  color: var(--ink-2);
  font-family: inherit;
  font-size: 13px;
  text-underline-offset: 4px;
  cursor: pointer;
  transition: color 0.15s ease;
}

.preset-chip:hover {
  color: var(--pine);
  text-decoration: underline;
}

/* ------------------------------------------------------------------ */
/* 非对称双栏工作区                                                    */
/* ------------------------------------------------------------------ */

.workspace-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.32fr) minmax(0, 0.88fr);
  gap: 16px;
  align-items: stretch;
}

.recent,
.ledger {
  display: flex;
  flex-direction: column;
  min-width: 0;
  padding: 20px 22px;
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  background: var(--surface);
  box-shadow: var(--shadow-card);
}

.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--line);
}

.section-head h2 {
  margin: 0;
  color: var(--ink);
  font-size: 16px;
  font-weight: 600;
  letter-spacing: -0.005em;
}

.section-note {
  color: var(--ink-3);
  font-size: 13px;
}

.section-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  color: var(--pine);
  font-size: 13px;
  font-weight: 500;
  transition: color 0.15s ease;
}

.section-link:hover {
  color: var(--pine-dark);
  text-decoration: underline;
  text-underline-offset: 4px;
}

.recent-skeleton {
  margin-top: 12px;
}

.recent-list {
  display: flex;
  flex-direction: column;
  margin: 0;
  padding: 0;
  list-style: none;
}

.recent-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 14px 4px;
  border-bottom: 1px solid var(--line-soft);
  transition: background-color 0.14s ease;
}

.recent-item:last-child {
  border-bottom: 0;
}

.recent-item:hover {
  background: var(--paper-soft);
}

.recent-hit {
  display: block;
  flex: 1;
  min-width: 0;
}

.recent-top {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.recent-name {
  overflow: hidden;
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.recent-item:hover .recent-name {
  color: var(--pine);
}

.recent-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  margin-top: 3px;
  color: var(--ink-3);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

.recent-meta i {
  margin: 0 6px;
  font-style: normal;
  color: var(--line-strong);
}

.recent-bar {
  display: block;
  width: 140px;
  max-width: 100%;
  height: 3px;
  margin-top: 7px;
  border-radius: 2px;
  background: var(--sunken);
  overflow: hidden;
}

.recent-bar-fill {
  display: block;
  height: 100%;
  background: var(--pine);
  opacity: 0.78;
  transition: width 0.3s var(--ease-out-expo), opacity 0.16s ease;
}

.recent-item:hover .recent-bar-fill {
  opacity: 1;
}

.recent-actions {
  display: inline-flex;
  align-items: center;
  gap: 14px;
  flex: none;
}

.recent-btn {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  color: var(--ink-3);
  font-size: 13px;
  font-weight: 500;
  white-space: nowrap;
  transition: color 0.15s ease;
}

.recent-btn:hover {
  color: var(--ink);
  text-decoration: underline;
  text-underline-offset: 4px;
}

.recent-btn.is-ask {
  color: var(--pine);
  font-weight: 600;
}

.recent-btn.is-ask:hover {
  color: var(--pine-dark);
}

.recent-more {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: auto;
  padding-top: 12px;
  border-top: 1px solid var(--line-soft);
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.5;
  transition: color 0.16s ease;
}

.recent-more:hover {
  color: var(--pine);
}

.recent-more .el-icon {
  flex: none;
  transition: transform 0.16s var(--ease-out-expo);
}

.recent-more:hover .el-icon {
  transform: translateX(3px);
}

.recent-empty {
  margin-top: 14px;
  padding: 16px;
  border: 1px dashed var(--line-strong);
  border-radius: var(--radius);
  background: var(--paper-soft);
  color: var(--ink-3);
  font-size: 13.5px;
  line-height: 1.7;
}

.recent-empty p {
  margin: 0 0 8px;
}

.empty-cta {
  color: var(--pine);
  font-size: 13.5px;
  font-weight: 600;
}

/* 右侧知识空间统计与服务口径（纯细线分割，无嵌套卡片） */
.metric-pair {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  border-bottom: 1px solid var(--line-soft);
}

.metric-tile {
  display: flex;
  flex-direction: column;
  padding: 18px 12px 18px 2px;
  transition: background-color 0.15s ease;
}

.metric-tile + .metric-tile {
  padding-left: 18px;
  border-left: 1px solid var(--line-soft);
}

.metric-tile:hover .ledger-value {
  color: var(--pine);
}

.ledger-value {
  color: var(--ink);
  font-size: 32px;
  font-weight: 600;
  font-variant-numeric: tabular-nums lining-nums;
  letter-spacing: -0.025em;
  line-height: 1;
  transition: color 0.16s ease;
}

.ledger-value small {
  margin-left: 4px;
  color: var(--ink-3);
  font-size: 13px;
  font-weight: 400;
  letter-spacing: 0;
}

.metric-label {
  margin-top: 10px;
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
}

.metric-sub {
  margin-top: 3px;
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.45;
}

.space-service {
  margin-top: auto;
  padding-top: 16px;
}

.service-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.service-title {
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
}

.ledger-state {
  color: var(--ink-3);
  font-size: 13px;
  font-weight: 500;
}

.service-desc {
  margin: 6px 0 0;
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.6;
}

/* ------------------------------------------------------------------ */
/* 响应式                                                             */
/* ------------------------------------------------------------------ */

@media (max-width: 1140px) {
  .workspace-grid {
    grid-template-columns: 1fr;
  }

  .space-service {
    margin-top: 14px;
  }
}

@media (max-width: 700px) {
  .home {
    gap: 14px;
  }

  .home-hero {
    flex-direction: column;
    align-items: flex-start;
    gap: 10px;
  }

  .hero-copy h1 {
    font-size: 22px;
  }

  .hero-actions {
    width: 100%;
    flex-wrap: wrap;
  }

  .ask-studio,
  .recent,
  .ledger {
    padding: 16px;
  }

  .ask-form {
    flex-direction: column;
    align-items: stretch;
    padding: 8px;
  }

  .ask-action {
    width: 100%;
    justify-content: center;
  }

  .recent-item {
    flex-direction: column;
    align-items: stretch;
  }

  .recent-actions {
    justify-content: flex-end;
  }

  .metric-pair {
    grid-template-columns: 1fr;
  }

  .metric-tile + .metric-tile {
    padding-left: 2px;
    border-left: 0;
    border-top: 1px solid var(--line-soft);
  }
}
</style>
