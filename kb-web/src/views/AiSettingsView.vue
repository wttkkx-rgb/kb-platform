<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { aiConfigApi } from '@/api'
import { useUserStore } from '@/stores/user'
import { formatTime } from '@/utils/format'
import NoPermissionState from '@/components/NoPermissionState.vue'

const PROVIDERS = [
  {
    value: 'deepseek',
    label: 'DeepSeek',
    baseUrl: 'https://api.deepseek.com/v1',
    models: ['deepseek-chat', 'deepseek-reasoner'],
  },
  {
    value: 'openai',
    label: 'OpenAI',
    baseUrl: 'https://api.openai.com/v1',
    models: ['gpt-5', 'gpt-5-mini', 'gpt-4.1', 'gpt-4.1-mini', 'gpt-4o', 'gpt-4o-mini', 'o3'],
  },
  {
    value: 'dashscope',
    label: '通义千问（DashScope 兼容模式）',
    baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1',
    models: ['qwen-max', 'qwen-plus', 'qwen-turbo', 'qwen-long', 'qwen3-max'],
  },
  {
    value: 'moonshot',
    label: 'Moonshot（Kimi）',
    baseUrl: 'https://api.moonshot.cn/v1',
    models: ['kimi-latest', 'kimi-k2-0905-preview', 'moonshot-v1-128k', 'moonshot-v1-32k', 'moonshot-v1-8k'],
  },
  {
    value: 'zhipu',
    label: '智谱 GLM',
    baseUrl: 'https://open.bigmodel.cn/api/paas/v4',
    models: ['glm-4.6', 'glm-4.5', 'glm-4.5-air', 'glm-4-plus', 'glm-4-flash'],
  },
  {
    value: 'siliconflow',
    label: 'SiliconFlow',
    baseUrl: 'https://api.siliconflow.cn/v1',
    models: [
      'deepseek-ai/DeepSeek-V3.2-Exp',
      'deepseek-ai/DeepSeek-V3',
      'Qwen/Qwen3-235B-A22B-Instruct-2507',
      'Qwen/Qwen3-32B',
      'moonshotai/Kimi-K2-Instruct-0905',
      'zai-org/GLM-4.5',
    ],
  },
  { value: 'custom', label: '自定义 / 自建网关', baseUrl: '', models: [] },
]

const NON_CHAT_MODEL = /(embedding|embed|rerank|whisper|tts|speech|transcri|moderation|dall-e|image|audio|video|ocr)/i
const isChatModel = (id) => Boolean(id) && !NON_CHAT_MODEL.test(id)

const currentUser = useUserStore()
const isAdmin = computed(() => currentUser.isAdmin)
const formRef = ref()
const keyFormRef = ref()
const loading = ref(false)
const loaded = ref(false)
const loadError = ref(false)
const saving = ref(false)
const testing = ref(false)
const clearing = ref(false)

const saved = ref({ provider: null, baseUrl: null, chatModel: null, hasApiKey: false, apiKeyHint: null, updatedAt: null, configured: false, source: 'deployment' })
const models = ref([])
const testResult = ref(null)

const form = reactive({ provider: 'deepseek', baseUrl: '', chatModel: '', apiKey: '' })

const rules = {
  provider: [
    { required: true, message: '请选择供应商', trigger: 'change' },
    {
      pattern: /^[a-z0-9_-]{1,32}$/,
      message: '只能是小写字母、数字、下划线或短横线',
      trigger: 'change',
    },
  ],
  baseUrl: [
    { required: true, message: '请填写 API 根地址', trigger: 'blur' },
    {
      pattern: /^https?:\/\/.+$/,
      message: '必须以 http:// 或 https:// 开头',
      trigger: 'blur',
    },
    { max: 255, message: '不能超过 255 个字符', trigger: 'blur' },
  ],
  chatModel: [
    { required: true, whitespace: true, message: '请选择或填写聊天模型', trigger: 'change' },
    { max: 128, message: '不能超过 128 个字符', trigger: 'blur' },
  ],
  apiKey: [{ max: 512, message: '不能超过 512 个字符', trigger: 'blur' }],
}

const currentProvider = computed(() => PROVIDERS.find((p) => p.value === form.provider))
const baseUrlInUse = computed(() => form.baseUrl.trim())
const baseUrlPlaceholder = computed(
  () => currentProvider.value?.baseUrl || 'https://你的网关地址/v1',
)
const modelPlaceholder = computed(() =>
  form.provider === 'custom'
    ? '手填模型名，例如 qwen2.5:7b'
    : '选供应商后自动带出对话模型，也可以手填',
)
const canRestoreBaseUrl = computed(
  () => Boolean(currentProvider.value?.baseUrl) && form.baseUrl !== currentProvider.value.baseUrl,
)

