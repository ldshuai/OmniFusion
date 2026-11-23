<template>
  <div class="page-card" style="min-height: calc(100vh - 96px)">
    <a-tabs v-model:activeKey="activeTab" @change="onTabChange">
      <!-- ==================== Tab 1: 数据门户 ==================== -->
      <a-tab-pane key="portal" tab="数据门户">
        <div style="margin-bottom: 16px; display: flex; flex-direction: column; gap: 10px">
          <a-space>
            <a-input-search v-model:value="portalKw" placeholder="按产品名称或描述搜索..." style="width: 320px" @search="loadPortalProducts" allowClear />
            <a-button @click="resetPortalFilter">重置筛选</a-button>
          </a-space>
          <div style="display: flex; flex-wrap: wrap; gap: 8px; align-items: center">
            <span style="font-size: 12px; color: #595959; font-weight: 600">多维标签筛选：</span>
            <a-checkable-tag
              v-for="t in tags"
              :key="t.id"
              :checked="selectedTagIds.includes(t.id)"
              @change="(checked: boolean) => toggleTag(t.id, checked)"
            >
              [{{ dimLabel(t.dimension) }}] {{ t.name }}
            </a-checkable-tag>
          </div>
        </div>

        <a-row :gutter="[16, 16]">
          <a-col :span="8" v-for="p in portalProducts" :key="p.id">
            <a-card hoverable size="small" :title="p.name">
              <template #extra>
                <a-tag :color="deliveryColor(p.delivery_type)">{{ p.delivery_type }}</a-tag>
              </template>
              <div style="color: #595959; font-size: 13px; min-height: 44px; margin-bottom: 10px">{{ p.description }}</div>
              <div style="margin-bottom: 12px">
                <a-tag v-for="t in p.tags || []" :key="t.id" color="blue" style="margin-bottom: 4px">{{ t.name }}</a-tag>
              </div>
              <a-space>
                <a-button v-if="p.delivery_type === 'API' || p.delivery_type === 'QUERY'" size="small" type="primary" @click="openApiTester(p)">在线调试 / 查询</a-button>
                <a-button v-if="p.delivery_type === 'DOWNLOAD'" size="small" type="primary" @click="downloadProduct(p.id)">一键下载 CSV</a-button>
                <a-button v-if="p.delivery_type === 'PUSH'" size="small" type="primary" @click="triggerPush(p.id)">立即触发推送</a-button>
              </a-space>
            </a-card>
          </a-col>
        </a-row>
        <a-empty v-if="!portalProducts.length" description="没有匹配当前筛选条件的数据产品" style="margin-top: 40px" />
      </a-tab-pane>

      <!-- ==================== Tab 2: 统一数据资源管理 ==================== -->
      <a-tab-pane key="resources" tab="数据资源管理">
        <div style="margin-bottom: 12px">
          <a-button type="primary" @click="resModalOpen = true">注册数据资源</a-button>
        </div>
        <a-table :dataSource="resources" :columns="resCols" rowKey="id" size="small" :pagination="false">
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'resource_type'">
              <a-tag color="geekblue">{{ record.resource_type }}</a-tag>
            </template>
            <template v-else-if="column.key === 'actions'">
              <a-space>
                <a-button size="small" type="primary" ghost @click="openResourcePreview(record)">样例预览 & 字段统计</a-button>
                <a-popconfirm title="确认删除该资源？" @confirm="deleteResource(record.id)">
                  <a-button size="small" danger>删除</a-button>
                </a-popconfirm>
              </a-space>
            </template>
          </template>
        </a-table>
      </a-tab-pane>

      <!-- ==================== Tab 3: 数据服务封装与产品/标签开发 ==================== -->
      <a-tab-pane key="develop" tab="服务封装与产品开发">
        <a-row :gutter="16">
          <a-col :span="14">
            <div style="display: flex; justify-content: space-between; margin-bottom: 10px">
              <span style="font-weight: 600">标准化数据服务 API</span>
              <a-button type="primary" size="small" @click="apiModalOpen = true">封装新 API 服务</a-button>
            </div>
            <a-table :dataSource="apis" :columns="apiCols" rowKey="id" size="small" :pagination="false">
              <template #bodyCell="{ column, record }">
                <template v-if="column.key === 'endpoint'">
                  <code>/open-api/{{ record.service_code }}</code>
                </template>
                <template v-else-if="column.key === 'actions'">
                  <a-space>
                    <a-button size="small" @click="testSingleApi(record.service_code)">测试调用</a-button>
                    <a-upload :customRequest="(opt: any) => uploadApiDoc(record.id, opt)" :showUploadList="false">
                      <a-button size="small">上传文档</a-button>
                    </a-upload>
                  </a-space>
                </template>
              </template>
            </a-table>
          </a-col>
          <a-col :span="10">
            <div style="display: flex; justify-content: space-between; margin-bottom: 10px">
              <span style="font-weight: 600">多维标签体系管理</span>
              <a-space>
                <a-select v-model:value="newTag.dimension" size="small" style="width: 100px">
                  <a-select-option value="DOMAIN">业务领域</a-select-option>
                  <a-select-option value="DATA_TYPE">数据类型</a-select-option>
                  <a-select-option value="SCENE">使用场景</a-select-option>
                </a-select>
                <a-input v-model:value="newTag.name" size="small" placeholder="标签名" style="width: 110px" />
                <a-button size="small" type="primary" @click="addTag">添加</a-button>
              </a-space>
            </div>
            <div style="padding: 12px; border: 1px solid #f0f0f0; border-radius: 6px; margin-bottom: 16px">
              <a-tag v-for="t in tags" :key="t.id" closable @close="removeTag(t.id)" color="blue" style="margin-bottom: 6px">
                [{{ dimLabel(t.dimension) }}] {{ t.name }}
              </a-tag>
            </div>

            <div style="display: flex; justify-content: space-between; margin-bottom: 10px">
              <span style="font-weight: 600">数据产品发布</span>
              <a-button type="primary" size="small" @click="prodModalOpen = true">发布新数据产品</a-button>
            </div>
          </a-col>
        </a-row>
      </a-tab-pane>

      <!-- ==================== Tab 4: API 调用监控大盘 ==================== -->
      <a-tab-pane key="monitor" tab="接口调用监控">
        <div style="margin-bottom: 12px"><a-button @click="loadMonitor">刷新监控</a-button></div>
        <template v-if="monitorData">
          <a-row :gutter="16" style="margin-bottom: 16px">
            <a-col :span="6"><a-card size="small"><a-statistic title="已发布 API 数量" :value="monitorData.apiCount" /></a-card></a-col>
            <a-col :span="6"><a-card size="small"><a-statistic title="累计调用总次数" :value="monitorData.totalCalls" /></a-card></a-col>
            <a-col :span="12">
              <a-card size="small" title="按分类调用统计">
                <a-space><a-tag v-for="c in monitorData.byCategory" :key="c.category" color="blue">{{ c.category }}: {{ c.call_count }}</a-tag></a-space>
              </a-card>
            </a-col>
          </a-row>
          <a-row :gutter="16" style="margin-bottom: 16px">
            <a-col :span="12">
              <a-card size="small" title="API 调用排名 Top 10">
                <a-table :dataSource="monitorData.ranking" :columns="rankCols" size="small" :pagination="false" />
              </a-card>
            </a-col>
            <a-col :span="12">
              <a-card size="small" title="按日调用趋势">
                <a-table :dataSource="monitorData.trend" :columns="[{ title: '日期', dataIndex: 'day' }, { title: '调用次数', dataIndex: 'call_count' }]" size="small" :pagination="false" />
              </a-card>
            </a-col>
          </a-row>
          <a-card size="small" title="最近 API 调用明细">
            <a-table :dataSource="monitorData.recentLogs" :columns="callLogCols" rowKey="id" size="small" :pagination="{ pageSize: 8 }" />
          </a-card>
        </template>
      </a-tab-pane>
    </a-tabs>

    <!-- 数据资源预览与字段级统计抽屉 -->
    <a-drawer v-model:open="resPreviewOpen" :title="`数据资源预览与字段统计 - ${currentRes?.name || ''}`" width="80%">
      <a-tabs>
        <a-tab-pane key="sample" tab="样例数据预览">
          <a-table :dataSource="sampleRows" :columns="sampleCols" size="small" :pagination="{ pageSize: 10 }" :scroll="{ x: 'max-content' }" />
        </a-tab-pane>
        <a-tab-pane key="profile" tab="字段级统计 (Profiling)">
          <a-table :dataSource="profileData?.columns || []" :columns="profileCols" size="small" :pagination="false">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'topValues'">
                <a-space wrap v-if="record.topValues?.length">
                  <a-tag v-for="tv in record.topValues" :key="tv.val">{{ tv.val }} ({{ tv.cnt }})</a-tag>
                </a-space>
                <span v-else>-</span>
              </template>
            </template>
          </a-table>
        </a-tab-pane>
      </a-tabs>
    </a-drawer>

    <!-- 在线调试 Open-API 弹窗 -->
    <a-modal v-model:open="testerOpen" title="数据服务 Open-API 在线调试" :footer="null" width="760px">
      <a-space style="margin-bottom: 12px">
        <a-input v-model:value="testerCode" addon-before="/open-api/" style="width: 240px" />
        <a-input v-model:value="testerQuery" placeholder="查询参数如 region=华东&min_amount=1000" style="width: 300px" />
        <a-button type="primary" @click="runApiTester">发送请求</a-button>
      </a-space>
      <pre style="background: #0f172a; color: #e2e8f0; padding: 12px; border-radius: 6px; max-height: 360px; overflow: auto; font-size: 12px">{{ testerOutput }}</pre>
    </a-modal>

    <!-- 注册数据资源弹窗 -->
    <a-modal v-model:open="resModalOpen" title="注册平台数据资源" @ok="createResource">
      <a-form layout="vertical">
        <a-form-item label="资源名称" required><a-input v-model:value="newRes.name" /></a-form-item>
        <a-form-item label="资源类型">
          <a-select v-model:value="newRes.resourceType">
            <a-select-option value="DB_TABLE">数据库表</a-select-option>
            <a-select-option value="ETL_TABLE">整编表输出</a-select-option>
            <a-select-option value="FILE">数据文件</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="数据源"><a-select v-model:value="newRes.datasourceId"><a-select-option v-for="ds in datasources" :key="ds.id" :value="ds.id">{{ ds.name }}</a-select-option></a-select></a-form-item>
        <a-form-item label="数据表名"><a-input v-model:value="newRes.tableName" placeholder="例如: etl_demo_region_summary" /></a-form-item>
      </a-form>
    </a-modal>

    <!-- 封装 API 服务弹窗 -->
    <a-modal v-model:open="apiModalOpen" title="封装标准化数据服务 API" @ok="createApi">
      <a-form layout="vertical">
        <a-form-item label="服务编码 (URL标识)" required><a-input v-model:value="newApi.serviceCode" placeholder="例如: region_summary_api" /></a-form-item>
        <a-form-item label="服务名称" required><a-input v-model:value="newApi.name" /></a-form-item>
        <a-form-item label="服务分类"><a-input v-model:value="newApi.category" /></a-form-item>
        <a-form-item label="关联数据资源" required>
          <a-select v-model:value="newApi.resourceId"><a-select-option v-for="r in resources" :key="r.id" :value="r.id">{{ r.name }} ({{ r.table_name }})</a-select-option></a-select>
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 发布数据产品弹窗 -->
    <a-modal v-model:open="prodModalOpen" title="组合发布数据产品" @ok="createProduct">
      <a-form layout="vertical">
        <a-form-item label="产品名称" required><a-input v-model:value="newProd.name" /></a-form-item>
        <a-form-item label="产品描述"><a-textarea v-model:value="newProd.description" :rows="2" /></a-form-item>
        <a-form-item label="交付类型">
          <a-select v-model:value="newProd.deliveryType">
            <a-select-option value="API">API 服务</a-select-option>
            <a-select-option value="QUERY">数据查询</a-select-option>
            <a-select-option value="DOWNLOAD">文件下载</a-select-option>
            <a-select-option value="PUSH">数据推送</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="组合数据服务">
          <a-select v-model:value="newProd.serviceIds" mode="multiple"><a-select-option v-for="a in apis" :key="a.id" :value="a.id">{{ a.name }}</a-select-option></a-select>
        </a-form-item>
        <a-form-item label="多维标签">
          <a-select v-model:value="newProd.tagIds" mode="multiple"><a-select-option v-for="t in tags" :key="t.id" :value="t.id">{{ t.name }}</a-select-option></a-select>
        </a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { message } from 'ant-design-vue'
