<template>
  <div style="display: flex; flex-direction: column; height: calc(100vh - 96px); background: #fff; border-radius: 8px; overflow: hidden; box-shadow: 0 1px 3px rgba(0,0,0,0.06)">
    <!-- 顶部工具栏 -->
    <div style="padding: 10px 16px; border-bottom: 1px solid #f0f0f0; display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap">
      <a-space>
        <a-select v-model:value="currentPipelineId" style="width: 240px" placeholder="选择整编流程" @change="loadPipeline">
          <a-select-option v-for="p in pipelines" :key="p.id" :value="p.id">{{ p.name }}</a-select-option>
        </a-select>
        <a-button @click="newPipeline">新建</a-button>
        <a-input v-model:value="pipelineName" placeholder="整编流程名称" style="width: 220px" />
      </a-space>

      <a-space>
        <a-button @click="autoLayout">自动布局</a-button>
        <a-button @click="validateDag" :loading="validating">参数检查</a-button>
        <a-button type="primary" ghost @click="previewDag" :loading="running">预运行</a-button>
        <a-button type="primary" @click="runPipeline" :loading="running" :disabled="!currentPipelineId">立即运行</a-button>
        <a-button @click="openScheduleModal" :disabled="!currentPipelineId">调度配置</a-button>
        <a-button type="primary" @click="savePipeline" :loading="saving">保存</a-button>
      </a-space>
    </div>

    <!-- 主工作区：左算子库 + 中X6画布 + 右属性栏 -->
    <div style="flex: 1; display: flex; min-height: 0">
      <!-- 左侧 8 大类算子库 -->
      <div style="width: 230px; border-right: 1px solid #f0f0f0; display: flex; flex-direction: column; background: #fafafa">
        <div style="padding: 10px">
          <a-input-search v-model:value="opKeyword" placeholder="搜索 8 大类算子..." size="small" allowClear />
        </div>
        <div style="flex: 1; overflow-y: auto; padding: 0 8px 12px">
          <a-collapse v-model:activeKey="activeCats" ghost size="small">
            <a-collapse-panel v-for="grp in filteredOperatorGroups" :key="grp.category" :header="`${grp.label} (${grp.operators.length})`">
              <div style="display: flex; flex-direction: column; gap: 6px">
                <div
                  v-for="op in grp.operators"
                  :key="op.operatorKey"
                  draggable="true"
                  @dragstart="onDragStart($event, op)"
                  @click="addOperatorNode(op)"
                  style="padding: 6px 10px; background: #fff; border: 1px solid #e8e8e8; border-radius: 6px; cursor: pointer; font-size: 12px; display: flex; justify-content: space-between; align-items: center"
                  :title="op.description"
                >
                  <span>{{ op.name }}</span>
                  <span style="font-size: 10px; color: #8c8c8c">+</span>
                </div>
              </div>
            </a-collapse-panel>
          </a-collapse>
        </div>
      </div>

      <!-- 中间 AntV X6 画布 -->
      <div
        style="flex: 1; position: relative; background: #f8fafc"
        @dragover.prevent
        @drop="onCanvasDrop"
      >
        <div ref="canvasRef" style="width: 100%; height: 100%" />
        <div style="position: absolute; left: 12px; top: 10px; background: rgba(255,255,255,0.9); padding: 4px 10px; border-radius: 4px; font-size: 12px; color: #595959; border: 1px solid #f0f0f0">
          提示：点击或拖拽左侧算子到画布，拖动右侧圆点连线，按 Delete 删除选中项
        </div>
      </div>

      <!-- 右侧节点属性配置面板 -->
      <div style="width: 310px; border-left: 1px solid #f0f0f0; overflow-y: auto; padding: 14px; background: #fff">
        <template v-if="selectedNode">
          <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px">
            <div style="font-weight: 600; font-size: 14px">节点属性配置</div>
            <a-button size="small" danger @click="deleteSelectedNode">删除节点</a-button>
          </div>
          <a-tag color="blue" style="margin-bottom: 12px">{{ selectedOpDef?.categoryLabel }} · {{ selectedOpDef?.name }}</a-tag>
          <a-form layout="vertical" size="small">
            <a-form-item label="节点名称">
              <a-input v-model:value="selectedNode.label" @change="syncNodeLabel" />
            </a-form-item>
            <a-form-item
              v-for="field in selectedOpDef?.paramSchema || []"
              :key="field.name"
              :label="field.label"
              :required="field.required"
            >
              <a-select
                v-if="field.type === 'datasource'"
                v-model:value="selectedNode.params[field.name]"
                placeholder="选择数据源"
              >
                <a-select-option v-for="ds in datasources" :key="ds.id" :value="ds.id">{{ ds.name }} ({{ ds.ds_type }})</a-select-option>
              </a-select>
              <a-select
                v-else-if="field.type === 'file'"
                v-model:value="selectedNode.params[field.name]"
                placeholder="选择文件资源"
              >
                <a-select-option v-for="fl in fileResources" :key="fl.id" :value="fl.id">{{ fl.name }} ({{ fl.file_type }})</a-select-option>
              </a-select>
              <a-select
                v-else-if="field.type === 'select'"
                v-model:value="selectedNode.params[field.name]"
              >
                <a-select-option v-for="opt in field.options" :key="opt" :value="opt">{{ opt }}</a-select-option>
              </a-select>
              <a-switch
                v-else-if="field.type === 'boolean'"
                v-model:checked="selectedNode.params[field.name]"
              />
              <a-input-number
                v-else-if="field.type === 'number'"
                v-model:value="selectedNode.params[field.name]"
                style="width: 100%"
              />
              <a-textarea
                v-else-if="field.type === 'code'"
                v-model:value="selectedNode.params[field.name]"
                :rows="4"
                :placeholder="field.placeholder"
                style="font-family: monospace"
              />
              <a-input
                v-else
                v-model:value="selectedNode.params[field.name]"
                :placeholder="field.placeholder"
              />
            </a-form-item>
          </a-form>
        </template>
        <a-empty v-else description="点击画布中的算子节点进行配置" style="margin-top: 80px" />
      </div>
    </div>

    <!-- 底部结果抽屉：数据预览 / 参数检查 / 任务实例与节点日志 -->
    <div style="height: 230px; border-top: 1px solid #f0f0f0; display: flex; flex-direction: column; background: #fff">
      <a-tabs v-model:activeKey="bottomTab" size="small" style="padding: 0 14px">
        <a-tab-pane key="preview" :tab="`数据预览 ${activePreviewNode ? '(' + activePreviewNode.nodeLabel + ': ' + activePreviewNode.outRows + '行)' : ''}`" />
        <a-tab-pane key="validate" :tab="`参数检查 (${validationErrors.length})`" />
        <a-tab-pane key="instances" tab="运行实例与节点日志" />
      </a-tabs>

      <div style="flex: 1; overflow: auto; padding: 0 14px 10px">
        <template v-if="bottomTab === 'preview'">
          <div v-if="activePreviewNode">
            <div style="margin-bottom: 6px; font-size: 12px; color: #595959; display: flex; gap: 16px">
              <span>状态: <a-tag :color="activePreviewNode.status === 'SUCCESS' ? 'green' : 'red'">{{ activePreviewNode.status }}</a-tag></span>
              <span>输入行数: {{ activePreviewNode.inRows }}</span>
              <span>输出行数: {{ activePreviewNode.outRows }}</span>
              <span>耗时: {{ activePreviewNode.durationMs }} ms</span>
              <span v-if="activePreviewNode.error" style="color: #ff4d4f">错误: {{ activePreviewNode.error }}</span>
            </div>
            <a-table
              :dataSource="activePreviewNode.previewRows"
              :columns="previewColumns"
              size="small"
              :pagination="false"
              :scroll="{ x: 'max-content', y: 120 }"
            />
          </div>
          <a-empty v-else description="点击「预运行」或「立即运行」后，选中任意节点查看该节点输出预览" :imageStyle="{ height: '40px' }" />
        </template>

        <template v-else-if="bottomTab === 'validate'">
          <a-alert v-if="validationPassed" type="success" show-icon message="参数与拓扑检查全部通过！" />
          <a-list v-else size="small" :data-source="validationErrors">
            <template #renderItem="{ item }">
              <a-list-item style="cursor: pointer" @click="focusNode(item.nodeId)">
                <a-tag color="red">{{ item.nodeLabel || '图结构' }}</a-tag>
                <span>{{ item.message }}</span>
              </a-list-item>
            </template>
          </a-list>
        </template>

        <template v-else-if="bottomTab === 'instances'">
          <div style="margin-bottom: 6px">
            <a-button size="small" @click="loadInstances">刷新记录</a-button>
          </div>
          <a-table :dataSource="instances" :columns="instColumns" rowKey="id" size="small" :pagination="false">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'status'">
                <a-tag :color="record.status === 'SUCCESS' ? 'green' : record.status === 'FAILED' ? 'red' : 'blue'">{{ record.status }}</a-tag>
              </template>
              <template v-else-if="column.key === 'actions'">
                <a-space>
                  <a-button size="small" @click="viewInstanceLogs(record.id)">节点日志</a-button>
                  <a-button size="small" type="primary" ghost @click="rerunInstance(record.id)">重跑</a-button>
                </a-space>
              </template>
            </template>
          </a-table>
        </template>
      </div>
    </div>

    <!-- 调度策略弹窗 -->
    <a-modal v-model:open="scheduleOpen" title="采集任务调度策略配置" @ok="saveSchedule">
      <a-form :model="scheduleForm" layout="vertical">
        <a-form-item label="调度策略">
          <a-select v-model:value="scheduleForm.scheduleType">
            <a-select-option value="MANUAL">手动执行</a-select-option>
            <a-select-option value="ONCE">指定时间执行 (ISO-8601)</a-select-option>
            <a-select-option value="INTERVAL">周期执行 (秒)</a-select-option>
            <a-select-option value="CRON">调度执行 (Quartz Cron)</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item v-if="scheduleForm.scheduleType !== 'MANUAL'" label="策略表达式">
          <a-input
            v-model:value="scheduleForm.scheduleExpr"
            :placeholder="scheduleForm.scheduleType === 'INTERVAL' ? '例如: 60' : scheduleForm.scheduleType === 'CRON' ? '例如: 0 0/5 * * * ?' : '例如: 2026-11-20T18:00:00Z'"
          />
        </a-form-item>
        <a-form-item label="启用调度">
          <a-switch v-model:checked="scheduleForm.enabled" />
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 节点详细日志弹窗 -->
    <a-modal v-model:open="logsModalOpen" title="节点运行状态与详细日志" :footer="null" width="820px">
      <a-table :dataSource="instanceLogs" :columns="logCols" rowKey="id" size="small" :pagination="false">
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'status'">
            <a-tag :color="record.status === 'SUCCESS' ? 'green' : 'red'">{{ record.status }}</a-tag>
          </template>
          <template v-else-if="column.key === 'log_text'">
            <pre style="margin: 0; font-size: 11px; white-space: pre-wrap">{{ record.log_text }}</pre>
          </template>
        </template>
      </a-table>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onUnmounted } from 'vue'
