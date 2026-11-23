<template>
  <div class="graph-page">
    <!-- 顶部全功能分析工具栏 -->
    <div class="toolbar">
      <div class="tb-group">
        <a-select v-model:value="currentOntId" style="width: 185px" size="small" @change="loadInitial">
          <a-select-option v-for="o in ontologies" :key="o.id" :value="o.id">{{ o.name }}</a-select-option>
        </a-select>
        <a-button type="primary" size="small" @click="openAddModal">+ 添加对象</a-button>

        <!-- 6 种扩线 -->
        <a-dropdown>
          <a-button size="small">对象扩线 ▾</a-button>
          <template #overlay>
            <a-menu @click="({ key }: any) => expandSelected(key)">
              <a-menu-item key="ALL">全域扩线</a-menu-item>
              <a-menu-item key="ENTITY">关联实体扩线</a-menu-item>
              <a-menu-item key="EVENT">关联事件扩线</a-menu-item>
              <a-menu-item key="DOCUMENT">关联文档扩线</a-menu-item>
              <a-menu-item key="MULTIMEDIA">关联多媒体扩线</a-menu-item>
              <a-menu-item key="SAME_PROPERTY">关联属性扩线 (同属性值)</a-menu-item>
            </a-menu>
          </template>
        </a-dropdown>

        <!-- 6 种布局 -->
        <a-dropdown>
          <a-button size="small">布局: {{ layoutLabel(currentLayout) }} ▾</a-button>
          <template #overlay>
            <a-menu @click="({ key }: any) => applyLayout(key, true)">
              <a-menu-item key="force">力学布局</a-menu-item>
              <a-menu-item key="hierarchy">层次布局</a-menu-item>
              <a-menu-item key="grid">网络布局</a-menu-item>
              <a-menu-item key="cluster">聚类布局</a-menu-item>
              <a-menu-item key="circular">图像/环形布局</a-menu-item>
              <a-menu-item key="radial">辐射布局</a-menu-item>
            </a-menu>
          </template>
        </a-dropdown>

        <!-- 7 种选中方式 -->
        <a-dropdown>
          <a-button size="small">选中方式 ▾</a-button>
          <template #overlay>
            <a-menu @click="({ key }: any) => handleSelectMode(key)">
              <a-menu-item key="box">{{ boxSelectMode ? '✓ 退出圈选模式' : '开启圈选 (框选)' }}</a-menu-item>
              <a-menu-item key="all">全选</a-menu-item>
              <a-menu-item key="invert">反选</a-menu-item>
              <a-menu-item key="leaves">选中叶子实体</a-menu-item>
              <a-menu-item key="rel-edges">选中关联关系</a-menu-item>
              <a-menu-item key="rel-nodes">选中关联节点</a-menu-item>
              <a-menu-item key="neighbors">选中相邻元素</a-menu-item>
            </a-menu>
          </template>
        </a-dropdown>

        <!-- 5 大算法模型 -->
        <a-dropdown>
          <a-button size="small">图算法分析 ▾</a-button>
          <template #overlay>
            <a-menu @click="({ key }: any) => runAlgo(key)">
              <a-menu-item key="connected_components">连通分析模型</a-menu-item>
              <a-menu-item key="community_detection">社区发现分析模型</a-menu-item>
              <a-menu-item key="degree_centrality">度中心度分析模型</a-menu-item>
              <a-menu-item key="betweenness_centrality">中介中心度分析模型</a-menu-item>
              <a-menu-item key="closeness_centrality">接近中心度分析模型</a-menu-item>
            </a-menu>
          </template>
        </a-dropdown>

        <a-button size="small" @click="openStyleModal" :disabled="selectedNodeIds.size === 0">批量样式</a-button>
      </div>

      <div class="tb-group">
        <a-input-search v-model:value="canvasSearch" placeholder="画布节点关键字筛选" size="small" style="width: 170px" allow-clear @search="focusByKeyword" />
        <a-button size="small" @click="undo" :disabled="historyIdx <= 0">撤销</a-button>
        <a-button size="small" @click="redo" :disabled="historyIdx >= history.length - 1">重做</a-button>
        <a-button size="small" @click="showTimeline = !showTimeline">{{ showTimeline ? '隐藏时间轴' : '时间轴分析' }}</a-button>
      </div>
    </div>

    <!-- 主工作区：左统计排名 + 中画布 + 右详情 -->
    <div class="main-area">
      <!-- 左侧统计与排名面板 -->
      <div class="left-panel">
        <a-tabs v-model:activeKey="leftTab" size="small" centered>
          <a-tab-pane key="stats" tab="统计">
            <div class="stat-summary">
              <div>对象: <strong>{{ nodes.length }}</strong></div>
              <div>关系: <strong>{{ edges.length }}</strong></div>
              <div>已选: <strong>{{ selectedNodeIds.size + selectedEdgeIds.size }}</strong></div>
            </div>
            <div class="sub-hd">对象类型 (点击选中)</div>
            <div v-for="t in objectTypeStats" :key="t.name" class="rank-row" @click="selectByObjectType(t.name)">
              <span><span class="dot" :style="{ background: t.color }"></span>{{ t.name }}</span>
              <a-tag>{{ t.count }}</a-tag>
            </div>
            <div class="sub-hd" style="margin-top:10px">关系类型 (点击选中)</div>
            <div v-for="r in linkTypeStats" :key="r.name" class="rank-row" @click="selectByLinkType(r.name)">
              <span>{{ r.name }}</span>
              <a-tag color="purple">{{ r.count }}</a-tag>
            </div>
          </a-tab-pane>

          <a-tab-pane key="rank" tab="排名">
            <a-input v-model:value="rankKeyword" placeholder="检索类型/属性名" size="small" style="margin-bottom:8px" />
            <a-radio-group v-model:value="rankDim" size="small" style="margin-bottom:8px;width:100%">
              <a-radio-button value="object">对象</a-radio-button>
              <a-radio-button value="link">关系</a-radio-button>
              <a-radio-button value="prop">同属性值</a-radio-button>
            </a-radio-group>
            <div class="rank-list">
              <div v-for="item in filteredRanking" :key="item.key" class="rank-row" @click="selectByRankItem(item)">
                <span class="ellipsis" :title="item.label">{{ item.label }}</span>
                <a-tag color="blue">{{ item.count }}</a-tag>
              </div>
            </div>
          </a-tab-pane>

          <a-tab-pane key="algo" tab="算法">
            <div v-if="algoResult">
              <a-alert :message="algoResult.summary" type="info" style="margin-bottom:8px;font-size:12px" />
              <div v-if="algoResult.ranking" class="rank-list">
                <div v-for="r in algoResult.ranking.slice(0, 20)" :key="r.nodeId" class="rank-row" @click="focusNode(r.nodeId)">
                  <span class="ellipsis">{{ nodeTitle(r.nodeId) }}</span>
                  <a-tag color="cyan">{{ r.score }}</a-tag>
                </div>
              </div>
              <div v-else-if="algoResult.groups" class="rank-list">
                <div v-for="g in algoResult.groups" :key="g.groupId" class="rank-row" @click="selectNodeList(g.nodeIds)">
                  <span>社区/分量 #{{ g.groupId }}</span>
                  <a-tag color="geekblue">{{ g.size }} 节点</a-tag>
                </div>
              </div>
            </div>
            <a-empty v-else description="请从顶部选择算法运行" :image-style="{ height: '42px' }" />
          </a-tab-pane>
        </a-tabs>
      </div>

      <!-- 中央交互式 SVG 图谱画布 -->
      <div class="canvas-panel" ref="canvasWrapper" @wheel.prevent="onWheel" @mousedown="onCanvasMouseDown" @mousemove="onCanvasMouseMove" @mouseup="onCanvasMouseUp">
        <div class="canvas-hud">
          <span>缩放: {{ Math.round(view.scale * 100) }}%</span>
          <span v-if="boxSelectMode" style="color:#0F4C81;font-weight:600">圈选模式已开启（左键拖拽框选）</span>
          <a-button size="small" type="link" @click="resetView">重置视野</a-button>
        </div>

        <svg class="graph-svg" width="100%" height="100%">
          <defs>
            <marker id="arrow" viewBox="0 0 10 10" refX="26" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
              <path d="M 0 1 L 10 5 L 0 9 z" fill="#94A3B8" />
            </marker>
          </defs>
          <g :transform="`translate(${view.tx}, ${view.ty}) scale(${view.scale})`">
            <!-- 关系边 -->
            <g v-for="e in visibleEdges" :key="e.id" @click.stop="selectEdge(e, $event)" class="edge-group">
              <line
                :x1="nodePos(e.source).x" :y1="nodePos(e.source).y"
                :x2="nodePos(e.target).x" :y2="nodePos(e.target).y"
                :stroke="selectedEdgeIds.has(e.id) ? '#DC2626' : (e.virtual ? '#0D9488' : '#94A3B8')"
                :stroke-width="selectedEdgeIds.has(e.id) ? 3 : 1.6"
                :stroke-dasharray="e.virtual ? '5,4' : undefined"
                marker-end="url(#arrow)"
              />
              <text
                :x="(nodePos(e.source).x + nodePos(e.target).x) / 2"
                :y="(nodePos(e.source).y + nodePos(e.target).y) / 2 - 4"
                text-anchor="middle"
                class="edge-label"
              >{{ e.linkTypeName }}</text>
            </g>

            <!-- 实体节点 -->
            <g
              v-for="n in visibleNodes"
              :key="n.nodeKey"
              :transform="`translate(${n.x}, ${n.y})`"
              class="node-group"
              @mousedown.stop="onNodeMouseDown(n, $event)"
              @click.stop="selectNode(n, $event)"
            >
              <circle
                :r="n.size || 22"
                :fill="n.displayColor || n.color || '#0F4C81'"
                :stroke="selectedNodeIds.has(n.nodeKey) ? '#F59E0B' : '#FFFFFF'"
                :stroke-width="selectedNodeIds.has(n.nodeKey) ? 4 : 2"
                :opacity="isNodeHighlighted(n) ? 1 : 0.25"
              />
              <text text-anchor="middle" dy="4" fill="#fff" font-size="11" font-weight="600" pointer-events="none">
                {{ (n.iconLabel || n.typeName || 'O').slice(0, 2) }}
              </text>
              <text text-anchor="middle" :dy="(n.size || 22) + 14" fill="#0F172A" font-size="11" pointer-events="none">
                {{ n.title }}
              </text>
            </g>
          </g>

          <!-- 圈选框 -->
          <rect
            v-if="boxRect"
            :x="boxRect.x" :y="boxRect.y" :width="boxRect.w" :height="boxRect.h"
            fill="rgba(15, 76, 129, 0.12)" stroke="#0F4C81" stroke-dasharray="4,3" stroke-width="1.5"
          />
        </svg>
      </div>

      <!-- 右侧选中详情面板 -->
      <div class="right-panel">
        <div class="panel-hd">
          <span>选中详情 ({{ selectedNodeIds.size }} 对象 / {{ selectedEdgeIds.size }} 关系)</span>
          <a-button v-if="activeNode" size="small" type="link" @click="focusNode(activeNode.nodeKey)">定位</a-button>
        </div>
        <div v-if="activeNode" class="detail-body">
          <div class="detail-title">
            <span class="dot" :style="{ background: activeNode.color }"></span>
            <strong>{{ activeNode.title }}</strong>
            <a-tag style="margin-left:6px">{{ activeNode.typeName }}</a-tag>
          </div>
          <a-tabs size="small">
            <a-tab-pane key="props" tab="属性">
              <div v-for="(val, k) in activeNode.props" :key="k" class="prop-item">
                <div>
                  <span class="muted">{{ k }}: </span>
                  <span>{{ val }}</span>
                </div>
                <a-button type="link" size="small" @click="expandByProp(String(k), String(val))">同值扩线</a-button>
              </div>
            </a-tab-pane>
            <a-tab-pane key="ent" :tab="`实体(${activeNeighbors?.entities?.length || 0})`">
              <div v-for="x in activeNeighbors?.entities || []" :key="x.id" class="nb-item" @click="focusNode(String(x.id))">
                {{ x.title }} <span class="muted">({{ x.linkName }})</span>
              </div>
            </a-tab-pane>
            <a-tab-pane key="evt" :tab="`事件(${activeNeighbors?.events?.length || 0})`">
              <div v-for="x in activeNeighbors?.events || []" :key="x.id" class="nb-item" @click="focusNode(String(x.id))">
                {{ x.title }} <span class="muted">({{ x.linkName }})</span>
              </div>
            </a-tab-pane>
            <a-tab-pane key="doc" :tab="`文档(${activeNeighbors?.documents?.length || 0})`">
              <div v-for="x in activeNeighbors?.documents || []" :key="x.id" class="nb-item" @click="focusNode(String(x.id))">
                {{ x.title }} <span class="muted">({{ x.linkName }})</span>
              </div>
            </a-tab-pane>
            <a-tab-pane key="media" :tab="`多媒体(${activeNeighbors?.multimedia?.length || 0})`">
              <div v-for="x in activeNeighbors?.multimedia || []" :key="x.id" class="nb-item" @click="focusNode(String(x.id))">
                {{ x.title }} <span class="muted">({{ x.linkName }})</span>
              </div>
            </a-tab-pane>
          </a-tabs>
        </div>
        <a-empty v-else description="点击画布节点查看属性与多维关联" style="margin-top:40px" />
      </div>
    </div>

    <!-- 底部时间轴时序分析面板（支持播放 + 滑窗过滤 + 6种样式设置） -->
    <div class="timeline-panel" v-if="showTimeline">
      <div class="tl-bar">
        <a-space>
          <strong>时间轴时序分析 ({{ timedNodes.length }} 个时序对象)</strong>
          <a-button size="small" type="primary" @click="togglePlay">{{ tlPlaying ? '暂停播放' : '▶ 播放时序' }}</a-button>
          <span class="muted">时间窗口: {{ tlWindowRange[0] }}% - {{ tlWindowRange[1] }}%</span>
          <a-slider v-model:value="tlWindowRange" range style="width: 240px" :min="0" :max="100" />
        </a-space>
        <a-space>
          <span class="muted">样式:</span>
          <a-select v-model:value="tlStyle.shape" size="small" style="width: 95px">
            <a-select-option value="circle">圆形</a-select-option>
            <a-select-option value="rect">方块</a-select-option>
            <a-select-option value="triangle">三角形</a-select-option>
            <a-select-option value="diamond">钻石形</a-select-option>
            <a-select-option value="dot">点</a-select-option>
            <a-select-option value="arrow">箭头</a-select-option>
          </a-select>
          <input type="color" v-model="tlStyle.color" style="width:26px;height:24px;border:none" />
          <a-select v-model:value="tlStyle.field" size="small" style="width: 110px">
            <a-select-option value="title">显示标题</a-select-option>
            <a-select-option value="pkValue">显示主键</a-select-option>
            <a-select-option value="typeName">显示类型</a-select-option>
          </a-select>
        </a-space>
      </div>
      <div class="tl-track">
        <div
          class="tl-window-box"
          :style="{ left: tlWindowRange[0] + '%', width: Math.max(4, tlWindowRange[1] - tlWindowRange[0]) + '%' }"
          @mousedown="startDragWindow"
          title="按住鼠标左右拖拽滑动时间窗口"
        ></div>
        <div
          v-for="tn in timedNodes"
          :key="tn.nodeKey"
          class="tl-item"
          :style="{ left: tn.pct + '%' }"
          @click="focusNode(tn.nodeKey)"
        >
          <span class="tl-shape" :class="'shape-' + tlStyle.shape" :style="{ background: tlStyle.color, borderColor: tlStyle.color }"></span>
          <span class="tl-text">{{ tn[tlStyle.field] || tn.title }}</span>
        </div>
      </div>
    </div>

    <!-- 添加对象 + 过滤器与属性值聚合弹窗 -->
    <a-modal v-model:open="addVisible" title="自定义添加对象到画布（对象过滤器与属性值聚合）" width="820" @ok="confirmAddObjects">
      <div class="filter-row">
        <a-input-search v-model:value="addFilter.keyword" placeholder="关键词搜索" style="width: 200px" size="small" @search="searchCandidates" />
        <a-input v-model:value="addFilter.propKey" placeholder="属性名(如 status)" style="width: 140px" size="small" />
        <a-input v-model:value="addFilter.propVal" placeholder="属性值" style="width: 140px" size="small" />
        <a-button size="small" type="primary" @click="searchCandidates">过滤</a-button>
      </div>
      <a-row :gutter="12">
        <a-col :span="15">
          <a-table
            :dataSource="candidateNodes"
            :columns="[{ title: '类型', dataIndex: 'typeName', width: 90 }, { title: '主键', dataIndex: 'pkValue', width: 120 }, { title: '标题', dataIndex: 'title' }]"
            rowKey="nodeKey"
            size="small"
            :pagination="{ pageSize: 7 }"
            :row-selection="{ selectedRowKeys: addSelectedKeys, onChange: (k: any) => addSelectedKeys = k }"
          />
        </a-col>
        <a-col :span="9">
          <div class="sub-hd">相同属性值聚合统计 (点击过滤)</div>
          <div class="agg-box">
            <div v-for="(a, i) in candidateAggs" :key="i" class="rank-row" @click="addFilter.propKey = a.propKey; addFilter.propVal = a.propValue; searchCandidates()">
              <span class="ellipsis">{{ a.propKey }}={{ a.propValue }}</span>
              <a-tag color="blue">{{ a.count }}</a-tag>
            </div>
          </div>
        </a-col>
      </a-row>
    </a-modal>

    <!-- 批量修改实体样式弹窗 -->
    <a-modal v-model:open="styleVisible" title="批量修改选中实体样式" @ok="applyBatchStyle">
      <a-form layout="vertical">
        <a-form-item label="实体颜色"><input type="color" v-model="styleForm.color" /></a-form-item>
        <a-form-item label="节点大小 (半径 px)"><a-slider v-model:value="styleForm.size" :min="14" :max="42" /></a-form-item>
        <a-form-item label="图标徽标文字 (2字以内)"><a-input v-model:value="styleForm.iconLabel" placeholder="如 VIP" /></a-form-item>
        <a-form-item label="批量标题前缀 (可选)"><a-input v-model:value="styleForm.titlePrefix" placeholder="如 [重点]" /></a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onBeforeUnmount } from 'vue'
