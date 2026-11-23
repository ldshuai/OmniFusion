<template>
  <div class="page-card">
    <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 16px; flex-wrap: wrap; gap: 12px">
      <a-space>
        <a-upload :customRequest="onUpload" :showUploadList="false">
          <a-button type="primary">上传文件（支持视频/音频/文档/CSV/Excel/JSON）</a-button>
        </a-upload>
        <a-select v-model:value="fileType" style="width: 140px" @change="loadFiles">
          <a-select-option value="ALL">全部分类</a-select-option>
          <a-select-option value="CSV">CSV</a-select-option>
          <a-select-option value="EXCEL">Excel / XLSX</a-select-option>
          <a-select-option value="JSON">JSON</a-select-option>
          <a-select-option value="DOC">文档 (DOCX/PDF/TXT)</a-select-option>
          <a-select-option value="VIDEO">视频</a-select-option>
          <a-select-option value="AUDIO">音频</a-select-option>
        </a-select>
        <a-input-search v-model:value="keyword" placeholder="按文件名搜索" style="width: 220px" @search="loadFiles" allowClear />
      </a-space>
      <a-button @click="loadFiles">刷新</a-button>
    </div>

    <a-table :dataSource="files" :columns="columns" rowKey="id" :loading="loading">
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'file_type'">
          <a-tag color="blue">{{ record.file_type }}</a-tag>
        </template>
        <template v-else-if="column.key === 'size_bytes'">
          {{ formatSize(record.size_bytes) }}
        </template>
        <template v-else-if="column.key === 'actions'">
          <a-space>
            <a-button size="small" @click="openPreview(record)">预览</a-button>
            <a-button size="small" @click="downloadFile(record)">下载</a-button>
            <a-popconfirm title="确认删除该文件？" @confirm="removeFile(record.id)">
              <a-button size="small" danger>删除</a-button>
            </a-popconfirm>
          </a-space>
        </template>
      </template>
    </a-table>

    <a-modal v-model:open="previewOpen" :title="`文件预览 - ${previewRec?.name || ''}`" :footer="null" width="760px">
      <div v-if="previewRec">
        <video v-if="previewRec.file_type === 'VIDEO'" :src="previewUrl" controls style="width: 100%; max-height: 460px" />
        <audio v-else-if="previewRec.file_type === 'AUDIO'" :src="previewUrl" controls style="width: 100%" />
        <img v-else-if="previewRec.file_type === 'IMAGE'" :src="previewUrl" style="max-width: 100%; max-height: 460px" />
        <pre v-else-if="previewText !== null" style="background: #f5f7fa; padding: 12px; border-radius: 6px; max-height: 440px; overflow: auto">{{ previewText }}</pre>
        <a-alert v-else type="info" show-icon message="该格式暂不支持浏览器内联渲染，请点击下载查看。" />
      </div>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted } from 'vue'
import { message } from 'ant-design-vue'
import http from '../api/http'

const files = ref<any[]>([])
const loading = ref(false)
const fileType = ref('ALL')
const keyword = ref('')
const previewOpen = ref(false)
const previewRec = ref<any>(null)
const previewUrl = ref('')
const previewText = ref<string | null>(null)

const columns = [
  { title: 'ID', dataIndex: 'id', width: 70 },
  { title: '文件名', dataIndex: 'name' },
  { title: '分类', key: 'file_type', width: 110 },
  { title: 'MIME', dataIndex: 'mime_type', width: 180, ellipsis: true },
  { title: '大小', key: 'size_bytes', width: 110 },
  { title: '上传时间', dataIndex: 'created_at', width: 200 },
  { title: '操作', key: 'actions', width: 210 }
]

const formatSize = (bytes: number) => {
  if (!bytes) return '0 B'
  const units = ['B', 'KB', 'MB', 'GB']
  let idx = 0
  let v = bytes
  while (v >= 1024 && idx < units.length - 1) { v /= 1024; idx++ }
  return `${v.toFixed(1)} ${units[idx]}`
}

const loadFiles = async () => {
  loading.value = true
  try {
    files.value = (await http.get('/files', { params: { fileType: fileType.value, keyword: keyword.value } })) as any
  } finally {
    loading.value = false
  }
}

const onUpload = async (opt: any) => {
  const fd = new FormData()
  fd.append('file', opt.file)
  try {
    await http.post('/files/upload', fd, { headers: { 'Content-Type': 'multipart/form-data' } })
    message.success('文件上传成功')
    opt.onSuccess?.()
    loadFiles()
  } catch (e) {
    opt.onError?.(e)
  }
}

const openPreview = async (rec: any) => {
  const token = localStorage.getItem('dc_token') || ''
  previewRec.value = rec
  previewUrl.value = `/api/files/${rec.id}/preview?token=${encodeURIComponent(token)}`
  previewText.value = null
  if (['CSV', 'JSON', 'DOC'].includes(rec.file_type) && (rec.mime_type?.startsWith('text/') || rec.name.endsWith('.json') || rec.name.endsWith('.csv') || rec.name.endsWith('.md') || rec.name.endsWith('.txt'))) {
    const resp = await fetch(previewUrl.value)
    previewText.value = (await resp.text()).slice(0, 8000)
  }
  previewOpen.value = true
}

const downloadFile = (rec: any) => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/files/${rec.id}/download?token=${encodeURIComponent(token)}`, '_blank')
}

const removeFile = async (id: number) => {
  await http.delete(`/files/${id}`)
  message.success('已删除')
  loadFiles()
}

onMounted(loadFiles)
</script>
