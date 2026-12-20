<template>
  <div class="chat-shell" :class="{ 'has-drawer': contextOpen }">
    <!-- 移动端抽屉遮罩 -->
    <div
      v-if="!railCollapsed"
      class="drawer-backdrop mobile-only"
      aria-hidden="true"
      @click="railCollapsed = true"
    />
    <div
      v-if="contextOpen"
      class="drawer-backdrop mobile-only"
      aria-hidden="true"
      @click="contextOpen = false"
    />

    <!-- 左侧会话栏 -->
    <aside class="conv-rail" :class="{ 'is-collapsed': railCollapsed }" aria-label="会话列表">
      <div class="rail-head">
        <a-button type="primary" block class="new-conv-btn" @click="handleNewConversation">
          <PlusOutlined />
          <span>新建会话</span>
        </a-button>
        <button
          type="button"
          class="icon-btn mobile-only rail-close-btn"
          aria-label="收起会话列表"
          @click="railCollapsed = true"
        >
          ×
        </button>
      </div>

      <div class="rail-search">
        <a-input
          v-model:value="searchText"
          allow-clear
          placeholder="搜索历史标题或内容"
          size="small"
          @change="debouncedLoadConversations"
        >
          <template #prefix><SearchOutlined class="muted-icon" /></template>
        </a-input>
        <div class="rail-filter-row">
          <button
            type="button"
            class="filter-tab"
            :class="{ active: !showArchived }"
            @click="switchArchiveFilter(false)"
          >
            全部会话
          </button>
          <button
            type="button"
            class="filter-tab"
            :class="{ active: showArchived }"
            @click="switchArchiveFilter(true)"
          >
            已归档
          </button>
        </div>
      </div>

      <div class="conv-list" role="list">
        <div v-if="loadingList" class="rail-state">正在读取会话列表…</div>
        <div v-else-if="conversations.length === 0" class="rail-state">
          {{ showArchived ? '暂无归档会话' : '还没有历史会话，发送第一条问题开始治理协作。' }}
        </div>
        <div
          v-for="item in conversations"
          :key="item.id"
          role="listitem"
          class="conv-item"
          :class="{ active: item.id === activeId }"
          @click="selectConversation(item.id)"
        >
          <div class="conv-item-main">
            <PushpinFilled v-if="item.pinned" class="pin-mark" />
            <span class="conv-title">{{ item.title }}</span>
          </div>
          <a-dropdown :trigger="['click']" placement="bottomRight" @click.stop>
            <button type="button" class="conv-more" aria-label="会话操作" @click.stop>
              <MoreOutlined />
            </button>
            <template #overlay>
              <a-menu @click="({ key }: any) => handleConvAction(String(key), item)">
                <a-menu-item key="pin">{{ item.pinned ? '取消置顶' : '置顶会话' }}</a-menu-item>
                <a-menu-item key="rename">重命名</a-menu-item>
                <a-menu-item key="archive">{{ item.archived ? '取消归档' : '归档会话' }}</a-menu-item>
                <a-menu-item key="export-md">导出 Markdown</a-menu-item>
                <a-menu-item key="export-json">导出 JSON</a-menu-item>
                <a-menu-divider />
                <a-menu-item key="delete" danger>删除会话</a-menu-item>
              </a-menu>
            </template>
          </a-dropdown>
        </div>
      </div>
    </aside>

    <!-- 中央对话工作面 -->
    <main class="chat-stage">
      <header class="stage-bar">
        <div class="stage-title-wrap">
          <button type="button" class="icon-btn mobile-only" aria-label="展开会话列表" @click="railCollapsed = !railCollapsed">
            <MenuOutlined />
          </button>
          <h2 class="stage-title">{{ activeConversation?.title || '数据治理助手' }}</h2>
          <span v-if="runState === 'running'" class="run-pill running">生成中</span>
          <span v-else-if="connectionNotice" class="run-pill warn">{{ connectionNotice }}</span>
        </div>

        <div class="stage-controls">
          <a-select
            v-model:value="selectedModel"
            size="small"
            class="model-select"
            :disabled="models.length === 0"
            :placeholder="models.length === 0 ? '暂无可用模型' : '默认模型'"
            @change="onModelChange"
          >
            <a-select-option v-for="m in models" :key="m.modelId" :value="m.modelId">
              {{ m.displayName }}
            </a-select-option>
          </a-select>

          <a-button size="small" @click="openMemoryDrawer">记忆管理</a-button>
          <a-dropdown :disabled="!activeId">
            <a-button size="small" :disabled="!activeId">导出</a-button>
            <template #overlay>
              <a-menu @click="({ key }: any) => handleExport(key === 'json' ? 'json' : 'md')">
                <a-menu-item key="md">导出 Markdown</a-menu-item>
                <a-menu-item key="json">导出 JSON</a-menu-item>
              </a-menu>
            </template>
          </a-dropdown>
          <a-button size="small" :type="contextOpen ? 'primary' : 'default'" @click="contextOpen = !contextOpen">
            任务与上下文
          </a-button>
        </div>
      </header>

      <div ref="scrollArea" class="message-viewport">
        <div class="message-column">
          <div v-if="!activeId && messages.length === 0" class="welcome-block">
            <h1 class="welcome-heading">想从哪一项治理任务开始？</h1>
            <p class="welcome-copy">
              直接说明业务目标。普通查询立即返回；创建、整编或质量检查会沿用当前登录权限执行并给出可追溯回执。
            </p>
            <div class="starter-grid">
              <button
                v-for="prompt in starters"
                :key="prompt.label"
                type="button"
                class="starter-item"
                @click="applyStarter(prompt.text)"
              >
                <span class="starter-label">{{ prompt.label }}</span>
                <span class="starter-text">{{ prompt.text }}</span>
              </button>
            </div>
          </div>

          <template v-else>
            <article
              v-for="msg in messages"
              :key="msg.id"
              class="msg-row"
              :class="msg.role === 'user' ? 'is-user' : 'is-assistant'"
            >
              <div class="msg-body">
                <div v-if="msg.role === 'user'" class="user-bubble">
                  <div>{{ msg.body }}</div>
                  <div v-if="msg.artifacts && msg.artifacts.length > 0" class="msg-attachments">
                    <span v-for="(att, aIdx) in msg.artifacts" :key="aIdx" class="file-chip">
                      {{ att.name || att.resourceRef || att.fileRef }}
                    </span>
                  </div>
                </div>
                <!-- eslint-disable-next-line vue/no-v-html -->
                <div
                  v-else
                  class="assistant-prose markdown-body"
                  v-html="msg.body ? renderSafeMarkdown(msg.body) : (runState === 'running' ? '<span class=&quot;streaming-hint&quot;>正在整理回复…</span>' : '（无正文）')"
                />
              </div>
            </article>

            <!-- 工具调用活动折叠区 -->
            <section v-if="activities.length > 0" class="activity-strip" aria-label="工具调用过程">
              <div
                v-for="act in activities"
                :key="act.id"
                class="activity-row"
                :class="'st-' + act.status"
              >
                <button type="button" class="activity-head" @click="act.expanded = !act.expanded">
                  <span class="activity-tool mono-text">{{ act.tool }}</span>
                  <span class="activity-status">{{ statusLabel(act.status) }}</span>
                  <span v-if="act.operationId" class="activity-op mono-text">{{ act.operationId }}</span>
                </button>
                <pre v-if="act.expanded && act.summary" class="activity-detail">{{ act.summary }}</pre>
              </div>
            </section>
          </template>
        </div>
      </div>

      <!-- 底部输入区 -->
      <footer class="composer-wrap">
        <div class="composer-box">
          <div v-if="draftFiles.length > 0" class="draft-files">
            <span v-for="(f, idx) in draftFiles" :key="f.fileRef" class="file-chip">
              {{ f.resourceRef }}
              <button type="button" aria-label="移除附件" @click="draftFiles.splice(idx, 1)">×</button>
            </span>
          </div>

          <a-textarea
            v-model:value="draftText"
            :auto-size="{ minRows: 2, maxRows: 6 }"
            placeholder="描述你要查询、设计、创建或排查的数据治理任务…（Enter 发送，Shift + Enter 换行）"
            class="composer-input"
            @keydown.enter.exact.prevent="handleSend"
          />

          <div class="composer-actions">
            <div class="composer-left">
              <a-button size="small" @click="attachModalOpen = true">附加资源引用</a-button>
              <span v-if="activePageText" class="page-bind-note">{{ activePageText }}</span>
            </div>
            <div class="composer-right">
              <a-button v-if="runState === 'running'" danger size="small" @click="handleStop">停止生成</a-button>
              <a-button
                type="primary"
                size="small"
                :disabled="!draftText.trim() || runState === 'running'"
                @click="handleSend"
              >
                发送
              </a-button>
            </div>
          </div>
        </div>
      </footer>
    </main>

    <!-- 右侧按需展开：任务计划与上下文 -->
    <aside v-if="contextOpen" class="context-drawer" aria-label="任务与上下文">
      <div class="drawer-head">
        <span>任务与上下文</span>
        <button type="button" class="icon-btn" aria-label="收起面板" @click="contextOpen = false">×</button>
      </div>

      <div class="drawer-section">
        <h3>当前页面绑定</h3>
        <p class="drawer-meta">{{ activePageText || '未绑定业务页面（问答模式）' }}</p>
      </div>

      <div class="drawer-section">
        <h3>执行计划</h3>
        <div v-if="!activePlan" class="drawer-empty">当前对话尚无多步骤计划。简单查询与单步写入会直接执行并记录回执。</div>
        <div v-else class="plan-card">
          <div class="plan-goal">{{ activePlan.goal }}</div>
          <div class="plan-state">状态：{{ activePlan.state }} · 修订 {{ activePlan.revision }}</div>
          <ul class="plan-steps">
            <li v-for="step in activePlan.steps" :key="step.id" :class="'step-' + step.state">
              <span class="step-key mono-text">{{ step.stepKey }}</span>
              <span class="step-st">{{ step.state }}</span>
              <span v-if="step.instanceRef" class="step-ref mono-text">{{ step.instanceRef }}</span>
            </li>
          </ul>
          <div class="plan-actions">
            <a-button size="small" @click="refreshActivePlan">刷新状态</a-button>
            <a-button
              v-if="activeId && activePlan.state !== 'succeeded' && activePlan.state !== 'cancelled'"
              size="small"
              type="primary"
              @click="handleContinuePlan"
            >
              继续执行
            </a-button>
          </div>
        </div>
      </div>

      <div class="drawer-section">
        <h3>快捷跳转</h3>
        <div class="quick-links">
          <button type="button" class="link-btn" @click="router.push('/datasources')">数据源管理</button>
          <button type="button" class="link-btn" @click="router.push('/pipelines')">采集与整编画布</button>
          <button type="button" class="link-btn" @click="router.push('/quality')">数据质量管理</button>
          <button type="button" class="link-btn" @click="router.push('/service-dev')">数据服务开发</button>
        </div>
      </div>
    </aside>

    <!-- 记忆管理抽屉 -->
    <a-drawer v-model:open="memoryOpen" title="原生记忆管理" :width="440">
      <template #extra>
        <a-popconfirm title="确认清空当前智能体记忆？历史会话不会被删除。" @confirm="handleClearMemory">
          <a-button danger size="small" :disabled="!memory?.supported">清空记忆</a-button>
        </a-popconfirm>
      </template>

      <a-alert
        v-if="memory && !memory.supported"
        type="info"
        show-icon
        :message="memory.message || '当前 DeerFlow 部署未开启记忆接口'"
        style="margin-bottom: 14px"
      />
      <div v-else-if="memory?.facts?.length === 0" class="drawer-empty">暂无已保存的长期记忆事实。</div>
      <div v-else class="fact-list">
        <div v-for="fact in memory?.facts || []" :key="fact.id" class="fact-item">
          <div v-if="editingFactId === fact.id" class="fact-edit">
            <a-textarea v-model:value="editingFactText" :rows="3" />
            <div class="fact-actions">
              <a-button size="small" type="primary" @click="saveFact(fact.id)">保存</a-button>
              <a-button size="small" @click="editingFactId = ''">取消</a-button>
            </div>
          </div>
          <template v-else>
            <p class="fact-text">{{ fact.content }}</p>
            <button type="button" class="link-btn" @click="startEditFact(fact)">编辑</button>
          </template>
        </div>
      </div>
    </a-drawer>

    <!-- 附加平台资源或上传本地文件弹窗 -->
    <a-modal v-model:open="attachModalOpen" title="附加文件或资源引用" ok-text="添加" :confirm-loading="uploadingFile" @ok="confirmAttach">
      <a-form layout="vertical">
        <a-form-item label="上传本地文件（支持 CSV / JSON / TXT / Excel / GeoJSON）">
          <input ref="fileInputRef" type="file" class="attach-file-input" @change="onLocalFileSelected" />
          <div v-if="pendingLocalFile" class="pending-file-note">已选择：{{ pendingLocalFile.name }}（{{ Math.max(1, Math.round(pendingLocalFile.size / 1024)) }} KB）</div>
        </a-form-item>
        <a-form-item label="或输入已有平台资源引用（如 file:12 或 table:ds1.station_obs）">
          <a-input v-model:value="attachRefInput" placeholder="输入已授权的文件或表资源引用" />
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 重命名弹窗 -->
    <a-modal v-model:open="renameOpen" title="重命名会话" ok-text="保存" @ok="confirmRename">
      <a-input v-model:value="renameValue" maxlength="80" show-count />
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, ref, toRefs, watch } from 'vue'
import { useRouter } from 'vue-router'
import { message, Modal } from 'ant-design-vue'
import {
  MenuOutlined, MoreOutlined, PlusOutlined, PushpinFilled, SearchOutlined
} from '@ant-design/icons-vue'
import {
  clearMemory, continuePlan, getMemory, getPlan, patchMemoryFact,
  registerAttachment, uploadAttachmentFile,
  type ConversationItem, type MemoryFact, type MemorySnapshot, type ToolActivity
} from '../api/aiV2'
import {
  activeConversation, aiV2State, createNewV2Conversation, deleteV2ConversationById,
  ensureActiveConversationRestored, exportV2ConversationFile, loadModelsAndConversations,
  selectV2Conversation, sendV2Message, stopV2Run, subscribeV2Run, updateV2ConversationMeta
} from '../stores/aiV2Store'
import { getActivePageDescriptor } from '../assistant/PageRegistry'

