<template>
  <div class="hub-page">
    <!-- 52px 紧凑单条运维指标带 -->
    <div class="telemetry-strip">
      <div class="telemetry-group">
        <div class="telemetry-item">
          <span class="telemetry-label">全部任务</span>
          <span class="telemetry-value tabular-num">{{ allTasks.length }}</span>
          <span class="telemetry-sub tabular-num">离线 {{ countByMode.etl }} · 实时 {{ countByMode.realtime }} · 爬虫 {{ countByMode.spider }}</span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item" style="align-items: center">
          <span class="telemetry-label">运行中实时流</span>
          <span class="glow-pill tabular-num" :class="runningRealtimeCount > 0 ? 'ok' : 'muted'" style="height: 20px">
            <span class="dot" :class="{ pulse: runningRealtimeCount > 0 }" />
            {{ runningRealtimeCount }} 个运行中
          </span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item">
          <span class="telemetry-label">定时调度</span>
          <span class="telemetry-value tabular-num" style="color: var(--color-info)">{{ scheduledCount }}</span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item">
          <span class="telemetry-label">实时消息吞吐</span>
          <span class="telemetry-value mono-text tabular-num" style="font-size: 16px">{{ totalRealtimeIn.toLocaleString() }}</span>
          <span class="telemetry-sub">msg</span>
        </div>
      </div>
      <span class="telemetry-sub">点击任务进入 Vue Flow 可视化编排画布</span>
    </div>

    <!-- 主任务清单工作面 -->
    <div class="workspace-frame hub-workspace">
      <!-- 顶部三模式切换条 -->
      <div class="mode-tab-strip" role="tablist" aria-label="按采集与整编模式筛选">
        <button
          v-for="tab in modeTabs"
          :key="tab.value"
          type="button"
          role="tab"
          class="mode-tab-btn"
          :class="[`tone-${tab.tone}`, { active: modeFilter === tab.value }]"
          :aria-selected="modeFilter === tab.value"
          @click="selectModeTab(tab.value)"
        >
          <component :is="tab.icon" class="mode-tab-icon" aria-hidden="true" />
          <span class="mode-tab-label">{{ tab.label }}</span>
          <span class="mode-tab-count tabular-num">{{ tab.count }}</span>
        </button>
      </div>

      <div class="workspace-toolbar">
        <div class="toolbar-hint">
          <span class="dc-badge" :class="`tone-${activeTabMeta.tone}`">{{ activeTabMeta.label }}</span>
          <span class="toolbar-hint-text">{{ activeTabMeta.hint }}</span>
        </div>
        <div class="hub-toolbar-actions">
          <a-input-search
            v-model:value="keyword"
            placeholder="按任务名称或描述搜索..."
            class="hub-search-input"
            allow-clear
          />
          <a-tooltip title="刷新任务状态">
            <a-button :loading="loading" aria-label="刷新任务列表" @click="loadAll">
              <template #icon><ReloadOutlined /></template>
              刷新
            </a-button>
          </a-tooltip>
          <a-button type="primary" @click="openCreateModal">
            <template #icon><PlusOutlined /></template>
            新建任务
          </a-button>
        </div>
      </div>

      <a-table
        :dataSource="filteredTasks"
        :columns="columns"
        rowKey="uid"
        :loading="loading"
        size="middle"
        :scroll="{ x: 920 }"
        :pagination="{ pageSize: 12, hideOnSinglePage: true, showSizeChanger: false }"
      >
        <template #emptyText>
          <div class="dc-empty">
            <div class="dc-empty-icon">
              <SearchOutlined v-if="hasActiveFilter" />
              <ApartmentOutlined v-else />
            </div>
            <div class="dc-empty-title">
              {{ hasActiveFilter ? '没有匹配的编排任务' : '暂无采集与整编任务' }}
            </div>
            <div class="dc-empty-desc">
              {{
                hasActiveFilter
                  ? '尝试切换运行模式或清空搜索关键词。'
                  : '支持离线批处理 ETL、常驻实时流接入以及可视化网络爬虫采集，创建后即可在画布中拖拉拽编排。'
              }}
            </div>
            <div class="hub-empty-actions">
              <a-button v-if="hasActiveFilter" @click="resetFilters">清空筛选</a-button>
              <a-button v-else type="primary" @click="openCreateModal">
                <template #icon><PlusOutlined /></template>
                新建首个任务
              </a-button>
            </div>
          </div>
        </template>

        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'name'">
            <div class="task-name-cell">
              <span class="dc-glyph" :class="`tone-${modeMeta[record.mode as Mode].tone}`" aria-hidden="true">
                <component :is="modeMeta[record.mode as Mode].icon" />
              </span>
              <div class="task-name-body">
                <button type="button" class="task-name-trigger" @click="openCanvas(record)">
                  {{ record.name }}
                </button>
                <div class="task-name-desc" :title="record.description">
                  {{ record.description || modeMeta[record.mode as Mode].defaultDesc }}
                </div>
              </div>
            </div>
          </template>

          <template v-else-if="column.key === 'mode'">
            <span class="dc-badge" :class="`tone-${modeMeta[record.mode as Mode].tone}`">
              {{ modeMeta[record.mode as Mode].label }}
            </span>
          </template>

          <template v-else-if="column.key === 'status'">
            <template v-if="record.mode === 'realtime'">
              <div class="status-stack">
                <div class="status-row">
                  <span class="glow-pill" :class="record.status === 'RUNNING' ? 'ok' : 'muted'">
                    <span class="dot" :class="{ pulse: record.status === 'RUNNING' }" />
                    {{ record.status === 'RUNNING' ? '运行中' : record.status === 'STOPPING' ? '停止中' : record.status === 'STOPPED' ? '已停止' : '状态待核实' }}
                  </span>
                  <span v-if="record.liveMetrics" class="metrics-inline mono-text tabular-num">
                    入 {{ record.liveMetrics.inCount || 0 }} / 出 {{ record.liveMetrics.outCount || 0 }}
                  </span>
                </div>
              </div>
            </template>
            <template v-else>
              <div class="status-stack">
                <template v-if="record.enabled && record.schedule_type && record.schedule_type !== 'MANUAL'">
                  <a-tooltip :title="`点击调整调度策略 · ${record.schedule_type}: ${record.schedule_expr || ''}`">
                    <button type="button" class="sched-trigger-btn" @click="openSchedule(record)">
                      <span class="glow-pill info">
                        <span class="dot" />
                        定时 · {{ formatScheduleSummary(record.schedule_type, record.schedule_expr) }}
                      </span>
                    </button>
                  </a-tooltip>
                  <span v-if="record.schedule_expr" class="dc-code-chip sched-expr-chip tabular-num" :title="record.schedule_expr">
                    {{ record.schedule_expr }}
                  </span>
                </template>
                <span v-else class="glow-pill muted">手动触发</span>
              </div>
            </template>
          </template>

          <template v-else-if="column.key === 'updated_at'">
            <span class="time-cell mono-text tabular-num">
              {{ formatTime(record.updated_at || record.created_at) }}
            </span>
          </template>

          <template v-else-if="column.key === 'actions'">
            <div class="hub-action-group">
              <button type="button" class="row-action primary" @click="openCanvas(record)">进入画布</button>

              <!-- 实时流启停 -->
              <template v-if="record.mode === 'realtime'">
                <button
                  v-if="record.status === 'STOPPED'"
                  type="button"
                  class="row-action"
                  :disabled="busyKey === record.uid"
                  @click="toggleRealtime(record, true)"
                >启动</button>
                <button
                  v-else-if="record.status === 'RUNNING' && record.executionId"
                  type="button"
                  class="row-action danger"
                  :disabled="busyKey === record.uid"
                  @click="toggleRealtime(record, false)"
                >停止</button>
              </template>

              <!-- 离线与爬虫快捷运行 / 调度 / 历史 -->
              <template v-else>
                <button type="button" class="row-action" :disabled="busyKey === record.uid" @click="runOnce(record)">运行</button>
                <button type="button" class="row-action" @click="openSchedule(record)">调度</button>
                <button type="button" class="row-action" @click="openHistory(record)">历史</button>
              </template>

              <a-popconfirm title="确认删除该任务？此操作不可撤销。" ok-text="删除" cancel-text="取消" @confirm="deleteTask(record)">
                <button type="button" class="row-action danger">删除</button>
              </a-popconfirm>
            </div>
          </template>
        </template>
      </a-table>
    </div>

    <!-- 新建任务三选一卡片弹窗 -->
    <a-modal
      v-model:open="createOpen"
      @ok="confirmCreate"
      okText="创建并进入画布"
      cancelText="取消"
      :confirmLoading="creating"
      width="660px"
    >
      <template #title>
        <div class="hub-modal-title">
          <span class="dc-glyph sm" :class="`tone-${modeMeta[createForm.mode].tone}`" aria-hidden="true">
            <component :is="modeMeta[createForm.mode].icon" />
          </span>
          <span>新建采集与整编任务</span>
        </div>
      </template>

      <div class="dc-section-head">
        <span class="dc-section-title">选择运行模式</span>
        <span class="dc-section-sub">创建后进入沉浸式画布拖拉拽编排</span>
      </div>

      <div class="create-mode-grid">
        <button
          v-for="opt in modeOptions"
          :key="opt.mode"
          type="button"
          class="create-mode-card"
          :class="[`tone-${opt.tone}`, { active: createForm.mode === opt.mode }]"
          :aria-pressed="createForm.mode === opt.mode"
          @click="createForm.mode = opt.mode"
        >
          <div class="mode-card-top">
            <span class="dc-glyph sm" :class="`tone-${opt.tone}`" aria-hidden="true">
              <component :is="opt.icon" />
            </span>
            <span class="dc-badge" :class="`tone-${opt.tone}`">{{ opt.badge }}</span>
          </div>
          <div class="mode-card-title">{{ opt.title }}</div>
          <div class="mode-card-desc">{{ opt.desc }}</div>
        </button>
      </div>

      <div class="dc-section-head" style="margin-top: 16px">
        <span class="dc-section-title">任务基础信息</span>
      </div>
      <a-form layout="vertical">
        <a-form-item label="任务名称" required>
          <a-input
            v-model:value="createForm.name"
            placeholder="请输入清晰的任务名称，例如：地名清洗与分类汇总"
            @pressEnter="confirmCreate"
          />
        </a-form-item>
        <a-form-item v-if="createForm.mode !== 'realtime'" label="任务说明（可选）">
          <a-input v-model:value="createForm.description" placeholder="简述数据来源与加工目标" />
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 可视化调度策略配置弹窗（离线批 & 网络爬虫共用） -->
    <ScheduleConfigModal
      v-model:open="schedOpen"
      :task-name="schedTarget?.name"
      :mode="schedTarget?.mode === 'spider' ? 'spider' : 'etl'"
      :schedule-type="schedForm.scheduleType"
      :schedule-expr="schedForm.scheduleExpr"
      :enabled="schedForm.enabled"
      :saving="schedSaving"
      @save="saveSchedule"
    />

    <!-- 运行历史与节点日志抽屉 -->
    <a-drawer v-model:open="historyOpen" width="800px">
      <template #title>
        <div class="hub-modal-title" v-if="historyTarget">
          <span class="dc-glyph sm" :class="`tone-${modeMeta[historyTarget.mode].tone}`" aria-hidden="true">
            <HistoryOutlined />
          </span>
          <span>运行历史</span>
          <span class="drawer-task-name">{{ historyTarget.name }}</span>
          <span class="dc-badge" :class="`tone-${modeMeta[historyTarget.mode].tone}`">
            {{ modeMeta[historyTarget.mode].label }}
          </span>
        </div>
      </template>

      <div class="history-toolbar">
        <div class="history-summary tabular-num">
          共 <strong>{{ historyInstances.length }}</strong> 条执行记录（展示最近 100 次实例）
        </div>
        <a-button size="small" :loading="historyLoading" @click="loadHistory">
          <template #icon><ReloadOutlined /></template>
          刷新记录
        </a-button>
      </div>

      <a-table
        :dataSource="historyInstances"
        :columns="histCols"
        rowKey="id"
        :loading="historyLoading"
        size="small"
        :pagination="{ pageSize: 12, hideOnSinglePage: true }"
      >
        <template #emptyText>
          <div class="dc-empty" style="padding: 36px 16px">
            <div class="dc-empty-icon"><HistoryOutlined /></div>
            <div class="dc-empty-title">暂无执行记录</div>
            <div class="dc-empty-desc">该任务尚未运行过，可在列表页或画布中触发一次执行。</div>
          </div>
        </template>
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'id'">
            <span class="mono-text tabular-num" style="color: var(--text-muted)">#{{ record.id }}</span>
          </template>
          <template v-else-if="column.key === 'trigger_type'">
            <span class="dc-badge tone-slate">{{ record.trigger_type || 'MANUAL' }}</span>
          </template>
          <template v-else-if="column.key === 'status'">
            <span class="glow-pill" :class="statusPillClass(record.status)">
              <span class="dot" />
              {{ record.status }}
            </span>
          </template>
          <template v-else-if="column.key === 'rows'">
            <span class="mono-text tabular-num" style="color: var(--text-secondary)">
              {{ record.input_rows ?? 0 }} / {{ record.output_rows ?? 0 }}
            </span>
          </template>
          <template v-else-if="column.key === 'duration'">
            <span class="mono-text tabular-num" style="color: var(--text-secondary)">
              {{ formatDuration(record) }}
            </span>
          </template>
          <template v-else-if="column.key === 'started_at'">
            <span class="mono-text tabular-num" style="font-size: 12px; color: var(--text-muted)">
              {{ formatTime(record.started_at) }}
            </span>
          </template>
          <template v-else-if="column.key === 'actions'">
            <div class="hub-action-group">
              <button type="button" class="row-action primary" @click="viewNodeLogs(record.id)">节点日志</button>
              <button type="button" class="row-action" @click="rerunInst(record.id)">重跑</button>
            </div>
          </template>
        </template>
      </a-table>
    </a-drawer>

    <!-- 节点执行日志明细弹窗 -->
    <a-modal v-model:open="nodeLogsOpen" :footer="null" width="840px">
      <template #title>
        <div class="hub-modal-title" style="display: flex; align-items: center; gap: 8px; padding-right: 28px">
          <span class="dc-glyph sm tone-blue" aria-hidden="true"><CodeOutlined /></span>
          <span>节点执行日志明细</span>
          <span v-if="currentLogInstId" class="dc-badge tone-slate tabular-num">实例 #{{ currentLogInstId }}</span>
          <span class="dc-badge tone-slate tabular-num">{{ nodeLogs.length }} 个节点</span>
          <button
            v-if="currentLogInstId && aiStore.capabilities.enabled && aiStore.capabilities.features.opsDiagnosis"
            type="button"
            class="row-action primary"
            style="margin-left: auto"
            data-testid="hub-ai-diagnose-instance"
            @click="diagnoseCurrentHubInstance"
          >
            AI 诊断此实例
          </button>
        </div>
      </template>
      <a-table :dataSource="nodeLogs" :columns="logCols" rowKey="id" size="small" :pagination="false">
        <template #emptyText>
          <div class="dc-empty" style="padding: 28px 16px">
            <div class="dc-empty-title">暂无节点日志</div>
          </div>
        </template>
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'operator_key'">
            <span class="dc-code-chip">{{ record.operator_key }}</span>
          </template>
          <template v-else-if="column.key === 'status'">
            <span class="glow-pill" :class="record.status === 'SUCCESS' ? 'ok' : record.status === 'RUNNING' ? 'info' : 'danger'">
              <span class="dot" />
              {{ record.status }}
            </span>
          </template>
          <template v-else-if="column.key === 'rows'">
            <span class="mono-text tabular-num">{{ record.in_rows ?? "—" }} / {{ record.out_rows ?? "—" }}</span>
          </template>
          <template v-else-if="column.key === 'log_text'">
            <NodeLogDetail :error="record.error_detail" :log="record.log_text" />
          </template>
        </template>
      </a-table>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import NodeLogDetail from '../components/pipeline/NodeLogDetail.vue'