import { message } from 'ant-design-vue'
import http from '../api/http'

const ontologies = ref<any[]>([])
const currentOntId = ref<number>()

const nodes = ref<any[]>([])
const edges = ref<any[]>([])
const selectedNodeIds = ref<Set<string>>(new Set())
const selectedEdgeIds = ref<Set<string>>(new Set())
const activeNode = ref<any>(null)
const activeNeighbors = ref<any>(null)

const currentLayout = ref('force')
const leftTab = ref('stats')
const rankDim = ref<'object' | 'link' | 'prop'>('object')
const rankKeyword = ref('')
const canvasSearch = ref('')
const algoResult = ref<any>(null)

// Undo / Redo 历史栈
const history = ref<string[]>([])
const historyIdx = ref(-1)

// 视野与交互状态
const canvasWrapper = ref<HTMLElement | null>(null)
const view = reactive({ tx: 80, ty: 60, scale: 1 })
const boxSelectMode = ref(false)
const boxRect = ref<any>(null)
let dragMode: 'none' | 'pan' | 'node' | 'box' = 'none'
let dragStart = { x: 0, y: 0, tx: 0, ty: 0 }
let draggingNode: any = null

// 时间轴状态
const showTimeline = ref(true)
const tlWindowRange = ref<[number, number]>([0, 100])
const tlPlaying = ref(false)
let tlTimer: any = null
const tlStyle = reactive({ shape: 'circle', color: '#0F4C81', field: 'title' })