function restoreBaseUrl() {
  if (!isAdmin.value) return
  form.baseUrl = currentProvider.value?.baseUrl || ''
  formRef.value?.clearValidate('baseUrl')
}

const busy = computed(() => loading.value || saving.value || testing.value || clearing.value)
const canSave = computed(() => isAdmin.value && loaded.value && !busy.value
  && Boolean(form.provider.trim() && form.baseUrl.trim() && form.chatModel.trim()))
const addressChanged = computed(() => Boolean(saved.value.baseUrl)
  && form.baseUrl.trim().replace(/\/+$/, '') !== saved.value.baseUrl.trim().replace(/\/+$/, ''))
const keyHelp = computed(() => {
  if (form.apiKey.trim()) return '保存后将替换平台 Key，供所有用户问答使用。'
  if (addressChanged.value && saved.value.hasApiKey) return '变更地址并留空保存会清除旧 Key，测试连接也不会携带旧 Key。'
  if (saved.value.hasApiKey) return '地址不变时，留空保存会保留已保存的平台 Key。'
  return 'API Key 可选；本地免密模型可直接测试和保存。'
})

async function load() {
  if (!isAdmin.value) return
  loading.value = true
  loadError.value = false
  try {
    const data = await aiConfigApi.get()
    if (!isAdmin.value) return
    saved.value = data || saved.value
    loaded.value = true
    if (data?.provider) {
      form.provider = data.provider
    }
    if (data?.baseUrl) {
      form.baseUrl = data.baseUrl
    }
    form.chatModel = data?.chatModel || ''
    models.value = [...(PROVIDERS.find((p) => p.value === form.provider)?.models || [])]
    if (form.chatModel && !models.value.includes(form.chatModel)) {
      models.value = [form.chatModel, ...models.value]
    }
    form.apiKey = ''
    formRef.value?.clearValidate()
    keyFormRef.value?.clearValidate()
    testResult.value = null
  } catch {
    loaded.value = false
    loadError.value = true
  } finally {
    loading.value = false
  }
}

onMounted(load)

function onProviderChange(value) {
  if (!isAdmin.value) return
  const preset = PROVIDERS.find((p) => p.value === value)
  form.baseUrl = preset?.baseUrl || ''
  models.value = [...(preset?.models || [])]
  if (form.chatModel && !models.value.includes(form.chatModel)) {
    form.chatModel = ''
  }
  formRef.value?.clearValidate(['baseUrl', 'chatModel'])
}

async function onTest() {
  if (!isAdmin.value || !loaded.value || busy.value) return
  const valid = await formRef.value?.validateField('baseUrl').catch(() => false)
  const keyValid = await keyFormRef.value?.validate().catch(() => false)
  if (!valid || !keyValid || !isAdmin.value || busy.value) return

  testing.value = true
  testResult.value = null
  try {
    const data = await aiConfigApi.test({
      baseUrl: form.baseUrl.trim() || undefined,
      apiKey: form.apiKey.trim() || undefined,
    })
    const fetched = (data?.models || []).filter(isChatModel)
    if (fetched.length) {
      models.value = [...new Set([...fetched, ...(form.chatModel ? [form.chatModel] : [])])]
    } else if (!models.value.length) {
      models.value = PROVIDERS.find((p) => p.value === form.provider)?.models || []
    }
    testResult.value = data
    ElMessage.success(data?.message || '连接成功')
  } catch (e) {
    testResult.value = {
      failed: true,
      message: e?.displayMessage || e?.message || '测试失败',
      code: e?.code,
      traceId: e?.traceId,
    }
  } finally {
    testing.value = false
  }
}

async function onSave() {
  if (!isAdmin.value || !loaded.value || busy.value) return
  const valid = await formRef.value?.validate().catch(() => false)
  const keyValid = await keyFormRef.value?.validate().catch(() => false)
  if (!valid || !keyValid || !isAdmin.value || busy.value) return

  saving.value = true
  try {
    const payload = {
      provider: form.provider.trim(),
      baseUrl: form.baseUrl.trim(),
      chatModel: form.chatModel.trim(),
    }
    const key = form.apiKey.trim()
    if (key) {
      payload.apiKey = key
    }
    await aiConfigApi.save(payload)
    ElMessage.success('平台模型配置已保存')
    await load()
  } catch (e) {
    if (!e?.displayMessage) ElMessage.error(e?.message || '保存失败')
  } finally {
    saving.value = false
  }
}