import { etlResult } from '../components/pipeline/etlResult'
import { ref, reactive, computed, onMounted, onUnmounted, watch } from 'vue'
import { aiStore, openInstanceDiagnosisFromPage } from '../stores/aiAssistant'
import { useRoute, useRouter } from 'vue-router'
import { message } from 'ant-design-vue'
import {
  PlusOutlined,
  ReloadOutlined,
  HistoryOutlined,
  SearchOutlined,
  ApartmentOutlined,
  ThunderboltOutlined,
  GlobalOutlined,
  AppstoreOutlined,
  CodeOutlined
} from '@ant-design/icons-vue'
import http from '../api/http'
import ScheduleConfigModal from '../components/pipeline/ScheduleConfigModal.vue'
import { formatScheduleSummary } from '../components/pipeline/scheduleUtils'
import { usePageAdapter } from '../assistant/usePageAdapter'

type Mode = 'etl' | 'realtime' | 'spider'

interface UnifiedTask {
  uid: string
  id: number
  mode: Mode
  name: string
  description?: string
  status?: string
  executionId?: string
  liveMetrics?: any
  schedule_type?: string
  schedule_expr?: string
  enabled?: boolean
  created_at?: string
  updated_at?: string
}

const route = useRoute()
const router = useRouter()

const validModes = ['all', 'etl', 'realtime', 'spider']
const initialMode = validModes.includes(String(route.query.mode || '')) ? String(route.query.mode) : 'all'
const modeFilter = ref<string>(initialMode)
const keyword = ref('')
const loading = ref(false)
const busyKey = ref<string | null>(null)
const allTasks = ref<UnifiedTask[]>([])
let pollTimer: number | null = null