// 弹窗状态
const addVisible = ref(false)
const addFilter = reactive({ keyword: '', propKey: '', propVal: '' })
const candidateNodes = ref<any[]>([])
const candidateAggs = ref<any[]>([])
const addSelectedKeys = ref<string[]>([])

const styleVisible = ref(false)
const styleForm = reactive({ color: '#0F4C81', size: 24, iconLabel: '', titlePrefix: '' })

const PALETTE = ['#0F4C81', '#0D9488', '#D97706', '#7C3AED', '#DC2626', '#2563EB', '#059669', '#DB2777']

const layoutLabel = (k: string) => ({ force: '力学', hierarchy: '层次', grid: '网络', cluster: '聚类', circular: '环形', radial: '辐射' }[k] || k)

function pushHistory() {
  const snap = JSON.stringify({ nodes: nodes.value, edges: edges.value, layout: currentLayout.value })
  history.value = history.value.slice(0, historyIdx.value + 1)
  history.value.push(snap)
  if (history.value.length > 30) history.value.shift()
  historyIdx.value = history.value.length - 1
}

function undo() {
  if (historyIdx.value <= 0) return
  historyIdx.value--
  const snap = JSON.parse(history.value[historyIdx.value])
  nodes.value = snap.nodes
  edges.value = snap.edges
  currentLayout.value = snap.layout
}

