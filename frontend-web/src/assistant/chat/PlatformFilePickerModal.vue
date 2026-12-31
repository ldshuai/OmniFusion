<template>
  <a-modal
    :open="open"
    :footer="null"
    :width="560"
    :closable="true"
    class="resource-picker-modal"
    @cancel="emit('update:open', false)"
  >
    <template #title>
      <span class="rp-title">选择平台已有文件</span>
    </template>

    <div class="rp-shell">
      <div class="rp-search-row">
        <SearchOutlined class="rp-search-ic" />
        <input
          ref="searchInput"
          v-model="keyword"
          type="text"
          class="rp-search"
          placeholder="在当前目录中搜索文件夹或文件名"
          @keydown.enter.prevent="pickFirst"
        />
        <button v-if="keyword" type="button" class="rp-clear" @click="keyword = ''">清除</button>
      </div>

      <div class="rp-pathbar" aria-label="当前目录路径">
        <button
          type="button"
          class="rp-path-seg"
          :class="{ current: currentFolder === '/' }"
          @click="openFolder('/')"
        >
          根目录
        </button>
        <template v-for="seg in breadcrumbs" :key="seg.path">
          <span class="rp-path-sep">/</span>
          <button
            type="button"
            class="rp-path-seg"
            :class="{ current: seg.path === currentFolder }"
            @click="openFolder(seg.path)"
          >
            {{ seg.name }}
          </button>
        </template>
        <span class="rp-crumb-count">
          {{ filteredFolders.length ? `${filteredFolders.length} 目录 · ` : '' }}{{ filteredFiles.length }} 文件
        </span>
      </div>

      <div class="rp-list">
        <div v-if="loading" class="rp-state">
          <a-spin size="small" />
          <span>正在加载目录内容…</span>
        </div>
        <div v-else-if="loadError" class="rp-state error">
          <span>{{ loadError }}</span>
          <button type="button" class="rp-retry" @click="loadCurrentFolder">重试</button>
        </div>
        <template v-else-if="filteredFolders.length || filteredFiles.length">
          <div
            v-for="folderName in filteredFolders"
            :key="'dir:' + folderName"
            class="rp-row kind-folder"
          >
            <button type="button" class="rp-row-main" @click="enterChildFolder(folderName)">
              <span class="rp-badge kind-folder">
                <FolderFilled />
              </span>
              <span class="rp-row-text">
                <span class="rp-row-name">{{ folderName }}</span>
                <span class="rp-row-meta">目录</span>
              </span>
              <span class="rp-folder-enter">打开 <RightOutlined /></span>
            </button>
          </div>

          <div
            v-for="f in filteredFiles"
            :key="'file:' + f.id"
            class="rp-row kind-file"
            :class="{ selected: isAttached(f.id) }"
          >
            <button
              type="button"
              class="rp-row-main"
              :disabled="attachingId !== null"
              @click="attach(f)"
            >
              <span class="rp-badge kind-file">
                <FileTextOutlined />
              </span>
              <span class="rp-row-text">
                <span class="rp-row-name">{{ f.name }}</span>
                <span class="rp-row-meta">{{ formatMeta(f) }}</span>
              </span>
              <a-spin v-if="attachingId === f.id" size="small" />
              <CheckOutlined v-else-if="isAttached(f.id)" class="rp-check" />
            </button>
          </div>
        </template>
        <div v-else class="rp-state empty">
          <span>{{ keyword ? '当前目录下没有匹配的文件夹或文件' : '当前目录为空' }}</span>
        </div>
      </div>
    </div>
  </a-modal>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { message } from 'ant-design-vue'
import {
  CheckOutlined,
  FileTextOutlined,
  FolderFilled,
  RightOutlined,
  SearchOutlined,
} from '@ant-design/icons-vue'
import http from '../../api/http'
import { registerAttachment } from '../../api/aiV2'
import { aiV2State as s } from '../../stores/aiV2Store'

const props = defineProps<{ open: boolean }>()
const emit = defineEmits<{ (e: 'update:open', v: boolean): void }>()

const currentFolder = ref('/')
const keyword = ref('')
const loading = ref(false)
const loadError = ref('')
const folders = ref<string[]>([])
const files = ref<any[]>([])
const attachingId = ref<number | string | null>(null)
const searchInput = ref<HTMLInputElement>()

