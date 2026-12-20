import { reactive, computed, watch } from 'vue'
import {
  cancelRun,
  createConversation,
  deleteConversation,
  exportConversation,
  getMessages,
  getPlan,
  listConversations,
  listModels,
  startRun,
  streamSse,
  updateConversation,
  type ConversationItem,
  type MessageItem,
  type ModelOption,
  type PlanDetail,
  type ToolActivity
} from '../api/aiV2'
import { account } from '../api/session'
import { getActivePageDescriptor } from '../assistant/PageRegistry'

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
  activities: [] as ToolActivity[],
  activePlan: null as PlanDetail | null,

  runId: '',
  runState: 'idle' as 'idle' | 'running' | 'failed',
  lastSeqByRun: {} as Record<string, number>,
  connectionNotice: '',

  draftText: '',
  draftFiles: [] as DraftAttachment[],
  initialized: false
})

export const activeConversation = computed(
  () => aiV2State.conversations.find(c => c.id === aiV2State.activeId) || null
)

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
  stopV2Sse()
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
  aiV2State.initialized = false
}

export async function loadModelsAndConversations() {
  if (!account.value) {
    aiV2State.conversations = []
    aiV2State.models = []
    return
  }
  aiV2State.loadingList = true
  try {
    const [m, c] = await Promise.all([
      listModels().catch(() => []),
      listConversations({
        query: aiV2State.searchText.trim() || undefined,
        archived: aiV2State.showArchived
      }).catch(() => [])
    ])
    aiV2State.models = m
    if (!aiV2State.selectedModel && m.length > 0) {
      aiV2State.selectedModel = (m.find(x => x.isDefault) || m[0]).modelId
    }
    aiV2State.conversations = c
    aiV2State.initialized = true
  } finally {
    aiV2State.loadingList = false
  }
}

export async function ensureActiveConversationRestored() {
  if (!account.value) return
  if (!aiV2State.initialized) {
    await loadModelsAndConversations()
  }
  if (aiV2State.activeId && aiV2State.conversations.some(c => c.id === aiV2State.activeId)) {
    return
  }
  try {
    const saved = sessionStorage.getItem('omni_ai_active_conv')
    if (saved && aiV2State.conversations.some(c => c.id === saved)) {
      await selectV2Conversation(saved)
    }
  } catch {
    // ignore storage errors
  }
}

export async function createNewV2Conversation(title = '新会话') {
  stopV2Sse()
  const created = await createConversation(title, aiV2State.selectedModel || undefined)
  aiV2State.conversations.unshift(created)
  aiV2State.activeId = created.id
  aiV2State.selectedModel = created.modelId || aiV2State.selectedModel
  aiV2State.messages = []
  aiV2State.activities = []
  aiV2State.activePlan = null
  aiV2State.runId = ''
  aiV2State.runState = 'idle'
  aiV2State.connectionNotice = ''
  return created
}

export async function selectV2Conversation(id: string) {
  stopV2Sse()
  aiV2State.activeId = id
  aiV2State.activities = []
  aiV2State.activePlan = null
  aiV2State.connectionNotice = ''

  const matched = aiV2State.conversations.find(c => c.id === id)
  if (matched?.modelId) {
    aiV2State.selectedModel = matched.modelId
  }

  const res: any = await getMessages(id)
  aiV2State.messages = res.items || []
  if (Array.isArray(res.toolActivities) && res.toolActivities.length > 0) {
    aiV2State.activities = res.toolActivities
  }
  if (res.plan && res.plan.id) {
    aiV2State.activePlan = res.plan
  }
  if (res.activeRun?.state === 'running') {
    const activeRunId = res.activeRun.runId
    const lastSeq = Number(res.activeRun.lastSeq || 0)
    aiV2State.runId = activeRunId
    aiV2State.runState = 'running'
    aiV2State.lastSeqByRun[activeRunId] = lastSeq
    // 保证续传流式增量有可追加的助手消息占位
    const lastMsg = aiV2State.messages[aiV2State.messages.length - 1]
    if (!lastMsg || lastMsg.role !== 'assistant') {
      aiV2State.messages.push({
        id: 'resume-' + activeRunId,
        ordinal: aiV2State.messages.length + 1,
        role: 'assistant',
        body: res.activeRun.partialBody || ''
      })
    }
    subscribeV2Run(activeRunId, lastSeq)
  } else {
    aiV2State.runId = ''
    aiV2State.runState = 'idle'
  }
}

export async function sendV2Message(explicitText?: string): Promise<boolean> {
  const text = (explicitText ?? aiV2State.draftText).trim()
  if (!text || aiV2State.runState === 'running') return false

  if (!aiV2State.activeId) {
    const created = await createConversation(text.slice(0, 28), aiV2State.selectedModel || undefined)
    aiV2State.conversations.unshift(created)
    aiV2State.activeId = created.id
    if (created.modelId) aiV2State.selectedModel = created.modelId
  }

  const clientMessageId = 'm-' + Date.now() + '-' + Math.random().toString(36).slice(2, 7)
  const attachments = [...aiV2State.draftFiles]
  const userMsg: MessageItem = {
    id: clientMessageId,
    ordinal: aiV2State.messages.length + 1,
    role: 'user',
    body: text,
    artifacts: attachments.length > 0 ? attachments.map(a => ({ kind: 'attachment', ...a })) : []
  }
  const assistantMsg: MessageItem = {
    id: 'a-' + clientMessageId,
    ordinal: aiV2State.messages.length + 2,
    role: 'assistant',
    body: ''
  }
  aiV2State.messages.push(userMsg, assistantMsg)
  if (explicitText === undefined) {
    aiV2State.draftText = ''
  }
  aiV2State.activities = []
  aiV2State.connectionNotice = ''
  aiV2State.runState = 'running'

  try {
    const handle = await startRun(aiV2State.activeId, {
      clientMessageId,
      text,
      page: getActivePageDescriptor() || undefined,
      fileRefs: attachments.map(f => f.fileRef),
      modelId: aiV2State.selectedModel || undefined
    })
    aiV2State.draftFiles = []
    aiV2State.runId = handle.runId
    // 每次新运行按 runId 独立从 0 计数，彻底避免第 2 轮事件被上一轮 lastSeq 过滤
    aiV2State.lastSeqByRun[handle.runId] = 0
    reconnectAttempts = 0
    subscribeV2Run(handle.runId, 0)
    return true
  } catch (err: any) {
    aiV2State.runState = 'failed'
    assistantMsg.body = err?.message || '发送失败：请检查登录状态与 DeerFlow 服务连通性。'
    return false
  }
}