watch(
  () => route.query.mode,
  (m) => {
    const val = String(m || 'all')
    modeFilter.value = validModes.includes(val) ? val : 'all'
  }
)

const onModeFilterChange = (val: string | number) => {
  const next = String(val)
  router.replace({ query: next === 'all' ? {} : { mode: next } })
}

const selectModeTab = (val: string) => {
  if (modeFilter.value === val) return
  modeFilter.value = val
  onModeFilterChange(val)
}

const modeMeta: Record<Mode, { label: string; tone: string; icon: any; defaultDesc: string }> = {
  etl: { label: '离线整编', tone: 'blue', icon: ApartmentOutlined, defaultDesc: '批处理 ETL 编排任务' },
  realtime: { label: '实时流', tone: 'emerald', icon: ThunderboltOutlined, defaultDesc: '常驻实时消息流处理任务' },
  spider: { label: '网络爬虫', tone: 'amber', icon: GlobalOutlined, defaultDesc: '可视化流程采集任务' }
}

const modeOptions = [
  { mode: 'etl' as Mode, title: '离线整编', badge: '批处理', tone: 'blue', icon: ApartmentOutlined, desc: '8 大类 76 个算子，DuckDB + Java 混合执行，支持预览与 Quartz 定时调度' },
  { mode: 'realtime' as Mode, title: '实时流接入', badge: '常驻流', tone: 'emerald', icon: ThunderboltOutlined, desc: 'Kafka / RabbitMQ / WS 接入，共享脱敏清洗算子，支持动态加列与本体轨迹写入' },
  { mode: 'spider' as Mode, title: '网络爬虫采集', badge: '流程爬取', tone: 'amber', icon: GlobalOutlined, desc: '零代码可视化循环、条件流转，支持 CSS / XPath / JsonPath / 正则提取入库' }
]

