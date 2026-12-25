<template>
  <a-popover
    v-model:open="open"
    trigger="click"
    placement="topRight"
    overlay-class-name="context-usage-overlay"
    @openChange="onOpenChange"
  >
    <template #content>
      <div class="context-popover">
        <div class="ctx-head">
          <span class="ctx-title">上下文构成</span>
          <span v-if="displayModel" class="ctx-model">{{ displayModel }}</span>
        </div>
        <template v-if="bd">
          <div class="ctx-summary">
            <span class="ctx-mono">
              <template v-if="hasWindow">
                已使用 {{ fmtTokens(bd.totalTokens) }} / {{ fmtTokens(bd.contextWindow!) }}
              </template>
              <template v-else>已使用 {{ fmtTokens(bd.totalTokens) }}</template>
            </span>
            <span v-if="pctText != null" class="ctx-pct">{{ pctText }}%</span>
          </div>
          <div class="ctx-bar" aria-hidden="true">
            <div
              v-for="cat in categories"
              :key="cat.key"
              v-show="cat.tokens > 0"
              class="ctx-seg"
              :style="{ width: (cat.tokens / barDenominator) * 100 + '%', background: cat.color }"
            />
          </div>
          <div class="ctx-meta">
            <span>{{ hasWindow ? '占上下文窗口' : '占当前请求' }}</span>
            <span v-if="hasWindow && bd.remainingTokens != null" class="ctx-mono">
              剩余 {{ fmtTokens(bd.remainingTokens) }}
            </span>
          </div>
          <div class="ctx-rows">
            <div v-for="cat in categories" :key="cat.key" class="ctx-group">
              <button
                v-if="cat.subs.length"
                type="button"
                class="ctx-row clickable"
                :aria-expanded="!!expanded[cat.key]"
                @click="expanded[cat.key] = !expanded[cat.key]"
              >
                <span class="ctx-left">
                  <span class="ctx-dot" :style="{ background: cat.color }" />
                  <span class="ctx-name">{{ cat.label }}</span>
                  <RightOutlined class="ctx-chev" :rotate="expanded[cat.key] ? 90 : 0" />
                </span>
                <span class="ctx-val">
                  {{ fmtTokens(cat.tokens) }}<template v-if="shareText(cat.tokens)"> · {{ shareText(cat.tokens) }}</template>
                </span>
              </button>
              <div v-else class="ctx-row">
                <span class="ctx-left">
                  <span class="ctx-dot" :style="{ background: cat.color }" />
                  <span class="ctx-name">{{ cat.label }}</span>
                </span>
                <span class="ctx-val">
                  {{ fmtTokens(cat.tokens) }}<template v-if="shareText(cat.tokens)"> · {{ shareText(cat.tokens) }}</template>
                </span>
              </div>
              <div v-if="cat.subs.length && expanded[cat.key]" class="ctx-subs">
                <div v-for="sub in cat.subs" :key="sub.key" class="ctx-row sub">
                  <span class="ctx-left">
                    <span class="ctx-name">{{ sub.label }}</span>
                  </span>
                  <span class="ctx-val">
                    {{ fmtTokens(sub.tokens) }}<template v-if="shareText(sub.tokens)"> · {{ shareText(sub.tokens) }}</template>
                  </span>
                </div>
              </div>
            </div>
          </div>
        </template>
        <div v-else class="ctx-empty">
          {{ s.loadingContextUsage ? '正在加载上下文构成…' : '暂无上下文数据，发送消息后将显示构成明细' }}
        </div>
      </div>
    </template>
    <button
      type="button"
      class="context-ring-btn"
      :title="ariaLabel"
      :aria-label="ariaLabel"
      :disabled="!s.activeId"
    >
      <svg viewBox="0 0 16 16" class="context-ring-svg" aria-hidden="true">
        <circle
          cx="8"
          cy="8"
          r="6.5"
          fill="none"
          stroke="currentColor"
          stroke-width="2"
          :stroke-dasharray="hasWindow ? undefined : '2 3'"
          class="ring-track"
        />
        <circle
          v-if="arcFraction != null"
          cx="8"
          cy="8"
          r="6.5"
          fill="none"
          stroke="currentColor"
          stroke-width="2"
          stroke-linecap="round"
          :stroke-dasharray="`${arcFraction * CIRCUMFERENCE} ${CIRCUMFERENCE}`"
          transform="rotate(-90 8 8)"
          class="ring-fill"
        />
      </svg>
    </button>
  </a-popover>
