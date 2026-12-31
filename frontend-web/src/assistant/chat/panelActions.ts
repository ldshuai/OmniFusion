import type { PlanDetail, PlanStep } from '../../api/aiV2'
import type { Command, ControlResult } from '../../api/panelControl'

export const terminalPlan = (plan: PlanDetail) => ['succeeded', 'cancelled'].includes(plan.state)
export const cancellable = (plan: PlanDetail) => ['planned', 'running', 'failed'].includes(plan.state)
const valid = (value?: string | null): value is string => typeof value === 'string' && !!value.trim()
export const validRevision = (plan: PlanDetail) => Number.isSafeInteger(plan.revision) && plan.revision >= 0

export function cancelReason(plan: PlanDetail) {
  const control = plan.control
  const run = control?.boundRun
  if (control?.canCancel !== true) return control?.blockedReason || '无法确认取消权限，请刷新计划'
  if (
    !validRevision(plan) ||
    !valid(plan.goal) ||
    (run !== null && (!valid(run?.runId) || !valid(run?.conversationId) || !valid(run?.title)))
  )
    return '无法确认受影响的运行，请刷新计划'
  return ''
}

export function stepReason(step: PlanStep) {
  const control = step.stopControl
  if (!control?.supported) return control?.reason || '暂不支持停止此类任务'
  if (
    !/^stream:[1-9]\d*$/.test(step.instanceRef || '') ||
    !valid(step.executionId) ||
    !valid(step.operationId) ||
    !valid(step.id)
  )
    return '缺少可验证的执行批次，只能查看'
  if (control.stopState && control.stopState !== 'failed') return stopText(control.stopState)
  if (control.allowed !== true) return control.reason || '当前不可停止此任务'
  return ''
}

export function stopText(state?: string | null) {
  switch (state) {
    case 'requested':
      return '已提交停止请求，等待确认'
    case 'stopped':
      return '任务已提前停止'
    case 'failed':
      return '停止任务失败'
    case 'unknown':
      return '正在核实停止结果'
    case 'already_finished':
      return '任务已自然结束'
    case 'unsupported':
      return '不支持停止此任务'
    default:
      return state ? '停止状态待确认' : ''
  }
}

export function resultText(command: Command, result: ControlResult) {
  if (!result || typeof result !== 'object') return ''
  if (command.action === 'instance') {
    if (!('stopState' in result) || result.executionId !== command.body.executionId) return ''
    if (!['requested', 'unknown', 'failed', 'stopped', 'already_finished'].includes(result.stopState)) return ''
    return stopText(result.stopState)
  }
  if (!('upstreamState' in result)) return ''
  const upstream = { not_required: '', acknowledged: '', pending: '，等待上游确认', failed: '，上游通知失败' }[
    result.upstreamState
  ]
  if (upstream === undefined) return ''
  if (command.action === 'plan') {
    if (result.planId !== command.id || result.planState !== 'cancelled') return ''
    return '计划已取消' + (result.state === 'cancelled' ? '，已停止绑定的回答' : '') + upstream
  }
  if (result.runId !== command.id) return ''
  if (result.state === 'done' || result.state === 'failed') return '本轮运行已结束'
  if (result.state !== 'cancelled' || result.planId !== command.body.expectedPlanId) return ''
  return '已停止生成' + upstream
}

export function requestUuid() {
  if (crypto.randomUUID) return crypto.randomUUID()
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6] & 15) | 64
  bytes[8] = (bytes[8] & 63) | 128
  return Array.from(bytes, (n, i) => ([4, 6, 8, 10].includes(i) ? '-' : '') + n.toString(16).padStart(2, '0')).join(
    '',
  )
}