const countByMode = computed(() => ({
  etl: allTasks.value.filter((t) => t.mode === 'etl').length,
  realtime: allTasks.value.filter((t) => t.mode === 'realtime').length,
  spider: allTasks.value.filter((t) => t.mode === 'spider').length
}))

const modeTabs = computed(() => [
  { value: 'all', label: '全部任务', tone: 'blue', icon: AppstoreOutlined, count: allTasks.value.length, hint: '统一纳管离线 ETL、实时流与网络爬虫三类编排作业' },
  { value: 'etl', label: '离线整编 (ETL)', tone: 'blue', icon: ApartmentOutlined, count: countByMode.value.etl, hint: '支持多源抽取、清洗脱敏、聚合入库与定时调度' },
  { value: 'realtime', label: '实时流接入', tone: 'emerald', icon: ThunderboltOutlined, count: countByMode.value.realtime, hint: '低延迟消费 Kafka / RabbitMQ / WebSocket 实时数据流' },
  { value: 'spider', label: '网络爬虫采集', tone: 'amber', icon: GlobalOutlined, count: countByMode.value.spider, hint: '可视化请求抓取、循环翻页与多规则结构化提取' }
])

const activeTabMeta = computed(() => modeTabs.value.find((t) => t.value === modeFilter.value) || modeTabs.value[0])

