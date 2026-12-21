<template>
  <div class="docs-tab">
    <section
      class="sheet"
      :class="{ dragging }"
      @dragover.prevent="dragging = !readonly"
      @dragleave.self="dragging = false"
      @drop.prevent="onDrop"
    >
      <div class="sheet-head">
        <div>
          <h3>项目文档架（{{ documents.length }}）</h3>
          <p>项目内全部会话共享的参考文档，运行时自动注入目录索引并支持按需读取。</p>
        </div>
        <div class="head-acts">
          <div v-if="hasFolders" class="view-switch" role="group" aria-label="文档展示模式">
            <button :class="{ on: viewMode === 'tree' }" @click="viewMode = 'tree'">目录视图</button>
            <button :class="{ on: viewMode === 'flat' }" @click="viewMode = 'flat'">列表视图</button>
          </div>
          <template v-if="!readonly">
            <button class="ghost-btn" @click="openPlatformPicker">
              <CloudDownloadOutlined /> 从平台文件中心导入
            </button>
            <button class="primary-btn" :disabled="uploading" @click="fileInput?.click()">
              <UploadOutlined /> {{ uploading ? `上传中 ${uploadPct}%` : '上传文档' }}
            </button>
            <input ref="fileInput" type="file" hidden @change="onFilePick" />
          </template>
        </div>
      </div>

      <div v-if="uploading" class="upload-bar">
        <div class="upload-fill" :style="{ width: uploadPct + '%' }" />
      </div>

      <a-spin v-if="loadingDocs" />
      <div v-else-if="!documents.length" class="drop-empty">
        <FileTextOutlined class="empty-ico" />
        <p>{{ readonly ? '该项目文档架为空' : '将文件拖拽至此区域，或点击上方按钮上传 / 从平台文件中心导入' }}</p>
        <small>支持 Markdown、PDF、Word、Excel、CSV、JSON 等常见治理规范与样表文件</small>
      </div>

      <!-- 目录视图：按原平台文件中心目录路径分组 -->
      <div v-else-if="viewMode === 'tree' && hasFolders" class="folder-groups">
        <div v-for="grp in groupedDocuments" :key="grp.path" class="folder-block">
          <button class="folder-head" @click="toggleFolderGroup(grp.path)">
            <RightOutlined class="caret" :class="{ open: !collapsedFolders.has(grp.path) }" />
            <FolderOpenOutlined v-if="!collapsedFolders.has(grp.path)" class="folder-ico" />
            <FolderOutlined v-else class="folder-ico" />
            <span class="folder-path">{{ grp.label }}</span>
            <span class="folder-count">{{ grp.docs.length }}</span>
          </button>
          <div v-if="!collapsedFolders.has(grp.path)" class="doc-ledger inner">
            <div v-for="doc in grp.docs" :key="doc.id" class="doc-row">
              <div class="doc-main">
                <div class="doc-title">
                  <FileTextOutlined class="doc-ico" />
                  <strong>{{ doc.name }}</strong>
                  <span v-if="doc.source_kind" class="mini-pill info">来自会话</span>
                  <span v-if="doc.content_missing" class="mini-pill danger">原文件缺失</span>
                </div>
                <div v-if="doc.summary" class="doc-summary">{{ doc.summary }}</div>
                <div class="doc-meta">
                  <span class="mono">{{ formatBytes(doc.size_bytes) }}</span>
                  <span class="mono">更新于 {{ formatDate(doc.updated_at) }}</span>
                </div>
              </div>
              <div class="doc-acts">
                <button class="row-btn" @click="previewOrDownload(doc, false)">预览</button>
                <button class="row-btn" @click="previewOrDownload(doc, true)">下载</button>
                <button class="row-btn accent" @click="openAttach(doc)">挂载到会话</button>
                <button v-if="!readonly" class="row-btn danger" @click="removeDoc(doc)">移入回收站</button>
              </div>
            </div>
          </div>
        </div>
      </div>

      <!-- 列表视图 -->
      <div v-else class="doc-ledger">
        <div v-for="doc in documents" :key="doc.id" class="doc-row">
          <div class="doc-main">
            <div class="doc-title">
              <FileTextOutlined class="doc-ico" />
              <strong>{{ doc.name }}</strong>
              <span v-if="doc.folder_path" class="mini-pill path">{{ doc.folder_path }}</span>
              <span v-if="doc.source_kind" class="mini-pill info">来自会话</span>
              <span v-if="doc.content_missing" class="mini-pill danger">原文件缺失</span>
            </div>
            <div v-if="doc.summary" class="doc-summary">{{ doc.summary }}</div>
            <div class="doc-meta">
              <span class="mono">{{ formatBytes(doc.size_bytes) }}</span>
              <span class="mono">更新于 {{ formatDate(doc.updated_at) }}</span>
            </div>
          </div>
          <div class="doc-acts">
            <button class="row-btn" @click="previewOrDownload(doc, false)">预览</button>
            <button class="row-btn" @click="previewOrDownload(doc, true)">下载</button>
            <button class="row-btn accent" @click="openAttach(doc)">挂载到会话</button>
            <button v-if="!readonly" class="row-btn danger" @click="removeDoc(doc)">移入回收站</button>
          </div>
        </div>
      </div>
    </section>

    <section class="sheet">
      <div class="sheet-head">
        <div>
          <h3>会话文件（只读）</h3>
          <p>展示本项目各会话中上传或生成的产物，可一键转存至项目文档架供全项目复用。</p>
        </div>
        <button class="ghost-btn" @click="loadThreadFiles">刷新</button>
      </div>
      <a-spin v-if="loadingThreadFiles" />
      <div v-else-if="!threadGroups.length" class="empty-inline">
        暂无可转存的会话文件。
      </div>
      <div v-else class="tf-groups">
        <div v-for="g in threadGroups" :key="g.thread_id" class="tf-group">
          <div class="tf-group-head">
            <strong>{{ g.conversationTitle || g.display_name || g.thread_id }}</strong>
            <small v-if="g.truncated">仅展示部分文件</small>
          </div>
          <div v-for="f in g.files" :key="f.kind + ':' + f.name" class="tf-row">
            <span class="tf-file">
              <span class="mini-pill">{{ f.kind === 'upload' ? '上传' : '产物' }}</span>
              <span>{{ f.name }}</span>
              <span class="mono muted">{{ formatBytes(f.size_bytes) }}</span>
            </span>
            <button
              v-if="!readonly"
              class="row-btn accent"
              :disabled="savingKey === g.thread_id + ':' + f.name"
              @click="saveFromThread(g, f)"
            >
              保存到项目
            </button>
          </div>
        </div>
      </div>
    </section>

    <!-- 保持原目录结构的平台文件中心导入弹窗 -->
    <a-modal
      v-model:open="platformModal"
      title="从平台文件中心（/files）导入"
      :footer="null"
      :width="640"
    >
      <div class="picker-toolbar">
        <div class="breadcrumbs" v-if="!platformKeyword.trim()">
          <button class="crumb" :class="{ current: currentFolder === '/' }" @click="navigateFolder('/')">
            根目录
          </button>
          <template v-for="(seg, idx) in breadcrumbSegments" :key="seg.path">
            <span class="crumb-sep">/</span>
            <button
              class="crumb"
              :class="{ current: idx === breadcrumbSegments.length - 1 }"
              @click="navigateFolder(seg.path)"
            >
              {{ seg.name }}
            </button>
          </template>
        </div>
        <div class="breadcrumbs" v-else>
          <span class="crumb current">全目录搜索结果</span>
        </div>
        <a-button
          v-if="!platformKeyword.trim()"
          size="small"
          type="primary"
          ghost
          :loading="importingFolder === currentFolder"
          @click="importFolder(currentFolder)"
        >
          导入当前目录（含子目录）
        </a-button>
      </div>

      <a-input-search
        v-model:value="platformKeyword"
        placeholder="搜索文件名（留空则按原目录浏览）"
        allow-clear
        style="margin-bottom: 12px"
        @search="loadPlatformBrowser"
        @change="onSearchInput"
      />

      <a-spin v-if="loadingPlatform" />
      <div v-else-if="!platformFolders.length && !platformFiles.length" class="empty-inline">
        当前目录暂无文件或子目录
      </div>
      <div v-else class="platform-list">
        <!-- 子目录 -->
        <div
          v-for="dir in platformFolders"
          :key="'dir:' + dir"
          class="platform-row dir-row"
          @click="enterSubfolder(dir)"
        >
          <div class="platform-info dir-info">
            <FolderOutlined class="folder-ico" />
            <strong>{{ dir }}</strong>
          </div>
          <div class="dir-acts" @click.stop>
            <a-button
              size="small"
              :loading="importingFolder === joinPath(currentFolder, dir)"
              @click="importFolder(joinPath(currentFolder, dir))"
            >
              导入整个目录
            </a-button>
          </div>
        </div>

        <!-- 文件 -->
        <div v-for="pf in platformFiles" :key="pf.id" class="platform-row">
          <div class="platform-info">
            <strong>{{ pf.name }}</strong>
            <small>
              <span v-if="platformKeyword.trim()">{{ pf.folder_path || '/' }} · </span>
              {{ formatBytes(pf.size_bytes || 0) }}
            </small>
          </div>
          <a-button
            type="primary"
            size="small"
            :loading="importingFileId === pf.id"
            @click="importFile(pf)"
          >
            导入
          </a-button>
        </div>
      </div>
    </a-modal>

    <a-modal
      v-model:open="attachModal"
      title="挂载文档到会话"
      ok-text="挂载并打开会话"
      cancel-text="取消"
      :confirm-loading="attaching"
      @ok="confirmAttach"
    >
      <p style="margin-bottom: 10px">选择要接收「{{ attachTarget?.name }}」的项目会话：</p>
      <a-select
        v-model:value="attachConvId"
        style="width: 100%"
        placeholder="请选择会话"
        :options="projectConvOptions"
      />
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { Modal, message } from 'ant-design-vue'
import {
  CloudDownloadOutlined,
  FileTextOutlined,
  FolderOpenOutlined,
  FolderOutlined,
  RightOutlined,
  UploadOutlined,
} from '@ant-design/icons-vue'
import http from '../../../api/http'
import {
  attachProjectDocumentToConversation,
  deleteProjectDocument,
  fetchProjectDocumentBlob,
  importPlatformFileToProject,
  importPlatformFolderToProject,
  listProjectDocuments,
  listProjectThreadFiles,
  saveThreadFileToProject,
  uploadProjectDocument,
  type ProjectDocument,
  type ProjectItem,
  type ThreadFileEntry,
  type ThreadFileGroup,
} from '../../../api/aiProjects'
import { aiProjectState as ps } from '../../../stores/aiProjectStore'

