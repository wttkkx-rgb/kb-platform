<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { aiConfigApi } from '@/api'

/**
 * 「我的 AI 设置」—— 在界面上填自己的 API Key、选模型。
 *
 * 后端：`/api/user/ai-config`（四个接口，见 `api/index.js` 里的 aiConfigApi）。
 * 归属永远是**当前登录人自己**，接口连 userId 入参都没有，所以这一页不需要、
 * 也不该有"给谁配"的概念。
 *
 * 三条会立刻踩的约定，写在这里免得下次重看后端：
 *  1. **Key 输入框永远是空的。** 后端只回打码值（`sk-****3f2a`），明文谁都拿不到。
 *     所以保存时"这个框是空的"= 不改（不是清空）；要清空得点旁边的按钮。
 *     千万不要把 apiKeyHint 回填进这个框 —— 那会把星号串当成新 Key 存起来。
 *  2. **模型清单有两层来源。** 选供应商时先带出内置的「该供应商对话模型」清单
 *     （2026-10-25 加，免去手打）；点「测试连接」则拿这份配置去真打一次上游
 *     `GET /models`，用**账号实际可用**的清单覆盖它（embedding / 语音等非对话模型会被过滤）。
 *     顺序上仍建议"先测再存"：还没保存也能测（请求体里的值优先于库里的），
 *     不会把一个可能是错的 Key 落库。
 *  3. **"测试连接"打的是 /models，不代表你选的模型一定可用。** 上游没有 /models 端点
 *     会返回 40005，那说的是"地址不对"，不是"Key 无效" —— 别照着提示去换 Key。
 */

/**
 * 供应商预设。**只影响"把哪段地址填进 baseUrl"和"默认给哪些模型"**，
 * 后端不按它分支（只校验 slug 形状）。
 *
 * `models` 是**该供应商当前在用的对话模型**（2026-10-25 整理，只收文本对话；
 * embedding / rerank / 语音 / 画图这类会在聊天里 400 的模型一律不放）。
 * 它只是"省得手打"的清单，不保证账号下都有权限 ——
 * 点「测试连接」会用你的 Key 真打一次 `/models`，用账号实际可用的清单覆盖它。
 */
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
  // 自定义 / 自建网关：地址与模型都不预设，用户自己填
  { value: 'custom', label: '自定义 / 自建网关', baseUrl: '', models: [] },
]

/** 明显不是对话模型的 id：上游 `/models` 会把这些也列出来，塞进聊天下拉只会误导人 */
const NON_CHAT_MODEL = /(embedding|embed|rerank|whisper|tts|speech|transcri|moderation|dall-e|image|audio|video|ocr)/i

const isChatModel = (id) => Boolean(id) && !NON_CHAT_MODEL.test(id)

const formRef = ref()
const loading = ref(false)
const saving = ref(false)
const testing = ref(false)
const clearing = ref(false)

const saved = ref({ provider: null, baseUrl: null, chatModel: null, hasApiKey: false, apiKeyHint: null, updatedAt: null })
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
  chatModel: [{ max: 128, message: '不能超过 128 个字符', trigger: 'blur' }],
  apiKey: [{ max: 512, message: '不能超过 512 个字符', trigger: 'blur' }],
}

const currentProvider = computed(() => PROVIDERS.find((p) => p.value === form.provider))
const baseUrlInUse = computed(() => form.baseUrl.trim() || saved.value.baseUrl || '')
/** 空地址时的占位提示：自定义给一个"长这样"的样例，别让人对着空白框猜格式 */
const baseUrlPlaceholder = computed(
  () => currentProvider.value?.baseUrl || 'https://你的网关地址/v1',
)
const modelPlaceholder = computed(() =>
  form.provider === 'custom'
    ? '手填模型名，例如 qwen2.5:7b'
    : '选供应商后自动带出对话模型，也可以手填',
)
/** 改过预设地址之后才给「恢复默认地址」，避免一个永远没用的按钮 */
const canRestoreBaseUrl = computed(
  () => Boolean(currentProvider.value?.baseUrl) && form.baseUrl !== currentProvider.value.baseUrl,
)

function restoreBaseUrl() {
  form.baseUrl = currentProvider.value?.baseUrl || ''
  formRef.value?.clearValidate('baseUrl')
}

/** 现在按提交会用的那份配置齐不齐 —— 不齐就不让点保存（省一次 400） */
const keyReady = computed(() => Boolean(form.apiKey.trim()) || saved.value.hasApiKey)
const canSave = computed(() => Boolean(form.baseUrl.trim()) && keyReady.value)

