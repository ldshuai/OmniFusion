<template>
  <div class="page-card" style="min-height: calc(100vh - 96px)">
    <a-tabs v-model:activeKey="activeTab" @change="onTabChange">
      <!-- ==================== Tab 1: 模板设计器 ==================== -->
      <a-tab-pane key="designer" tab="模板设计器">
        <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 14px; flex-wrap: wrap; gap: 10px">
          <a-space>
            <a-select v-model:value="currentTplId" style="width: 240px" placeholder="选择模板" @change="loadTemplate">
              <a-select-option v-for="t in templates" :key="t.id" :value="t.id">{{ t.name }}</a-select-option>
            </a-select>
            <a-button @click="newTemplate">新建</a-button>
            <a-segmented v-model:value="tplForm.mode" :options="[{ label: '手动设计模式', value: 'MANUAL' }, { label: '数据源模式', value: 'DATASOURCE' }]" />
          </a-space>
          <a-space>
            <a-button @click="exportExcel" :disabled="!currentTplId">导出 Excel 模板</a-button>
            <a-button @click="exportHtml" :disabled="!currentTplId">导出离线 HTML</a-button>
            <a-button type="primary" @click="saveTemplate" :loading="savingTpl">保存模板</a-button>
          </a-space>
        </div>

        <!-- 数据源模式一键导入表结构 -->
        <a-alert v-if="tplForm.mode === 'DATASOURCE'" type="info" style="margin-bottom: 12px">
          <template #message>
            <a-space wrap>
              <span>数据源模式：自动读取表结构生成表单框架</span>
              <a-select v-model:value="tplForm.datasourceId" style="width: 200px" size="small" placeholder="选择数据源" @change="loadDsTables">
                <a-select-option v-for="ds in datasources" :key="ds.id" :value="ds.id">{{ ds.name }}</a-select-option>
              </a-select>
              <a-select v-model:value="tplForm.targetTable" style="width: 200px" size="small" placeholder="选择表">
                <a-select-option v-for="tb in dsTables" :key="tb" :value="tb">{{ tb }}</a-select-option>
              </a-select>
              <a-button size="small" type="primary" @click="genFromDatasource">读取表结构</a-button>
            </a-space>
          </template>
        </a-alert>

        <a-row :gutter="16">
          <!-- 左：组件库 -->
          <a-col :span="5">
            <div style="background: #fafafa; border: 1px solid #f0f0f0; border-radius: 8px; padding: 12px">
              <div style="font-weight: 600; margin-bottom: 8px">基础组件</div>
              <a-row :gutter="[8, 8]" style="margin-bottom: 14px">
                <a-col :span="12" v-for="w in basicWidgets" :key="w.widget">
                  <a-button block size="small" @click="addField(w)">+ {{ w.label }}</a-button>
                </a-col>
              </a-row>
              <div style="font-weight: 600; margin-bottom: 8px">高级组件</div>
              <a-row :gutter="[8, 8]">
                <a-col :span="12" v-for="w in advWidgets" :key="w.widget">
                  <a-button block size="small" type="dashed" @click="addField(w)">+ {{ w.label }}</a-button>
                </a-col>
              </a-row>
            </div>
          </a-col>

          <!-- 中：表单画布 -->
          <a-col :span="12">
            <div style="border: 1px solid #f0f0f0; border-radius: 8px; padding: 16px; min-height: 460px">
              <a-row :gutter="12" style="margin-bottom: 14px">
                <a-col :span="12"><a-input v-model:value="tplForm.name" addon-before="模板名" /></a-col>
                <a-col :span="12"><a-input v-model:value="tplForm.targetTable" addon-before="落库表名" /></a-col>
              </a-row>
              <a-row :gutter="12">
                <a-col :span="12" v-for="(f, idx) in tplSchema.fields" :key="f.key + idx" style="margin-bottom: 12px">
                  <div
                    @click="selectedFieldIdx = idx"
                    :style="{
                      padding: '10px', borderRadius: '6px', cursor: 'pointer',
                      border: selectedFieldIdx === idx ? '1.5px solid #1677ff' : '1px solid #e8e8e8',
                      background: selectedFieldIdx === idx ? '#f0f7ff' : '#fff'
                    }"
                  >
                    <div style="display: flex; justify-content: space-between; margin-bottom: 6px; font-size: 13px">
                      <span><span v-if="f.required" style="color:#ff4d4f">* </span>{{ f.label }}</span>
                      <a-space :size="4">
                        <a-tag color="blue" style="margin:0">{{ f.widget }}</a-tag>
                        <a-button size="small" type="text" danger @click.stop="tplSchema.fields.splice(idx, 1)">删</a-button>
                      </a-space>
                    </div>
                    <a-input disabled size="small" :placeholder="`字段标识: ${f.key}`" />
                  </div>
                </a-col>
              </a-row>
            </div>
          </a-col>

          <!-- 右：字段属性与跨字段逻辑规则 -->
          <a-col :span="7">
            <div style="border: 1px solid #f0f0f0; border-radius: 8px; padding: 12px; margin-bottom: 12px">
              <div style="font-weight: 600; margin-bottom: 8px">字段属性配置</div>
              <a-form v-if="activeField" layout="vertical" size="small">
                <a-form-item label="字段标识 (Key)"><a-input v-model:value="activeField.key" /></a-form-item>
                <a-form-item label="显示标签"><a-input v-model:value="activeField.label" /></a-form-item>
                <a-form-item label="必填校验"><a-switch v-model:checked="activeField.required" /></a-form-item>
                <a-row :gutter="8" v-if="activeField.widget === 'NUMBER'">
                  <a-col :span="12"><a-form-item label="最小值"><a-input-number v-model:value="activeField.min" style="width:100%" /></a-form-item></a-col>
                  <a-col :span="12"><a-form-item label="最大值"><a-input-number v-model:value="activeField.max" style="width:100%" /></a-form-item></a-col>
                </a-row>
                <a-form-item label="正则格式(可选)"><a-input v-model:value="activeField.pattern" placeholder="例如: ^\\d{11}$" /></a-form-item>
              </a-form>
              <a-empty v-else description="点击中间字段编辑属性" :imageStyle="{ height: '36px' }" />
            </div>

            <div style="border: 1px solid #f0f0f0; border-radius: 8px; padding: 12px">
              <div style="display: flex; justify-content: space-between; margin-bottom: 8px">
                <span style="font-weight: 600">跨字段逻辑校验规则</span>
                <a-button size="small" @click="tplSchema.logicRules.push({ expr: 'end_date >= start_date', message: '结束日期不能早于开始日期' })">+ 添加</a-button>
              </div>
              <div v-for="(r, i) in tplSchema.logicRules" :key="i" style="margin-bottom: 8px; padding: 6px; background: #fafafa; border-radius: 4px">
                <a-input v-model:value="r.expr" size="small" placeholder="表达式如 end_date >= start_date" style="margin-bottom: 4px" />
                <a-input v-model:value="r.message" size="small" placeholder="错误提示" />
              </div>
            </div>
          </a-col>
        </a-row>
      </a-tab-pane>

      <!-- ==================== Tab 2: 填报任务与在线/离线填报 ==================== -->
      <a-tab-pane key="tasks" tab="填报任务与在线/离线提交">
        <div style="margin-bottom: 14px; display: flex; justify-content: space-between">
          <a-space>
            <a-button type="primary" @click="taskModalOpen = true">下发新填报任务</a-button>
            <a-button @click="loadTasks">刷新</a-button>
          </a-space>
        </div>

        <a-table :dataSource="tasks" :columns="taskCols" rowKey="id" :pagination="false">
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'actions'">
              <a-space>
                <a-button size="small" type="primary" @click="openOnlineFill(record)">在线填报</a-button>
                <a-upload :customRequest="(opt: any) => uploadOfflinePackage(record, opt)" :showUploadList="false" accept=".json">
                  <a-button size="small">上传离线数据包 (.json)</a-button>
                </a-upload>
              </a-space>
            </template>
          </template>
        </a-table>
      </a-tab-pane>

      <!-- ==================== Tab 3: 任务审核与批量导入 ==================== -->
      <a-tab-pane key="audit" tab="任务审核与批量导入">
        <a-row :gutter="16">
          <a-col :span="14">
            <div style="font-weight: 600; margin-bottom: 10px">填报记录审核列表</div>
            <a-table :dataSource="submissions" :columns="subCols" rowKey="id" size="small" :pagination="{ pageSize: 8 }">
              <template #bodyCell="{ column, record }">
                <template v-if="column.key === 'audit_status'">
                  <a-tag :color="record.audit_status === 'APPROVED' ? 'green' : record.audit_status === 'REJECTED' ? 'red' : 'orange'">{{ record.audit_status }}</a-tag>
                </template>
                <template v-else-if="column.key === 'actions'">
                  <a-space v-if="record.audit_status === 'PENDING_REVIEW'">
                    <a-button size="small" type="primary" @click="doAudit(record.id, true)">通过并入库</a-button>
                    <a-button size="small" danger @click="doAudit(record.id, false)">驳回</a-button>
                  </a-space>
                  <span v-else style="color: #8c8c8c">已审核</span>
                </template>
              </template>
            </a-table>
          </a-col>

          <a-col :span="10">
            <div style="border: 1px solid #f0f0f0; border-radius: 8px; padding: 14px; margin-bottom: 14px">
              <div style="font-weight: 600; margin-bottom: 10px">批量数据导入（分类 / 直接导入）</div>
              <a-space direction="vertical" style="width: 100%">
                <a-space>
                  <a-select v-model:value="importTplId" style="width: 210px" placeholder="选择模板">
                    <a-select-option v-for="t in templates" :key="t.id" :value="t.id">{{ t.name }}</a-select-option>
                  </a-select>
                  <a-select v-model:value="importMode" style="width: 120px">
                    <a-select-option value="CLASSIFIED">分类导入</a-select-option>
                    <a-select-option value="DIRECT">直接导入</a-select-option>
                  </a-select>
                </a-space>
                <a-upload :customRequest="doBatchImport" :showUploadList="false" accept=".csv,.xlsx,.xls">
                  <a-button type="primary" block :loading="importing">上传 Excel / CSV 文件并校验导入</a-button>
                </a-upload>
                <div v-if="lastImportResult" style="padding: 10px; background: #f8fafc; border-radius: 6px">
                  <a-progress :percent="100" :status="lastImportResult.failedRows > 0 ? 'exception' : 'success'" />
                  <div style="font-size: 12px; display: flex; justify-content: space-between; margin-top: 4px">
                    <span>总计: {{ lastImportResult.totalRows }} | 成功: {{ lastImportResult.successRows }} | 失败: {{ lastImportResult.failedRows }}</span>
                    <span>耗时: {{ lastImportResult.durationMs }} ms</span>
                  </div>
                </div>
              </a-space>
            </div>

            <div style="font-weight: 600; margin-bottom: 8px">导入历史与异常数据</div>
            <a-table :dataSource="importJobs" :columns="importJobCols" rowKey="id" size="small" :pagination="{ pageSize: 5 }">
              <template #bodyCell="{ column, record }">
                <template v-if="column.key === 'actions'">
                  <a-space>
                    <a-button size="small" @click="viewImportErrors(record.id)">查看异常({{ record.failed_rows }})</a-button>
                    <a-button size="small" @click="exportImportErrors(record.id)" :disabled="!record.failed_rows">导出Excel</a-button>
                  </a-space>
                </template>
              </template>
            </a-table>
          </a-col>
        </a-row>
      </a-tab-pane>

      <!-- ==================== Tab 4: 多周期统计分析 ==================== -->
      <a-tab-pane key="stats" tab="填报统计分析">
        <div style="margin-bottom: 16px; display: flex; justify-content: space-between; align-items: center">
          <a-segmented v-model:value="granularity" :options="[
            { label: '按日', value: 'day' }, { label: '按周', value: 'week' },
            { label: '按月', value: 'month' }, { label: '按季', value: 'quarter' }, { label: '按年', value: 'year' }
          ]" @change="loadStats" />
          <a-button @click="loadStats">刷新统计</a-button>
        </div>
        <a-row :gutter="16" style="margin-bottom: 16px" v-if="statsData">
          <a-col :span="6"><a-card size="small"><a-statistic title="累计在线/离线提交数" :value="statsData.totalSubmissions" /></a-card></a-col>
          <a-col :span="6"><a-card size="small"><a-statistic title="累计批量导入成功行" :value="statsData.totalImportedRows" /></a-card></a-col>
          <a-col :span="12">
            <a-card size="small" title="审核状态分布">
              <a-space :size="16">
                <a-tag v-for="s in statsData.statusDistribution" :key="s.status" color="blue">{{ s.status }}: {{ s.count }}</a-tag>
              </a-space>
            </a-card>
          </a-col>
        </a-row>
        <a-row :gutter="16" v-if="statsData">
          <a-col :span="12">
            <a-card size="small" :title="`填报趋势追踪 (${granularity})`">
              <a-table :dataSource="statsData.trend" :columns="[{ title: '统计周期', dataIndex: 'period' }, { title: '填报量', dataIndex: 'count' }]" size="small" :pagination="false" />
            </a-card>
          </a-col>
          <a-col :span="12">
            <a-card size="small" title="填报量排名统计">
              <a-table :dataSource="statsData.ranking" :columns="[{ title: '填报人', dataIndex: 'user_name' }, { title: '提交次数', dataIndex: 'count' }]" size="small" :pagination="false" />
            </a-card>
          </a-col>
        </a-row>
      </a-tab-pane>
    </a-tabs>

    <!-- 下发任务弹窗 -->
    <a-modal v-model:open="taskModalOpen" title="下发填报任务" @ok="createTask">
      <a-form layout="vertical">
        <a-form-item label="任务标题" required><a-input v-model:value="newTask.title" /></a-form-item>
        <a-form-item label="关联模板" required>
          <a-select v-model:value="newTask.templateId">
            <a-select-option v-for="t in templates" :key="t.id" :value="t.id">{{ t.name }}</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="截止时间 (ISO)"><a-input v-model:value="newTask.deadline" placeholder="2026-11-30T23:59:59Z" /></a-form-item>
      </a-form>
    </a-modal>

    <!-- 在线填报弹窗 -->
    <a-modal v-model:open="fillModalOpen" :title="`在线数据填报 - ${fillTask?.title || ''}`" @ok="submitOnline" width="680px">
      <a-form layout="vertical">
        <a-row :gutter="12">
          <a-col :span="12" v-for="f in fillSchema.fields || []" :key="f.key">
            <a-form-item :label="f.label" :required="f.required">
              <a-select v-if="f.widget === 'SELECT'" v-model:value="fillData[f.key]">
                <a-select-option v-for="o in f.options || []" :key="o" :value="o">{{ o }}</a-select-option>
              </a-select>
              <a-input-number v-else-if="f.widget === 'NUMBER'" v-model:value="fillData[f.key]" style="width:100%" />
              <a-textarea v-else-if="f.widget === 'RICHTEXT' || f.widget === 'SUB_TABLE'" v-model:value="fillData[f.key]" :rows="2" />
              <a-input v-else v-model:value="fillData[f.key]" :type="f.widget === 'DATE' ? 'date' : 'text'" :placeholder="f.widget === 'GEO_POINT' ? '116.4074,39.9042' : ''" />
            </a-form-item>
          </a-col>
        </a-row>
      </a-form>
    </a-modal>

    <!-- 异常数据明细弹窗 -->
    <a-modal v-model:open="errModalOpen" title="导入异常数据查询与筛选" :footer="null" width="800px">
      <a-input-search v-model:value="errKeyword" placeholder="按异常原因筛选（如 重复主键、最大值）" style="margin-bottom: 12px; width: 320px" @search="reloadImportErrors" allowClear />
      <a-table :dataSource="importErrors" :columns="errCols" rowKey="id" size="small" :pagination="{ pageSize: 10 }" />
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { message } from 'ant-design-vue'
import http from '../api/http'

