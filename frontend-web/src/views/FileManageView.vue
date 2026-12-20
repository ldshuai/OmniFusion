<template>
  <div
    class="file-vault"
    @dragenter.prevent="onDragEnter"
    @dragover.prevent="onDragOver"
    @dragleave.prevent="onDragLeave"
    @drop.prevent="onDrop"
  >
    <!-- 52px 紧凑单条对象存储指标带 -->
    <div class="telemetry-strip">
      <div class="telemetry-group">
        <div class="telemetry-item">
          <span class="telemetry-label">当前目录资产</span>
          <span class="telemetry-value">{{ files.length }}</span>
          <span class="telemetry-sub">
            {{ folders.length ? `${folders.length} 个子目录 · ` : '' }}{{ fileType === 'ALL' ? '全部类型' : activeTypeLabel }}
          </span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item">
          <span class="telemetry-label">累计体积</span>
          <span class="telemetry-value mono-text" style="font-size: 16px">{{ formatSize(totalBytes) }}</span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item">
          <span class="telemetry-label">可预览空间资产</span>
          <span class="telemetry-value mono-text gis-count" style="font-size: 16px">{{ gisCount }}</span>
          <span class="telemetry-sub">GLB / GeoJSON / 3D Tiles</span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item" style="align-items: center">
          <span class="telemetry-label">存储引擎</span>
          <span class="glow-pill info" style="height: 20px">
            <span class="dot" /> MinIO 对象存储
          </span>
        </div>
      </div>
      <span class="telemetry-sub">支持拖拽上传至当前目录</span>
    </div>

    <div class="workspace-frame file-workspace">
      <!-- 分类快捷筛选 + 搜索、视图切换与主操作栏 -->
      <div class="workspace-toolbar file-toolbar">
        <div class="category-pills" role="group" aria-label="按文件分类筛选">
          <button
            v-for="item in categoryOptions"
            :key="item.value"
            type="button"
            class="cat-pill"
            :class="[`tone-${item.tone}`, { active: fileType === item.value }]"
            :aria-pressed="fileType === item.value"
            @click="selectCategory(item.value)"
          >
            <span v-if="item.value !== 'ALL'" class="cat-dot" aria-hidden="true" />
            <span>{{ item.label }}</span>
          </button>
        </div>

        <div class="toolbar-actions">
          <span v-if="uploadingCount > 0" class="uploading-pill" role="status">
            <a-spin size="small" />
            <span>正在上传 {{ uploadingCount }} 个文件…</span>
          </span>

          <a-input-search
            v-model:value="keyword"
            placeholder="搜索文件名..."
            class="file-search-input"
            allow-clear
            @search="loadFiles"
          />

          <div class="view-toggle" role="group" aria-label="切换视图模式">
            <button
              type="button"
              class="view-toggle-btn"
              :class="{ active: viewMode === 'table' }"
              :aria-pressed="viewMode === 'table'"
              title="列表视图"
              @click="viewMode = 'table'"
            >
              <BarsOutlined />
              <span>列表</span>
            </button>
            <button
              type="button"
              class="view-toggle-btn"
              :class="{ active: viewMode === 'grid' }"
              :aria-pressed="viewMode === 'grid'"
              title="网格视图"
              @click="viewMode = 'grid'"
            >
              <AppstoreOutlined />
              <span>网格</span>
            </button>
          </div>

          <a-button :loading="loading" @click="loadFiles">
            <template #icon><ReloadOutlined /></template>
            刷新
          </a-button>
          <a-upload :customRequest="onUpload" :showUploadList="false" multiple>
            <a-button type="primary" :loading="uploadingCount > 0">
              <template #icon><CloudUploadOutlined /></template>
              上传文件
            </a-button>
          </a-upload>
        </div>
      </div>

      <!-- 仅在子目录中按需显示轻量路径导航 -->
      <nav v-if="currentFolder !== '/'" class="sub-breadcrumb-bar" aria-label="子目录路径">
        <template v-for="(crumb, index) in breadcrumbs" :key="crumb.path">
          <span v-if="index" class="crumb-sep" aria-hidden="true">/</span>
          <span v-if="crumb.path === currentFolder" class="crumb-current" aria-current="page">
            {{ crumb.name }}
          </span>
          <button
            v-else
            type="button"
            class="crumb-link"
            @click="openFolder(crumb.path)"
          >
            {{ crumb.name }}
          </button>
        </template>
      </nav>

      <!-- 列表视图 -->
      <div v-if="viewMode === 'table'" class="file-table-wrap">
        <a-table
          :dataSource="rows"
          :columns="columns"
          rowKey="rowKey"
          :loading="loading"
          size="middle"
          :pagination="{ pageSize: 15, hideOnSinglePage: true, showSizeChanger: false }"
          :rowClassName="(record: any) => (record.isFolder ? 'is-folder-row' : 'is-file-row')"
        >
          <template #emptyText>
            <div class="vault-empty">
              <div class="vault-empty-icon">
                <FolderOpenOutlined v-if="!hasActiveFilter" />
                <SearchOutlined v-else />
              </div>
              <div class="vault-empty-title">
                {{ hasActiveFilter ? '没有匹配的文件资产' : '当前目录暂无文件' }}
              </div>
              <div class="vault-empty-desc">
                {{
                  hasActiveFilter
                    ? '尝试调整分类筛选或清空搜索关键词。'
                    : '可将本地文件直接拖拽到此处，或点击下方按钮上传（支持 GLB、GeoJSON、ZIP 3D Tiles、表格与文档）。'
                }}
              </div>
              <div class="vault-empty-actions">
                <a-button v-if="hasActiveFilter" @click="resetFilters">清空筛选</a-button>
                <a-upload v-else :customRequest="onUpload" :showUploadList="false" multiple>
                  <a-button type="primary">
                    <template #icon><CloudUploadOutlined /></template>
                    上传首个文件
                  </a-button>
                </a-upload>
              </div>
            </div>
          </template>

          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'name'">
              <div class="name-cell">
                <span class="asset-glyph" :class="`tone-${assetMeta(record).tone}`" aria-hidden="true">
                  <component :is="assetMeta(record).icon" />
                </span>
                <div class="name-body">
                  <button
                    v-if="record.isFolder"
                    type="button"
                    class="name-trigger is-folder"
                    @click="openFolder(record.folderPath)"
                  >
                    {{ record.name }}
                  </button>
                  <button
                    v-else
                    type="button"
                    class="name-trigger"
                    @click="openPreview(record)"
                  >
                    {{ record.name }}
                  </button>
                  <div class="name-sub">
                    <span v-if="record.isFolder">目录 · 点击进入浏览</span>
                    <template v-else>
                      <span v-if="gisKind(record)" class="sub-highlight">{{ gisKind(record) }} 空间可预览</span>
                      <span v-else-if="isZip(record)" class="sub-highlight violet">压缩包 · 支持在线解压</span>
                      <span v-if="record.mime_type" class="sub-mime" :title="record.mime_type">{{ shortMime(record.mime_type) }}</span>
                    </template>
                  </div>
                </div>
              </div>
            </template>

            <template v-else-if="column.key === 'file_type'">
              <span class="asset-badge" :class="`tone-${assetMeta(record).tone}`">
                {{ assetMeta(record).label }}
              </span>
            </template>

            <template v-else-if="column.key === 'size_bytes'">
              <div v-if="record.isFolder" class="size-cell muted">—</div>
              <div v-else class="size-cell">
                <span class="mono-text tabular-num size-text">{{ formatSize(record.size_bytes) }}</span>
                <div class="size-bar-track" aria-hidden="true">
                  <div class="size-bar-fill" :style="{ width: `${sizeRatio(record.size_bytes)}%` }" />
                </div>
              </div>
            </template>

            <template v-else-if="column.key === 'created_at'">
              <span class="mono-text tabular-num time-text">
                {{ record.isFolder ? '—' : formatTime(record.created_at) }}
              </span>
            </template>

            <template v-else-if="column.key === 'actions'">
              <div class="action-group">
                <button v-if="record.isFolder" type="button" class="row-action primary" @click="openFolder(record.folderPath)">打开</button>
                <button v-if="!record.isFolder" type="button" class="row-action primary" @click="openPreview(record)">预览</button>
                <button v-if="!record.isFolder" type="button" class="row-action" @click="downloadFile(record)">下载</button>
                <button v-if="isZip(record)" type="button" class="row-action accent" @click="openExtract(record)">解压</button>
                <a-popconfirm
                  :title="record.isFolder ? '确认删除该目录及其中的全部文件？' : '确认删除该文件？'"
                  ok-text="删除"
                  cancel-text="取消"
                  @confirm="removeRecord(record)"
                >
                  <button type="button" class="row-action danger">删除</button>
                </a-popconfirm>
              </div>
            </template>
          </template>
        </a-table>
      </div>

      <!-- 网格视图 -->
      <div v-else class="file-grid-wrap">
        <a-spin :spinning="loading">
          <div v-if="rows.length === 0 && !loading" class="vault-empty">
            <div class="vault-empty-icon">
              <FolderOpenOutlined v-if="!hasActiveFilter" />
              <SearchOutlined v-else />
            </div>
            <div class="vault-empty-title">
              {{ hasActiveFilter ? '没有匹配的文件资产' : '当前目录暂无文件' }}
            </div>
            <div class="vault-empty-desc">
              {{
                hasActiveFilter
                  ? '尝试调整分类筛选或清空搜索关键词。'
                  : '可将本地文件直接拖拽到此处，或点击下方按钮上传。'
              }}
            </div>
            <div class="vault-empty-actions">
              <a-button v-if="hasActiveFilter" @click="resetFilters">清空筛选</a-button>
              <a-upload v-else :customRequest="onUpload" :showUploadList="false" multiple>
                <a-button type="primary">
                  <template #icon><CloudUploadOutlined /></template>
                  上传首个文件
                </a-button>
              </a-upload>
            </div>
          </div>

          <div v-else class="asset-grid">
            <article
              v-for="record in rows"
              :key="record.rowKey"
              class="asset-card"
              :class="[`tone-${assetMeta(record).tone}`, { 'is-folder-card': record.isFolder }]"
            >
              <button
                type="button"
                class="asset-card-main"
                @click="record.isFolder ? openFolder(record.folderPath) : openPreview(record)"
              >
                <div class="asset-card-top">
                  <span class="asset-glyph lg" :class="`tone-${assetMeta(record).tone}`" aria-hidden="true">
                    <component :is="assetMeta(record).icon" />
                  </span>
                  <span class="asset-badge" :class="`tone-${assetMeta(record).tone}`">
                    {{ assetMeta(record).label }}
                  </span>
                </div>
                <div class="asset-card-name" :title="record.name">{{ record.name }}</div>
                <div class="asset-card-meta mono-text tabular-num">
                  <template v-if="record.isFolder">目录</template>
                  <template v-else>
                    <span>{{ formatSize(record.size_bytes) }}</span>
                    <span class="meta-dot">·</span>
                    <span>{{ formatTime(record.created_at).slice(0, 10) }}</span>
                  </template>
                </div>
              </button>

              <div class="asset-card-foot">
                <button
                  v-if="record.isFolder"
                  type="button"
                  class="row-action primary"
                  @click="openFolder(record.folderPath)"
                >打开目录</button>
                <template v-else>
                  <button type="button" class="row-action primary" @click="openPreview(record)">预览</button>
                  <button type="button" class="row-action" @click="downloadFile(record)">下载</button>
                  <button v-if="isZip(record)" type="button" class="row-action accent" @click="openExtract(record)">解压</button>
                </template>
                <a-popconfirm
                  :title="record.isFolder ? '确认删除该目录及其中的全部文件？' : '确认删除该文件？'"
                  ok-text="删除"
                  cancel-text="取消"
                  @confirm="removeRecord(record)"
                >
                  <button type="button" class="row-action danger card-del-btn">删除</button>
                </a-popconfirm>
              </div>
            </article>
          </div>
        </a-spin>
      </div>
    </div>

    <!-- 拖拽上传覆盖层 -->
    <div v-if="isDragging" class="drop-overlay" aria-live="polite">
      <div class="drop-overlay-card">
        <CloudUploadOutlined class="drop-overlay-icon" />
        <div class="drop-overlay-title">释放以上传至当前目录</div>
        <div class="drop-overlay-path mono-text">{{ currentFolder }}</div>
      </div>
    </div>

    <!-- 文件预览弹窗 -->
    <a-modal
      v-model:open="previewOpen"
      :footer="null"
      :width="previewKind ? 'min(1100px, 96vw)' : '820px'"
      destroy-on-close
      class="preview-modal"
    >
      <template #title>
        <div v-if="previewRec" class="preview-modal-header">
          <span class="asset-glyph sm" :class="`tone-${assetMeta(previewRec).tone}`" aria-hidden="true">
            <component :is="assetMeta(previewRec).icon" />
          </span>
          <span class="preview-modal-name" :title="previewRec.name">{{ previewRec.name }}</span>
          <span class="asset-badge" :class="`tone-${assetMeta(previewRec).tone}`">
            {{ assetMeta(previewRec).label }}
          </span>
        </div>
      </template>

      <div v-if="previewRec" class="preview-body">
        <!-- 资产元信息条 -->
        <div class="preview-meta-bar">
          <div class="preview-meta-items">
            <span class="preview-meta-chip">
              <span class="meta-k">大小</span>
              <span class="mono-text tabular-num">{{ formatSize(previewRec.size_bytes) }}</span>
            </span>
            <span v-if="previewRec.mime_type" class="preview-meta-chip">
              <span class="meta-k">MIME</span>
              <span class="mono-text">{{ previewRec.mime_type }}</span>
            </span>
            <span v-if="previewRec.created_at" class="preview-meta-chip">
              <span class="meta-k">上传时间</span>
              <span class="mono-text tabular-num">{{ formatTime(previewRec.created_at) }}</span>
            </span>
          </div>
          <a-space :size="8">
            <a-button v-if="isZip(previewRec)" size="small" @click="previewOpen = false; openExtract(previewRec)">
              解压到当前目录
            </a-button>
            <a-button size="small" type="primary" @click="downloadFile(previewRec)">
              <template #icon><DownloadOutlined /></template>
              下载原文件
            </a-button>
          </a-space>
        </div>

        <!-- 预览画布 -->
        <GisFilePreview
          v-if="previewOpen && previewKind"
          :key="previewRec.id"
          :kind="previewKind"
          :url="gisUrl"
          :tiles-root="tilesRoot"
        />

        <div v-else-if="previewRec.file_type === 'VIDEO'" class="media-stage">
          <video :src="previewUrl" controls preload="metadata" class="media-video" />
        </div>

        <div v-else-if="previewRec.file_type === 'AUDIO'" class="audio-stage">
          <CustomerServiceOutlined class="audio-stage-icon" />
          <div class="audio-stage-name">{{ previewRec.name }}</div>
          <audio :src="previewUrl" controls preload="metadata" class="media-audio" />
        </div>

        <div v-else-if="previewRec.file_type === 'IMAGE'" class="media-stage image-stage">
          <img :src="previewUrl" :alt="previewRec.name" loading="lazy" class="media-image" />
        </div>

        <div v-else-if="previewText !== null" class="code-stage">
          <div class="code-stage-bar">
            <span class="mono-text">
              文本预览 · {{ previewText.length.toLocaleString() }} 字符{{ previewTruncated ? '（已截取前 8,000 字符）' : '' }}
            </span>
            <button
              type="button"
              class="row-action primary"
              @click="copyText(previewText, '已复制预览文本')"
            >
              复制内容
            </button>
          </div>
          <pre class="code-stage-pre">{{ previewText }}</pre>
        </div>

        <a-alert
          v-else-if="isZip(previewRec)"
          type="info"
          show-icon
          message="压缩包资产"
          description="点击右上角「解压到当前目录」查看 ZIP 内容。若为 3D Tiles 压缩包，解压后打开其中的 tileset.json 即可三维预览。"
        />

        <a-alert
          v-else
          type="info"
          show-icon
          message="暂不支持浏览器内联渲染"
          description="该文件格式需使用本地专业软件打开，请点击右上角「下载原文件」。"
        />
      </div>
    </a-modal>

    <!-- ZIP 解压弹窗 -->
    <a-modal
      v-model:open="extractOpen"
      title="解压到当前目录"
      ok-text="开始解压"
      cancel-text="取消"
      :confirm-loading="extracting"
      :closable="!extracting"
      :mask-closable="!extracting"
      :keyboard="!extracting"
      :cancel-button-props="{ disabled: extracting }"
      @ok="extractArchive"
    >
      <a-form layout="vertical" @submit.prevent="extractArchive">
        <a-form-item label="目标位置">
          <div class="extract-path-box mono-text">{{ currentFolder }}</div>
        </a-form-item>
        <a-form-item label="新建子目录名称" html-for="extract-folder-name" required>
          <a-input
            id="extract-folder-name"
            v-model:value="extractName"
            :disabled="extracting"
            placeholder="输入解压后的目录名称"
            @press-enter.prevent="extractArchive"
          />
        </a-form-item>
        <p v-if="extracting" role="status" class="extract-status">
          <a-spin size="small" /> 正在解压并写入对象存储，请稍候…
        </p>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, defineAsyncComponent } from 'vue'