const router = useRouter()

const {
  conversations, loadingList, searchText, showArchived,
  models, selectedModel, activeId, messages, activities,
  activePlan, runId, runState, connectionNotice, draftText, draftFiles
} = toRefs(aiV2State)

const railCollapsed = ref(typeof window !== 'undefined' && window.innerWidth <= 980)
const contextOpen = ref(false)

const attachModalOpen = ref(false)
const attachRefInput = ref('')
const fileInputRef = ref<HTMLInputElement | null>(null)
const pendingLocalFile = ref<File | null>(null)
const uploadingFile = ref(false)

const memoryOpen = ref(false)
const memory = ref<MemorySnapshot | null>(null)
const editingFactId = ref('')
const editingFactText = ref('')

const renameOpen = ref(false)
const renameTarget = ref<ConversationItem | null>(null)
const renameValue = ref('')

const scrollArea = ref<HTMLElement | null>(null)
let searchTimer: number | undefined

const starters = [
  { label: '查询可用算子', text: '当前离线 ETL 有哪些可用算子？按类别列出。' },
  { label: '盘点数据源', text: '列出已登记的数据源，并说明各自类型和连接状态。' },
  { label: '设计去重流程', text: '设计一个按站号和时间去重的离线 ETL 流程，先不要创建。' },
  { label: '排查失败实例', text: '查看最近失败的任务实例并定位具体报错节点。' }
]

