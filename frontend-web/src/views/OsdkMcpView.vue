<template>
  <div class="osdk-mcp-page">
    <div class="top-bar">
      <a-space>
        <a-select v-model:value="currentOntId" style="width: 240px" placeholder="选择业务本体" @change="onOntologyChange">
          <a-select-option v-for="o in ontologies" :key="o.id" :value="o.id">
            {{ o.name }} ({{ o.code }})
          </a-select-option>
        </a-select>
        <a-button type="primary" @click="downloadOsdkZip" :disabled="!currentOntId">下载标准 Python OSDK 包 (.zip)</a-button>
        <a-button @click="refreshMcpTools" :loading="refreshing">同步刷新 MCP 工具注册表</a-button>
      </a-space>
      <div class="endpoint-badges">
        <a-tag color="geekblue">MCP JSON-RPC: /mcp/rpc</a-tag>
        <a-tag color="cyan">MCP SSE: /mcp/sse</a-tag>
      </div>
    </div>

    <div class="main-card">
      <a-tabs v-model:activeKey="activeTab">
        <!-- Tab 1: 2.4 动态本体 OSDK 发布与在线演练 -->
        <a-tab-pane key="osdk" tab="OSDK 源码预览与在线运行">
          <a-row :gutter="16">
            <a-col :span="12">
              <div class="section-head">
                <span>自动生成的标准 Python 包结构 ({{ fileNames.length }} 个文件)</span>
                <a-select v-model:value="activeFile" style="width: 260px" size="small">
                  <a-select-option v-for="f in fileNames" :key="f" :value="f">{{ f }}</a-select-option>
                </a-select>
              </div>
              <pre class="code-preview">{{ osdkFiles[activeFile] || '加载中...' }}</pre>
            </a-col>
            <a-col :span="12">
              <div class="section-head">
                <span>内部环境 OSDK 无参初始化与链式查询演练台</span>
                <a-button type="primary" size="small" style="background:#0D9488;border-color:#0D9488" :loading="sandboxRunning" @click="runSandbox">
                  运行 OSDK 脚本
                </a-button>
              </div>
              <a-textarea v-model:value="sandboxCode" :rows="14" class="code-input" />
              <div class="sandbox-out" v-if="sandboxResult">
                <div class="out-header">
                  <a-tag :color="sandboxResult.success ? 'green' : 'red'">
                    {{ sandboxResult.success ? '执行成功' : '执行异常' }}
                  </a-tag>
                  <span class="muted">耗时 {{ sandboxResult.duration_ms }} ms</span>
                </div>
                <pre class="result-pre">{{ sandboxResult.stdout || sandboxResult.error || '(无输出)' }}</pre>
              </div>
            </a-col>
          </a-row>
        </a-tab-pane>

        <!-- Tab 2: 2.5 MCP 工具自动生成目录与模拟调用 -->
        <a-tab-pane key="mcp-tools" :tab="`MCP 工具目录 (${mcpTools.length})`">
          <div class="filter-bar">
            <a-radio-group v-model:value="toolKindFilter" size="small" button-style="solid">
              <a-radio-button value="ALL">全部</a-radio-button>
              <a-radio-button value="ONTOLOGY">本体对象</a-radio-button>
              <a-radio-button value="LINK">关系查询</a-radio-button>
              <a-radio-button value="ACTION">动作类型</a-radio-button>
              <a-radio-button value="FUNCTION">本体函数</a-radio-button>
            </a-radio-group>
            <a-input-search v-model:value="toolKeyword" placeholder="搜索工具名称或语义描述" style="width: 260px" size="small" />
          </div>

          <a-table :dataSource="filteredTools" :columns="toolCols" rowKey="name" size="small" :pagination="{ pageSize: 10 }">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'kind'">
                <a-tag :color="kindColor(record.toolKind)">{{ record.toolKind }}</a-tag>
              </template>
              <template v-if="column.key === 'schema'">
                <span class="mono-small">{{ Object.keys(record.inputSchema?.properties || {}).join(', ') || '无参' }}</span>
              </template>
              <template v-if="column.key === 'action'">
                <a-space>
                  <a-button type="link" size="small" @click="openSchemaModal(record)">Schema</a-button>
                  <a-button type="link" size="small" @click="openInvokeModal(record)">模拟调用</a-button>
                </a-space>
              </template>
            </template>
          </a-table>
        </a-tab-pane>

        <!-- Tab 3: 2.5 MCP 调用审计日志 -->
        <a-tab-pane key="mcp-logs" tab="MCP 调用审计日志">
          <div class="filter-bar">
            <a-select v-model:value="logFilter.toolKind" allow-clear placeholder="工具类型" style="width: 140px" size="small" @change="loadMcpLogs">
              <a-select-option value="ONTOLOGY">ONTOLOGY</a-select-option>
              <a-select-option value="LINK">LINK</a-select-option>
              <a-select-option value="ACTION">ACTION</a-select-option>
              <a-select-option value="FUNCTION">FUNCTION</a-select-option>
            </a-select>
            <a-select v-model:value="logFilter.status" allow-clear placeholder="执行状态" style="width: 120px" size="small" @change="loadMcpLogs">
              <a-select-option value="SUCCESS">SUCCESS</a-select-option>
              <a-select-option value="ERROR">ERROR</a-select-option>
            </a-select>
            <a-button size="small" @click="loadMcpLogs">刷新日志</a-button>
          </div>
          <a-table :dataSource="mcpLogs" :columns="logCols" rowKey="id" size="small" :pagination="{ pageSize: 12 }">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'status'">
                <a-tag :color="record.status === 'SUCCESS' ? 'green' : 'red'">{{ record.status }}</a-tag>
              </template>
              <template v-if="column.key === 'toolKind'">
                <a-tag :color="kindColor(record.tool_kind)">{{ record.tool_kind }}</a-tag>
              </template>
            </template>
          </a-table>
        </a-tab-pane>
      </a-tabs>
    </div>

    <!-- Schema 查看弹窗 -->
    <a-modal v-model:open="schemaVisible" :title="`MCP 工具规范描述: ${schemaTarget?.name || ''}`" width="640" :footer="null">
      <pre class="result-pre">{{ JSON.stringify(schemaTarget, null, 2) }}</pre>
    </a-modal>

    <!-- 模拟大模型调用 MCP 工具弹窗 -->
    <a-modal v-model:open="invokeVisible" :title="`模拟大模型调用 MCP 工具: ${invokeTarget?.name || ''}`" width="680" @ok="doInvokeTool" ok-text="发送 tools/call">
      <a-form layout="vertical">
        <a-form-item label="语义说明">
          <div style="color:#475569">{{ invokeTarget?.description }}</div>
        </a-form-item>
        <a-form-item label="调用参数 JSON (arguments)">
          <a-textarea v-model:value="invokeArgsJson" :rows="5" class="code-input" />
        </a-form-item>
        <a-form-item v-if="invokeOutput" label="MCP JSON-RPC 2.0 响应">
          <pre class="result-pre">{{ JSON.stringify(invokeOutput, null, 2) }}</pre>
        </a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { message } from 'ant-design-vue'