import { Graph } from '@antv/x6'
import { message } from 'ant-design-vue'
import http from '../api/http'

const canvasRef = ref<HTMLElement>()
let graph: Graph | null = null

const operatorGroups = ref<any[]>([])
const activeCats = ref<string[]>(['IO', 'CLEAN', 'SECURITY', 'AGGREGATE'])
const opKeyword = ref('')
const datasources = ref<any[]>([])
const fileResources = ref<any[]>([])
const pipelines = ref<any[]>([])
const currentPipelineId = ref<number | undefined>(undefined)
const pipelineName = ref('新建整编流程')
const saving = ref(false)
const validating = ref(false)
const running = ref(false)

const nodeDataMap = reactive<Record<string, any>>({})
const selectedNodeId = ref<string | null>(null)
const bottomTab = ref('preview')
const runResultsMap = reactive<Record<string, any>>({})
const validationPassed = ref(false)
const validationErrors = ref<any[]>([])
const instances = ref<any[]>([])
const logsModalOpen = ref(false)
const instanceLogs = ref<any[]>([])

const scheduleOpen = ref(false)
const scheduleForm = reactive({ scheduleType: 'MANUAL', scheduleExpr: '', enabled: false })

const instColumns = [
  { title: '实例ID', dataIndex: 'id', width: 80 },
  { title: '触发方式', dataIndex: 'trigger_type', width: 100 },
  { title: '状态', key: 'status', width: 90 },
  { title: '输入行', dataIndex: 'input_rows', width: 80 },
  { title: '输出行', dataIndex: 'output_rows', width: 80 },
  { title: '开始时间', dataIndex: 'started_at', width: 190 },
  { title: '错误信息', dataIndex: 'error_message', ellipsis: true },
  { title: '操作', key: 'actions', width: 160 }
]

