<template>
  <div class="rule-review" v-if="pending.length || retained.length">
    <div v-if="pending.length" class="rule-block">
      <div class="rule-head">
        <h4>待审核规则变更（{{ pending.length }}）</h4>
        <small>确认前将继续沿用旧规则；替换文本须为原话的精确片段</small>
      </div>
      <div v-for="p in pending" :key="p.id" class="proposal-card">
        <div class="proposal-compare">
          <div>
            <span class="field-label">当前规则</span>
            <p class="rule-box">{{ p.old_content }}</p>
          </div>
          <div>
            <span class="field-label">用户原话引用（第 {{ p.source_message_seq }} 轮）</span>
            <blockquote class="rule-box quote">{{ p.source_quote }}</blockquote>
          </div>
        </div>
        <div class="proposal-form">
          <div class="field">
            <label>生效日期</label>
            <a-input
              v-model:value="drafts[p.id].effective_on"
              placeholder="YYYY-MM-DD"
              size="small"
              style="width: 146px"
            />
          </div>
          <div class="field flex-1">
            <label>替换后的新规则（仅废止时可留空）</label>
            <a-input
              v-model:value="drafts[p.id].successor_text"
              placeholder="输入原话中的精确片段"
              size="small"
            />
          </div>
        </div>
        <div class="proposal-actions">
          <button
            class="act-btn primary"
            :disabled="busyId === p.id || !canManage || !drafts[p.id].effective_on || !drafts[p.id].successor_text.trim()"
            @click="confirmReplace(p)"
          >
            替换规则
          </button>
          <button
            class="act-btn"
            :disabled="busyId === p.id || !canManage || !drafts[p.id].effective_on"
            @click="confirmWithdraw(p)"
          >
            仅废止
          </button>
          <button
            class="act-btn ghost"
            :disabled="busyId === p.id || !canManage"
            @click="ignore(p)"
          >
            忽略建议
          </button>
        </div>
      </div>
    </div>

    <div v-if="retained.length" class="rule-block">
      <div class="rule-head">
        <h4>已追踪规则历史（{{ retained.length }}）</h4>
        <button v-if="nextRulesOffset !== null" class="text-btn" @click="emit('load-more', nextRulesOffset!)">
          加载更多
        </button>
      </div>
      <div class="retained-ledger">
        <div v-for="r in retained" :key="r.id" class="retained-row">
          <span class="state-pill" :class="r.state">
            {{ r.state === 'active' ? '生效中' : r.state === 'superseded' ? '已替换' : '已废止' }}
          </span>
          <div class="retained-body">
            <div class="retained-text">{{ r.content ?? '（来源不可见或已移除）' }}</div>
            <div class="retained-meta">
              <span v-if="r.effective_on">生效 {{ r.effective_on }}</span>
              <span v-if="r.retired_on">终止 {{ r.retired_on }}</span>
              <span v-if="r.successor_fact_id">继任 {{ r.successor_fact_id }}</span>
            </div>
          </div>
          <button v-if="canManage" class="row-btn danger" @click="emit('delete-fact', r.id)">
            删除
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import { message } from 'ant-design-vue'
import {
  ignoreProjectRuleProposal,
  retireProjectRule,
  type PendingProjectRuleChange,
  type RetainedProjectRule,
} from '../../../api/aiProjects'

const props = defineProps<{
  projectId: string
  pending: PendingProjectRuleChange[]
  retained: RetainedProjectRule[]
  nextRulesOffset: number | null
  canManage: boolean
}>()

const emit = defineEmits<{
  (e: 'refresh'): void
  (e: 'load-more', offset: number): void
  (e: 'delete-fact', factId: string): void
}>()

const busyId = ref('')
const drafts = reactive<Record<string, { effective_on: string; successor_text: string }>>({})

watch(
  () => props.pending,
  (list) => {
    const today = new Date().toISOString().slice(0, 10)
    for (const p of list) {
      if (!drafts[p.id]) {
        drafts[p.id] = {
          effective_on: p.effective_on || today,
          successor_text: p.suggested_text || '',
        }
      }
    }
  },
  { immediate: true }
)

