<template>
  <section class="approval-card" role="region" aria-label="高风险操作审批">
    <header class="approval-head">
      <span class="approval-badge" :class="'risk-' + overallRisk">
        {{ overallRisk === 'high' ? '高风险 · 强制确认' : '操作待确认' }}
      </span>
      <span class="approval-count">
        {{ request.actions.length > 1 ? `共 ${request.actions.length} 项待审批操作` : '执行前请核对工具与参数' }}
      </span>
    </header>

    <div class="approval-list">
      <div v-for="(action, idx) in request.actions" :key="action.requestId" class="approval-item">
        <div class="approval-item-head">
          <strong class="approval-title">
            <span v-if="request.actions.length > 1" class="approval-idx">#{{ idx + 1 }}</span>
            {{ action.displayName || action.shortToolName }}
          </strong>
          <code class="approval-code">{{ action.shortToolName }}</code>
          <span v-if="action.riskLevel === 'high'" class="approval-tag-high">高危</span>
          <button
            v-if="canEdit && !isBatch"
            type="button"
            class="approval-edit-toggle"
            :disabled="submitting"
            @click="toggleEditMode(action)"
          >
            {{ editingMap[action.requestId] ? '退出编辑' : '编辑参数' }}
          </button>
        </div>

        <p v-if="action.reason" class="approval-reason">{{ action.reason }}</p>

        <!-- 编辑态：按 argsSchema 渲染字段表单或 JSON 对象编辑器 -->
        <div v-if="editingMap[action.requestId]" class="approval-editor">
          <div v-if="action.sensitiveFields?.length" class="approval-warn">
            检测到敏感字段（{{ action.sensitiveFields.join(', ') }}）已脱敏为 ***。提交修改后的参数前请重新填写有效值，或退出编辑直接批准原参数。
          </div>

          <template v-if="schemaFields(action).length">
            <div v-for="field in schemaFields(action)" :key="field.name" class="approval-field">
              <label class="approval-field-label" :for="'ap-' + action.requestId + '-' + field.name">
                <span>{{ field.title || field.name }}</span>
                <span v-if="field.required" class="approval-req">*</span>
                <small class="approval-field-type">{{ field.type }}</small>
              </label>
              <small v-if="field.description" class="approval-field-desc">{{ field.description }}</small>

              <select
                v-if="field.enumValues?.length"
                :id="'ap-' + action.requestId + '-' + field.name"
                v-model="editFormState[action.requestId][field.name]"
                class="approval-input"
                :disabled="submitting"
              >
                <option value="">请选择…</option>
                <option v-for="v in field.enumValues" :key="String(v)" :value="String(v)">{{ v }}</option>
              </select>

              <label v-else-if="field.type === 'boolean'" class="approval-check">
                <input
                  :id="'ap-' + action.requestId + '-' + field.name"
                  v-model="editFormState[action.requestId][field.name]"
                  type="checkbox"
                  :disabled="submitting"
                />
                <span>{{ editFormState[action.requestId][field.name] ? 'true' : 'false' }}</span>
              </label>

              <input
                v-else-if="field.type === 'integer' || field.type === 'number'"
                :id="'ap-' + action.requestId + '-' + field.name"
                v-model="editFormState[action.requestId][field.name]"
                type="number"
                :step="field.type === 'integer' ? '1' : 'any'"
                class="approval-input"
                :disabled="submitting"
              />

              <textarea
                v-else-if="field.type === 'object' || field.type === 'array'"
                :id="'ap-' + action.requestId + '-' + field.name"
                v-model="editFormState[action.requestId][field.name]"
                class="approval-json-textarea"
                rows="3"
                :disabled="submitting"
                placeholder="请输入合法 JSON"
              />

              <input
                v-else
                :id="'ap-' + action.requestId + '-' + field.name"
                v-model="editFormState[action.requestId][field.name]"
                :type="isSensitiveName(field.name) ? 'password' : 'text'"
                class="approval-input"
                :disabled="submitting"
              />
            </div>
          </template>

          <div v-else class="approval-field">
            <label class="approval-field-label">工具参数（JSON 对象）</label>
            <textarea
              v-model="rawJsonEdit[action.requestId]"
              class="approval-json-textarea"
              rows="5"
              :disabled="submitting"
            />
          </div>

          <div v-if="editErrors[action.requestId]" class="approval-err">{{ editErrors[action.requestId] }}</div>
        </div>

        <!-- 只读参数预览 -->
        <div v-else class="approval-args-wrap">
          <div class="approval-args-head">
            <span>调用参数</span>
            <small v-if="action.sensitiveFields?.length" class="approval-masked-tip">
              敏感字段已脱敏（{{ action.sensitiveFields.join(', ') }}）
            </small>
          </div>
          <pre class="approval-args">{{ formatArgs(action.args) }}</pre>
        </div>

        <!-- 批量模式下的逐项决策栏 -->
        <div v-if="isBatch" class="approval-batch-row">
          <div class="approval-seg">
            <button
              type="button"
              class="approval-seg-btn"
              :class="{ active: decisions[action.requestId]?.optionId === 'approve' }"
              :disabled="submitting"
              @click="selectBatchDecision(action, 'approve')"
            >
              批准
            </button>
            <button
              v-if="canEdit"
              type="button"
              class="approval-seg-btn"
              :class="{ active: decisions[action.requestId]?.optionId === 'edit' }"
              :disabled="submitting"
              @click="selectBatchDecision(action, 'edit')"
            >
              修改参数
            </button>
            <button
              v-if="canGrant(action)"
              type="button"
              class="approval-seg-btn"
              :class="{ active: decisions[action.requestId]?.optionId === 'approve_thread' }"
              :disabled="submitting"
              title="仅对本会话内完全相同的工具与参数生效"
              @click="selectBatchDecision(action, 'approve_thread')"
            >
              记住相同操作
            </button>
            <button
              type="button"
              class="approval-seg-btn danger"
              :class="{ active: decisions[action.requestId]?.optionId === 'reject' }"
              :disabled="submitting"
              @click="selectBatchDecision(action, 'reject')"
            >
              拒绝
            </button>
          </div>
          <input
            v-if="decisions[action.requestId]?.optionId === 'reject'"
            v-model="decisions[action.requestId].value"
            type="text"
            class="approval-reject-input"
            :disabled="submitting"
            maxlength="2000"
            placeholder="可选：说明拒绝原因，助手将据此调整方案"
          />
        </div>
      </div>
    </div>

    <!-- 单操作快捷操作区 -->
    <template v-if="!isBatch && singleAction">
      <div v-if="showRejectBox" class="approval-reject-box">
        <textarea
          v-model="singleRejectReason"
          class="approval-reject-textarea"
          rows="2"
          :disabled="submitting"
          maxlength="2000"
          placeholder="可选：填写拒绝原因或调整意见（如：请保留原数据源，仅预览清单）"
        />
        <div class="approval-actions">
          <button type="button" class="approval-btn-ghost" :disabled="submitting" @click="showRejectBox = false">
            返回
          </button>
          <button type="button" class="approval-btn-danger" :disabled="submitting" @click="submitSingle('reject')">
            {{ submitting ? '提交中…' : '确认拒绝' }}
          </button>
        </div>
      </div>

      <div v-else-if="editingMap[singleAction.requestId]" class="approval-actions">
        <span class="approval-foot-tip">修改后的参数将再次经过 Schema、RBAC 与业务校验</span>
        <button
          type="button"
          class="approval-btn-ghost"
          :disabled="submitting"
          @click="toggleEditMode(singleAction)"
        >
          取消编辑
        </button>
        <button type="button" class="approval-btn-primary" :disabled="submitting" @click="submitSingle('edit')">
          {{ submitting ? '提交中…' : '修改并批准' }}
        </button>
      </div>

      <div v-else class="approval-actions">
        <span class="approval-foot-tip">批准后仍会执行平台实时权限与业务校验</span>
        <button type="button" class="approval-btn-danger-outline" :disabled="submitting" @click="showRejectBox = true">
          拒绝
        </button>
        <button
          v-if="canGrant(singleAction)"
          type="button"
          class="approval-btn-ghost"
          :disabled="submitting"
          title="仅对本会话内完全相同的工具与参数生效"
          @click="submitSingle('approve_thread')"
        >
          本会话记住相同操作
        </button>
        <button type="button" class="approval-btn-primary" :disabled="submitting" @click="submitSingle('approve')">
          {{ submitting ? '提交中…' : '批准执行' }}
        </button>
      </div>
    </template>

    <!-- 多操作批量提交区 -->
    <div v-else-if="isBatch" class="approval-actions">
      <span class="approval-foot-tip">请为全部 {{ request.actions.length }} 项操作选择决策</span>
      <button type="button" class="approval-btn-ghost" :disabled="submitting" @click="setAll('reject')">
        全部拒绝
      </button>
      <button type="button" class="approval-btn-ghost" :disabled="submitting" @click="setAll('approve')">
        全部批准
      </button>
      <button
        type="button"
        class="approval-btn-primary"
        :disabled="submitting || !allBatchDecided"
        @click="submitBatch"
      >
        {{ submitting ? '提交中…' : '提交全部决策' }}
      </button>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import type { ApprovalAction, ApprovalDecisionInput, ApprovalDecisionOption, ApprovalRequest } from '../../api/aiV2'

