<template>
  <div class="inst-tab">
    <section class="sheet">
      <div class="sheet-head">
        <div>
          <h3>项目指令</h3>
          <p>适用于本项目每次运行的领域口径、约束与输出规范，不会写入对话历史。</p>
        </div>
        <span class="byte-meter" :class="{ over: isOverLimit }">
          {{ byteCount.toLocaleString() }} / {{ maxBytes.toLocaleString() }} B
        </span>
      </div>

      <div class="editor-frame" :class="{ over: isOverLimit, disabled: readonly }">
        <textarea
          v-model="draft"
          rows="7"
          :disabled="readonly"
          placeholder="输入项目背景、数据口径、命名约定、质量门槛或输出格式规范…"
        />
        <div class="meter-track">
          <div class="meter-fill" :class="{ over: isOverLimit }" :style="{ width: Math.min(100, (byteCount / maxBytes) * 100) + '%' }" />
        </div>
      </div>

      <div v-if="conflictSaved !== null" class="conflict-panel">
        <div class="conflict-head">
          <strong>检测到并发修改冲突</strong>
          <button class="text-btn" @click="reloadLatest">重新加载已保存版本</button>
        </div>
        <p class="conflict-tip">其他标签页或记忆提升已更新指令。您的草稿已保留在上方，请核对下方最新版本后合并保存：</p>
        <pre class="saved-preview">{{ conflictSaved || '（空）' }}</pre>
        <a-checkbox v-model:checked="conflictReviewed">我已核对最新已保存版本，确认以当前草稿覆盖保存</a-checkbox>
      </div>

      <div class="sheet-foot" v-if="!readonly">
        <button class="ghost-btn" :disabled="!isDirty" @click="resetDraft">撤销更改</button>
        <button
          class="primary-btn"
          :disabled="saving || !isDirty || isOverLimit || (conflictSaved !== null && !conflictReviewed)"
          @click="saveInstructions"
        >
          {{ saving ? '保存中…' : '保存指令' }}
        </button>
      </div>
    </section>

    <section class="sheet">
      <div class="sheet-head">
        <div>
          <h3>项目记忆</h3>
          <p>仅在当前项目内生效的短期事实池（上限 {{ memory?.max_facts || 30 }} 条），优先级低于项目指令。</p>
        </div>
        <div class="mem-toggle" v-if="memory">
          <span>自动提取</span>
          <a-switch
            size="small"
            :checked="memory.enabled"
            :disabled="readonly || togglingMemory"
            @change="toggleMemory"
          />
        </div>
      </div>

      <a-spin v-if="loadingMemory" />
      <template v-else-if="memory">
        <div v-if="!memory.facts.length" class="empty-inline">
          暂无自动提取的项目记忆事实；在项目内开展对话后将自动沉淀关键背景。
        </div>
        <div v-else class="fact-ledger">
          <div v-for="f in memory.facts" :key="f.id" class="fact-row">
            <div class="fact-text">{{ f.content }}</div>
            <div class="fact-acts" v-if="!readonly">
              <button class="row-btn" @click="promoteFact(f.id)">提升为指令</button>
              <button class="row-btn" @click="trackFact(f.id)">追踪为规则</button>
              <button class="row-btn danger" @click="removeFact(f.id)">删除</button>
            </div>
          </div>
        </div>

        <ProjectRuleReview
          :project-id="project.id"
          :pending="memory.pending_rule_changes || []"
          :retained="memory.retained_rules || []"
          :next-rules-offset="memory.next_rules_offset ?? null"
          :can-manage="!readonly && memory.can_manage_rules !== false"
          @refresh="loadMemory(0)"
          @load-more="loadMemory"
          @delete-fact="removeFact"
        />
      </template>
    </section>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { message } from 'ant-design-vue'
import {
  deleteProjectMemoryFact,
  getProject,
  getProjectMemory,
  patchProject,
  promoteProjectMemoryFact,
  setProjectMemoryEnabled,
  trackProjectRule,
  type ProjectItem,
  type ProjectMemoryState,
} from '../../../api/aiProjects'
import { aiProjectState as ps, replaceProject } from '../../../stores/aiProjectStore'
import ProjectRuleReview from './ProjectRuleReview.vue'

