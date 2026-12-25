<template>
  <a-modal
    :open="open"
    width="736px"
    centered
    :confirmLoading="saving"
    okText="保存策略"
    cancelText="取消"
    @update:open="$emit('update:open', $event)"
    @ok="handleConfirm"
  >
    <template #title>
      <div class="sched-modal-title">
        <span class="dc-glyph sm tone-blue" aria-hidden="true"><ClockCircleOutlined /></span>
        <span>定时调度策略配置</span>
        <span v-if="taskName" class="dc-badge tone-blue">{{ taskName }}</span>
      </div>
    </template>

    <div class="sched-body">
      <!-- 1. 四选一可视化策略卡片 -->
      <div class="strategy-grid" role="group" aria-label="调度策略模式">
        <button
          v-for="card in strategyCards"
          :key="card.type"
          type="button"
          class="strategy-card"
          :class="{ active: localType === card.type }"
          :aria-pressed="localType === card.type"
          @click="selectStrategy(card.type)"
        >
          <span class="strategy-icon" aria-hidden="true">
            <component :is="card.icon" />
          </span>
          <div class="strategy-text">
            <span class="strategy-label">{{ card.label }}</span>
            <span class="strategy-desc">{{ card.desc }}</span>
          </div>
          <span v-if="localType === card.type" class="strategy-active-dot" aria-hidden="true" />
        </button>
      </div>

      <!-- 2. 手动执行 -->
      <div v-if="localType === 'MANUAL'" class="panel-box manual-box">
        <PlayCircleOutlined class="manual-icon" />
        <div>
          <div class="manual-title">按需手动触发模式</div>
          <div class="manual-desc">{{ manualModeDesc }}</div>
        </div>
      </div>

      <!-- 3. 周期执行 (INTERVAL) -->
      <div v-else-if="localType === 'INTERVAL'" class="panel-box">
        <div class="section-label">快捷周期预设</div>
        <div class="preset-row">
          <button
            v-for="p in intervalPresets"
            :key="p.seconds"
            type="button"
            class="preset-pill"
            :class="{ active: intervalTotalSeconds === p.seconds }"
            @click="applyIntervalPreset(p.seconds)"
          >
            {{ p.label }}
          </button>
        </div>

        <div class="section-label" style="margin-top: 14px">自定义执行间隔</div>
        <div class="interval-builder">
          <span class="builder-text">每隔</span>
          <a-input-number
            v-model:value="intervalValue"
            :min="1"
            :max="9999"
            style="width: 112px"
          />
          <a-segmented
            v-model:value="intervalUnit"
            :options="[
              { label: '秒', value: 's' },
              { label: '分钟', value: 'm' },
              { label: '小时', value: 'h' },
              { label: '天', value: 'd' }
            ]"
          />
          <span class="builder-text">自动执行一次</span>
        </div>

        <div v-if="intervalTotalSeconds < minIntervalSec" class="warn-strip">
          <ExclamationCircleOutlined />
          <span>当前任务类型最小周期为 {{ minIntervalSec }} 秒，保存时将自动按 {{ minIntervalSec }} 秒生效。</span>
        </div>

        <div class="preview-card">
          <div class="preview-head">
            <span class="preview-summary">{{ describeInterval(effectiveIntervalSeconds) }}</span>
            <span class="expr-badge mono-text">{{ effectiveIntervalSeconds }}s</span>
          </div>
          <div class="preview-runs">
            <div class="runs-title">预计近期触发时间（启用后立即执行首次）：</div>
            <div class="runs-grid">
              <span v-for="(t, i) in intervalNextRuns" :key="i" class="run-chip mono-text tabular-num">
                <span class="run-idx">#{{ i + 1 }}</span> {{ t }}
              </span>
            </div>
          </div>
        </div>
      </div>

      <!-- 4. 指定时间执行 (ONCE) -->
      <div v-else-if="localType === 'ONCE'" class="panel-box">
        <div class="section-label">快捷时间点</div>
        <div class="preset-row">
          <button
            v-for="p in oncePresets"
            :key="p.label"
            type="button"
            class="preset-pill"
            @click="applyOncePreset(p.calc)"
          >
            {{ p.label }}
          </button>
        </div>

        <div class="section-label" style="margin-top: 14px">选择精确触发日期与时间</div>
        <div class="once-picker-row">
          <a-date-picker
            v-model:value="onceDateVal"
            show-time
            format="YYYY-MM-DD HH:mm:ss"
            placeholder="请选择触发日期与时间"
            style="width: 260px"
            :allowClear="false"
          />
          <span class="tz-hint">本地时区 (UTC+8)</span>
        </div>

        <div v-if="onceIsPast" class="warn-strip">
          <ExclamationCircleOutlined />
          <span>所选时间早于当前时刻，请选择未来的执行时间点。</span>
        </div>

        <div class="preview-card">
          <div class="preview-head">
            <span class="preview-summary">
              {{ onceDateVal ? `将于 ${formatPreviewTime(onceDateVal)} 触发一次` : '请选择触发时间' }}
            </span>
          </div>
          <div class="iso-row">
            <span class="iso-label">ISO-8601 (UTC)：</span>
            <code class="expr-badge mono-text">{{ onceIsoExpr || '—' }}</code>
          </div>
        </div>
      </div>

      <!-- 5. 调度 Cron 表达式 (CRON) -->
      <div v-else class="panel-box">
        <div class="cron-top-bar">
          <span class="section-label" style="margin: 0">常用调度模板</span>
          <a-segmented
            v-model:value="cronEditorMode"
            size="small"
            :options="[
              { label: '可视化向导', value: 'wizard' },
              { label: '按字段精调', value: 'fields' }
            ]"
          />
        </div>

        <div class="preset-row" style="margin-top: 8px">
          <button
            v-for="p in cronPresets"
            :key="p.expr"
            type="button"
            class="preset-pill"
            :class="{ active: cronExpr.trim() === p.expr }"
            @click="applyCronPreset(p.expr)"
          >
            {{ p.label }}
          </button>
        </div>

        <!-- 5A. 可视化向导 -->
        <div v-if="cronEditorMode === 'wizard'" class="wizard-box">
          <div class="wizard-freq-row">
            <span class="builder-text">执行周期：</span>
            <a-segmented
              v-model:value="wiz.freq"
              size="small"
              :options="[
                { label: '按分钟', value: 'minute' },
                { label: '按小时', value: 'hour' },
                { label: '按天', value: 'day' },
                { label: '按周', value: 'week' },
                { label: '按月', value: 'month' }
              ]"
              @change="syncCronFromWizard"
            />
          </div>

          <!-- 按分钟 -->
          <div v-if="wiz.freq === 'minute'" class="wizard-controls">
            <span class="builder-text">每隔</span>
            <a-input-number v-model:value="wiz.minuteStep" :min="1" :max="59" size="small" style="width: 74px" @change="syncCronFromWizard" />
            <span class="builder-text">分钟，在第</span>
            <a-input-number v-model:value="wiz.second" :min="0" :max="59" size="small" style="width: 74px" @change="syncCronFromWizard" />
            <span class="builder-text">秒触发</span>
          </div>

          <!-- 按小时 -->
          <div v-else-if="wiz.freq === 'hour'" class="wizard-controls">
            <span class="builder-text">每隔</span>
            <a-input-number v-model:value="wiz.hourStep" :min="1" :max="23" size="small" style="width: 74px" @change="syncCronFromWizard" />
            <span class="builder-text">小时，在</span>
            <a-input-number v-model:value="wiz.minute" :min="0" :max="59" size="small" style="width: 70px" @change="syncCronFromWizard" />
            <span class="builder-text">分</span>
            <a-input-number v-model:value="wiz.second" :min="0" :max="59" size="small" style="width: 70px" @change="syncCronFromWizard" />
            <span class="builder-text">秒触发</span>
          </div>

          <!-- 按天 -->
          <div v-else-if="wiz.freq === 'day'" class="wizard-controls">
            <span class="builder-text">每天</span>
            <a-time-picker
              v-model:value="wizTimeVal"
              format="HH:mm:ss"
              size="small"
              :allowClear="false"
              style="width: 126px"
              @change="onWizTimeChange"
            />
            <span class="builder-text">触发执行</span>
          </div>

          <!-- 按周 -->
          <div v-else-if="wiz.freq === 'week'" class="wizard-stack">
            <div class="wizard-controls">
              <span class="builder-text">选择星期：</span>
              <div class="weekday-pills">
                <button
                  v-for="wd in QUARTZ_WEEKDAYS"
                  :key="wd.code"
                  type="button"
                  class="day-chip"
                  :class="{ active: wiz.weekdays.includes(wd.code) }"
                  @click="toggleWizWeekday(wd.code)"
                >
                  {{ wd.label }}
                </button>
              </div>
              <button type="button" class="link-mini" @click="setWizWeekdays(['MON','TUE','WED','THU','FRI'])">工作日</button>
              <button type="button" class="link-mini" @click="setWizWeekdays(['SAT','SUN'])">周末</button>
            </div>
            <div class="wizard-controls">
              <span class="builder-text">触发时间：</span>
              <a-time-picker
                v-model:value="wizTimeVal"
                format="HH:mm:ss"
                size="small"
                :allowClear="false"
                style="width: 126px"
                @change="onWizTimeChange"
              />
            </div>
          </div>

          <!-- 按月 -->
          <div v-else-if="wiz.freq === 'month'" class="wizard-stack">
            <div class="wizard-controls" style="justify-content: space-between; width: 100%">
              <div class="wizard-controls">
                <span class="builder-text">触发时间：</span>
                <a-time-picker
                  v-model:value="wizTimeVal"
                  format="HH:mm:ss"
                  size="small"
                  :allowClear="false"
                  style="width: 126px"
                  @change="onWizTimeChange"
                />
              </div>
              <a-checkbox v-model:checked="wiz.monthLastDay" @change="syncCronFromWizard">
                <span style="font-size: 12px; color: var(--text-secondary)">每月最后一天 (L)</span>
              </a-checkbox>
            </div>
            <div v-if="!wiz.monthLastDay" class="month-day-grid">
              <button
                v-for="d in 31"
                :key="d"
                type="button"
                class="cal-day-btn tabular-num"
                :class="{ active: wiz.monthDays.includes(d) }"
                @click="toggleWizMonthDay(d)"
              >
                {{ d }}
              </button>
            </div>
          </div>
        </div>

        <!-- 5B. 6 字段精调（秒 / 分 / 时 / 日 / 月 / 周） -->
        <div v-else class="wizard-box">
          <div class="field-tabs">
            <button
              v-for="(ft, idx) in fieldDefs"
              :key="ft.key"
              type="button"
              class="field-tab-btn"
              :class="{ active: activeFieldIdx === idx }"
              @click="activeFieldIdx = idx"
            >
              <span>{{ ft.label }}</span>
              <code class="field-tab-val mono-text">{{ cronTokens[idx] }}</code>
            </button>
          </div>

          <div class="field-editor-body">
            <a-radio-group v-model:value="fieldModes[activeFieldIdx]" size="small" @change="onFieldModeChange(activeFieldIdx)">
              <a-radio value="every">每{{ currentFieldDef.label }} (*)</a-radio>
              <a-radio v-if="currentFieldDef.allowQuestion" value="none">不指定 (?)</a-radio>
              <a-radio value="step">周期步长</a-radio>
              <a-radio value="range">指定区间</a-radio>
              <a-radio value="specific">指定值</a-radio>
            </a-radio-group>

            <div v-if="fieldModes[activeFieldIdx] === 'step'" class="field-sub-row">
              <span class="builder-text">从</span>
              <a-input-number
                v-model:value="fieldStepStart[activeFieldIdx]"
                :min="currentFieldDef.min"
                :max="currentFieldDef.max"
                size="small"
                style="width: 72px"
                @change="rebuildFieldToken(activeFieldIdx)"
              />
              <span class="builder-text">开始，每隔</span>
              <a-input-number
                v-model:value="fieldStepEvery[activeFieldIdx]"
                :min="1"
                :max="currentFieldDef.max"
                size="small"
                style="width: 72px"
                @change="rebuildFieldToken(activeFieldIdx)"
              />
              <span class="builder-text">{{ currentFieldDef.label }}</span>
            </div>

            <div v-else-if="fieldModes[activeFieldIdx] === 'range'" class="field-sub-row">
              <span class="builder-text">从</span>
              <a-input-number
                v-model:value="fieldRangeFrom[activeFieldIdx]"
                :min="currentFieldDef.min"
                :max="currentFieldDef.max"
                size="small"
                style="width: 72px"
                @change="rebuildFieldToken(activeFieldIdx)"
              />
              <span class="builder-text">到</span>
              <a-input-number
                v-model:value="fieldRangeTo[activeFieldIdx]"
                :min="currentFieldDef.min"
                :max="currentFieldDef.max"
                size="small"
                style="width: 72px"
                @change="rebuildFieldToken(activeFieldIdx)"
              />
              <span class="builder-text">{{ currentFieldDef.label }}</span>
            </div>

            <div v-else-if="fieldModes[activeFieldIdx] === 'specific'" class="field-specific-grid">
              <template v-if="activeFieldIdx === 5">
                <button
                  v-for="wd in QUARTZ_WEEKDAYS"
                  :key="wd.code"
                  type="button"
                  class="day-chip"
                  :class="{ active: fieldSpecifics[5].includes(wd.code) }"
                  @click="toggleSpecificVal(5, wd.code)"
                >
                  {{ wd.label }}
                </button>
              </template>
              <template v-else>
                <button
                  v-for="v in currentFieldValues"
                  :key="v"
                  type="button"
                  class="cal-day-btn tabular-num"
                  :class="{ active: fieldSpecifics[activeFieldIdx].includes(String(v)) }"
                  @click="toggleSpecificVal(activeFieldIdx, String(v))"
                >
                  {{ v }}
                </button>
              </template>
            </div>
          </div>
        </div>

        <!-- 6 位表达式实时可视化槽 + 直接输入 -->
        <div class="cron-expr-bar">
          <div class="cron-slots">
            <button
              v-for="(ft, idx) in fieldDefs"
              :key="ft.key"
              type="button"
              class="cron-slot"
              :class="{ active: cronEditorMode === 'fields' && activeFieldIdx === idx }"
              @click="cronEditorMode = 'fields'; activeFieldIdx = idx"
            >
              <span class="slot-label">{{ ft.label }}</span>
              <span class="slot-val mono-text tabular-num">{{ cronTokens[idx] || '?' }}</span>
            </button>
          </div>
          <div class="cron-input-row">
            <a-input
              v-model:value="cronExpr"
              size="small"
              class="mono-text tabular-num"
              placeholder="Quartz 6位表达式，如: 0 0/5 * * * ?"
              @change="onManualCronInput"
            >
              <template #addonBefore><span style="font-size: 11px">Cron</span></template>
            </a-input>
            <button
              type="button"
              class="cron-copy-btn"
              title="复制 Cron 表达式"
              aria-label="复制 Cron 表达式"
              @click="copyCronExpr"
            >
              <CopyOutlined />
            </button>
          </div>
        </div>

        <!-- 校验 + 语义翻译 + 最近 5 次触发推演 -->
        <div class="preview-card" :class="cronValidation.valid ? 'is-valid' : 'is-error'">
          <div class="preview-head">
            <span class="preview-summary" :class="{ err: !cronValidation.valid }">
              <CheckCircleOutlined v-if="cronValidation.valid" style="color: var(--status-ok); margin-right: 6px" />
              <ExclamationCircleOutlined v-else style="color: var(--status-danger); margin-right: 6px" />
              {{ cronValidation.valid ? cronDescription : cronValidation.error }}
            </span>
          </div>
          <div v-if="cronValidation.valid && cronNextRuns.length" class="preview-runs">
            <div class="runs-title">最近 5 次触发时间预览：</div>
            <div class="runs-grid">
              <span v-for="(t, i) in cronNextRuns" :key="i" class="run-chip mono-text tabular-num">
                <span class="run-idx">#{{ i + 1 }}</span> {{ t }}
              </span>
            </div>
          </div>
        </div>
      </div>

      <!-- 6. 底部启用开关条 -->
      <div class="enable-bar">
        <div class="enable-left">
          <a-switch v-model:checked="localEnabled" :disabled="localType === 'MANUAL'" />
          <div>
            <div class="enable-title">
              {{ localType === 'MANUAL' ? '手动模式无需启用自动调度' : localEnabled ? '已启用定时调度（保存后立即生效）' : '已暂停调度（仅保留配置）' }}
            </div>
            <div class="enable-sub" v-if="localType !== 'MANUAL'">
              <span>当前下发表达式：</span>
              <span class="dc-code-chip tabular-num" style="font-size: 11px; padding: 1px 6px">{{ finalExprPreview || '未配置' }}</span>
            </div>
          </div>
        </div>
        <span class="glow-pill" :class="localType !== 'MANUAL' && localEnabled ? 'ok' : 'muted'">
          <span class="dot" />
          {{ localType !== 'MANUAL' && localEnabled ? '调度生效中' : '未启用' }}
        </span>
      </div>
    </div>
  </a-modal>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch } from 'vue'
