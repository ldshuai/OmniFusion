<template>
  <section class="clarify-card" role="region" aria-label="信息确认">
    <header class="clarify-head">
      <span class="clarify-badge" :class="'type-' + normalizedType">{{ typeLabel }}</span>
      <span class="clarify-hint">请确认以下信息以继续执行</span>
    </header>

    <p v-if="request.context" class="clarify-context">{{ request.context }}</p>
    <div class="clarify-question">{{ request.question }}</div>

    <!-- 模式 1: choice_with_other (v1) -->
    <div v-if="request.inputMode === 'choice_with_other' && request.options?.length" class="clarify-options">
      <button
        v-for="opt in request.options"
        :key="opt.id"
        type="button"
        class="clarify-opt-btn"
        :disabled="submitting"
        @click="chooseOption(opt)"
      >
        <span class="clarify-opt-label">{{ opt.label }}</span>
        <ArrowRightOutlined class="clarify-opt-arrow" />
      </button>

      <div class="clarify-other">
        <button
          v-if="!showOther"
          type="button"
          class="clarify-other-toggle"
          :disabled="submitting"
          @click="showOther = true"
        >
          其他（自定义补充）
        </button>
        <div v-else class="clarify-free-box">
          <textarea
            v-model="freeText"
            class="clarify-textarea"
            rows="2"
            :disabled="submitting"
            placeholder="请输入自定义说明，按 Ctrl/⌘ + Enter 提交"
            @keydown="onShortcutSubmit"
          />
          <div class="clarify-actions">
            <button type="button" class="clarify-btn-ghost" :disabled="submitting" @click="showOther = false">
              取消
            </button>
            <button
              type="button"
              class="clarify-btn-primary"
              :disabled="submitting || !freeText.trim()"
              @click="submitFreeText"
            >
              {{ submitting ? '提交中…' : '提交回复' }}
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- 模式 2: form (v2) -->
    <form
      v-else-if="request.inputMode === 'form' && request.fields?.length"
      class="clarify-form"
      @submit.prevent="submitForm"
    >
      <div v-for="field in request.fields" :key="field.name" class="clarify-field">
        <label class="clarify-label" :for="'cf-' + field.name">
          <span>{{ field.label }}</span>
          <span v-if="field.required" class="clarify-req">*</span>
        </label>
        <small v-if="field.description" class="clarify-desc">{{ field.description }}</small>

        <textarea
          v-if="field.type === 'textarea'"
          :id="'cf-' + field.name"
          v-model="formValues[field.name]"
          class="clarify-textarea"
          rows="2"
          :disabled="submitting"
          :placeholder="field.placeholder || '请输入' + field.label"
        />

        <input
          v-else-if="field.type === 'number'"
          :id="'cf-' + field.name"
          v-model="formValues[field.name]"
          type="number"
          step="any"
          class="clarify-input"
          :disabled="submitting"
          :placeholder="field.placeholder || '请输入数值'"
        />

        <input
          v-else-if="field.type === 'date'"
          :id="'cf-' + field.name"
          v-model="formValues[field.name]"
          type="date"
          class="clarify-input"
          :disabled="submitting"
        />

        <label v-else-if="field.type === 'checkbox'" class="clarify-check">
          <input
            :id="'cf-' + field.name"
            v-model="formValues[field.name]"
            type="checkbox"
            :disabled="submitting"
          />
          <span>{{ field.placeholder || '是' }}</span>
        </label>

        <select
          v-else-if="field.type === 'select' && field.options?.length"
          :id="'cf-' + field.name"
          v-model="formValues[field.name]"
          class="clarify-select"
          :disabled="submitting"
        >
          <option value="">请选择…</option>
          <option v-for="opt in field.options" :key="opt.id" :value="opt.value">
            {{ opt.label }}
          </option>
        </select>

        <div v-else-if="field.type === 'multi_select' && field.options?.length" class="clarify-chips">
          <button
            v-for="opt in field.options"
            :key="opt.id"
            type="button"
            class="clarify-chip"
            :class="{ selected: isMultiSelected(field.name, opt.value) }"
            :disabled="submitting"
            @click="toggleMulti(field.name, opt.value)"
          >
            {{ opt.label }}
          </button>
        </div>

        <input
          v-else
          :id="'cf-' + field.name"
          v-model="formValues[field.name]"
          type="text"
          class="clarify-input"
          :disabled="submitting"
          :placeholder="field.placeholder || '请输入' + field.label"
        />

        <span v-if="fieldErrors[field.name]" class="clarify-err">{{ fieldErrors[field.name] }}</span>
      </div>

      <div class="clarify-actions">
        <span class="clarify-foot-tip">也可直接在下方输入框自由回复</span>
        <button type="submit" class="clarify-btn-primary" :disabled="submitting">
          {{ submitting ? '提交中…' : '提交确认' }}
        </button>
      </div>
    </form>

    <!-- 模式 3: free_text (v1) -->
    <div v-else class="clarify-free-box">
      <textarea
        v-model="freeText"
        class="clarify-textarea"
        rows="2"
        :disabled="submitting"
        placeholder="请输入补充信息，按 Ctrl/⌘ + Enter 提交"
        @keydown="onShortcutSubmit"
      />
      <div class="clarify-actions">
        <span class="clarify-foot-tip">也可直接在下方输入框自由回复</span>
        <button
          type="button"
          class="clarify-btn-primary"
          :disabled="submitting || !freeText.trim()"
          @click="submitFreeText"
        >
          {{ submitting ? '提交中…' : '提交回复' }}
        </button>
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ArrowRightOutlined } from '@ant-design/icons-vue'
import type { ClarificationField, ClarificationOption, ClarificationRequest, HumanInputResponse } from '../../api/aiV2'

