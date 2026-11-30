<template>
  <div class="mapping-page">
    <!-- 顶部工具条 -->
    <div class="toolbar">
      <div class="toolbar-left">
        <a-select v-model:value="currentOntId" style="width: 220px" placeholder="选择本体空间" @change="onOntologyChange">
          <a-select-option v-for="o in ontologies" :key="o.id" :value="o.id">
            {{ o.name }} ({{ o.code }})
          </a-select-option>
        </a-select>
        <a-button type="primary" @click="openNewTask">新建映射任务</a-button>
        <a-button v-if="activeTask" @click="autoLayoutCanvas">一键自动布局</a-button>
      </div>
      <div class="toolbar-right" v-if="activeTask">
        <a-button @click="openScheduleModal">调度策略 ({{ activeTask.schedule_type || 'MANUAL' }})</a-button>
        <a-button @click="openLogsDrawer">导入更新日志</a-button>
        <a-button @click="saveActiveTask" :loading="saving">保存配置</a-button>
        <a-button type="primary" style="background:#0D9488;border-color:#0D9488" @click="runActiveTask" :loading="running">
          立即融合导入
        </a-button>
      </div>
    </div>

    <div class="workspace">
      <!-- 左侧任务列表 -->
      <div class="left-panel">
        <div class="panel-header">映射任务列表 ({{ tasks.length }})</div>
        <div class="task-list">
          <div
            v-for="t in tasks"
            :key="t.id"
            class="task-card"
            :class="{ active: activeTask && activeTask.id === t.id }"
            @click="selectTask(t)"
          >
            <div class="task-title">
              <span>{{ t.name }}</span>
              <a-popconfirm title="确认删除此映射任务？" @confirm="deleteTask(t.id)">
                <a-button type="link" danger size="small" @click.stop>删除</a-button>
              </a-popconfirm>
            </div>
            <div class="task-meta">
              <a-tag color="blue">{{ t.datasource_name || ('DS#' + t.datasource_id) }}</a-tag>
              <span class="mono">{{ t.source_table }}</span>
            </div>
            <div class="task-sub">
              <span>策略: {{ policyLabel(t.import_policy) }}</span>
              <a-tag :color="t.enabled ? 'green' : 'default'" size="small">
                {{ t.enabled ? t.schedule_type : '手动' }}
              </a-tag>
            </div>
          </div>
          <a-empty v-if="tasks.length === 0" description="暂无映射任务" />
        </div>
      </div>

      <!-- 中间可视化拖拽映射画布 + 目标映射编辑器 -->
      <div class="center-panel">
        <template v-if="activeTask">
          <div class="config-bar">
            <a-form layout="inline" :model="form">
              <a-form-item label="任务名称">
                <a-input v-model:value="form.name" style="width:180px" />
              </a-form-item>
              <a-form-item label="数据源">
                <a-select v-model:value="form.datasourceId" style="width:170px" @change="onDatasourceChange">
                  <a-select-option v-for="d in datasources" :key="d.id" :value="d.id">
                    {{ d.name }} ({{ d.ds_type }})
                  </a-select-option>
                </a-select>
              </a-form-item>
              <a-form-item label="源表">
                <a-select v-model:value="form.sourceTable" style="width:160px" show-search @change="onTableChange">
                  <a-select-option v-for="tb in sourceTables" :key="tb" :value="tb">{{ tb }}</a-select-option>
                </a-select>
              </a-form-item>
              <a-form-item label="融合策略">
                <a-select v-model:value="form.importPolicy" style="width:150px">
                  <a-select-option value="MERGE_NON_NULL">非空合并融合</a-select-option>
                  <a-select-option value="OVERWRITE">全量覆盖更新</a-select-option>
                  <a-select-option value="SKIP_EXISTING">仅新增跳过已有</a-select-option>
                </a-select>
              </a-form-item>
            </a-form>
          </div>

          <!-- X6 可视化连线画布 -->
          <div class="canvas-wrapper">
            <div class="canvas-header">
              <span>可视化拖拽映射画布（可拖拽节点、连线建立源字段 → 本体属性映射）</span>
              <a-space>
                <a-button size="small" @click="addTarget('OBJECT')">+ 添加目标对象</a-button>
                <a-button size="small" @click="addTarget('LINK')">+ 添加目标关系</a-button>
              </a-space>
            </div>
            <div ref="x6Container" class="x6-canvas"></div>
          </div>

          <!-- 下方：字段映射、过滤与打标配置 -->
          <div class="bottom-tabs">
            <a-tabs v-model:activeKey="bottomTab" size="small">
              <a-tab-pane key="targets" tab="目标对象/关系字段映射">
                <div v-for="(tgt, idx) in form.targets" :key="idx" class="target-card">
                  <div class="target-header">
                    <a-space>
                      <a-tag :color="tgt.kind === 'OBJECT' ? '#0F4C81' : '#7C3AED'">
                        {{ tgt.kind === 'OBJECT' ? '对象类型' : '关系类型' }}
                      </a-tag>
                      <a-select
                        v-if="tgt.kind === 'OBJECT'"
                        v-model:value="tgt.targetId"
                        style="width:200px"
                        placeholder="选择目标对象类型"
                        @change="renderX6Canvas"
                      >
                        <a-select-option v-for="ot in objectTypes" :key="ot.id" :value="ot.id">
                          {{ ot.display_name }} ({{ ot.api_name }})
                        </a-select-option>
                      </a-select>
                      <a-select
                        v-else
                        v-model:value="tgt.targetId"
                        style="width:200px"
                        placeholder="选择目标关系类型"
                        @change="renderX6Canvas"
                      >
                        <a-select-option v-for="lt in linkTypes" :key="lt.id" :value="lt.id">
                          {{ lt.display_name }} ({{ lt.api_name }})
                        </a-select-option>
                      </a-select>

                      <template v-if="tgt.kind === 'OBJECT'">
                        <span>主键源字段:</span>
                        <a-select v-model:value="tgt.pkSourceField" style="width:130px" allow-clear>
                          <a-select-option v-for="c in sourceColumns" :key="c" :value="c">{{ c }}</a-select-option>
                        </a-select>
                        <span>标题源字段:</span>
                        <a-select v-model:value="tgt.titleSourceField" style="width:130px" allow-clear>
                          <a-select-option v-for="c in sourceColumns" :key="c" :value="c">{{ c }}</a-select-option>
                        </a-select>
                        <span>时间字段:</span>
                        <a-select v-model:value="tgt.timeSourceField" style="width:130px" allow-clear>
                          <a-select-option v-for="c in sourceColumns" :key="c" :value="c">{{ c }}</a-select-option>
                        </a-select>
                      </template>
                      <template v-else>
                        <span>源对象PK字段:</span>
                        <a-select v-model:value="tgt.sourcePkField" style="width:130px">
                          <a-select-option v-for="c in sourceColumns" :key="c" :value="c">{{ c }}</a-select-option>
                        </a-select>
                        <span>目标对象PK字段:</span>
                        <a-select v-model:value="tgt.targetPkField" style="width:130px">
                          <a-select-option v-for="c in sourceColumns" :key="c" :value="c">{{ c }}</a-select-option>
                        </a-select>
                      </template>
                    </a-space>
                    <a-space>
                      <a-button size="small" @click="autoMatchFields(tgt)">同名自动映射</a-button>
                      <a-button size="small" @click="tgt.fieldMappings.push({ sourceField: '', targetProp: '' })">+ 字段</a-button>
                      <a-button size="small" danger @click="removeTarget(idx)">移除</a-button>
                    </a-space>
                  </div>

                  <div class="field-rows">
                    <div v-for="(fm, fIdx) in tgt.fieldMappings" :key="fIdx" class="field-row">
                      <a-select v-model:value="fm.sourceField" style="width:180px" placeholder="源表字段" @change="renderX6Canvas">
                        <a-select-option v-for="c in sourceColumns" :key="c" :value="c">{{ c }}</a-select-option>
                      </a-select>
                      <span class="arrow">→</span>
                      <a-select v-model:value="fm.targetProp" style="width:200px" placeholder="本体属性" @change="renderX6Canvas">
                        <a-select-option v-for="p in getTargetProps(tgt)" :key="p.apiName" :value="p.apiName">
                          {{ p.displayName }} ({{ p.apiName }})
                        </a-select-option>
                      </a-select>
                      <a-button type="link" danger size="small" @click="tgt.fieldMappings.splice(fIdx, 1); renderX6Canvas()">删除</a-button>
                    </div>
                  </div>
                </div>
              </a-tab-pane>

              <a-tab-pane key="filter" tab="数据过滤与自动打标">
                <a-row :gutter="16">
                  <a-col :span="10">
                    <div class="sub-label">DuckDB SQL 过滤条件（WHERE 子句，留空表示全量导入）</div>
                    <a-textarea v-model:value="form.filterExpr" :rows="4" placeholder="例如：amount > 100 AND status != 'CANCELLED'" />
                  </a-col>
                  <a-col :span="14">
                    <div class="sub-label">
                      <span>数据自动打标规则</span>
                      <a-button size="small" @click="form.tagRules.push({ field: '', op: '>=', value: '', tag: '' })">+ 添加规则</a-button>
                    </div>
                    <div v-for="(r, idx) in form.tagRules" :key="idx" class="tag-rule-row">
                      <a-select v-model:value="r.field" style="width:130px" placeholder="源字段">
                        <a-select-option v-for="c in sourceColumns" :key="c" :value="c">{{ c }}</a-select-option>
                      </a-select>
                      <a-select v-model:value="r.op" style="width:90px">
                        <a-select-option value="==">==</a-select-option>
                        <a-select-option value="!=">!=</a-select-option>
                        <a-select-option value=">=">&gt;=</a-select-option>
                        <a-select-option value="<=">&lt;=</a-select-option>
                        <a-select-option value="contains">包含</a-select-option>
                      </a-select>
                      <a-input v-model:value="r.value" style="width:120px" placeholder="阈值/值" />
                      <a-input v-model:value="r.tag" style="width:120px" placeholder="标签名" />
                      <a-button type="link" danger size="small" @click="form.tagRules.splice(idx, 1)">删</a-button>
                    </div>
                  </a-col>
                </a-row>
              </a-tab-pane>
            </a-tabs>
          </div>
        </template>
        <div v-else class="empty-center">
          <a-empty description="请从左侧选择一个映射任务，或点击「新建映射任务」开始拖拽构建" />
        </div>
      </div>
    </div>

    <!-- 调度策略弹窗 -->
    <a-modal v-model:open="scheduleVisible" title="本体映射任务调度策略 (Quartz)" @ok="saveSchedule">
      <a-form layout="vertical">
        <a-form-item label="调度模式">
          <a-radio-group v-model:value="scheduleForm.scheduleType">
            <a-radio value="MANUAL">手动执行</a-radio>
            <a-radio value="INTERVAL">周期执行 (秒)</a-radio>
            <a-radio value="CRON">定时 Cron 表达式</a-radio>
            <a-radio value="ONCE">单次定时 (ISO 时间)</a-radio>
          </a-radio-group>
        </a-form-item>
        <a-form-item v-if="scheduleForm.scheduleType !== 'MANUAL'" label="调度表达式">
          <a-input
            v-model:value="scheduleForm.scheduleExpr"
            :placeholder="scheduleForm.scheduleType === 'INTERVAL' ? '如 60 (每60秒)' : scheduleForm.scheduleType === 'CRON' ? '如 0 0/5 * * * ?' : '如 2026-12-01T00:00:00Z'"
          />
        </a-form-item>
        <a-form-item label="启用状态">
          <a-switch v-model:checked="scheduleForm.enabled" />
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 同步日志抽屉 -->
    <a-drawer v-model:open="logsVisible" title="本体数据导入更新日志" width="760">
      <a-table :dataSource="syncLogs" :columns="logColumns" rowKey="id" size="small" :pagination="{ pageSize: 15 }">
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'status'">
            <a-tag :color="record.status === 'SUCCESS' ? 'green' : 'red'">{{ record.status }}</a-tag>
          </template>
        </template>
      </a-table>
    </a-drawer>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted, nextTick, onBeforeUnmount } from 'vue'
