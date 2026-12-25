<template>
  <div class="ds-page">
    <div class="workspace-frame ds-workspace">
      <div class="workspace-toolbar">
        <strong v-if="!account">支持的数据源类型</strong>
        <div class="ds-filter-pills" role="group" aria-label="按数据源分类筛选">
          <button
            v-for="opt in categoryOptions"
            :key="opt.value"
            type="button"
            class="ds-filter-pill"
            :class="{ active: categoryFilter === opt.value }"
            :aria-pressed="categoryFilter === opt.value"
            @click="categoryFilter = opt.value"
          >
            <span>{{ opt.label }}</span>
            <span class="ds-pill-count tabular-num">{{ opt.count }}</span>
          </button>
        </div>

        <div class="ds-toolbar-actions">
          <a-input-search
            v-model:value="keyword"
            :placeholder="account ? '按名称、引擎或端点筛选...' : '搜索引擎名称或类别'"
            class="ds-search-input"
            allow-clear
          />
          <a-button v-if="account" :loading="loading" aria-label="刷新数据源列表" title="刷新数据源列表" @click="loadList">
            <template #icon><ReloadOutlined /></template>
            刷新
          </a-button>
          <a-button v-if="account" type="primary" @click="openModal()">
            <template #icon><PlusOutlined /></template>
            新增数据源
          </a-button>
        </div>
      </div>

      <a-table v-if="!account" :dataSource="filteredEngines" rowKey="type" size="middle" :pagination="false"
        :columns="[{ title: '引擎名称', dataIndex: 'label' }, { title: '类别', dataIndex: 'category' }]">
        <template #emptyText>没有匹配的引擎</template>
      </a-table>
      <a-table v-else
        :dataSource="filteredList"
        :columns="columns"
        rowKey="id"
        :loading="loading"
        :pagination="{ pageSize: 15, hideOnSinglePage: true, showSizeChanger: false }"
        size="middle"
      >
        <template #emptyText>
          <div class="dc-empty">
            <div class="dc-empty-icon">
              <SearchOutlined v-if="hasActiveFilter" />
              <DatabaseOutlined v-else />
            </div>
            <div class="dc-empty-title">
              {{ hasActiveFilter ? '没有匹配的数据源' : '尚未纳管任何数据源' }}
            </div>
            <div class="dc-empty-desc">
              {{
                hasActiveFilter
                  ? '尝试切换分类筛选或清空搜索关键词。'
                  : '支持关系型数据库、湖仓数仓、检索引擎以及 Kafka / RabbitMQ / WebSocket 实时流通道。'
              }}
            </div>
            <div class="ds-empty-actions">
              <a-button v-if="hasActiveFilter" @click="resetFilters">清空筛选</a-button>
              <a-button v-else type="primary" @click="openModal()">
                <template #icon><PlusOutlined /></template>
                新增首个数据源
              </a-button>
            </div>
          </div>
        </template>

        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'name'">
            <div class="ds-name-cell">
              <span class="dc-glyph" :class="`tone-${engineMeta(record.ds_type).tone}`" aria-hidden="true">
                <component :is="engineMeta(record.ds_type).icon" />
              </span>
              <div class="ds-name-body">
                <div class="ds-name-title">{{ record.name }}</div>
                <div class="ds-name-sub">
                  <span>{{ engineMeta(record.ds_type).category }}</span>
                  <template v-if="record.username">
                    <span class="sub-sep">·</span>
                    <span class="mono-text">{{ record.username }}</span>
                  </template>
                </div>
              </div>
            </div>
          </template>

          <template v-else-if="column.key === 'ds_type'">
            <span class="dc-badge" :class="`tone-${engineMeta(record.ds_type).tone}`">
              {{ engineMeta(record.ds_type).label }}
            </span>
          </template>

          <template v-else-if="column.key === 'endpoint'">
            <div class="endpoint-cell">
              <span class="dc-code-chip" :title="formatEndpoint(record)">
                {{ formatEndpoint(record) }}
              </span>
              <button
                type="button"
                class="copy-icon-btn"
                :title="`复制端点：${formatEndpoint(record)}`"
                aria-label="复制连接端点"
                @click="copyText(formatEndpoint(record), '已复制连接端点')"
              >
                <CopyOutlined />
              </button>
            </div>
          </template>

          <template v-else-if="column.key === 'conn_status'">
            <span v-if="testingId === record.id" class="glow-pill info">
              <span class="dot" /> 探测中…
            </span>
            <span v-else-if="testResults[record.id]?.success === true" class="glow-pill ok tabular-num">
              <span class="dot" /> 在线 {{ testResults[record.id].latencyMs }}ms
            </span>
            <span v-else-if="testResults[record.id]?.success === false" class="glow-pill danger" :title="testResults[record.id].message">
              <span class="dot" /> {{ failureLabel(testResults[record.id]) }}
            </span>
            <span v-else class="glow-pill muted">未探测</span>
          </template>

          <template v-else-if="column.key === 'actions'">
            <div class="ds-action-group">
              <button
                v-if="!isStreamType(record.ds_type)"
                type="button"
                class="row-action primary"
                @click="openExplorer(record)"
              >浏览与统计</button>
              <button
                v-else-if="record.ds_type === 'KAFKA'"
                type="button"
                class="row-action primary"
                @click="openKafkaTopics(record)"
              >查看 Topic</button>
              <button
                type="button"
                class="row-action"
                :disabled="testingId === record.id"
                @click="testConn(record.id)"
              >探测</button>
              <button type="button" class="row-action" @click="openModal(record)">编辑</button>
              <a-popconfirm title="确认删除该数据源？" ok-text="删除" cancel-text="取消" @confirm="removeDs(record.id)">
                <button type="button" class="row-action danger">删除</button>
              </a-popconfirm>
            </div>
          </template>
        </template>
      </a-table>
    </div>

    <!-- 新增/编辑数据源弹窗 -->
    <a-modal
      v-model:open="modalOpen"
      @ok="saveDs"
      okText="保存配置"
      cancelText="取消"
      :confirmLoading="saving"
      width="600px"
    >
      <template #title>
        <div class="ds-modal-title">
          <span class="dc-glyph sm" :class="`tone-${engineMeta(form.dsType).tone}`" aria-hidden="true">
            <component :is="engineMeta(form.dsType).icon" />
          </span>
          <span>{{ editId ? '编辑数据源' : '新增数据源' }}</span>
          <span class="dc-badge" :class="`tone-${engineMeta(form.dsType).tone}`">
            {{ engineMeta(form.dsType).label }}
          </span>
        </div>
      </template>

      <a-form :model="form" layout="vertical" class="ds-modal-form">
        <!-- 分区 1：基础信息 -->
        <div class="dc-section-head">
          <span class="dc-section-title">基础信息</span>
          <span class="dc-section-sub">{{ engineMeta(form.dsType).category }}</span>
        </div>
        <a-row :gutter="12">
          <a-col :span="14">
            <a-form-item label="数据源名称" required>
              <a-input v-model:value="form.name" placeholder="例如：业务主库 PostgreSQL / 传感器 Kafka 集群" />
            </a-form-item>
          </a-col>
          <a-col :span="10">
            <a-form-item label="数据源类型" required>
              <a-select v-model:value="form.dsType" @change="onTypeChange">
                <a-select-opt-group label="关系库 / 数仓 / 检索引擎">
                  <a-select-option value="POSTGRESQL">PostgreSQL</a-select-option>
                  <a-select-option value="MYSQL">MySQL</a-select-option>
                  <a-select-option value="ORACLE">Oracle</a-select-option>
                  <a-select-option value="DAMENG">达梦 (DM8)</a-select-option>
                  <a-select-option value="HIVE">Apache Hive</a-select-option>
                  <a-select-option value="ICEBERG">Apache Iceberg</a-select-option>
                  <a-select-option value="TRINO">Trino</a-select-option>
                  <a-select-option value="ES">Elasticsearch</a-select-option>
                </a-select-opt-group>
                <a-select-opt-group label="实时消息与流通道">
                  <a-select-option value="KAFKA">Apache Kafka</a-select-option>
                  <a-select-option value="RABBITMQ">RabbitMQ</a-select-option>
                  <a-select-option value="WEBSOCKET">WebSocket</a-select-option>
                </a-select-opt-group>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>

        <!-- 分区 2：连接参数 -->
        <div class="dc-section-head" style="margin-top: 6px">
          <span class="dc-section-title">连接参数</span>
          <span class="dc-section-sub">端点地址与目标库/通道</span>
        </div>
        <a-row :gutter="12">
          <a-col :span="form.dsType === 'WEBSOCKET' ? 24 : 16">
            <a-form-item :label="form.dsType === 'WEBSOCKET' ? 'WebSocket 地址 (ws:// 或 wss://)' : form.dsType === 'KAFKA' ? 'Bootstrap 主机地址' : '主机地址'" required>
              <a-input
                v-model:value="form.host"
                class="mono-text"
                :placeholder="form.dsType === 'WEBSOCKET' ? 'ws://localhost:8080/ws/feed' : form.dsType === 'KAFKA' ? 'kafka 或 kafka:9092' : 'postgres 或 127.0.0.1'"
              />
            </a-form-item>
          </a-col>
          <a-col v-if="form.dsType !== 'WEBSOCKET'" :span="8">
            <a-form-item label="端口">
              <a-input-number v-model:value="form.port" class="tabular-num" style="width: 100%" />
            </a-form-item>
          </a-col>
        </a-row>

        <a-form-item :label="dbNameLabel">
          <a-input v-model:value="form.databaseName" class="mono-text" :placeholder="dbNamePlaceholder" />
        </a-form-item>

        <!-- 分区 3：安全凭据 -->
        <template v-if="form.dsType !== 'WEBSOCKET'">
          <div class="dc-section-head" style="margin-top: 6px">
            <span class="dc-section-title">安全凭据</span>
            <span class="glow-pill ok" style="height: 20px">
              <span class="dot" /> SM4 加密落库
            </span>
          </div>
          <a-row :gutter="12">
            <a-col :span="12">
              <a-form-item label="用户名（可选）">
                <a-input v-model:value="form.username" />
              </a-form-item>
            </a-col>
            <a-col :span="12">
              <a-form-item label="密码">
                <a-input-password v-model:value="form.password" :placeholder="editId ? '留空表示不修改' : '输入访问密码'" />
              </a-form-item>
            </a-col>
          </a-row>
        </template>

        <div class="adhoc-bar">
          <a-button @click="testAdhoc" :loading="testing">
            <template #icon><ApiOutlined /></template>
            探测当前连接
          </a-button>
          <span class="adhoc-hint">保存前可先验证网络连通性与账号权限</span>
        </div>
      </a-form>
    </a-modal>

    <!-- Kafka Topic 浏览弹窗 -->
    <a-modal v-model:open="topicsOpen" :footer="null" width="560px">
      <template #title>
        <div class="ds-modal-title">
          <span class="dc-glyph sm tone-rose" aria-hidden="true"><ThunderboltOutlined /></span>
          <span>Kafka Topics</span>
          <span v-if="currentDs?.name" class="dc-badge tone-rose">{{ currentDs.name }}</span>
        </div>
      </template>

      <div v-if="currentDs" class="drawer-info-card" style="margin-bottom: 12px">
        <div class="info-card-meta">
          <span class="info-meta-label">集群端点</span>
          <span class="dc-code-chip">{{ formatEndpoint(currentDs) }}</span>
        </div>
        <span class="dc-badge tone-slate tabular-num">{{ kafkaTopics.length }} 个 Topic</span>
      </div>

      <a-spin :spinning="topicsLoading">
        <div v-if="kafkaTopics.length" class="topic-list">
          <div v-for="item in kafkaTopics" :key="item" class="topic-row">
            <span class="dc-glyph sm tone-violet" aria-hidden="true"><ThunderboltOutlined /></span>
            <span class="topic-name mono-text" :title="item">{{ item }}</span>
            <button
              type="button"
              class="copy-icon-btn"
              :title="`复制 Topic：${item}`"
              aria-label="复制 Topic 名称"
              @click="copyText(item, '已复制 Topic 名称')"
            >
              <CopyOutlined />
            </button>
          </div>
        </div>
        <div v-else class="dc-empty" style="padding: 32px 16px">
          <div class="dc-empty-icon"><ThunderboltOutlined /></div>
          <div class="dc-empty-title">暂无业务 Topic</div>
          <div class="dc-empty-desc">当前 Kafka 集群尚未创建任何业务主题，或账号暂无元数据查看权限。</div>
        </div>
      </a-spin>
    </a-modal>

    <!-- 数据浏览、过滤与统计抽屉 -->
    <a-drawer v-model:open="explorerOpen" width="84%" class="ds-explorer-drawer">
      <template #title>
        <div class="ds-modal-title" v-if="currentDs">
          <span class="dc-glyph sm" :class="`tone-${engineMeta(currentDs.ds_type).tone}`" aria-hidden="true">
            <component :is="engineMeta(currentDs.ds_type).icon" />
          </span>
          <span>数据浏览与统计</span>
          <span class="drawer-ds-name">{{ currentDs.name }}</span>
          <span class="dc-badge" :class="`tone-${engineMeta(currentDs.ds_type).tone}`">
            {{ engineMeta(currentDs.ds_type).label }}
          </span>
        </div>
      </template>

      <!-- 抽屉头部数据源信息卡 -->
      <div v-if="currentDs" class="drawer-info-card">
        <div class="info-card-group">
          <div class="info-card-meta">
            <span class="info-meta-label">连接端点</span>
            <span class="dc-code-chip">{{ formatEndpoint(currentDs) }}</span>
          </div>
          <div class="info-card-meta">
            <span class="info-meta-label">数据表总数</span>
            <span class="info-meta-val tabular-num">{{ tables.length }}</span>
          </div>
          <div v-if="selectedTable" class="info-card-meta">
            <span class="info-meta-label">当前选中表</span>
            <span class="dc-badge tone-blue mono-text">{{ selectedTable }}</span>
          </div>
        </div>
        <button
          type="button"
          class="copy-icon-btn"
          title="复制连接端点"
          aria-label="复制连接端点"
          @click="copyText(formatEndpoint(currentDs), '已复制连接端点')"
        >
          <CopyOutlined />
        </button>
      </div>

      <a-row :gutter="16" class="explorer-body">
        <a-col :span="5">
          <div class="table-rail">
            <div class="table-rail-head">
              <span class="table-rail-title">数据表列表</span>
              <span class="dc-badge tone-slate tabular-num">{{ filteredTables.length }}</span>
            </div>
            <div class="table-rail-search">
              <a-input-search v-model:value="tableSearch" placeholder="过滤表名..." size="small" allow-clear />
            </div>
            <div class="table-rail-list">
              <button
                v-for="item in filteredTables"
                :key="item"
                type="button"
                class="table-rail-item mono-text"
                :class="{ active: selectedTable === item }"
                :title="item"
                @click="selectTable(item)"
              >
                <TableOutlined class="rail-tbl-icon" aria-hidden="true" />
                <span class="rail-tbl-name">{{ item }}</span>
              </button>
              <div v-if="!filteredTables.length" class="table-rail-empty">无匹配数据表</div>
            </div>
          </div>
        </a-col>

        <a-col :span="19">
          <div v-if="selectedTable" class="explorer-main-panel">
            <a-tabs v-model:activeKey="explorerTab" class="dc-workspace-tabs">
              <a-tab-pane key="data" tab="数据查询与条件过滤">
                <div class="explorer-tab-body">
                  <div class="query-filter-bar">
                    <a-select v-model:value="filter.column" placeholder="选择过滤字段" style="width: 170px" allow-clear>
                      <a-select-option v-for="c in tableSchema" :key="c.name" :value="c.name">{{ c.name }}</a-select-option>
                    </a-select>
                    <a-select v-model:value="filter.op" style="width: 112px">
                      <a-select-option value="LIKE">包含</a-select-option>
                      <a-select-option value="EQ">等于</a-select-option>
                      <a-select-option value="NE">不等于</a-select-option>
                      <a-select-option value="GT">大于</a-select-option>
                      <a-select-option value="LT">小于</a-select-option>
                    </a-select>
                    <a-input v-model:value="filter.value" placeholder="输入过滤值" style="width: 210px" @pressEnter="queryData(1)" />
                    <a-button type="primary" @click="queryData(1)">
                      <template #icon><SearchOutlined /></template>
                      执行查询
                    </a-button>
                    <span class="query-total-hint tabular-num">共 {{ totalRows }} 条记录</span>
                  </div>
                  <a-table
                    class="explorer-data-table"
                    :dataSource="queryRows"
                    :columns="dynamicColumns"
                    size="small"
                    tableLayout="fixed"
                    :scroll="{ x: tableScrollX }"
                    :pagination="{ current: page, pageSize: 20, total: totalRows, onChange: queryData }"
                  >
                    <template #bodyCell="{ text, column }">
                      <span v-if="text === null || text === undefined" class="cell-null">NULL</span>
                      <span
                        v-else
                        class="mono-text cell-val"
                        :class="{ 'cell-val-clickable': isLongCell(text) }"
                        :title="cellTooltip(text)"
                        @click="isLongCell(text) && openCellDetail(String(column.title || ''), formatCellValue(text))"
                      >
                        {{ formatCellValue(text) }}
                      </span>
                    </template>
                  </a-table>
                </div>
              </a-tab-pane>

              <a-tab-pane key="stats" tab="字段级统计">
                <div class="explorer-tab-body">
                  <div class="kpi-strip explorer-kpi-strip" v-if="statsData">
                    <div class="kpi-tile">
                      <span class="kpi-tile-label">总记录数</span>
                      <span class="kpi-tile-value tabular-num">{{ statsData.rowCount }}</span>
                    </div>
                    <div class="kpi-tile">
                      <span class="kpi-tile-label">字段总数</span>
                      <span class="kpi-tile-value tabular-num">{{ statsData.columnCount }}</span>
                    </div>
                    <div class="kpi-tile">
                      <span class="kpi-tile-label">当前数据表</span>
                      <span class="kpi-tile-value mono-text" style="font-size: 16px">{{ statsData.tableName }}</span>
                    </div>
                  </div>
                  <a-table :dataSource="statsData?.columns || []" :columns="statsColumns" size="small" :pagination="false">
                    <template #bodyCell="{ column, record }">
                      <template v-if="column.dataIndex === 'column'">
                        <span class="mono-text" style="font-weight: 600; color: var(--text-primary)">{{ record.column }}</span>
                      </template>
                      <template v-else-if="column.dataIndex === 'type'">
                        <span class="dc-badge tone-slate mono-text">{{ record.type }}</span>
                      </template>
                      <template v-else-if="['nullCount', 'distinctCount', 'min', 'max', 'avg'].includes(String(column.dataIndex))">
                        <span class="mono-text tabular-num" style="color: var(--text-secondary)">
                          {{ record[column.dataIndex] ?? '—' }}
                        </span>
                      </template>
                    </template>
                  </a-table>
                </div>
              </a-tab-pane>
            </a-tabs>
          </div>
          <div v-else class="dc-empty explorer-empty-panel">
            <div class="dc-empty-icon"><TableOutlined /></div>
            <div class="dc-empty-title">请从左侧选择一张数据表</div>
            <div class="dc-empty-desc">选中表后可即时浏览记录、执行条件过滤并查看各字段的空值与分布统计。</div>
          </div>
        </a-col>
      </a-row>
    </a-drawer>

    <!-- 长字段内容预览弹窗（geometry / jsonb / 长文本） -->
    <a-modal v-model:open="cellModalOpen" :footer="null" width="680px">
      <template #title>
        <div class="ds-modal-title">
          <span>字段完整内容</span>
          <span class="dc-badge tone-blue mono-text">{{ cellModalTitle }}</span>
          <span class="dc-badge tone-slate tabular-num">{{ cellModalRaw.length }} 字符</span>
        </div>
      </template>
      <div class="cell-detail-toolbar">
        <a-button size="small" @click="copyText(cellModalRaw, '已复制字段内容')">
          <template #icon><CopyOutlined /></template>
          复制原文
        </a-button>
      </div>
      <pre class="cell-detail-pre mono-text">{{ cellModalDisplay }}</pre>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, watch } from 'vue'