const props = defineProps<{
  request: ClarificationRequest
  submitting?: boolean
}>()

const emit = defineEmits<{
  (e: 'submit', payload: { text: string; response: HumanInputResponse }): void
}>()

const freeText = ref('')
const showOther = ref(false)
const formValues = reactive<Record<string, any>>({})
const fieldErrors = reactive<Record<string, string>>({})

const TYPE_LABELS: Record<string, string> = {
  missing_info: '补充信息',
  ambiguous_requirement: '需求确认',
  approach_choice: '方案选择',
  risk_confirmation: '风险确认',
  suggestion: '建议确认',
}

const normalizedType = computed(() => props.request.clarificationType || 'missing_info')
const typeLabel = computed(() => TYPE_LABELS[normalizedType.value] || '信息确认')

function initForm(fields?: ClarificationField[]) {
  for (const key of Object.keys(formValues)) delete formValues[key]
  for (const key of Object.keys(fieldErrors)) delete fieldErrors[key]
  freeText.value = ''
  showOther.value = false
  if (!fields?.length) return
  for (const f of fields) {
    if (f.type === 'checkbox') {
      formValues[f.name] = Boolean(f.default)
    } else if (f.type === 'multi_select') {
      formValues[f.name] = Array.isArray(f.default) ? [...f.default] : []
    } else {
      formValues[f.name] = f.default !== undefined && f.default !== null ? String(f.default) : ''
    }
  }
}

watch(() => props.request, (req) => initForm(req.fields), { immediate: true })

function isMultiSelected(name: string, val: string): boolean {
  return Array.isArray(formValues[name]) && formValues[name].includes(val)
}

function toggleMulti(name: string, val: string) {
  const cur: string[] = Array.isArray(formValues[name]) ? [...formValues[name]] : []
  const idx = cur.indexOf(val)
  if (idx >= 0) cur.splice(idx, 1)
  else cur.push(val)
  formValues[name] = cur
  delete fieldErrors[name]
}

function chooseOption(opt: ClarificationOption) {
  if (props.submitting) return
  emit('submit', {
    text: opt.label,
    response: {
      version: 1,
      kind: 'human_input_response',
      source: props.request.source || 'ask_clarification',
      requestId: props.request.requestId,
      responseKind: 'option',
      optionId: opt.id,
      value: opt.value,
    },
  })
}

function submitFreeText() {
  const text = freeText.value.trim()
  if (!text || props.submitting) return
  emit('submit', {
    text,
    response: {
      version: 1,
      kind: 'human_input_response',
      source: props.request.source || 'ask_clarification',
      requestId: props.request.requestId,
      responseKind: 'text',
      value: text,
    },
  })
}

function onShortcutSubmit(e: KeyboardEvent) {
  if ((e.metaKey || e.ctrlKey) && e.key === 'Enter') {
    e.preventDefault()
    submitFreeText()
  }
}

