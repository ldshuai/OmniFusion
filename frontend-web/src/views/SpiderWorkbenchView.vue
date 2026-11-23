<template>
  <div style="display: flex; flex-direction: column; height: calc(100vh - 96px); background: #fff; border-radius: 8px; overflow: hidden; box-shadow: 0 1px 3px rgba(0,0,0,0.06)">
    <!-- 顶部工具栏 -->
    <div style="padding: 10px 16px; border-bottom: 1px solid #f0f0f0; display: flex; justify-content: space-between; align-items: center; gap: 10px; flex-wrap: wrap">
      <a-space>
        <a-select v-model:value="currentFlowId" style="width: 260px" placeholder="选择爬虫流程" @change="loadFlow">
          <a-select-option v-for="f in flows" :key="f.id" :value="f.id">{{ f.name }}</a-select-option>
        </a-select>
        <a-button @click="newFlow">新建</a-button>
        <a-input v-model:value="flowName" placeholder="爬虫流程名称" style="width: 220px" />
      </a-space>
      <a-space>
        <a-button type="primary" ghost @click="debugFlow" :loading="running">调试运行</a-button>
        <a-button type="primary" @click="runFlow" :loading="running" :disabled="!currentFlowId">正式运行</a-button>
        <a-button @click="saveFlow" :loading="saving">保存流程</a-button>
      </a-space>
    </div>

    <!-- 主工作区 -->
    <div style="flex: 1; display: flex; min-height: 0">
      <!-- 左侧 9 种爬虫节点库 -->
      <div style="width: 200px; border-right: 1px solid #f0f0f0; padding: 12px 10px; overflow-y: auto; background: #fafafa">
        <div style="font-weight: 600; font-size: 13px; margin-bottom: 10px">流程节点</div>
        <div style="display: flex; flex-direction: column; gap: 8px">
          <div
            v-for="nt in nodeTypes"
            :key="nt.type"
            @click="addNode(nt)"
            style="padding: 8px 10px; background: #fff; border: 1px solid #e8e8e8; border-left: 3px solid; border-radius: 6px; cursor: pointer; font-size: 12px; display: flex; justify-content: space-between"
            :style="{ borderLeftColor: nt.color }"
          >
            <span>{{ nt.label }}</span>
            <span style="color: #8c8c8c">+</span>
          </div>
        </div>
      </div>

      <!-- 中间 X6 画布 -->
      <div style="flex: 1; position: relative; background: #f8fafc">
        <div ref="canvasRef" style="width: 100%; height: 100%" />
        <div style="position: absolute; left: 12px; top: 10px; background: rgba(255,255,255,0.92); padding: 4px 10px; border-radius: 4px; font-size: 12px; color: #595959; border: 1px solid #f0f0f0">
          点击节点配置爬取/提取/SQL参数，点击连线可配置条件流转与循环分支 (BODY / DONE)
        </div>
      </div>

      <!-- 右侧配置面板 -->
      <div style="width: 340px; border-left: 1px solid #f0f0f0; padding: 14px; overflow-y: auto">
        <template v-if="selectedNode">
          <div style="display: flex; justify-content: space-between; margin-bottom: 8px">
            <span style="font-weight: 600">节点配置 ({{ selectedNode.type }})</span>
            <a-button size="small" danger @click="deleteSelectedNode">删除</a-button>
          </div>
          <a-form layout="vertical" size="small">
            <a-form-item label="节点名称">
              <a-input v-model:value="selectedNode.label" @change="syncNodeLabel" />
            </a-form-item>

            <!-- CRAWL 三标签配置 -->
            <a-tabs v-if="selectedNode.type === 'CRAWL'" size="small">
              <a-tab-pane key="req" tab="请求配置">
                <a-form-item label="请求方式">
                  <a-select v-model:value="selectedNode.params.method">
                    <a-select-option value="GET">GET</a-select-option>
                    <a-select-option value="POST">POST</a-select-option>
                    <a-select-option value="PUT">PUT</a-select-option>
                    <a-select-option value="DELETE">DELETE</a-select-option>
                  </a-select>
                </a-form-item>
                <a-form-item label="目标 URL（支持 {{变量}}）">
                  <a-input v-model:value="selectedNode.params.url" placeholder="http://localhost:8000/demo-site/news?p={{page}}" />
                </a-form-item>
                <a-form-item label="请求体类型">
                  <a-select v-model:value="selectedNode.params.bodyType">
                    <a-select-option value="NONE">无</a-select-option>
                    <a-select-option value="RAW">raw (JSON/Text)</a-select-option>
                    <a-select-option value="FORM_DATA">form-data (JSON键值)</a-select-option>
                  </a-select>
                </a-form-item>
                <a-form-item v-if="selectedNode.params.bodyType !== 'NONE'" label="请求体">
                  <a-textarea v-model:value="selectedNode.params.body" :rows="3" style="font-family: monospace" />
                </a-form-item>
              </a-tab-pane>
              <a-tab-pane key="ext" tab="数据提取">
                <div v-for="(ext, idx) in selectedNode.params.extractors || []" :key="idx" style="padding: 8px; border: 1px solid #f0f0f0; border-radius: 6px; margin-bottom: 8px">
                  <a-space style="width: 100%; justify-content: space-between; margin-bottom: 6px">
                    <a-input v-model:value="ext.name" placeholder="变量名" style="width: 110px" size="small" />
                    <a-select v-model:value="ext.mode" style="width: 100px" size="small">
                      <a-select-option value="CSS">CSS</a-select-option>
                      <a-select-option value="XPATH">XPath</a-select-option>
                      <a-select-option value="JSONPATH">JsonPath</a-select-option>
                      <a-select-option value="REGEX">正则</a-select-option>
                    </a-select>
                    <a-button size="small" danger @click="selectedNode.params.extractors.splice(idx, 1)">删</a-button>
                  </a-space>
                  <a-input v-model:value="ext.expr" placeholder="选择器/表达式，如 .news-title::text" size="small" style="margin-bottom: 4px" />
                  <a-checkbox v-model:checked="ext.multiple">批量提取 (列表)</a-checkbox>
                </div>
                <a-button size="small" block @click="addExtractor">+ 添加提取规则</a-button>
              </a-tab-pane>
              <a-tab-pane key="opt" tab="网络优化">
                <a-form-item label="代理地址 (可选)">
                  <a-input v-model:value="selectedNode.params.proxy" placeholder="http://127.0.0.1:7890" />
                </a-form-item>
                <a-row :gutter="8">
                  <a-col :span="12"><a-form-item label="请求延迟(ms)"><a-input-number v-model:value="selectedNode.params.delayMs" style="width:100%" /></a-form-item></a-col>
                  <a-col :span="12"><a-form-item label="超时(秒)"><a-input-number v-model:value="selectedNode.params.timeoutSec" style="width:100%" /></a-form-item></a-col>
                </a-row>
                <a-form-item label="自动重试次数"><a-input-number v-model:value="selectedNode.params.retries" style="width:100%" /></a-form-item>
                <a-space direction="vertical">
                  <a-checkbox v-model:checked="selectedNode.params.dedupUrl">URL 自动去重</a-checkbox>
                  <a-checkbox v-model:checked="selectedNode.params.verifyTls">TLS 证书验证</a-checkbox>
                </a-space>
              </a-tab-pane>
            </a-tabs>

            <!-- LOOP 配置 -->
            <template v-else-if="selectedNode.type === 'LOOP'">
              <a-form-item label="循环模式">
                <a-select v-model:value="selectedNode.params.mode">
                  <a-select-option value="RANGE">数字区间 (RANGE)</a-select-option>
                  <a-select-option value="LIST">列表遍历 (LIST)</a-select-option>
                </a-select>
              </a-form-item>
              <a-form-item label="迭代变量名"><a-input v-model:value="selectedNode.params.varName" /></a-form-item>
              <template v-if="selectedNode.params.mode !== 'LIST'">
                <a-row :gutter="8">
                  <a-col :span="12"><a-form-item label="起始"><a-input-number v-model:value="selectedNode.params.start" style="width:100%" /></a-form-item></a-col>
                  <a-col :span="12"><a-form-item label="结束"><a-input-number v-model:value="selectedNode.params.end" style="width:100%" /></a-form-item></a-col>
                </a-row>
              </template>
              <a-form-item v-else label="待遍历列表变量"><a-input v-model:value="selectedNode.params.listVar" /></a-form-item>
            </template>

            <!-- SQL 配置 -->
            <template v-else-if="selectedNode.type === 'SQL'">
              <a-form-item label="目标数据源">
                <a-select v-model:value="selectedNode.params.datasourceId">
                  <a-select-option v-for="ds in datasources" :key="ds.id" :value="ds.id">{{ ds.name }}</a-select-option>
                </a-select>
              </a-form-item>
              <a-form-item label="批量遍历变量(可选)"><a-input v-model:value="selectedNode.params.iterateVar" placeholder="如 titles，SQL 中可用 {{item}}" /></a-form-item>
              <a-form-item label="SQL 语句"><a-textarea v-model:value="selectedNode.params.sql" :rows="4" style="font-family: monospace" /></a-form-item>
            </template>

            <!-- OSS 配置 -->
            <template v-else-if="selectedNode.type === 'OSS_OUTPUT'">
              <a-form-item label="操作类型">
                <a-select v-model:value="selectedNode.params.action">
                  <a-select-option value="UPLOAD">上传文件</a-select-option>
                  <a-select-option value="DELETE">删除文件</a-select-option>
                </a-select>
              </a-form-item>
              <a-form-item label="对象路径 (Object Key)"><a-input v-model:value="selectedNode.params.objectKey" placeholder="spider/page_{{page}}.html" /></a-form-item>
              <a-form-item label="内容模板"><a-textarea v-model:value="selectedNode.params.content" :rows="3" /></a-form-item>
            </template>

            <!-- SUB_FLOW 配置 -->
            <template v-else-if="selectedNode.type === 'SUB_FLOW'">
              <a-form-item label="引用子流程">
                <a-select v-model:value="selectedNode.params.subFlowId">
                  <a-select-option v-for="f in flows" :key="f.id" :value="f.id">{{ f.name }}</a-select-option>
                </a-select>
              </a-form-item>
            </template>

            <!-- VARIABLE 配置 -->
            <template v-else-if="selectedNode.type === 'VARIABLE'">
              <a-form-item label="变量 JSON 定义">
                <a-textarea v-model:value="varJsonStr" :rows="4" style="font-family: monospace" @blur="applyVarJson" />
              </a-form-item>
            </template>
          </a-form>
        </template>

        <!-- 连线条件流转配置 -->
        <template v-else-if="selectedEdge">
          <div style="font-weight: 600; margin-bottom: 10px">连线条件与分支配置</div>
          <a-form layout="vertical" size="small">
            <a-form-item label="循环分支标识 (仅循环节点出边)">
              <a-select v-model:value="selectedEdge.branch" allowClear @change="syncEdgeLabel">
                <a-select-option value="BODY">BODY (循环体)</a-select-option>
                <a-select-option value="DONE">DONE (循环结束)</a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item label="条件流转表达式 (可选)">
              <a-input v-model:value="selectedEdge.condition" placeholder="{{len(titles) > 0}}" @change="syncEdgeLabel" />
            </a-form-item>
            <a-button danger size="small" @click="deleteSelectedEdge">删除连线</a-button>
          </a-form>
        </template>

        <a-empty v-else description="点击画布节点或连线进行配置" style="margin-top: 80px" />
      </div>
    </div>

    <!-- 底部双栏：执行日志 + 提取结果 JSON 预览 -->
    <div style="height: 210px; border-top: 1px solid #f0f0f0; display: flex; background: #fff">
      <div style="flex: 1; border-right: 1px solid #f0f0f0; padding: 10px 14px; display: flex; flex-direction: column; min-width: 0">
        <div style="font-weight: 600; font-size: 13px; margin-bottom: 6px">节点执行日志 ({{ runLogs.length }})</div>
        <div style="flex: 1; overflow-y: auto; background: #0f172a; color: #e2e8f0; border-radius: 6px; padding: 8px 10px; font-family: monospace; font-size: 12px">
          <div v-for="(lg, idx) in runLogs" :key="idx" :style="{ color: lg.status === 'FAILED' ? '#f87171' : '#86efac' }">
            [{{ lg.operatorKey }}] {{ lg.nodeName }} -> {{ lg.log }} ({{ lg.durationMs }}ms)
          </div>
          <div v-if="!runLogs.length" style="color: #64748b">点击「调试运行」或「正式运行」查看抓取日志...</div>
        </div>
      </div>
      <div style="flex: 1; padding: 10px 14px; display: flex; flex-direction: column; min-width: 0">
        <div style="font-weight: 600; font-size: 13px; margin-bottom: 6px">提取结果 JSON 预览 ({{ runOutputs.length }} 条)</div>
        <pre style="flex: 1; overflow: auto; background: #f8fafc; border: 1px solid #f0f0f0; border-radius: 6px; padding: 8px; margin: 0; font-size: 12px">{{ JSON.stringify(runOutputs, null, 2) }}</pre>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onUnmounted } from 'vue'
