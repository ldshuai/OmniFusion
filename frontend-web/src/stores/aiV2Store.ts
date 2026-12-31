import { reactive, computed, watch } from 'vue'
import {
  cancelRun,
  createConversation,
  deleteConversation,
  exportConversation,
  getApprovals,
  getMessages,
  getConversationContextUsage,
  getPlan,
  listModels,
  revokeApprovalGrants,
  startRun,
  streamSse,
  submitApproval,
  updateConversation,
  type ApprovalDecisionInput,
  type ApprovalRequest,
  type ClarificationRequest,
  type ConversationItem,
  type GisJob,
  type ContextUsageBreakdown,
  type HumanInputResponse,
  type MessageItem,
  type ModelOption,
  type PlanDetail,
  type ResourceRef,
  type ThreadGrant,
  type ToolActivity,
} from '../api/aiV2'
import { account } from '../api/session'
import type { InputPayload } from '../api/aiInbox'
import { requestUuid } from '../assistant/chat/panelActions'
import { getActivePageDescriptor } from '../assistant/PageRegistry'
import {
  aiProjectState,
  findConversationInProjects,
  loadProjectConversations,
  loadProjects,
  resetProjectState,
} from './aiProjectStore'

import http from '../api/http'
export interface DraftAttachment {
  fileRef: string
  resourceRef: string
  name?: string
}

const emptyHistory = {
  runPlanId: undefined as string | null | undefined,
  planError: '',
  loadingPlan: false,
  historyError: '',
  hasOlder: false,
  loadingOlder: false,
  olderError: '',
}
export const aiV2State = reactive({
  ...emptyHistory,
  conversations: [] as ConversationItem[],
  loadingList: false,
  searchText: '',
  showArchived: false,
  models: [] as ModelOption[],
  selectedModel: undefined as string | undefined,

  activeId: '',
  messages: [] as MessageItem[],
  jobs: {} as Record<string, GisJob>,
  activities: [] as ToolActivity[],
  activePlan: null as PlanDetail | null,
  pendingClarification: null as ClarificationRequest | null,
  pendingApproval: null as ApprovalRequest | null,
  threadGrants: [] as ThreadGrant[],
  loadingGrants: false,
  revokingGrants: false,
  submittingApproval: false,
  approvalMode: ((typeof localStorage !== 'undefined' && localStorage.getItem('omni_ai_approval_mode') === 'ask')
    ? 'ask'
    : 'auto') as 'auto' | 'ask',
  contextUsage: null as ContextUsageBreakdown | null,
  loadingContextUsage: false,

  runId: '',
  runState: 'idle' as 'idle' | 'running' | 'waiting_approval' | 'failed',
  lastSeqByRun: {} as Record<string, number>,
  connectionNotice: '',

  draftText: '',
  draftFiles: [] as DraftAttachment[],
  initialized: false,
  cursor: '',
  loadingHistory: false,
  sending: false,
  inboxRevision: undefined as number | undefined,
  pageEnabled: true,
  tools: [] as { name: string; skill: string; description: string; kind: string }[],
  withoutMemory: false,
  refs: [] as ResourceRef[],
  skill: '',
  regenerate: false,
  pendingProjectId: '' as string,
})

export const activeConversation = computed(
  () =>
    aiV2State.conversations.find((c) => c.id === aiV2State.activeId) ||
    findConversationInProjects(aiV2State.activeId) ||
    null,
)

const drafts = new Map<string, any>()
let historyVersion = 0
let listVersion = 0
function switchDraft(id: string) {
  const s = aiV2State
  if (s.activeId === id) return
  drafts.set(s.activeId, {
    draftText: s.draftText,
    draftFiles: s.draftFiles,
    refs: s.refs,
    skill: s.skill,
    regenerate: s.regenerate,
  })
  Object.assign(s, drafts.get(id) ?? { draftText: '', draftFiles: [], refs: [], skill: '', regenerate: false })
  s.inboxRevision = undefined
  s.activeId = id
}
export function blankChat() {
  stopJobFeed()
  stopV2Sse()
  beginPlanRequest(false)
  historyVersion++
  switchDraft('')
  Object.assign(aiV2State, {
    ...emptyHistory,
    messages: [],
    activities: [],
    activePlan: null,
    pendingClarification: null,
    pendingApproval: null,
    threadGrants: [],
    submittingApproval: false,
    contextUsage: null,
    loadingContextUsage: false,
    runId: '',
    runState: 'idle',
    connectionNotice: '',
    loadingHistory: false,
  })
}
let sseAbort: AbortController | null = null
let reconnectTimer: number | undefined
let reconnectAttempts = 0
const MAX_RECONNECT_ATTEMPTS = 3

