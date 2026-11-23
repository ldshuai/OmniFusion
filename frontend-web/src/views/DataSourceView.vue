<template>
  <div>
    <!-- 顶部 KPI 汇总带 -->
    <div class="kpi-strip">
      <div class="kpi-tile">
        <span class="kpi-tile-label">已纳管数据源</span>
        <span class="kpi-tile-value">{{ list.length }}</span>
        <span class="kpi-tile-sub">覆盖关系型、数仓与检索引擎</span>
      </div>
      <div class="kpi-tile">
        <span class="kpi-tile-label">已接入引擎类型</span>
        <span class="kpi-tile-value">{{ uniqueTypeCount }}</span>
        <span class="kpi-tile-sub">支持 PG / MySQL / Oracle / 达梦 / Hive / Iceberg / ES</span>
      </div>
      <div class="kpi-tile">
        <span class="kpi-tile-label">连接密码加密</span>
        <span class="kpi-tile-value" style="color: var(--status-ok)">SM4</span>
        <span class="kpi-tile-sub">全量凭据国密对称加密落库</span>
      </div>
      <div class="kpi-tile">
        <span class="kpi-tile-label">最近连通性检测</span>
        <span class="kpi-tile-value" :style="{ color: lastLatency ? 'var(--brand-primary)' : 'var(--text-muted)' }">
          {{ lastLatency ? `${lastLatency} ms` : '待检测' }}
        </span>
        <span class="kpi-tile-sub">点击下方「测试连接」实时探测延迟</span>
      </div>
    </div>

    <!-- 主列表工作面 -->
    <div class="page-card">
      <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; flex-wrap: wrap; gap: 10px">
        <a-space>
          <a-button type="primary" @click="openModal()">新增数据源</a-button>
          <a-button @click="loadList">刷新列表</a-button>
        </a-space>
        <a-input-search v-model:value="keyword" placeholder="按名称或主机地址筛选..." style="width: 260px" allowClear />
      </div>

      <a-table :dataSource="filteredList" :columns="columns" rowKey="id" :loading="loading" :pagination="false">
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'name'">
            <div style="font-weight: 600; color: var(--text-primary)">{{ record.name }}</div>
          </template>
          <template v-else-if="column.key === 'ds_type'">
            <a-tag :color="typeColor(record.ds_type)" style="font-weight: 600; margin: 0">{{ record.ds_type }}</a-tag>
          </template>
          <template v-else-if="column.key === 'endpoint'">
            <code style="font-size: 12px; color: var(--text-secondary); background: var(--bg-subtle); padding: 2px 6px; border-radius: 4px">
              {{ record.host }}:{{ record.port }}/{{ record.database_name || '-' }}
            </code>
          </template>
          <template v-else-if="column.key === 'conn_status'">
            <a-tag v-if="testResults[record.id]?.success === true" color="green">
              在线 {{ testResults[record.id].latencyMs }}ms
            </a-tag>
            <a-tag v-else-if="testResults[record.id]?.success === false" color="red">连接失败</a-tag>
            <span v-else style="color: var(--text-muted); font-size: 12px">未探测</span>
          </template>
          <template v-else-if="column.key === 'actions'">
            <a-space :size="6">
              <a-button size="small" @click="testConn(record.id)">测试连接</a-button>
              <a-button size="small" type="primary" ghost @click="openExplorer(record)">浏览与统计</a-button>
              <a-button size="small" @click="openModal(record)">编辑</a-button>
              <a-popconfirm title="确认删除该数据源？" @confirm="removeDs(record.id)">
                <a-button size="small" danger>删除</a-button>
              </a-popconfirm>
            </a-space>
          </template>
        </template>
      </a-table>
    </div>

    <!-- 新增/编辑数据源弹窗 -->
    <a-modal v-model:open="modalOpen" :title="editId ? '编辑数据源' : '新增数据源'" @ok="saveDs" okText="保存配置" :confirmLoading="saving" width="560px">
      <a-form :model="form" layout="vertical">
        <a-row :gutter="12">
          <a-col :span="14">
            <a-form-item label="数据源名称" required>
              <a-input v-model:value="form.name" placeholder="例如：业务主库 PostgreSQL" />
            </a-form-item>
          </a-col>
          <a-col :span="10">
            <a-form-item label="数据源类型" required>
              <a-select v-model:value="form.dsType" @change="onTypeChange">
                <a-select-option value="POSTGRESQL">PostgreSQL</a-select-option>
                <a-select-option value="MYSQL">MySQL</a-select-option>
                <a-select-option value="ORACLE">Oracle</a-select-option>
                <a-select-option value="DAMENG">达梦 (DM8)</a-select-option>
                <a-select-option value="HIVE">Apache Hive</a-select-option>
                <a-select-option value="ICEBERG">Apache Iceberg</a-select-option>
                <a-select-option value="TRINO">Trino</a-select-option>
                <a-select-option value="ES">Elasticsearch</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>
        <a-row :gutter="12">
          <a-col :span="16">
            <a-form-item label="主机地址" required>
              <a-input v-model:value="form.host" placeholder="postgres 或 127.0.0.1" />
            </a-form-item>
          </a-col>
          <a-col :span="8">
            <a-form-item label="端口">
              <a-input-number v-model:value="form.port" style="width: 100%" />
            </a-form-item>
          </a-col>
        </a-row>
        <a-form-item label="数据库 / 索引库名">
          <a-input v-model:value="form.databaseName" placeholder="datacollect" />
        </a-form-item>
        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="用户名">
              <a-input v-model:value="form.username" />
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="密码（SM4加密存储）">
              <a-input-password v-model:value="form.password" :placeholder="editId ? '留空表示不修改' : ''" />
            </a-form-item>
          </a-col>
        </a-row>
        <a-button @click="testAdhoc" :loading="testing">探测当前连接</a-button>
      </a-form>
    </a-modal>

    <!-- 数据浏览、过滤与统计抽屉 -->
    <a-drawer v-model:open="explorerOpen" :title="`数据浏览与统计 — ${currentDs?.name || ''}`" width="84%">
      <a-row :gutter="16">
        <a-col :span="5">
          <div style="font-weight: 600; font-size: 13px; margin-bottom: 8px; color: var(--text-primary)">数据表列表 ({{ tables.length }})</div>
          <a-input-search v-model:value="tableSearch" placeholder="过滤表名..." size="small" style="margin-bottom: 8px" allowClear />
          <a-list size="small" bordered :data-source="filteredTables" style="max-height: 70vh; overflow: auto">
            <template #renderItem="{ item }">
              <a-list-item
                :style="{
                  cursor: 'pointer',
                  fontFamily: 'var(--font-mono)',
                  fontSize: '12px',
                  background: selectedTable === item ? 'var(--brand-soft)' : 'transparent',
                  color: selectedTable === item ? 'var(--brand-primary)' : 'var(--text-primary)',
                  fontWeight: selectedTable === item ? 600 : 400
                }"
                @click="selectTable(item)"
              >
                {{ item }}
              </a-list-item>
            </template>
          </a-list>
        </a-col>
        <a-col :span="19">
          <a-tabs v-model:activeKey="explorerTab" v-if="selectedTable">
            <a-tab-pane key="data" tab="数据查询与条件过滤">
              <a-space style="margin-bottom: 12px" wrap>
                <a-select v-model:value="filter.column" placeholder="选择过滤字段" style="width: 160px" allowClear>
                  <a-select-option v-for="c in tableSchema" :key="c.name" :value="c.name">{{ c.name }}</a-select-option>
                </a-select>
                <a-select v-model:value="filter.op" style="width: 110px">
                  <a-select-option value="LIKE">包含</a-select-option>
                  <a-select-option value="EQ">等于</a-select-option>
                  <a-select-option value="NE">不等于</a-select-option>
                  <a-select-option value="GT">大于</a-select-option>
                  <a-select-option value="LT">小于</a-select-option>
                </a-select>
                <a-input v-model:value="filter.value" placeholder="输入过滤值" style="width: 200px" @pressEnter="queryData(1)" />
                <a-button type="primary" @click="queryData(1)">执行查询</a-button>
              </a-space>
              <a-table
                :dataSource="queryRows"
                :columns="dynamicColumns"
                size="small"
                :scroll="{ x: 'max-content' }"
                :pagination="{ current: page, pageSize: 20, total: totalRows, onChange: queryData }"
              />
            </a-tab-pane>
            <a-tab-pane key="stats" tab="字段级统计">
              <div class="kpi-strip" style="grid-template-columns: repeat(3, 1fr)" v-if="statsData">
                <div class="kpi-tile"><span class="kpi-tile-label">总记录数</span><span class="kpi-tile-value">{{ statsData.rowCount }}</span></div>
                <div class="kpi-tile"><span class="kpi-tile-label">字段总数</span><span class="kpi-tile-value">{{ statsData.columnCount }}</span></div>
                <div class="kpi-tile"><span class="kpi-tile-label">当前数据表</span><span class="kpi-tile-value mono-text" style="font-size: 16px">{{ statsData.tableName }}</span></div>
              </div>
              <a-table :dataSource="statsData?.columns || []" :columns="statsColumns" size="small" :pagination="false" />
            </a-tab-pane>
          </a-tabs>
          <a-empty v-else description="请从左侧列表选择一张数据表开始浏览" style="margin-top: 80px" />
        </a-col>
      </a-row>
    </a-drawer>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { message } from 'ant-design-vue'