import http from '../api/http'

const ontologies = ref<any[]>([])
const currentOntId = ref<number>()
const currentOntCode = computed(() => ontologies.value.find(o => o.id === currentOntId.value)?.code || '')
const activeTab = ref('osdk')

const osdkFiles = ref<Record<string, string>>({})
const fileNames = computed(() => Object.keys(osdkFiles.value))
const activeFile = ref('')

const sandboxRunning = ref(false)
const sandboxResult = ref<any>(null)
const sandboxCode = ref(`# 1. 内部环境无参数初始化 OSDK 客户端
client = OntologyClient()
print("当前绑定本体:", client.ontology_code, client.ontology_name)

# 2. 流式链式查询 + 嵌套布尔过滤 (AND / OR) + 分页
orders = (
    client.objects.Order
    .where((Q("amount", "gte", 1000) & Q("status", "ne", "CANCELLED")) | Q("ship_region", "contains", "华"))
    .limit(5)
    .offset(0)
    .fetch()
)
print("链式查询命中订单数:", len(orders))
for o in orders[:3]:
    print(" ->", type(o).__name__, o.pk_value, "amount=", getattr(o, "amount", None), "status=", getattr(o, "status", None))

# 3. 实时数值聚合统计 (SUM / AVG / MIN / MAX)
agg = client.objects.Order.aggregate("amount")
print("订单金额实时聚合:", json.dumps(agg, ensure_ascii=False))

# 4. 声明式 UnitOfWork 本地批量变更容器（显式 commit 后统一提交）
OrderCls = client.types.Order
batch = client.batch()
batch.upsert(OrderCls(pk_value="ORD-OSDK-9001", title="OSDK测试订单", order_no="ORD-OSDK-9001", amount=8888, status="PENDING", tags=["OSDK"]))
print("提交前本地待提交条数:", batch.pending_count())
receipt = batch.commit()
print("UnitOfWork 批量提交回执:", json.dumps(receipt, ensure_ascii=False))

# 5. 动态切换本体示例
client.switch_ontology(client.ontology_code)
print("动态切换本体完成:", client.ontology_code)
`)