const props = defineProps<{ project: ProjectItem }>()
const emit = defineEmits<{ (e: 'open-conversation', id: string): void }>()

const readonly = computed(() => props.project.status === 'archived')
const documents = ref<ProjectDocument[]>([])
const loadingDocs = ref(false)
const uploading = ref(false)
const uploadPct = ref(0)
const dragging = ref(false)
const fileInput = ref<HTMLInputElement>()

const viewMode = ref<'tree' | 'flat'>('tree')
const collapsedFolders = reactive(new Set<string>())

const hasFolders = computed(() => documents.value.some((d) => Boolean(d.folder_path)))

const groupedDocuments = computed(() => {
  const map = new Map<string, ProjectDocument[]>()
  for (const doc of documents.value) {
    const key = doc.folder_path || '__direct__'
    if (!map.has(key)) map.set(key, [])
    map.get(key)!.push(doc)
  }
  const entries = [...map.entries()].sort(([a], [b]) => {
    if (a === '__direct__') return 1
    if (b === '__direct__') return -1
    return a.localeCompare(b, 'zh-CN')
  })
  return entries.map(([path, docs]) => ({
    path,
    label: path === '__direct__' ? '直接上传 / 会话转存' : path === '/' ? '平台根目录 (/)' : path,
    docs,
  }))
})

