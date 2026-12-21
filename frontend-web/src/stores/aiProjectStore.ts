import { reactive, computed } from 'vue'
import {
  archiveProject,
  createProject,
  deleteProject,
  getProjectsConfig,
  listProjectConversations,
  listProjects,
  patchProject,
  restoreProject,
  type ProjectItem,
  type ProjectsConfig,
} from '../api/aiProjects'
import { moveConversationToProject, type ConversationItem } from '../api/aiV2'
import { account } from '../api/session'

export type AssistantViewMode = 'chat' | 'project' | 'trash'
export type ProjectDetailTab = 'threads' | 'instructions' | 'documents'

export const aiProjectState = reactive({
  projects: [] as ProjectItem[],
  loadingProjects: false,
  showArchivedProjects: false,
  config: {
    instructions_max_bytes: 8192,
    trash_retention_days: 30,
  } as ProjectsConfig,

  expandedProjectIds: [] as string[],
  projectConversations: {} as Record<string, ConversationItem[]>,
  loadingProjectConversations: {} as Record<string, boolean>,

  viewMode: 'chat' as AssistantViewMode,
  activeProjectId: '',
  activeProjectTab: 'threads' as ProjectDetailTab,

  /** 紧凑侧栏当前选择的新建会话目标项目 */
  compactProjectId: '' as string,
})

export const activeProjects = computed(() =>
  aiProjectState.projects.filter((p) => p.status === 'active')
)

export const visibleProjects = computed(() =>
  aiProjectState.projects.filter((p) =>
    aiProjectState.showArchivedProjects ? p.status === 'archived' : p.status === 'active'
  )
)

export const currentProject = computed(
  () => aiProjectState.projects.find((p) => p.id === aiProjectState.activeProjectId) || null
)

export function findProjectById(projectId?: string | null): ProjectItem | null {
  if (!projectId) return null
  return aiProjectState.projects.find((p) => p.id === projectId) || null
}

export function findConversationInProjects(conversationId: string): ConversationItem | null {
  for (const list of Object.values(aiProjectState.projectConversations)) {
    const found = list.find((c) => c.id === conversationId)
    if (found) return found
  }
  return null
}

export async function loadProjects() {
  if (!account.value) {
    aiProjectState.projects = []
    return
  }
  aiProjectState.loadingProjects = true
  try {
    const [items, cfg] = await Promise.all([
      listProjects().catch(() => [] as ProjectItem[]),
      getProjectsConfig().catch(() => aiProjectState.config),
    ])
    aiProjectState.projects = items
    aiProjectState.config = cfg
    if (
      aiProjectState.compactProjectId &&
      !items.some((p) => p.id === aiProjectState.compactProjectId && p.status === 'active')
    ) {
      aiProjectState.compactProjectId = ''
    }
  } finally {
    aiProjectState.loadingProjects = false
  }
}

export async function loadProjectConversations(projectId: string) {
  if (!projectId || !account.value) return
  aiProjectState.loadingProjectConversations[projectId] = true
  try {
    aiProjectState.projectConversations[projectId] = await listProjectConversations(projectId, { limit: 100 })
  } finally {
    aiProjectState.loadingProjectConversations[projectId] = false
  }
}

export function toggleProjectExpanded(projectId: string) {
  const idx = aiProjectState.expandedProjectIds.indexOf(projectId)
  if (idx >= 0) {
    aiProjectState.expandedProjectIds.splice(idx, 1)
  } else {
    aiProjectState.expandedProjectIds.push(projectId)
    void loadProjectConversations(projectId)
  }
}

export function openProjectView(projectId: string, tab: ProjectDetailTab = 'threads') {
  aiProjectState.activeProjectId = projectId
  aiProjectState.activeProjectTab = tab
  aiProjectState.viewMode = 'project'
  void loadProjectConversations(projectId)
}

export function openTrashView() {
  aiProjectState.viewMode = 'trash'
}

export function openChatView() {
  aiProjectState.viewMode = 'chat'
}

export async function createNewProject(name: string, instructions = ''): Promise<ProjectItem> {
  const created = await createProject({ name: name.trim(), instructions })
  aiProjectState.projects.unshift(created)
  aiProjectState.projectConversations[created.id] = []
  return created
}

export async function renameExistingProject(projectId: string, name: string): Promise<ProjectItem> {
  const updated = await patchProject(projectId, { name: name.trim() })
  replaceProject(updated)
  return updated
}

export async function archiveExistingProject(projectId: string): Promise<ProjectItem> {
  const updated = await archiveProject(projectId)
  replaceProject(updated)
  if (aiProjectState.compactProjectId === projectId) {
    aiProjectState.compactProjectId = ''
  }
  return updated
}

export async function restoreExistingProject(projectId: string): Promise<ProjectItem> {
  const updated = await restoreProject(projectId)
  replaceProject(updated)
  return updated
}

export async function removeExistingProject(projectId: string): Promise<void> {
  await deleteProject(projectId)
  aiProjectState.projects = aiProjectState.projects.filter((p) => p.id !== projectId)
  delete aiProjectState.projectConversations[projectId]
  const expIdx = aiProjectState.expandedProjectIds.indexOf(projectId)
  if (expIdx >= 0) aiProjectState.expandedProjectIds.splice(expIdx, 1)
  if (aiProjectState.activeProjectId === projectId) {
    aiProjectState.activeProjectId = ''
    if (aiProjectState.viewMode === 'project') {
      aiProjectState.viewMode = 'chat'
    }
  }
  if (aiProjectState.compactProjectId === projectId) {
    aiProjectState.compactProjectId = ''
  }
}

export async function moveConversation(
  conversationId: string,
  targetProjectId: string | null,
  previousProjectId?: string | null
): Promise<ConversationItem> {
  const updated = await moveConversationToProject(conversationId, targetProjectId)
  if (previousProjectId && aiProjectState.projectConversations[previousProjectId]) {
    aiProjectState.projectConversations[previousProjectId] = aiProjectState.projectConversations[
      previousProjectId
    ].filter((c) => c.id !== conversationId)
  }
  if (targetProjectId) {
    await loadProjectConversations(targetProjectId)
  }
  return updated
}

export function replaceProject(updated: ProjectItem) {
  const idx = aiProjectState.projects.findIndex((p) => p.id === updated.id)
  if (idx >= 0) {
    aiProjectState.projects[idx] = updated
  } else {
    aiProjectState.projects.unshift(updated)
  }
}

export function resetProjectState() {
  aiProjectState.projects = []
  aiProjectState.loadingProjects = false
  aiProjectState.showArchivedProjects = false
  aiProjectState.expandedProjectIds = []
  aiProjectState.projectConversations = {}
  aiProjectState.loadingProjectConversations = {}
  aiProjectState.viewMode = 'chat'
  aiProjectState.activeProjectId = ''
  aiProjectState.activeProjectTab = 'threads'
  aiProjectState.compactProjectId = ''
}
