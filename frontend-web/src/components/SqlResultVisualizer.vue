<template>
  <section
    class="sql-viz"
    :class="{ 'is-compact': compact, 'is-collapsed': isCollapsedExploratory }"
    lang="zh-Hans"
    aria-label="SQL 查询结果可视化"
  >
    <!-- 探查类小表在对话流中默认折叠为单行，不干扰阅读 -->
    <div v-if="isCollapsedExploratory" class="sql-viz-collapsed-bar">
      <div class="sql-viz-collapsed-meta">
        <TableOutlined class="sql-viz-icon" aria-hidden="true" />
        <span class="sql-viz-title">{{ headerTitle }}</span>
        <span class="sql-viz-stat">{{ rowCountDisplay }} 行</span>
        <span class="sql-viz-dot" aria-hidden="true">·</span>
        <span class="sql-viz-stat">{{ elapsedDisplay }}</span>
      </div>
      <div class="sql-viz-actions">
        <button
          type="button"
          class="sql-viz-btn"
          aria-label="展开查询结果"
          @click="exploratoryExpanded = true"
        >
          展开结果
        </button>
        <button
          v-if="compact"
          type="button"
          class="sql-viz-btn sql-viz-btn-icon"
          title="在右侧详情展开"
          aria-label="在右侧详情展开"
          @click="emit('expand', result)"
        >
          <ExpandOutlined aria-hidden="true" />
        </button>
      </div>
    </div>

    <template v-else>
      <!-- 顶栏：视图切换 + 快捷操作 -->
      <header class="sql-viz-header">
        <div class="sql-viz-tabs" role="tablist" aria-label="结果展示视图">
          <button
            v-for="mode in availableModes"
            :key="mode.key"
            type="button"
            role="tab"
            class="sql-viz-tab"
            :class="{ active: activeMode === mode.key }"
            :aria-selected="activeMode === mode.key"
            @click="activeMode = mode.key"
          >
            <component :is="mode.icon" class="sql-viz-tab-icon" aria-hidden="true" />
            <span>{{ mode.label }}</span>
          </button>
        </div>

        <div class="sql-viz-actions">
          <button
            v-if="sqlText"
            type="button"
            class="sql-viz-btn"
            :class="{ active: showSql }"
            :aria-expanded="showSql"
            aria-label="查看或收起执行 SQL"
            title="查看执行 SQL"
            @click="showSql = !showSql"
          >
            <CodeOutlined aria-hidden="true" />
            <span>SQL</span>
          </button>
          <button
            type="button"
            class="sql-viz-btn"
            aria-label="导出 CSV 文件"
            title="导出 CSV"
            @click="exportCsv"
          >
            <DownloadOutlined aria-hidden="true" />
            <span>CSV</span>
          </button>
          <button
            v-if="isChartMode"
            type="button"
            class="sql-viz-btn"
            aria-label="导出图表 PNG 图片"
            title="导出图表 PNG"
            @click="exportPng"
          >
            <PictureOutlined aria-hidden="true" />
            <span>PNG</span>
          </button>
          <button
            v-if="compact"
            type="button"
            class="sql-viz-btn sql-viz-btn-icon"
            aria-label="在右侧详情面板放大查看"
            title="在右侧详情放大"
            @click="emit('expand', result)"
          >
            <ExpandOutlined aria-hidden="true" />
          </button>
        </div>
      </header>

      <!-- 图表轴列切换栏（仅图表模式且存在可选列时显示） -->
      <div v-if="isChartMode && (dimensionOptions.length > 1 || metricOptions.length > 1)" class="sql-viz-axes">
        <label class="sql-viz-axis-field">
          <span class="sql-viz-axis-label">{{ activeMode === 'scatter' ? 'X 轴' : '维度' }}</span>
          <select
            v-model="selectedX"
            class="sql-viz-select"
            :aria-label="activeMode === 'scatter' ? '选择 X 轴数值列' : '选择维度列'"
          >
            <option v-for="col in xSelectOptions" :key="col" :value="col">{{ col }}</option>
          </select>
        </label>

        <div class="sql-viz-axis-metrics" role="group" aria-label="选择指标列">
          <span class="sql-viz-axis-label">{{ activeMode === 'scatter' ? 'Y 轴' : '指标' }}</span>
          <div class="sql-viz-chips">
            <button
              v-for="col in metricOptions"
              :key="col"
              type="button"
              class="sql-viz-chip"
              :class="{ active: selectedYs.includes(col) }"
              :aria-pressed="selectedYs.includes(col)"
              @click="toggleMetric(col)"
            >
              <span
                v-if="selectedYs.includes(col)"
                class="sql-viz-chip-dot"
                :style="{ backgroundColor: seriesColor(selectedYs.indexOf(col)) }"
                aria-hidden="true"
              />
              <span>{{ col }}</span>
            </button>
          </div>
        </div>
      </div>

      <!-- 主内容区：KPI / ECharts / 可排序表格 -->
      <div class="sql-viz-body">
        <!-- KPI 指标卡 -->
        <div v-if="activeMode === 'kpi'" class="sql-viz-kpi-grid">
          <div v-for="item in kpiItems" :key="item.label" class="sql-viz-kpi-card">
            <div class="sql-viz-kpi-label">{{ item.label }}</div>
            <div class="sql-viz-kpi-value">{{ item.formatted }}</div>
          </div>
        </div>

        <!-- ECharts 交互图表 -->
        <div v-else-if="isChartMode" class="sql-viz-chart-shell">
          <div
            ref="chartEl"
            class="sql-viz-chart-canvas"
            :style="{ height: compact ? '240px' : '320px' }"
            role="img"
            :aria-label="chartAriaLabel"
          />
        </div>

        <!-- 可排序数据表（无障碍降级与精确验数视图） -->
        <div v-else class="sql-viz-table-wrap" :style="{ maxHeight: compact ? '260px' : '420px' }">
          <table class="sql-viz-table">
            <thead>
              <tr>
                <th
                  v-for="col in allColumnLabels"
                  :key="col"
                  scope="col"
                  :class="{ 'is-num': isNumericColumn(col), 'is-sorted': sortKey === col }"
                  :aria-sort="sortKey === col ? (sortDir === 'asc' ? 'ascending' : 'descending') : 'none'"
                >
                  <button
                    type="button"
                    class="sql-viz-th-btn"
                    @click="toggleSort(col)"
                  >
                    <span>{{ col }}</span>
                    <span class="sql-viz-sort-mark" aria-hidden="true">
                      {{ sortKey === col ? (sortDir === 'asc' ? '↑' : '↓') : '↕' }}
                    </span>
                  </button>
                </th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, idx) in sortedRows" :key="idx">
                <td
                  v-for="col in allColumnLabels"
                  :key="col"
                  :class="{
                    'is-num': isNumericColumn(col),
                    'is-redacted': isRedactedCell(row[col])
                  }"
                >
                  {{ formatCell(row[col]) }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <!-- 可折叠只读 SQL 核对抽屉 -->
      <div v-if="showSql && sqlText" class="sql-viz-sql-panel">
        <div class="sql-viz-sql-bar">
          <span class="sql-viz-sql-label">执行的只读 SQL</span>
          <div class="sql-viz-actions">
            <button type="button" class="sql-viz-btn" aria-label="复制 SQL" @click="copySql">
              <CopyOutlined aria-hidden="true" />
              <span>{{ copiedSql ? '已复制' : '复制' }}</span>
            </button>
            <button
              v-if="allowFill"
              type="button"
              class="sql-viz-btn"
              aria-label="填入输入框"
              @click="emit('fill', sqlText)"
            >
              填入输入框
            </button>
          </div>
        </div>
        <pre class="sql-viz-sql-code"><code>{{ sqlText }}</code></pre>
      </div>

      <!-- 底部执行元信息与合规提示 -->
      <footer class="sql-viz-footer">
        <div class="sql-viz-meta">
          <span v-if="result.datasourceName">{{ result.datasourceName }}</span>
          <span v-if="result.datasourceName && result.dialect" class="sql-viz-dot" aria-hidden="true">·</span>
          <span v-if="result.dialect" class="sql-viz-mono">{{ result.dialect }}</span>
          <span class="sql-viz-dot" aria-hidden="true">·</span>
          <span class="sql-viz-mono">{{ rowCountDisplay }} 行</span>
          <span class="sql-viz-dot" aria-hidden="true">·</span>
          <span class="sql-viz-mono">{{ elapsedDisplay }}</span>
        </div>

        <div class="sql-viz-badges">
          <span v-if="result.truncated" class="sql-viz-warn" title="结果集达到上限已截断">已截断</span>
          <span
            v-if="redactedList.length"
            class="sql-viz-warn"
            :title="'已脱敏列：' + redactedList.join('、')"
          >
            已脱敏 {{ redactedList.length }} 列
          </span>
        </div>
      </footer>

      <div v-if="noticeList.length && !compact" class="sql-viz-notices">
        <p v-for="(note, idx) in noticeList" :key="idx">{{ note }}</p>
      </div>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts'
import {
  BarChartOutlined,
  CodeOutlined,
  CopyOutlined,
  DashboardOutlined,
  DotChartOutlined,
  DownloadOutlined,
  ExpandOutlined,
  LineChartOutlined,
  PictureOutlined,
  PieChartOutlined,
  TableOutlined,
} from '@ant-design/icons-vue'

export interface SqlResultColumn {
  name?: string
  label: string
  typeName?: string
  sourceTable?: string
}

export interface SqlChartHint {
  recommendedType?: 'table' | 'bar' | 'line' | 'pie' | 'scatter' | 'kpi' | string
  supportedTypes?: string[]
  xField?: string
  yFields?: string[]
  exploratory?: boolean
}

export interface SqlResultPayload {
  snapshotId?: string
  datasourceId?: number
  datasourceName?: string
  dialect?: string
  executedSql?: string
  sql?: string
  columns?: SqlResultColumn[]
  rows?: Record<string, any>[]
  rowCount?: number
  truncated?: boolean
  exploratory?: boolean
  elapsedMs?: number
  redactedColumns?: string[]
  notices?: string[]
  chartHint?: SqlChartHint
}

type ViewMode = 'kpi' | 'bar' | 'line' | 'pie' | 'scatter' | 'table'

const props = withDefaults(
  defineProps<{
    result: SqlResultPayload
    compact?: boolean
    allowFill?: boolean
  }>(),
  {
    compact: false,
    allowFill: false,
  },
)

const emit = defineEmits<{
  (e: 'expand', payload: SqlResultPayload): void
  (e: 'fill', sql: string): void
}>()

// 遵循 Graphite Dark + Arco Blue 主导的低饱和可区分序列色
const SERIES_PALETTE = ['#6aa1ff', '#4cc38a', '#e5a00d', '#a78bfa', '#38bdf8', '#f472b6']
const DATE_RE = /^\d{4}[-/.年]\d{1,2}(?:[-/.月]\d{1,2}[日]?(?:[ T]\d{2}:\d{2}(?::\d{2})?)?)?$|^\d{4}Q[1-4]$/

const rows = computed<Record<string, any>[]>(() => (Array.isArray(props.result?.rows) ? props.result.rows : []))
const sqlText = computed(() => String(props.result?.executedSql || props.result?.sql || '').trim())
const redactedList = computed(() => (Array.isArray(props.result?.redactedColumns) ? props.result.redactedColumns : []))
const noticeList = computed(() => (Array.isArray(props.result?.notices) ? props.result.notices : []))

const allColumnLabels = computed<string[]>(() => {
  if (Array.isArray(props.result?.columns) && props.result.columns.length > 0) {
    return props.result.columns.map((c) => c.label || c.name || '').filter(Boolean)
  }
  const keys = new Set<string>()
  for (const r of rows.value.slice(0, 20)) {
    if (r && typeof r === 'object') {
      for (const k of Object.keys(r)) keys.add(k)
    }
  }
  return Array.from(keys)
})

const columnTypeMap = computed(() => {
  const map = new Map<string, string>()
  for (const col of props.result?.columns || []) {
    const key = col.label || col.name
    if (key) map.set(key, String(col.typeName || '').toLowerCase())
  }
  return map
})

function parseFinite(val: unknown): number | null {
  if (typeof val === 'number') return Number.isFinite(val) ? val : null
  if (typeof val === 'string') {
    const s = val.trim()
    if (!s || s.length > 32) return null
    const n = Number(s)
    return Number.isFinite(n) ? n : null
  }
  return null
}

// 前端兜底列分类（兼容无 chartHint 的历史数据）
const inferredColumns = computed(() => {
  const sample = rows.value.slice(0, 20)
  const timeCols: string[] = []
  const numericCols: string[] = []
  const categoryCols: string[] = []

  for (const col of allColumnLabels.value) {
    const t = columnTypeMap.value.get(col) || ''
    if (/geom|geog|bytea|blob|json|bool/.test(t)) continue

    let nonNull = 0
    let numHits = 0
    let dateHits = 0
    for (const r of sample) {
      const v = r?.[col]
      if (v == null || v === '') continue
      nonNull++
      if (typeof v === 'number') {
        if (Number.isFinite(v)) numHits++
      } else {
        const s = String(v).trim()
        if (DATE_RE.test(s)) dateHits++
        else if (parseFinite(s) !== null) numHits++
      }
    }
    if (nonNull === 0) continue
    if (/date|time/.test(t) || (dateHits === nonNull && dateHits > 0)) {
      timeCols.push(col)
    } else if (/int|float|double|numeric|decimal|real|number|money/.test(t) || numHits * 10 >= nonNull * 8) {
      numericCols.push(col)
    } else {
      categoryCols.push(col)
    }
  }
  return { timeCols, numericCols, categoryCols }
})

const dimensionOptions = computed(() => {
  const { timeCols, categoryCols } = inferredColumns.value
  return [...timeCols, ...categoryCols]
})

const metricOptions = computed(() => inferredColumns.value.numericCols)

const isNumericColumn = (col: string) => metricOptions.value.includes(col)

const resolvedInitialHint = computed(() => {
  const hint = props.result?.chartHint
  const { timeCols, numericCols, categoryCols } = inferredColumns.value
  const dims = [...timeCols, ...categoryCols]
  const count = rows.value.length

  if (hint?.recommendedType) {
    return {
      recommendedType: hint.recommendedType as ViewMode,
      supportedTypes: (hint.supportedTypes || [hint.recommendedType, 'table']) as ViewMode[],
      xField: hint.xField || dims[0] || numericCols[0] || '',
      yFields: (hint.yFields && hint.yFields.length ? hint.yFields : numericCols.slice(0, 2)).filter((c) =>
        allColumnLabels.value.includes(c),
      ),
      exploratory: Boolean(props.result?.exploratory ?? hint.exploratory),
    }
  }

  if (count === 1 && numericCols.length >= 1 && numericCols.length <= 4 && allColumnLabels.value.length <= 6) {
    return {
      recommendedType: 'kpi' as ViewMode,
      supportedTypes: ['kpi', 'table'] as ViewMode[],
      xField: '',
      yFields: numericCols,
      exploratory: false,
    }
  }
  if (count >= 2 && count <= 80 && timeCols.length > 0 && numericCols.length > 0) {
    return {
      recommendedType: 'line' as ViewMode,
      supportedTypes: ['line', 'bar', 'table'] as ViewMode[],
      xField: timeCols[0],
      yFields: numericCols.slice(0, 3),
      exploratory: false,
    }
  }
  if (count >= 2 && count <= 50 && categoryCols.length > 0 && numericCols.length > 0) {
    const supported: ViewMode[] = ['bar']
    if (numericCols.length === 1 && count <= 10) supported.push('pie')
    supported.push('line')
    if (numericCols.length >= 2) supported.push('scatter')
    supported.push('table')
    return {
      recommendedType: 'bar' as ViewMode,
      supportedTypes: supported,
      xField: categoryCols[0],
      yFields: numericCols.slice(0, 3),
      exploratory: false,
    }
  }
  return {
    recommendedType: 'table' as ViewMode,
    supportedTypes: (count >= 2 && dims.length > 0 && numericCols.length > 0 ? ['table', 'bar', 'line'] : ['table']) as ViewMode[],
    xField: dims[0] || '',
    yFields: numericCols.slice(0, 2),
    exploratory: Boolean(props.result?.exploratory),
  }
})

const MODE_META: Record<ViewMode, { label: string; icon: any }> = {
  kpi: { label: '指标', icon: DashboardOutlined },
  bar: { label: '柱状图', icon: BarChartOutlined },
  line: { label: '折线图', icon: LineChartOutlined },
  pie: { label: '饼图', icon: PieChartOutlined },
  scatter: { label: '散点图', icon: DotChartOutlined },
  table: { label: '表格', icon: TableOutlined },
}

const availableModes = computed(() => {
  const modes = new Set<ViewMode>()
  for (const m of resolvedInitialHint.value.supportedTypes) {
    if (m in MODE_META) modes.add(m as ViewMode)
  }
  if (rows.value.length >= 2 && dimensionOptions.value.length > 0 && metricOptions.value.length > 0) {
    modes.add('bar')
    modes.add('line')
    if (rows.value.length <= 12) modes.add('pie')
  }
  if (rows.value.length >= 3 && metricOptions.value.length >= 2) {
    modes.add('scatter')
  }
  modes.add('table')

  const order: ViewMode[] = ['kpi', 'bar', 'line', 'pie', 'scatter', 'table']
  return order.filter((k) => modes.has(k)).map((key) => ({ key, ...MODE_META[key] }))
})

const activeMode = ref<ViewMode>('table')
const selectedX = ref<string>('')
const selectedYs = ref<string[]>([])
const showSql = ref(false)
const copiedSql = ref(false)
const exploratoryExpanded = ref(false)
const sortKey = ref<string>('')
const sortDir = ref<'asc' | 'desc'>('desc')

const isCollapsedExploratory = computed(
  () => props.compact && resolvedInitialHint.value.exploratory && !exploratoryExpanded.value,
)

const isChartMode = computed(() => ['bar', 'line', 'pie', 'scatter'].includes(activeMode.value))

const xSelectOptions = computed(() =>
  activeMode.value === 'scatter' ? metricOptions.value : dimensionOptions.value.length ? dimensionOptions.value : allColumnLabels.value,
)

const headerTitle = computed(() => {
  const ds = props.result?.datasourceName
  return ds ? `${ds} · 只读 SQL 探查结果` : '只读 SQL 探查结果'
})

const rowCountDisplay = computed(() => {
  const n = props.result?.rowCount ?? rows.value.length
  return Number(n).toLocaleString('zh-Hans-CN')
})

const elapsedDisplay = computed(() => {
  const ms = Number(props.result?.elapsedMs ?? 0)
  return ms >= 1000 ? `${(ms / 1000).toFixed(2)} s` : `${ms} ms`
})

const chartAriaLabel = computed(() => {
  const label = MODE_META[activeMode.value]?.label || '图表'
  return `${label}：横轴 ${selectedX.value || '类目'}，指标 ${selectedYs.value.join('、') || '数值'}`
})

function syncStateFromResult() {
  const init = resolvedInitialHint.value
  activeMode.value = availableModes.value.some((m) => m.key === init.recommendedType) ? init.recommendedType : 'table'
  selectedX.value = init.xField
  selectedYs.value = init.yFields.length ? [...init.yFields] : metricOptions.value.slice(0, 1)
  exploratoryExpanded.value = false
  sortKey.value = ''
}

watch(() => props.result, syncStateFromResult, { immediate: true })

watch(activeMode, (mode) => {
  if (mode === 'scatter') {
    if (!metricOptions.value.includes(selectedX.value) && metricOptions.value.length >= 2) {
      selectedX.value = metricOptions.value[0]
    }
    const other = metricOptions.value.find((m) => m !== selectedX.value) || metricOptions.value[0]
    if (!selectedYs.value.length || selectedYs.value[0] === selectedX.value) {
      selectedYs.value = other ? [other] : []
    } else {
      selectedYs.value = [selectedYs.value[0]]
    }
  } else if (mode === 'pie') {
    if (!dimensionOptions.value.includes(selectedX.value) && dimensionOptions.value.length) {
      selectedX.value = dimensionOptions.value[0]
    }
    if (selectedYs.value.length > 1) {
      selectedYs.value = [selectedYs.value[0]]
    }
  } else if (mode === 'bar' || mode === 'line') {
    if (!dimensionOptions.value.includes(selectedX.value) && dimensionOptions.value.length) {
      selectedX.value = dimensionOptions.value[0]
    }
    if (!selectedYs.value.length && metricOptions.value.length) {
      selectedYs.value = [metricOptions.value[0]]
    }
  }
})

function toggleMetric(col: string) {
  if (activeMode.value === 'pie' || activeMode.value === 'scatter') {
    selectedYs.value = [col]
    return
  }
  const idx = selectedYs.value.indexOf(col)
  if (idx >= 0) {
    if (selectedYs.value.length === 1) return // 至少保留一个指标列
    selectedYs.value = selectedYs.value.filter((c) => c !== col)
  } else {
    selectedYs.value = [...selectedYs.value.slice(0, 4), col]
  }
}

function seriesColor(index: number): string {
  return SERIES_PALETTE[Math.max(0, index) % SERIES_PALETTE.length]
}

const kpiItems = computed(() => {
  const row = rows.value[0] || {}
  const keys = selectedYs.value.length ? selectedYs.value : allColumnLabels.value
  return keys.map((label) => {
    const raw = row[label]
    const num = parseFinite(raw)
    const formatted =
      num !== null
        ? num.toLocaleString('zh-Hans-CN', { maximumFractionDigits: Number.isInteger(num) ? 0 : 2 })
        : formatCell(raw)
    return { label, formatted }
  })
})

function toggleSort(col: string) {
  if (sortKey.value === col) {
    sortDir.value = sortDir.value === 'asc' ? 'desc' : 'asc'
  } else {
    sortKey.value = col
    sortDir.value = isNumericColumn(col) ? 'desc' : 'asc'
  }
}

const sortedRows = computed(() => {
  const list = rows.value.slice(0, 200)
  if (!sortKey.value) return list
  const key = sortKey.value
  const dir = sortDir.value === 'asc' ? 1 : -1
  return [...list].sort((a, b) => {
    const va = a?.[key]
    const vb = b?.[key]
    if (va == null && vb == null) return 0
    if (va == null) return 1
    if (vb == null) return -1
    const na = parseFinite(va)
    const nb = parseFinite(vb)
    if (na !== null && nb !== null) return (na - nb) * dir
    return String(va).localeCompare(String(vb), 'zh-Hans-CN') * dir
  })
})

function isRedactedCell(val: unknown): boolean {
  return val === '[REDACTED]'
}

function formatCell(val: unknown): string {
  if (val === null || val === undefined) return '—'
  if (typeof val === 'number' && Number.isFinite(val)) {
    return val.toLocaleString('zh-Hans-CN', { maximumFractionDigits: Number.isInteger(val) ? 0 : 4 })
  }
  if (typeof val === 'object') return JSON.stringify(val)
  return String(val)
}

// ==================== ECharts 渲染 ====================
const chartEl = ref<HTMLElement | null>(null)
let chartInstance: echarts.ECharts | null = null
let resizeObserver: ResizeObserver | null = null

function buildChartOption(): echarts.EChartsOption {
  const reducedMotion =
    typeof window !== 'undefined' && window.matchMedia?.('(prefers-reduced-motion: reduce)').matches
  const xKey = selectedX.value
  const yKeys = selectedYs.value.length ? selectedYs.value : metricOptions.value.slice(0, 1)
  const dataRows = rows.value.slice(0, 200)

  const baseTooltip: echarts.TooltipComponentOption = {
    confine: true,
    backgroundColor: '#1c1e23',
    borderColor: 'rgba(255, 255, 255, 0.14)',
    borderWidth: 1,
    textStyle: { color: '#ededef', fontSize: 12 },
  }

  if (activeMode.value === 'pie') {
    const yKey = yKeys[0]
    const pieData = dataRows.map((r) => ({
      name: String(r?.[xKey] ?? '未命名'),
      value: parseFinite(r?.[yKey]) ?? 0,
    }))
    return {
      animation: !reducedMotion,
      color: SERIES_PALETTE,
      tooltip: {
        ...baseTooltip,
        trigger: 'item',
        formatter: '{b}：{c} ({d}%)',
      },
      legend: {
        type: 'scroll',
        bottom: 0,
        textStyle: { color: '#a1a1aa', fontSize: 12 },
        pageTextStyle: { color: '#a1a1aa' },
      },
      series: [
        {
          name: yKey,
          type: 'pie',
          radius: ['42%', '70%'],
          center: ['50%', '45%'],
          avoidLabelOverlap: true,
          itemStyle: { borderColor: '#16171b', borderWidth: 2, borderRadius: 4 },
          label: { color: '#ededef', fontSize: 12, formatter: '{b} {d}%' },
          data: pieData,
        },
      ],
    }
  }

  if (activeMode.value === 'scatter') {
    const yKey = yKeys[0]
    const pts = dataRows
      .map((r) => {
        const xv = parseFinite(r?.[xKey])
        const yv = parseFinite(r?.[yKey])
        return xv !== null && yv !== null ? [xv, yv] : null
      })
      .filter((p): p is [number, number] => p !== null)
    return {
      animation: !reducedMotion,
      color: SERIES_PALETTE,
      grid: { left: 48, right: 20, top: 20, bottom: 38, containLabel: true },
      tooltip: {
        ...baseTooltip,
        trigger: 'item',
        formatter: (p: any) => `${xKey}: ${p.value[0]}<br/>${yKey}: ${p.value[1]}`,
      },
      xAxis: {
        type: 'value',
        name: xKey,
        nameLocation: 'middle',
        nameGap: 24,
        nameTextStyle: { color: '#85858e', fontSize: 12 },
        axisLine: { lineStyle: { color: 'rgba(255,255,255,0.12)' } },
        splitLine: { lineStyle: { color: 'rgba(255,255,255,0.06)', type: 'dashed' } },
        axisLabel: { color: '#a1a1aa', fontSize: 12 },
      },
      yAxis: {
        type: 'value',
        name: yKey,
        nameTextStyle: { color: '#85858e', fontSize: 12 },
        splitLine: { lineStyle: { color: 'rgba(255,255,255,0.06)', type: 'dashed' } },
        axisLabel: { color: '#a1a1aa', fontSize: 12 },
      },
      series: [
        {
          type: 'scatter',
          symbolSize: 8,
          itemStyle: { color: '#6aa1ff', opacity: 0.85 },
          data: pts,
        },
      ],
    }
  }

  // bar / line
  const categories = dataRows.map((r) => String(r?.[xKey] ?? ''))
  const needZoom = categories.length > 15
  const isBar = activeMode.value === 'bar'
  const rotate = categories.length > 6 && categories.some((c) => c.length > 4) ? 24 : 0

  return {
    animation: !reducedMotion,
    color: SERIES_PALETTE,
    grid: {
      left: 44,
      right: 16,
      top: yKeys.length > 1 ? 34 : 18,
      bottom: needZoom ? 54 : 32,
      containLabel: true,
    },
    tooltip: {
      ...baseTooltip,
      trigger: 'axis',
      axisPointer: { type: isBar ? 'shadow' : 'line', lineStyle: { color: 'rgba(255,255,255,0.2)' } },
    },
    legend:
      yKeys.length > 1
        ? {
            top: 0,
            left: 0,
            textStyle: { color: '#a1a1aa', fontSize: 12 },
            itemWidth: 10,
            itemHeight: 10,
          }
        : undefined,
    dataZoom: needZoom
      ? [
          {
            type: 'slider',
            height: 16,
            bottom: 6,
            borderColor: 'rgba(255,255,255,0.08)',
            backgroundColor: '#131417',
            fillerColor: 'rgba(106,161,255,0.18)',
            handleStyle: { color: '#6aa1ff', borderColor: '#6aa1ff' },
            textStyle: { color: '#85858e', fontSize: 11 },
            startValue: 0,
            endValue: 14,
          },
        ]
      : undefined,
    xAxis: {
      type: 'category',
      data: categories,
      axisLine: { lineStyle: { color: 'rgba(255,255,255,0.12)' } },
      axisTick: { show: false },
      axisLabel: {
        color: '#a1a1aa',
        fontSize: 12,
        rotate,
        width: 96,
        overflow: 'truncate',
      },
    },
    yAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: 'rgba(255,255,255,0.06)', type: 'dashed' } },
      axisLabel: { color: '#a1a1aa', fontSize: 12 },
    },
    series: yKeys.map((yKey, idx) => ({
      name: yKey,
      type: isBar ? 'bar' : 'line',
      data: dataRows.map((r) => parseFinite(r?.[yKey]) ?? 0),
      barMaxWidth: 32,
      smooth: !isBar && dataRows.length >= 4 ? 0.25 : false,
      showSymbol: !isBar && dataRows.length <= 24,
      symbolSize: 6,
      itemStyle: isBar
        ? { color: seriesColor(idx), borderRadius: [4, 4, 0, 0] }
        : { color: seriesColor(idx) },
      lineStyle: !isBar ? { width: 2, color: seriesColor(idx) } : undefined,
      label:
        isBar && yKeys.length === 1 && categories.length <= 12
          ? {
              show: true,
              position: 'top',
              color: '#ededef',
              fontSize: 11,
              formatter: (p: any) => formatCell(p.value),
            }
          : undefined,
    })),
  }
}

