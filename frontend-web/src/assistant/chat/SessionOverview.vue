<template>
  <div class="overview">
    <p v-if="s.loadingHistory" role="status">正在读取会话</p>
    <div v-else-if="s.historyError" role="alert">
      {{ s.historyError }} <button @click="selectV2Conversation(s.activeId)">重试</button>
    </div>
    <template v-else>
      <div v-if="s.hasOlder" class="ov-line ov-note">
        <span class="ov-grow">{{ s.olderError || '仅展示已加载消息中的内容' }}</span>
        <button :disabled="s.loadingOlder" @click="loadOlder()">
          {{ s.loadingOlder ? '正在加载' : '加载更早消息' }}
        </button>
      </div>
      <div v-if="items.length" class="ov-line">
        <span class="ov-grow">后续待办 · {{ items.length }} 条</span>
        <button @click="focusList++">查看待办</button>
      </div>
      <PlanProgress
        :operations="contents.operations"
        @inspect="emit('inspect', $event)"
        @instance="emit('instance', $event)"
      />
      <section v-if="related" class="overview-section">
        <h3>关联信息</h3>
        <div v-if="project" class="ov-line">
          <small>所属项目</small><span class="ov-grow">{{ project.name }}</span>
          <button @click="openProject()">查看项目</button>
        </div>
        <div v-if="page" class="ov-line">
          <small>当前页面</small>
          <div class="ov-grow">
            {{ page.name }}<small v-if="page.selection">{{ page.selection }}</small>
          </div>
          <label><input type="checkbox" v-model="s.pageEnabled" aria-label="关联当前页面" />下次提问关联</label>
        </div>
        <OverviewList sub label="历史引用资源" :items="contents.resources" v-slot="{ item }">
          <div class="ov-line" :key="resourceKey(item)">
            <small>{{ resourceTypes[item.kind] }}</small>
            <div class="ov-grow">
              {{ item.label }}
              <small v-if="item.stale">暂时无法访问</small>
            </div>
            <div v-if="!item.stale" class="ov-actions">
              <button @click="viewResource(item)">{{ businessTarget(item)?.label || '查看' }}</button>
              <button :disabled="selected(item)" @click="reuse(item)">
                {{ selected(item) ? '已引用' : '再次引用' }}
              </button>
            </div>
          </div>
        </OverviewList>
        <OverviewList sub label="会话文件" :items="contents.files" v-slot="{ item }">
          <div class="ov-line" :key="item.key">
            <FileOutlined />
            <div class="ov-grow">
              {{ item.name || '附件 · 消息 ' + item.ordinal }}
              <small v-if="!filePath(item)">缺少可访问的文件引用</small>
            </div>
            <button v-if="filePath(item)" @click="emit('inspect', { file: item })">预览</button>
          </div>
        </OverviewList>
      </section>
      <section v-if="contents.products.length" class="overview-section">
        <OverviewList label="会话产物" :items="contents.products" v-slot="{ item }">
          <div class="ov-line" :key="item.key">
            <component
              :is="item.sql || item.script ? CodeOutlined : businessTarget(item) ? BranchesOutlined : FileOutlined"
            />
            <div class="ov-grow">
              {{ item.name || productType(item) + ' · 消息 ' + item.ordinal }}
              <small>{{ productType(item) }}{{ showTime(item.time) }}</small>
            </div>
            <div class="ov-actions">
              <button v-if="businessTarget(item)" @click="emit('go', businessTarget(item)?.path)">
                {{ businessTarget(item)?.label }}
              </button>
              <button @click="showProduct(item)">
                {{
                  item.sql || item.script || item.code
                    ? '查看代码'
                    : filePath(item) || generated(item)
                      ? '预览'
                      : '查看详情'
                }}
              </button>
            </div>
          </div>
        </OverviewList>
      </section>
      <section v-if="contents.operations.length" class="overview-section">
        <h3>
          <button class="ov-toggle" :aria-expanded="open" @click="open = !open">
            <RightOutlined :rotate="open ? 90 : 0" />操作记录
          </button>
          <span class="ov-meta">{{ contents.operations.length }}</span>
        </h3>
        <div v-if="failures || unknown" class="ov-error">
          {{ [failures && failures + ' 条失败', unknown && unknown + ' 条结果待确认'].filter(Boolean).join('，') }}
        </div>
        <template v-if="open">
          <div v-for="op in visibleOps" :key="op.operationId" class="ov-line">
            <div class="ov-grow">
              {{ title(op.tool) }}
              <small v-if="op.data?.name || op.receipt?.targetName">{{
                op.data?.name || op.receipt.targetName
              }}</small>
              <small>消息 {{ op.ordinal }} · {{ stateText(op.status) }}{{ showTime(op.time) }}</small>
            </div>
            <div class="ov-actions">
              <button v-if="op.instance" @click="emit('instance', op.instance)">查看实例</button>
              <button v-else-if="op.destination" @click="emit('go', op.destination.path)">
                {{ op.destination.label }}
              </button>
              <button @click="emit('inspect', op)">查看回执</button>
            </div>
          </div>
          <button v-if="contents.operations.length > 5" :aria-expanded="allOps" @click="allOps = !allOps">
            {{ allOps ? '收起' : '展开全部' }}
          </button>
        </template>
      </section>
      <section v-if="empty" class="ov-empty">
        <h3>暂无会话内容</h3>
        <p class="ov-note">开始对话后，可在这里查看任务进度、关联资源和生成文件。</p>
      </section>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, inject, ref, type ComputedRef } from 'vue'
