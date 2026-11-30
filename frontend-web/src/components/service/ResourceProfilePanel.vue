<template>
  <div class="prof-panel">
    <a-spin :spinning="loading">
      <!-- 顶部字段统计摘要 -->
      <div class="prof-kpi-row">
        <div class="prof-kpi">
          <span class="prof-kpi-label">总记录行数</span>
          <strong class="prof-kpi-val mono-text tabular-num">{{ Number(profile?.rowCount || 0).toLocaleString() }}</strong>
        </div>
        <div class="prof-kpi">
          <span class="prof-kpi-label">字段总数</span>
          <strong class="prof-kpi-val mono-text tabular-num">{{ columns.length }}</strong>
        </div>
        <div class="prof-kpi">
          <span class="prof-kpi-label">含缺失值字段</span>
          <strong class="prof-kpi-val mono-text tabular-num" :class="nullColCount > 0 ? 'warn' : 'ok'">{{ nullColCount }}</strong>
        </div>
        <div class="prof-kpi">
          <span class="prof-kpi-label">数值 / 非数值字段</span>
          <strong class="prof-kpi-val mono-text tabular-num">{{ numericColCount }} / {{ enumCols.length }}</strong>
        </div>
      </div>

      <!-- 双图 ECharts 字段画像：缺失行数柱状图 + 非数值枚举值分布图 -->
      <a-row :gutter="12" style="margin-bottom: 14px">
        <a-col :xs="24" :lg="12">
          <div class="prof-chart-card">
            <div class="dc-section-head">
              <span class="dc-section-title">各字段缺失行数与完整度</span>
              <span class="dc-section-sub">定位空值高发列</span>
            </div>
            <div ref="nullChartRef" class="prof-chart-box" />
          </div>
        </a-col>
        <a-col :xs="24" :lg="12">
          <div class="prof-chart-card">
            <div class="dc-section-head">
              <span class="dc-section-title">非数值字段枚举分布 (Top 5)</span>
              <a-select
                v-if="enumCols.length"
                v-model:value="selectedEnumCol"
                size="small"
                style="width: 148px"
                aria-label="选择非数值字段"
                @change="renderEnumChart"
              >
                <a-select-option v-for="c in enumCols" :key="c.column" :value="c.column">{{ c.column }}</a-select-option>
              </a-select>
            </div>
            <div ref="enumChartRef" class="prof-chart-box" />
          </div>
        </a-col>
      </a-row>

      <!-- 字段统计明细表 -->
      <a-table
        :dataSource="columns"
        :columns="tableCols"
        rowKey="column"
        size="small"
        :pagination="false"
        :scroll="{ x: 'max-content' }"
      >
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'column'">
            <span class="dc-code-chip">{{ record.column }}</span>
          </template>
          <template v-else-if="column.key === 'nullCount'">
            <span class="mono-text tabular-num" :class="Number(record.nullCount || 0) > 0 ? 'warn-num' : 'ok-num'">
              {{ record.nullCount ?? 0 }}
            </span>
          </template>
          <template v-else-if="column.key === 'completeness'">
            <span class="mono-text tabular-num">{{ calcCompleteness(record.nullCount) }}</span>
          </template>
          <template v-else-if="column.key === 'distinctCount'">
            <span class="mono-text tabular-num">{{ record.distinctCount ?? '—' }}</span>
          </template>
          <template v-else-if="column.key === 'numStats'">
            <span v-if="record.avg !== undefined && record.avg !== null" class="mono-text tabular-num num-summary">
              最小 {{ record.min }} · 均 {{ record.avg }} · 最大 {{ record.max }}
            </span>
            <span v-else class="muted-text">—</span>
          </template>
          <template v-else-if="column.key === 'topValues'">
            <div v-if="(record.topValues || []).length" class="enum-pills">
              <button
                v-for="(tv, idx) in record.topValues.slice(0, 3)"
                :key="idx"
                type="button"
                class="enum-pill mono-text"
                :title="`点击切换左侧枚举图查看 ${record.column}`"
                @click="focusEnumCol(record.column)"
              >
                <span>{{ formatEnumVal(tv.val) }}</span>
                <strong>{{ tv.cnt }}</strong>
              </button>
            </div>
            <span v-else class="muted-text">—</span>
          </template>
        </template>
      </a-table>
    </a-spin>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch, nextTick, onUnmounted } from 'vue'
