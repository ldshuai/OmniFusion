<template>
  <div style="display: flex; flex-direction: column; height: calc(100vh - 96px); background: #fff; border-radius: 8px; overflow: hidden; box-shadow: 0 1px 3px rgba(0,0,0,0.06)">
    <!-- 顶部工具栏 -->
    <div style="padding: 10px 16px; border-bottom: 1px solid #f0f0f0; display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap">
      <a-space>
        <a-select v-model:value="currentJobId" style="width: 240px" placeholder="选择实时流作业" @change="loadJob">
          <a-select-option v-for="j in jobs" :key="j.id" :value="j.id">
            <a-badge :status="j.status === 'RUNNING' ? 'processing' : 'default'" /> {{ j.name }}
          </a-select-option>
        </a-select>
        <a-button @click="newJob">新建</a-button>
        <a-input v-model:value="jobName" placeholder="实时流作业名称" style="width: 210px" />
        <a-tag :color="jobStatus === 'RUNNING' ? 'green' : 'default'">{{ jobStatus }}</a-tag>
      </a-space>

      <a-space>
        <a-button type="primary" v-if="jobStatus !== 'RUNNING'" @click="startJob" :disabled="!currentJobId">启动作业</a-button>
        <a-button danger v-else @click="stopJob">停止作业</a-button>
        <a-button @click="simModalOpen = true" :disabled="!currentJobId">模拟推流测试</a-button>
        <a-button type="primary" ghost @click="saveJob" :loading="saving">保存</a-button>
      </a-space>
    </div>

    <!-- 主画布区域 -->
    <div style="flex: 1; display: flex; min-height: 0">
      <!-- 左侧实时算子库 -->
      <div style="width: 220px; border-right: 1px solid #f0f0f0; padding: 10px 8px; overflow-y: auto; background: #fafafa">
        <a-collapse v-model:activeKey="activeCats" ghost size="small">
          <a-collapse-panel v-for="grp in operatorGroups" :key="grp.category" :header="grp.label">
            <div style="display: flex; flex-direction: column; gap: 6px">
              <div
                v-for="op in grp.operators"
                :key="op.operatorKey"
                @click="addNode(op)"
                style="padding: 7px 10px; background: #fff; border: 1px solid #e8e8e8; border-radius: 6px; cursor: pointer; font-size: 12px; display: flex; justify-content: space-between"
                :title="op.description"
              >
                <span>{{ op.name }}</span>
                <span style="color: #8c8c8c">+</span>
              </div>
            </div>
          </a-collapse-panel>
        </a-collapse>
      </div>

      <!-- 中间 AntV X6 画布 -->
      <div style="flex: 1; position: relative; background: #f8fafc">
        <div ref="canvasRef" style="width: 100%; height: 100%" />
      </div>

      <!-- 右侧节点配置 -->
      <div style="width: 300px; border-left: 1px solid #f0f0f0; padding: 14px; overflow-y: auto">
        <template v-if="selectedNode">
          <div style="display: flex; justify-content: space-between; margin-bottom: 10px">
            <span style="font-weight: 600">节点属性</span>
            <a-button size="small" danger @click="deleteSelectedNode">删除</a-button>
          </div>
          <a-tag color="blue" style="margin-bottom: 10px">{{ selectedOpDef?.name }}</a-tag>
          <a-form layout="vertical" size="small">
            <a-form-item label="节点名称">
              <a-input v-model:value="selectedNode.label" @change="syncLabel" />
            </a-form-item>
            <a-form-item v-for="field in selectedOpDef?.paramSchema || []" :key="field.name" :label="field.label" :required="field.required">
              <a-select v-if="field.type === 'datasource'" v-model:value="selectedNode.params[field.name]">
                <a-select-option v-for="ds in datasources" :key="ds.id" :value="ds.id">{{ ds.name }}</a-select-option>
              </a-select>
              <a-select v-else-if="field.type === 'select'" v-model:value="selectedNode.params[field.name]">
                <a-select-option v-for="opt in field.options" :key="opt" :value="opt">{{ opt }}</a-select-option>
              </a-select>
              <a-switch v-else-if="field.type === 'boolean'" v-model:checked="selectedNode.params[field.name]" />
              <a-input-number v-else-if="field.type === 'number'" v-model:value="selectedNode.params[field.name]" style="width: 100%" />
              <a-textarea v-else-if="field.type === 'code'" v-model:value="selectedNode.params[field.name]" :rows="4" style="font-family: monospace" />
              <a-input v-else v-model:value="selectedNode.params[field.name]" :placeholder="field.placeholder" />
            </a-form-item>
          </a-form>
        </template>
        <a-empty v-else description="点击画布节点配置实时流参数" style="margin-top: 80px" />
      </div>
    </div>

    <!-- 底部实时指标与流处理日志 -->
    <div style="height: 200px; border-top: 1px solid #f0f0f0; padding: 12px 16px; display: flex; gap: 16px; background: #fff">
      <div style="width: 300px; border-right: 1px solid #f0f0f0; padding-right: 16px">
        <div style="font-weight: 600; margin-bottom: 10px">实时监控指标</div>
        <a-row :gutter="8">
          <a-col :span="8"><a-statistic title="接入消息" :value="liveMetrics.inCount || 0" /></a-col>
          <a-col :span="8"><a-statistic title="输出记录" :value="liveMetrics.outCount || 0" :valueStyle="{ color: '#52c41a' }" /></a-col>
          <a-col :span="8"><a-statistic title="异常数" :value="liveMetrics.errCount || 0" :valueStyle="{ color: '#ff4d4f' }" /></a-col>
        </a-row>
        <div style="margin-top: 10px; font-size: 12px; color: #8c8c8c">
          最近消息: {{ liveMetrics.lastMessageAt || '-' }}
        </div>
      </div>
      <div style="flex: 1; display: flex; flex-direction: column; min-width: 0">
        <div style="font-weight: 600; margin-bottom: 6px">实时处理日志流</div>
        <div style="flex: 1; overflow-y: auto; background: #0f172a; color: #e2e8f0; border-radius: 6px; padding: 8px 12px; font-family: monospace; font-size: 12px">
          <div v-for="(line, idx) in liveMetrics.recentLogs || []" :key="idx">{{ line }}</div>
          <div v-if="!(liveMetrics.recentLogs || []).length" style="color: #64748b">等待实时消息流入...</div>
        </div>
      </div>
    </div>

    <!-- 模拟推流测试弹窗 -->
    <a-modal v-model:open="simModalOpen" title="模拟推送实时 JSON 消息" @ok="sendSimulate" :confirmLoading="simLoading" width="600px">
      <a-form layout="vertical">
        <a-form-item label="JSON 消息内容（支持动态新增字段测试动态表自动加列）">
          <a-textarea v-model:value="simJson" :rows="6" style="font-family: monospace" />
        </a-form-item>
        <a-form-item label="发送方式">
          <a-switch v-model:checked="simViaKafka" checked-children="推送至真实 Kafka Topic" un-checked-children="本地试跑管线" />
        </a-form-item>
      </a-form>
      <pre v-if="simResult" style="background: #f5f7fa; padding: 10px; border-radius: 6px; max-height: 180px; overflow: auto; font-size: 12px">{{ simResult }}</pre>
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
let pollTimer: number | null = null

