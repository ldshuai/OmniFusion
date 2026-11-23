<template>
  <a-drawer :open="open" :title="`目标全息档案: ${profile?.node?.title || ''}`" width="820" @close="$emit('update:open', false)">
    <template v-if="profile">
      <!-- 1. 目标基本信息 + 封面图像 + 关联统计 -->
      <div class="hero-card">
        <div class="cover-box" :style="{ background: (profile.node.color || '#0F4C81') + '18', borderColor: profile.node.color || '#0F4C81' }">
          <img v-if="coverImageUrl" :src="coverImageUrl" class="cover-img" alt="目标图像" />
          <div v-else class="cover-fallback" :style="{ color: profile.node.color || '#0F4C81' }">
            <div style="font-size:22px;font-weight:700">{{ (profile.node.typeName || '目标').slice(0, 2) }}</div>
            <div style="font-size:11px;margin-top:4px">{{ profile.node.category }}</div>
          </div>
        </div>

        <div class="hero-info">
          <div class="hero-title">
            <span>{{ profile.node.title }}</span>
            <a-tag :color="profile.node.color">{{ profile.node.typeName }}</a-tag>
            <a-tag>{{ profile.node.pkValue }}</a-tag>
          </div>
          <div class="hero-geo" v-if="profile.latestTrack">
            经度 {{ Number(profile.latestTrack.lng).toFixed(4) }}° · 纬度 {{ Number(profile.latestTrack.lat).toFixed(4) }}° · 高度 {{ profile.latestTrack.altitude }}m · 速度 {{ profile.latestTrack.speed }} · 航向 {{ profile.latestTrack.heading }}°
          </div>
          <!-- 3.5 (2) 关联对象统计信息 -->
          <div class="rel-kpi-row">
            <div class="rel-kpi">实体 <strong>{{ profile.entities?.length || 0 }}</strong></div>
            <div class="rel-kpi">事件 <strong>{{ profile.events?.length || 0 }}</strong></div>
            <div class="rel-kpi">文档 <strong>{{ profile.documents?.length || 0 }}</strong></div>
            <div class="rel-kpi">多媒体 <strong>{{ profile.multimedia?.length || 0 }}</strong></div>
          </div>
        </div>
      </div>

      <!-- 3.5 (3) 多层级点选标签编辑 -->
      <div class="tag-bar">
        <span class="sec-label">多层级标签:</span>
        <a-tree-select
          v-model:value="editTags"
          :tree-data="tagTree"
          tree-checkable
          multiple
          allow-clear
          tree-default-expand-all
          placeholder="点击展开多层级树形标签点选"
          style="flex: 1"
          size="small"
        />
        <a-button size="small" @click="tagModalOpen = true">+ 树形标签</a-button>
        <a-button size="small" type="primary" :loading="saving" @click="saveProfile">保存档案与标签</a-button>
      </div>

      <a-modal v-model:open="tagModalOpen" title="新增多层级树形标签节点" @ok="createTagNode">
        <a-form layout="vertical">
          <a-form-item label="父级标签分类（留空为顶级）">
            <a-tree-select v-model:value="newTag.parentId" :tree-data="tagTree" :field-names="{ label: 'name', value: 'id', children: 'children' }" allow-clear tree-default-expand-all />
          </a-form-item>
          <a-form-item label="标签名称"><a-input v-model:value="newTag.name" placeholder="例如：高优先级目标" /></a-form-item>
        </a-form>
      </a-modal>

      <a-tabs v-model:activeKey="activeTab" size="small" style="margin-top: 10px">
        <!-- Tab A: 基础属性与在线编辑 -->
        <a-tab-pane key="props" tab="基础属性编辑">
          <a-form layout="vertical">
            <a-form-item label="目标标题">
              <a-input v-model:value="editTitle" size="small" />
            </a-form-item>
            <div class="prop-hd">
              <span>属性明细（可在线编辑与补充）</span>
              <a-button size="small" @click="propRows.push({ key: '', value: '' })">+ 补充属性</a-button>
            </div>
            <div v-for="(r, idx) in propRows" :key="idx" class="prop-row">
              <a-input v-model:value="r.key" style="width: 180px" size="small" placeholder="属性名" />
              <a-input v-model:value="r.value" style="flex: 1" size="small" placeholder="属性值" />
              <a-button type="link" danger size="small" @click="propRows.splice(idx, 1)">删</a-button>
            </div>
          </a-form>
        </a-tab-pane>

        <!-- Tab B: 3.5 (4) 列表 / 图谱双模式目标关系 -->
        <a-tab-pane key="relations" :tab="`目标关系 (${allRelations.length})`">
          <div class="rel-mode-bar">
            <a-radio-group v-model:value="relMode" size="small" button-style="solid">
              <a-radio-button value="list">列表模式</a-radio-button>
              <a-radio-button value="graph">图谱模式</a-radio-button>
            </a-radio-group>
          </div>

          <a-table v-if="relMode === 'list'" :dataSource="allRelations" :columns="relCols" rowKey="uid" size="small" :pagination="{ pageSize: 8 }">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'title'">
                <a @click="jumpTarget(record.id)">{{ record.title }}</a>
              </template>
              <template v-if="column.key === 'cat'">
                <a-tag :color="catColor(record.category)">{{ record.category }}</a-tag>
              </template>
            </template>
          </a-table>

          <div v-else class="mini-graph-wrap">
            <svg width="100%" height="300" viewBox="0 0 720 300">
              <g v-for="(nb, i) in allRelations" :key="nb.uid">
                <line :x1="360" :y1="150" :x2="nbPos(i, allRelations.length).x" :y2="nbPos(i, allRelations.length).y" stroke="#94A3B8" stroke-width="1.6" />
                <text :x="(360 + nbPos(i, allRelations.length).x)/2" :y="(150 + nbPos(i, allRelations.length).y)/2 - 4" text-anchor="middle" font-size="10" fill="#64748B">{{ nb.linkName }}</text>
                <g :transform="`translate(${nbPos(i, allRelations.length).x}, ${nbPos(i, allRelations.length).y})`" style="cursor:pointer" @click="jumpTarget(nb.id)">
                  <circle r="20" :fill="nb.color || '#0D9488'" stroke="#fff" stroke-width="2" />
                  <text text-anchor="middle" dy="4" fill="#fff" font-size="10">{{ (nb.typeName || '').slice(0, 2) }}</text>
                  <text text-anchor="middle" dy="33" fill="#0F172A" font-size="11">{{ nb.title }}</text>
                </g>
              </g>
              <g transform="translate(360, 150)">
                <circle r="28" :fill="profile.node.color || '#0F4C81'" stroke="#F59E0B" stroke-width="3" />
                <text text-anchor="middle" dy="4" fill="#fff" font-size="12" font-weight="600">当前</text>
                <text text-anchor="middle" dy="42" fill="#0F172A" font-size="12" font-weight="600">{{ profile.node.title }}</text>
              </g>
            </svg>
          </div>
        </a-tab-pane>

        <!-- Tab C: 3.5 (5) 目标关联事件信息 -->
        <a-tab-pane key="events" :tab="`关联事件 (${profile.events?.length || 0})`">
          <a-table :dataSource="profile.events || []" :columns="eventCols" rowKey="id" size="small" :pagination="false" />
        </a-tab-pane>

        <!-- Tab D: 3.5 (6) 目标相关影像资料（图片/视频/音频/文档直连 MinIO） -->
        <a-tab-pane key="media" :tab="`影像与文档资料 (${mediaItems.length})`">
          <div class="media-grid" v-if="mediaItems.length">
            <div v-for="m in mediaItems" :key="m.uid" class="media-card">
              <div class="media-top">
                <a-tag color="blue">{{ m.kind }}</a-tag>
                <span class="ellipsis" :title="m.name">{{ m.name }}</span>
              </div>
              <div class="media-preview">
                <img v-if="m.kind === 'IMAGE' && m.url" :src="m.url" class="media-img" alt="影像" />
                <video v-else-if="m.kind === 'VIDEO' && m.url" :src="m.url" controls class="media-video" />
                <audio v-else-if="m.kind === 'AUDIO' && m.url" :src="m.url" controls style="width:100%" />
                <div v-else class="media-doc">
                  <span>{{ m.summary || '文档/影像资源' }}</span>
                  <a v-if="m.url" :href="m.url" target="_blank">下载/预览</a>
                </div>
              </div>
            </div>
          </div>
          <a-empty v-else description="暂无关联影像或文档资料" />
        </a-tab-pane>
      </a-tabs>
    </template>
  </a-drawer>