import { message } from 'ant-design-vue'
import { Graph } from '@antv/x6'
import http from '../api/http'

const ontologies = ref<any[]>([])
const currentOntId = ref<number>()
const objectTypes = ref<any[]>([])
const linkTypes = ref<any[]>([])
const datasources = ref<any[]>([])
const sourceTables = ref<string[]>([])
const sourceColumns = ref<string[]>([])

const tasks = ref<any[]>([])
const activeTask = ref<any>(null)
const saving = ref(false)
const running = ref(false)
const bottomTab = ref('targets')

const form = reactive<any>({
  id: null,
  name: '',
  datasourceId: null,
  sourceTable: '',
  filterExpr: '',
  importPolicy: 'MERGE_NON_NULL',
  tagRules: [] as any[],
  targets: [] as any[]
})

const scheduleVisible = ref(false)
const scheduleForm = reactive({ scheduleType: 'MANUAL', scheduleExpr: '', enabled: false })
const logsVisible = ref(false)
const syncLogs = ref<any[]>([])

const logColumns = [
  { title: 'ID', dataIndex: 'id', width: 60 },
  { title: '目标类型', dataIndex: 'target_kind', width: 90 },
  { title: '状态', key: 'status', dataIndex: 'status', width: 90 },
  { title: '读取行数', dataIndex: 'read_rows', width: 85 },
  { title: '新增', dataIndex: 'created_rows', width: 70 },
  { title: '融合更新', dataIndex: 'updated_rows', width: 85 },
  { title: '跳过', dataIndex: 'skipped_rows', width: 70 },
  { title: '开始时间', dataIndex: 'started_at' },
  { title: '备注/异常', dataIndex: 'error_message' }
]