interface SchemaFieldSpec {
  name: string
  title?: string
  description?: string
  type: string
  required: boolean
  enumValues?: unknown[]
}

const props = defineProps<{
  request: ApprovalRequest
  submitting?: boolean
}>()

const emit = defineEmits<{
  (e: 'submit', payload: { requestId: string; responses: ApprovalDecisionInput[] }): void
}>()

const showRejectBox = ref(false)
const singleRejectReason = ref('')
const decisions = reactive<Record<string, { optionId: ApprovalDecisionOption | ''; value: string }>>({})
const editingMap = reactive<Record<string, boolean>>({})
const editFormState = reactive<Record<string, Record<string, any>>>({})
const rawJsonEdit = reactive<Record<string, string>>({})
const editErrors = reactive<Record<string, string>>({})

const isBatch = computed(() => props.request.actions.length > 1)
const singleAction = computed(() => props.request.actions[0] || null)
const canEdit = computed(() => (props.request.allowedDecisions || []).includes('edit'))
const overallRisk = computed(() =>
  props.request.actions.some((a) => a.riskLevel === 'high') ? 'high' : 'medium',
)

watch(
  () => props.request,
  (req) => {
    showRejectBox.value = false
    singleRejectReason.value = ''
    for (const k of Object.keys(decisions)) delete decisions[k]
    for (const k of Object.keys(editingMap)) delete editingMap[k]
    for (const k of Object.keys(editFormState)) delete editFormState[k]
    for (const k of Object.keys(rawJsonEdit)) delete rawJsonEdit[k]
    for (const k of Object.keys(editErrors)) delete editErrors[k]
    for (const a of req.actions || []) {
      decisions[a.requestId] = { optionId: '', value: '' }
      editingMap[a.requestId] = false
    }
  },
  { immediate: true },
)

