// 把后端返回的 {chart_type, x, y, series, rows...} 转成 ECharts 配置。
//
// 配色与样式遵循常见的数据可视化规范：
// - 分类色按固定顺序分配（不循环、不随机），这组 8 色经过色盲可辨识度校验
// - 只有一个 y 轴（不做双轴图），细线条、浅色实线网格
// - 单系列不显示图例；≥2 个系列显示图例，折线还会在末端直接标注名称
import * as echarts from 'echarts/core'
import { BarChart, LineChart, PieChart } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent, ToolboxComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { LabelLayout } from 'echarts/features'

echarts.use([BarChart, LineChart, PieChart, GridComponent, LegendComponent, TooltipComponent,
  ToolboxComponent, CanvasRenderer, LabelLayout])

export { echarts }

export const PALETTE = ['#257de0', '#f47230', '#00b894', '#f2a600', '#ee7fac', '#008a17', '#6a4ce2', '#ec4647']
const TEXT = '#1f2328'
const MUTED = '#6b7280'
const GRID = '#eceef1'

/** 轴上的简写：12345678 → 1234.6万 */
export function shortNumber(v) {
  if (typeof v !== 'number' || !isFinite(v)) return v
  const a = Math.abs(v)
  if (a >= 1e8) return +(v / 1e8).toFixed(2) + '亿'
  if (a >= 1e4) return +(v / 1e4).toFixed(1) + '万'
  return +v.toFixed(2) + ''
}

/** 完整数值：千分位 + 单位 */
export function fullNumber(v, unit) {
  if (v === null || v === undefined || v === '') return '—'
  const n = Number(v)
  if (!isFinite(n)) return String(v)
  return n.toLocaleString('zh-CN', { maximumFractionDigits: 2 }) + (unit ? ' ' + unit : '')
}

/** 长表/宽表 → { categories, series: [{name, data}] } */
export function pivot(chart) {
  const col = (name) => chart.columns.indexOf(name)
  const xi = col(chart.x)
  const categories = []
  const seen = new Set()
  for (const r of chart.rows) {
    const k = String(r[xi])
    if (!seen.has(k)) { seen.add(k); categories.push(k) }
  }
  if (chart.series) {
    const si = col(chart.series)
    const yi = col(chart.y[0])
    const names = []
    const map = {}
    for (const r of chart.rows) {
      const name = String(r[si])
      if (!map[name]) { map[name] = {}; names.push(name) }
      map[name][String(r[xi])] = toNum(r[yi])
    }
    return { categories, series: names.map((n) => ({ name: n, data: categories.map((c) => map[n][c] ?? null) })) }
  }
  return {
    categories,
    series: chart.y.map((y) => {
      const yi = col(y)
      const byX = {}
      for (const r of chart.rows) byX[String(r[xi])] = toNum(r[yi])
      return { name: y, data: categories.map((c) => byX[c] ?? null) }
    })
  }
}

function toNum(v) {
  const n = Number(v)
  return v === null || v === '' || !isFinite(n) ? null : n
}

export function chartHeight(chart) {
  if (chart.chart_type === 'bar' && chart.horizontal) {
    const n = new Set(chart.rows.map((r) => r[chart.columns.indexOf(chart.x)])).size
    return Math.max(200, n * 28 + 70)
  }
  return 300
}

const esc = (v) => String(v ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]))

/** “数据表”视图：图表的数据以表格呈现（无障碍 & 方便核对数字）。数据来自数据库，必须转义 */
function dataTableHtml(chart) {
  let head, body
  if (chart.chart_type === 'pie') {
    const xi = chart.columns.indexOf(chart.x)
    const yi = chart.columns.indexOf(chart.y[0])
    head = [chart.x, chart.y[0]]
    body = chart.rows.map((r) => [r[xi], fullNumber(r[yi], '')])
  } else {
    const { categories, series } = pivot(chart)
    head = [chart.x, ...series.map((s) => s.name)]
    body = categories.map((c, i) => [c, ...series.map((s) => fullNumber(s.data[i], ''))])
  }
  const th = head.map((h) => `<th>${esc(h)}</th>`).join('')
  const trs = body.map((r) => '<tr>' + r.map((v, i) => `<td${i ? ' class="num"' : ''}>${esc(v)}</td>`).join('') + '</tr>').join('')
  return `<div class="dv-table"><table><thead><tr>${th}</tr></thead><tbody>${trs}</tbody></table></div>`
}

