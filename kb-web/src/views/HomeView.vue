<script setup>
import { computed, onMounted, ref } from 'vue'
import { kbApi, chatApi, aiConfigApi } from '@/api'
import { useUserStore } from '@/stores/user'

/**
 * 业务首页（2026-10-24 由「概览自检页」改造而来）。
 *
 * 这一页只做员工真正用得上的三件事：
 *   1. 一行欢迎语（名字 + 角色 + 今天日期）；
 *   2. 能直接开始提问的入口；
 *   3. 我的知识档案（可访问库 / 历史会话 / AI 状态）与最近的知识库。
 *
 * 数据全部来自对当前登录人已经做过权限过滤的只读接口，不暴露任何管理数据。
 * 2026-10-26 视觉改版：去掉三张等宽数字卡 + 卡片式快捷入口，改成档案式的
 * 横向账目与最近清单 —— 数字仍然清楚，但不再是“模板首页”的长相。
 */
const user = useUserStore()

const today = (() => {
  const d = new Date()
  const week = ['日', '一', '二', '三', '四', '五', '六'][d.getDay()]
  return `${d.getFullYear()} 年 ${d.getMonth() + 1} 月 ${d.getDate()} 日 · 星期${week}`
})()

const kbTotal = ref(null)
const kbRecent = ref([])
const sessionTotal = ref(null)
const aiConfigured = ref(false)
const loaded = ref(false)

const displayRoles = computed(() =>
  (user.roles || []).map((r) => (r === 'KB_ADMIN' ? '知识库管理员' : r)).join('、') || '普通用户',
)

function visibilityLabel(row) {
  return row.visibility === 'INTERNAL' ? '全员可读' : '私有'
}

onMounted(async () => {
  // 首页的数据是“锦上添花”，任何一块拿不到都不该把首页打成错误页。
  try {
    const kbs = await kbApi.page({ pageNum: 1, pageSize: 5 })
    kbTotal.value = typeof kbs?.total === 'number' ? kbs.total : 0
    kbRecent.value = (kbs?.list || []).slice(0, 4)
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
    aiConfigured.value = Boolean(cfg?.chatModel && cfg?.hasApiKey)
  } catch {
    aiConfigured.value = false
  }
  loaded.value = true
})
</script>

<template>
  <div class="home">
    <header class="home-hero">
      <div class="hero-copy">
        <h1>你好，{{ user.displayName || user.username }}</h1>
        <p>
          制度、手册和项目资料都在这里。可以直接提问，也可以按知识库浏览文档；
          你能看到的范围，由部门与授权决定。
        </p>
      </div>
      <div class="hero-meta">
        <span class="hero-date">{{ today }}</span>
        <span class="hero-role">{{ displayRoles }}</span>
      </div>
    </header>

    <router-link v-if="loaded && !aiConfigured" to="/settings/ai" class="notice">
      <span class="notice-mark" aria-hidden="true">!</span>
      <span class="notice-text">
        <strong>问答模型还没有配置</strong>
        <small>配置一次即可，每个账号独立保存。</small>
      </span>
      <span class="notice-action">去设置 <el-icon><ArrowRight /></el-icon></span>
    </router-link>

    <section class="ask-band">
      <div class="ask-copy">
        <h2>从一句问题开始</h2>
        <p>例如「年假有几天」「报销流程怎么走」，回答会附上出处。</p>
      </div>
      <router-link to="/chat" class="ask-action">
        去提问
        <el-icon><ArrowRight /></el-icon>
      </router-link>
    </section>

    <div class="home-grid">
      <section class="ledger">
        <div class="section-head">
          <h2>我的档案</h2>
          <span class="section-note">只统计你有权访问的内容</span>
        </div>

        <router-link to="/kb" class="ledger-row">
          <span class="ledger-label">可访问知识库</span>
          <span class="ledger-value">{{ kbTotal === null ? '—' : kbTotal }}<small>个</small></span>
          <el-icon class="ledger-arrow"><ArrowRight /></el-icon>
        </router-link>
        <router-link to="/chat" class="ledger-row">
          <span class="ledger-label">我的历史会话</span>
          <span class="ledger-value">{{ sessionTotal === null ? '—' : sessionTotal }}<small>个</small></span>
          <el-icon class="ledger-arrow"><ArrowRight /></el-icon>
        </router-link>
        <router-link to="/settings/ai" class="ledger-row">
          <span class="ledger-label">问答模型</span>
          <span class="ledger-value ledger-state" :class="{ ready: aiConfigured }">
            <i aria-hidden="true" />
            {{ aiConfigured ? '已配置' : '待配置' }}
          </span>
          <el-icon class="ledger-arrow"><ArrowRight /></el-icon>
        </router-link>
      </section>

      <section class="recent">
        <div class="section-head">
          <h2>最近的知识库</h2>
          <router-link to="/kb" class="section-link">全部</router-link>
        </div>

        <ul v-if="kbRecent.length" class="recent-list">
          <li v-for="kb in kbRecent" :key="kb.id">
            <router-link :to="{ name: 'docs', query: { kbId: String(kb.id) } }" class="recent-item">
              <span class="recent-name">{{ kb.name }}</span>
              <span class="recent-meta">
                {{ visibilityLabel(kb) }}
                <i aria-hidden="true">·</i>
                {{ kb.docCount || 0 }} 篇
                <i aria-hidden="true">·</i>
                {{ kb.ownerName || '—' }}
              </span>
              <el-icon class="recent-arrow"><ArrowRight /></el-icon>
            </router-link>
          </li>
        </ul>
        <p v-else class="recent-empty">
          还没有可访问的知识库。管理员可以在「知识库」页新建，或给你授权。
        </p>
      </section>
    </div>

    <section class="quick">
      <div class="section-head">
        <h2>常用入口</h2>
      </div>
      <div class="quick-row">
        <router-link to="/docs" class="quick-item">
          <el-icon><Document /></el-icon>
          <span>
            <strong>文档</strong>
            <small>浏览、预览与下载</small>
          </span>
        </router-link>
        <router-link to="/kb" class="quick-item">
          <el-icon><Collection /></el-icon>
          <span>
            <strong>知识库</strong>
            <small>建库、传文档、授权</small>
          </span>
        </router-link>
        <router-link to="/stats" class="quick-item">
          <el-icon><DataLine /></el-icon>
          <span>
            <strong>统计看板</strong>
            <small>使用量与文档覆盖</small>
          </span>
        </router-link>
        <router-link v-if="user.isAdmin" to="/system-status" class="quick-item">
          <el-icon><Monitor /></el-icon>
          <span>
            <strong>系统自检</strong>
            <small>连通性与能力清单</small>
          </span>
        </router-link>
      </div>
    </section>
  </div>