const allBatchDecided = computed(() =>
  props.request.actions.every((a) => !!decisions[a.requestId]?.optionId),
)

function canGrant(action: ApprovalAction): boolean {
  return Boolean(action.grantAllowed) && (props.request.allowedDecisions || []).includes('approve_thread')
}

function isSensitiveName(name: string): boolean {
  const lower = name.toLowerCase()
  return (
    lower.includes('password') ||
    lower.includes('passwd') ||
    lower === 'pwd' ||
    lower.includes('secret') ||
    lower.includes('token') ||
    lower.includes('apikey') ||
    lower.includes('api_key') ||
    lower.includes('private_key') ||
    lower.includes('credential')
  )
}

function schemaFields(action: ApprovalAction): SchemaFieldSpec[] {
  const propsObj = action.argsSchema?.properties
  if (!propsObj || typeof propsObj !== 'object') return []
  const requiredSet = new Set<string>(
    Array.isArray(action.argsSchema?.required) ? action.argsSchema!.required.map(String) : [],
  )
  return Object.entries(propsObj).map(([name, rawSpec]: [string, any]) => {
    const rawType = rawSpec?.type
    const type = Array.isArray(rawType)
      ? String(rawType.find((t: string) => t !== 'null') || 'string')
      : String(rawType || 'string')
    return {
      name,
      title: rawSpec?.title ? String(rawSpec.title) : undefined,
      description: rawSpec?.description ? String(rawSpec.description) : undefined,
      type,
      required: requiredSet.has(name),
      enumValues: Array.isArray(rawSpec?.enum) ? rawSpec.enum : undefined,
    }
  })
}