const threadGroups = ref<ThreadFileGroup[]>([])
const loadingThreadFiles = ref(false)
const savingKey = ref('')

const platformModal = ref(false)
const currentFolder = ref('/')
const platformKeyword = ref('')
const platformFolders = ref<string[]>([])
const platformFiles = ref<any[]>([])
const loadingPlatform = ref(false)
const importingFileId = ref<number | null>(null)
const importingFolder = ref<string | null>(null)

const attachModal = ref(false)
const attachTarget = ref<ProjectDocument | null>(null)
const attachConvId = ref<string>()
const attaching = ref(false)

const breadcrumbSegments = computed(() => {
  const parts = currentFolder.value.split('/').filter(Boolean)
  const out: { name: string; path: string }[] = []
  let acc = '/'
  for (const part of parts) {
    acc += part + '/'
    out.push({ name: part, path: acc })
  }
  return out
})

const projectConvOptions = computed(() =>
  (ps.projectConversations[props.project.id] || []).map((c) => ({
    value: c.id,
    label: c.title,
  }))
)

watch(
  () => props.project.id,
  () => {
    void loadDocuments()
    void loadThreadFiles()
  },
  { immediate: true }
)

function toggleFolderGroup(path: string) {
  if (collapsedFolders.has(path)) collapsedFolders.delete(path)
  else collapsedFolders.add(path)
}