const hasActiveFilter = computed(() => modeFilter.value !== 'all' || Boolean(keyword.value.trim()))

const resetFilters = () => {
  keyword.value = ''
  if (modeFilter.value !== 'all') {
    selectModeTab('all')
  }
}

const runningRealtimeCount = computed(() =>
  allTasks.value.filter((t) => t.mode === 'realtime' && t.status === 'RUNNING').length
)

const scheduledCount = computed(() =>
  allTasks.value.filter((t) => t.mode !== 'realtime' && t.enabled && t.schedule_type && t.schedule_type !== 'MANUAL').length
)

const totalRealtimeIn = computed(() =>
  allTasks.value
    .filter((t) => t.mode === 'realtime')
    .reduce((acc, t) => acc + (t.liveMetrics?.inCount || 0), 0)
)

const filteredTasks = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return allTasks.value.filter((t) => {
    if (modeFilter.value !== 'all' && t.mode !== modeFilter.value) return false
    if (!kw) return true
    return t.name?.toLowerCase().includes(kw) || t.description?.toLowerCase().includes(kw)
  })
})

const columns = [
  { title: '任务名称', key: 'name', width: 280 },
  { title: '运行模式', key: 'mode', width: 110 },
  { title: '运行状态 / 调度策略', key: 'status', width: 230 },
  { title: '更新时间', key: 'updated_at', width: 162 },
  { title: '操作', key: 'actions', width: 225, align: 'right' as const }
]

const histCols = [
  { title: '实例', key: 'id', width: 72 },
  { title: '触发方式', key: 'trigger_type', width: 96 },
  { title: '状态', key: 'status', width: 96 },
  { title: '输入 / 输出（行）', key: 'rows', width: 142 },
  { title: '耗时', key: 'duration', width: 88 },
  { title: '开始时间', key: 'started_at', width: 164 },
  { title: '操作', key: 'actions', width: 128, align: 'right' as const }
]

const logCols = [
  { title: '节点名', dataIndex: 'node_name', width: 150 },
  { title: '算子', key: 'operator_key', width: 124 },
  { title: '状态', key: 'status', width: 90 },
  { title: '输入 / 输出（行）', key: 'rows', width: 142 },
  { title: '详细日志', key: 'log_text' }
]

const formatTime = (v?: string) => {
  if (!v) return '-'
  return String(v).replace('T', ' ').slice(0, 19)
}

const statusPillClass = (status?: string) => {
  if (status === 'SUCCESS') return 'ok'
  if (status === 'FAILED') return 'danger'
  return 'info'
}

