<template>
  <div class="monitor-panel">
    <!-- 顶部筛选与控制栏 -->
    <div class="workspace-toolbar monitor-toolbar">
      <div class="monitor-toolbar-left">
        <a-radio-group v-model:value="hours" size="small" @change="loadAll">
          <a-radio-button :value="1">近 1 小时</a-radio-button>
          <a-radio-button :value="24">近 24 小时</a-radio-button>
          <a-radio-button :value="72">近 3 天</a-radio-button>
          <a-radio-button :value="168">近 7 天</a-radio-button>
          <a-radio-button :value="720">近 30 天</a-radio-button>
        </a-radio-group>
        <a-select
          v-model:value="filterServiceId"
          size="small"
          allow-clear
          placeholder="按 API 筛选（联动图表与日志）"
          style="width: 230px"
          aria-label="按 API 筛选"
          @change="onServiceFilterChange"
        >
          <a-select-option v-for="a in apis" :key="a.id" :value="a.id">{{ a.name }} ({{ a.service_code }})</a-select-option>
        </a-select>
      </div>
      <a-space :size="8">
        <a-button size="small" :loading="loadingOverview" @click="loadAll">
          <template #icon><ReloadOutlined /></template>
          刷新大盘
        </a-button>
        <a-button size="small" type="primary" @click="alertModalOpen = true">
          <template #icon><BellOutlined /></template>
          新建告警规则
        </a-button>
      </a-space>
    </div>

    <div class="monitor-body">
      <!-- KPI 统计卡片 -->
      <div v-if="overview" class="monitor-kpi-grid">
        <div class="kpi-tile">
          <span class="kpi-tile-label">活跃 API / 上架产品</span>
          <div class="kpi-tile-value mono-text tabular-num">
            {{ apis.filter(a => a.enabled).length }}
            <span class="kpi-slash">/</span>
            <span class="kpi-secondary">{{ publishedProducts }}</span>
          </div>
          <span class="kpi-tile-sub">在线服务与门户已发布产品</span>
        </div>

        <div class="kpi-tile">
          <span class="kpi-tile-label">窗口调用总数</span>
          <div class="kpi-tile-value mono-text tabular-num">
            {{ Number(overview.summary.totalCalls || 0).toLocaleString() }}
          </div>
          <span class="kpi-tile-sub tabular-num">统计窗口近 {{ hours }} 小时 · {{ categoryCount }} 个分类</span>
        </div>

        <div class="kpi-tile">
          <span class="kpi-tile-label">调用成功率</span>
          <div class="kpi-tile-value mono-text tabular-num" :class="successRateClass(overview.summary.successRate)">
            {{ overview.summary.totalCalls ? overview.summary.successRate : '—' }}<span v-if="overview.summary.totalCalls" class="kpi-unit">%</span>
          </div>
          <span class="kpi-tile-sub">2xx 正常响应占比</span>
        </div>

        <div class="kpi-tile">
          <span class="kpi-tile-label">P95 / P99 响应耗时</span>
          <div class="kpi-tile-value mono-text tabular-num">
            {{ overview.summary.p95LatencyMs }}
            <span class="kpi-slash">/</span>
            <span class="kpi-warn-val">{{ overview.summary.p99LatencyMs }}</span>
            <span class="kpi-unit">ms</span>
          </div>
          <span class="kpi-tile-sub">平均 {{ overview.summary.avgLatencyMs }} ms</span>
        </div>

        <div class="kpi-tile">
          <span class="kpi-tile-label">网关缓存命中率</span>
          <div class="kpi-tile-value mono-text tabular-num kpi-cyan-val">
            {{ overview.summary.cacheHitRate }}<span class="kpi-unit">%</span>
          </div>
          <span class="kpi-tile-sub">网关结果缓存加速</span>
        </div>
      </div>

      <!-- 第一行：调用趋势 + API 分类统计 -->
      <a-row :gutter="14" style="margin-bottom: 14px">
        <a-col :xs="24" :lg="15">
          <section class="monitor-card">
            <div class="dc-section-head">
              <span class="dc-section-title">调用量与异常趋势</span>
              <span class="dc-section-sub">总请求柱状 + 异常次数与平均耗时趋势</span>
            </div>
            <div ref="trendRef" class="chart-box" />
          </section>
        </a-col>
        <a-col :xs="24" :lg="9">
          <section class="monitor-card">
            <div class="dc-section-head">
              <span class="dc-section-title">API 分类统计</span>
              <span class="dc-section-sub">按服务业务分类聚合调用占比</span>
            </div>
            <div ref="categoryRef" class="chart-box" />
          </section>
        </a-col>
      </a-row>

      <!-- 第二行：API 调用排名 + 慢接口 P95 耗时排名 -->
      <a-row :gutter="14" style="margin-bottom: 14px">
        <a-col :xs="24" :lg="12">
          <section class="monitor-card">
            <div class="dc-section-head">
              <span class="dc-section-title">API 调用排名 Top 10</span>
              <span class="dc-section-sub">按调用频次降序</span>
            </div>
            <div ref="topApiRef" class="chart-box" />
          </section>
        </a-col>
        <a-col :xs="24" :lg="12">
          <section class="monitor-card">
            <div class="dc-section-head">
              <span class="dc-section-title">慢接口 P95 耗时 Top 10</span>
              <span class="dc-section-sub">端到端延迟诊断 (ms)</span>
            </div>
            <div ref="slowApiRef" class="chart-box" />
          </section>
        </a-col>
      </a-row>

      <!-- 第三行：状态码分布 + 消费应用调用分布 -->
      <a-row :gutter="14" style="margin-bottom: 14px">
        <a-col :xs="24" :lg="9">
          <section class="monitor-card">
            <div class="dc-section-head">
              <span class="dc-section-title">状态码分布</span>
              <span class="dc-section-sub mono-text">200 / 401 / 403 / 429 / 500</span>
            </div>
            <div ref="statusRef" class="chart-box" />
          </section>
        </a-col>
        <a-col :xs="24" :lg="15">
          <section class="monitor-card">
            <div class="dc-section-head">
              <span class="dc-section-title">消费应用调用分布 Top 10</span>
              <span class="dc-section-sub">按 AppKey 聚合正常与异常次数</span>
            </div>
            <div ref="appUsageRef" class="chart-box" />
          </section>
        </a-col>
      </a-row>

      <!-- 告警规则列表 -->
      <section class="monitor-card" style="margin-bottom: 14px">
        <div class="dc-section-head">
          <div>
            <span class="dc-section-title">异常与慢查询告警规则</span>
            <span class="dc-section-sub" style="margin-left: 10px">复用质量管理多通道告警</span>
          </div>
          <span class="dc-badge tone-slate tabular-num">{{ alertRules.length }} 条规则</span>
        </div>
        <a-table :dataSource="alertRules" :columns="alertCols" rowKey="id" size="small" :pagination="false">
          <template #emptyText>
            <div class="dc-empty" style="padding: 24px 16px">
              <div class="dc-empty-title">暂无服务告警规则</div>
              <div class="dc-empty-desc">点击右上角「新建告警规则」配置错误率、P95 延迟或配额阈值预警。</div>
            </div>
          </template>
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'metric_type'">
              <span class="dc-badge" :class="metricTone(record.metric_type)">{{ metricLabel(record.metric_type) }}</span>
            </template>
            <template v-else-if="column.key === 'threshold_val'">
              <span class="mono-text tabular-num">{{ record.threshold_val }}</span>
            </template>
            <template v-else-if="column.key === 'window_minutes'">
              <span class="mono-text tabular-num">{{ record.window_minutes }}m</span>
            </template>
            <template v-else-if="column.key === 'last_fired_at'">
              <span class="mono-text tabular-num muted-time">{{ record.last_fired_at || '—' }}</span>
            </template>
            <template v-else-if="column.key === 'actions'">
              <a-popconfirm title="确认删除该告警规则？" ok-text="删除" cancel-text="取消" @confirm="deleteAlertRule(record.id)">
                <button type="button" class="row-action danger">删除</button>
              </a-popconfirm>
            </template>
          </template>
        </a-table>
      </section>

      <!-- 调用审计日志明细检索 -->
      <section class="monitor-card">
        <div class="dc-section-head log-head">
          <span class="dc-section-title">API 调用明细与审计日志</span>
          <a-space :size="6" wrap>
            <a-input v-model:value="logFilter.serviceCode" size="small" placeholder="服务编码" style="width: 135px" allow-clear class="mono-text" />
            <a-select v-model:value="logFilter.statusCode" size="small" placeholder="状态码" style="width: 96px" allow-clear>
              <a-select-option :value="200">200</a-select-option>
              <a-select-option :value="401">401</a-select-option>
              <a-select-option :value="403">403</a-select-option>
              <a-select-option :value="429">429</a-select-option>
              <a-select-option :value="500">500</a-select-option>
            </a-select>
            <a-input v-model:value="logFilter.clientIp" size="small" placeholder="来源 IP" style="width: 120px" allow-clear class="mono-text" />
            <a-input-number v-model:value="logFilter.minLatencyMs" size="small" placeholder="最小耗时ms" :min="0" style="width: 112px" />
            <a-button size="small" type="primary" @click="searchLogs(1)">查询</a-button>
            <a-button size="small" @click="exportLogs">
              <template #icon><DownloadOutlined /></template>
              导出 CSV
            </a-button>
          </a-space>
        </div>

        <a-table
          :dataSource="logs.records"
          :columns="logCols"
          rowKey="id"
          size="small"
          :pagination="{ current: logs.page, pageSize: logs.pageSize, total: logs.total, onChange: (p: number) => searchLogs(p) }"
        >
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'service_code'">
              <span class="dc-code-chip">{{ record.service_code }}</span>
            </template>
            <template v-else-if="column.key === 'client_ip'">
              <span class="mono-text tabular-num muted-time">{{ record.client_ip || '—' }}</span>
            </template>
            <template v-else-if="column.key === 'status_code'">
              <span class="dc-badge tabular-num" :class="statusTone(record.status_code)">{{ record.status_code }}</span>
            </template>
            <template v-else-if="column.key === 'latency_ms'">
              <span class="mono-text tabular-num" :class="latencyClass(record.latency_ms)">{{ record.latency_ms }} ms</span>
            </template>
            <template v-else-if="column.key === 'row_count'">
              <span class="mono-text tabular-num">{{ record.row_count ?? 0 }}</span>
            </template>
            <template v-else-if="column.key === 'cache_hit'">
              <span v-if="record.cache_hit" class="dc-badge tone-cyan">HIT</span>
              <span v-else class="muted-time">—</span>
            </template>
            <template v-else-if="column.key === 'called_at'">
              <span class="mono-text tabular-num muted-time">{{ record.called_at || '—' }}</span>
            </template>
          </template>
        </a-table>
      </section>
    </div>

    <!-- 新建告警规则弹窗 -->
    <a-modal
      v-model:open="alertModalOpen"
      title="新建数据服务告警规则"
      ok-text="创建规则"
      cancel-text="取消"
      :confirm-loading="creatingAlert"
      @ok="createAlertRule"
    >
      <a-form layout="vertical">
        <a-form-item label="规则名称" required><a-input v-model:value="newRule.name" placeholder="例如：资料目录接口错误率超 5%" /></a-form-item>
        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="监控范围">
              <a-select v-model:value="newRule.serviceId" allow-clear placeholder="全局所有 API">
                <a-select-option v-for="a in apis" :key="a.id" :value="a.id">{{ a.name }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="告警指标">
              <a-select v-model:value="newRule.metricType">
                <a-select-option value="ERROR_RATE">错误率 (%)</a-select-option>
                <a-select-option value="P95_LATENCY">P95 响应耗时 (ms)</a-select-option>
                <a-select-option value="QUOTA_PCT">应用日配额使用率 (%)</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>
        <a-row :gutter="12">
          <a-col :span="8"><a-form-item label="告警阈值"><a-input-number v-model:value="newRule.thresholdVal" :min="1" style="width: 100%" /></a-form-item></a-col>
          <a-col :span="8"><a-form-item label="窗口(分钟)"><a-input-number v-model:value="newRule.windowMinutes" :min="1" style="width: 100%" /></a-form-item></a-col>
          <a-col :span="8"><a-form-item label="最小样本数"><a-input-number v-model:value="newRule.minCalls" :min="1" style="width: 100%" /></a-form-item></a-col>
        </a-row>
        <a-form-item label="联动外部告警通道（复用质量管理已配通道）">
          <a-select v-model:value="newRule.alertChannelIds" mode="multiple" placeholder="可选：Webhook / 钉钉 / 飞书 / 邮件">
            <a-select-option v-for="c in alertChannels" :key="c.id" :value="c.id">[{{ c.channel_type }}] {{ c.name }}</a-select-option>
          </a-select>
        </a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, nextTick, onMounted, onUnmounted } from 'vue'