import { Graph } from '@antv/x6'
import { message } from 'ant-design-vue'
import http from '../api/http'

const canvasRef = ref<HTMLElement>()
let graph: Graph | null = null

const nodeTypes = [
  { type: 'START', label: '开始节点', color: '#52c41a' },
  { type: 'VARIABLE', label: '变量定义', color: '#722ed1' },
  { type: 'CRAWL', label: 'HTTP 爬取', color: '#1677ff' },
  { type: 'LOOP', label: '循环节点', color: '#fa8c16' },
  { type: 'SUB_FLOW', label: '子流程嵌套', color: '#13c2c2' },
  { type: 'SQL', label: '执行 SQL', color: '#2f54eb' },
  { type: 'OSS_OUTPUT', label: 'OSS 对象存储', color: '#eb2f96' },
  { type: 'OUTPUT', label: '结果输出', color: '#52c41a' },
  { type: 'END', label: '等待结束', color: '#8c8c8c' }
]

const datasources = ref<any[]>([])
const flows = ref<any[]>([])
const currentFlowId = ref<number | undefined>(undefined)
const flowName = ref('新建爬虫流程')
const saving = ref(false)
const running = ref(false)
const runLogs = ref<any[]>([])
const runOutputs = ref<any[]>([])

const nodeMap = reactive<Record<string, any>>({})
const edgeMap = reactive<Record<string, any>>({})
const selectedNodeId = ref<string | null>(null)
const selectedEdgeId = ref<string | null>(null)
const varJsonStr = ref('{}')