const formatDuration = (rec: any) => {
  if (rec.duration_ms != null) return `${rec.duration_ms} ms`
  if (rec.started_at && rec.finished_at) {
    const ms = new Date(rec.finished_at).getTime() - new Date(rec.started_at).getTime()
    if (!Number.isNaN(ms) && ms >= 0) {
      return ms >= 1000 ? `${(ms / 1000).toFixed(2)} s` : `${ms} ms`
    }
  }
  return '—'
}

const loadAll = async () => {
  loading.value = true
  try {
    const [etls, rts, spiders] = await Promise.all([
      http.get('/etl/pipelines'),
      http.get('/realtime/jobs'),
      http.get('/spider/flows')
    ])
    const list: UnifiedTask[] = [
      ...((etls as any[]) || []).map((r) => ({ ...r, mode: 'etl' as Mode, uid: `etl-${r.id}` })),
      ...((rts as any[]) || []).map((r) => ({ ...r, mode: 'realtime' as Mode, uid: `realtime-${r.id}` })),
      ...((spiders as any[]) || []).map((r) => ({ ...r, mode: 'spider' as Mode, uid: `spider-${r.id}` }))
    ]
    list.sort((a, b) => String(b.updated_at || b.created_at || '').localeCompare(String(a.updated_at || a.created_at || '')))
    allTasks.value = list
  } finally {
    loading.value = false
  }
}

const openCanvas = (rec: UnifiedTask) => {
  router.push({ name: 'pipeline-canvas', params: { mode: rec.mode, id: rec.id } })
}

// Create modal
const createOpen = ref(false)
const creating = ref(false)
const createForm = reactive({ mode: 'etl' as Mode, name: '', description: '' })

const openCreateModal = () => {
  createForm.mode = (modeFilter.value === 'all' ? 'etl' : modeFilter.value) as Mode
  createForm.name = ''
  createForm.description = ''
  createOpen.value = true
}

const confirmCreate = async () => {
  if (!createForm.name.trim()) {
    message.warning('请输入任务名称')
    return
  }
  creating.value = true
  try {
    let id: number
    if (createForm.mode === 'etl') {
      const res: any = await http.post('/etl/pipelines', {
        name: createForm.name.trim(),
        description: createForm.description.trim(),
        dag: { version: '1.0', nodes: [], edges: [] }
      })
      id = res.id
    } else if (createForm.mode === 'realtime') {
      const res: any = await http.post('/realtime/jobs', {
        name: createForm.name.trim(),
        dag: { version: '1.0', nodes: [], edges: [] }
      })
      id = res.id
    } else {
      const res: any = await http.post('/spider/flows', {
        name: createForm.name.trim(),
        description: createForm.description.trim(),
        flow: {
          version: '1.0',
          nodes: [
            { id: 'sp_start', type: 'START', label: '开始节点', position: { x: 100, y: 160 }, params: {} },
            { id: 'sp_end', type: 'END', label: '等待结束', position: { x: 420, y: 160 }, params: {} }
          ],
          edges: []
        }
      })
      id = res.id
    }
    createOpen.value = false
    message.success('任务已创建，正在进入画布')
    router.push({ name: 'pipeline-canvas', params: { mode: createForm.mode, id } })
  } finally {
    creating.value = false
  }
}

const toggleRealtime = async (rec: UnifiedTask, start: boolean) => {
  busyKey.value = rec.uid
  try {
    await http.post(`/realtime/jobs/${rec.id}/${start ? 'start' : 'stop'}`, start ? undefined : { executionId: rec.executionId })
    message.success(start ? '实时流作业已启动' : '已请求停止，等待执行节点确认')
    await loadAll()
  } finally {
    busyKey.value = null
  }
}

const runOnce = async (rec: UnifiedTask) => {
  busyKey.value = rec.uid
  try {
    if (rec.mode === 'etl') {
      const res: any = await http.post(`/etl/pipelines/${rec.id}/run`, null, { timeout: 0 })
      const result = etlResult(res)
      message[result.level](result.text)
    } else if (rec.mode === 'spider') {
      const res: any = await http.post(`/spider/flows/${rec.id}/run`)
      if (res.success) message.success(`爬虫执行完成（实例 #${res.instanceId}，提取 ${(res.outputs || []).length} 条）`)
      else message.error(res.error || '爬虫执行失败')
    }
  } finally {
    busyKey.value = null
  }
}

const deleteTask = async (rec: UnifiedTask) => {
  if (rec.mode === 'etl') await http.delete(`/etl/pipelines/${rec.id}`)
  else if (rec.mode === 'realtime') await http.delete(`/realtime/jobs/${rec.id}`)
  else await http.delete(`/spider/flows/${rec.id}`)
  message.success('任务已删除')
  loadAll()
}

