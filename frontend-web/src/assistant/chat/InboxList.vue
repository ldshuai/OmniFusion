<template>
  <section v-if="items.length || pending || notice || readError || failure || dispatchNotice" class="queue" aria-label="后续待办">
    <div v-if="dispatchNotice" class="queue-line" role="status">
      <span>{{ dispatchNotice }}</span>
      <button @click="refresh()">刷新</button>
    </div>
    <div v-if="failure" class="queue-line" role="status">
      <span class="queue-text" :title="failure.text">{{ reasons[failure.reasonCode?.toUpperCase()] || '待办未获得回答' }} · {{ failure.text }}</span>
      <button v-if="failure.text" @click="showFailure = true">查看原文</button>
      <button aria-label="关闭未回答提示" @click="dismissed = failure.entryId">×</button>
    </div>
    <a-modal v-if="failure" v-model:open="showFailure" title="未回答的请求" :footer="null">
      <p style="overflow-wrap:anywhere;white-space:pre-wrap">{{ failure.text }}</p>
      <p>请先核实原任务的执行结果，再决定是否重新提问。</p>
    </a-modal>
    <div v-if="items.length" class="queue-line">
      <button ref="toggle" :aria-expanded="expanded" @click="expanded = !expanded">
        <RightOutlined :rotate="expanded ? 90 : 0" /> 待办 {{ items.length }}
      </button>
      <span role="status">{{ reason }}</span>
      <button v-if="snapshot?.canDrain && head" :disabled="disabled" @click="open('drain', head)">执行下一条</button>
      <button :disabled="disabled" @click="open('clear')">清空</button>
    </div>
    <ol v-if="expanded && items.length">
      <li v-for="(item, index) in items" :key="item.entryId">
        <span class="queue-order">{{ index + 1 }}</span>
        <span class="queue-text" :title="item.text">{{ item.text }}</span>
        <small v-if="item.onAbort === 'withdraw'">停止时撤回</small>
        <button :disabled="disabled || !available || item.redacted" :aria-label="'编辑待办 ' + (index + 1)" @click="open('edit', item)">编辑</button>
        <button :disabled="disabled" :aria-label="'撤回待办 ' + (index + 1)" @click="open('withdraw', item)">撤回</button>
      </li>
    </ol>
    <div v-if="readError || pending || notice" class="queue-line" role="status">
      <span>{{ readError || notice || '正在核实上次提交' }}</span>
      <button v-if="readError" @click="refresh()">刷新</button>
      <template v-if="pending">
        <button :disabled="busy" @click="check()">核查结果</button>
        <button v-if="inbox.canRetry.value" @click="check(true)">重试原请求</button>
        <button v-else-if="inbox.missing.value" :disabled="busy" @click="inbox.dismissMissing()">结束核查，不重发</button>
      </template>
      <button v-else-if="notice && !readError" aria-label="关闭待办提示" @click="notice = ''">×</button>
    </div>
    <a-modal
      :open="!!dialog" :title="dialog && titles[dialog.kind]" :confirm-loading="busy"
      :ok-text="dialog?.kind === 'edit' ? '保存' : '确认'" cancel-text="取消" :mask-closable="false"
      :ok-button-props="{ disabled: disabled || (dialog?.kind === 'edit' && !edited.trim()) }"
      @cancel="dialog = undefined" @ok="confirm"
    >
      <template v-if="dialog">
        <template v-if="dialog.kind === 'edit'">
          <p v-if="hasDraft">输入框中的草稿将保留。确认后仅更新这条待办。</p>
          <a-textarea v-model:value="edited" aria-label="编辑待办内容" :auto-size="{ minRows: 3, maxRows: 8 }" />
          <p>保留原模型、页面、附件和资源引用。</p>
        </template>
        <template v-else>
          <p v-if="dialog.kind === 'drain'">
            {{ dialog.reason }}。确认后仅独立执行下方第一条待办，不会继续原计划或跳过审批。其余待办仍需满足原条件。
          </p>
          <p v-else>将撤回以下待办，已启动的任务不受影响。</p>
          <ol class="queue-confirm"><li v-for="x in dialog.entries" :key="x.entryId">{{ x.text }}</li></ol>
        </template>
      </template>
    </a-modal>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, shallowRef, watch } from 'vue'
import { RightOutlined } from '@ant-design/icons-vue'
import type { InboxEntry, InboxSnapshot } from '../../api/aiInbox'
import { aiV2State as s } from '../../stores/aiV2Store'
import { useRunControl } from './useRunControl'

