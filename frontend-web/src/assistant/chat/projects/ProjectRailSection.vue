<template>
  <section class="proj-rail" aria-label="项目列表">
    <div class="proj-rail-head">
      <span class="proj-rail-label">{{ ps.showArchivedProjects ? '已归档项目' : '项目' }}</span>
      <div class="proj-rail-acts">
        <button
          v-if="hasArchivedProjects || ps.showArchivedProjects"
          class="proj-mode-btn"
          @click="ps.showArchivedProjects = !ps.showArchivedProjects"
        >
          {{ ps.showArchivedProjects ? '返回' : '归档' }}
        </button>
        <button class="ic proj-add" title="新建项目" aria-label="新建项目" @click="openCreate">
          <PlusOutlined />
        </button>
      </div>
    </div>

    <div v-if="ps.loadingProjects && !visibleProjects.length" class="proj-hint">读取中…</div>
    <div v-else-if="!visibleProjects.length && !ps.showArchivedProjects" class="historyrow proj-new-row">
      <button @click="openCreate">
        <PlusOutlined class="proj-ico muted" />
        <span>新建项目</span>
      </button>
    </div>
    <div v-else-if="!visibleProjects.length" class="proj-hint">暂无已归档项目</div>

    <div v-for="p in visibleProjects" :key="p.id" class="proj-group">
      <div
        class="historyrow proj-row"
        :class="{ chosen: ps.viewMode === 'project' && ps.activeProjectId === p.id }"
      >
        <button
          class="proj-toggle"
          :title="isExpanded(p.id) ? '收起会话' : '展开会话'"
          :aria-label="isExpanded(p.id) ? '收起项目会话' : '展开项目会话'"
          @click.stop="toggleProjectExpanded(p.id)"
        >
          <FolderOpenOutlined v-if="isExpanded(p.id)" />
          <FolderOutlined v-else />
        </button>
        <button class="proj-name" :title="p.name" @click="openProject(p.id)">
          <span class="proj-label">{{ p.name }}</span>
          <span v-if="p.status === 'archived'" class="proj-tag">归档</span>
        </button>
        <a-dropdown :trigger="['click']" placement="bottomRight">
          <button class="ic" aria-label="项目操作" @click.stop><MoreOutlined /></button>
          <template #overlay>
            <a-menu @click="({ key }: any) => handleProjectAction(key, p)">
              <a-menu-item key="open">打开项目</a-menu-item>
              <a-menu-item key="new-chat" v-if="p.status === 'active'">在此项目新建对话</a-menu-item>
              <a-menu-item key="rename">重命名</a-menu-item>
              <a-menu-item key="archive" v-if="p.status === 'active'">归档项目</a-menu-item>
              <a-menu-item key="restore" v-else>恢复项目</a-menu-item>
              <a-menu-item key="delete" danger>删除项目</a-menu-item>
            </a-menu>
          </template>
        </a-dropdown>
      </div>

      <div v-if="isExpanded(p.id)" class="proj-children">
        <div v-if="ps.loadingProjectConversations[p.id]" class="proj-hint">加载中…</div>
        <div v-else-if="!(ps.projectConversations[p.id]?.length)" class="proj-hint">暂无会话</div>
        <div
          v-for="c in ps.projectConversations[p.id] || []"
          :key="c.id"
          class="historyrow proj-child"
          :class="{ chosen: ps.viewMode === 'chat' && s.activeId === c.id }"
        >
          <button :title="c.title" @click="emit('select-conversation', c.id)">{{ c.title }}</button>
          <a-dropdown :trigger="['click']" placement="bottomRight">
            <button class="ic" aria-label="会话操作" @click.stop><MoreOutlined /></button>
            <template #overlay>
              <a-menu @click="({ key }: any) => handleConvAction(key, c)">
                <a-menu-item key="rename">重命名</a-menu-item>
                <a-menu-item key="unassign">移出项目</a-menu-item>
                <a-sub-menu key="move" title="移动到其他项目" v-if="otherActiveProjects(p.id).length">
                  <a-menu-item
                    v-for="target in otherActiveProjects(p.id)"
                    :key="'move:' + target.id"
                  >
                    {{ target.name }}
                  </a-menu-item>
                </a-sub-menu>
                <a-menu-item key="delete" danger>删除</a-menu-item>
              </a-menu>
            </template>
          </a-dropdown>
        </div>
      </div>
    </div>

    <a-modal
      v-model:open="createOpen"
      title="新建项目"
      ok-text="创建项目"
      cancel-text="取消"
      :confirm-loading="saving"
      @ok="submitCreate"
    >
      <a-form layout="vertical">
        <a-form-item label="项目名称" required>
          <a-input
            v-model:value="formName"
            maxlength="128"
            placeholder="例如：主数据质量专项治理"
            @pressEnter="submitCreate"
          />
        </a-form-item>
        <a-form-item label="项目指令（可选）">
          <a-textarea
            v-model:value="formInstructions"
            :rows="4"
            placeholder="填写适用于该项目全部会话的背景、口径与治理规范"
          />
        </a-form-item>
      </a-form>
    </a-modal>

    <a-modal
      v-model:open="renameOpen"
      title="重命名项目"
      ok-text="保存名称"
      cancel-text="取消"
      :confirm-loading="saving"
      @ok="submitRename"
    >
      <a-input v-model:value="renameValue" maxlength="128" @pressEnter="submitRename" />
    </a-modal>
  </section>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { Modal, message } from 'ant-design-vue'
