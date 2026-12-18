import { reactive } from 'vue'
import { DEFAULT_AI_CAPABILITIES, fetchAiCapabilities, type AiCapabilities } from '../api/aiCapabilities'
import {
  cancelAiRun,
  clearAiSession,
  createAiSession,
  registerQualityProfile,
  restoreAiSession,
  streamAiRun,
  validateQualityRuleDraft,
  verifyEtlDraftApply,
  type AiRunContext,
  type AiSessionMessage,
  type AiSourceRef
} from '../api/ai'

export const assistantTitles = {
  etl: '数据整编助手', quality: '数据质量助手', query: '智能问数助手', ops: '智能运维助手'
}
export type AssistantDomain = keyof typeof assistantTitles
const intents: Record<AssistantDomain, string[]> = {
  etl: ['etl.propose', 'chat'], quality: ['quality.compare', 'quality.suggest'],
  query: ['catalog.search', 'catalog.aggregate'], ops: ['ops.instance', 'ops.failureSummary']
}
let sessionKey = ''
let generation = 0
let pendingSession: Promise<string> | null = null
const ownedTokens = new Set<string>()
const CHANNEL_NAME = 'omni_ai_session_lock_v1'
const TAB_ID = typeof crypto !== 'undefined' && 'randomUUID' in crypto
  ? crypto.randomUUID()
  : `tab-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`

let broadcastChannel: BroadcastChannel | null = null
let activeAbortController: AbortController | null = null
let contextRevisionSeq = 1
let lastRunPayload: {
  intent: string
  question: string
  context: AiRunContext
  params?: Record<string, any>
} | null = null

