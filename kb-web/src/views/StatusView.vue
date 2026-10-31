<script setup>
import { computed, onMounted, ref } from 'vue'
import { newTraceId } from '@/utils/trace'
import { getToken } from '@/api/http'
import { useUserStore } from '@/stores/user'

/**
 * 系统自检页（原「概览」，2026-10-24 起改组）。
 *
 * 2026-10-24 之前这页挂在 `/`（菜单叫「概览」），内容一半是连通性探针、
 * 一半是骨架期写的能力清单 —— 对普通员工毫无意义，且那张清单后来**再也没更新过**
 * （它还写着"AI 问答未实现"，实际早已实现），从自检工具变成了误导。
 * 所以拆成两页：
 *   - `/` 现在是**业务首页**（HomeView：我的知识库/会话/快捷入口）；
 *   - 本页是**管理员专属**的系统自检（探针 + 更新过的能力清单），
 *     菜单只对 KB_ADMIN 显示；非管理员直达也只看到无权限说明，**零请求**。
 *
 * 探针仍故意**不用** axios 封装，直接 fetch 拿整包响应 —— 因为这一页要看的就是
 * 「响应头 / 响应体里的 traceId 是否一致」这种东西，封装之后反而看不到。
 * 第三个探针（当前登录人）手动带 Authorization：这一页不用 axios，
 * 没有拦截器帮忙加，得自己从 sessionStorage 里取。
 */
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
  // 非管理员不发请求：页面只显示无权限说明（与用户/部门管理两页同一口径）
  if (!isAdmin.value) return
  loading.value = true
  probes.value = await Promise.all([
    probe('后端自检', '/api/health', '免鉴权的存活探针'),
    probe('健康检查', '/actuator/health', 'Spring Boot Actuator，db 挂了这里会变 DOWN'),
    probe('当前登录人', '/api/auth/me', '带上 token 调一次；200 说明登录态真的打通了', true),
  ])
  checkedAt.value = new Date().toLocaleTimeString('zh-CN')
  loading.value = false
}

onMounted(check)

const pretty = (v) => JSON.stringify(v, null, 2)

/**
 * 能力清单（2026-10-24 更新过一次：把"还没做"的老黄历换成真实现状）。
 * 「未实现」如实标 —— 这张表的意义就是"让排查方向不跑偏"，谎报等于自欺。
 */
const capabilityRows = computed(() => [
  { item: 'traceId 全链路（响应头 + 响应体 + 日志 MDC）', state: '已实现', detail: 'TraceIdFilter' },
  { item: '业务表与数据库迁移', state: '已实现', detail: 'Flyway V1~V7：9 张业务表 + 部门/用户种子；V5 建 user_ai_config（唯一没有 deleted 列的表），V7 删掉 kb_doc_segment' },
  { item: '鉴权（JWT / Spring Security）', state: '已实现', detail: '登录/退出/当前用户/自助改密；退出、改角色、改部门、禁用都会作废旧 token' },
  { item: '用户与部门管理', state: '已实现', detail: '写接口需 KB_ADMIN；前端两页均已按管理员收口（非管理员零请求）' },
  { item: '知识库与授权', state: '已实现', detail: '列表/详情/新建/编辑/删除（force 级联）+ 批量授权（部门含子部门）；前端接通' },
  { item: '文档上传与解析链路', state: '已实现', detail: '直传 + 分片三件套 + 状态轮询 + 下载；落盘→投递 kb-ai→真解析真切片→回调 READY；真机 doc_upload.py 52 条' },
  { item: '重复上传提醒', state: '已实现', detail: '30006 仅按整文件 MD5 判同库重复（提醒级），前端弹「仍要上传？」确认后 allowDuplicate 强传' },
  { item: '会话与问答（SSE）', state: '已实现', detail: '会话四件套 + POST /api/ai/chat（SSE 透传 kb-ai）；标题=首问前 20 字；前端已接' },
  { item: '检索调试 / 引用溯源', state: '已实现', detail: 'POST /api/ai/retrieve；答案按 [n] 引用 + 引用卡片；检索日志 ai_retrieval_log 由 #37 回调写入' },
  { item: '统计看板 GET /api/kb/stats', state: '已实现', detail: '七个字段 + trend；前端 /stats 页已接（hitRate/rejectRate 是 0~1 小数）' },
  { item: '每用户 AI 配置', state: '已实现', detail: '读/保存/清空 Key/测试连接；Key 加密入库、只回打码值；前端「我的 AI 设置」' },
  { item: '文档在线预览', state: '已实现', detail: 'GET /api/doc/{id}/preview（需库 READ）；txt/md/docx 返回正文、PDF 交给浏览器；前端点标题即看，Markdown 真渲染' },
  { item: '秒传 fastUpload', state: '未实现', detail: '恒 false。要"复制已有向量给新 doc"，kb-ai 侧动作还不存在；跨库复用 MD5 是权限事故。预留不做' },
  { item: '重排 rerank', state: '已实现', detail: 'enableRerank=true 时粗排池 ≥50 → 余弦精排（2026-10-24 落地，kb-ai 单测 + 变异覆盖）' },
  { item: 'CI（GitHub Actions）', state: '已实现', detail: 'push 即跑：kb-java H2 全量 + kb-ai pytest + kb-web 构建（2026-10-24 起，已全绿）' },
])
</script>

