// 后端接口封装

export async function getJson(url) {
  const r = await fetch(url)
  if (!r.ok) throw new Error(`${url} → ${r.status}`)
  return r.json()
}

export async function sendJson(url, method, body) {
  const r = await fetch(url, {
    method,
    headers: { 'Content-Type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined
  })
  if (!r.ok) throw new Error(`${url} → ${r.status}`)
  const text = await r.text()
  return text ? JSON.parse(text) : null
}

/**
 * 调用 POST /api/chat 并解析 SSE 流。
 * 浏览器自带的 EventSource 只支持 GET，所以这里用 fetch + ReadableStream 手动解析：
 * SSE 的格式是若干行 "data: ..."，事件之间用空行分隔。
 */
export async function streamChat(sessionId, message, onEvent) {
  const resp = await fetch('/api/chat', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify({ sessionId, message })
  })
  if (!resp.ok || !resp.body) throw new Error(`请求失败：${resp.status}`)

  const reader = resp.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''
  for (;;) {
    const { value, done } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    let idx
    while ((idx = buffer.search(/\r?\n\r?\n/)) >= 0) {
      const raw = buffer.slice(0, idx)
      buffer = buffer.slice(idx).replace(/^\r?\n\r?\n/, '')
      const data = raw
        .split(/\r?\n/)
        .filter((l) => l.startsWith('data:'))
        .map((l) => l.slice(5).replace(/^ /, ''))
        .join('\n')
      if (data) onEvent(JSON.parse(data))
    }
  }
}
