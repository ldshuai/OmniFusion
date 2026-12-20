<template>
  <div class="gis3d-page">
    <!-- 顶部全功能态势控制栏 -->
    <div class="top-bar">
      <div class="tb-left">
        <a-select v-model:value="currentOntId" style="width: 195px" size="small" placeholder="选择工作空间" @change="loadAllForOntology">
          <a-select-option v-for="o in ontologies" :key="o.id" :value="o.id">{{ o.name }}</a-select-option>
        </a-select>

        <!-- 3.1 (1) 底图切换 -->
        <a-radio-group v-model:value="baseMapType" size="small" button-style="solid" @change="switchBaseMap">
          <a-radio-button value="vector">基础图</a-radio-button>
          <a-radio-button value="satellite">卫星图</a-radio-button>
        </a-radio-group>

        <!-- 3.1 (2) 二三维一键切换 -->
        <a-radio-group v-model:value="sceneMode" size="small" button-style="solid" @change="switchSceneMode">
          <a-radio-button value="3D">3D</a-radio-button>
          <a-radio-button value="2D">2D</a-radio-button>
          <a-radio-button value="2.5D">2.5D</a-radio-button>
        </a-radio-group>

        <!-- 3.1 (5) 实体图标显隐 -->
        <a-button size="small" @click="toggleAllIcons">{{ allIconsVisible ? '隐藏图标' : '显示图标' }}</a-button>

        <!-- 3.3 轨迹热力图 & 时空回放开关 -->
        <a-button size="small" :type="heatmapVisible ? 'primary' : 'default'" @click="toggleHeatmap">轨迹热力图</a-button>
        <a-button size="small" :type="showTimeline ? 'primary' : 'default'" @click="toggleTimeline">时空轨迹分析</a-button>

        <!-- 3.4 多级嵌套布尔查询 -->
        <a-button size="small" @click="queryModalVisible = true">多维逻辑查询</a-button>

        <!-- 3.7 (4) 6种图形绘制 & 标绘 -->
        <a-dropdown>
          <a-button size="small" :type="drawMode ? 'primary' : 'default'">
            {{ drawMode ? `绘制中: ${drawMode}` : '标绘与图形 ▾' }}
          </a-button>
          <template #overlay>
            <a-menu @click="({ key }: any) => startDraw(key)">
              <a-menu-item key="POLYGON">绘制多边形 (区域/围栏)</a-menu-item>
              <a-menu-item key="LASSO">绘制套索 (自由手绘闭合)</a-menu-item>
              <a-menu-item key="RECTANGLE">绘制矩形 (两点对角)</a-menu-item>
              <a-menu-item key="CIRCLE">绘制圆形 (圆心+半径点)</a-menu-item>
              <a-menu-item key="POLYLINE">绘制直线/航线</a-menu-item>
              <a-menu-item key="POINT">绘制点位标记</a-menu-item>
              <a-menu-divider />
              <a-menu-item key="CANCEL">取消当前绘制</a-menu-item>
            </a-menu>
          </template>
        </a-dropdown>

        <!-- 3.7 (3) 空间测量工具 -->
        <a-dropdown>
          <a-button size="small" :type="measureMode ? 'primary' : 'default'">
            {{ measureMode ? `测量: ${measureMode}` : '空间测量 ▾' }}
          </a-button>
          <template #overlay>
            <a-menu @click="({ key }: any) => startMeasure(key)">
              <a-menu-item key="DISTANCE">空间距离测量 (多点折线)</a-menu-item>
              <a-menu-item key="AREA">空间面积测量 (多边形)</a-menu-item>
              <a-menu-item key="TRIANGLE">三维三角测量 (水平/高差/斜距)</a-menu-item>
              <a-menu-divider />
              <a-menu-item key="CLEAR">清除测量结果</a-menu-item>
            </a-menu>
          </template>
        </a-dropdown>

        <a-button size="small" type="primary" style="background:#0D9488;border-color:#0D9488" :loading="simulating" @click="simulateStep">实时推进</a-button>
      </div>

      <!-- 3.4 (2) 态势统计 -->
      <div class="tb-stats">
        <span>总量: <strong class="tabular-nums">{{ stats.totalObjects }}</strong></span>
        <span>命中: <strong class="tabular-nums" style="color:#0F4C81">{{ stats.matchedObjects }}</strong></span>
        <span>告警: <strong class="tabular-nums" style="color:#DC2626">{{ stats.openAlerts }}</strong></span>
      </div>
    </div>

    <!-- 主工作区 -->
    <div class="map-workspace">
      <!-- 左侧多Tab管控面板：图层/标绘/关注分组/自定义专题 -->
      <div class="layer-panel">
        <a-tabs v-model:activeKey="leftTab" size="small" centered>
          <!-- Tab 1: 图层与图标 -->
          <a-tab-pane key="layers" tab="图层">
            <div class="sec-label">底图透明度 ({{ Math.round(baseAlpha * 100) }}%)</div>
            <a-slider v-model:value="baseAlpha" :min="0.2" :max="1" :step="0.05" @change="applyBaseAlpha" />

            <div class="sec-label">本体对象图层 ({{ objectTypes.length }})</div>
            <div v-for="ot in objectTypes" :key="ot.id" class="layer-item">
              <div class="layer-row">
                <a-checkbox v-model:checked="layerState[ot.api_name].visible" @change="rebuildEntities">
                  <span class="dot" :style="{ background: layerState[ot.api_name].color }"></span>
                  <span>{{ ot.display_name }}</span>
                </a-checkbox>
                <a-tag size="small">{{ ot.geoCount || 0 }}</a-tag>
              </div>
              <div class="icon-ctrl" v-if="ot.geoCount > 0">
                <a-select v-model:value="layerState[ot.api_name].icon" size="small" style="width: 95px" @change="rebuildEntities">
                  <a-select-option value="ship">舰船</a-select-option>
                  <a-select-option value="plane">飞机</a-select-option>
                  <a-select-option value="anchor">港口</a-select-option>
                  <a-select-option value="alert">告警</a-select-option>
                  <a-select-option value="radar">雷达</a-select-option>
                  <a-select-option value="diamond">菱形</a-select-option>
                  <a-select-option value="dot">圆点</a-select-option>
                </a-select>
                <input type="color" v-model="layerState[ot.api_name].color" class="color-pick" @change="rebuildEntities" />
              </div>
            </div>

            <div class="sec-label" style="margin-top:8px">标绘围栏图层 ({{ drawings.length }})</div>
            <div v-for="d in drawings" :key="d.id" class="quick-item">
              <span class="ellipsis" @click="flyToDrawing(d)">{{ d.name }} ({{ d.drawing_kind }})</span>
              <a-popconfirm title="删除标绘？" @confirm="deleteDrawing(d.id)">
                <a-button type="link" danger size="small">删</a-button>
              </a-popconfirm>
            </div>
          </a-tab-pane>

          <!-- Tab 2: 3.7 (1) 关注目标自定义分组 -->
          <a-tab-pane key="groups" tab="关注">
            <div class="row-between" style="margin-bottom:8px">
              <span class="sec-label" style="margin:0">关注分组 ({{ watchGroups.length }})</span>
              <a-button size="small" type="primary" @click="openGroupModal(null)">+分组</a-button>
            </div>
            <div v-for="g in watchGroups" :key="g.id" class="layer-item">
              <div class="layer-row">
                <strong style="cursor:pointer" @click="focusWatchGroup(g)">
                  <span class="dot" :style="{ background: g.color }"></span>{{ g.name }}
                </strong>
                <a-space size="small">
                  <a-tag size="small">{{ (g.instanceIds || []).length }}</a-tag>
                  <a-button type="link" size="small" @click="openGroupModal(g)">编</a-button>
                  <a-popconfirm title="删除分组？" @confirm="deleteWatchGroup(g.id)">
                    <a-button type="link" danger size="small">删</a-button>
                  </a-popconfirm>
                </a-space>
              </div>
            </div>
            <div class="sec-label" style="margin-top:8px">全部上图目标 (点击定位)</div>
            <div class="entity-quick-list">
              <div v-for="e in entities" :key="e.id" class="quick-item" @click="flyToEntity(e)">
                <span class="dot" :style="{ background: layerState[e.type_api]?.color || e.color }"></span>
                <span class="ellipsis">{{ e.title }}</span>
              </div>
            </div>
          </a-tab-pane>

          <!-- Tab 3: 3.8 自定义专题情势 -->
          <a-tab-pane key="scenarios" tab="专题">
            <div style="display:flex;gap:4px;margin-bottom:6px">
              <a-input-search v-model:value="scenarioKw" placeholder="关键词检索专题" size="small" @search="loadScenarios" />
              <a-button size="small" type="primary" @click="openSaveScenario">保存</a-button>
            </div>
            <div style="margin-bottom:8px">
              <a-range-picker v-model:value="scenarioTimeRange" size="small" style="width:100%" value-format="YYYY-MM-DDTHH:mm:ssZ" @change="loadScenarios" />
            </div>
            <div v-for="s in scenarios" :key="s.id" class="layer-item">
              <div class="layer-row">
                <strong style="cursor:pointer;color:#0F4C81" @click="applyScenario(s)">{{ s.name }}</strong>
                <a-popconfirm title="删除专题？" @confirm="deleteScenario(s.id)">
                  <a-button type="link" danger size="small">删</a-button>
                </a-popconfirm>
              </div>
              <div class="muted" style="margin-top:3px">{{ s.description || s.keywords }}</div>
              <div class="muted">{{ String(s.created_at || '').slice(0, 16) }}</div>
            </div>
          </a-tab-pane>
        </a-tabs>
      </div>

      <!-- 中央 CesiumJS 三维地球 -->
      <div class="cesium-wrap">
        <div ref="cesiumContainer" class="cesium-canvas"></div>
        <div class="hud-banner" v-if="drawMode || measureMode">
          <span v-if="drawMode">绘制模式 [{{ drawMode }}]：左键采点，右键完成（套索模式按住左键拖拽绘制）</span>
          <span v-if="measureMode">测量模式 [{{ measureMode }}]：左键采点，右键结束 · {{ measureText }}</span>
          <a-button size="small" type="link" style="color:#FDE047" @click="cancelInteractive">退出</a-button>
        </div>
        <div class="coord-hud" v-if="hoverCoord">
          经度 {{ hoverCoord.lng }}° · 纬度 {{ hoverCoord.lat }}°
        </div>
      </div>
    </div>

    <!-- 底部 3.3 目标时空分析面板（轨迹播放/回放 + ECharts 高度/速度时序趋势） -->
    <div class="timeline-dock" v-if="showTimeline">
      <div class="tl-controls">
        <a-space>
          <strong>目标时空轨迹与高度/速度分析</strong>
          <a-button size="small" type="primary" @click="togglePlayTrack">{{ trackPlaying ? '暂停' : '▶ 播放回放' }}</a-button>
          <a-select v-model:value="playSpeed" size="small" style="width: 78px">
            <a-select-option :value="1">1x</a-select-option>
            <a-select-option :value="3">3x</a-select-option>
            <a-select-option :value="8">8x</a-select-option>
          </a-select>
          <span class="muted">进度 {{ trackProgress }}% ({{ currentPlayTime }})</span>
          <a-slider v-model:value="trackProgress" :min="0" :max="100" style="width: 240px" @change="seekTrackProgress" />
        </a-space>
        <a-space>
          <a-select v-model:value="selectedTrackIds" mode="multiple" size="small" style="width: 210px" placeholder="筛选轨迹目标(默认全部)" max-tag-count="1" @change="loadTracks">
            <a-select-option v-for="e in entities" :key="e.id" :value="e.id">{{ e.title }}</a-select-option>
          </a-select>
          <a-radio-group v-model:value="trendMetric" size="small" @change="renderTrendChart">
            <a-radio-button value="speed">速度趋势</a-radio-button>
            <a-radio-button value="altitude">高度趋势</a-radio-button>
          </a-radio-group>
          <a-button size="small" @click="loadTracks">刷新轨迹</a-button>
        </a-space>
      </div>
      <div ref="trendChartRef" class="trend-chart"></div>
    </div>

    <!-- 3.5 共享目标全息档案抽屉 -->
    <a-drawer v-model:open="profileOpen" title="目标详情" :width="420">
      <a-descriptions v-if="profileInstanceId" :column="1" size="small" bordered>
        <a-descriptions-item label="实例 ID">{{ profileInstanceId }}</a-descriptions-item>
        <a-descriptions-item label="工作空间 ID">{{ currentOntId }}</a-descriptions-item>
      </a-descriptions>
    </a-drawer>

    <!-- 3.4 多级嵌套 AND/OR 布尔查询弹窗（可视化条件组 + JSON 双模式） -->
    <a-modal v-model:open="queryModalVisible" title="多级嵌套布尔逻辑查询 (AND / OR)" width="740" @ok="runMultiDimQuery" ok-text="执行查询">
      <div style="display:flex;gap:8px;margin-bottom:10px;align-items:center">
        <a-input v-model:value="queryKeyword" placeholder="关键词全文过滤（可选）" style="flex:1" />
        <a-radio-group v-model:value="queryEditMode" size="small" button-style="solid">
          <a-radio-button value="visual">可视化构建</a-radio-button>
          <a-radio-button value="json">JSON 编辑</a-radio-button>
        </a-radio-group>
      </div>

      <template v-if="queryEditMode === 'visual'">
        <div class="bool-group-box">
          <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:8px">
            <a-space>
              <span>顶层逻辑:</span>
              <a-radio-group v-model:value="visualFilter.logic" size="small" @change="syncVisualToJson">
                <a-radio-button value="AND">AND (且)</a-radio-button>
                <a-radio-button value="OR">OR (或)</a-radio-button>
              </a-radio-group>
            </a-space>
            <a-space>
              <a-button size="small" @click="addVisualCond">+ 条件</a-button>
              <a-button size="small" @click="addVisualSubGroup">+ 嵌套子组</a-button>
            </a-space>
          </div>
          <div v-for="(c, idx) in visualFilter.conditions" :key="idx" style="margin-bottom:6px">
            <div v-if="c.conditions" class="sub-group-box">
              <div style="display:flex;justify-content:space-between;margin-bottom:6px">
                <a-radio-group v-model:value="c.logic" size="small" @change="syncVisualToJson">
                  <a-radio-button value="AND">子组 AND</a-radio-button>
                  <a-radio-button value="OR">子组 OR</a-radio-button>
                </a-radio-group>
                <a-space>
                  <a-button size="small" @click="c.conditions.push({ field: 'speed', op: 'gte', value: '10' }); syncVisualToJson()">+ 子条件</a-button>
                  <a-button size="small" danger type="link" @click="visualFilter.conditions.splice(idx, 1); syncVisualToJson()">删子组</a-button>
                </a-space>
              </div>
              <div v-for="(sc, sIdx) in c.conditions" :key="sIdx" style="display:flex;gap:6px;margin-bottom:4px">
                <a-input v-model:value="sc.field" size="small" style="width:140px" placeholder="属性名(如 speed)" @change="syncVisualToJson" />
                <a-select v-model:value="sc.op" size="small" style="width:100px" @change="syncVisualToJson">
                  <a-select-option value="eq">=</a-select-option>
                  <a-select-option value="ne">!=</a-select-option>
                  <a-select-option value="contains">包含</a-select-option>
                  <a-select-option value="gte">&gt;=</a-select-option>
                  <a-select-option value="lte">&lt;=</a-select-option>
                </a-select>
                <a-input v-model:value="sc.value" size="small" style="flex:1" placeholder="值" @change="syncVisualToJson" />
                <a-button size="small" danger type="link" @click="c.conditions.splice(sIdx, 1); syncVisualToJson()">删</a-button>
              </div>
            </div>
            <div v-else style="display:flex;gap:6px">
              <a-input v-model:value="c.field" size="small" style="width:150px" placeholder="属性名(如 _type_api)" @change="syncVisualToJson" />
              <a-select v-model:value="c.op" size="small" style="width:105px" @change="syncVisualToJson">
                <a-select-option value="eq">=</a-select-option>
                <a-select-option value="ne">!=</a-select-option>
                <a-select-option value="contains">包含</a-select-option>
                <a-select-option value="gte">&gt;=</a-select-option>
                <a-select-option value="lte">&lt;=</a-select-option>
              </a-select>
              <a-input v-model:value="c.value" size="small" style="flex:1" placeholder="值" @change="syncVisualToJson" />
              <a-button size="small" danger type="link" @click="visualFilter.conditions.splice(idx, 1); syncVisualToJson()">删</a-button>
            </div>
          </div>
        </div>
      </template>
      <a-textarea v-else v-model:value="queryFilterJson" :rows="7" class="mono-input" />

      <div style="margin-top:8px;display:flex;justify-content:space-between;align-items:center">
        <span class="muted">当前统计：总量 {{ stats.totalObjects }} · 命中 {{ stats.matchedObjects }} · 告警 {{ stats.openAlerts }}</span>
        <a-button size="small" @click="resetQueryFilter">重置为全量</a-button>
      </div>
    </a-modal>

    <!-- 3.7 保存标绘或框选查询弹窗 -->
    <a-modal v-model:open="drawSaveVisible" title="图形绘制完成 — 保存标绘或空间查询" @ok="confirmSaveDrawing" ok-text="保存为标绘">
      <a-form layout="vertical">
        <a-form-item label="标绘名称"><a-input v-model:value="drawForm.name" /></a-form-item>
        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="标绘类型">
              <a-select v-model:value="drawForm.drawingKind">
                <a-select-option value="ZONE">区域 / 电子围栏</a-select-option>
                <a-select-option value="ROUTE">自定义航线</a-select-option>
                <a-select-option value="MARKER">点位标记</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="12"><a-form-item label="颜色"><input type="color" v-model="drawForm.color" /></a-form-item></a-col>
        </a-row>
        <a-button v-if="pendingGeoJson?.type === 'Polygon'" block style="margin-top:6px" @click="queryInsideDrawnShape">
          不保存，直接空间查询该图形框内目标
        </a-button>
      </a-form>
    </a-modal>

    <!-- 3.7 关注分组编辑弹窗 -->
    <a-modal v-model:open="groupModalVisible" title="关注目标分组管理" @ok="saveWatchGroup">
      <a-form layout="vertical">
        <a-form-item label="分组名称"><a-input v-model:value="groupForm.name" /></a-form-item>
        <a-form-item label="分组颜色"><input type="color" v-model="groupForm.color" /></a-form-item>
        <a-form-item label="选择关注目标">
          <a-select v-model:value="groupForm.instanceIds" mode="multiple" style="width:100%">
            <a-select-option v-for="e in entities" :key="e.id" :value="e.id">{{ e.title }} ({{ e.pk_value }})</a-select-option>
          </a-select>
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 3.8 保存自定义专题情势弹窗 -->
    <a-modal v-model:open="scenarioModalVisible" title="保存当前为自定义专题情势（含视角/实体画像/筛选条件）" @ok="confirmSaveScenario">
      <a-form layout="vertical">
        <a-form-item label="专题名称"><a-input v-model:value="scenarioForm.name" /></a-form-item>
        <a-form-item label="检索关键词 (逗号分隔)"><a-input v-model:value="scenarioForm.keywords" /></a-form-item>
        <a-form-item label="专题说明"><a-textarea v-model:value="scenarioForm.description" :rows="3" /></a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { useRoute } from 'vue-router'
