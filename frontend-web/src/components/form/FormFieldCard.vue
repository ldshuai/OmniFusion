<template>
  <div
    class="ff-card"
    :class="{
      selected,
      'is-full': field.span === 'full',
      'is-dragging': dragging,
      'drop-before': dropPosition === 'before',
      'drop-after': dropPosition === 'after'
    }"
    :style="{ '--widget-accent': meta.color }"
    draggable="true"
    @click.stop="$emit('select')"
    @dragstart="onDragStart"
    @dragend="$emit('drag-end')"
    @dragover.prevent="onDragOver"
    @dragleave="$emit('drag-leave')"
    @drop.prevent.stop="onDrop"
  >
    <!-- 左侧控件色标条 -->
    <span class="ff-accent-bar" />

    <!-- 悬浮快捷操作胶囊（复用 PipelineNode 交互语言） -->
    <div class="ff-hover-actions" role="toolbar" aria-label="字段快捷操作" @click.stop>
      <a-tooltip :title="field.required ? '取消必填' : '设为必填'">
        <button
          type="button"
          class="ff-act-btn"
          :class="{ 'is-req-on': field.required }"
          :aria-label="field.required ? '取消必填' : '设为必填'"
          :aria-pressed="Boolean(field.required)"
          @click="$emit('toggle-required')"
        >
          <span class="req-glyph" aria-hidden="true">*</span>
        </button>
      </a-tooltip>
      <a-tooltip :title="field.span === 'full' ? '恢复单列宽度' : '切换为整行跨列'">
        <button
          type="button"
          class="ff-act-btn"
          :class="{ 'is-active': field.span === 'full' }"
          :aria-label="field.span === 'full' ? '恢复单列宽度' : '切换为整行跨列'"
          :aria-pressed="field.span === 'full'"
          @click="$emit('toggle-span')"
        >
          <ColumnWidthOutlined />
        </button>
      </a-tooltip>
      <span class="ff-act-sep" aria-hidden="true" />
      <a-tooltip title="上移字段">
        <button
          type="button"
          class="ff-act-btn"
          :disabled="isFirst"
          aria-label="上移字段"
          @click="$emit('move-up')"
        >
          <ArrowUpOutlined />
        </button>
      </a-tooltip>
      <a-tooltip title="下移字段">
        <button
          type="button"
          class="ff-act-btn"
          :disabled="isLast"
          aria-label="下移字段"
          @click="$emit('move-down')"
        >
          <ArrowDownOutlined />
        </button>
      </a-tooltip>
      <a-tooltip title="复制字段 (Ctrl+D)">
        <button
          type="button"
          class="ff-act-btn"
          aria-label="复制字段"
          @click="$emit('duplicate')"
        >
          <CopyOutlined />
        </button>
      </a-tooltip>
      <a-tooltip title="删除字段 (Delete)">
        <button
          type="button"
          class="ff-act-btn danger"
          aria-label="删除字段"
          @click="$emit('remove')"
        >
          <DeleteOutlined />
        </button>
      </a-tooltip>
    </div>

    <!-- 卡片头部：拖拽把手 + 控件图标 + 字段标签 + 类型胶囊 -->
    <div class="ff-head">
      <span class="ff-drag-handle" title="按住拖拽调整顺序" aria-label="按住拖拽调整顺序">
        <HolderOutlined />
      </span>
      <span class="ff-icon-badge" aria-hidden="true">
        <component :is="widgetIcon" />
      </span>
      <div class="ff-label-wrap">
        <span class="ff-label" :title="field.label">
          <span v-if="field.required" class="ff-req-star" aria-hidden="true">*</span>{{ field.label || '未命名字段' }}
        </span>
      </div>
      <div class="ff-head-tags">
        <span v-if="field.required" class="ff-req-pill">必填</span>
        <span v-if="field.span === 'full'" class="ff-span-pill">整行</span>
        <span class="ff-type-pill">{{ meta.label }}</span>
      </div>
    </div>

    <!-- 拟真控件预览区 -->
    <div class="ff-preview">
      <!-- 下拉选择 -->
      <template v-if="widgetType === 'SELECT'">
        <div class="mock-input mock-select">
          <span class="mock-placeholder">{{ placeholderText }}</span>
          <DownOutlined class="mock-suffix-icon" />
        </div>
        <div v-if="optionPreviewList.length" class="mock-option-chips">
          <span v-for="(opt, idx) in optionPreviewList" :key="idx" class="mock-chip">{{ opt }}</span>
          <span v-if="extraOptionsCount > 0" class="mock-chip muted">+{{ extraOptionsCount }}</span>
        </div>
      </template>

      <!-- 多项选择 -->
      <template v-else-if="widgetType === 'CHECKBOX'">
        <div class="mock-checkbox-group">
          <div v-for="(opt, idx) in checkboxPreviewList" :key="idx" class="mock-checkbox-item">
            <span class="mock-checkbox-box" :class="{ checked: idx === 0 }" />
            <span class="mock-checkbox-text">{{ opt }}</span>
          </div>
          <span v-if="extraOptionsCount > 0" class="mock-chip muted">+{{ extraOptionsCount }}</span>
        </div>
      </template>

      <!-- 数字输入 -->
      <template v-else-if="widgetType === 'NUMBER'">
        <div class="mock-input mock-number">
          <span class="mock-placeholder">{{ placeholderText }}</span>
          <span v-if="rangeBadge" class="mock-range-badge tabular-num">{{ rangeBadge }}</span>
          <span class="mock-stepper">↕</span>
        </div>
      </template>

      <!-- 日期选择 -->
      <template v-else-if="widgetType === 'DATE'">
        <div class="mock-input">
          <span class="mock-placeholder mono-text">{{ placeholderText }}</span>
          <CalendarOutlined class="mock-suffix-icon" />
        </div>
      </template>

      <!-- 经纬度 -->
      <template v-else-if="widgetType === 'GEO_POINT'">
        <div class="mock-input">
          <EnvironmentOutlined class="mock-prefix-icon" />
          <span class="mock-placeholder mono-text">{{ placeholderText }}</span>
        </div>
      </template>

      <!-- 文件上传 -->
      <template v-else-if="widgetType === 'FILE'">
        <div class="mock-upload-zone">
          <UploadOutlined class="mock-upload-icon" />
          <span>{{ placeholderText }}</span>
        </div>
      </template>

      <!-- 富文本 -->
      <template v-else-if="widgetType === 'RICHTEXT'">
        <div class="mock-richtext">
          <div class="mock-rt-toolbar">
            <span>B</span><span>I</span><span>U</span><span class="rt-sep" /><span>H1</span><span>≡</span>
          </div>
          <div class="mock-rt-body">{{ placeholderText }}</div>
        </div>
      </template>

      <!-- 嵌套表格 -->
      <template v-else-if="widgetType === 'SUB_TABLE'">
        <div class="mock-subtable">
          <div class="mock-st-head">
            <span>#</span><span>明细项</span><span>数值 / 说明</span>
          </div>
          <div class="mock-st-row">
            <span>1</span><span class="mock-skeleton-bar" /><span class="mock-skeleton-bar short" />
          </div>
        </div>
      </template>

      <!-- 默认：单行文本 -->
      <template v-else>
        <div class="mock-input">
          <span class="mock-placeholder">{{ placeholderText }}</span>
        </div>
      </template>
    </div>

    <!-- 底部元信息行：等宽 Key + 校验/规则徽标 -->
    <div class="ff-foot">
      <span class="ff-key-slot mono-text" :class="{ 'is-dup': hasDuplicateKey }" :title="hasDuplicateKey ? '存在重复字段标识 Key' : field.key">
        <span class="ff-key-hash">#</span>{{ field.key || 'unnamed' }}
      </span>
      <div class="ff-foot-badges">
        <span v-if="hasDuplicateKey" class="ff-micro-badge danger" title="字段 Key 与其他字段重复">Key重复</span>
        <span v-if="field.pattern" class="ff-micro-badge info" :title="`正则校验: ${field.pattern}`">正则</span>
        <span v-if="linkedRuleCount > 0" class="ff-micro-badge warn tabular-num" :title="`已关联 ${linkedRuleCount} 条跨字段逻辑规则`">
          联动 ×{{ linkedRuleCount }}
        </span>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import {
  HolderOutlined,
  ColumnWidthOutlined,
  ArrowUpOutlined,
  ArrowDownOutlined,
  CopyOutlined,
  DeleteOutlined,
  DownOutlined,
  CalendarOutlined,
  EnvironmentOutlined,
  UploadOutlined,
  FontSizeOutlined,
  FieldNumberOutlined,
  CheckSquareOutlined,
  MenuOutlined,
  FileTextOutlined,
  TableOutlined
} from '@ant-design/icons-vue'
import { getWidgetMeta, type FormFieldSchema } from './formWidgets'

