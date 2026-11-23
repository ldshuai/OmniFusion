<template>
  <div>
    <!-- 顶部 4 格 KPI 指标带 -->
    <div class="kpi-strip" v-if="dash">
      <div class="kpi-tile">
        <span class="kpi-tile-label">综合平均质量评分</span>
        <span class="kpi-tile-value" :style="{ color: dash.avgScore >= 90 ? 'var(--status-ok)' : 'var(--status-warn)' }">
          {{ dash.avgScore }} <span style="font-size: 13px; font-weight: 500">分</span>
        </span>
        <span class="kpi-tile-sub">基于全部历史质检报告加权均值</span>
      </div>
      <div class="kpi-tile">
        <span class="kpi-tile-label">质量方案 / 规则库</span>
        <span class="kpi-tile-value">{{ dash.planCount }} / {{ dash.ruleCount }}</span>
        <span class="kpi-tile-sub">支持跨多表多规则统一评分</span>
      </div>
      <div class="kpi-tile">
        <span class="kpi-tile-label">累计质检报告</span>
        <span class="kpi-tile-value">{{ dash.reportCount }}</span>
        <span class="kpi-tile-sub">支持结果同步写入外部数据源</span>
      </div>
      <div class="kpi-tile">
        <span class="kpi-tile-label">待整改异常记录</span>
        <span class="kpi-tile-value" :style="{ color: dash.openErrors > 0 ? 'var(--status-danger)' : 'var(--status-ok)' }">
          {{ dash.openErrors }}
        </span>
        <span class="kpi-tile-sub">{{ dash.openErrors > 0 ? '请在下表在线回写或导出整改' : '当前所有异常已闭环整改' }}</span>
      </div>
    </div>

    <div class="page-card">
      <a-tabs v-model:activeKey="activeTab" @change="onTabChange">
        <!-- ==================== Tab 1: 监控大盘与异常整改 ==================== -->
        <a-tab-pane key="dashboard" tab="质量监控大盘与在线整改">
          <div style="margin-bottom: 14px; display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px">
            <a-space>
              <a-button type="primary" @click="quickRunFirstPlan" :loading="running" :disabled="!plans.length">立即执行质检</a-button>
              <a-button @click="loadAll">刷新大盘</a-button>
            </a-space>
            <a-button @click="exportErrors">导出全部异常数据 Excel</a-button>
          </div>

          <!-- ECharts 5 双图可视化区 -->
          <a-row :gutter="16" style="margin-bottom: 18px">
            <a-col :span="14">
              <div class="chart-panel">
                <div class="chart-title">数据质量评分趋势（含 95 分警戒基准线）</div>
                <div ref="scoreChartRef" style="height: 240px; width: 100%" />
              </div>
            </a-col>
            <a-col :span="10">
              <div class="chart-panel">
                <div class="chart-title">按质量规则异常分布</div>
                <div ref="ruleChartRef" style="height: 240px; width: 100%" />
              </div>
            </a-col>
          </a-row>

          <!-- 异常数据在线整改列表 -->
          <div style="font-weight: 600; font-size: 14px; margin-bottom: 10px; color: var(--text-primary)">
            异常数据在线整改列表
            <span style="font-size: 12px; font-weight: 400; color: var(--text-muted); margin-left: 8px">
              行内输入修正值并点击「确认回写」，直接更新源数据源表并审计留痕
            </span>
          </div>
          <a-table :dataSource="errors" :columns="errCols" rowKey="id" size="small" :pagination="{ pageSize: 8 }">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'bad_value'">
                <code style="color: var(--status-danger); background: #fef2f2; padding: 2px 6px; border-radius: 4px">{{ record.bad_value }}</code>
              </template>
              <template v-else-if="column.key === 'fix_status'">
                <a-tag :color="record.fix_status === 'FIXED' ? 'green' : 'red'">{{ record.fix_status === 'FIXED' ? '已整改' : '待整改' }}</a-tag>
              </template>
              <template v-else-if="column.key === 'fix_action'">
                <a-space v-if="record.fix_status === 'OPEN'">
                  <a-input v-model:value="fixInputs[record.id]" size="small" placeholder="输入修正值" style="width: 150px" />
                  <a-button size="small" type="primary" @click="doFix(record.id)">确认回写</a-button>
                </a-space>
                <span v-else style="color: var(--status-ok); font-size: 12px">已回写：<code>{{ record.fixed_value }}</code></span>
              </template>
            </template>
          </a-table>
        </a-tab-pane>

        <!-- ==================== Tab 2: 质量方案与定时检测 ==================== -->
        <a-tab-pane key="plans" tab="质量方案与定时调度">
          <a-table :dataSource="plans" :columns="planCols" rowKey="id" size="small" :pagination="false" style="margin-bottom: 18px">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'schedule'">
                <a-tag :color="record.enabled ? 'green' : 'default'">{{ record.schedule_type }} {{ record.schedule_expr || '' }}</a-tag>
              </template>
              <template v-else-if="column.key === 'actions'">
                <a-space>
                  <a-button size="small" type="primary" @click="runPlan(record.id)" :loading="running">立即检测</a-button>
                  <a-button size="small" @click="openSchedule(record)">定时策略</a-button>
                </a-space>
              </template>
            </template>
          </a-table>

          <div style="font-weight: 600; margin-bottom: 8px">历史质量检测报告</div>
          <a-table :dataSource="reports" :columns="reportCols" rowKey="id" size="small" :pagination="{ pageSize: 8 }">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'total_score'">
                <a-tag :color="record.total_score >= 95 ? 'green' : 'orange'">{{ record.total_score }} 分</a-tag>
              </template>
            </template>
          </a-table>
        </a-tab-pane>

        <!-- ==================== Tab 3: 质量模型与规则库 ==================== -->
        <a-tab-pane key="config" tab="质量模型与规则库">
          <a-row :gutter="16">
            <a-col :span="12">
              <div style="display: flex; justify-content: space-between; margin-bottom: 10px">
                <span style="font-weight: 600">质量模型（支持配置外部输出数据源）</span>
                <a-button size="small" type="primary" @click="modelModalOpen = true">新建模型</a-button>
              </div>
              <a-table :dataSource="models" :columns="modelCols" rowKey="id" size="small" :pagination="false" />
            </a-col>
            <a-col :span="12">
              <div style="display: flex; justify-content: space-between; margin-bottom: 10px">
                <span style="font-weight: 600">质量规则库</span>
                <a-button size="small" type="primary" @click="ruleModalOpen = true">新建规则</a-button>
              </div>
              <a-table :dataSource="rules" :columns="ruleCols" rowKey="id" size="small" :pagination="false" />
            </a-col>
          </a-row>
        </a-tab-pane>
      </a-tabs>
    </div>

    <!-- 调度弹窗 -->
    <a-modal v-model:open="schedOpen" title="配置质量任务定时策略" @ok="saveSchedule" okText="保存策略">
      <a-form layout="vertical">
        <a-form-item label="调度类型">
          <a-select v-model:value="schedForm.scheduleType">
            <a-select-option value="MANUAL">手动</a-select-option>
            <a-select-option value="INTERVAL">周期执行 (秒)</a-select-option>
            <a-select-option value="CRON">Cron 调度</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item v-if="schedForm.scheduleType !== 'MANUAL'" label="表达式">
          <a-input v-model:value="schedForm.scheduleExpr" placeholder="如 0 0 2 * * ?" />
        </a-form-item>
        <a-form-item label="启用"><a-switch v-model:checked="schedForm.enabled" /></a-form-item>
      </a-form>
    </a-modal>

    <!-- 新建模型弹窗 -->
    <a-modal v-model:open="modelModalOpen" title="新建数据质量模型" @ok="createModel" okText="创建模型">
      <a-form layout="vertical">
        <a-form-item label="模型名称" required><a-input v-model:value="newModel.name" /></a-form-item>
        <a-form-item label="质量结果输出数据源">
          <a-select v-model:value="newModel.outputDatasourceId">
            <a-select-option v-for="ds in datasources" :key="ds.id" :value="ds.id">{{ ds.name }}</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="结果输出表名"><a-input v-model:value="newModel.outputTable" placeholder="dq_result_out" /></a-form-item>
      </a-form>
    </a-modal>

    <!-- 新建规则弹窗 -->
    <a-modal v-model:open="ruleModalOpen" title="新建质量规则" @ok="createRule" okText="创建规则">
      <a-form layout="vertical">
        <a-form-item label="规则名称" required><a-input v-model:value="newRule.name" /></a-form-item>
        <a-form-item label="规则类型">
          <a-select v-model:value="newRule.ruleType">
            <a-select-option value="NOT_NULL">空值检查 (NOT_NULL)</a-select-option>
            <a-select-option value="RANGE">值域检查 (RANGE)</a-select-option>
            <a-select-option value="REGEX">正则规则 (REGEX)</a-select-option>
            <a-select-option value="EMAIL">邮件校验 (EMAIL)</a-select-option>
            <a-select-option value="UNIQUE">唯一性校验 (UNIQUE)</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="错误率告警阈值 (%)"><a-input-number v-model:value="newRule.alertThreshold" style="width:100%" /></a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, nextTick, onMounted, onUnmounted } from 'vue'
