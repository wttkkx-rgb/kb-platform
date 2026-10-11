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
    // 后端对"账号不存在 / 密码错 / 账号被停用"返回同一句文案（防账号枚举），
    // 所以这里原样展示，不要自作聪明地细分原因。
    //
    // 取 displayMessage 而不是 message：http 拦截器把给人看的文案放在
    // displayMessage 上（它还要区分"后端返回的 message"和"我自己兜底编的文案"），
    // 而 axios 原始 Error 的 message 是 "Request failed with status code 401"
    // 这种英文 —— 页面下方那行红字会变成它，实测踩过（2026-10-11，截图抓到的）。
    failReason.value = e?.displayMessage || e?.message || '登录失败'
  }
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

      <div class="demo">
        开发环境种子账号（密码统一 <code>admin123456</code>）：
        <table>
          <tr><td><code>admin</code></td><td>系统管理员，有 KB_ADMIN 角色</td></tr>
          <tr><td><code>zhangsan</code></td><td>技术部，普通用户</td></tr>
          <tr><td><code>lisi</code></td><td>人力资源部，普通用户</td></tr>
        </table>
        <p class="muted">
          两个普通用户和 <code>admin</code> 现在在前端看到的页面是一样的 ——
          管理员页面还没做。角色差异已经在后端生效：<code>/api/users</code>、
          <code>/api/depts</code> 的写接口都有 <code>@PreAuthorize("hasRole('KB_ADMIN')")</code>，
          普通用户调过去是 403（不是 500，也不是 401）。
        </p>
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

.demo {
  margin-top: 16px;
  padding-top: 14px;
  border-top: 1px solid #ebeef5;
  color: #606266;
  font-size: 12px;
  line-height: 1.7;
}

.demo table {
  width: 100%;
  margin-top: 6px;
  border-collapse: collapse;
}

.demo td {
  padding: 3px 0;
  vertical-align: top;
}

.demo td:first-child {
  width: 78px;
}

.demo p {
  margin: 8px 0 0;
  line-height: 1.6;
}

code {
  padding: 1px 4px;
  border-radius: 3px;
  background: #f4f4f5;
  font-size: 12px;
}
</style>
