import { getToken } from './http'
import { newTraceId } from '@/utils/trace'

/**
 * 消费 `POST /api/ai/chat` 的 SSE 流。
 *
 * **为什么不用 `EventSource`**：它只支持 GET，而这个接口要 POST 一个 JSON body
 * 并带 `Authorization` 头。所以只能用 `fetch` + `ReadableStream` 自己解析 SSE 帧。
 *
 * 事件类型见 `docs/项目二_Java后端接口与工程结构规划.md` 3.6 节：
 *
 * | event       | data                                                |
 * |-------------|-----------------------------------------------------|
 * | `start`     | `{ sessionId, messageId, traceId }`                 |
 * | `stage`     | `{ stage, text }` 过程提示                          |
 * | `retrieval` | `{ segments: [...] }` 召回片段                      |
 * | `delta`     | `{ text }` 答案增量，逐字                       |
 * | `citation`  | `{ citations: [...] }` 引用（在 delta 之后才发）    |
 * | `done`      | `{ messageId, latencyMs, rejected, finishReason }`  |
 * | `error`     | `{ code, message }` 错误结束，已输出的内容要保留     |
 *
 * @param {object} payload 请求体 { sessionId, question, kbIds, topK, retrievalMode, enableRerank }
 * @param {object} handlers onStart / onStage / onRetrieval / onDelta / onCitation / onDone / onError
 * @returns {Promise<string>} 本次请求使用的 traceId（出错时拿它对日志）
 */
export async function chatStream(payload, handlers = {}) {
  const traceId = newTraceId()
  const token = getToken()

  const response = await fetch('/api/ai/chat', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      'X-Trace-Id': traceId,
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify(payload),
    signal: handlers.signal,
  })

  if (!response.ok) {
    const raw = await response.text().catch(() => '')
    // 后端失败时也发统一返回体 { code, message, traceId }，能解析就用它的中文文案；
    // 解析不了（网关的 HTML 错误页、空 body）就退回原始文本片段。
    // status / code 挂到 error 上，调用方才能按状态判断，而不是去 match 一个字符串
    // ——2026-10-11 之前 ChatView 就是靠 message.includes('404') 判的，太脆。
    let body = null
    try {
      body = JSON.parse(raw)
    } catch {
      /* 不是 JSON，保持 null */
    }
    throw Object.assign(new Error(`问答流建立失败：HTTP ${response.status}`), {
      status: response.status,
      code: body?.code,
      displayMessage: body?.message || `问答流建立失败：HTTP ${response.status}`,
      traceId: body?.traceId || traceId,
      detail: (body ? JSON.stringify(body) : raw).slice(0, 300),
    })
  }

  // ★ HTTP 200 不等于"这就是一条流"。业务码 40006（没配 API Key / 密文解不开）
  //   按全项目约定 httpStatus 是 200，body 是 JSON，**不是** SSE。
  //   不判 Content-Type 的后果不是报错，而是**界面静默空白**：一坨 JSON 里没有空行、
  //   没有 `event:` 行，循环会把整段塞进 buffer，最后一帧都派发不出来，
  //   于是用户点了发送、转圈结束、什么也没有。这类"错了不报错"必须在这里挡掉。
  const contentType = response.headers.get('content-type') || ''
  if (!contentType.includes('text/event-stream')) {
    const raw = await response.text().catch(() => '')
    let body = null
    try {
      body = JSON.parse(raw)
    } catch {
      /* 不是 JSON（比如 nginx 的 HTML），保持 null */
    }
    throw Object.assign(new Error('问答接口没有返回事件流'), {
      status: response.status,
      code: body?.code,
      displayMessage: body?.message || raw.slice(0, 200) || '问答接口没有返回事件流',
      traceId: body?.traceId || traceId,
      contentType,
      detail: (body ? JSON.stringify(body) : raw).slice(0, 300),
    })
  }
  if (!response.body) {
    throw Object.assign(new Error('当前浏览器不支持流式读取响应'), { traceId })
  }

  const reader = response.body.getReader()
  const decoder = new TextDecoder('utf-8')

  let buffer = ''
  let eventName = 'message'
  let dataLines = []

  const dispatch = () => {
    if (dataLines.length === 0) {
      eventName = 'message'
      return
    }
    const raw = dataLines.join('\n')
    let data
    try {
      data = JSON.parse(raw)
    } catch {
      // 后端理论上只发 JSON；发不出就原样给出去，别静默丢掉
      data = raw
    }

    switch (eventName) {
      case 'start':
        handlers.onStart?.(data)
        break
      case 'stage':
        handlers.onStage?.(data)
        break
      case 'retrieval':
        handlers.onRetrieval?.(data)
        break
      case 'delta':
        handlers.onDelta?.(data)
        break
      case 'citation':
        handlers.onCitation?.(data)
        break
      case 'done':
        handlers.onDone?.(data)
        break
      case 'error':
        handlers.onError?.(data)
        break
      default:
        // 未知事件不抛错：后端将来加事件类型时前端不该整个挂掉
        handlers.onUnknown?.(eventName, data)
    }

    eventName = 'message'
    dataLines = []
  }

  for (;;) {
    const { done, value } = await reader.read()
    if (done) break

    buffer += decoder.decode(value, { stream: true })

    let newlineAt
    while ((newlineAt = buffer.indexOf('\n')) >= 0) {
      let line = buffer.slice(0, newlineAt)
      buffer = buffer.slice(newlineAt + 1)

      if (line.endsWith('\r')) line = line.slice(0, -1)

      // 空行 = 一条事件结束
      if (line === '') {
        dispatch()
        continue
      }
      // 以冒号开头的是注释（常用于心跳保活），忽略
      if (line.startsWith(':')) continue

      const colonAt = line.indexOf(':')
      const field = colonAt === -1 ? line : line.slice(0, colonAt)
      let fieldValue = colonAt === -1 ? '' : line.slice(colonAt + 1)
      if (fieldValue.startsWith(' ')) fieldValue = fieldValue.slice(1)

      if (field === 'event') eventName = fieldValue
      else if (field === 'data') dataLines.push(fieldValue)
      // id / retry 本项目暂不使用
    }
  }

  // 流被服务端关闭时，最后一条事件可能没有以空行收尾
  dispatch()

  return traceId
}