import { useRoute } from 'vue-router'
import { message } from 'ant-design-vue'
import {
  DatabaseOutlined,
  CloudServerOutlined,
  SearchOutlined,
  ThunderboltOutlined,
  ApiOutlined,
  CopyOutlined,
  ReloadOutlined,
  PlusOutlined,
  TableOutlined
} from '@ant-design/icons-vue'
import http from '../api/http'
import { account } from '../api/session'
import { usePageAdapter } from '../assistant/usePageAdapter'

const categoryFilter = ref<'ALL' | 'DB' | 'STREAM'>('ALL')

const STREAM_TYPES = new Set(['KAFKA', 'RABBITMQ', 'WEBSOCKET'])
const isStreamType = (t?: string) => Boolean(t && STREAM_TYPES.has(t.toUpperCase()))

const list = ref<any[]>([])
const loading = ref(false)
const keyword = ref('')
const modalOpen = ref(false)
const saving = ref(false)
const testing = ref(false)
const testingId = ref<number | null>(null)
const editId = ref<number | null>(null)
const testResults = reactive<Record<number, any>>({})
const lastLatency = ref<number | null>(null)

const form = reactive({
  name: '', dsType: 'POSTGRESQL', host: 'postgres', port: 5432 as number | null,
  databaseName: 'datacollect', username: 'dcadmin', password: ''
})