import { message } from 'ant-design-vue'
import {
  FolderFilled,
  FolderOpenOutlined,
  GlobalOutlined,
  DeploymentUnitOutlined,
  FileExcelOutlined,
  CodeOutlined,
  FileZipOutlined,
  FileTextOutlined,
  FileImageOutlined,
  FileOutlined,
  PlaySquareOutlined,
  CustomerServiceOutlined,
  BarsOutlined,
  AppstoreOutlined,
  ReloadOutlined,
  CloudUploadOutlined,
  DownloadOutlined,
  SearchOutlined
} from '@ant-design/icons-vue'
import http from '../api/http'
import { usePageAdapter } from '../assistant/usePageAdapter'

const GisFilePreview = defineAsyncComponent(() => import('../components/GisFilePreview.vue'))

const files = ref<any[]>([])
const loading = ref(false)
const fileType = ref('ALL')
const keyword = ref('')
const viewMode = ref<'table' | 'grid'>('table')
const previewOpen = ref(false)
const previewRec = ref<any>(null)
const previewUrl = ref('')
const previewText = ref<string | null>(null)
const previewTruncated = ref(false)
const currentFolder = ref('/')
const folders = ref<string[]>([])
const extractOpen = ref(false)
const extractName = ref('')
const extractRecord = ref<any>(null)
const extracting = ref(false)
const uploadingCount = ref(0)
const isDragging = ref(false)
let dragDepth = 0
let listing = 0

