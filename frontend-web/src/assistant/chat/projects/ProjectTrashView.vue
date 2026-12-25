<template>
  <div class="trash-shell">
    <div class="trash-canvas">
      <header class="trash-head">
        <div>
          <h1>文档回收站</h1>
          <p>
            已删除的项目文档保留 {{ retentionDays }} 天，期间可恢复至原项目或指定其他活跃项目。
          </p>
        </div>
        <div class="trash-acts">
          <button class="ghost-btn" @click="loadTrash">刷新</button>
          <button class="ghost-btn danger" :disabled="!documents.length" @click="emptyAll">
            清空回收站
          </button>
        </div>
      </header>

      <a-spin v-if="loading" />
      <div v-else-if="!documents.length" class="empty-ledger">
        <DeleteOutlined class="empty-ico" />
        <p>回收站当前为空</p>
        <small>从项目文档架删除的文件会暂存此处，不会立即永久清除</small>
      </div>
      <div v-else class="ledger">
        <div v-for="doc in documents" :key="doc.id" class="ledger-row">
          <div class="trash-main">
            <div class="trash-title">
              <FileTextOutlined class="doc-ico" />
              <strong>{{ doc.name }}</strong>
              <span class="days-pill" :class="{ urgent: remainingDays(doc.trashed_at) <= 5 }">
                剩余 {{ remainingDays(doc.trashed_at) }} 天
              </span>
            </div>
            <div class="trash-meta">
              <span>来源：{{ doc.trash_origin?.project_name || '已删除项目' }}</span>
              <span class="mono">{{ formatBytes(doc.size_bytes) }}</span>
              <span class="mono">删除于 {{ formatDate(doc.trashed_at) }}</span>
            </div>
          </div>
          <div class="row-acts">
            <button class="row-btn primary" @click="handleRestore(doc)">恢复文档</button>
            <button class="row-btn danger" @click="handlePurge(doc)">永久删除</button>
          </div>
        </div>
      </div>
    </div>

    <a-modal
      v-model:open="pickTargetOpen"
      title="选择恢复目标项目"
      ok-text="恢复到所选项目"
      cancel-text="取消"
      :confirm-loading="restoring"
      @ok="confirmRestoreToTarget"
    >
      <p style="margin-bottom: 10px">原项目已归档或已删除，请选择一个活跃项目来恢复「{{ restoreTarget?.name }}」：</p>
      <a-select
        v-model:value="targetProjectId"
        style="width: 100%"
        placeholder="请选择目标活跃项目"
        :options="activeProjectOptions"
      />
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { Modal, message } from 'ant-design-vue'
import { DeleteOutlined, FileTextOutlined } from '@ant-design/icons-vue'
import {
  listTrashDocuments,
  purgeAllTrash,
  purgeTrashDocument,
  restoreTrashDocument,
  type TrashDocument,
} from '../../../api/aiProjects'
import { activeProjects, aiProjectState as ps } from '../../../stores/aiProjectStore'

const documents = ref<TrashDocument[]>([])
const loading = ref(false)
const pickTargetOpen = ref(false)
const restoreTarget = ref<TrashDocument | null>(null)
const targetProjectId = ref<string>()
const restoring = ref(false)

const retentionDays = computed(() => ps.config.trash_retention_days || 30)
const activeProjectOptions = computed(() => activeProjects.value.map((p) => ({ value: p.id, label: p.name })))

onMounted(() => {
  void loadTrash()
})

async function loadTrash() {
  loading.value = true
  try {
    const res = await listTrashDocuments({ limit: 200, offset: 0 })
    documents.value = res.documents || []
  } catch {
    documents.value = []
  } finally {
    loading.value = false
  }
}

async function handleRestore(doc: TrashDocument) {
  const originId = doc.trash_origin?.project_id
  const originActive = originId && activeProjects.value.some((p) => p.id === originId)
  if (!originActive) {
    if (!activeProjects.value.length) {
      message.warning('当前没有活跃项目，请先新建一个项目后再恢复')
      return
    }
    restoreTarget.value = doc
    targetProjectId.value = activeProjects.value[0].id
    pickTargetOpen.value = true
    return
  }
  const res = await restoreTrashDocument(doc.id)
  message.success(res.outcome === 'merged' ? '目标项目已存在相同文档，已自动合并' : '文档已恢复至原项目')
  await loadTrash()
}