const listedTypes = computed(() => account.value ? list.value.map(d => d.ds_type) : Object.keys(engines))
const streamCount = computed(() => listedTypes.value.filter(isStreamType).length)
const dbCount = computed(() => listedTypes.value.length - streamCount.value)
const hasActiveFilter = computed(() => categoryFilter.value !== 'ALL' || Boolean(keyword.value.trim()))

const categoryOptions = computed(() => [
  { label: '全部', value: 'ALL' as const, count: listedTypes.value.length },
  { label: '库 / 数仓 / 检索', value: 'DB' as const, count: dbCount.value },
  { label: '实时流通道', value: 'STREAM' as const, count: streamCount.value }
])

const isPlatformPrimary = (d: any) => String(d?.name || '').trim() === '平台主库' || Number(d?.id) === 1

const filteredList = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return list.value
    .filter((d) => {
      if (categoryFilter.value === 'DB' && isStreamType(d.ds_type)) return false
      if (categoryFilter.value === 'STREAM' && !isStreamType(d.ds_type)) return false
      if (!kw) return true
      return (
        d.name?.toLowerCase().includes(kw) ||
        d.host?.toLowerCase().includes(kw) ||
        d.ds_type?.toLowerCase().includes(kw) ||
        d.database_name?.toLowerCase().includes(kw)
      )
    })
    .sort((a, b) => Number(isPlatformPrimary(b)) - Number(isPlatformPrimary(a)))
})

