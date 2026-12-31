<template>
  <a-modal
    :open="open"
    :title="null"
    :width="640"
    :mask-closable="false"
    destroy-on-close
    @cancel="close"
    @ok="confirm"
    ok-text="应用到当前字段"
    cancel-text="取消"
  >
    <div class="sem-modal" lang="zh-Hans">
      <header class="sem-header">
        <div class="sem-title-row">
          <h3 class="sem-title">字段语义与关联配置</h3>
          <span v-if="column" class="sem-col-chip">{{ column.column_name }}</span>
          <span v-if="column?.data_type" class="sem-type-chip">{{ column.data_type }}</span>
        </div>
        <p class="sem-subtitle">配置仅更新当前抽屉草稿，点击抽屉右上角「保存字典与脱敏配置」后统一生效。</p>
      </header>

      <!-- 1. 业务同义词 -->
      <section class="sem-section">
        <div class="sem-label-row">
          <label class="sem-label">业务同义词</label>
          <span class="sem-hint">回车添加常用别称，便于自然语言查询准确匹配字段</span>
        </div>
        <a-select
          v-model:value="form.synonyms"
          mode="tags"
          style="width: 100%"
          placeholder="例如：分类、大类、类别编码"
          :token-separators="[',', '，']"
        />
      </section>

      <!-- 2. 值域 / 关联方式（双模式） -->
      <section class="sem-section">
        <div class="sem-label-row">
          <label class="sem-label">值域与关联方式</label>
          <a-segmented v-model:value="form.valueSourceType" :options="modeOptions" size="small" />
        </div>

        <!-- 方式一：手填枚举 -->
        <div v-if="form.valueSourceType === 'MANUAL'" class="sem-panel">
          <div class="sem-panel-head">
            <span class="sem-panel-desc">为固定状态码或分类值配置业务含义</span>
            <a-space :size="8">
              <a-button size="small" :loading="sampling" @click="sampleFromDb">
                <template #icon><DatabaseOutlined /></template>
                读取库中枚举值
              </a-button>
              <a-button size="small" @click="addEnumRow">
                <template #icon><PlusOutlined /></template>
                新增一行
              </a-button>
            </a-space>
          </div>

          <div v-if="form.enumValues.length === 0" class="sem-empty">
            暂无枚举项，可点击「读取库中枚举值」自动带出库中编码，或点击「新增一行」手工录入。
          </div>

          <div v-else class="sem-enum-list">
            <div class="sem-enum-head">
              <span>编码值</span>
              <span>业务含义</span>
              <span />
            </div>
            <div v-for="(item, idx) in form.enumValues" :key="idx" class="sem-enum-row">
              <a-input v-model:value="item.code" size="small" placeholder="如 1 / PUBLISHED" class="sem-mono-input" />
              <a-input v-model:value="item.label" size="small" placeholder="如 已发布" />
              <button
                type="button"
                class="sem-del-btn"
                aria-label="删除该枚举项"
                title="删除"
                @click="removeEnumRow(idx)"
              >
                <DeleteOutlined aria-hidden="true" />
              </button>
            </div>
          </div>
        </div>

        <!-- 方式二：指定外键表及字段 -->
        <div v-else-if="form.valueSourceType === 'FOREIGN_KEY'" class="sem-panel">
          <div class="sem-panel-head">
            <span class="sem-panel-desc">关联同数据源下的目标表字段，同时作为多表 JOIN 逻辑外键与动态维表字典</span>
          </div>

          <div class="sem-fk-grid">
            <div class="sem-field">
              <label class="sem-field-label">目标表</label>
              <a-select
                v-model:value="form.fk.targetResourceId"
                show-search
                option-filter-prop="label"
                placeholder="选择同数据源的目标表"
                style="width: 100%"
                :options="targetTableOptions"
                @change="onTargetTableChange"
              />
            </div>

            <div class="sem-field">
              <label class="sem-field-label">关联键字段</label>
              <a-select
                v-model:value="form.fk.targetColumn"
                show-search
                :loading="loadingTargetCols"
                :disabled="!form.fk.targetResourceId"
                placeholder="选择目标表关联列（如 id / code）"
                style="width: 100%"
                :options="targetColumnOptions"
              />
            </div>

            <div class="sem-field">
              <label class="sem-field-label">展示名称字段（可选）</label>
              <a-select
                v-model:value="form.fk.targetLabelColumn"
                show-search
                allow-clear
                :loading="loadingTargetCols"
                :disabled="!form.fk.targetResourceId"
                placeholder="维表中文名列（如 name / title）"
                style="width: 100%"
                :options="targetColumnOptions"
              />
            </div>

            <div class="sem-field sem-field-inline">
              <div class="sem-sub-field">
                <label class="sem-field-label">连接方式</label>
                <a-select v-model:value="form.fk.joinType" style="width: 100%">
                  <a-select-option value="LEFT">LEFT JOIN</a-select-option>
                  <a-select-option value="INNER">INNER JOIN</a-select-option>
                </a-select>
              </div>
              <div class="sem-sub-field">
                <label class="sem-field-label">关系基数</label>
                <a-select v-model:value="form.fk.cardinality" style="width: 100%">
                  <a-select-option value="N:1">多对一 (N:1)</a-select-option>
                  <a-select-option value="1:1">一对一 (1:1)</a-select-option>
                  <a-select-option value="1:N">一对多 (1:N)</a-select-option>
                  <a-select-option value="N:M">多对多 (N:M)</a-select-option>
                </a-select>
              </div>
            </div>

            <div class="sem-field sem-field-full">
              <label class="sem-field-label">关联说明（可选）</label>
              <a-input
                v-model:value="form.fk.description"
                placeholder="例如：按分类编码关联地名分类维表获取中文大类名称"
              />
            </div>
          </div>
        </div>

        <div v-else class="sem-none-note">
          当前字段按普通物理字段处理，无需配置静态枚举或外键表关联。
        </div>
      </section>
    </div>
  </a-modal>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { message } from 'ant-design-vue'
