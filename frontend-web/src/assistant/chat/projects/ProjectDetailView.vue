<template>
  <div class="proj-shell" v-if="project">
    <div class="proj-canvas">
      <header class="proj-hero">
        <div class="proj-hero-top">
          <div class="proj-identity">
            <span class="proj-emblem" :class="{ archived: project.status === 'archived' }">
              <FolderOpenOutlined />
            </span>
            <div class="proj-heading">
              <div class="proj-title-row">
                <h1>{{ project.name }}</h1>
                <span v-if="project.status === 'archived'" class="status-pill archived">已归档 · 只读</span>
                <span v-else class="status-pill active">活跃项目</span>
              </div>
              <p class="proj-sub">
                <span>{{ convCount }} 段会话</span>
                <span>{{ hasInstructions ? '已配置项目指令' : '尚未配置指令' }}</span>
                <span>更新于 {{ formatDate(project.updated_at) }}</span>
              </p>
            </div>
          </div>

          <div class="proj-hero-acts">
            <button class="ghost-btn" @click="openRename">重命名</button>
            <button v-if="project.status === 'active'" class="ghost-btn" @click="archive">归档</button>
            <button v-else class="ghost-btn accent" @click="restore">恢复活跃</button>
            <button class="ghost-btn danger" @click="remove">删除</button>
          </div>
        </div>

        <div v-if="project.status === 'active'" class="proj-composer" :class="{ busy: sending }">
          <textarea
            v-model="quickText"
            rows="2"
            :disabled="sending"
            placeholder="在此项目中直接发起新对话，项目指令、记忆与文档架将自动生效…"
            @keydown.enter.exact.prevent="startQuickChat"
          />
          <div class="proj-composer-bar">
            <span class="composer-hint">按 Enter 发送，Shift + Enter 换行</span>
            <button
              class="primary-send"
              :disabled="sending || !quickText.trim()"
              @click="startQuickChat"
            >
              <ArrowUpOutlined /> {{ sending ? '创建中…' : '开始对话' }}
            </button>
          </div>
        </div>
        <div v-else class="archived-banner">
          该项目已归档：已有会话仍可继续阅读与运行，文档架保持只读；如需上传或编辑，请先恢复项目。
        </div>
      </header>

      <nav class="proj-nav" role="tablist" aria-label="项目分区">
        <button
          role="tab"
          :aria-selected="ps.activeProjectTab === 'threads'"
          :class="{ on: ps.activeProjectTab === 'threads' }"
          @click="ps.activeProjectTab = 'threads'"
        >
          会话
          <span class="nav-count">{{ convCount }}</span>
        </button>
        <button
          role="tab"
          :aria-selected="ps.activeProjectTab === 'instructions'"
          :class="{ on: ps.activeProjectTab === 'instructions' }"
          @click="ps.activeProjectTab = 'instructions'"
        >
          指令与记忆
        </button>
        <button
          role="tab"
          :aria-selected="ps.activeProjectTab === 'documents'"
          :class="{ on: ps.activeProjectTab === 'documents' }"
          @click="ps.activeProjectTab = 'documents'"
        >
          文档架
        </button>
      </nav>

      <div class="proj-body">
        <ProjectThreadsTab
          v-if="ps.activeProjectTab === 'threads'"
          :project="project"
          @open-conversation="emit('open-conversation', $event)"
        />
        <ProjectInstructionsTab
          v-else-if="ps.activeProjectTab === 'instructions'"
          :project="project"
        />
        <ProjectDocumentsTab
          v-else
          :project="project"
          @open-conversation="emit('open-conversation', $event)"
        />
      </div>
    </div>

    <a-modal
      v-model:open="renameOpen"
      title="重命名项目"
      ok-text="保存名称"
      cancel-text="取消"
      @ok="submitRename"
    >
      <a-input v-model:value="renameVal" maxlength="128" @pressEnter="submitRename" />
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { Modal, message } from 'ant-design-vue'
import { ArrowUpOutlined, FolderOpenOutlined } from '@ant-design/icons-vue'
import {
  aiProjectState as ps,
  archiveExistingProject,
  currentProject,
  openChatView,
  removeExistingProject,
  renameExistingProject,
  restoreExistingProject,
} from '../../../stores/aiProjectStore'
import { blankChat, loadModelsAndConversations, sendV2Message } from '../../../stores/aiV2Store'
import ProjectThreadsTab from './ProjectThreadsTab.vue'
import ProjectInstructionsTab from './ProjectInstructionsTab.vue'
import ProjectDocumentsTab from './ProjectDocumentsTab.vue'