import dayjs, { type Dayjs } from 'dayjs'
import { message } from 'ant-design-vue'
import {
  ClockCircleOutlined,
  PlayCircleOutlined,
  SyncOutlined,
  CalendarOutlined,
  FieldTimeOutlined,
  ExclamationCircleOutlined,
  CheckCircleOutlined,
  CopyOutlined
} from '@ant-design/icons-vue'
import {
  QUARTZ_WEEKDAYS,
  decomposeSeconds,
  toSeconds,
  describeInterval,
  getNextIntervalRuns,
  formatPreviewTime,
  validateQuartzCron,
  describeQuartzCron,
  getNextQuartzRuns,
  type ScheduleType,
  type IntervalUnit
} from './scheduleUtils'

const props = withDefaults(
  defineProps<{
    open: boolean
    taskName?: string
    mode?: 'etl' | 'spider' | 'quality'
    scheduleType: string
    scheduleExpr: string
    enabled: boolean
    saving?: boolean
  }>(),
  {
    mode: 'etl',
    saving: false
  }
)

const emit = defineEmits<{
  (e: 'update:open', val: boolean): void
  (e: 'save', payload: { scheduleType: ScheduleType; scheduleExpr: string; enabled: boolean }): void
}>()

const strategyCards = [
  { type: 'MANUAL' as ScheduleType, label: '手动执行', desc: '仅按需触发', icon: PlayCircleOutlined },
  { type: 'INTERVAL' as ScheduleType, label: '周期执行', desc: '固定间隔循环', icon: SyncOutlined },
  { type: 'ONCE' as ScheduleType, label: '指定时间', desc: '单次定时触发', icon: CalendarOutlined },
  { type: 'CRON' as ScheduleType, label: 'Cron 调度', desc: '灵活日历规则', icon: FieldTimeOutlined }
]