const { inbox, locked } = useRunControl()
const { snapshot, items, available, command, focusList, readError, blocked, pending, busy, notice, check, refresh } = inbox
const reasons: Record<string, string> = {
  ACTIVE_RUN: '等待当前回答完成', RUN_ACTIVE: '等待当前回答完成',
  GIS_PENDING: '等待 GIS 结果交付', CONTROL_PENDING: '等待停止确认', BUSINESS_PENDING: '等待关联业务完成',
  INTERACTION_REQUIRED: '请先完成确认或审批', OUTCOME_UNKNOWN: '关联结果待核查',
  SCHEDULING_DISABLED: '等待恢复调度', INVALID_CONTEXT: '原上下文已失效，请核查',
  ACCESS_REVOKED: '原权限已失效，请核查', ATTACHMENT_EXPIRED: '附件过期，请核查',
  PREDECESSOR_CANCELLED: '前序已取消', NO_ANSWER: '前序没有有效答复',
  PLAN_UNFINISHED: '原计划尚未完成', RUN_FAILED: '前序运行失败', BUSINESS_FAILED: '关联业务失败',
}
const reason = computed(() => reasons[snapshot.value?.reasonCode || ''] ||
  (snapshot.value?.state === 'held' ? '请核查前序结果' : snapshot.value?.state === 'waiting' ? '等待前序任务完成' : '等待执行'))
const showFailure = ref(false)
const dismissed = ref('')
const failure = computed(() => snapshot.value?.latestFailure?.entryId !== dismissed.value ? snapshot.value?.latestFailure : undefined)
const dispatchNotice = computed(() => {
  if (snapshot.value?.dispatchState === 'verifying') return '正在核查上游运行结果，请勿重复提交'
  if (['ready', 'sending'].includes(snapshot.value?.dispatchState || '')) return '正在启动'
  return ''
})
const head = computed(() => items.value.find(x => x.entryId === snapshot.value?.headId))
const disabled = computed(() => locked.value || blocked.value || !!readError.value || s.sending)
const hasDraft = computed(() => !!(s.draftText || s.refs.length || s.draftFiles.length || s.skill))
const expanded = ref(true)
const toggle = ref<HTMLButtonElement>()
const titles = { edit: '编辑待办', withdraw: '撤回待办', clear: '清空待办', drain: '执行下一条' }
type Action = keyof typeof titles
const dialog = shallowRef<{ kind: Action; entries: InboxEntry[]; snapshot: InboxSnapshot; reason: string }>()
const edited = ref('')
// Permission changes may redact an item without advancing its queue revision.
// A modal owns a frozen command snapshot, so dropping the list alone is insufficient.
watch(snapshot, next => {
  const selected = dialog.value
  if (!selected) return
  if (!next || selected.entries.some(entry => {
    const current = next.items.find(item => item.entryId === entry.entryId)
    return !current || (!entry.redacted && current.redacted)
  })) {
    dialog.value = undefined
    edited.value = ''
  }
}, { flush: 'sync' })
watch(() => failure.value?.entryId, () => { showFailure.value = false })
watch(() => s.activeId, () => {
  expanded.value = true
  dialog.value = undefined
  edited.value = dismissed.value = ''
  showFailure.value = false
})
watch(focusList, async () => {
  expanded.value = true
  await nextTick()
  toggle.value?.focus()
})
function open(kind: Action, item?: InboxEntry) {
  if (disabled.value || !snapshot.value || (!item && kind !== 'clear')) return
  if (kind === 'edit' && (!available.value || item?.redacted)) return
  dialog.value = { kind, entries: item ? [item] : items.value, snapshot: snapshot.value, reason: reason.value }
  edited.value = item?.text || ''
}
function editLast() {
  const editable = items.value.slice().reverse().find(item => !item.redacted)
  if (editable) open('edit', editable)
}
function confirm() {
  const selected = dialog.value
  if (!selected || disabled.value) return
  const { kind, entries, snapshot } = selected
  const item = entries[0]
  const expectedRevision = item.revision
  const expectedInboxRevision = snapshot.inboxRevision
  dialog.value = undefined
  if (kind === 'edit') {
    if (edited.value.trim()) void command(kind, { expectedRevision, payload: { ...item.payload, text: edited.value.trim() } }, item.entryId)
  } else if (kind === 'withdraw') void command(kind, { expectedRevision }, item.entryId)
  else if (kind === 'clear') void command(kind, { expectedInboxRevision, entryIds: entries.map(x => x.entryId) })
  else void command(kind, { expectedInboxRevision, headId: item.entryId, expectedRevision, acknowledgedBlockerIds: snapshot.blockerIds })
}
defineExpose({ editLast })
</script>

<style scoped>
.queue { margin: 0 3px 7px; font-size: 13px; color: var(--color-text-secondary); }
.queue-line, .queue li { display: flex; gap: 8px; align-items: center; min-width: 0; }
.queue-line { flex-wrap: wrap; }
.queue-line span { flex: 1 1 96px; overflow-wrap: anywhere; }
.queue button { padding: 4px; color: var(--color-primary); font-size: inherit; flex: none; }
.queue button:disabled { opacity: .55; }
.queue ol { margin: 4px 0; list-style: none; padding: 0; max-height: min(18vh, 140px); overflow: auto; }
.queue li { border-top: 1px solid var(--color-border); padding: 3px 0; }
.queue-order { font-variant-numeric: tabular-nums; padding-left: 4px; }
.queue-text { color: var(--ink); flex: 1; white-space: nowrap; text-overflow: ellipsis; overflow: hidden; }
.queue-confirm { max-height: 35vh; overflow: auto; overflow-wrap: anywhere; }
</style>
