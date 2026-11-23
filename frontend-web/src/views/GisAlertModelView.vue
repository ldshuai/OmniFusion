<template>
  <div class="alert-page">
    <div class="top-bar">
      <a-space>
        <a-select v-model:value="currentOntId" style="width: 230px" @change="loadAll">
          <a-select-option v-for="o in ontologies" :key="o.id" :value="o.id">{{ o.name }} ({{ o.code }})</a-select-option>
        </a-select>
        <a-button type="primary" @click="newModel">+ 新建告警模型</a-button>
        <a-button @click="loadAll">刷新</a-button>
      </a-space>
      <a-radio-group v-model:value="activeTab" button-style="solid">
        <a-radio-button value="models">告警模型编目与拖拽编排</a-radio-button>
        <a-radio-button value="events">告警事件统计与地图回溯 ({{ events.length }})</a-radio-button>
      </a-radio-group>
    </div>

    <!-- Tab 1: 3.6 (1)-(5) 告警模型编目与 AntV X6 拖拽式编排 -->
    <div v-show="activeTab === 'models'" class="models-layout">
      <div class="model-list">
        <div class="panel-hd">告警事件模型编目 ({{ models.length }})</div>
        <div
          v-for="m in models"
          :key="m.id"
          class="model-card"
          :class="{ active: form.id === m.id }"
          @click="selectModel(m)"
        >
          <div class="mc-top">
            <strong>{{ m.name }}</strong>
            <a-switch :checked="m.enabled" size="small" @click.stop @change="(v: boolean) => toggleModel(m.id, v)" />
          </div>
          <div class="mc-meta">
            <a-tag :color="sevColor(m.severity)" size="small">{{ m.severity }}</a-tag>
            <a-tag color="blue" size="small">{{ catLabel(m.category) }}</a-tag>
          </div>
          <div class="mc-ops">
            <a-button type="link" size="small" @click.stop="evalModel(m.id)">立即检测</a-button>
            <a-popconfirm title="删除该告警模型？" @confirm="deleteModel(m.id)">
              <a-button type="link" danger size="small" @click.stop>删除</a-button>
            </a-popconfirm>
          </div>
        </div>
      </div>

      <div class="editor-panel">
        <div class="editor-bar">
          <a-space wrap>
            <a-input v-model:value="form.name" placeholder="模型名称" style="width: 200px" size="small" />
            <a-select v-model:value="form.category" style="width: 155px" size="small" @change="renderFlow">
              <a-select-option value="CLUSTER">聚集群体行为 (CLUSTER)</a-select-option>
              <a-select-option value="GEOFENCE_CROSS">驶入驶出行为 (GEOFENCE)</a-select-option>
              <a-select-option value="ZONE_BEHAVIOR">区域目标行为 (ZONE)</a-select-option>
            </a-select>
            <a-select v-model:value="form.severity" style="width: 95px" size="small">
              <a-select-option value="HIGH">高危</a-select-option>
              <a-select-option value="MEDIUM">中危</a-select-option>
              <a-select-option value="LOW">低危</a-select-option>
            </a-select>
            <a-select v-model:value="form.objectTypeId" style="width: 140px" size="small" allow-clear placeholder="目标类型" @change="renderFlow">
              <a-select-option v-for="ot in objectTypes" :key="ot.id" :value="ot.id">{{ ot.display_name }}</a-select-option>
            </a-select>
            <a-select v-model:value="form.drawingId" style="width: 150px" size="small" allow-clear placeholder="约束区域围栏" @change="renderFlow">
              <a-select-option v-for="d in drawings" :key="d.id" :value="d.id">{{ d.name }}</a-select-option>
            </a-select>
          </a-space>
          <a-space>
            <a-button size="small" @click="saveModel" type="primary">保存模型</a-button>
            <a-button size="small" v-if="form.id" style="background:#0D9488;color:#fff" @click="evalModel(form.id)">执行检测</a-button>
          </a-space>
        </div>

        <!-- X6 拖拽式编排画布 -->
        <div class="x6-wrap">
          <div class="x6-palette">
            <span class="muted">点击/拖拽算子加入编排画布:</span>
            <a-button size="small" @click="addNodeToFlow('TARGET_SOURCE', '目标数据源')">+ 目标源</a-button>
            <a-button size="small" @click="addNodeToFlow('ATTR_FILTER', '动静态属性过滤')">+ 属性过滤</a-button>
            <a-button size="small" @click="addNodeToFlow('BEHAVIOR_RULE', '时空行为算子')">+ 行为算子</a-button>
            <a-button size="small" @click="addNodeToFlow('ALERT_OUTPUT', '告警事件输出')">+ 告警输出</a-button>
          </div>
          <div ref="x6Container" class="x6-canvas"></div>
        </div>

        <!-- 约束参数配置区 -->
        <div class="cfg-panel">
          <a-row :gutter="14">
            <a-col :span="12">
              <div class="cfg-hd">行为约束参数 ({{ catLabel(form.category) }})</div>
              <template v-if="form.category === 'CLUSTER'">
                <a-space wrap>
                  <span>聚集数量 ≥</span><a-input-number v-model:value="form.ruleCfg.minCount" :min="2" size="small" />
                  <span>聚集半径(米)</span><a-input-number v-model:value="form.ruleCfg.radiusMeters" :step="10000" size="small" />
                  <span>时间窗(分)</span><a-input-number v-model:value="form.ruleCfg.windowMinutes" size="small" />
                </a-space>
              </template>
              <template v-else-if="form.category === 'GEOFENCE_CROSS'">
                <a-space>
                  <span>目标行为类型:</span>
                  <a-select v-model:value="form.ruleCfg.behaviorType" size="small" style="width: 150px">
                    <a-select-option value="ENTER">驶入区域 (ENTER)</a-select-option>
                    <a-select-option value="EXIT">驶出区域 (EXIT)</a-select-option>
                    <a-select-option value="ENTER_OR_EXIT">驶入或驶出</a-select-option>
                  </a-select>
                </a-space>
              </template>
              <template v-else>
                <a-space>
                  <span>区域行为:</span>
                  <a-select v-model:value="form.ruleCfg.zoneRule" size="small" style="width: 140px">
                    <a-select-option value="PRESENT">区域内出现</a-select-option>
                    <a-select-option value="OVERSPEED">区域内超速</a-select-option>
                  </a-select>
                  <span v-if="form.ruleCfg.zoneRule === 'OVERSPEED'">速度阈值:</span>
                  <a-input-number v-if="form.ruleCfg.zoneRule === 'OVERSPEED'" v-model:value="form.ruleCfg.maxSpeed" size="small" />
                </a-space>
              </template>
            </a-col>
            <a-col :span="12">
              <div class="cfg-hd">动静态属性嵌套过滤条件 (JSON)</div>
              <a-textarea v-model:value="form.filterJson" :rows="2" class="mono-input" />
            </a-col>
          </a-row>
        </div>
      </div>
    </div>

    <!-- Tab 2: 3.6 (6)-(7) 告警统计排名、筛选、地图高亮与时间轴回溯 -->
    <div v-show="activeTab === 'events'" class="events-view">
      <a-row :gutter="12" style="margin-bottom: 12px">
        <a-col :span="10">
          <a-card size="small" title="告警等级分布统计">
            <div ref="sevChartRef" style="height: 200px"></div>
          </a-card>
        </a-col>
        <a-col :span="14">
          <a-card size="small" title="告警模型与目标排名 Top 10">
            <div ref="rankChartRef" style="height: 200px"></div>
          </a-card>
        </a-col>
      </a-row>

      <a-card size="small" title="告警事件查询与三维地图回溯">
        <template #extra>
          <a-space>
            <a-select v-model:value="evFilter.severity" allow-clear placeholder="等级" size="small" style="width: 90px" @change="loadEvents">
              <a-select-option value="HIGH">高危</a-select-option>
              <a-select-option value="MEDIUM">中危</a-select-option>
              <a-select-option value="LOW">低危</a-select-option>
            </a-select>
            <a-select v-model:value="evFilter.status" allow-clear placeholder="状态" size="small" style="width: 100px" @change="loadEvents">
              <a-select-option value="OPEN">待处置</a-select-option>
              <a-select-option value="ACK">已确认</a-select-option>
              <a-select-option value="RESOLVED">已关闭</a-select-option>
            </a-select>
            <a-input-search v-model:value="evFilter.keyword" placeholder="搜索告警标题/模型" size="small" style="width: 180px" @search="loadEvents" />
          </a-space>
        </template>

        <a-table :dataSource="events" :columns="eventCols" rowKey="id" size="small" :pagination="{ pageSize: 8 }">
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'sev'">
              <a-tag :color="sevColor(record.severity)">{{ record.severity }}</a-tag>
            </template>
            <template v-if="column.key === 'status'">
              <a-tag :color="record.status === 'OPEN' ? 'red' : 'green'">{{ record.status }}</a-tag>
            </template>
            <template v-if="column.key === 'action'">
              <a-space>
                <a-button type="link" size="small" @click="replayOnMap(record)">地图高亮回溯</a-button>
                <a-button v-if="record.status === 'OPEN'" type="link" size="small" @click="ackEvent(record.id)">确认</a-button>
              </a-space>
            </template>
          </template>
        </a-table>
      </a-card>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted, nextTick, onBeforeUnmount } from 'vue'