const minIntervalSec = computed(() => (props.mode === 'etl' ? 5 : 10))
const manualModeDesc = computed(() =>
  props.mode === 'quality'
    ? '质量方案不会自动定时巡检，仅在方案列表点击「立即检测」或顶栏手动触发时执行。'
    : '任务不会自动定时运行，仅在列表页或画布顶栏点击「立即运行 / 调试」时执行。'
)

const localType = ref<ScheduleType>('MANUAL')
const localEnabled = ref(false)

// ==================== INTERVAL 状态 ====================
const intervalPresets = [
  { label: '30 秒', seconds: 30 },
  { label: '1 分钟', seconds: 60 },
  { label: '5 分钟', seconds: 300 },
  { label: '15 分钟', seconds: 900 },
  { label: '30 分钟', seconds: 1800 },
  { label: '1 小时', seconds: 3600 },
  { label: '6 小时', seconds: 21600 },
  { label: '12 小时', seconds: 43200 },
  { label: '每天', seconds: 86400 }
]
const intervalValue = ref<number>(5)
const intervalUnit = ref<IntervalUnit>('m')

const intervalTotalSeconds = computed(() => toSeconds(intervalValue.value || 1, intervalUnit.value))
const effectiveIntervalSeconds = computed(() => Math.max(minIntervalSec.value, intervalTotalSeconds.value))
const intervalNextRuns = computed(() => getNextIntervalRuns(effectiveIntervalSeconds.value, 5))