function redo() {
  if (historyIdx.value >= history.value.length - 1) return
  historyIdx.value++
  const snap = JSON.parse(history.value[historyIdx.value])
  nodes.value = snap.nodes
  edges.value = snap.edges
  currentLayout.value = snap.layout
}

// 时间轴计算
const timedNodes = computed(() => {
  const list = nodes.value
    .map(n => ({ ...n, ts: n.eventTime ? Date.parse(n.eventTime) : NaN }))
    .filter(n => !Number.isNaN(n.ts))
  if (list.length === 0) return []
  const minTs = Math.min(...list.map(x => x.ts))
  const maxTs = Math.max(...list.map(x => x.ts))
  const span = Math.max(1, maxTs - minTs)
  return list.map(x => ({ ...x, pct: list.length === 1 ? 50 : Math.round(((x.ts - minTs) / span) * 90 + 5) }))
})

const inTimeWindowSet = computed(() => {
  if (!showTimeline.value || (tlWindowRange.value[0] === 0 && tlWindowRange.value[1] === 100)) return null
  return new Set(timedNodes.value.filter(t => t.pct >= tlWindowRange.value[0] && t.pct <= tlWindowRange.value[1]).map(t => t.nodeKey))
})

const visibleNodes = computed(() => nodes.value)
const visibleEdges = computed(() => {
  const map = new Set(nodes.value.map(n => n.nodeKey))
  return edges.value.filter(e => map.has(e.source) && map.has(e.target))
})

function isNodeHighlighted(n: any) {
  if (canvasSearch.value) {
    const kw = canvasSearch.value.toLowerCase()
    const hit = (n.title + ' ' + n.pkValue + ' ' + JSON.stringify(n.props)).toLowerCase().includes(kw)
    if (!hit) return false
  }
  if (inTimeWindowSet.value && n.eventTime) {
    return inTimeWindowSet.value.has(n.nodeKey)
  }
  return true
}