const refreshing = ref(false)
const mcpTools = ref<any[]>([])
const toolKindFilter = ref('ALL')
const toolKeyword = ref('')
const filteredTools = computed(() => mcpTools.value.filter(t => {
  if (toolKindFilter.value !== 'ALL' && t.toolKind !== toolKindFilter.value) return false
  if (toolKeyword.value) {
    const kw = toolKeyword.value.toLowerCase()
    return (t.name + ' ' + t.description).toLowerCase().includes(kw)
  }
  return true
}))

const schemaVisible = ref(false)
const schemaTarget = ref<any>(null)

const invokeVisible = ref(false)
const invokeTarget = ref<any>(null)
const invokeArgsJson = ref('{}')
const invokeOutput = ref<any>(null)

const mcpLogs = ref<any[]>([])
const logFilter = reactive({ toolKind: undefined as any, status: undefined as any })

const toolCols = [
  { title: '工具名称 (MCP Name)', dataIndex: 'name', width: 250 },
  { title: '类别', key: 'kind', width: 100 },
  { title: '所属本体', dataIndex: 'ontologyCode', width: 110 },
  { title: '功能语义描述', dataIndex: 'description' },
  { title: '输入参数', key: 'schema', width: 170 },
  { title: '操作', key: 'action', width: 130 }
]

const logCols = [
  { title: '调用时间', dataIndex: 'called_at', width: 170 },
  { title: '本体', dataIndex: 'ontology_code', width: 95 },
  { title: '工具名称', dataIndex: 'tool_name', width: 210 },
  { title: '类别', key: 'toolKind', width: 95 },
  { title: '入参摘要', dataIndex: 'args_summary', ellipsis: true },
  { title: '状态', key: 'status', width: 85 },
  { title: '耗时(ms)', dataIndex: 'latency_ms', width: 85 },
  { title: '返回摘要', dataIndex: 'result_summary', ellipsis: true }
]

const kindColor = (k: string) => ({
  ONTOLOGY: 'blue',
  LINK: 'purple',
  ACTION: 'orange',
  FUNCTION: 'cyan'
}[k] || 'default')

async function init() {
  const res = await http.get('/ontology/ontologies')
  ontologies.value = res || []
  if (ontologies.value.length > 0) {
    currentOntId.value = ontologies.value[0].id
    await onOntologyChange()
  }
}