import * as echarts from 'echarts'
import { message } from 'ant-design-vue'
import { ReloadOutlined, BellOutlined, DownloadOutlined } from '@ant-design/icons-vue'
import http from '../../api/http'
import { orderSampleServiceCode } from './catalogDisplay'

const props = defineProps<{ apis: any[]; publishedProducts: number }>()

const hours = ref(24)
const filterServiceId = ref<number | undefined>(undefined)
const loadingOverview = ref(false)
const overview = ref<any>(null)
const alertRules = ref<any[]>([])
const alertChannels = ref<any[]>([])
const logs = reactive({ total: 0, page: 1, pageSize: 10, records: [] as any[] })
const logFilter = reactive({ serviceCode: '', statusCode: undefined as number | undefined, clientIp: '', minLatencyMs: undefined as number | undefined })

const trendRef = ref<HTMLElement | null>(null)
const categoryRef = ref<HTMLElement | null>(null)
const topApiRef = ref<HTMLElement | null>(null)
const slowApiRef = ref<HTMLElement | null>(null)
const statusRef = ref<HTMLElement | null>(null)
const appUsageRef = ref<HTMLElement | null>(null)
let charts: echarts.ECharts[] = []

const categoryCount = computed(() => (overview.value?.byCategory || []).length)

const successRateClass = (val: any) => {
  const n = Number(val ?? 100)
  if (n >= 99) return 'kpi-ok-val'
  if (n >= 95) return 'kpi-warn-val'
  return 'kpi-danger-val'
}
const metricLabel = (m: string) => ({ ERROR_RATE: '错误率 %', P95_LATENCY: 'P95 耗时 ms', QUOTA_PCT: '日配额 %' }[m] || m)
const metricTone = (m: string) => ({ ERROR_RATE: 'tone-rose', P95_LATENCY: 'tone-amber', QUOTA_PCT: 'tone-violet' }[m] || 'tone-blue')
const statusTone = (code: any) => {
  const n = Number(code)
  if (n >= 200 && n < 300) return 'tone-emerald'
  if (n === 429) return 'tone-violet'
  if (n >= 400 && n < 500) return 'tone-amber'
  return 'tone-rose'
}
const latencyClass = (ms: any) => {
  const n = Number(ms || 0)
  if (n >= 1000) return 'lat-danger'
  if (n >= 400) return 'lat-warn'
  return 'lat-normal'
}