import * as echarts from 'echarts'
import { message } from 'ant-design-vue'
import http from '../api/http'

const activeTab = ref('dashboard')
const running = ref(false)
const dash = ref<any>(null)
const plans = ref<any[]>([])
const reports = ref<any[]>([])
const errors = ref<any[]>([])
const models = ref<any[]>([])
const rules = ref<any[]>([])
const datasources = ref<any[]>([])
const fixInputs = reactive<Record<number, string>>({})

const scoreChartRef = ref<HTMLElement>()
const ruleChartRef = ref<HTMLElement>()
let scoreChart: echarts.ECharts | null = null
let ruleChart: echarts.ECharts | null = null

const errCols = [
  { title: 'ID', dataIndex: 'id', width: 60 },
  { title: '数据表', dataIndex: 'table_name', width: 130 },
  { title: '主键', dataIndex: 'pk_value', width: 70 },
  { title: '字段', dataIndex: 'column_name', width: 100 },
  { title: '违规规则', dataIndex: 'rule_name', width: 140 },
  { title: '异常值', key: 'bad_value', width: 110 },
  { title: '状态', key: 'fix_status', width: 90 },
  { title: '在线整改回写', key: 'fix_action' }
]
const planCols = [
  { title: 'ID', dataIndex: 'id', width: 60 },
  { title: '质量方案名称', dataIndex: 'name' },
  { title: '质量模型', dataIndex: 'model_name' },
  { title: '评分告警阈值', dataIndex: 'score_threshold', width: 120 },
  { title: '调度策略', key: 'schedule', width: 180 },
  { title: '操作', key: 'actions', width: 190 }
]
const reportCols = [
  { title: '报告ID', dataIndex: 'id', width: 80 },
  { title: '质量方案', dataIndex: 'plan_name' },
  { title: '综合评分', key: 'total_score', width: 110 },
  { title: '检测行数', dataIndex: 'total_rows', width: 100 },
  { title: '错误行数', dataIndex: 'error_rows', width: 100 },
  { title: '执行时间', dataIndex: 'executed_at', width: 200 }
]
const modelCols = [
  { title: '模型名称', dataIndex: 'name' },
  { title: '输出数据源ID', dataIndex: 'output_datasource_id', width: 120 },
  { title: '结果输出表', dataIndex: 'output_table' }
]
const ruleCols = [
  { title: '规则名称', dataIndex: 'name' },
  { title: '类型', dataIndex: 'rule_type', width: 110 },
  { title: '告警阈值(%)', dataIndex: 'alert_threshold', width: 110 }
]