import { BranchesOutlined, CodeOutlined, FileOutlined, RightOutlined } from '@ant-design/icons-vue'
import { aiV2State as s, selectV2Conversation } from '../../stores/aiV2Store'
import type { ResourceRef } from '../../api/aiV2'
import { activePageDisplay as page } from '../PageRegistry'
import { title } from './helpers'
import {
  panelData,
  filePath,
  fileDetail,
  generated,
  resourceKey,
  resourceTypes,
  productType,
  businessTarget,
  stateText,
} from './panelData'
import { useRunControl } from './useRunControl'
import PlanProgress from './PlanProgress.vue'
import OverviewList from './OverviewList.vue'

const { items, focusList } = useRunControl().inbox
const emit = defineEmits(['inspect', 'go', 'instance'])
const project = inject<ComputedRef<{ id: string; name: string } | undefined>>('panelProject')!
const openProject = inject<() => void>('openProject')!
const loadOlder = inject<() => void>('loadOlder')!
const contents = computed(() => panelData(s.messages))
const related = computed(
  () => project.value || page.value || contents.value.resources.length || contents.value.files.length,
)
const empty = computed(
  () =>
    !s.hasOlder &&
    !s.activePlan &&
    !s.runPlanId &&
    !s.planError &&
    !related.value &&
    !contents.value.products.length &&
    !contents.value.operations.length,
)
const open = ref(false)
const allOps = ref(false)
const visibleOps = computed(() =>
  allOps.value ? contents.value.operations : contents.value.operations.slice(0, 5),
)
const failures = computed(() => contents.value.operations.filter((op) => ['failed', 'invalid', 'denied', 'stale'].includes(op.status)).length)
const unknown = computed(() => contents.value.operations.filter((op) => op.status === 'unknown').length)
function showTime(value?: string) {
  if (!value || !Number.isFinite(Date.parse(value))) return ''
  return ' · ' + new Date(value).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit', hour12: false })
}
function selected(item: ResourceRef) {
  return s.refs.some((r) => resourceKey(r) === resourceKey(item))
}
function reuse(item: ResourceRef) {
  if (!selected(item) && !item.stale) s.refs.push({ ...item })
}
function viewResource(item: ResourceRef) {
  const link = businessTarget(item)
  if (link) emit('go', link.path)
  else emit('inspect', { resource: item, name: item.label })
}
function showProduct(item: Record<string, any>) {
  const { key, ordinal, time, ...data } = item
  emit('inspect', { ...fileDetail(data), name: item.name || productType(item) })
}
</script>