export function stopV2Sse() {
  if (reconnectTimer) {
    window.clearTimeout(reconnectTimer)
    reconnectTimer = undefined
  }
  if (sseAbort) {
    sseAbort.abort()
    sseAbort = null
  }
}

export function resetAllV2State() {
  stopJobFeed()
  stopV2Sse()
  drafts.clear()
  beginPlanRequest(false)
  historyVersion++
  listVersion++
  Object.assign(aiV2State, {
    ...emptyHistory,
    refs: [],
    skill: '',
    regenerate: false,
    withoutMemory: false,
    pageEnabled: true,
    tools: [],
    models: [],
    selectedModel: undefined,
    showArchived: false,
    searchText: '',
    cursor: '',
    loadingHistory: false,
  })
  aiV2State.conversations = []
  aiV2State.inboxRevision = undefined
  aiV2State.activeId = ''
  aiV2State.messages = []
  aiV2State.activities = []
  aiV2State.activePlan = null
  aiV2State.pendingClarification = null
  aiV2State.pendingApproval = null
  aiV2State.threadGrants = []
  aiV2State.submittingApproval = false
  aiV2State.runId = ''
  aiV2State.runState = 'idle'
  aiV2State.lastSeqByRun = {}
  aiV2State.connectionNotice = ''
  aiV2State.draftText = ''
  aiV2State.draftFiles = []
  aiV2State.pendingProjectId = ''
  aiV2State.initialized = false
  resetProjectState()
}

export async function loadModelsAndConversations() {
  if (!account.value) {
    aiV2State.conversations = []
    aiV2State.models = []
    return
  }
  const v = ++listVersion
  aiV2State.loadingList = true
  try {
    const [models, tools, page] = await Promise.all([
      aiV2State.initialized && aiV2State.models.length ? aiV2State.models : listModels().catch(() => []),
      aiV2State.tools.length ? aiV2State.tools : http.get('/ai/v2/tools').catch(() => []),
      conversationPage(''),
      aiProjectState.projects.length ? Promise.resolve() : loadProjects().catch(() => {}),
    ])
    if (v !== listVersion) return
    aiV2State.models = models
    aiV2State.tools = tools as any
    aiV2State.selectedModel ||= (models.find((m) => m.isDefault) || models[0])?.modelId
    aiV2State.conversations = page.items
    aiV2State.cursor = page.nextCursor
    aiV2State.initialized = true
  } finally {
    if (v === listVersion) aiV2State.loadingList = false
  }
}

function conversationPage(cursor: string): Promise<any> {
  const q = aiV2State.searchText.trim()
  return http.get('/ai/v2/conversations', {
    params: {
      query: q,
      archived: aiV2State.showArchived,
      unassignedOnly: !q && !aiV2State.showArchived ? true : undefined,
      cursor,
      limit: 30,
    },
  })
}
export async function moreChats() {
  const v = listVersion,
    c = aiV2State.cursor
  if (!c || aiV2State.loadingList) return
  aiV2State.loadingList = true
  try {
    const page = await conversationPage(c)
    if (v === listVersion) {
      aiV2State.conversations.push(
        ...page.items.filter((x: any) => !aiV2State.conversations.some((y) => y.id === x.id)),
      )
      aiV2State.cursor = page.nextCursor
    }
  } finally {
    if (v === listVersion) aiV2State.loadingList = false
  }
}
export async function ensureActiveConversationRestored() {
  if (!account.value) return
  if (!aiV2State.initialized) {
    await loadModelsAndConversations()
  }
  if (aiV2State.activeId) {
    return
  }
  try {
    const saved = sessionStorage.getItem(activeStorageKey())
    if (saved && !aiV2State.activeId) {
      await selectV2Conversation(saved)
    }
  } catch {
    // ignore storage errors
  }
}

const historyPageSize = 100
type Snapshot = Awaited<ReturnType<typeof getMessages>>
let planRequest = 0

function beginPlanRequest(loading = true) {
  aiV2State.loadingPlan = loading
  return ++planRequest
}

// Pages before the initial snapshot contribute messages only. Never restore
// an old run, job cursor or plan while the user is reading older history.
export async function loadOlderMessages() {
  const s = aiV2State
  const version = historyVersion
  const before = s.messages[0]?.ordinal
  if (!before || !s.hasOlder || s.loadingOlder || s.loadingHistory) return
  s.loadingOlder = true
  s.olderError = ''
  try {
    const { items } = await getMessages(s.activeId, before, historyPageSize)
    if (version !== historyVersion) return
    const seen = new Set(s.messages.map(m => m.id))
    const older = items.filter(m => {
      if (seen.has(m.id) || m.ordinal >= before) return false
      seen.add(m.id)
      return true
    })
    s.messages.unshift(...older)
    s.hasOlder = items.length === historyPageSize && older.length > 0
  } catch {
    if (version === historyVersion) s.olderError = '加载更早消息失败，请重试'
  } finally {
    if (version === historyVersion) s.loadingOlder = false
  }
}