function disposeChart() {
  resizeObserver?.disconnect()
  resizeObserver = null
  if (chartInstance) {
    chartInstance.dispose()
    chartInstance = null
  }
}

async function renderChart() {
  if (!isChartMode.value || isCollapsedExploratory.value) {
    disposeChart()
    return
  }
  await nextTick()
  if (!chartEl.value) return
  if (!chartInstance) {
    chartInstance = echarts.init(chartEl.value)
    if (typeof ResizeObserver !== 'undefined') {
      resizeObserver = new ResizeObserver(() => chartInstance?.resize())
      resizeObserver.observe(chartEl.value)
    }
  }
  chartInstance.setOption(buildChartOption(), true)
}

onMounted(() => {
  void renderChart()
})

watch(
  [activeMode, selectedX, selectedYs, isCollapsedExploratory, rows, () => props.compact],
  () => {
    void renderChart()
  },
  { deep: true },
)

onBeforeUnmount(() => {
  disposeChart()
})

// ==================== 导出与复制 ====================
function csvCell(val: unknown): string {
  const s = val == null ? '' : typeof val === 'object' ? JSON.stringify(val) : String(val)
  if (/[",\r\n]/.test(s)) return '"' + s.replace(/"/g, '""') + '"'
  return s
}

function exportCsv() {
  const cols = allColumnLabels.value
  const lines = [cols.map(csvCell).join(',')]
  for (const r of rows.value) {
    lines.push(cols.map((c) => csvCell(r?.[c])).join(','))
  }
  const blob = new Blob(['\uFEFF' + lines.join('\r\n')], { type: 'text/csv;charset=utf-8' })
  triggerDownload(blob, 'sql-query-result.csv')
}

function exportPng() {
  if (!chartInstance) return
  const dataUrl = chartInstance.getDataURL({
    type: 'png',
    pixelRatio: 2,
    backgroundColor: '#16171b',
  })
  const link = document.createElement('a')
  link.href = dataUrl
  link.download = `sql-chart-${activeMode.value}.png`
  link.click()
}

function triggerDownload(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

async function copySql() {
  if (!sqlText.value) return
  try {
    await navigator.clipboard.writeText(sqlText.value)
    copiedSql.value = true
    setTimeout(() => {
      copiedSql.value = false
    }, 1600)
  } catch {
    // 忽略无剪贴板权限环境
  }
}
</script>

<style scoped>
.sql-viz {
  margin-top: 12px;
  border: 1px solid var(--color-border);
  border-radius: 12px;
  background: var(--color-surface-1);
  color: var(--color-foreground);
  overflow: hidden;
  line-break: strict;
}

.sql-viz-collapsed-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: 40px;
  padding: 6px 12px;
  background: var(--color-surface-2);
}

.sql-viz-collapsed-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  font-size: 13px;
  color: var(--color-text-dim);
}

.sql-viz-title {
  color: var(--color-foreground);
  font-weight: 500;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.sql-viz-stat,
.sql-viz-mono {
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, 'SFMono-Regular', Menlo, Consolas, monospace;
  font-size: 12px;
  color: var(--color-text-muted);
}

.sql-viz-icon {
  color: var(--color-text-muted);
  font-size: 14px;
  flex-shrink: 0;
}

.sql-viz-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 12px;
  border-bottom: 1px solid var(--color-border);
  background: var(--color-surface-2);
}

.sql-viz-tabs {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px;
  border-radius: 8px;
  background: var(--color-surface-0);
  border: 1px solid var(--color-border);
}

.sql-viz-tab {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 10px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--color-text-muted);
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  transition: background-color 150ms ease, color 150ms ease, border-color 150ms ease;
}

