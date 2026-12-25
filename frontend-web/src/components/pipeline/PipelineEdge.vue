<template>
  <BaseEdge
    :id="id"
    :path="edgePath"
    :marker-end="markerEnd"
    :style="computedStyle"
    :interaction-width="24"
  />
  <EdgeLabelRenderer>
    <div
      class="pf-edge-overlay"
      :class="{ selected }"
      :style="{ transform: `translate(-50%, -50%) translate(${labelPos.x}px, ${labelPos.y}px)` }"
    >
      <button
        v-if="actions"
        type="button"
        class="pf-edge-insert nodrag nopan"
        title="在此连线中间插入新节点"
        @click.stop="actions.insertOnEdge(id)"
      >
        <PlusOutlined />
      </button>
      <span v-if="labelText" class="pf-edge-label">{{ labelText }}</span>
    </div>
  </EdgeLabelRenderer>
</template>

<script setup lang="ts">
import { computed, inject } from 'vue'
import { BaseEdge, EdgeLabelRenderer, getBezierPath, type EdgeProps } from '@vue-flow/core'
import { PlusOutlined } from '@ant-design/icons-vue'
import { PipelineCanvasActionsKey } from './pipelineCanvasActions'

const props = defineProps<EdgeProps>()
const actions = inject(PipelineCanvasActionsKey, null)

const bezier = computed(() =>
  getBezierPath({
    sourceX: props.sourceX,
    sourceY: props.sourceY,
    sourcePosition: props.sourcePosition,
    targetX: props.targetX,
    targetY: props.targetY,
    targetPosition: props.targetPosition
  })
)

const edgePath = computed(() => bezier.value[0])
const labelPos = computed(() => ({ x: bezier.value[1], y: bezier.value[2] }))

const labelText = computed(() => {
  const branch = props.data?.branch || ''
  const condition = props.data?.condition || ''
  const combined = [branch, condition].filter(Boolean).join(' ')
  return combined || (typeof props.label === 'string' ? props.label : '')
})

const computedStyle = computed(() => {
  const status = props.data?.status
  let stroke = props.data?.mode === 'realtime' ? '#6aa1ff' : '#4a4e5a'
  if (props.selected) stroke = '#6aa1ff'
  else if (status === 'SUCCESS') stroke = '#4cc38a'
  else if (status === 'FAILED') stroke = '#e5484d'
  return {
    stroke,
    strokeWidth: props.selected ? 2.2 : 1.6
  }
})
</script>

<style scoped>
.pf-edge-overlay {
  position: absolute;
  display: flex;
  align-items: center;
  gap: 4px;
  pointer-events: none;
  z-index: 8;
}

.pf-edge-insert {
  width: 20px;
  height: 20px;
  border-radius: 999px;
  border: 1px solid var(--color-border-strong);
  background: var(--color-surface-2);
  color: var(--text-primary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 10px;
  cursor: pointer;
  pointer-events: auto;
  opacity: 0;
  transform: scale(0.9);
  transition: opacity 150ms var(--ease-out), transform 150ms var(--ease-out), background-color 150ms var(--ease-out), border-color 150ms var(--ease-out);
}

.pf-edge-overlay:hover .pf-edge-insert,
.pf-edge-overlay.selected .pf-edge-insert,
.pf-edge-insert:hover {
  opacity: 1;
  transform: scale(1);
}

.pf-edge-insert:hover {
  background: var(--color-primary);
  border-color: var(--color-primary);
  color: #ffffff;
}

.pf-edge-label {
  pointer-events: auto;
  font-size: 11px;
  font-family: var(--font-mono);
  background: var(--color-surface-2);
  color: var(--text-secondary);
  border: 1px solid var(--color-border-strong);
  border-radius: 6px;
  padding: 2px 8px;
}
</style>
