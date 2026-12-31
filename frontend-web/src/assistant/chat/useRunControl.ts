import { computed, inject, onScopeDispose, provide, ref, watch, type InjectionKey } from 'vue'
import { useInbox } from './useInbox'
import { message } from 'ant-design-vue'
import { continuePlan, getMessages, getPlan, type PlanStep } from '../../api/aiV2'
import {
  executeControl,
  getPanelCapabilities,
  readControl,
  type Capabilities,
  type Command,
} from '../../api/panelControl'
import { beginIntent, findIntent, forgetIntent, pendingIntents, reconcile, type Intent } from './controlJournal'
import { account } from '../../api/session'
import { aiV2State as s, refreshRunPlan, reloadRun, stopV2Run, syncVerifiedPlan } from '../../stores/aiV2Store'
import { getActivePageDescriptor } from '../PageRegistry'
import {
  cancelReason,
  cancellable,
  terminalPlan,
  stepReason,
  validRevision,
  resultText,
} from './panelActions'

type Target = {
  title: string
  description: string
  safe: string
  confirm: string
  command?: Command
  legacyRun?: string
  planId?: string | null
}

const key: InjectionKey<ReturnType<typeof provideRunControl>> = Symbol('runControl')

export function useRunControl() {
  return inject(key)!
}

