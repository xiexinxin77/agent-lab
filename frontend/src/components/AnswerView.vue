<script setup>
// 渲染最终回答：把 Markdown 里的 {{chart:id}} 替换成真正的图表，
// 连续的 KPI 指标卡排成一行；回答里没引用到的图表放在最后。
import { computed } from 'vue'
import { renderMarkdown } from '../utils/markdown'
import ChartView from './ChartView.vue'

const props = defineProps({
  answer: { type: String, default: '' },
  charts: { type: Array, default: () => [] }   // 按生成顺序
})

const PLACEHOLDER = /\{\{\s*chart:([\w-]+)\s*\}\}/g

const blocks = computed(() => {
  const byId = Object.fromEntries(props.charts.map((c) => [c.id, c]))
  const used = new Set()
  const raw = []
  let last = 0
  // 流式输出时末尾可能是还没写完的占位符（如 "{{chart:"），先藏起来，写完再显示
  const text = (props.answer || '').replace(/\{\{[^}]*\}?$/, '')
  for (const m of text.matchAll(PLACEHOLDER)) {
    raw.push({ kind: 'md', text: text.slice(last, m.index) })
    const chart = byId[m[1]]
    if (chart && !used.has(chart.id)) {
      raw.push({ kind: 'chart', chart })
      used.add(chart.id)
    }
    last = m.index + m[0].length
  }
  raw.push({ kind: 'md', text: text.slice(last) })
  for (const c of props.charts) {
    if (!used.has(c.id)) raw.push({ kind: 'chart', chart: c })
  }

  // 合并：空白文本丢掉，相邻的 KPI 卡片放进同一行
  const out = []
  for (const b of raw) {
    if (b.kind === 'md') {
      if (b.text.trim()) out.push({ kind: 'md', html: renderMarkdown(b.text) })
    } else if (b.chart.chart_type === 'kpi') {
      const prev = out[out.length - 1]
      if (prev && prev.kind === 'kpis') prev.charts.push(b.chart)
      else out.push({ kind: 'kpis', charts: [b.chart] })
    } else {
      out.push({ kind: 'chart', chart: b.chart })
    }
  }
  return out
})
</script>

<template>
  <div class="answer-view">
    <template v-for="(b, i) in blocks" :key="i">
      <div v-if="b.kind === 'md'" class="markdown" v-html="b.html" />
      <div v-else-if="b.kind === 'kpis'" class="kpi-row">
        <ChartView v-for="c in b.charts" :key="c.id" :chart="c" />
      </div>
      <ChartView v-else :chart="b.chart" />
    </template>
  </div>
</template>