const alertCols = [
  { title: '规则名称', dataIndex: 'name' },
  { title: '范围', customRender: ({ record }: any) => record.service_name || '全局 API', width: 160 },
  { title: '指标', key: 'metric_type', width: 130 },
  { title: '阈值', key: 'threshold_val', width: 90 },
  { title: '窗口(分)', key: 'window_minutes', width: 90 },
  { title: '上次触发', key: 'last_fired_at', width: 170 },
  { title: '操作', key: 'actions', width: 84, align: 'right' as const }
]
const logCols = [
  { title: '服务编码', key: 'service_code', width: 165 },
  { title: '调用方', dataIndex: 'caller_key', width: 140, ellipsis: true },
  { title: '来源 IP', key: 'client_ip', width: 120 },
  { title: '状态码', key: 'status_code', width: 82 },
  { title: '耗时', key: 'latency_ms', width: 95 },
  { title: '条数', key: 'row_count', width: 72 },
  { title: '缓存', key: 'cache_hit', width: 70 },
  { title: '错误信息', dataIndex: 'error_message', ellipsis: true },
  { title: '调用时间', key: 'called_at', width: 170 }
]

const darkTooltip = {
  backgroundColor: 'rgba(10, 18, 36, 0.96)',
  borderColor: '#355585',
  borderWidth: 1,
  textStyle: { color: '#e9eff8', fontSize: 12 }
}