const activeTab = ref('designer')
const templates = ref<any[]>([])
const datasources = ref<any[]>([])
const dsTables = ref<string[]>([])
const currentTplId = ref<number | undefined>(undefined)
const savingTpl = ref(false)
const tplForm = reactive({ name: '新建填报模板', mode: 'MANUAL', datasourceId: 1, targetTable: 'form_custom_data' })
const tplSchema = reactive<any>({ version: '1.0', layout: { columns: 2 }, fields: [], logicRules: [] })
const selectedFieldIdx = ref<number>(-1)

const basicWidgets = [
  { widget: 'INPUT', label: '单行文本' }, { widget: 'NUMBER', label: '数字输入' },
  { widget: 'CHECKBOX', label: '多项选择' }, { widget: 'SELECT', label: '下拉选择' },
  { widget: 'DATE', label: '日期选择' }, { widget: 'FILE', label: '文件上传' }
]
const advWidgets = [
  { widget: 'RICHTEXT', label: '富文本' }, { widget: 'SUB_TABLE', label: '嵌套表格' },
  { widget: 'GEO_POINT', label: '经纬度' }
]
const activeField = computed(() => (selectedFieldIdx.value >= 0 ? tplSchema.fields[selectedFieldIdx.value] : null))

const addField = (w: any) => {
  tplSchema.fields.push({ key: `field_${tplSchema.fields.length + 1}`, label: w.label, widget: w.widget, required: false })
  selectedFieldIdx.value = tplSchema.fields.length - 1
}

