import http from './http'
import type { ConversationItem } from './aiV2'

export type ProjectStatus = 'active' | 'archived'

export interface ProjectItem {
  id: string
  name: string
  instructions: string
  presentation: Record<string, any>
  status: ProjectStatus
  created_at: string
  updated_at: string
}

export interface ProjectsConfig {
  instructions_max_bytes: number
  trash_retention_days: number
}

export interface ProjectMemoryFact {
  id: string
  content: string
  source_thread_id: string
  created_at: string
}

export interface RetainedProjectRule {
  id: string
  state: 'active' | 'withdrawn' | 'superseded'
  content: string | null
  effective_on: string | null
  retired_on: string | null
  successor_fact_id: string | null
}

export interface PendingProjectRuleChange {
  id: string
  fact_id: string
  old_content: string
  source_thread_id: string
  source_message_seq: number
  source_quote: string
  suggested_text: string | null
  effective_on: string | null
}

export interface ProjectMemoryState {
  enabled: boolean
  facts: ProjectMemoryFact[]
  max_facts: number
  retained_rules: RetainedProjectRule[]
  next_rules_offset: number | null
  pending_rule_changes: PendingProjectRuleChange[]
  next_proposals_offset: number | null
  can_manage_rules: boolean
}

export interface ProjectDocument {
  id: string
  name: string
  size_bytes: number
  sha256: string
  source_thread_id?: string | null
  source_kind?: string | null
  source_name?: string | null
  created_at: string
  updated_at: string
  summary?: string | null
  content_missing?: boolean
  folder_path?: string | null
}

export interface ThreadFileEntry {
  kind: 'upload' | 'output'
  name: string
  size_bytes: number
  modified_at: string
  artifact_url: string
}

export interface ThreadFileGroup {
  thread_id: string
  conversationId?: string
  conversationTitle?: string
  display_name?: string | null
  updated_at: string
  files: ThreadFileEntry[]
  truncated: boolean
}

export interface TrashDocument {
  id: string
  name: string
  size_bytes: number
  sha256: string
  source_thread_id?: string | null
  source_kind?: string | null
  source_name?: string | null
  created_at: string
  updated_at: string
  trashed_at: string
  trash_origin?: { project_id: string; project_name: string } | null
}

export async function getProjectsConfig(): Promise<ProjectsConfig> {
  return (await http.get('/ai/v2/projects/config')) as any
}

export async function listProjects(status?: ProjectStatus): Promise<ProjectItem[]> {
  const res: any = await http.get('/ai/v2/projects', { params: status ? { status } : undefined })
  return res?.projects || []
}

export async function createProject(payload: {
  name: string
  instructions?: string
  presentation?: Record<string, any>
}): Promise<ProjectItem> {
  return (await http.post('/ai/v2/projects', payload)) as any
}

export async function getProject(projectId: string): Promise<ProjectItem> {
  return (await http.get(`/ai/v2/projects/${encodeURIComponent(projectId)}`)) as any
}

export async function patchProject(
  projectId: string,
  payload: {
    name?: string
    instructions?: string
    expectedInstructions?: string
    presentation?: Record<string, any>
  }
): Promise<ProjectItem> {
  return (await http.patch(`/ai/v2/projects/${encodeURIComponent(projectId)}`, payload)) as any
}

export async function archiveProject(projectId: string): Promise<ProjectItem> {
  return (await http.post(`/ai/v2/projects/${encodeURIComponent(projectId)}/archive`)) as any
}

export async function restoreProject(projectId: string): Promise<ProjectItem> {
  return (await http.post(`/ai/v2/projects/${encodeURIComponent(projectId)}/restore`)) as any
}

export async function deleteProject(projectId: string): Promise<void> {
  await http.delete(`/ai/v2/projects/${encodeURIComponent(projectId)}`)
}