export async function stopV2Run() {
  if (!aiV2State.runId) return
  const target = aiV2State.runId
  stopV2Sse()
  await cancelRun(target).catch(() => {})
  aiV2State.runState = 'idle'
  aiV2State.connectionNotice = '已停止生成'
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
      if (aiV2State.runId && targetRunId !== aiV2State.runId) return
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
            ordinal: aiV2State.messages.length + 1,
            role: 'assistant',
            body: ''
          }
          aiV2State.messages.push(last)
        }
        last.body += String(evt.data?.delta || '')
      } else if (evt.event === 'tool.started') {
        aiV2State.activities.push({
          id: `${evt.data?.tool || 'tool'}-${seqNum}`,
          tool: String(evt.data?.tool || 'tool'),
          status: 'running',
          expanded: false
        })
      } else if (evt.event === 'tool.result') {
        const toolName = String(evt.data?.tool || '')
        const existing = [...aiV2State.activities].reverse().find(a => a.tool === toolName && a.status === 'running')
        const st = (evt.data?.status || 'ok') as ToolActivity['status']
        if (existing) {
          existing.status = st
          existing.operationId = evt.data?.operationId
          existing.summary = JSON.stringify(evt.data?.data ?? evt.data?.error ?? {}, null, 2)
        } else {
          aiV2State.activities.push({
            id: `${toolName}-${seqNum}`,
            tool: toolName,
            status: st,
            operationId: evt.data?.operationId,
            summary: JSON.stringify(evt.data?.data ?? evt.data?.error ?? {}, null, 2)
          })
        }
        // 若工具返回包含 planId，自动刷新任务计划面板
        const maybePlanId = evt.data?.data?.id || evt.data?.data?.planId
        if (toolName.startsWith('plan_') && typeof maybePlanId === 'string' && maybePlanId.length >= 32) {
          void getPlan(maybePlanId).then(p => { aiV2State.activePlan = p }).catch(() => {})
        }
      } else if (evt.event === 'plan.step') {
        const planId = evt.data?.planId
        if (typeof planId === 'string' && planId) {
          void getPlan(planId).then(p => { aiV2State.activePlan = p }).catch(() => {})
        } else if (aiV2State.activePlan && evt.data?.stepId) {
          const step = aiV2State.activePlan.steps.find(s => s.stepKey === evt.data.stepId || s.id === evt.data.stepId)
          if (step && evt.data.status) {
            step.state = String(evt.data.status)
            if (evt.data.data?.instanceRef) step.instanceRef = String(evt.data.data.instanceRef)
          }
        }
      } else if (evt.event === 'artifact') {
        const last = aiV2State.messages[aiV2State.messages.length - 1]
        if (last && last.role === 'assistant') {
          if (!Array.isArray(last.artifacts)) last.artifacts = []
          last.artifacts.push(evt.data)
        }
      } else if (evt.event === 'run.done') {
        aiV2State.runState = 'idle'
        stopV2Sse()
      } else if (evt.event === 'run.failed') {
        aiV2State.runState = 'failed'
        aiV2State.connectionNotice = String(evt.data?.message || '运行失败')
        stopV2Sse()
      }
    }
  }).catch((err: any) => {
    if (controller.signal.aborted) return
    if (err?.message === 'SSE_EXPIRED') {
      aiV2State.connectionNotice = '事件窗口已过期，正在刷新会话快照'
      if (aiV2State.activeId) void selectV2Conversation(aiV2State.activeId)
      return
    }
    // 断线自动按 Last-Event-ID 重连，不重新发起新生成（P04-03）
    if (aiV2State.runState === 'running' && aiV2State.runId === targetRunId && reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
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
  patch: Partial<Pick<ConversationItem, 'title' | 'pinned' | 'archived' | 'modelId'>> & { revision?: number }
) {
  const updated = await updateConversation(id, patch)
  const target = aiV2State.conversations.find(c => c.id === id)
  if (target) Object.assign(target, updated)
  return updated
}

export async function deleteV2ConversationById(id: string) {
  await deleteConversation(id)
  if (aiV2State.activeId === id) {
    stopV2Sse()
    aiV2State.activeId = ''
    aiV2State.messages = []
    aiV2State.activities = []
    aiV2State.activePlan = null
    aiV2State.runId = ''
    aiV2State.runState = 'idle'
  }
  await loadModelsAndConversations()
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

watch(() => aiV2State.activeId, (val) => {
  try {
    if (val) sessionStorage.setItem('omni_ai_active_conv', val)
    else sessionStorage.removeItem('omni_ai_active_conv')
  } catch {
    // ignore
  }
})

// 换号或登出时彻底清空本地会话、草稿与活动引用（P04-T2）
watch(() => account.value?.id, () => {
  resetAllV2State()
  if (account.value) {
    void loadModelsAndConversations()
  }
})
