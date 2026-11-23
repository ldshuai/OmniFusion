<template>
  <div class="explore-page">
    <!-- 1. 顶部全本体自由检索与范围限定栏 -->
    <div class="search-bar">
      <div class="sb-row">
        <a-select v-model:value="currentOntId" style="width: 190px" @change="onOntologyChange">
          <a-select-option v-for="o in ontologies" :key="o.id" :value="o.id">{{ o.name }}</a-select-option>
        </a-select>
        <a-input-search
          v-model:value="query.keyword"
          placeholder="全本体自由文本检索（跨对象类型、属性字段、关联关系）"
          style="flex: 1; min-width: 260px"
          enter-button="探索检索"
          allow-clear
          @search="runExplore"
        />
        <a-select v-model:value="query.groupId" allow-clear placeholder="限定业务域分组" style="width: 150px" @change="runExplore">
          <a-select-option v-for="g in groups" :key="g.id" :value="g.id">{{ g.name }}</a-select-option>
        </a-select>
        <a-select v-model:value="query.objectTypeId" allow-clear placeholder="限定对象类型" style="width: 150px" @change="runExplore">
          <a-select-option v-for="ot in objectTypes" :key="ot.id" :value="ot.id">{{ ot.display_name }}</a-select-option>
        </a-select>
        <a-select v-model:value="query.linkTypeId" allow-clear placeholder="限定关系范围" style="width: 150px" @change="runExplore">
          <a-select-option v-for="lt in linkTypes" :key="lt.id" :value="lt.id">{{ lt.display_name }}</a-select-option>
        </a-select>
        <a-radio-group v-model:value="viewMode" button-style="solid">
          <a-radio-button value="split">分屏联动</a-radio-button>
          <a-radio-button value="chart">图表探索</a-radio-button>
          <a-radio-button value="table">明细表格</a-radio-button>
        </a-radio-group>
      </div>

      <!-- 动态多层级过滤条件条 + 对象类型分面 -->
      <div class="filter-strip">
        <span class="muted">动态过滤条件 ({{ dynamicFilters.length }}):</span>
        <a-tag
          v-for="(f, idx) in dynamicFilters"
          :key="idx"
          closable
          color="blue"
          @close="removeFilter(idx)"
        >
          {{ f.field }} {{ f.op }} {{ f.value }}
        </a-tag>
        <a-button size="small" type="dashed" @click="filterModalVisible = true">+ 添加条件</a-button>
        <a-button v-if="dynamicFilters.length" size="small" type="link" @click="clearFilters">清空</a-button>

        <div class="facet-chips">
          <a-tag
            v-for="fc in facets"
            :key="fc.object_type_id"
            :color="query.objectTypeId === fc.object_type_id ? fc.color : 'default'"
            style="cursor:pointer"
            @click="toggleFacet(fc.object_type_id)"
          >
            {{ fc.display_name }}: {{ fc.cnt }}
          </a-tag>
        </div>
      </div>
    </div>

    <!-- 2. 可配置可视化探索面板（支持柱状/折线/饼图/热力图 + 点击联动筛选） -->
    <div class="chart-card" v-show="viewMode === 'split' || viewMode === 'chart'">
      <div class="card-hd">
        <a-space>
          <strong>可视化图表探索（点击数据项自动联动筛选）</strong>
          <a-radio-group v-model:value="chartCfg.chartType" size="small" @change="loadChart">
            <a-radio-button value="bar">柱状图</a-radio-button>
            <a-radio-button value="line">折线图</a-radio-button>
            <a-radio-button value="pie">饼图</a-radio-button>
            <a-radio-button value="heatmap">热力图</a-radio-button>
          </a-radio-group>
        </a-space>
        <a-space>
          <span class="muted">维度:</span>
          <a-select v-model:value="chartCfg.dimField" size="small" style="width: 130px" @change="loadChart">
            <a-select-option value="_type_name">对象类型</a-select-option>
            <a-select-option value="_category">对象类别</a-select-option>
            <a-select-option v-for="f in availableFields" :key="f" :value="f">{{ f }}</a-select-option>
          </a-select>
          <template v-if="chartCfg.chartType === 'heatmap'">
            <span class="muted">Y维度:</span>
            <a-select v-model:value="chartCfg.dimField2" size="small" style="width: 120px" @change="loadChart">
              <a-select-option value="_category">对象类别</a-select-option>
              <a-select-option value="_type_name">对象类型</a-select-option>
              <a-select-option v-for="f in availableFields" :key="f" :value="f">{{ f }}</a-select-option>
            </a-select>
          </template>
          <span class="muted">指标:</span>
          <a-select v-model:value="chartCfg.aggOp" size="small" style="width: 85px" @change="loadChart">
            <a-select-option value="COUNT">计数</a-select-option>
            <a-select-option value="SUM">求和</a-select-option>
            <a-select-option value="AVG">均值</a-select-option>
            <a-select-option value="MAX">最大</a-select-option>
            <a-select-option value="MIN">最小</a-select-option>
          </a-select>
          <a-select v-if="chartCfg.aggOp !== 'COUNT'" v-model:value="chartCfg.metricField" size="small" style="width: 120px" placeholder="数值属性" @change="loadChart">
            <a-select-option v-for="f in availableFields" :key="f" :value="f">{{ f }}</a-select-option>
          </a-select>
        </a-space>
      </div>
      <div ref="chartRef" class="echart-box" :style="{ height: viewMode === 'chart' ? '440px' : '240px' }"></div>
    </div>

    <!-- 3. 明细表格视图（支持字段配置、排序与一键打开全息档案） -->
    <div class="table-card" v-show="viewMode === 'split' || viewMode === 'table'">
      <div class="card-hd">
        <span>命中对象列表 (共 <strong class="tabular-nums">{{ total }}</strong> 条)</span>
        <a-space>
          <span class="muted">排序:</span>
          <a-select v-model:value="query.sortField" size="small" style="width: 125px" allow-clear placeholder="默认排序" @change="runExplore">
            <a-select-option value="updated_at">更新时间</a-select-option>
            <a-select-option value="title">标题</a-select-option>
            <a-select-option v-for="f in availableFields" :key="f" :value="f">{{ f }}</a-select-option>
          </a-select>
          <a-select v-model:value="query.sortDir" size="small" style="width: 80px" @change="runExplore">
            <a-select-option value="DESC">降序</a-select-option>
            <a-select-option value="ASC">升序</a-select-option>
          </a-select>
          <a-popover trigger="click" title="配置展示属性列">
            <template #content>
              <a-checkbox-group v-model:value="selectedTableFields" :options="availableFields" style="display:flex;flex-direction:column;gap:4px;max-height:220px;overflow:auto" />
            </template>
            <a-button size="small">字段配置</a-button>
          </a-popover>
        </a-space>
      </div>

      <a-table :dataSource="records" :columns="tableColumns" rowKey="id" size="small" :pagination="{ pageSize: 10 }">
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'type'">
            <a-tag :color="record.color">{{ record.type_name }}</a-tag>
          </template>
          <template v-if="column.key === 'title'">
            <a style="font-weight:500" @click="openProfile(record.id)">{{ record.title }}</a>
          </template>
          <template v-if="column.key === 'tags'">
            <a-tag v-for="t in record.tags || []" :key="t" color="blue">{{ t }}</a-tag>
          </template>
          <template v-if="column.key === 'action'">
            <a-button type="link" size="small" @click="openProfile(record.id)">全息档案</a-button>
          </template>
          <template v-else-if="column.propKey">
            <span>{{ record.props?.[column.propKey] ?? '-' }}</span>
          </template>
        </template>
      </a-table>
    </div>

    <!-- 添加动态过滤条件弹窗 -->
    <a-modal v-model:open="filterModalVisible" title="添加多层级动态过滤条件" @ok="addFilter">
      <a-form layout="vertical">
        <a-form-item label="属性字段">
          <a-select v-model:value="newFilter.field" show-search>
            <a-select-option value="_type_name">对象类型</a-select-option>
            <a-select-option value="_category">对象类别</a-select-option>
            <a-select-option value="title">显示名称</a-select-option>
            <a-select-option v-for="f in availableFields" :key="f" :value="f">{{ f }}</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="运算符">
          <a-select v-model:value="newFilter.op">
            <a-select-option value="eq">等于 (=)</a-select-option>
            <a-select-option value="ne">不等于 (!=)</a-select-option>
            <a-select-option value="contains">模糊包含</a-select-option>
            <a-select-option value="gte">大于等于 (&gt;=)</a-select-option>
            <a-select-option value="lte">小于等于 (&lt;=)</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="过滤值">
          <a-input v-model:value="newFilter.value" />
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 5. 共享可编辑目标全息档案抽屉（与 3.5 统一） -->
    <HolographicProfileDrawer
      v-model:open="profileVisible"
      :ontology-id="currentOntId"
      :instance-id="profileInstanceId"
      @updated="runExplore"
      @select-target="(id: number) => { profileInstanceId = id }"
    />
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { message } from 'ant-design-vue'
import * as echarts from 'echarts'
import http from '../api/http'
import HolographicProfileDrawer from '../components/HolographicProfileDrawer.vue'

