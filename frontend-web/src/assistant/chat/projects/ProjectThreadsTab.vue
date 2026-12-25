<template>
  <div class="threads-tab">
    <a-spin v-if="loading" />
    <div v-else-if="!conversations.length" class="empty-ledger">
      <MessageOutlined class="empty-ico" />
      <p>该项目下暂无会话</p>
      <small>点击右上角「新建对话」开始项目会话，或从左侧历史会话菜单将已有会话移入本项目</small>
    </div>
    <div v-else class="ledger">
      <div
        v-for="c in conversations"
        :key="c.id"
        class="ledger-row"
        tabindex="0"
        @click="emit('open-conversation', c.id)"
        @keydown.enter="emit('open-conversation', c.id)"
      >
        <div class="row-main">
          <MessageOutlined class="row-ico" />
          <div class="row-text">
            <strong>{{ c.title }}</strong>
            <span class="row-time">{{ formatDate(c.updatedAt) }}</span>
          </div>
        </div>
        <div class="row-acts" @click.stop>
          <button class="row-btn" @click="unassign(c)">移出项目</button>
          <a-dropdown :trigger="['click']" v-if="otherProjects.length">
            <button class="row-btn">移动到</button>
            <template #overlay>
              <a-menu @click="({ key }: any) => moveTo(c, String(key))">
                <a-menu-item v-for="p in otherProjects" :key="p.id">{{ p.name }}</a-menu-item>
              </a-menu>
            </template>
          </a-dropdown>
          <button class="row-btn danger" @click="remove(c)">删除</button>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { Modal, message } from 'ant-design-vue'
import { MessageOutlined } from '@ant-design/icons-vue'
import type { ProjectItem } from '../../../api/aiProjects'
import type { ConversationItem } from '../../../api/aiV2'
import {
  activeProjects,
  aiProjectState as ps,
  loadProjectConversations,
  moveConversation,
} from '../../../stores/aiProjectStore'
import { deleteV2ConversationById, loadModelsAndConversations } from '../../../stores/aiV2Store'

const props = defineProps<{ project: ProjectItem }>()
const emit = defineEmits<{ (e: 'open-conversation', id: string): void }>()

const conversations = computed(() => ps.projectConversations[props.project.id] || [])
const loading = computed(() => Boolean(ps.loadingProjectConversations[props.project.id]))
const otherProjects = computed(() => activeProjects.value.filter((p) => p.id !== props.project.id))

async function unassign(c: ConversationItem) {
  await moveConversation(c.id, null, props.project.id)
  await loadModelsAndConversations()
  message.success('会话已移出项目')
}

async function moveTo(c: ConversationItem, targetProjectId: string) {
  await moveConversation(c.id, targetProjectId, props.project.id)
  await loadModelsAndConversations()
  message.success('会话已移动到目标项目')
}

function remove(c: ConversationItem) {
  Modal.confirm({
    title: `删除会话「${c.title}」？`,
    okText: '删除会话',
    okButtonProps: { danger: true },
    cancelText: '取消',
    onOk: async () => {
      await deleteV2ConversationById(c.id)
      await loadProjectConversations(props.project.id)
    },
  })
}

function formatDate(raw?: string) {
  if (!raw) return '-'
  return raw.replace('T', ' ').slice(0, 16)
}
</script>

<style scoped>
.empty-ledger {
  padding: 40px 20px;
  text-align: center;
  border: 1px dashed var(--color-border);
  border-radius: 12px;
  background: var(--color-surface-2);
}
.empty-ico {
  font-size: 24px;
  color: var(--color-faint);
  margin-bottom: 8px;
}
.empty-ledger p {
  margin: 0 0 4px;
  font-size: 14px;
  color: var(--color-text-dim);
}
.ledger {
  border: 1px solid var(--color-border);
  border-radius: 12px;
  background: var(--color-surface-1);
  overflow: hidden;
}
.ledger-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 13px 16px;
  border-bottom: 1px solid var(--color-border);
  cursor: pointer;
  transition: background 0.14s;
}
.ledger-row:last-child {
  border-bottom: 0;
}
.ledger-row:hover,
.ledger-row:focus-visible {
  background: var(--color-surface-2);
  outline: none;
}
.row-main {
  display: flex;
  align-items: center;
  gap: 11px;
  min-width: 0;
  flex: 1;
}
.row-ico {
  color: var(--color-info);
  font-size: 15px;
  flex-shrink: 0;
}
.row-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.row-text strong {
  font-size: 14px;
  font-weight: 500;
  color: var(--color-foreground);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.row-time {
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--color-text-muted);
}
.row-acts {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
  opacity: 0.72;
  transition: opacity 0.14s;
}
.ledger-row:hover .row-acts,
.ledger-row:focus-within .row-acts {
  opacity: 1;
}
.row-btn {
  height: 28px;
  padding: 0 10px;
  border-radius: 6px;
  font-size: 12.5px;
  color: var(--color-text-muted);
}
.row-btn:hover {
  background: var(--color-surface-3);
  color: var(--color-info);
}
.row-btn.danger:hover {
  background: rgba(248, 113, 113, 0.14);
  color: var(--color-destructive);
}
</style>