const CATEGORY_COLORS = ['#689fff', '#34d399', '#fbbf24', '#a78bfa', '#38bdf8', '#fb7185', '#f97316']

const statusPieColor = (code: string) => {
  if (code.startsWith('2')) return '#34d399'
  if (code === '429') return '#a78bfa'
  if (code.startsWith('4')) return '#fbbf24'
  return '#f87171'
}

const emptyGraphic = (text: string) => ({
  type: 'text',
  left: 'center',
  top: 'middle',
  style: { text, fill: '#7286a8', fontSize: 12 }
})

const renderCharts = () => {
  charts.forEach((c) => c.dispose())
  charts = []
  if (!overview.value) return

  // 1. 调用量与异常趋势（双轴：调用/异常 + 平均耗时）
  if (trendRef.value) {
    const c = echarts.init(trendRef.value)
    const rows = overview.value.trend || []
    c.setOption({
      backgroundColor: 'transparent',
      graphic: rows.length ? undefined : emptyGraphic('当前窗口暂无调用趋势数据'),
      tooltip: { trigger: 'axis', ...darkTooltip },
      legend: { data: ['总调用', '异常次数', '平均耗时(ms)'], textStyle: { color: '#8ea3c2', fontSize: 11 }, top: 0 },
      grid: { left: 46, right: 48, top: 34, bottom: 26 },
      xAxis: {
        type: 'category',
        data: rows.map((r: any) => r.bucket),
        axisLine: { lineStyle: { color: '#263f66' } },
        axisLabel: { color: '#8ea3c2', fontSize: 10 }
      },
      yAxis: [
        {
          type: 'value',
          name: '次',
          nameTextStyle: { color: '#7286a8', fontSize: 10 },
          axisLabel: { color: '#8ea3c2', fontSize: 11 },
          splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.48)' } }
        },
        {
          type: 'value',
          name: 'ms',
          nameTextStyle: { color: '#7286a8', fontSize: 10 },
          axisLabel: { color: '#fbbf24', fontSize: 10 },
          splitLine: { show: false }
        }
      ],
      series: [
        { name: '总调用', type: 'bar', barMaxWidth: 24, data: rows.map((r: any) => Number(r.total || 0)), itemStyle: { color: '#3b82f6', borderRadius: [4, 4, 0, 0] } },
        { name: '异常次数', type: 'line', smooth: true, data: rows.map((r: any) => Number(r.errors || 0)), itemStyle: { color: '#f87171' }, lineStyle: { width: 2 } },
        { name: '平均耗时(ms)', type: 'line', yAxisIndex: 1, smooth: true, data: rows.map((r: any) => Number(r.avg_latency || 0)), itemStyle: { color: '#fbbf24' }, lineStyle: { width: 1.8, type: 'dashed' } }
      ]
    })
    charts.push(c)
  }

  // 2. API 分类统计环形图
  if (categoryRef.value) {
    const c = echarts.init(categoryRef.value)
    const rows = overview.value.byCategory || []
    const hasCalls = rows.some((r: any) => Number(r.call_count || 0) > 0)
    c.setOption({
      backgroundColor: 'transparent',
      graphic: rows.length ? undefined : emptyGraphic('暂无 API 分类统计'),
      tooltip: {
        trigger: 'item',
        ...darkTooltip,
        formatter: (p: any) => {
          const d = p.data
          return `${d.name}<br/>API 数量：${d.apiCount} 个<br/>调用次数：${d.callCount} 次<br/>异常次数：${d.errorCount} 次`
        }
      },
      legend: { bottom: 0, textStyle: { color: '#8ea3c2', fontSize: 11 } },
      series: [{
        type: 'pie',
        radius: ['46%', '72%'],
        center: ['50%', '44%'],
        itemStyle: { borderColor: '#0c1830', borderWidth: 2 },
        label: { color: '#c8d6e5', fontSize: 11, formatter: '{b}: {d}%' },
        data: rows.map((r: any, idx: number) => ({
          name: r.category || '通用服务',
          value: hasCalls ? Number(r.call_count || 0) : Number(r.api_count || 0),
          apiCount: Number(r.api_count || 0),
          callCount: Number(r.call_count || 0),
          errorCount: Number(r.error_count || 0),
          itemStyle: { color: CATEGORY_COLORS[idx % CATEGORY_COLORS.length] }
        }))
      }]
    })
    charts.push(c)
  }

  // 3. API 调用排名 Top 10（独立量纲）
  if (topApiRef.value) {
    const c = echarts.init(topApiRef.value)
    const rows = (overview.value.topApis || []).slice().reverse()
    c.setOption({
      backgroundColor: 'transparent',
      graphic: rows.length ? undefined : emptyGraphic('当前窗口暂无接口调用记录'),
      tooltip: {
        trigger: 'axis',
        ...darkTooltip,
        formatter: (params: any) => {
          const item = params?.[0]
          if (!item) return ''
          const raw = rows[item.dataIndex]
          return `${raw.name} (${raw.service_code})<br/>调用次数：${raw.call_count}<br/>异常次数：${raw.error_count || 0}<br/>平均耗时：${raw.avg_latency} ms`
        }
      },
      grid: { left: 124, right: 32, top: 14, bottom: 24 },
      xAxis: {
        type: 'value',
        axisLabel: { color: '#8ea3c2', fontSize: 11 },
        splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.48)' } }
      },
      yAxis: {
        type: 'category',
        data: rows.map((r: any) => r.service_code),
        axisLine: { lineStyle: { color: '#263f66' } },
        axisLabel: { color: '#c8d6e5', fontSize: 11, width: 112, overflow: 'truncate' }
      },
      series: [{
        name: '调用量',
        type: 'bar',
        barMaxWidth: 16,
        data: rows.map((r: any) => Number(r.call_count || 0)),
        label: { show: true, position: 'right', color: '#93c5fd', fontSize: 11 },
        itemStyle: {
          color: new echarts.graphic.LinearGradient(0, 0, 1, 0, [
            { offset: 0, color: '#165dff' },
            { offset: 1, color: '#689fff' }
          ]),
          borderRadius: [0, 4, 4, 0]
        }
      }]
    })
    charts.push(c)
  }

  // 4. 慢接口 P95 耗时 Top 10（独立量纲）
  if (slowApiRef.value) {
    const c = echarts.init(slowApiRef.value)
    const rows = (overview.value.slowApis || []).slice().reverse()
    c.setOption({
      backgroundColor: 'transparent',
      graphic: rows.length ? undefined : emptyGraphic('当前窗口暂无耗时样本'),
      tooltip: {
        trigger: 'axis',
        ...darkTooltip,
        formatter: (params: any) => {
          const item = params?.[0]
          if (!item) return ''
          const raw = rows[item.dataIndex]
          return `${raw.name} (${raw.service_code})<br/>P95 耗时：${raw.p95_latency} ms<br/>调用次数：${raw.call_count}`
        }
      },
      grid: { left: 124, right: 44, top: 14, bottom: 24 },
      xAxis: {
        type: 'value',
        axisLabel: { color: '#8ea3c2', fontSize: 11, formatter: '{value}ms' },
        splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.48)' } }
      },
      yAxis: {
        type: 'category',
        data: rows.map((r: any) => r.service_code),
        axisLine: { lineStyle: { color: '#263f66' } },
        axisLabel: { color: '#c8d6e5', fontSize: 11, width: 112, overflow: 'truncate' }
      },
      series: [{
        name: 'P95(ms)',
        type: 'bar',
        barMaxWidth: 16,
        data: rows.map((r: any) => Number(r.p95_latency || 0)),
        label: { show: true, position: 'right', color: '#fcd34d', fontSize: 11, formatter: '{c}ms' },
        itemStyle: {
          color: new echarts.graphic.LinearGradient(0, 0, 1, 0, [
            { offset: 0, color: '#d97706' },
            { offset: 1, color: '#fbbf24' }
          ]),
          borderRadius: [0, 4, 4, 0]
        }
      }]
    })
    charts.push(c)
  }

  // 5. 状态码分布
  if (statusRef.value) {
    const c = echarts.init(statusRef.value)
    const rows = overview.value.statusDist || []
    c.setOption({
      backgroundColor: 'transparent',
      graphic: rows.length ? undefined : emptyGraphic('暂无状态码分布'),
      tooltip: { trigger: 'item', ...darkTooltip },
      legend: { bottom: 0, textStyle: { color: '#8ea3c2', fontSize: 11 } },
      series: [{
        type: 'pie',
        radius: ['46%', '72%'],
        center: ['50%', '44%'],
        itemStyle: { borderColor: '#0c1830', borderWidth: 2 },
        label: { color: '#c8d6e5', fontSize: 11, formatter: '{b}: {c}' },
        data: rows.map((r: any) => {
          const name = String(r.status_code)
          return { name, value: Number(r.cnt || 0), itemStyle: { color: statusPieColor(name) } }
        })
      }]
    })
    charts.push(c)
  }

  // 6. 消费应用调用分布
  if (appUsageRef.value) {
    const c = echarts.init(appUsageRef.value)
    const rows = overview.value.appUsage || []
    c.setOption({
      backgroundColor: 'transparent',
      graphic: rows.length ? undefined : emptyGraphic('暂无应用调用统计'),
      tooltip: { trigger: 'axis', ...darkTooltip },
      legend: { data: ['正常调用', '异常次数'], textStyle: { color: '#8ea3c2', fontSize: 11 }, top: 0 },
      grid: { left: 46, right: 20, top: 32, bottom: 34 },
      xAxis: {
        type: 'category',
        data: rows.map((r: any) => r.app_name),
        axisLine: { lineStyle: { color: '#263f66' } },
        axisLabel: { color: '#c8d6e5', fontSize: 10, rotate: 14, width: 92, overflow: 'truncate' }
      },
      yAxis: {
        type: 'value',
        axisLabel: { color: '#8ea3c2', fontSize: 11 },
        splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.48)' } }
      },
      series: [
        {
          name: '正常调用',
          type: 'bar',
          stack: 'app',
          barMaxWidth: 28,
          data: rows.map((r: any) => Math.max(0, Number(r.call_count || 0) - Number(r.error_count || 0))),
          itemStyle: { color: '#34d399', borderRadius: [3, 3, 0, 0] }
        },
        {
          name: '异常次数',
          type: 'bar',
          stack: 'app',
          barMaxWidth: 28,
          data: rows.map((r: any) => Number(r.error_count || 0)),
          itemStyle: { color: '#f87171', borderRadius: [3, 3, 0, 0] }
        }
      ]
    })
    charts.push(c)
  }
}