export function syncVerifiedPlan(snapshot: Snapshot) {
  return resolvePlan(snapshot, beginPlanRequest())
}

async function resolvePlan(snapshot: Snapshot, request: number) {
  const s = aiV2State
  const binding = snapshot.activeRun?.planId
  s.runPlanId = binding
  s.planError = ''
  const id = binding || snapshot.plan?.id
  if (s.activePlan?.id !== id) s.activePlan = null
  try {
    if (!id) return
    let plan = snapshot.plan
    if (plan?.id !== id || typeof plan.canContinue !== 'boolean') {
      if (plan?.id === id && (!s.activePlan || s.activePlan.revision <= plan.revision)) s.activePlan = plan
      plan = await getPlan(id)
    }
    if (request !== planRequest) return
    if (plan.id !== id) throw new Error('计划不匹配')
    if (!s.activePlan || s.activePlan.revision <= plan.revision) s.activePlan = plan
  } catch {
    if (request === planRequest) s.planError = '无法读取计划，请刷新'
  } finally {
    if (request === planRequest) s.loadingPlan = false
  }
}

export async function refreshRunPlan() {
  const s = aiV2State
  if (!s.activeId || s.loadingHistory || s.sending) return
  const request = beginPlanRequest()
  try {
    const snapshot = await getMessages(s.activeId, undefined, 1)
    if (request !== planRequest) return
    if ((snapshot.activeRun?.runId || '') !== (s.runState === 'running' ? s.runId : '')) {
      await reloadRun()
      return
    }
    await resolvePlan(snapshot, request)
  } catch {
    if (request === planRequest) {
      s.planError = '无法读取计划，请刷新'
      s.loadingPlan = false
    }
  }
}

export async function selectV2Conversation(id: string) {
  stopJobFeed()
  stopV2Sse()
  beginPlanRequest(false)
  const version = ++historyVersion
  switchDraft(id)
  Object.assign(aiV2State, { ...emptyHistory, messages: [], runId: '', runState: 'idle', loadingHistory: true, contextUsage: null })
  aiV2State.activities = []
  aiV2State.activePlan = null
  aiV2State.pendingClarification = null
  aiV2State.pendingApproval = null
  aiV2State.threadGrants = []
  aiV2State.submittingApproval = false
  aiV2State.connectionNotice = ''

  const matched =
    aiV2State.conversations.find((c) => c.id === id) || findConversationInProjects(id)
  if (matched?.modelId) {
    aiV2State.selectedModel = matched.modelId
  }

  let res: Snapshot
  try {
    res = await getMessages(id, undefined, historyPageSize)
  } catch {
    if (version === historyVersion) aiV2State.historyError = '无法读取会话，请重试'
    return
  } finally {
    if (version === historyVersion) aiV2State.loadingHistory = false
  }
  if (version !== historyVersion) return
  aiV2State.inboxRevision = res.inboxRevision
  aiV2State.messages = res.items || []
  aiV2State.pendingClarification = res.pendingClarification ?? null
  aiV2State.pendingApproval = res.pendingApproval ?? null
  if (res.jobCursor != null) startJobFeed(id, res.jobCursor, res.jobs || [])

  aiV2State.hasOlder = res.items.length === historyPageSize
  void syncVerifiedPlan(res)
  void refreshV2ContextUsage(id)
  void refreshV2Approvals(id)
  restoreRun(res)
}

function restoreRun(res: Snapshot) {
  stopV2Sse()
  reconnectAttempts = 0
  if (res.activeRun?.state === 'running' || res.activeRun?.state === 'waiting_approval') {
    aiV2State.connectionNotice = ''
    const activeRunId = res.activeRun.runId
    const lastSeq = Number(res.activeRun.lastSeq || 0)
    aiV2State.runId = activeRunId
    aiV2State.runState = res.activeRun.state === 'waiting_approval' ? 'waiting_approval' : 'running'
    aiV2State.lastSeqByRun[activeRunId] = lastSeq
    aiV2State.pendingApproval = res.activeRun.state === 'waiting_approval' ? (res.pendingApproval ?? null) : null
    // 保证续传流式增量有可追加的助手消息占位
    const lastMsg = aiV2State.messages[aiV2State.messages.length - 1]
    if (!lastMsg || lastMsg.role !== 'assistant' || Object.values(aiV2State.jobs).some(j => j.resumeRunId === activeRunId)) {
      aiV2State.messages.push({
        id: 'resume-' + activeRunId,
        ordinal: Number(aiV2State.messages[aiV2State.messages.length - 1]?.ordinal || 0) + 1,
        role: 'assistant',
        body: res.activeRun.partialBody || '',
      })
    }
    if (aiV2State.runState === 'running') {
      subscribeV2Run(activeRunId, lastSeq)
    }
  } else {
    aiV2State.runId = ''
    aiV2State.runState = 'idle'
    aiV2State.pendingApproval = null
  }
}