.sql-viz-tab:hover {
  color: var(--color-foreground);
}

.sql-viz-tab.active {
  background: var(--color-surface-3);
  border-color: var(--color-border-strong);
  color: var(--color-foreground);
}

.sql-viz-tab:focus-visible,
.sql-viz-btn:focus-visible,
.sql-viz-chip:focus-visible,
.sql-viz-select:focus-visible,
.sql-viz-th-btn:focus-visible {
  outline: 2px solid var(--color-ring);
  outline-offset: 1px;
}

.sql-viz-tab-icon {
  font-size: 13px;
}

.sql-viz-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.sql-viz-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  height: 28px;
  padding: 0 10px;
  border: 1px solid var(--color-border);
  border-radius: 8px;
  background: var(--color-surface-1);
  color: var(--color-text-dim);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  transition: background-color 150ms ease, border-color 150ms ease, color 150ms ease;
}

.sql-viz-btn:hover {
  background: var(--color-surface-3);
  border-color: var(--color-border-strong);
  color: var(--color-foreground);
}

.sql-viz-btn.active {
  background: var(--brand-soft);
  border-color: var(--color-info);
  color: var(--color-info);
}

.sql-viz-btn-icon {
  width: 28px;
  padding: 0;
}

.sql-viz-axes {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  padding: 8px 12px;
  border-bottom: 1px solid var(--color-border);
  background: var(--color-surface-0);
}