async function loadDocuments() {
  loadingDocs.value = true
  try {
    const res = await listProjectDocuments(props.project.id, { limit: 200, offset: 0 })
    documents.value = res.documents || []
  } catch {
    documents.value = []
  } finally {
    loadingDocs.value = false
  }
}

async function loadThreadFiles() {
  loadingThreadFiles.value = true
  try {
    const res = await listProjectThreadFiles(props.project.id, { offset: 0, threadLimit: 20, fileLimit: 50 })
    threadGroups.value = (res.groups || []).filter((g) => g.files && g.files.length > 0)
  } catch {
    threadGroups.value = []
  } finally {
    loadingThreadFiles.value = false
  }
}

async function handleUpload(file: File) {
  if (readonly.value) return
  uploading.value = true
  uploadPct.value = 0
  try {
    const res = await uploadProjectDocument(props.project.id, file, undefined, (pct) => (uploadPct.value = pct))
    message.success(res.deduplicated ? `已存在相同内容文档：${res.document.name}` : `已上传：${res.document.name}`)
    await loadDocuments()
  } finally {
    uploading.value = false
  }
}

function onFilePick(e: Event) {
  const input = e.target as HTMLInputElement
  const f = input.files?.[0]
  input.value = ''
  if (f) void handleUpload(f)
}

function onDrop(e: DragEvent) {
  dragging.value = false
  if (readonly.value) return
  const f = e.dataTransfer?.files?.[0]
  if (f) void handleUpload(f)
}

async function previewOrDownload(doc: ProjectDocument, download: boolean) {
  try {
    const { blob } = await fetchProjectDocumentBlob(props.project.id, doc.id, download)
    const url = URL.createObjectURL(blob)
    if (download) {
      const a = document.createElement('a')
      a.href = url
      a.download = doc.name
      a.click()
      setTimeout(() => URL.revokeObjectURL(url), 1000)
    } else {
      window.open(url, '_blank', 'noopener')
    }
  } catch {
    message.error('无法读取文档内容')
  }
}

function openAttach(doc: ProjectDocument) {
  attachTarget.value = doc
  attachConvId.value = projectConvOptions.value[0]?.value
  attachModal.value = true
}

async function confirmAttach() {
  if (!attachTarget.value || !attachConvId.value) return message.warning('请选择目标会话')
  attaching.value = true
  try {
    await attachProjectDocumentToConversation(props.project.id, attachTarget.value.id, attachConvId.value)
    attachModal.value = false
    message.success(`已将「${attachTarget.value.name}」挂载到目标会话`)
    emit('open-conversation', attachConvId.value)
  } finally {
    attaching.value = false
  }
}

function removeDoc(doc: ProjectDocument) {
  Modal.confirm({
    title: `将「${doc.name}」移入回收站？`,
    content: `文档将在回收站保留 ${ps.config.trash_retention_days || 30} 天，期间可随时恢复。`,
    okText: '移入回收站',
    okButtonProps: { danger: true },
    cancelText: '取消',
    onOk: async () => {
      await deleteProjectDocument(props.project.id, doc.id)
      message.success('已移入回收站')
      await loadDocuments()
    },
  })
}

async function saveFromThread(g: ThreadFileGroup, f: ThreadFileEntry) {
  const key = g.thread_id + ':' + f.name
  savingKey.value = key
  try {
    const res = await saveThreadFileToProject(props.project.id, {
      conversationId: g.conversationId,
      thread_id: g.conversationId ? undefined : g.thread_id,
      kind: f.kind,
      name: f.name,
    })
    message.success(res.deduplicated ? `文档架已存在相同内容：${res.document.name}` : `已保存到项目文档架：${res.document.name}`)
    await loadDocuments()
  } finally {
    savingKey.value = ''
  }
}

function openPlatformPicker() {
  currentFolder.value = '/'
  platformKeyword.value = ''
  platformModal.value = true
  void loadPlatformBrowser()
}

function joinPath(base: string, child: string) {
  const norm = base.endsWith('/') ? base : base + '/'
  return norm + child + '/'
}

function navigateFolder(path: string) {
  currentFolder.value = path
  platformKeyword.value = ''
  void loadPlatformBrowser()
}

function enterSubfolder(name: string) {
  navigateFolder(joinPath(currentFolder.value, name))
}