function initEditorForAction(action: ApprovalAction) {
  delete editErrors[action.requestId]
  const fields = schemaFields(action)
  const args = action.args || {}
  if (fields.length) {
    const model: Record<string, any> = {}
    for (const f of fields) {
      const val = args[f.name]
      if (f.type === 'boolean') {
        model[f.name] = Boolean(val)
      } else if (f.type === 'object' || f.type === 'array') {
        model[f.name] = val === undefined ? '' : JSON.stringify(val, null, 2)
      } else if (val === undefined || val === null) {
        model[f.name] = ''
      } else {
        model[f.name] = String(val)
      }
    }
    editFormState[action.requestId] = model
  } else {
    rawJsonEdit[action.requestId] = formatArgs(args)
  }
}

function toggleEditMode(action: ApprovalAction) {
  const next = !editingMap[action.requestId]
  editingMap[action.requestId] = next
  showRejectBox.value = false
  if (next) initEditorForAction(action)
  else delete editErrors[action.requestId]
}

function selectBatchDecision(action: ApprovalAction, opt: ApprovalDecisionOption) {
  if (!decisions[action.requestId]) decisions[action.requestId] = { optionId: opt, value: '' }
  else decisions[action.requestId].optionId = opt
  if (opt === 'edit') {
    if (!editingMap[action.requestId]) initEditorForAction(action)
    editingMap[action.requestId] = true
  } else {
    editingMap[action.requestId] = false
    delete editErrors[action.requestId]
  }
}

function setAll(opt: 'approve' | 'reject') {
  for (const a of props.request.actions) {
    selectBatchDecision(a, opt)
  }
}