.sql-viz-axis-field,
.sql-viz-axis-metrics {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.sql-viz-axis-label {
  font-size: 12px;
  color: var(--color-text-muted);
  white-space: nowrap;
}

.sql-viz-select {
  height: 28px;
  padding: 0 8px;
  border: 1px solid var(--color-border);
  border-radius: 6px;
  background: var(--color-surface-2);
  color: var(--color-foreground);
  font-size: 12px;
  cursor: pointer;
}

.sql-viz-chips {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.sql-viz-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 26px;
  padding: 0 8px;
  border: 1px solid var(--color-border);
  border-radius: 6px;
  background: transparent;
  color: var(--color-text-muted);
  font-size: 12px;
  cursor: pointer;
  transition: background-color 150ms ease, border-color 150ms ease, color 150ms ease;
}

.sql-viz-chip:hover {
  color: var(--color-foreground);
  border-color: var(--color-border-strong);
}

.sql-viz-chip.active {
  background: var(--color-surface-2);
  border-color: var(--color-border-strong);
  color: var(--color-foreground);
}

.sql-viz-chip-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  flex-shrink: 0;
}

.sql-viz-body {
  padding: 12px 16px;
}

.sql-viz-kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(140px, 1fr));
  gap: 12px;
}

.sql-viz-kpi-card {
  padding: 12px 16px;
  border: 1px solid var(--color-border);
  border-radius: 8px;
  background: var(--color-surface-2);
}