function onSearchInput() {
  if (!platformKeyword.value.trim()) {
    void loadPlatformBrowser()
  }
}

async function loadPlatformBrowser() {
  loadingPlatform.value = true
  try {
    const kw = platformKeyword.value.trim()
    if (kw) {
      platformFolders.value = []
      const files: any = await http.get('/files', { params: { keyword: kw } })
      platformFiles.value = Array.isArray(files) ? files.slice(0, 100) : []
    } else {
      const [dirs, files]: any = await Promise.all([
        http.get('/files/folders', { params: { folderPath: currentFolder.value } }).catch(() => []),
        http.get('/files', { params: { folderPath: currentFolder.value } }).catch(() => []),
      ])
      platformFolders.value = Array.isArray(dirs) ? dirs : []
      platformFiles.value = Array.isArray(files) ? files : []
    }
  } finally {
    loadingPlatform.value = false
  }
}

async function importFile(pf: any) {
  importingFileId.value = pf.id
  try {
    const res = await importPlatformFileToProject(props.project.id, { fileId: pf.id })
    message.success(
      res.deduplicated
        ? `已存在相同内容文档：${res.document.name}`
        : `已导入（原目录 ${res.document.folder_path || '/'}）：${res.document.name}`
    )
    await loadDocuments()
  } finally {
    importingFileId.value = null
  }
}