const loadTemplates = async () => { templates.value = (await http.get('/form/templates')) as any }
const loadTemplate = async (id: number) => {
  const rec: any = await http.get(`/form/templates/${id}`)
  tplForm.name = rec.name
  tplForm.mode = rec.mode || 'MANUAL'
  tplForm.datasourceId = rec.datasource_id || 1
  tplForm.targetTable = rec.target_table || ''
  tplSchema.fields = rec.schema?.fields || []
  tplSchema.logicRules = rec.schema?.logicRules || []
  selectedFieldIdx.value = tplSchema.fields.length ? 0 : -1
}
const newTemplate = () => {
  currentTplId.value = undefined
  tplForm.name = '未命名填报模板'
  tplSchema.fields = []
  tplSchema.logicRules = []
}
const saveTemplate = async () => {
  savingTpl.value = true
  try {
    const payload = { ...tplForm, schema: { version: '1.0', layout: { columns: 2 }, fields: tplSchema.fields, logicRules: tplSchema.logicRules } }
    if (currentTplId.value) await http.put(`/form/templates/${currentTplId.value}`, payload)
    else {
      const res: any = await http.post('/form/templates', payload)
      currentTplId.value = res.id
    }
    message.success('模板已保存')
    loadTemplates()
  } finally { savingTpl.value = false }
}
const loadDsTables = async () => {
  if (tplForm.datasourceId) dsTables.value = (await http.get(`/datasources/${tplForm.datasourceId}/tables`)) as any
}
const genFromDatasource = async () => {
  const schema: any = await http.post('/form/templates/from-datasource', { datasourceId: tplForm.datasourceId, tableName: tplForm.targetTable })
  tplSchema.fields = schema.fields || []
  message.success(`已从表 ${tplForm.targetTable} 自动生成 ${tplSchema.fields.length} 个字段`)
}
const exportExcel = () => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/form/templates/${currentTplId.value}/export-excel?token=${encodeURIComponent(token)}`, '_blank')
}
const exportHtml = () => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/form/templates/${currentTplId.value}/export-html?token=${encodeURIComponent(token)}`, '_blank')
}