import http from '../api/http'

const list = ref<any[]>([])
const loading = ref(false)
const keyword = ref('')
const modalOpen = ref(false)
const saving = ref(false)
const testing = ref(false)
const editId = ref<number | null>(null)
const testResults = reactive<Record<number, any>>({})
const lastLatency = ref<number | null>(null)

const form = reactive({
  name: '', dsType: 'POSTGRESQL', host: 'postgres', port: 5432,
  databaseName: 'datacollect', username: 'dcadmin', password: ''
})

const filteredList = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return list.value
  return list.value.filter((d) => d.name?.toLowerCase().includes(kw) || d.host?.toLowerCase().includes(kw) || d.ds_type?.toLowerCase().includes(kw))
})

const uniqueTypeCount = computed(() => new Set(list.value.map((d) => d.ds_type)).size)

const typeColor = (t: string) => ({
  POSTGRESQL: 'blue', MYSQL: 'cyan', ORACLE: 'red', DAMENG: 'volcano', HIVE: 'gold', ICEBERG: 'purple', ES: 'green'
}[t] || 'default')

const columns = [
  { title: 'ID', dataIndex: 'id', width: 65 },
  { title: '数据源名称', key: 'name' },
  { title: '类型', key: 'ds_type', width: 130 },
  { title: '连接端点', key: 'endpoint' },
  { title: '用户名', dataIndex: 'username', width: 110 },
  { title: '连通状态', key: 'conn_status', width: 120 },
  { title: '操作', key: 'actions', width: 310 }
]

