import { computed, onScopeDispose, ref, shallowRef, watch, type Ref } from 'vue'
import { account } from '../../api/session'
import { getInbox, lookup, writeInbox, type InboxSnapshot, type Receipt, type Write } from '../../api/aiInbox'
import type { HumanInputResponse } from '../../api/aiV2'
import type { Capabilities } from '../../api/panelControl'
import { aiV2State as s, reloadRun, sendV2Message } from '../../stores/aiV2Store'
import { requestUuid } from './panelActions'

type Pending = Pick<Write, 'kind' | 'id'> & { original?: Write; clearDraft?: () => void }
const pendingByScope = new Map<string, Pending>()
watch(account, () => pendingByScope.clear(), { flush: 'sync' })

function errorText(error: any) {
  const data = error.response?.data
  const reasons: Record<string, string> = {
    RUN_CHANGED: '当前回答已切换，请确认后再发送。',
    CONVERSATION_IDLE: '原回答已结束，请确认是否作为新问题发送。',
    REVISION_CHANGED: '待办已变化，请核对最新内容。',
    QUEUE_CHANGED: '队列已切换，请重新确认。',
    PREDECESSOR_CANCELLED: '前序任务已取消，未添加待办。',
    INTERACTION_REQUIRED: '请先完成原任务的确认或审批。',
    APPROVAL_REQUIRED: '当前存在待审批的高风险操作，请先在审批卡片中处理。',
    OUTCOME_UNKNOWN: '原任务结果尚未核实，请稍后再试。',
    DISPATCH_PENDING: '下一轮正在启动，请稍候或追加到队尾。',
    ALREADY_PLACED: '这条待办已启动，请查看运行进度。',
    KEY_CONFLICT: '提交内容不匹配，请刷新后核实。',
  }
  return reasons[data?.data?.reasonCode] || data?.message || '请求未受理，请刷新后重试。'
}

