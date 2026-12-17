<template>
  <div
    class="pf-node"
    :style="{ '--node-accent': accentColor }"
    :class="{
      selected,
      'status-ok': statusState === 'SUCCESS',
      'status-err': statusState === 'FAILED' || Boolean(data.hasValidationError)
    }"
  >
    <!-- 左侧语义色条 -->
    <span class="pf-accent-rail" aria-hidden="true" />

    <!-- 左侧输入端口 -->
    <Handle
      v-if="hasInPort"
      id="in"
      type="target"
      :position="Position.Left"
      class="pf-handle pf-handle-in"
    />

    <!-- 左上状态指示灯 -->
    <span
      v-if="statusState || data.hasValidationError"
      class="pf-run-dot"
      :class="statusState === 'SUCCESS' ? 'ok' : statusState === 'RUNNING' ? 'running' : 'err'"
      :title="statusState === 'SUCCESS' ? '执行成功' : statusState === 'RUNNING' ? '运行中' : data.runResult?.error || '配置存在缺失'"
    />

    <!-- 悬浮左上角快捷操作栏 -->
    <div v-if="actions" class="pf-hover-actions nodrag nopan">
      <button
        v-if="data.runResult"
        type="button"
        class="pf-act-btn"
        title="查看该节点输出预览"
        aria-label="查看该节点输出预览"
        @click.stop="actions.inspectPreview(id)"
      >
        <EyeOutlined />
      </button>
      <button
        type="button"
        class="pf-act-btn"
        title="复制节点 (Ctrl+D)"
        aria-label="复制节点"
        @click.stop="actions.duplicateNode(id)"
      >
        <CopyOutlined />
      </button>
      <button
        type="button"
        class="pf-act-btn danger"
        title="删除节点 (Delete)"
        aria-label="删除节点"
        @click.stop="actions.removeNode(id)"
      >
        <DeleteOutlined />
      </button>
    </div>

    <!-- 节点头部 -->
    <div class="pf-node-head">
      <span class="pf-node-icon" aria-hidden="true">
        <component :is="nodeIcon" />
      </span>
      <div class="pf-titles">
        <div class="pf-title" :title="data.label">{{ data.label }}</div>
        <div class="pf-kind mono-text">{{ data.kindLabel || data.operatorKey || data.type }}</div>
      </div>
      <span v-if="data.streamStats" class="pf-status-pill stream-phase" :class="{ err: data.streamStats.errorCount }">
        {{ data.streamStats.errorCount ? '异常 ' + data.streamStats.errorCount : data.streamStats.scope }}
      </span>
      <span
        v-else-if="statusState"
        class="pf-status-pill tabular-num"
        :class="statusState === 'SUCCESS' ? 'ok' : statusState === 'RUNNING' ? 'running' : 'err'"
      >
        {{ statusState === 'SUCCESS' ? `${data.runResult?.outRows ?? 0}行` : statusState === 'RUNNING' ? '运行中' : '失败' }}
      </span>
      <span v-else-if="data.unavailable" class="pf-status-pill err">不可用</span>
      <span v-else-if="data.hasValidationError" class="pf-status-pill err">缺参</span>
    </div>

    <!-- 暗底参数摘要槽 -->
    <div v-if="data.streamStats" class="pf-meta stream-counts tabular-num" :title="data.streamStats.error || summaryText">
      <span>输入 {{ data.streamStats.inRows }}</span>
      <span>输出 {{ data.streamStats.outRows }}</span>
      <span v-if="data.streamStats.inRows && !data.streamStats.outRows && !data.streamStats.errorCount && data.operatorKey === 'rt_filter'">已过滤</span>
      <span v-else-if="!data.streamStats.inRows">未到达</span>
    </div>
    <div v-else class="pf-meta" :title="summaryText">{{ summaryText }}</div>

    <!-- 爬虫 LOOP 双分支出口端口 (BODY / DONE) -->
    <div v-if="isSpiderLoop" class="pf-branches nodrag nopan">
      <div v-for="br in loopBranches" :key="br.id" class="pf-branch-row">
        <span class="pf-branch-label">{{ br.label }}</span>
        <button
          v-if="actions"
          type="button"
          class="pf-branch-add"
          :title="`在 ${br.label} 分支后添加节点`"
          :aria-label="`在 ${br.label} 分支后添加节点`"
          @click.stop="actions.addAfter(id, br.id)"
        >
          <PlusOutlined />
        </button>
        <Handle
          :id="br.id"
          type="source"
          :position="Position.Right"
          class="pf-handle pf-branch-handle"
        />
      </div>
    </div>

    <!-- 普通右侧输出端口 + 亮蓝发光续接「+」按钮 -->
    <template v-else-if="hasOutPort">
      <Handle
        id="out"
        type="source"
        :position="Position.Right"
        class="pf-handle pf-handle-out"
      />
      <button
        v-if="actions"
        type="button"
        class="pf-quick-add nodrag nopan"
        title="在下游续接新节点"
        aria-label="在下游续接新节点"
        @click.stop="actions.addAfter(id)"
      >
        <PlusOutlined />
      </button>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, inject } from 'vue'