const emit = defineEmits<{ (e: 'open-conversation', id: string): void }>()

const project = computed(() => currentProject.value)
const convCount = computed(() => (project.value ? (ps.projectConversations[project.value.id] || []).length : 0))
const hasInstructions = computed(() => Boolean(project.value?.instructions?.trim()))

const quickText = ref('')
const sending = ref(false)
const renameOpen = ref(false)
const renameVal = ref('')

async function startQuickChat() {
  if (!project.value || !quickText.value.trim() || sending.value) return
  sending.value = true
  try {
    const text = quickText.value.trim()
    quickText.value = ''
    blankChat()
    openChatView()
    await sendV2Message(text, project.value.id)
  } finally {
    sending.value = false
  }
}

function openRename() {
  if (!project.value) return
  renameVal.value = project.value.name
  renameOpen.value = true
}

async function submitRename() {
  if (!project.value || !renameVal.value.trim()) return
  await renameExistingProject(project.value.id, renameVal.value)
  renameOpen.value = false
  message.success('项目名称已保存')
}

async function archive() {
  if (!project.value) return
  await archiveExistingProject(project.value.id)
  message.success('项目已归档')
}

async function restore() {
  if (!project.value) return
  await restoreExistingProject(project.value.id)
  message.success('项目已恢复活跃')
}

function remove() {
  if (!project.value) return
  const target = project.value
  Modal.confirm({
    title: `删除项目「${target.name}」？`,
    content: '项目文档将移入回收站保留，项目内会话将转为未归属普通会话。',
    okText: '删除项目',
    okButtonProps: { danger: true },
    cancelText: '取消',
    onOk: async () => {
      await removeExistingProject(target.id)
      await loadModelsAndConversations()
      message.success('项目已删除')
    },
  })
}

function formatDate(raw?: string) {
  if (!raw) return '刚刚'
  return raw.replace('T', ' ').slice(0, 16)
}
</script>