import * as echarts from 'echarts'

const props = defineProps<{
  profile: any
  loading?: boolean
}>()

const nullChartRef = ref<HTMLElement | null>(null)
const enumChartRef = ref<HTMLElement | null>(null)
let nullChart: echarts.ECharts | null = null
let enumChart: echarts.ECharts | null = null

const columns = computed<any[]>(() => props.profile?.columns || [])
const totalRows = computed(() => Number(props.profile?.rowCount || 0))
const nullColCount = computed(() => columns.value.filter((c) => Number(c.nullCount || 0) > 0).length)
const numericColCount = computed(() => columns.value.filter((c) => c.avg !== undefined && c.avg !== null).length)
const enumCols = computed(() => columns.value.filter((c) => c.avg === undefined || c.avg === null))

const selectedEnumCol = ref<string>('')

const tableCols = [
  { title: '字段名', key: 'column', width: 150 },
  { title: '类型', dataIndex: 'type', width: 110 },
  { title: '缺失行数', key: 'nullCount', width: 88 },
  { title: '完整率', key: 'completeness', width: 82 },
  { title: '去重数', key: 'distinctCount', width: 84 },
  { title: '数值统计（最小 / 均值 / 最大）', key: 'numStats', width: 220 },
  { title: '非数值枚举值分布 (Top 3)', key: 'topValues' }
]

const calcCompleteness = (nullCnt: any) => {
  if (!totalRows.value) return '100%'
  const pct = Math.max(0, ((totalRows.value - Number(nullCnt || 0)) / totalRows.value) * 100)
  return `${pct.toFixed(1)}%`
}

const formatEnumVal = (val: any) => {
  const s = String(val ?? '')
  return s.length > 12 ? s.slice(0, 12) + '…' : s
}

const darkTooltip = {
  backgroundColor: 'rgba(10, 18, 36, 0.96)',
  borderColor: '#355585',
  borderWidth: 1,
  textStyle: { color: '#e9eff8', fontSize: 12 }
}

const renderNullChart = () => {
  nullChart?.dispose()
  nullChart = null
  if (!nullChartRef.value) return
  nullChart = echarts.init(nullChartRef.value)
  const cols = columns.value
  nullChart.setOption({
    backgroundColor: 'transparent',
    graphic: cols.length ? undefined : { type: 'text', left: 'center', top: 'middle', style: { text: '暂无字段统计数据', fill: '#7286a8', fontSize: 12 } },
    tooltip: {
      trigger: 'axis',
      ...darkTooltip,
      formatter: (ps: any) => {
        const p = ps?.[0]
        if (!p) return ''
        const raw = cols[p.dataIndex]
        return `${raw.column}<br/>缺失行数：${raw.nullCount ?? 0}<br/>完整率：${calcCompleteness(raw.nullCount)}`
      }
    },
    grid: { left: 42, right: 16, top: 18, bottom: 38 },
    xAxis: {
      type: 'category',
      data: cols.map((c) => c.column),
      axisLine: { lineStyle: { color: '#263f66' } },
      axisLabel: { color: '#c8d6e5', fontSize: 10, rotate: 20, width: 72, overflow: 'truncate' }
    },
    yAxis: {
      type: 'value',
      minInterval: 1,
      axisLabel: { color: '#8ea3c2', fontSize: 10 },
      splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.48)' } }
    },
    series: [{
      name: '缺失行数',
      type: 'bar',
      barMaxWidth: 22,
      data: cols.map((c) => ({
        value: Number(c.nullCount || 0),
        itemStyle: { color: Number(c.nullCount || 0) > 0 ? '#fbbf24' : '#34d399', borderRadius: [4, 4, 0, 0] }
      }))
    }]
  })
}

