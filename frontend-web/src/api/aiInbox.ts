import http from './http'
import type { HumanInputResponse, ResourceRef } from './aiV2'

export interface InputPayload {
  text: string
  page?: Record<string, unknown>
  fileRefs?: string[]
  resourceRefs?: ResourceRef[]
  modelId?: string
  regenerate?: boolean
  approvalMode?: 'auto' | 'ask'
  humanInputResponse?: HumanInputResponse
}

export interface InboxEntry {
  entryId: string
  revision: number
  text: string
  onAbort: 'keep' | 'withdraw'
  redacted?: boolean
  payload?: InputPayload
  targetRunId?: string
}

export interface InboxSnapshot {
  inboxRevision: number
  items: InboxEntry[]
  state: 'ready' | 'waiting' | 'held'
  reasonCode?: string
  blockerIds: string[]
  canDrain: boolean
  headId?: string
  activeRunId?: string
  pendingReplyRunId?: string
  dispatchState?: string
  latestFailure?: { entryId: string; text: string; reasonCode: string }
  followUpIdleStart?: boolean
  followUp: boolean
}

export type Write = {
  kind: 'submit' | 'edit' | 'withdraw' | 'drain' | 'clear'
  id: string
  entry?: string
  body: Record<string, unknown>
}
export interface Receipt {
  requestId?: string
  reasonCode?: string
  admission?: 'started' | 'queued'
  status?: string
  runId?: string
  dispatchedRunId?: string
}

const base = (id: string) => '/ai/v2/conversations/' + encodeURIComponent(id)
const read = { silent: true, headers: { 'Cache-Control': 'no-cache' } }

export function getInbox(id: string) {
  return http.get<any, InboxSnapshot>(base(id) + '/inbox', read)
}

export function lookup(id: string, operation: Pick<Write, 'kind' | 'id'>) {
  const path = operation.kind === 'submit'
    ? '/submissions?clientMessageId=' + encodeURIComponent(operation.id)
    : '/inbox/commands/' + encodeURIComponent(operation.id)
  return http.get<any, Receipt>(base(id) + path, read)
}

export function writeInbox(id: string, op: Write) {
  const path = base(id)
  if (op.kind === 'submit') return http.post<any, Receipt>(path + '/runs', op.body, { silent: true })
  const body = { ...op.body, requestId: op.id }
  const item = path + '/inbox/' + encodeURIComponent(op.entry || '')
  if (op.kind === 'edit') return http.patch<any, Receipt>(item, body, { silent: true })
  return http.post<any, Receipt>(op.kind === 'withdraw' ? item + '/withdraw' : path + '/inbox/' + op.kind, body, { silent: true })
}