const props = defineProps<{
  field: FormFieldSchema
  index: number
  selected: boolean
  isFirst: boolean
  isLast: boolean
  dragging?: boolean
  dropPosition?: 'before' | 'after' | null
  linkedRuleCount?: number
  hasDuplicateKey?: boolean
}>()

const emit = defineEmits<{
  (e: 'select'): void
  (e: 'toggle-required'): void
  (e: 'toggle-span'): void
  (e: 'move-up'): void
  (e: 'move-down'): void
  (e: 'duplicate'): void
  (e: 'remove'): void
  (e: 'drag-start', event: DragEvent): void
  (e: 'drag-end'): void
  (e: 'drag-over', payload: { index: number; position: 'before' | 'after' }): void
  (e: 'drag-leave'): void
  (e: 'drop-on', payload: { index: number; position: 'before' | 'after'; event: DragEvent }): void
}>()

const widgetType = computed(() => (props.field.widget || 'INPUT').toUpperCase())
const meta = computed(() => getWidgetMeta(widgetType.value))

const iconMap: Record<string, any> = {
  INPUT: FontSizeOutlined,
  NUMBER: FieldNumberOutlined,
  SELECT: MenuOutlined,
  CHECKBOX: CheckSquareOutlined,
  DATE: CalendarOutlined,
  FILE: UploadOutlined,
  RICHTEXT: FileTextOutlined,
  SUB_TABLE: TableOutlined,
  GEO_POINT: EnvironmentOutlined
}

