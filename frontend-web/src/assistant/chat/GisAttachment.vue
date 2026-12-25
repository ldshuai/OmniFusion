<template>
  <div class="gis-file" :class="{ 'has-thumb': isImage }">
    <div v-if="isImage" class="thumb-wrap" @click="open(true)" :title="'点击查看大图：' + file.name">
      <img v-if="thumbUrl" class="thumb" :src="thumbUrl" :alt="file.name" />
      <div v-else class="thumb-placeholder">{{ thumbLoading ? '加载图片中…' : '点击预览图片' }}</div>
    </div>
    <div class="meta-row">
      <div class="meta-info"><strong>{{ file.name }}</strong><small>{{ size }}</small></div>
      <button v-if="previewable" :disabled="busy" @click="open(true)">{{ isImage ? '查看大图' : '预览' }}</button>
      <button :disabled="busy" @click="open(false)">{{ busy ? '读取中…' : '下载' }}</button>
    </div>
    <a-modal :open="modalOpen" :title="file.name" :footer="null" width="82vw" @cancel="closeModal">
      <img v-if="previewUrl && isImage" class="modal-img" :src="previewUrl" :alt="file.name" />
      <iframe v-else-if="previewUrl" :src="previewUrl" :title="file.name" />
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { message } from 'ant-design-vue'
import { fetchGisArtifact, type GisArtifact } from '../../api/aiV2'

const props = defineProps<{ conversation: string; file: GisArtifact }>()
const thumbUrl = ref('')
const thumbLoading = ref(false)
const previewUrl = ref('')
const modalOpen = ref(false)
const busy = ref(false)
const baseMime = computed(() => (props.file.mimeType || '').split(';')[0].trim())
const isImage = computed(() => ['image/png', 'image/jpeg', 'image/svg+xml'].includes(baseMime.value))
const previewable = computed(() => isImage.value || baseMime.value === 'application/pdf')
const size = computed(() => {
  const n = props.file.sizeBytes
  return n < 1024 ? n + ' B' : n < 1048576 ? (n / 1024).toFixed(1) + ' KB' : (n / 1048576).toFixed(1) + ' MB'
})

let disposed = false
const ownedUrls = new Set<string>()

function trackUrl(blob: Blob) {
  const url = URL.createObjectURL(blob)
  ownedUrls.add(url)
  return url
}

function closeModal() {
  modalOpen.value = false
}

onMounted(async () => {
  if (!isImage.value || !props.conversation || !props.file.artifactId) return
  thumbLoading.value = true
  try {
    const blob = await fetchGisArtifact(props.conversation, props.file)
    if (disposed) return
    thumbUrl.value = trackUrl(blob)
  } catch {
    // 静默降级为按钮预览，避免刷屏报错
  } finally {
    thumbLoading.value = false
  }
})

onUnmounted(() => {
  disposed = true
  for (const url of ownedUrls) URL.revokeObjectURL(url)
  ownedUrls.clear()
})

async function open(show: boolean) {
  if (show && isImage.value && thumbUrl.value) {
    previewUrl.value = thumbUrl.value
    modalOpen.value = true
    return
  }
  if (!show && thumbUrl.value) {
    triggerDownload(thumbUrl.value)
    return
  }
  busy.value = true
  try {
    const data = await fetchGisArtifact(props.conversation, props.file)
    if (disposed) return
    const url = trackUrl(data)
    if (isImage.value && !thumbUrl.value) thumbUrl.value = url
    if (show) {
      previewUrl.value = url
      modalOpen.value = true
    } else {
      triggerDownload(url)
    }
  } catch {
    if (!disposed) message.error('无法读取成果，请检查权限或稍后重试')
  } finally {
    busy.value = false
  }
}

function triggerDownload(url: string) {
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = props.file.name
  anchor.click()
}
</script>

<style scoped>
.gis-file { display:flex; flex-direction:column; gap:8px; padding:10px 14px; border:1px solid #849bb84d; border-radius:10px; margin:8px 0; max-width:560px; background:var(--color-surface-2); color:var(--color-foreground) }
.gis-file.has-thumb { max-width:640px }
.thumb-wrap { cursor:zoom-in; border-radius:8px; overflow:hidden; border:1px solid #e5ebf3; background:#f7f9fc; display:flex; align-items:center; justify-content:center; min-height:120px }
.thumb { display:block; width:100%; max-height:360px; object-fit:contain; background:#fff }
.thumb-placeholder { padding:24px; color:#6b7c93; font-size:13px }
.meta-row { display:flex; gap:12px; align-items:center }
.meta-info { flex:1; min-width:0; overflow-wrap:anywhere }
.meta-info small { display:block; opacity:.7 }
.meta-row button { color:var(--color-info); cursor:pointer; background:none; border:none; padding:4px; white-space:nowrap }
.modal-img { display:block; margin:auto; max-width:100%; max-height:78vh }
iframe { width:100%; height:75vh; border:0 }
</style>
