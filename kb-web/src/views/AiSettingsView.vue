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
 *  2. **模型清单来自「测试连接」。** 后端拿这份配置去真打一次上游 `GET /models`，
 *     把 id 列表带回来。这也是为什么顺序上应该"先测再存"：还没保存也能测
 *     （请求体里的值优先于库里的），不会把一个可能是错的 Key 落库。
 *  3. **"测试连接"打的是 /models，不代表你选的模型一定可用。** 上游没有 /models 端点
 *     会返回 40005，那说的是"地址不对"，不是"Key 无效" —— 别照着提示去换 Key。
 */

/** 供应商预设。**只影响"把哪段地址填进 baseUrl"**，后端不按它分支（只校验 slug 形状）。 */
const PROVIDERS = [
  { value: 'deepseek', label: 'DeepSeek', baseUrl: 'https://api.deepseek.com/v1' },
  { value: 'openai', label: 'OpenAI', baseUrl: 'https://api.openai.com/v1' },
  { value: 'dashscope', label: '通义千问（DashScope 兼容模式）', baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
  { value: 'moonshot', label: 'Moonshot（Kimi）', baseUrl: 'https://api.moonshot.cn/v1' },
  { value: 'zhipu', label: '智谱 GLM', baseUrl: 'https://open.bigmodel.cn/api/paas/v4' },
  { value: 'siliconflow', label: 'SiliconFlow', baseUrl: 'https://api.siliconflow.cn/v1' },
  { value: 'custom', label: '自定义 / 自建网关', baseUrl: '' },
]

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
  // custom 不动地址：用户选"自定义"通常就是想保留自己刚填的那个
  if (preset?.baseUrl) {
    form.baseUrl = preset.baseUrl
  }
  formRef.value?.clearValidate('baseUrl')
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
    models.value = data?.models || []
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

    <el-alert
      type="info"
      show-icon
      :closable="false"
      class="intro"
      title="这里填的是你自己的 API Key"
      description="只影响你自己的问答，别的用户各填各的。Key 在后端加密入库，接口只回打码值 —— 明文连管理员都读不到，所以这块设置页刷新后输入框一定是空的。"
    />

    <el-card shadow="never" class="block">
      <template #header><strong>接口地址与模型</strong></template>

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
          <span class="muted inline">选中后会自动填一段地址模板，可以改</span>
        </el-form-item>

        <el-form-item label="API 根地址" prop="baseUrl">
          <el-input
            v-model="form.baseUrl"
            data-test="ai-base-url"
            placeholder="https://api.deepseek.com/v1"
            clearable
          />
          <div class="muted inline">
            要填到版本段为止（多数是 <code>/v1</code>）。后端探测时会在后面拼 <code>/models</code>，
            尾部多余的斜杠会被自动去掉。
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
            placeholder="点右边的「测试连接」拉取，或直接手填"
          >
            <el-option v-for="m in models" :key="m" :label="m" :value="m" />
          </el-select>
          <span class="muted inline">留空 = 用供应商的默认模型</span>
        </el-form-item>
      </el-form>
    </el-card>

    <el-card shadow="never" class="block">
      <template #header><strong>API Key</strong></template>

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
            <div v-if="testResult.code">业务码 {{ testResult.code }}</div>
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
    </el-card>

    <div class="toolbar footer">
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
.title {
  margin: 0;
  font-size: 18px;
}

.intro {
  margin-bottom: 16px;
}

.block {
  margin-bottom: 16px;
}

.inline {
  margin-left: 10px;
}

/* 说明文字平时占一行，窄屏时回到输入框下面 */
@media (max-width: 900px) {
  .inline {
    display: block;
    margin: 4px 0 0;
  }
}

code {
  background: #f5f7fa;
  padding: 1px 5px;
  border-radius: 3px;
  font-family: Consolas, Monaco, monospace;
  font-size: 12px;
}

.key-form :deep(.el-form-item) {
  margin-bottom: 8px;
}

.actions {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.result {
  margin-top: 14px;
}

.footer {
  margin-bottom: 0;
}
</style>