import { message } from 'ant-design-vue'
import * as Cesium from 'cesium'
import 'cesium/Build/Cesium/Widgets/widgets.css'
import * as echarts from 'echarts'
import http from '../api/http'
// HolographicProfileDrawer retired in P01

Cesium.Ion.defaultAccessToken = ''

const route = useRoute()
const ontologies = ref<any[]>([])
const currentOntId = ref<number>()
const objectTypes = ref<any[]>([])
const entities = ref<any[]>([])
const drawings = ref<any[]>([])
const watchGroups = ref<any[]>([])
const scenarios = ref<any[]>([])
const stats = reactive({ totalObjects: 0, matchedObjects: 0, openAlerts: 0 })

const leftTab = ref('layers')
const baseMapType = ref<'vector' | 'satellite'>('satellite')
const sceneMode = ref<'3D' | '2D' | '2.5D'>('3D')
const baseAlpha = ref(1.0)
const allIconsVisible = ref(true)
const simulating = ref(false)
const layerState = reactive<Record<string, { visible: boolean; icon: string; color: string }>>({})
const hoverCoord = ref<{ lng: string; lat: string } | null>(null)

// 3.5 全息档案
const profileOpen = ref(false)
const profileInstanceId = ref<number>()

// 3.3 时空轨迹 & 热力图
const showTimeline = ref(false)
const heatmapVisible = ref(false)
const selectedTrackIds = ref<number[]>([])
const tracksData = ref<any[]>([])
const trackProgress = ref(100)
const trackPlaying = ref(false)
const playSpeed = ref(3)
const trendMetric = ref<'speed' | 'altitude'>('speed')
const trendChartRef = ref<HTMLElement | null>(null)
let trendChart: echarts.ECharts | null = null
let playTimer: any = null

