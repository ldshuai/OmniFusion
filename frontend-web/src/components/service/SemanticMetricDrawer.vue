<template>
  <a-drawer
    :open="open"
    title="业务指标口径词典"
    width="760"
    @close="emit('update:open', false)"
  >
    <template #extra>
      <a-button type="primary" size="small" @click="openForm()">
        <template #icon><PlusOutlined /></template>
        新增指标口径
      </a-button>
    </template>

    <div class="metric-wrap" lang="zh-Hans">
      <p class="metric-intro">
        统一维护平台核心业务指标的计算公式与默认口径过滤。此处维护后，资产目录与 AI 只读 SQL 分析将自动复用同一套标准定义。
      </p>

      <div v-if="editing" class="metric-editor">
        <div class="metric-editor-head">
          <h4>{{ form.id ? '编辑指标口径' : '新增指标口径' }}</h4>
          <a-space :size="8">
            <a-button size="small" @click="editing = false">取消</a-button>
            <a-button type="primary" size="small" :loading="saving" @click="saveMetric">保存指标</a-button>
          </a-space>
        </div>

        <div class="metric-form-grid">
          <div class="metric-field">
            <label>指标名称</label>
            <a-input v-model:value="form.metricName" placeholder="如：标准地名覆盖率" />
          </div>
          <div class="metric-field">
            <label>所属业务域</label>
            <a-input v-model:value="form.domainCategory" placeholder="如：地名治理 / 数据质量" />
          </div>
          <div class="metric-field">
            <label>同义词别名</label>
            <a-select
              v-model:value="form.aliases"
              mode="tags"
              style="width: 100%"
              placeholder="回车添加别名"
              :token-separators="[',', '，']"
            />
          </div>
          <div class="metric-field">
            <label>计量单位</label>
            <a-input v-model:value="form.unit" placeholder="如：%、条、km²" />
          </div>
          <div class="metric-field metric-field-full">
            <label>关联数据资源表</label>
            <a-select
              v-model:value="form.relatedResourceIds"
              mode="multiple"
              show-search
              option-filter-prop="label"
              style="width: 100%"
              placeholder="选择涉及的业务表（留空表示通用指标）"
              :options="resourceOptions"
            />
          </div>
          <div class="metric-field metric-field-full">
            <label>SQL 计算公式片段</label>
            <a-textarea
              v-model:value="form.formulaSql"
              :rows="2"
              class="metric-mono"
              placeholder="例如：ROUND(COUNT(*) FILTER (WHERE status = 'PUBLISHED') * 100.0 / NULLIF(COUNT(*), 0), 2)"
            />
          </div>
          <div class="metric-field metric-field-full">
            <label>默认口径过滤条件（可选）</label>
            <a-input
              v-model:value="form.filterCondition"
              class="metric-mono"
              placeholder="例如：is_deleted = FALSE AND source_type <> 'MOCK'"
            />
          </div>
          <div class="metric-field metric-field-full">
            <label>业务口径说明（可选）</label>
            <a-input v-model:value="form.description" placeholder="说明统计范围、排除项或注意事项" />
          </div>
        </div>
      </div>

      <div v-if="loading" class="metric-empty">正在加载指标口径…</div>
      <div v-else-if="metrics.length === 0" class="metric-empty">
        暂未配置业务指标口径。点击右上角「新增指标口径」录入后，只读 SQL 分析将在查表时自动引用。
      </div>
      <div v-else class="metric-list">
        <article v-for="m in metrics" :key="m.id" class="metric-card">
          <div class="metric-card-top">
            <div class="metric-card-title">
              <strong>{{ m.metricName }}</strong>
              <span v-if="m.domainCategory" class="metric-tag">{{ m.domainCategory }}</span>
              <span v-if="m.unit" class="metric-tag metric-mono">单位: {{ m.unit }}</span>
            </div>
            <a-space :size="6">
              <a-button size="small" type="text" @click="openForm(m)">编辑</a-button>
              <a-popconfirm title="确认删除该业务指标？" ok-text="删除" cancel-text="取消" @confirm="removeMetric(m.id)">
                <a-button size="small" type="text" danger>删除</a-button>
              </a-popconfirm>
            </a-space>
          </div>

          <div v-if="m.aliases?.length" class="metric-aliases">
            别名：{{ m.aliases.join('、') }}
          </div>
          <pre class="metric-sql"><code>{{ m.formulaSql }}</code></pre>
          <div v-if="m.filterCondition" class="metric-filter">
            <span class="metric-filter-label">默认过滤：</span>
            <code class="metric-mono">{{ m.filterCondition }}</code>
          </div>
          <p v-if="m.description" class="metric-desc">{{ m.description }}</p>
        </article>
      </div>
    </div>
  </a-drawer>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { message } from 'ant-design-vue'
import { PlusOutlined } from '@ant-design/icons-vue'
import http from '../../api/http'

const props = defineProps<{
  open: boolean
  resources: any[]
}>()

const emit = defineEmits<{
  (e: 'update:open', val: boolean): void
}>()

const loading = ref(false)
const saving = ref(false)
const editing = ref(false)
const metrics = ref<any[]>([])