async function load() {
  loading.value = true
  try {
    const data = await aiConfigApi.get()
    saved.value = data || saved.value
    if (data?.provider) {
      form.provider = data.provider
    }
    if (data?.baseUrl) {
      form.baseUrl = data.baseUrl
    }
    form.chatModel = data?.chatModel || ''
    // 模型下拉先按供应商预设铺一遍；库里存的那个模型（可能是手填的、或已从预设里下线）
    // 再单独补进去，否则一刷新用户会看到自己的模型"不见了"。
    models.value = [...(PROVIDERS.find((p) => p.value === form.provider)?.models || [])]
    if (form.chatModel && !models.value.includes(form.chatModel)) {
      models.value = [form.chatModel, ...models.value]
    }
    // 明文拿不到，所以这个框每次载入都清空
    form.apiKey = ''
    formRef.value?.clearValidate()
    testResult.value = null
  } catch {
    // 失败时 http.js 已经弹过提示了，这里不再弹第二条
  } finally {
    loading.value = false
  }
}

onMounted(load)

function onProviderChange(value) {
  const preset = PROVIDERS.find((p) => p.value === value)

  // 地址：预设供应商带默认地址；自定义**主动清空**，让用户自己填根地址
  // （2026-10-25 用户要求：选到自定义时 API 根地址要为空）。
  form.baseUrl = preset?.baseUrl || ''

  // 模型：换成该供应商的对话模型清单；原来选的模型如果不在新清单里就清掉，
  // 避免留下一个"看似能保存、实际打过去 400"的脏值。
  models.value = [...(preset?.models || [])]
  if (form.chatModel && !models.value.includes(form.chatModel)) {
    form.chatModel = ''
  }
  formRef.value?.clearValidate(['baseUrl', 'chatModel'])
}

async function onTest() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  testing.value = true
  testResult.value = null
  try {
    const data = await aiConfigApi.test({
      baseUrl: form.baseUrl.trim() || undefined,
      apiKey: form.apiKey.trim() || undefined,
    })
    // 上游 /models 会连 embedding / 语音 / 画图一起返回；这里只留对话模型，
    // 再并上用户当前选的那个（万一它是手填的，别让它从下拉里消失）。
    const fetched = (data?.models || []).filter(isChatModel)
    if (fetched.length) {
      models.value = [...new Set([...fetched, ...(form.chatModel ? [form.chatModel] : [])])]
    } else if (!models.value.length) {
      models.value = PROVIDERS.find((p) => p.value === form.provider)?.models || []
    }
    testResult.value = data
    ElMessage.success(data?.message || '连接成功')
  } catch (e) {
    // 40004/40005/40002/40001/40006 都是"HTTP 200 + 业务码非 0"，
    // http.js 已经把它们统一 reject 并弹过红字了。这里只把细节留在页面上，
    // 不再弹第二条 —— 否则一次点击会出现两条一模一样的提示。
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
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  saving.value = true
  try {
    const payload = {
      provider: form.provider,
      baseUrl: form.baseUrl.trim(),
      chatModel: form.chatModel.trim() || null,
    }
    // 有值才带。空着 = 不改（后端把空值定义为"不改"，见 api/index.js 的说明）
    const key = form.apiKey.trim()
    if (key) {
      payload.apiKey = key
    }
    await aiConfigApi.save(payload)
    ElMessage.success('已保存')
    await load()
  } catch (e) {
    if (!e?.displayMessage) ElMessage.error(e?.message || '保存失败')
  } finally {
    saving.value = false
  }
}

async function onClearKey() {
  try {
    await ElMessageBox.confirm(
      '清空已保存的 API Key？地址与模型选择会保留，但这个 Key 需要重新填一次。',
      '清空 API Key',
      { type: 'warning', confirmButtonText: '清空', cancelButtonText: '取消' },
    )
  } catch {
    return
  }

  clearing.value = true
  try {
    await aiConfigApi.clearApiKey()
    ElMessage.success('已清空')
    await load()
  } catch (e) {
    if (!e?.displayMessage) ElMessage.error(e?.message || '清空失败')
  } finally {
    clearing.value = false
  }
}

/** 打码值原样显示成 <code>，它**不是**密文也不是可用的 Key */
const hintText = computed(() => saved.value.apiKeyHint || '')
</script>

