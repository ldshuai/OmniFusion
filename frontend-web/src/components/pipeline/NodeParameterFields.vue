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
import { computed } from 'vue'
import { CheckCircleOutlined } from '@ant-design/icons-vue'

type Field = { name: string; label: string; type: string; required?: boolean; placeholder?: string; options?: string[] }
const props = defineProps<{ node: any; fieldErrors?: { field: string; message: string }[]; definition: any; datasources: any[]; files: any[]; resources: any[] }>()
const emit = defineEmits<{ change: []; streamSelect: [type: string, data: any] }>()
const streamTypes: Record<string, string> = { datasource_kafka: 'KAFKA', datasource_rabbitmq: 'RABBITMQ', datasource_ws: 'WEBSOCKET' }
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
