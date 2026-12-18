import http from './http'

export interface AiRunContext {
  kind: string
  ref: string
  revision: string
  label?: string
}

export interface AiSourceRef {
  kind: string
  instanceId?: number
  taskId?: number
  taskType?: string
  nodeId?: string
  reportId?: number
  planId?: number
  productId?: number
  productCode?: string
  datasourceId?: number
  tableName?: string
  profileRef?: string
  label: string
}

export interface AiStructuredResult {
  summary: string
  facts: string[]
  sources: AiSourceRef[]
  warnings: string[]
  opsDetail?: Record<string, any>
  qualityCompare?: Record<string, any>
  draft?: Record<string, any>
  catalogSearch?: Record<string, any>
  catalogAggregate?: Record<string, any>
  etlDraft?: Record<string, any>
  chart?: {
    type: 'bar'
    title?: string
    xAxisLabel?: string
    yAxisLabel?: string
    unit?: string
    categories: string[]
    values: number[]
  }
}

export interface AiSessionMessage {
  id: string
  role: 'user' | 'assistant'
  requestId: string
  content: string
  structuredResult?: AiStructuredResult | null
  createdAt: string
  status?: 'streaming' | 'done' | 'error' | 'cancelled'
  errorCode?: string
  errorMessage?: string
  progressText?: string
  contextLabel?: string
}

export interface AiSessionCreateResp {
  sessionToken: string
  expiresAt: string
  idleTtlSeconds: number
}

export interface AiSessionRestoreResp {
  active: boolean
  expiresAt: string
  messages: AiSessionMessage[]
}

export interface AiSseEnvelope {
  requestId: string
  seq: number
  type: 'start' | 'progress' | 'delta' | 'result' | 'done' | 'error'
  payload: any
}

export interface StreamRunParams {
  sessionToken: string
  requestId: string
  intent: string
  question: string
  context: { kind: string; ref: string; revision: string }
  params?: Record<string, any>
  signal: AbortSignal
  onEvent: (evt: AiSseEnvelope) => void
}

export async function createAiSession(): Promise<AiSessionCreateResp> {
  return (await http.post('/ai/sessions')) as unknown as AiSessionCreateResp
}

export async function restoreAiSession(sessionToken: string): Promise<AiSessionRestoreResp> {
  const resp = await fetch('/api/ai/session', {
    method: 'GET',
    credentials: 'same-origin',
    headers: {
      Accept: 'application/json',
      'X-AI-Session': sessionToken
    }
  })
  if (resp.status === 401) {
    throw new Error('SESSION_EXPIRED')
  }
  if (!resp.ok) {
    throw new Error(`HTTP_${resp.status}`)
  }
  const body = await resp.json()
  return body.data as AiSessionRestoreResp
}

export async function clearAiSession(sessionToken: string): Promise<void> {
  await http.delete('/ai/session', {
    headers: { 'X-AI-Session': sessionToken }
  })
}

export async function cancelAiRun(sessionToken: string, requestId: string): Promise<{ cancelled: boolean; idempotent?: boolean }> {
  const resp = await fetch(`/api/ai/runs/${encodeURIComponent(requestId)}/cancel`, {
    method: 'POST',
    credentials: 'same-origin',
    headers: {
      Accept: 'application/json',
      'X-AI-Session': sessionToken
    }
  })
  if (!resp.ok) {
    const body = await resp.json().catch(() => ({}))
    throw new Error(body?.message || `取消失败 (${resp.status})`)
  }
  const body = await resp.json()
  return body?.data || { cancelled: true }
}

/**
 * 使用 fetch + AbortController + TextDecoder({ stream: true }) 读取分块 SSE，
 * 正确处理跨 TCP/分块边界的 UTF-8 中文字符，不自动重发。
 */