import { useRouter } from 'vue-router'
import { message } from 'ant-design-vue'
import { Graph } from '@antv/x6'
import * as echarts from 'echarts'
import http from '../api/http'

const router = useRouter()
const ontologies = ref<any[]>([])
const currentOntId = ref<number>()
const activeTab = ref('models')

const objectTypes = ref<any[]>([])
const drawings = ref<any[]>([])
const models = ref<any[]>([])
const events = ref<any[]>([])
const evFilter = reactive({ severity: undefined as any, status: undefined as any, keyword: '' })

const form = reactive<any>({
  id: null, name: '新建时空告警模型', category: 'CLUSTER', severity: 'HIGH',
  objectTypeId: null, drawingId: null, filterJson: '{}',
  ruleCfg: { minCount: 2, radiusMeters: 150000, windowMinutes: 60, behaviorType: 'ENTER_OR_EXIT', zoneRule: 'PRESENT', maxSpeed: 300 },
  flow: { nodes: [], edges: [] }
})

const x6Container = ref<HTMLElement | null>(null)
let graph: Graph | null = null
const sevChartRef = ref<HTMLElement | null>(null)
const rankChartRef = ref<HTMLElement | null>(null)
let sevChart: echarts.ECharts | null = null
let rankChart: echarts.ECharts | null = null

