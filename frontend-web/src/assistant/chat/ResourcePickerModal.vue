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
      <span class="rp-title">引用业务资源</span>
    </template>

    <div class="rp-shell">
      <div class="rp-tabs" role="tablist">
        <button
          v-for="tab in tabs"
          :key="tab.key"
          type="button"
          role="tab"
          :aria-selected="activeTab === tab.key"
          class="rp-tab"
          :class="{ active: activeTab === tab.key }"
          @click="switchTab(tab.key)"
        >
          <component :is="tab.icon" />
          <span>{{ tab.label }}</span>
        </button>
      </div>

      <div class="rp-search-row">
        <SearchOutlined class="rp-search-ic" />
        <input
          ref="searchInput"
          v-model="keyword"
          type="text"
          class="rp-search"
          :placeholder="searchPlaceholder"
          @keydown.enter.prevent="pickFirst"
        />
        <button v-if="keyword" type="button" class="rp-clear" @click="keyword = ''">清除</button>
      </div>

      <div v-if="activeTab === 'datasource' && drillDs" class="rp-crumb">
        <button type="button" class="rp-back" @click="exitDrill">
          <ArrowLeftOutlined /> 返回数据源
        </button>
        <span class="rp-crumb-name">{{ drillDs.name }}</span>
        <span class="rp-crumb-count">{{ filteredItems.length }} 张表</span>
      </div>

      <div class="rp-list">
        <div v-if="loading" class="rp-state">
          <a-spin size="small" />
          <span>正在加载资源列表…</span>
        </div>
        <div v-else-if="loadError" class="rp-state error">
          <span>{{ loadError }}</span>
          <button type="button" class="rp-retry" @click="reloadCurrent">重试</button>
        </div>
        <template v-else-if="filteredItems.length">
          <div
            v-for="item in filteredItems"
            :key="item.key"
            class="rp-row"
            :class="['kind-' + item.ref.kind, { selected: isSelected(item.ref) }]"
          >
            <button type="button" class="rp-row-main" @click="toggleRef(item.ref)">
              <span class="rp-badge" :class="'kind-' + item.ref.kind">
                <component :is="iconFor(item.ref.kind)" />
              </span>
              <span class="rp-row-text">
                <span class="rp-row-name">{{ item.title }}</span>
                <span v-if="item.meta" class="rp-row-meta">{{ item.meta }}</span>
              </span>
              <CheckOutlined v-if="isSelected(item.ref)" class="rp-check" />
            </button>
            <button
              v-if="item.ds"
              type="button"
              class="rp-drill"
              @click.stop="enterDrill(item.ds)"
            >
              选择表 <RightOutlined />
            </button>
          </div>
        </template>
        <div v-else class="rp-state empty">
          <span>{{ keyword ? '没有匹配的资源，可尝试缩短关键词' : '当前分类暂无可用资源' }}</span>
        </div>
      </div>

      <div v-if="s.refs.length" class="rp-foot">
        <span class="rp-foot-count">已选 {{ s.refs.length }} 项</span>
        <button type="button" class="rp-done" @click="emit('update:open', false)">完成</button>
      </div>
    </div>
  </a-modal>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import {
  ArrowLeftOutlined,
  CheckOutlined,
  DatabaseOutlined,
  DeploymentUnitOutlined,
  RightOutlined,
  SafetyCertificateOutlined,
  SearchOutlined,
  TableOutlined,
} from '@ant-design/icons-vue'
import http from '../../api/http'
import type { ResourceRef, ResourceRefKind } from '../../api/aiV2'
import { aiV2State as s } from '../../stores/aiV2Store'

const props = defineProps<{ open: boolean }>()
const emit = defineEmits<{ (e: 'update:open', v: boolean): void }>()

type TabKey = 'datasource' | 'etl' | 'quality'
const tabs: { key: TabKey; label: string; icon: any }[] = [
  { key: 'datasource', label: '数据源与表', icon: DatabaseOutlined },
  { key: 'etl', label: '离线 ETL', icon: DeploymentUnitOutlined },
  { key: 'quality', label: '数据质量', icon: SafetyCertificateOutlined },
]

const activeTab = ref<TabKey>('datasource')
const keyword = ref('')
const loading = ref(false)
const loadError = ref('')
const searchInput = ref<HTMLInputElement>()

const datasources = ref<any[]>([])
const tables = ref<any[]>([])
const drillDs = ref<{ id: string; name: string } | null>(null)
const pipelines = ref<any[]>([])
const qualityPlans = ref<any[]>([])

const loadedTabs = ref<Record<TabKey, boolean>>({ datasource: false, etl: false, quality: false })

const searchPlaceholder = computed(() => {
  if (activeTab.value === 'datasource') {
    return drillDs.value ? `在「${drillDs.value.name}」中搜索表名` : '搜索数据源名称或类型'
  }
  if (activeTab.value === 'etl') return '搜索离线 ETL 流程名称'
  return '搜索数据质量方案名称'
})

watch(
  () => props.open,
  async (val) => {
    if (!val) return
    keyword.value = ''
    drillDs.value = null
    await ensureLoaded(activeTab.value)
    await nextTick()
    setTimeout(() => searchInput.value?.focus(), 100)
  },
)

