<script setup>
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useUserStore } from '@/stores/user'

const route = useRoute()
const router = useRouter()
const user = useUserStore()

const formRef = ref()
const form = reactive({ username: '', password: '' })
const failReason = ref('')

const rules = {
  username: [{ required: true, message: '请输入账号', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }],
}

async function onSubmit() {
  // validate() 失败时 reject 的是字段校验结果对象（不是 Error），统一压成 false
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  failReason.value = ''
  try {
    await user.login({ username: form.username, password: form.password })
    ElMessage.success('登录成功')
    router.push(route.query.redirect || '/')
  } catch (e) {
    // 后端没实现时这里拿到的是 404 -> 「接口不存在」，页面下方会给出原因说明
    failReason.value = e?.message || '登录失败'
  }
}

function skip() {
  router.push('/')
}
</script>

<template>
  <div class="login-page">
    <div class="login-card">
      <div class="login-brand">
        <span class="brand-mark">KB</span>
        <div>
          <h1>企业智能知识库</h1>
          <p class="muted">Vue 3 + Vite + Element Plus</p>
        </div>
      </div>

      <el-form ref="formRef" :model="form" :rules="rules" label-position="top" @submit.prevent>
        <el-form-item label="账号" prop="username">
          <el-input v-model="form.username" placeholder="用户名" autocomplete="username" />
        </el-form-item>
        <el-form-item label="密码" prop="password">
          <el-input
            v-model="form.password"
            type="password"
            placeholder="密码"
            show-password
            autocomplete="current-password"
            @keyup.enter="onSubmit"
          />
        </el-form-item>
        <el-button type="primary" class="submit" :loading="user.loading" @click="onSubmit">
          登录
        </el-button>
      </el-form>

      <div v-if="failReason" class="fail">
        <strong>登录失败：</strong>{{ failReason }}
      </div>

      <div class="not-implemented">
        <strong>这个登录框现在一定登不进去</strong>，不是前端的问题：<br />
        <code>POST /api/auth/login</code> 在 kb-java 里<strong>尚未实现</strong> ——
        项目还没有引入 <code>spring-security</code>，也没有 JWT 签发逻辑（见接口文档 3.1.1）。<br />
        现在能用的接口只有 <code>GET /api/health</code>。
        <div class="skip">
          <el-button size="small" @click="skip">先进入骨架预览</el-button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.login-page {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 100vh;
  background: #f5f7fa;
}

.login-card {
  width: 360px;
  padding: 28px 28px 20px;
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 6px;
}

.login-brand {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 20px;
}

.brand-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  border-radius: 5px;
  background: #409eff;
  color: #fff;
  font-size: 14px;
  font-weight: 600;
}

h1 {
  margin: 0;
  font-size: 17px;
  font-weight: 600;
}

.muted {
  color: #909399;
  font-size: 12px;
  margin: 2px 0 0;
}

.submit {
  width: 100%;
}

.fail {
  margin-top: 12px;
  color: #f56c6c;
  font-size: 13px;
}

.skip {
  margin-top: 10px;
}
</style>