</template>

<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { RightOutlined } from '@ant-design/icons-vue'
import { aiV2State as s, refreshV2ContextUsage } from '../../stores/aiV2Store'

const CIRCUMFERENCE = 2 * Math.PI * 6.5
const MIN_ARC_FRACTION = 12 / 360

const open = ref(false)
const expanded = reactive<Record<string, boolean>>({
  memoryContext: true,
  conversation: true,
})

const bd = computed(() => s.contextUsage)
const hasWindow = computed(() => Boolean(bd.value?.contextWindow && bd.value.contextWindow > 0))
const displayModel = computed(() => bd.value?.modelName || s.selectedModel || s.models[0]?.modelId || '')

function fmtTokens(n: number): string {
  const clamped = Number.isFinite(n) ? Math.max(0, n) : 0
  return clamped < 1000 ? clamped.toLocaleString() : `${(clamped / 1000).toFixed(1)}K`
}

function fmtPct(pct: number | null | undefined): string | null {
  if (typeof pct !== 'number' || !Number.isFinite(pct)) return null
  const clamped = Math.max(0, pct)
  if (clamped > 0 && clamped < 0.1) return '<0.1'
  return Number.isInteger(clamped) ? `${clamped}` : clamped.toFixed(1)
}

const pctText = computed(() => fmtPct(bd.value?.percentage))

const denominator = computed(() => {
  if (!bd.value) return 1
  return bd.value.contextWindow && bd.value.contextWindow > 0 ? bd.value.contextWindow : Math.max(bd.value.totalTokens, 1)
})

const categories = computed(() => {
  const b = bd.value
  if (!b) return []
  return [
    {
      key: 'systemPrompt',
      label: '系统提示词',
      color: '#ea580c',
      tokens: b.systemPromptTokens,
      subs: [] as { key: string; label: string; tokens: number }[],
    },
    {
      key: 'tools',
      label: '工具',
      color: '#0d9488',
      tokens: b.builtinToolsTokens + b.mcpToolsTokens,
      subs: [
        { key: 'builtinTools', label: '内置工具', tokens: b.builtinToolsTokens },
        { key: 'mcpTools', label: 'MCP 工具', tokens: b.mcpToolsTokens },
      ],
    },
    {
      key: 'skills',
      label: '技能',
      color: '#272932',
      tokens: b.skillBodyTokens,
      subs: [] as { key: string; label: string; tokens: number }[],
    },
    {
      key: 'memoryContext',
      label: '记忆与上下文',
      color: '#eab308',
      tokens: b.memoryTokens + b.taskStateTokens + b.otherInjectionTokens,
      subs: [
        { key: 'memory', label: '记忆', tokens: b.memoryTokens },
        { key: 'taskState', label: '任务状态', tokens: b.taskStateTokens },
        { key: 'otherInjection', label: '系统附加信息', tokens: b.otherInjectionTokens },
      ],
    },
    {
      key: 'conversation',
      label: '会话内容',
      color: '#f59e0b',
      tokens: b.conversationTokens + b.toolResultTokens,
      subs: [
        { key: 'conversationMessages', label: '对话消息', tokens: b.conversationTokens },
        { key: 'toolResults', label: '工具结果', tokens: b.toolResultTokens },
      ],
    },
  ]
})

const barDenominator = computed(() => {
  const sum = categories.value.reduce((acc, c) => acc + c.tokens, 0)
  return Math.max(denominator.value, sum, 1)
})

const arcFraction = computed(() => {
  if (!bd.value || !bd.value.contextWindow || bd.value.contextWindow <= 0) return null
  const frac = Math.min(1, bd.value.totalTokens / bd.value.contextWindow)
  return frac > 0 ? Math.max(frac, MIN_ARC_FRACTION) : null
})

function shareText(tokens: number): string | null {
  const d = denominator.value
  if (d <= 0) return null
  const pct = Math.round((tokens / d) * 100 * 10_000) / 10_000
  const formatted = fmtPct(pct)
  return formatted == null ? null : `${formatted}%`
}

const ariaLabel = computed(() => {
  if (!bd.value) return '上下文构成，暂无数据'
  if (hasWindow.value && pctText.value != null) return `上下文构成，已占用窗口 ${pctText.value}%`
  return `上下文构成，已使用 ${fmtTokens(bd.value.totalTokens)} tokens`
})

function onOpenChange(visible: boolean) {
  if (visible && s.activeId) {
    void refreshV2ContextUsage(s.activeId)
  }
}
</script>