const statsColumns = [
  { title: '字段名', dataIndex: 'column' },
  { title: '类型', dataIndex: 'type' },
  { title: '缺失(空值)数', dataIndex: 'nullCount' },
  { title: '去重值数', dataIndex: 'distinctCount' },
  { title: '最小值', dataIndex: 'min' },
  { title: '最大值', dataIndex: 'max' },
  { title: '平均值', dataIndex: 'avg' }
]

const defaultPorts: Record<string, number> = {
  POSTGRESQL: 5432, MYSQL: 3306, ORACLE: 1521, DAMENG: 5236, HIVE: 10000, ICEBERG: 8080, TRINO: 8080, ES: 9200
}

const onTypeChange = (val: string) => { form.port = defaultPorts[val] || 5432 }

const loadList = async () => {
  loading.value = true
  try { list.value = (await http.get('/datasources')) as any } finally { loading.value = false }
}

const openModal = (rec?: any) => {
  if (rec) {
    editId.value = rec.id
    Object.assign(form, {
      name: rec.name, dsType: rec.ds_type, host: rec.host, port: rec.port,
      databaseName: rec.database_name, username: rec.username, password: ''
    })
  } else {
    editId.value = null
    Object.assign(form, { name: '', dsType: 'POSTGRESQL', host: 'postgres', port: 5432, databaseName: '', username: '', password: '' })
  }
  modalOpen.value = true
}

