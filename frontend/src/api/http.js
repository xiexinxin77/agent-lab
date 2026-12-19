import axios from 'axios'

const BASE_URL = '/api'

export const http = axios.create({
  baseURL: BASE_URL,
  timeout: 30000
})

http.interceptors.response.use(
  (response) => response.data,
  (error) => {
    const status = error.response?.status
    const detail = error.response?.data?.message || error.message || '请求失败'
    const err = new Error(status ? `${error.config?.url || ''} → ${status}: ${detail}` : detail)
    err.status = status
    return Promise.reject(err)
  }
)

/**
 * POST + SSE 流式读取（标准 REST 接口统一走 axios，流式 POST 用 fetch 读取 ReadableStream）
 */
export async function streamPost(path, body, onEvent, signal) {
  const resp = await fetch(`${BASE_URL}${path}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify(body),
    signal
  })
  if (!resp.ok || !resp.body) {
    throw new Error(`请求失败：${resp.status}`)
  }

  const reader = resp.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''

  const emitRaw = (raw) => {
    const data = raw
      .split(/\r?\n/)
      .filter((line) => line.startsWith('data:'))
      .map((line) => line.slice(5).replace(/^ /, ''))
      .join('\n')
    if (data) onEvent(JSON.parse(data))
  }

  for (;;) {
    const { value, done } = await reader.read()
    if (done) {
      buffer += decoder.decode()
      if (buffer.trim()) emitRaw(buffer)
      break
    }
    buffer += decoder.decode(value, { stream: true })
    let idx
    while ((idx = buffer.search(/\r?\n\r?\n/)) >= 0) {
      const raw = buffer.slice(0, idx)
      buffer = buffer.slice(idx).replace(/^\r?\n\r?\n/, '')
      emitRaw(raw)
    }
  }
}