const handleResize = () => {
  charts.forEach((c) => c.resize())
}

const loadOverview = async () => {
  loadingOverview.value = true
  try {
    overview.value = await http.get('/service/monitor/overview', {
      params: { excludeServiceCode: orderSampleServiceCode, hours: hours.value, serviceId: filterServiceId.value }
    })
    await nextTick()
    renderCharts()
  } finally {
    loadingOverview.value = false
  }
}

const onServiceFilterChange = () => {
  const hit = props.apis.find((a) => a.id === filterServiceId.value)
  logFilter.serviceCode = hit ? hit.service_code : ''
  loadOverview()
  searchLogs(1)
}

const searchLogs = async (page = 1) => {
  const res: any = await http.get('/service/monitor/logs', {
    params: {
      hours: hours.value,
      page,
      pageSize: logs.pageSize,
      excludeServiceCode: orderSampleServiceCode,
      serviceCode: logFilter.serviceCode || undefined,
      statusCode: logFilter.statusCode,
      clientIp: logFilter.clientIp || undefined,
      minLatencyMs: logFilter.minLatencyMs
    }
  })
  logs.total = res.total || 0
  logs.page = res.page || 1
  logs.records = res.records || []
}

const exportLogs = () => {
  const token = localStorage.getItem('dc_token') || ''
  const qs = new URLSearchParams({ hours: String(hours.value), token, excludeServiceCode: orderSampleServiceCode })
  if (logFilter.serviceCode) qs.set('serviceCode', logFilter.serviceCode)
  if (logFilter.statusCode) qs.set('statusCode', String(logFilter.statusCode))
  if (logFilter.clientIp) qs.set('clientIp', logFilter.clientIp)
  if (logFilter.minLatencyMs) qs.set('minLatencyMs', String(logFilter.minLatencyMs))
  window.open(`/api/service/monitor/logs/export?${qs.toString()}`, '_blank')
}