async function importFolder(folderPath: string) {
  importingFolder.value = folderPath
  try {
    const res = await importPlatformFolderToProject(props.project.id, folderPath, true)
    message.success(
      `目录 ${folderPath} 导入完成：新增 ${res.imported}，去重 ${res.deduplicated}${res.skipped ? `，跳过 ${res.skipped}` : ''}`
    )
    await loadDocuments()
  } finally {
    importingFolder.value = null
  }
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
.docs-tab {
  display: flex;
  flex-direction: column;
  gap: 20px;
}
.sheet {
  border: 1px solid var(--color-border);
  border-radius: 12px;
  padding: 18px 20px;
  background: var(--color-surface-1);
  transition: border-color 0.15s, background 0.15s;
}
.sheet.dragging {
  border-color: var(--color-ring);
  background: rgba(22, 93, 255, 0.1);
}
.sheet-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
  margin-bottom: 14px;
  flex-wrap: wrap;
}
.sheet-head h3 {
  margin: 0 0 3px;
  font-size: 15px;
  font-weight: 600;
  color: var(--color-foreground);
}
.sheet-head p {
  margin: 0;
  font-size: 12.5px;
  color: var(--color-text-muted);
}
.head-acts {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
  flex-wrap: wrap;
}
.view-switch {
  display: inline-flex;
  padding: 2px;
  border-radius: 8px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
}
.view-switch button {
  height: 26px;
  padding: 0 10px;
  border-radius: 6px;
  font-size: 12px;
  color: var(--color-text-muted);
}
.view-switch button.on {
  background: var(--brand-soft);
  color: var(--color-info);
  font-weight: 600;
}
.ghost-btn,
.primary-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 13px;
  border-radius: 8px;
  font-size: 12.5px;
  font-weight: 500;
}
.ghost-btn {
  color: var(--color-text-dim);
  border: 1px solid var(--color-border);
  background: var(--color-surface-2);
}
.ghost-btn:hover {
  background: var(--color-surface-3);
  border-color: var(--color-border-strong);
  color: var(--color-foreground);
}
.primary-btn {
  background: var(--gradient-primary);
  color: #fff !important;
  font-weight: 600;
}
.upload-bar {
  height: 3px;
  border-radius: 2px;
  background: var(--color-surface-3);
  overflow: hidden;
  margin-bottom: 12px;
}
.upload-fill {
  height: 100%;
  background: var(--color-info);
  transition: width 0.15s;
}
.drop-empty {
  padding: 36px 20px;
  text-align: center;
  border: 1px dashed var(--color-border);
  border-radius: 10px;
  background: rgba(10, 16, 34, 0.45);
}
.empty-ico {
  font-size: 24px;
  color: var(--color-faint);
  margin-bottom: 8px;
}
.drop-empty p {
  margin: 0 0 4px;
  font-size: 13.5px;
  color: var(--color-text-dim);
}
.empty-inline {
  padding: 16px;
  border-radius: 8px;
  border: 1px dashed var(--color-border);
  color: var(--color-text-muted);
  font-size: 13px;
  text-align: center;
}
.folder-groups {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.folder-block {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  overflow: hidden;
  background: var(--color-surface-2);
}
.folder-head {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 10px 14px;
  background: rgba(23, 41, 75, 0.55);
  color: var(--color-foreground);
  font-size: 13px;
  font-weight: 600;
  text-align: left;
}
.folder-head:hover {
  background: var(--color-surface-3);
}
.caret {
  font-size: 10px;
  color: var(--color-text-muted);
  transition: transform 0.15s;
}
.caret.open {
  transform: rotate(90deg);
}
.folder-ico {
  color: var(--color-warning);
  font-size: 15px;
  flex-shrink: 0;
}
.folder-path {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.folder-count {
  font-family: var(--font-mono);
  font-size: 11.5px;
  padding: 1px 7px;
  border-radius: 99px;
  background: var(--color-surface-1);
  color: var(--color-text-muted);
}
.doc-ledger {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  overflow: hidden;
  background: var(--color-surface-2);
}
.doc-ledger.inner {
  border: 0;
  border-top: 1px solid var(--color-border);
  border-radius: 0;
}
.doc-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  padding: 12px 14px;
  border-bottom: 1px solid var(--color-border);
}
.doc-row:last-child {
  border-bottom: 0;
}
.doc-row:hover {
  background: var(--color-surface-3);
}
.doc-main {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.doc-title {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 14px;
  color: var(--color-foreground);
  flex-wrap: wrap;
}
.doc-title strong {
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.doc-ico {
  color: var(--color-info);
  flex-shrink: 0;
}
.doc-summary {
  font-size: 12.5px;
  color: var(--color-text-dim);
  line-height: 1.5;
}
.doc-meta {
  display: flex;
  gap: 14px;
  font-size: 11.5px;
  color: var(--color-text-muted);
}
.mono {
  font-family: var(--font-mono);
}
.muted {
  color: var(--color-text-muted);
}
.mini-pill {
  font-size: 10.5px;
  padding: 1px 7px;
  border-radius: 99px;
  background: var(--color-surface-3);
  color: var(--color-text-muted);
  flex-shrink: 0;
}
.mini-pill.path {
  font-family: var(--font-mono);
  background: rgba(251, 191, 36, 0.12);
  color: var(--color-warning);
}
.mini-pill.info {
  background: var(--brand-soft);
  color: var(--color-info);
}
.mini-pill.danger {
  background: rgba(248, 113, 113, 0.16);
  color: var(--color-destructive);
}
.doc-acts {
  display: flex;
  gap: 4px;
  flex-shrink: 0;
}
.row-btn {
  height: 28px;
  padding: 0 9px;
  border-radius: 6px;
  font-size: 12px;
  color: var(--color-text-muted);
}
.row-btn:hover {
  background: rgba(104, 159, 255, 0.14);
  color: var(--color-foreground);
}
.row-btn.accent {
  color: var(--color-info);
}
.row-btn.danger:hover {
  background: rgba(248, 113, 113, 0.14);
  color: var(--color-destructive);
}
.tf-groups {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.tf-group {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  padding: 12px 14px;
  background: var(--color-surface-2);
}
.tf-group-head {
  display: flex;
  justify-content: space-between;
  margin-bottom: 8px;
  font-size: 13px;
  color: var(--color-foreground);
}
.tf-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 6px 0;
  border-top: 1px solid rgba(38, 63, 102, 0.55);
  font-size: 13px;
}
.tf-file {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  color: var(--color-text-dim);
}
.picker-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 10px;
  flex-wrap: wrap;
}
.breadcrumbs {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  font-size: 13px;
}
.crumb {
  padding: 2px 6px;
  border-radius: 6px;
  color: var(--color-info);
}
.crumb:hover {
  background: var(--color-surface-3);
}
.crumb.current {
  color: var(--color-foreground);
  font-weight: 600;
}
.crumb-sep {
  color: var(--color-faint);
}
.platform-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 380px;
  overflow: auto;
}
.platform-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border: 1px solid var(--color-border);
  border-radius: 8px;
  background: var(--color-surface-2);
}
.dir-row {
  cursor: pointer;
}
.dir-row:hover {
  background: var(--color-surface-3);
  border-color: var(--color-border-strong);
}
.platform-info {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.dir-info {
  flex-direction: row;
  align-items: center;
  gap: 8px;
}
.platform-info strong {
  color: var(--color-foreground);
}
.platform-info small {
  color: var(--color-text-muted);
}
</style>