</template>

<script setup lang="ts">
import { ref, computed, watch } from 'vue'
import { message } from 'ant-design-vue'
import http from '../api/http'

const props = defineProps<{ open: boolean; ontologyId?: number; instanceId?: number }>()
const emit = defineEmits(['update:open', 'updated', 'select-target'])

const profile = ref<any>(null)
const tagTree = ref<any[]>([])
const activeTab = ref('props')
const relMode = ref<'list' | 'graph'>('list')
const saving = ref(false)

const editTitle = ref('')
const editTags = ref<string[]>([])
const propRows = ref<Array<{ key: string; value: string }>>([])
const tagModalOpen = ref(false)
const newTag = ref<{ parentId?: number; name: string }>({ parentId: undefined, name: '' })

async function createTagNode() {
  if (!newTag.value.name.trim()) return
  await http.post('/tags', { ontologyId: props.ontologyId, parentId: newTag.value.parentId, name: newTag.value.name.trim() })
  message.success('树形标签节点已新增')
  newTag.value = { parentId: undefined, name: '' }
  tagModalOpen.value = false
  await loadData()
}

const relCols = [
  { title: '目标名称', key: 'title' },
  { title: '类型', dataIndex: 'typeName', width: 100 },
  { title: '分类', key: 'cat', width: 100 },
  { title: '关系名称', dataIndex: 'linkName', width: 120 },
  { title: '方向', dataIndex: 'relDir', width: 70 }
]
const eventCols = [
  { title: '事件名称', dataIndex: 'title' },
  { title: '事件类型', dataIndex: 'typeName', width: 110 },
  { title: '关系名称', dataIndex: 'linkName', width: 120 },
  { title: '发生时间', dataIndex: 'eventTime', width: 180 }
]

