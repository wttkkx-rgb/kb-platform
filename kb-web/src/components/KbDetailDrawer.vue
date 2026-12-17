<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { kbApi } from '@/api'
import { formatTime } from '@/utils/format'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  kbId: { type: String, default: '' },
})
const emit = defineEmits(['update:modelValue'])

const loading = ref(false)
const detail = ref(null)

const VISIBILITY_LABEL = { PRIVATE: '私有', INTERNAL: '全员可读' }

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
        <div class="stat-strip">
          <div class="stat-box">
            <span class="stat-label">文档总数</span>
            <strong class="stat-val">{{ detail.docCount ?? 0 }}</strong>
          </div>
          <div class="stat-box">
            <span class="stat-label">已就绪</span>
            <strong class="stat-val is-emerald">{{ detail.readyCount ?? 0 }}</strong>
          </div>
          <div class="stat-box">
            <span class="stat-label">切片总数</span>
            <strong class="stat-val is-pine">{{ detail.chunkCount ?? 0 }}</strong>
          </div>
        </div>

        <el-descriptions :column="1" border size="default">
          <el-descriptions-item label="名称">{{ detail.name }}</el-descriptions-item>
          <el-descriptions-item label="英文标识">
            <code class="mono">{{ detail.code || '—' }}</code>
          </el-descriptions-item>
          <el-descriptions-item label="可见性">
            <el-tag :type="detail.visibility === 'INTERNAL' ? 'success' : 'info'" size="small" effect="plain">
              {{ VISIBILITY_LABEL[detail.visibility] || detail.visibility }}
            </el-tag>
          </el-descriptions-item>
          <el-descriptions-item label="描述">
            <span class="desc">{{ detail.description || '—' }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="创建人">
            {{ detail.ownerName || '（账号已删除）' }}
          </el-descriptions-item>
          <el-descriptions-item label="创建时间">{{ formatTime(detail.createdAt) }}</el-descriptions-item>
          <el-descriptions-item label="最后更新">{{ formatTime(detail.updatedAt) }}</el-descriptions-item>
        </el-descriptions>

        <h4 class="sec">处理进度</h4>
        <el-descriptions :column="1" border size="default">
          <el-descriptions-item label="已就绪">{{ detail.readyCount ?? 0 }}</el-descriptions-item>
          <el-descriptions-item label="未处理">
            <el-tag v-if="pendingCount > 0" type="warning" size="small">{{ pendingCount }}</el-tag>
            <span v-else>0</span>
          </el-descriptions-item>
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
          切片总数按文档记录汇总，不额外扫描切片表。改动切片参数只影响之后的上传；
          已有文档如需按新参数重切，请到文档列表执行「重建索引」。
        </p>
      </template>
    </div>
  </el-drawer>
</template>

<style scoped>
.detail-body {
  min-height: 200px;
}

.stat-strip {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 1px;
  margin-bottom: 18px;
  border: 1px solid var(--line);
  border-radius: var(--radius-surface);
  background: var(--line);
  overflow: hidden;
}

.stat-box {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 14px 16px;
  background: var(--paper-soft);
}

.stat-label {
  color: var(--ink-3);
  font-size: 13px;
  font-weight: 500;
}

.stat-val {
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 22px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  line-height: 1.1;
}

.stat-val.is-pine {
  color: var(--pine);
}

.stat-val.is-emerald {
  color: var(--emerald);
}

.sec {
  margin: 20px 0 10px;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 15px;
  font-weight: 600;
}

.desc {
  white-space: pre-wrap;
  word-break: break-word;
}

.mono {
  font-family: var(--font-mono);
}

.foot {
  margin-top: 16px;
  line-height: 1.8;
}
</style>