const uniqueTypeCount = computed(() => new Set(list.value.map((d) => d.ds_type)).size)

const engines: Record<string, { label: string; category: string; tone: string; icon: any }> = {
  POSTGRESQL: { label: 'PostgreSQL', category: '关系型数据库', tone: 'blue', icon: DatabaseOutlined },
  MYSQL: { label: 'MySQL', category: '关系型数据库', tone: 'cyan', icon: DatabaseOutlined },
  ORACLE: { label: 'Oracle', category: '关系型数据库', tone: 'rose', icon: DatabaseOutlined },
  DAMENG: { label: '达梦 DM8', category: '国产关系库', tone: 'amber', icon: DatabaseOutlined },
  HIVE: { label: 'Apache Hive', category: '数据仓库', tone: 'amber', icon: CloudServerOutlined },
  ICEBERG: { label: 'Iceberg', category: '数据湖仓', tone: 'violet', icon: CloudServerOutlined },
  TRINO: { label: 'Trino', category: '联邦查询数仓', tone: 'blue', icon: CloudServerOutlined },
  ES: { label: 'Elasticsearch', category: '全文检索引擎', tone: 'emerald', icon: SearchOutlined },
  KAFKA: { label: 'Kafka', category: '实时消息流', tone: 'rose', icon: ThunderboltOutlined },
  RABBITMQ: { label: 'RabbitMQ', category: '实时消息队列', tone: 'amber', icon: ThunderboltOutlined },
  WEBSOCKET: { label: 'WebSocket', category: '实时推送通道', tone: 'cyan', icon: ApiOutlined }
}
const engineMeta = (t?: string) => engines[String(t || '').toUpperCase()] ||
  { label: t || '未知引擎', category: '数据源', tone: 'slate', icon: DatabaseOutlined }