const activePageText = computed(() => {
  const p = getActivePageDescriptor()
  if (!p) return ''
  return `${p.routeKey}${p.targetRef ? ' · ' + p.targetRef : ''} (r${p.revision})`
})

function statusLabel(st: ToolActivity['status']) {
  const map: Record<string, string> = {
    running: '调用中', ok: '已完成', accepted: '已受理',
    failed: '失败', denied: '已拒绝', stale: '状态过期', unknown: '待核对'
  }
  return map[st] || st
}

async function scrollToBottom() {
  await nextTick()
  if (scrollArea.value) scrollArea.value.scrollTop = scrollArea.value.scrollHeight
}

function debouncedLoadConversations() {
  if (searchTimer) window.clearTimeout(searchTimer)
  searchTimer = window.setTimeout(() => { void loadModelsAndConversations() }, 220)
}

function switchArchiveFilter(archived: boolean) {
  showArchived.value = archived
  void loadModelsAndConversations()
}

async function handleNewConversation() {
  try {
    await createNewV2Conversation('新会话')
  } catch {
    message.error('无法创建会话，请确认 DeerFlow 网关已连接。')
  }
}

async function selectConversation(id: string) {
  try {
    await selectV2Conversation(id)
    await scrollToBottom()
  } catch {
    message.error('读取会话消息失败。')
  }
}