const logCols = [
  { title: '节点名', dataIndex: 'node_name', width: 150 },
  { title: '算子', dataIndex: 'operator_key', width: 110 },
  { title: '状态', key: 'status', width: 90 },
  { title: '入/出行', customRender: ({ record }: any) => `${record.in_rows} / ${record.out_rows}`, width: 90 },
  { title: '详细日志', key: 'log_text' }
]

const operatorIndex = computed(() => {
  const m: Record<string, any> = {}
  for (const g of operatorGroups.value) {
    for (const op of g.operators) m[op.operatorKey] = op
  }
  return m
})

const filteredOperatorGroups = computed(() => {
  const kw = opKeyword.value.trim().toLowerCase()
  if (!kw) return operatorGroups.value
  return operatorGroups.value
    .map((g) => ({
      ...g,
      operators: g.operators.filter((o: any) => o.name.toLowerCase().includes(kw) || o.operatorKey.toLowerCase().includes(kw))
    }))
    .filter((g) => g.operators.length > 0)
})

const selectedNode = computed(() => (selectedNodeId.value ? nodeDataMap[selectedNodeId.value] : null))
const selectedOpDef = computed(() => (selectedNode.value ? operatorIndex.value[selectedNode.value.operatorKey] : null))
const activePreviewNode = computed(() => {
  if (selectedNodeId.value && runResultsMap[selectedNodeId.value]) {
    return runResultsMap[selectedNodeId.value]
  }
  const keys = Object.keys(runResultsMap)
  return keys.length > 0 ? runResultsMap[keys[keys.length - 1]] : null
})

