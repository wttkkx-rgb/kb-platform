<script setup>
import { computed, onBeforeUnmount, reactive, ref } from 'vue'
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
const activeDemo = ref('')
const justFilled = ref(false)
let fillTimer = null

const WORKSPACE_PILLARS = [
  {
    title: '按部门与角色隔离可见范围',
    detail: '公开库全员可读，私有库严格限定授权成员，未授权资料不参与检索。',
  },
  {
    title: '结论附带来源与原文核对',
    detail: '支持按引用跳转原文段落与下载源文件，依据不足时明确提示。',
  },
  {
    title: '统一管理问答模型接入',
    detail: '管理员维护平台对话模型配置，员工无需单独设置密钥即可直接提问。',
  },
]

const DEMO_ACCOUNTS = [
  {
    username: 'admin',
    label: '管理员',
    roleHint: '全权限 · 系统管理与模型设置',
  },
  {
    username: 'zhangsan',
    label: '技术部',
    roleHint: '技术部员工 · 部门与公开库',
  },
  {
    username: 'lisi',
    label: '人资部',
    roleHint: '人资部员工 · 制度与公开库',
  },
]

const activeAccountInfo = computed(() =>
  DEMO_ACCOUNTS.find((item) => item.username === activeDemo.value) || null,
)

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

function fillDemo(username, password) {
  form.username = username
  form.password = password
  activeDemo.value = username
  failReason.value = ''
  formRef.value?.clearValidate()
  justFilled.value = false
  if (fillTimer) clearTimeout(fillTimer)
  requestAnimationFrame(() => {
    justFilled.value = true
    fillTimer = setTimeout(() => {
      justFilled.value = false
    }, 650)
  })
}

onBeforeUnmount(() => {
  if (fillTimer) clearTimeout(fillTimer)
})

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
    <div class="login-shell">
      <aside class="login-showcase">
        <div class="brand-lockup">
          <span class="brand-gem" aria-hidden="true">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round">
              <path d="M4 19.5v-15A2.5 2.5 0 0 1 6.5 2H20v20H6.5a2.5 2.5 0 0 1 0-5H20" />
              <path d="M9 7.5h6M9 11.5h4" />
            </svg>
          </span>
          <div class="brand-text">
            <strong>企业知识库</strong>
            <small>{{ demoMode ? '项目演示空间' : '智能知识协作空间' }}</small>
          </div>
        </div>

        <div class="showcase-intro">
          <h1 v-if="demoMode">用示例资料提问，查看回答与出处。</h1>
          <h1 v-else>把公司知道的事，放进找得到的空间。</h1>
          <p v-if="demoMode">
            体验知识库问答与原文预览，支持按引用核对出处与下载原件。
          </p>
          <p v-else>
            制度、手册与项目资料统一沉淀，只展示你有权访问的知识范围。
          </p>
        </div>

        <ul v-if="!demoMode" class="showcase-pillars" aria-label="核心能力">
          <li v-for="item in WORKSPACE_PILLARS" :key="item.title" class="showcase-pillar">
            <strong>{{ item.title }}</strong>
            <span>{{ item.detail }}</span>
          </li>
        </ul>

        <p v-else class="showcase-facts">
          按部门与角色隔离可见范围 · 支持原文在线预览下载 · 每条结论均可追溯来源
        </p>
      </aside>

      <main class="login-panel">
        <div class="panel-head">
          <h2>登录</h2>
          <p>{{ demoMode ? '使用演示账号进入示例知识空间' : '输入内部账号进入智能工作台' }}</p>
        </div>

        <el-form
          ref="formRef"
          :model="form"
          :rules="rules"
          label-position="top"
          :hide-required-asterisk="true"
          class="login-form"
          :class="{ 'is-just-filled': justFilled }"
          @submit.prevent
        >
          <el-form-item label="账号" prop="username">
            <el-input
              v-model="form.username"
              placeholder="请输入用户名"
              autocomplete="username"
              prefix-icon="User"
              clearable
            />
          </el-form-item>
          <el-form-item label="密码" prop="password">
            <el-input
              v-model="form.password"
              type="password"
              placeholder="请输入密码"
              show-password
              autocomplete="current-password"
              prefix-icon="Lock"
              @keyup.enter="onSubmit"
            />
          </el-form-item>

          <Transition name="glass-fade">
            <div v-if="failReason" class="fail" role="alert">
              <el-icon aria-hidden="true"><WarningFilled /></el-icon>
              <div class="fail-copy">
                <strong>登录失败</strong>
                <span>{{ failReason }}</span>
              </div>
            </div>
          </Transition>

          <el-button
            type="primary"
            class="submit"
            :loading="user.loading"
            @click="onSubmit"
          >
            <span>{{ user.loading ? '正在验证身份…' : '登录工作台' }}</span>
            <el-icon v-if="!user.loading" class="submit-arrow" aria-hidden="true"><ArrowRight /></el-icon>
          </el-button>
        </el-form>

        <section v-if="!demoMode" class="demo-dock" aria-label="演示账号快捷填入">
          <div class="demo-dock-head">
            <span class="demo-dock-title">体验账号</span>
            <span class="demo-dock-pwd">默认密码 <code>admin123456</code></span>
          </div>

          <div class="demo-segments" role="group" aria-label="选择演示账号一键填入">
            <button
              v-for="item in DEMO_ACCOUNTS"
              :key="item.username"
              type="button"
              class="demo-seg"
              :class="{ 'is-picked': activeDemo === item.username }"
              @click="fillDemo(item.username, 'admin123456')"
            >
              <span>{{ item.label }}</span>
              <code>{{ item.username }}</code>
            </button>
          </div>

          <p v-if="activeAccountInfo" class="demo-status">
            <el-icon class="demo-check" aria-hidden="true"><CircleCheckFilled /></el-icon>
            <span>已填入 {{ activeAccountInfo.username }}（{{ activeAccountInfo.roleHint }}）</span>
          </p>
        </section>

        <p v-else class="panel-foot">
          演示账号：<code>demo</code>，密码请向演示者获取。
        </p>

        <p class="panel-foot">
          {{ demoMode ? '遇到账号问题，请联系演示者。' : '遇到账号或权限问题，请联系知识库管理员。' }}
        </p>
      </main>
    </div>
  </div>
