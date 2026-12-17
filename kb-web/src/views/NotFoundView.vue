<script setup>
import { useRouter } from 'vue-router'

const router = useRouter()
</script>

<template>
  <div class="not-found">
    <div class="not-found-card">
      <el-result icon="warning" title="404" sub-title="这个路径没有对应的页面">
        <template #extra>
          <el-button type="primary" @click="router.push('/')">回到概览</el-button>
        </template>
      </el-result>
      <p class="muted center">
        页面可能已被移动或删除。可以从概览重新进入；如果反复出现，请联系知识库管理员。
      </p>
    </div>
  </div>
</template>

<style scoped>
.not-found {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px 16px;
  min-height: 100vh;
  min-height: 100dvh;
  background: var(--paper);
}

.not-found-card {
  width: 100%;
  max-width: 480px;
  padding: 20px 24px 28px;
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  background: var(--surface);
  box-shadow: var(--shadow-card);
}

.center {
  margin: 0;
  text-align: center;
  font-size: 12.5px;
  line-height: 1.75;
}
</style>