.sql-viz-kpi-label {
  font-size: 12px;
  color: var(--color-text-muted);
  margin-bottom: 6px;
}

.sql-viz-kpi-value {
  font-size: 24px;
  font-weight: 600;
  line-height: 1.25;
  color: var(--color-foreground);
  font-variant-numeric: tabular-nums;
}

.sql-viz-chart-shell {
  width: 100%;
}

.sql-viz-chart-canvas {
  width: 100%;
}

.sql-viz-table-wrap {
  width: 100%;
  overflow: auto;
  border: 1px solid var(--color-border);
  border-radius: 8px;
  scrollbar-width: thin;
}

.sql-viz-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12.5px;
  line-height: 1.5;
}

.sql-viz-table thead th {
  position: sticky;
  top: 0;
  z-index: 1;
  background: var(--color-surface-2);
  border-bottom: 1px solid var(--color-border-strong);
  padding: 0;
  text-align: left;
  font-weight: 500;
  color: var(--color-text-dim);
  white-space: nowrap;
}

.sql-viz-table thead th.is-num {
  text-align: right;
}

.sql-viz-th-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  width: 100%;
  padding: 8px 12px;
  border: 0;
  background: transparent;
  color: inherit;
  font: inherit;
  cursor: pointer;
  justify-content: flex-start;
}

