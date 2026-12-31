<template>
  <section v-if="plan || s.planError || s.runPlanId" class="overview-section">
    <h3>
      任务进度
      <small v-if="plan && !bound">最近计划</small>
      <span v-if="plan" class="ov-meta">{{
        plan.state === 'planned' && plan.canContinue && !bound ? '等待继续' : stateText(plan.state)
      }}</span>
    </h3>
    <div v-if="s.planError" class="ov-error" role="alert">{{ s.planError }}</div>
    <template v-if="plan">
      <div class="ov-line">
        <strong>{{ plan.goal }}</strong>
        <span v-if="plan.steps.length" class="ov-meta">已完成 {{ done }}/{{ plan.steps.length }}</span>
      </div>
      <progress v-if="plan.steps.length" aria-label="已完成步骤" :value="done" :max="plan.steps.length" />
      <p v-else class="ov-note">等待生成步骤</p>
      <ol class="ov-steps">
        <li v-for="step in steps" :key="step.id" :class="{ 'ov-current': step.state === 'running' }">
          <div class="ov-line">
            <component :is="step.icon" aria-hidden="true" />
            <span class="ov-grow">{{ step.name }}</span>
            <span class="ov-meta" :class="{ 'ov-error': step.state === 'failed' }">{{
              stateText(step.state)
            }}</span>
          </div>
          <div v-if="step.waiting" class="ov-note">等待{{ step.waiting }}完成</div>
          <div v-if="step.error" class="ov-error">{{ step.error }}</div>
          <div v-if="step.state === 'unknown'" class="ov-note">系统正在核实业务任务的执行结果。</div>
          <div v-if="step.stopStatus" class="ov-note" role="status">{{ step.stopStatus }}</div>
          <div v-if="step.stopReason && step.stopReason !== step.stopStatus" class="ov-note">
            {{ step.stopReason }}
          </div>
          <div v-if="step.result || step.instance || step.canStop" class="ov-actions">
            <button v-if="step.result" @click="emit('inspect', step.result)">查看结果</button>
            <button v-if="step.instance" @click="emit('instance', step.instance)">查看实例</button>
            <button
              v-if="step.canStop"
              class="ov-error"
              :disabled="locked || s.loadingPlan || !!s.planError || s.sending"
              @click="stopTask(step, step.name)"
            >
              停止任务
            </button>
          </div>
        </li>
      </ol>
    </template>
    <p v-else-if="!s.planError" role="status">正在读取计划</p>
    <div class="ov-actions">
      <button :disabled="locked || s.loadingPlan || s.sending" @click="refresh()">
        {{ refreshing || s.loadingPlan ? '正在刷新' : '刷新' }}
      </button>
      <button v-if="bound" class="ov-error" :disabled="locked || !s.runId || !capabilities" @click="stop()">
        {{ stopping ? '正在停止' : stopLabel }}
      </button>
      <button v-else-if="plan" :disabled="locked || !!blockedReason" @click="resume()">
        {{ resuming ? '正在继续' : '继续执行' }}
      </button>
      <button
        v-if="showCancel"
        class="ov-error"
        :disabled="locked || s.loadingPlan || !!cancelBlocked || s.sending"
        @click="cancelPlan()"
      >
        取消计划
      </button>
    </div>
    <div v-if="showCancel && cancelBlocked" class="ov-note">{{ cancelBlocked }}</div>
    <div v-if="!bound && plan && blockedReason" class="ov-note">{{ blockedReason }}</div>
  </section>
</template>
<script setup lang="ts">
import { computed } from 'vue'
import {
  CheckCircleOutlined,
  ClockCircleOutlined,
  CloseCircleOutlined,
  MinusCircleOutlined,
  QuestionCircleOutlined,
  PlayCircleOutlined,
} from '@ant-design/icons-vue'
import { aiV2State as s } from '../../stores/aiV2Store'
import { clean, title } from './helpers'
import { completedSteps, instanceId, stateText, succeeded } from './panelData'
import { cancellable, cancelReason, stepReason, stopText } from './panelActions'
import { useRunControl } from './useRunControl'

