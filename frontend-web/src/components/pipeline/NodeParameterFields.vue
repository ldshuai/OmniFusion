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
            :extra="fieldHelp(field)"
          >
            <a-select :default-open="false"
              v-if="isResource(field) || field.type === 'select'"
              :id="fieldId(field)"
              v-model:value="node.data.params[field.name]"
              :options="optionsFor(field)"
              :placeholder="field.placeholder || (field.type === 'select' ? '请选择' : '选择已纳管资源')"
              :show-search="field.type !== 'select'"
              option-filter-prop="label"
              :allow-clear="!field.required"
              :not-found-content="field.type === 'select' ? '暂无选项' : '暂无匹配资源，请先在资源管理中添加'"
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
          </a-form-item>
        </div>
      </component>
    </template>
    <div v-if="!definition" class="parameter-empty" role="status">
      <strong>暂未加载到算子定义</strong><p>已保留节点参数，请刷新页面后重试。</p>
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
const props = defineProps<{ node: any; definition: any; datasources: any[]; files: any[] }>()
const emit = defineEmits<{ change: []; streamSelect: [type: string, data: any] }>()
const streamTypes: Record<string, string> = { datasource_kafka: 'KAFKA', datasource_rabbitmq: 'RABBITMQ', datasource_ws: 'WEBSOCKET' }
const isResource = (field: Field) => field.type.startsWith('datasource') || field.type === 'file'
const fieldId = (field: Field) => `param-${props.node.id}-${field.name}`
const groups = computed(() => {
  const fields: Field[] = props.definition?.paramSchema || []
  const hasConnection = fields.some(isResource) || props.node.data.operatorKey === 'api_input'
  const connectionNames = new Set(['datasourceId', 'fileId', 'bootstrapServers', 'host', 'port', 'username', 'password', 'url', 'tableName', 'indexName', 'topic', 'queue'])
  const advancedNames = new Set(['whereClause', 'delimiter', 'sheetIndex', 'dataPath'])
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
  if (streamTypes[field.type]) return '选择后自动填入连接地址，也可留空并手动填写。'
  if (field.type === 'code') return /sql/i.test(field.name) ? '支持多行 SQL，按实际字段名编写。' : '按算子要求填写代码或 JSON 配置。'
  if (field.name === 'sheetIndex') return '从 0 开始，0 表示第一个工作表。'
  return undefined
}
</script>