.sql-viz-table thead th.is-num .sql-viz-th-btn {
  justify-content: flex-end;
}

.sql-viz-th-btn:hover {
  color: var(--color-foreground);
}

.sql-viz-sort-mark {
  font-size: 11px;
  color: var(--color-text-muted);
}

.sql-viz-table thead th.is-sorted .sql-viz-sort-mark {
  color: var(--color-info);
}

.sql-viz-table tbody td {
  padding: 8px 12px;
  border-bottom: 1px solid var(--color-border);
  color: var(--color-foreground);
  max-width: 320px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.sql-viz-table tbody tr:last-child td {
  border-bottom: 0;
}

.sql-viz-table tbody tr:hover td {
  background: rgba(255, 255, 255, 0.03);
}

.sql-viz-table tbody td.is-num {
  text-align: right;
  font-variant-numeric: tabular-nums;
  font-family: ui-monospace, 'SFMono-Regular', Menlo, Consolas, monospace;
}

.sql-viz-table tbody td.is-redacted {
  color: var(--color-text-muted);
  font-family: ui-monospace, 'SFMono-Regular', Menlo, Consolas, monospace;
  font-size: 12px;
}

.sql-viz-sql-panel {
  border-top: 1px solid var(--color-border);
  background: var(--color-surface-0);
}

.sql-viz-sql-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 12px;
  border-bottom: 1px solid var(--color-border);
}

.sql-viz-sql-label {
  font-size: 12px;
  color: var(--color-text-muted);
}

.sql-viz-sql-code {
  margin: 0;
  padding: 12px 16px;
  max-height: 200px;
  overflow: auto;
  font-family: ui-monospace, 'SFMono-Regular', Menlo, Consolas, monospace;
  font-size: 12px;
  line-height: 1.55;
  color: var(--color-text-dim);
  white-space: pre-wrap;
  word-break: break-word;
}

.sql-viz-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 12px;
  border-top: 1px solid var(--color-border);
  background: var(--color-surface-2);
}

.sql-viz-meta {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 12px;
  color: var(--color-text-muted);
}

.sql-viz-dot {
  color: var(--color-faint);
}

.sql-viz-badges {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.sql-viz-warn {
  font-size: 12px;
  color: var(--color-warning);
  font-variant-numeric: tabular-nums;
}

.sql-viz-notices {
  padding: 8px 12px;
  border-top: 1px solid var(--color-border);
  background: var(--color-surface-0);
  font-size: 12px;
  color: var(--color-text-muted);
}

.sql-viz-notices p {
  margin: 0;
  line-height: 1.6;
}

.sql-viz-notices p + p {
  margin-top: 4px;
}
</style>
