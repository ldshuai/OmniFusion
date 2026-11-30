<template>
  <div class="lineage-wrap">
    <div class="lineage-toolbar">
      <div class="lineage-legend" role="list" aria-label="血缘节点图例">
        <span class="dc-badge tone-slate" role="listitem">
          <span class="legend-dot slate" aria-hidden="true" />来源表
        </span>
        <span class="dc-badge tone-cyan" role="listitem">
          <span class="legend-dot cyan" aria-hidden="true" />ETL / 实时流 / 填报
        </span>
        <span class="dc-badge tone-blue" role="listitem">
          <span class="legend-dot blue" aria-hidden="true" />数据资产表
        </span>
        <span class="dc-badge tone-violet" role="listitem">
          <span class="legend-dot violet" aria-hidden="true" />数据服务 API
        </span>
        <span class="dc-badge tone-emerald" role="listitem">
          <span class="legend-dot emerald" aria-hidden="true" />数据产品
        </span>
      </div>

      <div class="lineage-controls">
        <span v-if="flowNodes.length" class="lineage-stats mono-text tabular-num">
          {{ flowNodes.length }} 节点 · {{ flowEdges.length }} 链路
        </span>
        <div v-if="flowNodes.length" class="zoom-group" role="group" aria-label="画布缩放控制">
          <a-button size="small" aria-label="缩小画布" title="缩小" @click="zoomOut()">
            <template #icon><ZoomOutOutlined /></template>
          </a-button>
          <a-button size="small" aria-label="放大画布" title="放大" @click="zoomIn()">
            <template #icon><ZoomInOutlined /></template>
          </a-button>
          <a-button size="small" aria-label="适应画布" title="适应画布" @click="fitGraph()">
            <template #icon><CompressOutlined /></template>
          </a-button>
        </div>
        <a-button size="small" :loading="loading" @click="loadLineage">
          <template #icon><ReloadOutlined /></template>
          刷新血缘
        </a-button>
      </div>
    </div>

    <a-spin :spinning="loading" tip="正在解析上下游血缘关系…">
      <div v-if="flowNodes.length" class="lineage-canvas">
        <VueFlow
          :id="flowId"
          :nodes="flowNodes"
          :edges="flowEdges"
          :nodes-draggable="true"
          :nodes-connectable="false"
          :min-zoom="0.2"
          :max-zoom="2"
          :fit-view-on-init="true"
          @pane-ready="fitGraph"
        >
          <Background pattern-color="rgba(104, 159, 255, 0.16)" :gap="22" />

          <template #node-lineage="{ data }">
            <div
              class="ln-card"
              :class="[`tone-${data.tone}`, { 'is-focus': data.isFocus }]"
            >
              <Handle type="target" :position="Position.Left" class="ln-handle" />
              <div class="ln-head">
                <span class="ln-type">{{ data.typeLabel }}</span>
                <span v-if="data.isFocus" class="ln-focus-tag">当前</span>
                <span v-else-if="data.qualityScore !== null" class="ln-score mono-text tabular-num">
                  {{ data.qualityScore }}分
                </span>
              </div>
              <div class="ln-title" :title="data.label">{{ data.label }}</div>
              <div v-if="data.subtitle" class="ln-sub mono-text" :title="data.subtitle">
                {{ data.subtitle }}
              </div>
              <Handle type="source" :position="Position.Right" class="ln-handle" />
            </div>
          </template>
        </VueFlow>
      </div>

      <div v-else class="lineage-empty-shell">
        <div class="dc-empty">
          <div class="dc-empty-icon"><ApartmentOutlined /></div>
          <div class="dc-empty-title">暂无上下游血缘关系数据</div>
          <div class="dc-empty-desc">当数据表接入 ETL / 实时流、发布为 API 或封装为数据产品后，将自动构建端到端血缘链路。</div>
        </div>
      </div>
    </a-spin>
  </div>
</template>