const selectedNode = computed(() => (selectedNodeId.value ? nodeMap[selectedNodeId.value] : null))
const selectedEdge = computed(() => (selectedEdgeId.value ? edgeMap[selectedEdgeId.value] : null))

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
          attrs: { line: { stroke: '#8c8c8c', strokeWidth: 1.5, targetMarker: { name: 'block', width: 10, height: 6 } } }
        })
      }
    }
  })

  graph.on('node:click', ({ node }) => {
    selectedEdgeId.value = null
    selectedNodeId.value = node.id
    if (nodeMap[node.id]?.type === 'VARIABLE') {
      varJsonStr.value = JSON.stringify(nodeMap[node.id].params?.vars || {}, null, 2)
    }
  })
  graph.on('edge:click', ({ edge }) => {
    selectedNodeId.value = null
    if (!edgeMap[edge.id]) edgeMap[edge.id] = { id: edge.id, branch: '', condition: '' }
    selectedEdgeId.value = edge.id
  })
  graph.on('blank:click', () => {
    selectedNodeId.value = null
    selectedEdgeId.value = null
  })
}

const createX6Node = (id: string, type: string, label: string, x: number, y: number, params: Record<string, any>) => {
  if (!graph) return
  const meta = nodeTypes.find((t) => t.type === type)
  const color = meta?.color || '#1677ff'
  nodeMap[id] = { id, type, label, params: { ...params } }
  graph.addNode({
    id, x, y, width: 175, height: 50, shape: 'rect',
    attrs: {
      body: { fill: '#fff', stroke: color, strokeWidth: 1.6, rx: 8, ry: 8 },
      label: { text: label, fill: '#1f1f1f', fontSize: 12, fontWeight: 500 }
    },
    ports: {
      groups: {
        in: { position: 'left', attrs: { circle: { r: 5, magnet: true, stroke: color, fill: '#fff' } } },
        out: { position: 'right', attrs: { circle: { r: 5, magnet: true, stroke: color, fill: '#fff' } } }
      },
      items: [{ id: 'in', group: 'in' }, { id: 'out', group: 'out' }]
    }
  })
}