import http from '../api/http'

const activeTab = ref('portal')
const portalKw = ref('')
const selectedTagIds = ref<number[]>([])
const tags = ref<any[]>([])
const portalProducts = ref<any[]>([])
const resources = ref<any[]>([])
const apis = ref<any[]>([])
const datasources = ref<any[]>([])
const monitorData = ref<any>(null)

const dimLabel = (d: string) => ({ DOMAIN: '业务领域', DATA_TYPE: '数据类型', SCENE: '使用场景' }[d] || d)
const deliveryColor = (t: string) => ({ API: 'blue', DOWNLOAD: 'green', PUSH: 'purple', QUERY: 'cyan' }[t] || 'default')

const resCols = [
  { title: 'ID', dataIndex: 'id', width: 65 },
  { title: '资源名称', dataIndex: 'name' },
  { title: '类型', key: 'resource_type', width: 110 },
  { title: '关联表名', dataIndex: 'table_name' },
  { title: '操作', key: 'actions', width: 260 }
]
const apiCols = [
  { title: '服务名', dataIndex: 'name' },
  { title: '网关端点', key: 'endpoint' },
  { title: '分类', dataIndex: 'category', width: 90 },
  { title: '操作', key: 'actions', width: 190 }
]
const profileCols = [
  { title: '字段', dataIndex: 'column' },
  { title: '类型', dataIndex: 'type' },
  { title: '丢失(空值)行', dataIndex: 'nullCount' },
  { title: '最小值', dataIndex: 'min' },
  { title: '最大值', dataIndex: 'max' },
  { title: '平均值', dataIndex: 'avg' },
  { title: '非数值枚举 Top-5', key: 'topValues' }
]
const rankCols = [
  { title: '服务编码', dataIndex: 'service_code' },
  { title: '服务名称', dataIndex: 'name' },
  { title: '调用次数', dataIndex: 'call_count' },
  { title: '平均耗时(ms)', dataIndex: 'avg_latency' }
]
const callLogCols = [
  { title: '服务编码', dataIndex: 'service_code' },
  { title: '调用方', dataIndex: 'caller_key' },
  { title: '状态码', dataIndex: 'status_code' },
  { title: '耗时(ms)', dataIndex: 'latency_ms' },
  { title: '调用时间', dataIndex: 'called_at' }
]