async function confirmRestoreToTarget() {
  if (!restoreTarget.value || !targetProjectId.value) return
  restoring.value = true
  try {
    const res = await restoreTrashDocument(restoreTarget.value.id, targetProjectId.value)
    pickTargetOpen.value = false
    message.success(res.outcome === 'merged' ? '目标项目已存在相同文档，已自动合并' : '文档已恢复')
    await loadTrash()
  } finally {
    restoring.value = false
  }
}

function handlePurge(doc: TrashDocument) {
  Modal.confirm({
    title: `永久删除「${doc.name}」？`,
    content: '此操作不可恢复。',
    okText: '永久删除',
    okButtonProps: { danger: true },
    cancelText: '取消',
    onOk: async () => {
      await purgeTrashDocument(doc.id)
      message.success('已永久删除')
      await loadTrash()
    },
  })
}

function emptyAll() {
  Modal.confirm({
    title: '清空回收站？',
    content: `将立即永久删除回收站中的全部 ${documents.value.length} 份文档，此操作不可恢复。`,
    okText: '立即清空',
    okButtonProps: { danger: true },
    cancelText: '取消',
    onOk: async () => {
      const res = await purgeAllTrash()
      message.success(`已永久删除 ${res.purged || 0} 份文档`)
      await loadTrash()
    },
  })
}

function remainingDays(trashedAt: string) {
  if (!trashedAt) return retentionDays.value
  const elapsedDays = (Date.now() - new Date(trashedAt).getTime()) / 86400000
  return Math.max(0, Math.ceil(retentionDays.value - elapsedDays))
}

function formatBytes(bytes: number) {
  if (!bytes) return '0 B'
  const units = ['B', 'KB', 'MB', 'GB']
  let v = bytes
  let i = 0
  while (v >= 1024 && i < units.length - 1) {
    v /= 1024
    i++
  }
  return `${v.toFixed(i === 0 ? 0 : 1)} ${units[i]}`
}

function formatDate(raw?: string) {
  if (!raw) return '-'
  return raw.replace('T', ' ').slice(0, 16)
}
</script>

<style scoped>
.trash-shell {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  scrollbar-width: thin;
}
.trash-canvas {
  width: min(880px, calc(100% - 64px));
  margin: 0 auto;
  padding: 20px 0 48px;
}
.trash-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 20px;
}
.trash-head h1 {
  margin: 0 0 6px;
  font-size: 22px;
  font-weight: 650;
  letter-spacing: -0.4px;
  color: var(--color-foreground);
}
.trash-head p {
  margin: 0;
  font-size: 13px;
  color: var(--color-text-muted);
}
.trash-acts {
  display: flex;
  gap: 8px;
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
}
.ghost-btn:hover:not(:disabled) {
  background: var(--color-surface-3);
  border-color: var(--color-border-strong);
  color: var(--color-foreground);
}
.ghost-btn.danger:hover:not(:disabled) {
  border-color: rgba(248, 113, 113, 0.5);
  background: rgba(248, 113, 113, 0.12);
  color: var(--color-destructive);
}
.empty-ledger {
  padding: 48px 20px;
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
  gap: 14px;
  padding: 14px 16px;
  border-bottom: 1px solid var(--color-border);
}
.ledger-row:last-child {
  border-bottom: 0;
}
.ledger-row:hover {
  background: var(--color-surface-2);
}
.trash-main {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
  flex: 1;
}
.trash-title {
  display: flex;
  align-items: center;
  gap: 8px;
}
.doc-ico {
  color: var(--color-text-muted);
}
.trash-title strong {
  font-size: 14px;
  font-weight: 500;
  color: var(--color-foreground);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.days-pill {
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 1px 7px;
  border-radius: 99px;
  background: var(--color-surface-3);
  color: var(--color-text-muted);
  flex-shrink: 0;
}
.days-pill.urgent {
  background: rgba(251, 191, 36, 0.14);
  color: var(--color-warning);
}
.trash-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 14px;
  font-size: 12px;
  color: var(--color-text-muted);
}
.mono {
  font-family: var(--font-mono);
}
.row-acts {
  display: flex;
  gap: 6px;
  flex-shrink: 0;
}
.row-btn {
  height: 28px;
  padding: 0 10px;
  border-radius: 6px;
  font-size: 12.5px;
  color: var(--color-text-dim);
}
.row-btn.primary {
  background: var(--brand-soft);
  color: var(--color-info);
}
.row-btn.primary:hover {
  background: rgba(22, 93, 255, 0.28);
}
.row-btn.danger:hover {
  background: rgba(248, 113, 113, 0.14);
  color: var(--color-destructive);
}
</style>