function buildEditedArgs(action: ApprovalAction): Record<string, any> | null {
  delete editErrors[action.requestId]
  const fields = schemaFields(action)
  if (!fields.length) {
    try {
      const parsed = JSON.parse(rawJsonEdit[action.requestId] || '{}')
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
        editErrors[action.requestId] = '参数必须是 JSON 对象'
        return null
      }
      return parsed
    } catch {
      editErrors[action.requestId] = 'JSON 格式不正确，请检查引号与逗号'
      return null
    }
  }

  const state = editFormState[action.requestId] || {}
  const original = action.args || {}
  const out: Record<string, any> = {}
  for (const f of fields) {
    const raw = state[f.name]
    if (f.type === 'boolean') {
      if (f.required || original[f.name] !== undefined || raw === true) {
        out[f.name] = Boolean(raw)
      }
      continue
    }
    const strVal = raw === undefined || raw === null ? '' : String(raw).trim()
    if (!strVal) {
      if (f.required) {
        editErrors[action.requestId] = `缺少必填参数：${f.title || f.name}`
        return null
      }
      continue
    }
    if (isSensitiveName(f.name) && strVal === '***') {
      editErrors[action.requestId] = `敏感字段「${f.title || f.name}」为脱敏占位值，请重新输入有效值或取消编辑`
      return null
    }
    if (f.type === 'integer') {
      const n = Number(strVal)
      if (!Number.isInteger(n)) {
        editErrors[action.requestId] = `参数「${f.title || f.name}」必须为整数`
        return null
      }
      out[f.name] = n
    } else if (f.type === 'number') {
      const n = Number(strVal)
      if (!Number.isFinite(n)) {
        editErrors[action.requestId] = `参数「${f.title || f.name}」必须为有效数字`
        return null
      }
      out[f.name] = n
    } else if (f.type === 'object' || f.type === 'array') {
      try {
        const parsed = JSON.parse(strVal)
        if (f.type === 'array' && !Array.isArray(parsed)) {
          editErrors[action.requestId] = `参数「${f.title || f.name}」必须为 JSON 数组`
          return null
        }
        if (f.type === 'object' && (!parsed || typeof parsed !== 'object' || Array.isArray(parsed))) {
          editErrors[action.requestId] = `参数「${f.title || f.name}」必须为 JSON 对象`
          return null
        }
        out[f.name] = parsed
      } catch {
        editErrors[action.requestId] = `参数「${f.title || f.name}」JSON 格式不正确`
        return null
      }
    } else {
      out[f.name] = strVal
    }
  }
  return out
}

function formatArgs(args: Record<string, any> | undefined): string {
  if (!args || Object.keys(args).length === 0) return '{}'
  try {
    return JSON.stringify(args, null, 2)
  } catch {
    return String(args)
  }
}

function submitSingle(opt: ApprovalDecisionOption) {
  const action = singleAction.value
  if (!action || props.submitting) return
  const item: ApprovalDecisionInput = {
    requestId: action.requestId,
    toolCallId: action.toolCallId,
    optionId: opt,
  }
  if (opt === 'edit') {
    const edited = buildEditedArgs(action)
    if (!edited) return
    item.args = edited
  }
  if (opt === 'reject' && singleRejectReason.value.trim()) {
    item.value = singleRejectReason.value.trim()
  }
  emit('submit', { requestId: props.request.requestId, responses: [item] })
}

function submitBatch() {
  if (props.submitting || !allBatchDecided.value) return
  const responses: ApprovalDecisionInput[] = []
  for (const a of props.request.actions) {
    const picked = decisions[a.requestId]
    const opt = picked.optionId as ApprovalDecisionOption
    const item: ApprovalDecisionInput = {
      requestId: a.requestId,
      toolCallId: a.toolCallId,
      optionId: opt,
    }
    if (opt === 'edit') {
      const edited = buildEditedArgs(a)
      if (!edited) return
      item.args = edited
    }
    if (opt === 'reject' && picked.value.trim()) {
      item.value = picked.value.trim()
    }
    responses.push(item)
  }
  emit('submit', { requestId: props.request.requestId, responses })
}
</script>

