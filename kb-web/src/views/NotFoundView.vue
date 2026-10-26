<script setup>
import { useRouter } from 'vue-router'

const router = useRouter()
</script>

<template>
  <div class="not-found">
    <el-result icon="warning" title="404" sub-title="这个路径没有对应的页面">
      <template #extra>
        <el-button type="primary" @click="router.push('/')">回到概览</el-button>
      </template>
    </el-result>
    <p class="muted center">
      页面可能已被移动或删除。可以从概览重新进入；如果反复出现，请联系知识库管理员。
    </p>
  </div>
</template>

<style scoped>
.not-found {
  display: flex;
  flex-direction: column;
  justify-content: center;
  min-height: 100vh;
}

.center {
  text-align: center;
}

code {
  background: var(--paper-soft);
  padding: 1px 5px;
  border-radius: var(--radius);
  font-family: var(--font-mono);
}
</style>