const applyIntervalPreset = (seconds: number) => {
  const { value, unit } = decomposeSeconds(seconds)
  intervalValue.value = value
  intervalUnit.value = unit
}

// ==================== ONCE 状态 ====================
const onceDateVal = ref<Dayjs>(dayjs().add(30, 'minute').second(0).millisecond(0))
const oncePresets = [
  { label: '10 分钟后', calc: () => dayjs().add(10, 'minute').second(0).millisecond(0) },
  { label: '30 分钟后', calc: () => dayjs().add(30, 'minute').second(0).millisecond(0) },
  { label: '1 小时后', calc: () => dayjs().add(1, 'hour').second(0).millisecond(0) },
  { label: '今晚 22:00', calc: () => dayjs().hour(22).minute(0).second(0).millisecond(0) },
  { label: '明天 02:00', calc: () => dayjs().add(1, 'day').hour(2).minute(0).second(0).millisecond(0) },
  { label: '明天 09:00', calc: () => dayjs().add(1, 'day').hour(9).minute(0).second(0).millisecond(0) }
]
const applyOncePreset = (calc: () => Dayjs) => {
  onceDateVal.value = calc()
}
const onceIsoExpr = computed(() =>
  onceDateVal.value ? onceDateVal.value.millisecond(0).toDate().toISOString().replace('.000Z', 'Z') : ''
)
const onceIsPast = computed(() => (onceDateVal.value ? onceDateVal.value.isBefore(dayjs()) : false))

// ==================== CRON 状态 ====================
const cronPresets = [
  { label: '每 5 分钟', expr: '0 0/5 * * * ?' },
  { label: '每 30 分钟', expr: '0 0/30 * * * ?' },
  { label: '每小时整点', expr: '0 0 * * * ?' },
  { label: '每天 02:00', expr: '0 0 2 * * ?' },
  { label: '每天 08:30', expr: '0 30 8 * * ?' },
  { label: '工作日 09:00', expr: '0 0 9 ? * MON-FRI' },
  { label: '每周一 01:00', expr: '0 0 1 ? * MON' },
  { label: '每月 1 号 00:00', expr: '0 0 0 1 * ?' }
]

