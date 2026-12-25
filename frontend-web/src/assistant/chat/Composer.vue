<template>
  <div
    class="entry"
    :class="{ drag }"
    @dragover.prevent="drag = true"
    @dragleave.self="drag = false"
    @drop.prevent="drop"
  >
    <div class="chips">
      <button
        v-if="page && page.routeKey !== 'assistant.home' && s.pageEnabled"
        @click="s.pageEnabled = false"
        title="解除当前页面关联"
      >
        {{ page.targetRef }} ×
      </button>
      <button v-if="s.skill" @click="s.skill = ''">{{ domains[s.skill.slice(5)] }} ×</button>
      <button v-if="s.regenerate" @click="s.regenerate = false">只读重新生成 ×</button>
      <button
        v-for="(item, i) in s.refs"
        :key="item.kind + ':' + (item.parentId || '') + ':' + item.id"
        class="ref-chip"
        :class="'kind-' + item.kind"
        @click="s.refs.splice(i, 1)"
      >
        <component :is="refIcon(item.kind)" /> {{ item.label }} ×
      </button>
      <span v-for="(item, i) in s.draftFiles" :key="item.fileRef"
        ><button @click="emit('inspect', { file: item })">
          <PaperClipOutlined /> {{ item.name || item.resourceRef }}</button
        ><button aria-label="移除附件" @click="s.draftFiles.splice(i, 1)">×</button></span
      >
      <span v-for="job in jobs" :key="job.id"
        >{{ job.file.name }} · <button v-if="job.failed" @click="upload(job)">重试</button
        ><template v-else>{{ job.pct }}%</template
        ><button v-if="job.failed" @click="jobs.splice(jobs.indexOf(job), 1)">×</button></span
      >
    </div>
    <textarea
      ref="input"
      rows="2"
      v-model="s.draftText"
      placeholder="描述任务，/ 选择技能，@ 引用资源"
      aria-label="消息输入"
      @keydown="key"
      @paste="paste"
      @input="shortcut"
    />
    <div class="entrybar">
      <a-dropdown :trigger="['click']" placement="topLeft">
        <button class="ic add" aria-label="添加附件或资源"><PlusOutlined /></button>
        <template #overlay
          ><a-menu @click="menu">
            <a-menu-item key="file"><PaperClipOutlined /> 上传本地文件</a-menu-item>
            <a-menu-item key="platform-file"><FolderOpenOutlined /> 选择平台文件</a-menu-item>
            <a-menu-divider />
            <a-menu-item key="refs"><DatabaseOutlined /> 引用业务资源　@</a-menu-item>
            <a-menu-item key="skills"><AppstoreOutlined /> 选择技能　/</a-menu-item>
            <a-menu-item key="tools"><ToolOutlined /> 可用工具</a-menu-item>
          </a-menu></template
        ></a-dropdown
      >
      <input ref="picker" type="file" hidden multiple @change="pick" />
      <button class="subtle" @click="open('skills')"><AppstoreOutlined /> 技能</button>
      <ContextUsageRing />
      <a-select
        v-if="s.models.length > 1"
        :bordered="false"
        v-model:value="s.selectedModel"
        @change="model"
        :options="s.models.map((m) => ({ value: m.modelId, label: m.displayName }))"
      />
      <small v-else class="model" :title="s.models[0]?.modelId">{{
        s.models[0]?.displayName || '模型暂不可用'
      }}</small>
      <button v-if="s.runState === 'running'" class="send stop" aria-label="停止生成" @click="stopV2Run">
        <span />
      </button>
      <button v-else class="send" :disabled="!canSend" aria-label="发送" @click="send"><ArrowUpOutlined /></button>
    </div>
    <ResourcePickerModal v-model:open="refModal" />
    <PlatformFilePickerModal v-model:open="fileModal" />
    <a-modal v-model:open="modal" :title="caption" :footer="null" :width="520" class="resource-modal">
      <a-input v-model:value="q" allow-clear placeholder="搜索名称或说明" @pressEnter="chooseFirst" />
      <div class="choices">
        <button v-for="t in filtered" :key="t.name" @click="selectTool(t)">
          <b>{{ mode === 'skills' ? domains[t.name.slice(5)] : t.description.split('。')[0] }}</b
          ><small>{{ t.name }} · {{ mode === 'skills' ? t.count + ' 个工具' : t.description }}</small>
        </button>
        <a-empty v-if="!filtered.length" description="暂无匹配项" />
      </div>
    </a-modal>
  </div>