const previewColumns = computed(() =>
  (activePreviewNode.value?.columns || []).map((c: string) => ({ title: c, dataIndex: c, ellipsis: true, width: 140 }))
)

const catColor = (cat?: string) => {
  const map: Record<string, string> = {
    IO: '#1677ff', TRANSFORM: '#722ed1', AGGREGATE: '#13c2c2', CLEAN: '#52c41a',
    DATETIME: '#fa8c16', SECURITY: '#eb2f96', NUMBER: '#2f54eb', SCRIPT: '#faad14'
  }
  return map[cat || ''] || '#1677ff'
}

const initGraph = () => {
  if (!canvasRef.value) return
  graph = new Graph({
    container: canvasRef.value,
    autoResize: true,
    grid: { visible: true, type: 'dot', size: 16, args: { color: '#d9d9d9', thickness: 1 } },
    panning: true,
    mousewheel: { enabled: true, modifiers: ['ctrl', 'meta'] },
    connecting: {
      router: 'manhattan',
      connector: { name: 'rounded', args: { radius: 8 } },
      anchor: 'center',
      connectionPoint: 'anchor',
      allowBlank: false,
      allowLoop: false,
      snap: { radius: 20 },
      createEdge() {
        return graph!.createEdge({
          attrs: { line: { stroke: '#8c8c8c', strokeWidth: 1.5, targetMarker: { name: 'block', width: 10, height: 6 } } }
        })
      }
    }
  })

  graph.on('node:click', ({ node }) => {
    selectedNodeId.value = node.id
    highlightSelected(node.id)
  })
  graph.on('blank:click', () => {
    selectedNodeId.value = null
    highlightSelected(null)
  })
}

const highlightSelected = (id: string | null) => {
  if (!graph) return
  graph.getNodes().forEach((n) => {
    const statusBorder = n.getData()?.statusBorder
    n.attr('body/stroke', n.id === id ? '#1677ff' : statusBorder || '#d9d9d9')
    n.attr('body/strokeWidth', n.id === id ? 2.5 : 1.5)
  })
}

const createX6Node = (id: string, opKey: string, label: string, x: number, y: number, params: Record<string, any>) => {
  if (!graph) return
  const def = operatorIndex.value[opKey]
  const color = catColor(def?.category)
  const ports: any[] = []
  if (!def || def.inPorts > 0) ports.push({ id: 'in', group: 'in' })
  if (!def || def.outPorts > 0) ports.push({ id: 'out', group: 'out' })

  nodeDataMap[id] = { id, operatorKey: opKey, label, params: { ...params } }
  graph.addNode({
    id,
    x,
    y,
    width: 185,
    height: 54,
    shape: 'rect',
    attrs: {
      body: { fill: '#ffffff', stroke: '#d9d9d9', strokeWidth: 1.5, rx: 8, ry: 8 },
      label: { text: label, fill: '#1f1f1f', fontSize: 12, fontWeight: 500 }
    },
    ports: {
      groups: {
        in: { position: 'left', attrs: { circle: { r: 5, magnet: true, stroke: color, strokeWidth: 1.5, fill: '#fff' } } },
        out: { position: 'right', attrs: { circle: { r: 5, magnet: true, stroke: color, strokeWidth: 1.5, fill: '#fff' } } }
      },
      items: ports
    }
  })
}