async function onClearKey() {
  if (!isAdmin.value || !loaded.value || busy.value) return
  clearing.value = true
  try {
    try {
      await ElMessageBox.confirm(
        '清空平台 API Key 会影响所有用户的共享问答。地址与模型选择会保留，需要密钥的模型须重新填写 Key 后才能使用。',
        '清空平台 API Key',
        { type: 'warning', confirmButtonText: '清空', cancelButtonText: '取消' },
      )
    } catch {
      return
    }
    if (!isAdmin.value) return
    await aiConfigApi.clearApiKey()
    ElMessage.success('已清空')
    await load()
  } catch (e) {
    if (!e?.displayMessage) ElMessage.error(e?.message || '清空失败')
  } finally {
    clearing.value = false
  }
}

const hintText = computed(() => saved.value.apiKeyHint || '')
</script>

<template>
  <div v-loading="loading">
    <NoPermissionState
      v-if="!isAdmin"
      page-title="平台模型设置"
      title="你没有查看平台模型设置的权限"
      reason="平台聊天模型由管理员统一维护，普通员工可直接使用智能问答"
      hint="如需调整模型或排查问答模型配置问题，请联系知识库管理员。"
    />

    <template v-else>
      <div class="toolbar">
        <h1 class="title">平台模型设置</h1>
        <div class="spacer" />
        <template v-if="loaded">
          <span class="key-status-note">
            {{ saved.hasApiKey ? '平台 Key 已保存' : '未保存平台 Key' }}<template v-if="saved.updatedAt"> · 更新于 {{ formatTime(saved.updatedAt) }}</template>
          </span>
        </template>
      </div>

      <p class="page-lede">
        所有管理员维护同一份平台聊天模型，保存后供所有用户问答使用；向量模型仍由部署环境配置。
      </p>

      <el-alert v-if="loadError" type="error" :closable="false" class="intro" title="平台配置加载失败，请重试">
        <el-button link type="primary" :disabled="busy" @click="load">重新加载</el-button>
      </el-alert>
      <el-alert v-else-if="loaded" :type="saved.configured && saved.source === 'platform' ? 'success' : 'info'"
        :closable="false" class="intro" data-test="ai-config-source"
        :title="saved.source === 'deployment' ? '尚未保存平台配置，问答沿用部署环境的系统模型' : saved.configured ? '平台配置已生效，所有用户共享此聊天模型' : '平台配置尚不完整，请补全供应商、地址和聊天模型'" />

      <div class="settings-panel">
        <section class="settings-section">
          <header class="section-head">
            <h2>接口地址与模型</h2>
            <p>配置兼容 OpenAI 接口标准的对话模型服务</p>
          </header>

          <el-form ref="formRef" :model="form" :rules="rules" :disabled="busy || !loaded" label-width="110px" @submit.prevent>
            <el-form-item label="供应商" prop="provider">
              <el-select
                v-model="form.provider"
                data-test="ai-provider"
                @change="onProviderChange"
              >
                <el-option v-for="p in PROVIDERS" :key="p.value" :label="p.label" :value="p.value" />
              </el-select>
              <span class="muted inline">
                切换后将填充对应默认地址与常用模型
              </span>
            </el-form-item>

            <el-form-item label="API 根地址" prop="baseUrl">
              <el-input
                v-model="form.baseUrl"
                data-test="ai-base-url"
                :placeholder="baseUrlPlaceholder"
                clearable
              />
              <div class="muted inline">
                填写至路径版本段（通常以 <code>/v1</code> 结尾）
                <el-button
                  v-if="canRestoreBaseUrl"
                  link
                  type="primary"
                  size="small"
                  data-test="ai-base-url-restore"
                  @click="restoreBaseUrl"
                >
                  恢复默认地址
                </el-button>
              </div>
            </el-form-item>

            <el-form-item label="模型" prop="chatModel">
              <el-select
                v-model="form.chatModel"
                data-test="ai-model"
                filterable
                allow-create
                default-first-option
                clearable
                :placeholder="modelPlaceholder"
              >
                <el-option v-for="m in models" :key="m" :label="m" :value="m" />
              </el-select>
              <span class="muted inline">
                可直接输入模型名，或先测试连接再从返回清单中选择
              </span>
            </el-form-item>
          </el-form>
        </section>

        <section class="settings-section">
          <header class="section-head">
            <h2>API Key</h2>
            <p>密钥加密存储且仅展示脱敏前缀；测试连接不会保存表单。</p>
          </header>

          <el-form ref="keyFormRef" :model="form" :rules="rules" :disabled="busy || !loaded" label-width="110px" class="key-form" @submit.prevent>
            <el-form-item label="新的 Key" prop="apiKey">
              <el-input
                v-model="form.apiKey"
                data-test="ai-api-key"
                type="password"
                show-password
                autocomplete="off"
                placeholder="填写平台 Key；免密模型可留空"
              />
              <div class="muted inline">
                已保存：<code data-test="ai-api-key-hint">{{ hintText || '未配置' }}</code>
                · {{ keyHelp }}
              </div>
            </el-form-item>
          </el-form>

          <div class="actions">
            <el-button data-test="ai-test" :loading="testing" :disabled="busy || !loaded" @click="onTest">
              <el-icon><Promotion /></el-icon>
              <span>测试连接</span>
            </el-button>
            <el-button
              v-if="saved.hasApiKey"
              data-test="ai-clear-key"
              :loading="clearing"
              :disabled="busy || !loaded"
              type="danger"
              plain
              @click="onClearKey"
            >
              清空已保存的 Key
            </el-button>
          </div>

          <el-alert
            v-if="testResult"
            data-test="ai-test-result"
            class="result"
            :closable="false"
            show-icon
            :type="testResult.failed ? 'error' : 'success'"
            :title="testResult.message"
          >
            <template #default>
              <div v-if="testResult.failed" class="muted">
                <div v-if="testResult.code === 40005">
                  上游未提供 <code>/models</code> 端点，请检查 API 根地址路径版本段。
                </div>
                <div v-else>请核对接口地址或密钥是否有效。</div>
              </div>
              <div v-else class="muted">
                <div>
                  探测地址 <code>{{ testResult.baseUrl }}</code>
                  ，耗时 {{ testResult.latencyMs }} ms
                </div>
                <div v-if="models.length">已更新 {{ models.length }} 个可选模型</div>
                <div v-else>上游未返回模型清单，可手动输入模型名称</div>
              </div>
            </template>
          </el-alert>
        </section>

        <div class="save-bar">
          <el-button data-test="ai-save" type="primary" :loading="saving" :disabled="!canSave" @click="onSave">
            保存
          </el-button>
          <span v-if="!form.chatModel.trim()" class="muted">请选择或填写聊天模型后保存</span>
          <span v-else-if="baseUrlInUse" class="muted">
            生效地址：<code>{{ baseUrlInUse }}</code>
          </span>
        </div>
      </div>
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