const loadAlertRules = async () => {
  alertRules.value = ((await http.get('/service/alert-rules')) as any[]).filter(r => r.service_code !== orderSampleServiceCode)
  try { alertChannels.value = (await http.get('/quality/alert-channels')) as any } catch { alertChannels.value = [] }
}

const alertModalOpen = ref(false)
const creatingAlert = ref(false)
const newRule = reactive({ name: '', serviceId: undefined as number | undefined, metricType: 'ERROR_RATE', thresholdVal: 5, windowMinutes: 5, minCalls: 10, alertChannelIds: [] as number[] })
const createAlertRule = async () => {
  if (!newRule.name.trim()) {
    message.warning('请输入告警规则名称')
    return
  }
  creatingAlert.value = true
  try {
    await http.post('/service/alert-rules', newRule)
    message.success('告警规则已创建')
    alertModalOpen.value = false
    newRule.name = ''
    loadAlertRules()
  } finally {
    creatingAlert.value = false
  }
}
const deleteAlertRule = async (id: number) => {
  await http.delete(`/service/alert-rules/${id}`)
  loadAlertRules()
}

const loadAll = async () => {
  await Promise.all([loadOverview(), searchLogs(1), loadAlertRules()])
}

defineExpose({ refresh: loadAll, resize: handleResize })