const ontologies = ref<any[]>([])
const currentOntId = ref<number>()
const groups = ref<any[]>([])
const objectTypes = ref<any[]>([])
const linkTypes = ref<any[]>([])

const viewMode = ref<'split' | 'chart' | 'table'>('split')
const query = reactive<any>({ keyword: '', groupId: undefined, objectTypeId: undefined, linkTypeId: undefined, sortField: undefined, sortDir: 'DESC' })
const dynamicFilters = ref<Array<{ field: string; op: string; value: string }>>([])

const total = ref(0)
const facets = ref<any[]>([])
const availableFields = ref<string[]>([])
const selectedTableFields = ref<string[]>([])
const records = ref<any[]>([])

const chartRef = ref<HTMLElement | null>(null)
let chartInst: echarts.ECharts | null = null
const chartCfg = reactive({ chartType: 'bar', dimField: '_type_name', dimField2: '_category', aggOp: 'COUNT', metricField: '' })

const filterModalVisible = ref(false)
const newFilter = reactive({ field: '_type_name', op: 'eq', value: '' })

const profileVisible = ref(false)
const profileInstanceId = ref<number>()

const tableColumns = computed(() => {
  const cols: any[] = [
    { title: '对象类型', key: 'type', width: 110 },
    { title: '主键', dataIndex: 'pk_value', width: 130 },
    { title: '显示名称', key: 'title', width: 180 }
  ]
  for (const f of selectedTableFields.value.slice(0, 6)) {
    cols.push({ title: f, key: 'p-' + f, propKey: f, ellipsis: true })
  }
  cols.push({ title: '标签', key: 'tags', width: 140 })
  cols.push({ title: '操作', key: 'action', width: 90 })
  return cols
})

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
  const mRes = await http.get(`/ontology/ontologies/${currentOntId.value}/model`)
  const m = mRes || {}
  groups.value = m.groups || []
  objectTypes.value = m.objectTypes || []
  linkTypes.value = m.linkTypes || []
  dynamicFilters.value = []
  await runExplore()
}

