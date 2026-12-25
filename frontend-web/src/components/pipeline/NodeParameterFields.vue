<template>
  <a-form :key="node.id" :model="node.data.params" layout="vertical" class="node-parameter-form">
    <template v-for="group in groups" :key="group.key">
      <component :is="group.advanced ? 'details' : 'section'" class="parameter-section" :class="{ 'advanced-section': group.advanced }">
        <component :is="group.advanced ? 'summary' : 'div'" class="parameter-section-heading">
          <span>{{ group.title }}</span><span class="parameter-count">{{ group.fields.length }} 项</span>
        </component>
        <div class="parameter-section-content">
          <a-form-item
            v-for="field in group.fields"
            :key="field.name"
            :name="field.name"
            :html-for="fieldId(field)"
            :label="field.label"
            :required="field.required"
            :validate-status="errors[field.name] ? 'error' : undefined"
            :help="errors[field.name]"
            :extra="errors[field.name] ? undefined : fieldHelp(field)"
          >
            <a-radio-group
              v-if="field.name === 'valueMode' && node.data.operatorKey === 'clean_add_col'"
              :id="fieldId(field)" v-model:value="node.data.params.valueMode" aria-label="取值方式" @change="emit('change')"
            >
              <a-radio-button value="CONSTANT">常量</a-radio-button>
              <a-radio-button value="EXPRESSION">表达式</a-radio-button>
            </a-radio-group>
            <a-radio-group
              v-else-if="node.data.operatorKey === 'api_input' && field.name === 'method'"
              :id="fieldId(field)"
              :value="node.data.params.method || 'GET'"
              :aria-label="field.label"
              @change="node.data.params.method = $event.target.value; emit('change')"
            >
              <a-radio-button v-for="method in field.options" :key="method" :value="method">{{ method }}</a-radio-button>
            </a-radio-group>
            <a-select :default-open="false"
              v-else-if="isResource(field) || field.type === 'select'"
              :id="fieldId(field)"
              v-model:value="node.data.params[field.name]"
              :options="optionsFor(field)"
              :placeholder="field.placeholder || (field.type === 'select' ? '请选择' : '选择已纳管资源')"
              :show-search="field.type !== 'select'"
              option-filter-prop="label"
              :allow-clear="!field.required"
              :not-found-content="field.type === 'resource' ? '未找到资源，请在数据服务开发中登记后刷新。' : field.type === 'select' ? '暂无选项' : '暂无匹配资源，请先在资源管理中添加'"
              @change="onSelect(field)"
            />
            <div v-else-if="field.type === 'boolean'" class="parameter-switch">
              <a-switch :id="fieldId(field)" v-model:checked="node.data.params[field.name]" :aria-label="field.label" @change="emit('change')" />
              <span>{{ node.data.params[field.name] ? '已开启' : '已关闭' }}</span>
            </div>
            <a-input-number
              v-else-if="field.type === 'number'"
              :id="fieldId(field)"
              v-model:value="node.data.params[field.name]"
              :placeholder="field.placeholder"
              @change="emit('change')"
            />
            <a-textarea
              v-else-if="field.type === 'code'"
              :id="fieldId(field)"
              v-model:value="node.data.params[field.name]"
              :auto-size="{ minRows: 6, maxRows: 16 }"
              :placeholder="field.placeholder"
              class="parameter-code"
              spellcheck="false"
              @change="emit('change')"
            />
            <a-input-password
              v-else-if="/password|secret/i.test(field.name)"
              :id="fieldId(field)"
              v-model:value="node.data.params[field.name]"
              autocomplete="new-password"
              :placeholder="field.placeholder || '输入密码'"
              @change="emit('change')"
            />
            <div v-else-if="isTableSelector(field)" class="table-selector-wrap">
              <div class="table-selector-row">
                <a-input
                  v-if="manualTableInput"
                  :id="fieldId(field)"
                  v-model:value="node.data.params[field.name]"
                  :placeholder="field.placeholder || '输入数据表名'"
                  allow-clear
                  @change="emit('change')"
                />
                <a-auto-complete
                  v-else-if="node.data.operatorKey === 'table_output'"
                  :id="fieldId(field)"
                  v-model:value="node.data.params[field.name]"
                  :options="tableOptions"
                  :disabled="!currentDatasourceId"
                  :placeholder="!currentDatasourceId ? '请先选择目标数据源' : loadingTables ? '正在加载数据表…' : '选择已有表或输入新表名'"
                  :filter-option="filterTableOption"
                  allow-clear
                  style="flex: 1; min-width: 0"
                  @change="emit('change')"
                />
                <a-select
                  v-else
                  :default-open="false"
                  :id="fieldId(field)"
                  v-model:value="node.data.params[field.name]"
                  :options="tableOptions"
                  :loading="loadingTables"
                  :disabled="!currentDatasourceId"
                  show-search
                  option-filter-prop="label"
                  :allow-clear="!field.required"
                  :placeholder="!currentDatasourceId ? '请先选择数据源' : loadingTables ? '正在加载数据表…' : '搜索并选择数据表'"
                  :not-found-content="loadingTables ? '加载中…' : tableLoadError ? '读取表列表失败' : '该数据源下暂无可选表'"
                  style="flex: 1; min-width: 0"
                  @change="emit('change')"
                />
                <a-tooltip v-if="currentDatasourceId && !manualTableInput" title="刷新数据表列表">
                  <button
                    type="button"
                    class="table-refresh-btn"
                    :disabled="loadingTables"
                    aria-label="刷新数据表列表"
                    @click="fetchTables(currentDatasourceId, true)"
                  >
                    <ReloadOutlined :spin="loadingTables" />
                  </button>
                </a-tooltip>
              </div>
              <div class="table-selector-meta">
                <span v-if="!currentDatasourceId" class="meta-muted">选择数据源后自动关联可选数据表</span>
                <template v-else-if="tableLoadError">
                  <span class="meta-warn">{{ tableLoadError }}</span>
                  <button type="button" class="meta-link" @click="fetchTables(currentDatasourceId, true)">重试</button>
                  <button type="button" class="meta-link" @click="manualTableInput = !manualTableInput">
                    {{ manualTableInput ? '返回下拉选择' : '手动输入表名' }}
                  </button>
                </template>
                <template v-else-if="!loadingTables">
                  <span class="meta-muted mono">共 {{ dsTables.length }} 张表</span>
                  <button type="button" class="meta-link" @click="manualTableInput = !manualTableInput">
                    {{ manualTableInput ? '切换下拉选择' : '手动输入' }}
                  </button>
                </template>
              </div>
            </div>
            <a-input
              v-else
              :id="fieldId(field)"
              v-model:value="node.data.params[field.name]"
              :placeholder="field.placeholder || `输入${field.label}`"
              @change="emit('change')"
            />
            <div v-if="field.name === 'pivotValues' && pivotColumns.length" class="pivot-columns" aria-label="输出列顺序">
              <span v-for="(column, index) in pivotColumns" :key="index">{{ column }}</span>
            </div>
            <template v-if="field.type === 'resource' && node.data.params.resourceId">
              <p v-if="!selectedResource || !resourceLocation" class="binding-error" role="alert">
                资源 #{{ node.data.params.resourceId }} 不存在或绑定已失效，请重新选择。
              </p>
              <p v-else class="resource-location">{{ resourceLocation }}</p>
            </template>
          </a-form-item>
        </div>
      </component>
    </template>
    <section v-if="scriptExample" class="script-protocol">
      <h3>脚本输入与输出</h3>
      <p>每批最多 1,000 行。用 UTF-8 从标准输入读取 JSON 对象数组，向标准输出写回一个数组。输出 <code>[]</code> 可过滤整批。日志请写入标准错误。</p>
      <details>
        <summary>示例：将 count 加一</summary>
        <dl>
          <dt>标准输入</dt><dd><code>[{"count":2}]</code></dd>
          <dt>{{ node.data.operatorKey === 'script_shell' ? 'Shell' : 'Python' }}</dt><dd><pre>{{ scriptExample }}</pre></dd>
          <dt>标准输出</dt><dd><code>[{"count":3}]</code></dd>
        </dl>
      </details>
    </section>
    <div v-if="!definition" class="parameter-empty" role="alert">
      <strong>未知算子 {{ node.data.operatorKey }}</strong>
      <p>已保留原参数。请复制需要的内容，替换或移除此节点后再保存。</p>
      <pre class="legacy-params">{{ JSON.stringify(node.data.params, null, 2) }}</pre>
    </div>
    <div v-else-if="!groups.length" class="parameter-empty">
      <CheckCircleOutlined aria-hidden="true" /><strong>此节点无需配置参数</strong><p>连接上游数据后，即可参与整编。</p>
    </div>
  </a-form>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { CheckCircleOutlined, ReloadOutlined } from '@ant-design/icons-vue'