const operatorGroups = ref<any[]>([])
const activeCats = ref(['RT_SOURCE', 'RT_PROCESS', 'RT_SINK'])
const datasources = ref<any[]>([])
const jobs = ref<any[]>([])
const currentJobId = ref<number | undefined>(undefined)
const jobName = ref('新建实时流作业')
const jobStatus = ref('STOPPED')
const liveMetrics = ref<any>({ inCount: 0, outCount: 0, errCount: 0, recentLogs: [] })
const saving = ref(false)

const nodeDataMap = reactive<Record<string, any>>({})
const selectedNodeId = ref<string | null>(null)

const simModalOpen = ref(false)
const simLoading = ref(false)
const simViaKafka = ref(true)
const simJson = ref(JSON.stringify({ device: 'sensor-01', status: 'OK', metrics: { temp: 26.5, humidity: 58 }, extra_tag: 'zone-A' }, null, 2))
const simResult = ref('')

const operatorIndex = computed(() => {
  const m: Record<string, any> = {}
  for (const g of operatorGroups.value) for (const op of g.operators) m[op.operatorKey] = op
  return m
})
const selectedNode = computed(() => (selectedNodeId.value ? nodeDataMap[selectedNodeId.value] : null))
const selectedOpDef = computed(() => (selectedNode.value ? operatorIndex.value[selectedNode.value.operatorKey] : null))