const categoryOptions = [
  { value: 'ALL', label: '全部', tone: 'neutral' },
  { value: 'GIS', label: 'GIS 空间', tone: 'gis' },
  { value: 'CSV', label: 'CSV', tone: 'data' },
  { value: 'EXCEL', label: 'Excel', tone: 'data' },
  { value: 'JSON', label: 'JSON', tone: 'data' },
  { value: 'DOC', label: '文档', tone: 'doc' },
  { value: 'VIDEO', label: '视频', tone: 'media' },
  { value: 'AUDIO', label: '音频', tone: 'media' }
] as const

const activeTypeLabel = computed(() => categoryOptions.find(c => c.value === fileType.value)?.label || fileType.value)
const hasActiveFilter = computed(() => fileType.value !== 'ALL' || Boolean(keyword.value.trim()))

const breadcrumbs = computed(() => {
  const path = [{ name: '文件库', path: '/' }]
  for (const name of currentFolder.value.split('/').filter(Boolean)) {
    path.push({ name, path: path.at(-1)!.path + name + '/' })
  }
  return path
})

const rows = computed(() => [
  ...folders.value.map(name => ({ name, isFolder: true, folderPath: currentFolder.value + name + '/', rowKey: 'folder:' + name })),
  ...files.value.map(file => ({ ...file, rowKey: 'file:' + file.id }))
])

