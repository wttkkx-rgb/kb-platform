<script setup>
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useUserStore } from '@/stores/user'

const route = useRoute()
const router = useRouter()
const user = useUserStore()
const demoMode = import.meta.env.VITE_DEMO_MODE === 'true'

const formRef = ref()
const form = reactive({ username: '', password: '' })
const failReason = ref('')

const rules = {
  username: [{ required: true, message: '请输入账号', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }],
}

function loginDestination() {
  const redirect = route.query.redirect
  if (typeof redirect !== 'string' || !redirect.startsWith('/') || redirect.startsWith('//')
    || /[\\\u0000-\u001f\u007f]/.test(redirect)) return '/'

  const target = router.resolve(redirect)
  // 返回地址可能来自上一个管理员会话，登录后必须按本次账号的角色重新选择。
  if (!target.name || target.name === 'login' || target.name === 'not-found'
    || (target.meta.adminOnly && !user.isAdmin)) return '/'
  return target.fullPath
}

async function onSubmit() {
  // validate() 失败时 reject 的是字段校验结果对象（不是 Error），统一压成 false
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  failReason.value = ''
  try {
    await user.login({ username: form.username, password: form.password })
    ElMessage.success('登录成功')
    await router.replace(loginDestination())
  } catch (e) {
    // 后端对“账号不存在 / 密码错 / 账号被停用”返回同一句文案（防账号枚举），
    // 所以这里原样展示，不要自作聪明地细分原因。
    failReason.value = e?.displayMessage || e?.message || '登录失败'
  }
}
</script>

<template>
  <div class="login-page">
    <aside class="login-aside">
      <div class="aside-brand">
        <span class="brand-mark" aria-hidden="true">知</span>
        <div>
          <strong>企业知识库</strong>
          <small>{{ demoMode ? '项目演示' : '内部知识工作台' }}</small>
        </div>
      </div>

      <div class="aside-main">
        <h1 v-if="demoMode">用示例资料提问，<br />查看回答与出处。</h1>
        <h1 v-else>把公司知道的事，<br />放在找得到的地方。</h1>
        <p v-if="demoMode">
          使用示例资料体验知识库问答，点击引用核对原文，也可以预览和下载资料。
        </p>
        <p v-else>
          制度、手册、项目资料与日常问答，都在同一套权限里。
          你看到的内容，只来自你有权访问的知识库。
        </p>
      </div>

      <dl class="aside-index">
        <div>
          <dt>知识库</dt>
          <dd>{{ demoMode ? '浏览示例资料' : '按部门与角色授权' }}</dd>
        </div>
        <div>
          <dt>文档</dt>
          <dd>在线预览与原文下载</dd>
        </div>
        <div>
          <dt>问答</dt>
          <dd>回答带出处，可追溯</dd>
        </div>
      </dl>

      <p class="aside-foot">{{ demoMode ? '面向同学的项目演示' : '仅限内部授权员工使用' }}</p>
    </aside>

    <main class="login-panel">
      <div class="login-inner">
        <div class="panel-head">
          <h2>登录</h2>
          <p>{{ demoMode ? '使用演示账号继续' : '使用你的内部账号继续' }}</p>
        </div>

        <el-form
          ref="formRef"
          :model="form"
          :rules="rules"
          label-position="top"
          class="login-form"
          @submit.prevent
        >
          <el-form-item label="账号" prop="username">
            <el-input
              v-model="form.username"
              placeholder="请输入用户名"
              autocomplete="username"
            />
          </el-form-item>
          <el-form-item label="密码" prop="password">
            <el-input
              v-model="form.password"
              type="password"
              placeholder="请输入密码"
              show-password
              autocomplete="current-password"
              @keyup.enter="onSubmit"
            />
          </el-form-item>

          <div v-if="failReason" class="fail" role="alert">
            <strong>登录失败</strong>
            <span>{{ failReason }}</span>
          </div>

          <el-button type="primary" class="submit" :loading="user.loading" @click="onSubmit">
            登录
          </el-button>
        </el-form>

        <details v-if="!demoMode" class="demo">
          <summary class="demo-head">
            <span>演示账号</span>
            <span class="demo-toggle">展开</span>
          </summary>
          <div class="demo-body">
            <table>
              <tbody>
                <tr>
                  <td><code>admin</code></td>
                  <td>系统管理员 · <code>admin123456</code></td>
                </tr>
                <tr>
                  <td><code>zhangsan</code></td>
                  <td>技术部 · 普通用户 · 同上密码</td>
                </tr>
                <tr>
                  <td><code>lisi</code></td>
                  <td>人力资源部 · 普通用户 · 同上密码</td>
                </tr>
              </tbody>
            </table>
          </div>
        </details>
        <p v-else class="panel-foot">
          演示账号：demo；密码请向演示者获取。可体验示例资料问答、引用预览与下载。
        </p>

        <p class="panel-foot">
          {{ demoMode ? '遇到账号问题，请联系演示者。' : '遇到账号问题，请联系知识库管理员。' }}
        </p>
      </div>
    </main>
  </div>
</template>

<style scoped>
.login-page {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  min-height: 100dvh;
  background: var(--paper);
}

/* ------------------------------------------------------------------ */
/* 产品说明与品牌 */
/* ------------------------------------------------------------------ */

.login-aside {
  display: flex;
  flex-direction: column;
  padding: 48px 56px 40px;
  color: var(--ink-2);
  background: var(--surface);
  border-right: 1px solid var(--line);
}