export function provideRunControl() {
  const capabilities = ref<Capabilities>()
  const capabilityError = ref(false)
  const target = ref<Target>()
  const checking = ref(false)
  const refreshing = ref(false)
  const resuming = ref(false)
  const warning = ref('')
  const notice = ref('')
  const verifying = ref(false)
  const unresolved = ref<Intent[]>([])
  function updateJournal() {
    unresolved.value = pendingIntents(account.value?.id, s.activeId)
  }
  const unknownBinding = computed(() =>
    capabilities.value?.guardedStop && s.runState === 'running' && !!s.runId &&
    !s.sending && s.runPlanId !== null && (typeof s.runPlanId !== 'string' || !s.runPlanId.trim()),
  )
  const stopping = computed(() => !!target.value || checking.value)
  const locked = computed(() => stopping.value || refreshing.value || resuming.value || verifying.value)
  const stopLabel = computed(() => {
    if (!s.runId) return '正在启动'
    if (!s.runPlanId) return '停止生成'
    if (capabilities.value?.guardedStop && s.activePlan?.id === s.runPlanId && terminalPlan(s.activePlan))
      return '仅停止剩余回答'
    return '停止并取消计划'
  })
  let input: Input
  let generation = 0
  let checkId = 0
  let probeId = 0
  function dismiss() {
    target.value = undefined
    warning.value = ''
  }
  function invalidate() {
    checkId++
    checking.value = false
    dismiss()
  }
  async function probe() {
    const id = ++probeId
    try {
      const result = await getPanelCapabilities()
      if (id !== probeId) return
      capabilityError.value = false
      capabilities.value = result
      return result
    } catch {
      if (id === probeId) {
        capabilities.value = undefined
        capabilityError.value = true
        dismiss()
      }
    }
  }
  watch(
    [account, () => s.activeId],
    () => {
      capabilities.value = undefined
      capabilityError.value = false
      notice.value = ''
      updateJournal()
      void probe()
    },
    { immediate: true, flush: 'sync' },
  )
  watch(
    [account, () => s.activeId, () => s.loadingHistory],
    () => {
      generation++
      refreshing.value = resuming.value = verifying.value = false
      invalidate()
    },
    { flush: 'sync' },
  )
  watch(
    [() => s.runId, () => s.runState],
    () => {
      invalidate()
      if (s.runState === 'running' && s.runId) notice.value = ''
    },
    { flush: 'sync' },
  )

  // A newly created run handle does not include its binding. Fetch it before
  // exposing the guarded action. A missing field thereafter requires a manual refresh.
  watch(() => s.sending, (busy, previous) => {
    if (previous && !busy && unknownBinding.value) void refreshRunPlan()
  })
  // A refreshed or replaced target invalidates an open confirmation.
  watch(
    () => {
      const plan = s.activePlan
      const command = input?.kind === 'instance' ? input.step : null
      const step = command ? plan?.steps.find((x) => x.id === command.id) : undefined
      return JSON.stringify([
        s.runPlanId,
        plan?.id,
        plan?.revision,
        plan?.state,
        plan?.control,
        step?.executionId,
        step?.operationId,
        step?.stopControl,
        step?.state,
      ])
    },
    () => {
      if (target.value && !checking.value) invalidate()
    },
  )

  const channel = typeof BroadcastChannel !== 'undefined' ? new BroadcastChannel('ai-panel-control') : null
  if (channel)
    channel.onmessage = ({ data }) => {
      if (data?.user === account.value?.id && s.activeId && data?.ids?.includes(s.activeId)) void refreshRunPlan()
    }
  function reprobe() {
    if (s.activeId && !locked.value) void probe()
  }
  window.addEventListener('focus', reprobe)
  onScopeDispose(() => {
    window.removeEventListener('focus', reprobe)
    generation++
    probeId++
    checkId++
    channel?.close()
  })

  async function runTarget(caps: Capabilities, request: number): Promise<Target | undefined> {
    const conversationId = s.activeId
    const snapshot = await getMessages(conversationId, undefined, 1)
    if (request !== checkId) return
    const run = snapshot.activeRun
    if (!run || run.runId !== s.runId || run.state !== 'running') {
      dismiss()
      message.info('运行已结束或发生变化，已刷新会话')
      await reloadRun()
      return
    }
    const binding = run.planId
    if (caps.guardedStop && binding !== null && (typeof binding !== 'string' || !binding.trim())) {
      s.runPlanId = undefined
      dismiss()
      return
    }
    if (!caps.guardedStop && findIntent(account.value?.id, 'run', run.runId)) {
      dismiss()
      message.warning('仍有停止请求待核实，请先查询操作结果')
      return
    }
    await syncVerifiedPlan(snapshot)
    if (request !== checkId) return
    const plan = binding && s.activePlan?.id === binding ? s.activePlan : null
    if (binding && (!plan || s.planError || !validRevision(plan))) throw new Error()
    const remaining = !!(caps.guardedStop && plan && terminalPlan(plan))
    if (caps.guardedStop && plan && !remaining) {
      const reason = cancelReason(plan)
      if (
        reason ||
        !cancellable(plan) ||
        plan.control?.boundRun?.runId !== run.runId ||
        plan.control.boundRun.conversationId !== conversationId
      ) {
        dismiss()
        message.warning(reason || '运行绑定待核实，请刷新计划')
        return
      }
    }
    const title = remaining ? '仅停止剩余回答' : plan ? '停止并取消计划' : '停止生成'
    return {
      title,
      safe: '继续运行',
      confirm: plan ? title : '确认停止',
      planId: binding,
      description: remaining
        ? '计划“' +
          plan!.goal +
          '”已' +
          (plan!.state === 'succeeded' ? '完成' : '取消') +
          '，停止剩余回答不会改变计划状态。'
        : plan
          ? '停止后将中断当前回答并取消“' + plan.goal + '”，尚未执行的步骤将被取消，计划无法恢复。'
          : caps.guardedStop
            ? '当前回答尚未绑定计划，将仅停止本轮生成。'
            : '如果停止时当前回答已关联任务计划，该计划也会被取消且无法恢复。',
      ...(caps.guardedStop
        ? {
            command: {
              action: 'run',
              id: run.runId,
              body: { conversationId, expectedPlanId: binding!, expectedPlanRevision: plan?.revision ?? null },
            } as Command,
          }
        : { legacyRun: run.runId }),
    }
  }

  type Input =
    { kind: 'run' } | { kind: 'plan'; id: string } | { kind: 'instance'; id: string; step: PlanStep; name: string }
  async function readTarget(request: number) {
    const caps = await probe()
    if (!caps || request !== checkId) return
    if (input.kind === 'run') return runTarget(caps, request)
    const current = input
    const plan = await getPlan(current.id)
    if (request !== checkId) return
    if (plan.id !== current.id || s.activePlan?.id !== current.id || s.activePlan.revision > plan.revision)
      throw new Error()
    s.activePlan = plan
    if (current.kind === 'plan') {
      const reason = cancelReason(plan)
      if (
        !caps.planCancel ||
        !cancellable(plan) ||
        reason ||
        (s.runState === 'running' && s.runPlanId === plan.id)
      ) {
        dismiss()
        message.warning(reason || '计划状态已变化，请刷新后重试')
        return
      }
      const bound = plan.control!.boundRun
      return {
        title: '取消计划',
        safe: '保留计划',
        confirm: '取消计划',
        description:
          '将取消计划“' +
          plan.goal +
          '”和未执行的步骤，计划无法恢复。' +
          (bound ? '同时停止会话 ' + bound.title + ' 中的回答。' : '当前没有绑定的回答。'),
        command: {
          action: 'plan',
          id: plan.id,
          body: {
            revision: plan.revision,
            expectedRunId: bound?.runId ?? null,
            expectedRunConversationId: bound?.conversationId ?? null,
          },
        },
      } satisfies Target
    }
    const step = plan.steps.find((x) => x.id === current.step.id)
    if (
      !caps.stream ||
      !step ||
      !['running', 'accepted'].includes(step.state) ||
      stepReason(step) ||
      step.executionId !== current.step.executionId ||
      step.operationId !== current.step.operationId ||
      step.instanceRef !== current.step.instanceRef
    ) {
      dismiss()
      message.warning('任务状态或执行批次已变化，请重新查看')
      return
    }
    return {
      title: '停止任务',
      safe: '保留任务',
      confirm: '停止任务',
      description:
        '将停止“' +
        current.name +
        '”（实时作业 ' +
        step.instanceRef!.slice(7) +
        '），执行批次 ' +
        step.executionId +
        '。提前停止将阻止依赖此步骤成功的后续任务，不会取消计划或中断回答。',
      command: {
        action: 'instance',
        id: step.instanceRef!,
        body: { executionId: step.executionId!, operationId: step.operationId!, stepId: step.id },
      },
    } satisfies Target
  }

  function notifyOtherConversation(intent: Intent) {
    channel?.postMessage({ user: account.value?.id, ids: [intent.conversationId, intent.remote] })
    if (intent.remote && intent.remote !== s.activeId)
      void getMessages(intent.remote, undefined, 1).catch(() => {})
  }

  async function checkResults() {
    if (locked.value || s.loadingHistory) return
    const version = generation
    verifying.value = true
    try {
      const texts: string[] = []
      for (const intent of unresolved.value) {
        const result = await readControl(intent.requestId).catch(() => null)
        if (version !== generation) return
        texts.push(reconcile(intent, result))
        if (result) notifyOtherConversation(intent)
      }
      notice.value = texts.join('。')
      updateJournal()
      await refreshRunPlan()
    } finally {
      if (version === generation) verifying.value = false
    }
  }

  async function submit(command: Command, request: number) {
    const version = generation
    const remote = command.action === 'plan' ? command.body.expectedRunConversationId : s.activePlan?.conversationId
    const { intent, saved } = beginIntent(account.value?.id, s.activeId, command, remote)
    updateJournal()
    let result: import('../../api/panelControl').ControlResult | null = saved
      ? await readControl(intent.requestId).catch(() => null)
      : null
    if (request !== checkId) return
    if (!result && JSON.stringify(intent.command) !== JSON.stringify(command)) {
      dismiss()
      message.warning('上次操作仍待确认，请刷新原目标')
      await refreshRunPlan()
      return
    }
    if (!result) {
      try {
        result = await executeControl(command, intent.requestId)
      } catch (error: any) {
        if (version !== generation) return
        if ([400, 401, 403, 404, 409, 422].includes(error.response?.status)) {
          forgetIntent(intent)
          updateJournal()
          if (request !== checkId) return
          dismiss()
          message.warning(error.response?.data?.message || '无法执行操作，请刷新后重新确认')
          await refreshRunPlan()
          return
        }
      }
    }
    if (version !== generation) return
    // The SSE terminal event may precede this response. Keep the journal in sync
    // without dismissing a new dialog or overwriting a later run's notice.
    if (!result || !resultText(intent.command, result)) {
      result = await readControl(intent.requestId).catch(() => null)
    }
    if (version !== generation) return
    const text = reconcile(intent, result)
    updateJournal()
    notifyOtherConversation(intent)
    if (request !== checkId) return
    notice.value = text
    dismiss()
    await refreshRunPlan()
  }

  async function verify(next: Input, previous?: Target) {
    if (checking.value || resuming.value || refreshing.value || verifying.value) return
    input = next
    const request = ++checkId
    checking.value = true
    warning.value = ''
    try {
      const fresh: Target | undefined = await readTarget(request)
      if (request !== checkId || !fresh) return
      if (!previous || JSON.stringify(fresh) !== JSON.stringify(previous)) {
        target.value = fresh
        if (previous) warning.value = '运行关联的计划或确认内容已变化，请重新确认。'
        return
      }
      if (fresh.legacyRun) await stopV2Run(fresh.legacyRun)
      else if (fresh.command) await submit(fresh.command, request)
    } catch {
      if (request !== checkId) return
      if (target.value) warning.value = '暂时无法确认运行状态，请重试。'
      else message.warning('暂时无法确认运行或计划状态，请刷新后重试。')
    } finally {
      if (request === checkId) checking.value = false
    }
  }
  function stop() {
    if (s.runState === 'running' && s.activeId && s.runId && !locked.value) return verify({ kind: 'run' })
  }
  function cancelPlan() {
    if (s.activePlan && !locked.value) return verify({ kind: 'plan', id: s.activePlan.id })
  }
  function stopTask(step: PlanStep, name: string) {
    if (s.activePlan && !locked.value) return verify({ kind: 'instance', id: s.activePlan.id, step, name })
  }
  function confirmStop() {
    if (target.value) return verify(input, target.value)
  }
  const blockedReason = computed(() => {
    if (s.runState === 'running' || s.sending) return '当前会话正在运行'
    if (refreshing.value || resuming.value || s.loadingHistory || s.loadingPlan) return '正在更新计划'
    if (s.planError || typeof s.activePlan?.canContinue !== 'boolean') return '暂时无法确认计划状态，请稍后刷新'
    return s.activePlan.canContinue ? '' : s.activePlan.continueBlockedReason || '当前计划无法继续'
  })
  async function refresh() {
    if (locked.value || s.loadingPlan || !s.activeId) return
    const version = generation
    refreshing.value = true
    try {
      await Promise.all([probe(), refreshRunPlan()])
    } finally {
      if (generation === version) refreshing.value = false
    }
  }
  async function resume() {
    const plan = s.activePlan
    if (!plan || locked.value || blockedReason.value) return
    const version = generation
    const conversationId = s.activeId
    resuming.value = true
    try {
      const handle = await continuePlan(plan.id, {
        conversationId,
        revision: plan.revision,
        page: s.pageEnabled ? getActivePageDescriptor() : undefined,
      })
      if (generation === version && s.runState !== 'running' && s.activePlan?.id === plan.id) {
        if (plan.conversationId && plan.conversationId !== conversationId) {
          channel?.postMessage({ user: account.value?.id, ids: [plan.conversationId, conversationId] })
          void getMessages(plan.conversationId, undefined, 1).catch(() => {})
        }
        await reloadRun({ runId: handle.runId, planId: plan.id })
      }
    } catch (error: any) {
      // http already displays the server's conflict reason. Never retry a write.
      if (generation === version && error.response?.status === 409) {
        await refreshRunPlan()
      }
    } finally {
      if (generation === version) resuming.value = false
    }
  }
  const control = {
    inbox: useInbox(capabilities),
    capabilities,
    unknownBinding,
    unresolved,
    verifying,
    checkResults,
    capabilityError,
    probe,
    cancelPlan,
    stopTask,
    locked,
    notice,
    stop,
    stopping,
    stopLabel,
    refreshing,
    resuming,
    refresh,
    resume,
    blockedReason,
    target,
    checking,
    warning,
    confirmStop,
    dismiss,
  }
  provide(key, control)
  return control
}
