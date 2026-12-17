<script setup>
import { nextTick, onMounted, reactive, ref } from 'vue'
import { getJson, sendJson, streamChat } from './api'
import AgentTrace from './components/AgentTrace.vue'
import AnswerView from './components/AnswerView.vue'

const newSessionId = () => 's-' + Math.random().toString(36).slice(2, 10)

const sessionId = ref(newSessionId())
const messages = ref([])          // { role: 'user', text } | { role: 'assistant', events, charts, answer, running }
const input = ref('')
const busy = ref(false)
const config = ref(null)
const tables = ref([])
const memories = ref([])
const newMemory = reactive({ content: '', keywords: '' })
const chatEl = ref(null)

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
    config.value = await getJson('/api/config')
    tables.value = await getJson('/api/tables')
    memories.value = await getJson('/api/memories')
  } catch (e) {
    config.value = { error: '连不上后端：' + e.message }
  }
}

async function send(text) {
  const q = (text ?? input.value).trim()
  if (!q || busy.value) return
  input.value = ''
  busy.value = true
  messages.value.push({ role: 'user', text: q })
  const reply = reactive({ role: 'assistant', events: [], charts: [], answer: '', running: true })
  messages.value.push(reply)
  scrollToBottom()
  try {
    await streamChat(sessionId.value, q, (ev) => {
      onAgentEvent(reply, ev)
      if (ev.type === 'tool_result' && ev.name === 'render_chart' && !ev.error) reply.charts.push(ev.data)
      if (ev.type === 'tool_result' && ev.name === 'save_memory') loadMemories()
      scrollToBottom()
    })
  } catch (e) {
    reply.events.push({ type: 'error', message: e.message })
  } finally {
    reply.running = false
    busy.value = false
    loadMemories()   // 刷新记忆的命中次数
  }
}

/**
 * 处理一条事件。流式片段的规则：
 *   reasoning_delta → 拼到当前这一步的“思考过程”里，随后到达的完整 reasoning 只用来校正
 *   content_delta   → 先当作回答逐字显示；如果这一步最后是工具调用（收到 text），
 *                     这段话挪进执行过程；收到 answer 时用完整内容覆盖
 */
function onAgentEvent(reply, ev) {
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
}

async function loadMemories() {
  memories.value = await getJson('/api/memories')
}

async function addMemory() {
  if (!newMemory.content.trim()) return
  await sendJson('/api/memories', 'POST', { category: 'glossary', ...newMemory })
  newMemory.content = ''
  newMemory.keywords = ''
  loadMemories()
}

async function deleteMemory(id) {
  await sendJson(`/api/memories/${id}`, 'DELETE')
  loadMemories()
}

async function newChat() {
  await sendJson(`/api/sessions/${sessionId.value}`, 'DELETE')
  sessionId.value = newSessionId()
  messages.value = []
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

onMounted(loadSidebar)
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
        <span class="muted">会话 {{ sessionId }}</span>
        <button @click="newChat">新对话</button>
      </header>

      <div ref="chatEl" class="chat">
        <div v-if="!messages.length" class="empty">
          <p>用自然语言提问，我会自己查表结构、写 SQL、执行并回答。</p>
          <div class="examples">
            <button v-for="e in examples" :key="e" @click="send(e)">{{ e }}</button>
          </div>
        </div>

        <template v-for="(m, i) in messages" :key="i">
          <div v-if="m.role === 'user'" class="bubble user">{{ m.text }}</div>
          <div v-else class="bubble assistant">
            <AgentTrace :events="m.events" :running="m.running" />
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