function submitForm() {
  if (props.submitting || !props.request.fields?.length) return
  for (const key of Object.keys(fieldErrors)) delete fieldErrors[key]
  const lines: string[] = []
  let hasError = false

  for (const f of props.request.fields) {
    const raw = formValues[f.name]
    if (f.type === 'checkbox') {
      lines.push(`${f.label}：${raw ? '是' : '否'}`)
      continue
    }
    if (f.type === 'multi_select') {
      const selected: string[] = Array.isArray(raw) ? raw : []
      if (f.required && selected.length === 0) {
        fieldErrors[f.name] = `请至少选择一项${f.label}`
        hasError = true
        continue
      }
      if (selected.length > 0) {
        const labels = selected.map((v) => f.options?.find((o) => o.value === v)?.label || v)
        lines.push(`${f.label}：${labels.join('、')}`)
      }
      continue
    }
    const textVal = raw === undefined || raw === null ? '' : String(raw).trim()
    if (f.required && !textVal) {
      fieldErrors[f.name] = `请填写${f.label}`
      hasError = true
      continue
    }
    if (textVal) {
      const displayVal = f.type === 'select'
        ? (f.options?.find((o) => o.value === textVal)?.label || textVal)
        : textVal
      lines.push(`${f.label}：${displayVal}`)
    }
  }

  if (hasError) return
  const summary = lines.length > 0 ? lines.join('\n') : '已确认默认配置'
  emit('submit', {
    text: summary,
    response: {
      version: 1,
      kind: 'human_input_response',
      source: props.request.source || 'ask_clarification',
      requestId: props.request.requestId,
      responseKind: 'text',
      value: summary,
    },
  })
}
</script>

<style scoped>
.clarify-card {
  margin: 12px 0 8px;
  padding: 14px 16px;
  border-radius: 12px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-2, rgba(255, 255, 255, 0.03));
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.clarify-head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.clarify-badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 600;
  background: var(--brand-soft, rgba(59, 130, 246, 0.16));
  color: var(--color-info, #60a5fa);
}
.clarify-badge.type-risk_confirmation {
  background: rgba(245, 158, 11, 0.16);
  color: #f59e0b;
}
.clarify-hint {
  font-size: 12px;
  color: var(--color-text-muted);
}
.clarify-context {
  margin: 0;
  font-size: 13px;
  color: var(--color-text-dim);
  line-height: 1.5;
}
.clarify-question {
  font-size: 14px;
  font-weight: 550;
  color: var(--color-foreground);
  line-height: 1.5;
  white-space: pre-wrap;
}
.clarify-options {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.clarify-opt-btn {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
  padding: 9px 12px;
  border-radius: 9px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-1, rgba(255, 255, 255, 0.02));
  color: var(--color-foreground);
  text-align: left;
  transition: border-color 0.15s ease, background 0.15s ease;
}
.clarify-opt-btn:not(:disabled):hover {
  border-color: var(--color-info);
  background: var(--brand-soft, rgba(59, 130, 246, 0.12));
  color: var(--color-foreground);
}
.clarify-opt-label {
  flex: 1;
  line-height: 1.4;
}
.clarify-opt-arrow {
  font-size: 12px;
  color: var(--color-text-muted);
  flex: none;
}
.clarify-other-toggle {
  display: inline-flex;
  align-items: center;
  padding: 4px 2px;
  font-size: 13px;
  color: var(--color-text-muted);
}
.clarify-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.clarify-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.clarify-label {
  font-size: 13px;
  font-weight: 500;
  color: var(--color-foreground);
  display: flex;
  align-items: center;
  gap: 4px;
}
.clarify-req {
  color: #f87171;
}
.clarify-desc {
  font-size: 12px;
  color: var(--color-text-muted);
}
.clarify-input,
.clarify-select,
.clarify-textarea {
  width: 100%;
  padding: 7px 10px;
  border-radius: 8px;
  border: 1px solid var(--color-border);
  background: var(--color-background);
  color: var(--color-foreground);
  font: inherit;
  font-size: 13px;
  outline: none;
}
.clarify-input:focus,
.clarify-select:focus,
.clarify-textarea:focus {
  border-color: var(--color-info);
}
.clarify-textarea {
  resize: vertical;
  min-height: 56px;
}
.clarify-check {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--color-foreground);
  cursor: pointer;
}
.clarify-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.clarify-chip {
  padding: 5px 10px;
  border-radius: 999px;
  border: 1px solid var(--color-border);
  background: var(--color-background);
  color: var(--color-text-dim);
  font-size: 12px;
}
.clarify-chip.selected {
  border-color: var(--color-info);
  background: var(--brand-soft, rgba(59, 130, 246, 0.16));
  color: var(--color-info);
}
.clarify-err {
  font-size: 12px;
  color: #f87171;
}
.clarify-free-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.clarify-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
  margin-top: 2px;
}
.clarify-foot-tip {
  margin-right: auto;
  font-size: 12px;
  color: var(--color-text-muted);
}
.clarify-btn-ghost {
  padding: 6px 12px;
  border-radius: 8px;
  border: 1px solid var(--color-border);
  font-size: 13px;
  color: var(--color-text-muted);
}
.clarify-btn-primary {
  padding: 6px 14px;
  border-radius: 8px;
  background: var(--color-info, #3b82f6);
  color: #fff;
  font-size: 13px;
  font-weight: 500;
}
.clarify-btn-primary:not(:disabled):hover {
  opacity: 0.92;
  color: #fff;
}
</style>