import { DatabaseOutlined, DeleteOutlined, PlusOutlined } from '@ant-design/icons-vue'
import http from '../../api/http'

const props = defineProps<{
  open: boolean
  resource: any
  column: any
  sameDatasourceResources: any[]
}>()

const emit = defineEmits<{
  (e: 'update:open', val: boolean): void
  (e: 'apply', patch: Record<string, any>): void
}>()

const modeOptions = [
  { label: '不配置', value: 'NONE' },
  { label: '手填枚举', value: 'MANUAL' },
  { label: '指定外键表', value: 'FOREIGN_KEY' },
]

const form = reactive({
  synonyms: [] as string[],
  valueSourceType: 'NONE' as 'NONE' | 'MANUAL' | 'FOREIGN_KEY',
  enumValues: [] as Array<{ code: string; label: string }>,
  fk: {
    targetResourceId: undefined as number | undefined,
    targetTable: '',
    targetDisplayName: '',
    targetColumn: undefined as string | undefined,
    targetLabelColumn: undefined as string | undefined,
    joinType: 'LEFT',
    cardinality: 'N:1',
    description: '',
  },
})

const sampling = ref(false)
const loadingTargetCols = ref(false)
const targetCols = ref<any[]>([])

const targetTableOptions = computed(() =>
  (props.sameDatasourceResources || [])
    .filter((r) => r.resource_type !== 'DATA_FILE' && r.table_name)
    .map((r) => ({
      value: Number(r.id),
      label: r.display_name && r.display_name !== r.table_name
        ? `${r.table_name} (${r.display_name})`
        : String(r.table_name),
      tableName: String(r.table_name),
      displayName: String(r.display_name || r.name || ''),
    })),
)

const targetColumnOptions = computed(() =>
  targetCols.value.map((c) => ({
    value: String(c.column_name),
    label: c.cn_name && c.cn_name !== c.column_name ? `${c.column_name} (${c.cn_name})` : String(c.column_name),
  })),
)