</template>

<style scoped>
.home {
  display: flex;
  flex-direction: column;
  gap: 0;
}

/* ------------------------------------------------------------------ */
/* 抬头                                                               */
/* ------------------------------------------------------------------ */

.home-hero {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 40px;
  padding-bottom: 28px;
  border-bottom: 1px solid var(--line);
}

.hero-copy h1 {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 42px;
  font-weight: 600;
  line-height: 1.24;
  letter-spacing: -0.015em;
}

.hero-copy p {
  max-width: 56ch;
  margin: 14px 0 0;
  color: var(--ink-2);
  font-size: 14px;
  line-height: 1.9;
}

.hero-meta {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  flex: none;
  gap: 5px;
  padding-bottom: 4px;
  text-align: right;
}

.hero-date {
  color: var(--ink-2);
  font-family: var(--font-display);
  font-size: 14px;
  font-weight: 500;
}

.hero-role {
  color: var(--ink-3);
  font-size: 11px;
  letter-spacing: 0.04em;
}

/* ------------------------------------------------------------------ */
/* 模型未配置的提示：一条纸带，不是警告横幅                            */
/* ------------------------------------------------------------------ */

.notice {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-top: 20px;
  padding: 13px 16px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  transition: border-color 0.16s ease, background-color 0.16s ease;
}

.notice:hover {
  border-color: var(--line-strong);
  background: var(--surface-strong);
}

.notice-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 20px;
  height: 20px;
  border: 1px solid #d8c39d;
  border-radius: 50%;
  color: var(--gold);
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 600;
}

.notice-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
  gap: 1px;
}

.notice-text strong {
  color: var(--ink);
  font-size: 12px;
  font-weight: 600;
}

.notice-text small {
  color: var(--ink-3);
  font-size: 11px;
}

.notice-action {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-left: auto;
  flex: none;
  color: var(--pine);
  font-size: 12px;
  font-weight: 500;
}

/* ------------------------------------------------------------------ */
/* 提问入口                                                           */
/* ------------------------------------------------------------------ */

.ask-band {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 32px;
  margin-top: 28px;
  padding: 26px 28px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
}

.ask-copy h2 {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 23px;
  font-weight: 600;
  line-height: 1.4;
}

.ask-copy p {
  margin: 5px 0 0;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.7;
}

.ask-action {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  flex: none;
  height: 38px;
  padding: 0 18px;
  border: 1px solid var(--pine);
  border-radius: var(--radius);
  background: var(--pine);
  color: #fcfbf4;
  font-size: 13px;
  font-weight: 500;
  letter-spacing: 0.02em;
  transition: background-color 0.16s ease, border-color 0.16s ease;
}

.ask-action:hover {
  border-color: var(--pine-dark);
  background: var(--pine-dark);
  color: #fcfbf4;
}

/* ------------------------------------------------------------------ */
/* 两栏：账目 + 最近知识库                                             */
/* ------------------------------------------------------------------ */