import http from '../../api/http'

type Field = { name: string; label: string; type: string; required?: boolean; placeholder?: string; options?: string[] }
const props = defineProps<{ node: any; fieldErrors?: { field: string; message: string }[]; definition: any; datasources: any[]; files: any[]; resources: any[] }>()
const emit = defineEmits<{ change: []; streamSelect: [type: string, data: any] }>()
const streamTypes: Record<string, string> = { datasource_kafka: 'KAFKA', datasource_rabbitmq: 'RABBITMQ', datasource_ws: 'WEBSOCKET' }

const tableCache = new Map<string, string[]>()
const dsTables = ref<string[]>([])
const loadingTables = ref(false)
const tableLoadError = ref('')
const manualTableInput = ref(false)
let tableFetchEpoch = 0

const hasDatasourceField = computed(() =>
  (props.definition?.paramSchema || []).some((f: Field) => f.type === 'datasource' && f.name === 'datasourceId')
)
const isTableSelector = (field: Field) =>
  field.name === 'tableName' &&
  hasDatasourceField.value &&
  ['table_input', 'table_output'].includes(String(props.node?.data?.operatorKey || ''))

const currentDatasourceId = computed(() => {
  const id = props.node?.data?.params?.datasourceId
  return id === undefined || id === null || id === '' ? '' : String(id)
})

