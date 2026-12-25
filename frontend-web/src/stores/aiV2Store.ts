import { reactive, computed, watch } from 'vue'
import {
  cancelRun,
  createConversation,
  deleteConversation,
  exportConversation,
  getMessages,
  getConversationContextUsage,
  getPlan,
  listModels,
  startRun,
  streamSse,
  updateConversation,
  type ConversationItem,
  type GisJob,
  type ContextUsageBreakdown,
  type MessageItem,
  type ModelOption,
  type PlanDetail,
  type ResourceRef,
  type ToolActivity,
} from '../api/aiV2'
import { account } from '../api/session'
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

export const aiV2State = reactive({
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
  contextUsage: null as ContextUsageBreakdown | null,
  loadingContextUsage: false,

  runId: '',
  runState: 'idle' as 'idle' | 'running' | 'failed',
  lastSeqByRun: {} as Record<string, number>,
  connectionNotice: '',

  draftText: '',
  draftFiles: [] as DraftAttachment[],
  initialized: false,
  cursor: '',
  loadingHistory: false,
  sending: false,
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
  s.activeId = id
}
export function blankChat() {
  stopJobFeed()
  stopV2Sse()
  historyVersion++
  switchDraft('')
  Object.assign(aiV2State, {
    messages: [],
    activities: [],
    activePlan: null,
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
  historyVersion++
  listVersion++
  Object.assign(aiV2State, {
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
  aiV2State.activeId = ''
  aiV2State.messages = []
  aiV2State.activities = []
  aiV2State.activePlan = null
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

export async function selectV2Conversation(id: string) {
  stopJobFeed()
  stopV2Sse()
  const version = ++historyVersion
  switchDraft(id)
  Object.assign(aiV2State, { messages: [], runId: '', runState: 'idle', loadingHistory: true, contextUsage: null })
  aiV2State.activities = []
  aiV2State.activePlan = null
  aiV2State.connectionNotice = ''

  const matched =
    aiV2State.conversations.find((c) => c.id === id) || findConversationInProjects(id)
  if (matched?.modelId) {
    aiV2State.selectedModel = matched.modelId
  }

  let res: any
  try {
    res = await getMessages(id)
  } finally {
    if (version === historyVersion) aiV2State.loadingHistory = false
  }
  if (version !== historyVersion) return
  aiV2State.messages = res.items || []
  if (res.jobCursor != null) startJobFeed(id, res.jobCursor, res.jobs || [])

  if (res.plan && res.plan.id) {
    aiV2State.activePlan = res.plan
  }
  void refreshV2ContextUsage(id)
  if (res.activeRun?.state === 'running') {
    const activeRunId = res.activeRun.runId
    const lastSeq = Number(res.activeRun.lastSeq || 0)
    aiV2State.runId = activeRunId
    aiV2State.runState = 'running'
    aiV2State.lastSeqByRun[activeRunId] = lastSeq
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
    subscribeV2Run(activeRunId, lastSeq)
  } else {
    aiV2State.runId = ''
    aiV2State.runState = 'idle'
  }
}

export async function sendV2Message(explicitText?: string, projectId?: string | null): Promise<boolean> {
  const s = aiV2State
  if (s.sending || s.loadingHistory) return false
  s.sending = true
  try {
    return await submit(explicitText, projectId)
  } finally {
    s.sending = false
  }
}
async function submit(explicitText?: string, explicitProjectId?: string | null): Promise<boolean> {
  const text = (explicitText ?? aiV2State.draftText).trim()
  if (!text || aiV2State.runState === 'running') return false

  const before = historyVersion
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

  const clientMessageId = 'm-' + Date.now() + '-' + Math.random().toString(36).slice(2, 7)
  const id = aiV2State.activeId
  const userMsg: MessageItem = {
    id: clientMessageId,
    ordinal: Number(aiV2State.messages[aiV2State.messages.length - 1]?.ordinal || 0) + 1,
    role: 'user',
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
  aiV2State.messages.push(userMsg, assistantMsg)

  aiV2State.activities = []
  aiV2State.connectionNotice = ''
  aiV2State.runState = 'running'

  try {
    const handle = await startRun(aiV2State.activeId, {
      clientMessageId,
      text: [skill ? '请使用技能 ' + skill + '。' : '', text].filter(Boolean).join('\n'),
      regenerate: aiV2State.regenerate,
      page: {
        ...(aiV2State.pageEnabled ? getActivePageDescriptor() : {}),
        withoutMemory: aiV2State.withoutMemory,
      },
      fileRefs: attachments.map((f) => f.fileRef),
      resourceRefs: refs,
      modelId: aiV2State.selectedModel || undefined,
    })
    if (before !== historyVersion || id !== aiV2State.activeId) return true
    if (explicitText === undefined && aiV2State.draftText === draft)
      Object.assign(aiV2State, { draftText: '', draftFiles: [], refs: [], skill: '', regenerate: false })
    aiV2State.runId = handle.runId
    // 每次新运行按 runId 独立从 0 计数，彻底避免第 2 轮事件被上一轮 lastSeq 过滤
    aiV2State.lastSeqByRun[handle.runId] = 0
    reconnectAttempts = 0
    subscribeV2Run(handle.runId, 0)
    return true
  } catch (err: any) {
    if (before !== historyVersion) return false
    aiV2State.runState = 'failed'
    aiV2State.messages.splice(-2)
    aiV2State.connectionNotice = '发送失败，输入已保留。请检查连接后重试。'
    return false
  }
}

async function reconcile(run: string) {
  const id = aiV2State.activeId
  const result: any = await getMessages(id).catch(() => null)
  if (!result || id !== aiV2State.activeId || aiV2State.runId !== run || aiV2State.runState === 'running') return
  const first = result.items[0]?.ordinal ?? 1
  aiV2State.messages = [...aiV2State.messages.filter((m) => m.ordinal < first), ...result.items]
  aiV2State.activities = []
  aiV2State.activePlan = result.plan
  void refreshV2ContextUsage(id)
  void loadModelsAndConversations()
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
export async function stopV2Run() {
  if (!aiV2State.runId) return
  const target = aiV2State.runId
  stopV2Sse()
  try {
    await cancelRun(target)
  } catch {
    subscribeV2Run(target, aiV2State.lastSeqByRun[target] || 0)
    return
  }
  if (target !== aiV2State.runId) return
  aiV2State.runState = 'idle'
  aiV2State.connectionNotice = '已停止生成'
  void reconcile(target)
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
        // 若工具返回包含 planId，自动刷新任务计划面板
        const maybePlanId = evt.data?.data?.id || evt.data?.data?.planId
        if (toolName.startsWith('plan_') && typeof maybePlanId === 'string' && maybePlanId.length >= 32) {
          void getPlan(maybePlanId)
            .then((p) => {
              aiV2State.activePlan = p
            })
            .catch(() => {})
        }
      } else if (evt.event === 'plan.step') {
        const planId = evt.data?.planId
        if (typeof planId === 'string' && planId) {
          void getPlan(planId)
            .then((p) => {
              aiV2State.activePlan = p
            })
            .catch(() => {})
        } else if (aiV2State.activePlan && evt.data?.stepId) {
          const step = aiV2State.activePlan.steps.find(
            (s) => s.stepKey === evt.data.stepId || s.id === evt.data.stepId,
          )
          if (step && evt.data.status) {
            step.state = String(evt.data.status)
            if (evt.data.data?.instanceRef) step.instanceRef = String(evt.data.data.instanceRef)
          }
        }
      } else if (evt.event === 'artifact') {
        const last = aiV2State.messages[aiV2State.messages.length - 1]
        if (last && last.role === 'assistant') {
          if (!Array.isArray(last.artifacts)) last.artifacts = []
          if (!evt.data.artifactId || !last.artifacts.some(a => a.artifactId === evt.data.artifactId))
            last.artifacts.push(evt.data)
        }
      } else if (evt.event === 'run.done') {
        aiV2State.runState = 'idle'
        stopV2Sse()
        void reconcile(targetRunId)
      } else if (evt.event === 'run.failed') {
        aiV2State.runState = 'failed'
        aiV2State.connectionNotice = String(evt.data?.message || '运行失败')
        stopV2Sse()
        void reconcile(targetRunId)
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
              void reconcile(state.runId)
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