// 3.4 嵌套布尔查询（可视化 + JSON 双向同步）
const queryModalVisible = ref(false)
const queryEditMode = ref<'visual' | 'json'>('visual')
const queryKeyword = ref('')
const visualFilter = reactive<any>({
  logic: 'OR',
  conditions: [
    { logic: 'AND', conditions: [{ field: '_type_api', op: 'eq', value: 'Vessel' }, { field: 'speed', op: 'gte', value: '10' }] },
    { field: '_type_api', op: 'eq', value: 'Aircraft' }
  ]
})
const queryFilterJson = ref(JSON.stringify(visualFilter, null, 2))
function syncVisualToJson() { queryFilterJson.value = JSON.stringify(visualFilter, null, 2) }
function addVisualCond() { visualFilter.conditions.push({ field: '_type_api', op: 'eq', value: '' }); syncVisualToJson() }
function addVisualSubGroup() { visualFilter.conditions.push({ logic: 'AND', conditions: [{ field: 'speed', op: 'gte', value: '10' }] }); syncVisualToJson() }

// 3.7 标绘与空间测量
const drawMode = ref<string>('')
const measureMode = ref<string>('')
const measureText = ref('')
const drawSaveVisible = ref(false)
const pendingGeoJson = ref<any>(null)
const drawForm = reactive({ name: '自定义标绘', drawingKind: 'ZONE', color: '#0F4C81' })
const groupModalVisible = ref(false)
const groupForm = reactive<any>({ id: null, name: '', color: '#0D9488', instanceIds: [] })

// 3.8 专题情势
const scenarioKw = ref('')
const scenarioTimeRange = ref<string[]>([])
const scenarioModalVisible = ref(false)
const scenarioForm = reactive({ name: '', keywords: '', description: '' })
let gisWs: WebSocket | null = null