<style scoped>
.approval-card {
  margin: 12px 0 10px;
  padding: 14px 16px;
  border-radius: 12px;
  border: 1px solid rgba(245, 158, 11, 0.45);
  background: var(--color-surface-2, rgba(245, 158, 11, 0.05));
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.approval-head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.approval-badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 9px;
  border-radius: 999px;
  font-size: 12px;
  font-weight: 600;
  background: rgba(245, 158, 11, 0.18);
  color: #f59e0b;
}
.approval-badge.risk-high {
  background: rgba(239, 68, 68, 0.18);
  color: #f87171;
}
.approval-count {
  font-size: 12px;
  color: var(--color-text-muted);
}
.approval-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.approval-item {
  padding: 10px 12px;
  border-radius: 9px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-1, rgba(255, 255, 255, 0.02));
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.approval-item-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.approval-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--color-foreground);
}
.approval-idx {
  margin-right: 4px;
  color: var(--color-text-muted);
}
.approval-code {
  font-size: 12px;
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--color-background);
  border: 1px solid var(--color-border);
  color: var(--color-text-dim);
}
.approval-tag-high {
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 5px;
  background: rgba(239, 68, 68, 0.16);
  color: #f87171;
}
.approval-edit-toggle {
  margin-left: auto;
  padding: 3px 9px;
  border-radius: 6px;
  border: 1px solid var(--color-border);
  font-size: 12px;
  color: var(--color-info);
}
.approval-reason {
  margin: 0;
  font-size: 13px;
  color: var(--color-text-dim);
  line-height: 1.5;
}
.approval-editor {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px dashed var(--color-info);
  background: var(--color-background);
}
.approval-warn {
  padding: 6px 8px;
  border-radius: 6px;
  background: rgba(245, 158, 11, 0.14);
  color: #f59e0b;
  font-size: 12px;
  line-height: 1.45;
}
.approval-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.approval-field-label {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  font-weight: 550;
  color: var(--color-foreground);
}
.approval-req {
  color: #f87171;
}
.approval-field-type {
  margin-left: auto;
  font-size: 11px;
  color: var(--color-text-muted);
}
.approval-field-desc {
  font-size: 11px;
  color: var(--color-text-muted);
}
.approval-input,
.approval-json-textarea {
  width: 100%;
  padding: 6px 9px;
  border-radius: 7px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-1, rgba(255, 255, 255, 0.02));
  color: var(--color-foreground);
  font: inherit;
  font-size: 12px;
  outline: none;
}
.approval-json-textarea {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  resize: vertical;
}
.approval-input:focus,
.approval-json-textarea:focus {
  border-color: var(--color-info);
}
.approval-check {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--color-foreground);
  cursor: pointer;
}
.approval-err {
  font-size: 12px;
  color: #f87171;
}
.approval-args-wrap {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.approval-args-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: var(--color-text-muted);
}
.approval-masked-tip {
  color: #f59e0b;
}
.approval-args {
  margin: 0;
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid var(--color-border);
  background: var(--color-background);
  color: var(--color-foreground);
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  line-height: 1.45;
  max-height: 220px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
}
.approval-batch-row {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-top: 4px;
}
.approval-seg {
  display: inline-flex;
  gap: 6px;
  flex-wrap: wrap;
}
.approval-seg-btn {
  padding: 5px 10px;
  border-radius: 7px;
  border: 1px solid var(--color-border);
  background: var(--color-background);
  color: var(--color-text-dim);
  font-size: 12px;
}
.approval-seg-btn.active {
  border-color: var(--color-info);
  background: var(--brand-soft, rgba(59, 130, 246, 0.16));
  color: var(--color-info);
}
.approval-seg-btn.danger.active {
  border-color: #ef4444;
  background: rgba(239, 68, 68, 0.16);
  color: #f87171;
}
.approval-reject-input,
.approval-reject-textarea {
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
.approval-reject-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.approval-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
}
.approval-foot-tip {
  margin-right: auto;
  font-size: 12px;
  color: var(--color-text-muted);
}
.approval-btn-ghost {
  padding: 6px 12px;
  border-radius: 8px;
  border: 1px solid var(--color-border);
  font-size: 13px;
  color: var(--color-foreground);
}
.approval-btn-danger-outline {
  padding: 6px 12px;
  border-radius: 8px;
  border: 1px solid rgba(239, 68, 68, 0.5);
  font-size: 13px;
  color: #f87171;
}
.approval-btn-danger {
  padding: 6px 14px;
  border-radius: 8px;
  background: #dc2626;
  color: #fff;
  font-size: 13px;
  font-weight: 500;
}
.approval-btn-primary {
  padding: 6px 14px;
  border-radius: 8px;
  background: var(--color-info, #3b82f6);
  color: #fff;
  font-size: 13px;
  font-weight: 500;
}
.approval-btn-primary:not(:disabled):hover,
.approval-btn-danger:not(:disabled):hover {
  opacity: 0.92;
  color: #fff;
}
</style>