function iconFor(kind: ResourceRefKind) {
  if (kind === 'table') return TableOutlined
  if (kind === 'etl_pipeline') return DeploymentUnitOutlined
  if (kind === 'quality_plan') return SafetyCertificateOutlined
  return DatabaseOutlined
}

async function switchTab(tab: TabKey) {
  activeTab.value = tab
  keyword.value = ''
  if (tab !== 'datasource') drillDs.value = null
  await ensureLoaded(tab)
  await nextTick()
  searchInput.value?.focus()
}

async function ensureLoaded(tab: TabKey, force = false) {
  if (loadedTabs.value[tab] && !force) return
  loading.value = true
  loadError.value = ''
  try {
    if (tab === 'datasource') {
      const list = (await http.get('/datasources')) as any[]
      datasources.value = Array.isArray(list) ? list : []
    } else if (tab === 'etl') {
      const res: any = await http.get('/etl/pipelines')
      pipelines.value = Array.isArray(res) ? res : res?.items || res?.records || []
    } else {
      const res: any = await http.get('/quality/plans')
      qualityPlans.value = Array.isArray(res) ? res : res?.items || res?.records || []
    }
    loadedTabs.value[tab] = true
  } catch {
    loadError.value = '加载资源列表失败，请检查网络连接后重试'
  } finally {
    loading.value = false
  }
}

async function reloadCurrent() {
  if (activeTab.value === 'datasource' && drillDs.value) {
    await enterDrill(drillDs.value)
  } else {
    await ensureLoaded(activeTab.value, true)
  }
}

async function enterDrill(ds: { id: string; name: string }) {
  drillDs.value = ds
  keyword.value = ''
  loading.value = true
  loadError.value = ''
  try {
    const res: any = await http.get(`/datasources/${ds.id}/tables`)
    tables.value = Array.isArray(res) ? res : res?.tables || []
  } catch {
    tables.value = []
    loadError.value = `无法读取「${ds.name}」的表目录`
  } finally {
    loading.value = false
  }
  await nextTick()
  searchInput.value?.focus()
}

function exitDrill() {
  drillDs.value = null
  keyword.value = ''
  loadError.value = ''
  nextTick(() => searchInput.value?.focus())
}

interface PickerItem {
  key: string
  title: string
  meta: string
  ref: ResourceRef
  ds?: { id: string; name: string }
}

const rawItems = computed<PickerItem[]>(() => {
  if (activeTab.value === 'datasource') {
    if (drillDs.value) {
      const ds = drillDs.value
      return tables.value.map((t) => {
        const name = String(t?.tableName || t?.name || t)
        return {
          key: `table:${ds.id}:${name}`,
          title: name,
          meta: ds.name,
          ref: { kind: 'table', id: name, parentId: ds.id, label: `${ds.name}.${name}` },
        }
      })
    }
    return datasources.value.map((d) => {
      const id = String(d.id)
      const name = String(d.name || d.dsName || d.ds_name || `数据源 #${id}`)
      const type = String(d.dsType || d.ds_type || d.type || '')
      return {
        key: `datasource:${id}`,
        title: name,
        meta: type ? `${type} · #${id}` : `#${id}`,
        ref: { kind: 'datasource', id, label: name },
        ds: { id, name },
      }
    })
  }
  if (activeTab.value === 'etl') {
    return pipelines.value.map((p) => {
      const id = String(p.id)
      const name = String(p.name || p.pipelineName || `流程 #${id}`)
      const engine = p.execEngine || p.engine || ''
      return {
        key: `etl_pipeline:${id}`,
        title: name,
        meta: engine ? `${engine} · #${id}` : `#${id}`,
        ref: { kind: 'etl_pipeline', id, label: name },
      }
    })
  }
  return qualityPlans.value.map((q) => {
    const id = String(q.id)
    const name = String(q.name || q.planName || `质量方案 #${id}`)
    const table = q.tableName || q.targetTable || ''
    return {
      key: `quality_plan:${id}`,
      title: name,
      meta: table ? `${table} · #${id}` : `#${id}`,
      ref: { kind: 'quality_plan', id, label: name },
    }
  })
})

const filteredItems = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  if (!kw) return rawItems.value
  return rawItems.value.filter(
    (item) => item.title.toLowerCase().includes(kw) || item.meta.toLowerCase().includes(kw),
  )
})

function sameRef(a: ResourceRef, b: ResourceRef) {
  return a.kind === b.kind && a.id === b.id && (a.parentId || '') === (b.parentId || '')
}

function isSelected(refItem: ResourceRef) {
  return s.refs.some((r) => sameRef(r, refItem))
}

function toggleRef(refItem: ResourceRef) {
  const idx = s.refs.findIndex((r) => sameRef(r, refItem))
  if (idx >= 0) {
    s.refs.splice(idx, 1)
  } else {
    s.refs.push(refItem)
  }
}

function pickFirst() {
  if (filteredItems.value.length) {
    toggleRef(filteredItems.value[0].ref)
  }
}
</script>