// Tasks & Online/Offline Submit
const tasks = ref<any[]>([])
const taskModalOpen = ref(false)
const newTask = reactive({ title: '', templateId: undefined as number | undefined, deadline: '2026-12-31T23:59:59Z' })
const taskCols = [
  { title: 'ID', dataIndex: 'id', width: 70 },
  { title: '任务标题', dataIndex: 'title' },
  { title: '关联模板', dataIndex: 'template_name' },
  { title: '截止时间', dataIndex: 'deadline', width: 200 },
  { title: '操作', key: 'actions', width: 280 }
]
const loadTasks = async () => { tasks.value = (await http.get('/form/tasks')) as any }
const createTask = async () => {
  await http.post('/form/tasks', { ...newTask, assigneeIds: [1], reviewerId: 1 })
  message.success('填报任务已下发')
  taskModalOpen.value = false
  loadTasks()
}

const fillModalOpen = ref(false)
const fillTask = ref<any>(null)
const fillSchema = ref<any>({ fields: [] })
const fillData = reactive<Record<string, any>>({})
const openOnlineFill = async (task: any) => {
  fillTask.value = task
  const tpl: any = await http.get(`/form/templates/${task.template_id}`)
  fillSchema.value = tpl.schema || { fields: [] }
  Object.keys(fillData).forEach((k) => delete fillData[k])
  fillModalOpen.value = true
}
const submitOnline = async () => {
  await http.post('/form/submissions', { taskId: fillTask.value.id, submitMode: 'ONLINE', data: { ...fillData } })
  message.success('填报已提交，等待审核')
  fillModalOpen.value = false
}
const uploadOfflinePackage = async (task: any, opt: any) => {
  const text = await opt.file.text()
  const pkg = JSON.parse(text)
  await http.post('/form/submissions', { taskId: task.id, submitMode: 'OFFLINE_HTML', data: pkg.data || pkg })
  message.success('离线数据包已校验并上传')
  opt.onSuccess?.()
}