const toggleTag = (id: number, checked: boolean) => {
  if (checked) selectedTagIds.value.push(id)
  else selectedTagIds.value = selectedTagIds.value.filter((x) => x !== id)
  loadPortalProducts()
}
const resetPortalFilter = () => {
  portalKw.value = ''
  selectedTagIds.value = []
  loadPortalProducts()
}
const loadPortalProducts = async () => {
  const params = new URLSearchParams({ onlyPublished: 'true' })
  if (portalKw.value) params.set('keyword', portalKw.value)
  selectedTagIds.value.forEach((id) => params.append('tagIds', String(id)))
  portalProducts.value = (await http.get(`/service/products?${params.toString()}`)) as any
}

const loadBase = async () => {
  const [tg, rs, ap, ds] = await Promise.all([
    http.get('/service/tags'),
    http.get('/service/resources'),
    http.get('/service/apis'),
    http.get('/datasources')
  ])
  tags.value = tg as any
  resources.value = rs as any
  apis.value = ap as any
  datasources.value = ds as any
}

// Resource preview & profiling
const resPreviewOpen = ref(false)
const currentRes = ref<any>(null)
const sampleRows = ref<any[]>([])
const profileData = ref<any>(null)
const sampleCols = computed(() =>
  sampleRows.value.length ? Object.keys(sampleRows.value[0]).map((k) => ({ title: k, dataIndex: k, ellipsis: true, width: 140 })) : []
)
const openResourcePreview = async (rec: any) => {
  currentRes.value = rec
  resPreviewOpen.value = true
  const [pv, pf]: any = await Promise.all([
    http.post(`/service/resources/${rec.id}/preview`, { tableName: rec.table_name, page: 1, size: 20 }),
    http.get(`/service/resources/${rec.id}/profile`)
  ])
  sampleRows.value = pv.records || []
  profileData.value = pf
}

