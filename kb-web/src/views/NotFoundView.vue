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
      如果是刷新页面后才出现的 404，检查 nginx 是否配了
      <code>try_files $uri $uri/ /index.html</code>。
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
  background: #f0f2f5;
  padding: 1px 5px;
  border-radius: 3px;
  font-family: Consolas, Monaco, monospace;
}
</style>
