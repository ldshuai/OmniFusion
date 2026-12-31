import http from './http'

export interface ModelOption {
  modelId: string
  displayName: string
  isDefault: boolean
}

export interface ConversationItem {
  id: string
  title: string
  modelId: string
  revision: number
  pinned: boolean
  archived: boolean
  projectId?: string | null
  updatedAt: string
}

export interface MessageItem {
  pending?: boolean
  id: string
  ordinal: number
  role: 'user' | 'assistant' | string
  body: string
  turn?: any
  artifacts?: any[]
  sqlResults?: any[]
  createdAt?: string
}

export interface ToolActivity {
  id: string
  tool: string
  status: 'running' | 'ok' | 'accepted' | 'failed' | 'denied' | 'stale' | 'unknown'
  operationId?: string
  summary?: string
  expanded?: boolean
  data?: any
}

export interface StopControl {
  supported: boolean
  allowed: boolean
  reason?: string | null
  requestId?: string | null
  stopState?: string | null
}

export interface PlanStep {
  executionId?: string | null
  stopControl?: StopControl
  id: string
  stepKey: string
  dependsOn: string[]
  intent: Record<string, any>
  state: string
  instanceRef?: string
  operationId?: string | null
  operationState?: string | null
  resultSummary?: Record<string, any>
  lastError?: Record<string, any>
}

export interface PlanDetail {
  control?: {
    canCancel: boolean
    blockedReason?: string | null
    boundRun: { runId: string; conversationId: string; title: string } | null
  }
  canContinue?: boolean
  continueBlockedReason?: string | null
  id: string
  conversationId: string
  goal: string
  revision: number
  state: string
  steps: PlanStep[]
}

export interface MemoryFact {
  id: string
  content: string
  category?: string
  updated_at?: string
}

export interface MemorySnapshot {
  supported: boolean
  enabled: boolean
  agentName: string
  facts: MemoryFact[]
  message?: string | null
}

export interface ClarificationOption {
  id: string
  label: string
  value: string
}

export interface ClarificationField {
  name: string
  label: string
  type: 'text' | 'textarea' | 'number' | 'select' | 'multi_select' | 'checkbox' | 'date'
  required: boolean
  placeholder?: string
  description?: string
  default?: unknown
  options?: ClarificationOption[]
}

export interface ClarificationRequest {
  version: 1 | 2
  kind: 'human_input_request'
  source: string
  requestId: string
  clarificationType: string
  question: string
  context?: string
  inputMode: 'free_text' | 'choice_with_other' | 'form'
  options?: ClarificationOption[]
  fields?: ClarificationField[]
  toolCallId?: string
  runId?: string
}

export interface HumanInputResponse {
  version: 1
  kind: 'human_input_response'
  source: string
  requestId: string
  responseKind: 'text' | 'option'
  optionId?: string
  value: string
}

export type ApprovalDecisionOption = 'approve' | 'reject' | 'edit' | 'approve_thread'

export interface ApprovalAction {
  requestId: string
  toolCallId: string
  toolName: string
  shortToolName: string
  displayName: string
  toolDescription?: string
  toolKind?: string
  approvalPolicy?: string
  riskLevel?: 'high' | 'medium' | 'low'
  reason: string
  args: Record<string, any>
  argsSummary?: Record<string, any>
  argsSchema?: Record<string, any>
  sensitiveFields?: string[]
  fingerprint?: string
  grantAllowed: boolean
}

export interface ApprovalRequest {
  version: number
  kind: 'hitl_approval'
  requestId: string
  runId?: string
  maxPayloadBytes?: number
  actions: ApprovalAction[]
  allowedDecisions: ApprovalDecisionOption[]
  pendingToolCallIds: string[]
}

export interface ApprovalDecisionInput {
  requestId: string
  toolCallId: string
  optionId: ApprovalDecisionOption
  args?: Record<string, any>
  value?: string
}

export interface ThreadGrant {
  request_id: string
  operation: Record<string, any>
}

export interface SseEvent {
  id: string
  event: string
  data: any
}

function authHeaders(): Record<string, string> {
  const token = localStorage.getItem('dc_token')
  return token ? { Authorization: `Bearer ${token}` } : {}
}

export async function listModels(): Promise<ModelOption[]> {
  const res: any = await http.get('/ai/v2/models')
  return res?.items || []
}

export async function createConversation(
  title?: string,
  modelId?: string,
  projectId?: string | null
): Promise<ConversationItem> {
  return (await http.post('/ai/v2/conversations', { title, modelId, projectId: projectId || undefined })) as any
}

export async function listConversations(params?: {
  query?: string
  archived?: boolean
  projectId?: string
  unassignedOnly?: boolean
  limit?: number
}): Promise<ConversationItem[]> {
  const res: any = await http.get('/ai/v2/conversations', { params })
  return res?.items || []
}

export async function moveConversationToProject(
  conversationId: string,
  projectId: string | null
): Promise<ConversationItem> {
  return (await http.patch(`/ai/v2/conversations/${conversationId}/project`, { projectId })) as any
}

