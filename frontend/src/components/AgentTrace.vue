<script setup>
// 展示 Agent 的执行过程：每一步调用了什么工具、参数是什么、返回了什么
import { computed, ref } from 'vue'
import ResultTable from './ResultTable.vue'

const props = defineProps({
  events: { type: Array, required: true },
  running: Boolean,
  defaultOpen: { type: Boolean, default: true }
})
const open = ref(props.defaultOpen)

const toolNames = {
  list_tables: '查看有哪些表',
  describe_table: '查看表结构',
  run_sql: '执行 SQL',
  render_chart: '生成图表',
  search_memory: '检索记忆',
  save_memory: '保存记忆'
}

// 把 tool_call 和对应的 tool_result 按 id 配对，方便一起展示
const items = computed(() => {
  const out = []
  const byId = {}
  for (const e of props.events) {
    if (e.type === 'tool_call') {
      const item = { kind: 'tool', call: e, result: null }
      byId[e.id] = item
      out.push(item)
    } else if (e.type === 'tool_result' && byId[e.id]) {
      byId[e.id].result = e
    } else if (['memory_recall', 'compaction', 'reasoning', 'text', 'step', 'error'].includes(e.type)) {
      if (e.type === 'memory_recall' && !e.items.length) continue
      out.push({ kind: e.type, event: e })
    }
  }
  return out
})

const done = computed(() => props.events.find((e) => e.type === 'done'))
const toolCount = computed(() => props.events.filter((e) => e.type === 'tool_call').length)
</script>

<template>
  <div class="trace">
    <button class="trace-toggle" @click="open = !open">
      <span>{{ open ? '▾' : '▸' }}</span>
      <span v-if="running" class="pulse">思考中…</span>
      <span v-else>执行过程</span>
      <span class="muted">· {{ toolCount }} 次工具调用</span>
      <span v-if="done" class="muted">
        · {{ done.steps }} 轮模型调用 · tokens {{ done.prompt_tokens }} / {{ done.completion_tokens }}
      </span>
    </button>

    <div v-show="open" class="trace-body">
      <template v-for="(it, i) in items" :key="i">
        <div v-if="it.kind === 'memory_recall'" class="trace-item memory">
          <div class="label">🧠 召回长期记忆</div>
          <ul>
            <li v-for="m in it.event.items" :key="m.id">{{ m.content }}</li>
          </ul>
        </div>

        <div v-else-if="it.kind === 'compaction'" class="trace-item memory">
          <div class="label">🗜️ 压缩了 {{ it.event.turns }} 轮早期对话为摘要</div>
          <div class="muted pre">{{ it.event.summary }}</div>
        </div>

        <div v-else-if="it.kind === 'step'" class="step-divider">第 {{ it.event.step }} 次调用模型</div>

        <div v-else-if="it.kind === 'reasoning'" class="trace-item reasoning">
          <div class="label">💭 思考过程</div>
          <div class="pre muted">{{ it.event.content }}</div>
        </div>

        <div v-else-if="it.kind === 'text'" class="trace-item text">{{ it.event.content }}</div>

        <div v-else-if="it.kind === 'error'" class="trace-item error">❌ {{ it.event.message }}</div>

        <div v-else-if="it.kind === 'tool'" class="trace-item tool" :class="{ failed: it.result?.error }">
          <div class="label">
            🔧 {{ toolNames[it.call.name] || it.call.name }}
            <code>{{ it.call.name }}</code>
            <span v-if="it.call.arguments?.purpose" class="muted">— {{ it.call.arguments.purpose }}</span>
          </div>
          <pre v-if="it.call.name === 'run_sql' || it.call.name === 'render_chart'" class="sql">{{ it.call.arguments.sql }}</pre>
          <pre v-else-if="Object.keys(it.call.arguments || {}).length" class="args">{{ JSON.stringify(it.call.arguments, null, 2) }}</pre>

          <div v-if="!it.result" class="muted pulse">执行中…</div>
          <div v-else-if="it.result.error" class="error">{{ it.result.content }}</div>
          <ResultTable v-else-if="it.call.name === 'run_sql'" :data="it.result.data" />
          <div v-else-if="it.call.name === 'render_chart'" class="muted small">
            📊 {{ it.result.data.title }}（{{ it.result.data.chart_type }}，{{ it.result.data.rows.length }} 行数据）→ 见下方回答
          </div>
          <details v-else>
            <summary class="muted">查看返回结果</summary>
            <pre class="args">{{ JSON.stringify(it.result.data, null, 2) }}</pre>
          </details>
        </div>
      </template>
    </div>
  </div>
</template>