import { Handle, Position } from '@vue-flow/core'
import {
  CopyOutlined,
  DeleteOutlined,
  EyeOutlined,
  PlusOutlined,
  DatabaseOutlined,
  FilterOutlined,
  SafetyOutlined,
  FunctionOutlined,
  ThunderboltOutlined,
  GlobalOutlined,
  BranchesOutlined,
  CodeOutlined,
  ApartmentOutlined
} from '@ant-design/icons-vue'
import { PipelineCanvasActionsKey } from './pipelineCanvasActions'

const props = defineProps<{
  id: string
  data: Record<string, any>
  selected?: boolean
}>()

const actions = inject(PipelineCanvasActionsKey, null)

const accentColor = computed(() => props.data.color || '#689fff')
const hasInPort = computed(() => {
  if (props.data.inPorts !== 0) return true
  if (props.data.mode === 'etl') {
    return Boolean(props.data.hasIncomingEdge)
      || ['pg_sql_script', 'flink_sql', 'sql_input', 'table_input'].includes(props.data.operatorKey)
  }
  return false
})
const hasOutPort = computed(() => {
  if (props.data.outPorts !== 0) return true
  if (props.data.mode === 'etl') {
    return Boolean(props.data.hasOutgoingEdge)
      || ['table_output', 'es_output'].includes(props.data.operatorKey)
  }
  return false
})
const isSpiderLoop = computed(() => props.data.mode === 'spider' && props.data.type === 'LOOP')
const statusState = computed(() => {
  const stats = props.data.streamStats
  if (stats) return stats.errorCount ? 'FAILED' : stats.inRows ? 'SUCCESS' : ''
  return props.data.runResult?.status || ''
})

const nodeIcon = computed(() => {
  const cat = String(props.data.category || '').toUpperCase()
  const key = String(props.data.operatorKey || props.data.type || '').toUpperCase()
  if (props.data.mode === 'spider') {
    if (key === 'CRAWL') return GlobalOutlined
    if (key === 'LOOP' || key === 'SUB_FLOW') return BranchesOutlined
    if (key === 'SQL' || key === 'OSS_OUTPUT') return DatabaseOutlined
    if (key === 'VARIABLE') return CodeOutlined
    return ApartmentOutlined
  }
  if (cat.includes('SOURCE') || cat === 'IO' || cat.includes('SINK')) return DatabaseOutlined
  if (cat.includes('SECURITY') || key.includes('MASK') || key.includes('ENCRYPT')) return SafetyOutlined
  if (cat.includes('CLEAN') || cat.includes('FILTER')) return FilterOutlined
  if (cat.includes('AGGREGATE') || cat.includes('MATH') || cat.includes('TRANSFORM')) return FunctionOutlined
  if (cat.includes('RT_')) return ThunderboltOutlined
  return ApartmentOutlined
})

const loopBranches = [
  { id: 'BODY', label: 'BODY · 循环体' },
  { id: 'DONE', label: 'DONE · 结束' }
]