export async function getMessages(conversationId: string, before?: number, limit = 100): Promise<{
  items: MessageItem[]
  jobs?: GisJob[]
  inboxRevision?: number
  jobCursor?: number
  lastSeq: number
  plan?: PlanDetail | null
  pendingClarification?: ClarificationRequest | null
  pendingApproval?: ApprovalRequest | null
  activeRun: { runId: string; state: string; lastSeq: number; planId?: string | null; partialBody?: string } | null
}> {
  return (await http.get(`/ai/v2/conversations/${conversationId}/messages`, { params: { before, limit } })) as any
}

export async function updateConversation(
  conversationId: string,
  patch: Partial<Pick<ConversationItem, 'title' | 'pinned' | 'archived' | 'modelId'>> & { revision?: number }
): Promise<ConversationItem> {
  return (await http.patch(`/ai/v2/conversations/${conversationId}`, patch)) as any
}

export async function deleteConversation(conversationId: string): Promise<void> {
  await http.delete(`/ai/v2/conversations/${conversationId}`)
}

export interface ContextUsageBreakdown {
  totalTokens: number
  percentage: number | null
  remainingTokens: number | null
  systemPromptTokens: number
  builtinToolsTokens: number
  mcpToolsTokens: number
  skillBodyTokens: number
  memoryTokens: number
  taskStateTokens: number
  otherInjectionTokens: number
  conversationTokens: number
  toolResultTokens: number
  modelName: string | null
  contextWindow: number | null
  capturedAt: string | null
}

export async function exportConversation(conversationId: string, format: 'md' | 'json' = 'md'): Promise<any> {
  return await http.get(`/ai/v2/conversations/${conversationId}/export`, { params: { format } })
}

export async function getConversationContextUsage(conversationId: string): Promise<ContextUsageBreakdown | null> {
  const res: any = await http.get(`/ai/v2/conversations/${conversationId}/context-usage`)
  const bd = res?.context_usage?.breakdown
  if (!bd || typeof bd !== 'object') return null
  return {
    totalTokens: Number(bd.total_tokens ?? 0),
    percentage: typeof bd.percentage === 'number' ? bd.percentage : null,
    remainingTokens: typeof bd.remaining_tokens === 'number' ? bd.remaining_tokens : null,
    systemPromptTokens: Number(bd.system_prompt_tokens ?? 0),
    builtinToolsTokens: Number(bd.builtin_tools_tokens ?? 0),
    mcpToolsTokens: Number(bd.mcp_tools_tokens ?? 0),
    skillBodyTokens: Number(bd.skill_body_tokens ?? 0),
    memoryTokens: Number(bd.memory_tokens ?? 0),
    taskStateTokens: Number(bd.task_state_tokens ?? 0),
    otherInjectionTokens: Number(bd.other_injection_tokens ?? 0),
    conversationTokens: Number(bd.conversation_tokens ?? 0),
    toolResultTokens: Number(bd.tool_result_tokens ?? 0),
    modelName: bd.model_name ?? null,
    contextWindow: typeof bd.context_window === 'number' ? bd.context_window : null,
    capturedAt: bd.captured_at ?? null,
  }
}

export type ResourceRefKind = 'datasource' | 'table' | 'etl_pipeline' | 'quality_plan'

export interface ResourceRef {
  kind: ResourceRefKind
  id: string
  label: string
  parentId?: string
  stale?: boolean
}

export async function startRun(conversationId: string, payload: {
  regenerate?: boolean
  clientMessageId: string
  text: string
  page?: Record<string, any>
  fileRefs?: string[]
  resourceRefs?: ResourceRef[]
  modelId?: string
  approvalMode?: 'auto' | 'ask'
  humanInputResponse?: HumanInputResponse
}): Promise<{ runId: string; eventsUrl: string; reused: boolean }> {
  return (await http.post(`/ai/v2/conversations/${conversationId}/runs`, payload)) as any
}

export async function getApprovals(conversationId: string): Promise<{
  pending: ApprovalRequest[]
  grants: ThreadGrant[]
}> {
  return (await http.get(`/ai/v2/conversations/${conversationId}/approvals`)) as any
}

export async function submitApproval(
  runId: string,
  requestId: string,
  responses: ApprovalDecisionInput[],
): Promise<{ runId: string; eventsUrl: string; accepted: boolean; reused?: boolean }> {
  return (await http.post(`/ai/v2/runs/${encodeURIComponent(runId)}/approvals/${encodeURIComponent(requestId)}`, {
    responses,
  })) as any
}

export async function revokeApprovalGrants(conversationId: string): Promise<{ revoked: boolean }> {
  return (await http.delete(`/ai/v2/conversations/${conversationId}/approvals/grants`)) as any
}

export async function cancelRun(runId: string): Promise<{runId: string; state: string}> {
  return http.post<any, {runId: string; state: string}>(`/ai/v2/runs/${runId}/cancel`)
}

export async function getPlan(planId: string): Promise<PlanDetail> {
  return (await http.get(`/ai/v2/plans/${planId}`)) as any
}