<template>
  <div>
    <!-- 非管理员：和用户/部门管理同款的说明面板，不发任何请求 -->
    <div v-if="!isAdmin" class="no-perm">
      <p class="no-perm-title">你没有查看系统自检的权限</p>
      <p>
        系统自检（连通性探针与进度清单）属于<b>知识库管理员（KB_ADMIN）</b>的开发调试工具，
        普通员工不需要也不应该看到它。
      </p>
      <p>
        当前账号的角色：<el-tag v-for="r in currentUser.roles" :key="r" size="small" effect="plain" style="margin-right: 6px">{{ r }}</el-tag>
      </p>
      <p class="muted">
        你日常只需要「概览」「知识库」「文档」「智能问答」这些功能。需要平台侧支持，找知识库管理员。
      </p>
    </div>

    <template v-else>
      <div class="toolbar">
        <h2 class="title">系统自检</h2>
        <div class="spacer" />
        <span v-if="checkedAt" class="muted">检测于 {{ checkedAt }}</span>
        <el-button :loading="loading" @click="check">
          <el-icon><Refresh /></el-icon>
          <span>重新检测</span>
        </el-button>
      </div>

      <p class="page-lede">
        四个只读探针检查链路连通与 traceId 回传。失败项会保留原始响应，方便定位。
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
                <div>
                  <strong>{{ p.name }}</strong>
                  <span class="muted mono">{{ p.path }}</span>
                </div>
                <el-tag :type="p.ok ? 'success' : 'danger'" size="small" effect="plain">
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
        <template #header><strong>平台进度清单</strong></template>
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
          这张表是当前平台后端的真实进度（2026-10-24 更新）。改动功能后记得同步，
          前面已经因为"功能做完了、清单还写着未实现"误导过一次排查方向。
        </p>
      </el-card>
    </template>
  </div>
</template>

<style scoped>
.toolbar {
  margin-bottom: 12px;
}

.title {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 28px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -0.01em;
}

.page-lede {
  max-width: 70ch;
  margin: 0 0 18px;
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.8;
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

.probe-header strong {
  color: var(--ink);
  font-size: 13px;
  font-weight: 600;
}

.probe-header .mono {
  margin-left: 8px;
  color: var(--ink-3);
  font-size: 11px;
}

.kv {
  display: grid;
  grid-template-columns: 88px 1fr;
  gap: 6px 12px;
  margin: 0 0 10px;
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

.mono {
  font-family: var(--font-mono);
}

.note {
  margin: 0 0 8px;
  font-size: 12px;
}

.json {
  max-height: 200px;
  overflow: auto;
  margin: 0;
  padding: 10px 12px;
  border: 1px solid var(--line-soft);
  border-radius: var(--radius);
  background: var(--paper-soft);
  color: var(--ink-2);
  font-family: var(--font-mono);
  font-size: 11px;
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

.no-perm {
  max-width: 760px;
  padding: 22px 24px;
  border: 1px solid var(--line);
  border-radius: var(--radius-surface);
  background: var(--surface);
  line-height: 1.9;
}

.no-perm-title {
  margin: 0 0 8px;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 20px;
  font-weight: 600;
}

.no-perm p {
  margin: 6px 0;
  color: var(--ink-2);
  font-size: 12px;
}

@media (max-width: 640px) {
  .title {
    font-size: 26px;
  }

  .probe-card {
    height: auto;
  }
}
</style>