const saveDs = async () => {
  saving.value = true
  try {
    if (editId.value) { await http.put(`/datasources/${editId.value}`, form); message.success('数据源已更新') }
    else { await http.post('/datasources', form); message.success('数据源已创建') }
    modalOpen.value = false
    loadList()
  } finally { saving.value = false }
}

const removeDs = async (id: number) => {
  await http.delete(`/datasources/${id}`)
  message.success('数据源已删除')
  loadList()
}

const testConn = async (id: number) => {
  const res: any = await http.post(`/datasources/${id}/test`)
  testResults[id] = res
  if (res.success) {
    lastLatency.value = res.latencyMs
    message.success(`连接成功：${res.productName} ${res.productVersion} (${res.latencyMs}ms)`)
  } else {
    message.error(`连接失败：${res.message}`)
  }
}

const testAdhoc = async () => {
  testing.value = true
  try {
    const res: any = await http.post('/datasources/test-adhoc', form)
    if (res.success) message.success(`连接成功：${res.productName} (${res.latencyMs}ms)`)
    else message.error(`连接失败：${res.message}`)
  } finally { testing.value = false }
}

// Explorer
const explorerOpen = ref(false)
const explorerTab = ref('data')
const currentDs = ref<any>(null)
const tables = ref<string[]>([])
const tableSearch = ref('')
const selectedTable = ref('')
const tableSchema = ref<any[]>([])
const queryRows = ref<any[]>([])
const totalRows = ref(0)
const page = ref(1)
const statsData = ref<any>(null)
const filter = reactive({ column: undefined as string | undefined, op: 'LIKE', value: '' })

const filteredTables = computed(() => {
  const kw = tableSearch.value.trim().toLowerCase()
  return kw ? tables.value.filter((t) => t.toLowerCase().includes(kw)) : tables.value
})

const dynamicColumns = computed(() =>
  tableSchema.value.map((c) => ({ title: c.name, dataIndex: c.name, ellipsis: true, width: 150 }))
)

const openExplorer = async (rec: any) => {
  currentDs.value = rec
  selectedTable.value = ''
  tableSearch.value = ''
  explorerOpen.value = true
  tables.value = (await http.get(`/datasources/${rec.id}/tables`)) as any
}

const selectTable = async (tbl: string) => {
  selectedTable.value = tbl
  filter.column = undefined
  filter.value = ''
  tableSchema.value = (await http.get(`/datasources/${currentDs.value.id}/tables/${tbl}/schema`)) as any
  await queryData(1)
  statsData.value = await http.get(`/datasources/${currentDs.value.id}/tables/${tbl}/stats`)
}

const queryData = async (p = 1) => {
  page.value = p
  const res: any = await http.post(`/datasources/${currentDs.value.id}/query`, {
    tableName: selectedTable.value,
    filterColumn: filter.column,
    filterOp: filter.op,
    filterValue: filter.value,
    page: p,
    size: 20
  })
  queryRows.value = res.records || []
  totalRows.value = res.total || 0
}

onMounted(loadList)
</script>