const addOperatorNode = (op: any, x?: number, y?: number) => {
  const id = `n_${Date.now().toString(36)}_${Math.floor(Math.random() * 100)}`
  const defaults: Record<string, any> = {}
  for (const f of op.paramSchema || []) {
    if (f.defaultValue !== null && f.defaultValue !== undefined) defaults[f.name] = f.defaultValue
  }
  const count = graph ? graph.getNodes().length : 0
  createX6Node(id, op.operatorKey, op.name, x ?? 80 + (count % 4) * 230, y ?? 90 + Math.floor(count / 4) * 110, defaults)
  selectedNodeId.value = id
  highlightSelected(id)
}

let draggingOp: any = null
const onDragStart = (_e: DragEvent, op: any) => { draggingOp = op }
const onCanvasDrop = (e: DragEvent) => {
  if (!draggingOp || !graph || !canvasRef.value) return
  const rect = canvasRef.value.getBoundingClientRect()
  const pt = graph.clientToLocal(e.clientX, e.clientY)
  addOperatorNode(draggingOp, pt.x - 90, pt.y - 25)
  draggingOp = null
}

const syncNodeLabel = () => {
  if (!graph || !selectedNode.value) return
  const cell = graph.getCellById(selectedNode.value.id)
  cell?.attr('label/text', selectedNode.value.label)
}

const deleteSelectedNode = () => {
  if (!graph || !selectedNodeId.value) return
  graph.removeNode(selectedNodeId.value)
  delete nodeDataMap[selectedNodeId.value]
  selectedNodeId.value = null
}

const serializeDag = () => {
  if (!graph) return { version: '1.0', nodes: [], edges: [] }
  const nodes = graph.getNodes().map((n) => {
    const pos = n.position()
    const d = nodeDataMap[n.id] || { operatorKey: '', label: n.id, params: {} }
    return { id: n.id, operatorKey: d.operatorKey, label: d.label, position: { x: pos.x, y: pos.y }, params: d.params }
  })
  const edges = graph.getEdges().map((e) => ({
    id: e.id,
    source: e.getSourceCellId(),
    target: e.getTargetCellId(),
    sourcePort: 'out',
    targetPort: 'in'
  }))
  return { version: '1.0', nodes, edges }
}

const renderDag = (dag: any) => {
  if (!graph) return
  graph.clearCells()
  Object.keys(nodeDataMap).forEach((k) => delete nodeDataMap[k])
  Object.keys(runResultsMap).forEach((k) => delete runResultsMap[k])
  selectedNodeId.value = null

  for (const n of dag?.nodes || []) {
    createX6Node(n.id, n.operatorKey, n.label, n.position?.x ?? 80, n.position?.y ?? 120, n.params || {})
  }
  for (const e of dag?.edges || []) {
    graph.addEdge({
      id: e.id,
      source: { cell: e.source, port: 'out' },
      target: { cell: e.target, port: 'in' },
      attrs: { line: { stroke: '#8c8c8c', strokeWidth: 1.5, targetMarker: { name: 'block', width: 10, height: 6 } } }
    })
  }
}

const autoLayout = () => {
  if (!graph) return
  const nodes = graph.getNodes()
  nodes.forEach((n, idx) => {
    n.position(60 + (idx % 5) * 230, 100 + Math.floor(idx / 5) * 120)
  })
  graph.centerContent()
}

const validateDag = async () => {
  validating.value = true
  try {
    const res: any = await http.post('/etl/validate', serializeDag())
    validationPassed.value = res.valid
    validationErrors.value = [
      ...(res.graphErrors || []).map((m: string) => ({ nodeId: null, nodeLabel: '图结构', message: m })),
      ...(res.nodeErrors || [])
    ]
    bottomTab.value = 'validate'
    // 高亮报错节点
    const errSet = new Set((res.nodeErrors || []).map((e: any) => e.nodeId))
    graph?.getNodes().forEach((n) => {
      const border = errSet.has(n.id) ? '#ff4d4f' : '#52c41a'
      n.setData({ statusBorder: border })
      n.attr('body/stroke', border)
    })
    if (res.valid) message.success('参数检查通过')
    else message.warning(`发现 ${validationErrors.value.length} 处配置错误`)
  } finally {
    validating.value = false
  }
}