async function onModelChange(modelId: string) {
  if (!activeConversation.value) return
  try {
    await updateV2ConversationMeta(activeConversation.value.id, {
      modelId,
      revision: activeConversation.value.revision
    })
    message.success('模型已更新，将从下一轮对话生效。')
  } catch {
    // interceptor handles error
  }
}

async function handleConvAction(key: string, item: ConversationItem) {
  if (key === 'pin') {
    await updateV2ConversationMeta(item.id, { pinned: !item.pinned, revision: item.revision })
    void loadModelsAndConversations()
  } else if (key === 'archive') {
    await updateV2ConversationMeta(item.id, { archived: !item.archived, revision: item.revision })
    void loadModelsAndConversations()
  } else if (key === 'rename') {
    renameTarget.value = item
    renameValue.value = item.title
    renameOpen.value = true
  } else if (key === 'export-md') {
    await handleExport('md', item.id)
  } else if (key === 'export-json') {
    await handleExport('json', item.id)
  } else if (key === 'delete') {
    Modal.confirm({
      title: `删除会话「${item.title}」？`,
      content: '仅软删除会话记录，不会删除业务数据或长期记忆。',
      okText: '删除',
      okType: 'danger',
      async onOk() {
        await deleteV2ConversationById(item.id)
      }
    })
  }
}

async function confirmRename() {
  if (!renameTarget.value || !renameValue.value.trim()) return
  await updateV2ConversationMeta(renameTarget.value.id, {
    title: renameValue.value.trim(),
    revision: renameTarget.value.revision
  })
  renameOpen.value = false
}