const widgetIcon = computed(() => iconMap[widgetType.value] || FontSizeOutlined)

const placeholderText = computed(() => {
  if (props.field.placeholder && props.field.placeholder.trim()) return props.field.placeholder
  if (widgetType.value === 'INPUT' && props.field.label) return `请输入${props.field.label}`
  if (widgetType.value === 'SELECT' && props.field.label) return `请选择${props.field.label}`
  return meta.value.defaultPlaceholder
})

const rawOptions = computed(() => (Array.isArray(props.field.options) ? props.field.options.filter(Boolean) : []))
const optionPreviewList = computed(() => rawOptions.value.slice(0, 3))
const checkboxPreviewList = computed(() => (rawOptions.value.length ? rawOptions.value.slice(0, 3) : ['选项一', '选项二', '选项三']))
const extraOptionsCount = computed(() => Math.max(0, rawOptions.value.length - 3))

const rangeBadge = computed(() => {
  const hasMin = props.field.min !== undefined && props.field.min !== null && String(props.field.min) !== ''
  const hasMax = props.field.max !== undefined && props.field.max !== null && String(props.field.max) !== ''
  if (hasMin && hasMax) return `${props.field.min} ~ ${props.field.max}`
  if (hasMin) return `≥ ${props.field.min}`
  if (hasMax) return `≤ ${props.field.max}`
  return ''
})

const resolvePosition = (e: DragEvent): 'before' | 'after' => {
  const rect = (e.currentTarget as HTMLElement).getBoundingClientRect()
  const relY = e.clientY - rect.top
  return relY < rect.height / 2 ? 'before' : 'after'
}

const onDragStart = (e: DragEvent) => {
  emit('drag-start', e)
}

const onDragOver = (e: DragEvent) => {
  emit('drag-over', { index: props.index, position: resolvePosition(e) })
}

const onDrop = (e: DragEvent) => {
  emit('drop-on', { index: props.index, position: resolvePosition(e), event: e })
}
</script>

