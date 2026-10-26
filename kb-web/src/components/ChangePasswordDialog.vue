<script setup>
import { reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { authApi } from '@/api'
import { useUserStore } from '@/stores/user'

/**
 * 自助改密对话框（后端 `PUT /api/auth/password`）。
 *
 * 放在 components/ 而不是塞进 MainLayout：管理员给**别人**重置密码走的是另一个接口、
 * 另一套入参（不需要原密码，见 views/UserListView.vue 里的对话框），
 * 两者只是长得像，规则完全不同，硬合成一个组件迟早要到处写 if。
 *
 * 这个组件承担一件容易漏的事：**改密成功后要把人送回登录页**。
 * 后端返回 200 的同时已经拉黑了该用户的全部 token（包括这次请求用的那个），
 * 所以不主动清登录态的话，用户会停在一个"看起来还在线、点什么都 401"的页面上。
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
})
const emit = defineEmits(['update:modelValue'])

const router = useRouter()
const user = useUserStore()

const formRef = ref()
const submitting = ref(false)
const form = reactive({ oldPassword: '', newPassword: '', confirmPassword: '' })

const rules = {
  oldPassword: [{ required: true, message: '请输入原密码', trigger: 'blur' }],
  // 原密码不校验最短长度（它只用来比对，后端也没有下限）；下限只约束新密码
  newPassword: [
    { required: true, message: '请输入新密码', trigger: 'blur' },
    { min: 6, max: 64, message: '新密码长度需在 6~64 个字符之间', trigger: 'blur' },
  ],
  confirmPassword: [
    { required: true, message: '请再输入一次新密码', trigger: 'blur' },
    {
      validator: (_rule, value, callback) =>
        value === form.newPassword ? callback() : callback(new Error('两次输入的新密码不一致')),
      trigger: 'blur',
    },
  ],
}

function close() {
  emit('update:modelValue', false)
}

// 每次打开都清空：否则上一次填了一半的密码留在框里，用户再打开时看到几个黑点，
// 既不知道该不该重填，也容易把旧值当新值提交上去。
watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    form.oldPassword = ''
    form.newPassword = ''
    form.confirmPassword = ''
    formRef.value?.clearValidate()
  },
)

async function onSubmit() {
  // validate() 失败时 reject 的是字段校验结果对象（不是 Error），压成 false 即可
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  submitting.value = true
  try {
    await authApi.changePassword({
      oldPassword: form.oldPassword,
      newPassword: form.newPassword,
    })

    close()
    ElMessage.success('密码已修改，请用新密码重新登录')
    // 顺序不能反：先 logout 再提示的话，logout 里的请求会用已作废的 token，
    // 虽然后端幂等（返回 200），但日志里会多一条没必要的 401 噪音。
    await user.logout()
    router.push({ name: 'login' })
  } catch (e) {
    // 改密失败时后端刻意返回业务码 10001 + HTTP 400，**不是** 401 ——
    // 前端把 401 当"登录态失效"会清 token 把人踢回登录页，
    // 那样打错一个原密码字母就被弹出去，体验很差。
    //
    // 而"把原因显示出来"这件事 http.js 已经做了（它拿后端 message 弹的 toast，
    // `displayMessage` 就是那句中文）。这里再弹一次，屏幕上会同时出现**两条
    // 一模一样的红字**（实测确认过同类场景），看起来像撞了两个错误。
    if (!e?.displayMessage) ElMessage.error(e?.message || '修改失败')
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog
    class="pwd-dialog"
    :model-value="modelValue"
    title="修改密码"
    width="440px"
    :close-on-click-modal="false"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <el-alert
      type="warning"
      show-icon
      :closable="false"
      title="改完需要重新登录"
      description="改密成功后，其他设备上的登录状态会同时失效。请用新密码重新登录。"
      style="margin-bottom: 16px"
    />

    <el-form ref="formRef" :model="form" :rules="rules" label-width="90px" @submit.prevent>
      <el-form-item label="原密码" prop="oldPassword">
        <el-input
          v-model="form.oldPassword"
          type="password"
          show-password
          autocomplete="current-password"
          placeholder="当前使用的密码"
        />
      </el-form-item>
      <el-form-item label="新密码" prop="newPassword">
        <el-input
          v-model="form.newPassword"
          type="password"
          show-password
          autocomplete="new-password"
          placeholder="6~64 个字符"
        />
      </el-form-item>
      <el-form-item label="确认新密码" prop="confirmPassword">
        <el-input
          v-model="form.confirmPassword"
          type="password"
          show-password
          autocomplete="new-password"
          placeholder="再输入一次"
        />
      </el-form-item>
    </el-form>

    <template #footer>
      <el-button @click="close">取消</el-button>
      <el-button type="primary" class="pwd-submit" :loading="submitting" @click="onSubmit">
        确定
      </el-button>
    </template>
  </el-dialog>
</template>