const cronEditorMode = ref<'wizard' | 'fields'>('wizard')
const cronExpr = ref('0 0/5 * * * ?')

const wiz = reactive({
  freq: 'minute' as 'minute' | 'hour' | 'day' | 'week' | 'month',
  minuteStep: 5,
  hourStep: 1,
  hour: 2,
  minute: 0,
  second: 0,
  weekdays: ['MON', 'TUE', 'WED', 'THU', 'FRI'] as string[],
  monthDays: [1] as number[],
  monthLastDay: false
})
const wizTimeVal = ref<Dayjs>(dayjs().hour(2).minute(0).second(0))

const onWizTimeChange = (val: Dayjs | null) => {
  if (!val) return
  wiz.hour = val.hour()
  wiz.minute = val.minute()
  wiz.second = val.second()
  syncCronFromWizard()
}

const toggleWizWeekday = (code: string) => {
  const idx = wiz.weekdays.indexOf(code)
  if (idx >= 0) {
    if (wiz.weekdays.length > 1) wiz.weekdays.splice(idx, 1)
  } else {
    wiz.weekdays.push(code)
  }
  syncCronFromWizard()
}

const setWizWeekdays = (codes: string[]) => {
  wiz.weekdays = [...codes]
  syncCronFromWizard()
}

const toggleWizMonthDay = (day: number) => {
  const idx = wiz.monthDays.indexOf(day)
  if (idx >= 0) {
    if (wiz.monthDays.length > 1) wiz.monthDays.splice(idx, 1)
  } else {
    wiz.monthDays.push(day)
    wiz.monthDays.sort((a, b) => a - b)
  }
  syncCronFromWizard()
}

const syncCronFromWizard = () => {
  const s = wiz.second ?? 0
  const m = wiz.minute ?? 0
  const h = wiz.hour ?? 2
  if (wiz.freq === 'minute') {
    cronExpr.value = `${s} 0/${Math.max(1, wiz.minuteStep || 5)} * * * ?`
  } else if (wiz.freq === 'hour') {
    cronExpr.value = `${s} ${m} 0/${Math.max(1, wiz.hourStep || 1)} * * ?`
  } else if (wiz.freq === 'day') {
    cronExpr.value = `${s} ${m} ${h} * * ?`
  } else if (wiz.freq === 'week') {
    const ordered = QUARTZ_WEEKDAYS.map((w) => w.code).filter((c) => wiz.weekdays.includes(c))
    const wExpr =
      ordered.join(',') === 'MON,TUE,WED,THU,FRI'
        ? 'MON-FRI'
        : ordered.length
          ? ordered.join(',')
          : 'MON'
    cronExpr.value = `${s} ${m} ${h} ? * ${wExpr}`
  } else {
    const dExpr = wiz.monthLastDay ? 'L' : (wiz.monthDays.length ? wiz.monthDays.join(',') : '1')
    cronExpr.value = `${s} ${m} ${h} ${dExpr} * ?`
  }
  syncFieldsFromCron(cronExpr.value)
}

// 6-Field editor
const fieldDefs = [
  { key: 'sec', label: '秒', min: 0, max: 59, allowQuestion: false },
  { key: 'min', label: '分', min: 0, max: 59, allowQuestion: false },
  { key: 'hour', label: '时', min: 0, max: 23, allowQuestion: false },
  { key: 'dom', label: '日', min: 1, max: 31, allowQuestion: true },
  { key: 'month', label: '月', min: 1, max: 12, allowQuestion: false },
  { key: 'dow', label: '周', min: 1, max: 7, allowQuestion: true }
]
const activeFieldIdx = ref(1)
const fieldModes = reactive<string[]>(['specific', 'step', 'every', 'every', 'every', 'none'])
const fieldStepStart = reactive<number[]>([0, 0, 0, 1, 1, 1])
const fieldStepEvery = reactive<number[]>([5, 5, 1, 1, 1, 1])
const fieldRangeFrom = reactive<number[]>([0, 0, 0, 1, 1, 2])
const fieldRangeTo = reactive<number[]>([30, 30, 12, 15, 6, 6])
const fieldSpecifics = reactive<string[][]>([['0'], ['0'], ['2'], ['1'], ['1'], ['MON']])

const currentFieldDef = computed(() => fieldDefs[activeFieldIdx.value])
const currentFieldValues = computed(() => {
  const def = currentFieldDef.value
  const arr: number[] = []
  for (let i = def.min; i <= def.max; i++) arr.push(i)
  return arr
})

const cronTokens = computed(() => {
  const parts = cronExpr.value.trim().split(/\s+/)
  return [parts[0] || '0', parts[1] || '*', parts[2] || '*', parts[3] || '*', parts[4] || '*', parts[5] || '?']
})

const syncFieldsFromCron = (expr: string) => {
  const parts = expr.trim().split(/\s+/)
  if (parts.length < 6) return
  for (let i = 0; i < 6; i++) {
    const tok = parts[i]
    if (tok === '*') {
      fieldModes[i] = 'every'
    } else if (tok === '?') {
      fieldModes[i] = 'none'
    } else if (tok.includes('/')) {
      fieldModes[i] = 'step'
      const [a, b] = tok.split('/')
      fieldStepStart[i] = a === '*' ? fieldDefs[i].min : Number(a) || fieldDefs[i].min
      fieldStepEvery[i] = Number(b) || 1
    } else if (tok.includes('-') && i !== 5) {
      fieldModes[i] = 'range'
      const [a, b] = tok.split('-')
      fieldRangeFrom[i] = Number(a) || fieldDefs[i].min
      fieldRangeTo[i] = Number(b) || fieldDefs[i].max
    } else {
      fieldModes[i] = 'specific'
      if (i === 5 && tok.toUpperCase() === 'MON-FRI') {
        fieldSpecifics[5] = ['MON', 'TUE', 'WED', 'THU', 'FRI']
      } else {
        fieldSpecifics[i] = tok.split(',').filter(Boolean)
      }
    }
  }
}