<style scoped>
.ff-card {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 13px 14px 11px 16px;
  border-radius: 10px;
  background: linear-gradient(180deg, rgba(17, 31, 58, 0.96), rgba(12, 24, 48, 0.98));
  border: 1px solid var(--color-border);
  box-shadow: 0 6px 18px rgba(2, 6, 18, 0.34);
  cursor: pointer;
  user-select: none;
  transition: border-color 0.16s ease, box-shadow 0.16s ease, background 0.16s ease, opacity 0.16s ease;
}

.ff-card.is-full {
  grid-column: 1 / -1;
}

.ff-card:hover {
  border-color: var(--color-border-strong);
  background: linear-gradient(180deg, rgba(23, 41, 75, 0.96), rgba(15, 30, 58, 0.98));
  box-shadow: 0 10px 26px rgba(2, 6, 18, 0.44);
}

.ff-card.selected {
  border-color: var(--color-secondary);
  background: linear-gradient(180deg, rgba(23, 45, 86, 0.98), rgba(14, 30, 60, 0.99));
  box-shadow:
    0 0 0 1px rgba(104, 159, 255, 0.62),
    0 0 0 4px rgba(22, 93, 255, 0.18),
    0 14px 32px rgba(2, 6, 18, 0.52);
}

.ff-card.is-dragging {
  opacity: 0.42;
  transform: scale(0.985);
}