const sevColor = (s: string) => ({ HIGH: 'red', MEDIUM: 'orange', LOW: 'blue' }[s] || 'default')
const catLabel = (c: string) => ({ CLUSTER: '聚集群体行为', GEOFENCE_CROSS: '驶入驶出行为', ZONE_BEHAVIOR: '区域目标行为' }[c] || c)

const eventCols = [
  { title: '发生时间', dataIndex: 'occurred_at', width: 170 },
  { title: '等级', key: 'sev', width: 80 },
  { title: '告警模型', dataIndex: 'model_name', width: 180 },
  { title: '告警标题', dataIndex: 'title' },
  { title: '状态', key: 'status', width: 85 },
  { title: '操作', key: 'action', width: 170 }
]

async function init() {
  const res = await http.get('/ontology/ontologies')
  ontologies.value = res || []
  const pref = ontologies.value.find(o => o.code === 'maritime_air_kg') || ontologies.value[0]
  if (pref) {
    currentOntId.value = pref.id
    await loadAll()
  }
}

async function loadAll() {
  if (!currentOntId.value) return
  const [mRes, dRes, modRes] = await Promise.all([
    http.get(`/ontology/ontologies/${currentOntId.value}/model`),
    http.get(`/gis/${currentOntId.value}/drawings`),
    http.get('/gis/alerts/models', { params: { ontologyId: currentOntId.value } })
  ])
  objectTypes.value = mRes?.objectTypes || []
  drawings.value = dRes || []
  models.value = modRes || []
  if (models.value.length > 0) selectModel(models.value[0])
  await loadEvents()
  await loadStats()
}

function selectModel(m: any) {
  form.id = m.id
  form.name = m.name
  form.category = m.category
  form.severity = m.severity
  form.objectTypeId = m.object_type_id
  form.drawingId = m.drawing_id
  form.filterJson = JSON.stringify(m.filter || {}, null, 2)
  form.ruleCfg = { minCount: 2, radiusMeters: 150000, windowMinutes: 60, behaviorType: 'ENTER_OR_EXIT', zoneRule: 'PRESENT', maxSpeed: 300, ...(m.ruleCfg || {}) }
  form.flow = m.flow || { nodes: [], edges: [] }
  nextTick(renderFlow)
}