function gisKind(file: any): 'GLB' | 'GeoJSON' | '3D Tiles' | undefined {
  const name = file?.name?.toLowerCase() || ''
  if (file?.isFolder) return
  if (name.endsWith('.glb')) return 'GLB'
  if (name.endsWith('.geojson')) return 'GeoJSON'
  if (name === 'tileset.json' && file.archive_root) return '3D Tiles'
}

function isZip(file: any) {
  return !file?.isFolder && file?.name?.toLowerCase().endsWith('.zip')
}

function assetMeta(record: any) {
  if (record?.isFolder) {
    return { label: '目录', tone: 'folder', icon: FolderFilled }
  }
  const kind = gisKind(record)
  if (kind === 'GLB') return { label: 'GLB 模型', tone: 'gis', icon: DeploymentUnitOutlined }
  if (kind === '3D Tiles') return { label: '3D Tiles', tone: 'gis', icon: GlobalOutlined }
  if (kind === 'GeoJSON') return { label: 'GeoJSON', tone: 'gis', icon: GlobalOutlined }
  if (isZip(record)) return { label: 'ZIP', tone: 'archive', icon: FileZipOutlined }

  const type = String(record?.file_type || '').toUpperCase()
  if (type === 'CSV' || type === 'EXCEL') return { label: type, tone: 'data', icon: FileExcelOutlined }
  if (type === 'JSON') return { label: 'JSON', tone: 'data', icon: CodeOutlined }
  if (type === 'VIDEO') return { label: '视频', tone: 'media', icon: PlaySquareOutlined }
  if (type === 'AUDIO') return { label: '音频', tone: 'media', icon: CustomerServiceOutlined }
  if (type === 'IMAGE') return { label: '图片', tone: 'media', icon: FileImageOutlined }
  if (type === 'DOC') return { label: '文档', tone: 'doc', icon: FileTextOutlined }
  return { label: type || '文件', tone: 'neutral', icon: FileOutlined }
}

