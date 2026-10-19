<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { kbApi, statsApi } from '@/api'

/**
 * 统计看板（§3.3.6）。接口 `GET /api/kb/stats` 后端早就通了，
 * 但界面上一直没有入口 —— 和第二处那个文档页一样，属于"能力有、看不见"。
 *
 * ★ 这一页最容易写错的四件事，全在字段语义上（写错了不报错，只是数字不对）：
 *
 *   1. **三个比率都是 0~1 的小数**，不是百分比。显示时才 ×100。
 *   2. **`docCoverage` 与时间窗口无关** —— 它算"当前有多少文档 READY"，
 *      不是"这段时间处理了多少"。所以换窗口它不动是**对的**。
 *      这一条在页面底部明写了，否则用户会把它当成 bug。
 *   3. **分母为 0 时后端返回 0**，所以「0%」既可能是"一篇没就绪"，
 *      也可能是"压根没有文档"。接口没下发分母，前端**不去猜** ——
 *      老老实实显示 0%，并在说明里讲清这个歧义。
 *   4. **范围永远是"我能看见的库"**，`kbId` 只是再收窄。传无权的 `kbId` 是 `10003`
 *      而不是空数据（空数据会让页面分不清"没数据"和"没权限"）。
 */
const kbs = ref([])
const loading = ref(false)
const errorMessage = ref('')
const data = ref(null)

const route = useRoute()
const router = useRouter()

// `?kbId=` 只是初值（可收藏、可从别处跳过来）。日期窗口不进 URL —— 它随时会被换，
// 存进链接里反而会让"我上次看的范围"变成别人的默认值。
const kbId = ref(typeof route.query.kbId === 'string' ? route.query.kbId : '')
const range = ref([])

const PRESETS = [
  { label: '近 7 天', days: 7 },
  { label: '近 30 天', days: 30 },
  { label: '近 90 天', days: 90 },
]
const activePreset = ref(7)

/** 本地日期 → `yyyy-MM-dd`。**不能用 `toISOString()`**：那是 UTC，晚上 8 点后会差一天。 */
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
  // `to` 含当天，所以"近 7 天"是 今天-6 ~ 今天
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
    // http.js 已经弹过 toast；这里留一条常驻的，区分"没数据"与"加载失败"
    errorMessage.value = e?.displayMessage || e?.message || '加载失败'
  } finally {
    loading.value = false
  }
}

function onKbChange() {
  // 只回写 kbId，`undefined` 会把参数从 URL 里摘掉（"全部知识库"不该留个空参）
  router.replace({ query: { ...route.query, kbId: kbId.value || undefined } })
  load()
}

/** 0~1 → `85.7%`。传 null/undefined 给 `—`，别把"没有值"显示成 0%。 */
function pct(v) {
  if (v === null || v === undefined || Number.isNaN(Number(v))) return '—'
  return `${(Number(v) * 100).toFixed(1)}%`
}

const trend = computed(() => data.value?.trend || [])
const topQueries = computed(() => data.value?.topQueries || [])

/**
 * 柱状图的纵轴上限。**至少给 1** —— 全部为 0 时（新部署、没人问过）
 * 分母是 0，柱高会变成 `NaN`，整块图直接消失。
 */
const maxCount = computed(() => Math.max(1, ...trend.value.map((p) => Number(p.requestCount) || 0)))

function barHeight(count) {
  const h = ((Number(count) || 0) / maxCount.value) * 100
  // 有数据但极小时给 2% 的最小高度：否则"一天 1 次"会和"0 次"看起来一样
  return Number(count) > 0 ? `${Math.max(2, h)}%` : '0%'
}