const allRelations = computed(() => {
  if (!profile.value) return []
  return [
    ...(profile.value.entities || []),
    ...(profile.value.events || []),
    ...(profile.value.documents || []),
    ...(profile.value.multimedia || [])
  ].map((x: any, idx: number) => ({ ...x, uid: `${x.id}-${idx}` }))
})

const mediaItems = computed(() => {
  if (!profile.value) return []
  const list: any[] = []
  for (const d of profile.value.documents || []) {
    list.push({ uid: 'doc-' + d.id, kind: 'DOCUMENT', name: d.title, summary: d.props?.summary || '', url: '' })
  }
  for (const m of profile.value.multimedia || []) {
    list.push({ uid: 'med-' + m.id, kind: (m.props?.media_type || 'IMAGE').toUpperCase(), name: m.title, summary: m.typeName, url: m.props?.url || '' })
  }
  for (const f of profile.value.mediaFiles || []) {
    const ct = String(f.content_type || '').toLowerCase()
    const kind = ct.startsWith('image') ? 'IMAGE' : ct.startsWith('video') ? 'VIDEO' : ct.startsWith('audio') ? 'AUDIO' : 'DOCUMENT'
    list.push({ uid: 'file-' + f.id, kind, name: f.file_name, summary: f.category, url: `/api/files/${f.id}/download` })
  }
  return list
})

const coverImageUrl = computed(() => mediaItems.value.find(m => m.kind === 'IMAGE' && m.url)?.url || '')