const cesiumContainer = ref<HTMLElement | null>(null)
let viewer: Cesium.Viewer | null = null
let baseLayer: Cesium.ImageryLayer | null = null
let heatmapLayer: Cesium.ImageryLayer | null = null
const entityMap = new Map<number, Cesium.Entity>()
let tempCoords: Array<{ lng: number; lat: number; alt: number }> = []
let lassoDown = false
const tempEntities: Cesium.Entity[] = []
const trackEntities: Cesium.Entity[] = []
const drawingEntities: Cesium.Entity[] = []
const alertEntities: Cesium.Entity[] = []

const currentPlayTime = computed(() => {
  const first = tracksData.value[0]?.points
  if (!first || !first.length) return '--'
  const idx = Math.min(first.length - 1, Math.floor((trackProgress.value / 100) * (first.length - 1)))
  return String(first[idx]?.time || '').slice(11, 19)
})

function buildIconCanvas(iconType: string, color: string): string {
  const c = document.createElement('canvas')
  c.width = 44; c.height = 44
  const ctx = c.getContext('2d')!
  ctx.beginPath(); ctx.arc(22, 22, 18, 0, Math.PI * 2); ctx.fillStyle = color + '33'; ctx.fill()
  ctx.beginPath(); ctx.fillStyle = color; ctx.strokeStyle = '#fff'; ctx.lineWidth = 2.2
  if (iconType === 'ship') { ctx.moveTo(22, 6); ctx.lineTo(32, 26); ctx.lineTo(22, 36); ctx.lineTo(12, 26); ctx.closePath() }
  else if (iconType === 'plane') {
    ctx.moveTo(22, 6); ctx.lineTo(26, 17); ctx.lineTo(38, 22); ctx.lineTo(26, 25); ctx.lineTo(25, 36)
    ctx.lineTo(22, 33); ctx.lineTo(19, 36); ctx.lineTo(18, 25); ctx.lineTo(6, 22); ctx.lineTo(18, 17); ctx.closePath()
  } else if (iconType === 'alert') { ctx.moveTo(22, 7); ctx.lineTo(37, 34); ctx.lineTo(7, 34); ctx.closePath() }
  else if (iconType === 'diamond') { ctx.moveTo(22, 6); ctx.lineTo(36, 22); ctx.lineTo(22, 38); ctx.lineTo(8, 22); ctx.closePath() }
  else { ctx.arc(22, 22, 12, 0, Math.PI * 2) }
  ctx.fill(); ctx.stroke()
  return c.toDataURL()
}

function initCesium() {
  if (!cesiumContainer.value) return
  viewer = new Cesium.Viewer(cesiumContainer.value, {
    baseLayer: false, baseLayerPicker: false, geocoder: false, homeButton: false,
    sceneModePicker: false, navigationHelpButton: false, animation: false, timeline: false,
    fullscreenButton: false, selectionIndicator: true, infoBox: false
  })
  ;(viewer.cesiumWidget.creditContainer as HTMLElement).style.display = 'none'
  switchBaseMap()

  const handler = new Cesium.ScreenSpaceEventHandler(viewer.scene.canvas)

  handler.setInputAction((click: any) => {
    const cart = viewer!.camera.pickEllipsoid(click.position, viewer!.scene.globe.ellipsoid)
    if (drawMode.value || measureMode.value) {
      if (!cart) return
      const cg = Cesium.Cartographic.fromCartesian(cart)
      const pickedObj = viewer!.scene.pick(click.position)
      const pickedAlt = (Cesium.defined(pickedObj) && pickedObj.id?._dcMeta?.altitude) ? Number(pickedObj.id._dcMeta.altitude) : 0
      const pt = { lng: Cesium.Math.toDegrees(cg.longitude), lat: Cesium.Math.toDegrees(cg.latitude), alt: pickedAlt }
      if (drawMode.value === 'LASSO') return
      tempCoords.push(pt)
      addTempMarker(pt)
      if (drawMode.value === 'POINT') finishDraw()
      else if ((drawMode.value === 'RECTANGLE' || drawMode.value === 'CIRCLE') && tempCoords.length === 2) finishDraw()
      else if (measureMode.value === 'TRIANGLE' && tempCoords.length === 2) finishMeasure()
      else if (measureMode.value) updateMeasurePreview()
      return
    }
    const picked = viewer!.scene.pick(click.position)
    if (Cesium.defined(picked) && picked.id && picked.id._dcMeta) {
      profileInstanceId.value = picked.id._dcMeta.id
      profileOpen.value = true
    }
  }, Cesium.ScreenSpaceEventType.LEFT_CLICK)

  handler.setInputAction((ev: any) => {
    if (drawMode.value === 'LASSO') {
      lassoDown = true
      tempCoords = []
      viewer!.scene.screenSpaceCameraController.enableRotate = false
      const cart = viewer!.camera.pickEllipsoid(ev.position, viewer!.scene.globe.ellipsoid)
      if (cart) {
        const cg = Cesium.Cartographic.fromCartesian(cart)
        tempCoords.push({ lng: Cesium.Math.toDegrees(cg.longitude), lat: Cesium.Math.toDegrees(cg.latitude), alt: 0 })
      }
    }
  }, Cesium.ScreenSpaceEventType.LEFT_DOWN)

  handler.setInputAction(() => {
    if (drawMode.value === 'LASSO' && lassoDown) {
      lassoDown = false
      viewer!.scene.screenSpaceCameraController.enableRotate = true
      if (tempCoords.length >= 3) finishDraw()
    }
  }, Cesium.ScreenSpaceEventType.LEFT_UP)

  handler.setInputAction((movement: any) => {
    const cart = viewer!.camera.pickEllipsoid(movement.endPosition, viewer!.scene.globe.ellipsoid)
    if (cart) {
      const c = Cesium.Cartographic.fromCartesian(cart)
      hoverCoord.value = { lng: Cesium.Math.toDegrees(c.longitude).toFixed(4), lat: Cesium.Math.toDegrees(c.latitude).toFixed(4) }
      if (drawMode.value === 'LASSO' && lassoDown) {
        tempCoords.push({ lng: Cesium.Math.toDegrees(c.longitude), lat: Cesium.Math.toDegrees(c.latitude), alt: 0 })
        if (tempCoords.length % 4 === 0) addTempMarker(tempCoords[tempCoords.length - 1])
      }
    }
  }, Cesium.ScreenSpaceEventType.MOUSE_MOVE)

  handler.setInputAction(() => {
    if (drawMode.value) finishDraw()
    else if (measureMode.value) finishMeasure()
  }, Cesium.ScreenSpaceEventType.RIGHT_CLICK)
}

function addTempMarker(pt: { lng: number; lat: number; alt: number }) {
  if (!viewer) return
  tempEntities.push(viewer.entities.add({
    position: Cesium.Cartesian3.fromDegrees(pt.lng, pt.lat, pt.alt),
    point: { pixelSize: 7, color: Cesium.Color.YELLOW, outlineColor: Cesium.Color.BLACK, outlineWidth: 1 }
  }))
}

function clearTempEntities() {
  tempEntities.forEach(e => viewer?.entities.remove(e))
  tempEntities.length = 0
}

function startDraw(mode: string) {
  measureMode.value = ''
  clearTempEntities()
  tempCoords = []
  if (mode === 'CANCEL') { drawMode.value = ''; return }
  drawMode.value = mode
}