/**
 * 刻度是否显示。90 天窗口下每天一个 `MM-DD` 会挤成一片黑 ——
 * 最多标 12 个，其余留空；柱子和 tooltip 一个不少，只是不标字。
 */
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
      <h2 class="title">统计看板</h2>
      <div class="spacer" />

      <el-select
        v-model="kbId"
        class="stats-kb-select"
        placeholder="全部知识库"
        style="width: 190px"
        @change="onKbChange"
      >
        <el-option label="全部知识库" value="" />
        <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="String(k.id)" />
      </el-select>

      <el-button
        v-for="p in PRESETS"
        :key="p.days"
        :type="activePreset === p.days ? 'primary' : 'default'"
        class="btn-preset"
        @click="applyPreset(p.days)"
      >
        {{ p.label }}
      </el-button>

      <el-date-picker
        v-model="range"
        class="stats-range"
        type="daterange"
        value-format="YYYY-MM-DD"
        start-placeholder="起始日"
        end-placeholder="结束日"
        style="width: 240px"
        @change="onRangeChange"
      />
      <el-button class="btn-refresh" @click="load">刷新</el-button>
    </div>

    <el-alert
      v-if="errorMessage"
      type="error"
      show-icon
      :closable="false"
      :title="errorMessage"
      style="margin-bottom: 12px"
    />

    <div v-loading="loading" class="body">
      <!-- 四张指标卡。白底 + 细边框，不用渐变/阴影堆视觉效果。 -->
      <div class="cards">
        <div class="card metric-doc-coverage">
          <div class="card-label">文档就绪率</div>
          <div class="card-value">{{ pct(data?.docCoverage) }}</div>
          <div class="card-note">已就绪 / 全部文档（<b>不看时间窗口</b>）</div>
        </div>
        <div class="card metric-hit-rate">
          <div class="card-label">检索命中率</div>
          <div class="card-value">{{ pct(data?.hitRate) }}</div>
          <div class="card-note">窗口内 <b>{{ totalRequests }}</b> 次请求里召回有内容的比例</div>
        </div>
        <div class="card metric-reject-rate">
          <div class="card-label">拒答率</div>
          <div class="card-value">{{ pct(data?.rejectRate) }}</div>
          <div class="card-note">一个片段都没召回、直接拒答的比例</div>
        </div>
        <div class="card metric-latency">
          <div class="card-label">延迟</div>
          <div class="card-value">
            {{ data?.avgLatencyMs ?? '—' }}<span class="unit">ms</span>
          </div>
          <div class="card-note">平均 / <b>P95 {{ data?.p95LatencyMs ?? '—' }} ms</b>（真实观测值，不插值）</div>
        </div>
      </div>

      <div class="panel trend-panel">
        <h3 class="panel-title">每日请求量</h3>
        <p v-if="!trend.length" class="muted empty">这个窗口内没有数据</p>
        <div v-else class="trend">
          <div v-for="(p, i) in trend" :key="p.date" class="trend-col">
            <el-tooltip placement="top" :show-after="80">
              <template #content>
                <div class="tip">
                  <div>{{ p.date }}</div>
                  <div>请求 {{ p.requestCount }} 次</div>
                  <div>命中率 {{ pct(p.hitRate) }} · 拒答率 {{ pct(p.rejectRate) }}</div>
                </div>
              </template>
              <div class="bar-wrap">
                <div class="bar" :style="{ height: barHeight(p.requestCount) }" />
              </div>
            </el-tooltip>
            <!-- 90 天窗口下每天一个日期会挤成一坨：最多标 12 个刻度，其余留空 -->
            <span class="bar-day">{{ showDay(i) ? p.date.slice(5) : '' }}</span>
          </div>
        </div>
      </div>

      <div class="panel">
        <h3 class="panel-title">按天明细</h3>
        <p class="muted hint">
          <code>trend</code> 是<b>按天补零</b>的 —— 没人提问的那天也会有一行，不是后端漏了。
        </p>
        <el-table :data="trend" class="trend-table" size="small" empty-text="这个窗口内没有数据">
          <!-- 用 min-width 而不是 width：四列都写死宽度时，总和小于容器宽度，
               el-table 只铺到那个宽度为止，右边留一大片空白（看着像没渲染完）。 -->
          <el-table-column prop="date" label="日期" min-width="140" />
          <el-table-column prop="requestCount" label="请求数" min-width="120" />
          <el-table-column label="命中率" min-width="120">
            <template #default="{ row }">{{ pct(row.hitRate) }}</template>
          </el-table-column>
          <el-table-column label="拒答率" min-width="120">
            <template #default="{ row }">{{ pct(row.rejectRate) }}</template>
          </el-table-column>
        </el-table>
      </div>

      <div class="panel">
        <h3 class="panel-title">高频问题</h3>
        <p class="muted hint">
          <code>hit</code> 是"这个问题<b>有没有命中过</b>"，不是命中率 —— 同一个问题问 5 次、
          3 次有召回，这里仍然是 <code>true</code>。
        </p>
        <el-table :data="topQueries" class="top-table" size="small" empty-text="这个窗口内没有提问记录">
          <el-table-column prop="question" label="问题" min-width="320" show-overflow-tooltip />
          <el-table-column prop="count" label="次数" width="90" />
          <el-table-column label="是否命中过" width="120">
            <template #default="{ row }">
              <el-tag :type="row.hit ? 'success' : 'danger'" size="small">
                {{ row.hit ? '有召回' : '没召回' }}
              </el-tag>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <div class="muted notes">
        <p>
          <b>「文档就绪率」不随时间窗口变化</b> —— 它算的是"当前有多少文档处于已就绪"，
          不是"这段时间处理了多少"。换了日期范围它不动是对的。
        </p>
        <p>
          <b>比率的分母为 0 时后端返回 0</b>，所以这里的 <code>0.0%</code> 有两种含义：
          有文档但一篇都没就绪 / 压根还没有任何文档。接口没有下发分母，这一页不去猜。
        </p>
        <p>
          范围永远是<b>你有权访问的知识库</b>；上面的库下拉只是在这个范围里再收窄一次。
          无权访问的库会直接报 <code>10003</code>，而不是显示成"没有数据"。
        </p>
      </div>
    </div>
  </div>