const objectTypeStats = computed(() => {
  const m = new Map<string, { name: string; color: string; count: number }>()
  for (const n of nodes.value) {
    const cur = m.get(n.typeName) || { name: n.typeName, color: n.color, count: 0 }
    cur.count++
    m.set(n.typeName, cur)
  }
  return [...m.values()].sort((a, b) => b.count - a.count)
})

const linkTypeStats = computed(() => {
  const m = new Map<string, { name: string; count: number }>()
  for (const e of edges.value) {
    const cur = m.get(e.linkTypeName) || { name: e.linkTypeName, count: 0 }
    cur.count++
    m.set(e.linkTypeName, cur)
  }
  return [...m.values()].sort((a, b) => b.count - a.count)
})

const filteredRanking = computed(() => {
  const kw = rankKeyword.value.toLowerCase()
  let arr: any[] = []
  if (rankDim.value === 'object') {
    arr = objectTypeStats.value.map(x => ({ key: 'o-' + x.name, dim: 'object', label: x.name, count: x.count }))
  } else if (rankDim.value === 'link') {
    arr = linkTypeStats.value.map(x => ({ key: 'l-' + x.name, dim: 'link', label: x.name, count: x.count }))
  } else {
    const m = new Map<string, { key: string; propKey: string; propVal: string; count: number }>()
    for (const n of nodes.value) {
      for (const [k, v] of Object.entries(n.props || {})) {
        if (v === null || v === undefined || String(v) === '') continue
        const key = `${k}=${v}`
        const cur = m.get(key) || { key, propKey: k, propVal: String(v), count: 0 }
        cur.count++
        m.set(key, cur)
      }
    }
    arr = [...m.values()].sort((a, b) => b.count - a.count).slice(0, 30)
      .map(x => ({ key: x.key, dim: 'prop', label: x.key, propKey: x.propKey, propVal: x.propVal, count: x.count }))
  }
  return arr.filter(x => !kw || x.label.toLowerCase().includes(kw))
})

function nodePos(id: string) {
  const n = nodes.value.find(x => x.nodeKey === id)
  return n ? { x: n.x, y: n.y } : { x: 0, y: 0 }
}
function nodeTitle(id: string) {
  return nodes.value.find(x => x.nodeKey === id)?.title || id
}

async function init() {
  const res = await http.get('/ontology/ontologies')
  ontologies.value = res || []
  if (ontologies.value.length > 0) {
    currentOntId.value = ontologies.value[0].id
    await loadInitial()
  }
}

async function loadInitial() {
  if (!currentOntId.value) return
  const res = await http.get(`/graph/${currentOntId.value}/init`, { params: { limit: 60 } })
  const d = res || { nodes: [], edges: [] }
  nodes.value = (d.nodes || []).map((n: any) => ({ ...n, x: 0, y: 0, size: 22 }))
  edges.value = d.edges || []
  selectedNodeIds.value = new Set()
  selectedEdgeIds.value = new Set()
  activeNode.value = null
  algoResult.value = null
  applyLayout('force', false)
  history.value = []
  historyIdx.value = -1
  pushHistory()
}

// 6 种布局计算
function applyLayout(type: string, recordHistory = true) {
  currentLayout.value = type
  const list = nodes.value
  const n = list.length
  if (n === 0) return
  const cx = 360, cy = 240

  if (type === 'circular') {
    const r = Math.max(120, n * 16)
    list.forEach((node, i) => {
      const angle = (2 * Math.PI * i) / n
      node.x = cx + r * Math.cos(angle)
      node.y = cy + r * Math.sin(angle)
    })
  } else if (type === 'grid') {
    const cols = Math.max(2, Math.ceil(Math.sqrt(n)))
    list.forEach((node, i) => {
      node.x = 120 + (i % cols) * 140
      node.y = 80 + Math.floor(i / cols) * 115
    })
  } else if (type === 'hierarchy') {
    const groups = new Map<string, any[]>()
    list.forEach(node => {
      const arr = groups.get(node.typeName) || []
      arr.push(node)
      groups.set(node.typeName, arr)
    })
    let row = 0
    groups.forEach(arr => {
      arr.forEach((node, idx) => {
        node.x = 120 + idx * 140
        node.y = 80 + row * 130
      })
      row++
    })
  } else if (type === 'cluster') {
    const groups = new Map<string, any[]>()
    list.forEach(node => {
      const gKey = String(node.clusterGroup || node.typeName)
      const arr = groups.get(gKey) || []
      arr.push(node)
      groups.set(gKey, arr)
    })
    const gList = [...groups.values()]
    gList.forEach((arr, gi) => {
      const gx = 180 + (gi % 3) * 260
      const gy = 140 + Math.floor(gi / 3) * 220
      arr.forEach((node, i) => {
        const a = (2 * Math.PI * i) / Math.max(1, arr.length)
        node.x = gx + 65 * Math.cos(a)
        node.y = gy + 65 * Math.sin(a)
      })
    })
  } else if (type === 'radial') {
    const center = activeNode.value || list[0]
    center.x = cx
    center.y = cy
    const others = list.filter(x => x.nodeKey !== center.nodeKey)
    others.forEach((node, i) => {
      const a = (2 * Math.PI * i) / Math.max(1, others.length)
      const r = 150 + (i % 2) * 70
      node.x = cx + r * Math.cos(a)
      node.y = cy + r * Math.sin(a)
    })
  } else {
    // force 力学迭代布局
    list.forEach((node, i) => {
      const a = (2 * Math.PI * i) / n
      node.x = cx + 160 * Math.cos(a)
      node.y = cy + 140 * Math.sin(a)
    })
    for (let iter = 0; iter < 50; iter++) {
      for (let i = 0; i < n; i++) {
        for (let j = i + 1; j < n; j++) {
          const dx = list[j].x - list[i].x || 0.1
          const dy = list[j].y - list[i].y || 0.1
          const d = Math.max(30, Math.hypot(dx, dy))
          const rep = 2200 / (d * d)
          list[i].x -= (dx / d) * rep
          list[i].y -= (dy / d) * rep
          list[j].x += (dx / d) * rep
          list[j].y += (dy / d) * rep
        }
      }
      for (const e of visibleEdges.value) {
        const s = list.find(x => x.nodeKey === e.source)
        const t = list.find(x => x.nodeKey === e.target)
        if (!s || !t) continue
        const dx = t.x - s.x
        const dy = t.y - s.y
        const d = Math.max(1, Math.hypot(dx, dy))
        const pull = (d - 135) * 0.05
        s.x += (dx / d) * pull
        s.y += (dy / d) * pull
        t.x -= (dx / d) * pull
        t.y -= (dy / d) * pull
      }
    }
  }
  if (recordHistory) pushHistory()
}