export function buildOption(chart) {
  const unit = chart.unit || ''
  const base = {
    color: PALETTE,
    textStyle: { color: TEXT, fontFamily: 'inherit' },
    animationDuration: 400,
    toolbox: {
      right: 0,
      top: 0,
      itemSize: 13,
      iconStyle: { borderColor: MUTED },
      feature: {
        dataView: {
          readOnly: true,
          title: '数据表',
          lang: ['数据表', '关闭', '刷新'],
          buttonColor: '#2f6fed',
          optionToContent: () => dataTableHtml(chart)
        },
        saveAsImage: { title: '保存图片', pixelRatio: 2, backgroundColor: '#fff' }
      }
    },
    tooltip: {
      backgroundColor: '#fff',
      borderColor: GRID,
      textStyle: { color: TEXT, fontSize: 12 },
      valueFormatter: (v) => fullNumber(v, unit)
    }
  }

  if (chart.chart_type === 'pie') {
    const xi = chart.columns.indexOf(chart.x)
    const yi = chart.columns.indexOf(chart.y[0])
    return {
      ...base,
      tooltip: { ...base.tooltip, trigger: 'item', formatter: (p) => `${p.name}<br/><b>${fullNumber(p.value, unit)}</b>（${p.percent}%）` },
      series: [{
        type: 'pie',
        radius: ['42%', '68%'],
        center: ['50%', '55%'],
        itemStyle: { borderColor: '#fff', borderWidth: 2, borderRadius: 4 },   // 扇区之间留 2px 白缝
        label: { color: TEXT, formatter: '{b}\n{d}%', lineHeight: 16 },
        labelLine: { lineStyle: { color: MUTED } },
        data: chart.rows.map((r) => ({ name: String(r[xi]), value: toNum(r[yi]) }))
      }]
    }
  }

  const { categories, series } = pivot(chart)
  const multi = series.length > 1
  const horizontal = chart.chart_type === 'bar' && chart.horizontal
  const isLine = chart.chart_type === 'line'

  const categoryAxis = {
    type: 'category',
    data: categories,
    inverse: horizontal,                       // 横向条形图第一名在最上面
    axisLine: { lineStyle: { color: GRID } },
    axisTick: { show: false },
    axisLabel: { color: MUTED, hideOverlap: true },
    boundaryGap: !isLine
  }
  const valueAxis = {
    type: 'value',
    axisLabel: { color: MUTED, formatter: shortNumber },
    splitLine: { lineStyle: { color: GRID, type: 'solid' } }
  }

  return {
    ...base,
    legend: multi ? { top: 2, left: 0, right: 60, icon: 'roundRect', itemWidth: 10, itemHeight: 10, textStyle: { color: TEXT } } : undefined,
    tooltip: {
      ...base.tooltip,
      trigger: 'axis',
      axisPointer: isLine ? { type: 'line', lineStyle: { color: MUTED } } : { type: 'shadow', shadowStyle: { color: 'rgba(0,0,0,0.04)' } }
    },
    grid: { left: 8, right: isLine && multi && series.length <= 4 ? 72 : 16, top: 36, bottom: 8, containLabel: true },   // 顶部一行留给图例和工具栏
    xAxis: horizontal ? valueAxis : categoryAxis,
    yAxis: horizontal ? categoryAxis : valueAxis,
    series: series.map((s) =>
      isLine
        ? {
            type: 'line',
            name: s.name,
            data: s.data,
            lineStyle: { width: 2 },
            symbol: 'circle',
            symbolSize: 8,
            showSymbol: categories.length <= 24,
            connectNulls: false,
            emphasis: { focus: 'series' },
            // ≤4 条线时在末端直接标注系列名，读者不用来回看图例
            endLabel: multi && series.length <= 4 ? { show: true, formatter: '{a}', color: TEXT } : undefined,
            labelLayout: { moveOverlap: 'shiftY' }
          }
        : {
            type: 'bar',
            name: s.name,
            data: s.data,
            barMaxWidth: 20,
            barGap: '12%',
            itemStyle: { borderRadius: horizontal ? [0, 4, 4, 0] : [4, 4, 0, 0] },
            emphasis: { focus: 'series' }
          }
    )
  }
}