const x6Container = ref<HTMLElement | null>(null)
let graph: Graph | null = null

const policyLabel = (p: string) => ({
  MERGE_NON_NULL: '非空合并',
  OVERWRITE: '全量覆盖',
  SKIP_EXISTING: '仅新增'
}[p] || p)

async function loadBase() {
  const [ontRes, dsRes] = await Promise.all([
    http.get('/ontology/ontologies'),
    http.get('/datasources', { params: { category: 'DB' } })
  ])
  ontologies.value = ontRes || []
  datasources.value = dsRes || []
  if (ontologies.value.length > 0 && !currentOntId.value) {
    currentOntId.value = ontologies.value[0].id
    await onOntologyChange()
  }
}

async function onOntologyChange() {
  if (!currentOntId.value) return
  const [modelRes, taskRes] = await Promise.all([
    http.get(`/ontology/ontologies/${currentOntId.value}/model`),
    http.get('/ontology/mappings', { params: { ontologyId: currentOntId.value } })
  ])
  const m = modelRes || {}
  objectTypes.value = (m.objectTypes || []).map((ot: any) => ({
    ...ot,
    properties: typeof ot.properties_json === 'string' ? JSON.parse(ot.properties_json) : (ot.properties || [])
  }))
  linkTypes.value = (m.linkTypes || []).map((lt: any) => ({
    ...lt,
    properties: typeof lt.properties_json === 'string' ? JSON.parse(lt.properties_json) : (lt.properties || [])
  }))
  tasks.value = taskRes || []
  if (tasks.value.length > 0) {
    await selectTask(tasks.value[0])
  } else {
    activeTask.value = null
  }
}