async function runExplore() {
  if (!currentOntId.value) return
  const payload = { ...query, filters: dynamicFilters.value, page: 1, pageSize: 100 }
  const res = await http.post(`/explore/${currentOntId.value}/search`, payload)
  const d = res || {}
  total.value = d.total || 0
  facets.value = d.facets || []
  availableFields.value = d.availableFields || []
  if (selectedTableFields.value.length === 0 && availableFields.value.length > 0) {
    selectedTableFields.value = availableFields.value.slice(0, 4)
  }
  records.value = d.records || []
  await loadChart()
}

async function loadChart() {
  if (!currentOntId.value) return
  const payload = { ...query, filters: dynamicFilters.value, ...chartCfg }
  const res = await http.post(`/explore/${currentOntId.value}/chart`, payload)
  const d = res || {}
  await nextTick()
  renderEChart(d)
}

function renderEChart(d: any) {
  if (!chartRef.value) return
  if (!chartInst) {
    chartInst = echarts.init(chartRef.value)
    chartInst.on('click', (params: any) => {
      if (chartCfg.chartType === 'heatmap' && Array.isArray(params.value)) {
        const xVal = d.xAxis?.[params.value[0]]
        if (xVal) addLinkedFilter(chartCfg.dimField, xVal)
      } else if (params.name) {
        addLinkedFilter(chartCfg.dimField, params.name)
      }
    })
  }
  chartInst.clear()

  if (d.chartType === 'heatmap') {
    chartInst.setOption({
      tooltip: { position: 'top' },
      grid: { top: 20, bottom: 40, left: 90, right: 20 },
      xAxis: { type: 'category', data: d.xAxis || [] },
      yAxis: { type: 'category', data: d.yAxis || [] },
      visualMap: { min: 0, max: Math.max(5, ...(d.matrix || []).map((m: any) => m[2] || 0)), calculable: true, orient: 'horizontal', left: 'center', bottom: 0 },
      series: [{ type: 'heatmap', data: d.matrix || [], label: { show: true } }]
    })
    return
  }

  const items = d.items || []
  if (d.chartType === 'pie') {
    chartInst.setOption({
      tooltip: { trigger: 'item' },
      series: [{ type: 'pie', radius: ['38%', '70%'], data: items }]
    })
  } else {
    chartInst.setOption({
      tooltip: { trigger: 'axis' },
      grid: { top: 24, bottom: 32, left: 55, right: 24 },
      xAxis: { type: 'category', data: items.map((x: any) => x.name) },
      yAxis: { type: 'value' },
      series: [{
        type: d.chartType === 'line' ? 'line' : 'bar',
        smooth: true,
        itemStyle: { color: '#0F4C81', borderRadius: [4, 4, 0, 0] },
        data: items.map((x: any) => x.value)
      }]
    })
  }
  chartInst.resize()
}