<script setup lang="ts">
import { ref, watch, onMounted, nextTick } from 'vue'
import { VueFlow, Handle, Position, MarkerType, useVueFlow } from '@vue-flow/core'
import { Background } from '@vue-flow/background'
import '@vue-flow/core/dist/style.css'
import '@vue-flow/core/dist/theme-default.css'
import dagre from '@dagrejs/dagre'
import {
  ReloadOutlined,
  ApartmentOutlined,
  ZoomInOutlined,
  ZoomOutOutlined,
  CompressOutlined
} from '@ant-design/icons-vue'
import http from '../../api/http'
import { visibleLineageNode } from './catalogDisplay'

const props = defineProps<{
  nodeType?: string
  nodeId?: number
}>()

const flowId = `lineage-flow-${Math.random().toString(36).slice(2, 8)}`
const { fitView, zoomIn, zoomOut } = useVueFlow(flowId)

const flowNodes = ref<any[]>([])
const flowEdges = ref<any[]>([])
const loading = ref(false)

const NODE_WIDTH = 228
const NODE_HEIGHT = 78

const nodeMetaMap: Record<string, { tone: string; label: string }> = {
  TABLE: { tone: 'slate', label: '来源表' },
  ETL: { tone: 'cyan', label: '离线 ETL' },
  STREAM: { tone: 'cyan', label: '实时流' },
  FORM: { tone: 'cyan', label: '数据填报' },
  RESOURCE: { tone: 'blue', label: '数据资产表' },
  API: { tone: 'violet', label: '数据服务 API' },
  PRODUCT: { tone: 'emerald', label: '数据产品' }
}

const fitGraph = () => {
  if (!flowNodes.value.length) return
  nextTick(() => {
    requestAnimationFrame(() => {
      fitView({ padding: 0.2, maxZoom: 1.15, duration: 240 })
    })
  })
}

const loadLineage = async () => {
  loading.value = true
  try {
    const params: Record<string, any> = {}
    if (props.nodeType && props.nodeId) {
      params.nodeType = props.nodeType
      params.nodeId = props.nodeId
    }
    const res: any = await http.get('/service/lineage', { params })
    const rawNodes: any[] = (res.nodes || []).filter(visibleLineageNode)
    const rawEdges: any[] = res.edges || []

    const g = new dagre.graphlib.Graph()
    g.setDefaultEdgeLabel(() => ({}))
    g.setGraph({ rankdir: 'LR', ranksep: 112, nodesep: 42, marginx: 24, marginy: 24 })

    const nodeIdSet = new Set<string>()
    for (const n of rawNodes) {
      nodeIdSet.add(n.id)
      g.setNode(n.id, { width: NODE_WIDTH, height: NODE_HEIGHT })
    }
    for (const e of rawEdges) {
      if (nodeIdSet.has(e.source) && nodeIdSet.has(e.target)) {
        g.setEdge(e.source, e.target)
      }
    }
    dagre.layout(g)

    flowNodes.value = rawNodes.map((n) => {
      const pos = g.node(n.id) || { x: NODE_WIDTH / 2, y: NODE_HEIGHT / 2 }
      const meta = nodeMetaMap[n.type] || { tone: 'blue', label: n.type || '节点' }
      const isFocus = res.focusNodeId === n.id
      const qualityScore = n.meta?.quality?.monitored ? n.meta.quality.latestScore : null
      return {
        id: n.id,
        type: 'lineage',
        sourcePosition: Position.Right,
        targetPosition: Position.Left,
        position: { x: pos.x - NODE_WIDTH / 2, y: pos.y - NODE_HEIGHT / 2 },
        data: {
          label: n.label || n.id,
          subtitle: n.subtitle || '',
          tone: meta.tone,
          typeLabel: meta.label,
          isFocus,
          qualityScore
        }
      }
    })

    flowEdges.value = rawEdges
      .filter((e) => nodeIdSet.has(e.source) && nodeIdSet.has(e.target))
      .map((e) => ({
        id: e.id,
        source: e.source,
        target: e.target,
        type: 'smoothstep',
        label: e.label || '',
        animated: true,
        markerEnd: {
          type: MarkerType.ArrowClosed,
          color: '#689fff',
          width: 16,
          height: 16
        },
        style: { stroke: 'rgba(104, 159, 255, 0.78)', strokeWidth: 1.75 },
        labelStyle: { fill: '#bcd6ff', fontSize: 11, fontWeight: 500 },
        labelBgStyle: { fill: '#0b1633', fillOpacity: 0.94, stroke: '#263f66', strokeWidth: 1 },
        labelBgPadding: [6, 3],
        labelBgBorderRadius: 4
      }))

    fitGraph()
    // 兼容抽屉展开动画结束后再次自适应视口
    setTimeout(fitGraph, 280)
  } finally {
    loading.value = false
  }
}