const renderCharts = () => {
  if (!dash.value) return
  if (scoreChartRef.value) {
    scoreChart = scoreChart || echarts.init(scoreChartRef.value)
    const trend = dash.value.scoreTrend || []
    scoreChart.setOption({
      grid: { top: 24, right: 20, bottom: 28, left: 42 },
      tooltip: { trigger: 'axis' },
      xAxis: { type: 'category', data: trend.map((t: any) => t.time), axisLine: { lineStyle: { color: '#CBD5E1' } }, axisLabel: { color: '#64748B', fontSize: 11 } },
      yAxis: { type: 'value', min: 0, max: 100, splitLine: { lineStyle: { color: '#F1F5F9' } }, axisLabel: { color: '#64748B', fontSize: 11 } },
      series: [{
        name: '综合评分',
        type: 'line',
        smooth: true,
        symbolSize: 7,
        itemStyle: { color: '#0F4C81' },
        lineStyle: { width: 2.5, color: '#0F4C81' },
        areaStyle: { color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [{ offset: 0, color: 'rgba(15,76,129,0.22)' }, { offset: 1, color: 'rgba(15,76,129,0.01)' }]) },
        markLine: { silent: true, symbol: 'none', lineStyle: { type: 'dashed', color: '#D97706' }, data: [{ yAxis: 95, name: '告警线' }] },
        data: trend.map((t: any) => t.score)
      }]
    })
  }
  if (ruleChartRef.value) {
    ruleChart = ruleChart || echarts.init(ruleChartRef.value)
    const byRule = dash.value.byRule || []
    ruleChart.setOption({
      grid: { top: 14, right: 24, bottom: 24, left: 100 },
      tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
      xAxis: { type: 'value', splitLine: { lineStyle: { color: '#F1F5F9' } }, axisLabel: { color: '#64748B', fontSize: 11 } },
      yAxis: { type: 'category', data: byRule.map((r: any) => r.rule_name), axisLine: { lineStyle: { color: '#CBD5E1' } }, axisLabel: { color: '#334155', fontSize: 12 } },
      series: [{
        name: '异常数',
        type: 'bar',
        barWidth: 16,
        itemStyle: { color: '#0D9488', borderRadius: [0, 4, 4, 0] },
        data: byRule.map((r: any) => r.error_count)
      }]
    })
  }
}

