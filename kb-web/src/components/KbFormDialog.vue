<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { kbApi } from '@/api'

/**
 * 知识库新建 / 编辑弹窗（文档 §3.3.1、§3.3.4）。
 *
 * 两个模式共用一个组件，但有几处**必须分开**：
 *   - 新建时 `chunkSize` 等切片参数留空 = "用服务端配置"；编辑时留空 = "不修改"。
 *     后端 `KbUpdateReq` 的约定是 **null/空白 = 字段全部可选、只更新传入的**，
 *     所以编辑模式提交时必须**把没填的字段整个删掉**，不能发 `null` 之外的空值，
 *     更不能不填也发一个 `0` 上去（`chunkOverlap = 0` 是有意义的合法值）。
 *   - `code` 编辑时不给"清空自动生成"的能力（后端 KbUpdateReq 里说明了原因：
 *     code 是给 Python 侧按标识选库用的，中途改掉会让外部调用方失效）。
 *
 * 切片参数有一条**跨字段**校验（重叠长度必须小于切片长度）后端在 Service 里做，
 * 前端也补一遍：这条规则后端注释里写得很清楚 —— 重叠 ≥ 切片是取不出有效切片的，
 * 会在 Python 侧表现为死循环或空结果，而报错点离真正的原因很远。
 * 前端早知道一次，用户就少一次莫名其妙的失败。
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  /** 'create' | 'edit' */
  mode: { type: String, default: 'create' },
  /** 编辑模式的库 ID */
  kbId: { type: String, default: '' },
})
const emit = defineEmits(['update:modelValue', 'saved'])

const isEdit = computed(() => props.mode === 'edit')
const title = computed(() => (isEdit.value ? '编辑知识库' : '新建知识库'))

const formRef = ref()
const loading = ref(false)
const submitting = ref(false)

const form = reactive({
  name: '',
  code: '',
  description: '',
  visibility: 'PRIVATE',
  chunkSize: null,
  chunkOverlap: null,
  embeddingModel: '',
})

const rules = {
  name: [
    { required: true, message: '请输入知识库名称', trigger: 'blur' },
    { min: 2, max: 64, message: '名称长度需在 2~64 个字符', trigger: 'blur' },
  ],
  code: [
    {
      // 允许空串：空 = 不填（新建时由服务端生成，编辑时不改）。
      // 后端 KbCreateReq 的正则里同样带 ^$ 分支 —— 两边口径必须一致，
      // 否则会出现"前端放行、后端 400"或反过来的错位。
      pattern: /^$|^[a-z0-9_-]{2,32}$/,
      message: '只能是小写字母、数字、下划线、短横线，长度 2~32',
      trigger: 'blur',
    },
  ],
  description: [{ max: 512, message: '描述不能超过 512 个字符', trigger: 'blur' }],
  chunkSize: [{ type: 'number', min: 200, max: 2000, message: '切片长度需在 200~2000 之间', trigger: 'blur' }],
  chunkOverlap: [{ type: 'number', min: 0, message: '重叠长度不能为负', trigger: 'blur' }],
  embeddingModel: [{ max: 64, message: '模型标识不能超过 64 个字符', trigger: 'blur' }],
}

const VISIBILITY = [
  { value: 'PRIVATE', label: '私有', hint: '只有创建人、以及被单独授权的人/部门能看' },
  { value: 'INTERNAL', label: '全员可读', hint: '所有登录用户都能看，但只有创建人与被授权者能管理' },
]

function setVisible(v) {
  emit('update:modelValue', v)
}

function reset() {
  Object.assign(form, {
    name: '',
    code: '',
    description: '',
    visibility: 'PRIVATE',
    chunkSize: null,
    chunkOverlap: null,
    embeddingModel: '',
  })
}

// 每次打开都重新拉一遍详情（编辑模式）或清空表单（新建模式）。
// 编辑时**不依赖父组件传进来的行数据**：列表项 KbVO 里就没有 chunkSize 这些
// 切片参数（后端故意不在列表里下发），拿行数据填表会把已有配置显示成空。
watch(
  () => props.modelValue,
  async (open) => {
    if (!open) return
    reset()
    formRef.value?.clearValidate()
    if (!isEdit.value || !props.kbId) return

    loading.value = true
    try {
      const d = await kbApi.detail(props.kbId)
      Object.assign(form, {
        name: d?.name || '',
        code: d?.code || '',
        description: d?.description || '',
        visibility: d?.visibility || 'PRIVATE',
        chunkSize: d?.chunkSize ?? null,
        chunkOverlap: d?.chunkOverlap ?? null,
        embeddingModel: d?.embeddingModel || '',
      })
    } catch (e) {
      // 同上：http.js 已经弹过了，这里只负责关掉弹窗
      if (!e?.displayMessage) ElMessage.error(e?.message || '读详情失败')
      setVisible(false)
    } finally {
      loading.value = false
    }
  },
)