// Schedule modal
const schedOpen = ref(false)
const schedSaving = ref(false)
const schedTarget = ref<UnifiedTask | null>(null)
const schedForm = reactive({ scheduleType: 'MANUAL', scheduleExpr: '', enabled: false })

const openSchedule = (rec: UnifiedTask) => {
  schedTarget.value = rec
  schedForm.scheduleType = rec.schedule_type || 'MANUAL'
  schedForm.scheduleExpr = rec.schedule_expr || ''
  schedForm.enabled = Boolean(rec.enabled)
  schedOpen.value = true
}

const saveSchedule = async (payload: { scheduleType: string; scheduleExpr: string; enabled: boolean }) => {
  if (!schedTarget.value) return
  schedForm.scheduleType = payload.scheduleType
  schedForm.scheduleExpr = payload.scheduleExpr
  schedForm.enabled = payload.enabled
  schedSaving.value = true
  try {
    const url =
      schedTarget.value.mode === 'etl'
        ? `/etl/pipelines/${schedTarget.value.id}/schedule`
        : `/spider/flows/${schedTarget.value.id}/schedule`
    await http.post(url, payload)
    message.success('调度策略已更新')
    schedOpen.value = false
    loadAll()
  } finally {
    schedSaving.value = false
  }
}

// History drawer
const historyOpen = ref(false)
const historyLoading = ref(false)
const historyTarget = ref<UnifiedTask | null>(null)
const historyInstances = ref<any[]>([])
const nodeLogsOpen = ref(false)
const nodeLogs = ref<any[]>([])
const currentLogInstId = ref<number | null>(null)

const openHistory = async (rec: UnifiedTask) => {
  historyTarget.value = rec
  historyOpen.value = true
  await loadHistory()
}

const loadHistory = async () => {
  if (!historyTarget.value) return
  historyLoading.value = true
  try {
    const taskType = historyTarget.value.mode === 'etl' ? 'ETL' : 'SPIDER'
    historyInstances.value = (await http.get('/tasks/instances', {
      params: { taskType, taskId: historyTarget.value.id }
    })) as any
  } finally {
    historyLoading.value = false
  }
}

const viewNodeLogs = async (instId: number) => {
  currentLogInstId.value = instId
  nodeLogs.value = (await http.get(`/tasks/instances/${instId}/logs`)) as any
  nodeLogsOpen.value = true
}

const diagnoseCurrentHubInstance = () => {
  if (!currentLogInstId.value) return
  const taskType = historyTarget.value?.mode === 'spider' ? 'SPIDER' : 'ETL'
  nodeLogsOpen.value = false
  historyOpen.value = false
  openInstanceDiagnosisFromPage({
    instanceId: currentLogInstId.value,
    taskId: historyTarget.value?.id,
    taskType,
    taskName: historyTarget.value?.name
  })
}

const onAiOpenInstanceLogs = (evt: Event) => {
  const detail = (evt as CustomEvent).detail
  if (!detail?.instanceId) return
  detail.handled = true
  viewNodeLogs(Number(detail.instanceId))
}

const rerunInst = async (instId: number) => {
  const res: any = await http.post(`/tasks/instances/${instId}/rerun`, null, { timeout: 0 })
  if (historyTarget.value?.mode === 'etl') {
    const result = etlResult(res)
    message[result.level](result.text)
  } else if (res.success) message.success('重跑完成')
  else message.error(res.error || '重跑失败')
  loadHistory()
}

onMounted(() => {
  window.addEventListener('omni:ai-open-instance-logs', onAiOpenInstanceLogs)
  loadAll()
  pollTimer = window.setInterval(() => {
    if (allTasks.value.some(t => t.mode === 'realtime' && t.status !== 'STOPPED')) loadAll()
  }, 5000)
})

const hubPageRevision = ref(1)
usePageAdapter({
  routeKey: 'pipeline.hub',
  targetRef: () => `pipeline.hub:${String(route.query.mode || 'all')}`,
  revision: () => hubPageRevision.value,
  capabilities: ['get_context', 'get_selection', 'highlight', 'open_dialog', 'show_result'],
  getContext: () => ({
    modeFilter: String(route.query.mode || 'all'),
    runningRealtimeCount: runningRealtimeCount.value
  }),
  onCommand: async (action, args) => {
    if (action === 'highlight' && args?.mode) {
      await router.replace({ path: '/pipelines', query: { mode: String(args.mode) } })
      hubPageRevision.value++
      return { mode: args.mode }
    }
    if (action === 'open_dialog' && args?.instanceId) {
      window.dispatchEvent(new CustomEvent('omni:ai-open-instance-logs', { detail: { instanceId: Number(args.instanceId) } }))
      return { opened: 'instance-logs', instanceId: Number(args.instanceId) }
    }
    if (action === 'show_result') {
      if (args?.message || args?.title) message.info(String(args.message || args.title))
      return { shown: true }
    }
    return { status: 'unsupported' }
  }
})