type Admission = (payload: InputPayload & { clientMessageId: string }, clearDraft: () => void) => Promise<boolean>

let draftVersion = 0
watch(() => [aiV2State.draftText, aiV2State.draftFiles, aiV2State.refs, aiV2State.skill, aiV2State.regenerate],
  () => { draftVersion++ }, { deep: true, flush: 'sync' })

export async function sendV2Message(
  explicitText?: string,
  projectId?: string | null,
  admit?: Admission,
  humanInputResponse?: HumanInputResponse,
): Promise<boolean> {
  const s = aiV2State
  if (s.sending || s.loadingHistory) return false
  s.sending = true
  try {
    return await submit(explicitText, projectId, admit, humanInputResponse)
  } finally {
    s.sending = false
  }
}
async function submit(
  explicitText?: string,
  explicitProjectId?: string | null,
  admit?: Admission,
  humanInputResponse?: HumanInputResponse,
): Promise<boolean> {
  const text = (explicitText ?? aiV2State.draftText).trim()
  if (!text || (!admit && (aiV2State.runState === 'running' || aiV2State.runState === 'waiting_approval'))) return false

  const before = historyVersion
  const version = draftVersion
  const draft = aiV2State.draftText
  const attachments = explicitText === undefined ? [...aiV2State.draftFiles] : []
  const refs = explicitText === undefined ? [...aiV2State.refs] : []
  const skill = explicitText === undefined ? aiV2State.skill : ''
  const targetProjectId = explicitProjectId !== undefined ? explicitProjectId : aiV2State.pendingProjectId || null
  if (!aiV2State.activeId) {
    let created: ConversationItem
    try {
      created = await createConversation(text.slice(0, 28), aiV2State.selectedModel || undefined, targetProjectId)
    } catch (err: any) {
      if (before !== historyVersion) return false
      const detail = err?.response?.data?.message || err?.message || ''
      aiV2State.connectionNotice = detail
        ? `${detail}，当前输入已保留。`
        : '创建会话失败，当前输入已保留。请检查项目状态或网络连接后重试。'
      return false
    }
    if (before !== historyVersion) return false
    drafts.delete('')
    aiV2State.pendingProjectId = ''
    aiV2State.connectionNotice = ''
    if (created.projectId) {
      const list = aiProjectState.projectConversations[created.projectId] || []
      aiProjectState.projectConversations[created.projectId] = [created, ...list.filter((c) => c.id !== created.id)]
      if (!aiProjectState.expandedProjectIds.includes(created.projectId)) {
        aiProjectState.expandedProjectIds.push(created.projectId)
      }
    } else {
      aiV2State.conversations.unshift(created)
    }
    aiV2State.activeId = created.id
    if (aiV2State.tools.some(t => t.name === 'sandbox_job_status')) startJobFeed(created.id, 0, [])
    if (created.modelId) aiV2State.selectedModel = created.modelId
  }

  const clientMessageId = requestUuid()
  const id = aiV2State.activeId
  const payload = {
    clientMessageId,
    text: [skill ? '请使用技能 ' + skill + '。' : '', text].filter(Boolean).join('\n'),
    regenerate: humanInputResponse ? false : aiV2State.regenerate,
    page: {
      ...(aiV2State.pageEnabled ? getActivePageDescriptor() : {}),
      withoutMemory: aiV2State.withoutMemory,
    },
    fileRefs: attachments.map((f) => f.fileRef),
    resourceRefs: refs,
    modelId: aiV2State.selectedModel || undefined,
    approvalMode: aiV2State.approvalMode,
    ...(humanInputResponse ? { humanInputResponse } : {}),
  }
  if (admit) {
    return admit(payload, () => {
      if (id === aiV2State.activeId && before === historyVersion) {
        aiV2State.pendingClarification = null
      }
      if (explicitText !== undefined || version !== draftVersion || before !== historyVersion || id !== aiV2State.activeId) return
      aiV2State.draftText = ''
      aiV2State.draftFiles.splice(0)
      aiV2State.refs = []
      aiV2State.skill = ''
      aiV2State.regenerate = false
    })
  }
  const previousClarification = aiV2State.pendingClarification
  aiV2State.pendingClarification = null
  const userMsg: MessageItem = {
    id: clientMessageId,
    ordinal: Number(aiV2State.messages[aiV2State.messages.length - 1]?.ordinal || 0) + 1,
    role: 'user',
    pending: true,
    body: text,
    artifacts: [
      ...attachments.map((a) => ({ kind: 'attachment', ...a })),
      ...refs.map((r) => ({ kind: 'resource_ref', resourceType: r.kind, id: r.id, label: r.label, parentId: r.parentId })),
    ],
  }
  const assistantMsg: MessageItem = {
    id: 'a-' + clientMessageId,
    ordinal: userMsg.ordinal + 1,
    role: 'assistant',
    body: '',
  }
  aiV2State.runId = ''
  beginPlanRequest(false)
  aiV2State.runPlanId = undefined
  aiV2State.messages.push(userMsg, assistantMsg)

  aiV2State.activities = []
  aiV2State.connectionNotice = ''
  aiV2State.runState = 'running'

  try {
    const handle = await startRun(aiV2State.activeId, payload)
    if (before !== historyVersion || id !== aiV2State.activeId) return true
    const submitted = aiV2State.messages.find(m => m.id === clientMessageId)
    if (submitted) submitted.pending = false
    if (explicitText === undefined) {
      if (aiV2State.draftText === draft) aiV2State.draftText = ''
      // An upload started during submission still points at this draft array.
      for (let i = aiV2State.draftFiles.length - 1; i >= 0; i--) {
        if (attachments.includes(aiV2State.draftFiles[i])) aiV2State.draftFiles.splice(i, 1)
      }
      aiV2State.refs = aiV2State.refs.filter(r => !refs.includes(r))
      if (aiV2State.skill === skill) aiV2State.skill = ''
      aiV2State.regenerate = false
    }
    aiV2State.runId = handle.runId
    // 每次新运行按 runId 独立从 0 计数，彻底避免第 2 轮事件被上一轮 lastSeq 过滤
    aiV2State.lastSeqByRun[handle.runId] = 0
    reconnectAttempts = 0
    subscribeV2Run(handle.runId, 0)
    return true
  } catch (err: any) {
    if (before !== historyVersion) return false
    aiV2State.runState = 'failed'
    aiV2State.pendingClarification = previousClarification
    aiV2State.messages.splice(-2)
    const status = err.response?.status
    const reason = err.response?.data?.message
    let action = '请检查连接后重试。'
    if (attachments.length && status === 410) {
      action = '附件引用已过期，请移除后重新上传或选择文件。'
    } else if (status === 403) {
      action = attachments.length && typeof reason === 'string' && reason.includes('附件')
        ? '附件不存在或无权使用，请移除后重新选择。'
        : '当前账号没有执行此操作的权限。'
    }
    aiV2State.connectionNotice = '发送失败，输入已保留。' + action
    return false
  }
}