const addNode = (nt: any) => {
  const id = `sp_${Date.now().toString(36)}`
  const defaults: Record<string, any> =
    nt.type === 'CRAWL'
      ? { method: 'GET', url: '', bodyType: 'NONE', delayMs: 100, timeoutSec: 15, retries: 1, dedupUrl: true, verifyTls: true, extractors: [] }
      : nt.type === 'LOOP'
      ? { mode: 'RANGE', varName: 'page', start: 1, end: 3 }
      : nt.type === 'OSS_OUTPUT'
      ? { action: 'UPLOAD', bucket: 'datacollect-files', objectKey: 'spider/out.html', content: '{{last_response}}' }
      : {}
  const cnt = graph ? graph.getNodes().length : 0
  createX6Node(id, nt.type, nt.label, 60 + (cnt % 4) * 210, 80 + Math.floor(cnt / 4) * 100, defaults)
  selectedNodeId.value = id
}

const addExtractor = () => {
  if (!selectedNode.value) return
  if (!Array.isArray(selectedNode.value.params.extractors)) selectedNode.value.params.extractors = []
  selectedNode.value.params.extractors.push({ name: 'items', mode: 'CSS', expr: '', multiple: true })
}

const applyVarJson = () => {
  try {
    if (selectedNode.value) selectedNode.value.params.vars = JSON.parse(varJsonStr.value || '{}')
  } catch {
    message.error('变量 JSON 格式有误')
  }
}