const resModalOpen = ref(false)
const newRes = reactive({ name: '', resourceType: 'DB_TABLE', datasourceId: 1, tableName: '' })
const createResource = async () => {
  await http.post('/service/resources', newRes)
  message.success('数据资源已注册')
  resModalOpen.value = false
  loadBase()
}
const deleteResource = async (id: number) => {
  await http.delete(`/service/resources/${id}`)
  loadBase()
}

// Service & Tag & Product
const apiModalOpen = ref(false)
const newApi = reactive({ serviceCode: '', name: '', category: '业务服务', resourceId: undefined as number | undefined, httpMethod: 'GET', reqParams: [], respFields: [] })
const createApi = async () => {
  await http.post('/service/apis', newApi)
  message.success('数据服务 API 已封装')
  apiModalOpen.value = false
  loadBase()
}
const uploadApiDoc = async (apiId: number, opt: any) => {
  const fd = new FormData()
  fd.append('file', opt.file)
  await http.post(`/service/apis/${apiId}/doc`, fd, { headers: { 'Content-Type': 'multipart/form-data' } })
  message.success('接口文档已上传')
  opt.onSuccess?.()
}

const newTag = reactive({ dimension: 'DOMAIN', name: '' })
const addTag = async () => {
  if (!newTag.name) return
  await http.post('/service/tags', newTag)
  newTag.name = ''
  loadBase()
}
const removeTag = async (id: number) => {
  await http.delete(`/service/tags/${id}`)
  loadBase()
}

