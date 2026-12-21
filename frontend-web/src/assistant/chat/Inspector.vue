<template>
  <aside class="inspector" :style="{ width: width + 'px' }">
    <div class="resize" @pointerdown="grab" @pointermove="resize" @pointerup="end" @lostpointercapture="end" />
    <div class="topline">
      <div class="panel-tabs" role="tablist" aria-label="助手面板"
        @keydown.left.prevent="switchTab" @keydown.right.prevent="switchTab">
        <button role="tab" :aria-selected="!memory" :tabindex="memory ? -1 : 0" @click="memory = false">详情</button>
        <button role="tab" :aria-selected="memory" :tabindex="memory ? 0 : -1" @click="memory = true">记忆设置</button>
      </div>
      <button class="ic" aria-label="切换全屏" @click="emit('wide')">
        <CompressOutlined v-if="wide" /><ExpandOutlined v-else />
      </button>
      <button class="ic" :aria-label="memory ? '关闭记忆设置' : '关闭详情'" @click="emit('close')">
        <CloseOutlined />
      </button>
    </div>
    <Details
      v-show="!memory"
      :key="detailKey + (value.status === 'running' ? '-running' : '')"
      :value="value"
      role="tabpanel"
      aria-label="详情"
      @inspect="emit('inspect', $event)"
      @close="emit('close')"
      @fill="emit('fill', $event)"
      @refs="emit('refs')"
    />
    <Memory v-if="visited" v-show="memory" role="tabpanel" aria-label="记忆设置" />
  </aside>
</template>
<script setup lang="ts">
import { ref, watch } from 'vue'
import { ExpandOutlined, CompressOutlined, CloseOutlined } from '@ant-design/icons-vue'
import Details from './Details.vue'
import Memory from './Memory.vue'

defineProps<{ value: any; wide: boolean; detailKey: number }>()
const emit = defineEmits(['close', 'wide', 'fill', 'refs', 'inspect'])
const memory = defineModel<boolean>('memory', { required: true })
function switchTab(event: KeyboardEvent) {
  const tabs = event.currentTarget as HTMLElement
  tabs.querySelector<HTMLButtonElement>('[aria-selected="false"]')?.focus()
  memory.value = !memory.value
}
const visited = ref(memory.value)
watch(memory, active => {
  if (active) visited.value = true
})
const width = ref(390),
  resizing = ref(false)
function grab(e: PointerEvent) {
  resizing.value = true
  ;(e.target as Element).setPointerCapture(e.pointerId)
}
function resize(e: PointerEvent) {
  if (resizing.value) width.value = Math.max(320, Math.min(innerWidth * 0.56, innerWidth - e.clientX))
}
function end() {
  resizing.value = false
}
</script>