async function handleExport(format: 'md' | 'json', convId = activeId.value) {
  await exportV2ConversationFile(format, convId)
}

function applyStarter(text: string) {
  draftText.value = text
}

function escapeHtml(raw: string): string {
  return raw
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

function formatInlineMarkdown(escaped: string): string {
  return escaped
    .replace(/`([^`]+)`/g, '<code class="md-code">$1</code>')
    .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
    .replace(/\*([^*]+)\*/g, '<em>$1</em>')
    .replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank" rel="noopener noreferrer">$1</a>')
}

function renderSafeMarkdown(raw: string): string {
  const codeBlocks: string[] = []
  let text = escapeHtml(raw).replace(/```[\w-]*\n?([\s\S]*?)```/g, (_, code) => {
    const idx = codeBlocks.length
    codeBlocks.push(`<pre class="md-pre"><code>${code.trimEnd()}</code></pre>`)
    return `\u0000CODE${idx}\u0000`
  })
  const lines = text.split('\n')
  const out: string[] = []
  let i = 0
  while (i < lines.length) {
    const line = lines[i]
    if (line.trim().startsWith('\u0000CODE')) {
      out.push(line.trim())
      i++
      continue
    }
    if (line.includes('|') && i + 1 < lines.length && /^\s*\|?[\s:-]+\|[\s|:-]+\s*$/.test(lines[i + 1])) {
      const splitRow = (r: string) => r.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map(c => formatInlineMarkdown(c.trim()))
      const headers = splitRow(line)
      i += 2
      const rows: string[][] = []
      while (i < lines.length && lines[i].includes('|') && lines[i].trim() !== '') {
        rows.push(splitRow(lines[i]))
        i++
      }
      out.push(`<div class="md-table-wrap"><table class="md-table"><thead><tr>${headers.map(h => `<th>${h}</th>`).join('')}</tr></thead><tbody>${rows.map(r => `<tr>${r.map(c => `<td>${c}</td>`).join('')}</tr>`).join('')}</tbody></table></div>`)
      continue
    }
    const h = line.match(/^(#{1,4})\s+(.+)$/)
    if (h) {
      const lvl = h[1].length + 1
      out.push(`<h${Math.min(5, lvl)} class="md-h">${formatInlineMarkdown(h[2])}</h${Math.min(5, lvl)}>`)
      i++
      continue
    }
    if (/^\s*[-*]\s+/.test(line)) {
      const items: string[] = []
      while (i < lines.length && /^\s*[-*]\s+/.test(lines[i])) {
        items.push(`<li>${formatInlineMarkdown(lines[i].replace(/^\s*[-*]\s+/, ''))}</li>`)
        i++
      }
      out.push(`<ul class="md-list">${items.join('')}</ul>`)
      continue
    }
    if (line.trim() === '') {
      out.push('')
      i++
      continue
    }
    out.push(`<p class="md-p">${formatInlineMarkdown(line)}</p>`)
    i++
  }
  return out.join('\n').replace(/\u0000CODE(\d+)\u0000/g, (_, idx) => codeBlocks[Number(idx)] || '')
}

function onLocalFileSelected(evt: Event) {
  const input = evt.target as HTMLInputElement
  pendingLocalFile.value = input.files?.[0] || null
}

async function confirmAttach() {
  if (pendingLocalFile.value) {
    uploadingFile.value = true
    try {
      const file = pendingLocalFile.value
      const res = await uploadAttachmentFile(file, activeId.value || undefined)
      draftFiles.value.push({ fileRef: res.fileRef, resourceRef: res.resourceRef, name: file.name })
      pendingLocalFile.value = null
      if (fileInputRef.value) fileInputRef.value.value = ''
      attachModalOpen.value = false
      message.success('文件已上传并附加到本轮消息')
    } catch {
      // interceptor handles error
    } finally {
      uploadingFile.value = false
    }
    return
  }
  const refStr = attachRefInput.value.trim()
  if (!refStr) return
  try {
    const res = await registerAttachment({
      conversationId: activeId.value || undefined,
      resourceRef: refStr
    })
    draftFiles.value.push({ fileRef: res.fileRef, resourceRef: res.resourceRef })
    attachRefInput.value = ''
    attachModalOpen.value = false
  } catch {
    // interceptor handles error
  }
}

async function refreshActivePlan() {
  if (!activePlan.value?.id) return
  try {
    activePlan.value = await getPlan(activePlan.value.id)
  } catch {
    message.warning('暂时无法刷新执行计划状态')
  }
}

async function handleContinuePlan() {
  if (!activePlan.value?.id || !activeId.value) return
  try {
    const res = await continuePlan(activePlan.value.id, {
      conversationId: activeId.value,
      revision: activePlan.value.revision,
      page: getActivePageDescriptor()
    })
    message.success('已提交继续执行请求')
    if (res?.runId) {
      runId.value = res.runId
      runState.value = 'running'
      subscribeV2Run(res.runId, 0)
    }
    await refreshActivePlan()
  } catch {
    // interceptor handles error
  }
}

async function handleSend() {
  await sendV2Message()
  await scrollToBottom()
}

async function handleStop() {
  await stopV2Run()
}

async function openMemoryDrawer() {
  memoryOpen.value = true
  try {
    memory.value = await getMemory()
  } catch {
    memory.value = { supported: false, enabled: false, agentName: 'data-governance', facts: [], message: '无法连接记忆接口' }
  }
}

function startEditFact(fact: MemoryFact) {
  editingFactId.value = fact.id
  editingFactText.value = fact.content
}

async function saveFact(factId: string) {
  if (!editingFactText.value.trim()) return
  memory.value = await patchMemoryFact(factId, editingFactText.value.trim())
  editingFactId.value = ''
  message.success('记忆已更新。')
}

async function handleClearMemory() {
  memory.value = await clearMemory()
  message.success('记忆已清空。')
}

watch(
  () => [messages.value.length, messages.value[messages.value.length - 1]?.body],
  () => { void scrollToBottom() }
)

onMounted(async () => {
  await ensureActiveConversationRestored()
  await scrollToBottom()
})
</script>

<style scoped>
.chat-shell {
  height: calc(100vh - var(--header-height, 60px));
  height: calc(100dvh - var(--header-height, 60px));
  display: grid;
  grid-template-columns: 264px minmax(0, 1fr);
  background: #0a1022;
  color: #e9eff8;
}

.chat-shell.has-drawer {
  grid-template-columns: 264px minmax(0, 1fr) 300px;
}

.conv-rail {
  display: flex;
  flex-direction: column;
  min-height: 0;
  background: #0c1830;
  border-right: 1px solid #263f66;
}

.rail-head {
  padding: 14px 12px 10px;
}

.new-conv-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
}

.rail-search {
  padding: 0 12px 10px;
  border-bottom: 1px solid rgba(38, 63, 102, 0.7);
}

.muted-icon {
  color: #7286a8;
}

.rail-filter-row {
  display: flex;
  gap: 6px;
  margin-top: 8px;
}

.filter-tab {
  flex: 1;
  border: none;
  border-radius: 6px;
  padding: 5px 8px;
  font-size: 12px;
  background: transparent;
  color: #8ea3c2;
  cursor: pointer;
}

.filter-tab.active {
  background: rgba(48, 111, 255, 0.2);
  color: #edf2ff;
  font-weight: 500;
}

.conv-list {
  flex: 1;
  overflow-y: auto;
  padding: 8px;
}

.rail-state {
  padding: 18px 10px;
  font-size: 12.5px;
  line-height: 1.55;
  color: #8ea3c2;
}

.conv-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 9px 10px;
  border-radius: 8px;
  cursor: pointer;
  color: #c8d6e5;
  font-size: 13px;
}

.conv-item:hover {
  background: rgba(104, 159, 255, 0.08);
}

.conv-item.active {
  background: #17294b;
  color: #ffffff;
  font-weight: 500;
}

.conv-item-main {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.pin-mark {
  font-size: 11px;
  color: #689fff;
  flex-shrink: 0;
}

.conv-title {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.conv-more {
  border: none;
  background: none;
  color: #8ea3c2;
  cursor: pointer;
  padding: 2px 4px;
  border-radius: 4px;
}

.conv-more:hover {
  color: #ffffff;
  background: rgba(104, 159, 255, 0.16);
}

.chat-stage {
  display: flex;
  flex-direction: column;
  min-height: 0;
  min-width: 0;
}

.stage-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 20px;
  border-bottom: 1px solid #263f66;
  background: rgba(12, 24, 48, 0.72);
}

.stage-title-wrap {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.stage-title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: #edf2ff;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.run-pill {
  font-size: 11.5px;
  padding: 2px 8px;
  border-radius: 999px;
}

.run-pill.running {
  color: #38bdf8;
  background: rgba(56, 189, 248, 0.14);
}

.run-pill.warn {
  color: #fbbf24;
  background: rgba(251, 191, 36, 0.14);
}

.stage-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.model-select {
  width: 148px;
}

.message-viewport {
  flex: 1;
  overflow-y: auto;
  padding: 28px 24px 16px;
}

.message-column {
  width: min(760px, 100%);
  margin: 0 auto;
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.welcome-block {
  padding-top: 8vh;
}

.welcome-heading {
  margin: 0 0 10px;
  font-size: 28px;
  font-weight: 700;
  color: #edf2ff;
}

.welcome-copy {
  margin: 0 0 28px;
  max-width: 60ch;
  font-size: 14px;
  line-height: 1.7;
  color: #9cb0cc;
}

.starter-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.starter-item {
  text-align: left;
  padding: 14px 16px;
  border-radius: 10px;
  border: 1px solid #263f66;
  background: #0c1830;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 4px;
  transition: border-color 0.15s ease, background 0.15s ease;
}

.starter-item:hover {
  border-color: #689fff;
  background: #111f3a;
}

.starter-label {
  font-size: 13px;
  font-weight: 600;
  color: #e9eff8;
}

.starter-text {
  font-size: 12.5px;
  line-height: 1.5;
  color: #8ea3c2;
}

.msg-row {
  display: flex;
}

.msg-row.is-user {
  justify-content: flex-end;
}

.user-bubble {
  max-width: 78%;
  padding: 10px 14px;
  border-radius: 12px 12px 4px 12px;
  background: #17294b;
  border: 1px solid rgba(104, 159, 255, 0.25);
  font-size: 14px;
  line-height: 1.6;
  white-space: pre-wrap;
  color: #edf2ff;
}

.assistant-prose {
  max-width: 72ch;
  font-size: 14.5px;
  line-height: 1.72;
  white-space: pre-wrap;
  color: #e2e8f0;
}

.activity-strip {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.activity-row {
  border: 1px solid #263f66;
  border-radius: 8px;
  background: #0c1830;
}

.activity-head {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  border: none;
  background: none;
  color: #c8d6e5;
  cursor: pointer;
  font-size: 12.5px;
}

.activity-tool {
  color: #7fb0ff;
}

.activity-status {
  margin-left: auto;
  color: #8ea3c2;
}

.activity-row.st-ok .activity-status { color: #4ade80; }
.activity-row.st-failed .activity-status,
.activity-row.st-denied .activity-status { color: #f87171; }
.activity-row.st-stale .activity-status { color: #fbbf24; }

.activity-op {
  color: #7286a8;
  font-size: 11.5px;
}

.activity-detail {
  margin: 0;
  padding: 10px 12px;
  border-top: 1px solid #263f66;
  font-size: 12px;
  color: #9cb0cc;
  overflow-x: auto;
  max-height: 220px;
}

.composer-wrap {
  padding: 12px 24px 18px;
}

.composer-box {
  width: min(760px, 100%);
  margin: 0 auto;
  padding: 10px 12px;
  border-radius: 12px;
  border: 1px solid #263f66;
  background: #111f3a;
}

.draft-files {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 8px;
}

.file-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  padding: 2px 8px;
  border-radius: 6px;
  background: #17294b;
  color: #93c5fd;
}

.file-chip button {
  border: none;
  background: none;
  color: inherit;
  cursor: pointer;
}

.composer-input {
  background: transparent !important;
  border: none !important;
  box-shadow: none !important;
  color: #edf2ff !important;
  padding: 2px 0 !important;
}

.composer-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 8px;
}

.composer-left,
.composer-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.page-bind-note {
  font-size: 12px;
  color: #8ea3c2;
}

.context-drawer {
  background: #0c1830;
  border-left: 1px solid #263f66;
  display: flex;
  flex-direction: column;
  overflow-y: auto;
}

.drawer-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 16px;
  font-size: 13.5px;
  font-weight: 600;
  border-bottom: 1px solid #263f66;
}

.drawer-section {
  padding: 14px 16px;
  border-bottom: 1px solid rgba(38, 63, 102, 0.65);
}

.drawer-section h3 {
  margin: 0 0 8px;
  font-size: 12.5px;
  font-weight: 600;
  color: #c8d6e5;
}

.drawer-meta,
.drawer-empty {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: #8ea3c2;
}

.plan-goal {
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 4px;
}

.plan-state {
  font-size: 12px;
  color: #8ea3c2;
  margin-bottom: 10px;
}

.plan-steps {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: 6px;
}

.plan-steps li {
  display: flex;
  justify-content: space-between;
  font-size: 12px;
  padding: 6px 8px;
  border-radius: 6px;
  background: #111f3a;
}

.quick-links {
  display: grid;
  gap: 6px;
}

.link-btn {
  border: none;
  background: none;
  padding: 4px 0;
  text-align: left;
  font-size: 12.5px;
  color: #7fb0ff;
  cursor: pointer;
}

.link-btn:hover {
  color: #bcd6ff;
  text-decoration: underline;
}

.fact-list {
  display: grid;
  gap: 10px;
}

.fact-item {
  padding: 12px;
  border-radius: 8px;
  background: #111f3a;
  border: 1px solid #263f66;
}

.fact-text {
  margin: 0 0 6px;
  font-size: 13px;
  line-height: 1.55;
}

.fact-actions {
  display: flex;
  gap: 8px;
  margin-top: 8px;
}

.icon-btn {
  border: none;
  background: none;
  color: #c8d6e5;
  cursor: pointer;
  font-size: 16px;
}

.plan-actions {
  display: flex;
  gap: 8px;
  margin-top: 10px;
}

.attach-file-input {
  width: 100%;
  font-size: 12.5px;
  color: #c8d6e5;
}

.pending-file-note {
  margin-top: 6px;
  font-size: 12px;
  color: #93c5fd;
}

.markdown-body :deep(.md-h) {
  margin: 12px 0 6px;
  font-weight: 600;
  color: #edf2ff;
}

.markdown-body :deep(.md-p) {
  margin: 6px 0;
  line-height: 1.7;
}

.markdown-body :deep(.md-list) {
  margin: 6px 0;
  padding-left: 20px;
}

.markdown-body :deep(.md-code) {
  padding: 1px 5px;
  border-radius: 4px;
  background: #17294b;
  color: #93c5fd;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 0.9em;
}

.markdown-body :deep(.md-pre) {
  margin: 8px 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: #0c1830;
  border: 1px solid #263f66;
  overflow-x: auto;
  font-size: 12.5px;
}

.markdown-body :deep(.md-table-wrap) {
  margin: 10px 0;
  overflow-x: auto;
}

.markdown-body :deep(.md-table) {
  width: 100%;
  border-collapse: collapse;
  font-size: 12.5px;
}

.markdown-body :deep(.md-table th),
.markdown-body :deep(.md-table td) {
  padding: 7px 10px;
  border: 1px solid #263f66;
  text-align: left;
}

.markdown-body :deep(.md-table th) {
  background: #111f3a;
  color: #edf2ff;
  font-weight: 600;
}

.markdown-body :deep(a) {
  color: #7fb0ff;
  text-decoration: underline;
}

.streaming-hint {
  color: #8ea3c2;
}

.mobile-only {
  display: none;
}

.drawer-backdrop {
  position: fixed;
  top: var(--header-height, 60px);
  left: 0;
  right: 0;
  bottom: 0;
  background: rgba(4, 9, 22, 0.62);
  z-index: 75;
}

.rail-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.rail-close-btn {
  width: 30px;
  height: 30px;
  align-items: center;
  justify-content: center;
  border-radius: 6px;
  flex-shrink: 0;
  font-size: 20px;
  line-height: 1;
}

.composer-right :deep(.ant-btn-primary:disabled),
.composer-right :deep(.ant-btn-primary[disabled]) {
  background: rgba(48, 111, 255, 0.22) !important;
  border-color: rgba(104, 159, 255, 0.24) !important;
  color: rgba(237, 242, 255, 0.45) !important;
}

:deep(.model-select.ant-select-disabled .ant-select-selector) {
  background: #111f3a !important;
  border-color: #263f66 !important;
  color: #8ea3c2 !important;
}

@media (max-width: 980px) {
  .chat-shell,
  .chat-shell.has-drawer {
    grid-template-columns: minmax(0, 1fr);
  }
  .stage-bar {
    flex-wrap: wrap;
    height: auto;
    min-height: 49px;
    padding: 8px 12px;
    gap: 8px;
  }
  .stage-controls {
    width: 100%;
    flex-wrap: wrap;
    gap: 6px;
  }
  .model-select {
    flex: 1 1 120px;
    min-width: 112px;
  }
  .message-viewport {
    padding: 18px 14px 12px;
  }
  .welcome-block {
    padding-top: 24px;
  }
  .welcome-heading {
    font-size: 22px;
  }
  .composer-wrap {
    padding: 8px 12px 12px;
  }
  .composer-actions {
    flex-wrap: wrap;
  }
  .conv-rail {
    position: fixed;
    top: var(--header-height, 60px);
    left: 0;
    bottom: 0;
    width: min(280px, 84vw);
    z-index: 80;
    transform: translateX(-100%);
    transition: transform 0.2s ease;
    box-shadow: 0 18px 40px rgba(0, 0, 0, 0.5);
  }
  .conv-rail:not(.is-collapsed) {
    transform: translateX(0);
  }
  .context-drawer {
    position: fixed;
    top: var(--header-height, 60px);
    right: 0;
    bottom: 0;
    width: min(320px, 90vw);
    z-index: 85;
    box-shadow: -12px 0 36px rgba(0, 0, 0, 0.5);
  }
  .mobile-only {
    display: inline-flex;
  }
  .starter-grid {
    grid-template-columns: 1fr;
  }
}
</style>