const prodModalOpen = ref(false)
const newProd = reactive({ name: '', description: '', deliveryType: 'API', serviceIds: [] as number[], tagIds: [] as number[], published: true })
const createProduct = async () => {
  await http.post('/service/products', newProd)
  message.success('数据产品已发布至门户')
  prodModalOpen.value = false
  loadPortalProducts()
}

// Tester / Download / Push
const testerOpen = ref(false)
const testerCode = ref('orders_query')
const testerQuery = ref('')
const testerOutput = ref('')
const openApiTester = (prod: any) => {
  const svc = apis.value.find((a) => (prod.serviceIds || []).includes(a.id))
  testerCode.value = svc?.service_code || 'orders_query'
  testerQuery.value = ''
  testerOutput.value = ''
  testerOpen.value = true
}
const testSingleApi = (code: string) => {
  testerCode.value = code
  testerQuery.value = ''
  testerOpen.value = true
  runApiTester()
}
const runApiTester = async () => {
  const url = `/open-api/${testerCode.value}${testerQuery.value ? '?' + testerQuery.value : ''}`
  const resp = await fetch(url, { headers: { 'X-API-Key': 'portal-tester' } })
  const json = await resp.json()
  testerOutput.value = JSON.stringify(json, null, 2)
}
const downloadProduct = (id: number) => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/service/products/${id}/download?token=${encodeURIComponent(token)}`, '_blank')
}
const triggerPush = async (id: number) => {
  const res: any = await http.post(`/service/products/${id}/push`)
  message.success(`推送成功 (${res.targetType}, ${res.recordCount} 条记录)`)
}

const loadMonitor = async () => { monitorData.value = await http.get('/service/monitor') }
const onTabChange = (k: string) => { if (k === 'monitor') loadMonitor(); if (k === 'portal') loadPortalProducts() }

onMounted(async () => {
  await loadBase()
  await loadPortalProducts()
})
</script>