async function onSubmit() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  // 跨字段校验：只在两个值都填了的时候才判 —— 留空表示"用服务端配置/不修改"，
  // 拿 null 去比较会得到一个假的"不合法"。
  if (
    form.chunkSize != null &&
    form.chunkOverlap != null &&
    form.chunkOverlap >= form.chunkSize
  ) {
    ElMessage.error(`重叠长度（${form.chunkOverlap}）必须小于切片长度（${form.chunkSize}）`)
    return
  }

  submitting.value = true
  try {
    if (isEdit.value) {
      // 只把"填了的"字段发出去。空串对 description/code 是"不修改"的意思，
      // 所以这里也一并剔除 —— 后端约定 null 与空白都等于不修改，但发空串
      // 会让 code 走一遍 @Pattern（空串虽然放行，语义上也确实是"不改"），
      // 少发一点更不容易误解。
      const payload = {
        name: form.name.trim(),
        visibility: form.visibility,
      }
      if (form.code.trim()) payload.code = form.code.trim()
      if (form.description) payload.description = form.description
      if (form.chunkSize != null) payload.chunkSize = form.chunkSize
      if (form.chunkOverlap != null) payload.chunkOverlap = form.chunkOverlap
      if (form.embeddingModel.trim()) payload.embeddingModel = form.embeddingModel.trim()

      const res = await kbApi.update(props.kbId, payload)
      setVisible(false)

      if (res?.needReindex) {
        // 后端只在"真的改了切片参数 **且** 库内还有文档"时才返回 true，
        // 空库上改参数不会弹这个 —— 所以这里不用再加 docCount 判断。
        await ElMessageBox.alert(
          '这个知识库里已经有文档。切片参数的改动不会自动重切已有文档，' +
            '需要到文档列表里对每个文档触发一次「重建索引」，新参数才会生效。' +
            '新上传的文档不受影响，直接按新参数切。',
          '需要重建索引',
          { type: 'warning', confirmButtonText: '知道了' },
        )
      } else {
        ElMessage.success('已保存')
      }
    } else {
      const payload = { name: form.name.trim(), visibility: form.visibility }
      if (form.code.trim()) payload.code = form.code.trim()
      if (form.description) payload.description = form.description
      if (form.chunkSize != null) payload.chunkSize = form.chunkSize
      if (form.chunkOverlap != null) payload.chunkOverlap = form.chunkOverlap
      if (form.embeddingModel.trim()) payload.embeddingModel = form.embeddingModel.trim()

      await kbApi.create(payload)
      setVisible(false)
      ElMessage.success('知识库已创建')
    }
    emit('saved')
  } catch (e) {
    // ⚠️ 别再弹一次。`api/http.js` 对**所有**被拒的请求已经用后端 message 弹过 toast 了，
    // 而且它挂上来的 `displayMessage` 就是那句中文译稿。这里再弹一条，用户会同时看到
    // 两条一模一样的红字 —— 实测确认过：重名建库时屏幕上真的是 2 条
    // （一条带 traceId、一条不带），像两个不同的错误。
    // 只有拿不到 `displayMessage`（说明不是 axios 拒绝，而是本组件自己抛的错）才自己提示。
    if (!e?.displayMessage) ElMessage.error(e?.message || '保存失败')
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="title"
    width="560px"
    :close-on-click-modal="false"
    @update:model-value="setVisible"
  >
    <el-form
      ref="formRef"
      v-loading="loading"
      :model="form"
      :rules="rules"
      label-width="104px"
      @submit.prevent
    >
      <el-form-item label="名称" prop="name">
        <el-input v-model="form.name" data-test="kb-name" placeholder="2~64 个字符" />
      </el-form-item>

      <el-form-item label="英文标识" prop="code">
        <el-input
          v-model="form.code"
          data-test="kb-code"
          :placeholder="isEdit ? '留空表示不修改' : '留空由服务端生成'"
        />
        <div class="muted hint">
          {{ isEdit
            ? '供外部系统按标识选择这个库。改掉会让已经配置该标识的调用方失效。'
            : '供外部系统按标识选择这个库；只允许小写字母、数字、下划线、短横线。' }}
        </div>
      </el-form-item>

      <el-form-item label="可见性" prop="visibility">
        <el-radio-group v-model="form.visibility" data-test="kb-visibility">
          <el-radio v-for="v in VISIBILITY" :key="v.value" :value="v.value">
            <span>{{ v.label }}</span>
            <span class="muted hint-inline">{{ v.hint }}</span>
          </el-radio>
        </el-radio-group>
      </el-form-item>

      <el-form-item label="描述" prop="description">
        <el-input
          v-model="form.description"
          data-test="kb-desc"
          type="textarea"
          :rows="3"
          resize="none"
          placeholder="不超过 512 个字符"
        />
      </el-form-item>

      <el-divider content-position="left">
        <span class="muted">切片参数（留空表示{{ isEdit ? '不修改' : '用服务端配置' }}）</span>
      </el-divider>

      <el-form-item label="切片长度" prop="chunkSize">
        <el-input-number
          v-model="form.chunkSize"
          data-test="kb-chunk-size"
          :min="200"
          :max="2000"
          :step="50"
          :value-on-clear="null"
          controls-position="right"
        />
        <span class="muted hint-inline">200~2000</span>
      </el-form-item>

      <el-form-item label="重叠长度" prop="chunkOverlap">
        <el-input-number
          v-model="form.chunkOverlap"
          data-test="kb-chunk-overlap"
          :min="0"
          :step="10"
          :value-on-clear="null"
          controls-position="right"
        />
        <span class="muted hint-inline">必须小于切片长度，否则取不出有效切片</span>
      </el-form-item>

      <el-form-item label="向量模型" prop="embeddingModel">
        <el-input
          v-model="form.embeddingModel"
          data-test="kb-embedding"
          placeholder="留空表示沿用服务端配置"
        />
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button @click="setVisible(false)">取消</el-button>
      <el-button type="primary" class="kb-form-submit" :loading="submitting" @click="onSubmit">
        确定
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.hint {
  font-size: 12px;
  line-height: 1.6;
  margin-top: 2px;
}

.hint-inline {
  margin-left: 10px;
  font-size: 12px;
}

@media (max-width: 640px) {
  .hint-inline {
    display: block;
    width: 100%;
    margin: 6px 0 0;
  }
}
</style>
