import { reactive, computed, watch } from 'vue'
import { aiV2State, ensureActiveConversationRestored, sendV2Message } from './aiV2Store'
import { account } from '../api/session'

export const aiStore = reactive({
  sidebarOpen: false,
  capabilitiesLoaded: computed(() => aiV2State.initialized),
  capabilities: computed(() => ({
    enabled: aiV2State.models.length > 0,
    features: { etlDraft: true, opsDiagnosis: true, dataQuery: true, qualityGovernance: true }
  })),
  qualityPageActive: false,
  etlCanvas: {
    active: false,
    mode: '',
    canvasId: '',
    taskName: '',
    nodeCount: 0,
    edgeCount: 0,
    selection: '',
    revision: 0,
    dirty: false,
    lastUndoUnit: null as null | {
      undoId: string
      canvasId: string
      appliedRevision: number
      beforeDirty: boolean
      beforeSelectedNodeId: string | null
      beforeSnapshot: any
    }
  }
})

watch(() => account.value?.id, () => {
  aiStore.sidebarOpen = false
  aiStore.etlCanvas.lastUndoUnit = null
})
export const initAiCapabilities = ensureActiveConversationRestored
export function closeAiSidebar() { aiStore.sidebarOpen = false }
export async function openAiSidebar() {
  await ensureActiveConversationRestored()
  if (aiStore.capabilities.enabled) aiStore.sidebarOpen = true
}

async function ask(question: string) {
  await openAiSidebar()
  if (aiStore.sidebarOpen) await sendV2Message(question)
}

export function openInstanceDiagnosisFromPage(opts: { instanceId: number; taskId?: number; taskType?: string; taskName?: string }) {
  return ask(`请诊断任务实例 #${opts.instanceId} 的失败原因与首个异常节点，给出只读排查步骤。`)
}
export function openCatalogSearchFromPage(keyword = '') {
  return ask(`请搜索可访问的数据产品，关键词为「${keyword}」。`)
}
export function openCatalogAggregateFromPage(opts: { productId: number; productName?: string }) {
  return ask(`请统计产品 #${opts.productId} 的记录总数。`)
}
export function openQualityReportCompareFromPage(opts: { reportId: number; planName?: string; baselineReportId?: number }) {
  return ask(`对比质量报告 #${opts.reportId} 与${opts.baselineReportId ? '#' + opts.baselineReportId : '最近可比基线'}，说明分子分母和百分点变化。`)
}
export function openQualityRuleSuggestFromPage(opts: { datasourceId: number; tableName: string; fieldName?: string }) {
  return ask(`分析数据源 #${opts.datasourceId} 的表 ${opts.tableName} ${opts.fieldName || ''} 的画像，给出规则建议和阈值依据，不保存。`)
}
export function openEtlDraftFromCanvas(_opts: { canvasId: string; taskName?: string }) {
  return openAiSidebar()
}

export function syncEtlCanvasState(state: {
  active: boolean
  mode: string
  canvasId: string
  taskName?: string
  revision: number
  dirty: boolean
}) {
  const prevCanvasId = aiStore.etlCanvas.canvasId
  aiStore.etlCanvas.active = state.active && state.mode === 'etl'
  aiStore.etlCanvas.taskName = state.taskName || ''
  aiStore.etlCanvas.mode = state.mode
  aiStore.etlCanvas.canvasId = state.canvasId
  aiStore.etlCanvas.revision = state.revision
  aiStore.etlCanvas.dirty = state.dirty
  if (!state.active || state.mode !== 'etl' || (prevCanvasId && prevCanvasId !== state.canvasId)) {
    aiStore.etlCanvas.lastUndoUnit = null
  }
}

export function undoLastEtlAiApplyOnCanvas(): { ok: boolean; message: string } {
  const unit = aiStore.etlCanvas.lastUndoUnit
  if (!unit) {
    return { ok: false, message: '当前没有可撤销的 AI 修改单元' }
  }
  if (!aiStore.etlCanvas.active || aiStore.etlCanvas.canvasId !== unit.canvasId) {
    aiStore.etlCanvas.lastUndoUnit = null
    return { ok: false, message: '当前画布已切换，原 AI 撤销单元已失效' }
  }
  if (aiStore.etlCanvas.revision !== unit.appliedRevision) {
    return {
      ok: false,
      message: '画布在 AI 应用后已有手动修改，为避免覆盖最新编辑已阻止本次过期撤销'
    }
  }
  const undoDetail = {
    beforeSnapshot: JSON.parse(JSON.stringify(unit.beforeSnapshot)),
    beforeDirty: unit.beforeDirty,
    beforeSelectedNodeId: unit.beforeSelectedNodeId,
    error: ''
  }
  window.dispatchEvent(new CustomEvent('omni:ai-undo-etl-draft', { detail: undoDetail }))
  if (undoDetail.error) {
    return { ok: false, message: undoDetail.error }
  }
  aiStore.etlCanvas.lastUndoUnit = null
  return { ok: true, message: '已撤销本次 AI 修改并恢复原画布状态与未保存标记' }
}
