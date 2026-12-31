import type { Command, ControlResult } from '../../api/panelControl'
import { requestUuid, resultText } from './panelActions'

// Only store IDs and preconditions. A lost response must never cause a second intent
// (or a switch to the legacy endpoint) when the panel is closed and reopened.
export type Intent = {
  command: Command
  requestId: string
  conversationId: string
  remote?: string | null
  key: string
}

function prefix(user: number | undefined) {
  return 'panel-control:' + user + ':'
}

export function findIntent(user: number | undefined, action: Command['action'], id: string): Intent | undefined {
  const key = prefix(user) + action + ':' + id
  const saved = sessionStorage.getItem(key)
  if (saved) return JSON.parse(saved)
}

export function pendingIntents(user: number | undefined, conversation: string) {
  const result: Intent[] = []
  if (!conversation) return result
  for (let n = 0; n < sessionStorage.length; n++) {
    const key = sessionStorage.key(n)
    if (!key?.startsWith(prefix(user))) continue
    const saved: Intent = JSON.parse(sessionStorage.getItem(key)!)
    if (saved?.key === key && saved.conversationId === conversation) result.push(saved)
  }
  return result
}

export function beginIntent(user: number | undefined, conversationId: string, command: Command, remote?: string | null) {
  const id = command.action === 'instance' ? command.body.executionId : command.id
  const existing = findIntent(user, command.action, id)
  if (existing) return { intent: existing, saved: true }
  const key = prefix(user) + command.action + ':' + id
  const intent: Intent = { key, command, conversationId, requestId: requestUuid(), remote }
  sessionStorage.setItem(key, JSON.stringify(intent))
  return { intent, saved: false }
}

export function forgetIntent(intent: Intent) {
  const current = sessionStorage.getItem(intent.key)
  if (current && JSON.parse(current).requestId === intent.requestId) sessionStorage.removeItem(intent.key)
}

export function reconcile(intent: Intent, result: ControlResult | null) {
  const text = result && resultText(intent.command, result)
  if (!text) return '操作结果待确认，请刷新后核实'
  const pending = 'stopState' in result
    ? ['requested', 'unknown'].includes(result.stopState)
    : result.upstreamState === 'pending'
  if (!pending) forgetIntent(intent)
  return text
}
