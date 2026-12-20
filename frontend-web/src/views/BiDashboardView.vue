<template>
  <div class="bi-page">
    <a-tabs v-model:activeKey="mainTab" class="main-tabs">
      <!-- ==================== Tab 1: 自由拖拽联动可视化大屏 ==================== -->
      <a-tab-pane key="dashboard" tab="自由拖拽可视化大屏">
        <!-- 顶部大屏控制条 -->
        <div class="bi-toolbar">
          <a-space wrap>
            <a-select v-model:value="activeDashId" style="width: 240px" placeholder="选择大屏" @change="selectDashboard">
              <a-select-option v-for="d in dashboards" :key="d.id" :value="d.id">{{ d.name }}</a-select-option>
            </a-select>
            <a-button @click="createNewDashboard">新建大屏</a-button>
            <a-button type="primary" @click="openWidgetModal(null)">+ 添加图表组件 (16种)</a-button>
            <a-button @click="saveCurrentDashboard" :loading="savingDash">保存大屏</a-button>
            <a-popconfirm v-if="activeDashId" title="确认删除该大屏？" @confirm="deleteCurrentDashboard">
              <a-button danger>删除大屏</a-button>
            </a-popconfirm>
          </a-space>

          <!-- 全局多维筛选器（区域 / 状态 / 联动下钻面包屑） -->
          <a-space wrap>
            <a-input v-model:value="globalFilter.region" placeholder="区域筛选 (如 华东)" style="width: 135px" size="small" allow-clear @change="refreshAllWidgets" />
            <a-input v-model:value="globalFilter.status" placeholder="状态筛选 (如 ACTIVE)" style="width: 135px" size="small" allow-clear @change="refreshAllWidgets" />
            <a-button size="small" @click="refreshAllWidgets">刷新全部</a-button>
          </a-space>
        </div>

        <!-- 图表联动下钻面包屑 -->
        <div v-if="drillFilters.length" class="drill-bar">
          <span class="muted">联动下钻路径:</span>
          <a-tag v-for="(df, i) in drillFilters" :key="i" closable color="geekblue" @close="removeDrill(i)">
            {{ df.field }} = {{ df.value }}
          </a-tag>
          <a-button size="small" type="link" @click="clearDrills">重置下钻</a-button>
        </div>

        <!-- 12 栅格自由拖拽大屏画布 -->
        <div class="dash-grid">
          <div
            v-for="(w, idx) in widgets"
            :key="w.id"
            class="widget-card"
            :style="{ gridColumn: `span ${w.colSpan || 6}` }"
            draggable="true"
            @dragstart="onDragStart(idx)"
            @dragover.prevent
            @drop="onDrop(idx)"
          >
            <div class="widget-hd">
              <span class="widget-title" title="按住标题拖拽重排位置">⋮⋮ {{ w.title }}</span>
              <a-space size="small">
                <a-tag size="small" color="blue">{{ chartTypeLabel(w.chartType) }}</a-tag>
                <a-select v-model:value="w.colSpan" size="small" style="width: 68px" @change="resizeChart(w.id)">
                  <a-select-option :value="3">1/4宽</a-select-option>
                  <a-select-option :value="4">1/3宽</a-select-option>
                  <a-select-option :value="6">半宽</a-select-option>
                  <a-select-option :value="12">全宽</a-select-option>
                </a-select>
                <a-button type="link" size="small" @click="openWidgetModal(w)">配置</a-button>
                <a-button type="link" danger size="small" @click="removeWidget(idx)">删</a-button>
              </a-space>
            </div>

            <!-- 组件内容区 -->
            <div class="widget-body" :style="{ height: (w.height || 260) + 'px' }">
              <!-- 1. 指标卡 KPI -->
              <div v-if="w.chartType === 'kpi'" class="kpi-widget">
                <div class="kpi-big tabular-nums">{{ widgetData[w.id]?.kpiValue ?? '--' }}</div>
                <div class="kpi-sub">{{ w.aggOp }}({{ w.metricField || '*' }}) · 样本 {{ widgetData[w.id]?.totalRows ?? 0 }} 条</div>
              </div>

              <!-- 2. 水波图 Liquid -->
              <div v-else-if="w.chartType === 'liquid'" class="liquid-widget">
                <div class="liquid-ball">
                  <div class="liquid-wave" :style="{ top: (100 - calcLiquidPct(w.id)) + '%' }"></div>
                  <div class="liquid-text tabular-nums">{{ calcLiquidPct(w.id) }}%</div>
                </div>
                <div class="kpi-sub">{{ w.aggOp }}: {{ widgetData[w.id]?.kpiValue ?? 0 }}</div>
              </div>

              <!-- 3. 明细表 -->
              <div v-else-if="w.chartType === 'detail_table'" class="table-widget">
                <a-table
                  :dataSource="widgetData[w.id]?.detailRows || []"
                  :columns="buildDetailCols(widgetData[w.id]?.detailRows || [])"
                  size="small"
                  :pagination="{ pageSize: 5 }"
                  :scroll="{ x: 'max-content' }"
                />
              </div>

              <!-- 4. 汇总表 -->
              <div v-else-if="w.chartType === 'summary_table'" class="table-widget">
                <a-table
                  :dataSource="widgetData[w.id]?.summaryRows || []"
                  :columns="summaryCols"
                  rowKey="dimension"
                  size="small"
                  :pagination="{ pageSize: 5 }"
                />
              </div>

              <!-- 5. 其余 12 种 ECharts 图表 -->
              <div v-else :ref="(el: any) => setChartEl(w.id, el)" class="echart-fill"></div>
            </div>
          </div>
        </div>
      </a-tab-pane>

      <!-- ==================== Tab 2: 多源数据集全生命周期管理 ==================== -->
      <a-tab-pane key="datasets" tab="多源数据集管理">
        <div class="ds-layout">
          <div class="folder-panel">
            <div class="panel-hd">
              <span>数据集目录</span>
              <a-button size="small" type="primary" @click="folderModalVisible = true">+目录</a-button>
            </div>
            <div class="folder-item" :class="{ active: selectedFolderId === null }" @click="selectedFolderId = null; loadDatasets()">
              全部数据集 ({{ datasets.length }})
            </div>
            <div
              v-for="f in folders"
              :key="f.id"
              class="folder-item"
              :class="{ active: selectedFolderId === f.id }"
              @click="selectedFolderId = f.id; loadDatasets()"
            >
              <span>{{ f.name }}</span>
              <a-popconfirm title="删除目录？" @confirm="deleteFolder(f.id)">
                <a-button type="link" danger size="small" @click.stop>删</a-button>
              </a-popconfirm>
            </div>
          </div>

          <div class="ds-main">
            <div class="panel-hd" style="margin-bottom:10px">
              <span>多源数据集列表（支持 PostgreSQL / MySQL / Trino / 达梦 / 业务工作空间）</span>
              <a-button type="primary" size="small" @click="openDatasetModal(null)">+ 创建数据集</a-button>
            </div>
            <a-table :dataSource="datasets" :columns="dsCols" rowKey="id" size="small" :pagination="{ pageSize: 10 }">
              <template #bodyCell="{ column, record }">
                <template v-if="column.key === 'kind'">
                  <a-tag :color="record.source_kind === 'WORKSPACE' || record.source_kind === 'ONTOLOGY' ? 'purple' : 'blue'">
                    {{ record.source_kind === 'WORKSPACE' || record.source_kind === 'ONTOLOGY' ? '业务工作空间' : (record.ds_type || '数据源') }}
                  </a-tag>
                </template>
                <template v-if="column.key === 'action'">
                  <a-space>
                    <a-button type="link" size="small" @click="previewDataset(record)">预览</a-button>
                    <a-button type="link" size="small" @click="openRenameModal(record)">重命名</a-button>
                    <a-button type="link" size="small" @click="openMoveModal(record)">移动</a-button>
                    <a-button type="link" size="small" @click="copyDataset(record.id)">复制</a-button>
                    <a-popconfirm title="确认删除数据集？" @confirm="deleteDataset(record.id)">
                      <a-button type="link" danger size="small">删</a-button>
                    </a-popconfirm>
                  </a-space>
                </template>
              </template>
            </a-table>
          </div>
        </div>
      </a-tab-pane>
    </a-tabs>

    <!-- 组件配置弹窗 -->
    <a-modal v-model:open="widgetModalVisible" title="配置 BI 图表组件" width="660" @ok="saveWidgetConfig">
      <a-form layout="vertical">
        <a-row :gutter="12">
          <a-col :span="12"><a-form-item label="组件标题"><a-input v-model:value="widgetForm.title" /></a-form-item></a-col>
          <a-col :span="12">
            <a-form-item label="图表类型 (16种)">
              <a-select v-model:value="widgetForm.chartType" show-search>
                <a-select-option v-for="ct in CHART_TYPES" :key="ct.value" :value="ct.value">{{ ct.label }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>
        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="关联数据集">
              <a-select v-model:value="widgetForm.datasetId">
                <a-select-option v-for="ds in allDatasets" :key="ds.id" :value="ds.id">{{ ds.name }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="指标计算方式 (8种)">
              <a-select v-model:value="widgetForm.aggOp">
                <a-select-option value="SUM">求和 (SUM)</a-select-option>
                <a-select-option value="AVG">平均值 (AVG)</a-select-option>
                <a-select-option value="MAX">最大值 (MAX)</a-select-option>
                <a-select-option value="MIN">最小值 (MIN)</a-select-option>
                <a-select-option value="STDDEV">标准差 (STDDEV)</a-select-option>
                <a-select-option value="VARIANCE">方差 (VARIANCE)</a-select-option>
                <a-select-option value="COUNT">计数 (COUNT)</a-select-option>
                <a-select-option value="COUNT_DISTINCT">去重计数 (COUNT_DISTINCT)</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>
        <a-row :gutter="12">
          <a-col :span="8">
            <a-form-item label="主维度字段">
              <a-select v-model:value="widgetForm.dimField" allow-clear show-search>
                <a-select-option v-for="f in widgetDatasetFields" :key="f" :value="f">{{ f }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="8">
            <a-form-item label="分组/堆叠维度 (可选)">
              <a-select v-model:value="widgetForm.seriesField" allow-clear show-search>
                <a-select-option v-for="f in widgetDatasetFields" :key="f" :value="f">{{ f }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="8">
            <a-form-item label="指标数值字段">
              <a-select v-model:value="widgetForm.metricField" allow-clear show-search>
                <a-select-option v-for="f in widgetDatasetFields" :key="f" :value="f">{{ f }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>
        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="宽度 (12栅格)">
              <a-select v-model:value="widgetForm.colSpan">
                <a-select-option :value="3">3列 (1/4)</a-select-option>
                <a-select-option :value="4">4列 (1/3)</a-select-option>
                <a-select-option :value="6">6列 (1/2)</a-select-option>
                <a-select-option :value="12">12列 (全宽)</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="高度 (px)">
              <a-input-number v-model:value="widgetForm.height" :min="150" :max="520" style="width:100%" />
            </a-form-item>
          </a-col>
        </a-row>
      </a-form>
    </a-modal>

    <!-- 新建目录 / 数据集 / 重命名 / 移动 / 预览弹窗 -->
    <a-modal v-model:open="folderModalVisible" title="新建数据集目录" @ok="createFolder">
      <a-input v-model:value="newFolderName" placeholder="目录名称" />
    </a-modal>

    <a-modal v-model:open="dsModalVisible" title="创建多源数据集" width="600" @ok="saveDataset">
      <a-form layout="vertical">
        <a-form-item label="数据集名称"><a-input v-model:value="dsForm.name" /></a-form-item>
        <a-form-item label="所属目录">
          <a-select v-model:value="dsForm.folderId" allow-clear>
            <a-select-option v-for="f in folders" :key="f.id" :value="f.id">{{ f.name }}</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="来源类型">
          <a-radio-group v-model:value="dsForm.sourceKind">
            <a-radio value="DATASOURCE">多源数据库 (PG/MySQL/Trino/达梦等)</a-radio>
            <a-radio value="WORKSPACE">业务工作空间对象集</a-radio>
          </a-radio-group>
        </a-form-item>
        <template v-if="dsForm.sourceKind === 'DATASOURCE'">
          <a-form-item label="选择数据源">
            <a-select v-model:value="dsForm.datasourceId" @change="onDsPick">
              <a-select-option v-for="d in datasources" :key="d.id" :value="d.id">{{ d.name }} ({{ d.ds_type }})</a-select-option>
            </a-select>
          </a-form-item>
          <a-form-item label="选择数据表">
            <a-select v-model:value="dsForm.tableName" show-search>
              <a-select-option v-for="t in dsTables" :key="t" :value="t">{{ t }}</a-select-option>
            </a-select>
          </a-form-item>
        </template>
        <template v-else>
          <a-form-item label="选择工作空间">
            <a-select v-model:value="dsForm.ontologyId" @change="onOntPick">
              <a-select-option v-for="o in ontologies" :key="o.id" :value="o.id">{{ o.name }}</a-select-option>
            </a-select>
          </a-form-item>
          <a-form-item label="选择对象类型">
            <a-select v-model:value="dsForm.objectTypeId">
              <a-select-option v-for="ot in ontObjectTypes" :key="ot.id" :value="ot.id">{{ ot.display_name }}</a-select-option>
            </a-select>
          </a-form-item>
        </template>
      </a-form>
    </a-modal>

    <a-modal v-model:open="renameVisible" title="重命名数据集" @ok="doRename">
      <a-input v-model:value="renameText" />
    </a-modal>

    <a-modal v-model:open="moveVisible" title="移动数据集到目录" @ok="doMove">
      <a-select v-model:value="moveFolderId" style="width:100%" allow-clear placeholder="选择目标目录">
        <a-select-option v-for="f in folders" :key="f.id" :value="f.id">{{ f.name }}</a-select-option>
      </a-select>
    </a-modal>

    <a-drawer v-model:open="previewVisible" :title="`数据集预览: ${previewTitle}`" width="760">
      <a-table
        :dataSource="previewData.rows"
        :columns="previewData.columns.map((c: string) => ({ title: c, dataIndex: c, ellipsis: true }))"
        size="small"
        :pagination="{ pageSize: 12 }"
        :scroll="{ x: 'max-content' }"
      />
    </a-drawer>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { message } from 'ant-design-vue'
import * as echarts from 'echarts'
import http from '../api/http'
import { usePageAdapter } from '../assistant/usePageAdapter'

const CHART_TYPES = [
  { value: 'kpi', label: '指标卡' },
  { value: 'gauge', label: '仪表盘' },
  { value: 'liquid', label: '水波图' },
  { value: 'detail_table', label: '明细表' },
  { value: 'summary_table', label: '汇总表' },
  { value: 'line', label: '基础折线图' },
  { value: 'area', label: '面积图' },
  { value: 'stacked_line', label: '堆叠折线图' },
  { value: 'bar', label: '基础柱状图' },
  { value: 'stacked_bar', label: '堆叠柱状图' },
  { value: 'percent_bar', label: '百分比柱状图' },
  { value: 'grouped_bar', label: '分组柱状图' },
  { value: 'grouped_stacked_bar', label: '分组堆叠柱状图' },
  { value: 'waterfall', label: '瀑布图' },
  { value: 'horizontal_bar', label: '横向柱状图' },
  { value: 'pie', label: '环形饼图' }
]
const chartTypeLabel = (v: string) => CHART_TYPES.find(c => c.value === v)?.label || v

const mainTab = ref('dashboard')
const dashboards = ref<any[]>([])
const activeDashId = ref<number | null>(null)
const activeDashName = ref('数据可视化大屏')
const widgets = ref<any[]>([])
const widgetData = reactive<Record<string, any>>({})
const savingDash = ref(false)

const globalFilter = reactive({ region: '', status: '' })
const drillFilters = ref<Array<{ field: string; op: string; value: string }>>([])

const folders = ref<any[]>([])
const selectedFolderId = ref<number | null>(null)
const datasets = ref<any[]>([])
const allDatasets = ref<any[]>([])
const datasources = ref<any[]>([])
const dsTables = ref<string[]>([])
const ontologies = ref<any[]>([])
const ontObjectTypes = ref<any[]>([])

const chartEls = new Map<string, HTMLElement>()
const chartInsts = new Map<string, echarts.ECharts>()
let dragIndex = -1

// 弹窗状态
const widgetModalVisible = ref(false)
const widgetForm = reactive<any>({
  id: '', title: '', chartType: 'bar', datasetId: null, dimField: '', seriesField: '', metricField: '', aggOp: 'SUM', colSpan: 6, height: 260
})
const widgetDatasetFields = computed(() => allDatasets.value.find(d => d.id === widgetForm.datasetId)?.fields || [])

const folderModalVisible = ref(false)
const newFolderName = ref('')
const dsModalVisible = ref(false)
const dsForm = reactive<any>({ name: '', folderId: null, sourceKind: 'DATASOURCE', datasourceId: null, tableName: '', ontologyId: null, objectTypeId: null })
const renameVisible = ref(false)
const renameTargetId = ref<number | null>(null)
const renameText = ref('')
const moveVisible = ref(false)
const moveTargetId = ref<number | null>(null)
const moveFolderId = ref<number | null>(null)
const previewVisible = ref(false)
const previewTitle = ref('')
const previewData = reactive<{ columns: string[]; rows: any[] }>({ columns: [], rows: [] })

const summaryCols = [
  { title: '维度', dataIndex: 'dimension' },
  { title: '记录数', dataIndex: 'count', width: 75 },
  { title: '求和', dataIndex: 'sum', width: 90 },
  { title: '均值', dataIndex: 'avg', width: 90 },
  { title: '最大值', dataIndex: 'max', width: 90 }
]
const dsCols = [
  { title: '数据集名称', dataIndex: 'name' },
  { title: '目录', dataIndex: 'folder_name', width: 130 },
  { title: '来源类型', key: 'kind', width: 110 },
  { title: '源表/对象', dataIndex: 'table_name', width: 140 },
  { title: '操作', key: 'action', width: 260 }
]

function setChartEl(id: string, el: HTMLElement | null) {
  if (el) chartEls.set(id, el)
  else chartEls.delete(id)
}

function buildDetailCols(rows: any[]) {
  if (!rows || rows.length === 0) return []
  return Object.keys(rows[0]).slice(0, 6).map(k => ({ title: k, dataIndex: k, ellipsis: true }))
}

function calcLiquidPct(wid: string) {
  const v = Number(widgetData[wid]?.kpiValue || 0)
  return Math.max(10, Math.min(95, Math.round((v / Math.max(1, v * 1.35)) * 100)))
}

async function init() {
  const [fRes, dsRes, ontRes, srcRes, dashRes] = await Promise.all([
    http.get('/bi/folders'),
    http.get('/bi/datasets'),
    http.get('/workspaces'),
    http.get('/datasources', { params: { category: 'DB' } }),
    http.get('/bi/dashboards')
  ])
  folders.value = fRes || []
  allDatasets.value = dsRes || []
  datasets.value = allDatasets.value
  ontologies.value = ontRes || []
  datasources.value = srcRes || []
  dashboards.value = dashRes || []
  if (dashboards.value.length > 0) {
    activeDashId.value = dashboards.value[0].id
    await selectDashboard()
  }
}

async function selectDashboard() {
  const d = dashboards.value.find(x => x.id === activeDashId.value)
  if (!d) return
  activeDashName.value = d.name
  widgets.value = JSON.parse(JSON.stringify(d.layout || []))
  drillFilters.value = []
  await nextTick()
  await refreshAllWidgets()
}

function buildEffectiveFilters() {
  const list: Array<{ field: string; op: string; value: string }> = [...drillFilters.value]
  if (globalFilter.region) {
    list.push({ field: 'region', op: 'contains', value: globalFilter.region })
    list.push({ field: 'ship_region', op: 'contains', value: globalFilter.region })
  }
  if (globalFilter.status) {
    list.push({ field: 'status', op: 'eq', value: globalFilter.status })
  }
  return list
}

async function refreshAllWidgets() {
  const filters = buildEffectiveFilters()
  await Promise.all(widgets.value.map(async w => {
    try {
      const res = await http.post('/bi/query', {
        datasetId: w.datasetId,
        dimField: w.dimField,
        seriesField: w.seriesField,
        metricField: w.metricField,
        aggOp: w.aggOp,
        filters
      })
      widgetData[w.id] = res
    } catch {
      widgetData[w.id] = { kpiValue: 0, categories: [], series: [], summaryRows: [], detailRows: [] }
    }
  }))
  await nextTick()
  widgets.value.forEach(w => renderWidgetChart(w))
}

function renderWidgetChart(w: any) {
  if (['kpi', 'liquid', 'detail_table', 'summary_table'].includes(w.chartType)) return
  const el = chartEls.get(w.id)
  if (!el) return
  let inst = chartInsts.get(w.id)
  if (!inst) {
    inst = echarts.init(el)
    inst.on('click', (params: any) => {
      if (params.name && w.dimField) {
        const exists = drillFilters.value.some(f => f.field === w.dimField && f.value === params.name)
        if (!exists) {
          drillFilters.value.push({ field: w.dimField, op: 'eq', value: params.name })
          message.info(`联动下钻: ${w.dimField} = ${params.name}`)
          refreshAllWidgets()
        }
      }
    })
    chartInsts.set(w.id, inst)
  }
  const d = widgetData[w.id] || { categories: [], series: [], kpiValue: 0 }
  const cats = d.categories || []
  const rawSeries = d.series || []
  const colors = ['#0F4C81', '#0D9488', '#D97706', '#7C3AED', '#2563EB', '#DC2626']

  inst.clear()
  if (w.chartType === 'gauge') {
    const val = Number(d.kpiValue || 0)
    const maxVal = Math.max(100, Math.ceil(val * 1.4))
    inst.setOption({
      series: [{
        type: 'gauge', min: 0, max: maxVal,
        progress: { show: true, width: 10 },
        axisLine: { lineStyle: { width: 10 } },
        detail: { valueAnimation: true, fontSize: 16, formatter: '{value}' },
        data: [{ value: val, name: w.aggOp }]
      }]
    })
  } else if (w.chartType === 'pie') {
    const data = cats.map((c: string, i: number) => ({ name: c, value: rawSeries[0]?.data?.[i] || 0 }))
    inst.setOption({ tooltip: { trigger: 'item' }, series: [{ type: 'pie', radius: ['40%', '72%'], data }] })
  } else if (w.chartType === 'waterfall') {
    const vals: number[] = rawSeries[0]?.data || []
    const helpers: number[] = []
    let acc = 0
    vals.forEach(v => { helpers.push(acc); acc += Number(v || 0) })
    inst.setOption({
      tooltip: { trigger: 'axis' },
      grid: { top: 24, bottom: 28, left: 50, right: 16 },
      xAxis: { type: 'category', data: cats },
      yAxis: { type: 'value' },
      series: [
        { type: 'bar', stack: 'wf', itemStyle: { color: 'transparent' }, data: helpers },
        { type: 'bar', stack: 'wf', itemStyle: { color: '#0D9488', borderRadius: [4, 4, 0, 0] }, data: vals }
      ]
    })
  } else if (w.chartType === 'horizontal_bar') {
    inst.setOption({
      tooltip: { trigger: 'axis' },
      grid: { top: 20, bottom: 24, left: 72, right: 20 },
      xAxis: { type: 'value' },
      yAxis: { type: 'category', data: cats },
      series: rawSeries.map((s: any, i: number) => ({ name: s.name, type: 'bar', data: s.data, itemStyle: { color: colors[i % colors.length] } }))
    })
  } else if (w.chartType === 'percent_bar') {
    const totals = cats.map((_: any, ci: number) => rawSeries.reduce((acc: number, s: any) => acc + Number(s.data?.[ci] || 0), 0) || 1)
    inst.setOption({
      tooltip: { trigger: 'axis' },
      legend: { top: 0 },
      grid: { top: 30, bottom: 28, left: 48, right: 16 },
      xAxis: { type: 'category', data: cats },
      yAxis: { type: 'value', max: 100, axisLabel: { formatter: '{value}%' } },
      series: rawSeries.map((s: any, i: number) => ({
        name: s.name, type: 'bar', stack: 'pct',
        itemStyle: { color: colors[i % colors.length] },
        data: (s.data || []).map((v: number, ci: number) => Math.round((v / totals[ci]) * 1000) / 10)
      }))
    })
  } else {
    const isLine = ['line', 'area', 'stacked_line'].includes(w.chartType)
    const isStack = ['stacked_line', 'stacked_bar', 'grouped_stacked_bar'].includes(w.chartType)
    inst.setOption({
      tooltip: { trigger: 'axis' },
      legend: rawSeries.length > 1 ? { top: 0 } : undefined,
      grid: { top: rawSeries.length > 1 ? 30 : 20, bottom: 28, left: 52, right: 16 },
      xAxis: { type: 'category', data: cats },
      yAxis: { type: 'value' },
      series: rawSeries.map((s: any, i: number) => ({
        name: s.name,
        type: isLine ? 'line' : 'bar',
        smooth: isLine,
        areaStyle: w.chartType === 'area' ? { opacity: 0.25 } : undefined,
        stack: isStack ? (w.chartType === 'grouped_stacked_bar' ? `g${i % 2}` : 'total') : undefined,
        itemStyle: { color: colors[i % colors.length], borderRadius: isLine ? 0 : [3, 3, 0, 0] },
        data: s.data
      }))
    })
  }
  inst.resize()
}

function resizeChart(id: string) {
  nextTick(() => chartInsts.get(id)?.resize())
}

function onDragStart(idx: number) { dragIndex = idx }
function onDrop(targetIdx: number) {
  if (dragIndex < 0 || dragIndex === targetIdx) return
  const item = widgets.value.splice(dragIndex, 1)[0]
  widgets.value.splice(targetIdx, 0, item)
  dragIndex = -1
}

function openWidgetModal(w: any) {
  if (w) {
    Object.assign(widgetForm, w)
  } else {
    const defDs = allDatasets.value[0]
    Object.assign(widgetForm, {
      id: 'w-' + Date.now(),
      title: '新建分析图表',
      chartType: 'bar',
      datasetId: defDs?.id || null,
      dimField: defDs?.fields?.[0] || '',
      seriesField: '',
      metricField: defDs?.fields?.find((f: string) => f.includes('amount')) || '',
      aggOp: 'SUM',
      colSpan: 6,
      height: 260
    })
  }
  widgetModalVisible.value = true
}

async function saveWidgetConfig() {
  const idx = widgets.value.findIndex(w => w.id === widgetForm.id)
  const copy = { ...widgetForm }
  if (idx >= 0) widgets.value[idx] = copy
  else widgets.value.push(copy)
  widgetModalVisible.value = false
  await nextTick()
  await refreshAllWidgets()
}

function removeWidget(idx: number) {
  const w = widgets.value[idx]
  chartInsts.get(w.id)?.dispose()
  chartInsts.delete(w.id)
  widgets.value.splice(idx, 1)
}

function createNewDashboard() {
  activeDashId.value = null
  activeDashName.value = '自定义分析大屏 ' + new Date().toLocaleTimeString()
  widgets.value = []
  message.info('已切换为新建大屏，点击「添加图表组件」后保存即可')
}

async function saveCurrentDashboard() {
  savingDash.value = true
  try {
    const res = await http.post('/bi/dashboards', {
      id: activeDashId.value,
      name: activeDashName.value,
      layout: widgets.value
    })
    activeDashId.value = res.id
    message.success('大屏配置已保存')
    dashboards.value = (await http.get('/bi/dashboards')) || []
  } finally {
    savingDash.value = false
  }
}

async function deleteCurrentDashboard() {
  if (!activeDashId.value) return
  await http.delete(`/bi/dashboards/${activeDashId.value}`)
  message.success('大屏已删除')
  dashboards.value = (await http.get('/bi/dashboards')) || []
  activeDashId.value = dashboards.value[0]?.id || null
  if (activeDashId.value) await selectDashboard()
  else widgets.value = []
}

function removeDrill(i: number) { drillFilters.value.splice(i, 1); refreshAllWidgets() }
function clearDrills() { drillFilters.value = []; refreshAllWidgets() }

// ==================== 数据集全生命周期 ====================
async function loadDatasets() {
  const res = await http.get('/bi/datasets', { params: { folderId: selectedFolderId.value || undefined } })
  datasets.value = res || []
  if (selectedFolderId.value === null) allDatasets.value = datasets.value
}

async function createFolder() {
  await http.post('/bi/folders', { name: newFolderName.value })
  newFolderName.value = ''
  folderModalVisible.value = false
  folders.value = (await http.get('/bi/folders')) || []
  message.success('目录已创建')
}

async function deleteFolder(id: number) {
  await http.delete(`/bi/folders/${id}`)
  folders.value = (await http.get('/bi/folders')) || []
  await loadDatasets()
}

function openDatasetModal(ds: any) {
  Object.assign(dsForm, ds || {
    name: '新建数据集', folderId: selectedFolderId.value, sourceKind: 'DATASOURCE',
    datasourceId: datasources.value[0]?.id || null, tableName: '', ontologyId: ontologies.value[0]?.id || null, objectTypeId: null
  })
  if (dsForm.datasourceId) onDsPick()
  if (dsForm.ontologyId) onOntPick()
  dsModalVisible.value = true
}

async function onDsPick() {
  if (!dsForm.datasourceId) return
  const res = await http.get(`/datasources/${dsForm.datasourceId}/tables`)
  dsTables.value = res || []
}

async function onOntPick() {
  if (!dsForm.ontologyId) return
  const res = await http.get(`/workspaces/${dsForm.ontologyId}/model`)
  ontObjectTypes.value = res?.objectTypes || []
}

async function saveDataset() {
  await http.post('/bi/datasets', {
    ...dsForm,
    workspaceId: dsForm.ontologyId,
    wsObjectTypeId: dsForm.objectTypeId
  })
  dsModalVisible.value = false
  message.success('数据集已创建')
  await loadDatasets()
  allDatasets.value = (await http.get('/bi/datasets')) || []
}

function openRenameModal(r: any) { renameTargetId.value = r.id; renameText.value = r.name; renameVisible.value = true }
async function doRename() {
  await http.put(`/bi/datasets/${renameTargetId.value}/rename`, { name: renameText.value })
  renameVisible.value = false
  message.success('已重命名')
  await loadDatasets()
}

function openMoveModal(r: any) { moveTargetId.value = r.id; moveFolderId.value = r.folder_id; moveVisible.value = true }
async function doMove() {
  await http.put(`/bi/datasets/${moveTargetId.value}/move`, { folderId: moveFolderId.value })
  moveVisible.value = false
  message.success('已移动到目标目录')
  await loadDatasets()
}

async function copyDataset(id: number) {
  await http.post(`/bi/datasets/${id}/copy`)
  message.success('已复制数据集')
  await loadDatasets()
}

async function deleteDataset(id: number) {
  await http.delete(`/bi/datasets/${id}`)
  message.success('已删除数据集')
  await loadDatasets()
}

async function previewDataset(r: any) {
  const res = await http.get(`/bi/datasets/${r.id}/preview`, { params: { limit: 50 } })
  previewTitle.value = r.name
  previewData.columns = res?.columns || []
  previewData.rows = res?.rows || []
  previewVisible.value = true
}

const biPageRevision = ref(1)
usePageAdapter({
  routeKey: 'bi.dashboard',
  targetRef: () => activeDashId.value ? `bi:${activeDashId.value}` : `bi:${mainTab.value}`,
  revision: () => biPageRevision.value,
  capabilities: ['get_context', 'get_selection', 'open_dialog', 'highlight', 'show_result'],
  getContext: () => ({
    mainTab: mainTab.value,
    activeDashId: activeDashId.value,
    activeDashName: activeDashName.value,
    widgetCount: widgets.value.length,
    datasetCount: allDatasets.value.length,
    globalFilter: { ...globalFilter }
  }),
  onCommand: async (action, args) => {
    if (action === 'get_selection') {
      return { selection: activeDashId.value ? [{ id: activeDashId.value, name: activeDashName.value }] : [] }
    }
    if (action === 'open_dialog' || action === 'highlight') {
      const tab = String(args?.panel || args?.targetRef || args?.tab || '').replace(/^tab:/, '')
      if (['dashboard', 'datasets'].includes(tab)) {
        mainTab.value = tab
        biPageRevision.value++
        return { mainTab: mainTab.value }
      }
    }
    if (action === 'show_result') {
      if (args?.message || args?.title) message.info(String(args.message || args.title))
      return { shown: true }
    }
    return { status: 'unsupported' }
  }
})

onMounted(init)
onBeforeUnmount(() => { chartInsts.forEach(c => c.dispose()); chartInsts.clear() })
</script>

<style scoped>
.bi-page { background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 8px 16px 16px; min-height: calc(100vh - 115px); }
.bi-toolbar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px; padding-bottom: 10px; border-bottom: 1px solid #E2E8F0; margin-bottom: 12px; }
.drill-bar { display: flex; align-items: center; gap: 6px; margin-bottom: 10px; padding: 6px 10px; background: #EFF6FF; border-radius: 6px; }
.dash-grid { display: grid; grid-template-columns: repeat(12, 1fr); gap: 12px; }
.widget-card { background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 10px 12px; display: flex; flex-direction: column; transition: border-color .15s; }
.widget-card:hover { border-color: #94A3B8; }
.widget-hd { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; cursor: move; }
.widget-title { font-weight: 600; font-size: 13px; color: #0F172A; }
.widget-body { width: 100%; position: relative; overflow: hidden; }
.echart-fill { width: 100%; height: 100%; }
.kpi-widget { height: 100%; display: flex; flex-direction: column; justify-content: center; align-items: center; background: #F8FAFC; border-radius: 6px; }
.kpi-big { font-size: 32px; font-weight: 700; color: #0F4C81; }
.kpi-sub { font-size: 12px; color: #64748B; margin-top: 6px; }
.tabular-nums { font-variant-numeric: tabular-nums; }
.liquid-widget { height: 100%; display: flex; flex-direction: column; justify-content: center; align-items: center; }
.liquid-ball { width: 104px; height: 104px; border-radius: 50%; border: 3px solid #0F4C81; position: relative; overflow: hidden; background: #EFF6FF; display: flex; align-items: center; justify-content: center; }
.liquid-wave { position: absolute; left: -25%; width: 150%; height: 150%; background: rgba(13, 148, 136, 0.72); border-radius: 40%; animation: waveSpin 6s linear infinite; }
.liquid-text { position: relative; z-index: 2; font-size: 20px; font-weight: 700; color: #0F172A; }
@keyframes waveSpin { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }
.table-widget { height: 100%; overflow: auto; }
.ds-layout { display: flex; gap: 14px; min-height: 520px; }
.folder-panel { width: 220px; border-right: 1px solid #E2E8F0; padding-right: 12px; }
.panel-hd { display: flex; justify-content: space-between; align-items: center; font-weight: 600; color: #0F172A; margin-bottom: 8px; }
.folder-item { display: flex; justify-content: space-between; align-items: center; padding: 7px 10px; border-radius: 6px; cursor: pointer; font-size: 13px; margin-bottom: 4px; }
.folder-item:hover { background: #F8FAFC; }
.folder-item.active { background: #EFF6FF; color: #0F4C81; font-weight: 600; }
.ds-main { flex: 1; min-width: 0; }
.muted { color: #64748B; font-size: 12px; }
</style>