const catColor = (c: string) => ({ ENTITY: 'blue', EVENT: 'red', DOCUMENT: 'orange', MULTIMEDIA: 'purple' }[c] || 'default')

function nbPos(i: number, total: number) {
  const a = (2 * Math.PI * i) / Math.max(1, total) - Math.PI / 2
  return { x: Math.round(360 + 210 * Math.cos(a)), y: Math.round(150 + 108 * Math.sin(a)) }
}

async function loadData() {
  if (!props.open || !props.ontologyId || !props.instanceId) return
  const [pRes, tRes] = await Promise.all([
    http.get(`/explore/${props.ontologyId}/profile/${props.instanceId}`),
    http.get('/tags/tree', { params: { ontologyId: props.ontologyId } })
  ])
  profile.value = pRes
  tagTree.value = tRes || []
  const n = profile.value?.node
  if (n) {
    editTitle.value = n.title || ''
    editTags.value = [...(n.tags || [])]
    propRows.value = Object.entries(n.props || {}).map(([k, v]) => ({ key: k, value: String(v ?? '') }))
  }
}

watch(() => [props.open, props.ontologyId, props.instanceId], loadData, { immediate: true })

async function saveProfile() {
  if (!props.ontologyId || !props.instanceId) return
  saving.value = true
  try {
    const map: Record<string, any> = {}
    for (const r of propRows.value) {
      if (r.key && r.key.trim()) {
        const num = Number(r.value)
        map[r.key.trim()] = (r.value !== '' && !Number.isNaN(num) && /^-?\d+(\.\d+)?$/.test(r.value.trim())) ? num : r.value
      }
    }
    await http.put(`/explore/${props.ontologyId}/profile/${props.instanceId}`, {
      title: editTitle.value,
      props: map,
      tags: editTags.value
    })
    message.success('目标全息档案与多层级标签已保存')
    await loadData()
    emit('updated')
  } finally {
    saving.value = false
  }
}

function jumpTarget(id: number) {
  emit('select-target', id)
}
</script>

<style scoped>
.hero-card { display: flex; gap: 14px; padding: 12px; background: #F8FAFC; border: 1px solid #E2E8F0; border-radius: 8px; margin-bottom: 12px; }
.cover-box { width: 88px; height: 88px; border-radius: 8px; border: 1px solid; overflow: hidden; display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.cover-img { width: 100%; height: 100%; object-fit: cover; }
.cover-fallback { text-align: center; }
.hero-info { flex: 1; display: flex; flex-direction: column; justify-content: space-between; }
.hero-title { display: flex; align-items: center; gap: 6px; font-size: 16px; font-weight: 700; color: #0F172A; }
.hero-geo { font-size: 12px; color: #475569; font-family: ui-monospace, monospace; }
.rel-kpi-row { display: flex; gap: 14px; font-size: 12px; color: #475569; }
.rel-kpi strong { color: #0F4C81; font-size: 14px; margin-left: 3px; }
.tag-bar { display: flex; align-items: center; gap: 8px; }
.sec-label { font-size: 12px; font-weight: 600; color: #334155; white-space: nowrap; }
.prop-hd { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; font-weight: 600; font-size: 13px; }
.prop-row { display: flex; gap: 8px; margin-bottom: 6px; }
.rel-mode-bar { margin-bottom: 8px; }
.mini-graph-wrap { background: #F8FAFC; border: 1px solid #E2E8F0; border-radius: 8px; }
.media-grid { display: grid; grid-template-columns: repeat(2, 1fr); gap: 10px; }
.media-card { border: 1px solid #E2E8F0; border-radius: 6px; padding: 8px; background: #F8FAFC; }
.media-top { display: flex; align-items: center; gap: 6px; margin-bottom: 6px; font-size: 12px; font-weight: 500; }
.ellipsis { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.media-img { width: 100%; height: 110px; object-fit: cover; border-radius: 4px; }
.media-video { width: 100%; height: 120px; border-radius: 4px; }
.media-doc { font-size: 12px; color: #475569; display: flex; justify-content: space-between; padding: 12px 4px; }
</style>