export function useInbox(caps: Ref<Capabilities | undefined>) {
  const snapshot = shallowRef<InboxSnapshot>()
  const pending = shallowRef<Pending>()
  const missing = ref(false)
  const busy = ref(false)
  const notice = ref('')
  const readError = ref('')
  const enabled = computed(() => caps.value?.inboxVersion === 1)
  const reply = computed(() => s.runState !== 'running' && snapshot.value?.pendingReplyRunId)
  const available = computed(() => !reply.value && enabled.value && caps.value?.followUp && snapshot.value?.followUp === true && !readError.value)
  const items = computed(() => snapshot.value?.items || [])
  const scope = computed(() => s.activeId && account.value ? 'ai-inbox:' + account.value.id + ':' + s.activeId : '')
  const blocked = computed(() => !!pending.value || busy.value)
  const focusList = ref(0)
  const canAppend = computed(() => items.value.length && (s.runState !== 'running' || snapshot.value?.state === 'held'))
  const automatic = computed(() => caps.value?.followUpIdleStart === true && snapshot.value?.followUpIdleStart === true)
  const canRetry = computed(() => {
    const op = pending.value?.original
    if (!missing.value || !op || busy.value || !enabled.value || readError.value) return false
    if (op.kind === 'edit' && !available.value) return false
    if (op.body.whenBusy && (!available.value || (op.body.whenIdle === 'start' && !automatic.value))) return false
    return true
  })

  let epoch = 0
  let reading = 0
  let timer: number
  let channel: BroadcastChannel | undefined
  let disposed = false

  // Only the stable key survives refresh. Neither drafts nor attachment references go into browser storage.
  function remember(key: string, op?: Pending) {
    if (op) pendingByScope.set(key, op)
    else pendingByScope.delete(key)
    if (scope.value === key) pending.value = op
    try {
      if (op) sessionStorage.setItem(key, JSON.stringify({ id: op.id, kind: op.kind }))
      else sessionStorage.removeItem(key)
    } catch { /* Session storage may be unavailable. Keep the key in memory. */ }
  }
  function settle(key: string, operation: Pending) {
    // A late response after navigating away must not erase a newer journal entry.
    if (pendingByScope.get(key)?.id === operation.id) remember(key)
  }
  watch(scope, key => {
    epoch++
    reading++
    channel?.close()
    channel = undefined
    clearTimeout(timer)
    snapshot.value = undefined
    notice.value = readError.value = ''
    busy.value = false
    missing.value = false
    pending.value = pendingByScope.get(key)
    if (!key) return
    try {
      if (!pending.value) pending.value = JSON.parse(sessionStorage.getItem(key) || 'null') || undefined
    } catch { /* No local journal. */ }
    if (typeof BroadcastChannel !== 'undefined') {
      channel = new BroadcastChannel(key)
      channel.onmessage = () => void refresh()
    }
  }, { immediate: true, flush: 'sync' })

  watch(enabled, active => {
    if (active) return
    reading++
    clearTimeout(timer)
    snapshot.value = undefined
    readError.value = ''
  }, { flush: 'sync' })

  function schedule() {
    clearTimeout(timer)
    if (disposed || !enabled.value || !scope.value) return
    const active = items.value.length || pending.value || s.runState === 'running'
    timer = window.setTimeout(refresh, document.hidden ? 30000 : active ? 2000 : 15000)
  }
  async function refresh() {
    if (!enabled.value || !scope.value || disposed) return
    if (s.loadingHistory) return schedule()
    const request = ++reading
    try {
      const next = await getInbox(s.activeId)
      if (request !== reading || !enabled.value) return
      const previous = snapshot.value
      if (!Array.isArray(next.items) || !Number.isSafeInteger(next.inboxRevision)) throw Error('invalid inbox')
      if (next.inboxRevision < Math.max(previous?.inboxRevision ?? 0, s.inboxRevision ?? 0)) return
      snapshot.value = next
      readError.value = ''
      const run = (s.runState === 'running' || s.runState === 'waiting_approval') ? s.runId : ''
      const changed = run !== (next.activeRunId || '')
      const missed = !run && (s.inboxRevision != null
        ? s.inboxRevision < next.inboxRevision
        : previous && previous.items.length > next.items.length)
      if (!s.sending && !s.submittingApproval && !s.loadingHistory && s.runState !== 'waiting_approval' && (changed || missed)) await reloadRun()
    } catch (e: any) {
      if (request !== reading) return
      if ([403, 404].includes(e.response?.status)) snapshot.value = undefined
      readError.value = '待办状态未同步'
    } finally {
      if (request === reading) schedule()
    }
  }
  watch([scope, enabled, () => s.runState, () => s.runId, () => s.loadingHistory, () => s.sending], () => {
    if (enabled.value && !s.sending) void refresh()
  }, { immediate: true })
  function wake() {
    if (!document.hidden) void refresh()
  }
  window.addEventListener('focus', wake)
  window.addEventListener('online', wake)
  document.addEventListener('visibilitychange', wake)
  onScopeDispose(() => {
    disposed = true
    epoch++
    reading++
    channel?.close()
    clearTimeout(timer)
    window.removeEventListener('focus', wake)
    window.removeEventListener('online', wake)
    document.removeEventListener('visibilitychange', wake)
  })

  async function perform(operation: Pending, query = false) {
    if (busy.value || !scope.value || disposed || pending.value && pending.value.id !== operation.id) return false
    const key = scope.value
    const current = epoch
    const id = s.activeId
    const isSubmit = operation.kind === 'submit'
    const owner = account.value
    busy.value = true
    missing.value = false
    notice.value = ''
    remember(key, operation)
    try {
      let result: Receipt
      try {
        result = query ? await lookup(id, operation) : await writeInbox(id, operation.original!)
      } catch (e: any) {
        const code = e.response?.status
        if (query && code === 404 && current === epoch) {
          missing.value = true
          notice.value = operation.original
            ? '暂未查到该编号。可继续核查，或在能力可用时按原编号重试。'
            : '暂未查到该编号。刷新后没有原请求，请勿重复发送相同任务。'
          return false
        }
        if (current === epoch && code === 403) snapshot.value = undefined
        if (query || !code || code >= 500 || code === 408) {
          if (current === epoch) notice.value = '尚未确认受理结果，请按原提交编号核查。'
          return false
        }
        if (current === epoch) {
          notice.value = errorText(e)
          if (code === 403 || code === 404) snapshot.value = undefined
        }
        settle(key, operation)
        return false
      }
      if (!result || (isSubmit && !['started', 'queued'].includes(result.admission || ''))
        || (!isSubmit && result.requestId !== operation.id)) {
        if (current === epoch) notice.value = '返回信息不完整，请核查受理结果。'
        return false
      }
      settle(key, operation)
      if (owner !== account.value || current !== epoch) return true
      operation.clearDraft?.()
      channel?.postMessage('changed')
      if (isSubmit) {
        const queued = result.status === 'queued' || (!result.status && result.admission === 'queued' && !result.dispatchedRunId)
        if (queued || result.status === 'done') notice.value = ''
        else if (result.status === 'unanswered') notice.value = result.reasonCode === 'aborted'
          ? '本条待办已撤回。' : '本次提交未获得回答，请核查运行记录。'
        else notice.value = operation.original?.body.whenBusy === 'followUp' ? '已开始下一轮' : ''
        if (!queued) await reloadRun()
      } else {
        notice.value = ({ edit: '待办已更新', withdraw: '已撤回待办', clear: '待办已清空', drain: '已提交下一条执行请求' } as Record<string, string>)[operation.kind]
      }
      return true
    } finally {
      if (current === epoch) {
        busy.value = false
        void refresh()
      }
    }
  }

  function dismissMissing() {
    if (!missing.value || !pending.value || busy.value) return
    // A missing receipt cannot cancel a delayed request. Keep its identifier for later investigation.
    const id = pending.value.id
    try { sessionStorage.setItem(scope.value + ':last-missing', JSON.stringify({ id, kind: pending.value.kind })) } catch {}
    remember(scope.value)
    missing.value = false
    notice.value = '已结束本地核查，未撤销或重发请求。原编号 ' + id
    void refresh()
  }

  async function check(retry = false) {
    const op = pending.value
    if (!op || (retry && !canRetry.value)) return
    await perform(op, !retry)
  }

  function submit(mode: 'ordinary' | 'follow' | 'append' | 'reply', onAbort: 'keep' | 'withdraw') {
    if (blocked.value || s.runState === 'waiting_approval') return
    if (!enabled.value) return mode === 'ordinary' ? sendV2Message() : undefined
    const strategy: Record<string, unknown> = {}
    if (mode === 'reply') {
      if (!reply.value || readError.value || s.regenerate) return
      strategy.replyToRunId = reply.value
    } else if (mode !== 'ordinary') {
      if (!available.value || s.regenerate) return
      strategy.whenBusy = 'followUp'
      strategy.onAbort = onAbort
      if (mode === 'append') {
        if (!canAppend.value) return
        strategy.whenIdle = 'reject'
        strategy.appendToQueue = true
        strategy.expectedInboxRevision = snapshot.value!.inboxRevision
      } else {
        if (s.runState !== 'running' || !s.runId) return
        strategy.whenIdle = automatic.value ? 'start' : 'reject'
        strategy.expectedRunId = s.runId
      }
    } else if (s.runState === 'running') return
    return sendV2Message(undefined, undefined, async (payload, clearDraft) => {
      const original: Write = { kind: 'submit', id: payload.clientMessageId, body: JSON.parse(JSON.stringify({ ...payload, ...strategy })) }
      return perform({ id: original.id, kind: original.kind, original, clearDraft })
    })
  }

  function submitClarification(text: string, response: HumanInputResponse) {
    if (blocked.value || s.sending || s.runState === 'running' || s.runState === 'waiting_approval') return Promise.resolve(false)
    if (!enabled.value) {
      return sendV2Message(text, undefined, undefined, response)
    }
    const strategy: Record<string, unknown> = {}
    const replyRunId = reply.value || s.pendingClarification?.runId
    if (reply.value && !readError.value) {
      strategy.replyToRunId = replyRunId
    }
    return sendV2Message(text, undefined, async (payload, clearDraft) => {
      const original: Write = {
        kind: 'submit',
        id: payload.clientMessageId,
        body: JSON.parse(JSON.stringify({ ...payload, ...strategy })),
      }
      return perform({ id: original.id, kind: original.kind, original, clearDraft })
    }, response)
  }

  function command(kind: Exclude<Write['kind'], 'submit'>, body: Record<string, unknown>, entry?: string) {
    if (blocked.value || !enabled.value || readError.value) return
    const original: Write = { kind, body, entry, id: requestUuid() }
    return perform({ kind, id: original.id, original })
  }
  return { reply, snapshot, pending, busy, blocked, notice, readError, available, items, automatic, canAppend,
    command, check, refresh, submit, submitClarification, focusList, missing, canRetry, dismissMissing }
}