const initGraph = () => {
  if (!canvasRef.value) return
  graph = new Graph({
    container: canvasRef.value,
    autoResize: true,
    grid: { visible: true, type: 'dot', size: 16, args: { color: '#d9d9d9', thickness: 1 } },
    panning: true,
    connecting: {
      router: 'manhattan',
      connector: { name: 'rounded', args: { radius: 8 } },
      allowBlank: false,
      allowLoop: false,
      createEdge() {
        return graph!.createEdge({
          attrs: { line: { stroke: '#1677ff', strokeWidth: 1.6, targetMarker: { name: 'block', width: 10, height: 6 } } }
        })
      }
    }
  })
  graph.on('node:click', ({ node }) => { selectedNodeId.value = node.id })
  graph.on('blank:click', () => { selectedNodeId.value = null })
}

const createX6Node = (id: string, opKey: string, label: string, x: number, y: number, params: Record<string, any>) => {
  if (!graph) return
  const def = operatorIndex.value[opKey]
  const color = def?.category === 'RT_SOURCE' ? '#1677ff' : def?.category === 'RT_SINK' ? '#52c41a' : '#722ed1'
  const ports: any[] = []
  if (!def || def.inPorts > 0) ports.push({ id: 'in', group: 'in' })
  if (!def || def.outPorts > 0) ports.push({ id: 'out', group: 'out' })

  nodeDataMap[id] = { id, operatorKey: opKey, label, params: { ...params } }
  graph.addNode({
    id, x, y, width: 180, height: 52, shape: 'rect',
    attrs: {
      body: { fill: '#fff', stroke: color, strokeWidth: 1.5, rx: 8, ry: 8 },
      label: { text: label, fill: '#1f1f1f', fontSize: 12, fontWeight: 500 }
    },
    ports: {
      groups: {
        in: { position: 'left', attrs: { circle: { r: 5, magnet: true, stroke: color, fill: '#fff' } } },
        out: { position: 'right', attrs: { circle: { r: 5, magnet: true, stroke: color, fill: '#fff' } } }
      },
      items: ports
    }
  })
}

const addNode = (op: any) => {
  const id = `rt_${Date.now().toString(36)}`
  const defaults: Record<string, any> = {}
  for (const f of op.paramSchema || []) if (f.defaultValue !== null && f.defaultValue !== undefined) defaults[f.name] = f.defaultValue
  const count = graph ? graph.getNodes().length : 0
  createX6Node(id, op.operatorKey, op.name, 80 + count * 220, 140, defaults)
  selectedNodeId.value = id
}

const syncLabel = () => {
  if (graph && selectedNode.value) graph.getCellById(selectedNode.value.id)?.attr('label/text', selectedNode.value.label)
}

const deleteSelectedNode = () => {
  if (graph && selectedNodeId.value) {
    graph.removeNode(selectedNodeId.value)
    delete nodeDataMap[selectedNodeId.value]
    selectedNodeId.value = null
  }
}