async function confirmReplace(p: PendingProjectRuleChange) {
  const d = drafts[p.id]
  if (!d.effective_on || !d.successor_text.trim()) return
  if (!p.source_quote.includes(d.successor_text.trim())) {
    message.warning('替换规则文本必须严格包含在用户原话引用中')
    return
  }
  busyId.value = p.id
  try {
    await retireProjectRule(props.projectId, p.fact_id, {
      effective_on: d.effective_on,
      source_thread_id: p.source_thread_id,
      source_message_seq: p.source_message_seq,
      source_quote: p.source_quote,
      successor_text: d.successor_text.trim(),
      proposal_id: p.id,
    })
    message.success('已确认替换规则')
    emit('refresh')
  } finally {
    busyId.value = ''
  }
}

async function confirmWithdraw(p: PendingProjectRuleChange) {
  const d = drafts[p.id]
  if (!d.effective_on) return
  busyId.value = p.id
  try {
    await retireProjectRule(props.projectId, p.fact_id, {
      effective_on: d.effective_on,
      source_thread_id: p.source_thread_id,
      source_message_seq: p.source_message_seq,
      source_quote: p.source_quote,
      proposal_id: p.id,
    })
    message.success('已废止该规则')
    emit('refresh')
  } finally {
    busyId.value = ''
  }
}

async function ignore(p: PendingProjectRuleChange) {
  busyId.value = p.id
  try {
    await ignoreProjectRuleProposal(props.projectId, p.id)
    message.success('已忽略该变更建议')
    emit('refresh')
  } finally {
    busyId.value = ''
  }
}
</script>

<style scoped>
.rule-review {
  display: flex;
  flex-direction: column;
  gap: 18px;
  margin-top: 18px;
  padding-top: 18px;
  border-top: 1px solid var(--color-border);
}
.rule-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 10px;
}
.rule-head h4 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--color-foreground);
}
.proposal-card {
  border: 1px solid rgba(251, 191, 36, 0.35);
  border-left: 3px solid var(--color-warning);
  background: rgba(251, 191, 36, 0.06);
  border-radius: 10px;
  padding: 14px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  margin-bottom: 10px;
}
.proposal-compare {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}
.field-label {
  display: block;
  font-size: 11.5px;
  color: var(--color-text-muted);
  margin-bottom: 5px;
}
.rule-box {
  margin: 0;
  font-size: 13px;
  line-height: 1.55;
  color: var(--color-foreground);
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  border-radius: 8px;
  padding: 8px 10px;
}
.rule-box.quote {
  border-color: rgba(251, 191, 36, 0.3);
}
.proposal-form {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
}
.field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.field label {
  font-size: 12px;
  color: var(--color-text-muted);
}
.flex-1 {
  flex: 1;
  min-width: 220px;
}
.proposal-actions {
  display: flex;
  gap: 8px;
}
.act-btn {
  height: 28px;
  padding: 0 12px;
  border-radius: 6px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--color-text-dim);
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
}
.act-btn.primary {
  background: var(--gradient-primary);
  border-color: transparent;
  color: #fff !important;
}
.act-btn.ghost {
  background: transparent;
  border-color: transparent;
  color: var(--color-text-muted);
}
.retained-ledger {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  overflow: hidden;
  background: var(--color-surface-2);
}
.retained-row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 11px 14px;
  border-bottom: 1px solid var(--color-border);
}
.retained-row:last-child {
  border-bottom: 0;
}
.state-pill {
  font-size: 11px;
  padding: 2px 8px;
  border-radius: 99px;
  font-weight: 500;
  flex-shrink: 0;
}
.state-pill.active {
  background: rgba(74, 222, 128, 0.14);
  color: var(--color-success);
}
.state-pill.superseded {
  background: var(--brand-soft);
  color: var(--color-info);
}
.state-pill.withdrawn {
  background: var(--color-surface-3);
  color: var(--color-text-muted);
}
.retained-body {
  flex: 1;
  min-width: 0;
}
.retained-text {
  font-size: 13.5px;
  color: var(--color-foreground);
  line-height: 1.5;
}
.retained-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  margin-top: 4px;
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--color-text-muted);
}
.row-btn {
  height: 26px;
  padding: 0 9px;
  border-radius: 6px;
  font-size: 12px;
  color: var(--color-text-muted);
}
.row-btn.danger:hover {
  background: rgba(248, 113, 113, 0.14);
  color: var(--color-destructive);
}
.text-btn {
  font-size: 12.5px;
  color: var(--color-info);
}
@media (max-width: 680px) {
  .proposal-compare {
    grid-template-columns: 1fr;
  }
}
</style>