async function loadTargetColumns(targetId: number | undefined) {
  targetCols.value = []
  if (!targetId) return
  loadingTargetCols.value = true
  try {
    const cols = (await http.get(`/service/resources/${targetId}/columns`)) as any[]
    targetCols.value = Array.isArray(cols) ? cols : []
  } catch {
    targetCols.value = []
  } finally {
    loadingTargetCols.value = false
  }
}

function onTargetTableChange(val: any) {
  const numId = val != null ? Number(val) : undefined
  const found = targetTableOptions.value.find((o) => o.value === numId)
  form.fk.targetTable = found?.tableName || ''
  form.fk.targetDisplayName = found?.displayName || ''
  form.fk.targetColumn = undefined
  form.fk.targetLabelColumn = undefined
  void loadTargetColumns(numId)
}

watch(
  () => [props.open, props.column],
  ([isOpen]) => {
    if (!isOpen || !props.column) return
    const col = props.column
    form.synonyms = Array.isArray(col.synonyms) ? [...col.synonyms] : []
    const mode = String(col.value_source_type || 'NONE').toUpperCase()
    form.valueSourceType = (['NONE', 'MANUAL', 'FOREIGN_KEY'].includes(mode) ? mode : 'NONE') as any
    form.enumValues = Array.isArray(col.enum_values)
      ? col.enum_values.map((e: any) => ({ code: String(e?.code ?? ''), label: String(e?.label ?? '') }))
      : []

    const fk = col.foreign_key
    if (fk && fk.targetResourceId) {
      form.fk.targetResourceId = Number(fk.targetResourceId)
      form.fk.targetTable = String(fk.targetTable || '')
      form.fk.targetDisplayName = String(fk.targetDisplayName || '')
      form.fk.targetColumn = fk.targetColumn ? String(fk.targetColumn) : undefined
      form.fk.targetLabelColumn = fk.targetLabelColumn ? String(fk.targetLabelColumn) : undefined
      form.fk.joinType = String(fk.joinType || 'LEFT')
      form.fk.cardinality = String(fk.cardinality || 'N:1')
      form.fk.description = String(fk.description || '')
      void loadTargetColumns(form.fk.targetResourceId)
    } else {
      form.fk.targetResourceId = undefined
      form.fk.targetTable = ''
      form.fk.targetDisplayName = ''
      form.fk.targetColumn = undefined
      form.fk.targetLabelColumn = undefined
      form.fk.joinType = 'LEFT'
      form.fk.cardinality = 'N:1'
      form.fk.description = ''
      targetCols.value = []
    }
  },
  { immediate: true },
)

function addEnumRow() {
  form.enumValues.push({ code: '', label: '' })
}

function removeEnumRow(index: number) {
  form.enumValues.splice(index, 1)
}

async function sampleFromDb() {
  if (!props.resource?.id || !props.column?.column_name) return
  sampling.value = true
  try {
    const vals = (await http.get(
      `/service/resources/${props.resource.id}/columns/${encodeURIComponent(props.column.column_name)}/sample-values`,
    )) as unknown as string[]
    const list = Array.isArray(vals) ? vals : []
    if (!list.length) {
      message.info('当前列未采样到非空值')
      return
    }
    const existing = new Set(form.enumValues.map((e) => e.code.trim()).filter(Boolean))
    let added = 0
    for (const code of list) {
      const clean = String(code).trim()
      if (clean && !existing.has(clean)) {
        form.enumValues.push({ code: clean, label: '' })
        existing.add(clean)
        added++
      }
    }
    message.success(added > 0 ? `已读取并新增 ${added} 个编码值，请补充对应业务含义` : '库中采样编码均已在列表中')
  } catch (err: any) {
    message.error(err?.message || '读取枚举值失败')
  } finally {
    sampling.value = false
  }
}

function close() {
  emit('update:open', false)
}