</template>
<script setup lang="ts">
import { computed, ref, nextTick, watch, onMounted, onUnmounted } from 'vue'
import { message } from 'ant-design-vue'
import {
  AppstoreOutlined,
  ArrowUpOutlined,
  DatabaseOutlined,
  DeploymentUnitOutlined,
  FolderOpenOutlined,
  PaperClipOutlined,
  PlusOutlined,
  SafetyCertificateOutlined,
  TableOutlined,
  ToolOutlined,
} from '@ant-design/icons-vue'
import { getActivePageDescriptor } from '../PageRegistry'
import { aiV2State as s, sendV2Message, stopV2Run, updateV2ConversationMeta } from '../../stores/aiV2Store'
import { uploadAttachmentFile, type ResourceRefKind } from '../../api/aiV2'
import { domains } from './helpers'
import ContextUsageRing from './ContextUsageRing.vue'
import ResourcePickerModal from './ResourcePickerModal.vue'
import PlatformFilePickerModal from './PlatformFilePickerModal.vue'
const emit = defineEmits(['inspect', 'sent'])
const input = ref<HTMLTextAreaElement>(),
  picker = ref<HTMLInputElement>(),
  modal = ref(false),
  refModal = ref(false),
  fileModal = ref(false),
  drag = ref(false),
  mode = ref('skills'),
  q = ref(''),
  jobs = ref<any[]>([])
const page = ref(getActivePageDescriptor())
let timer: number
onMounted(() => {
  timer = window.setInterval(() => {
    page.value = getActivePageDescriptor()
  }, 900)
  if (innerWidth >= 1024) input.value?.focus()
})
onUnmounted(() => clearInterval(timer))
function focus() {
  nextTick(() => input.value?.focus())
}
defineExpose({ focus, open })
watch(
  () => s.draftText,
  async () => {
    await nextTick()
    const el = input.value
    if (el) {
      el.style.height = 'auto'
      el.style.height = Math.min(el.scrollHeight, 184) + 'px'
    }
  },
  { immediate: true },
)
const canSend = computed(
  () => s.draftText.trim() && !s.sending && !s.loadingHistory && s.models.length && !jobs.value.length,
)
async function send() {
  if (!canSend.value) return
  emit('sent')
  try {
    await sendV2Message()
  } catch {
    message.error('发送失败，输入已保留')
  }
  focus()
}
function key(e: KeyboardEvent) {
  if (e.isComposing || e.shiftKey || e.key !== 'Enter') return
  e.preventDefault()
  if (s.runState !== 'running') send()
}
function shortcut() {
  const last = s.draftText.slice(-1)
  if (/(^|\s)[@/]$/.test(s.draftText)) {
    s.draftText = s.draftText.slice(0, -1)
    open(last === '/' ? 'skills' : 'refs')
  }
}
function refIcon(kind: ResourceRefKind) {
  if (kind === 'table') return TableOutlined
  if (kind === 'etl_pipeline') return DeploymentUnitOutlined
  if (kind === 'quality_plan') return SafetyCertificateOutlined
  return DatabaseOutlined
}
function menu({ key }: any) {
  if (key === 'file') picker.value?.click()
  else if (key === 'platform-file') fileModal.value = true
  else open(key)
}
const caption = computed(() => (mode.value === 'skills' ? '治理技能' : '可用工具'))
async function open(key: string) {
  if (key === 'refs') {
    refModal.value = true
    return
  }
  mode.value = key
  q.value = ''
  modal.value = true
  await nextTick()
  setTimeout(() => document.querySelector<HTMLInputElement>('.resource-modal input')?.focus(), 150)
}
function match(x: string) {
  return x.toLowerCase().includes(q.value.trim().toLowerCase())
}
const filtered = computed<any[]>(() =>
  mode.value === 'tools'
    ? s.tools.filter((t) => match(t.name + t.description))
    : Object.keys(domains)
        .map((k) => ({ name: 'omni-' + k, count: s.tools.filter((t) => t.skill === 'omni-' + k).length }))
        .filter((t) => t.count && match(t.name + domains[t.name.slice(5)])),
)
function selectTool(t: any) {
  if (mode.value === 'skills') s.skill = t.name
  else s.draftText += '请使用 ' + t.name + ' '
  modal.value = false
  focus()
}
function chooseFirst() {
  if (filtered.value.length) selectTool(filtered.value[0])
}
function drop(e: DragEvent) {
  drag.value = false
  add(e.dataTransfer?.files)
}
function paste(e: ClipboardEvent) {
  if (e.clipboardData?.files.length) {
    e.preventDefault()
    add(e.clipboardData.files)
  }
}
function pick() {
  add(picker.value?.files)
  if (picker.value) picker.value.value = ''
}
let seq = 0
function add(files?: FileList | null) {
  for (const file of Array.from(files || [])) {
    if (!file.size || file.size > 20 * 1024 * 1024) {
      message.warning('只支持非空文件，单件上限 20 MB')
      continue
    }
    jobs.value.push({ id: ++seq, file, pct: 0, dest: s.draftFiles, conversation: s.activeId })
    upload(jobs.value[jobs.value.length - 1])
  }
}
async function upload(job: any) {
  job.failed = false
  job.pct = 0
  try {
    const res = await uploadAttachmentFile(job.file, job.conversation || undefined, (p) => (job.pct = p))
    job.dest.push({ ...res, name: job.file.name })
    jobs.value.splice(jobs.value.indexOf(job), 1)
  } catch {
    job.failed = true
  }
}
function model(modelId: string) {
  if (s.activeId) updateV2ConversationMeta(s.activeId, { modelId })
}
</script>