const syncNodeLabel = () => {
  if (graph && selectedNode.value) graph.getCellById(selectedNode.value.id)?.attr('label/text', selectedNode.value.label)
}

const syncEdgeLabel = () => {
  if (!graph || !selectedEdge.value) return
  const edge = graph.getCellById(selectedEdge.value.id) as any
  const text = [selectedEdge.value.branch, selectedEdge.value.condition].filter(Boolean).join(' ')
  edge?.setLabels(text ? [text] : [])
}

const deleteSelectedNode = () => {
  if (graph && selectedNodeId.value) {
    graph.removeNode(selectedNodeId.value)
    delete nodeMap[selectedNodeId.value]
    selectedNodeId.value = null
  }
}

const deleteSelectedEdge = () => {
  if (graph && selectedEdgeId.value) {
    graph.removeEdge(selectedEdgeId.value)
    delete edgeMap[selectedEdgeId.value]
    selectedEdgeId.value = null
  }
}

const serializeFlow = () => ({
  version: '1.0',
  nodes: (graph?.getNodes() || []).map((n) => ({
    id: n.id,
    type: nodeMap[n.id]?.type,
    label: nodeMap[n.id]?.label,
    position: n.position(),
    params: nodeMap[n.id]?.params || {}
  })),
  edges: (graph?.getEdges() || []).map((e) => ({
    id: e.id,
    source: e.getSourceCellId(),
    target: e.getTargetCellId(),
    branch: edgeMap[e.id]?.branch || '',
    condition: edgeMap[e.id]?.condition || ''
  }))
})