function newModel() {
  form.id = null
  form.name = '新建时空告警模型'
  form.category = 'GEOFENCE_CROSS'
  form.severity = 'HIGH'
  form.objectTypeId = objectTypes.value[0]?.id || null
  form.drawingId = drawings.value[0]?.id || null
  form.filterJson = '{}'
  form.flow = {
    nodes: [
      { id: 'n1', type: 'TARGET_SOURCE', label: '目标数据源', x: 40, y: 90 },
      { id: 'n2', type: 'ATTR_FILTER', label: '动静态属性过滤', x: 240, y: 90 },
      { id: 'n3', type: 'BEHAVIOR_RULE', label: '时空行为判定', x: 450, y: 90 },
      { id: 'n4', type: 'ALERT_OUTPUT', label: '触发告警输出', x: 660, y: 90 }
    ],
    edges: [{ source: 'n1', target: 'n2' }, { source: 'n2', target: 'n3' }, { source: 'n3', target: 'n4' }]
  }
  nextTick(renderFlow)
}

function renderFlow() {
  if (!x6Container.value) return
  if (!graph) {
    graph = new Graph({
      container: x6Container.value,
      background: { color: '#F8FAFC' },
      grid: { visible: true, type: 'dot', args: { color: '#CBD5E1', thickness: 1 } },
      panning: true,
      connecting: { router: 'manhattan', connector: { name: 'rounded' } }
    })
  }
  graph.clearCells()
  const colorMap: Record<string, string> = {
    TARGET_SOURCE: '#0F4C81',
    ATTR_FILTER: '#0D9488',
    BEHAVIOR_RULE: '#D97706',
    ALERT_OUTPUT: '#DC2626'
  }
  const nodes = form.flow?.nodes?.length ? form.flow.nodes : [
    { id: 'n1', type: 'TARGET_SOURCE', label: '目标源', x: 40, y: 90 },
    { id: 'n2', type: 'BEHAVIOR_RULE', label: catLabel(form.category), x: 300, y: 90 },
    { id: 'n3', type: 'ALERT_OUTPUT', label: form.severity + ' 告警', x: 560, y: 90 }
  ]
  const edges = form.flow?.edges?.length ? form.flow.edges : [{ source: 'n1', target: 'n2' }, { source: 'n2', target: 'n3' }]
  nodes.forEach((n: any) => {
    graph!.addNode({
      id: n.id, x: n.x, y: n.y, width: 165, height: 50,
      attrs: {
        body: { fill: '#FFFFFF', stroke: colorMap[n.type] || '#0F4C81', strokeWidth: 2, rx: 8, ry: 8 },
        label: { text: n.label, fill: '#0F172A', fontSize: 12 }
      }
    })
  })
  edges.forEach((e: any) => {
    graph!.addEdge({
      source: e.source, target: e.target,
      attrs: { line: { stroke: '#64748B', strokeWidth: 1.8, targetMarker: { name: 'block', width: 9, height: 6 } } }
    })
  })
}

function addNodeToFlow(type: string, label: string) {
  if (!form.flow.nodes) form.flow.nodes = []
  const id = 'n' + (form.flow.nodes.length + 1)
  const prev = form.flow.nodes[form.flow.nodes.length - 1]
  form.flow.nodes.push({ id, type, label, x: 40 + form.flow.nodes.length * 185, y: 90 })
  if (prev) {
    if (!form.flow.edges) form.flow.edges = []
    form.flow.edges.push({ source: prev.id, target: id })
  }
  renderFlow()
}

async function saveModel() {
  if (!currentOntId.value) return
  // 实时从 X6 画布序列化用户拖拽后的节点坐标与连线拓扑
  if (graph) {
    const typeById = new Map((form.flow?.nodes || []).map((n: any) => [n.id, n.type]))
    form.flow = {
      nodes: graph.getNodes().map(n => ({
        id: n.id,
        type: typeById.get(n.id) || 'BEHAVIOR_RULE',
        label: n.attr('label/text') || n.id,
        x: Math.round(n.position().x),
        y: Math.round(n.position().y)
      })),
      edges: graph.getEdges().map(e => ({
        source: e.getSourceCellId(),
        target: e.getTargetCellId()
      }))
    }
  }
  const res = await http.post('/gis/alerts/models', {
    id: form.id,
    name: form.name,
    category: form.category,
    severity: form.severity,
    objectTypeId: form.objectTypeId,
    drawingId: form.drawingId,
    filter: JSON.parse(form.filterJson || '{}'),
    ruleCfg: form.ruleCfg,
    flow: form.flow,
    enabled: true
  }, { params: { ontologyId: currentOntId.value } })
  form.id = res.id
  message.success('告警模型已保存')
  await loadAll()
}