onMounted(() => {
  loadAll()
  window.addEventListener('resize', handleResize)
})
onUnmounted(() => {
  window.removeEventListener('resize', handleResize)
  charts.forEach((c) => c.dispose())
})
</script>

<style scoped>
.monitor-toolbar-left {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}

.monitor-body {
  padding: 16px 20px 24px;
}

.monitor-kpi-grid {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}

@media (max-width: 1200px) {
  .monitor-kpi-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 720px) {
  .monitor-kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

.kpi-slash {
  color: var(--color-faint);
  font-weight: 400;
  margin: 0 2px;
}

.kpi-secondary {
  color: var(--color-info);
}

.kpi-unit {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-muted);
  margin-left: 3px;
}

.kpi-ok-val { color: #4ade80; }
.kpi-warn-val { color: #fbbf24; }
.kpi-danger-val { color: #f87171; }
.kpi-cyan-val { color: #7dd3fc; }

.monitor-card {
  background: linear-gradient(180deg, rgba(17, 31, 58, 0.85), rgba(12, 24, 48, 0.94));
  border: 1px solid var(--color-border);
  border-radius: 10px;
  padding: 14px 16px;
}

.chart-box {
  height: 224px;
  width: 100%;
}

.log-head {
  flex-wrap: wrap;
}

.muted-time {
  font-size: 12px;
  color: var(--text-muted);
}

.lat-normal { color: var(--text-secondary); }
.lat-warn { color: #fbbf24; font-weight: 600; }
.lat-danger { color: #f87171; font-weight: 600; }
</style>