const renderFlow = (flow: any) => {
  graph?.clearCells()
  Object.keys(nodeMap).forEach((k) => delete nodeMap[k])
  Object.keys(edgeMap).forEach((k) => delete edgeMap[k])
  selectedNodeId.value = null
  selectedEdgeId.value = null

  for (const n of flow?.nodes || []) createX6Node(n.id, n.type, n.label, n.position?.x ?? 80, n.position?.y ?? 120, n.params || {})
  for (const e of flow?.edges || []) {
    edgeMap[e.id] = { id: e.id, branch: e.branch || '', condition: e.condition || '' }
    const lbl = [e.branch, e.condition].filter(Boolean).join(' ')
    graph?.addEdge({
      id: e.id,
      source: { cell: e.source, port: 'out' },
      target: { cell: e.target, port: 'in' },
      labels: lbl ? [lbl] : [],
      attrs: { line: { stroke: '#8c8c8c', strokeWidth: 1.5, targetMarker: { name: 'block', width: 10, height: 6 } } }
    })
  }
}

const loadFlows = async () => { flows.value = (await http.get('/spider/flows')) as any }
const loadFlow = async (id: number) => {
  const rec: any = await http.get(`/spider/flows/${id}`)
  flowName.value = rec.name
  renderFlow(rec.flow)
}
const newFlow = () => {
  currentFlowId.value = undefined
  flowName.value = '未命名爬虫流程'
  renderFlow({ version: '1.0', nodes: [], edges: [] })
}
const saveFlow = async () => {
  saving.value = true
  try {
    const payload = { name: flowName.value, description: '', flow: serializeFlow() }
    if (currentFlowId.value) await http.put(`/spider/flows/${currentFlowId.value}`, payload)
    else {
      const res: any = await http.post('/spider/flows', payload)
      currentFlowId.value = res.id
    }
    message.success('爬虫流程已保存')
    loadFlows()
  } finally {
    saving.value = false
  }
}
const debugFlow = async () => {
  running.value = true
  try {
    const res: any = await http.post('/spider/debug', serializeFlow())
    runLogs.value = res.logs || []
    runOutputs.value = res.outputs || []
    if (res.success) message.success(`调试成功，提取 ${runOutputs.value.length} 条记录`)
    else message.error(res.error || '调试失败')
  } finally {
    running.value = false
  }
}
const runFlow = async () => {
  if (!currentFlowId.value) return
  running.value = true
  try {
    await saveFlow()
    const res: any = await http.post(`/spider/flows/${currentFlowId.value}/run`)
    runLogs.value = res.logs || []
    runOutputs.value = res.outputs || []
    if (res.success) message.success(`运行完成（实例 #${res.instanceId}），提取 ${runOutputs.value.length} 条`)
    else message.error(res.error || '运行失败')
  } finally {
    running.value = false
  }
}

onMounted(async () => {
  initGraph()
  datasources.value = (await http.get('/datasources')) as any
  await loadFlows()
  if (flows.value.length > 0) {
    currentFlowId.value = flows.value[0].id
    await loadFlow(flows.value[0].id)
  }
})

onUnmounted(() => { graph?.dispose() })
</script>