const applyRunResult = (res: any) => {
  Object.keys(runResultsMap).forEach((k) => delete runResultsMap[k])
  for (const nr of res.nodes || []) {
    runResultsMap[nr.nodeId] = nr
    const cell = graph?.getCellById(nr.nodeId)
    const border = nr.status === 'SUCCESS' ? '#52c41a' : '#ff4d4f'
    cell?.setData({ statusBorder: border })
    cell?.attr('body/stroke', border)
  }
  bottomTab.value = 'preview'
  if (res.success) message.success(`执行成功，共耗时 ${res.totalDurationMs} ms`)
  else message.error(res.errorMessage || '执行失败')
}

const previewDag = async () => {
  running.value = true
  try {
    const res: any = await http.post('/etl/preview', serializeDag())
    applyRunResult(res)
  } finally {
    running.value = false
  }
}

const runPipeline = async () => {
  if (!currentPipelineId.value) return
  running.value = true
  try {
    await savePipeline()
    const res: any = await http.post(`/etl/pipelines/${currentPipelineId.value}/run`)
    applyRunResult(res)
    loadInstances()
  } finally {
    running.value = false
  }
}

const savePipeline = async () => {
  saving.value = true
  try {
    const payload = { name: pipelineName.value, description: '', dag: serializeDag() }
    if (currentPipelineId.value) {
      await http.put(`/etl/pipelines/${currentPipelineId.value}`, payload)
      message.success('整编流程已保存')
    } else {
      const res: any = await http.post('/etl/pipelines', payload)
      currentPipelineId.value = res.id
      message.success('整编流程已创建')
    }
    await loadPipelineList()
  } finally {
    saving.value = false
  }
}

const newPipeline = () => {
  currentPipelineId.value = undefined
  pipelineName.value = '未命名整编流程'
  renderDag({ version: '1.0', nodes: [], edges: [] })
}

const loadPipelineList = async () => {
  pipelines.value = (await http.get('/etl/pipelines')) as any
}

const loadPipeline = async (id: number) => {
  const rec: any = await http.get(`/etl/pipelines/${id}`)
  pipelineName.value = rec.name
  scheduleForm.scheduleType = rec.schedule_type || 'MANUAL'
  scheduleForm.scheduleExpr = rec.schedule_expr || ''
  scheduleForm.enabled = Boolean(rec.enabled)
  renderDag(rec.dag)
  loadInstances()
}

const openScheduleModal = () => { scheduleOpen.value = true }
const saveSchedule = async () => {
  if (!currentPipelineId.value) return
  await http.post(`/etl/pipelines/${currentPipelineId.value}/schedule`, scheduleForm)
  message.success('调度策略已更新')
  scheduleOpen.value = false
}

const loadInstances = async () => {
  instances.value = (await http.get('/tasks/instances', { params: { taskType: 'ETL', taskId: currentPipelineId.value } })) as any
}

const viewInstanceLogs = async (instId: number) => {
  instanceLogs.value = (await http.get(`/tasks/instances/${instId}/logs`)) as any
  logsModalOpen.value = true
}

const rerunInstance = async (instId: number) => {
  running.value = true
  try {
    const res: any = await http.post(`/tasks/instances/${instId}/rerun`)
    applyRunResult(res)
    loadInstances()
  } finally {
    running.value = false
  }
}

const focusNode = (nodeId: string | null) => {
  if (!nodeId || !graph) return
  selectedNodeId.value = nodeId
  highlightSelected(nodeId)
}

const onKeyDown = (e: KeyboardEvent) => {
  if (e.key === 'Delete' && selectedNodeId.value && document.activeElement === document.body) {
    deleteSelectedNode()
  }
}

onMounted(async () => {
  initGraph()
  window.addEventListener('keydown', onKeyDown)
  const [ops, ds, fls] = await Promise.all([
    http.get('/etl/operators'),
    http.get('/datasources'),
    http.get('/files')
  ])
  operatorGroups.value = ops as any
  datasources.value = ds as any
  fileResources.value = fls as any
  await loadPipelineList()
  if (pipelines.value.length > 0) {
    currentPipelineId.value = pipelines.value[0].id
    await loadPipeline(pipelines.value[0].id)
  }
})

onUnmounted(() => {
  window.removeEventListener('keydown', onKeyDown)
  graph?.dispose()
})
</script>