const syncWizardFromCron = (expr: string) => {
  const parts = expr.trim().split(/\s+/)
  if (parts.length < 6) return
  const [s, m, h, d, mo, w] = parts
  const secNum = /^\d+$/.test(s) ? Number(s) : 0
  const minNum = /^\d+$/.test(m) ? Number(m) : 0
  const hourNum = /^\d+$/.test(h) ? Number(h) : 2
  wiz.second = secNum
  wiz.minute = minNum
  wiz.hour = hourNum
  wizTimeVal.value = dayjs().hour(hourNum).minute(minNum).second(secNum)

  if (h === '*' && d === '*' && mo === '*' && w === '?' && m.includes('/')) {
    wiz.freq = 'minute'
    wiz.minuteStep = Number(m.split('/')[1]) || 5
  } else if (d === '*' && mo === '*' && w === '?' && h.includes('/')) {
    wiz.freq = 'hour'
    wiz.hourStep = Number(h.split('/')[1]) || 1
  } else if (d === '*' && mo === '*' && w === '?') {
    wiz.freq = 'day'
  } else if (d === '?' && mo === '*' && w !== '?') {
    wiz.freq = 'week'
    if (w.toUpperCase() === 'MON-FRI') {
      wiz.weekdays = ['MON', 'TUE', 'WED', 'THU', 'FRI']
    } else {
      const list = w
        .split(',')
        .map((x) => {
          const hit = QUARTZ_WEEKDAYS.find((wd) => wd.code === x.toUpperCase() || String(wd.num) === x)
          return hit?.code
        })
        .filter((x): x is string => Boolean(x))
      wiz.weekdays = list.length ? list : ['MON']
    }
  } else if (w === '?' && mo === '*' && d !== '*' && d !== '?') {
    wiz.freq = 'month'
    if (d.toUpperCase() === 'L') {
      wiz.monthLastDay = true
    } else {
      wiz.monthLastDay = false
      const nums = d
        .split(',')
        .map((n) => Number(n))
        .filter((n) => Number.isInteger(n) && n >= 1 && n <= 31)
      wiz.monthDays = nums.length ? nums : [1]
    }
  }
}

const rebuildFieldToken = (idx: number) => {
  const tokens = [...cronTokens.value]
  const mode = fieldModes[idx]
  if (mode === 'every') tokens[idx] = '*'
  else if (mode === 'none') tokens[idx] = '?'
  else if (mode === 'step') tokens[idx] = `${fieldStepStart[idx]}/${Math.max(1, fieldStepEvery[idx] || 1)}`
  else if (mode === 'range') {
    const a = fieldRangeFrom[idx]
    const b = Math.max(a, fieldRangeTo[idx])
    tokens[idx] = `${a}-${b}`
  } else {
    const arr = fieldSpecifics[idx]
    tokens[idx] = arr.length ? arr.join(',') : String(fieldDefs[idx].min)
  }

  // Quartz 日(3) 与 周(5) 互斥保护
  if (idx === 3 && tokens[3] !== '?') {
    tokens[5] = '?'
    fieldModes[5] = 'none'
  } else if (idx === 5 && tokens[5] !== '?') {
    tokens[3] = '?'
    fieldModes[3] = 'none'
  } else if (idx === 3 && tokens[3] === '?' && tokens[5] === '?') {
    tokens[5] = '*'
    fieldModes[5] = 'every'
  } else if (idx === 5 && tokens[5] === '?' && tokens[3] === '?') {
    tokens[3] = '*'
    fieldModes[3] = 'every'
  }

  cronExpr.value = tokens.join(' ')
  syncWizardFromCron(cronExpr.value)
}

const onFieldModeChange = (idx: number) => {
  rebuildFieldToken(idx)
}

const toggleSpecificVal = (idx: number, val: string) => {
  const arr = fieldSpecifics[idx]
  const pos = arr.indexOf(val)
  if (pos >= 0) {
    if (arr.length > 1) arr.splice(pos, 1)
  } else {
    arr.push(val)
    if (idx !== 5) arr.sort((a, b) => Number(a) - Number(b))
  }
  rebuildFieldToken(idx)
}

const applyCronPreset = (expr: string) => {
  cronExpr.value = expr
  syncFieldsFromCron(expr)
  syncWizardFromCron(expr)
}

const onManualCronInput = () => {
  if (validateQuartzCron(cronExpr.value).valid) {
    syncFieldsFromCron(cronExpr.value)
    syncWizardFromCron(cronExpr.value)
  }
}

const cronValidation = computed(() => validateQuartzCron(cronExpr.value))
const cronDescription = computed(() => describeQuartzCron(cronExpr.value))
const cronNextRuns = computed(() => (cronValidation.value.valid ? getNextQuartzRuns(cronExpr.value, 5) : []))

const copyCronExpr = async () => {
  const expr = cronExpr.value.trim()
  if (!expr) return
  try {
    await navigator.clipboard.writeText(expr)
    message.success('已复制 Cron 表达式')
  } catch {
    message.info(expr)
  }
}

// ==================== 策略切换与初始化 ====================
const selectStrategy = (type: ScheduleType) => {
  const prev = localType.value
  localType.value = type
  if (type === 'MANUAL') {
    localEnabled.value = false
  } else if (prev === 'MANUAL') {
    localEnabled.value = true
  }
}

