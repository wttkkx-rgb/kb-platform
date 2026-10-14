<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { kbApi } from '@/api'

/**
 * 知识库详情抽屉（文档 §3.3.3）。
 *
 * 详情比列表项多出 `chunkSize` / `chunkOverlap` / `embeddingModel` 三个切片参数 ——
 * 这是**有意的**：列表是给人扫的，切片参数只有这里才用得上（见后端 KbVO 的注释）。
 * 所以详情不能靠列表行数据糊出来，必须真的调一次接口。
 *
 * 权限：详情只要求该库 READ，所以能看见列表就一定打得开详情。
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  kbId: { type: String, default: '' },
})
const emit = defineEmits(['update:modelValue'])

const loading = ref(false)
const detail = ref(null)

const VISIBILITY_LABEL = { PRIVATE: '私有', INTERNAL: '全员可读' }

/** 未就绪文档数：后端只给了 docCount 与 readyCount，差值就是"还没处理完的" */
const pendingCount = computed(() => {
  const d = detail.value
  if (!d) return 0
  return Math.max(0, (d.docCount || 0) - (d.readyCount || 0))
})

watch(
  () => props.modelValue,
  async (open) => {
    if (!open || !props.kbId) return
    loading.value = true
    detail.value = null
    try {
      detail.value = await kbApi.detail(props.kbId)
    } catch (e) {
      // http.js 已经用后端 message 弹过提示了（见 KbFormDialog 里的同一说明），
      // 这里只负责把抽屉关掉，不再叠加第二条红字。
      if (!e?.displayMessage) ElMessage.error(e?.message || '读详情失败')
      emit('update:modelValue', false)
    } finally {
      loading.value = false
    }
  },
)
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    title="知识库详情"
    size="520px"
    @update:model-value="(v) => emit('update:modelValue', v)"
  >
    <div v-loading="loading" class="detail-body">
      <template v-if="detail">
        <el-descriptions :column="1" border size="default">
          <el-descriptions-item label="名称">{{ detail.name }}</el-descriptions-item>
          <el-descriptions-item label="英文标识">
            <span class="mono">{{ detail.code || '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="可见性">
            <el-tag :type="detail.visibility === 'INTERNAL' ? 'warning' : 'info'" size="small">
              {{ VISIBILITY_LABEL[detail.visibility] || detail.visibility }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="描述">
            <span class="desc">{{ detail.description || '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="创建人">
            {{ detail.ownerName || '（账号已删除）' }}
          </el-descriptions-item>
          <el-descriptions-item label="创建时间">{{ detail.createdAt }}</el-descriptions-item>
          <el-descriptions-item label="最后更新">{{ detail.updatedAt }}</el-descriptions-item>
        </el-descriptions>

        <h4 class="sec">文档与切片</h4>
        <el-descriptions :column="1" border size="default">
          <el-descriptions-item label="文档总数">{{ detail.docCount ?? 0 }}</el-descriptions-item>
          <el-descriptions-item label="已就绪">{{ detail.readyCount ?? 0 }}</el-descriptions-item>
          <el-descriptions-item label="未处理">
            <el-tag v-if="pendingCount > 0" type="warning" size="small">{{ pendingCount }}</el-tag>
            <span v-else>0</span>
          </el-descriptions-item>
          <el-descriptions-item label="切片总数">{{ detail.chunkCount ?? 0 }}</el-descriptions-item>
        </el-descriptions>

        <h4 class="sec">切片参数</h4>
        <el-descriptions :column="1" border size="default">
          <el-descriptions-item label="切片长度">{{ detail.chunkSize ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="重叠长度">{{ detail.chunkOverlap ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="向量模型">
            <span class="mono">{{ detail.embeddingModel || '（沿用服务端配置）' }}</span>
          </el-descriptions-item>
        </el-descriptions>

        <p class="muted foot">
          切片总数用的是 <code>kb_doc.chunk_count</code> 的合计，不是去数切片表 ——
          后端刻意如此，避免扫最大的那张表。改动切片参数后已有文档不会自动重切。
        </p>
      </template>
    </div>
  </el-drawer>
</template>

<style scoped>
.detail-body {
  min-height: 200px;
}

.sec {
  margin: 20px 0 10px;
  font-size: 14px;
}

.desc {
  white-space: pre-wrap;
  word-break: break-word;
}

.mono {
  font-family: Consolas, Monaco, monospace;
}

.foot {
  margin-top: 16px;
  line-height: 1.8;
}

.foot code {
  background: #f5f7fa;
  padding: 1px 5px;
  border-radius: 3px;
  font-family: Consolas, Monaco, monospace;
}
</style>