function finishDraw() {
  if (tempCoords.length === 0) { drawMode.value = ''; return }
  let geojson: any = null
  if (drawMode.value === 'POINT') {
    geojson = { type: 'Point', coordinates: [tempCoords[0].lng, tempCoords[0].lat] }
    drawForm.drawingKind = 'MARKER'
  } else if (drawMode.value === 'POLYLINE') {
    geojson = { type: 'LineString', coordinates: tempCoords.map(p => [p.lng, p.lat]) }
    drawForm.drawingKind = 'ROUTE'
  } else if (drawMode.value === 'RECTANGLE' && tempCoords.length >= 2) {
    const [a, b] = tempCoords
    geojson = { type: 'Polygon', coordinates: [[[a.lng, a.lat], [b.lng, a.lat], [b.lng, b.lat], [a.lng, b.lat], [a.lng, a.lat]]] }
    drawForm.drawingKind = 'ZONE'
  } else if (drawMode.value === 'CIRCLE' && tempCoords.length >= 2) {
    const [c, edge] = tempCoords
    const r = Math.hypot(edge.lng - c.lng, edge.lat - c.lat)
    const ring: number[][] = []
    for (let i = 0; i <= 36; i++) {
      const ang = (2 * Math.PI * i) / 36
      ring.push([c.lng + r * Math.cos(ang), c.lat + r * Math.sin(ang)])
    }
    geojson = { type: 'Polygon', coordinates: [ring] }
    drawForm.drawingKind = 'ZONE'
  } else if (tempCoords.length >= 3) {
    const ring = tempCoords.map(p => [p.lng, p.lat])
    ring.push([tempCoords[0].lng, tempCoords[0].lat])
    geojson = { type: 'Polygon', coordinates: [ring] }
    drawForm.drawingKind = 'ZONE'
  }
  if (geojson) {
    pendingGeoJson.value = geojson
    drawForm.name = `${drawMode.value}-${new Date().toLocaleTimeString()}`
    drawSaveVisible.value = true
  }
  drawMode.value = ''
}

async function confirmSaveDrawing() {
  if (!currentOntId.value || !pendingGeoJson.value) return
  await http.post(`/gis/${currentOntId.value}/drawings`, {
    name: drawForm.name,
    drawingKind: drawForm.drawingKind,
    shapeType: pendingGeoJson.value.type.toUpperCase(),
    geojson: pendingGeoJson.value,
    style: { color: drawForm.color, fillOpacity: 0.2, width: 2 }
  })
  message.success('标绘已保存并写入 PostGIS')
  drawSaveVisible.value = false
  clearTempEntities()
  await loadDrawings()
}

async function queryInsideDrawnShape() {
  if (!currentOntId.value || !pendingGeoJson.value) return
  const res = await http.post(`/gis/${currentOntId.value}/query`, { spatialGeoJson: pendingGeoJson.value })
  const d = res || {}
  entities.value = d.entities || []
  stats.matchedObjects = d.stats?.matchedObjects ?? entities.value.length
  rebuildEntities()
  drawSaveVisible.value = false
  clearTempEntities()
  message.success(`空间框选查询命中 ${entities.value.length} 个目标`)
}

// 3.7 (3) 空间测量（距离 / 面积 / 三维三角测量）
function startMeasure(mode: string) {
  drawMode.value = ''
  clearTempEntities()
  tempCoords = []
  measureText.value = ''
  if (mode === 'CLEAR') { measureMode.value = ''; return }
  measureMode.value = mode
}

function haversineKm(a: any, b: any) {
  const R = 6371
  const dLat = ((b.lat - a.lat) * Math.PI) / 180
  const dLng = ((b.lng - a.lng) * Math.PI) / 180
  const h = Math.sin(dLat / 2) ** 2 + Math.cos((a.lat * Math.PI) / 180) * Math.cos((b.lat * Math.PI) / 180) * Math.sin(dLng / 2) ** 2
  return 2 * R * Math.asin(Math.sqrt(h))
}

function updateMeasurePreview() {
  if (tempCoords.length < 2) return
  let dist = 0
  for (let i = 1; i < tempCoords.length; i++) dist += haversineKm(tempCoords[i - 1], tempCoords[i])
  measureText.value = `累计距离: ${dist.toFixed(2)} km`
}

function finishMeasure() {
  if (!viewer || tempCoords.length < 2) { measureMode.value = ''; return }
  if (measureMode.value === 'DISTANCE') {
    let dist = 0
    for (let i = 1; i < tempCoords.length; i++) dist += haversineKm(tempCoords[i - 1], tempCoords[i])
    tempEntities.push(viewer.entities.add({
      polyline: { positions: tempCoords.map(p => Cesium.Cartesian3.fromDegrees(p.lng, p.lat, 50)), width: 3, material: Cesium.Color.YELLOW }
    }))
    measureText.value = `总距离: ${dist.toFixed(2)} km`
    message.success(measureText.value)
  } else if (measureMode.value === 'AREA' && tempCoords.length >= 3) {
    // 球面近似多边形面积 (km²)
    let area = 0
    for (let i = 0; i < tempCoords.length; i++) {
      const p1 = tempCoords[i], p2 = tempCoords[(i + 1) % tempCoords.length]
      area += (p1.lng * p2.lat - p2.lng * p1.lat)
    }
    const km2 = Math.abs(area / 2) * 111.32 * 111.32 * Math.cos((tempCoords[0].lat * Math.PI) / 180)
    tempEntities.push(viewer.entities.add({
      polygon: { hierarchy: new Cesium.PolygonHierarchy(tempCoords.map(p => Cesium.Cartesian3.fromDegrees(p.lng, p.lat))), material: Cesium.Color.YELLOW.withAlpha(0.25), outline: true, outlineColor: Cesium.Color.YELLOW }
    }))
    measureText.value = `测量面积: ${km2.toFixed(2)} km²`
    message.success(measureText.value)
  } else if (measureMode.value === 'TRIANGLE' && tempCoords.length >= 2) {
    const [a, b] = tempCoords
    const horizKm = haversineKm(a, b)
    const dhMeters = Math.abs((b.alt || 0) - (a.alt || 0))
    const dhKm = dhMeters / 1000
    const slopeKm = Math.hypot(horizKm, dhKm)
    const maxAlt = Math.max(a.alt || 0, b.alt || 0, 500)
    tempEntities.push(viewer.entities.add({
      polyline: {
        positions: [
          Cesium.Cartesian3.fromDegrees(a.lng, a.lat, a.alt || 0),
          Cesium.Cartesian3.fromDegrees(b.lng, b.lat, a.alt || 0),
          Cesium.Cartesian3.fromDegrees(b.lng, b.lat, b.alt || maxAlt),
          Cesium.Cartesian3.fromDegrees(a.lng, a.lat, a.alt || 0)
        ],
        width: 2.5,
        material: Cesium.Color.CYAN
      }
    }))
    measureText.value = `三角测量: 水平 ${horizKm.toFixed(2)}km | 真实高差 ${dhMeters.toFixed(0)}m | 空间斜距 ${slopeKm.toFixed(2)}km`
    message.success(measureText.value)
  }
  measureMode.value = ''
}

function cancelInteractive() {
  drawMode.value = ''
  measureMode.value = ''
  clearTempEntities()
}

// 底图与视角控制
function switchBaseMap() {
  if (!viewer) return
  if (baseLayer) viewer.imageryLayers.remove(baseLayer, true)
  const url = baseMapType.value === 'satellite'
    ? 'https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}'
    : 'https://tile.openstreetmap.org/{z}/{x}/{y}.png'
  baseLayer = viewer.imageryLayers.addImageryProvider(new Cesium.UrlTemplateImageryProvider({ url, maximumLevel: 18 }), 0)
  baseLayer.alpha = baseAlpha.value
}
function applyBaseAlpha() { if (baseLayer) baseLayer.alpha = baseAlpha.value }
function switchSceneMode() {
  if (!viewer) return
  if (sceneMode.value === '2D') viewer.scene.morphTo2D(0.6)
  else if (sceneMode.value === '2.5D') viewer.scene.morphToColumbusView(0.6)
  else viewer.scene.morphTo3D(0.6)
}
function toggleAllIcons() {
  allIconsVisible.value = !allIconsVisible.value
  Object.values(layerState).forEach(st => { st.visible = allIconsVisible.value })
  rebuildEntities()
}

