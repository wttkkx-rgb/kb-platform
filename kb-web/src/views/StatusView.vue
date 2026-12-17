<script setup>
import { computed, onMounted, ref } from 'vue'
import { newTraceId } from '@/utils/trace'
import { getToken } from '@/api/http'
import { useUserStore } from '@/stores/user'
import NoPermissionState from '@/components/NoPermissionState.vue'

const currentUser = useUserStore()
const isAdmin = computed(() => currentUser.isAdmin)

const probes = ref([])
const loading = ref(false)
const checkedAt = ref('')

async function probe(name, path, note, withAuth = false) {
  const traceId = newTraceId()
  const started = performance.now()
  const headers = { 'X-Trace-Id': traceId }
  if (withAuth) {
    const token = getToken()
    if (token) headers.Authorization = `Bearer ${token}`
  }
  try {
    const res = await fetch(path, { headers })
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
  if (!isAdmin.value) return
  loading.value = true
  probes.value = await Promise.all([
    probe('后端自检', '/api/health', '应用基础存活接口（无需登录）'),
    probe('健康检查', '/actuator/health', 'Spring Boot Actuator 与数据库健康状态'),
    probe('当前登录人', '/api/auth/me', '携带当前登录凭证校验身份状态', true),
  ])
  checkedAt.value = new Date().toLocaleTimeString('zh-CN')
  loading.value = false
}

onMounted(check)

const pretty = (v) => JSON.stringify(v, null, 2)

const capabilityRows = computed(() => [
  { item: '全链路 TraceId 追踪', state: '已启用', detail: '响应头、响应体与日志 MDC 统一回传 X-Trace-Id' },
  { item: '身份认证与会话控制', state: '已启用', detail: 'JWT 鉴权、登出失效及角色/部门变更即时清理旧凭证' },
  { item: '组织架构与权限管理', state: '已启用', detail: '部门树与用户管理均限定管理员角色访问' },
  { item: '知识库与授权范围', state: '已启用', detail: '支持按部门（含子部门）授权及只读/编辑/管理分级' },
  { item: '文档解析与分片上传', state: '已启用', detail: '支持直传、分片断点续传、异步解析切片与原文预览下载' },
  { item: '同库重复文件校验', state: '已启用', detail: '基于文件 MD5 识别同库重复文档并支持确认覆盖上传' },
  { item: '流式问答与原文溯源', state: '已启用', detail: 'SSE 流式输出结合检索召回引用，点击卡片核对原文' },
  { item: '检索效果与使用统计', state: '已启用', detail: '支持按知识库与时间窗口查看就绪率、命中率与延迟分布' },
  { item: '平台统一模型配置', state: '已启用', detail: '管理员集中维护问答模型参数，密钥加密持久化并脱敏展示' },
  { item: '向量重排（Rerank）', state: '已启用', detail: '召回粗排后二次精排提升回答参考准确率' },
])
</script>

<template>
  <div>
    <NoPermissionState
      v-if="!isAdmin"
      page-title="系统自检"
      title="你没有查看系统自检的权限"
      reason="系统自检与连通性诊断属于知识库管理员的排查工具"
      hint="日常只需使用「概览」「知识库」「文档」「智能问答」。需要平台侧支持，请联系知识库管理员。"
    />

    <template v-else>
      <div class="toolbar">
        <h1 class="title">系统自检</h1>
        <div class="spacer" />
        <span v-if="checkedAt" class="checked-time">检测于 {{ checkedAt }}</span>
        <el-button type="primary" :loading="loading" @click="check">
          <el-icon><Refresh /></el-icon>
          <span>重新检测</span>
        </el-button>
      </div>

      <p class="page-lede">
        三个只读探针检查链路连通与 traceId 回传。失败项会保留原始响应，方便定位。
      </p>

      <el-alert
        v-if="probes.length && probes.every((p) => !p.ok)"
        type="error"
        show-icon
        :closable="false"
        title="后端没连上"
        description="先确认 kb-java 起来了：cmd 里跑 kb-java/run-dev.cmd，或 IDEA 里跑 KbApplication，端口 8081。"
        style="margin-bottom: 16px"
      />

      <el-row class="probe-grid">
        <el-col v-for="p in probes" :key="p.path" :xs="24" :md="12">
          <el-card shadow="never" class="probe-card">
            <template #header>
              <div class="probe-header">
                <div class="probe-title">
                  <span class="probe-dot" :class="p.ok ? 'is-ok' : 'is-err'" aria-hidden="true" />
                  <strong>{{ p.name }}</strong>
                  <code class="mono">{{ p.path }}</code>
                </div>
                <el-tag :type="p.ok ? 'success' : 'danger'" size="small" effect="plain">
                  {{ p.status ?? '连接失败' }}
                </el-tag>
              </div>
            </template>

            <dl class="kv">
              <dt>耗时</dt>
              <dd><span class="latency-chip">{{ p.elapsedMs }} ms</span></dd>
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
        <template #header><strong>服务能力状态</strong></template>
        <el-table :data="capabilityRows" size="small" :show-header="true">
          <el-table-column prop="item" label="模块" min-width="200" />
          <el-table-column prop="state" label="状态" width="100">
            <template #default="{ row }">
              <el-tag :type="row.state === '已启用' ? 'success' : 'info'" size="small">
                {{ row.state }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="detail" label="说明" min-width="280" />
        </el-table>
        <p class="muted foot">
          展示当前部署环境接口连通状态与已启用能力清单。
        </p>
      </el-card>
    </template>
  </div>
</template>

<style scoped>
.toolbar {
  margin-bottom: 10px;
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

.checked-time {
  color: var(--ink-3);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

.page-lede {
  max-width: 65ch;
  margin: 0 0 18px;
  color: var(--ink-3);
  font-size: 13.5px;
  line-height: 1.75;
}

.probe-grid {
  margin-left: 0 !important;
  margin-right: 0 !important;
}

.probe-grid :deep(.el-col) {
  padding-left: 0 !important;
  padding-right: 0 !important;
}

.probe-card {
  height: calc(100% - 16px);
  margin-bottom: 16px;
}

@media (min-width: 992px) {
  .probe-grid :deep(.el-col:nth-child(odd)) {
    padding-right: 8px !important;
  }

  .probe-grid :deep(.el-col:nth-child(even)) {
    padding-left: 8px !important;
  }
}

.probe-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.probe-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.probe-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
}

.probe-dot.is-ok {
  background: var(--emerald-bright);
  box-shadow: 0 0 0 3px rgba(16, 185, 129, 0.2);
}

.probe-dot.is-err {
  background: var(--danger);
  box-shadow: 0 0 0 3px rgba(220, 38, 38, 0.18);
}

.probe-header strong {
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
}

.probe-header .mono {
  color: var(--ink-3);
  font-size: 11px;
}

.kv {
  display: grid;
  grid-template-columns: 92px 1fr;
  gap: 8px 12px;
  align-items: center;
  margin: 0 0 12px;
  color: var(--ink-2);
  font-size: 12px;
}

.kv dt {
  color: var(--ink-3);
}

.kv dd {
  margin: 0;
  word-break: break-all;
}

.latency-chip {
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

.mono {
  font-family: var(--font-mono);
}

.note {
  margin: 0 0 10px;
  font-size: 12px;
}

.json {
  max-height: 200px;
  overflow: auto;
  margin: 0;
  padding: 12px 14px;
  border: 1px solid #1e293b;
  border-radius: 10px;
  background: #0f172a;
  color: #e2e8f0;
  font-family: var(--font-mono);
  font-size: 11.5px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-all;
}

.cap-card {
  margin-top: 4px;
}

.foot {
  margin: 12px 0 0;
  padding-top: 10px;
  border-top: 1px solid var(--line-soft);
  font-size: 12px;
}

@media (max-width: 640px) {
  .title {
    font-size: 25px;
  }

  .probe-card {
    height: auto;
  }
}
</style>
