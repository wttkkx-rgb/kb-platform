<script setup>
import { computed } from 'vue'
import { useUserStore } from '@/stores/user'

defineProps({
  title: { type: String, required: true },
  pageTitle: { type: String, default: '' },
  reason: { type: String, required: true },
  hint: { type: String, default: '如需开通权限，请联系知识库管理员。' },
})

const currentUser = useUserStore()
const roleList = computed(() => (currentUser.roles?.length ? currentUser.roles : ['普通用户']))

function roleDisplay(code) {
  if (code === 'KB_ADMIN') return '知识库管理员'
  if (code === 'USER') return '普通用户'
  return code
}
</script>

<template>
  <div class="no-perm-wrap">
    <h1 v-if="pageTitle" class="page-title">{{ pageTitle }}</h1>
    <div class="no-perm">
      <div class="no-perm-head">
        <div>
          <p class="no-perm-title">{{ title }}</p>
          <p class="no-perm-reason">
            {{ reason }}（需要<b>知识库管理员（KB_ADMIN）</b>权限）。
          </p>
        </div>
      </div>

      <div class="no-perm-foot">
        <p class="role-row">
          当前账号的角色：
          <el-tag
            v-for="r in roleList"
            :key="r"
            size="small"
            effect="plain"
            style="margin-right: 6px"
          >{{ roleDisplay(r) }}</el-tag>
        </p>
        <p class="muted">{{ hint }}</p>
      </div>
    </div>
  </div>
</template>

<style scoped>
.page-title {
  margin: 0 0 18px;
  color: var(--ink);
  font-family: var(--font-ui);
  font-size: 24px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -0.02em;
}

.no-perm {
  max-width: 720px;
  padding: 24px 26px;
  border: 1px solid var(--line);
  border-radius: var(--radius-surface);
  background: var(--surface);
  box-shadow: var(--shadow-card);
}

.no-perm-head {
  display: block;
}

.no-perm-title {
  margin: 0 0 6px;
  color: var(--ink);
  font-family: var(--font-display);
  font-size: 18px;
  font-weight: 600;
}

.no-perm-reason {
  margin: 0;
  color: var(--ink-2);
  font-size: 13.5px;
  line-height: 1.75;
}

.no-perm-foot {
  margin-top: 18px;
  padding-top: 14px;
  border-top: 1px solid var(--line-soft);
}

.no-perm-foot p {
  margin: 5px 0;
  color: var(--ink-2);
  font-size: 13px;
  line-height: 1.75;
}

.role-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 0;
}

.no-perm .muted {
  color: var(--ink-3);
  font-size: 12.5px;
}

@media (max-width: 640px) {
  .page-title {
    font-size: 25px;
  }

  .no-perm {
    padding: 18px 16px;
  }
}
</style>