<style scoped>
.proj-shell {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  scrollbar-width: thin;
}
.proj-canvas {
  width: min(880px, calc(100% - 64px));
  margin: 0 auto;
  padding: 18px 0 48px;
}
.proj-hero {
  display: flex;
  flex-direction: column;
  gap: 18px;
  margin-bottom: 22px;
}
.proj-hero-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}
.proj-identity {
  display: flex;
  align-items: flex-start;
  gap: 14px;
  min-width: 0;
  flex: 1;
}
.proj-emblem {
  width: 42px;
  height: 42px;
  border-radius: 12px;
  background: var(--brand-soft);
  border: 1px solid rgba(104, 159, 255, 0.28);
  color: var(--color-info);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 20px;
  flex-shrink: 0;
}
.proj-emblem.archived {
  background: var(--color-surface-2);
  border-color: var(--color-border);
  color: var(--color-text-muted);
}
.proj-heading {
  min-width: 0;
  flex: 1;
}
.proj-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.proj-title-row h1 {
  margin: 0;
  font-size: 22px;
  font-weight: 650;
  letter-spacing: -0.4px;
  line-height: 1.3;
  color: var(--color-foreground);
}
.status-pill {
  font-size: 11.5px;
  padding: 2px 9px;
  border-radius: 99px;
  font-weight: 500;
}
.status-pill.active {
  background: rgba(74, 222, 128, 0.12);
  color: var(--color-success);
  border: 1px solid rgba(74, 222, 128, 0.26);
}
.status-pill.archived {
  background: var(--color-surface-2);
  color: var(--color-text-muted);
  border: 1px solid var(--color-border);
}
.proj-sub {
  margin: 6px 0 0;
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  font-size: 12.5px;
  color: var(--color-text-muted);
}
.proj-hero-acts {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}
.ghost-btn {
  height: 32px;
  padding: 0 12px;
  border-radius: 8px;
  font-size: 13px;
  color: var(--color-text-dim);
  border: 1px solid var(--color-border);
  background: var(--color-surface-1);
  transition: border-color 0.15s, background 0.15s, color 0.15s;
}
.ghost-btn:hover {
  border-color: var(--color-border-strong);
  background: var(--color-surface-3);
  color: var(--color-foreground);
}
.ghost-btn.accent {
  border-color: rgba(104, 159, 255, 0.45);
  color: var(--color-info);
  background: var(--brand-soft);
}
.ghost-btn.danger:hover {
  border-color: rgba(248, 113, 113, 0.5);
  color: var(--color-destructive);
  background: rgba(248, 113, 113, 0.1);
}
.proj-composer {
  border: 1px solid var(--color-border-strong);
  border-radius: 16px;
  background: var(--color-surface-2);
  padding: 12px 14px 10px;
  box-shadow: 0 6px 24px rgba(0, 0, 0, 0.24);
  transition: border-color 0.18s, box-shadow 0.18s;
}
.proj-composer:focus-within {
  border-color: var(--color-ring);
  box-shadow: 0 6px 24px rgba(0, 0, 0, 0.28), 0 0 0 2px rgba(104, 159, 255, 0.18);
}
.proj-composer textarea {
  display: block;
  width: 100%;
  resize: none;
  border: 0;
  outline: none;
  background: transparent;
  color: var(--color-foreground);
  font: inherit;
  font-size: 14px;
  line-height: 1.55;
}
.proj-composer textarea::placeholder {
  color: var(--color-faint);
}
.proj-composer-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 8px;
}
.composer-hint {
  font-size: 12px;
  color: var(--color-faint);
}
.primary-send {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 14px;
  border-radius: 99px;
  background: var(--gradient-primary);
  color: #fff !important;
  font-size: 13px;
  font-weight: 600;
}
.primary-send:disabled {
  opacity: 0.4;
}
.archived-banner {
  padding: 11px 14px;
  border-radius: 10px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
  color: var(--color-text-muted);
  font-size: 13px;
}
.proj-nav {
  display: flex;
  gap: 4px;
  border-bottom: 1px solid var(--color-border);
  margin-bottom: 20px;
}
.proj-nav button {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 7px;
  height: 40px;
  padding: 0 16px;
  font-size: 14px;
  font-weight: 500;
  color: var(--color-text-muted);
  border-radius: 8px 8px 0 0;
  transition: color 0.15s, background 0.15s;
}
.proj-nav button:hover {
  color: var(--color-foreground);
  background: rgba(104, 159, 255, 0.06);
}
.proj-nav button.on {
  color: var(--color-foreground);
  font-weight: 600;
}
.proj-nav button.on::after {
  content: '';
  position: absolute;
  left: 12px;
  right: 12px;
  bottom: -1px;
  height: 2px;
  border-radius: 2px;
  background: var(--color-info);
}
.nav-count {
  font-family: var(--font-mono);
  font-size: 11.5px;
  padding: 0 6px;
  line-height: 18px;
  border-radius: 99px;
  background: var(--color-surface-2);
  color: var(--color-text-muted);
}
.proj-nav button.on .nav-count {
  background: var(--brand-soft);
  color: var(--color-info);
}
.proj-body {
  min-height: 240px;
}
@media (max-width: 720px) {
  .proj-canvas {
    width: calc(100% - 28px);
  }
}
</style>