const filteredEngines = computed(() => {
  const search = keyword.value.trim().toLowerCase()
  return Object.entries(engines).map(([type, meta]) => ({ type, ...meta })).filter(engine => {
    if (categoryFilter.value === 'DB' && isStreamType(engine.type)) return false
    if (categoryFilter.value === 'STREAM' && !isStreamType(engine.type)) return false
    return `${engine.type} ${engine.label} ${engine.category}`.toLowerCase().includes(search)
  })
})

const formatEndpoint = (rec: any) => {
  if (rec.ds_type === 'WEBSOCKET') return rec.host || '-'
  if (rec.ds_type === 'KAFKA') {
    const addr = rec.host?.includes(':') ? rec.host : `${rec.host}:${rec.port || 9092}`
    return rec.database_name ? `${addr} · ${rec.database_name}` : addr
  }
  return `${rec.host}:${rec.port || '-'}/${rec.database_name || '-'}`
}

const copyText = async (text: string, tip: string) => {
  try {
    await navigator.clipboard.writeText(text)
    message.success(tip)
  } catch {
    message.info(text)
  }
}

const resetFilters = () => {
  categoryFilter.value = 'ALL'
  keyword.value = ''
}

const dbNameLabel = computed(() => {
  if (['TRINO', 'ICEBERG'].includes(form.dsType)) return 'Trino 目录 / 模式'
  if (form.dsType === 'ORACLE') return '服务名'
  if (form.dsType === 'DAMENG') return '模式名'
  if (form.dsType === 'KAFKA') return '默认 Topic（可选）'
  if (form.dsType === 'RABBITMQ') return '默认队列名（可选）'
  if (form.dsType === 'WEBSOCKET') return '默认路径（若上方已填完整 URL 可留空）'
  return '数据库 / 索引库名'
})

const dbNamePlaceholder = computed(() => {
  if (['TRINO', 'ICEBERG'].includes(form.dsType)) return 'iceberg/default'
  if (form.dsType === 'KAFKA') return '例如：dc-sensor-stream'
  if (form.dsType === 'RABBITMQ') return '例如：dc-queue'
  if (form.dsType === 'WEBSOCKET') return '例如：/ws/feed'
  return 'datacollect'
})

const columns = [
  { title: '数据源名称', key: 'name' },
  { title: '引擎类型', key: 'ds_type', width: 136 },
  { title: '连接端点', key: 'endpoint' },
  { title: '连通状态', key: 'conn_status', width: 138 },
  { title: '操作', key: 'actions', width: 250, align: 'right' as const }
]