async function selectTask(t: any) {
  activeTask.value = t
  form.id = t.id
  form.name = t.name
  form.datasourceId = t.datasource_id
  form.sourceTable = t.source_table
  form.filterExpr = t.filter_expr || ''
  form.importPolicy = t.import_policy || 'MERGE_NON_NULL'
  form.tagRules = Array.isArray(t.tagRules) ? JSON.parse(JSON.stringify(t.tagRules)) : []
  form.targets = Array.isArray(t.mapping?.targets) ? JSON.parse(JSON.stringify(t.mapping.targets)) : []
  await onDatasourceChange(true)
  await onTableChange()
  await nextTick()
  initOrRenderCanvas()
}

function openNewTask() {
  const defaultDs = datasources.value[0]?.id || null
  activeTask.value = { id: null, name: '新建本体映射任务', schedule_type: 'MANUAL', enabled: false }
  form.id = null
  form.name = '新建本体映射任务'
  form.datasourceId = defaultDs
  form.sourceTable = ''
  form.filterExpr = ''
  form.importPolicy = 'MERGE_NON_NULL'
  form.tagRules = []
  form.targets = objectTypes.value.length > 0 ? [{
    kind: 'OBJECT',
    targetId: objectTypes.value[0].id,
    pkSourceField: '',
    titleSourceField: '',
    timeSourceField: '',
    fieldMappings: []
  }] : []
  if (defaultDs) onDatasourceChange(false)
  nextTick(() => initOrRenderCanvas())
}

