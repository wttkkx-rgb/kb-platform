/**
 * traceId 的前端那一半。
 *
 * 后端（kb-java 的 common/trace/TraceIdFilter）对上游传来的 X-Trace-Id 有白名单：
 * 只放行 `[A-Za-z0-9._-]` 且长度 ≤ 64 的字符串，其余一律丢弃并由服务端重新生成。
 * 所以这里生成 **16 位十六进制** —— 合法、够短、且与 Java 侧生成的格式一致，
 * 同一个请求在浏览器、nginx、Java、Python 四处的日志里是同一个值。
 */
export function newTraceId() {
  // crypto.randomUUID 只在安全上下文（https 或 localhost）可用 —— 本地开发满足条件
  if (globalThis.crypto?.randomUUID) {
    return globalThis.crypto.randomUUID().replaceAll('-', '').slice(0, 16)
  }
  // 兜底：时间戳 + 随机数，凑够 16 位
  const raw = Date.now().toString(16) + Math.random().toString(16).slice(2)
  return raw.padEnd(16, '0').slice(0, 16)
}