const statsColumns = [
  { title: '字段名', dataIndex: 'column' },
  { title: '类型', dataIndex: 'type', width: 130 },
  { title: '缺失(空值)数', dataIndex: 'nullCount', width: 112 },
  { title: '去重值数', dataIndex: 'distinctCount', width: 100 },
  { title: '最小值', dataIndex: 'min' },
  { title: '最大值', dataIndex: 'max' },
  { title: '平均值', dataIndex: 'avg' }
]

const defaultPorts: Record<string, number> = {
  POSTGRESQL: 5432, MYSQL: 3306, ORACLE: 1521, DAMENG: 5236,
  HIVE: 10000, ICEBERG: 8080, TRINO: 8080, ES: 9200,
  KAFKA: 9092, RABBITMQ: 5672, WEBSOCKET: 8080
}

const onTypeChange = (val: string) => {
  form.port = defaultPorts[val] || 5432
  if (val === 'KAFKA' && !editId.value) {
    form.host = 'kafka'
    form.databaseName = 'dc-sensor-stream'
  } else if (val === 'RABBITMQ' && !editId.value) {
    form.host = 'rabbitmq'
    form.databaseName = 'dc-queue'
  } else if (val === 'WEBSOCKET' && !editId.value) {
    form.host = 'ws://localhost:8080/ws/feed'
    form.databaseName = ''
  }
}

const loadList = async () => {
  loading.value = true
  try { list.value = (await http.get('/datasources')) as any } finally { loading.value = false }
}

const openModal = (rec?: any) => {
  if (rec) {
    editId.value = rec.id
    Object.assign(form, {
      name: rec.name, dsType: rec.ds_type, host: rec.host, port: rec.port,
      databaseName: rec.database_name, username: rec.username, password: ''
    })
  } else {
    editId.value = null
    Object.assign(form, { name: '', dsType: 'POSTGRESQL', host: 'postgres', port: 5432, databaseName: '', username: '', password: '' })
  }
  modalOpen.value = true
}

const saveDs = async () => {
  saving.value = true
  try {
    if (editId.value) { await http.put(`/datasources/${editId.value}`, form); message.success('数据源已更新') }
    else { await http.post('/datasources', form); message.success('数据源已创建') }
    modalOpen.value = false
    loadList()
  } finally { saving.value = false }
}

const removeDs = async (id: number) => {
  await http.delete(`/datasources/${id}`)
  message.success('数据源已删除')
  loadList()
}

const failureLabel = (res: any) => res.failureType === 'DRIVER_MISSING' ? '缺少驱动' : '连接失败'
const testConn = async (id: number) => {
  testingId.value = id
  try {
    const res: any = await http.post(`/datasources/${id}/test`)
    testResults[id] = res
    if (res.success) {
      lastLatency.value = res.latencyMs
      message.success(`连接成功：${res.productName} ${res.productVersion} (${res.latencyMs}ms)`)
    } else {
      message.error(`${failureLabel(res)}：${res.message}`)
    }
  } finally {
    testingId.value = null
  }
}

const testAdhoc = async () => {
  testing.value = true
  try {
    const res: any = await http.post('/datasources/test-adhoc', form)
    if (res.success) message.success(`连接成功：${res.productName} (${res.latencyMs}ms)`)
    else message.error(`${failureLabel(res)}：${res.message}`)
  } finally { testing.value = false }
}

// Kafka Topics viewer
const topicsOpen = ref(false)
const topicsLoading = ref(false)
const kafkaTopics = ref<string[]>([])

const openKafkaTopics = async (rec: any) => {
  currentDs.value = rec
  kafkaTopics.value = []
  topicsOpen.value = true
  topicsLoading.value = true
  try {
    kafkaTopics.value = (await http.get(`/datasources/${rec.id}/tables`)) as any
  } finally {
    topicsLoading.value = false
  }
}

// Explorer
const explorerOpen = ref(false)
const explorerTab = ref('data')
const currentDs = ref<any>(null)
const tables = ref<string[]>([])
const tableSearch = ref('')
const selectedTable = ref('')
const tableSchema = ref<any[]>([])
const queryRows = ref<any[]>([])
const totalRows = ref(0)
const page = ref(1)
const statsData = ref<any>(null)
const filter = reactive({ column: undefined as string | undefined, op: 'LIKE', value: '' })

const filteredTables = computed(() => {
  const kw = tableSearch.value.trim().toLowerCase()
  return kw ? tables.value.filter((t) => t.toLowerCase().includes(kw)) : tables.value
})

const formatCellValue = (val: unknown): string => {
  if (val === null || val === undefined) return ''
  if (typeof val === 'string') return val
  if (typeof val === 'object') {
    const obj = val as Record<string, unknown>
    if (typeof obj.value === 'string' && typeof obj.type === 'string') {
      return obj.value
    }
    try {
      return JSON.stringify(val)
    } catch {
      return String(val)
    }
  }
  return String(val)
}

const dynamicColumns = computed(() =>
  tableSchema.value.map((c) => {
    const t = String(c.type || '').toLowerCase()
    const isComplex = t.includes('geom') || t.includes('geog') || t.includes('json')
    return {
      title: c.name,
      dataIndex: c.name,
      ellipsis: { showTitle: false },
      width: isComplex ? 220 : 148
    }
  })
)

const tableScrollX = computed(() =>
  dynamicColumns.value.reduce((sum, col) => sum + (col.width || 148), 0)
)