import {
  FolderOpenOutlined,
  FolderOutlined,
  MoreOutlined,
  PlusOutlined,
} from '@ant-design/icons-vue'
import {
  activeProjects,
  aiProjectState as ps,
  archiveExistingProject,
  createNewProject,
  moveConversation,
  openProjectView,
  removeExistingProject,
  renameExistingProject,
  restoreExistingProject,
  toggleProjectExpanded,
  visibleProjects,
} from '../../../stores/aiProjectStore'
import { aiV2State as s, loadModelsAndConversations } from '../../../stores/aiV2Store'
import type { ProjectItem } from '../../../api/aiProjects'
import type { ConversationItem } from '../../../api/aiV2'

const emit = defineEmits<{
  (e: 'select-conversation', id: string): void
  (e: 'new-project-chat', projectId: string): void
  (e: 'conversation-action', key: string, c: ConversationItem): void
  (e: 'close-narrow'): void
}>()

const hasArchivedProjects = computed(() => ps.projects.some((p) => p.status === 'archived'))

const createOpen = ref(false)
const formName = ref('')
const formInstructions = ref('')
const renameOpen = ref(false)
const renameTarget = ref<ProjectItem | null>(null)
const renameValue = ref('')
const saving = ref(false)

function isExpanded(id: string) {
  return ps.expandedProjectIds.includes(id)
}

function otherActiveProjects(currentId: string) {
  return activeProjects.value.filter((p) => p.id !== currentId)
}

function openCreate() {
  formName.value = ''
  formInstructions.value = ''
  createOpen.value = true
}

async function submitCreate() {
  if (!formName.value.trim()) return message.warning('请输入项目名称')
  saving.value = true
  try {
    const created = await createNewProject(formName.value, formInstructions.value)
    createOpen.value = false
    openProjectView(created.id, 'threads')
    emit('close-narrow')
    message.success('项目已创建')
  } finally {
    saving.value = false
  }
}

function openProject(id: string) {
  openProjectView(id, 'threads')
  emit('close-narrow')
}