const breadcrumbs = computed(() => {
  const parts = currentFolder.value.split('/').filter(Boolean)
  let acc = '/'
  return parts.map((name) => {
    acc = `${acc}${name}/`
    return { name, path: acc }
  })
})

let directoryRequest = 0
watch(
  () => props.open,
  async (val) => {
    directoryRequest++
    if (!val) return
    currentFolder.value = '/'
    keyword.value = ''
    await loadCurrentFolder()
    await nextTick()
    if (props.open) searchInput.value?.focus()
  },
)

async function loadCurrentFolder() {
  const request = ++directoryRequest
  loading.value = true
  loadError.value = ''
  const path = currentFolder.value
  try {
    const [folderRes, fileRes]: any[] = await Promise.all([
      http.get('/files/folders', { params: { folderPath: path } }),
      http.get('/files', { params: { folderPath: path } }),
    ])
    if (request !== directoryRequest) return
    folders.value = Array.isArray(folderRes) ? folderRes : []
    files.value = Array.isArray(fileRes) ? fileRes : fileRes?.items || fileRes?.records || []
  } catch {
    if (request !== directoryRequest) return
    loadError.value = '加载平台目录失败，请重试'
  } finally {
    if (request === directoryRequest) loading.value = false
  }
}

async function openFolder(path: string) {
  const normalized = path === '/' ? '/' : `/${path.replace(/^\/+|\/+$/g, '')}/`
  if (normalized === currentFolder.value && !loadError.value) return
  currentFolder.value = normalized
  keyword.value = ''
  await loadCurrentFolder()
  await nextTick()
  searchInput.value?.focus()
}

function enterChildFolder(name: string) {
  const base = currentFolder.value === '/' ? '/' : currentFolder.value
  void openFolder(`${base}${name}/`)
}

const filteredFolders = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return folders.value
  return folders.value.filter((name) => name.toLowerCase().includes(kw))
})

const filteredFiles = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return files.value
  return files.value.filter((f) => {
    const hay = `${f.name || ''} ${f.file_type || f.fileType || ''}`.toLowerCase()
    return hay.includes(kw)
  })
})

function isAttached(id: number | string) {
  const refStr = `file:${id}`
  return s.draftFiles.some((f) => f.resourceRef === refStr)
}

function formatMeta(f: any) {
  const parts: string[] = []
  const size = Number(f.size_bytes ?? f.fileSize ?? f.file_size ?? f.size ?? 0)
  if (size > 0) {
    parts.push(
      size < 1024
        ? `${size} B`
        : size < 1024 * 1024
          ? `${(size / 1024).toFixed(1)} KB`
          : `${(size / 1024 / 1024).toFixed(1)} MB`,
    )
  }
  const type = f.file_type || f.fileType
  if (type) parts.push(String(type))
  return parts.join(' · ') || `文件 #${f.id}`
}

async function attach(f: any) {
  if (attachingId.value !== null || loading.value || loadError.value) return
  const draft = s.draftFiles
  const request = directoryRequest
  const resourceRef = `file:${f.id}`
  if (isAttached(f.id)) {
    emit('update:open', false)
    return
  }
  attachingId.value = f.id
  try {
    const registered = await registerAttachment({
      resourceRef,
      conversationId: s.activeId || undefined,
    })
    if (!draft.some(item => item.resourceRef === resourceRef)) {
      draft.push({ ...registered, name: registered.name || f.name })
    }
    if (draft === s.draftFiles && request === directoryRequest) emit('update:open', false)
  } catch {
    if (draft === s.draftFiles) message.error('添加平台文件失败，请确认文件权限与大小限制')
  } finally {
    attachingId.value = null
  }
}

function pickFirst() {
  if (loading.value || loadError.value) return
  if (filteredFolders.value.length && !filteredFiles.value.length) {
    enterChildFolder(filteredFolders.value[0])
  } else if (filteredFiles.value.length) {
    void attach(filteredFiles.value[0])
  } else if (filteredFolders.value.length) {
    enterChildFolder(filteredFolders.value[0])
  }
}
</script>
