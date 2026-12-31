<template>
  <div lang="zh-Hans" class="govern" :class="{ compact, hasDetail: !!detail, wide }">
    <div class="shade" v-if="rail && !compact" @click="rail = false" />
    <aside class="rail" :inert="covered" v-if="rail && !compact">
      <div class="brand">
        <Brand /> 数据治理助手<button class="ic" aria-label="收起会话列表" @click="rail = false">
          <MenuFoldOutlined />
        </button>
      </div>
      <button class="start" @click="fresh"><FormOutlined /> 新建对话</button>
      <label class="search"
        ><SearchOutlined /><input v-model="s.searchText" @input="search" placeholder="搜索历史会话"
      /></label>
      <div class="hist">
        <ProjectRailSection
          @select-conversation="select"
          @new-project-chat="startNewProjectChat"
          @conversation-action="action"
          @close-narrow="closeNarrow"
        />
        <section v-for="[name, rows] in groups" :key="name">
          <small>{{ name }}</small>
          <div class="historyrow" v-for="c in rows" :key="c.id" :class="{ chosen: ps.viewMode === 'chat' && s.activeId === c.id }">
            <button :title="c.title" @click="select(c.id)">{{ c.title }}</button>
            <a-dropdown :trigger="['click']" placement="bottomRight">
              <button class="ic" aria-label="会话操作"><MoreOutlined /></button>
              <template #overlay
                ><a-menu @click="({ key }: any) => action(key, c)">
                  <a-menu-item key="pin">{{ c.pinned ? '取消置顶' : '置顶' }}</a-menu-item>
                  <a-menu-item key="rename">重命名</a-menu-item>
                  <a-sub-menu key="move" title="移动到项目" v-if="activeProjects.length">
                    <a-menu-item v-for="p in activeProjects" :key="'move:' + p.id">{{ p.name }}</a-menu-item>
                  </a-sub-menu>
                  <a-menu-item key="unassign" v-if="c.projectId">移出项目</a-menu-item>
                  <a-menu-item key="archive">{{ c.archived ? '移出归档' : '归档' }}</a-menu-item>
                  <a-menu-item key="md">导出 Markdown</a-menu-item>
                  <a-menu-item key="json">导出 JSON</a-menu-item>
                  <a-menu-item key="delete" danger>删除</a-menu-item>
                </a-menu></template
              >
            </a-dropdown>
          </div>
        </section>
        <small v-if="!groups.length">{{ s.loadingList ? '读取中…' : '暂无未归属会话' }}</small>
        <button class="subtle" v-if="s.cursor" @click="moreChats">加载更多</button>
      </div>
      <div class="railfoot">
        <button
          @click="
            s.showArchived = !s.showArchived;
            loadModelsAndConversations()
          "
        >
          <InboxOutlined />{{ s.showArchived ? '返回全部会话' : '归档会话' }}
        </button>
        <button :class="{ chosen: ps.viewMode === 'trash' }" @click="openTrash()">
          <DeleteOutlined /> 文档回收站
        </button>
        <button @click="openMemory()"><SettingOutlined /> 记忆设置</button>
        <router-link to="/datasources"><ArrowLeftOutlined /> 返回平台</router-link>
      </div>
    </aside>
    <main class="stage" :inert="covered" :class="{ empty: !showNonChatView && empty }">
      <header class="topline">
        <button v-if="!compact && !rail" class="ic" aria-label="展开会话列表" @click="rail = true">
          <MenuUnfoldOutlined />
        </button>
        <Brand v-if="compact" />
        <b>{{ headerTitle }}</b>
        <button
          v-if="!compact && ps.viewMode === 'chat' && activeConversationProject"
          class="project-badge"
          title="打开所属项目"
          @click="openProjectView(activeConversationProject.id, 'threads')"
        >
          <FolderOutlined /> <span>{{ activeConversationProject.name }}</span>
        </button>
        <a-select
          v-if="compact && !s.activeId && activeProjects.length"
          :value="s.pendingProjectId || undefined"
          size="small"
          style="width: 132px"
          placeholder="选择项目"
          allow-clear
          :options="activeProjects.map((p) => ({ value: p.id, label: p.name }))"
          @change="(val: any) => (ps.compactProjectId = s.pendingProjectId = val ? String(val) : '')"
        />
        <router-link
          v-if="compact && compactJumpProjectId"
          :to="{ path: '/assistant', query: { project: compactJumpProjectId, tab: 'documents' } }"
          class="subtle"
          title="前往完整项目页管理指令、记忆与文档"
        >
          <FolderOutlined /> 管理项目
        </router-link>
        <button v-if="compact || !rail" class="ic" title="新建对话" @click="fresh"><FormOutlined /></button>
        <ApprovalGrantsPopover v-if="!showNonChatView" />
        <button v-if="!showNonChatView" aria-label="会话面板" title="会话面板" class="subtle" @click="inspect({ panel: true })">
          <ProfileOutlined /><span v-if="!compact">会话面板</span>
        </button>
        <a-dropdown v-if="!compact" :trigger="['click']">
          <button class="ic" aria-label="更多选项"><MoreOutlined /></button>
          <template #overlay
            ><a-menu
              @click="({ key }: any) => (key === 'memory' ? openMemory() : exportV2ConversationFile(key))"
            >
              <a-menu-item key="memory">记忆设置</a-menu-item>
              <a-menu-item key="md" :disabled="!s.activeId">导出 Markdown</a-menu-item>
              <a-menu-item key="json" :disabled="!s.activeId">导出 JSON</a-menu-item>
            </a-menu></template
          >
        </a-dropdown>
        <template v-else
          ><router-link to="/assistant" class="ic" title="完整会话"><ExpandOutlined /></router-link
          ><button class="ic" @click="closeAiSidebar" aria-label="关闭侧栏"><CloseOutlined /></button
        ></template>
      </header>
      <ProjectDetailView
        v-if="!compact && ps.viewMode === 'project'"
        @open-conversation="openConvFromProject"
        @new-project-chat="startNewProjectChat"
      />
      <ProjectTrashView v-else-if="!compact && ps.viewMode === 'trash'" />
      <template v-else>
      <div class="viewport" ref="viewport" v-show="!empty" @scroll="track">
        <div class="column">
          <button v-if="s.hasOlder" :disabled="s.loadingOlder" class="subtle older" @click="older">
            {{ s.loadingOlder ? '正在加载' : s.olderError ? '重试加载更早消息' : '查看更早消息' }}
          </button>
          <a-spin v-if="s.loadingHistory" />
          <button v-else-if="s.historyError" class="subtle" @click="select(s.activeId)">{{ s.historyError }}</button>
          <article v-for="(m, i) in s.messages" :key="m.id" :class="m.role">
            <template v-if="m.role === 'user'">
              <div class="bubble">{{ m.body }}</div>
              <div v-if="resourceArtifacts(m).length" class="res-pills">
                <button
                  v-for="r in resourceArtifacts(m)"
                  :key="(r.resourceType || r.kind) + ':' + (r.parentId || '') + ':' + r.id"
                  type="button"
                  class="res-pill"
                  :class="['kind-' + (r.resourceType || 'datasource'), { stale: r.stale }]"
                  :title="r.stale ? '该资源当前可能已不存在' : '查看资源'"
                  :disabled="!!r.stale"
                  @click="openResource(r)"
                >
                  <component :is="resourceIcon(r.resourceType)" />
                  <span class="res-pill-label">{{ r.label }}</span>
                  <span v-if="r.stale" class="res-pill-stale">已失效</span>
                </button>
              </div>
              <div v-for="file in fileArtifacts(m)" :key="file.fileRef" style="display: flex; align-items: center; gap: 6px">
                <button class="subtle" @click="inspect({ file })">
                  <PaperClipOutlined /> {{ file.name || file.resourceRef || '会话附件' }}
                </button>
                <button
                  v-if="activeConversationProject && activeConversationProject.status === 'active' && file.resourceRef"
                  class="subtle"
                  title="保存到当前项目文档架"
                  @click="saveBubbleFileToProject(file)"
                >
                  保存到项目
                </button>
              </div>
              <div class="actions">
                <button title="引用追问" @click="quote(m)">引用追问</button
                ><button @click="copy(m.body)" title="复制"><CopyOutlined /></button
                ><button @click="edit(i)" :disabled="busy" title="编辑后发送"><EditOutlined /></button>
              </div>
              <Activity
                v-if="m.turn || (i === s.messages.length - 2 && busy)"
                :turn="m.turn"
                :active="i === s.messages.length - 2 && busy"
                @inspect="inspect"
                @retry="retry(i)"
              />
            </template>
            <template v-else>
              <div class="by"><Brand />数据治理助手</div>
              <Prose :text="m.body" @inspect="inspect" />
              <span class="pulse" v-if="busy && i === s.messages.length - 1">生成中…</span>
              <SqlResultVisualizer
                v-for="snap in m.sqlResults || []"
                :key="snap.snapshotId || snap.executedSql"
                :result="snap"
                compact
                @expand="inspect({ name: snap.datasourceName ? snap.datasourceName + ' · 查询结果' : 'SQL 查询结果', data: snap })"
                @fill="fill"
              />
              <div v-for="a in m.artifacts" :key="a.artifactId || a.id">
                <GisAttachment v-if="(a.kind === 'gis' || a.kind === 'sql') && a.artifactId" :conversation="s.activeId" :file="a" />
                <button v-else class="subtle" @click="inspect(fileDetail(a))">
                  {{ a.name || '查看产物' }}
                </button>
              </div>
              <div
                class="token-usage"
                v-if="!busy && tokenUsage(s.messages[i - 1]?.turn)"
                :title="
                  '输入: ' +
                  tokenUsage(s.messages[i - 1]?.turn)!.inputTokens.toLocaleString() +
                  ' / 输出: ' +
                  tokenUsage(s.messages[i - 1]?.turn)!.outputTokens.toLocaleString() +
                  ' / 总计: ' +
                  tokenUsage(s.messages[i - 1]?.turn)!.totalTokens.toLocaleString()
                "
              >
                <span class="token-label">
                  <svg class="token-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <circle cx="8" cy="8" r="6" />
                    <path d="M18.09 10.37A6 6 0 1 1 10.34 18" />
                    <path d="M7 6h1v4" />
                    <path d="m16.71 13.88.7.71-2.82 2.82" />
                  </svg>
                  Tokens
                </span>
                <span>输入: {{ formatTokens(tokenUsage(s.messages[i - 1]?.turn)!.inputTokens) }}</span>
                <span>输出: {{ formatTokens(tokenUsage(s.messages[i - 1]?.turn)!.outputTokens) }}</span>
                <span>总计: {{ formatTokens(tokenUsage(s.messages[i - 1]?.turn)!.totalTokens) }}</span>
              </div>
              <div class="actions" v-if="!busy">
                <button title="复制回答" @click="copy(m.body)"><CopyOutlined /></button>
                <button v-if="s.messages[i - 1]?.role === 'user'" title="只读重新生成" @click="retry(i - 1)">
                  <ReloadOutlined />
                </button>
                <button v-if="s.messages[i - 1]?.turn?.state === 'done'" title="从这里创建分支" @click="fork(m)">
                  <BranchesOutlined /> 分支
                </button>
                <button @click="fill('请接着上文继续回答，避免重复已执行的操作。')">继续回答</button>
                <button @click="quote(m)">引用追问</button>
              </div>
            </template>
          </article>
          <GisJobs />
          <ToolApprovalCard
            v-if="s.runState === 'waiting_approval' && s.pendingApproval"
            :request="s.pendingApproval"
            :submitting="s.submittingApproval"
            @submit="handleApprovalSubmit"
          />
          <ClarificationCard
            v-if="!busy && s.runState !== 'waiting_approval' && s.pendingClarification"
            :request="s.pendingClarification"
            :submitting="s.sending || inbox.busy.value"
            @submit="submitClarification"
          />
          <button v-if="s.activePlan" class="progress" @click="inspect({ panel: true })">
            <ProfileOutlined /> {{ s.activePlan.goal }} · {{ s.activePlan.steps.length ? completed + '/' + s.activePlan.steps.length : '等待生成步骤' }}
            <progress v-if="s.activePlan.steps.length" :value="completed" :max="s.activePlan.steps.length" />
          </button>
          <div v-if="!busy && s.runState !== 'waiting_approval' && !s.pendingClarification && s.messages[s.messages.length - 1]?.role === 'assistant'" class="follow">
            <button v-for="x in suggestions" :key="x" @click="fill(x)">{{ x }} <ArrowRightOutlined /></button>
          </div>
        </div>
      </div>
      <div class="welcome" v-if="empty">
        <Brand />
        <h1>{{ compact ? '从当前页面开始' : pendingActiveProject ? `在「${pendingActiveProject.name}」中开始新对话` : '今天想处理什么数据？' }}</h1>
      </div>
      <div class="composer">
        <div v-if="!compact && empty && !s.activeId && pendingActiveProject" class="project-scope-bar">
          <div class="project-scope-main">
            <FolderOutlined class="project-scope-ico" />
            <div class="project-scope-text">
              <strong>当前归属项目：{{ pendingActiveProject.name }}</strong>
              <span>发送首条消息时创建会话，自动应用项目指令、记忆与文档架</span>
            </div>
          </div>
          <button type="button" class="project-scope-clear" @click="clearPendingProject">改为普通会话</button>
        </div>
        <button class="latest" v-if="!following && !empty" @click="bottom"><ArrowDownOutlined /> 回到最新</button>
        <div v-if="s.runState === 'waiting_approval'" class="notice" role="status">
          当前有高风险操作待确认，请在上方审批卡片中批准或拒绝。
          <button :disabled="s.submittingApproval" @click="cancelWaitingApproval">停止并取消待审批操作</button>
        </div>
        <div v-if="s.connectionNotice" class="notice" role="status">
          {{ clean(s.connectionNotice) }}
          <button v-if="!busy && s.activeId" @click="select(s.activeId)">刷新会话</button>
        </div>
        <Composer v-show="s.runState !== 'waiting_approval'" ref="editor" @sent="bottom" @inspect="inspect" />
        <div class="examples" v-if="empty">
          <div class="tabs">
            <button v-for="(_, k) in examples" :key="k" :class="{ on: topic === k }" @click="topic = String(k)">
              {{ domains[k] }}
            </button>
          </div>
          <button class="suggest" v-for="x in examples[topic]" :key="x" @click="fill(x)">
            <MessageOutlined />{{ x }}<ArrowRightOutlined />
          </button>
        </div>
        <small class="hint" v-if="!compact && !empty">回答由 AI 生成，请核对重要信息</small>
      </div>
      </template>
    </main>
    <Inspector
      v-if="detail"
      v-model:memory="settings"
      :value="detail"
      :detail-key="detailKey"
      :wide="wide"
      @wide="wide = !wide"
      @close="dismissPanel"
      @inspect="inspect"
      @fill="fill"
    />
    <a-modal
      :open="!!target" :title="target?.title"
      :closable="!checking" :keyboard="!checking" :mask-closable="false"
      :footer="null" @cancel="!checking && dismiss()"
    >
      <p v-if="warning" role="alert">{{ warning }}</p>
      <p style="overflow-wrap:anywhere">{{ target?.description }}</p>
      <p v-if="target?.command?.action !== 'instance'">已提交的业务任务不会自动停止或回滚。</p>
      <p v-if="inbox.items.value.length && (target?.legacyRun || target?.command?.action === 'run')">
        前序取消后，关联待办默认保留并等待确认。选择“前序取消时撤回”的待办将自动撤回。
      </p>
      <a-space>
        <a-button ref="safeAction" :disabled="checking" @click="dismiss">{{ target?.safe }}</a-button>
        <a-button danger :loading="checking" @click="confirmStop">{{ target?.confirm }}</a-button>
      </a-space>
    </a-modal>
    <a-modal v-model:open="renaming" title="重命名会话" @ok="rename" ok-text="保存" cancel-text="取消"
      ><a-input v-model:value="newTitle" maxlength="80" @pressEnter="rename"
    /></a-modal>
  </div>