// 数据加载
async function init() {
  initCesium()
  const res = await http.get('/workspaces')
  ontologies.value = res || []
  const routeOntId = route.query.ontologyId ? Number(route.query.ontologyId) : null
  const pref = (routeOntId && ontologies.value.find(o => o.id === routeOntId))
    || ontologies.value.find(o => o.code === 'maritime_air_kg')
    || ontologies.value[0]
  if (pref) {
    currentOntId.value = pref.id
    await loadAllForOntology()
    // 3.6 (7) 若从告警台跳转，高亮告警目标并开启时间轴回溯
    if (route.query.alertId) {
      highlightAlertFromRoute()
    }
  }
}

async function loadAllForOntology() {
  if (!currentOntId.value) return
  const res = await http.get(`/gis/${currentOntId.value}/situation`)
  const d = res || {}
  objectTypes.value = d.objectTypes || []
  entities.value = d.entities || []
  stats.totalObjects = d.stats?.totalObjects || 0
  stats.matchedObjects = d.stats?.geoObjects || 0
  stats.openAlerts = d.stats?.openAlerts || 0
  for (const ot of objectTypes.value) {
    if (!layerState[ot.api_name]) {
      layerState[ot.api_name] = { visible: true, icon: ot.icon || 'dot', color: ot.color || '#0F4C81' }
    }
  }
  rebuildEntities()
  await Promise.all([loadDrawings(), loadWatchGroups(), loadScenarios()])
  flyToSituation()
}

function rebuildEntities() {
  if (!viewer) return
  entityMap.forEach(e => viewer?.entities.remove(e))
  entityMap.clear()
  for (const e of entities.value) {
    const st = layerState[e.type_api] || { visible: true, icon: e.icon || 'dot', color: e.color || '#0F4C81' }
    if (!st.visible) continue
    const ent = viewer.entities.add({
      position: Cesium.Cartesian3.fromDegrees(Number(e.lng), Number(e.lat), Number(e.altitude || 0)),
      billboard: { image: buildIconCanvas(st.icon, st.color), width: 34, height: 34, rotation: -Cesium.Math.toRadians(Number(e.heading || 0)) },
      label: {
        text: e.title, font: '12px sans-serif', fillColor: Cesium.Color.WHITE,
        outlineColor: Cesium.Color.fromCssColorString('#0F172A'), outlineWidth: 3,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE, pixelOffset: new Cesium.Cartesian2(0, 22),
        distanceDisplayCondition: new Cesium.DistanceDisplayCondition(0, 5000000)
      }
    }) as any
    ent._dcMeta = e
    entityMap.set(e.id, ent)
  }
}

async function loadDrawings() {
  if (!currentOntId.value || !viewer) return
  drawingEntities.forEach(e => viewer?.entities.remove(e))
  drawingEntities.length = 0
  const res = await http.get(`/gis/${currentOntId.value}/drawings`)
  drawings.value = res || []
  for (const d of drawings.value) {
    const gj = d.geojsonObj
    const color = Cesium.Color.fromCssColorString(d.style?.color || '#0F4C81')
    if (gj?.type === 'Polygon' && gj.coordinates?.[0]) {
      const pts = gj.coordinates[0].map((c: number[]) => Cesium.Cartesian3.fromDegrees(c[0], c[1]))
      drawingEntities.push(viewer.entities.add({
        polygon: { hierarchy: new Cesium.PolygonHierarchy(pts), material: color.withAlpha(0.18), outline: true, outlineColor: color, outlineWidth: 2 }
      }))
    } else if (gj?.type === 'LineString' && gj.coordinates) {
      const pts = gj.coordinates.map((c: number[]) => Cesium.Cartesian3.fromDegrees(c[0], c[1], 100))
      drawingEntities.push(viewer.entities.add({ polyline: { positions: pts, width: 3, material: color } }))
    } else if (gj?.type === 'Point' && gj.coordinates) {
      drawingEntities.push(viewer.entities.add({
        position: Cesium.Cartesian3.fromDegrees(gj.coordinates[0], gj.coordinates[1]),
        point: { pixelSize: 10, color, outlineColor: Cesium.Color.WHITE, outlineWidth: 2 },
        label: { text: d.name, font: '12px sans-serif', fillColor: Cesium.Color.WHITE, pixelOffset: new Cesium.Cartesian2(0, -16) }
      }))
    }
  }
}

async function deleteDrawing(id: number) {
  await http.delete(`/gis/drawings/${id}`)
  message.success('标绘已删除')
  await loadDrawings()
}

function flyToDrawing(d: any) {
  const gj = d.geojsonObj
  let coord: number[] | null = null
  if (gj?.type === 'Polygon') coord = gj.coordinates?.[0]?.[0]
  else if (gj?.type === 'LineString') coord = gj.coordinates?.[0]
  else if (gj?.type === 'Point') coord = gj.coordinates
  if (coord) viewer?.camera.flyTo({ destination: Cesium.Cartesian3.fromDegrees(coord[0], coord[1], 650000), duration: 0.8 })
}

// 3.3 时空轨迹播放 & ECharts 趋势图 & 热力图
async function toggleTimeline() {
  showTimeline.value = !showTimeline.value
  if (showTimeline.value) {
    await loadTracks()
  } else {
    clearInterval(playTimer); trackPlaying.value = false
    trackEntities.forEach(e => viewer?.entities.remove(e)); trackEntities.length = 0
  }
}

async function loadTracks() {
  if (!currentOntId.value || !viewer) return
  trackEntities.forEach(e => viewer?.entities.remove(e)); trackEntities.length = 0
  const params: any = {}
  if (selectedTrackIds.value.length > 0) params.instanceIds = selectedTrackIds.value.join(',')
  const res = await http.get(`/gis/${currentOntId.value}/tracks`, { params })
  tracksData.value = res?.tracks || []
  for (const t of tracksData.value) {
    const color = Cesium.Color.fromCssColorString(t.color || '#38BDF8')
    const positions = (t.points || []).map((p: any) => Cesium.Cartesian3.fromDegrees(Number(p.lng), Number(p.lat), Number(p.altitude || 50)))
    if (positions.length >= 2) {
      trackEntities.push(viewer.entities.add({ polyline: { positions, width: 2.5, material: color.withAlpha(0.8) } }))
    }
  }
  await nextTick()
  renderTrendChart()
}

function renderTrendChart() {
  if (!trendChartRef.value) return
  if (!trendChart) trendChart = echarts.init(trendChartRef.value)
  const firstPts = tracksData.value[0]?.points || []
  const times = firstPts.map((p: any) => String(p.time || '').slice(11, 16))
  const curIdx = Math.min(Math.max(0, times.length - 1), Math.floor((trackProgress.value / 100) * Math.max(0, times.length - 1)))
  trendChart.clear()
  trendChart.setOption({
    tooltip: { trigger: 'axis' },
    legend: { top: 0, textStyle: { fontSize: 11 } },
    grid: { top: 26, bottom: 22, left: 48, right: 16 },
    xAxis: { type: 'category', data: times },
    yAxis: { type: 'value', name: trendMetric.value === 'altitude' ? '高度(m)' : '速度' },
    series: tracksData.value.slice(0, 6).map(t => ({
      name: t.title,
      type: 'line',
      smooth: true,
      showSymbol: false,
      data: (t.points || []).map((p: any) => Number(p[trendMetric.value] || 0)),
      markLine: times.length ? { silent: true, symbol: 'none', lineStyle: { color: '#DC2626', type: 'dashed' }, data: [{ xAxis: curIdx }] } : undefined
    }))
  })
}