const finalExprPreview = computed(() => {
  if (localType.value === 'MANUAL') return ''
  if (localType.value === 'INTERVAL') return String(effectiveIntervalSeconds.value)
  if (localType.value === 'ONCE') return onceIsoExpr.value
  return cronExpr.value.trim()
})

const hydrateFromProps = () => {
  const t = (props.scheduleType || 'MANUAL').toUpperCase() as ScheduleType
  localType.value = ['MANUAL', 'INTERVAL', 'ONCE', 'CRON'].includes(t) ? t : 'MANUAL'
  localEnabled.value = Boolean(props.enabled)
  const expr = (props.scheduleExpr || '').trim()

  if (localType.value === 'INTERVAL' && /^\d+$/.test(expr)) {
    const { value, unit } = decomposeSeconds(Number(expr))
    intervalValue.value = value
    intervalUnit.value = unit
  } else {
    intervalValue.value = 5
    intervalUnit.value = 'm'
  }

  if (localType.value === 'ONCE' && expr && dayjs(expr).isValid()) {
    onceDateVal.value = dayjs(expr)
  } else {
    onceDateVal.value = dayjs().add(30, 'minute').second(0)
  }

  if (localType.value === 'CRON' && expr) {
    cronExpr.value = expr
  } else {
    cronExpr.value = '0 0/5 * * * ?'
  }
  syncFieldsFromCron(cronExpr.value)
  syncWizardFromCron(cronExpr.value)
}

watch(
  () => props.open,
  (isOpen) => {
    if (isOpen) hydrateFromProps()
  },
  { immediate: true }
)

const handleConfirm = () => {
  if (localType.value === 'MANUAL') {
    emit('save', { scheduleType: 'MANUAL', scheduleExpr: '', enabled: false })
    return
  }
  if (localType.value === 'INTERVAL') {
    emit('save', {
      scheduleType: 'INTERVAL',
      scheduleExpr: String(effectiveIntervalSeconds.value),
      enabled: localEnabled.value
    })
    return
  }
  if (localType.value === 'ONCE') {
    if (!onceDateVal.value || !onceIsoExpr.value) {
      message.warning('请选择指定的执行时间')
      return
    }
    if (localEnabled.value && onceIsPast.value) {
      message.warning('指定的执行时间早于当前时刻，请重新选择未来时间')
      return
    }
    emit('save', {
      scheduleType: 'ONCE',
      scheduleExpr: onceIsoExpr.value,
      enabled: localEnabled.value
    })
    return
  }
  if (!cronValidation.value.valid) {
    message.warning(cronValidation.value.error || 'Cron 表达式格式有误')
    return
  }
  emit('save', {
    scheduleType: 'CRON',
    scheduleExpr: cronExpr.value.trim(),
    enabled: localEnabled.value
  })
}
</script>

<style scoped>
.sched-modal-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 15px;
  font-weight: 600;
}

.sched-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding-top: 2px;
  max-height: calc(100vh - 170px);
  overflow-y: auto;
}

/* 策略 4 选 1 卡片 */
.strategy-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}

.strategy-card {
  position: relative;
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 10px 11px;
  border-radius: 10px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-2);
  color: var(--text-secondary);
  text-align: left;
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease, box-shadow 0.15s ease;
}

.strategy-card:hover {
  border-color: var(--color-border-strong);
  background: rgba(20, 38, 70, 0.88);
}

.strategy-card.active {
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.18);
  box-shadow: 0 0 0 1px var(--color-secondary), inset 0 1px 0 rgba(255, 255, 255, 0.06);
}

.strategy-active-dot {
  position: absolute;
  top: 7px;
  right: 7px;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--color-secondary);
  box-shadow: none;
}

.strategy-icon {
  width: 30px;
  height: 30px;
  border-radius: 8px;
  display: grid;
  place-items: center;
  font-size: 15px;
  flex-shrink: 0;
  color: var(--text-muted);
  background: rgba(7, 16, 33, 0.65);
  border: 1px solid var(--color-border);
}

.strategy-card.active .strategy-icon {
  color: #93c5fd;
  background: rgba(22, 93, 255, 0.25);
  border-color: var(--color-secondary);
}

.strategy-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.strategy-label {
  font-size: 12.5px;
  font-weight: 600;
  color: #edf2ff;
  line-height: 1.3;
}

.strategy-desc {
  font-size: 10.5px;
  color: var(--color-faint);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 面板容器 */
.panel-box {
  padding: 12px 14px;
  border-radius: 10px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
}

.manual-box {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 18px 16px;
}

.manual-icon {
  font-size: 26px;
  color: var(--color-secondary);
}

.manual-title {
  font-size: 13.5px;
  font-weight: 600;
  color: #edf2ff;
}

.manual-desc {
  font-size: 12px;
  color: var(--text-muted);
  margin-top: 3px;
}

.section-label {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-muted);
  margin-bottom: 8px;
}

.preset-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.preset-pill {
  padding: 4px 10px;
  border-radius: 6px;
  border: 1px solid var(--color-border-strong);
  background: var(--color-surface-2);
  color: var(--text-secondary);
  font-size: 11.5px;
  cursor: pointer;
  transition: border-color 150ms var(--ease-out), background-color 150ms var(--ease-out), color 150ms var(--ease-out);
}

.preset-pill:hover {
  border-color: var(--color-secondary);
  color: #ffffff;
  background: rgba(22, 93, 255, 0.16);
}

.preset-pill.active {
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.28);
  color: #cfe0ff;
  font-weight: 600;
}

.interval-builder,
.once-picker-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}

.builder-text {
  font-size: 12.5px;
  color: var(--text-secondary);
}

.tz-hint {
  font-size: 11.5px;
  color: var(--color-faint);
}