const previewKind = computed(() => gisKind(previewRec.value))
const tilesRoot = computed(() => `/api/files/${previewRec.value?.id}/tiles/`)
const gisUrl = computed(() => {
  const file = previewRec.value
  if (previewKind.value !== '3D Tiles') return `/api/files/${file?.id}/preview`
  const relative = file.folder_path.slice(file.archive_root.length) + file.name
  return tilesRoot.value + relative.split('/').map(encodeURIComponent).join('/')
})

const totalBytes = computed(() => files.value.reduce((sum, f) => sum + Number(f.size_bytes || 0), 0))
const maxBytes = computed(() => files.value.reduce((max, f) => Math.max(max, Number(f.size_bytes || 0)), 0))
const gisCount = computed(() => files.value.filter(f => Boolean(gisKind(f))).length)

const columns = [
  { title: '资产名称', key: 'name' },
  { title: '类型', key: 'file_type', width: 116 },
  { title: '体积', key: 'size_bytes', width: 132 },
  { title: '上传时间', key: 'created_at', width: 168 },
  { title: '操作', key: 'actions', width: 210, align: 'right' as const }
]

const formatSize = (bytes: number) => {
  if (!bytes) return '0 B'
  const units = ['B', 'KB', 'MB', 'GB']
  let idx = 0
  let v = bytes
  while (v >= 1024 && idx < units.length - 1) { v /= 1024; idx++ }
  return `${v.toFixed(1)} ${units[idx]}`
}

const sizeRatio = (bytes: number) => {
  if (!maxBytes.value || !bytes) return 0
  return Math.max(6, Math.round((Number(bytes) / maxBytes.value) * 100))
}

const formatTime = (value: any) => String(value || '').replace('T', ' ').slice(0, 19)

const shortMime = (mime: string) => {
  if (!mime) return ''
  if (mime.includes('spreadsheetml')) return 'xlsx'
  if (mime.includes('wordprocessingml')) return 'docx'
  if (mime.includes('presentationml')) return 'pptx'
  return mime.length > 34 ? `${mime.slice(0, 32)}…` : mime
}

const loadFiles = async () => {
  const request = ++listing
  loading.value = true
  try {
    const folderPath = currentFolder.value
    const [nextFiles, nextFolders] = await Promise.all([
      http.get('/files', { params: { fileType: fileType.value, keyword: keyword.value, folderPath } }),
      http.get('/files/folders', { params: { folderPath } })
    ])
    if (request === listing) {
      files.value = nextFiles as any
      folders.value = nextFolders as any
    }
  } finally {
    if (request === listing) loading.value = false
  }
}

function selectCategory(val: string) {
  if (fileType.value === val) return
  fileType.value = val
  void loadFiles()
}

function resetFilters() {
  fileType.value = 'ALL'
  keyword.value = ''
  void loadFiles()
}

function openFolder(path: string) {
  currentFolder.value = path
  files.value = []
  folders.value = []
  keyword.value = ''
  void loadFiles()
}

async function uploadSingleFile(file: File) {
  uploadingCount.value += 1
  const fd = new FormData()
  fd.append('file', file)
  fd.append('folderPath', currentFolder.value)
  try {
    await http.post('/files/upload', fd, { headers: { 'Content-Type': 'multipart/form-data' } })
    message.success(`已上传 ${file.name}`)
    void loadFiles()
  } finally {
    uploadingCount.value = Math.max(0, uploadingCount.value - 1)
  }
}

const onUpload = async (opt: any) => {
  try {
    await uploadSingleFile(opt.file)
    opt.onSuccess?.()
  } catch (e) {
    opt.onError?.(e)
  }
}

function onDragEnter(e: DragEvent) {
  if (!e.dataTransfer?.types?.includes('Files')) return
  dragDepth += 1
  isDragging.value = true
}

function onDragOver(e: DragEvent) {
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy'
}

function onDragLeave() {
  dragDepth = Math.max(0, dragDepth - 1)
  if (dragDepth === 0) isDragging.value = false
}

async function onDrop(e: DragEvent) {
  dragDepth = 0
  isDragging.value = false
  const dropped = Array.from(e.dataTransfer?.files || [])
  if (!dropped.length) return
  for (const file of dropped) {
    try {
      await uploadSingleFile(file)
    } catch {
      // shared HTTP client displays error message
    }
  }
}

const openPreview = async (rec: any) => {
  const token = localStorage.getItem('dc_token') || ''
  previewRec.value = rec
  previewUrl.value = `/api/files/${rec.id}/preview?token=${encodeURIComponent(token)}`
  previewText.value = null
  previewTruncated.value = false
  if (
    !gisKind(rec) &&
    ['CSV', 'JSON', 'DOC'].includes(rec.file_type) &&
    (rec.mime_type?.startsWith('text/') || rec.name.endsWith('.json') || rec.name.endsWith('.csv') || rec.name.endsWith('.md') || rec.name.endsWith('.txt'))
  ) {
    try {
      const resp = await fetch(previewUrl.value)
      const fullText = await resp.text()
      previewTruncated.value = fullText.length > 8000
      previewText.value = fullText.slice(0, 8000)
    } catch {
      previewText.value = null
    }
  }
  previewOpen.value = true
}

