<template>
  <section v-for="job in visible" :key="job.jobId" class="gis-job" role="status">
    <header><strong>GIS 处理</strong><span :title="job.jobId">{{ job.jobId.slice(0, 8) }}</span></header>
    <div>{{ label(job) }}<span v-if="job.error"> · {{ job.error }}</span></div>
    <progress v-if="job.execution_state === 'running'" :value="job.progress" max="100" />
  </section>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { aiV2State as state } from '../../stores/aiV2Store'
import type { GisJob } from '../../api/aiV2'
const visible = computed(() => Object.values(state.jobs).filter(job => {
  if (job.delivery_state === 'suppressed') return false
  if (job.delivery_state !== 'delivered') return true
  return !job.published && job.execution_state === 'succeeded' && !state.messages.some(m =>
    m.artifacts?.some(a => a.kind === 'gis' && a.jobId === job.jobId))
}))
function label(job: GisJob) {
  if (job.execution_state === 'running') {
    const stage = job.stage === 'starting' ? '正在准备输入' : '正在计算'
    return job.progress == null ? stage : stage + ' · ' + job.progress + '%'
  }
  return { queued: '等待执行', succeeded: '计算完成，待发布', failed: '计算失败', unknown: '结果待核实，请勿重复提交' }[job.execution_state]
}
</script>

<style scoped>
.gis-job { padding:12px 16px; margin:10px 0; border-radius:10px; background:#4487ca10; border:1px solid #4487ca33; font-size:14px }
header { display:flex; align-items:center; gap:10px; margin-bottom:6px }
span { opacity:.65; font-size:12px }
progress { display:block; margin-top:10px; width:100%; height:5px; accent-color:#367bd7 }
</style>