const summaryText = computed(() => {
  const p = props.data.params || {}
  const key = props.data.operatorKey || props.data.type || ''

  if (props.data.mode === 'spider') {
    if (key === 'CRAWL') return p.url ? `${p.method || 'GET'} ${p.url}` : '未配置目标 URL'
    if (key === 'LOOP') {
      return p.mode === 'LIST'
        ? `遍历列表: ${p.listVar || '未设置'}`
        : `区间 ${p.varName || 'i'}: ${p.start ?? 1}..${p.end ?? 3}`
    }
    if (key === 'SQL') return p.sql ? `SQL: ${String(p.sql).slice(0, 34)}` : '未配置 SQL'
    if (key === 'OSS_OUTPUT') {
      const action = p.action === 'DELETE' ? '删除' : p.contentMode === 'RAW' ? '原始响应' : '文本模板'
      return p.objectKey ? `${action} · ${p.objectKey}` : '未配置对象路径'
    }
    if (key === 'VARIABLE') return `变量数: ${Object.keys(p.vars || {}).length}`
    if (key === 'SUB_FLOW') return p.subFlowId ? `引用子流程 #${p.subFlowId}` : '未选择子流程'
    return props.data.kindLabel || '流程控制节点'
  }

  if (props.data.unavailable) return `未知算子 ${key}`
  if (key === 'api_input') return `${p.method || 'GET'} ${p.url || '未设置接口地址'}`
  if (key === 'resource_input') return p.resourceId ? `已登记资源 #${p.resourceId}` : '未选择资源'
  if (key === 'script_python' || key === 'script_shell') return '每批最多 1,000 行'
  if (p.tableName) return `表: ${p.tableName}`
  if (p.topic) return `Topic: ${p.topic}`
  if (p.queue) return `队列: ${p.queue}`
  if (p.url) return `URL: ${p.url}`
  if (p.ontologyCode) return `本体: ${p.ontologyCode}`
  if (p.indexName) return `ES 索引: ${p.indexName}`
  if (p.condition) return `条件: ${p.condition}`
  if (key === 'rt_filter' && p.field) return `${p.field} ${p.op || ''} ${p.value ?? ''}`.trim()
  if (p.arrayField) return `拆分数组: ${p.arrayField}`
  if (p.groupBy || p.aggExprs) return `分组: ${p.groupBy || '全量'}`
  if (p.field) {
    if (p.strategy) return `${p.field} (${p.strategy})`
    if (p.fillValue !== undefined && p.fillValue !== '') return `${p.field} → ${p.fillValue}`
    if (p.mode) return `${p.field} · ${p.mode}`
    return `字段: ${p.field}`
  }
  if (p.fields) return `字段: ${p.fields}`
  if (p.targetField) return `输出列: ${p.targetField}`
  if (p.sql) return `SQL: ${String(p.sql).slice(0, 32)}`
  if (p.separator) return `连接符: "${p.separator}"`
  return props.data.description || '点击配置参数'
})
</script>

<style scoped>
.pf-node {
  width: 224px;
  min-height: 78px;
  background: linear-gradient(180deg, rgba(21, 41, 76, 0.96), rgba(14, 29, 56, 0.98));
  border: 1px solid #2b466d;
  border-radius: 11px;
  padding: 10px 12px 10px 14px;
  box-shadow: 0 12px 26px rgba(2, 6, 18, 0.42), inset 0 1px 0 rgba(255, 255, 255, 0.04);
  color: var(--color-foreground);
  position: relative;
  transition: border-color 0.16s ease, box-shadow 0.16s ease, transform 0.16s ease;
  font-family: var(--font-sans);
}

