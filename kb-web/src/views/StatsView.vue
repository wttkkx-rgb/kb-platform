<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { kbApi, statsApi } from '@/api'

/**
 * 统计看板（§3.3.6）。
 * 保持后端接口口径与真实指标语义，无数据或分母为 0 均如实呈现在界面中。
 */
const kbs = ref([])
const loading = ref(false)
const errorMessage = ref('')
const data = ref(null)

const route = useRoute()
const router = useRouter()

const kbId = ref(typeof route.query.kbId === 'string' ? route.query.kbId : '')
const range = ref([])

const PRESETS = [
  { label: '近 7 天', days: 7 },
  { label: '近 30 天', days: 30 },
  { label: '近 90 天', days: 90 },
]
const activePreset = ref(7)

function ymd(d) {
  const p = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

function daysAgo(n) {
  const d = new Date()
  d.setDate(d.getDate() - n)
  return d
}

function applyPreset(days) {
  activePreset.value = days
  range.value = [ymd(daysAgo(days - 1)), ymd(new Date())]
  load()
}

async function loadKbs() {
  try {
    const page = await kbApi.page({ pageNum: 1, pageSize: 100 })
    kbs.value = page?.list || []
  } catch {
    kbs.value = []
  }
}

async function load() {
  loading.value = true
  errorMessage.value = ''
  try {
    data.value = await statsApi.get({
      kbId: kbId.value || undefined,
      from: range.value?.[0] || undefined,
      to: range.value?.[1] || undefined,
    })
  } catch (e) {
    data.value = null
    errorMessage.value = e?.displayMessage || e?.message || '加载失败'
  } finally {
    loading.value = false
  }
}

function onKbChange() {
  router.replace({ query: { ...route.query, kbId: kbId.value || undefined } })
  load()
}

function pct(v) {
  if (v === null || v === undefined || Number.isNaN(Number(v))) return '—'
  return `${(Number(v) * 100).toFixed(1)}%`
}

function pctWidth(v) {
  if (v === null || v === undefined || Number.isNaN(Number(v))) return '0%'
  const clamped = Math.min(100, Math.max(0, Number(v) * 100))
  return `${clamped.toFixed(1)}%`
}

const trend = computed(() => data.value?.trend || [])
const topQueries = computed(() => data.value?.topQueries || [])
const maxDisplayCount = computed(() => Math.max(0, ...trend.value.map((p) => Number(p.requestCount) || 0)))
const maxCount = computed(() => Math.max(1, maxDisplayCount.value))

function barHeight(count) {
  const h = ((Number(count) || 0) / maxCount.value) * 100
  return Number(count) > 0 ? `${Math.max(3, h)}%` : '0%'
}

const dayStep = computed(() => Math.max(1, Math.ceil(trend.value.length / 12)))
function showDay(i) {
  return i % dayStep.value === 0
}

const totalRequests = computed(() =>
  trend.value.reduce((sum, p) => sum + (Number(p.requestCount) || 0), 0),
)

function onRangeChange(v) {
  if (!v || v.length !== 2) return
  activePreset.value = 0
  load()
}

onMounted(async () => {
  range.value = [ymd(daysAgo(6)), ymd(new Date())]
  await loadKbs()
  await load()
})
</script>

<template>
  <div class="stats-view">
    <div class="toolbar">
      <h1 class="title">统计看板</h1>
      <div class="spacer" />

      <div class="filter-controls">
        <el-select
          v-model="kbId"
          class="stats-kb-select"
          placeholder="全部知识库"
          style="width: 172px"
          @change="onKbChange"
        >
          <el-option label="全部知识库" value="" />
          <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="String(k.id)" />
        </el-select>

        <div class="preset-group" role="group" aria-label="快捷时间范围">
          <button
            v-for="p in PRESETS"
            :key="p.days"
            type="button"
            class="btn-preset"
            :class="{ 'is-active': activePreset === p.days }"
            @click="applyPreset(p.days)"
          >
            {{ p.label }}
          </button>
        </div>

        <el-date-picker
          v-model="range"
          class="stats-range"
          type="daterange"
          value-format="YYYY-MM-DD"
          start-placeholder="起始日"
          end-placeholder="结束日"
          style="width: 224px"
          @change="onRangeChange"
        />
        <el-button class="btn-refresh" @click="load">
          <el-icon><Refresh /></el-icon>
          <span>刷新</span>
        </el-button>
      </div>
    </div>

    <p class="page-lede">
      统计范围限于当前账号有权访问的知识库。
    </p>

    <el-alert
      v-if="errorMessage"
      type="error"
      show-icon
      :closable="false"
      :title="errorMessage"
      style="margin-bottom: 14px"
    />

    <div v-loading="loading" class="body">
      <div class="cards">
        <div class="card metric-doc-coverage">
          <div class="card-label">文档就绪率</div>
          <div class="card-value">{{ pct(data?.docCoverage) }}</div>
          <div class="metric-meter" aria-hidden="true">
            <span class="metric-meter-fill is-pine" :style="{ width: pctWidth(data?.docCoverage) }" />
          </div>
          <div class="card-note">已就绪文档占全部文档的比例</div>
        </div>

        <div class="card metric-hit-rate">
          <div class="card-label">检索命中率</div>
          <div class="card-value">{{ pct(data?.hitRate) }}</div>
          <div class="metric-meter" aria-hidden="true">
            <span class="metric-meter-fill is-teal" :style="{ width: pctWidth(data?.hitRate) }" />
          </div>
          <div class="card-note">窗口内 <b>{{ totalRequests }}</b> 次请求的召回占比</div>
        </div>

        <div class="card metric-reject-rate">
          <div class="card-label">拒答率</div>
          <div class="card-value">{{ pct(data?.rejectRate) }}</div>
          <div class="metric-meter" aria-hidden="true">
            <span class="metric-meter-fill is-gold" :style="{ width: pctWidth(data?.rejectRate) }" />
          </div>
          <div class="card-note">未召回片段直接拒答的比例</div>
        </div>

        <div class="card metric-latency">
          <div class="card-label">平均延迟</div>
          <div class="card-value">
            {{ data?.avgLatencyMs ?? '—' }}<span class="unit">ms</span>
          </div>
          <div class="latency-sub">P95 {{ data?.p95LatencyMs ?? '—' }} ms</div>
          <div class="card-note">请求响应实测均值</div>
        </div>
      </div>

      <div class="panel trend-panel">
        <div class="panel-head">
          <div>
            <h2 class="panel-title">每日请求量</h2>
            <p class="panel-sub">悬停柱条查看当日命中与拒答明细</p>
          </div>
          <div v-if="trend.length" class="panel-stats">
            <span>合计 <b>{{ totalRequests }}</b> 次</span>
            <span class="sep" aria-hidden="true">·</span>
            <span>峰值 <b>{{ maxDisplayCount }}</b> 次/日</span>
          </div>
        </div>
        <p v-if="!trend.length" class="muted empty">这个窗口内没有数据</p>
        <div v-else class="trend-stage" :class="{ 'is-empty': totalRequests === 0 }">
          <div v-if="totalRequests === 0" class="trend-zero-hint">
            当前时间范围暂无问答记录
          </div>
          <div class="trend-gridlines" aria-hidden="true">
            <span />
            <span />
            <span />
          </div>
          <div class="trend">
            <div v-for="(p, i) in trend" :key="p.date" class="trend-col">
              <el-tooltip placement="top" :show-after="60">
                <template #content>
                  <div class="tip">
                    <div class="tip-date">{{ p.date }}</div>
                    <div>请求 <b>{{ p.requestCount }}</b> 次</div>
                    <div>命中率 {{ pct(p.hitRate) }} · 拒答率 {{ pct(p.rejectRate) }}</div>
                  </div>
                </template>
                <button
                  type="button"
                  class="bar-wrap"
                  :aria-label="`${p.date}：请求 ${p.requestCount} 次，命中率 ${pct(p.hitRate)}，拒答率 ${pct(p.rejectRate)}`"
                >
                  <span v-if="trend.length <= 14 || Number(p.requestCount) > 0" class="bar-val">
                    {{ p.requestCount ?? 0 }}
                  </span>
                  <div class="bar" :style="{ height: barHeight(p.requestCount) }" />
                </button>
              </el-tooltip>
              <span class="bar-day">{{ showDay(i) ? p.date.slice(5) : '' }}</span>
            </div>
          </div>
        </div>
      </div>

      <div class="detail-grid">
        <div class="panel">
          <h2 class="panel-title">高频问题</h2>
          <p class="muted hint">
            统计窗口内各问题的提问频次与召回情况
          </p>
          <el-table :data="topQueries" class="top-table" size="small" empty-text="这个窗口内没有提问记录">
            <el-table-column prop="question" label="问题" min-width="240" show-overflow-tooltip />
            <el-table-column prop="count" label="次数" width="80">
              <template #default="{ row }">
                <span class="mono-num">{{ row.count }}</span>
              </template>
            </el-table-column>
            <el-table-column label="是否命中过" width="108">
              <template #default="{ row }">
                <el-tag :type="row.hit ? 'success' : 'danger'" size="small">
                  {{ row.hit ? '有召回' : '没召回' }}
                </el-tag>
              </template>
            </el-table-column>
          </el-table>
        </div>

        <div class="panel">
          <h2 class="panel-title">按天明细</h2>
          <p class="muted hint">
            包含无请求日期的每日统计
          </p>
          <el-table :data="trend" class="trend-table" size="small" empty-text="这个窗口内没有数据" max-height="360">
            <el-table-column prop="date" label="日期" min-width="110">
              <template #default="{ row }">
                <span class="mono-num">{{ row.date }}</span>
              </template>
            </el-table-column>
            <el-table-column prop="requestCount" label="请求数" width="88">
              <template #default="{ row }">
                <span class="mono-num">{{ row.requestCount }}</span>
              </template>
            </el-table-column>
            <el-table-column label="命中率" width="90">
              <template #default="{ row }">
                <span class="mono-num">{{ pct(row.hitRate) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="拒答率" width="90">
              <template #default="{ row }">
                <span class="mono-num">{{ pct(row.rejectRate) }}</span>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <div class="notes">
        <p>文档就绪率反映当前实时索引进度；其余指标按上方所选日期范围统计。</p>
      </div>
    </div>
  </div>
</template>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 10px;
  flex-wrap: wrap;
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

.spacer {
  flex: 1;
}

.filter-controls {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.stats-kb-select {
  flex: none;
  width: 172px !important;
}

.stats-range {
  flex: none;
  width: 224px !important;
}

.preset-group {
  display: inline-flex;
  align-items: center;
  flex: none;
  gap: 2px;
  padding: 3px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
  box-shadow: var(--shadow-xs);
}

.btn-preset {
  min-height: 28px;
  padding: 4px 12px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--ink-2);
  font-family: inherit;
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease, box-shadow 0.15s ease;
}

.btn-preset:hover:not(.is-active) {
  background: var(--paper-soft);
  color: var(--pine);
}

.btn-preset.is-active {
  background: var(--obsidian);
  color: #ffffff;
  font-weight: 600;
}

.page-lede {
  max-width: 65ch;
  margin: 0 0 18px;
  color: var(--ink-3);
  font-size: 13.5px;
  line-height: 1.75;
}

.body {
  min-height: 240px;
}

.cards {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 1px;
  margin-bottom: 18px;
  border: 1px solid var(--line);
  border-radius: var(--radius-surface);
  background: var(--line);
  overflow: hidden;
  box-shadow: var(--shadow-card);
}

.card {
  display: flex;
  flex-direction: column;
  padding: 18px 20px;
  background: var(--surface);
}

.card-label {
  color: var(--ink-3);
  font-size: 13px;
  font-weight: 600;
}

.card-value {
  margin: 10px 0 10px;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 28px;
  font-weight: 600;
  font-variant-numeric: tabular-nums lining-nums;
  line-height: 1.1;
  letter-spacing: -0.02em;
}

.card-value .unit {
  margin-left: 4px;
  color: var(--ink-3);
  font-family: var(--font-ui);
  font-size: 13px;
  font-weight: 500;
}

.metric-meter {
  height: 4px;
  margin-bottom: 10px;
  border-radius: 2px;
  background: var(--sunken);
  overflow: hidden;
}

.metric-meter-fill {
  display: block;
  height: 100%;
  border-radius: 2px;
  transition: width 0.35s var(--ease-out-expo);
}

.metric-meter-fill.is-pine {
  background: var(--pine);
}

.metric-meter-fill.is-teal {
  background: var(--teal);
}

.metric-meter-fill.is-gold {
  background: var(--gold);
}

.latency-sub {
  margin-bottom: 8px;
  color: var(--pine);
  font-size: 13px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

.card-note {
  margin-top: auto;
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.55;
}

.card-note b {
  color: var(--ink-2);
  font-weight: 600;
}

.detail-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.1fr) minmax(0, 0.9fr);
  gap: 18px;
  margin-bottom: 18px;
}

.panel {
  min-width: 0;
  overflow: hidden;
  padding: 20px 22px;
  border: 1px solid var(--line);
  border-radius: var(--radius-surface);
  background: var(--surface);
  box-shadow: var(--shadow-card);
}

.trend-panel {
  margin-bottom: 18px;
}

.panel-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
  margin-bottom: 14px;
}

.panel-head .panel-title {
  margin: 0;
}

.panel-sub {
  margin: 3px 0 0;
  color: var(--ink-3);
  font-size: 13px;
}

.panel-stats {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--ink-3);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

.panel-stats b {
  color: var(--ink);
  font-weight: 600;
}

.panel-stats .sep {
  color: var(--line-strong);
}

.panel-title {
  margin: 0 0 6px;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 17px;
  font-weight: 600;
}

.hint {
  margin: 0 0 12px;
  font-size: 13px;
  line-height: 1.65;
}

.empty {
  margin: 24px 0;
  font-size: 13.5px;
  text-align: center;
}

.mono-num {
  font-family: var(--font-ui);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

/* ---- 柱状图 ---- */
.trend-stage {
  position: relative;
}

.trend-zero-hint {
  position: absolute;
  inset: 12px 16px 36px;
  z-index: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  text-align: center;
  color: var(--ink-3);
  font-size: 13px;
  pointer-events: none;
}

.trend-gridlines {
  position: absolute;
  inset: 10px 0 28px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  pointer-events: none;
}

.trend-gridlines span {
  display: block;
  border-top: 1px dashed var(--line-soft);
}

.trend {
  position: relative;
  display: flex;
  align-items: flex-end;
  gap: 4px;
  height: 196px;
  padding-top: 10px;
}

.trend-stage.is-empty .trend {
  height: 124px;
}

.trend-col {
  display: flex;
  flex: 1;
  flex-direction: column;
  align-items: center;
  height: 100%;
  min-width: 0;
  border-radius: 8px;
  transition: background-color 0.14s ease;
}

.trend-col:hover {
  background: var(--paper-soft);
}

.bar-wrap {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: flex-end;
  width: 100%;
  flex: 1;
  padding: 0;
  border: 0;
  border-bottom: 1px solid var(--line);
  background: transparent;
  cursor: pointer;
}

.bar-val {
  margin-bottom: 4px;
  color: var(--ink-3);
  font-family: var(--font-ui);
  font-size: 12px;
  line-height: 1;
  font-variant-numeric: tabular-nums;
}

@keyframes bar-grow {
  from {
    transform: scaleY(0.12);
    opacity: 0.4;
  }
  to {
    transform: scaleY(1);
    opacity: 1;
  }
}

.bar {
  width: 66%;
  max-width: 24px;
  border-radius: 4px 4px 0 0;
  background: var(--pine);
  transform-origin: bottom;
  animation: bar-grow 0.35s var(--ease-out-expo);
  transition: background-color 0.15s ease;
}

.bar-wrap:hover .bar,
.bar-wrap:focus-visible .bar {
  background: var(--pine-dark);
}

.bar-day {
  margin-top: 6px;
  padding-top: 2px;
  color: var(--ink-3);
  font-family: var(--font-ui);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  line-height: 1.5;
  white-space: nowrap;
}

.tip {
  font-size: 12px;
  line-height: 1.7;
}

.tip-date {
  font-weight: 600;
  margin-bottom: 2px;
}

/* ---- 页脚说明 ---- */
.notes {
  padding: 14px 18px;
  border: 1px solid var(--line);
  border-radius: var(--radius-surface);
  background: var(--surface);
  box-shadow: var(--shadow-card);
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.75;
}

.notes p {
  max-width: 82ch;
  margin: 3px 0;
}

.notes b {
  color: var(--ink-2);
  font-weight: 600;
}

@media (max-width: 1120px) {
  .detail-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

@media (max-width: 1080px) {
  .cards {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 700px) {
  .title {
    font-size: 22px;
  }

  .filter-controls {
    width: 100%;
  }

  .filter-controls .el-select,
  .filter-controls .stats-range {
    width: 100% !important;
  }

  .cards {
    grid-template-columns: 1fr;
    gap: 1px;
  }

  .panel {
    padding: 16px;
  }

  .trend {
    height: 160px;
    gap: 2px;
  }

  .trend-col:nth-child(even) .bar-day {
    visibility: hidden;
  }
}
</style>