// A continuation is already committed when the snapshot request starts.
// Keep loaded history and use the returned run handle if the snapshot fails.
export async function reloadRun(continued?: { runId: string; planId: string }) {
  const s = aiV2State
  const run = s.runId
  const id = s.activeId
  const request = beginPlanRequest()
  const refreshRunning = s.runState === 'running'
  if (!refreshRunning) s.runPlanId = undefined
  const result = await getMessages(id).catch(() => null)
  if (request !== planRequest || s.runId !== run) return
  if (!result) {
    s.loadingPlan = false
    if (s.activePlan || s.runPlanId) s.planError = '计划状态未同步，请刷新'
    if (continued?.runId) {
      s.connectionNotice = ''
      s.runPlanId = continued.planId
      s.runId = continued.runId
      s.runState = 'running'
      s.activities = []
      s.messages.push({
        id: 'resume-' + continued.runId,
        ordinal: (s.messages[s.messages.length - 1]?.ordinal || 0) + 1,
        role: 'assistant',
        body: '',
      })
      reconnectAttempts = 0
      subscribeV2Run(continued.runId, 0)
    }
    return
  }
  s.inboxRevision = result.inboxRevision
  const first = result.items[0]?.ordinal ?? 1
  s.messages = [...s.messages.filter((m) => m.ordinal < first), ...result.items]
  s.activities = []
  s.pendingClarification = result.pendingClarification ?? null
  s.pendingApproval = result.pendingApproval ?? null
  if (result.activeRun || refreshRunning) restoreRun(result)
  void refreshV2ContextUsage(id)
  void refreshV2Approvals(id)
  void loadModelsAndConversations()
  await resolvePlan(result, request)
}

export async function refreshV2Approvals(convId?: string) {
  const id = convId || aiV2State.activeId
  if (!id) {
    aiV2State.threadGrants = []
    return
  }
  aiV2State.loadingGrants = true
  try {
    const res = await getApprovals(id)
    if (aiV2State.activeId === id) {
      aiV2State.threadGrants = Array.isArray(res?.grants) ? res.grants : []
    }
  } catch {
    // 网关离线或暂不可达时保持现有列表
  } finally {
    if (aiV2State.activeId === id) aiV2State.loadingGrants = false
  }
}

