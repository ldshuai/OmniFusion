<template>
  <div style="display: flex; flex-direction: column; height: calc(100vh - 96px); background: var(--bg-surface); border: 1px solid var(--border-hairline); border-radius: var(--radius-md); overflow: hidden">
    <!-- 顶部工具栏 -->
    <div style="padding: 10px 16px; border-bottom: 1px solid var(--border-hairline); display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 10px">
      <a-space>
        <a-select v-model:value="currentOntId" style="width: 240px" placeholder="选择本体（独立数据空间）" @change="loadModel">
          <a-select-option v-for="o in ontologies" :key="o.id" :value="o.id">
            {{ o.name }} ({{ o.code }})
          </a-select-option>
        </a-select>
        <a-button @click="ontModalOpen = true">新建本体空间</a-button>
        <a-input-search v-model:value="searchKw" placeholder="检索对象类型 / 关系类型..." style="width: 220px" @search="loadModel" allowClear />
      </a-space>

      <a-space>
        <a-button @click="spModalOpen = true">公共属性与统计 ({{ sharedProps.length }})</a-button>
        <a-button @click="autoLayout">一键自动布局</a-button>
        <a-button type="primary" ghost @click="saveLayout">保存画布布局</a-button>
        <a-button type="primary" @click="openNewObjModal">新建对象类型</a-button>
        <a-button @click="openNewLinkModal">新建关系类型</a-button>
      </a-space>
    </div>

    <!-- 主工作区：左分组树 + 中X6画布 + 右属性配置 -->
    <div style="flex: 1; display: flex; min-height: 0">
      <!-- 左侧分组、对象类型与镜像面板 -->
      <div style="width: 250px; border-right: 1px solid var(--border-hairline); background: var(--bg-subtle); display: flex; flex-direction: column">
        <div style="padding: 10px 12px; border-bottom: 1px solid var(--border-hairline); display: flex; justify-content: space-between; align-items: center">
          <span style="font-weight: 600; font-size: 13px">对象分组与镜像</span>
          <a-space :size="4">
            <a-button size="small" @click="groupModalOpen = true">+ 分组</a-button>
            <a-button size="small" @click="mirrorModalOpen = true">+ 镜像</a-button>
          </a-space>
        </div>

        <div style="flex: 1; overflow-y: auto; padding: 8px">
          <a-collapse v-model:activeKey="activeGroupKeys" ghost size="small">
            <a-collapse-panel v-for="g in groups" :key="String(g.id)" :header="`${g.name} (${groupItems(g.id).length})`">
              <div style="display: flex; flex-direction: column; gap: 6px">
                <div
                  v-for="item in groupItems(g.id)"
                  :key="item._key"
                  @click="focusObjectType(item.objectTypeId)"
                  style="padding: 7px 10px; background: #fff; border: 1px solid var(--border-hairline); border-left: 3px solid; border-radius: 6px; cursor: pointer; font-size: 12px"
                  :style="{ borderLeftColor: item.color || '#0F4C81' }"
                >
                  <div style="display: flex; justify-content: space-between; align-items: center">
                    <span style="font-weight: 600; color: var(--text-primary)">{{ item.label }}</span>
                    <a-tag v-if="item.isMirror" color="purple" style="margin: 0; font-size: 10px">镜像</a-tag>
                    <a-tag v-else color="blue" style="margin: 0; font-size: 10px">{{ catLabel(item.category) }}</a-tag>
                  </div>
                  <div style="color: var(--text-muted); font-size: 11px; margin-top: 2px" class="mono-text">{{ item.apiName }}</div>
                </div>
              </div>
            </a-collapse-panel>
          </a-collapse>

          <div style="margin-top: 12px; padding: 8px 10px; border-top: 1px solid var(--border-hairline)">
            <div style="font-weight: 600; font-size: 12px; margin-bottom: 6px; color: var(--text-secondary)">关系类型 ({{ linkTypes.length }})</div>
            <div v-for="lt in linkTypes" :key="lt.id" @click="selectLinkType(lt)" style="padding: 5px 8px; background: #fff; border: 1px solid var(--border-hairline); border-radius: 4px; margin-bottom: 5px; cursor: pointer; font-size: 12px">
              <div style="font-weight: 500">{{ lt.display_name }}</div>
              <div style="font-size: 11px; color: var(--text-muted)">{{ lt.source_name }} {{ lt.direction === 'BIDIRECTIONAL' ? '↔' : '→' }} {{ lt.target_name }}</div>
            </div>
          </div>
        </div>
      </div>

      <!-- 中间 AntV X6 本体可视化建模画布 -->
      <div style="flex: 1; position: relative; background: #f8fafc">
        <div ref="canvasRef" style="width: 100%; height: 100%" />
        <div style="position: absolute; left: 12px; top: 10px; background: rgba(255,255,255,0.92); padding: 4px 10px; border-radius: 4px; font-size: 12px; color: var(--text-secondary); border: 1px solid var(--border-hairline)">
          拖动节点调整位置，点击对象或关系连线在右侧编辑中英文属性、公共属性绑定、图标颜色与关系方向
        </div>
      </div>

      <!-- 右侧属性配置抽屉 -->
      <div style="width: 340px; border-left: 1px solid var(--border-hairline); overflow-y: auto; padding: 14px; background: #fff">
        <!-- 选中对象类型 -->
        <template v-if="selectedObj">
          <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px">
            <span style="font-weight: 700; font-size: 14px">对象类型配置</span>
            <a-space :size="6">
              <a-button size="small" type="primary" @click="saveSelectedObj">保存</a-button>
              <a-popconfirm title="确认删除该对象类型？" @confirm="deleteSelectedObj">
                <a-button size="small" danger>删除</a-button>
              </a-popconfirm>
            </a-space>
          </div>
          <a-form layout="vertical" size="small">
            <a-row :gutter="8">
              <a-col :span="12"><a-form-item label="中文名称"><a-input v-model:value="selectedObj.display_name" /></a-form-item></a-col>
              <a-col :span="12"><a-form-item label="英文标识"><a-input v-model:value="selectedObj.api_name" disabled /></a-form-item></a-col>
            </a-row>
            <a-row :gutter="8">
              <a-col :span="12">
                <a-form-item label="对象类别">
                  <a-select v-model:value="selectedObj.category">
                    <a-select-option value="ENTITY">实体 (ENTITY)</a-select-option>
                    <a-select-option value="EVENT">事件 (EVENT)</a-select-option>
                    <a-select-option value="DOCUMENT">文档 (DOCUMENT)</a-select-option>
                    <a-select-option value="MULTIMEDIA">多媒体 (MULTIMEDIA)</a-select-option>
                  </a-select>
                </a-form-item>
              </a-col>
              <a-col :span="12">
                <a-form-item label="所属分组">
                  <a-select v-model:value="selectedObj.group_id">
                    <a-select-option v-for="g in groups" :key="g.id" :value="g.id">{{ g.name }}</a-select-option>
                  </a-select>
                </a-form-item>
              </a-col>
            </a-row>
            <a-row :gutter="8">
              <a-col :span="12"><a-form-item label="主键属性"><a-input v-model:value="selectedObj.pk_property" /></a-form-item></a-col>
              <a-col :span="12"><a-form-item label="显示名称属性"><a-input v-model:value="selectedObj.title_property" /></a-form-item></a-col>
            </a-row>
            <a-row :gutter="8">
              <a-col :span="12"><a-form-item label="颜色"><a-input v-model:value="selectedObj.color" type="color" /></a-form-item></a-col>
              <a-col :span="12"><a-form-item label="时间属性(可选)"><a-input v-model:value="selectedObj.time_property" placeholder="event_time" /></a-form-item></a-col>
            </a-row>

            <!-- 三维 GIS 空间属性声明（贯通第三部分 3.2） -->
            <div style="padding: 8px; border: 1px dashed #94A3B8; border-radius: 6px; margin-bottom: 10px; background: #F8FAFC">
              <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:6px">
                <span style="font-weight:600;font-size:12px;color:#0F4C81">三维 GIS 空间属性配置</span>
                <a-switch v-model:checked="selectedObj.geoConfig.enabled" size="small" />
              </div>
              <template v-if="selectedObj.geoConfig.enabled">
                <a-row :gutter="6">
                  <a-col :span="12"><a-input v-model:value="selectedObj.geoConfig.lngField" size="small" placeholder="经度字段(longitude)" /></a-col>
                  <a-col :span="12"><a-input v-model:value="selectedObj.geoConfig.latField" size="small" placeholder="纬度字段(latitude)" /></a-col>
                </a-row>
                <a-row :gutter="6" style="margin-top:6px">
                  <a-col :span="8"><a-input v-model:value="selectedObj.geoConfig.altField" size="small" placeholder="高度(altitude)" /></a-col>
                  <a-col :span="8"><a-input v-model:value="selectedObj.geoConfig.speedField" size="small" placeholder="航速(speed)" /></a-col>
                  <a-col :span="8"><a-input v-model:value="selectedObj.geoConfig.headingField" size="small" placeholder="航向(heading)" /></a-col>
                </a-row>
              </template>
            </div>

            <div style="display: flex; justify-content: space-between; align-items: center; margin: 10px 0 6px">
              <span style="font-weight: 600; font-size: 12px">属性定义 ({{ selectedObj.properties.length }})</span>
              <a-button size="small" @click="selectedObj.properties.push({ apiName: 'prop_' + (selectedObj.properties.length + 1), displayName: '新属性', dataType: 'STRING' })">+ 属性</a-button>
            </div>
            <div v-for="(p, idx) in selectedObj.properties" :key="idx" style="padding: 8px; border: 1px solid var(--border-hairline); border-radius: 6px; margin-bottom: 8px; background: var(--bg-subtle)">
              <a-row :gutter="6" style="margin-bottom: 6px">
                <a-col :span="11"><a-input v-model:value="p.apiName" size="small" placeholder="英文名" /></a-col>
                <a-col :span="10"><a-input v-model:value="p.displayName" size="small" placeholder="中文名" /></a-col>
                <a-col :span="3"><a-button size="small" type="text" danger @click="selectedObj.properties.splice(idx, 1)">删</a-button></a-col>
              </a-row>
              <a-row :gutter="6">
                <a-col :span="10">
                  <a-select v-model:value="p.dataType" size="small" style="width: 100%">
                    <a-select-option value="STRING">STRING</a-select-option>
                    <a-select-option value="INT">INT</a-select-option>
                    <a-select-option value="DOUBLE">DOUBLE</a-select-option>
                    <a-select-option value="BOOLEAN">BOOLEAN</a-select-option>
                    <a-select-option value="DATE">DATE</a-select-option>
                    <a-select-option value="DATETIME">DATETIME</a-select-option>
                  </a-select>
                </a-col>
                <a-col :span="14">
                  <a-select v-model:value="p.sharedPropertyId" size="small" style="width: 100%" placeholder="绑定公共属性(可选)" allowClear>
                    <a-select-option v-for="sp in sharedProps" :key="sp.id" :value="sp.id">{{ sp.display_name }}</a-select-option>
                  </a-select>
                </a-col>
              </a-row>
            </div>
          </a-form>
        </template>

        <!-- 选中关系类型 -->
        <template v-else-if="selectedLink">
          <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px">
            <span style="font-weight: 700; font-size: 14px">关系类型配置</span>
            <a-space :size="6">
              <a-button size="small" type="primary" @click="saveSelectedLink">保存</a-button>
              <a-popconfirm title="确认删除该关系类型？" @confirm="deleteSelectedLink">
                <a-button size="small" danger>删除</a-button>
              </a-popconfirm>
            </a-space>
          </div>
          <a-form layout="vertical" size="small">
            <a-form-item label="关系中文名"><a-input v-model:value="selectedLink.display_name" /></a-form-item>
            <a-form-item label="关系英文标识"><a-input v-model:value="selectedLink.api_name" disabled /></a-form-item>
            <a-form-item label="关系方向">
              <a-select v-model:value="selectedLink.direction">
                <a-select-option value="DIRECTED">单向 (DIRECTED)</a-select-option>
                <a-select-option value="BIDIRECTIONAL">双向 (BIDIRECTIONAL)</a-select-option>
              </a-select>
            </a-form-item>
            <a-form-item label="主键属性"><a-input v-model:value="selectedLink.pk_property" /></a-form-item>
          </a-form>
        </template>

        <a-empty v-else description="点击画布中的对象类型或关系连线进行编辑" style="margin-top: 80px" />
      </div>
    </div>

    <!-- 新建本体空间弹窗 -->
    <a-modal v-model:open="ontModalOpen" title="新建动态本体（独立数据空间）" @ok="createOntology" okText="创建">
      <a-form layout="vertical">
        <a-form-item label="本体编码 (英文唯一)" required><a-input v-model:value="newOnt.code" placeholder="例如: supply_chain_kg" /></a-form-item>
        <a-form-item label="本体名称" required><a-input v-model:value="newOnt.name" placeholder="例如: 供应链知识本体" /></a-form-item>
        <a-form-item label="说明"><a-textarea v-model:value="newOnt.description" :rows="2" /></a-form-item>
      </a-form>
    </a-modal>

    <!-- 新建分组弹窗 -->
    <a-modal v-model:open="groupModalOpen" title="新建对象类型分组" @ok="createGroup" okText="创建">
      <a-input v-model:value="newGroupName" placeholder="分组名称" />
    </a-modal>

    <!-- 创建对象类型镜像弹窗 -->
    <a-modal v-model:open="mirrorModalOpen" title="创建对象类型镜像" @ok="createMirror" okText="创建镜像">
      <a-form layout="vertical">
        <a-form-item label="源对象类型" required>
          <a-select v-model:value="newMirror.objectTypeId">
            <a-select-option v-for="ot in objectTypes" :key="ot.id" :value="ot.id">{{ ot.display_name }} ({{ ot.api_name }})</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="目标分组" required>
          <a-select v-model:value="newMirror.targetGroupId">
            <a-select-option v-for="g in groups" :key="g.id" :value="g.id">{{ g.name }}</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="镜像别名"><a-input v-model:value="newMirror.aliasName" placeholder="例如: 地名镜像" /></a-form-item>
      </a-form>
    </a-modal>

    <!-- 新建对象类型弹窗 -->
    <a-modal v-model:open="objModalOpen" title="新建对象类型" @ok="createObjectType" okText="创建">
      <a-form layout="vertical">
        <a-row :gutter="10">
          <a-col :span="12"><a-form-item label="英文标识 (类名)" required><a-input v-model:value="newObj.apiName" placeholder="Product" /></a-form-item></a-col>
          <a-col :span="12"><a-form-item label="中文名称" required><a-input v-model:value="newObj.displayName" placeholder="商品实体" /></a-form-item></a-col>
        </a-row>
        <a-row :gutter="10">
          <a-col :span="12">
            <a-form-item label="对象类别">
              <a-select v-model:value="newObj.category">
                <a-select-option value="ENTITY">实体</a-select-option>
                <a-select-option value="EVENT">事件</a-select-option>
                <a-select-option value="DOCUMENT">文档</a-select-option>
                <a-select-option value="MULTIMEDIA">多媒体</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="分组">
              <a-select v-model:value="newObj.groupId">
                <a-select-option v-for="g in groups" :key="g.id" :value="g.id">{{ g.name }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>
        <a-row :gutter="10">
          <a-col :span="12"><a-form-item label="主键属性"><a-input v-model:value="newObj.pkProperty" /></a-form-item></a-col>
          <a-col :span="12"><a-form-item label="显示名称属性"><a-input v-model:value="newObj.titleProperty" /></a-form-item></a-col>
        </a-row>
      </a-form>
    </a-modal>

    <!-- 新建关系类型弹窗 -->
    <a-modal v-model:open="linkModalOpen" title="新建关系类型" @ok="createLinkType" okText="创建">
      <a-form layout="vertical">
        <a-row :gutter="10">
          <a-col :span="12"><a-form-item label="关系英文标识" required><a-input v-model:value="newLink.apiName" placeholder="HAS_PRODUCT" /></a-form-item></a-col>
          <a-col :span="12"><a-form-item label="关系中文名" required><a-input v-model:value="newLink.displayName" placeholder="包含商品" /></a-form-item></a-col>
        </a-row>
        <a-row :gutter="10">
          <a-col :span="12">
            <a-form-item label="源对象类型" required>
              <a-select v-model:value="newLink.sourceTypeId">
                <a-select-option v-for="ot in objectTypes" :key="ot.id" :value="ot.id">{{ ot.display_name }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="目标对象类型" required>
              <a-select v-model:value="newLink.targetTypeId">
                <a-select-option v-for="ot in objectTypes" :key="ot.id" :value="ot.id">{{ ot.display_name }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>
        <a-form-item label="关系方向">
          <a-select v-model:value="newLink.direction">
            <a-select-option value="DIRECTED">单向 (DIRECTED)</a-select-option>
            <a-select-option value="BIDIRECTIONAL">双向 (BIDIRECTIONAL)</a-select-option>
          </a-select>
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 公共属性管理与跨对象统一统计弹窗 -->
    <a-modal v-model:open="spModalOpen" title="公共属性管理与跨对象统一统计" :footer="null" width="840px">
      <a-space style="margin-bottom: 12px">
        <a-input v-model:value="newSp.apiName" placeholder="英文标识如 shared_phone" style="width: 170px" />
        <a-input v-model:value="newSp.displayName" placeholder="中文名称" style="width: 160px" />
        <a-select v-model:value="newSp.dataType" style="width: 110px">
          <a-select-option value="STRING">STRING</a-select-option>
          <a-select-option value="INT">INT</a-select-option>
          <a-select-option value="DOUBLE">DOUBLE</a-select-option>
        </a-select>
        <a-button type="primary" @click="createSharedProp">新建公共属性</a-button>
      </a-space>
      <a-table :dataSource="sharedProps" :columns="spCols" rowKey="id" size="small" :pagination="false" style="margin-bottom: 14px">
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'actions'">
            <a-space>
              <a-button size="small" type="primary" ghost @click="viewSpStats(record.id)">跨对象统计</a-button>
              <a-button size="small" danger @click="deleteSharedProp(record.id)">删除</a-button>
            </a-space>
          </template>
        </template>
      </a-table>

      <div v-if="spStats" style="padding: 12px; background: var(--bg-subtle); border: 1px solid var(--border-hairline); border-radius: 6px">
        <div style="font-weight: 600; margin-bottom: 8px">
          「{{ spStats.sharedProperty?.display_name }}」跨对象引用统计（绑定 {{ spStats.refCount }} 个不同属性）
        </div>
        <div style="margin-bottom: 8px">
          <a-tag v-for="b in spStats.bindings" :key="b.objectType + b.propertyApiName" color="blue">
            {{ b.objectType }}.{{ b.propertyApiName }} ({{ b.propertyLabel }})
          </a-tag>
        </div>
        <a-table
          :dataSource="spStats.valueDistribution"
          :columns="[
            { title: '聚合属性值', dataIndex: 'value' },
            { title: '跨对象总出现次数', dataIndex: 'count', width: 140 },
            { title: '来源对象属性', customRender: ({ record }: any) => (record.sources || []).join(', ') }
          ]"
          size="small"
          :pagination="false"
        />
      </div>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted, onUnmounted } from 'vue'
import { Graph } from '@antv/x6'
import { message } from 'ant-design-vue'
import http from '../api/http'

const canvasRef = ref<HTMLElement>()
let graph: Graph | null = null

const ontologies = ref<any[]>([])
const currentOntId = ref<number | undefined>(undefined)
const searchKw = ref('')
const groups = ref<any[]>([])
const activeGroupKeys = ref<string[]>([])
const objectTypes = ref<any[]>([])
const mirrors = ref<any[]>([])
const linkTypes = ref<any[]>([])
const sharedProps = ref<any[]>([])
const savedLayout = ref<Record<string, any>>({})

const selectedObj = ref<any>(null)
const selectedLink = ref<any>(null)

const catLabel = (c: string) => ({ ENTITY: '实体', EVENT: '事件', DOCUMENT: '文档', MULTIMEDIA: '多媒体' }[c] || c)

const groupItems = (groupId: number) => {
  const real = objectTypes.value
    .filter((o) => o.group_id === groupId)
    .map((o) => ({ _key: `o_${o.id}`, objectTypeId: o.id, label: o.display_name, apiName: o.api_name, category: o.category, color: o.color, isMirror: false }))
  const mir = mirrors.value
    .filter((m) => m.target_group_id === groupId)
    .map((m) => ({ _key: `m_${m.id}`, objectTypeId: m.object_type_id, label: m.alias_name || m.display_name, apiName: m.api_name, category: m.category, color: m.color, isMirror: true }))
  return [...real, ...mir]
}

const initGraph = () => {
  if (!canvasRef.value) return
  graph = new Graph({
    container: canvasRef.value,
    autoResize: true,
    grid: { visible: true, type: 'dot', size: 16, args: { color: '#cbd5e1', thickness: 1 } },
    panning: true,
    mousewheel: { enabled: true, modifiers: ['ctrl', 'meta'] }
  })
  graph.on('node:click', ({ node }) => {
    const ot = objectTypes.value.find((o) => String(o.id) === node.id)
    if (ot) {
      selectedLink.value = null
      selectedObj.value = JSON.parse(JSON.stringify(ot))
    }
  })
  graph.on('edge:click', ({ edge }) => {
    const lt = linkTypes.value.find((l) => `link_${l.id}` === edge.id)
    if (lt) {
      selectedObj.value = null
      selectedLink.value = JSON.parse(JSON.stringify(lt))
    }
  })
  graph.on('blank:click', () => {
    selectedObj.value = null
    selectedLink.value = null
  })
}

const renderCanvas = () => {
  if (!graph) return
  graph.clearCells()
  objectTypes.value.forEach((ot, idx) => {
    const pos = savedLayout.value[ot.api_name] || { x: 80 + (idx % 3) * 270, y: 80 + Math.floor(idx / 3) * 140 }
    graph!.addNode({
      id: String(ot.id),
      x: pos.x,
      y: pos.y,
      width: 196,
      height: 64,
      shape: 'rect',
      attrs: {
        body: { fill: '#ffffff', stroke: ot.color || '#0F4C81', strokeWidth: 2, rx: 8, ry: 8 },
        label: {
          text: `[${catLabel(ot.category)}] ${ot.display_name}\n${ot.api_name} · ${(ot.properties || []).length} 属性`,
          fill: '#0f172a',
          fontSize: 12,
          fontWeight: 600
        }
      }
    })
  })
  linkTypes.value.forEach((lt) => {
    const lineAttrs: any = {
      stroke: '#64748b',
      strokeWidth: 1.6,
      targetMarker: { name: 'block', width: 10, height: 6 }
    }
    if (lt.direction === 'BIDIRECTIONAL') {
      lineAttrs.sourceMarker = { name: 'block', width: 10, height: 6 }
    }
    graph!.addEdge({
      id: `link_${lt.id}`,
      source: String(lt.source_type_id),
      target: String(lt.target_type_id),
      labels: [lt.display_name],
      attrs: { line: lineAttrs }
    })
  })
}

const autoLayout = () => {
  if (!graph) return
  graph.getNodes().forEach((n, idx) => {
    n.position(70 + (idx % 3) * 280, 70 + Math.floor(idx / 3) * 150)
  })
  graph.centerContent()
  message.success('已完成一键自动布局')
}

const saveLayout = async () => {
  if (!graph || !currentOntId.value) return
  const layout: Record<string, any> = {}
  graph.getNodes().forEach((n) => {
    const ot = objectTypes.value.find((o) => String(o.id) === n.id)
    if (ot) layout[ot.api_name] = n.position()
  })
  await http.put(`/ontology/ontologies/${currentOntId.value}/layout`, layout)
  message.success('本体布局已保存')
}

const focusObjectType = (otId: number) => {
  const ot = objectTypes.value.find((o) => o.id === otId)
  if (ot) {
    selectedLink.value = null
    const clone = JSON.parse(JSON.stringify(ot))
    clone.geoConfig = { enabled: false, lngField: 'longitude', latField: 'latitude', altField: 'altitude', speedField: 'speed', headingField: 'heading', ...(clone.geoConfig || {}) }
    selectedObj.value = clone
    const cell = graph?.getCellById(String(otId))
    if (cell) graph?.centerCell(cell)
  }
}

const selectLinkType = (lt: any) => {
  selectedObj.value = null
  selectedLink.value = JSON.parse(JSON.stringify(lt))
}

const loadOntologies = async () => {
  ontologies.value = (await http.get('/ontology/ontologies')) as any
}

const loadModel = async () => {
  if (!currentOntId.value) return
  const res: any = await http.get(`/ontology/ontologies/${currentOntId.value}/model`, { params: { keyword: searchKw.value } })
  savedLayout.value = res.ontology?.layout || {}
  groups.value = res.groups || []
  activeGroupKeys.value = groups.value.map((g) => String(g.id))
  objectTypes.value = res.objectTypes || []
  mirrors.value = res.mirrors || []
  linkTypes.value = res.linkTypes || []
  sharedProps.value = res.sharedProperties || []
  selectedObj.value = null
  selectedLink.value = null
  renderCanvas()
}

// Modals
const ontModalOpen = ref(false)
const newOnt = reactive({ code: '', name: '', description: '' })
const createOntology = async () => {
  const res: any = await http.post('/ontology/ontologies', newOnt)
  message.success('独立本体空间已创建')
  ontModalOpen.value = false
  await loadOntologies()
  currentOntId.value = res.id
  await loadModel()
}

const groupModalOpen = ref(false)
const newGroupName = ref('')
const createGroup = async () => {
  if (!currentOntId.value || !newGroupName.value) return
  await http.post(`/ontology/ontologies/${currentOntId.value}/groups`, { name: newGroupName.value })
  newGroupName.value = ''
  groupModalOpen.value = false
  loadModel()
}

const mirrorModalOpen = ref(false)
const newMirror = reactive({ objectTypeId: undefined as any, targetGroupId: undefined as any, aliasName: '' })
const createMirror = async () => {
  if (!currentOntId.value) return
  await http.post(`/ontology/ontologies/${currentOntId.value}/mirrors`, newMirror)
  message.success('对象类型镜像已创建')
  mirrorModalOpen.value = false
  loadModel()
}

const objModalOpen = ref(false)
const newObj = reactive({ apiName: '', displayName: '', category: 'ENTITY', groupId: undefined as any, pkProperty: 'id', titleProperty: 'name', color: '#0F4C81' })
const openNewObjModal = () => {
  newObj.groupId = groups.value[0]?.id
  objModalOpen.value = true
}
const createObjectType = async () => {
  if (!currentOntId.value) return
  await http.post(`/ontology/ontologies/${currentOntId.value}/object-types`, {
    ...newObj,
    properties: [
      { apiName: newObj.pkProperty, displayName: '主键', dataType: 'STRING', required: true },
      { apiName: newObj.titleProperty, displayName: '名称', dataType: 'STRING', required: true }
    ]
  })
  message.success('对象类型已创建')
  objModalOpen.value = false
  loadModel()
}

const saveSelectedObj = async () => {
  if (!selectedObj.value) return
  await http.put(`/ontology/object-types/${selectedObj.value.id}`, {
    groupId: selectedObj.value.group_id,
    displayName: selectedObj.value.display_name,
    category: selectedObj.value.category,
    icon: selectedObj.value.icon,
    color: selectedObj.value.color,
    pkProperty: selectedObj.value.pk_property,
    titleProperty: selectedObj.value.title_property,
    timeProperty: selectedObj.value.time_property,
    properties: selectedObj.value.properties,
    geoConfig: selectedObj.value.geoConfig || {}
  })
  message.success('对象类型已保存')
  loadModel()
}

const deleteSelectedObj = async () => {
  if (!selectedObj.value) return
  await http.delete(`/ontology/object-types/${selectedObj.value.id}`)
  message.success('已删除')
  loadModel()
}

const linkModalOpen = ref(false)
const newLink = reactive({ apiName: '', displayName: '', sourceTypeId: undefined as any, targetTypeId: undefined as any, direction: 'DIRECTED' })
const openNewLinkModal = () => { linkModalOpen.value = true }
const createLinkType = async () => {
  if (!currentOntId.value) return
  await http.post(`/ontology/ontologies/${currentOntId.value}/link-types`, newLink)
  message.success('关系类型已创建')
  linkModalOpen.value = false
  loadModel()
}

const saveSelectedLink = async () => {
  if (!selectedLink.value) return
  await http.put(`/ontology/link-types/${selectedLink.value.id}`, {
    displayName: selectedLink.value.display_name,
    direction: selectedLink.value.direction,
    pkProperty: selectedLink.value.pk_property,
    properties: selectedLink.value.properties || []
  })
  message.success('关系类型已保存')
  loadModel()
}

const deleteSelectedLink = async () => {
  if (!selectedLink.value) return
  await http.delete(`/ontology/link-types/${selectedLink.value.id}`)
  message.success('已删除')
  loadModel()
}

// Shared properties
const spModalOpen = ref(false)
const newSp = reactive({ apiName: '', displayName: '', dataType: 'STRING' })
const spStats = ref<any>(null)
const spCols = [
  { title: '英文标识', dataIndex: 'api_name' },
  { title: '中文名称', dataIndex: 'display_name' },
  { title: '类型', dataIndex: 'data_type', width: 90 },
  { title: '操作', key: 'actions', width: 170 }
]
const createSharedProp = async () => {
  if (!currentOntId.value || !newSp.apiName) return
  await http.post(`/ontology/ontologies/${currentOntId.value}/shared-properties`, newSp)
  newSp.apiName = ''
  newSp.displayName = ''
  loadModel()
}
const deleteSharedProp = async (id: number) => {
  await http.delete(`/ontology/shared-properties/${id}`)
  loadModel()
}
const viewSpStats = async (spId: number) => {
  if (!currentOntId.value) return
  spStats.value = await http.get(`/ontology/ontologies/${currentOntId.value}/shared-properties/${spId}/stats`)
}

onMounted(async () => {
  initGraph()
  await loadOntologies()
  if (ontologies.value.length > 0) {
    currentOntId.value = ontologies.value[0].id
    await loadModel()
  }
})

onUnmounted(() => { graph?.dispose() })
</script>