async function onDatasourceChange(keepTable = false) {
  if (!form.datasourceId) return
  try {
    const res = await http.get(`/datasources/${form.datasourceId}/tables`)
    sourceTables.value = res || []
    if (!keepTable && sourceTables.value.length > 0) {
      form.sourceTable = sourceTables.value[0]
      await onTableChange()
    }
  } catch {
    sourceTables.value = []
  }
}

async function onTableChange() {
  if (!form.datasourceId || !form.sourceTable) {
    sourceColumns.value = []
    return
  }
  try {
    const res = await http.get(`/datasources/${form.datasourceId}/tables/${encodeURIComponent(form.sourceTable)}/schema`)
    sourceColumns.value = (res || []).map((c: any) => c.columnName || c.column_name || c.name)
    renderX6Canvas()
  } catch {
    sourceColumns.value = []
  }
}

function getTargetProps(tgt: any) {
  if (tgt.kind === 'OBJECT') {
    const ot = objectTypes.value.find(o => o.id === tgt.targetId)
    return ot?.properties || []
  } else {
    const lt = linkTypes.value.find(l => l.id === tgt.targetId)
    return lt?.properties || []
  }
}

function addTarget(kind: 'OBJECT' | 'LINK') {
  if (kind === 'OBJECT') {
    form.targets.push({
      kind: 'OBJECT',
      targetId: objectTypes.value[0]?.id || null,
      pkSourceField: sourceColumns.value[0] || '',
      titleSourceField: sourceColumns.value[0] || '',
      timeSourceField: '',
      fieldMappings: []
    })
  } else {
    form.targets.push({
      kind: 'LINK',
      targetId: linkTypes.value[0]?.id || null,
      linkPkSourceField: '',
      sourcePkField: sourceColumns.value[0] || '',
      targetPkField: sourceColumns.value[1] || sourceColumns.value[0] || '',
      fieldMappings: []
    })
  }
  renderX6Canvas()
}

function removeTarget(idx: number) {
  form.targets.splice(idx, 1)
  renderX6Canvas()
}

function autoMatchFields(tgt: any) {
  const props = getTargetProps(tgt)
  const matched: any[] = []
  for (const p of props) {
    const col = sourceColumns.value.find(c => c.toLowerCase() === String(p.apiName).toLowerCase())
    if (col) matched.push({ sourceField: col, targetProp: p.apiName })
  }
  tgt.fieldMappings = matched
  message.success(`已自动匹配 ${matched.length} 个同名字段`)
  renderX6Canvas()
}

function initOrRenderCanvas() {
  if (!x6Container.value) return
  if (!graph) {
    graph = new Graph({
      container: x6Container.value,
      background: { color: '#F8FAFC' },
      grid: { visible: true, type: 'dot', args: { color: '#CBD5E1', thickness: 1 } },
      panning: true,
      mousewheel: { enabled: true, modifiers: ['ctrl', 'meta'] },
      connecting: {
        router: 'manhattan',
        connector: { name: 'rounded', args: { radius: 6 } },
        allowBlank: false,
        allowLoop: false,
        highlight: true
      }
    })
  }
  renderX6Canvas()
}