export async function streamAiRun(opts: StreamRunParams): Promise<void> {
  const resp = await fetch('/api/ai/runs/stream', {
    method: 'POST',
    credentials: 'same-origin',
    signal: opts.signal,
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      'X-AI-Session': opts.sessionToken
    },
    body: JSON.stringify({
      requestId: opts.requestId,
      intent: opts.intent,
      question: opts.question,
      context: opts.context,
      params: opts.params || {}
    })
  })

  if (!resp.ok) {
    let errMsg = `请求失败 (${resp.status})`
    let code = `HTTP_${resp.status}`
    try {
      const body = await resp.json()
      if (body?.message) errMsg = body.message
    } catch {
      // ignore
    }
    if (resp.status === 401) code = 'SESSION_INVALID'
    if (resp.status === 403) code = 'FORBIDDEN'
    if (resp.status === 429) code = 'AI_BUSY'
    const err = new Error(errMsg) as Error & { status?: number; code?: string }
    err.status = resp.status
    err.code = code
    throw err
  }

  if (!resp.body) {
    throw new Error('响应不支持流式读取')
  }

  const reader = resp.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''

  const flushBlock = (block: string) => {
    const lines = block.split(/\r?\n/)
    const dataLines: string[] = []
    for (const line of lines) {
      if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).trimStart())
      }
    }
    if (!dataLines.length) return
    const raw = dataLines.join('\n')
    try {
      const parsed = JSON.parse(raw) as AiSseEnvelope
      if (parsed && parsed.requestId && parsed.type) {
        opts.onEvent(parsed)
      }
    } catch {
      // ignore malformed chunk
    }
  }

  while (true) {
    const { done, value } = await reader.read()
    if (done) {
      buffer += decoder.decode()
      break
    }
    buffer += decoder.decode(value, { stream: true })
    let sepIdx = buffer.indexOf('\n\n')
    while (sepIdx !== -1) {
      const block = buffer.slice(0, sepIdx)
      buffer = buffer.slice(sepIdx + 2)
      flushBlock(block)
      sepIdx = buffer.indexOf('\n\n')
    }
  }
  if (buffer.trim()) {
    flushBlock(buffer)
  }
}

export async function registerQualityProfile(
  sessionToken: string,
  payload: { datasourceId: number; tableName: string; rowCount: number; columns: any[] }
): Promise<{ profileRef: string; catalogVersion: string; expiresAt: string }> {
  const resp = await fetch('/api/ai/quality/profiles', {
    method: 'POST',
    credentials: 'same-origin',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json',
      'X-AI-Session': sessionToken
    },
    body: JSON.stringify(payload)
  })
  const body = await resp.json().catch(() => ({}))
  if (!resp.ok) {
    throw new Error(body?.message || `登记画像引用失败 (${resp.status})`)
  }
  return body.data
}

export async function validateQualityRuleDraft(
  sessionToken: string,
  payload: {
    profileRef: string
    currentDatasourceId?: number
    currentTableName?: string
    catalogVersion?: string
    draft: Record<string, any>
  }
): Promise<{ valid: boolean; normalizedDraft: Record<string, any>; datasourceId: number; tableName: string }> {
  const resp = await fetch('/api/ai/quality/drafts/validate', {
    method: 'POST',
    credentials: 'same-origin',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json',
      'X-AI-Session': sessionToken
    },
    body: JSON.stringify(payload)
  })
  const body = await resp.json().catch(() => ({}))
  if (!resp.ok) {
    throw new Error(body?.message || `草稿校验失败 (${resp.status})`)
  }
  return body.data
}

export async function verifyEtlDraftApply(payload: {
  baseRevision: number
  currentRevision: number
  expectedDigest: string
  mode: string
  currentDag: Record<string, any>
}): Promise<{ allowed: boolean; latestDigest: string; reason?: string }> {
  const resp = await fetch('/api/ai/etl/verify-apply', {
    method: 'POST',
    credentials: 'same-origin',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json'
    },
    body: JSON.stringify(payload)
  })
  const body = await resp.json().catch(() => ({}))
  if (!resp.ok) {
    throw new Error(body?.message || `应用前校验失败 (${resp.status})`)
  }
  return body.data
}
