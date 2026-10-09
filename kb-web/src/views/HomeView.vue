<script setup>
import { computed, onMounted, ref } from 'vue'
import { newTraceId } from '@/utils/trace'

/**
 * 骨架自检页。
 *
 * 这里故意**不用** axios 封装，直接 fetch 拿整包响应 —— 因为这一页要看的就是
 * 「响应头 / 响应体里的 traceId 是否一致」这种东西，封装之后反而看不到。
 * 请求头里带的 traceId 由前端生成，后端 TraceIdFilter 会把它写进 MDC 并原样回写到响应头。
 */

const probes = ref([])
const loading = ref(false)
const checkedAt = ref('')

async function probe(name, path, note) {
  const traceId = newTraceId()
  const started = performance.now()
  try {
    const res = await fetch(path, { headers: { 'X-Trace-Id': traceId } })
    const text = await res.text()
    let body
    try {
      body = JSON.parse(text)
    } catch {
      body = text
    }
    const responseTraceId = res.headers.get('X-Trace-Id')
    return {
      name,
      path,
      note,
      ok: res.ok,
      status: res.status,
      sentTraceId: traceId,
      responseTraceId,
      // 响应头 == 前端发的那个 -> 链路没断
      traceIdMatched: responseTraceId === traceId,
      elapsedMs: Math.round(performance.now() - started),
      body,
    }
  } catch (e) {
    return {
      name,
      path,
      note,
      ok: false,
      status: null,
      sentTraceId: traceId,
      responseTraceId: null,
      traceIdMatched: false,
      elapsedMs: Math.round(performance.now() - started),
      error: e?.message || String(e),
    }
  }
}

async function check() {
  loading.value = true
  probes.value = await Promise.all([
    probe('后端自检', '/api/health', '项目里目前唯一实现了的接口'),
    probe('健康检查', '/actuator/health', 'Spring Boot Actuator，db 挂了这里会变 DOWN'),
  ])
  checkedAt.value = new Date().toLocaleTimeString('zh-CN')
  loading.value = false
}

onMounted(check)

const pretty = (v) => JSON.stringify(v, null, 2)

const capabilityRows = computed(() => [
  { item: 'traceId 全链路（响应头 + 响应体 + 日志 MDC）', state: '已实现', detail: 'TraceIdFilter' },
  { item: 'MyBatis-Plus 分页拦截器', state: '已实现', detail: 'MybatisPlusConfig，上限 500 条且超限静默截断' },
  { item: '全局异常处理 + 统一返回体', state: '已实现', detail: 'Result / GlobalExceptionHandler' },
  { item: '业务表与数据库迁移', state: '未实现', detail: 'kb_platform 库里零张表，也没引 Flyway' },
  { item: '鉴权（JWT / Spring Security）', state: '未实现', detail: 'pom 里没有 spring-security，登录接口是 404' },
  { item: '业务接口（知识库 / 文档 / 问答）', state: '未实现', detail: '除 /api/health 外全部未实现' },
  { item: 'kb-ai（Python AI 服务）', state: '未实现', detail: '目录都还没建，SSE 问答暂时调不通' },
])
</script>

<template>
  <div>
    <div class="toolbar">
      <h2 class="title">概览</h2>
      <div class="spacer" />
      <span v-if="checkedAt" class="muted">检测于 {{ checkedAt }}</span>
      <el-button :loading="loading" @click="check">
        <el-icon><Refresh /></el-icon>
        <span>重新检测</span>
      </el-button>
    </div>

    <el-alert
      v-if="probes.length && probes.every((p) => !p.ok)"
      type="error"
      show-icon
      :closable="false"
      title="后端没连上"
      description="先确认 kb-java 起来了：cmd 里跑 kb-java/run-dev.cmd，或 IDEA 里跑 KbApplication，端口 8081。"
      style="margin-bottom: 16px"
    />

    <el-row :gutter="16">
      <el-col v-for="p in probes" :key="p.path" :xs="24" :md="12">
        <el-card shadow="never" class="probe-card">
          <template #header>
            <div class="probe-header">
              <div>
                <strong>{{ p.name }}</strong>
                <span class="muted mono">{{ p.path }}</span>
              </div>
              <el-tag :type="p.ok ? 'success' : 'danger'" size="small" effect="dark">
                {{ p.status ?? '连接失败' }}
              </el-tag>
            </div>
          </template>

          <dl class="kv">
            <dt>耗时</dt>
            <dd>{{ p.elapsedMs }} ms</dd>
            <dt>前端发送</dt>
            <dd class="mono">{{ p.sentTraceId }}</dd>
            <dt>响应头返回</dt>
            <dd class="mono">{{ p.responseTraceId ?? '（无）' }}</dd>
            <dt>链路一致</dt>
            <dd>
              <el-tag :type="p.traceIdMatched ? 'success' : 'warning'" size="small">
                {{ p.traceIdMatched ? '一致' : '不一致 / 拿不到' }}
              </el-tag>
            </dd>
          </dl>

          <p class="muted note">{{ p.note }}</p>
          <pre class="json">{{ p.error ? p.error : pretty(p.body) }}</pre>
        </el-card>
      </el-col>
    </el-row>

    <el-card shadow="never" class="cap-card">
      <template #header><strong>骨架能力清单</strong></template>
      <el-table :data="capabilityRows" size="small" :show-header="true">
        <el-table-column prop="item" label="能力" min-width="240" />
        <el-table-column prop="state" label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="row.state === '已实现' ? 'success' : 'info'" size="small">
              {{ row.state }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="detail" label="说明" min-width="280" />
      </el-table>
      <p class="muted foot">
        这张表就是当前后端的真实进度。写业务页面之前先看它一眼，别把「后端没实现」当成前端 bug 调。
      </p>
    </el-card>
  </div>
</template>

<style scoped>
.title {
  margin: 0;
  font-size: 18px;
}

.probe-card {
  margin-bottom: 16px;
}

.probe-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.probe-header .mono {
  margin-left: 8px;
  font-size: 12px;
}

.kv {
  display: grid;
  grid-template-columns: 88px 1fr;
  gap: 6px 12px;
  margin: 0 0 10px;
  font-size: 13px;
}

.kv dt {
  color: #909399;
}

.kv dd {
  margin: 0;
  word-break: break-all;
}

.mono {
  font-family: Consolas, Monaco, monospace;
}

.note {
  margin: 0 0 8px;
}

.json {
  max-height: 200px;
  overflow: auto;
  margin: 0;
  padding: 10px;
  background: #f5f7fa;
  border-radius: 4px;
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
}

.cap-card {
  margin-top: 4px;
}

.foot {
  margin: 12px 0 0;
}
</style>