function renderX6Canvas() {
  if (!graph) return
  graph.clearCells()

  const srcTitle = form.sourceTable ? `${form.sourceTable} (${sourceColumns.value.length}列)` : '未选择源表'
  const srcNode = graph.addNode({
    id: 'src-table',
    x: 40,
    y: 40,
    width: 240,
    height: Math.max(88, 44 + Math.min(sourceColumns.value.length, 8) * 18),
    attrs: {
      body: { fill: '#FFFFFF', stroke: '#0F4C81', strokeWidth: 2, rx: 8, ry: 8 },
      label: {
        text: `数据源表\n${srcTitle}\n` + sourceColumns.value.slice(0, 8).map(c => `• ${c}`).join('\n'),
        fill: '#0F172A',
        fontSize: 12,
        textAnchor: 'start',
        refX: 14,
        refY: 14,
        textVerticalAnchor: 'top'
      }
    }
  })

  form.targets.forEach((tgt: any, idx: number) => {
    const isObj = tgt.kind === 'OBJECT'
    const meta = isObj
      ? objectTypes.value.find(o => o.id === tgt.targetId)
      : linkTypes.value.find(l => l.id === tgt.targetId)
    const labelName = meta ? `${meta.display_name} (${meta.api_name})` : '未选择目标'
    const mappedLines = (tgt.fieldMappings || []).slice(0, 6).map((fm: any) => `${fm.sourceField || '?'} → ${fm.targetProp || '?'}`)
    const tgtNode = graph!.addNode({
      id: `tgt-${idx}`,
      x: 440,
      y: 30 + idx * 170,
      width: 280,
      height: Math.max(88, 52 + mappedLines.length * 18),
      attrs: {
        body: {
          fill: '#FFFFFF',
          stroke: isObj ? '#0D9488' : '#7C3AED',
          strokeWidth: 2,
          rx: 8,
          ry: 8
        },
        label: {
          text: `${isObj ? '对象类型' : '关系类型'}: ${labelName}\n` +
            (mappedLines.length ? mappedLines.join('\n') : '(请在下方配置字段映射)'),
          fill: '#0F172A',
          fontSize: 12,
          textAnchor: 'start',
          refX: 14,
          refY: 14,
          textVerticalAnchor: 'top'
        }
      }
    })

    graph!.addEdge({
      source: srcNode,
      target: tgtNode,
      attrs: {
        line: { stroke: isObj ? '#0D9488' : '#7C3AED', strokeWidth: 2, targetMarker: { name: 'block', width: 10, height: 7 } }
      },
      labels: [{ attrs: { text: { text: `${(tgt.fieldMappings || []).length} 个字段映射`, fontSize: 11, fill: '#475569' } } }]
    })
  })
}

function autoLayoutCanvas() {
  renderX6Canvas()
  graph?.centerContent()
  message.success('已完成本体映射模型一键自动布局')
}

async function saveActiveTask() {
  if (!currentOntId.value) return
  if (!form.name || !form.datasourceId || !form.sourceTable) {
    message.warning('请完善任务名称、数据源和源表')
    return
  }
  saving.value = true
  try {
    const res = await http.post('/ontology/mappings', {
      id: form.id,
      name: form.name,
      datasourceId: form.datasourceId,
      sourceTable: form.sourceTable,
      filterExpr: form.filterExpr,
      importPolicy: form.importPolicy,
      tagRules: form.tagRules,
      mapping: { targets: form.targets }
    }, { params: { ontologyId: currentOntId.value } })
    const savedId = res.id
    message.success('映射任务配置已保存')
    const listRes = await http.get('/ontology/mappings', { params: { ontologyId: currentOntId.value } })
    tasks.value = listRes || []
    const found = tasks.value.find(t => t.id === savedId)
    if (found) await selectTask(found)
  } finally {
    saving.value = false
  }
}

async function runActiveTask() {
  if (!form.id) {
    await saveActiveTask()
  }
  if (!form.id) return
  running.value = true
  try {
    const res = await http.post(`/ontology/mappings/${form.id}/run`)
    const d = res
    message.success(`融合完成：读取 ${d.rawRows} 行，过滤后 ${d.filteredRows} 行，新增 ${d.created}，融合更新 ${d.updated}，跳过 ${d.skipped}`)
  } finally {
    running.value = false
  }
}