async function toggleModel(id: number, enabled: boolean) {
  await http.put(`/gis/alerts/models/${id}/toggle`, { enabled })
  await loadAll()
}

async function deleteModel(id: number) {
  await http.delete(`/gis/alerts/models/${id}`)
  message.success('已删除模型')
  await loadAll()
}

async function evalModel(id: number) {
  const res = await http.post(`/gis/alerts/models/${id}/evaluate`)
  message.success(`检测完成，新生成 ${res.alertsGenerated} 条告警事件`)
  await loadEvents()
  await loadStats()
}

async function loadEvents() {
  if (!currentOntId.value) return
  const res = await http.get('/gis/alerts/events', { params: { ontologyId: currentOntId.value, ...evFilter } })
  events.value = res || []
}

async function loadStats() {
  if (!currentOntId.value) return
  const res = await http.get('/gis/alerts/stats', { params: { ontologyId: currentOntId.value } })
  const d = res || {}
  await nextTick()
  if (sevChartRef.value) {
    if (!sevChart) sevChart = echarts.init(sevChartRef.value)
    sevChart.setOption({
      tooltip: { trigger: 'item' },
      series: [{ type: 'pie', radius: ['42%', '74%'], data: (d.bySeverity || []).map((x: any) => ({ name: x.severity, value: x.cnt })) }]
    })
  }
  if (rankChartRef.value) {
    if (!rankChart) rankChart = echarts.init(rankChartRef.value)
    const mr = d.modelRanking || []
    rankChart.setOption({
      tooltip: { trigger: 'axis' },
      grid: { top: 18, bottom: 26, left: 130, right: 20 },
      xAxis: { type: 'value' },
      yAxis: { type: 'category', data: mr.map((x: any) => x.model_name) },
      series: [{ type: 'bar', itemStyle: { color: '#DC2626', borderRadius: [0, 4, 4, 0] }, data: mr.map((x: any) => x.cnt) }]
    })
  }
}

async function ackEvent(id: number) {
  await http.put(`/gis/alerts/events/${id}/status`, { status: 'ACK' })
  message.success('告警已确认')
  await loadEvents()
}

function replayOnMap(record: any) {
  router.push({
    name: 'gis-situation',
    query: { ontologyId: String(currentOntId.value), alertId: String(record.id), targetIds: (record.targetIds || []).join(','), lng: String(record.lng || ''), lat: String(record.lat || '') }
  })
}

onMounted(init)
onBeforeUnmount(() => { graph?.dispose(); sevChart?.dispose(); rankChart?.dispose() })
</script>

<style scoped>
.alert-page { display: flex; flex-direction: column; gap: 10px; height: calc(100vh - 108px); }
.top-bar { display: flex; justify-content: space-between; align-items: center; background: #fff; padding: 10px 16px; border: 1px solid #E2E8F0; border-radius: 8px; }
.models-layout { display: flex; flex: 1; gap: 10px; min-height: 0; }
.model-list { width: 265px; background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 10px; overflow-y: auto; }
.panel-hd { font-weight: 600; font-size: 13px; color: #0F172A; margin-bottom: 10px; }
.model-card { border: 1px solid #E2E8F0; border-radius: 6px; padding: 8px 10px; margin-bottom: 8px; cursor: pointer; }
.model-card.active { border-color: #0F4C81; background: #EFF6FF; }
.mc-top { display: flex; justify-content: space-between; align-items: center; margin-bottom: 6px; font-size: 13px; }
.mc-meta { display: flex; gap: 4px; margin-bottom: 4px; }
.mc-ops { display: flex; justify-content: flex-end; }
.editor-panel { flex: 1; display: flex; flex-direction: column; gap: 8px; min-width: 0; }
.editor-bar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; background: #fff; padding: 10px 12px; border: 1px solid #E2E8F0; border-radius: 8px; }
.x6-wrap { flex: 1; background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; display: flex; flex-direction: column; overflow: hidden; }
.x6-palette { padding: 8px 12px; border-bottom: 1px solid #E2E8F0; display: flex; align-items: center; gap: 8px; }
.x6-canvas { flex: 1; width: 100%; }
.cfg-panel { background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 10px 14px; }
.cfg-hd { font-weight: 600; font-size: 12px; color: #334155; margin-bottom: 6px; }
.mono-input { font-family: ui-monospace, monospace; font-size: 12px; }
.muted { color: #64748B; font-size: 12px; }
.events-view { flex: 1; overflow-y: auto; }
</style>