const cellModalOpen = ref(false)
const cellModalTitle = ref('')
const cellModalRaw = ref('')
const cellModalDisplay = ref('')

const isLongCell = (val: unknown): boolean => formatCellValue(val).length > 32

const cellTooltip = (val: unknown): string => {
  const s = formatCellValue(val)
  return s.length > 160 ? `${s.slice(0, 160)}…（点击查看完整内容）` : s
}

const openCellDetail = (colName: string, raw: string) => {
  cellModalTitle.value = colName
  cellModalRaw.value = raw
  const trimmed = raw.trim()
  if ((trimmed.startsWith('{') && trimmed.endsWith('}')) || (trimmed.startsWith('[') && trimmed.endsWith(']'))) {
    try {
      cellModalDisplay.value = JSON.stringify(JSON.parse(trimmed), null, 2)
    } catch {
      cellModalDisplay.value = raw
    }
  } else {
    cellModalDisplay.value = raw
  }
  cellModalOpen.value = true
}

const openExplorer = async (rec: any) => {
  currentDs.value = rec
  selectedTable.value = ''
  tableSearch.value = ''
  explorerOpen.value = true
  tables.value = (await http.get(`/datasources/${rec.id}/tables`)) as any
}

const selectTable = async (tbl: string) => {
  selectedTable.value = tbl
  filter.column = undefined
  filter.value = ''
  tableSchema.value = (await http.get(`/datasources/${currentDs.value.id}/tables/${tbl}/schema`)) as any
  await queryData(1)
  statsData.value = await http.get(`/datasources/${currentDs.value.id}/tables/${tbl}/stats`)
}

const queryData = async (p = 1) => {
  page.value = p
  const res: any = await http.post(`/datasources/${currentDs.value.id}/query`, {
    tableName: selectedTable.value,
    filterColumn: filter.column,
    filterOp: filter.op,
    filterValue: filter.value,
    page: p,
    size: 20
  })
  queryRows.value = res.records || []
  totalRows.value = res.total || 0
}

const pageRevision = ref(1)
const sourceRoute = useRoute()
watch([() => sourceRoute.query.id, list], ([id, rows]) => {
  if (!id || sourceRoute.name !== 'datasources') return
  const target = rows.find(row => String(row.id) === String(id))
  if (target) {
    categoryFilter.value = 'ALL'
    keyword.value = target.name
    pageRevision.value++
  }
})
watch([keyword,categoryFilter,editId,modalOpen,form],()=>{pageRevision.value++},{deep:true})
usePageAdapter({
  routeKey: 'source.list',
  targetRef: () => modalOpen.value && editId.value ? `ds:${editId.value}` : sourceRoute.query.id ? `ds:${sourceRoute.query.id}` : 'source.list',
  revision: () => pageRevision.value,
  capabilities: ['get_context', 'get_selection', 'get_form_state', 'highlight', 'open_dialog', 'apply_draft', 'show_result'],
  getContext: () => ({
    categoryFilter: categoryFilter.value,
    keyword: keyword.value,
    datasourceCount: list.value.length,
    datasources: list.value.slice(0, 30).map(d => ({ id: d.id, name: d.name, dsType: d.ds_type })),
    editingId: editId.value
  }),
  onCommand: async (action, args) => {
    if (action === 'get_selection') {
      return { selection: editId.value ? [{ id: editId.value }] : [] }
    }
    if (action === 'get_form_state') {
      return { form: { name: form.name, dsType: form.dsType, host: form.host, port: form.port, databaseName: form.databaseName } }
    }
    if (action === 'apply_draft') {
      const draft = args?.draftPayload?.form ?? args?.draftPayload ?? args?.form ?? args?.draft
      if (!draft || typeof draft !== 'object' || !['name','dsType','host','databaseName','port'].some(k=>k in draft)) return { status: 'unsupported' }
      if (!modalOpen.value) openModal()
      for (const key of ['name','dsType','host','databaseName'] as const) {
        if (typeof draft[key] === 'string') form[key] = draft[key]
      }
      if (Number.isInteger(draft.port) && draft.port > 0 && draft.port < 65536) form.port = draft.port
      return { applied: true, saved: false }
    }
    if (action === 'open_dialog') {
      const targetId = args?.id ?? args?.datasourceId
      const target = list.value.find(row=>String(row.id)===String(targetId))
      if (targetId && !target) return { status:'unsupported' }
      openModal(target)
      pageRevision.value++
      return { opened: 'datasource-modal' }
    }
    if (action === 'highlight' && args?.keyword) {
      keyword.value = String(args.keyword)
      pageRevision.value++
      return { keyword: keyword.value }
    }
    if (action === 'show_result') {
      if (args?.message || args?.title) message.info(String(args.message || args.title))
      return { shown: true }
    }
    return { status: 'unsupported' }
  }
})

onMounted(() => { if (account.value) return loadList() })
</script>

<style scoped>
.ds-workspace {
  min-height: calc(100vh - var(--header-height, 56px) - 52px);
}

.ds-filter-pills {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.ds-filter-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 12px;
  border-radius: 8px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-2);
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 400;
  cursor: pointer;
  transition: border-color 150ms var(--ease-out), background-color 150ms var(--ease-out), color 150ms var(--ease-out);
}

.ds-filter-pill:hover {
  border-color: var(--color-border-strong);
  background: var(--color-surface-3);
  color: var(--text-primary);
}