.pf-accent-rail {
  position: absolute;
  left: 0;
  top: 10px;
  bottom: 10px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: var(--node-accent, #689fff);
  box-shadow: 0 0 10px color-mix(in srgb, var(--node-accent, #689fff) 55%, transparent);
}

.pf-node:hover {
  border-color: #41689e;
  box-shadow: 0 16px 34px rgba(2, 6, 18, 0.52), inset 0 1px 0 rgba(255, 255, 255, 0.06);
}

.pf-node.selected {
  border-color: #6ea0f5;
  box-shadow:
    0 0 0 1px rgba(104, 159, 255, 0.65),
    0 0 0 4px rgba(22, 93, 255, 0.18),
    0 18px 40px rgba(2, 6, 18, 0.56);
}

.pf-node.status-ok {
  border-color: rgba(74, 222, 128, 0.58);
}

.pf-node.status-err {
  border-color: rgba(248, 113, 113, 0.78);
  box-shadow: 0 0 0 1px rgba(248, 113, 113, 0.25), 0 12px 28px rgba(2, 6, 18, 0.42);
}

.pf-run-dot {
  position: absolute;
  top: -5px;
  left: -5px;
  width: 11px;
  height: 11px;
  border: 2px solid #0b1730;
  border-radius: 999px;
  z-index: 3;
}
.pf-run-dot.ok {
  background: #4ade80;
  box-shadow: 0 0 0 2px rgba(74, 222, 128, 0.25), 0 0 10px rgba(74, 222, 128, 0.65);
}
.pf-run-dot.err {
  background: #f87171;
  box-shadow: 0 0 0 2px rgba(248, 113, 113, 0.25), 0 0 10px rgba(248, 113, 113, 0.65);
}

.pf-hover-actions {
  position: absolute;
  top: -15px;
  left: 6px;
  display: flex;
  gap: 2px;
  background: rgba(10, 22, 43, 0.96);
  border: 1px solid rgba(104, 159, 255, 0.3);
  border-radius: 8px;
  padding: 3px;
  box-shadow: 0 8px 20px rgba(2, 6, 18, 0.52);
  opacity: 0;
  pointer-events: none;
  transition: opacity 0.15s ease;
  z-index: 6;
}

.pf-node:hover .pf-hover-actions,
.pf-node.selected .pf-hover-actions {
  opacity: 1;
  pointer-events: auto;
}

.pf-act-btn {
  width: 22px;
  height: 22px;
  border: none;
  background: transparent;
  border-radius: 5px;
  color: var(--text-muted);
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  transition: background 0.14s ease, color 0.14s ease;
}

.pf-act-btn:hover {
  background: rgba(104, 159, 255, 0.16);
  color: #ffffff;
}

.pf-act-btn.danger:hover {
  background: rgba(248, 113, 113, 0.16);
  color: #f87171;
}

.pf-node-head {
  display: flex;
  align-items: center;
  gap: 9px;
}

.pf-node-icon {
  width: 26px;
  height: 26px;
  border-radius: 7px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 13px;
  flex-shrink: 0;
  color: var(--node-accent, #689fff);
  background: color-mix(in srgb, var(--node-accent, #689fff) 16%, rgba(10, 18, 36, 0.9));
  border: 1px solid color-mix(in srgb, var(--node-accent, #689fff) 36%, transparent);
}

.pf-titles {
  flex: 1;
  min-width: 0;
}

.pf-title {
  font-size: 12.5px;
  font-weight: 650;
  color: #edf2ff;
  line-height: 1.3;
  letter-spacing: -0.01em;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.pf-kind {
  font-size: 10px;
  color: var(--color-faint);
  margin-top: 2px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.pf-status-pill {
  font-size: 10px;
  font-weight: 600;
  padding: 2px 7px;
  border-radius: 999px;
  flex-shrink: 0;
  line-height: 1.1;
}

.pf-status-pill.ok {
  background: rgba(74, 222, 128, 0.14);
  color: #4ade80;
  border: 1px solid rgba(74, 222, 128, 0.34);
}

.pf-run-dot.running { background: var(--color-info); }
.pf-status-pill.running { color: var(--color-info); }
.pf-status-pill.err {
  background: rgba(248, 113, 113, 0.15);
  color: #f87171;
  border: 1px solid rgba(248, 113, 113, 0.36);
}

.pf-meta {
  margin-top: 8px;
  padding: 5px 8px;
  background: rgba(7, 16, 33, 0.62);
  border: 1px solid rgba(104, 159, 255, 0.13);
  border-radius: 6px;
  font-size: 10.5px;
  color: var(--color-text-muted);
  font-family: var(--font-mono);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.pf-status-pill.stream-phase:not(.err) { color: var(--color-info); font-size: 12px; }
.pf-meta.stream-counts {
  display: flex;
  justify-content: space-between;
  font: 12px/1.3 var(--font-sans);
  color: var(--text-secondary);
}
.stream-counts span { overflow: hidden; text-overflow: ellipsis; }
.pf-branches {
  margin-top: 8px;
  padding-top: 7px;
  border-top: 1px dashed rgba(104, 159, 255, 0.18);
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.pf-branch-row {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 3px 8px;
  background: rgba(251, 191, 36, 0.08);
  border: 1px solid rgba(251, 191, 36, 0.24);
  border-radius: 6px;
  font-size: 10.5px;
  color: #fcd34d;
  font-weight: 500;
}

.pf-branch-add {
  width: 18px;
  height: 18px;
  border: 1px solid rgba(104, 159, 255, 0.42);
  border-radius: 999px;
  background: #12233f;
  color: #cfe0ff;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 9px;
  margin-right: 4px;
  transition: background 0.14s ease, border-color 0.14s ease, color 0.14s ease;
}

.pf-branch-add:hover {
  background: var(--color-primary);
  border-color: #7fb0ff;
  color: #ffffff;
}

.pf-handle {
  width: 11px !important;
  height: 11px !important;
  background: #0b1730 !important;
  border: 2px solid #78a7e8 !important;
  border-radius: 50% !important;
  box-shadow: 0 0 0 2px rgba(10, 18, 34, 0.85);
  transition: transform 0.14s ease, border-color 0.14s ease, background 0.14s ease, box-shadow 0.14s ease;
}

.pf-handle-out {
  border-color: var(--node-accent, #689fff) !important;
}

.pf-handle:hover {
  border-color: #dbeafe !important;
  background: var(--color-secondary) !important;
  box-shadow: 0 0 0 3px rgba(104, 159, 255, 0.28);
}

.pf-branch-handle {
  right: -17px !important;
}

.pf-quick-add {
  position: absolute;
  top: -10px;
  right: -10px;
  width: 22px;
  height: 22px;
  border-radius: 999px;
  border: 1px solid #8cb8ff;
  background: var(--gradient-primary);
  color: #ffffff;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  cursor: pointer;
  opacity: 0;
  pointer-events: none;
  box-shadow: 0 4px 14px rgba(22, 93, 255, 0.48);
  transition: opacity 0.15s ease, transform 0.15s ease;
  z-index: 6;
}

.pf-node:hover .pf-quick-add,
.pf-node.selected .pf-quick-add {
  opacity: 1;
  pointer-events: auto;
}

.pf-quick-add:hover {
  transform: scale(1.1);
}
</style>