const tableOptions = computed(() => {
  const current = props.node?.data?.params?.tableName
  const list = [...dsTables.value]
  if (current && typeof current === 'string' && current.trim() && !list.includes(current)) {
    list.unshift(current)
  }
  return list.map((t) => ({ label: t, value: t }))
})

const filterTableOption = (input: string, option: any) =>
  String(option?.value || '').toLowerCase().includes(input.trim().toLowerCase())

async function fetchTables(dsId: string, force = false) {
  if (!dsId) {
    dsTables.value = []
    tableLoadError.value = ''
    return
  }
  if (!force && tableCache.has(dsId)) {
    dsTables.value = tableCache.get(dsId)!
    tableLoadError.value = ''
    return
  }
  const epoch = ++tableFetchEpoch
  loadingTables.value = true
  tableLoadError.value = ''
  try {
    const res: any = await http.get(`/datasources/${encodeURIComponent(dsId)}/tables`)
    if (epoch !== tableFetchEpoch) return
    const list = Array.isArray(res) ? res.map((item) => (typeof item === 'string' ? item : String(item?.name || item))) : []
    tableCache.set(dsId, list)
    dsTables.value = list
  } catch {
    if (epoch !== tableFetchEpoch) return
    dsTables.value = []
    tableLoadError.value = '无法读取该数据源的表列表'
  } finally {
    if (epoch === tableFetchEpoch) loadingTables.value = false
  }
}

