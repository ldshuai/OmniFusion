<template>
  <div
    class="entry"
    :class="{ drag }"
    @dragover.prevent="drag = true"
    @dragleave.self="drag = false"
    @drop.prevent="drop"
  >
    <InboxList ref="list" />
    <div v-if="capabilityError && s.activeId" role="alert" class="ov-actions">
      无法确认操作权限。<button @click="probe()">重试</button>
    </div>
    <div v-else-if="unknownBinding" role="alert" class="ov-actions">
      运行绑定待核实。<button :disabled="locked || s.loadingPlan" @click="refresh()">刷新运行</button>
    </div>
    <div v-if="unresolved.length" class="ov-actions">
      <button :disabled="locked || s.loadingHistory" @click="checkResults()">{{ verifying ? '正在核查' : '查询操作结果' }}</button>
    </div>
    <div v-if="notice" role="status" class="ov-actions">{{ notice }}<button aria-label="关闭操作提示" @click="notice = ''">×</button></div>
    <div class="chips">
      <button
        v-if="page"
        class="page-chip"
        :aria-pressed="s.pageEnabled"
        @click="s.pageEnabled = !s.pageEnabled"
        :title="s.pageEnabled ? '下一次提问将关联当前页面，点击关闭' : '下一次提问不关联当前页面，点击开启'"
      >
        {{ s.pageEnabled ? '已关联' : '关联页面' }} · {{ page.name }}
        <span v-if="page.selection">{{ page.selection }}</span>
      </button>
      <span v-if="s.skill">
        <button @click="open('skills')">{{ domains[s.skill.slice(5)] }}</button>
        <button aria-label="移除技能" @click="s.skill = ''">×</button>
      </span>
      <button v-if="s.regenerate" @click="s.regenerate = false">只读重新生成 ×</button>
      <span
        v-for="(item, i) in s.refs"
        :key="resourceKey(item)"
        class="draft-resource"
      >
        <a-popover trigger="click" :title="resourceTypes[item.kind]">
          <template #content>
            <div class="draft-preview">{{ item.label }}</div>
            <div v-if="item.stale">该资源已失效，请重新选择。</div>
            <div v-else>发送后将在本次提问中引用。</div>
          </template>
          <button :aria-label="'查看引用 ' + item.label">
            <component :is="refIcon(item.kind)" /> {{ item.label }}
          </button>
        </a-popover>
        <button :aria-label="'移除引用 ' + item.label" @click="s.refs.splice(i, 1)">×</button>
      </span>
      <span v-for="(item, i) in s.draftFiles" :key="item.fileRef"
        ><button @click="emit('inspect', { file: item })">
          <PaperClipOutlined /> {{ item.name || '待发送附件' }}</button
        ><button aria-label="移除附件" @click="s.draftFiles.splice(i, 1)">×</button></span
      >
      <span v-for="job in draftJobs" :key="job.id"
        >{{ job.file.name }} · <button v-if="job.failed" @click="upload(job)">重试</button
        ><template v-else>{{ job.pct }}%</template
        ><button v-if="job.failed" aria-label="移除失败附件" @click="jobs.splice(jobs.indexOf(job), 1)">×</button></span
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
    <div v-if="reply" class="queue-options" role="status">上一轮需要你补充信息。请直接回复，待办将继续等待。</div>
    <div v-if="queueMode" class="queue-options">
      <label><input type="checkbox" v-model="withdrawOnStop" /> 前序取消时撤回本条</label>
      <small v-if="queueMode === 'follow' && !automatic">本轮结束后需重新发送</small>
      <small v-if="queueMode === 'append' && snapshot?.state === 'held'">追加后仍需确认</small>
    </div>
    <div class="entrybar" :class="{ 'with-queue': queueMode }">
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
      <a-dropdown :trigger="['click']" placement="topLeft">
        <button
          type="button"
          class="subtle"
          :title="s.approvalMode === 'ask'
            ? '严格确认（Ask）：除只读白名单外每次写操作均需人工确认'
            : '智能审批（Auto）：常规明确写操作自动评估放行，高危操作强制确认'"
        >
          <SafetyCertificateOutlined />
          {{ s.approvalMode === 'ask' ? '严格确认' : '智能审批' }}
        </button>
        <template #overlay>
          <a-menu @click="({ key }: any) => setV2ApprovalMode(key === 'ask' ? 'ask' : 'auto')">
            <a-menu-item key="auto">智能审批（Auto · 默认）</a-menu-item>
            <a-menu-item key="ask">严格确认（Ask · 逐步审批）</a-menu-item>
          </a-menu>
        </template>
      </a-dropdown>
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
      <button v-if="queueMode" class="send-follow" :disabled="!canSend" @click="send(queueMode)">
        {{ queueMode === 'follow' ? '完成后继续' : '追加到队尾' }}
      </button>
      <button
        v-if="s.runState === 'running' && !unknownBinding"
        class="send stop"
        :class="{ 'stop-plan': s.runPlanId || !s.runId }"
        :aria-label="stopLabel"
        :title="stopLabel"
        :disabled="!s.runId || locked || !capabilities"
        @click="stop()"
      >
        <template v-if="s.runPlanId || !s.runId">{{ stopLabel }}</template>
        <span v-else aria-hidden="true" />
      </button>
      <button v-else-if="reply" class="send-follow" :disabled="!canSend || s.regenerate || !!inbox.readError.value" @click="send('reply')">回复澄清</button>
      <button v-else-if="s.runState !== 'running' && !items.length" class="send" :disabled="!canSend" aria-label="发送" @click="send('ordinary')"><ArrowUpOutlined /></button>
      <button v-if="!reply && items.length && snapshot?.state === 'held' && s.runState !== 'running'" class="send-follow" :disabled="!canSend" @click="send('ordinary')">独立提问</button>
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
import { computed, ref, nextTick, watch, onMounted } from 'vue'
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
import { activePageDisplay as page } from '../PageRegistry'
import InboxList from './InboxList.vue'
import { useRunControl } from './useRunControl'
import { aiV2State as s, setV2ApprovalMode, updateV2ConversationMeta } from '../../stores/aiV2Store'
import { uploadAttachmentFile, type ResourceRefKind } from '../../api/aiV2'
import { domains } from './helpers'
import { resourceKey, resourceTypes } from './panelData'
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
const {
  inbox, stop, stopLabel, locked, capabilityError, capabilities, probe, notice,
  unknownBinding, refresh, unresolved, verifying, checkResults,
} = useRunControl()
const list = ref<InstanceType<typeof InboxList>>()
const { items, available, blocked, snapshot, canAppend, automatic, reply } = inbox
const withdrawOnStop = ref(false)
const queueMode = computed(() => {
  if (!available.value || s.regenerate) return
  if (canAppend.value) return 'append'
  if (s.runState === 'running' && s.runId) return 'follow'
})
watch(() => s.activeId, () => { withdrawOnStop.value = false })
onMounted(() => {
  if (innerWidth >= 1024) input.value?.focus()
})
function focus() {
  nextTick(() => input.value?.focus())
}
defineExpose({ focus, open })
watch(() => s.draftFiles, () => {
  modal.value = refModal.value = fileModal.value = false
})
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
// A new conversation gets an ID on first send. Its draft array stays with it across that change.
const draftJobs = computed(() => jobs.value.filter(job => job.dest === s.draftFiles))
const canSend = computed(
  () => s.draftText.trim() && !s.sending && !blocked.value && !locked.value && !s.loadingHistory && s.models.length && !draftJobs.value.length,
)
async function send(mode: 'ordinary' | 'follow' | 'append' | 'reply') {
  if (!canSend.value) {
    if (s.draftText.trim() && !s.models.length) message.info('模型暂不可用，输入已保留。请等待模型加载或刷新页面。')
    return
  }
  emit('sent')
  const submittedDraft = s.draftFiles
  const submittedPolicy = withdrawOnStop.value
  try {
    const accepted = await inbox.submit(mode, submittedPolicy ? 'withdraw' : 'keep')
    if (submittedDraft !== s.draftFiles) return
    if (accepted && !s.draftText && submittedPolicy === withdrawOnStop.value) withdrawOnStop.value = false
  } catch {
    message.error('发送失败，输入已保留')
  }
  focus()
}
function key(e: KeyboardEvent) {
  if (e.isComposing || e.keyCode === 229 || modal.value || refModal.value || fileModal.value) return
  if (e.altKey && e.key === 'ArrowUp' && !e.shiftKey && !e.ctrlKey && !e.metaKey) {
    e.preventDefault()
    if (!e.repeat) list.value?.editLast()
    return
  }
  if (e.key !== 'Enter' || e.shiftKey) return
  e.preventDefault()
  if (e.repeat || e.altKey || (e.ctrlKey && e.metaKey)) return
  if (queueMode.value) void send(queueMode.value)
  else if (!e.ctrlKey && !e.metaKey && reply.value) void send('reply')
  else if (!e.ctrlKey && !e.metaKey && !items.value.length && s.runState !== 'running') void send('ordinary')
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

<style scoped>
.page-chip {
  text-align: left;
}
.page-chip > span {
  display: block;
}
.chips .page-chip[aria-pressed='false'] {
  color: var(--color-text-dim);
  background: var(--color-surface-3);
}
.draft-resource {
  display: inline-flex;
  align-items: center;
}
.draft-preview {
  max-width: min(320px, 80vw);
  overflow-wrap: anywhere;
}
.entrybar :deep(.ant-select) {
  min-width: 0;
}
.entrybar .send.stop-plan {
  width: auto;
  padding-inline: 8px;
  font-size: 12px;
  border-radius: 8px;
  color: var(--ink);
  background: var(--color-surface-3);
}
</style>

<style scoped>
.queue-options { margin: 3px 5px; font-size: 12px; display: flex; flex-wrap: wrap; gap: 8px; align-items: center; color: var(--color-text-secondary); }
.queue-options input { accent-color: var(--color-primary); vertical-align: middle; }
.entrybar.with-queue { flex-wrap: wrap; }
.entrybar .send-follow { font-size: 13px; padding: 6px 10px; border-radius: 16px; background: var(--color-primary); color: var(--color-on-primary); flex: none; }
.entrybar .send-follow:disabled { opacity: .55; }
</style>