.ds-filter-pill.active {
  border-color: var(--color-border-strong);
  background: var(--color-surface-3);
  color: var(--text-primary);
  font-weight: 500;
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.08);
}

.ds-pill-count {
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 0 6px;
  height: 18px;
  line-height: 18px;
  border-radius: 4px;
  background: var(--color-surface-1);
  color: var(--text-muted);
}

.ds-filter-pill.active .ds-pill-count {
  background: rgba(22, 93, 255, 0.18);
  color: var(--color-secondary);
}

.ds-toolbar-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.ds-search-input {
  width: 248px;
}

.ds-name-cell {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.ds-name-body {
  min-width: 0;
}

.ds-name-title {
  font-weight: 500;
  font-size: 13.5px;
  color: var(--text-primary);
  line-height: 1.4;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ds-name-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 2px;
  font-size: 12px;
  color: var(--text-muted);
}

.sub-sep {
  opacity: 0.45;
}

.endpoint-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
}

.copy-icon-btn {
  width: 24px;
  height: 24px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 12px;
  cursor: pointer;
  flex-shrink: 0;
  transition: color 150ms var(--ease-out), background-color 150ms var(--ease-out), border-color 150ms var(--ease-out);
}

.copy-icon-btn:hover {
  color: var(--text-primary);
  background: var(--color-surface-3);
  border-color: var(--color-border-strong);
}

.ds-action-group {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 4px;
}

.ds-empty-actions {
  margin-top: 8px;
}

/* Modal & Drawer headers */
.ds-modal-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 15px;
  font-weight: 600;
  color: var(--text-primary);
}

.drawer-ds-name {
  color: var(--text-secondary);
  font-weight: 500;
}

.ds-modal-form :deep(.ant-form-item) {
  margin-bottom: 16px;
}

.adhoc-bar {
  margin-top: 8px;
  padding-top: 12px;
  border-top: 1px solid var(--color-border);
  display: flex;
  align-items: center;
  gap: 12px;
}

.adhoc-hint {
  font-size: 12px;
  color: var(--text-muted);
}

/* Drawer Info Card */
.drawer-info-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 16px;
  margin-bottom: 16px;
  border-radius: 8px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
}

.info-card-group {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 20px;
}

.info-card-meta {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.info-meta-label {
  font-size: 12px;
  color: var(--text-muted);
}

.info-meta-val {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}

/* Kafka Topics List */
.topic-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 380px;
  overflow-y: auto;
}

.topic-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
  transition: border-color 150ms var(--ease-out), background-color 150ms var(--ease-out);
}

.topic-row:hover {
  border-color: var(--color-border-strong);
  background: var(--color-surface-3);
}

.topic-name {
  flex: 1;
  min-width: 0;
  font-size: 13px;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* Explorer Table Rail */
.table-rail {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  background: var(--color-surface-1);
  overflow: hidden;
  display: flex;
  flex-direction: column;
  height: calc(100vh - 178px);
}

.table-rail-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 12px;
  border-bottom: 1px solid var(--color-border);
  background: var(--color-surface-2);
}

.table-rail-title {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-primary);
}

.table-rail-search {
  padding: 8px 10px;
  border-bottom: 1px solid var(--color-border);
}

.table-rail-list {
  flex: 1;
  overflow-y: auto;
  padding: 6px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.table-rail-item {
  width: 100%;
  border: 1px solid transparent;
  background: transparent;
  border-radius: 6px;
  padding: 8px 10px;
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-secondary);
  text-align: left;
  cursor: pointer;
  transition: background-color 150ms var(--ease-out), color 150ms var(--ease-out), border-color 150ms var(--ease-out);
}

.table-rail-item:hover {
  background: var(--color-surface-2);
  color: var(--text-primary);
}

.table-rail-item.active {
  background: var(--color-surface-3);
  border-color: var(--color-border-strong);
  color: var(--text-primary);
  font-weight: 500;
}

.rail-tbl-icon {
  font-size: 12px;
  color: var(--text-muted);
  flex-shrink: 0;
}

.table-rail-item.active .rail-tbl-icon {
  color: var(--color-secondary);
}

.rail-tbl-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.table-rail-empty {
  padding: 24px 12px;
  text-align: center;
  font-size: 12px;
  color: var(--text-muted);
}

/* Explorer Right Panel */
.explorer-main-panel {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  background: var(--color-surface-1);
  overflow: hidden;
}

.explorer-tab-body {
  padding: 16px;
}

.query-filter-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 12px;
}

.query-total-hint {
  margin-left: auto;
  font-size: 12px;
  color: var(--text-muted);
}

.explorer-kpi-strip {
  grid-template-columns: repeat(3, minmax(0, 1fr));
}

.explorer-empty-panel {
  border: 1px dashed var(--color-border-strong);
  border-radius: 10px;
  min-height: 360px;
  justify-content: center;
}

.explorer-data-table :deep(table) {
  table-layout: fixed !important;
}

.cell-null {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--color-faint);
}

.cell-val {
  display: block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12.5px;
}

.cell-val-clickable {
  cursor: pointer;
  color: var(--color-secondary);
  transition: color 150ms var(--ease-out);
}

.cell-val-clickable:hover {
  color: #93c0ff;
  text-decoration: underline;
  text-underline-offset: 2px;
}

.cell-detail-toolbar {
  display: flex;
  justify-content: flex-end;
  margin-bottom: 12px;
}

.cell-detail-pre {
  margin: 0;
  padding: 12px 16px;
  max-height: 60vh;
  overflow: auto;
  border-radius: 8px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-0);
  color: var(--text-primary);
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