watch(
  currentDatasourceId,
  (newId, oldId) => {
    if (!hasDatasourceField.value) return
    if (oldId && newId !== oldId && props.node?.data?.operatorKey === 'table_input') {
      props.node.data.params.tableName = undefined
    }
    manualTableInput.value = false
    void fetchTables(newId)
  },
  { immediate: true }
)
const errors = computed(() => Object.fromEntries((props.fieldErrors || []).map(e => [e.field, e.message])))
const pivotColumns = computed(() => {
  const { groupBy, pivotValues } = props.node.data.params
  if (!pivotValues?.trim()) return []
  return [groupBy, pivotValues].filter(Boolean).join(',').split(',').map(c => c.trim()).filter(Boolean)
})
const isResource = (field: Field) => field.type.startsWith('datasource') || ['file', 'resource'].includes(field.type)
const selectedResource = computed(() => props.resources.find(r => String(r.id) === String(props.node.data.params.resourceId)))
const resourceLocation = computed(() => {
  const r = selectedResource.value
  if (!r) return ''
  if (['DATA_FILE', 'FILE'].includes(r.resource_type)) return r.file_name
  return r.datasource_name && r.table_name ? `${r.datasource_name} / ${r.table_name}` : ''
})
const scriptExample = computed(() => {
  const op = props.node.data.operatorKey
  const example = `import json, sys
rows = json.load(sys.stdin)
for row in rows:
    row["count"] += 1
json.dump(rows, sys.stdout)`
  if (op === 'script_shell') return `python -c '\n${example}\n'`
  return op === 'script_python' ? example : ''
})
const fieldId = (field: Field) => `param-${props.node.id}-${field.name}`
const groups = computed(() => {
  const fields: Field[] = props.definition?.paramSchema || []
  const hasConnection = fields.some(isResource) || props.node.data.operatorKey === 'api_input'
  const connectionNames = new Set(['datasourceId', 'fileId', 'bootstrapServers', 'host', 'port', 'username', 'password', 'url', 'tableName', 'indexName', 'topic', 'queue'])
  const advancedNames = new Set(['whereClause', 'delimiter', 'sheetIndex'])
  if (props.node.data.operatorKey === 'api_input') {
    connectionNames.add('method')
    connectionNames.add('dataPath')
  } else {
    advancedNames.add('dataPath')
  }
  const connection = fields.filter(f => hasConnection && connectionNames.has(f.name))
  const advanced = fields.filter(f => !f.required && advancedNames.has(f.name))
  const main = fields.filter(f => !connection.includes(f) && !advanced.includes(f))
  const title = props.definition?.inPorts === 0 ? '读取设置' : props.definition?.outPorts === 0 ? '输出设置' : '处理规则'
  return [
    { key: 'connection', title: '数据连接', fields: connection, advanced: false },
    { key: 'main', title, fields: main, advanced: false },
    { key: 'advanced', title: '更多选项', fields: advanced, advanced: true }
  ].filter(g => g.fields.length)
})
const optionsFor = (field: Field) => {
  if (field.type === 'select') return (field.options || []).map(value => ({ label: value, value }))
  if (field.type === 'resource') return props.resources.map(r => ({
    value: String(r.id) === String(props.node.data.params.resourceId) ? props.node.data.params.resourceId : r.id,
    label: `${r.name}  #${r.id}  ${r.file_name || r.table_name || ''}`
  }))
  if (field.type === 'file') return props.files.map(f => ({ label: `${f.name} (${f.file_type || '文件'})`, value: f.id }))
  const type = streamTypes[field.type]
  return props.datasources
    .filter(ds => type ? String(ds.ds_type).toUpperCase() === type : !['KAFKA', 'RABBITMQ', 'WEBSOCKET'].includes(String(ds.ds_type).toUpperCase()))
    .map(ds => ({ label: `${ds.name} (${ds.ds_type})`, value: ds.id }))
}
const onSelect = (field: Field) => {
  if (streamTypes[field.type]) emit('streamSelect', streamTypes[field.type], props.node.data)
  else emit('change')
}
const fieldHelp = (field: Field) => {
  if (field.name === 'expr' && props.node.data.mode === 'realtime' && props.node.data.operatorKey === 'clean_add_col')
    return props.node.data.params.valueMode === 'EXPRESSION'
      ? '支持数值、字段路径和括号。可用 +、-、*、/、%（取余）。'
      : '按文本写入每条记录。例如 RT 或 007。'
  if (field.name === 'pivotValues') return field.required
    ? 'Flink 需要预先确定输出列。按顺序填写取值，用英文逗号分隔。'
    : '用英文逗号分隔，按填写顺序输出。留空时由本地引擎自动展开。'
  if (streamTypes[field.type]) return '选择后自动填入连接地址，也可留空并手动填写。'
  if (field.name === 'code' && scriptExample.value) return undefined
  if (field.name === 'dataPath') return '例如 data.records。根节点是数组时留空。'
  if (field.name === 'method' && props.node.data.params.method === 'POST') return '发送空请求体。'
  if (field.type === 'code') return /sql/i.test(field.name) ? '支持多行 SQL，按实际字段名编写。' : '按算子要求填写代码或 JSON 配置。'
  if (field.name === 'sheetIndex') return '从 0 开始，0 表示第一个工作表。'
  return undefined
}
</script>

