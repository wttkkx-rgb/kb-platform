<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Document, Plus, UploadFilled } from '@element-plus/icons-vue'
import { docApi } from '@/api'

/**
 * 上传文档对话框（§3.5.1）。
 *
 * ★ **这里的校验全部是"提前说清楚"，不是闸门。**
 *   后缀、大小、kbId、WRITE 权限，后端每一条都会再判一遍（`30001` / `30002` /
 *   `10003`）。前端做这一层的唯一理由是：让用户在选完文件的那一刻就知道不行，
 *   而不是等传完 50MB 才收到一句"仅支持 PDF / Word / Markdown"。
 *
 * ★ **`.doc` 单独拦下来给专门的文案。** 契约的后缀白名单里原本有 `.doc`，
 *   但 kb-ai 只能解析 docx（Word 97-2003 是二进制格式，它读不了）。
 *   后端已经收窄成明确拒绝，这里跟着说同样的理由 —— 用户看到"另存为 docx"
 *   就知道该怎么办，看到"不支持该类型"只会去反复换文件名。
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  kbId: { type: String, default: '' },
  kbName: { type: String, default: '' },
  kbs: { type: Array, default: () => [] },
})
const emit = defineEmits(['update:modelValue', 'uploaded'])

/** 与后端 `kb.storage.max-file-size` / 容器 `max-request-size` 同口径 */
const MAX_MB = 50
const ALLOWED = ['pdf', 'docx', 'md', 'markdown', 'txt']

const selectedKbId = ref('')
const fileList = ref([])
const title = ref('')
const tags = ref('')
const uploading = ref(false)
/** uid -> 0..100 */
const progress = ref({})

const isMulti = computed(() => fileList.value.length > 1)
const single = computed(() => fileList.value.length === 1)
const activeKbId = computed(() => selectedKbId.value || props.kbId)
const activeKbName = computed(() => {
  const hit = (props.kbs || []).find((k) => String(k.id) === String(activeKbId.value))
  return hit?.name || props.kbName || ''
})

function extOf(name) {
  const i = name.lastIndexOf('.')
  return i < 0 ? '' : name.slice(i + 1).toLowerCase()
}