export async function listProjectConversations(
  projectId: string,
  params?: { query?: string; archived?: boolean; limit?: number }
): Promise<ConversationItem[]> {
  const res: any = await http.get(`/ai/v2/projects/${encodeURIComponent(projectId)}/conversations`, { params })
  return res?.items || []
}

// ==================== 项目记忆与规则审核 ====================

export async function getProjectMemory(
  projectId: string,
  params?: { rulesLimit?: number; rulesOffset?: number }
): Promise<ProjectMemoryState> {
  return (await http.get(`/ai/v2/projects/${encodeURIComponent(projectId)}/memory`, { params })) as any
}

export async function setProjectMemoryEnabled(projectId: string, enabled: boolean): Promise<ProjectMemoryState> {
  return (await http.patch(`/ai/v2/projects/${encodeURIComponent(projectId)}/memory`, { enabled })) as any
}

export async function deleteProjectMemoryFact(projectId: string, factId: string): Promise<ProjectMemoryState> {
  return (await http.delete(
    `/ai/v2/projects/${encodeURIComponent(projectId)}/memory/${encodeURIComponent(factId)}`
  )) as any
}

export async function promoteProjectMemoryFact(
  projectId: string,
  factId: string,
  expectedInstructions: string
): Promise<{ instructions: string; memory: ProjectMemoryState }> {
  return (await http.post(
    `/ai/v2/projects/${encodeURIComponent(projectId)}/memory/${encodeURIComponent(factId)}/promote`,
    { expectedInstructions }
  )) as any
}

export async function trackProjectRule(
  projectId: string,
  factId: string,
  effectiveOn?: string | null
): Promise<ProjectMemoryState> {
  const payload: Record<string, any> = { operation: 'track' }
  if (effectiveOn) payload.effective_on = effectiveOn
  return (await http.put(
    `/ai/v2/projects/${encodeURIComponent(projectId)}/memory/${encodeURIComponent(factId)}/lifecycle`,
    payload
  )) as any
}

export async function retireProjectRule(
  projectId: string,
  factId: string,
  payload: {
    effective_on: string
    source_thread_id: string
    source_message_seq: number
    source_quote: string
    successor_fact_id?: string | null
    successor_text?: string | null
    proposal_id?: string | null
  }
): Promise<ProjectMemoryState & { successor_fact_id?: string | null }> {
  const body: Record<string, any> = {
    operation: 'retire',
    effective_on: payload.effective_on,
    source_thread_id: payload.source_thread_id,
    source_message_seq: payload.source_message_seq,
    source_quote: payload.source_quote,
  }
  if (payload.successor_fact_id) body.successor_fact_id = payload.successor_fact_id
  if (payload.successor_text) body.successor_text = payload.successor_text
  if (payload.proposal_id) body.proposal_id = payload.proposal_id
  return (await http.put(
    `/ai/v2/projects/${encodeURIComponent(projectId)}/memory/${encodeURIComponent(factId)}/lifecycle`,
    body
  )) as any
}

export async function ignoreProjectRuleProposal(projectId: string, proposalId: string): Promise<void> {
  await http.delete(
    `/ai/v2/projects/${encodeURIComponent(projectId)}/memory/rule-proposals/${encodeURIComponent(proposalId)}`
  )
}

// ==================== 项目文档架与会话文件 ====================

export async function listProjectDocuments(
  projectId: string,
  params?: { limit?: number; offset?: number }
): Promise<{ documents: ProjectDocument[]; total: number; limit: number; offset: number }> {
  return (await http.get(`/ai/v2/projects/${encodeURIComponent(projectId)}/documents`, { params })) as any
}

export async function uploadProjectDocument(
  projectId: string,
  file: File,
  name?: string,
  onProgress?: (pct: number) => void
): Promise<{ document: ProjectDocument; deduplicated: boolean }> {
  const form = new FormData()
  form.append('file', file)
  if (name && name.trim()) form.append('name', name.trim())
  return (await http.post(`/ai/v2/projects/${encodeURIComponent(projectId)}/documents`, form, {
    headers: { 'Content-Type': 'multipart/form-data' },
    onUploadProgress: (e) => onProgress?.(Math.round((100 * e.loaded) / (e.total || file.size || 1))),
  })) as any
}