</template>

<style scoped>
.toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 14px;
  flex-wrap: wrap;
}

.title {
  margin: 0;
  font-size: 18px;
}

.spacer {
  flex: 1;
}

.body {
  min-height: 240px;
}

.cards {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}

.card {
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 4px;
  padding: 14px 16px;
}

.card-label {
  font-size: 13px;
  color: #606266;
}

.card-value {
  margin: 6px 0 4px;
  font-size: 26px;
  font-weight: 600;
  line-height: 1.2;
  color: #303133;
  font-variant-numeric: tabular-nums;
}

.card-value .unit {
  font-size: 13px;
  font-weight: 400;
  margin-left: 3px;
  color: #909399;
}

.card-note {
  font-size: 12px;
  color: #909399;
  line-height: 1.6;
}

.panel {
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 4px;
  padding: 14px 16px;
  margin-bottom: 14px;
}

.panel-title {
  margin: 0 0 10px;
  font-size: 14px;
  font-weight: 600;
  color: #303133;
}

.hint {
  margin: 0 0 10px;
  font-size: 12px;
  line-height: 1.7;
}

.trend {
  display: flex;
  align-items: flex-end;
  gap: 2px;
  height: 160px;
  padding-top: 8px;
}

.trend-col {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  height: 100%;
}

.bar-wrap {
  flex: 1;
  width: 100%;
  display: flex;
  align-items: flex-end;
  justify-content: center;
}

.bar {
  width: 70%;
  max-width: 26px;
  background: #79bbff;
  border-radius: 2px 2px 0 0;
}

.bar:hover {
  background: #409eff;
}

.bar-day {
  margin-top: 6px;
  font-size: 11px;
  color: #909399;
  white-space: nowrap;
  transform: scale(0.92);
}

.tip {
  font-size: 12px;
  line-height: 1.7;
}

.empty {
  margin: 20px 0;
  font-size: 13px;
}

.notes {
  font-size: 12px;
  line-height: 1.9;
}

.notes p {
  margin: 4px 0;
}

.notes code,
.hint code {
  background: #f5f7fa;
  padding: 1px 5px;
  border-radius: 3px;
  font-family: Consolas, Monaco, monospace;
}

.muted {
  color: #909399;
}
</style>