export async function revokeV2ApprovalGrants(convId?: string): Promise<boolean> {
  const id = convId || aiV2State.activeId
  if (!id || aiV2State.revokingGrants) return false
  aiV2State.revokingGrants = true
  try {
    await revokeApprovalGrants(id)
    if (aiV2State.activeId === id) {
      aiV2State.threadGrants = []
    }
    return true
  } finally {
    aiV2State.revokingGrants = false
  }
}

export function setV2ApprovalMode(mode: 'auto' | 'ask') {
  aiV2State.approvalMode = mode
  try {
    localStorage.setItem('omni_ai_approval_mode', mode)
  } catch {
    // ignore storage errors
  }
}

export async function refreshV2ContextUsage(convId?: string) {
  const id = convId || aiV2State.activeId
  if (!id) {
    aiV2State.contextUsage = null
    return
  }
  aiV2State.loadingContextUsage = true
  try {
    const bd = await getConversationContextUsage(id)
    if (aiV2State.activeId === id) {
      aiV2State.contextUsage = bd
    }
  } catch {
    // 网关不可达或尚无快照时静默保持空态
  } finally {
    if (aiV2State.activeId === id) {
      aiV2State.loadingContextUsage = false
    }
  }
}
export async function stopV2Run(target: string) {
  const s = aiV2State
  const version = historyVersion
  const current = () =>
    version === historyVersion && target === s.runId && (s.runState === 'running' || s.runState === 'waiting_approval')
  if (!target || !current()) return
  const wasWaitingApproval = s.runState === 'waiting_approval'
  stopV2Sse()
  try {
    const result = await cancelRun(target)
    if (!current()) return
    if (result.runId !== target || !['done', 'failed', 'cancelled'].includes(result.state)) throw new Error('运行状态尚未确认')
    s.runState = 'idle'
    s.pendingApproval = null
    s.connectionNotice = result.state === 'cancelled' ? (wasWaitingApproval ? '已取消待审批操作' : '已停止生成') : '本轮运行已结束'
    await reloadRun()
  } catch (error) {
    if (current()) {
      s.connectionNotice = wasWaitingApproval ? '未能确认取消结果，请刷新会话核实' : '未能确认停止结果，正在恢复连接'
      if (!wasWaitingApproval) subscribeV2Run(target, s.lastSeqByRun[target] || 0)
      throw error
    }
  }
}

export async function submitV2Approval(requestId: string, responses: ApprovalDecisionInput[]): Promise<boolean> {
  const s = aiV2State
  if (s.submittingApproval || !s.runId || s.runState !== 'waiting_approval') return false
  const targetRunId = s.runId
  const version = historyVersion
  s.submittingApproval = true
  s.connectionNotice = ''
  try {
    await submitApproval(targetRunId, requestId, responses)
    if (version !== historyVersion || s.runId !== targetRunId) return true
    s.pendingApproval = null
    s.runState = 'running'
    reconnectAttempts = 0
    subscribeV2Run(targetRunId, s.lastSeqByRun[targetRunId] ?? 0)
    return true
  } catch (err: any) {
    if (version !== historyVersion) return false
    const msg = err?.response?.data?.message || err?.message || '提交审批决策失败，请刷新会话核实'
    s.connectionNotice = msg
    return false
  } finally {
    if (version === historyVersion) s.submittingApproval = false
  }
}

