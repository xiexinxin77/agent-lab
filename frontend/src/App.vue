<script setup>
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { chatApi, memoryApi, metaApi, sessionApi } from './api'
import AgentTrace from './components/AgentTrace.vue'
import AnswerView from './components/AnswerView.vue'

const SESSION_STORAGE_KEY = 'askdata.sessionId'

function createSessionId() {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return 's-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10)
}

function readStoredSessionId() {
  try {
    return localStorage.getItem(SESSION_STORAGE_KEY) || ''
  } catch {
    return ''
  }
}

function saveStoredSessionId(id) {
  try {
    localStorage.setItem(SESSION_STORAGE_KEY, id)
  } catch {
    // 隐私模式等场景忽略本地存储写入失败
  }
}

const initialSessionId = readStoredSessionId() || createSessionId()
saveStoredSessionId(initialSessionId)

const sessionId = ref(initialSessionId)
const sessions = ref([])          // [{ id, title, updatedAt }]
const loadingSession = ref(false)
const messages = ref([])          // { role: 'user', text } | { role: 'assistant', events, charts, answer, running, live }
const input = ref('')
const busy = ref(false)
const config = ref(null)
const tables = ref([])
const memories = ref([])
const newMemory = reactive({ content: '', keywords: '' })
const chatEl = ref(null)
let loadSeq = 0

const currentSession = computed(() => sessions.value.find((s) => s.id === sessionId.value) || null)

const examples = [
  '生成一份最近 6 个月的销售报表',
  '最近 30 天的 GMV 是多少？',
  '近 12 个月各品类 GMV 趋势图',
  '上个月各品类的毛利率，按从高到低排',
  '哪个大区的金卡客户客单价最高？',
  '以后金额都用万元展示，保留两位小数'
]

async function loadSidebar() {
  try {
    const [cfg, tbls, mems] = await Promise.all([
      metaApi.getConfig(),
      metaApi.getTables(),
      memoryApi.list()
    ])
    config.value = cfg
    tables.value = tbls
    memories.value = mems
  } catch (e) {
    config.value = { error: '连不上后端：' + e.message }
  }
  await loadSessions()
}

async function loadSessions() {
  try {
    sessions.value = await sessionApi.list()
  } catch {
    // 历史列表拉取失败不影响当前对话
  }
}

async function loadSessionDetail(id, { silentOnError = false } = {}) {
  const seq = ++loadSeq
  loadingSession.value = true
  try {
    const detail = await sessionApi.detail(id)
    if (seq !== loadSeq) return
    const restored = []
    for (const turn of detail?.turns || []) {
      restored.push({ role: 'user', text: turn.question })
      const reply = reactive({ role: 'assistant', events: [], charts: [], answer: '', running: false, live: false })
      for (const ev of turn.events || []) {
        applyAgentEvent(reply, ev)
      }
      if (!reply.answer && turn.answer) {
        reply.answer = turn.answer
      }
      restored.push(reply)
    }
    messages.value = restored
    scrollToBottom()
  } catch (e) {
    if (seq !== loadSeq) return
    messages.value = []
    if (!silentOnError) {
      messages.value.push({
        role: 'assistant',
        events: [{ type: 'error', message: '加载历史会话失败：' + e.message }],
        charts: [],
        answer: '',
        running: false,
        live: true
      })
    }
  } finally {
    if (seq === loadSeq) loadingSession.value = false
  }
}

async function selectSession(id) {
  if (busy.value || !id) return
  sessionId.value = id
  saveStoredSessionId(id)
  await loadSessionDetail(id)
}

async function send(text) {
  const q = (text ?? input.value).trim()
  if (!q || busy.value) return
  input.value = ''
  busy.value = true
  messages.value.push({ role: 'user', text: q })
  const reply = reactive({ role: 'assistant', events: [], charts: [], answer: '', running: true, live: true })
  messages.value.push(reply)
  scrollToBottom()
  try {
    await chatApi.stream(sessionId.value, q, (ev) => {
      applyAgentEvent(reply, ev)
      if (ev.type === 'tool_result' && ev.name === 'save_memory') loadMemories()
      scrollToBottom()
    })
  } catch (e) {
    reply.events.push({ type: 'error', message: e.message })
  } finally {
    reply.running = false
    busy.value = false
    loadMemories()   // 刷新记忆的命中次数
    loadSessions()   // 刷新侧边栏历史会话列表与排序
  }
}

/**
 * 处理一条事件（实时流与历史回放共用）。流式片段的规则：
 *   reasoning_delta → 拼到当前这一步的“思考过程”里，随后到达的完整 reasoning 只用来校正
 *   content_delta   → 先当作回答逐字显示；如果这一步最后是工具调用（收到 text），
 *                     这段话挪进执行过程；收到 answer 时用完整内容覆盖
 */
function applyAgentEvent(reply, ev) {
  const last = reply.events[reply.events.length - 1]
  if (ev.type === 'reasoning_delta') {
    if (last?.type === 'reasoning' && last.streaming && last.step === ev.step) last.content += ev.delta
    else reply.events.push({ type: 'reasoning', step: ev.step, content: ev.delta, streaming: true })
  } else if (ev.type === 'reasoning') {
    if (last?.type === 'reasoning' && last.streaming && last.step === ev.step) {
      last.content = ev.content
      last.streaming = false
    } else reply.events.push(ev)
  } else if (ev.type === 'content_delta') {
    reply.answer += ev.delta
  } else if (ev.type === 'text') {
    reply.answer = ''
    reply.events.push(ev)
  } else if (ev.type === 'answer') {
    reply.answer = ev.content ?? ''
  } else {
    reply.events.push(ev)
  }
  if (ev.type === 'tool_result' && ev.name === 'render_chart' && !ev.error && ev.data) {
    reply.charts.push(ev.data)
  }
}