/* 拖拽插入指示线 */
.ff-card.drop-before::before,
.ff-card.drop-after::after {
  content: '';
  position: absolute;
  left: 8px;
  right: 8px;
  height: 3px;
  border-radius: 999px;
  background: linear-gradient(90deg, #689fff, #38bdf8);
  box-shadow: 0 0 12px rgba(104, 159, 255, 0.85);
  z-index: 10;
  pointer-events: none;
}

.ff-card.drop-before::before {
  top: -8px;
}

.ff-card.drop-after::after {
  bottom: -8px;
}

/* 左侧色标指示条 */
.ff-accent-bar {
  position: absolute;
  left: 0;
  top: 10px;
  bottom: 10px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: var(--widget-accent, #689fff);
  opacity: 0.72;
  transition: opacity 0.16s ease, box-shadow 0.16s ease;
}

.ff-card:hover .ff-accent-bar,
.ff-card.selected .ff-accent-bar {
  opacity: 1;
  box-shadow: 0 0 10px color-mix(in srgb, var(--widget-accent, #689fff) 65%, transparent);
}

/* 悬浮快捷操作胶囊 */
.ff-hover-actions {
  position: absolute;
  top: -16px;
  right: 10px;
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 3px 5px;
  border-radius: 8px;
  background: rgba(12, 24, 48, 0.98);
  border: 1px solid var(--color-border-strong);
  box-shadow: 0 8px 22px rgba(2, 6, 18, 0.56);
  backdrop-filter: blur(10px);
  opacity: 0;
  pointer-events: none;
  transform: translateY(2px);
  transition: opacity 0.15s ease, transform 0.15s ease;
  z-index: 8;
}

.ff-card:hover .ff-hover-actions,
.ff-card.selected .ff-hover-actions,
.ff-card:focus-within .ff-hover-actions {
  opacity: 1;
  pointer-events: auto;
  transform: translateY(0);
}

.ff-act-btn {
  width: 24px;
  height: 24px;
  border: none;
  background: transparent;
  border-radius: 6px;
  color: var(--text-muted);
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  transition: background 0.12s ease, color 0.12s ease;
}

.ff-act-btn:hover:not(:disabled) {
  background: rgba(104, 159, 255, 0.16);
  color: #ffffff;
}

.ff-act-btn:disabled {
  opacity: 0.32;
  cursor: not-allowed;
}

.ff-act-btn.is-active {
  background: rgba(22, 93, 255, 0.28);
  color: #93c5fd;
}

.ff-act-btn.is-req-on {
  background: rgba(248, 113, 113, 0.18);
  color: #fda4af;
}

.ff-act-btn.danger:hover {
  background: rgba(248, 113, 113, 0.18);
  color: #fca5a5;
}

.req-glyph {
  font-size: 16px;
  line-height: 1;
  font-weight: 700;
  margin-top: 3px;
}

.ff-act-sep {
  width: 1px;
  height: 12px;
  background: var(--color-border);
  margin: 0 2px;
}

/* 头部 */
.ff-head {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.ff-drag-handle {
  color: var(--color-faint);
  font-size: 13px;
  cursor: grab;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 22px;
  border-radius: 4px;
  margin-left: -6px;
  opacity: 0.6;
  transition: opacity 0.14s ease, color 0.14s ease, background 0.14s ease;
}

.ff-card:hover .ff-drag-handle,
.ff-card.selected .ff-drag-handle {
  opacity: 1;
  color: var(--text-secondary);
  background: rgba(104, 159, 255, 0.1);
}

.ff-drag-handle:active {
  cursor: grabbing;
}

.ff-icon-badge {
  width: 24px;
  height: 24px;
  border-radius: 6px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12.5px;
  flex-shrink: 0;
  color: var(--widget-accent, #689fff);
  background: color-mix(in srgb, var(--widget-accent, #689fff) 16%, rgba(10, 16, 34, 0.85));
  border: 1px solid color-mix(in srgb, var(--widget-accent, #689fff) 32%, transparent);
}

.ff-label-wrap {
  flex: 1;
  min-width: 0;
}

.ff-label {
  display: block;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-primary);
  line-height: 1.3;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ff-req-star {
  color: #f87171;
  margin-right: 3px;
  font-weight: 700;
}

.ff-head-tags {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  flex-shrink: 0;
}

.ff-req-pill {
  font-size: 10px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 4px;
  color: #fda4af;
  background: rgba(251, 113, 133, 0.13);
  border: 1px solid rgba(251, 113, 133, 0.3);
  white-space: nowrap;
}

.ff-type-pill {
  font-size: 10.5px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 5px;
  color: var(--widget-accent, #7fb0ff);
  background: color-mix(in srgb, var(--widget-accent, #689fff) 14%, transparent);
  border: 1px solid color-mix(in srgb, var(--widget-accent, #689fff) 30%, transparent);
  white-space: nowrap;
}

.ff-span-pill {
  font-size: 10px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 4px;
  color: #93c5fd;
  background: rgba(22, 93, 255, 0.18);
  border: 1px solid rgba(104, 159, 255, 0.32);
}

/* 拟真控件预览区 */
.ff-preview {
  pointer-events: none;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.mock-input {
  height: 34px;
  padding: 0 10px;
  border-radius: 7px;
  background: rgba(10, 16, 34, 0.78);
  border: 1px solid rgba(38, 63, 102, 0.85);
  display: flex;
  align-items: center;
  gap: 7px;
  transition: border-color 0.16s ease;
}

.ff-card.selected .mock-input {
  border-color: rgba(104, 159, 255, 0.34);
}

.mock-placeholder {
  flex: 1;
  font-size: 12px;
  color: #6b81a4;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mock-prefix-icon,
.mock-suffix-icon {
  font-size: 12px;
  color: #6b81a4;
  flex-shrink: 0;
}

.mock-range-badge {
  font-size: 10.5px;
  color: #6ee7b7;
  background: rgba(52, 211, 153, 0.12);
  border: 1px solid rgba(52, 211, 153, 0.25);
  border-radius: 5px;
  padding: 1px 6px;
  white-space: nowrap;
}

.mock-stepper {
  font-size: 11px;
  color: #5b7294;
  line-height: 1;
}

.mock-option-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.mock-chip {
  font-size: 10.5px;
  color: #c4b5fd;
  background: rgba(167, 139, 250, 0.12);
  border: 1px solid rgba(167, 139, 250, 0.24);
  border-radius: 5px;
  padding: 1px 7px;
  max-width: 110px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mock-chip.muted {
  color: var(--text-muted);
  background: rgba(142, 163, 194, 0.1);
  border-color: rgba(104, 159, 255, 0.18);
}

.mock-checkbox-group {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  min-height: 34px;
  padding: 6px 10px;
  border-radius: 8px;
  background: rgba(7, 16, 33, 0.45);
  border: 1px solid rgba(104, 159, 255, 0.12);
}

.mock-checkbox-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  color: var(--text-secondary);
}

.mock-checkbox-box {
  width: 13px;
  height: 13px;
  border-radius: 3px;
  border: 1.5px solid #4c6a96;
  background: rgba(12, 24, 48, 0.8);
  position: relative;
}

.mock-checkbox-box.checked {
  border-color: #a78bfa;
  background: rgba(167, 139, 250, 0.28);
}

.mock-checkbox-box.checked::after {
  content: '';
  position: absolute;
  left: 3px;
  top: 1px;
  width: 4px;
  height: 7px;
  border: solid #e9d5ff;
  border-width: 0 1.6px 1.6px 0;
  transform: rotate(45deg);
}

.mock-upload-zone {
  height: 40px;
  border-radius: 8px;
  border: 1px dashed rgba(56, 189, 248, 0.34);
  background: rgba(56, 189, 248, 0.05);
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  font-size: 12px;
  color: #7dd3fc;
}

.mock-upload-icon {
  font-size: 13px;
}

.mock-richtext {
  border-radius: 8px;
  overflow: hidden;
  border: 1px solid rgba(104, 159, 255, 0.15);
  background: rgba(7, 16, 33, 0.62);
}

.mock-rt-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 4px 10px;
  font-size: 10.5px;
  font-weight: 600;
  color: #7890b5;
  background: rgba(17, 31, 58, 0.65);
  border-bottom: 1px solid rgba(104, 159, 255, 0.12);
}

.rt-sep {
  width: 1px;
  height: 10px;
  background: rgba(104, 159, 255, 0.2);
}

.mock-rt-body {
  padding: 8px 10px;
  min-height: 42px;
  font-size: 12px;
  color: #6b81a4;
}

.mock-subtable {
  border-radius: 8px;
  overflow: hidden;
  border: 1px solid rgba(104, 159, 255, 0.15);
  background: rgba(7, 16, 33, 0.62);
  font-size: 11px;
}

.mock-st-head {
  display: grid;
  grid-template-columns: 28px 1fr 1fr;
  padding: 5px 10px;
  background: rgba(17, 31, 58, 0.72);
  border-bottom: 1px solid rgba(104, 159, 255, 0.12);
  color: #8ea3c2;
  font-weight: 600;
}

.mock-st-row {
  display: grid;
  grid-template-columns: 28px 1fr 1fr;
  align-items: center;
  padding: 7px 10px;
  color: #6b81a4;
}

.mock-skeleton-bar {
  display: inline-block;
  height: 7px;
  width: 72%;
  border-radius: 999px;
  background: rgba(104, 159, 255, 0.16);
}

.mock-skeleton-bar.short {
  width: 50%;
}

/* 底部元信息行 */
.ff-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  min-height: 20px;
}

.ff-key-slot {
  font-size: 11px;
  color: var(--color-faint);
  background: rgba(7, 16, 33, 0.45);
  border: 1px solid rgba(104, 159, 255, 0.1);
  border-radius: 5px;
  padding: 1px 7px;
  max-width: 65%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ff-key-slot.is-dup {
  color: #fca5a5;
  border-color: rgba(248, 113, 113, 0.45);
  background: rgba(248, 113, 113, 0.1);
}

.ff-key-hash {
  opacity: 0.55;
  margin-right: 3px;
}

.ff-foot-badges {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  flex-shrink: 0;
}

.ff-micro-badge {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 4px;
  font-weight: 500;
  white-space: nowrap;
}

.ff-micro-badge.info {
  color: #93c5fd;
  background: rgba(59, 130, 246, 0.14);
  border: 1px solid rgba(96, 165, 250, 0.28);
}

.ff-micro-badge.warn {
  color: #fcd34d;
  background: rgba(251, 191, 36, 0.12);
  border: 1px solid rgba(251, 191, 36, 0.28);
}

.ff-micro-badge.danger {
  color: #fca5a5;
  background: rgba(248, 113, 113, 0.14);
  border: 1px solid rgba(248, 113, 113, 0.34);
}
</style>
