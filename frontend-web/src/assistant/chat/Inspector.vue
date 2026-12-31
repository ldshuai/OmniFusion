<template>
  <aside ref="root" class="inspector" :style="{ width: width + 'px' }">
    <div v-if="!wide" class="resize" @pointerdown="grab" @pointermove="resize" @pointerup="end" @lostpointercapture="end" />
    <div class="topline">
      <div
        class="panel-tabs"
        role="tablist"
        aria-label="助手面板"
        @keydown.left.prevent="switchTab"
        @keydown.right.prevent="switchTab"
      >
        <button role="tab" :aria-selected="!memory" :tabindex="memory ? -1 : 0" @click="showOverview">
          会话总览
        </button>
        <button role="tab" :aria-selected="memory" :tabindex="memory ? 0 : -1" @click="memory = true">
          记忆设置
        </button>
      </div>
      <button class="ic" aria-label="切换全屏" @click="emit('wide')">
        <CompressOutlined v-if="wide" /><ExpandOutlined v-else />
      </button>
      <button class="ic" :aria-label="memory ? '关闭记忆设置' : '关闭会话面板'" @click="emit('close')">
        <CloseOutlined />
      </button>
    </div>
    <Details
      v-show="!memory && value.panel"
      :value="overview"
      role="tabpanel"
      tabindex="-1"
      aria-label="会话总览"
      @inspect="openItem"
      @close="emit('close')"
    />
    <Details
      v-if="!value.panel"
      v-show="!memory"
      :key="detailKey + (value.status === 'running' ? '-running' : '')"
      :value="value"
      role="tabpanel"
      aria-label="详情"
      tabindex="-1"
      @inspect="emit('inspect', $event)"
      @close="emit('close')"
      @fill="emit('fill', $event)"
    />
    <Memory v-if="visited" v-show="memory" role="tabpanel" aria-label="记忆设置" />
  </aside>
</template>
<script setup lang="ts">
import { ref, watch, nextTick } from 'vue'
import { ExpandOutlined, CompressOutlined, CloseOutlined } from '@ant-design/icons-vue'
import Details from './Details.vue'
import Memory from './Memory.vue'

const props = defineProps<{ value: any; wide: boolean; detailKey: number }>()
const emit = defineEmits(['close', 'wide', 'fill', 'inspect'])
const memory = defineModel<boolean>('memory', { required: true })
function showOverview() {
  memory.value = false
  if (!props.value.panel) emit('inspect', { panel: true })
}
function switchTab(event: KeyboardEvent) {
  const tabs = event.currentTarget as HTMLElement
  tabs.querySelector<HTMLButtonElement>('[aria-selected="false"]')?.focus()
  if (memory.value) showOverview()
  else memory.value = true
}
const root = ref<HTMLElement>()
const overview = { panel: true }
let origin: HTMLElement | null = null
function openItem(item: unknown) {
  origin = document.activeElement as HTMLElement
  emit('inspect', item)
}
// The overview stays mounted, including its scroll container and expanded lists.
watch(
  () => props.detailKey,
  async () => {
    if (document.activeElement?.closest('.stage')) origin = null
    await nextTick()
    if (memory.value) {
      root.value?.querySelector<HTMLElement>('[aria-selected="true"]')?.focus()
      return
    }
    const panels = root.value?.querySelectorAll<HTMLElement>('.detailbody')
    if (props.value.panel) {
      const from = origin
      origin = null
      if (from?.isConnected && panels?.[0]?.contains(from)) from.focus({ preventScroll: true })
      else root.value?.querySelector<HTMLElement>('[role=tab]')?.focus()
    } else {
      panels?.[1]?.focus()
    }
  },
  { immediate: true },
)
const visited = ref(memory.value)
watch(memory, (active) => {
  if (active) {
    visited.value = true
    nextTick(() => root.value?.querySelector<HTMLElement>('[aria-selected="true"]')?.focus())
  }
})
const width = ref(390),
  resizing = ref(false)
let startX = 0
let startWidth = 0
function grab(e: PointerEvent) {
  startX = e.clientX
  startWidth = root.value?.offsetWidth || width.value
  resizing.value = true
  ;(e.target as Element).setPointerCapture(e.pointerId)
}
function resize(e: PointerEvent) {
  if (resizing.value) width.value = Math.max(320, Math.min(innerWidth * 0.56, startWidth + startX - e.clientX))
}
function end() {
  resizing.value = false
}
</script>