const renderEnumChart = () => {
  enumChart?.dispose()
  enumChart = null
  if (!enumChartRef.value) return
  enumChart = echarts.init(enumChartRef.value)
  const col = enumCols.value.find((c) => c.column === selectedEnumCol.value)
  const rows = (col?.topValues || []).slice().reverse()
  enumChart.setOption({
    backgroundColor: 'transparent',
    graphic: rows.length ? undefined : { type: 'text', left: 'center', top: 'middle', style: { text: '当前字段暂无非空枚举分布', fill: '#7286a8', fontSize: 12 } },
    tooltip: { trigger: 'axis', ...darkTooltip },
    grid: { left: 96, right: 34, top: 14, bottom: 22 },
    xAxis: {
      type: 'value',
      minInterval: 1,
      axisLabel: { color: '#8ea3c2', fontSize: 10 },
      splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.48)' } }
    },
    yAxis: {
      type: 'category',
      data: rows.map((r: any) => String(r.val ?? '')),
      axisLine: { lineStyle: { color: '#263f66' } },
      axisLabel: { color: '#c8d6e5', fontSize: 11, width: 84, overflow: 'truncate' }
    },
    series: [{
      name: '出现次数',
      type: 'bar',
      barMaxWidth: 16,
      data: rows.map((r: any) => Number(r.cnt || 0)),
      label: { show: true, position: 'right', color: '#7dd3fc', fontSize: 11 },
      itemStyle: { color: '#38bdf8', borderRadius: [0, 4, 4, 0] }
    }]
  })
}

const focusEnumCol = (colName: string) => {
  selectedEnumCol.value = colName
  renderEnumChart()
}

watch(() => props.profile, async () => {
  const firstWithEnum = enumCols.value.find((c) => (c.topValues || []).length > 0) || enumCols.value[0]
  selectedEnumCol.value = firstWithEnum?.column || ''
  await nextTick()
  renderNullChart()
  renderEnumChart()
}, { immediate: true })

onUnmounted(() => {
  nullChart?.dispose()
  enumChart?.dispose()
})
</script>

<style scoped>
.prof-panel {
  padding: 12px;
}

.prof-kpi-row {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
  margin-bottom: 14px;
}

.prof-kpi {
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(17, 31, 58, 0.85);
  border: 1px solid var(--color-border);
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.prof-kpi-label {
  font-size: 11px;
  color: var(--text-muted);
}

.prof-kpi-val {
  font-size: 18px;
  font-weight: 700;
  color: var(--text-primary);
}

.prof-kpi-val.warn { color: #fbbf24; }
.prof-kpi-val.ok { color: #4ade80; }

.prof-chart-card {
  padding: 12px 14px;
  border-radius: 8px;
  background: rgba(17, 31, 58, 0.78);
  border: 1px solid var(--color-border);
}

.prof-chart-box {
  height: 185px;
  width: 100%;
}

.warn-num { color: #fbbf24; font-weight: 600; }
.ok-num { color: #4ade80; }
.num-summary { font-size: 12px; color: var(--text-secondary); }
.muted-text { color: var(--text-muted); font-size: 12px; }

.enum-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.enum-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 7px;
  border-radius: 5px;
  border: 1px solid rgba(56, 189, 248, 0.28);
  background: rgba(56, 189, 248, 0.1);
  color: #7dd3fc;
  font-size: 11px;
  cursor: pointer;
}

.enum-pill:hover {
  border-color: #38bdf8;
  background: rgba(56, 189, 248, 0.2);
}

.enum-pill strong {
  color: #ffffff;
}
</style>