export async function continuePlan(planId: string, payload: {
  conversationId: string
  revision: number
  page?: Record<string, unknown>
  text?: string
}): Promise<{ runId: string; eventsUrl: string }> {
  return http.post<any, { runId: string; eventsUrl: string }>(`/ai/v2/plans/${planId}/continue`, payload)
}

export async function uploadAttachmentFile(
  file: File,
  conversationId?: string, progress?: (pct:number)=>void
): Promise<{ fileRef: string; resourceRef: string; status: string; name?: string }> {
  const form = new FormData()
  form.append('file', file)
  if (conversationId) form.append('conversationId', conversationId)
  return (await http.post('/ai/v2/files', form, {
    onUploadProgress: e=>progress?.(Math.round(100*e.loaded/(e.total || file.size))),
    headers: { 'Content-Type': 'multipart/form-data' }
  })) as any
}

export async function getMemory(): Promise<MemorySnapshot> {
  return (await http.get('/ai/v2/memory')) as any
}

export async function patchMemoryFact(factId: string, text: string): Promise<MemorySnapshot> {
  return (await http.patch(`/ai/v2/memory/facts/${encodeURIComponent(factId)}`, { text })) as any
}

export async function clearMemory(): Promise<MemorySnapshot> {
  return (await http.delete('/ai/v2/memory')) as any
}

export async function registerAttachment(payload: {
  conversationId?: string
  resourceRef: string
  mime?: string
  sizeBytes?: number
}): Promise<{ fileRef: string; resourceRef: string; status: string; name?: string }> {
  return (await http.post('/ai/v2/files', payload)) as any
}

/**
 * 使用同源 Authorization 头的 fetch SSE 读取流（支持 Last-Event-ID 断线重连，不产生新生成）。
 */
export async function streamSse(
  url: string,
  options: {
    lastEventId?: string | number
    signal?: AbortSignal
    onEvent: (evt: SseEvent) => void
  }
): Promise<void> {
  const headers: Record<string, string> = {
    Accept: 'text/event-stream',
    ...authHeaders()
  }
  if (options.lastEventId !== undefined && options.lastEventId !== null && String(options.lastEventId) !== '') {
    headers['Last-Event-ID'] = String(options.lastEventId)
  }

  const resp = await fetch(url, { method: 'GET', headers, signal: options.signal })
  if (resp.status === 410) {
    throw new Error('SSE_EXPIRED')
  }
  if (!resp.ok || !resp.body) {
    throw new Error(`SSE_HTTP_${resp.status}`)
  }

  const reader = resp.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buf = ''
  while (true) {
    const { value, done } = await reader.read()
    if (done) break
    buf += decoder.decode(value, { stream: true })
    const blocks = buf.split(/\r?\n\r?\n/)
    buf = blocks.pop() || ''
    for (const block of blocks) {
      let id = ''
      let event = 'message'
      const dataLines: string[] = []
      for (const line of block.split(/\r?\n/)) {
        if (line.startsWith('id:')) id = line.slice(3).trim()
        else if (line.startsWith('event:')) event = line.slice(6).trim()
        else if (line.startsWith('data:')) dataLines.push(line.slice(5).trim())
      }
      if (dataLines.length === 0) continue
      const raw = dataLines.join('\n')
      let parsed: any = raw
      try { parsed = JSON.parse(raw) } catch { /* plain text */ }
      options.onEvent({ id, event, data: parsed })
    }
  }
  if (!options.signal?.aborted && url.includes('/runs/')) throw new Error('SSE_EOF')
}

export interface GisJob {
  published?: boolean
  jobId: string
  execution_state: 'queued' | 'running' | 'succeeded' | 'failed' | 'unknown'
  delivery_state: 'waiting' | 'inline' | 'pending_resume' | 'resuming' | 'delivered' | 'suppressed'
  progress?: number
  stage?: string
  error?: string
  resumeRunId?: string
  messageId?: string
}

export interface GisArtifact {
  kind: 'gis' | 'sql'
  artifactId: string
  jobId?: string
  name: string
  sizeBytes: number
  mimeType: string
}

export async function fetchGisArtifact(conversation: string, artifact: GisArtifact) {
  const response = await fetch(
    `/api/ai/v2/conversations/${encodeURIComponent(conversation)}/artifacts/${encodeURIComponent(artifact.artifactId)}/download`,
    { headers: authHeaders(), cache: 'no-store' },
  )
  const actualMime = response.headers.get('Content-Type')?.split(';')[0]?.trim()
  const expectedMime = artifact.mimeType?.split(';')[0]?.trim()
  const disposition = response.headers.get('Content-Disposition') || ''
  if (!response.ok || actualMime !== expectedMime ||
      (!disposition.startsWith('attachment') && !disposition.startsWith('inline'))) throw Object.assign(new Error('成果暂不可用'), { status: response.status })
  const blob = await response.blob()
  if (blob.size !== artifact.sizeBytes) throw new Error('下载不完整')
  return blob
}

export async function getSqlSnapshot(snapshotId: string) {
  return http.get(`/ai/v2/sql-snapshots/${encodeURIComponent(snapshotId)}`)
}
