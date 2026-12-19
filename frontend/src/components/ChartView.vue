<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { buildOption, chartHeight, echarts, fullNumber } from '../utils/charts'

const props = defineProps({ chart: { type: Object, required: true } })
const el = ref(null)
let instance = null
let observer = null

const isKpi = computed(() => props.chart.chart_type === 'kpi')
// 标题里没写单位时，在标题后补上（坐标轴上就不再放单位，避免和图例挤在一起）
const unitHint = computed(() => {
  const u = props.chart.unit
  return u && !props.chart.title.includes(u) ? `单位：${u}` : ''
})
const kpiValue = computed(() => {
  const c = props.chart
  const v = c.rows[0]?.[c.columns.indexOf(c.y[0])]
  return fullNumber(v, '')
})

function render() {
  if (!el.value || isKpi.value) return
  instance = instance || echarts.init(el.value)
  instance.setOption(buildOption(props.chart), true)
}

onMounted(() => {
  render()
  if (el.value) {
    observer = new ResizeObserver(() => instance?.resize())
    observer.observe(el.value)
  }
})
watch(() => props.chart, render)
onBeforeUnmount(() => {
  observer?.disconnect()
  instance?.dispose()
})
</script>

<template>
  <div v-if="isKpi" class="kpi-card">
    <div class="kpi-title">{{ chart.title }}</div>
    <div class="kpi-value">{{ kpiValue }}<span v-if="chart.unit" class="kpi-unit">{{ chart.unit }}</span></div>
  </div>
  <figure v-else class="chart-card">
    <figcaption>{{ chart.title }} <span v-if="unitHint" class="muted">{{ unitHint }}</span></figcaption>
    <div ref="el" :style="{ height: chartHeight(chart) + 'px' }" />
  </figure>
</template>