const downloadFile = (rec: any) => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/files/${rec.id}/download?token=${encodeURIComponent(token)}`, '_blank')
}

const removeRecord = async (record: any) => {
  if (record.isFolder) await http.delete('/files/folders', { params: { folderPath: record.folderPath }, timeout: 0 })
  else await http.delete(`/files/${record.id}`)
  message.success('已删除')
  loadFiles()
}

function openExtract(record: any) {
  extractRecord.value = record
  extractName.value = record.name.slice(0, -4)
  extractOpen.value = true
}

async function extractArchive() {
  if (extracting.value) return
  const folderName = extractName.value.trim()
  if (!folderName) { message.warning('请输入子目录名称'); return }
  extracting.value = true
  try {
    const result: any = await http.post(`/files/${extractRecord.value.id}/extract`, {
      folderPath: currentFolder.value, folderName
    }, { timeout: 0 })
    extractOpen.value = false
    fileType.value = 'ALL'
    message.success(`已解压 ${result.fileCount} 个文件`)
    openFolder(result.folderPath)
  } catch {
    // The shared HTTP client displays the server's error message.
  } finally {
    extracting.value = false
  }
}

async function copyText(text: string, tip: string) {
  try {
    await navigator.clipboard.writeText(text)
    message.success(tip)
  } catch {
    message.warning('当前环境不支持剪贴板复制')
  }
}

const pageRevision = ref(1)
usePageAdapter({
  routeKey: 'file.browser',
  targetRef: () => previewRec.value?.id ? `file:${previewRec.value.id}` : `folder:${currentFolder.value}`,
  revision: () => pageRevision.value,
  capabilities: ['get_context', 'get_selection', 'highlight', 'open_dialog', 'show_result'],
  getContext: () => ({
    currentFolder: currentFolder.value,
    fileType: fileType.value,
    keyword: keyword.value,
    fileCount: files.value.length,
    files: files.value.slice(0, 30).map(f => ({ id: f.id, name: f.name, fileType: f.file_type, sizeBytes: f.size_bytes })),
    previewFileId: previewRec.value?.id || null
  }),
  onCommand: async (action, args) => {
    if (action === 'get_selection') {
      return { selection: previewRec.value ? [{ id: previewRec.value.id, name: previewRec.value.name }] : [] }
    }
    if (action === 'open_dialog' || (action === 'highlight' && args?.targetRef)) {
      const key = String(args?.panel || args?.targetRef || '')
      const id = /^(?:preview:|file:)?(\d+)$/.exec(key)?.[1]
      const file = id ? files.value.find(item => String(item.id) === id) : key === 'preview' ? previewRec.value : null
      if (!file) return { status: 'unsupported', message: '请指定当前目录中的文件 file:<id>' }
      await openPreview(file)
      pageRevision.value++
      return { fileId: file.id }
    }
    if (action === 'highlight') {
      if (args?.folderPath) {
        currentFolder.value = String(args.folderPath)
        await loadFiles()
      } else if (args?.keyword) {
        keyword.value = String(args.keyword)
      }
      pageRevision.value++
      return { currentFolder: currentFolder.value, keyword: keyword.value }
    }
    if (action === 'show_result') {
      if (args?.message || args?.title) message.info(String(args.message || args.title))
      return { shown: true }
    }
    return { status: 'unsupported' }
  }
})

onMounted(loadFiles)
</script>

<style scoped>
.file-vault {
  position: relative;
  min-height: calc(100vh - var(--header-height, 60px));
  display: flex;
  flex-direction: column;
}

.gis-count {
  color: #38bdf8;
}

.file-workspace {
  flex: 1;
  display: flex;
  flex-direction: column;
}

/* ==================== 子目录轻量面包屑与视图切换 ==================== */
.sub-breadcrumb-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  padding: 8px 20px;
  background: rgba(10, 18, 36, 0.72);
  border-bottom: 1px solid rgba(38, 63, 102, 0.55);
  font-size: 12.5px;
}

.crumb-sep {
  color: var(--color-faint);
  padding: 0 2px;
  user-select: none;
}

.crumb-link {
  background: transparent;
  border: none;
  padding: 1px 4px;
  border-radius: 4px;
  color: var(--text-secondary);
  cursor: pointer;
  font-size: 12.5px;
  display: inline-flex;
  align-items: center;
  transition: color 0.14s ease, background 0.14s ease;
}
.crumb-link:hover {
  color: #ffffff;
  background: rgba(104, 159, 255, 0.14);
}

.crumb-current {
  color: var(--text-primary);
  font-weight: 600;
  display: inline-flex;
  align-items: center;
  overflow-wrap: anywhere;
  padding: 1px 4px;
}

.uploading-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 3px 10px;
  border-radius: 999px;
  font-size: 12px;
  color: #bcd6ff;
  background: rgba(22, 93, 255, 0.18);
  border: 1px solid rgba(104, 159, 255, 0.34);
}

.view-toggle {
  display: inline-flex;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  border-radius: 7px;
  padding: 2px;
  gap: 2px;
}

.view-toggle-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 26px;
  padding: 0 10px;
  border: none;
  border-radius: 5px;
  background: transparent;
  color: var(--text-muted);
  font-size: 12px;
  cursor: pointer;
  transition: color 0.14s ease, background 0.14s ease;
}
.view-toggle-btn:hover {
  color: var(--text-primary);
}
.view-toggle-btn.active {
  background: rgba(22, 93, 255, 0.24);
  color: #dbeafe;
  font-weight: 500;
}

/* ==================== 分类筛选与工具栏 ==================== */
.file-toolbar {
  gap: 12px;
}

.category-pills {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.cat-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 11px;
  border-radius: 999px;
  border: 1px solid var(--color-border);
  background: rgba(17, 31, 58, 0.65);
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: border-color 0.14s ease, background 0.14s ease, color 0.14s ease;
}
.cat-pill:hover {
  border-color: var(--color-border-strong);
  color: #ffffff;
  background: var(--color-surface-3);
}
.cat-pill.active {
  border-color: rgba(104, 159, 255, 0.55);
  background: rgba(22, 93, 255, 0.22);
  color: #ffffff;
  font-weight: 600;
}

.cat-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
}
.cat-pill.tone-gis .cat-dot { background: #38bdf8; }
.cat-pill.tone-data .cat-dot { background: #34d399; }
.cat-pill.tone-doc .cat-dot { background: #7fb0ff; }
.cat-pill.tone-media .cat-dot { background: #fb7185; }

.toolbar-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.file-search-input {
  width: 220px;
}

/* ==================== 资产语义图标与徽章 ==================== */
.asset-glyph {
  width: 34px;
  height: 34px;
  border-radius: 8px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 16px;
  flex-shrink: 0;
  border: 1px solid transparent;
}
.asset-glyph.sm {
  width: 26px;
  height: 26px;
  border-radius: 6px;
  font-size: 13px;
}
.asset-glyph.lg {
  width: 40px;
  height: 40px;
  border-radius: 10px;
  font-size: 19px;
}

.asset-glyph.tone-folder {
  color: #fbbf24;
  background: rgba(251, 191, 36, 0.12);
  border-color: rgba(251, 191, 36, 0.26);
}
.asset-glyph.tone-gis {
  color: #38bdf8;
  background: rgba(56, 189, 248, 0.12);
  border-color: rgba(56, 189, 248, 0.28);
}
.asset-glyph.tone-data {
  color: #34d399;
  background: rgba(52, 211, 153, 0.12);
  border-color: rgba(52, 211, 153, 0.26);
}
.asset-glyph.tone-archive {
  color: #a78bfa;
  background: rgba(167, 139, 250, 0.12);
  border-color: rgba(167, 139, 250, 0.28);
}
.asset-glyph.tone-media {
  color: #fb7185;
  background: rgba(251, 113, 133, 0.12);
  border-color: rgba(251, 113, 133, 0.26);
}
.asset-glyph.tone-doc {
  color: #7fb0ff;
  background: rgba(127, 176, 255, 0.12);
  border-color: rgba(127, 176, 255, 0.26);
}
.asset-glyph.tone-neutral {
  color: #94a3b8;
  background: rgba(148, 163, 184, 0.12);
  border-color: rgba(148, 163, 184, 0.22);
}

.asset-badge {
  display: inline-flex;
  align-items: center;
  height: 22px;
  padding: 0 8px;
  border-radius: 5px;
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.02em;
  white-space: nowrap;
  border: 1px solid transparent;
}
.asset-badge.tone-folder {
  color: #fcd34d;
  background: rgba(251, 191, 36, 0.12);
  border-color: rgba(251, 191, 36, 0.28);
}
.asset-badge.tone-gis {
  color: #7dd3fc;
  background: rgba(56, 189, 248, 0.14);
  border-color: rgba(56, 189, 248, 0.3);
}
.asset-badge.tone-data {
  color: #6ee7b7;
  background: rgba(52, 211, 153, 0.12);
  border-color: rgba(52, 211, 153, 0.28);
}
.asset-badge.tone-archive {
  color: #c4b5fd;
  background: rgba(167, 139, 250, 0.14);
  border-color: rgba(167, 139, 250, 0.3);
}
.asset-badge.tone-media {
  color: #fda4af;
  background: rgba(251, 113, 133, 0.12);
  border-color: rgba(251, 113, 133, 0.28);
}
.asset-badge.tone-doc {
  color: #93c5fd;
  background: rgba(22, 93, 255, 0.18);
  border-color: rgba(104, 159, 255, 0.32);
}
.asset-badge.tone-neutral {
  color: #cbd5e1;
  background: rgba(148, 163, 184, 0.12);
  border-color: rgba(148, 163, 184, 0.24);
}

/* ==================== 列表视图精修 ==================== */
.file-table-wrap {
  flex: 1;
}

.name-cell {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.name-body {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.name-trigger {
  background: transparent;
  border: none;
  padding: 0;
  text-align: left;
  color: var(--text-primary);
  font-size: 13.5px;
  font-weight: 500;
  cursor: pointer;
  overflow-wrap: anywhere;
  line-height: 1.35;
  transition: color 0.14s ease;
}
.name-trigger:hover {
  color: #93c5fd;
}
.name-trigger.is-folder {
  font-weight: 600;
  color: #fde68a;
}
.name-trigger.is-folder:hover {
  color: #fef3c7;
}

.name-sub {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 11.5px;
  color: var(--color-faint);
}

.sub-highlight {
  color: #7dd3fc;
}
.sub-highlight.violet {
  color: #c4b5fd;
}

.sub-mime {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--color-faint);
}

.size-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.size-cell.muted {
  color: var(--color-faint);
}

.size-text {
  font-size: 12px;
  color: var(--text-secondary);
}

.size-bar-track {
  width: 72px;
  height: 3px;
  border-radius: 999px;
  background: rgba(38, 63, 102, 0.55);
  overflow: hidden;
}

.size-bar-fill {
  height: 100%;
  border-radius: 999px;
  background: linear-gradient(90deg, #3b78ff, #38bdf8);
}

.time-text {
  font-size: 12px;
  color: var(--text-muted);
}

.action-group {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 4px;
  flex-wrap: wrap;
}

.row-action.accent {
  color: #c4b5fd;
}
.row-action.accent:hover {
  color: #ede9fe;
  background: rgba(167, 139, 250, 0.16);
}

/* ==================== 网格视图 ==================== */
.file-grid-wrap {
  padding: 16px 20px 24px;
  flex: 1;
}

.asset-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(228px, 1fr));
  gap: 12px;
}

.asset-card {
  display: flex;
  flex-direction: column;
  background: linear-gradient(180deg, rgba(17, 31, 58, 0.85), rgba(12, 24, 48, 0.96));
  border: 1px solid var(--color-border);
  border-radius: 10px;
  overflow: hidden;
  transition: border-color 0.15s ease, background 0.15s ease;
}
.asset-card:hover {
  border-color: var(--color-border-strong);
  background: linear-gradient(180deg, rgba(23, 41, 75, 0.9), rgba(14, 27, 54, 0.98));
}
.asset-card.is-folder-card {
  border-color: rgba(251, 191, 36, 0.24);
}
.asset-card.is-folder-card:hover {
  border-color: rgba(251, 191, 36, 0.45);
}

.asset-card-main {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 14px;
  background: transparent;
  border: none;
  text-align: left;
  cursor: pointer;
  color: inherit;
}

.asset-card-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.asset-card-name {
  font-size: 13.5px;
  font-weight: 500;
  color: var(--text-primary);
  line-height: 1.4;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  overflow-wrap: anywhere;
}

.asset-card-meta {
  font-size: 11.5px;
  color: var(--text-muted);
  display: flex;
  align-items: center;
  gap: 5px;
  margin-top: auto;
}

.meta-dot {
  opacity: 0.5;
}

.asset-card-foot {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 8px 10px;
  border-top: 1px solid rgba(38, 63, 102, 0.55);
  background: rgba(10, 18, 36, 0.55);
}

.card-del-btn {
  margin-left: auto;
}

/* ==================== 空状态 ==================== */
.vault-empty {
  padding: 48px 20px;
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  gap: 10px;
}

.vault-empty-icon {
  width: 52px;
  height: 52px;
  border-radius: 12px;
  background: rgba(22, 93, 255, 0.12);
  border: 1px solid rgba(104, 159, 255, 0.26);
  color: var(--color-secondary);
  font-size: 22px;
  display: grid;
  place-items: center;
}

.vault-empty-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--text-primary);
}

.vault-empty-desc {
  max-width: 440px;
  font-size: 12.5px;
  color: var(--text-muted);
  line-height: 1.6;
}

.vault-empty-actions {
  margin-top: 6px;
}

/* ==================== 拖拽上传覆盖层 ==================== */
.drop-overlay {
  position: fixed;
  inset: 0;
  z-index: 1200;
  background: rgba(7, 14, 30, 0.78);
  backdrop-filter: blur(6px);
  display: grid;
  place-items: center;
  pointer-events: none;
}

.drop-overlay-card {
  width: min(460px, 90vw);
  padding: 36px 28px;
  border-radius: 14px;
  border: 2px dashed var(--color-secondary);
  background: rgba(17, 31, 58, 0.94);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  text-align: center;
  box-shadow: 0 24px 64px rgba(2, 6, 18, 0.65);
}

.drop-overlay-icon {
  font-size: 36px;
  color: #689fff;
}

.drop-overlay-title {
  font-size: 16px;
  font-weight: 600;
  color: #ffffff;
}

.drop-overlay-path {
  font-size: 12px;
  color: #93c5fd;
  background: rgba(22, 93, 255, 0.16);
  border: 1px solid rgba(104, 159, 255, 0.28);
  padding: 3px 10px;
  border-radius: 6px;
}

/* ==================== 预览弹窗精修 ==================== */
.preview-modal-header {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  padding-right: 28px;
}

.preview-modal-name {
  font-size: 15px;
  font-weight: 600;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.preview-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.preview-meta-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
}

.preview-meta-items {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 14px;
  font-size: 12px;
  color: var(--text-secondary);
}

.preview-meta-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.meta-k {
  color: var(--color-faint);
}

.media-stage {
  background: #071021;
  border: 1px solid var(--color-border);
  border-radius: 8px;
  padding: 12px;
  display: flex;
  align-items: center;
  justify-content: center;
}

.image-stage {
  background-image: radial-gradient(rgba(104, 159, 255, 0.12) 1px, transparent 1px);
  background-size: 16px 16px;
}

.media-video {
  width: 100%;
  max-height: 480px;
  border-radius: 6px;
}

.media-image {
  max-width: 100%;
  max-height: 520px;
  object-fit: contain;
  border-radius: 4px;
}

.audio-stage {
  background: #071021;
  border: 1px solid var(--color-border);
  border-radius: 10px;
  padding: 28px 24px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
}

.audio-stage-icon {
  font-size: 32px;
  color: #fb7185;
}

.audio-stage-name {
  font-size: 13.5px;
  font-weight: 500;
  color: var(--text-primary);
}

.media-audio {
  width: 100%;
  max-width: 520px;
}

.code-stage {
  border: 1px solid var(--color-border);
  border-radius: 8px;
  overflow: hidden;
  background: #071021;
}

.code-stage-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 7px 12px;
  background: rgba(17, 31, 58, 0.85);
  border-bottom: 1px solid var(--color-border);
  font-size: 11.5px;
  color: var(--text-muted);
}

.code-stage-pre {
  margin: 0;
  padding: 14px;
  color: #cfe0ff;
  font-size: 12.5px;
  line-height: 1.6;
  max-height: 440px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
}

.extract-path-box {
  padding: 7px 11px;
  border-radius: 6px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
  color: #93c5fd;
  font-size: 12.5px;
}

.extract-status {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--text-secondary);
  margin: 0;
}

@media (max-width: 768px) {
  .file-search-input {
    width: 100%;
  }
  .toolbar-actions {
    width: 100%;
  }
}
</style>