export function subscribeV2Run(targetRunId: string, afterSeq: number) {
  stopV2Sse()
  const controller = new AbortController()
  sseAbort = controller
  if (aiV2State.lastSeqByRun[targetRunId] === undefined || afterSeq === 0) {
    aiV2State.lastSeqByRun[targetRunId] = afterSeq
  }

  void streamSse(`/api/ai/v2/runs/${encodeURIComponent(targetRunId)}/events`, {
    lastEventId: aiV2State.lastSeqByRun[targetRunId],
    signal: controller.signal,
    onEvent: (evt) => {
      // 只处理当前活动 run 的事件
      if (controller.signal.aborted || targetRunId !== aiV2State.runId) return
      const seqNum = Number(evt.id || evt.data?.seq || 0)
      if (seqNum > 0) {
        const prev = aiV2State.lastSeqByRun[targetRunId] ?? 0
        if (seqNum <= prev) return
        aiV2State.lastSeqByRun[targetRunId] = seqNum
      }
      reconnectAttempts = 0
      aiV2State.connectionNotice = ''

      if (evt.event === 'text.delta') {
        let last = aiV2State.messages[aiV2State.messages.length - 1]
        if (!last || last.role !== 'assistant') {
          last = {
            id: 'stream-' + targetRunId,
            ordinal: Number(aiV2State.messages[aiV2State.messages.length - 1]?.ordinal || 0) + 1,
            role: 'assistant',
            body: '',
          }
          aiV2State.messages.push(last)
        }
        last.body += String(evt.data?.delta || '')
      } else if (evt.event === 'tool.started') {
        aiV2State.activities.push({
          id: `${evt.data?.tool || 'tool'}-${seqNum}`,
          tool: String(evt.data?.tool || 'tool'),
          status: 'running',
          expanded: false,
        })
      } else if (evt.event === 'tool.result') {
        const toolName = String(evt.data?.tool || '')
        const existing = [...aiV2State.activities]
          .reverse()
          .find((a) => a.tool === toolName && a.status === 'running')
        const st = (evt.data?.status || 'ok') as ToolActivity['status']
        if (existing) {
          existing.status = st
          existing.data = evt.data?.data
          existing.operationId = evt.data?.operationId
          existing.summary = JSON.stringify(evt.data?.data ?? evt.data?.error ?? {}, null, 2)
        } else {
          aiV2State.activities.push({
            id: `${toolName}-${seqNum}`,
            tool: toolName,
            data: evt.data?.data,
            status: st,
            operationId: evt.data?.operationId,
            summary: JSON.stringify(evt.data?.data ?? evt.data?.error ?? {}, null, 2),
          })
        }
        // A plan returned by a tool can be historical. Only the run snapshot
        // establishes which plan, if any, is bound to this run.
        if (/^(omni_platform_)?plan_/.test(toolName)) void refreshRunPlan()
      } else if (evt.event === 'plan.step') {
        // Step keys are local to a plan. Never apply this event to a historical plan.
        const plan = aiV2State.activePlan
        if (plan && aiV2State.runPlanId === plan.id && (!evt.data?.planId || evt.data.planId === plan.id)) {
          const step = plan.steps.find(item => item.stepKey === evt.data?.stepId || item.id === evt.data?.stepId)
          if (step && evt.data.status) {
            step.state = String(evt.data.status)
            if (evt.data.data?.instanceRef) step.instanceRef = String(evt.data.data.instanceRef)
          }
        }
        void refreshRunPlan()
      } else if (evt.event === 'approval.required') {
        if (evt.data && typeof evt.data === 'object' && evt.data.kind === 'hitl_approval') {
          aiV2State.pendingApproval = evt.data as ApprovalRequest
        }
      } else if (evt.event === 'approval.resolved') {
        aiV2State.pendingApproval = null
      } else if (evt.event === 'run.waiting_approval') {
        aiV2State.runState = 'waiting_approval'
        stopV2Sse()
      } else if (evt.event === 'clarification.required') {
        if (evt.data && typeof evt.data === 'object' && evt.data.kind === 'human_input_request') {
          aiV2State.pendingClarification = evt.data as ClarificationRequest
        }
      } else if (evt.event === 'artifact') {
        const last = aiV2State.messages[aiV2State.messages.length - 1]
        if (last && last.role === 'assistant') {
          if (!Array.isArray(last.artifacts)) last.artifacts = []
          if (!evt.data.artifactId || !last.artifacts.some(a => a.artifactId === evt.data.artifactId))
            last.artifacts.push(evt.data)
        }
      } else if (evt.event === 'sql.result') {
        const last = aiV2State.messages[aiV2State.messages.length - 1]
        if (last && last.role === 'assistant') {
          if (!Array.isArray(last.sqlResults)) last.sqlResults = []
          if (!evt.data?.snapshotId || !last.sqlResults.some(r => r.snapshotId === evt.data.snapshotId))
            last.sqlResults.push(evt.data)
        }
      } else if (evt.event === 'run.done') {
        aiV2State.runState = 'idle'
        aiV2State.pendingApproval = null
        stopV2Sse()
        void reloadRun()
      } else if (evt.event === 'run.failed') {
        const cancelled = evt.data?.state === 'cancelled'
        aiV2State.runState = cancelled ? 'idle' : 'failed'
        aiV2State.pendingApproval = null
        aiV2State.connectionNotice = String(evt.data?.message || (cancelled ? '已停止生成' : '运行失败'))
        stopV2Sse()
        void reloadRun()
      }
    },
  }).catch((err: any) => {
    if (controller.signal.aborted) return
    if (err?.message === 'SSE_EXPIRED') {
      aiV2State.connectionNotice = '事件窗口已过期，正在刷新会话快照'
      if (aiV2State.activeId) void selectV2Conversation(aiV2State.activeId)
      return
    }
    // 断线自动按 Last-Event-ID 重连，不重新发起新生成（P04-03）
    if (
      aiV2State.runState === 'running' &&
      aiV2State.runId === targetRunId &&
      reconnectAttempts < MAX_RECONNECT_ATTEMPTS
    ) {
      reconnectAttempts++
      aiV2State.connectionNotice = `连接中断，正在按序号恢复（第 ${reconnectAttempts} 次）…`
      const resumeSeq = aiV2State.lastSeqByRun[targetRunId] ?? 0
      reconnectTimer = window.setTimeout(() => {
        if (aiV2State.runState === 'running' && aiV2State.runId === targetRunId) {
          subscribeV2Run(targetRunId, resumeSeq)
        }
      }, 1000 * reconnectAttempts)
    } else {
      aiV2State.connectionNotice = '流连接中断，请切换或刷新会话以恢复进度'
      aiV2State.runState = 'idle'
    }
  })
}