// 6 种扩线
async function expandSelected(mode: string) {
  const seeds = [...selectedNodeIds.value].map(Number).filter(x => !Number.isNaN(x))
  if (seeds.length === 0) {
    message.warning('请先在画布中选中至少一个实体节点')
    return
  }
  const res = await http.post(`/graph/${currentOntId.value}/expand`, { seedNodeIds: seeds, mode })
  mergeSubgraph(res)
}

async function expandByProp(propKey: string, propValue: string) {
  if (!activeNode.value) return
  const res = await http.post(`/graph/${currentOntId.value}/expand`, {
    seedNodeIds: [activeNode.value.id],
    mode: 'SAME_PROPERTY',
    propKey,
    propValue
  })
  mergeSubgraph(res)
}

function mergeSubgraph(sub: { nodes: any[]; edges: any[] }) {
  const existingNodes = new Set(nodes.value.map(n => n.nodeKey))
  const existingEdges = new Set(edges.value.map(e => e.id))
  let addedN = 0, addedE = 0
  for (const n of sub.nodes || []) {
    if (!existingNodes.has(n.nodeKey)) {
      nodes.value.push({ ...n, x: 350 + Math.random() * 140 - 70, y: 240 + Math.random() * 140 - 70, size: 22 })
      existingNodes.add(n.nodeKey)
      addedN++
    }
  }
  for (const e of sub.edges || []) {
    if (!existingEdges.has(e.id)) {
      edges.value.push(e)
      existingEdges.add(e.id)
      addedE++
    }
  }
  message.success(`扩线完成：新增 ${addedN} 个对象，${addedE} 条关系`)
  if (addedN > 0 || addedE > 0) {
    applyLayout(currentLayout.value, true)
  }
}

// 5 大算法模型
async function runAlgo(algorithm: string) {
  if (nodes.value.length === 0) return
  const res = await http.post('/graph/algorithm', {
    algorithm,
    nodes: nodes.value.map(n => ({ id: n.nodeKey })),
    edges: visibleEdges.value.map(e => ({ source: e.source, target: e.target }))
  })
  algoResult.value = res
  leftTab.value = 'algo'
  // 社区/连通分量着色，中心度映射节点大小
  if (algoResult.value.nodeGroups) {
    nodes.value.forEach(n => {
      const gid = algoResult.value.nodeGroups[n.nodeKey] || 1
      n.clusterGroup = gid
      n.displayColor = PALETTE[(gid - 1) % PALETTE.length]
    })
  } else if (algoResult.value.nodeScores) {
    const vals = Object.values<number>(algoResult.value.nodeScores)
    const maxV = Math.max(0.001, ...vals)
    nodes.value.forEach(n => {
      const s = algoResult.value.nodeScores[n.nodeKey] || 0
      n.size = Math.round(18 + (s / maxV) * 18)
    })
  }
  pushHistory()
  message.success(algoResult.value.summary)
}

// 7 种选中方式
function handleSelectMode(key: string) {
  if (key === 'box') {
    boxSelectMode.value = !boxSelectMode.value
    return
  }
  if (key === 'all') {
    selectedNodeIds.value = new Set(nodes.value.map(n => n.nodeKey))
    selectedEdgeIds.value = new Set(edges.value.map(e => e.id))
  } else if (key === 'invert') {
    selectedNodeIds.value = new Set(nodes.value.filter(n => !selectedNodeIds.value.has(n.nodeKey)).map(n => n.nodeKey))
  } else if (key === 'leaves') {
    const deg = new Map<string, number>()
    visibleEdges.value.forEach(e => {
      deg.set(e.source, (deg.get(e.source) || 0) + 1)
      deg.set(e.target, (deg.get(e.target) || 0) + 1)
    })
    selectedNodeIds.value = new Set(nodes.value.filter(n => (deg.get(n.nodeKey) || 0) <= 1).map(n => n.nodeKey))
  } else if (key === 'rel-edges') {
    selectedEdgeIds.value = new Set(visibleEdges.value.filter(e => selectedNodeIds.value.has(e.source) || selectedNodeIds.value.has(e.target)).map(e => e.id))
  } else if (key === 'rel-nodes') {
    const next = new Set<string>()
    visibleEdges.value.forEach(e => {
      if (selectedEdgeIds.value.has(e.id)) { next.add(e.source); next.add(e.target) }
    })
    selectedNodeIds.value = next
  } else if (key === 'neighbors') {
    const next = new Set<string>(selectedNodeIds.value)
    visibleEdges.value.forEach(e => {
      if (selectedNodeIds.value.has(e.source)) next.add(e.target)
      if (selectedNodeIds.value.has(e.target)) next.add(e.source)
    })
    selectedNodeIds.value = next
  }
}