.key-status-note {
  color: var(--ink-3);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}

.page-lede {
  max-width: 65ch;
  margin: 0 0 14px;
  color: var(--ink-3);
  font-size: 13.5px;
  line-height: 1.75;
}

.intro {
  margin-bottom: 16px;
}

.settings-panel {
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: var(--radius-surface);
  background: var(--surface);
  box-shadow: var(--shadow-card);
}

.settings-section {
  padding: 20px 24px 18px;
}

.settings-section + .settings-section {
  border-top: 1px solid var(--line-soft);
}

.section-head {
  margin-bottom: 14px;
}

.section-head h2 {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 16px;
  font-weight: 600;
}

.section-head p {
  max-width: 65ch;
  margin: 4px 0 0;
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.65;
}

.settings-panel :deep(.el-form-item) {
  margin-bottom: 14px;
}

.settings-panel :deep(.el-form-item:last-child) {
  margin-bottom: 0;
}

.settings-panel :deep(.el-form-item__content) {
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
}

.settings-panel :deep(.el-input),
.settings-panel :deep(.el-select) {
  width: 100%;
  max-width: 460px;
}

.inline {
  display: block;
  max-width: 66ch;
  margin: 0;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.65;
}

.inline code,
.result code {
  background: var(--paper-soft);
  font-size: 11px;
}

.actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-top: 12px;
  padding-left: 110px;
}

.result {
  max-width: 760px;
  margin-top: 16px;
  margin-left: 110px;
}

.result :deep(.el-alert__description),
.result .muted {
  font-size: 11.5px;
  line-height: 1.8;
}

.key-form :deep(.el-form-item) {
  margin-bottom: 0;
}

.save-bar {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  padding: 14px 24px 14px 134px;
  border-top: 1px solid var(--line-soft);
  background: var(--paper-soft);
}

.save-bar .muted {
  font-size: 12px;
}

.save-bar code {
  background: var(--surface);
  font-size: 12px;
}

@media (max-width: 760px) {
  .title {
    font-size: 25px;
  }

  .settings-section {
    padding: 18px 16px;
  }

  .actions,
  .result {
    margin-left: 0;
    padding-left: 0;
  }

  .save-bar {
    padding: 14px 16px;
  }

  .settings-panel :deep(.el-form-item) {
    display: block;
  }

  .settings-panel :deep(.el-form-item__label) {
    display: flex;
    justify-content: flex-start;
    width: auto !important;
    margin-bottom: 6px;
  }

  .settings-panel :deep(.el-form-item__content) {
    display: block;
    margin-left: 0 !important;
  }

  .settings-panel :deep(.el-select),
  .settings-panel :deep(.el-input) {
    width: 100% !important;
    max-width: none;
  }

  .save-bar .el-button {
    width: 100%;
  }
}
</style>