export async function updateV2ConversationMeta(
  id: string,
  patch: Partial<Pick<ConversationItem, 'title' | 'pinned' | 'archived' | 'modelId'>> & { revision?: number },
) {
  const updated = await updateConversation(id, patch)
  const target = aiV2State.conversations.find((c) => c.id === id) || findConversationInProjects(id)
  if (target) Object.assign(target, updated)
  return updated
}

export async function deleteV2ConversationById(id: string) {
  const existing = aiV2State.conversations.find((c) => c.id === id) || findConversationInProjects(id)
  const prevProjectId = existing?.projectId
  await deleteConversation(id)
  if (aiV2State.activeId === id) {
    blankChat()
    drafts.delete(id)
    aiV2State.messages = []
    aiV2State.activities = []
    aiV2State.activePlan = null
    aiV2State.runId = ''
    aiV2State.runState = 'idle'
  }
  await loadModelsAndConversations()
  if (prevProjectId) {
    await loadProjectConversations(prevProjectId)
  }
}

export async function exportV2ConversationFile(format: 'md' | 'json', convId = aiV2State.activeId) {
  if (!convId) return
  const res = await exportConversation(convId, format)
  const content = format === 'md' ? res.content : JSON.stringify(res, null, 2)
  const blob = new Blob([content], { type: format === 'md' ? 'text/markdown;charset=utf-8' : 'application/json' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = res.filename || `conversation.${format}`
  a.click()
  URL.revokeObjectURL(url)
}

function activeStorageKey() {
  return account.value?.roles.includes('WORKSPACE')
    ? 'omni_ai_workspace_' + account.value.id
    : 'omni_ai_active_conv'
}
watch(
  () => aiV2State.activeId,
  (val) => {
    try {
      if (val) sessionStorage.setItem(activeStorageKey(), val)
      else sessionStorage.removeItem(activeStorageKey())
    } catch {
      // ignore
    }
  },
)

// 换号或登出时彻底清空本地会话、草稿与活动引用（P04-T2）
watch(
  () => account.value?.id,
  () => {
    resetAllV2State()
    if (account.value) {
      void loadModelsAndConversations()
    }
  },
)

// Job notifications outlive the run that submitted the computation.
let feed: AbortController | undefined
function stopJobFeed() {
  feed?.abort()
  feed = undefined
  aiV2State.jobs = {}
}

function startJobFeed(id: string, cursor: number, jobs: GisJob[]) {
  stopJobFeed()
  const state = aiV2State
  const controller = new AbortController()
  feed = controller
  const active = () => !controller.signal.aborted && state.activeId === id
  for (const job of jobs) state.jobs[job.jobId] = job

  async function listen() {
    let backoff = 1000
    while (active()) {
      try {
        await streamSse(`/api/ai/v2/conversations/${encodeURIComponent(id)}/job-events`, {
          lastEventId: cursor,
          signal: controller.signal,
          onEvent(evt) {
            if (!active()) return
            if (evt.event === 'gis.reset') throw new Error('SSE_EXPIRED')
            const seq = Number(evt.id)
            if (!evt.data?.jobId || !Number.isSafeInteger(seq) || seq <= cursor) return
            cursor = seq
            backoff = 1000
            const job: GisJob = evt.data
            state.jobs[job.jobId] = job
            if (evt.event === 'gis.job.resumed' && job.resumeRunId && state.runState !== 'running') {
              beginPlanRequest(false)
              state.runPlanId = undefined
              state.runId = job.resumeRunId
              state.runState = 'running'
              state.activities = []
              state.messages.push({
                id: 'resume-' + job.resumeRunId,
                ordinal: Number(state.messages[state.messages.length - 1]?.ordinal || 0) + 1,
                role: 'assistant', body: '',
              })
              reconnectAttempts = 0
              subscribeV2Run(job.resumeRunId, 0)
            }
            if (evt.event === 'gis.job.delivered' && state.runState !== 'running')
              void reloadRun()
          },
        })
      } catch (e: any) {
        if (!active()) return
        if (e.message === 'SSE_EXPIRED') {
          void selectV2Conversation(id)
          return
        }
        if (/SSE_HTTP_(401|403|404)/.test(e.message)) {
          stopJobFeed()
          return
        }
      }
      if (!active()) return
      await new Promise(resolve => window.setTimeout(resolve, backoff))
      backoff = Math.min(15000, backoff * 2)
    }
  }
  void listen()
}