const props = defineProps<{ project: ProjectItem }>()
const readonly = computed(() => props.project.status === 'archived')
const maxBytes = computed(() => ps.config.instructions_max_bytes || 8192)

const draft = ref(props.project.instructions || '')
const baseline = ref(props.project.instructions || '')
const saving = ref(false)
const conflictSaved = ref<string | null>(null)
const conflictReviewed = ref(false)

const memory = ref<ProjectMemoryState | null>(null)
const loadingMemory = ref(false)
const togglingMemory = ref(false)

const encoder = new TextEncoder()
const byteCount = computed(() => encoder.encode(draft.value || '').length)
const isOverLimit = computed(() => byteCount.value > maxBytes.value)
const isDirty = computed(() => draft.value !== baseline.value)

watch(
  () => props.project.id,
  () => {
    draft.value = props.project.instructions || ''
    baseline.value = props.project.instructions || ''
    conflictSaved.value = null
    conflictReviewed.value = false
    void loadMemory(0)
  },
  { immediate: true }
)

function resetDraft() {
  draft.value = baseline.value
  conflictSaved.value = null
  conflictReviewed.value = false
}

async function reloadLatest() {
  const latest = await getProject(props.project.id)
  replaceProject(latest)
  baseline.value = latest.instructions || ''
  conflictSaved.value = latest.instructions || ''
  conflictReviewed.value = false
  message.info('已重新加载最新已保存指令')
}

async function saveInstructions() {
  if (isOverLimit.value) return
  saving.value = true
  try {
    const expected = conflictSaved.value !== null ? conflictSaved.value : baseline.value
    const updated = await patchProject(props.project.id, {
      instructions: draft.value,
      expectedInstructions: expected,
    })
    replaceProject(updated)
    baseline.value = updated.instructions || ''
    draft.value = baseline.value
    conflictSaved.value = null
    conflictReviewed.value = false
    message.success('项目指令已保存')
  } catch (err: any) {
    const status = err?.response?.status
    if (status === 409) {
      try {
        const latest = await getProject(props.project.id)
        replaceProject(latest)
        conflictSaved.value = latest.instructions || ''
        baseline.value = latest.instructions || ''
        conflictReviewed.value = false
      } catch {
        conflictSaved.value = ''
      }
      message.warning('指令存在并发修改，请核对最新版本后合并保存')
    }
  } finally {
    saving.value = false
  }
}

async function loadMemory(rulesOffset = 0) {
  loadingMemory.value = true
  try {
    memory.value = await getProjectMemory(props.project.id, { rulesLimit: 30, rulesOffset })
  } catch {
    memory.value = null
  } finally {
    loadingMemory.value = false
  }
}

async function toggleMemory(val: boolean | string | number) {
  togglingMemory.value = true
  try {
    const res = await setProjectMemoryEnabled(props.project.id, Boolean(val))
    if (memory.value) {
      memory.value.enabled = res.enabled
    } else {
      memory.value = {
        ...res,
        retained_rules: [],
        next_rules_offset: null,
        pending_rule_changes: [],
        next_proposals_offset: null,
        can_manage_rules: true,
      }
    }
    message.success(res.enabled ? '已开启项目自动记忆提取' : '已关闭项目自动记忆提取，已有事实保留')
  } finally {
    togglingMemory.value = false
  }
}

async function removeFact(factId: string) {
  await deleteProjectMemoryFact(props.project.id, factId)
  message.success('已删除该条记忆')
  await loadMemory(0)
}

async function promoteFact(factId: string) {
  if (isDirty.value) {
    message.warning('请先保存或撤销当前未保存的指令草稿')
    return
  }
  const res = await promoteProjectMemoryFact(props.project.id, factId, baseline.value)
  baseline.value = res.instructions
  draft.value = res.instructions
  replaceProject({ ...props.project, instructions: res.instructions })
  await loadMemory(0)
  message.success('已将记忆事实提升为项目指令')
}

async function trackFact(factId: string) {
  await trackProjectRule(props.project.id, factId)
  await loadMemory(0)
  message.success('已标记为受控追踪规则')
}
</script>