onUnmounted(() => {
  window.removeEventListener('omni:ai-open-instance-logs', onAiOpenInstanceLogs)
  if (pollTimer) clearInterval(pollTimer)
})
</script>

<style scoped>
.hub-workspace {
  min-height: calc(100vh - var(--header-height, 56px) - 52px);
}

/* 顶部三模式页签条 */
.mode-tab-strip {
  display: flex;
  align-items: stretch;
  gap: 2px;
  padding: 0 24px;
  background: var(--color-surface-1);
  border-bottom: 1px solid var(--color-border);
  overflow-x: auto;
}

.mode-tab-btn {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  height: 44px;
  padding: 0 14px;
  border: none;
  background: transparent;
  color: var(--text-muted);
  font-size: 13.5px;
  font-weight: 400;
  cursor: pointer;
  white-space: nowrap;
  transition: color 150ms var(--ease-out), background-color 150ms var(--ease-out);
}

.mode-tab-btn:hover {
  color: var(--text-primary);
  background: rgba(255, 255, 255, 0.04);
}

.mode-tab-btn.active {
  color: var(--text-primary);
  font-weight: 500;
}

.mode-tab-btn.active::after {
  content: '';
  position: absolute;
  left: 10px;
  right: 10px;
  bottom: 0;
  height: 2px;
  border-radius: 2px;
  background: var(--color-primary);
}

.mode-tab-btn.tone-emerald.active::after {
  background: var(--color-success);
}

.mode-tab-btn.tone-amber.active::after {
  background: var(--color-warning);
}

.mode-tab-icon {
  font-size: 14px;
}

.mode-tab-count {
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 0 6px;
  height: 18px;
  line-height: 18px;
  border-radius: 4px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  color: var(--text-muted);
}

.mode-tab-btn.active .mode-tab-count {
  background: var(--color-surface-3);
  border-color: var(--color-border-strong);
  color: var(--text-primary);
}

.toolbar-hint {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.toolbar-hint-text {
  font-size: 12.5px;
  color: var(--text-muted);
}

.hub-toolbar-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.hub-search-input {
  width: 240px;
}

.hub-empty-actions {
  margin-top: 8px;
}

/* 任务行样式 */
.task-name-cell {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.task-name-body {
  min-width: 0;
}

.task-name-trigger {
  border: none;
  background: transparent;
  padding: 0;
  font-size: 13.5px;
  font-weight: 500;
  color: var(--text-primary);
  cursor: pointer;
  text-align: left;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  display: block;
  transition: color 150ms var(--ease-out);
}

.task-name-trigger:hover {
  color: var(--color-secondary);
}

.task-name-desc {
  margin-top: 2px;
  font-size: 12px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.status-stack {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
}

.status-row {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.metrics-inline {
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--text-muted);
}

.sched-trigger-btn {
  border: none;
  background: transparent;
  padding: 0;
  cursor: pointer;
  display: inline-flex;
}

.sched-expr-chip {
  font-size: 11.5px;
  padding: 2px 6px;
}

.time-cell {
  font-size: 12px;
  color: var(--text-secondary);
}

.hub-action-group {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 4px;
}

.dot.pulse {
  box-shadow: 0 0 0 2px rgba(76, 195, 138, 0.28);
}

/* 新建任务弹窗 */
.hub-modal-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 15px;
  font-weight: 600;
  color: var(--text-primary);
}

.drawer-task-name {
  color: var(--text-secondary);
  font-weight: 500;
}

.create-mode-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}

.create-mode-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 14px 12px;
  border-radius: 10px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-1);
  text-align: left;
  cursor: pointer;
  transition: border-color 150ms var(--ease-out), background-color 150ms var(--ease-out);
}

.create-mode-card:hover {
  border-color: var(--color-border-strong);
  background: var(--color-surface-3);
}

.create-mode-card.active {
  border-color: var(--color-primary);
  background: rgba(22, 93, 255, 0.12);
}

.create-mode-card.tone-emerald.active {
  border-color: var(--color-success);
  background: rgba(76, 195, 138, 0.1);
}

.create-mode-card.tone-amber.active {
  border-color: var(--color-warning);
  background: rgba(229, 160, 13, 0.1);
}

.mode-card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
}

.mode-card-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.mode-card-desc {
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.55;
}

/* 历史抽屉与日志 */
.history-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  margin-bottom: 12px;
  border-radius: 8px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
}

.history-summary {
  font-size: 12.5px;
  color: var(--text-muted);
}

.history-summary strong {
  color: var(--text-primary);
}

@media (max-width: 720px) {
  .create-mode-grid {
    grid-template-columns: 1fr;
  }
}
</style>