async function onOntologyChange() {
  if (!currentOntId.value) return
  const [prevRes, toolsRes] = await Promise.all([
    http.get(`/osdk/${currentOntId.value}/preview`),
    http.get('/mcp/tools', { params: { ontologyCode: currentOntCode.value } })
  ])
  osdkFiles.value = prevRes || {}
  if (fileNames.value.length > 0) {
    activeFile.value = fileNames.value.find(f => f.endsWith('objects.py')) || fileNames.value[0]
  }
  mcpTools.value = toolsRes?.tools || []
  await loadMcpLogs()
}

async function downloadOsdkZip() {
  if (!currentOntId.value) return
  const res = await http.get(`/osdk/${currentOntId.value}/download`, { responseType: 'blob' })
  const url = window.URL.createObjectURL(new Blob([res as any]))
  const a = document.createElement('a')
  a.href = url
  a.download = `osdk_${currentOntCode.value || currentOntId.value}.zip`
  a.click()
  window.URL.revokeObjectURL(url)
  message.success('OSDK 标准 Python 包已开始下载')
}

async function runSandbox() {
  if (!currentOntId.value) return
  sandboxRunning.value = true
  try {
    const res = await http.post(`/osdk/${currentOntId.value}/sandbox-run`, { code: sandboxCode.value })
    sandboxResult.value = res
    if (sandboxResult.value.success) message.success('OSDK 脚本执行成功')
    else message.error('OSDK 脚本运行异常')
  } finally {
    sandboxRunning.value = false
  }
}

async function refreshMcpTools() {
  refreshing.value = true
  try {
    const res = await http.post('/mcp/refresh')
    message.success(`MCP 工具注册表已刷新，共注册 ${res?.toolCount || 0} 个工具`)
    await onOntologyChange()
  } finally {
    refreshing.value = false
  }
}

function openSchemaModal(tool: any) {
  schemaTarget.value = tool
  schemaVisible.value = true
}

function openInvokeModal(tool: any) {
  invokeTarget.value = tool
  const sample: Record<string, any> = {}
  const props = tool.inputSchema?.properties || {}
  for (const [k, v] of Object.entries<any>(props)) {
    if (v.default !== undefined) sample[k] = v.default
    else if (v.type === 'integer' || v.type === 'number') sample[k] = 1000
    else sample[k] = ''
  }
  invokeArgsJson.value = JSON.stringify(sample, null, 2)
  invokeOutput.value = null
  invokeVisible.value = true
}

async function doInvokeTool() {
  const args = JSON.parse(invokeArgsJson.value || '{}')
  const res = await http.post('/mcp/invoke', { name: invokeTarget.value.name, arguments: args })
  invokeOutput.value = res
  message.success('MCP tools/call 调用完成并已记录审计日志')
  await loadMcpLogs()
}

async function loadMcpLogs() {
  const res = await http.get('/mcp/logs', {
    params: { ontologyCode: currentOntCode.value, toolKind: logFilter.toolKind, status: logFilter.status }
  })
  mcpLogs.value = res || []
}

onMounted(init)
</script>

<style scoped>
.osdk-mcp-page { display: flex; flex-direction: column; gap: 12px; }
.top-bar { display: flex; justify-content: space-between; align-items: center; background: #fff; padding: 10px 16px; border: 1px solid #E2E8F0; border-radius: 8px; }
.endpoint-badges { display: flex; gap: 6px; }
.main-card { background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 8px 16px 16px; min-height: calc(100vh - 180px); }
.section-head { display: flex; justify-content: space-between; align-items: center; font-weight: 600; margin-bottom: 8px; color: #0F172A; }
.code-preview { background: #0F172A; color: #E2E8F0; padding: 12px; border-radius: 6px; font-size: 12px; height: 470px; overflow: auto; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.code-input { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; }
.sandbox-out { margin-top: 10px; }
.out-header { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.muted { color: #64748B; font-size: 12px; }
.result-pre { background: #0F172A; color: #E2E8F0; padding: 10px 12px; border-radius: 6px; font-size: 12px; max-height: 220px; overflow: auto; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.filter-bar { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; flex-wrap: wrap; }
.mono-small { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; color: #334155; }
</style>