<style scoped>
.pivot-columns {
  display: flex;
  flex-wrap: wrap;
  margin-top: 8px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--text-primary);
  background: var(--color-surface-2);
  border-block: 1px solid var(--color-border);
}
.pivot-columns span { padding: 4px 10px; overflow-wrap: anywhere; border-right: 1px solid var(--color-border); }
.resource-location, .binding-error { margin: 6px 0 0; overflow-wrap: anywhere; font-size: 13px; color: var(--text-secondary); }
.binding-error { color: var(--color-warning); }
.table-selector-wrap { display: flex; flex-direction: column; gap: 6px; }
.table-selector-row { display: flex; align-items: center; gap: 6px; }
.table-refresh-btn {
  width: 32px;
  height: 32px;
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 6px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-2);
  color: var(--color-text-muted);
  cursor: pointer;
  transition: border-color 0.15s, color 0.15s, background 0.15s;
}
.table-refresh-btn:hover:not(:disabled) {
  border-color: var(--color-border-strong);
  background: var(--color-surface-3);
  color: var(--color-info);
}
.table-refresh-btn:disabled { opacity: 0.45; cursor: default; }
.table-selector-meta {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 12px;
  line-height: 1.4;
}
.meta-muted { color: var(--color-text-muted); }
.meta-muted.mono { font-family: var(--font-mono); }
.meta-warn { color: var(--color-warning); }
.meta-link {
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--color-info);
  font-size: 12px;
  cursor: pointer;
}
.meta-link:hover { text-decoration: underline; }
.script-protocol { margin-top: 16px; font-size: 13px; color: var(--text-secondary); line-height: 1.65; }
.script-protocol h3 { color: var(--text-primary); font-size: 14px; margin: 0 0 6px; }
.script-protocol p { margin: 0; }
.script-protocol summary { color: var(--color-info); cursor: pointer; padding: 11px 0; }
.script-protocol summary:focus-visible { outline: 2px solid var(--color-ring); }
.script-protocol dl { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 12px; margin: 0; padding-left: 10px; border-left: 2px solid var(--color-border-strong); }
.script-protocol dt { color: var(--text-muted); }
.script-protocol dd { margin: 0; color: var(--text-primary); }
.script-protocol pre, .legacy-params { white-space: pre-wrap; overflow-wrap: anywhere; margin: 0; font: 12px/1.6 var(--font-mono); text-align: left; }
</style>