// Audit & Import
const submissions = ref<any[]>([])
const subCols = [
  { title: 'ID', dataIndex: 'id', width: 65 },
  { title: '任务', dataIndex: 'task_title', ellipsis: true },
  { title: '方式', dataIndex: 'submit_mode', width: 110 },
  { title: '状态', key: 'audit_status', width: 120 },
  { title: '操作', key: 'actions', width: 170 }
]
const loadSubmissions = async () => { submissions.value = (await http.get('/form/submissions')) as any }
const doAudit = async (id: number, approve: boolean) => {
  await http.post(`/form/submissions/${id}/audit`, { approve, comment: approve ? '审核通过' : '请核对后重填' })
  message.success(approve ? '已审核通过并写入目标表' : '已驳回')
  loadSubmissions()
}

const importTplId = ref<number | undefined>(undefined)
const importMode = ref('CLASSIFIED')
const importing = ref(false)
const lastImportResult = ref<any>(null)
const importJobs = ref<any[]>([])
const importJobCols = [
  { title: 'ID', dataIndex: 'id', width: 55 },
  { title: '文件', dataIndex: 'file_name', ellipsis: true },
  { title: '成功/失败', customRender: ({ record }: any) => `${record.success_rows} / ${record.failed_rows}`, width: 90 },
  { title: '操作', key: 'actions', width: 190 }
]
const loadImportJobs = async () => { importJobs.value = (await http.get('/form/import-jobs')) as any }
const doBatchImport = async (opt: any) => {
  if (!importTplId.value) { message.warning('请先选择模板'); return }
  importing.value = true
  const fd = new FormData()
  fd.append('templateId', String(importTplId.value))
  fd.append('importMode', importMode.value)
  fd.append('file', opt.file)
  try {
    lastImportResult.value = await http.post('/form/import', fd, { headers: { 'Content-Type': 'multipart/form-data' } })
    message.success('批量导入处理完成')
    loadImportJobs()
    opt.onSuccess?.()
  } finally { importing.value = false }
}