<style scoped>
.inst-tab {
  display: flex;
  flex-direction: column;
  gap: 20px;
}
.sheet {
  border: 1px solid var(--color-border);
  border-radius: 12px;
  padding: 18px 20px;
  background: var(--color-surface-1);
}
.sheet-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
  margin-bottom: 14px;
}
.sheet-head h3 {
  margin: 0 0 3px;
  font-size: 15px;
  font-weight: 600;
  color: var(--color-foreground);
}
.sheet-head p {
  margin: 0;
  font-size: 12.5px;
  color: var(--color-text-muted);
}
.byte-meter {
  font-family: var(--font-mono);
  font-size: 12px;
  color: var(--color-text-muted);
  white-space: nowrap;
}
.byte-meter.over {
  color: var(--color-destructive);
  font-weight: 600;
}
.editor-frame {
  border: 1px solid var(--color-border-strong);
  border-radius: 10px;
  background: var(--color-surface-2);
  overflow: hidden;
  transition: border-color 0.15s;
}
.editor-frame:focus-within {
  border-color: var(--color-ring);
}
.editor-frame.over {
  border-color: var(--color-destructive);
}
.editor-frame.disabled {
  opacity: 0.7;
}
.editor-frame textarea {
  display: block;
  width: 100%;
  resize: vertical;
  min-height: 150px;
  padding: 12px 14px;
  border: 0;
  outline: none;
  background: transparent;
  color: var(--color-foreground);
  font: inherit;
  font-size: 13.5px;
  line-height: 1.65;
}
.editor-frame textarea::placeholder {
  color: var(--color-faint);
}
.meter-track {
  height: 2px;
  background: rgba(104, 159, 255, 0.12);
}
.meter-fill {
  height: 100%;
  background: var(--color-info);
  transition: width 0.15s;
}
.meter-fill.over {
  background: var(--color-destructive);
}
.sheet-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 12px;
}
.ghost-btn,
.primary-btn {
  height: 32px;
  padding: 0 14px;
  border-radius: 8px;
  font-size: 13px;
  font-weight: 500;
}
.ghost-btn {
  color: var(--color-text-dim);
  border: 1px solid var(--color-border);
  background: var(--color-surface-2);
}
.ghost-btn:hover:not(:disabled) {
  background: var(--color-surface-3);
  color: var(--color-foreground);
}
.primary-btn {
  background: var(--gradient-primary);
  color: #fff !important;
  font-weight: 600;
}
.conflict-panel {
  margin-top: 14px;
  padding: 14px;
  border-radius: 10px;
  border: 1px solid rgba(248, 113, 113, 0.45);
  background: rgba(248, 113, 113, 0.08);
}
.conflict-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  color: var(--color-destructive);
  font-size: 13.5px;
}
.conflict-tip {
  margin: 6px 0 10px;
  font-size: 12.5px;
  color: var(--color-text-dim);
}
.saved-preview {
  max-height: 160px;
  overflow: auto;
  background: var(--color-background);
  border: 1px solid rgba(248, 113, 113, 0.28);
  border-radius: 8px;
  padding: 10px 12px;
  font-size: 12.5px;
  color: var(--color-foreground);
  white-space: pre-wrap;
  margin: 0 0 10px;
}
.text-btn {
  font-size: 12.5px;
  color: var(--color-info);
}
.mem-toggle {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--color-text-muted);
}
.empty-inline {
  padding: 16px;
  border-radius: 8px;
  border: 1px dashed var(--color-border);
  color: var(--color-text-muted);
  font-size: 13px;
}
.fact-ledger {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  overflow: hidden;
  background: var(--color-surface-2);
}
.fact-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 14px;
  border-bottom: 1px solid var(--color-border);
}
.fact-row:last-child {
  border-bottom: 0;
}
.fact-text {
  font-size: 13.5px;
  line-height: 1.55;
  color: var(--color-foreground);
  flex: 1;
}
.fact-acts {
  display: flex;
  gap: 4px;
  flex-shrink: 0;
}
.row-btn {
  height: 26px;
  padding: 0 9px;
  border-radius: 6px;
  font-size: 12px;
  color: var(--color-text-muted);
}
.row-btn:hover {
  background: var(--color-surface-3);
  color: var(--color-info);
}
.row-btn.danger:hover {
  background: rgba(248, 113, 113, 0.14);
  color: var(--color-destructive);
}
</style>