.warn-strip {
  margin-top: 10px;
  padding: 7px 10px;
  border-radius: 7px;
  background: rgba(251, 191, 36, 0.1);
  border: 1px solid rgba(251, 191, 36, 0.28);
  color: #fcd34d;
  font-size: 12px;
  display: flex;
  align-items: center;
  gap: 7px;
}

/* 语义与近期触发预览卡 */
.preview-card {
  margin-top: 10px;
  padding: 10px 12px;
  border-radius: 8px;
  background: rgba(7, 16, 33, 0.72);
  border: 1px solid var(--color-border);
  border-left: 3px solid var(--color-secondary);
}

.preview-card.is-valid {
  border-left-color: var(--status-ok);
}

.preview-card.is-error {
  border-color: rgba(248, 113, 113, 0.42);
  border-left-color: var(--status-danger);
  background: rgba(248, 113, 113, 0.06);
}

.preview-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.preview-summary {
  font-size: 12.5px;
  font-weight: 600;
  color: #edf2ff;
}

.preview-summary.err {
  color: #fca5a5;
}

.expr-badge {
  font-size: 11.5px;
  padding: 2px 8px;
  border-radius: 5px;
  color: #93c5fd;
  background: rgba(22, 93, 255, 0.18);
  border: 1px solid var(--color-border-strong);
}

.iso-row {
  margin-top: 7px;
  display: flex;
  align-items: center;
  gap: 6px;
}

.iso-label {
  font-size: 11.5px;
  color: var(--text-muted);
}

.preview-runs {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed var(--color-border);
}

.runs-title {
  font-size: 11px;
  color: var(--color-faint);
  margin-bottom: 6px;
}

.runs-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 5px 8px;
}

.run-chip {
  font-size: 11px;
  color: var(--text-secondary);
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  border-radius: 5px;
  padding: 3px 8px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.run-idx {
  color: var(--color-secondary);
  font-weight: 600;
  margin-right: 4px;
}

/* Cron 可视化配置区 */
.cron-top-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.wizard-box {
  margin-top: 10px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.wizard-freq-row,
.wizard-controls {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.wizard-stack {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.weekday-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.day-chip {
  padding: 3px 9px;
  border-radius: 6px;
  border: 1px solid var(--color-border-strong);
  background: var(--color-surface-1);
  color: var(--text-muted);
  font-size: 11.5px;
  cursor: pointer;
  transition: border-color 150ms var(--ease-out), background-color 150ms var(--ease-out), color 150ms var(--ease-out);
}

.day-chip:hover {
  border-color: var(--color-secondary);
  color: #edf2ff;
}

.day-chip.active {
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.3);
  color: #ffffff;
  font-weight: 600;
}

.link-mini {
  border: none;
  background: transparent;
  color: var(--color-info);
  font-size: 11.5px;
  cursor: pointer;
  padding: 2px 5px;
  border-radius: 4px;
}

.link-mini:hover {
  background: rgba(22, 93, 255, 0.16);
}

.month-day-grid {
  display: grid;
  grid-template-columns: repeat(11, minmax(0, 1fr));
  gap: 5px;
}

.cal-day-btn {
  height: 26px;
  border-radius: 5px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-1);
  color: var(--text-muted);
  font-size: 11px;
  cursor: pointer;
  transition: border-color 150ms var(--ease-out), background-color 150ms var(--ease-out), color 150ms var(--ease-out);
}

.cal-day-btn:hover {
  border-color: var(--color-secondary);
  color: #ffffff;
}

.cal-day-btn.active {
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.32);
  color: #ffffff;
  font-weight: 600;
}

/* 6 字段精调 */
.field-tabs {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 6px;
}

.field-tab-btn {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  padding: 6px 4px;
  border-radius: 7px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-1);
  color: var(--text-muted);
  font-size: 11px;
  cursor: pointer;
  transition: border-color 150ms var(--ease-out), background-color 150ms var(--ease-out), color 150ms var(--ease-out);
}

.field-tab-btn.active {
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.24);
  color: #edf2ff;
}

.field-tab-val {
  font-size: 11px;
  color: #93c5fd;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.field-editor-body {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.field-sub-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.field-specific-grid {
  display: grid;
  grid-template-columns: repeat(10, minmax(0, 1fr));
  gap: 4px;
  max-height: 120px;
  overflow-y: auto;
  padding-right: 2px;
}

/* Cron 表达式 6 格分段条 */
.cron-expr-bar {
  margin-top: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.cron-slots {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 6px;
}

.cron-slot {
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 6px 4px;
  border-radius: 7px;
  background: rgba(7, 16, 33, 0.68);
  border: 1px solid var(--color-border);
  cursor: pointer;
  transition: border-color 0.12s ease, background 0.12s ease;
}

.cron-slot:hover,
.cron-slot.active {
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.16);
}

.cron-input-row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.cron-copy-btn {
  width: 28px;
  height: 24px;
  flex-shrink: 0;
  border: 1px solid var(--color-border);
  border-radius: 6px;
  background: var(--color-surface-2);
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  cursor: pointer;
  transition: color 0.14s ease, border-color 0.14s ease, background 0.14s ease;
}

.cron-copy-btn:hover {
  color: #ffffff;
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.2);
}

.slot-label {
  font-size: 10px;
  color: var(--color-faint);
}

.slot-val {
  font-size: 12px;
  font-weight: 600;
  color: #cfe0ff;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* 底部启用开关条 */
.enable-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  border-radius: 10px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
}

.enable-left {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.enable-title {
  font-size: 12.5px;
  font-weight: 600;
  color: #edf2ff;
}

.enable-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 11.5px;
  color: var(--text-muted);
  margin-top: 3px;
}

@media (max-width: 680px) {
  .strategy-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .runs-grid {
    grid-template-columns: 1fr;
  }
}
</style>