async function loadMemories() {
  try {
    memories.value = await memoryApi.list()
  } catch {
    // 忽略次要刷新异常
  }
}

async function addMemory() {
  if (!newMemory.content.trim()) return
  await memoryApi.create({ category: 'glossary', content: newMemory.content, keywords: newMemory.keywords })
  newMemory.content = ''
  newMemory.keywords = ''
  loadMemories()
}

async function deleteMemory(id) {
  await memoryApi.remove(id)
  loadMemories()
}

function newChat() {
  if (busy.value) return
  loadSeq++
  const id = createSessionId()
  sessionId.value = id
  saveStoredSessionId(id)
  messages.value = []
}

function formatTime(ts) {
  if (!ts) return ''
  const d = new Date(ts)
  if (Number.isNaN(d.getTime())) return ''
  const pad = (n) => String(n).padStart(2, '0')
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

/** 只打印这一条回答（浏览器的打印对话框里可以“另存为 PDF”） */
function exportAnswer(e) {
  const bubble = e.target.closest('.bubble')
  bubble.classList.add('print-target')
  document.body.classList.add('printing')
  window.addEventListener('afterprint', () => {
    bubble.classList.remove('print-target')
    document.body.classList.remove('printing')
  }, { once: true })
  window.print()
}

function onKeydown(e) {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault()
    send()
  }
}

function scrollToBottom() {
  nextTick(() => chatEl.value?.scrollTo({ top: chatEl.value.scrollHeight }))
}

onMounted(async () => {
  await loadSidebar()
  if (sessions.value.some((s) => s.id === sessionId.value)) {
    await loadSessionDetail(sessionId.value, { silentOnError: true })
  }
})
</script>

<template>
  <div class="layout">
    <aside class="sidebar">
      <h1>问数助手</h1>

      <section v-if="config">
        <div v-if="config.error" class="error">{{ config.error }}</div>
        <template v-else>
          <div class="kv"><span>模型</span><b>{{ config.model }}</b></div>
          <div class="kv"><span>接口</span><b class="ellipsis">{{ config.baseUrl }}</b></div>
          <div class="kv"><span>数据库</span><b class="ellipsis">{{ config.dialect }}</b></div>
          <div v-if="!config.apiKeyConfigured" class="error small">
            未配置 API Key，请设置环境变量 LLM_API_KEY 后重启后端
          </div>
        </template>
      </section>

      <section class="sessions">
        <h2>历史会话 <span class="muted">({{ sessions.length }})</span></h2>
        <div v-if="!sessions.length" class="muted small">暂无历史会话</div>
        <ul v-else>
          <li
            v-for="s in sessions"
            :key="s.id"
            :class="{ active: s.id === sessionId, disabled: busy }"
            :title="s.title || s.id"
            @click="selectSession(s.id)"
          >
            <span class="session-title ellipsis">{{ s.title || s.id }}</span>
            <span v-if="s.updatedAt" class="session-time muted">{{ formatTime(s.updatedAt) }}</span>
          </li>
        </ul>
      </section>

      <section>
        <h2>数据表</h2>
        <ul class="tables">
          <li v-for="t in tables" :key="t.table"><code>{{ t.table }}</code> <span class="muted">{{ t.comment }}</span></li>
        </ul>
      </section>

      <section class="memories">
        <h2>长期记忆 <span class="muted">({{ memories.length }})</span></h2>
        <ul>
          <li v-for="m in memories" :key="m.id">
            <span class="tag">{{ m.category }}</span>
            {{ m.content }}
            <span class="muted small">命中 {{ m.hitCount }} 次</span>
            <button class="link" title="删除" @click="deleteMemory(m.id)">✕</button>
          </li>
        </ul>
        <div class="add-memory">
          <textarea v-model="newMemory.content" rows="2" placeholder="手动添加业务口径，例如：活跃用户指近 30 天有下单的客户" />
          <input v-model="newMemory.keywords" placeholder="关键词，逗号分隔" />
          <button @click="addMemory">添加</button>
        </div>
      </section>
    </aside>

    <main class="main">
      <header class="topbar">
        <span class="muted ellipsis" :title="sessionId">
          {{ currentSession?.title || '新对话' }}
          <span class="small">({{ sessionId.slice(0, 8) }})</span>
        </span>
        <button :disabled="busy" @click="newChat">新对话</button>
      </header>

      <div ref="chatEl" class="chat">
        <div v-if="loadingSession" class="empty muted">正在加载历史会话…</div>
        <div v-else-if="!messages.length" class="empty">
          <p>用自然语言提问，我会自己查表结构、写 SQL、执行并回答。</p>
          <div class="examples">
            <button v-for="e in examples" :key="e" @click="send(e)">{{ e }}</button>
          </div>
        </div>

        <template v-for="(m, i) in messages" :key="i">
          <div v-if="m.role === 'user'" class="bubble user">{{ m.text }}</div>
          <div v-else class="bubble assistant">
            <AgentTrace v-if="m.events.length || m.running" :events="m.events" :running="m.running" :default-open="m.live !== false" />
            <AnswerView v-if="m.answer || m.charts.length" class="answer" :answer="m.answer" :charts="m.charts" />
            <div v-if="m.answer && !m.running" class="answer-actions">
              <button class="link" @click="exportAnswer">导出 PDF</button>
            </div>
          </div>
        </template>
      </div>

      <footer class="composer">
        <textarea
          v-model="input"
          rows="2"
          placeholder="问点什么…（Enter 发送，Shift+Enter 换行）"
          :disabled="busy"
          @keydown="onKeydown"
        />
        <button class="primary" :disabled="busy || !input.trim()" @click="send()">发送</button>
      </footer>
    </main>
  </div>
</template>