<template>
  <div v-loading="loading">
    <div class="toolbar">
      <h2 class="title">我的 AI 设置</h2>
      <div class="spacer" />
      <el-tag v-if="saved.hasApiKey" type="success" size="small" effect="plain">已配置 Key</el-tag>
      <el-tag v-else type="info" size="small" effect="plain">未配置 Key</el-tag>
      <span v-if="saved.updatedAt" class="muted">更新于 {{ saved.updatedAt }}</span>
    </div>

    <p class="page-lede">
      这些配置只属于当前账号，用来发起问答与检索；其它用户各填各的。
    </p>

    <el-alert
      type="info"
      :closable="false"
      class="intro"
      title="API Key 加密保存"
      description="保存后只返回打码值，明文不会再次显示。刷新后输入框为空；留空保存表示不修改。"
    />

    <div class="settings-panel">
      <section class="settings-section">
        <header class="section-head">
          <h3>接口地址与模型</h3>
          <p>选供应商会带出地址模板和常用模型；也可以手动填写。</p>
        </header>

        <el-form ref="formRef" :model="form" :rules="rules" label-width="110px" @submit.prevent>
        <el-form-item label="供应商" prop="provider">
          <el-select
            v-model="form.provider"
            data-test="ai-provider"
            style="width: 320px"
            @change="onProviderChange"
          >
            <el-option v-for="p in PROVIDERS" :key="p.value" :label="p.label" :value="p.value" />
          </el-select>
          <span class="muted inline">
            选中后会自动填地址模板并带出该供应商的对话模型；选「自定义」时地址会清空，由你填根地址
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
            填到版本段即可（多数是 <code>/v1</code>）。测试连接时会访问 <code>/models</code>，
            尾部多余的斜杠会被自动去掉。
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
            style="width: 320px"
            filterable
            allow-create
            default-first-option
            clearable
            :placeholder="modelPlaceholder"
          >
            <el-option v-for="m in models" :key="m" :label="m" :value="m" />
          </el-select>
          <span class="muted inline">
            留空 = 用供应商的默认模型；点「测试连接」会换成你账号下实际可用的清单
          </span>
        </el-form-item>
      </el-form>
      </section>

      <section class="settings-section">
        <header class="section-head">
          <h3>API Key</h3>
          <p>测试连接会真实请求一次上游，不会把当前表单里的 Key 落库。</p>
        </header>

        <el-form :model="form" :rules="rules" label-width="110px" class="key-form" @submit.prevent>
        <el-form-item label="新的 Key" prop="apiKey">
          <el-input
            v-model="form.apiKey"
            data-test="ai-api-key"
            type="password"
            show-password
            autocomplete="off"
            placeholder="粘贴你自己的 Key；留空表示不修改"
          />
          <div class="muted inline">
            已保存的是
            <code data-test="ai-api-key-hint">{{ hintText || '（还没有）' }}</code>
            。留空保存 = 不改这一项。
          </div>
        </el-form-item>
      </el-form>

      <div class="actions">
        <el-button data-test="ai-test" :loading="testing" @click="onTest">测试连接</el-button>
        <el-button
          v-if="saved.hasApiKey"
          data-test="ai-clear-key"
          :loading="clearing"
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
            <div v-if="testResult.code">错误编号 {{ testResult.code }}</div>
            <div v-if="testResult.code === 40005">
              这条说的是地址而不是 Key：上游没有 <code>/models</code> 端点。
              先核对地址的版本段，别急着换 Key。
            </div>
          </div>
          <div v-else class="muted">
            <div>
              探测地址 <code>{{ testResult.baseUrl }}</code>
              ，耗时 {{ testResult.latencyMs }} ms
            </div>
            <div v-if="models.length">取到 {{ models.length }} 个模型，已填进上面的下拉框</div>
            <div v-else>上游没返回模型清单，可以手动填模型名</div>
          </div>
        </template>
      </el-alert>
      </section>
    </div>

    <div class="save-bar">
      <el-button data-test="ai-save" type="primary" :loading="saving" :disabled="!canSave" @click="onSave">
        保存
      </el-button>
      <span v-if="!keyReady" class="muted">还没有 Key，先在上面贴一个再保存（也可以先「测试连接」确认能用）</span>
      <span v-else-if="baseUrlInUse" class="muted">
        当前提交的地址：<code>{{ baseUrlInUse }}</code>
      </span>
    </div>
  </div>
</template>

<style scoped>
.toolbar {
  margin-bottom: 12px;
}

.title {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 30px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -0.01em;
}

.page-lede {
  max-width: 66ch;
  margin: 0 0 18px;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.8;
}

.intro {
  margin-bottom: 18px;
}

.settings-panel {
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--surface);
}

.settings-section {
  padding: 22px 24px 20px;
}

.settings-section + .settings-section {
  border-top: 1px solid var(--line);
}

.section-head {
  margin-bottom: 18px;
}

.section-head h3 {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 19px;
  font-weight: 600;
  letter-spacing: 0.01em;
}

.section-head p {
  max-width: 64ch;
  margin: 4px 0 0;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.75;
}

.settings-panel :deep(.el-form-item) {
  margin-bottom: 20px;
}

.settings-panel :deep(.el-form-item:last-child) {
  margin-bottom: 0;
}

.settings-panel :deep(.el-input) {
  max-width: 460px;
}

.settings-panel :deep(.el-select) {
  max-width: 100%;
}

.inline {
  display: block;
  max-width: 66ch;
  margin: 4px 0 0;
  color: var(--ink-3);
  font-size: 11px;
  line-height: 1.75;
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
  margin-top: 8px;
}

.result {
  max-width: 760px;
  margin-top: 16px;
}

.result :deep(.el-alert__description),
.result .muted {
  font-size: 11px;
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
  margin-top: 18px;
  padding-top: 16px;
  border-top: 1px solid var(--line);
}

.save-bar .muted {
  font-size: 11px;
}

.save-bar code {
  background: var(--paper-soft);
  font-size: 11px;
}

code {
  padding: 1px 5px;
  border-radius: var(--radius);
  font-family: var(--font-mono);
  font-size: 11px;
}

@media (max-width: 760px) {
  .title {
    font-size: 26px;
  }

  .settings-section {
    padding: 18px 16px;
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