export async function importPlatformFileToProject(
  projectId: string,
  payload: { fileId?: number; resourceRef?: string; name?: string }
): Promise<{ document: ProjectDocument; deduplicated: boolean }> {
  return (await http.post(
    `/ai/v2/projects/${encodeURIComponent(projectId)}/documents/from-platform-file`,
    payload
  )) as any
}

export async function importPlatformFolderToProject(
  projectId: string,
  folderPath: string,
  recursive = true
): Promise<{ folderPath: string; imported: number; deduplicated: number; skipped: number; total: number }> {
  return (await http.post(
    `/ai/v2/projects/${encodeURIComponent(projectId)}/documents/from-platform-folder`,
    { folderPath, recursive }
  )) as any
}

export async function saveThreadFileToProject(
  projectId: string,
  payload: { conversationId?: string; thread_id?: string; kind: 'upload' | 'output'; name: string; shelfName?: string }
): Promise<{ document: ProjectDocument; deduplicated: boolean }> {
  return (await http.post(
    `/ai/v2/projects/${encodeURIComponent(projectId)}/documents/from-thread`,
    payload
  )) as any
}

export async function attachProjectDocumentToConversation(
  projectId: string,
  documentId: string,
  conversationId: string
): Promise<any> {
  return (await http.post(
    `/ai/v2/projects/${encodeURIComponent(projectId)}/documents/${encodeURIComponent(documentId)}/attach`,
    { conversationId }
  )) as any
}

export async function deleteProjectDocument(projectId: string, documentId: string): Promise<void> {
  await http.delete(`/ai/v2/projects/${encodeURIComponent(projectId)}/documents/${encodeURIComponent(documentId)}`)
}

export async function fetchProjectDocumentBlob(
  projectId: string,
  documentId: string,
  download = false
): Promise<{ blob: Blob; contentType: string }> {
  const token = localStorage.getItem('dc_token')
  const resp = await fetch(
    `/api/ai/v2/projects/${encodeURIComponent(projectId)}/documents/${encodeURIComponent(documentId)}/content?download=${download}`,
    { headers: token ? { Authorization: `Bearer ${token}` } : {} }
  )
  if (!resp.ok) throw new Error(`HTTP_${resp.status}`)
  const contentType = resp.headers.get('content-type') || 'application/octet-stream'
  return { blob: await resp.blob(), contentType }
}

export async function listProjectThreadFiles(
  projectId: string,
  params?: { offset?: number; threadLimit?: number; fileLimit?: number }
): Promise<{ groups: ThreadFileGroup[]; next_offset: number | null; truncated: boolean }> {
  return (await http.get(`/ai/v2/projects/${encodeURIComponent(projectId)}/thread-files`, { params })) as any
}

// ==================== 回收站 ====================

export async function listTrashDocuments(
  params?: { limit?: number; offset?: number }
): Promise<{ documents: TrashDocument[]; total: number; limit: number; offset: number }> {
  return (await http.get('/ai/v2/trash/documents', { params })) as any
}

export async function restoreTrashDocument(
  documentId: string,
  projectId?: string | null
): Promise<{ outcome: 'restored' | 'merged'; document: ProjectDocument }> {
  return (await http.post(`/ai/v2/trash/documents/${encodeURIComponent(documentId)}/restore`, {
    projectId: projectId || undefined,
  })) as any
}

export async function purgeTrashDocument(documentId: string): Promise<void> {
  await http.post(`/ai/v2/trash/documents/${encodeURIComponent(documentId)}/purge`)
}

export async function purgeAllTrash(): Promise<{ purged: number }> {
  return (await http.post('/ai/v2/trash/purge')) as any
}