</template>
<script setup lang="ts">
import { ref, computed, provide, watch, nextTick, onMounted, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import GisAttachment from './GisAttachment.vue'
import GisJobs from './GisJobs.vue'
import { Modal, message } from 'ant-design-vue'
import {
  MenuFoldOutlined,
  MenuUnfoldOutlined,
  FormOutlined,
  FolderOutlined,
  DeleteOutlined,
  SearchOutlined,
  MoreOutlined,
  InboxOutlined,
  SettingOutlined,
  ArrowLeftOutlined,
  ArrowRightOutlined,
  ArrowDownOutlined,
  ProfileOutlined,
  ExpandOutlined,
  CloseOutlined,
  CopyOutlined,
  EditOutlined,
  BranchesOutlined,
  ReloadOutlined,
  MessageOutlined,
  PaperClipOutlined,
  DatabaseOutlined,
  TableOutlined,
  DeploymentUnitOutlined,
  SafetyCertificateOutlined,
} from '@ant-design/icons-vue'
import { closeAiSidebar, openAiSidebar } from '../../stores/aiAssistant'
import {
  aiV2State as s,
  activeConversation,
  selectV2Conversation,
  blankChat,
  moreChats,
  loadOlderMessages,
  loadModelsAndConversations,
  updateV2ConversationMeta,
  exportV2ConversationFile,
  deleteV2ConversationById,
  stopV2Run,
  submitV2Approval,
} from '../../stores/aiV2Store'
import type { ApprovalDecisionInput, ConversationItem, HumanInputResponse, MessageItem } from '../../api/aiV2'
import { importPlatformFileToProject } from '../../api/aiProjects'
import {
  activeProjects,
  aiProjectState as ps,
  currentProject,
  findProjectById,
  loadProjects,
  moveConversation,
  openChatView,
  openProjectView,
  openTrashView,
  type ProjectDetailTab,
} from '../../stores/aiProjectStore'
import http from '../../api/http'
import SqlResultVisualizer from '../../components/SqlResultVisualizer.vue'
import { provideRunControl } from './useRunControl'
import { completedSteps, copy, clean, examples, domains, formatTokens, tokenUsage } from './helpers'
import Composer from './Composer.vue'
import ClarificationCard from './ClarificationCard.vue'
import ToolApprovalCard from './ToolApprovalCard.vue'
import ApprovalGrantsPopover from './ApprovalGrantsPopover.vue'
import Activity from './Activity.vue'
import Brand from './Brand.vue'
import Prose from './Prose.vue'
import { businessTarget, fileDetail, resourceTypes } from './panelData'
import Inspector from './Inspector.vue'
import ProjectRailSection from './projects/ProjectRailSection.vue'
import ProjectDetailView from './projects/ProjectDetailView.vue'
import ProjectTrashView from './projects/ProjectTrashView.vue'
import './chat.css'
const props = defineProps<{ compact?: boolean }>()
const route = useRoute()
const router = useRouter()
function resourceArtifacts(m: MessageItem) {
  return (m.artifacts || []).filter((a: any) => a?.kind === 'resource_ref')
}
function fileArtifacts(m: MessageItem) {
  return (m.artifacts || []).filter((a: any) => a?.kind !== 'resource_ref')
}
function resourceIcon(type?: string) {
  if (type === 'table') return TableOutlined
  if (type === 'etl_pipeline') return DeploymentUnitOutlined
  if (type === 'quality_plan') return SafetyCertificateOutlined
  return DatabaseOutlined
}
async function openResource(r: any) {
  if (r.stale) return
  const resource = { ...r, kind: r.resourceType }
  if (!Object.prototype.hasOwnProperty.call(resourceTypes, resource.kind)) {
    inspect({ name: r.label, summary: '暂时无法访问此资源' })
    return
  }
  const target = businessTarget({ kind: resource.kind, id: resource.id })
  if (!target) {
    inspect({ name: r.label, resource })
    return
  }
  try {
    await router.push(target.path)
    if (router.currentRoute.value.fullPath === target.path) await openAiSidebar()
  } catch {
    message.warning('暂时无法打开该页面')
  }
}
const overlayScreen = matchMedia('(max-width: 1023px)')
const overlayMode = ref(overlayScreen.matches)
const desktopRail = ref(true)
const mobileRail = ref(false)
const rail = computed({
  get: () => overlayMode.value ? mobileRail.value : desktopRail.value,
  set: (open: boolean) => {
    if (overlayMode.value) mobileRail.value = open
    else desktopRail.value = open
  },
})
const topic = ref('etl'),
  following = ref(true),
  settings = ref(false),
  renaming = ref(false),
  newTitle = ref(''),
  renameItem = ref<ConversationItem>(),
  detail = ref<any>(),
  detailKey = ref(0),
  wide = ref(false)
const smallScreen = matchMedia('(max-width: 767px)')
const narrow = ref(smallScreen.matches)
const covered = computed(() => !!detail.value && (wide.value || props.compact || narrow.value))
function updateWidth() {
  narrow.value = smallScreen.matches
  overlayMode.value = overlayScreen.matches
  mobileRail.value = false
}
for (const screen of [smallScreen, overlayScreen]) {
  screen.addEventListener('change', updateWidth)
  onUnmounted(() => screen.removeEventListener('change', updateWidth))
}
const viewport = ref<HTMLElement>(),
  editor = ref<InstanceType<typeof Composer>>()
const busy = computed(() => s.runState === 'running' || s.sending)
const empty = computed(() => !s.messages.length && !s.loadingHistory && !s.historyError)
const showNonChatView = computed(() => !props.compact && ps.viewMode !== 'chat')
const activeConversationProject = computed(() =>
  findProjectById(activeConversation.value?.projectId || (!s.activeId ? s.pendingProjectId : null)),
)
const pendingActiveProject = computed(() => {
  if (s.activeId || !s.pendingProjectId) return null
  const found = findProjectById(s.pendingProjectId)
  return found && found.status === 'active' ? found : null
})
const compactJumpProjectId = computed(() => s.activeId ? activeConversation.value?.projectId : s.pendingProjectId)
const headerTitle = computed(() => {
  if (props.compact) return '数据治理助手'
  if (ps.viewMode === 'project') return currentProject.value?.name || '项目详情'
  if (ps.viewMode === 'trash') return '文档回收站'
  return activeConversation.value?.title || (s.activeId ? '当前会话' : '新对话')
})
const completed = computed(() => s.activePlan ? completedSteps(s.activePlan) : 0)
const { target, warning, checking, dismiss, confirmStop, inbox } = provideRunControl()
watch(inbox.focusList, () => { if (covered.value) closePanel() })
const safeAction = ref()
watch(target, async (pending) => {
  if (!pending) return
  await nextTick()
  requestAnimationFrame(() => safeAction.value?.$el?.focus())
})
provide('loadOlder', older)
provide('panelProject', activeConversationProject)
provide('openProject', () => {
  const project = activeConversationProject.value
  if (!project) return
  closePanel()
  if (props.compact) void router.push({ path: '/assistant', query: { project: project.id, tab: 'threads' } })
  else openProjectView(project.id, 'threads')
})
const suggestions = computed(() => {
  const text = s.messages[s.messages.length - 1]?.body || ''
  return /算子|ETL/i.test(text)
    ? ['哪些算子支持 Flink？', '查看数据清洗参数', '设计一个去重方案']
    : /质量/.test(text)
      ? ['展开异常明细', '给出治理建议']
      : ['总结关键结论', '下一步可以做什么？']
})
const groups = computed(() => {
  const map = new Map<string, ConversationItem[]>()
  const day = new Date().setHours(0, 0, 0, 0)
  for (const c of s.conversations) {
    const age = (day - new Date(c.updatedAt || Date.now()).getTime()) / 86400000
    const k = c.pinned ? '置顶' : age <= 0 ? '今天' : age <= 1 ? '昨天' : age <= 7 ? '最近 7 天' : '更早'
    if (!map.has(k)) map.set(k, [])
    map.get(k)!.push(c)
  }
  return [...map]
})
let debounce: number
function search() {
  clearTimeout(debounce)
  debounce = window.setTimeout(loadModelsAndConversations, 280)
}
function closeNarrow() {
  if (innerWidth < 1024) rail.value = false
  closePanel()
}
let trigger: HTMLElement | null = null
function dismissPanel() {
  const from = trigger
  closePanel()
  nextTick(() => {
    if (from?.isConnected && from.getClientRects().length) from.focus({ preventScroll: true })
    else editor.value?.focus()
  })
}
function closePanel() {
  trigger = null
  detail.value = null
  wide.value = false
  settings.value = false
}
function openMemory() {
  if (innerWidth < 1024) rail.value = false
  if (!detail.value) inspect({ panel: true })
  settings.value = true
}
function openTrash() {
  openTrashView()
  closeNarrow()
}
function syncRouteQuery(nextQuery: Record<string, string>) {
  if (props.compact) return
  const cur = route.query
  const same =
    (cur.project || '') === (nextQuery.project || '') &&
    (cur.tab || '') === (nextQuery.tab || '') &&
    (cur.newChatProject || '') === (nextQuery.newChatProject || '')
  if (!same) {
    void router.replace({ query: nextQuery })
  }
}
function clearPendingProject() {
  if (s.sending && !inbox.pending.value) return
  s.pendingProjectId = ''
  s.connectionNotice = ''
  syncRouteQuery({})
  editor.value?.focus()
}
function fresh() {
  if (s.sending && !inbox.pending.value) return
  openChatView()
  s.pendingProjectId = props.compact ? ps.compactProjectId || '' : ''
  blankChat()
  syncRouteQuery({})
  closeNarrow()
  editor.value?.focus()
}
function startNewProjectChat(projectId: string, syncUrl = true) {
  if (s.sending && !inbox.pending.value) return
  const target = findProjectById(projectId)
  if (!target || target.status !== 'active') {
    message.warning('目标项目不存在或已归档，无法新建对话')
    s.pendingProjectId = ''
    if (syncUrl) syncRouteQuery({})
    return
  }
  openChatView()
  blankChat()
  s.pendingProjectId = target.id
  if (syncUrl) syncRouteQuery({ newChatProject: target.id })
  closeNarrow()
  editor.value?.focus()
}
async function openConvFromProject(id: string) {
  openChatView()
  await select(id)
}
async function select(id: string) {
  if (s.sending && !inbox.pending.value) return
  openChatView()
  s.pendingProjectId = ''
  syncRouteQuery({})
  closeNarrow()
  await selectV2Conversation(id)
  bottom()
}
async function saveBubbleFileToProject(file: any) {
  const proj = activeConversationProject.value
  if (!proj || !file?.resourceRef) return
  const res = await importPlatformFileToProject(proj.id, {
    resourceRef: file.resourceRef,
    name: file.name || undefined,
  })
  message.success(res.deduplicated ? `项目文档架已存在相同文档：${res.document.name}` : `已保存到项目「${proj.name}」文档架`)
}
async function action(key: string, c: ConversationItem) {
  if (key === 'unassign') {
    await moveConversation(c.id, null, c.projectId)
    await loadModelsAndConversations()
    message.success('已移出项目')
    return
  }
  if (key.startsWith('move:')) {
    const targetId = key.slice(5)
    await moveConversation(c.id, targetId, c.projectId)
    await loadModelsAndConversations()
    message.success('已移动到目标项目')
    return
  }
  if (key === 'rename') {
    newTitle.value = c.title
    renameItem.value = c
    renaming.value = true
    return
  }
  if (key === 'md' || key === 'json') return exportV2ConversationFile(key, c.id)
  if (key === 'delete') {
    Modal.confirm({
      title: '删除这段会话？',
      okText: '删除',
      cancelText: '取消',
      onOk: () => deleteV2ConversationById(c.id),
    })
    return
  }
  await updateV2ConversationMeta(c.id, key === 'pin' ? { pinned: !c.pinned } : { archived: !c.archived })
  await loadModelsAndConversations()
}
async function rename() {
  if (!newTitle.value.trim() || !renameItem.value) return
  await updateV2ConversationMeta(renameItem.value.id, { title: newTitle.value.trim() })
  renaming.value = false
}
function inspect(x: any) {
  if (document.activeElement instanceof HTMLElement && document.activeElement.closest('.stage, .rail')) {
    trigger = document.activeElement
  }
  settings.value = false
  detail.value = x
  detailKey.value++
}
function fill(text: string) {
  s.draftText = text
  if (covered.value || innerWidth < 1024) closePanel()
  editor.value?.focus()
}
async function submitClarification(payload: { text: string; response: HumanInputResponse }) {
  const ok = await inbox.submitClarification(payload.text, payload.response)
  if (ok) bottom()
}
async function handleApprovalSubmit(payload: { requestId: string; responses: ApprovalDecisionInput[] }) {
  const ok = await submitV2Approval(payload.requestId, payload.responses)
  if (ok) bottom()
}
async function cancelWaitingApproval() {
  if (!s.runId || s.submittingApproval) return
  try {
    await stopV2Run(s.runId)
  } catch {
    message.warning('取消待审批操作未能确认，请刷新会话')
  }
}
function quote(m: MessageItem) {
  fill('关于「' + m.body.slice(0, 140) + '」\n')
}
async function fork(m: MessageItem) {
  const id = s.activeId
  const child: any = await http.post('/ai/v2/conversations/' + id + '/branches/' + m.id).catch(() => null)
  if (!child) return false
  if (s.activeId !== id) return false
  if (child.projectId) {
    const list = ps.projectConversations[child.projectId] || []
    ps.projectConversations[child.projectId] = [child, ...list.filter((c) => c.id !== child.id)]
  } else {
    s.conversations.unshift(child)
  }
  await select(child.id)
  return true
}
async function edit(i: number) {
  const text = s.messages[i].body
  if (i < s.messages.length - 2) {
    if (!i && s.messages[0].ordinal === 1) fresh()
    else if (s.messages[i - 1]?.role === 'assistant') {
      if (!(await fork(s.messages[i - 1]))) return
    } else return message.info('请先加载前一轮对话')
  }
  fill(text)
}
async function retry(i: number) {
  if (busy.value) return
  const text = s.messages[i].body
  if (!text) return
  if (s.messages[i].ordinal === 1) fresh()
  else if (s.messages[i - 1]?.role === 'assistant') {
    if (!(await fork(s.messages[i - 1]))) return
  } else return message.info('请先加载前一轮对话')
  s.regenerate = true
  fill(text)
}
function track() {
  const el = viewport.value
  if (el) following.value = el.scrollHeight - el.clientHeight - el.scrollTop < 72
}
function bottom() {
  following.value = true
  nextTick(() => {
    if (viewport.value) viewport.value.scrollTop = viewport.value.scrollHeight
  })
}
async function older() {
  const el = viewport.value
  if (!el || s.loadingOlder) return
  const id = s.activeId
  const anchor = el.querySelector('article')
  const top = anchor?.getBoundingClientRect().top
  await loadOlderMessages()
  await nextTick()
  if (id === s.activeId && anchor?.isConnected && top != null) {
    el.scrollTop += anchor.getBoundingClientRect().top - top
  }
}
watch(
  () => ps.viewMode,
  (mode) => {
    if (mode !== 'chat' && !props.compact) closePanel()
    if (mode !== 'chat' && !props.compact && route.query.newChatProject) {
      syncRouteQuery({})
    }
  },
)
watch(
  () => s.activeId,
  (id, previous) => {
    // Sending the first message assigns an ID to the current draft.
    if (id && !props.compact && route.query.newChatProject) {
      syncRouteQuery({})
    }
    // Restoring the saved session may finish just after the user opens the overview.
    const initialOverview = !previous && id && detail.value?.panel
    if (!initialOverview && !(s.sending && !previous && id)) closeNarrow()
    bottom()
  },
)
watch(
  () => [s.messages[s.messages.length - 1]?.body, s.messages[s.messages.length - 1]?.id, s.activities.length],
  () => {
    if (following.value) bottom()
  },
  { flush: 'post' },
)
function applyRouteProjectIntent() {
  if (props.compact) return
  if (route.query.newChatProject) {
    startNewProjectChat(String(route.query.newChatProject), false)
    if (!s.pendingProjectId) syncRouteQuery({})
    return
  }
  if (route.query.project) {
    const pid = String(route.query.project)
    const tab = (['threads', 'instructions', 'documents'].includes(String(route.query.tab))
      ? String(route.query.tab)
      : 'threads') as ProjectDetailTab
    openProjectView(pid, tab)
  }
}
onMounted(async () => {
  bottom()
  if (!ps.projects.length) {
    await loadProjects().catch(() => {})
  }
  applyRouteProjectIntent()
})
watch(
  () => [route.query.project, route.query.tab, route.query.newChatProject],
  () => {
    applyRouteProjectIntent()
  },
)
onUnmounted(() => clearTimeout(debounce))
</script>