/** 文件体积的友好显示：不足 1MB 时用 KB，否则用 MB（避免 1KB 文件显示成 "0.00 MB"）。 */
function sizeText(bytes) {
  const size = bytes || 0
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`
  return `${(size / 1024 / 1024).toFixed(2)} MB`
}

function validate(file) {
  const ext = extOf(file.name)
  if (ext === 'doc') {
    return '不支持 .doc（Word 97-2003 二进制格式）—— 请用 Word 打开后「另存为」.docx 再上传'
  }
  if (!ALLOWED.includes(ext)) {
    return `仅支持 PDF / Word(.docx) / Markdown(.md) / 纯文本(.txt)，当前后缀：.${ext || '（无）'}`
  }
  if (file.size > MAX_MB * 1024 * 1024) {
    return `文件 ${(file.size / 1024 / 1024).toFixed(1)} MB，超过上限 ${MAX_MB} MB`
  }
  if (file.size === 0) {
    return '空文件（0 字节），解析出来不会有任何内容'
  }
  return ''
}

/**
 * `auto-upload=false` 时 el-upload 不会发请求，`raw` 会一直留在列表项上
 * （真正上传时它才会被清掉）。所以这里拿 `raw` 当 File 用是安全的。
 *
 * `status` 用小写的 el-upload 约定值（ready/uploading/success/fail），
 * 我们自己改它，与后端那个 `PENDING/PARSING/...` 状态机没有关系 ——
 * 后者是**文档解析状态**，要轮询 `/status` 才有。
 */
function onChange(file, files) {
  // ★ 重复文件拦截：同名 + 同大小视为同一个文件，直接挡掉。
  //   el-upload 每次选择（哪怕选的是同一个文件）都会生成**新的 uid**，
  //   所以不能靠 uid 判重，只能比 name + size。
  const duplicated = fileList.value.some(
    (f) => f.name === file.name && f.raw?.size === file.raw?.size,
  )
  if (duplicated) {
    ElMessage.warning(`「${file.name}」已在列表中，无需重复添加`)
    return
  }

  file.status = 'ready'
  file.errMsg = validate(file.raw)
  if (file.errMsg) file.status = 'fail'

  // ★ 不用第二个参数 `files`（那是组件**内部**维护的列表），自己 append。
  // 踩过（2026-10-19，ui_doc.cjs 的 D 组第一次跑红）：
  // 移除是我从 `fileList` 这个数组里删的，组件内部并不知道，
  // 于是下一次 change 时它把已移除的文件又原样带回来 ——
  // 表现是"点了移除、界面上那条也确实没了"，但下一次选文件它又冒出来，
  // 而且会跟着一起上传（.doc 被算成一条失败，把"全部成功"的提示顶掉）。
  if (!fileList.value.some((f) => f.uid === file.uid)) fileList.value.push(file)
}

/**
 * 移除**必须两件事都做**：从数组里删掉这一项、再清它的进度。
 * 只清进度的话界面上那条还在（这一版没有用 el-upload 的内置列表，
 * 所以组件不会替我删），点"开始上传"时它照样会被遍历到。
 */
function onRemove(file) {
  fileList.value = fileList.value.filter((f) => f.uid !== file.uid)
  delete progress.value[file.uid]
}

function reset() {
  selectedKbId.value = props.kbId || (props.kbs?.length === 1 ? String(props.kbs[0].id) : '')
  fileList.value = []
  title.value = ''
  tags.value = ''
  progress.value = {}
  uploading.value = false
}

watch(
  () => props.modelValue,
  (open) => {
    if (open) reset()
  },
)

async function startUpload() {
  if (!activeKbId.value) {
    ElMessage.warning('请先选择目标知识库')
    return
  }
  const items = [...fileList.value]
  if (!items.length) {
    ElMessage.warning('请先选择文件')
    return
  }

  uploading.value = true
  const okIds = []
  let failed = 0

  for (const it of items) {
    // 已经在前端校验里挂掉的直接跳过，但**不静默**：它的 errMsg 就在列表上
    if (it.status === 'fail') {
      failed += 1
      continue
    }

    const fd = new FormData()
    fd.append('kbId', activeKbId.value)
    fd.append('file', it.raw)
    if (single.value && title.value.trim()) fd.append('title', title.value.trim())
    if (tags.value.trim()) fd.append('tags', tags.value.trim())

    it.status = 'uploading'
    it.errMsg = ''
    // 请求带 silent：错误提示由本函数自己弹 —— 因为 30006 要弹的是**确认框**
    // （"仍要上传？"）而不是拦截器默认的红 toast，两条一起弹会叠成连环打扰。
    try {
      const res = await docApi.upload(
        fd,
        (p) => {
          progress.value[it.uid] = p
        },
        { silent: true },
      )
      it.status = 'success'
      okIds.push(String(res.docId))
    } catch (e) {
      // ★ 30006 = 后端提醒级重复检测（同库已有文件名/MD5 相同的文档）。
      //   不是闸门：用户确认后带 allowDuplicate=true 重传即可放行。
      if (e?.code === 30006) {
        let proceed = false
        try {
          await ElMessageBox.confirm(
            `${e?.displayMessage || '该知识库已存在相同的文件'}。仍要上传吗？`,
            '检测到重复文件',
            {
              type: 'warning',
              confirmButtonText: '仍要上传',
              cancelButtonText: '取消',
            },
          )
          proceed = true
        } catch {
          proceed = false // 用户点取消
        }

        if (proceed) {
          fd.append('allowDuplicate', 'true')
          try {
            const res = await docApi.upload(
              fd,
              (p) => {
                progress.value[it.uid] = p
              },
              { silent: true },
            )
            it.status = 'success'
            okIds.push(String(res.docId))
            continue
          } catch (e2) {
            it.status = 'fail'
            it.errMsg = e2?.displayMessage || e2?.message || '上传失败'
            failed += 1
            ElMessage.error(it.errMsg)
            continue
          }
        }
      }

      // 其它失败：拦截器被静音了，这里补弹一条 toast，并把原因记在**这一行**上 ——
      // 批量传 5 个只弹一条的话，用户得自己猜是哪一个。
      it.status = 'fail'
      it.errMsg = e?.displayMessage || e?.message || '上传失败'
      failed += 1
      ElMessage.error(it.errMsg)
    }
  }

  uploading.value = false

  if (okIds.length) {
    // 交给父页面去轮询 —— 弹窗的职责到"传完"为止，解析进度属于列表。
    emit('uploaded', okIds)
  }

  if (!failed) {
    ElMessage.success(`已上传 ${okIds.length} 个文件，正在解析…`)
    emit('update:modelValue', false)
  } else if (okIds.length) {
    ElMessage.warning(`${okIds.length} 个成功、${failed} 个失败，失败原因见列表`)
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="上传文档"
    width="600px"
    :close-on-click-modal="!uploading"
    :close-on-press-escape="!uploading"
    :show-close="!uploading"
    @update:model-value="(v) => emit('update:modelValue', v)"
  >
    <div class="target">
      <span class="target-label">目标知识库：</span>
      <el-select
        v-if="kbs && kbs.length > 0 && !kbId"
        v-model="selectedKbId"
        class="upload-kb-select"
        placeholder="请选择有编辑权限的知识库"
        :disabled="uploading"
        style="width: 280px"
      >
        <el-option v-for="k in kbs" :key="k.id" :label="k.name" :value="String(k.id)" />
      </el-select>
      <b v-else>{{ activeKbName || activeKbId || '（未选择）' }}</b>
    </div>

    <el-upload
      drag
      multiple
      action="#"
      :auto-upload="false"
      :show-file-list="false"
      :disabled="uploading"
      :on-change="onChange"
    >
      <!-- 选中文件后就地回显在虚线框里；空状态才显示"拖到这里"的提示 -->
      <template v-if="!fileList.length">
        <el-icon class="el-icon--upload"><UploadFilled /></el-icon>
        <div class="el-upload__text">把文件拖到这里，或<em>点击选择</em></div>
      </template>

      <template v-else>
        <div class="picked picked-inside" @click.stop>
          <div v-for="f in fileList" :key="f.uid" class="picked-item">
            <div class="picked-head">
              <el-icon class="file-icon"><Document /></el-icon>
              <span class="picked-name" :title="f.name">{{ f.name }}</span>
              <span class="picked-size muted">{{ sizeText(f.raw?.size) }}</span>
              <el-tag v-if="f.status === 'success'" type="success" size="small">已上传</el-tag>
              <el-tag v-else-if="f.status === 'fail'" type="danger" size="small">失败</el-tag>
              <el-button
                v-if="!uploading"
                link
                type="danger"
                class="btn-drop-file"
                @click="onRemove(f)"
              >
                移除
              </el-button>
            </div>
            <el-progress
              v-if="f.status === 'uploading' || progress[f.uid]"
              :percentage="progress[f.uid] || 0"
              :status="f.status === 'fail' ? 'exception' : undefined"
              :stroke-width="6"
            />
            <p v-if="f.errMsg" class="picked-err">{{ f.errMsg }}</p>
          </div>
        </div>
        <div v-if="!uploading" class="picked-hint">
          <el-icon class="hint-icon"><Plus /></el-icon>
          <span>继续添加文件（点击选择 / 拖拽进来）</span>
        </div>
      </template>

      <template #tip>
        <div class="el-upload__tip">
          支持 PDF / Word(<code>.docx</code>) / Markdown / 纯文本，单个文件不超过
          {{ MAX_MB }} MB。<b><code>.doc</code> 会被拒绝</b> —— 它是 Word 97-2003
          的二进制格式，解析不了，请先「另存为」<code>.docx</code>。
        </div>
      </template>
    </el-upload>

    <!-- 文件列表已经渲染在虚线框内（见上方 el-upload 插槽），这里不再重复一份 -->
    <el-form label-width="72px" class="meta" :disabled="uploading">
      <el-form-item label="标题">
        <el-input
          v-model="title"
          class="upload-title"
          :disabled="isMulti"
          :placeholder="isMulti ? '批量上传时各自取文件名' : '留空则用文件名'"
          maxlength="200"
          show-word-limit
        />
      </el-form-item>
      <el-form-item label="标签">
        <el-input
          v-model="tags"
          class="upload-tags"
          placeholder="多个标签用逗号分隔，可留空"
          maxlength="200"
        />
      </el-form-item>
    </el-form>

    <p class="muted foot">
      上传成功后系统会自动完成解析与切片，列表状态将由「解析中」自动刷新为「已就绪」。
    </p>

    <template #footer>
      <el-button :disabled="uploading" @click="emit('update:modelValue', false)">取消</el-button>
      <el-button
        type="primary"
        class="btn-do-upload"
        :loading="uploading"
        :disabled="!activeKbId || !fileList.length"
        @click="startUpload"
      >
        开始上传
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.target {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin: 0 0 12px;
  font-size: 13px;
}

.target-label {
  color: var(--ink-2);
}

.picked-inside {
  padding: 4px 2px;
  text-align: left;
}

/* 「继续添加文件」入口：淡松绿底 + 细虚线框，避免抢过主按钮 */
.picked-hint {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  margin-top: 10px;
  padding: 10px 0;
  font-size: 14px;
  font-weight: 500;
  color: var(--pine);
  background: var(--pine-soft);
  border: 1px dashed var(--pine-border);
  border-radius: var(--radius);
  cursor: pointer;
  user-select: none;
  transition: border-color 0.16s ease, background-color 0.16s ease, transform 0.16s var(--ease-out-expo);
}

.picked-hint:hover {
  border-color: var(--pine);
  transform: translateY(-1px);
}

.picked-hint:hover .hint-icon {
  transform: scale(1.12);
}

.hint-icon {
  font-size: 16px;
  transition: transform 0.16s var(--ease-out-expo);
}

.file-icon {
  flex: none;
  color: var(--ink-3);
}

.picked-item {
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  margin-bottom: 8px;
  background: var(--surface-strong);
  box-shadow: var(--shadow-xs);
  transition: border-color 0.15s ease, box-shadow 0.16s ease, transform 0.16s var(--ease-out-expo);
}

.picked-item:hover {
  border-color: var(--pine-border);
  box-shadow: var(--shadow-card);
  transform: translateY(-1px);
}

.picked-head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}

.picked-name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.picked-size {
  font-size: 12px;
}

.picked-err {
  margin: 6px 0 0;
  font-size: 12px;
  color: var(--danger);
  line-height: 1.6;
}

.meta {
  margin-top: 14px;
}

.foot {
  margin: 4px 0 0;
  font-size: 12px;
  line-height: 1.9;
}

.foot code,
.el-upload__tip code {
  background: var(--paper-soft);
  padding: 1px 4px;
  border-radius: var(--radius);
  font-family: var(--font-mono);
}

.muted {
  color: var(--ink-3);
}
</style>