watch(() => [props.nodeType, props.nodeId], () => loadLineage())
onMounted(() => loadLineage())
</script>

<style scoped>
.lineage-wrap {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.lineage-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 10px 14px;
  background: rgba(17, 31, 58, 0.82);
  border: 1px solid var(--color-border);
  border-radius: 10px;
}

.lineage-legend {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 7px;
}

.legend-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
}

.legend-dot.slate { background: #94a3b8; }
.legend-dot.cyan { background: #38bdf8; }
.legend-dot.blue { background: #689fff; }
.legend-dot.violet { background: #a78bfa; }
.legend-dot.emerald { background: #34d399; }

.lineage-controls {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.lineage-stats {
  font-size: 12px;
  color: var(--text-muted);
  margin-right: 4px;
}

.zoom-group {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.lineage-canvas {
  width: 100%;
  height: clamp(460px, calc(100vh - 210px), 760px);
  border: 1px solid var(--color-border);
  border-radius: 10px;
  background: radial-gradient(circle at 50% 0%, rgba(22, 93, 255, 0.08), transparent 60%), #071021;
  overflow: hidden;
}

.lineage-empty-shell {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  background: rgba(7, 16, 33, 0.7);
}

/* ==================== 自定义血缘节点 ==================== */
.ln-card {
  position: relative;
  width: 228px;
  min-height: 76px;
  padding: 9px 12px 9px 14px;
  border-radius: 9px;
  background: rgba(13, 25, 49, 0.96);
  border: 1px solid var(--color-border-strong);
  box-shadow: 0 8px 22px rgba(2, 6, 18, 0.5);
  display: flex;
  flex-direction: column;
  gap: 4px;
  transition: border-color 0.16s ease, box-shadow 0.16s ease;
}

.ln-card::before {
  content: '';
  position: absolute;
  left: 0;
  top: 7px;
  bottom: 7px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: var(--ln-accent, #689fff);
}

.ln-card.tone-slate { --ln-accent: #94a3b8; border-color: rgba(148, 163, 184, 0.42); }
.ln-card.tone-cyan { --ln-accent: #38bdf8; border-color: rgba(56, 189, 248, 0.44); }
.ln-card.tone-blue { --ln-accent: #689fff; border-color: rgba(104, 159, 255, 0.48); }
.ln-card.tone-violet { --ln-accent: #a78bfa; border-color: rgba(167, 139, 250, 0.46); }
.ln-card.tone-emerald { --ln-accent: #34d399; border-color: rgba(52, 211, 153, 0.44); }

.ln-card.is-focus {
  border: 2px solid #fbbf24;
  box-shadow: 0 0 0 3px rgba(251, 191, 36, 0.2), 0 10px 26px rgba(2, 6, 18, 0.6);
}

.ln-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.ln-type {
  font-size: 10.5px;
  font-weight: 600;
  color: var(--ln-accent, #93c5fd);
  letter-spacing: 0.02em;
}

.ln-focus-tag {
  font-size: 10px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 999px;
  color: #fde68a;
  background: rgba(251, 191, 36, 0.18);
  border: 1px solid rgba(251, 191, 36, 0.4);
}

.ln-score {
  font-size: 10.5px;
  font-weight: 600;
  color: #6ee7b7;
}

.ln-title {
  font-size: 12.5px;
  font-weight: 600;
  color: #edf2ff;
  line-height: 1.35;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.ln-sub {
  font-size: 11px;
  color: #8ea3c2;
  line-height: 1.3;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.ln-handle {
  width: 8px !important;
  height: 8px !important;
  background: #0b1633 !important;
  border: 2px solid var(--ln-accent, #689fff) !important;
}

.lineage-canvas :deep(.vue-flow__edge-textwrapper) {
  pointer-events: none;
}
</style>