function addLinkedFilter(field: string, value: string) {
  const exists = dynamicFilters.value.some(f => f.field === field && f.value === value)
  if (!exists) {
    dynamicFilters.value.push({ field, op: 'eq', value })
    message.info(`图表联动已追加筛选: ${field} = ${value}`)
    runExplore()
  }
}

function addFilter() {
  if (!newFilter.field) return
  dynamicFilters.value.push({ ...newFilter })
  filterModalVisible.value = false
  runExplore()
}

function removeFilter(idx: number) {
  dynamicFilters.value.splice(idx, 1)
  runExplore()
}

function clearFilters() {
  dynamicFilters.value = []
  runExplore()
}

function toggleFacet(otId: number) {
  query.objectTypeId = query.objectTypeId === otId ? undefined : otId
  runExplore()
}

function openProfile(instanceId: number) {
  profileInstanceId.value = instanceId
  profileVisible.value = true
}

onMounted(init)
onBeforeUnmount(() => { chartInst?.dispose(); chartInst = null })
</script>

<style scoped>
.explore-page { display: flex; flex-direction: column; gap: 12px; }
.search-bar { background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 12px 16px; display: flex; flex-direction: column; gap: 10px; }
.sb-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.filter-strip { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; padding-top: 6px; border-top: 1px dashed #E2E8F0; }
.facet-chips { margin-left: auto; display: flex; gap: 4px; flex-wrap: wrap; }
.chart-card, .table-card { background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 12px 16px; }
.card-hd { display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px; flex-wrap: wrap; gap: 8px; }
.echart-box { width: 100%; }
.muted { color: #64748B; font-size: 12px; }
.tabular-nums { font-variant-numeric: tabular-nums; }
.prop-edit-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; }
.prop-edit-row { display: flex; gap: 8px; margin-bottom: 6px; }
.rel-sec { margin-bottom: 12px; }
.rel-hd { font-weight: 600; font-size: 13px; color: #334155; margin-bottom: 4px; }
</style>