</template>

<style scoped>
.login-page {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 100dvh;
  padding: 28px 24px;
  background: var(--paper);
}

/* 居中实底建筑双栏工作台 */
.login-shell {
  display: grid;
  grid-template-columns: minmax(0, 1.04fr) minmax(0, 0.96fr);
  width: 100%;
  max-width: 960px;
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  overflow: hidden;
  background: var(--surface);
  box-shadow: var(--shadow-dialog);
}

/* ------------------------------------------------------------------ */
/* 左：产品实景说明区                                                  */
/* ------------------------------------------------------------------ */

.login-showcase {
  display: flex;
  flex-direction: column;
  padding: 36px 34px 30px;
  border-right: 1px solid var(--line);
  background: var(--paper-soft);
}

.brand-lockup {
  display: flex;
  align-items: center;
  gap: 12px;
}

.brand-gem {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 40px;
  height: 40px;
  padding: 8px;
  border-radius: var(--radius);
  background: var(--obsidian);
  color: #ffffff;
}

.brand-gem svg {
  width: 100%;
  height: 100%;
}

.brand-text {
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.brand-text strong {
  color: var(--ink);
  font-size: 17px;
  font-weight: 700;
  letter-spacing: -0.02em;
}

.brand-text small {
  color: var(--ink-3);
  font-size: 13px;
}

.showcase-intro {
  margin-top: 24px;
}

.showcase-intro h1 {
  margin: 0;
  color: var(--ink);
  font-size: 24px;
  font-weight: 600;
  line-height: 1.32;
  letter-spacing: -0.025em;
}

.showcase-intro p {
  margin: 10px 0 0;
  color: var(--ink-2);
  font-size: 14px;
  line-height: 1.65;
}

/* 纯排版细线要点列表（无模拟假界面卡片） */
.showcase-pillars {
  margin: auto 0 0;
  padding: 20px 0 0;
  border-top: 1px solid var(--line);
  list-style: none;
}

.showcase-pillar {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 14px 0;
}

.showcase-pillar + .showcase-pillar {
  border-top: 1px solid var(--line-soft);
}

.showcase-pillar strong {
  color: var(--ink);
  font-size: 14px;
  font-weight: 600;
  line-height: 1.4;
}

.showcase-pillar span {
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.6;
}

.showcase-facts {
  margin: auto 0 0;
  padding-top: 20px;
  color: var(--ink-3);
  font-size: 13px;
  line-height: 1.6;
}

.glass-fade-enter-active,
.glass-fade-leave-active {
  transition: opacity 0.16s var(--ease-out-expo), transform 0.16s var(--ease-out-expo);
}

.glass-fade-enter-from {
  opacity: 0;
  transform: translateY(4px);
}

.glass-fade-leave-to {
  opacity: 0;
  transform: translateY(-4px);
}

/* ------------------------------------------------------------------ */
/* 右：登录表单                                                        */
/* ------------------------------------------------------------------ */

.login-panel {
  display: flex;
  flex-direction: column;
  justify-content: center;
  padding: 36px 38px 30px;
  background: var(--surface);
}

.panel-head {
  margin-bottom: 20px;
}

.panel-head h2 {
  margin: 0;
  color: var(--ink);
  font-size: 26px;
  font-weight: 600;
  letter-spacing: -0.02em;
}

.panel-head p {
  margin: 5px 0 0;
  color: var(--ink-3);
  font-size: 13px;
}

.login-form :deep(.el-form-item) {
  margin-bottom: 16px;
}

.login-form :deep(.el-form-item__label) {
  margin-bottom: 6px;
  color: var(--ink-2);
  font-size: 12.5px;
  font-weight: 600;
  transition: color 0.15s ease;
}

.login-form :deep(.el-form-item:focus-within .el-form-item__label) {
  color: var(--pine);
}

@keyframes fill-flash {
  0% {
    box-shadow: inset 0 0 0 1.5px var(--pine), 0 0 0 3px var(--pine-glow);
  }
  100% {
    box-shadow: inset 0 0 0 1px var(--line);
  }
}

.login-form.is-just-filled :deep(.el-input__wrapper) {
  animation: fill-flash 0.65s var(--ease-out-expo);
}

.login-form :deep(.el-input__wrapper) {
  padding: 3px 12px;
  border-radius: 12px;
  background: var(--paper-soft);
}

.login-form :deep(.el-input__wrapper.is-focus) {
  background: var(--surface-strong);
}

.login-form :deep(.el-input__inner) {
  height: 38px;
  font-size: 14px;
}

.fail {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin: 0 0 14px;
  padding: 10px 12px;
  border: 1px solid var(--danger-border);
  border-radius: 11px;
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 12px;
  line-height: 1.55;
}

.fail .el-icon {
  flex: none;
  margin-top: 2px;
  font-size: 15px;
}

.fail-copy {
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.submit {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  width: 100%;
  height: 45px;
  margin-top: 4px;
  border-radius: 12px;
  font-size: 14.5px;
  font-weight: 600;
  letter-spacing: 0.03em;
}

.submit-arrow {
  transition: transform 0.16s var(--ease-out-expo);
}

.submit:not(.is-disabled):hover .submit-arrow {
  transform: translateX(3px);
}

.submit-hint {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  margin: 10px 0 0;
  color: var(--ink-3);
  font-size: 12px;
}

/* 一键切换体验角色（细线分段栏，无嵌套外框） */
.demo-dock {
  margin-top: 22px;
  padding: 18px 0 0;
  border-top: 1px solid var(--line);
}

.demo-dock-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.demo-dock-title {
  color: var(--ink-2);
  font-size: 13px;
  font-weight: 600;
}

.demo-dock-pwd {
  color: var(--ink-3);
  font-size: 12.5px;
}

.demo-dock-pwd code {
  padding: 1px 6px;
  font-size: 12px;
  background: var(--paper-soft);
}

.demo-segments {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 1px;
  margin-top: 10px;
  border: 1px solid var(--line);
  border-radius: var(--radius);
  background: var(--line);
  overflow: hidden;
}

.demo-seg {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 2px;
  padding: 9px 6px;
  border: 0;
  background: var(--surface);
  color: var(--ink);
  font: inherit;
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease;
}

.demo-seg span {
  font-size: 13px;
  font-weight: 600;
}

.demo-seg code {
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--ink-3);
  font-size: 12px;
}

.demo-seg:hover {
  background: var(--paper-soft);
}

.demo-seg.is-picked {
  background: var(--obsidian);
  color: #ffffff;
}

.demo-seg.is-picked code {
  color: rgba(255, 255, 255, 0.88);
}

.demo-status {
  display: flex;
  align-items: center;
  gap: 5px;
  margin: 10px 0 0;
  color: var(--ink-3);
  font-size: 12.5px;
  line-height: 1.45;
}

.demo-check {
  flex: none;
  color: var(--emerald);
  font-size: 14px;
}

.panel-foot {
  margin: 14px 0 0;
  color: var(--ink-3);
  font-size: 12.5px;
  line-height: 1.6;
  text-align: center;
}

/* ------------------------------------------------------------------ */
/* 响应式                                                             */
/* ------------------------------------------------------------------ */

@media (max-width: 920px) {
  .login-page {
    padding: 20px 16px;
  }

  .login-shell {
    grid-template-columns: 1fr;
    max-width: 480px;
  }

  .login-showcase {
    padding: 24px 24px 20px;
    border-right: 0;
    border-bottom: 1px solid var(--line);
  }

  .showcase-intro {
    margin-top: 16px;
  }

  .showcase-intro h1 {
    font-size: 22px;
  }

  .showcase-pillars,
  .showcase-facts {
    display: none;
  }

  .login-panel {
    padding: 26px 24px 24px;
  }
}

@media (max-width: 520px) {
  .login-page {
    padding: 14px 12px;
  }

  .login-showcase {
    padding: 20px 18px 16px;
  }

  .showcase-intro p {
    display: none;
  }

  .login-panel {
    padding: 22px 18px;
  }

  .demo-segments {
    grid-template-columns: 1fr;
  }
}
</style>