function togglePlayTrack() {
  if (trackPlaying.value) { clearInterval(playTimer); trackPlaying.value = false; return }
  trackPlaying.value = true
  if (trackProgress.value >= 100) trackProgress.value = 0
  playTimer = setInterval(() => {
    trackProgress.value = Math.min(100, trackProgress.value + playSpeed.value)
    seekTrackProgress()
    if (trackProgress.value >= 100) { clearInterval(playTimer); trackPlaying.value = false }
  }, 350)
}

function seekTrackProgress() {
  for (const t of tracksData.value) {
    const pts = t.points || []
    if (!pts.length) continue
    const idx = Math.min(pts.length - 1, Math.floor((trackProgress.value / 100) * (pts.length - 1)))
    const p = pts[idx]
    const ce = entityMap.get(t.instanceId)
    if (ce) ce.position = new Cesium.ConstantPositionProperty(Cesium.Cartesian3.fromDegrees(Number(p.lng), Number(p.lat), Number(p.altitude || 0)))
  }
  renderTrendChart()
}

async function toggleHeatmap() {
  if (!viewer || !currentOntId.value) return
  heatmapVisible.value = !heatmapVisible.value
  if (!heatmapVisible.value) {
    if (heatmapLayer) { viewer.imageryLayers.remove(heatmapLayer, true); heatmapLayer = null }
    return
  }
  const res = await http.get(`/gis/${currentOntId.value}/heatmap`)
  const { points, bounds } = res || {}
  if (!points?.length) { message.info('暂无轨迹点可生成热力图'); heatmapVisible.value = false; return }
  const w = 512, h = 512
  const canvas = document.createElement('canvas'); canvas.width = w; canvas.height = h
  const ctx = canvas.getContext('2d')!
  const maxW = Math.max(1, ...points.map((p: any) => Number(p.weight || 1)))
  for (const p of points) {
    const x = ((p.lng - bounds.minLng) / Math.max(0.01, bounds.maxLng - bounds.minLng)) * w
    const y = h - ((p.lat - bounds.minLat) / Math.max(0.01, bounds.maxLat - bounds.minLat)) * h
    const ratio = Number(p.weight || 1) / maxW
    const grad = ctx.createRadialGradient(x, y, 2, x, y, 36)
    grad.addColorStop(0, `rgba(220, 38, 38, ${0.45 + ratio * 0.45})`)
    grad.addColorStop(0.5, 'rgba(245, 158, 11, 0.38)')
    grad.addColorStop(1, 'rgba(13, 148, 136, 0)')
    ctx.fillStyle = grad
    ctx.beginPath(); ctx.arc(x, y, 36, 0, Math.PI * 2); ctx.fill()
  }
  if (heatmapLayer) viewer.imageryLayers.remove(heatmapLayer, true)
  heatmapLayer = viewer.imageryLayers.addImageryProvider(new Cesium.SingleTileImageryProvider({
    url: canvas.toDataURL(),
    tileWidth: w,
    tileHeight: h,
    rectangle: Cesium.Rectangle.fromDegrees(bounds.minLng, bounds.minLat, bounds.maxLng, bounds.maxLat)
  }))
  message.success(`轨迹热力图已叠加（${points.length} 个聚合热点）`)
}

// 3.4 多维布尔查询
async function runMultiDimQuery() {
  if (!currentOntId.value) return
  const res = await http.post(`/gis/${currentOntId.value}/query`, {
    keyword: queryKeyword.value,
    filter: JSON.parse(queryFilterJson.value || '{}')
  })
  const d = res || {}
  entities.value = d.entities || []
  stats.totalObjects = d.stats?.totalObjects ?? stats.totalObjects
  stats.matchedObjects = d.stats?.matchedObjects ?? entities.value.length
  rebuildEntities()
  queryModalVisible.value = false
  message.success(`多维嵌套查询命中 ${entities.value.length} 个目标`)
}

async function resetQueryFilter() {
  queryKeyword.value = ''
  queryFilterJson.value = '{}'
  queryModalVisible.value = false
  await loadAllForOntology()
}

// 3.7 关注分组
async function loadWatchGroups() {
  const res = await http.get(`/gis/${currentOntId.value}/watch-groups`)
  watchGroups.value = res || []
}
function openGroupModal(g: any) {
  Object.assign(groupForm, g ? { id: g.id, name: g.name, color: g.color, instanceIds: [...(g.instanceIds || [])] } : { id: null, name: '新建关注分组', color: '#0D9488', instanceIds: [] })
  groupModalVisible.value = true
}
async function saveWatchGroup() {
  await http.post(`/gis/${currentOntId.value}/watch-groups`, groupForm)
  groupModalVisible.value = false
  message.success('关注分组已保存')
  await loadWatchGroups()
}
async function deleteWatchGroup(id: number) {
  await http.delete(`/gis/watch-groups/${id}`)
  await loadWatchGroups()
}
function focusWatchGroup(g: any) {
  const first = entities.value.find(e => (g.instanceIds || []).includes(e.id))
  if (first) flyToEntity(first)
}

// 3.8 自定义专题情势
async function loadScenarios() {
  const params: any = { ontologyId: currentOntId.value, keyword: scenarioKw.value }
  if (scenarioTimeRange.value?.length === 2) {
    params.startTime = scenarioTimeRange.value[0]
    params.endTime = scenarioTimeRange.value[1]
  }
  const res = await http.get('/gis/scenarios', { params })
  scenarios.value = res || []
}
function openSaveScenario() {
  scenarioForm.name = '专题情势 ' + new Date().toLocaleTimeString()
  scenarioForm.keywords = ''
  scenarioForm.description = ''
  scenarioModalVisible.value = true
}
async function confirmSaveScenario() {
  if (!viewer || !currentOntId.value) return
  const cg = Cesium.Cartographic.fromCartesian(viewer.camera.positionWC)
  const camera = {
    lng: Cesium.Math.toDegrees(cg.longitude),
    lat: Cesium.Math.toDegrees(cg.latitude),
    height: cg.height,
    heading: Cesium.Math.toDegrees(viewer.camera.heading),
    pitch: Cesium.Math.toDegrees(viewer.camera.pitch),
    roll: Cesium.Math.toDegrees(viewer.camera.roll),
    sceneMode: sceneMode.value
  }
  await http.post(`/gis/${currentOntId.value}/scenarios`, {
    ...scenarioForm,
    camera,
    filter: JSON.parse(queryFilterJson.value || '{}'),
    entityStyles: { baseMap: baseMapType.value, globalIconsVisible: allIconsVisible.value, typeOverrides: layerState },
    drawingIds: drawings.value.map(d => d.id)
  })
  scenarioModalVisible.value = false
  message.success('自定义专题情势已保存（含视角、画像与筛选条件）')
  await loadScenarios()
}
async function applyScenario(s: any) {
  if (s.entityStyles?.baseMap) { baseMapType.value = s.entityStyles.baseMap; switchBaseMap() }
  if (s.entityStyles?.typeOverrides) {
    Object.assign(layerState, s.entityStyles.typeOverrides)
    rebuildEntities()
  }
  if (s.camera?.lng && s.camera?.lat) {
    if (s.camera.sceneMode) { sceneMode.value = s.camera.sceneMode; switchSceneMode() }
    viewer?.camera.flyTo({
      destination: Cesium.Cartesian3.fromDegrees(s.camera.lng, s.camera.lat, s.camera.height || 1200000),
      duration: 1.0
    })
  }
  message.success(`已恢复专题情势：${s.name}`)
}
async function deleteScenario(id: number) {
  await http.delete(`/gis/scenarios/${id}`)
  await loadScenarios()
}

