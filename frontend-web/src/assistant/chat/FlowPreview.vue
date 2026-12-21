<template>
  <div v-if="graph" class="flow">
    <svg :width="graph.graph().width" :height="graph.graph().height" role="img" aria-label="流程连接图">
      <defs>
        <marker :id="arrow" markerWidth="7" markerHeight="7" refX="6" refY="3" orient="auto">
          <path d="M0 0 L6 3 L0 6Z" fill="var(--color-text-muted)"/>
        </marker>
      </defs>
      <polyline v-for="(e,i) in graph.edges()" :key="i" :points="points(e)"
        fill="none" stroke="var(--color-text-muted)" stroke-width="1.5" :marker-end="'url(#'+arrow+')'"/>
      <g v-for="id in graph.nodes()" :key="id" :transform="'translate('+graph.node(id).x+','+graph.node(id).y+')'">
        <title>{{ labels.get(id) }}</title>
        <rect x="-75" y="-18" width="150" height="36" rx="7" fill="var(--color-surface-3)" stroke="var(--color-border-strong)"/>
        <text text-anchor="middle" y="5" font-size="12" fill="var(--color-foreground)">{{ short(labels.get(id) || id) }}</text>
      </g>
    </svg>
  </div>
</template>
<script setup lang="ts">
import { graphlib, layout } from '@dagrejs/dagre'
import { useId } from 'vue'
import { clean } from './helpers'
const props = defineProps<{ nodes: any[]; edges: any[] }>()
const arrow = 'flow-' + useId()
const labels = new Map<string,string>()
const short = (s: string) => s.length > 11 ? s.slice(0,10)+'…' : s
const key = (v: any) => String(v?.cell ?? v?.id ?? v ?? '')
function build() {
  if (props.nodes.length > 100 || props.edges.length > 250) return
  const g = new graphlib.Graph().setGraph({ nodesep: 20, ranksep: 35, marginx: 8, marginy: 8 })
  for (const node of props.nodes) {
    const id = key(node?.id ?? node?.key ?? node?.nodeId)
    if (!id || labels.has(id)) return
    labels.set(id, clean(node.label || node.name || node.data?.label || node.type || id))
    g.setNode(id, {width:150, height:36})
  }
  for (const edge of props.edges) {
    const a = key(edge?.source ?? edge?.from), b = key(edge?.target ?? edge?.to)
    if (!labels.has(a) || !labels.has(b)) return
    g.setEdge(a,b,{})
  }
  layout(g)
  return g
}
const graph = build()
const points = (edge: {v:string;w:string}) => graph?.edge(edge).points.map(p => p.x+','+p.y).join(' ')
</script>
<style scoped>
.flow {overflow:auto; max-height:55vh; background:var(--color-background); margin:12px 0}
.flow svg {display:block; margin:auto}
</style>