.home-grid {
  display: grid;
  grid-template-columns: minmax(0, 0.9fr) minmax(0, 1.1fr);
  gap: 48px;
  margin-top: 40px;
}

.section-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 16px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--line);
}

.section-head h2 {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 18px;
  font-weight: 600;
  letter-spacing: 0.01em;
}

.section-note {
  color: var(--ink-3);
  font-size: 11px;
  letter-spacing: 0.02em;
}

.section-link {
  color: var(--pine);
  font-size: 11px;
  text-underline-offset: 3px;
}

.section-link:hover {
  text-decoration: underline;
}

.ledger-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto 14px;
  align-items: center;
  gap: 14px;
  padding: 16px 2px;
  border-bottom: 1px solid var(--line-soft);
  transition: color 0.16s ease;
}

.ledger-row:hover {
  color: var(--pine);
}

.ledger-label {
  color: var(--ink-2);
  font-size: 13px;
}

.ledger-value {
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 24px;
  font-weight: 600;
  font-variant-numeric: tabular-nums lining-nums;
  line-height: 1;
}

.ledger-value small {
  margin-left: 3px;
  color: var(--ink-3);
  font-family: var(--font-ui);
  font-size: 11px;
  font-weight: 400;
}

.ledger-state {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-family: var(--font-ui);
  font-size: 12px;
  font-weight: 500;
}

.ledger-state i {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--gold);
}

.ledger-state.ready {
  color: var(--pine);
}

.ledger-state.ready i {
  background: var(--success);
}

.ledger-arrow {
  color: var(--line-strong);
  font-size: 12px;
  transition: color 0.16s ease, transform 0.16s ease;
}

.ledger-row:hover .ledger-arrow {
  color: var(--pine);
  transform: translateX(2px);
}

.recent-list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.recent-item {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  grid-template-areas:
    'name arrow'
    'meta arrow';
  gap: 2px 12px;
  padding: 13px 2px;
  border-bottom: 1px solid var(--line-soft);
}

.recent-name {
  grid-area: name;
  overflow: hidden;
  color: var(--ink);
  font-size: 13px;
  font-weight: 500;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.recent-item:hover .recent-name {
  color: var(--pine);
}

.recent-meta {
  grid-area: meta;
  color: var(--ink-3);
  font-size: 11px;
  letter-spacing: 0.01em;
}

.recent-meta i {
  margin: 0 5px;
  font-style: normal;
  color: var(--line-strong);
}

.recent-arrow {
  grid-area: arrow;
  align-self: center;
  color: var(--line-strong);
  font-size: 12px;
}

.recent-empty {
  margin: 16px 0 0;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.8;
}

/* ------------------------------------------------------------------ */
/* 常用入口                                                           */
/* ------------------------------------------------------------------ */

.quick {
  margin-top: 42px;
}

.quick-row {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 0;
  border-bottom: 1px solid var(--line-soft);
}

.quick-item {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 16px 18px 16px 0;
  border-right: 1px solid var(--line-soft);
}

.quick-item + .quick-item {
  padding-left: 18px;
}

.quick-item:last-child {
  border-right: 0;
}

.quick-item .el-icon {
  flex: none;
  margin-top: 2px;
  color: var(--ink-3);
  font-size: 16px;
}

.quick-item span {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.quick-item strong {
  color: var(--ink);
  font-size: 12px;
  font-weight: 600;
}

.quick-item small {
  color: var(--ink-3);
  font-size: 11px;
  line-height: 1.6;
}

.quick-item:hover strong,
.quick-item:hover .el-icon {
  color: var(--pine);
}

/* ------------------------------------------------------------------ */
/* 响应式                                                             */
/* ------------------------------------------------------------------ */

@media (max-width: 1080px) {
  .home-grid {
    grid-template-columns: 1fr;
    gap: 34px;
  }

  .quick-row {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .quick-item:nth-child(2) {
    border-right: 0;
  }

  .quick-item:nth-child(3),
  .quick-item:nth-child(4) {
    border-top: 1px solid var(--line-soft);
  }
}

@media (max-width: 700px) {
  .home-hero {
    flex-direction: column;
    align-items: flex-start;
    gap: 16px;
  }

  .hero-copy h1 {
    font-size: 32px;
  }

  .hero-meta {
    flex-direction: row;
    align-items: baseline;
    gap: 12px;
    padding: 0;
    text-align: left;
  }

  .ask-band {
    flex-direction: column;
    align-items: flex-start;
    gap: 18px;
    padding: 20px;
  }

  .ask-action {
    width: 100%;
    justify-content: center;
  }

  .quick-row {
    grid-template-columns: 1fr;
  }

  .quick-item,
  .quick-item + .quick-item {
    padding: 13px 0;
    border-right: 0;
    border-top: 1px solid var(--line-soft);
  }

  .quick-item:first-child {
    border-top: 0;
  }
}
</style>