function selectByObjectType(typeName: string) {
  selectedNodeIds.value = new Set(nodes.value.filter(n => n.typeName === typeName).map(n => n.nodeKey))
}
function selectByLinkType(linkName: string) {
  selectedEdgeIds.value = new Set(edges.value.filter(e => e.linkTypeName === linkName).map(e => e.id))
}
function selectNodeList(ids: string[]) {
  selectedNodeIds.value = new Set(ids)
}
function selectByRankItem(item: any) {
  if (item.dim === 'object') selectByObjectType(item.label)
  else if (item.dim === 'link') selectByLinkType(item.label)
  else {
    selectedNodeIds.value = new Set(nodes.value.filter(n => String(n.props?.[item.propKey]) === item.propVal).map(n => n.nodeKey))
  }
}

async function selectNode(n: any, ev: MouseEvent) {
  if (ev.ctrlKey || ev.metaKey) {
    const s = new Set(selectedNodeIds.value)
    if (s.has(n.nodeKey)) s.delete(n.nodeKey)
    else s.add(n.nodeKey)
    selectedNodeIds.value = s
  } else {
    selectedNodeIds.value = new Set([n.nodeKey])
    selectedEdgeIds.value = new Set()
  }
  activeNode.value = n
  const res = await http.get(`/graph/${currentOntId.value}/node/${n.id}/neighbors`)
  activeNeighbors.value = res
}

function selectEdge(e: any, ev: MouseEvent) {
  const s = ev.ctrlKey ? new Set(selectedEdgeIds.value) : new Set<string>()
  s.add(e.id)
  selectedEdgeIds.value = s
}

function focusNode(nodeKey: string) {
  const n = nodes.value.find(x => x.nodeKey === nodeKey)
  if (!n || !canvasWrapper.value) return
  const rect = canvasWrapper.value.getBoundingClientRect()
  view.scale = 1.25
  view.tx = rect.width / 2 - n.x * view.scale
  view.ty = rect.height / 2 - n.y * view.scale
  selectedNodeIds.value = new Set([n.nodeKey])
  activeNode.value = n
}

function focusByKeyword() {
  if (!canvasSearch.value) return
  const kw = canvasSearch.value.toLowerCase()
  const found = nodes.value.find(n => (n.title + ' ' + n.pkValue).toLowerCase().includes(kw))
  if (found) focusNode(found.nodeKey)
  else message.info('画布中未匹配到该关键字节点')
}

function resetView() {
  view.tx = 80
  view.ty = 60
  view.scale = 1
}

// 鼠标缩放、拖拽、圈选
function onWheel(ev: WheelEvent) {
  const factor = ev.deltaY < 0 ? 1.1 : 0.9
  view.scale = Math.max(0.3, Math.min(3.0, view.scale * factor))
}

function onNodeMouseDown(n: any, ev: MouseEvent) {
  dragMode = 'node'
  draggingNode = n
  dragStart = { x: ev.clientX, y: ev.clientY, tx: n.x, ty: n.y }
}

function onCanvasMouseDown(ev: MouseEvent) {
  if (!canvasWrapper.value) return
  const rect = canvasWrapper.value.getBoundingClientRect()
  if (boxSelectMode.value) {
    dragMode = 'box'
    dragStart = { x: ev.clientX - rect.left, y: ev.clientY - rect.top, tx: 0, ty: 0 }
    boxRect.value = { x: dragStart.x, y: dragStart.y, w: 0, h: 0 }
  } else {
    dragMode = 'pan'
    dragStart = { x: ev.clientX, y: ev.clientY, tx: view.tx, ty: view.ty }
  }
}

function onCanvasMouseMove(ev: MouseEvent) {
  if (dragMode === 'pan') {
    view.tx = dragStart.tx + (ev.clientX - dragStart.x)
    view.ty = dragStart.ty + (ev.clientY - dragStart.y)
  } else if (dragMode === 'node' && draggingNode) {
    draggingNode.x = dragStart.tx + (ev.clientX - dragStart.x) / view.scale
    draggingNode.y = dragStart.ty + (ev.clientY - dragStart.y) / view.scale
  } else if (dragMode === 'box' && canvasWrapper.value) {
    const rect = canvasWrapper.value.getBoundingClientRect()
    const cx = ev.clientX - rect.left
    const cy = ev.clientY - rect.top
    boxRect.value = {
      x: Math.min(dragStart.x, cx),
      y: Math.min(dragStart.y, cy),
      w: Math.abs(cx - dragStart.x),
      h: Math.abs(cy - dragStart.y)
    }
  }
}

function onCanvasMouseUp() {
  if (dragMode === 'node' && draggingNode) {
    pushHistory()
  } else if (dragMode === 'box' && boxRect.value) {
    const b = boxRect.value
    const next = new Set<string>()
    for (const n of nodes.value) {
      const sx = n.x * view.scale + view.tx
      const sy = n.y * view.scale + view.ty
      if (sx >= b.x && sx <= b.x + b.w && sy >= b.y && sy <= b.y + b.h) {
        next.add(n.nodeKey)
      }
    }
    selectedNodeIds.value = next
    boxRect.value = null
  }
  dragMode = 'none'
  draggingNode = null
}

// 时间轴播放与鼠标拖拽滑动窗口
function togglePlay() {
  if (tlPlaying.value) {
    clearInterval(tlTimer)
    tlPlaying.value = false
    return
  }
  tlPlaying.value = true
  let cursor = 0
  tlWindowRange.value = [0, 25]
  tlTimer = setInterval(() => {
    cursor += 5
    if (cursor > 75) cursor = 0
    tlWindowRange.value = [cursor, cursor + 25]
  }, 600)
}

function startDragWindow(ev: MouseEvent) {
  const track = (ev.currentTarget as HTMLElement).parentElement
  if (!track) return
  const width = track.getBoundingClientRect().width
  const startX = ev.clientX
  const [s0, s1] = tlWindowRange.value
  const span = s1 - s0
  const onMove = (me: MouseEvent) => {
    const deltaPct = Math.round(((me.clientX - startX) / width) * 100)
    const ns0 = Math.max(0, Math.min(100 - span, s0 + deltaPct))
    tlWindowRange.value = [ns0, ns0 + span]
  }
  const onUp = () => {
    window.removeEventListener('mousemove', onMove)
    window.removeEventListener('mouseup', onUp)
  }
  window.addEventListener('mousemove', onMove)
  window.addEventListener('mouseup', onUp)
}

