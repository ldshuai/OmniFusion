<template>
  <div class="ai-chart-wrap">
    <div v-if="title" class="ai-chart-title">{{ title }}</div>
    <div ref="chartEl" class="ai-chart-canvas" role="img" :aria-label="title || '统计柱状图'" />
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount, watch } from 'vue'
import * as echarts from 'echarts'

const props = defineProps<{
  title?: string
  categories: string[]
  values: number[]
  unit?: string
}>()

const chartEl = ref<HTMLElement | null>(null)
let chartInstance: echarts.ECharts | null = null
let resizeObserver: ResizeObserver | null = null

function renderChart() {
  if (!chartEl.value) return
  if (!chartInstance) {
    chartInstance = echarts.init(chartEl.value)
  }
  const unitSuffix = props.unit ? ` ${props.unit}` : ''
  chartInstance.setOption({
    animation: !window.matchMedia('(prefers-reduced-motion: reduce)').matches,
    grid: { left: 40, right: 16, top: 18, bottom: 34, containLabel: true },
    tooltip: {
      trigger: 'axis',
      renderMode: 'richText',
      confine: true,
      axisPointer: { type: 'shadow' },
      formatter: (params: any) => {
        const item = Array.isArray(params) ? params[0] : params
        if (!item) return ''
        return `${item.name}: ${item.value}${unitSuffix}`
      }
    },
    xAxis: {
      type: 'category',
      data: props.categories || [],
      axisLine: { lineStyle: { color: '#55759e' } },
      axisLabel: { color: '#b8cbe4', fontSize: 12, interval: 0, rotate: (props.categories?.length || 0) > 5 ? 24 : 0 }
    },
    yAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: '#30496e', type: 'dashed' } },
      axisLabel: { color: '#b8cbe4', fontSize: 12 }
    },
    series: [
      {
        type: 'bar',
        data: props.values || [],
        barMaxWidth: 32,
        itemStyle: {
          color: '#7aaaff',
          borderRadius: [4, 4, 0, 0]
        },
        label: {
          show: true,
          position: 'top',
          color: '#e9eff8',
          fontSize: 12,
          formatter: (p: any) => `${p.value}`
        }
      }
    ]
  })
}

onMounted(() => {
  renderChart()
  if (chartEl.value && typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => {
      chartInstance?.resize()
    })
    resizeObserver.observe(chartEl.value)
  }
})

watch(() => [props.categories, props.values, props.unit], () => {
  renderChart()
}, { deep: true })

onBeforeUnmount(() => {
  resizeObserver?.disconnect()
  resizeObserver = null
  if (chartInstance) {
    chartInstance.dispose()
    chartInstance = null
  }
})
</script>

<style scoped>
.ai-chart-wrap {
  border: 1px solid #30496e;
  border-radius: 6px;
  padding: 8px 10px 4px;
  background: #111f3a;
}

.ai-chart-title {
  font-size: 12px;
  font-weight: 600;
  color: #e9eff8;
  margin-bottom: 4px;
}

.ai-chart-canvas {
  width: 100%;
  height: 190px;
}
</style>
