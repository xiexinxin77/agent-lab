import { http, streamPost } from './http'

/** 基础配置与元数据接口 */
export const metaApi = {
  getConfig: () => http.get('/config'),
  getTables: () => http.get('/tables'),
  getTools: () => http.get('/tools')
}

/** 长期记忆接口 */
export const memoryApi = {
  list: () => http.get('/memories'),
  create: (payload) => http.post('/memories', payload),
  remove: (id) => http.delete(`/memories/${id}`)
}

/** 会话持久化接口 */
export const sessionApi = {
  list: () => http.get('/sessions'),
  detail: (id) => http.get(`/sessions/${encodeURIComponent(id)}`)
}

/** 对话流式接口 */
export const chatApi = {
  stream: (sessionId, message, onEvent, signal) =>
    streamPost('/chat', { sessionId, message }, onEvent, signal)
}
