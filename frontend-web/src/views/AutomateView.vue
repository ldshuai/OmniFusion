<template>
  <div class="automate-page">
    <div class="top-bar">
      <a-space>
        <a-select v-model:value="currentOntId" style="width: 240px" placeholder="选择本体空间" @change="loadAll">
          <a-select-option v-for="o in ontologies" :key="o.id" :value="o.id">
            {{ o.name }} ({{ o.code }})
          </a-select-option>
        </a-select>
        <a-button type="primary" @click="openRuleModal(null)">+ 新建监控感知规则</a-button>
        <a-button @click="loadAll">刷新</a-button>
      </a-space>
      <div class="kpi-strip">
        <span>规则总数: <strong class="tabular-nums">{{ rules.length }}</strong></span>
        <span>实时监控: <strong class="tabular-nums">{{ realtimeCount }}</strong></span>
        <span>定时扫描: <strong class="tabular-nums">{{ scheduledCount }}</strong></span>
        <span>近期触发: <strong class="tabular-nums">{{ logs.length }}</strong></span>
      </div>
    </div>

    <div class="main-card">
      <a-tabs v-model:activeKey="activeTab">
        <!-- Tab 1: 监控与自动化规则 -->
        <a-tab-pane key="rules" tab="实时监控与自动化规则">
          <a-table :dataSource="rules" :columns="ruleCols" rowKey="id" size="small" :pagination="{ pageSize: 10 }">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'mode'">
                <a-tag :color="record.monitor_mode === 'REALTIME' ? '#0D9488' : '#7C3AED'">
                  {{ record.monitor_mode === 'REALTIME' ? '实时感知' : '定时调度' }}
                </a-tag>
              </template>
              <template v-if="column.key === 'trigger'">
                <a-tag color="blue">{{ triggerLabel(record.trigger_type) }}</a-tag>
                <div class="muted" v-if="record.depends_on_name">依赖: {{ record.depends_on_name }}</div>
              </template>
              <template v-if="column.key === 'listen'">
                <template v-if="(record.listenFields || []).length">
                  <a-tag v-for="f in record.listenFields" :key="f">{{ f }}</a-tag>
                </template>
                <span v-else class="muted">全部属性</span>
              </template>
              <template v-if="column.key === 'target'">
                <span v-if="record.action_name">动作: {{ record.action_name }}</span>
                <span v-else-if="record.function_name">函数: {{ record.function_name }}</span>
                <span v-else class="muted">仅留痕告警</span>
              </template>
              <template v-if="column.key === 'enabled'">
                <a-switch :checked="record.enabled" size="small" @change="(v: boolean) => toggleRule(record.id, v)" />
              </template>
              <template v-if="column.key === 'action'">
                <a-space>
                  <a-button type="link" size="small" @click="openSimModal(record)">模拟触发</a-button>
                  <a-button v-if="record.monitor_mode === 'SCHEDULED'" type="link" size="small" @click="runScheduled(record.id)">立即扫描</a-button>
                  <a-button type="link" size="small" @click="openRuleModal(record)">编辑</a-button>
                  <a-popconfirm title="确认删除该监控规则？" @confirm="deleteRule(record.id)">
                    <a-button type="link" danger size="small">删</a-button>
                  </a-popconfirm>
                </a-space>
              </template>
            </template>
          </a-table>
        </a-tab-pane>

        <!-- Tab 2: 触发执行日志与 Before/After 快照对比 -->
        <a-tab-pane key="logs" :tab="`触发执行日志与前后快照 (${logs.length})`">
          <div class="filter-bar">
            <a-select v-model:value="logRuleId" allow-clear placeholder="按规则筛选" style="width: 220px" size="small" @change="loadLogs">
              <a-select-option v-for="r in rules" :key="r.id" :value="r.id">{{ r.name }}</a-select-option>
            </a-select>
            <a-button size="small" @click="loadLogs">刷新日志</a-button>
          </div>
          <a-table :dataSource="logs" :columns="logCols" rowKey="id" size="small" :pagination="{ pageSize: 12 }">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'status'">
                <a-tag :color="record.status === 'SUCCESS' ? 'green' : 'red'">{{ record.status }}</a-tag>
              </template>
              <template v-if="column.key === 'diff'">
                <a-button type="link" size="small" @click="openDiffModal(record)">对比 Before / After</a-button>
              </template>
            </template>
          </a-table>
        </a-tab-pane>
      </a-tabs>
    </div>

    <!-- 新建/编辑规则弹窗 -->
    <a-modal v-model:open="ruleModalVisible" title="配置对象数据实时监控与自动化规则" width="760" @ok="saveRule">
      <a-form layout="vertical">
        <a-row :gutter="12">
          <a-col :span="10"><a-form-item label="规则名称"><a-input v-model:value="ruleForm.name" /></a-form-item></a-col>
          <a-col :span="7">
            <a-form-item label="监控对象类型">
              <a-select v-model:value="ruleForm.objectTypeId" allow-clear>
                <a-select-option v-for="ot in objectTypes" :key="ot.id" :value="ot.id">{{ ot.display_name }} ({{ ot.api_name }})</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="7">
            <a-form-item label="监控模式">
              <a-select v-model:value="ruleForm.monitorMode">
                <a-select-option value="REALTIME">实时事件感知 (REALTIME)</a-select-option>
                <a-select-option value="SCHEDULED">定时扫描调度 (SCHEDULED)</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>

        <a-row :gutter="12">
          <a-col :span="8">
            <a-form-item label="触发条件类型 (8类)">
              <a-select v-model:value="ruleForm.triggerType">
                <a-select-option value="OBJECT_ADDED">对象新增 (OBJECT_ADDED)</a-select-option>
                <a-select-option value="OBJECT_EDITED">对象编辑 (OBJECT_EDITED)</a-select-option>
                <a-select-option value="OBJECT_MODIFIED">对象修改 (OBJECT_MODIFIED)</a-select-option>
                <a-select-option value="METRIC_CHANGE">指标变化 (METRIC_CHANGE)</a-select-option>
                <a-select-option value="THRESHOLD_BREACH">阈值越界 (THRESHOLD_BREACH)</a-select-option>
                <a-select-option value="IN_OBJECT_SET">存在于指定集合 (IN_OBJECT_SET)</a-select-option>
                <a-select-option value="DEPENDENCY">自动任务依赖 (DEPENDENCY)</a-select-option>
                <a-select-option value="TIME">时间条件 (TIME)</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="8" v-if="ruleForm.monitorMode === 'SCHEDULED'">
            <a-form-item label="定时表达式 (秒数或 Cron)">
              <a-input v-model:value="ruleForm.scheduleExpr" placeholder="如 60 或 0 0/5 * * * ?" />
            </a-form-item>
          </a-col>
          <a-col :span="8" v-if="ruleForm.triggerType === 'DEPENDENCY'">
            <a-form-item label="依赖上游规则">
              <a-select v-model:value="ruleForm.dependsOnId" allow-clear>
                <a-select-option v-for="r in rules" :key="r.id" :value="r.id">{{ r.name }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="8">
            <a-form-item label="监听属性范围 (逗号分隔，留空监听全部)">
              <a-input v-model:value="ruleForm.listenFieldsText" placeholder="如 value,status" />
            </a-form-item>
          </a-col>
        </a-row>

        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="触发器配置 triggerCfg (JSON)">
              <a-textarea v-model:value="ruleForm.triggerCfgJson" :rows="3" class="code-input" />
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="多层嵌套条件过滤 filter (AND/OR 树 JSON)">
              <a-textarea v-model:value="ruleForm.filterJson" :rows="3" class="code-input" />
            </a-form-item>
          </a-col>
        </a-row>

        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="触发执行动作类型 (二选一)">
              <a-select v-model:value="ruleForm.actionTypeId" allow-clear placeholder="不选则调用函数">
                <a-select-option v-for="a in actions" :key="a.id" :value="a.id">{{ a.name }} ({{ a.code }})</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="触发执行本体函数 (二选一)">
              <a-select v-model:value="ruleForm.functionId" allow-clear placeholder="选择已发布 Python 函数">
                <a-select-option v-for="f in functions" :key="f.id" :value="f.id">{{ f.name }} ({{ f.code }})</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>

        <a-form-item label="动作/函数参数透传模板 (支持 {{before.xxx}} / {{after.xxx}} / {{pk}})">
          <a-textarea v-model:value="ruleForm.actionParamsJson" :rows="3" class="code-input" />
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 模拟触发弹窗 -->
    <a-modal v-model:open="simVisible" :title="`模拟对象变更触发: ${simTarget?.name || ''}`" width="640" @ok="doSimulate" ok-text="发送模拟变更">
      <a-form layout="vertical">
        <a-row :gutter="12">
          <a-col :span="12"><a-form-item label="对象主键 pkValue"><a-input v-model:value="simForm.pkValue" /></a-form-item></a-col>
          <a-col :span="12">
            <a-form-item label="变更类型">
              <a-select v-model:value="simForm.changeType">
                <a-select-option value="CREATED">CREATED (新增)</a-select-option>
                <a-select-option value="UPDATED">UPDATED (编辑修改)</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>
        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="修改前状态 before (JSON)">
              <a-textarea v-model:value="simForm.beforeJson" :rows="4" class="code-input" />
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="修改后状态 after (JSON)">
              <a-textarea v-model:value="simForm.afterJson" :rows="4" class="code-input" />
            </a-form-item>
          </a-col>
        </a-row>
      </a-form>
    </a-modal>

    <!-- Before / After 快照对比弹窗 -->
    <a-modal v-model:open="diffVisible" title="对象数据变更前后快照 (Before vs After)" width="760" :footer="null">
      <a-row :gutter="16">
        <a-col :span="12">
          <div class="diff-title">修改前状态 (Before)</div>
          <pre class="result-pre">{{ JSON.stringify(diffRecord?.before || {}, null, 2) }}</pre>
        </a-col>
        <a-col :span="12">
          <div class="diff-title">修改后状态 (After)</div>
          <pre class="result-pre">{{ JSON.stringify(diffRecord?.after || {}, null, 2) }}</pre>
        </a-col>
      </a-row>
      <div class="diff-title" style="margin-top:12px">动作/函数执行回执</div>
      <pre class="result-pre">{{ diffRecord?.result_text }}</pre>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { message } from 'ant-design-vue'
import http from '../api/http'
import { usePageAdapter } from '../assistant/usePageAdapter'

const ontologies = ref<any[]>([])
const currentOntId = ref<number>()
const activeTab = ref('rules')

const objectTypes = ref<any[]>([])
const actions = ref<any[]>([])
const functions = ref<any[]>([])
const rules = ref<any[]>([])
const logs = ref<any[]>([])
const logRuleId = ref<number>()

const realtimeCount = computed(() => rules.value.filter(r => r.monitor_mode === 'REALTIME' && r.enabled).length)
const scheduledCount = computed(() => rules.value.filter(r => r.monitor_mode === 'SCHEDULED' && r.enabled).length)

const ruleModalVisible = ref(false)
const ruleForm = reactive<any>({
  id: null, name: '', objectTypeId: null, monitorMode: 'REALTIME', triggerType: 'THRESHOLD_BREACH',
  triggerCfgJson: '{"field":"value","op":">=","threshold":10000}',
  filterJson: '{"logic":"AND","conditions":[]}',
  listenFieldsText: 'value,status',
  actionTypeId: null, functionId: null,
  actionParamsJson: '{"value":"{{after.value}}"}',
  dependsOnId: null, scheduleExpr: '60', enabled: true
})

const simVisible = ref(false)
const simTarget = ref<any>(null)
const simForm = reactive({
  pkValue: 'REC-SIM-001',
  changeType: 'UPDATED',
  beforeJson: '{"value": 2000, "status": "PENDING"}',
  afterJson: '{"value": 18000, "status": "ACTIVE"}'
})

const diffVisible = ref(false)
const diffRecord = ref<any>(null)

const triggerLabel = (t: string) => ({
  TIME: '时间条件',
  OBJECT_ADDED: '对象新增',
  OBJECT_EDITED: '对象编辑',
  OBJECT_MODIFIED: '对象修改',
  METRIC_CHANGE: '指标变化',
  THRESHOLD_BREACH: '阈值越界',
  DEPENDENCY: '任务依赖',
  IN_OBJECT_SET: '指定集合'
}[t] || t)

const ruleCols = [
  { title: '规则名称', dataIndex: 'name', width: 200 },
  { title: '监控对象', dataIndex: 'object_type_name', width: 100 },
  { title: '监控模式', key: 'mode', width: 100 },
  { title: '触发条件', key: 'trigger', width: 140 },
  { title: '监听字段范围', key: 'listen', width: 150 },
  { title: '触发执行目标', key: 'target', width: 160 },
  { title: '启用', key: 'enabled', width: 70 },
  { title: '操作', key: 'action', width: 200 }
]

const logCols = [
  { title: '触发时间', dataIndex: 'executed_at', width: 170 },
  { title: '规则名称', dataIndex: 'rule_name', width: 190 },
  { title: '事件类型', dataIndex: 'trigger_event', width: 110 },
  { title: '对象主键', dataIndex: 'object_pk', width: 140 },
  { title: '执行状态', key: 'status', width: 90 },
  { title: '执行结果摘要', dataIndex: 'result_text', ellipsis: true },
  { title: '变更快照', key: 'diff', width: 150 }
]

async function init() {
  const res = await http.get('/workspaces')
  ontologies.value = res || []
  if (ontologies.value.length > 0) {
    currentOntId.value = ontologies.value[0].id
    await loadAll()
  }
}

async function loadAll() {
  if (!currentOntId.value) return
  const [modelRes, actRes, fnRes, ruleRes] = await Promise.all([
    http.get(`/workspaces/${currentOntId.value}/model`),
    Promise.resolve([]),
    Promise.resolve([]),
    http.get('/automate/rules', { params: { workspaceId: currentOntId.value } })
  ])
  objectTypes.value = modelRes?.objectTypes || []
  actions.value = actRes || []
  functions.value = fnRes || []
  rules.value = ruleRes || []
  await loadLogs()
}

async function loadLogs() {
  if (!currentOntId.value) return
  const res = await http.get('/automate/logs', { params: { workspaceId: currentOntId.value, ruleId: logRuleId.value } })
  logs.value = res || []
}

function openRuleModal(r: any) {
  if (r) {
    ruleForm.id = r.id
    ruleForm.name = r.name
    ruleForm.objectTypeId = r.object_type_id
    ruleForm.monitorMode = r.monitor_mode
    ruleForm.triggerType = r.trigger_type
    ruleForm.triggerCfgJson = JSON.stringify(r.triggerCfg || {}, null, 2)
    ruleForm.filterJson = JSON.stringify(r.filter || {}, null, 2)
    ruleForm.listenFieldsText = (r.listenFields || []).join(',')
    ruleForm.actionTypeId = r.action_type_id
    ruleForm.functionId = r.function_id
    ruleForm.actionParamsJson = JSON.stringify(r.actionParams || {}, null, 2)
    ruleForm.dependsOnId = r.depends_on_id
    ruleForm.scheduleExpr = r.schedule_expr || ''
    ruleForm.enabled = Boolean(r.enabled)
  } else {
    ruleForm.id = null
    ruleForm.name = '新建实时感知规则'
    ruleForm.objectTypeId = objectTypes.value[0]?.id || null
    ruleForm.monitorMode = 'REALTIME'
    ruleForm.triggerType = 'THRESHOLD_BREACH'
    ruleForm.triggerCfgJson = JSON.stringify({ field: 'value', op: '>=', threshold: 10000 }, null, 2)
    ruleForm.filterJson = JSON.stringify({ logic: 'AND', conditions: [] }, null, 2)
    ruleForm.listenFieldsText = 'value,status'
    ruleForm.actionTypeId = null
    ruleForm.functionId = functions.value[0]?.id || null
    ruleForm.actionParamsJson = JSON.stringify({ value: '{{after.value}}' }, null, 2)
    ruleForm.dependsOnId = null
    ruleForm.scheduleExpr = '60'
    ruleForm.enabled = true
  }
  ruleModalVisible.value = true
}

async function saveRule() {
  const listenFields = ruleForm.listenFieldsText
    ? ruleForm.listenFieldsText.split(',').map((s: string) => s.trim()).filter(Boolean)
    : []
  await http.post('/automate/rules', {
    id: ruleForm.id,
    name: ruleForm.name,
    objectTypeId: ruleForm.objectTypeId,
    monitorMode: ruleForm.monitorMode,
    triggerType: ruleForm.triggerType,
    triggerCfg: JSON.parse(ruleForm.triggerCfgJson || '{}'),
    filter: JSON.parse(ruleForm.filterJson || '{}'),
    listenFields,
    actionTypeId: ruleForm.actionTypeId,
    functionId: ruleForm.functionId,
    actionParams: JSON.parse(ruleForm.actionParamsJson || '{}'),
    dependsOnId: ruleForm.dependsOnId,
    scheduleExpr: ruleForm.scheduleExpr,
    enabled: ruleForm.enabled
  }, { params: { workspaceId: currentOntId.value } })
  message.success('自动化监控规则已保存')
  ruleModalVisible.value = false
  await loadAll()
}

async function toggleRule(id: number, enabled: boolean) {
  await http.put(`/automate/rules/${id}/toggle`, { enabled })
  message.success(enabled ? '规则已启用' : '规则已停用')
  await loadAll()
}

async function deleteRule(id: number) {
  await http.delete(`/automate/rules/${id}`)
  message.success('规则已删除')
  await loadAll()
}

async function runScheduled(id: number) {
  const res = await http.post(`/automate/rules/${id}/run-scheduled`)
  message.success(`定时扫描执行完成，命中触发 ${res.triggered} 次`)
  await loadLogs()
}

function openSimModal(r: any) {
  simTarget.value = r
  simVisible.value = true
}

async function doSimulate() {
  const res = await http.post(`/automate/rules/${simTarget.value.id}/simulate`, {
    pkValue: simForm.pkValue,
    changeType: simForm.changeType,
    before: JSON.parse(simForm.beforeJson || '{}'),
    after: JSON.parse(simForm.afterJson || '{}')
  })
  if (res.matched) {
    message.success('模拟对象变更命中规则，已自动执行并记录前后快照！')
    activeTab.value = 'logs'
  } else {
    message.info('模拟变更未满足规则触发/过滤条件')
  }
  simVisible.value = false
  await loadLogs()
}

function openDiffModal(record: any) {
  diffRecord.value = record
  diffVisible.value = true
}

const automatePageRevision = ref(1)
usePageAdapter({
  routeKey: 'automation.rules',
  targetRef: () => currentOntId.value ? `ws:${currentOntId.value}` : 'automation.rules',
  revision: () => automatePageRevision.value,
  capabilities: ['get_context', 'get_selection', 'get_form_state', 'open_dialog', 'highlight', 'show_result'],
  getContext: () => ({
    workspaceId: currentOntId.value || null,
    activeTab: activeTab.value,
    ruleCount: rules.value.length,
    realtimeCount: realtimeCount.value,
    scheduledCount: scheduledCount.value,
    logCount: logs.value.length
  }),
  onCommand: async (action, args) => {
    if (action === 'get_selection') {
      return { selection: ruleModalVisible.value && ruleForm.id ? [{ id: ruleForm.id, name: ruleForm.name }] : [] }
    }
    if (action === 'highlight') {
      const tab = String(args?.targetRef || '').replace(/^tab:/, '')
      if (!['rules', 'logs'].includes(tab)) return { status: 'unsupported' }
      activeTab.value = tab
      automatePageRevision.value++
      return { activeTab: tab }
    }
    if (action === 'get_form_state') {
      return { form: { name: ruleForm.name, monitorMode: ruleForm.monitorMode, triggerType: ruleForm.triggerType, enabled: ruleForm.enabled } }
    }
    if (action === 'open_dialog') {
      const panel = args?.panel || args?.dialog || args?.tab
      if (panel === 'rule') ruleModalVisible.value = true
      else if (['rules', 'logs'].includes(panel)) activeTab.value = panel
      else return { status: 'unsupported' }
      automatePageRevision.value++
      return { activeTab: activeTab.value, ruleModalVisible: ruleModalVisible.value }
    }
    if (action === 'show_result') {
      if (args?.message || args?.title) message.info(String(args.message || args.title))
      return { shown: true }
    }
    return { status: 'unsupported' }
  }
})

onMounted(init)
</script>

<style scoped>
.automate-page { display: flex; flex-direction: column; gap: 12px; }
.top-bar { display: flex; justify-content: space-between; align-items: center; background: #fff; padding: 10px 16px; border: 1px solid #E2E8F0; border-radius: 8px; }
.kpi-strip { display: flex; gap: 18px; font-size: 13px; color: #475569; }
.kpi-strip strong { color: #0F172A; font-size: 15px; }
.tabular-nums { font-variant-numeric: tabular-nums; }
.main-card { background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 8px 16px 16px; min-height: calc(100vh - 180px); }
.muted { color: #64748B; font-size: 12px; }
.filter-bar { display: flex; gap: 8px; margin-bottom: 12px; }
.code-input { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; }
.diff-title { font-weight: 600; color: #334155; margin-bottom: 6px; font-size: 13px; }
.result-pre { background: #0F172A; color: #E2E8F0; padding: 10px 12px; border-radius: 6px; font-size: 12px; max-height: 240px; overflow: auto; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
</style>