// 添加对象弹窗
async function openAddModal() {
  addVisible.value = true
  await searchCandidates()
}

async function searchCandidates() {
  const res = await http.get(`/graph/${currentOntId.value}/search-objects`, { params: addFilter })
  candidateNodes.value = res?.nodes || []
  candidateAggs.value = res?.valueAggregations || []
}

function confirmAddObjects() {
  const picked = candidateNodes.value.filter(n => addSelectedKeys.value.includes(n.nodeKey))
  mergeSubgraph({ nodes: picked, edges: [] })
  addSelectedKeys.value = []
  addVisible.value = false
}

// 批量改样式
function openStyleModal() {
  styleVisible.value = true
}
function applyBatchStyle() {
  nodes.value.forEach(n => {
    if (selectedNodeIds.value.has(n.nodeKey)) {
      n.displayColor = styleForm.color
      n.color = styleForm.color
      n.size = styleForm.size
      if (styleForm.iconLabel) n.iconLabel = styleForm.iconLabel
      if (styleForm.titlePrefix && !n.title.startsWith(styleForm.titlePrefix)) {
        n.title = styleForm.titlePrefix + n.title
      }
    }
  })
  pushHistory()
  styleVisible.value = false
  message.success('已批量更新选中实体样式')
}

onMounted(init)
onBeforeUnmount(() => { if (tlTimer) clearInterval(tlTimer) })
</script>

<style scoped>
.graph-page { display: flex; flex-direction: column; height: calc(100vh - 108px); gap: 8px; }
.toolbar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 6px; background: #fff; padding: 8px 12px; border: 1px solid #E2E8F0; border-radius: 8px; }
.tb-group { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.main-area { display: flex; flex: 1; gap: 8px; min-height: 0; }
.left-panel { width: 235px; background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 6px 10px; overflow-y: auto; }
.right-panel { width: 270px; background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 10px 12px; overflow-y: auto; }
.canvas-panel { flex: 1; background: #F8FAFC; border: 1px solid #E2E8F0; border-radius: 8px; position: relative; overflow: hidden; user-select: none; }
.canvas-hud { position: absolute; top: 8px; left: 12px; z-index: 5; background: rgba(255,255,255,0.9); padding: 2px 10px; border-radius: 6px; border: 1px solid #E2E8F0; font-size: 12px; display: flex; align-items: center; gap: 10px; }
.graph-svg { cursor: grab; }
.node-group { cursor: pointer; }
.edge-group { cursor: pointer; }
.edge-label { font-size: 10px; fill: #64748B; pointer-events: none; }
.stat-summary { display: flex; justify-content: space-between; background: #F8FAFC; padding: 8px; border-radius: 6px; font-size: 12px; margin-bottom: 10px; }
.sub-hd { font-size: 12px; font-weight: 600; color: #334155; margin-bottom: 6px; }
.rank-row { display: flex; justify-content: space-between; align-items: center; padding: 5px 6px; border-radius: 4px; cursor: pointer; font-size: 12px; }
.rank-row:hover { background: #EFF6FF; }
.rank-list { max-height: 360px; overflow-y: auto; }
.dot { display: inline-block; width: 8px; height: 8px; border-radius: 50%; margin-right: 6px; }
.ellipsis { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 145px; }
.panel-hd { display: flex; justify-content: space-between; align-items: center; font-weight: 600; font-size: 13px; border-bottom: 1px solid #E2E8F0; padding-bottom: 8px; margin-bottom: 8px; }
.detail-title { display: flex; align-items: center; margin-bottom: 8px; }
.prop-item { display: flex; justify-content: space-between; align-items: center; padding: 4px 0; border-bottom: 1px dashed #E2E8F0; font-size: 12px; }
.nb-item { padding: 5px 6px; border-radius: 4px; cursor: pointer; font-size: 12px; }
.nb-item:hover { background: #EFF6FF; }
.muted { color: #64748B; font-size: 12px; }
.timeline-panel { height: 112px; background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 8px 14px; display: flex; flex-direction: column; gap: 6px; }
.tl-bar { display: flex; justify-content: space-between; align-items: center; font-size: 12px; }
.tl-track { flex: 1; position: relative; background: #F8FAFC; border: 1px solid #E2E8F0; border-radius: 6px; overflow: hidden; }
.tl-window-box { position: absolute; top: 0; bottom: 0; background: rgba(15, 76, 129, 0.12); border-left: 2px solid #0F4C81; border-right: 2px solid #0F4C81; cursor: ew-resize; }
.tl-item { position: absolute; top: 10px; transform: translateX(-50%); display: flex; flex-direction: column; align-items: center; cursor: pointer; }
.tl-shape { width: 12px; height: 12px; display: inline-block; }
.shape-circle { border-radius: 50%; }
.shape-rect { border-radius: 2px; }
.shape-dot { width: 7px; height: 7px; border-radius: 50%; }
.shape-diamond { transform: rotate(45deg); }
.shape-triangle { width: 0; height: 0; background: transparent !important; border-left: 6px solid transparent !important; border-right: 6px solid transparent !important; border-bottom: 12px solid; }
.shape-arrow { clip-path: polygon(0 25%, 60% 25%, 60% 0, 100% 50%, 60% 100%, 60% 75%, 0 75%); }
.tl-text { font-size: 10px; color: #334155; margin-top: 2px; white-space: nowrap; }
.filter-row { display: flex; gap: 8px; margin-bottom: 10px; }
.agg-box { max-height: 280px; overflow-y: auto; border: 1px solid #E2E8F0; border-radius: 6px; padding: 6px; }
</style>