async function deleteTask(id: number) {
  await http.delete(`/ontology/mappings/${id}`)
  message.success('已删除映射任务')
  await onOntologyChange()
}

function openScheduleModal() {
  if (!activeTask.value?.id) {
    message.warning('请先保存映射任务再配置调度')
    return
  }
  scheduleForm.scheduleType = activeTask.value.schedule_type || 'MANUAL'
  scheduleForm.scheduleExpr = activeTask.value.schedule_expr || ''
  scheduleForm.enabled = Boolean(activeTask.value.enabled)
  scheduleVisible.value = true
}

async function saveSchedule() {
  await http.post(`/ontology/mappings/${activeTask.value.id}/schedule`, scheduleForm)
  message.success('调度策略已更新')
  scheduleVisible.value = false
  await onOntologyChange()
}

async function openLogsDrawer() {
  if (!activeTask.value?.id) return
  const res = await http.get(`/ontology/mappings/${activeTask.value.id}/logs`)
  syncLogs.value = res || []
  logsVisible.value = true
}

onMounted(loadBase)
onBeforeUnmount(() => { graph?.dispose(); graph = null })
</script>

<style scoped>
.mapping-page { display: flex; flex-direction: column; height: calc(100vh - 110px); gap: 12px; }
.toolbar { display: flex; justify-content: space-between; align-items: center; background: #fff; padding: 10px 16px; border: 1px solid #E2E8F0; border-radius: 8px; }
.toolbar-left, .toolbar-right { display: flex; align-items: center; gap: 8px; }
.workspace { display: flex; flex: 1; gap: 12px; min-height: 0; }
.left-panel { width: 280px; background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; display: flex; flex-direction: column; overflow: hidden; }
.panel-header { padding: 12px 14px; font-weight: 600; border-bottom: 1px solid #E2E8F0; color: #0F172A; }
.task-list { flex: 1; overflow-y: auto; padding: 10px; display: flex; flex-direction: column; gap: 8px; }
.task-card { padding: 10px 12px; border: 1px solid #E2E8F0; border-radius: 6px; cursor: pointer; transition: all .15s; }
.task-card:hover { border-color: #94A3B8; }
.task-card.active { border-color: #0F4C81; background: #EFF6FF; }
.task-title { display: flex; justify-content: space-between; align-items: center; font-weight: 600; color: #0F172A; margin-bottom: 6px; }
.task-meta { display: flex; align-items: center; gap: 6px; font-size: 12px; color: #475569; margin-bottom: 6px; }
.task-sub { display: flex; justify-content: space-between; align-items: center; font-size: 12px; color: #64748B; }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.center-panel { flex: 1; display: flex; flex-direction: column; gap: 10px; min-width: 0; overflow: hidden; }
.config-bar { background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 10px 14px; }
.canvas-wrapper { background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; display: flex; flex-direction: column; height: 270px; overflow: hidden; }
.canvas-header { display: flex; justify-content: space-between; align-items: center; padding: 8px 14px; border-bottom: 1px solid #E2E8F0; font-size: 13px; font-weight: 500; color: #334155; }
.x6-canvas { flex: 1; width: 100%; }
.bottom-tabs { flex: 1; background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 8px 14px; overflow-y: auto; }
.target-card { border: 1px solid #E2E8F0; border-radius: 6px; padding: 10px 12px; margin-bottom: 10px; background: #F8FAFC; }
.target-header { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 8px; }
.field-rows { display: flex; flex-direction: column; gap: 6px; }
.field-row { display: flex; align-items: center; gap: 8px; }
.arrow { color: #64748B; font-weight: 600; }
.sub-label { display: flex; justify-content: space-between; align-items: center; font-weight: 500; margin-bottom: 8px; color: #334155; }
.tag-rule-row { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.empty-center { flex: 1; display: flex; align-items: center; justify-content: center; background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; }
</style>