const props = defineProps<{ operations: Record<string, any>[] }>()
const emit = defineEmits(['inspect', 'instance'])
const {
  capabilities,
  unknownBinding,
  cancelPlan,
  stopTask,
  locked,
  stop,
  stopLabel,
  stopping,
  refresh,
  resume,
  refreshing,
  resuming,
  blockedReason,
} = useRunControl()
const plan = computed(() => s.activePlan)
const bound = computed(() => s.runState === 'running' && !!s.runPlanId && s.runPlanId === plan.value?.id)
const showCancel = computed(
  () => capabilities.value?.planCancel && plan.value && !unknownBinding.value && !bound.value && cancellable(plan.value),
)
const cancelBlocked = computed(() => s.planError || (plan.value && cancelReason(plan.value)))
const done = computed(() => (plan.value ? completedSteps(plan.value) : 0))
const steps = computed(() => {
  const items = plan.value?.steps || []
  const names = items.map((step, i) => {
    const label = title(step.intent?.tool || '')
    return step.intent?.title || (label !== '调用业务工具' ? label : '步骤 ' + (i + 1))
  })
  const byKey = new Map(items.map((item, i) => [item.stepKey, i]))
  return items.map((step, i) => {
    const receipt = step.operationId
      ? props.operations.find((op) => op.operationId === step.operationId)
      : undefined
    const summary = Object.keys(step.resultSummary || {}).length ? step.resultSummary : undefined
    // OperationLedger stores the MCP envelope. Older snapshots contain the result directly.
    const envelope = summary?.requestId && summary.status ? summary : undefined
    const data = envelope ? (envelope.data ?? envelope.error ?? receipt?.data) : (summary ?? receipt?.data)
    const instance =
      instanceId(step.instanceRef) ||
      receipt?.instance ||
      instanceId(summary?.instanceRef) ||
      instanceId(data?.instanceRef)
    const waiting = (step.dependsOn || []).flatMap((key) => {
      const j = byKey.get(key)
      return j !== undefined && !succeeded(items[j].state) ? ['“' + names[j] + '”'] : []
    })
    const error =
      step.lastError?.safeMessage || step.lastError?.message || step.lastError?.summary || step.lastError?.error
    const icon = succeeded(step.state)
      ? CheckCircleOutlined
      : (
          {
            planned: ClockCircleOutlined,
            pending: ClockCircleOutlined,
            accepted: ClockCircleOutlined,
            running: PlayCircleOutlined,
            failed: CloseCircleOutlined,
            cancelled: MinusCircleOutlined,
          } as Record<string, any>
        )[step.state] || QuestionCircleOutlined
    const activeTask = ['running', 'accepted'].includes(step.state)
    const stream = capabilities.value?.stream === true
    const stopReason = activeTask && capabilities.value
      ? stream ? stepReason(step) : step.stopControl?.reason || ''
      : ''
    return {
      ...step,
      stopReason,
      canStop: stream && activeTask && !stopReason,
      stopStatus: stream && step.stopControl?.supported ? stopText(step.stopControl.stopState) : '',
      name: names[i],
      icon,
      waiting: ['planned', 'pending'].includes(step.state) ? waiting.join('、') : '',
      error: step.state === 'failed' && typeof error === 'string' ? clean(error).slice(0, 240) : '',
      instance,
      result:
        receipt || summary || step.operationId
          ? {
              ...receipt,
              name: names[i],
              operationId: step.operationId,
              tool: step.operationId ? receipt?.tool || step.intent?.tool : undefined,
              status: step.operationState || receipt?.status || step.state,
              receipt: envelope || receipt?.receipt,
              instance,
              data,
            }
          : undefined,
    }
  })
})
</script>