function confirm() {
  if (form.valueSourceType === 'FOREIGN_KEY') {
    if (!form.fk.targetResourceId || !form.fk.targetColumn) {
      message.warning('指定外键表模式下，必须选择目标表与关联键字段')
      return
    }
  }
  const cleanEnums =
    form.valueSourceType === 'MANUAL'
      ? form.enumValues
          .map((e) => ({ code: e.code.trim(), label: e.label.trim() }))
          .filter((e) => e.code.length > 0)
      : []

  const fkPayload =
    form.valueSourceType === 'FOREIGN_KEY'
      ? {
          targetResourceId: form.fk.targetResourceId,
          targetTable:
            form.fk.targetTable ||
            targetTableOptions.value.find((o) => o.value === form.fk.targetResourceId)?.tableName ||
            '',
          targetDisplayName: form.fk.targetDisplayName,
          targetColumn: form.fk.targetColumn,
          targetLabelColumn: form.fk.targetLabelColumn || '',
          joinType: form.fk.joinType,
          cardinality: form.fk.cardinality,
          description: form.fk.description.trim(),
        }
      : null

  emit('apply', {
    synonyms: form.synonyms.map((s) => s.trim()).filter(Boolean),
    value_source_type: form.valueSourceType,
    enum_values: cleanEnums,
    foreign_key: fkPayload,
  })
  emit('update:open', false)
}
</script>

<style scoped>
.sem-modal {
  display: flex;
  flex-direction: column;
  gap: 20px;
  line-break: strict;
}

.sem-header {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--color-border);
}

.sem-title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.sem-title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  color: var(--color-foreground);
}

.sem-col-chip,
.sem-type-chip {
  font-family: ui-monospace, 'SFMono-Regular', Menlo, Consolas, monospace;
  font-size: 12px;
  padding: 2px 8px;
  border-radius: 6px;
  border: 1px solid var(--color-border);
}

.sem-col-chip {
  background: var(--color-surface-2);
  color: var(--color-info);
}

.sem-type-chip {
  background: var(--color-surface-1);
  color: var(--color-text-muted);
}

.sem-subtitle {
  margin: 0;
  font-size: 12.5px;
  color: var(--color-text-muted);
}

.sem-section {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.sem-label-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.sem-label {
  font-size: 13px;
  font-weight: 500;
  color: var(--color-foreground);
}

.sem-hint {
  font-size: 12px;
  color: var(--color-text-muted);
}

.sem-panel {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 12px 16px;
  border: 1px solid var(--color-border);
  border-radius: 10px;
  background: var(--color-surface-2);
}

.sem-panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.sem-panel-desc {
  font-size: 12px;
  color: var(--color-text-muted);
}

.sem-empty,
.sem-none-note {
  padding: 12px 14px;
  border: 1px dashed var(--color-border);
  border-radius: 8px;
  font-size: 12.5px;
  color: var(--color-text-muted);
  background: var(--color-surface-1);
}

.sem-enum-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 240px;
  overflow-y: auto;
  padding-right: 4px;
}

.sem-enum-head,
.sem-enum-row {
  display: grid;
  grid-template-columns: 1fr 1.4fr 28px;
  gap: 8px;
  align-items: center;
}

.sem-enum-head {
  font-size: 12px;
  color: var(--color-text-muted);
  padding: 0 2px;
}

.sem-mono-input {
  font-family: ui-monospace, 'SFMono-Regular', Menlo, Consolas, monospace;
}

.sem-del-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--color-text-muted);
  cursor: pointer;
  transition: color 150ms ease, background-color 150ms ease;
}

.sem-del-btn:hover {
  color: var(--color-destructive);
  background: rgba(229, 72, 77, 0.12);
}

.sem-fk-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.sem-field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.sem-field-full {
  grid-column: 1 / -1;
}

.sem-field-inline {
  flex-direction: row;
  gap: 8px;
}

.sem-sub-field {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.sem-field-label {
  font-size: 12px;
  color: var(--color-text-dim);
}
</style>