.aside-brand {
  display: flex;
  align-items: center;
  gap: 12px;
}

.brand-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 40px;
  height: 40px;
  border-radius: var(--radius);
  background: var(--pine);
  color: #ffffff;
  font-family: var(--font-ui);
  font-size: 20px;
  font-weight: 600;
  line-height: 1;
}

.aside-brand div {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.aside-brand strong {
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 18px;
  font-weight: 600;
}

.aside-brand small {
  color: var(--ink-3);
  font-size: 12px;
}

.aside-main {
  margin: auto 0;
  padding: 56px 0 48px;
}

.aside-main h1 {
  max-width: 13em;
  margin: 0;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 38px;
  font-weight: 600;
  line-height: 1.5;
  letter-spacing: -0.01em;
}

.aside-main p {
  max-width: 30em;
  margin: 22px 0 0;
  color: var(--ink-3);
  font-size: 14px;
  line-height: 1.95;
}

.aside-index {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 0;
  margin: 0;
  padding: 0;
  border-top: 1px solid var(--line);
}

.aside-index > div {
  padding: 14px 18px 0 0;
}

.aside-index > div + div {
  padding-left: 18px;
  border-left: 1px solid var(--line);
}

.aside-index dt {
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 14px;
  font-weight: 600;
}

.aside-index dd {
  margin: 4px 0 0;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.7;
}

.aside-foot {
  margin: 26px 0 0;
  color: var(--ink-3);
  font-size: 12px;
}

/* ------------------------------------------------------------------ */
/* 右：登录表单                                                       */
/* ------------------------------------------------------------------ */

.login-panel {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 48px 44px;
  background: var(--paper);
}

.login-inner {
  width: 100%;
  max-width: 440px;
  padding: 36px;
  border: 1px solid var(--line);
  border-radius: var(--radius-surface);
  background: var(--surface);
}

.panel-head {
  margin-bottom: 28px;
}

.panel-head h2 {
  margin: 0;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 28px;
  font-weight: 600;
  letter-spacing: -0.01em;
}

.panel-head p {
  margin: 7px 0 0;
  color: var(--ink-3);
  font-size: 13px;
}

.login-form :deep(.el-form-item) {
  margin-bottom: 20px;
}

.login-form :deep(.el-form-item__label) {
  margin-bottom: 7px;
  color: var(--ink-2);
  font-size: 12px;
  font-weight: 600;
}

.login-form :deep(.el-input__wrapper) {
  padding: 3px 12px;
  background: var(--surface-strong);
}

.login-form :deep(.el-input__inner) {
  height: 38px;
  font-size: 14px;
}

.submit {
  width: 100%;
  height: 42px;
  margin-top: 6px;
  font-size: 14px;
  letter-spacing: 0.04em;
}

.fail {
  display: flex;
  align-items: baseline;
  gap: 8px;
  margin: -4px 0 16px;
  padding: 10px 12px;
  border: 1px solid #edc6c6;
  border-radius: var(--radius);
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12px;
  line-height: 1.6;
}

.fail strong {
  flex: none;
  font-weight: 600;
}

.demo {
  margin-top: 28px;
  padding-top: 16px;
  border-top: 1px solid var(--line);
}

.demo-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 0;
  color: var(--ink-3);
  font-size: 12px;
  letter-spacing: 0.02em;
  cursor: pointer;
  list-style: none;
}

.demo-head::-webkit-details-marker {
  display: none;
}

.demo-toggle {
  color: var(--ink-3);
  font-size: 12px;
}

.demo[open] .demo-toggle {
  color: var(--pine);
}

.demo-body {
  padding-top: 8px;
}

.demo table {
  width: 100%;
  border-collapse: collapse;
  color: var(--ink-3);
  font-size: 12px;
}

.demo td {
  padding: 6px 0;
  border-top: 1px solid var(--line-soft);
  vertical-align: top;
  line-height: 1.6;
}

.demo td:first-child {
  width: 96px;
}

.demo code {
  border: 0;
  background: transparent;
  padding: 0;
  color: var(--ink-2);
  font-size: 12px;
}

.panel-foot {
  margin: 24px 0 0;
  color: var(--ink-3);
  font-size: 12px;
  line-height: 1.7;
}

/* ------------------------------------------------------------------ */
/* 响应式                                                             */
/* ------------------------------------------------------------------ */

@media (max-width: 900px) {
  .login-page {
    grid-template-columns: 1fr;
  }

  .login-aside {
    padding: 30px 28px 26px;
    border-right: 0;
    border-bottom: 1px solid var(--line);
  }

  .aside-main {
    padding: 34px 0 28px;
  }

  .aside-main h1 {
    font-size: 32px;
  }

  .aside-index,
  .aside-foot {
    display: none;
  }

  .login-panel {
    padding: 36px 28px 48px;
  }
}

@media (max-width: 560px) {
  .login-aside {
    padding: 22px 20px 20px;
    background: var(--paper);
    border-bottom: 0;
  }

  .aside-main {
    padding: 24px 0 4px;
  }

  .aside-main h1 {
    font-size: 26px;
    line-height: 1.4;
  }

  .aside-main p {
    display: none;
  }

  .login-panel {
    align-items: flex-start;
    padding: 16px 16px 32px;
  }

  .login-inner {
    padding: 24px;
  }

  .panel-head h2 {
    font-size: 26px;
  }
}
</style>