const loadAll = async () => {
  const [d, pl, rp, er, md, rl, ds] = await Promise.all([
    http.get('/quality/dashboard'),
    http.get('/quality/plans'),
    http.get('/quality/reports'),
    http.get('/quality/errors'),
    http.get('/quality/models'),
    http.get('/quality/rules'),
    http.get('/datasources')
  ])
  dash.value = d
  plans.value = pl as any
  reports.value = rp as any
  errors.value = er as any
  models.value = md as any
  rules.value = rl as any
  datasources.value = ds as any
  await nextTick()
  renderCharts()
}

const runPlan = async (planId: number) => {
  running.value = true
  try {
    const res: any = await http.post(`/quality/plans/${planId}/run`)
    if (res.alerts?.length) message.warning(`质检完成（评分 ${res.totalScore}），触发 ${res.alerts.length} 条预警`)
    else message.success(`质检完成，综合评分 ${res.totalScore} 分`)
    await loadAll()
  } finally { running.value = false }
}
const quickRunFirstPlan = () => { if (plans.value.length) runPlan(plans.value[0].id) }

const doFix = async (errId: number) => {
  const val = fixInputs[errId]
  if (!val || !val.trim()) { message.warning('请输入修正后的字段值'); return }
  await http.post(`/quality/errors/${errId}/fix`, { newValue: val.trim() })
  message.success('已回写源表并标记为已整改')
  await loadAll()
}

const exportErrors = () => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/quality/errors/export?token=${encodeURIComponent(token)}`, '_blank')
}

const schedOpen = ref(false)
const schedPlanId = ref(0)
const schedForm = reactive({ scheduleType: 'MANUAL', scheduleExpr: '', enabled: false })
const openSchedule = (rec: any) => {
  schedPlanId.value = rec.id
  schedForm.scheduleType = rec.schedule_type || 'MANUAL'
  schedForm.scheduleExpr = rec.schedule_expr || ''
  schedForm.enabled = Boolean(rec.enabled)
  schedOpen.value = true
}
const saveSchedule = async () => {
  await http.post(`/quality/plans/${schedPlanId.value}/schedule`, schedForm)
  message.success('定时策略已保存')
  schedOpen.value = false
  loadAll()
}

const modelModalOpen = ref(false)
const newModel = reactive({ name: '', outputDatasourceId: 1, outputTable: 'dq_result_out', description: '' })
const createModel = async () => {
  await http.post('/quality/models', newModel)
  message.success('质量模型已创建')
  modelModalOpen.value = false
  loadAll()
}

const ruleModalOpen = ref(false)
const newRule = reactive({ name: '', ruleType: 'NOT_NULL', alertThreshold: 5.0, config: {} })
const createRule = async () => {
  await http.post('/quality/rules', newRule)
  message.success('质量规则已创建')
  ruleModalOpen.value = false
  loadAll()
}

const onResize = () => { scoreChart?.resize(); ruleChart?.resize() }
const onTabChange = async () => { await loadAll() }

onMounted(() => {
  loadAll()
  window.addEventListener('resize', onResize)
})

onUnmounted(() => {
  window.removeEventListener('resize', onResize)
  scoreChart?.dispose()
  ruleChart?.dispose()
})
</script>

<style scoped>
.chart-panel {
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-md);
  padding: 14px 16px;
  background: var(--bg-surface);
}

.chart-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
  margin-bottom: 8px;
}
</style>
