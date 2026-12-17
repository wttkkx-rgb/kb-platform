import { onBeforeUnmount, onMounted, ref } from 'vue'

/**
 * `2026-10-19T00:32:58.164+08:00` → `2026-10-19 00:32:58`。
 * 不做跨时区换算，直接保留服务端本地时间格式。
 */
export function formatTime(iso) {
  if (!iso) return '—'
  const s = String(iso)
  const i = s.indexOf('T')
  return i > 0 ? `${s.slice(0, i)} ${s.slice(i + 1, i + 9)}` : s
}

/** 响应式窄屏检测（默认 640px），用于控制表格固定列等 JS 侧适配。 */
export function useNarrowScreen(maxWidth = 640) {
  const isNarrow = ref(
    typeof window !== 'undefined' && typeof window.matchMedia === 'function'
      ? window.matchMedia(`(max-width: ${maxWidth}px)`).matches
      : false,
  )
  let mq = null
  const update = (e) => {
    isNarrow.value = Boolean(e?.matches)
  }

  onMounted(() => {
    if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return
    mq = window.matchMedia(`(max-width: ${maxWidth}px)`)
    isNarrow.value = mq.matches
    if (typeof mq.addEventListener === 'function') mq.addEventListener('change', update)
    else if (typeof mq.addListener === 'function') mq.addListener(update)
  })

  onBeforeUnmount(() => {
    if (!mq) return
    if (typeof mq.removeEventListener === 'function') mq.removeEventListener('change', update)
    else if (typeof mq.removeListener === 'function') mq.removeListener(update)
  })

  return isNarrow
}