const form = reactive({
  id: undefined as number | undefined,
  datasourceId: undefined as number | undefined,
  metricName: '',
  aliases: [] as string[],
  domainCategory: '',
  formulaSql: '',
  filterCondition: '',
  relatedResourceIds: [] as number[],
  unit: '',
  description: '',
  enabled: true,
})

const resourceOptions = computed(() =>
  (props.resources || [])
    .filter((r) => r.resource_type !== 'DATA_FILE' && r.table_name)
    .map((r) => ({
      value: Number(r.id),
      label: r.display_name && r.display_name !== r.table_name
        ? `${r.table_name} (${r.display_name})`
        : String(r.table_name),
      datasourceId: r.datasource_id ? Number(r.datasource_id) : undefined,
    })),
)

async function loadMetrics() {
  loading.value = true
  try {
    const list = (await http.get('/service/semantic-metrics')) as unknown as any[]
    metrics.value = Array.isArray(list) ? list : []
  } catch {
    metrics.value = []
  } finally {
    loading.value = false
  }
}

watch(
  () => props.open,
  (isOpen) => {
    if (isOpen) {
      editing.value = false
      void loadMetrics()
    }
  },
)

function openForm(item?: any) {
  if (item) {
    form.id = item.id
    form.datasourceId = item.datasourceId ?? undefined
    form.metricName = item.metricName || ''
    form.aliases = Array.isArray(item.aliases) ? [...item.aliases] : []
    form.domainCategory = item.domainCategory || ''
    form.formulaSql = item.formulaSql || ''
    form.filterCondition = item.filterCondition || ''
    form.relatedResourceIds = Array.isArray(item.relatedResourceIds)
      ? item.relatedResourceIds.map((v: any) => Number(v))
      : []
    form.unit = item.unit || ''
    form.description = item.description || ''
    form.enabled = item.enabled !== false
  } else {
    form.id = undefined
    form.datasourceId = undefined
    form.metricName = ''
    form.aliases = []
    form.domainCategory = ''
    form.formulaSql = ''
    form.filterCondition = ''
    form.relatedResourceIds = []
    form.unit = ''
    form.description = ''
    form.enabled = true
  }
  editing.value = true
}

async function saveMetric() {
  if (!form.metricName.trim() || !form.formulaSql.trim()) {
    message.warning('请填写指标名称与 SQL 计算公式')
    return
  }
  const firstRes = resourceOptions.value.find((r) => form.relatedResourceIds.includes(r.value))
  saving.value = true
  try {
    await http.post('/service/semantic-metrics', {
      id: form.id,
      datasourceId: firstRes?.datasourceId ?? form.datasourceId ?? null,
      metricName: form.metricName.trim(),
      aliases: form.aliases,
      domainCategory: form.domainCategory.trim(),
      formulaSql: form.formulaSql.trim(),
      filterCondition: form.filterCondition.trim(),
      relatedResourceIds: form.relatedResourceIds,
      unit: form.unit.trim(),
      description: form.description.trim(),
      enabled: form.enabled,
    })
    message.success('业务指标口径已保存')
    editing.value = false
    await loadMetrics()
  } finally {
    saving.value = false
  }
}

async function removeMetric(id: number) {
  await http.delete(`/service/semantic-metrics/${id}`)
  message.success('已删除业务指标')
  await loadMetrics()
}
</script>

<style scoped>
.metric-wrap {
  display: flex;
  flex-direction: column;
  gap: 16px;
  line-break: strict;
}

.metric-intro {
  margin: 0;
  font-size: 13px;
  color: var(--color-text-muted);
  line-height: 1.6;
}

.metric-editor {
  padding: 16px;
  border: 1px solid var(--color-border-strong);
  border-radius: 12px;
  background: var(--color-surface-2);
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.metric-editor-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.metric-editor-head h4 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--color-foreground);
}

.metric-form-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.metric-field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.metric-field-full {
  grid-column: 1 / -1;
}

.metric-field label {
  font-size: 12px;
  color: var(--color-text-dim);
}

.metric-mono {
  font-family: ui-monospace, 'SFMono-Regular', Menlo, Consolas, monospace;
}

.metric-empty {
  padding: 20px 16px;
  border: 1px dashed var(--color-border);
  border-radius: 10px;
  text-align: center;
  font-size: 13px;
  color: var(--color-text-muted);
}

.metric-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.metric-card {
  padding: 14px 16px;
  border: 1px solid var(--color-border);
  border-radius: 10px;
  background: var(--color-surface-1);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.metric-card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.metric-card-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 14px;
  color: var(--color-foreground);
}

.metric-tag {
  font-size: 12px;
  padding: 1px 8px;
  border-radius: 6px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  color: var(--color-text-muted);
}

.metric-aliases {
  font-size: 12px;
  color: var(--color-text-muted);
}

.metric-sql {
  margin: 0;
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--color-surface-0);
  border: 1px solid var(--color-border);
  font-family: ui-monospace, 'SFMono-Regular', Menlo, Consolas, monospace;
  font-size: 12px;
  color: var(--color-info);
  white-space: pre-wrap;
  word-break: break-word;
}

.metric-filter {
  font-size: 12px;
  color: var(--color-text-dim);
}

.metric-filter-label {
  color: var(--color-text-muted);
}

.metric-desc {
  margin: 0;
  font-size: 12.5px;
  color: var(--color-text-muted);
}
</style>