// 3.6 告警高亮与时间轴回溯
async function highlightAlertFromRoute() {
  if (!viewer) return
  const lng = Number(route.query.lng), lat = Number(route.query.lat)
  if (!Number.isNaN(lng) && !Number.isNaN(lat) && lng !== 0) {
    alertEntities.forEach(e => viewer?.entities.remove(e)); alertEntities.length = 0
    alertEntities.push(viewer.entities.add({
      position: Cesium.Cartesian3.fromDegrees(lng, lat, 100),
      ellipse: { semiMajorAxis: 35000, semiMinorAxis: 35000, material: Cesium.Color.RED.withAlpha(0.32), outline: true, outlineColor: Cesium.Color.RED, outlineWidth: 3 }
    }))
    viewer.camera.flyTo({ destination: Cesium.Cartesian3.fromDegrees(lng, lat, 320000), duration: 1.0 })
  }
  showTimeline.value = true
  await loadTracks()
  trackProgress.value = 60
  seekTrackProgress()
  message.warning('已在三维地图高亮告警目标并联动时间轴回溯')
}

function flyToSituation() {
  if (!viewer) return
  if (entities.value.length > 0) {
    const avgLng = entities.value.reduce((a, b) => a + Number(b.lng), 0) / entities.value.length
    const avgLat = entities.value.reduce((a, b) => a + Number(b.lat), 0) / entities.value.length
    viewer.camera.flyTo({ destination: Cesium.Cartesian3.fromDegrees(avgLng, avgLat, 1450000), duration: 0.9 })
  }
}

function flyToEntity(e: any) {
  profileInstanceId.value = e.id
  profileOpen.value = true
  viewer?.camera.flyTo({ destination: Cesium.Cartesian3.fromDegrees(Number(e.lng), Number(e.lat), Math.max(80000, Number(e.altitude || 0) + 60000)), duration: 0.8 })
}

async function simulateStep() {
  if (!currentOntId.value) return
  simulating.value = true
  try {
    const res = await http.post(`/gis/${currentOntId.value}/tracks/simulate-step`)
    const list = res || []
    for (const item of list) {
      const target = entities.value.find(x => x.id === item.instanceId)
      if (target) {
        Object.assign(target, { lng: item.lng, lat: item.lat, altitude: item.altitude, speed: item.speed, heading: item.heading })
        const ce = entityMap.get(target.id)
        if (ce) ce.position = new Cesium.ConstantPositionProperty(Cesium.Cartesian3.fromDegrees(item.lng, item.lat, item.altitude || 0))
      }
    }
    message.success(`实时推进 ${list.length} 个目标并已触发空间告警检测`)
  } finally {
    simulating.value = false
  }
}

function connectGisWebSocket() {
  try {
    const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
    gisWs = new WebSocket(`${proto}//${window.location.host}/ws`)
    gisWs.onmessage = (ev) => {
      try {
        const msg = JSON.parse(ev.data)
        if (msg.type === 'GIS_TRACK' && msg.ontologyId === currentOntId.value) {
          const target = entities.value.find(x => x.id === msg.instanceId)
          if (target) {
            Object.assign(target, { lng: msg.lng, lat: msg.lat, altitude: msg.altitude, speed: msg.speed, heading: msg.heading })
            const ce = entityMap.get(target.id)
            if (ce) ce.position = new Cesium.ConstantPositionProperty(Cesium.Cartesian3.fromDegrees(msg.lng, msg.lat, msg.altitude || 0))
          }
        } else if (msg.type === 'GIS_ALERT' && msg.ontologyId === currentOntId.value) {
          stats.openAlerts++
          message.warning(`实时告警：${msg.title}`)
          if (viewer && msg.lng && msg.lat) {
            alertEntities.push(viewer.entities.add({
              position: Cesium.Cartesian3.fromDegrees(Number(msg.lng), Number(msg.lat), 100),
              ellipse: { semiMajorAxis: 30000, semiMinorAxis: 30000, material: Cesium.Color.RED.withAlpha(0.28), outline: true, outlineColor: Cesium.Color.RED, outlineWidth: 2 }
            }))
          }
        }
      } catch {}
    }
  } catch {}
}

onMounted(() => { init(); connectGisWebSocket() })
onBeforeUnmount(() => { clearInterval(playTimer); gisWs?.close(); trendChart?.dispose(); viewer?.destroy(); viewer = null })
</script>

<style scoped>
.gis3d-page { display: flex; flex-direction: column; height: calc(100vh - 104px); gap: 8px; }
.top-bar { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 6px; background: #fff; padding: 7px 12px; border: 1px solid #E2E8F0; border-radius: 8px; }
.tb-left { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.tb-stats { display: flex; gap: 14px; font-size: 12px; color: #475569; }
.tb-stats strong { font-size: 14px; color: #0F172A; }
.tabular-nums { font-variant-numeric: tabular-nums; }
.map-workspace { flex: 1; display: flex; gap: 8px; min-height: 0; }
.layer-panel { width: 255px; background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 6px 10px; overflow-y: auto; }
.sec-label { font-size: 12px; font-weight: 600; color: #475569; margin-bottom: 6px; }
.row-between { display: flex; justify-content: space-between; align-items: center; }
.layer-item { border: 1px solid #F1F5F9; border-radius: 6px; padding: 6px 8px; margin-bottom: 6px; background: #F8FAFC; }
.layer-row { display: flex; justify-content: space-between; align-items: center; font-size: 12px; }
.icon-ctrl { display: flex; align-items: center; gap: 6px; margin-top: 6px; padding-left: 20px; }
.color-pick { width: 24px; height: 22px; border: none; background: transparent; cursor: pointer; }
.dot { display: inline-block; width: 8px; height: 8px; border-radius: 50%; margin-right: 5px; }
.entity-quick-list { max-height: 220px; overflow-y: auto; }
.quick-item { display: flex; justify-content: space-between; align-items: center; padding: 4px 6px; border-radius: 4px; cursor: pointer; font-size: 12px; }
.quick-item:hover { background: #EFF6FF; }
.ellipsis { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.muted { color: #64748B; font-size: 11px; }
.cesium-wrap { flex: 1; position: relative; border-radius: 8px; overflow: hidden; border: 1px solid #E2E8F0; background: #0B1120; }
.cesium-canvas { width: 100%; height: 100%; }
.hud-banner { position: absolute; top: 10px; left: 50%; transform: translateX(-50%); background: rgba(15, 23, 42, 0.85); color: #F8FAFC; padding: 4px 14px; border-radius: 6px; font-size: 12px; z-index: 10; display: flex; align-items: center; gap: 8px; }
.coord-hud { position: absolute; bottom: 8px; left: 12px; background: rgba(15, 23, 42, 0.78); color: #E2E8F0; padding: 3px 10px; border-radius: 4px; font-size: 12px; font-family: ui-monospace, monospace; pointer-events: none; }
.timeline-dock { height: 185px; background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 8px 14px; display: flex; flex-direction: column; }
.tl-controls { display: flex; justify-content: space-between; align-items: center; font-size: 12px; margin-bottom: 4px; }
.trend-chart { flex: 1; width: 100%; }
.mono-input { font-family: ui-monospace, monospace; font-size: 12px; }
.bool-group-box { border: 1px solid #CBD5E1; border-radius: 6px; padding: 10px; background: #F8FAFC; }
.sub-group-box { border: 1px dashed #94A3B8; border-radius: 6px; padding: 8px; background: #FFFFFF; margin-left: 14px; }
</style>