export const aiStore = reactive({
  capabilities: { ...DEFAULT_AI_CAPABILITIES, features: { ...DEFAULT_AI_CAPABILITIES.features } } as AiCapabilities,
  capabilitiesLoaded: false,
  domain: '' as AssistantDomain | '',
  pageDomain: '' as AssistantDomain | '',
  owner: '',
  sessionLoading: false,
  followUp: null as null | { intent: string; params?: Record<string, any> },
  sidebarOpen: false,
  sessionToken: '' as string,
  sessionExpiresAt: '' as string,
  sessionReady: false,
  messages: [] as AiSessionMessage[],
  running: false,
  activeRequestId: '' as string,
  activeProgress: '' as string,
  lastError: '' as string,
  currentContext: {
    kind: 'global',
    ref: '',
    revision: 'rev-1',
    label: '全局工作台'
  } as AiRunContext,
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

function ensureBroadcastChannel() {
  if (broadcastChannel || typeof BroadcastChannel === 'undefined') return
  broadcastChannel = new BroadcastChannel(CHANNEL_NAME)
  broadcastChannel.onmessage = (evt: MessageEvent) => {
    const data = evt.data
    if (!data || typeof data !== 'object') return
    if (data.type === 'CLAIM_CHECK' && data.tabId !== TAB_ID && data.token && ownedTokens.has(data.token)) {
      broadcastChannel?.postMessage({
        type: 'CLAIM_ACK',
        token: data.token,
        ownerTabId: TAB_ID,
        requesterTabId: data.tabId
      })
    }
  }
}

/**
 * 检测当前 sessionStorage 中的凭据是否已被其他存活标签页占用（处理复制标签页场景）。
 */
function checkTokenOccupiedByOtherTab(token: string): Promise<boolean> {
  if (typeof BroadcastChannel === 'undefined') {
    return Promise.resolve(false)
  }
  ensureBroadcastChannel()
  return new Promise((resolve) => {
    let settled = false
    const onMsg = (evt: MessageEvent) => {
      const data = evt.data
      if (data?.type === 'CLAIM_ACK' && data.token === token && data.requesterTabId === TAB_ID) {
        if (!settled) {
          settled = true
          broadcastChannel?.removeEventListener('message', onMsg)
          resolve(true)
        }
      }
    }
    broadcastChannel?.addEventListener('message', onMsg)
    broadcastChannel?.postMessage({ type: 'CLAIM_CHECK', token, tabId: TAB_ID })
    setTimeout(() => {
      if (!settled) {
        settled = true
        broadcastChannel?.removeEventListener('message', onMsg)
        resolve(false)
      }
    }, 120)
  })
}

export async function initAiCapabilities(): Promise<AiCapabilities> {
  const caps = await fetchAiCapabilities()
  aiStore.capabilities = caps
  aiStore.capabilitiesLoaded = true
  if (!caps.enabled) {
    aiStore.sidebarOpen = false
  }
  return caps
}

// 业务域分别申请现有会话。旧版未分域凭据不能用于恢复任何专业会话。
function activateDomain(domain: AssistantDomain | '', owner: string) {
  if (domain === aiStore.domain && owner === aiStore.owner) return
  generation++
  activeAbortController?.abort()
  activeAbortController = null
  if (aiStore.activeRequestId && aiStore.sessionToken) {
    void cancelAiRun(aiStore.sessionToken, aiStore.activeRequestId).catch(() => {})
  }
  pendingSession = null
  lastRunPayload = null
  Object.assign(aiStore, {
    domain, owner, activeRequestId: '', running: false, sessionLoading: false,
    activeProgress: '', messages: [], lastError: '', sessionReady: false,
    sessionToken: '', sessionExpiresAt: '', followUp: null, sidebarOpen: false
  })
  sessionKey = domain ? 'omni_ai_session_token:' + owner + ':' + domain : ''
  clearAiContextTarget()
}

export function bindAssistantPage(domain: AssistantDomain | '', owner: string) {
  aiStore.pageDomain = domain
  activateDomain(domain, owner)
  clearAiContextTarget()
}

export async function ensureAiSession(): Promise<string> {
  if (!aiStore.capabilities.enabled || !aiStore.domain) throw new Error('当前页面未开放助手')
  if (aiStore.sessionReady && aiStore.sessionToken) return aiStore.sessionToken
  if (pendingSession) return pendingSession
  ensureBroadcastChannel()
  const key = sessionKey
  const epoch = generation
  aiStore.sessionLoading = true
  pendingSession = (async () => {
    const stored = sessionStorage.getItem(key)
    if (stored && !(await checkTokenOccupiedByOtherTab(stored))) {
      try {
        const restored = await restoreAiSession(stored)
        if (epoch !== generation) return ''
        aiStore.sessionToken = stored
        aiStore.sessionExpiresAt = restored.expiresAt
        aiStore.messages = (restored.messages || []).map(m => ({ ...m, status: 'done' }))
        aiStore.sessionReady = true
        ownedTokens.add(stored)
        return stored
      } catch {
        if (epoch === generation) sessionStorage.removeItem(key)
      }
    }
    if (epoch !== generation) return ''
    const created = await createAiSession()
    if (epoch !== generation) return ''
    aiStore.sessionToken = created.sessionToken
    aiStore.sessionExpiresAt = created.expiresAt
    aiStore.messages = []
    aiStore.sessionReady = true
    sessionStorage.setItem(key, created.sessionToken)
    ownedTokens.add(created.sessionToken)
    return created.sessionToken
  })().finally(() => {
    if (epoch === generation) {
      pendingSession = null
      aiStore.sessionLoading = false
    }
  })
  return pendingSession
}

export function setAiContext(ctx: Omit<AiRunContext, 'revision'>) {
  lastRunPayload = null
  aiStore.followUp = null
  contextRevisionSeq += 1
  aiStore.currentContext = {
    kind: ctx.kind || 'global',
    ref: ctx.ref || '',
    label: ctx.label || '全局工作台',
    revision: `rev-${contextRevisionSeq}`
  }
}

export function clearAiContextTarget() {
  setAiContext({ kind: 'global', ref: '', label: '全局工作台' })
}

export async function openAiSidebar() {
  if (!aiStore.capabilities.enabled) return
  if (!aiStore.domain) return
  const epoch = generation
  if (aiStore.domain === 'etl' && aiStore.etlCanvas.active && aiStore.capabilities.features.etlDraft && !aiStore.currentContext.ref) {
    setAiContext({ kind: 'etl', ref: aiStore.etlCanvas.canvasId, label: aiStore.etlCanvas.taskName || '当前离线画布' })
  }
  aiStore.sidebarOpen = true
  try {
    await ensureAiSession()
  } catch (e: any) {
    if (epoch === generation) aiStore.lastError = e?.message || '初始化 AI 会话失败'
  }
}

export function closeAiSidebar() {
  aiStore.sidebarOpen = false
  activateDomain(aiStore.pageDomain, aiStore.owner)
}

export async function clearCurrentAiSession() {
  const epoch = generation
  lastRunPayload = null
  aiStore.followUp = null
  if (aiStore.running) {
    await stopCurrentAiRun()
  }
  if (epoch !== generation) return
  const token = aiStore.sessionToken
  ownedTokens.delete(token)
  aiStore.messages = []
  aiStore.lastError = ''
  aiStore.activeProgress = ''
  aiStore.sessionReady = false
  aiStore.sessionToken = ''
  sessionStorage.removeItem(sessionKey)
  if (token) {
    try {
      await clearAiSession(token)
    } catch {
      // ignore if already expired
    }
  }
  if (epoch === generation && aiStore.capabilities.enabled) {
    try {
      await ensureAiSession()
    } catch {
      // ignore
    }
  }
}

export async function stopCurrentAiRun() {
  const reqId = aiStore.activeRequestId
  const token = aiStore.sessionToken
  if (activeAbortController) {
    activeAbortController.abort()
    activeAbortController = null
  }
  if (reqId && token) {
    try {
      await cancelAiRun(token, reqId)
    } catch {
      // ignore cancel errors
    }
  }
  if (reqId !== aiStore.activeRequestId) return
  if (reqId) {
    const targetMsg = aiStore.messages.find((m) => m.role === 'assistant' && m.requestId === reqId)
    if (targetMsg && targetMsg.status === 'streaming') {
      targetMsg.status = 'cancelled'
      targetMsg.progressText = ''
      if (!targetMsg.content) {
        targetMsg.content = '已停止本次请求。'
      }
    }
  }
  aiStore.running = false
  aiStore.activeRequestId = ''
  aiStore.activeProgress = ''
}

export async function sendAiRequest(opts: {
  intent: string
  question: string
  params?: Record<string, any>
  contextOverride?: Omit<AiRunContext, 'revision'>
}) {
  if (!aiStore.capabilities.enabled) return
  const epoch = generation
  if (!aiStore.domain || !intents[aiStore.domain].includes(opts.intent)) {
    aiStore.lastError = '该操作不属于当前助手'
    return
  }
  if (aiStore.running) {
    aiStore.lastError = '当前已有在途请求，请等待完成或先点击停止。'
    return
  }

  aiStore.sidebarOpen = true
  aiStore.lastError = ''

  if (opts.contextOverride) {
    setAiContext(opts.contextOverride)
  }

  const revision = aiStore.currentContext.revision
  let token: string
  try {
    token = await ensureAiSession()
  } catch (e: any) {
    if (epoch === generation) aiStore.lastError = e?.message || '无法建立 AI 会话'
    return
  }

  if (!token || epoch !== generation || aiStore.running || revision !== aiStore.currentContext.revision) return
  if (opts.intent !== 'etl.propose' && opts.intent !== 'chat') {
    aiStore.followUp = { intent: opts.intent, params: opts.params }
  }
  const reqId = `req-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`
  const boundContext: AiRunContext = { ...aiStore.currentContext }
  lastRunPayload = {
    intent: opts.intent,
    question: opts.question,
    context: boundContext,
    params: opts.params
  }

  const nowIso = new Date().toISOString()
  aiStore.messages.push({
    id: `u-${reqId}`,
    role: 'user',
    requestId: reqId,
    content: opts.question,
    createdAt: nowIso,
    status: 'done',
    contextLabel: boundContext.label
  })

  const assistantMsg: AiSessionMessage = reactive({
    id: `a-${reqId}`,
    role: 'assistant',
    requestId: reqId,
    content: '',
    structuredResult: null,
    createdAt: nowIso,
    status: 'streaming',
    progressText: '正在建立安全连接...',
    contextLabel: boundContext.label
  })
  aiStore.messages.push(assistantMsg)

  aiStore.running = true
  aiStore.activeRequestId = reqId
  aiStore.activeProgress = '正在建立安全连接...'

  const abortCtrl = new AbortController()
  activeAbortController = abortCtrl

  try {
    await streamAiRun({
      sessionToken: token,
      requestId: reqId,
      intent: opts.intent,
      question: opts.question,
      context: {
        kind: boundContext.kind,
        ref: boundContext.ref,
        revision: boundContext.revision
      },
      params: opts.params,
      signal: abortCtrl.signal,
      onEvent: (evt) => {
        // S5-T2: 按 requestId 与当前对象版本拒绝迟到或跨页事件，防止覆盖当前图表或画布
        if (evt.requestId !== aiStore.activeRequestId) {
          return
        }
        if (boundContext.revision !== aiStore.currentContext.revision) {
          assistantMsg.status = 'cancelled'
          assistantMsg.progressText = ''
          return
        }
        if (evt.type === 'progress') {
          const msg = evt.payload?.message || '处理中...'
          assistantMsg.progressText = msg
          aiStore.activeProgress = msg
        } else if (evt.type === 'delta') {
          const chunk = evt.payload?.text || ''
          assistantMsg.content += chunk
        } else if (evt.type === 'result') {
          if (boundContext.revision !== aiStore.currentContext.revision) {
            // 切换对象后阻止旧结果覆盖新对象目标（仍保留在该条消息记录中，不改 currentContext）
            assistantMsg.structuredResult = evt.payload
          } else {
            assistantMsg.structuredResult = evt.payload
          }
          if (evt.payload?.summary && !assistantMsg.content) {
            assistantMsg.content = evt.payload.summary
          }
          assistantMsg.progressText = ''
        } else if (evt.type === 'done') {
          assistantMsg.status = 'done'
          assistantMsg.progressText = ''
        } else if (evt.type === 'error') {
          assistantMsg.status = 'error'
          assistantMsg.errorCode = evt.payload?.code || 'AI_ERROR'
          assistantMsg.errorMessage = evt.payload?.message || '诊断失败'
          assistantMsg.progressText = ''
          aiStore.lastError = assistantMsg.errorMessage || '诊断失败'
        }
      }
    })
    if (assistantMsg.status === 'streaming') {
      assistantMsg.status = 'done'
      assistantMsg.progressText = ''
    }
  } catch (err: any) {
    if (epoch !== generation) return
    if (err?.name === 'AbortError') {
      assistantMsg.status = 'cancelled'
      assistantMsg.progressText = ''
    } else if (err?.code === 'SESSION_INVALID') {
      sessionStorage.removeItem(sessionKey)
      aiStore.sessionToken = ''
      aiStore.sessionReady = false
      assistantMsg.status = 'error'
      assistantMsg.errorCode = 'SESSION_INVALID'
      assistantMsg.errorMessage = '会话已过期，请点击重试重新建立会话。'
      aiStore.lastError = assistantMsg.errorMessage
    } else {
      assistantMsg.status = 'error'
      assistantMsg.errorCode = err?.code || 'STREAM_ERROR'
      assistantMsg.errorMessage = err?.message || '流式连接中断，请手动重试。'
      aiStore.lastError = assistantMsg.errorMessage
    }
  } finally {
    if (activeAbortController === abortCtrl) {
      activeAbortController = null
    }
    if (aiStore.activeRequestId === reqId) {
      aiStore.running = false
      aiStore.activeRequestId = ''
      aiStore.activeProgress = ''
    }
  }
}

export async function retryLastAiRequest() {
  if (!lastRunPayload || aiStore.running) return
  await sendAiRequest({
    intent: lastRunPayload.intent,
    question: lastRunPayload.question,
    params: lastRunPayload.params,
    contextOverride: {
      kind: lastRunPayload.context.kind,
      ref: lastRunPayload.context.ref,
      label: lastRunPayload.context.label
    }
  })
}

export async function openInstanceDiagnosisFromPage(opts: {
  instanceId: number
  taskId?: number
  taskType?: string
  taskName?: string
}) {
  activateDomain('ops', aiStore.owner)
  const label = `实例 #${opts.instanceId} (${opts.taskType || 'TASK'} #${opts.taskId ?? '?'}${opts.taskName ? ' · ' + opts.taskName : ''})`
  await sendAiRequest({
    intent: 'ops.instance',
    question: `请诊断任务实例 #${opts.instanceId} 的失败原因与首个异常节点，并给出只读排查步骤。`,
    params: { instanceId: opts.instanceId },
    contextOverride: {
      kind: 'task_instance',
      ref: `instance:${opts.instanceId}`,
      label
    }
  })
}

export function openEvidenceSource(src: AiSourceRef) {
  if (src.kind === 'task_instance' && src.instanceId) {
    const detail = {
      instanceId: src.instanceId,
      taskId: src.taskId,
      taskType: src.taskType,
      nodeId: src.nodeId,
      handled: false
    }
    window.dispatchEvent(new CustomEvent('omni:ai-open-instance-logs', { detail }))
    if (!detail.handled) {
      window.dispatchEvent(new CustomEvent('omni:ai-fallback-instance-logs', { detail }))
    }
  } else if (src.kind === 'quality_report' && src.reportId) {
    window.dispatchEvent(new CustomEvent('omni:ai-open-quality-report', { detail: { reportId: src.reportId } }))
  } else if (src.kind === 'quality_errors' && src.reportId) {
    window.dispatchEvent(new CustomEvent('omni:ai-open-quality-errors', { detail: { reportId: src.reportId } }))
  } else if (src.kind === 'data_product' && src.productId) {
    window.dispatchEvent(new CustomEvent('omni:ai-open-data-product', { detail: { productId: src.productId } }))
  }
}

export async function openCatalogSearchFromPage(keyword = '') {
  await sendAiRequest({
    intent: 'catalog.search',
    question: keyword ? `请检索包含「${keyword}」的已授权数据产品及其可统计指标。` : '请列出当前已发布且已授权给助手的数据产品及可用维度和指标。',
    params: { keyword, page: 1, size: 20 },
    contextOverride: {
      kind: 'catalog',
      ref: keyword ? `search:${keyword}` : 'search:all',
      label: keyword ? `授权找数 · ${keyword}` : '授权找数 · 全部已授权产品'
    }
  })
}

export async function openCatalogAggregateFromPage(opts: {
  productId: number
  productName?: string
  metric?: string
  groupBy?: string
  filters?: Array<{ field: string; op: string; value: any }>
}) {
  const label = `产品问数 · ${opts.productName || '产品 #' + opts.productId}`
  await sendAiRequest({
    intent: 'catalog.aggregate',
    question: opts.metric
      ? `请对数据产品「${opts.productName || '#' + opts.productId}」按 ${opts.groupBy || '全量'} 统计指标 ${opts.metric}。`
      : `请查看数据产品「${opts.productName || '#' + opts.productId}」的可统计指标并执行汇总分析。`,
    params: {
      productId: opts.productId,
      metric: opts.metric || '',
      groupBy: opts.groupBy || '',
      filters: opts.filters || []
    },
    contextOverride: {
      kind: 'data_product',
      ref: `product:${opts.productId}`,
      label
    }
  })
}

export async function registerSanitizedQualityProfile(payload: {
  datasourceId: number
  tableName: string
  rowCount: number
  columns: any[]
}): Promise<{ profileRef: string; catalogVersion: string; expiresAt: string } | null> {
  if (aiStore.domain !== 'quality' || !aiStore.capabilities.enabled || !aiStore.capabilities.features.qualityGovernance) {
    return null
  }
  const token = await ensureAiSession()
  if (!token || aiStore.domain !== 'quality') return null
  const safeCols = (payload.columns || []).map((c: any) => ({
    column: c.column,
    type: c.type,
    isPrimaryKey: Boolean(c.isPrimaryKey),
    nullCount: c.nullCount ?? 0,
    nullRate: c.nullRate ?? 0,
    distinctCount: c.distinctCount ?? 0,
    distinctRatio: c.distinctRatio ?? 0,
    min: c.min ?? null,
    max: c.max ?? null,
    avg: c.avg ?? null,
    inferredPattern: c.inferredPattern ?? ''
  }))
  return await registerQualityProfile(token, {
    datasourceId: payload.datasourceId,
    tableName: payload.tableName,
    rowCount: payload.rowCount ?? 0,
    columns: safeCols
  })
}

export async function openQualityReportCompareFromPage(opts: {
  reportId: number
  planName?: string
  baselineReportId?: number
}) {
  const label = `质量报告 #${opts.reportId}${opts.planName ? ' · ' + opts.planName : ''}`
  await sendAiRequest({
    intent: 'quality.compare',
    question: `请对比质量报告 #${opts.reportId} 与最近可比基线报告的变化，说明命中分子分母、百分点变化与不可比原因。`,
    params: {
      reportId: opts.reportId,
      baselineReportId: opts.baselineReportId
    },
    contextOverride: {
      kind: 'quality_report',
      ref: `report:${opts.reportId}`,
      label
    }
  })
}

export async function openQualityRuleSuggestFromPage(opts: {
  profileRef: string
  tableName: string
  fieldName?: string
}) {
  const label = opts.fieldName
    ? `画像规则建议 · ${opts.tableName}.${opts.fieldName}`
    : `画像规则建议 · ${opts.tableName}`
  await sendAiRequest({
    intent: 'quality.suggest',
    question: opts.fieldName
      ? `请基于表 ${opts.tableName} 字段 ${opts.fieldName} 的画像摘要生成可校验的质量规则草稿，说明阈值依据与不确定项。`
      : `请基于表 ${opts.tableName} 的字段画像摘要生成可校验的质量规则草稿，说明阈值依据与不确定项。`,
    params: {
      profileRef: opts.profileRef,
      fieldRef: opts.fieldName || ''
    },
    contextOverride: {
      kind: 'quality_profile',
      ref: `profile:${opts.profileRef}`,
      label
    }
  })
}

export async function applyQualityRuleDraftToDrawer(opts: {
  profileRef: string
  catalogVersion?: string
  draft: Record<string, any>
}) {
  if (!aiStore.qualityPageActive) {
    throw new Error('当前已离开数据质量页面，未应用的质量规则草稿已失效，请返回质量页面重新生成')
  }
  const token = await ensureAiSession()
  const epoch = generation
  if (!token || aiStore.domain !== 'quality') throw new Error('请从质量页面重新发起校验')
  const activeTarget: { mounted?: boolean; datasourceId?: number; tableName?: string } = {}
  window.dispatchEvent(new CustomEvent('omni:ai-query-quality-target', { detail: activeTarget }))
  if (!activeTarget.mounted) {
    throw new Error('当前页面不存在活动的质量规则表单，已阻止跨页应用质量草稿')
  }
  const validated = await validateQualityRuleDraft(token, {
    profileRef: opts.profileRef,
    currentDatasourceId: activeTarget.datasourceId,
    currentTableName: activeTarget.tableName,
    catalogVersion: opts.catalogVersion,
    draft: opts.draft
  })
  if (generation !== epoch || token !== aiStore.sessionToken) throw new Error('当前质量会话已变更')
  const applyDetail = {
    draft: {
      ...validated.normalizedDraft,
      fieldName: opts.draft.fieldName || ''
    },
    datasourceId: validated.datasourceId,
    tableName: validated.tableName,
    blockedReason: ''
  }
  window.dispatchEvent(new CustomEvent('omni:ai-apply-quality-rule-draft', { detail: applyDetail }))
  if (applyDetail.blockedReason) {
    throw new Error(applyDetail.blockedReason)
  }
}

// ==================== S4 离线 ETL 草稿与撤销 ====================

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

export function openEtlDraftFromCanvas(opts: { canvasId: string; taskName?: string }) {
  if (!aiStore.capabilities.enabled || !aiStore.capabilities.features.etlDraft) return
  activateDomain('etl', aiStore.owner)
  setAiContext({
    kind: 'etl',
    ref: opts.canvasId,
    label: `离线 ETL 草稿 · ${opts.taskName || '未命名流程'}`
  })
  aiStore.sidebarOpen = true
  void openAiSidebar()
}

export async function requestEtlDraftFromCanvas(question: string, bindings?: Record<string, any>) {
  if (!aiStore.etlCanvas.active || aiStore.etlCanvas.mode !== 'etl') {
    throw new Error('仅离线 ETL 画布支持 AI 草稿生成')
  }
  const snapHolder: {
    canvasId?: string
    mode?: string
    revision?: number
    dirty?: boolean
    dag?: any
  } = {}
  window.dispatchEvent(new CustomEvent('omni:ai-query-etl-snapshot', { detail: snapHolder }))
  if (!snapHolder.dag || snapHolder.mode !== 'etl') {
    throw new Error('无法获取当前离线 ETL 画布内存快照')
  }
  const baseRev = snapHolder.revision ?? aiStore.etlCanvas.revision
  await sendAiRequest({
    intent: 'etl.propose',
    question,
    params: {
      mode: 'etl',
      baseRevision: baseRev,
      dag: snapHolder.dag,
      bindings: bindings || {}
    },
    contextOverride: {
      kind: 'etl',
      ref: snapHolder.canvasId || aiStore.etlCanvas.canvasId,
      label: aiStore.currentContext.label || '离线 ETL 画布'
    }
  })
}

export async function confirmApplyEtlDraftToCanvas(draft: Record<string, any>): Promise<void> {
  if (!aiStore.etlCanvas.active || aiStore.etlCanvas.mode !== 'etl') {
    throw new Error('当前不在离线 ETL 画布，无法应用草稿')
  }
  if (draft.staleAfterReload) {
    throw new Error('页面刷新后旧草稿已失效，请重新生成草稿')
  }
  if (!draft.applyAllowed || !draft.proposedDag) {
    throw new Error('当前草稿未通过校验，禁止应用到画布')
  }
  const snapHolder: {
    canvasId?: string
    mode?: string
    revision?: number
    dirty?: boolean
    selectedNodeId?: string | null
    dag?: any
  } = {}
  window.dispatchEvent(new CustomEvent('omni:ai-query-etl-snapshot', { detail: snapHolder }))
  if (!snapHolder.dag || snapHolder.mode !== 'etl') {
    throw new Error('无法获取当前离线 ETL 画布快照')
  }
  const curRev = snapHolder.revision ?? aiStore.etlCanvas.revision
  const baseRev = Number(draft.baseRevision ?? -1)
  if (curRev !== baseRev || (draft.contextRef && snapHolder.canvasId && draft.contextRef !== snapHolder.canvasId)) {
    throw new Error('画布在草稿生成期间已被修改或已切换，旧草稿已失效，请重新生成')
  }
  // 应用前重新核对后端权限与最新快照摘要
  const epoch = generation
  const verified = await verifyEtlDraftApply({
    baseRevision: baseRev,
    currentRevision: curRev,
    expectedDigest: String(draft.snapshotDigest || ''),
    mode: 'etl',
    currentDag: snapHolder.dag
  })
  if (epoch !== generation || aiStore.domain !== 'etl' || aiStore.etlCanvas.canvasId !== snapHolder.canvasId || aiStore.etlCanvas.revision !== curRev) {
    throw new Error('校验期间画布或会话已变化，请重新生成')
  }
  if (!verified.allowed) {
    throw new Error(verified.reason || '画布基线已变化，拒绝应用旧草稿')
  }

  const beforeSnapshot = JSON.parse(JSON.stringify(snapHolder.dag))
  const beforeDirty = Boolean(snapHolder.dirty)
  const beforeSelectedNodeId = snapHolder.selectedNodeId ?? null

  const applyDetail = {
    proposedDag: JSON.parse(JSON.stringify(draft.proposedDag)),
    appliedRevision: 0,
    error: ''
  }
  window.dispatchEvent(new CustomEvent('omni:ai-apply-etl-draft', { detail: applyDetail }))
  if (applyDetail.error) {
    throw new Error(applyDetail.error)
  }

  aiStore.etlCanvas.lastUndoUnit = {
    undoId: `undo-${Date.now()}`,
    canvasId: snapHolder.canvasId || aiStore.etlCanvas.canvasId,
    appliedRevision: applyDetail.appliedRevision,
    beforeDirty,
    beforeSelectedNodeId,
    beforeSnapshot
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