async function handleProjectAction(key: string, p: ProjectItem) {
  if (key === 'open') return openProject(p.id)
  if (key === 'new-chat') {
    emit('new-project-chat', p.id)
    return
  }
  if (key === 'rename') {
    renameTarget.value = p
    renameValue.value = p.name
    renameOpen.value = true
    return
  }
  if (key === 'archive') {
    await archiveExistingProject(p.id)
    message.success('项目已归档，仍可只读查看')
    return
  }
  if (key === 'restore') {
    await restoreExistingProject(p.id)
    message.success('项目已恢复为活跃状态')
    return
  }
  if (key === 'delete') {
    Modal.confirm({
      title: `删除项目「${p.name}」？`,
      content: '项目文档将移入回收站保留，项目内会话将转为未归属普通会话。',
      okText: '删除项目',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        await removeExistingProject(p.id)
        await loadModelsAndConversations()
        message.success('项目已删除')
      },
    })
  }
}

async function submitRename() {
  if (!renameTarget.value || !renameValue.value.trim()) return
  saving.value = true
  try {
    await renameExistingProject(renameTarget.value.id, renameValue.value)
    renameOpen.value = false
    message.success('项目名称已保存')
  } finally {
    saving.value = false
  }
}

async function handleConvAction(key: string, c: ConversationItem) {
  if (key === 'unassign') {
    await moveConversation(c.id, null, c.projectId)
    await loadModelsAndConversations()
    message.success('会话已移出项目')
    return
  }
  if (key.startsWith('move:')) {
    const targetId = key.slice(5)
    await moveConversation(c.id, targetId, c.projectId)
    await loadModelsAndConversations()
    message.success('会话已移动到目标项目')
    return
  }
  emit('conversation-action', key, c)
}
</script>

<style scoped>
.proj-rail {
  margin-bottom: 6px;
}
.proj-rail-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 6px 2px 4px 10px;
}
.proj-rail-label {
  font-size: 12px;
  color: var(--muted);
}
.proj-rail-acts {
  display: flex;
  align-items: center;
  gap: 2px;
}
.proj-mode-btn {
  font-size: 11.5px;
  color: var(--muted);
  padding: 2px 6px;
  border-radius: 6px;
}
.proj-mode-btn:hover {
  background: var(--rail-bg-hover);
  color: var(--ink);
}
.proj-add {
  width: 24px !important;
  height: 24px !important;
  font-size: 13px !important;
  opacity: 0.75;
}
.proj-add:hover {
  opacity: 1;
}
.proj-hint {
  color: var(--color-faint);
  font-size: 12px;
  padding: 5px 11px;
}
.proj-new-row > button {
  display: flex !important;
  align-items: center;
  gap: 8px;
  color: var(--muted);
  padding: 8px 11px !important;
  font-size: 13px !important;
}
.proj-new-row:hover > button {
  color: var(--ink);
}
.proj-row {
  padding-left: 3px;
}
.proj-toggle {
  width: 28px;
  height: 32px;
  flex: none !important;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 0 !important;
  font-size: 14px;
  color: var(--muted);
  border-radius: 6px;
}
.proj-toggle:hover {
  color: var(--ink);
}
.proj-row.chosen .proj-toggle {
  color: var(--color-info);
}
.proj-name {
  display: flex !important;
  align-items: center;
  gap: 6px;
  padding: 8px 4px 8px 2px !important;
  min-width: 0;
  flex: 1;
  text-align: left;
  font-size: 13.5px;
}
.proj-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.proj-tag {
  font-size: 10px;
  color: var(--muted);
  background: var(--color-surface-3);
  border-radius: 4px;
  padding: 0 5px;
  line-height: 16px;
  flex-shrink: 0;
}
.proj-children {
  margin: 1px 0 4px 16px;
  padding-left: 8px;
  border-left: 1px solid rgba(104, 159, 255, 0.12);
  display: flex;
  flex-direction: column;
  gap: 1px;
}
.proj-child > button:first-child {
  padding: 6px 0 6px 8px !important;
  font-size: 13px !important;
  color: var(--color-text-dim);
}
.proj-child.chosen > button:first-child {
  color: var(--color-info);
}
.proj-ico.muted {
  font-size: 13px;
  color: var(--muted);
}
</style>