const serializeDag = () => ({
  version: '1.0',
  nodes: (graph?.getNodes() || []).map((n) => ({
    id: n.id,
    operatorKey: nodeDataMap[n.id]?.operatorKey,
    label: nodeDataMap[n.id]?.label,
    position: n.position(),
    params: nodeDataMap[n.id]?.params || {}
  })),
  edges: (graph?.getEdges() || []).map((e) => ({
    id: e.id, source: e.getSourceCellId(), target: e.getTargetCellId(), sourcePort: 'out', targetPort: 'in'
  }))
})

const renderDag = (dag: any) => {
  graph?.clearCells()
  Object.keys(nodeDataMap).forEach((k) => delete nodeDataMap[k])
  selectedNodeId.value = null
  for (const n of dag?.nodes || []) createX6Node(n.id, n.operatorKey, n.label, n.position?.x ?? 80, n.position?.y ?? 140, n.params || {})
  for (const e of dag?.edges || []) {
    graph?.addEdge({
      id: e.id, source: { cell: e.source, port: 'out' }, target: { cell: e.target, port: 'in' },
      attrs: { line: { stroke: '#1677ff', strokeWidth: 1.6, targetMarker: { name: 'block', width: 10, height: 6 } } }
    })
  }
}

const loadJobs = async () => { jobs.value = (await http.get('/realtime/jobs')) as any }
const loadJob = async (id: number) => {
  const rec: any = await http.get(`/realtime/jobs/${id}`)
  jobName.value = rec.name
  jobStatus.value = rec.status
  liveMetrics.value = rec.liveMetrics || { inCount: 0, outCount: 0, errCount: 0, recentLogs: [] }
  renderDag(rec.dag)
}
const refreshMetrics = async () => {
  if (!currentJobId.value) return
  const rec: any = await http.get(`/realtime/jobs/${currentJobId.value}`)
  jobStatus.value = rec.status
  liveMetrics.value = rec.liveMetrics || liveMetrics.value
}
const newJob = () => {
  currentJobId.value = undefined
  jobName.value = '未命名实时流作业'
  jobStatus.value = 'STOPPED'
  renderDag({ version: '1.0', nodes: [], edges: [] })
}
const saveJob = async () => {
  saving.value = true
  try {
    const payload = { name: jobName.value, dag: serializeDag() }
    if (currentJobId.value) {
      await http.put(`/realtime/jobs/${currentJobId.value}`, payload)
    } else {
      const res: any = await http.post('/realtime/jobs', payload)
      currentJobId.value = res.id
    }
    message.success('实时流作业已保存')
    loadJobs()
  } finally {
    saving.value = false
  }
}
const startJob = async () => {
  if (!currentJobId.value) return
  await saveJob()
  await http.post(`/realtime/jobs/${currentJobId.value}/start`)
  message.success('实时流作业已启动')
  refreshMetrics()
  loadJobs()
}
const stopJob = async () => {
  if (!currentJobId.value) return
  await http.post(`/realtime/jobs/${currentJobId.value}/stop`)
  message.success('实时流作业已停止')
  refreshMetrics()
  loadJobs()
}
const sendSimulate = async () => {
  if (!currentJobId.value) return
  simLoading.value = true
  try {
    const res = await http.post(`/realtime/jobs/${currentJobId.value}/simulate`, {
      jsonMessage: simJson.value,
      sendViaKafka: simViaKafka.value
    })
    simResult.value = JSON.stringify(res, null, 2)
    message.success(simViaKafka.value ? '已推送至 Kafka Topic' : '试跑完成')
    setTimeout(refreshMetrics, 1000)
  } finally {
    simLoading.value = false
  }
}

onMounted(async () => {
  initGraph()
  const [ops, ds] = await Promise.all([http.get('/realtime/operators'), http.get('/datasources')])
  operatorGroups.value = ops as any
  datasources.value = ds as any
  await loadJobs()
  if (jobs.value.length > 0) {
    currentJobId.value = jobs.value[0].id
    await loadJob(jobs.value[0].id)
  }
  pollTimer = window.setInterval(refreshMetrics, 3000)
})

onUnmounted(() => {
  if (pollTimer) clearInterval(pollTimer)
  graph?.dispose()
})
</script>