const errModalOpen = ref(false)
const currentErrJobId = ref<number>(0)
const errKeyword = ref('')
const importErrors = ref<any[]>([])
const errCols = [
  { title: '行号', dataIndex: 'row_no', width: 70 },
  { title: '异常原因', dataIndex: 'error_reason' },
  { title: '原始行数据', dataIndex: 'raw_row_json', ellipsis: true }
]
const viewImportErrors = async (jobId: number) => {
  currentErrJobId.value = jobId
  errKeyword.value = ''
  await reloadImportErrors()
  errModalOpen.value = true
}
const reloadImportErrors = async () => {
  importErrors.value = (await http.get(`/form/import-jobs/${currentErrJobId.value}/errors`, { params: { keyword: errKeyword.value } })) as any
}
const exportImportErrors = (jobId: number) => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/form/import-jobs/${jobId}/errors/export?token=${encodeURIComponent(token)}`, '_blank')
}

// Stats
const granularity = ref('day')
const statsData = ref<any>(null)
const loadStats = async () => { statsData.value = await http.get('/form/stats', { params: { granularity: granularity.value } }) }

const onTabChange = (k: string) => {
  if (k === 'tasks') loadTasks()
  if (k === 'audit') { loadSubmissions(); loadImportJobs() }
  if (k === 'stats') loadStats()
}

onMounted(async () => {
  datasources.value = (await http.get('/datasources')) as any
  await loadTemplates()
  if (templates.value.length > 0) {
    currentTplId.value = templates.value[0].id
    importTplId.value = templates.value[0].id
    newTask.templateId = templates.value[0].id
    await loadTemplate(templates.value[0].id)
  }
  loadDsTables()
})
</script>
