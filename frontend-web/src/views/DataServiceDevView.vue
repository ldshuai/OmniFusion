<template>
  <div class="service-dev-shell">
    <!-- 52px 紧凑单条数据服务开发指标带 -->
    <div class="telemetry-strip">
      <div class="telemetry-group">
        <div class="telemetry-item">
          <span class="telemetry-label">数据资源</span>
          <span class="telemetry-value tabular-num">{{ resources.length }}</span>
          <span class="telemetry-sub tabular-num">
            库表 {{ resourceTypeCounts.DB_TABLE }} · 文件 {{ resourceTypeCounts.DATA_FILE }} · 表输出 {{ resourceTypeCounts.TABLE_OUTPUT }}
          </span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item">
          <span class="telemetry-label">数据服务 API</span>
          <span class="telemetry-value tabular-num">{{ apis.length }}</span>
          <span class="telemetry-sub tabular-num">已发布 {{ publishedApiCount }} · 文档 {{ documentedApiCount }}</span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item">
          <span class="telemetry-label">数据产品</span>
          <span class="telemetry-value tabular-num">{{ products.length }}</span>
          <span class="telemetry-sub tabular-num">已上架 {{ publishedProductCount }} · 标签 {{ tags.length }}</span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item">
          <span class="telemetry-label">运行治理</span>
          <span class="telemetry-value tabular-num">{{ pushJobs.length }}</span>
          <span class="telemetry-sub tabular-num">
            推送任务 · 待审批 {{ pendingSubCount }}
          </span>
        </div>
      </div>
      <span class="glow-pill ok" style="height: 22px">
        <span class="dot" /> API 网关与调度引擎在线
      </span>
    </div>

    <div class="workspace-frame service-dev-workspace">
      <a-tabs v-model:activeKey="activeTab" class="dc-workspace-tabs" @change="onTabChange">
        <!-- ==================== Tab 1: 数据资源管理 ==================== -->
        <a-tab-pane key="resources">
          <template #tab>
            <span class="tab-label">
              <DatabaseOutlined />
              <span>数据资源管理</span>
              <span class="tab-count tabular-num">{{ resources.length }}</span>
            </span>
          </template>

          <!-- 资源资产概览双图 -->
          <div class="resource-overview-strip">
            <a-row :gutter="14">
              <a-col :xs="24" :lg="12">
                <div class="overview-chart-card">
                  <div class="dc-section-head">
                    <div>
                      <span class="dc-section-title">数据资源类型分布</span>
                      <span class="dc-section-sub" style="margin-left: 8px">点击图例或扇区可快速筛选</span>
                    </div>
                    <span class="mono-text tabular-num muted-num">共 {{ resources.length }} 项</span>
                  </div>
                  <div ref="resTypeChartRef" class="overview-chart-box" />
                </div>
              </a-col>
              <a-col :xs="24" :lg="12">
                <div class="overview-chart-card">
                  <div class="dc-section-head">
                    <div>
                      <span class="dc-section-title">资产敏感分级分布</span>
                      <span class="dc-section-sub" style="margin-left: 8px">L1 公开 ~ L4 机密安全治理态势</span>
                    </div>
                    <span class="mono-text tabular-num muted-num">含敏感(L3/L4) {{ highSensitivityCount }} 项</span>
                  </div>
                  <div ref="resSensChartRef" class="overview-chart-box" />
                </div>
              </a-col>
            </a-row>
          </div>

          <div class="workspace-toolbar">
            <div class="toolbar-left-group">
              <a-segmented v-model:value="resTypeFilter" :options="resTypeFilterOptions" size="small" />
              <a-input-search
                v-model:value="resKeyword"
                size="small"
                allow-clear
                placeholder="按资源名称、表名或文件名搜索…"
                style="width: 240px"
              />
            </div>
            <a-space :size="8" wrap>
              <a-button size="small" @click="metricDrawerOpen = true">
                <template #icon><LineChartOutlined /></template>
                业务指标口径
              </a-button>
              <a-button size="small" @click="openFullLineage">
                <template #icon><ApartmentOutlined /></template>
                全平台血缘图谱
              </a-button>
              <a-button size="small" @click="openScanModal">
                <template #icon><ScanOutlined /></template>
                一键扫描数据源
              </a-button>
              <a-button size="small" type="primary" @click="openCreateResource">
                <template #icon><PlusOutlined /></template>
                注册数据资源
              </a-button>
            </a-space>
          </div>

          <div class="dev-table-wrap">
            <a-table
              :dataSource="filteredResources"
              :columns="resCols"
              rowKey="id"
              size="middle"
              :pagination="{ pageSize: 10, hideOnSinglePage: true }"
            >
              <template #emptyText>
                <div class="dc-empty">
                  <div class="dc-empty-icon"><DatabaseOutlined /></div>
                  <div class="dc-empty-title">暂无匹配的数据资源</div>
                  <div class="dc-empty-desc">支持统一纳管关系型数据库表、平台数据文件与整编表输出，可点击「一键扫描」或「注册数据资源」。</div>
                </div>
              </template>
              <template #bodyCell="{ column, record }">
                <template v-if="column.key === 'id'">
                  <span class="mono-text tabular-num muted-num">#{{ record.id }}</span>
                </template>
                <template v-else-if="column.key === 'name'">
                  <div class="cell-primary-title">{{ record.name }}</div>
                  <div v-if="record.description" class="cell-sub-text">{{ record.description }}</div>
                  <div class="cell-sub-text">字典 {{ record.dictionary_count }} 个字段 · 关联 {{ apis.filter(a => a.resource_id === record.id).length }} 个接口</div>
                </template>
                <template v-else-if="column.key === 'resource_type'">
                  <a-space :size="6">
                    <span class="dc-badge" :class="resTypeTone(record.resource_type)">
                      {{ resTypeLabel(record.resource_type) }}
                    </span>
                    <span class="dc-badge" :class="sensTone(record.sensitivity)">{{ record.sensitivity || 'L1' }}</span>
                  </a-space>
                </template>
                <template v-else-if="column.key === 'locator'">
                  <div v-if="record.resource_type === 'DATA_FILE'" class="locator-cell">
                    <FileTextOutlined class="locator-icon" />
                    <span class="dc-code-chip" :title="record.file_name || `文件 #${record.file_id}`">
                      {{ record.file_name || `文件 #${record.file_id}` }}
                    </span>
                    <span v-if="record.file_type" class="cell-sub-text">{{ record.file_type }}</span>
                  </div>
                  <div v-else class="locator-cell">
                    <span v-if="record.datasource_name" class="cell-sub-text">{{ record.datasource_name }} /</span>
                    <span class="dc-code-chip" :title="record.table_name">{{ record.table_name || '—' }}</span>
                  </div>
                </template>
                <template v-else-if="column.key === 'actions'">
                  <div class="action-group">
                    <button type="button" class="row-action primary" @click="openResourcePreview(record)">预览与统计</button>
                    <button
                      v-if="record.resource_type !== 'DATA_FILE'"
                      type="button"
                      class="row-action"
                      @click="openColumnDict(record)"
                    >
                      字段字典
                    </button>
                    <button type="button" class="row-action" @click="openResourceLineage(record)">血缘</button>
                    <button type="button" class="row-action" @click="openEditResource(record)">编辑</button>
                    <a-popconfirm title="确认删除该数据资源？" ok-text="删除" cancel-text="取消" @confirm="deleteResource(record.id)">
                      <button type="button" class="row-action danger">删除</button>
                    </a-popconfirm>
                  </div>
                </template>
              </template>
            </a-table>
          </div>
        </a-tab-pane>

        <!-- ==================== Tab 2: 接口封装开发 ==================== -->
        <a-tab-pane key="apis">
          <template #tab>
            <span class="tab-label">
              <ApiOutlined />
              <span>接口封装开发</span>
              <span class="tab-count tabular-num">{{ apis.length }}</span>
            </span>
          </template>

          <div class="workspace-toolbar">
            <div class="toolbar-left-group">
              <a-input-search
                v-model:value="apiKeyword"
                size="small"
                allow-clear
                placeholder="按服务名、编码或分类搜索…"
                style="width: 240px"
              />
              <a-select
                v-model:value="apiCategoryFilter"
                size="small"
                allow-clear
                placeholder="全部分类"
                style="width: 140px"
                aria-label="按服务分类筛选"
              >
                <a-select-option v-for="c in apiCategories" :key="c" :value="c">{{ c }}</a-select-option>
              </a-select>
              <a-select
                v-model:value="apiStatusFilter"
                size="small"
                allow-clear
                placeholder="全部状态"
                style="width: 118px"
                aria-label="按状态筛选"
              >
                <a-select-option value="PUBLISHED">已发布</a-select-option>
                <a-select-option value="DRAFT">草稿</a-select-option>
                <a-select-option value="DEPRECATED">已弃用</a-select-option>
                <a-select-option value="OFFLINE">已下线</a-select-option>
              </a-select>
            </div>
            <a-space :size="8">
              <a-button size="small" @click="loadBase">
                <template #icon><ReloadOutlined /></template>
                刷新
              </a-button>
              <a-button size="small" type="primary" @click="openCreateApi">
                <template #icon><PlusOutlined /></template>
                新建数据服务 API
              </a-button>
            </a-space>
          </div>

          <div class="dev-table-wrap">
            <a-table
              :dataSource="filteredApis"
              :columns="apiCols"
              rowKey="id"
              size="middle"
              :pagination="{ pageSize: 10, hideOnSinglePage: true }"
            >
              <template #emptyText>
                <div class="dc-empty">
                  <div class="dc-empty-icon"><ApiOutlined /></div>
                  <div class="dc-empty-title">暂无数据服务 API</div>
                  <div class="dc-empty-desc">将本地数据资源封装为标准化 REST 接口，支持可视化参数映射、自定义操作符、脱敏与接口文档上传。</div>
                  <a-button type="primary" style="margin-top: 8px" @click="openCreateApi">新建首个 API</a-button>
                </div>
              </template>
              <template #bodyCell="{ column, record }">
                <template v-if="column.key === 'name'">
                  <div class="cell-primary-title">{{ record.name }}</div>
                  <div class="cell-sub-text">
                    {{ record.category || '默认分类' }}
                    <span v-if="record.resource_name"> · {{ record.resource_name }}</span>
                  </div>
                  <div class="cell-sub-text">
                    请求参数 {{ safeParseArray(record.req_params_json).length }} 个 ·
                    {{ safeParseArray(record.resp_fields_json).length ? `返回 ${safeParseArray(record.resp_fields_json).length} 个字段` : '返回全部字段' }}
                  </div>
                </template>
                <template v-else-if="column.key === 'endpoint'">
                  <div class="endpoint-cell">
                    <span class="dc-badge" :class="httpMethodTone(record.http_method)">
                      {{ (record.http_method || 'GET').toUpperCase() }}
                    </span>
                    <span class="dc-code-chip" :title="`/open-api/${record.service_code}`">
                      /open-api/{{ record.service_code }}
                    </span>
                    <button
                      type="button"
                      class="icon-copy-btn"
                      title="复制接口路径"
                      aria-label="复制接口路径"
                      @click="copyText(`/open-api/${record.service_code}`, '已复制接口路径')"
                    >
                      <CopyOutlined />
                    </button>
                  </div>
                </template>
                <template v-else-if="column.key === 'mode'">
                  <a-space :size="6">
                    <span class="dc-badge" :class="record.api_mode === 'SQL' ? 'tone-violet' : 'tone-blue'">
                      {{ record.api_mode === 'SQL' ? 'SQL 模板' : '向导封装' }}
                    </span>
                    <span class="dc-badge tone-cyan">{{ record.auth_mode || 'NONE' }}</span>
                  </a-space>
                </template>
                <template v-else-if="column.key === 'doc'">
                  <div v-if="record.doc_file_id" class="doc-cell">
                    <button
                      type="button"
                      class="row-action primary"
                      :title="`下载接口文档：${record.doc_file_name || '文档'}`"
                      @click="downloadApiDoc(record.doc_file_id)"
                    >
                      <FileTextOutlined /> {{ truncateText(record.doc_file_name || '已上传文档', 14) }}
                    </button>
                  </div>
                  <button v-else type="button" class="row-action" @click="openDocUpload(record)">
                    <UploadOutlined /> 上传文档
                  </button>
                </template>
                <template v-else-if="column.key === 'status'">
                  <div class="status-ver-cell">
                    <span class="glow-pill" :class="apiStatusTone(record.status)">
                      <span class="dot" />{{ apiStatusLabel(record.status) }}
                    </span>
                    <span class="mono-text tabular-num ver-tag">v{{ record.current_version || 1 }}</span>
                  </div>
                  <div class="cell-sub-text">{{ record.last_published_at ? catalogTime(record.last_published_at) : '暂无版本记录' }}</div>
                </template>
                <template v-else-if="column.key === 'qps'">
                  <span class="mono-text tabular-num muted-num">
                    {{ record.qps_limit ?? 50 }} QPS · {{ record.cache_ttl_sec ?? 0 }}s
                  </span>
                </template>
                <template v-else-if="column.key === 'actions'">
                  <div class="action-group">
                    <button type="button" class="row-action primary" @click="openApiDebug(record)">调试</button>
                    <button type="button" class="row-action" @click="openEditApi(record)">编辑</button>
                    <button type="button" class="row-action" @click="openDocUpload(record)">文档</button>
                    <button type="button" class="row-action" @click="publishApi(record.id)">发布</button>
                    <button type="button" class="row-action" @click="openVersions(record)">版本</button>
                    <button type="button" class="row-action" @click="clearCache(record.id)">清缓存</button>
                    <button v-if="record.status !== 'OFFLINE'" type="button" class="row-action danger" @click="offlineApi(record.id)">下线</button>
                    <a-popconfirm title="确认永久删除该 API 服务？" ok-text="删除" cancel-text="取消" @confirm="deleteApi(record.id)">
                      <button type="button" class="row-action danger">删除</button>
                    </a-popconfirm>
                  </div>
                </template>
              </template>
            </a-table>
          </div>
        </a-tab-pane>

        <!-- ==================== Tab 3: 产品与标签发布 ==================== -->
        <a-tab-pane key="products">
          <template #tab>
            <span class="tab-label">
              <RocketOutlined />
              <span>产品与标签发布</span>
              <span class="tab-count tabular-num">{{ products.length }}</span>
            </span>
          </template>

          <div class="products-section-wrap">
            <a-row :gutter="16">
              <!-- 左栏：数据产品目录管理 -->
              <a-col :xs="24" :lg="15">
                <div class="dc-section-head">
                  <div>
                    <span class="dc-section-title">数据产品组合封装</span>
                    <span class="dc-section-sub" style="margin-left: 10px">组合单个或多个数据服务，以 API / 查询 / 下载 / 推送形态上架至门户</span>
                  </div>
                  <a-space :size="8">
                    <a-select v-model:value="prodDeliveryFilter" size="small" style="width: 112px" aria-label="按交付类型筛选">
                      <a-select-option value="ALL">全部类型</a-select-option>
                      <a-select-option value="API">API 服务</a-select-option>
                      <a-select-option value="QUERY">数据查询</a-select-option>
                      <a-select-option value="DOWNLOAD">文件下载</a-select-option>
                      <a-select-option value="PUSH">数据推送</a-select-option>
                    </a-select>
                    <a-button type="primary" size="small" @click="openCreateProduct">
                      <template #icon><PlusOutlined /></template>
                      发布新产品
                    </a-button>
                  </a-space>
                </div>
                <div class="panel-box">
                  <a-table
                    :dataSource="filteredProducts"
                    :columns="prodCols"
                    rowKey="id"
                    size="small"
                    :pagination="{ pageSize: 8, hideOnSinglePage: true }"
                  >
                    <template #emptyText>
                      <div class="dc-empty" style="padding: 36px 16px">
                        <div class="dc-empty-icon"><RocketOutlined /></div>
                        <div class="dc-empty-title">暂无数据产品</div>
                        <div class="dc-empty-desc">点击右上角「发布新产品」，组合封装已有数据服务并打标上架至数据门户。</div>
                      </div>
                    </template>
                    <template #bodyCell="{ column, record }">
                      <template v-if="column.key === 'name'">
                        <div class="cell-primary-title">{{ record.name }}</div>
                        <div class="cell-sub-text mono-text">
                          {{ record.product_code || `PRD-${record.id}` }} · {{ (record.serviceIds || []).length }} 个服务
                        </div>
                        <div class="cell-sub-text">
                          {{ record.qualitySummary?.monitored ? `最近质检 ${record.qualitySummary.latestScore} 分 · 待整改 ${record.qualitySummary.openErrors} 项` : '暂无质检报告' }}
                        </div>
                      </template>
                      <template v-else-if="column.key === 'delivery_type'">
                        <span class="dc-badge" :class="deliveryTone(record.delivery_type)">
                          {{ deliveryLabel(record.delivery_type) }}
                        </span>
                      </template>
                      <template v-else-if="column.key === 'tags'">
                        <div v-if="(record.tags || []).length" class="mini-tag-list">
                          <span v-for="t in record.tags.slice(0, 2)" :key="t.id" class="dc-badge" :class="dimTone(t.dimension)">
                            {{ t.name }}
                          </span>
                          <span v-if="record.tags.length > 2" class="cell-sub-text">+{{ record.tags.length - 2 }}</span>
                        </div>
                        <span v-else class="cell-sub-text">未打标</span>
                      </template>
                      <template v-else-if="column.key === 'access_policy'">
                        <span class="dc-badge" :class="record.access_policy === 'APPROVAL' ? 'tone-amber' : 'tone-emerald'">
                          {{ record.access_policy === 'APPROVAL' ? '需审批' : '公开' }}
                        </span>
                      </template>
                      <template v-else-if="column.key === 'status'">
                        <span class="glow-pill" :class="record.published ? 'info' : 'muted'">
                          <span class="dot" />{{ record.published ? '已上架' : '已下架' }}
                        </span>
                      </template>
                      <template v-else-if="column.key === 'actions'">
                        <div class="action-group">
                          <button type="button" class="row-action" @click="openEditProduct(record)">编辑</button>
                          <button type="button" class="row-action primary" @click="toggleProductStatus(record)">
                            {{ record.published ? '下架' : '上架' }}
                          </button>
                          <a-popconfirm title="确认删除该数据产品？" ok-text="删除" cancel-text="取消" @confirm="deleteProduct(record.id)">
                            <button type="button" class="row-action danger">删除</button>
                          </a-popconfirm>
                        </div>
                      </template>
                    </template>
                  </a-table>
                </div>
              </a-col>

              <!-- 右栏：多维标签体系管理（支持扩展自定义维度与编辑） -->
              <a-col :xs="24" :lg="9">
                <div class="dc-section-head">
                  <div>
                    <span class="dc-section-title">多维标签体系管理</span>
                    <span class="dc-section-sub" style="margin-left: 8px">支持灵活扩展自定义维度</span>
                  </div>
                  <span class="dc-section-sub tabular-num">{{ groupedTags.length }} 维度 · {{ tags.length }} 标签</span>
                </div>
                <div class="tag-panel">
                  <div class="tag-add-form">
                    <div class="tag-add-row">
                      <a-select v-model:value="newTag.dimensionMode" size="small" style="width: 112px" aria-label="标签维度">
                        <a-select-option value="DOMAIN">业务领域</a-select-option>
                        <a-select-option value="DATA_TYPE">数据类型</a-select-option>
                        <a-select-option value="SCENE">使用场景</a-select-option>
                        <a-select-option v-for="cd in customDimensions" :key="cd" :value="cd">{{ cd }}</a-select-option>
                        <a-select-option value="__CUSTOM__">+ 自定义维度</a-select-option>
                      </a-select>
                      <a-input
                        v-if="newTag.dimensionMode === '__CUSTOM__'"
                        v-model:value="newTag.customDimension"
                        size="small"
                        placeholder="输入新维度名（如 区域/行业）"
                        style="width: 145px"
                      />
                      <a-input
                        v-model:value="newTag.name"
                        size="small"
                        placeholder="输入标签名"
                        style="flex: 1; min-width: 90px"
                        @press-enter="addTag"
                      />
                      <a-button size="small" type="primary" :loading="tagSaving" @click="addTag">添加</a-button>
                    </div>
                  </div>

                  <div class="tag-dim-groups">
                    <div v-for="grp in groupedTags" :key="grp.dimension" class="tag-dim-group">
                      <div class="tag-dim-group-head">
                        <span class="tag-dim-title">{{ grp.label }}</span>
                        <span class="mono-text tabular-num muted-num">{{ grp.items.length }}</span>
                      </div>
                      <div class="tag-cloud">
                        <span v-for="t in grp.items" :key="t.id" class="dc-badge tag-chip-item" :class="dimTone(t.dimension)">
                          <span>{{ t.name }} · {{ tagProductCounts.get(t.id) || 0 }} 个产品</span>
                          <button
                            type="button"
                            class="tag-icon-btn"
                            :aria-label="`编辑标签 ${t.name}`"
                            title="编辑标签"
                            @click="openEditTag(t)"
                          >
                            <EditOutlined />
                          </button>
                          <a-popconfirm :title="`确认删除标签「${t.name}」？`" ok-text="删除" cancel-text="取消" @confirm="removeTag(t.id)">
                            <button
                              type="button"
                              class="tag-icon-btn danger"
                              :aria-label="`删除标签 ${t.name}`"
                              title="删除标签"
                            >
                              ×
                            </button>
                          </a-popconfirm>
                        </span>
                      </div>
                    </div>
                    <div v-if="!tags.length" class="cell-sub-text" style="padding: 24px 0; text-align: center">
                      暂无分类标签，可在上方选择预设维度或新建自定义维度
                    </div>
                  </div>
                </div>
              </a-col>
            </a-row>
          </div>
        </a-tab-pane>

        <!-- ==================== Tab 4: 运行监控与治理 ==================== -->
        <a-tab-pane key="governance">
          <template #tab>
            <span class="tab-label">
              <LineChartOutlined />
              <span>运行监控与治理</span>
              <span v-if="pendingSubCount > 0" class="tab-count warn-count tabular-num">{{ pendingSubCount }}</span>
            </span>
          </template>

          <!-- 内聚子视图切换条 -->
          <div class="gov-subbar">
            <a-segmented
              v-model:value="govView"
              :options="govViewOptions"
              @change="onGovViewChange"
            />
            <span class="toolbar-hint">
              {{ govViewHint }}
            </span>
          </div>

          <!-- 子视图 A: 调用监控与统计 (6 图 ECharts 大盘) -->
          <div v-show="govView === 'monitor'">
            <ServiceMonitorPanel ref="monitorPanelRef" :apis="apis" :published-products="publishedProductCount" />
          </div>

          <!-- 子视图 B: 定时推送任务 -->
          <div v-show="govView === 'push'" class="gov-pane-body">
            <div class="workspace-toolbar" style="border-top: none">
              <span class="toolbar-hint">基于 Quartz 定时调度，支持 Webhook 签名、Kafka Topic 与关系型目标表增量水位推送</span>
              <a-space :size="8">
                <a-button size="small" @click="loadPushJobs">
                  <template #icon><ReloadOutlined /></template>
                  刷新
                </a-button>
                <a-button size="small" @click="openPushLogs(undefined)">全部推送日志</a-button>
                <a-button type="primary" size="small" @click="openCreatePushJob">
                  <template #icon><PlusOutlined /></template>
                  新建推送任务
                </a-button>
              </a-space>
            </div>

            <div class="dev-table-wrap">
              <a-table
                :dataSource="pushJobs"
                :columns="pushJobCols"
                rowKey="id"
                size="middle"
                :pagination="{ pageSize: 10, hideOnSinglePage: true }"
              >
                <template #emptyText>
                  <div class="dc-empty" style="padding: 36px 16px">
                    <div class="dc-empty-icon"><SendOutlined /></div>
                    <div class="dc-empty-title">暂无定时推送任务</div>
                    <div class="dc-empty-desc">配置 Webhook、Kafka 或目标库同步通道，支持增量水位线自动推进。</div>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'target_type'">
                    <span class="dc-badge tone-cyan">{{ pushTargetLabel(record.target_type) }}</span>
                  </template>
                  <template v-else-if="column.key === 'sync_mode'">
                    <span class="dc-badge" :class="record.sync_mode === 'INCREMENTAL' ? 'tone-violet' : 'tone-blue'">
                      {{ record.sync_mode === 'INCREMENTAL' ? '增量' : '全量' }}{{ record.watermark_col ? ` (${record.watermark_col})` : '' }}
                    </span>
                  </template>
                  <template v-else-if="column.key === 'watermark_val'">
                    <span class="mono-text tabular-num muted-num">{{ record.watermark_val || '—' }}</span>
                  </template>
                  <template v-else-if="column.key === 'cron_expr'">
                    <span v-if="record.schedule_type === 'CRON'" class="dc-code-chip">{{ record.cron_expr }}</span>
                    <span v-else class="cell-sub-text">手工触发</span>
                  </template>
                  <template v-else-if="column.key === 'enabled'">
                    <a-switch
                      :checked="Boolean(record.enabled)"
                      size="small"
                      checked-children="启"
                      un-checked-children="停"
                      @change="(checked: boolean) => togglePushJobEnabled(record, checked)"
                    />
                  </template>
                  <template v-else-if="column.key === 'actions'">
                    <div class="action-group">
                      <button type="button" class="row-action primary" :disabled="pushing.has(record.id)" @click="triggerPushJob(record.id)">{{ pushing.has(record.id) ? '推送中…' : '立即推送' }}</button>
                      <button type="button" class="row-action" @click="openEditPushJob(record)">编辑</button>
                      <button type="button" class="row-action" @click="openPushLogs(record.id)">日志</button>
                      <a-popconfirm title="确认删除该推送任务？" ok-text="删除" cancel-text="取消" @confirm="deletePushJob(record.id)">
                        <button type="button" class="row-action danger">删除</button>
                      </a-popconfirm>
                    </div>
                  </template>
                </template>
              </a-table>
            </div>
          </div>

          <!-- 子视图 C: 订阅审批中心 -->
          <div v-show="govView === 'approvals'" class="gov-pane-body">
            <div class="workspace-toolbar" style="border-top: none">
              <a-radio-group v-model:value="subFilter" size="small" @change="loadSubscriptions">
                <a-radio-button value="PENDING">待审批</a-radio-button>
                <a-radio-button value="APPROVED">已通过</a-radio-button>
                <a-radio-button value="REJECTED">已驳回</a-radio-button>
                <a-radio-button value="REVOKED">已吊销</a-radio-button>
                <a-radio-button value="ALL">全部</a-radio-button>
              </a-radio-group>
              <a-button size="small" @click="loadSubscriptions">
                <template #icon><ReloadOutlined /></template>
                刷新列表
              </a-button>
            </div>

            <div class="dev-table-wrap">
              <a-table
                :dataSource="subscriptions"
                :columns="approvalCols"
                rowKey="id"
                size="middle"
                :pagination="{ pageSize: 10, hideOnSinglePage: true }"
              >
                <template #emptyText>
                  <div class="dc-empty">
                    <div class="dc-empty-icon"><AuditOutlined /></div>
                    <div class="dc-empty-title">当前状态下暂无订阅审批单</div>
                    <div class="dc-empty-desc">可切换上方状态筛选查看已通过或历史审批记录。</div>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'status'">
                    <span class="glow-pill" :class="subStatusTone(record.status)">
                      <span class="dot" />{{ subStatusLabel(record.status) }}
                    </span>
                  </template>
                  <template v-else-if="column.key === 'quota'">
                    <span class="mono-text tabular-num muted-num">
                      {{ record.qps_limit }} QPS / {{ record.daily_quota }} 次/日
                    </span>
                  </template>
                  <template v-else-if="column.key === 'actions'">
                    <span v-if="!canReview()" class="cell-sub-text" title="仅管理员或数据审核员可审批">只读</span>
                    <div v-else-if="record.status === 'PENDING'" class="action-group">
                      <button type="button" class="row-action primary" @click="openReviewModal(record, 'APPROVE')">通过</button>
                      <button type="button" class="row-action danger" @click="openReviewModal(record, 'REJECT')">驳回</button>
                    </div>
                    <a-popconfirm v-else-if="record.status === 'APPROVED'" title="确认立即吊销该应用授权？" ok-text="吊销" cancel-text="取消" @confirm="quickRevoke(record.id)">
                      <button type="button" class="row-action danger">吊销授权</button>
                    </a-popconfirm>
                    <span v-else class="cell-sub-text">—</span>
                  </template>
                </template>
              </a-table>
            </div>
          </div>
        </a-tab-pane>
      </a-tabs>
    </div>

    <!-- ==================== 一键扫描数据源弹窗 ==================== -->
    <a-modal v-model:open="scanModalOpen" title="一键扫描关系型数据源建档" ok-text="开始扫描" cancel-text="取消" :confirm-loading="scanLoading" @ok="runScanDatasource">
      <a-form layout="vertical">
        <a-form-item label="选择数据源" required>
          <a-select v-model:value="scanForm.datasourceId" placeholder="请选择关系型数据源">
            <a-select-option v-for="ds in datasources" :key="ds.id" :value="ds.id">{{ ds.name }} ({{ ds.ds_type }})</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="表名前缀过滤（可选，留空扫描全部业务表）">
          <a-input v-model:value="scanForm.tablePrefix" placeholder="例如：archive_ 或 etl_" class="mono-text" />
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- ==================== 字段字典与敏感分级抽屉 ==================== -->
    <a-drawer v-model:open="dictDrawerOpen" :title="`字段业务字典与敏感分级 - ${dictTarget?.name || ''}`" width="88%">
      <template #extra>
        <a-space :size="10">
          <span v-if="dictDirty" style="font-size: 12px; color: var(--color-warning)">有未保存的语义修改</span>
          <a-button type="primary" size="small" :loading="dictSaving" @click="saveColumnDict">保存字典与脱敏配置</a-button>
        </a-space>
      </template>
      <a-table :dataSource="dictRows" :columns="dictEditCols" rowKey="column_name" size="small" :pagination="false">
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'column_name'">
            <span class="mono-text" style="color: var(--text-primary)">{{ record.column_name }}</span>
          </template>
          <template v-else-if="column.key === 'data_type'">
            <span class="dc-code-chip">{{ record.data_type }}</span>
          </template>
          <template v-else-if="column.key === 'cn_name'">
            <a-input v-model:value="record.cn_name" size="small" />
          </template>
          <template v-else-if="column.key === 'sensitivity'">
            <a-select v-model:value="record.sensitivity" size="small" style="width: 100px">
              <a-select-option value="L1">L1 公开</a-select-option>
              <a-select-option value="L2">L2 内部</a-select-option>
              <a-select-option value="L3">L3 敏感</a-select-option>
              <a-select-option value="L4">L4 机密</a-select-option>
            </a-select>
          </template>
          <template v-else-if="column.key === 'default_mask_rule'">
            <a-select v-model:value="record.default_mask_rule" size="small" style="width: 132px">
              <a-select-option value="NONE">不脱敏</a-select-option>
              <a-select-option value="PHONE">手机号掩码</a-select-option>
              <a-select-option value="ID_CARD">身份证掩码</a-select-option>
              <a-select-option value="EMAIL">邮箱掩码</a-select-option>
              <a-select-option value="NAME">姓名掩码</a-select-option>
              <a-select-option value="BANK_CARD">银行卡掩码</a-select-option>
              <a-select-option value="HASH_SHA256">SHA256摘要</a-select-option>
              <a-select-option value="FIXED">固定替换</a-select-option>
              <a-select-option value="NULLIFY">整列置空</a-select-option>
            </a-select>
          </template>
          <template v-else-if="column.key === 'description'">
            <a-input v-model:value="record.description" size="small" />
          </template>
          <template v-else-if="column.key === 'semantics'">
            <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px">
              <span
                class="mono-text"
                :style="{
                  fontSize: '12px',
                  color: semanticSummaryTone(record),
                  overflow: 'hidden',
                  textOverflow: 'ellipsis',
                  whiteSpace: 'nowrap',
                  maxWidth: '148px'
                }"
                :title="semanticSummaryTooltip(record)"
              >
                {{ semanticSummaryLabel(record) }}
              </span>
              <button type="button" class="row-action" @click="openFieldSemanticModal(record)">配置</button>
            </div>
          </template>
        </template>
      </a-table>
    </a-drawer>

    <FieldSemanticModal
      v-model:open="fieldSemModalOpen"
      :resource="dictTarget"
      :column="fieldSemTarget"
      :same-datasource-resources="sameDatasourceResources"
      @apply="applyFieldSemantics"
    />

    <SemanticMetricDrawer
      v-model:open="metricDrawerOpen"
      :resources="resources"
    />

    <!-- ==================== 自动表级血缘抽屉 ==================== -->
    <a-drawer v-model:open="lineageDrawerOpen" :title="lineageTitle" width="84%">
      <LineageGraphPanel v-if="lineageDrawerOpen" :nodeType="lineageFocus.nodeType" :nodeId="lineageFocus.nodeId" />
    </a-drawer>

    <!-- ==================== 资源预览与字段统计抽屉 ==================== -->
    <a-drawer v-model:open="resPreviewOpen" width="82%">
      <template #title>
        <div class="drawer-title-bar">
          <span>数据资源预览与画像 — {{ currentRes?.name || '' }}</span>
          <span v-if="currentRes" class="dc-badge" :class="resTypeTone(currentRes.resource_type)">
            {{ resTypeLabel(currentRes.resource_type) }}
          </span>
        </div>
      </template>
      <a-tabs v-model:activeKey="previewTab" class="dc-workspace-tabs drawer-sub-tabs" @change="onPreviewTabChange">
        <a-tab-pane key="sample" tab="样例数据预览">
          <div class="preview-pane-body">
            <!-- 条件过滤工具栏 -->
            <div class="sample-filter-bar">
              <a-select
                v-model:value="sampleFilter.column"
                size="small"
                allow-clear
                placeholder="选择过滤字段"
                style="width: 175px"
                aria-label="选择过滤字段"
              >
                <a-select-option v-for="col in sampleFieldOptions" :key="col" :value="col">{{ col }}</a-select-option>
              </a-select>
              <a-select v-model:value="sampleFilter.op" size="small" style="width: 112px" aria-label="过滤操作符">
                <a-select-option value="LIKE">包含 (LIKE)</a-select-option>
                <a-select-option value="EQ">等于 (=)</a-select-option>
                <a-select-option value="NE">不等于 (!=)</a-select-option>
                <a-select-option value="GT">大于 (&gt;)</a-select-option>
                <a-select-option value="LT">小于 (&lt;)</a-select-option>
              </a-select>
              <a-input
                v-model:value="sampleFilter.value"
                size="small"
                allow-clear
                placeholder="输入过滤值…"
                style="width: 220px"
                @press-enter="searchSampleData"
              />
              <a-button size="small" type="primary" :loading="sampleLoading" @click="searchSampleData">查询</a-button>
              <a-button size="small" @click="resetSampleFilter">重置</a-button>
              <span class="mono-text tabular-num muted-num" style="margin-left: auto">
                共 {{ sampleTotal.toLocaleString() }} 条记录
              </span>
            </div>

            <a-table
              :dataSource="sampleRows"
              :columns="sampleCols"
              :loading="sampleLoading"
              size="small"
              :scroll="{ x: 'max-content' }"
              :pagination="{
                current: samplePage,
                pageSize: samplePageSize,
                total: sampleTotal,
                showSizeChanger: true,
                pageSizeOptions: ['10', '20', '50', '100'],
                showTotal: (t: number) => `共 ${t} 条`
              }"
              @change="onSampleTableChange"
            />
          </div>
        </a-tab-pane>
        <a-tab-pane key="profile" tab="字段统计画像">
          <div class="preview-pane-body">
            <div style="display: flex; justify-content: flex-end; margin-bottom: 10px">
              <a-button size="small" :loading="profileLoading" @click="loadResourceProfile(true)">
                <template #icon><ReloadOutlined /></template>
                重新计算字段统计
              </a-button>
            </div>
            <ResourceProfilePanel ref="profilePanelRef" :profile="profileData" :loading="profileLoading" />
          </div>
        </a-tab-pane>
      </a-tabs>
    </a-drawer>

    <!-- ==================== 注册 / 编辑数据资源弹窗 ==================== -->
    <a-modal
      v-model:open="resModalOpen"
      :title="editingResId ? '编辑数据资源' : '注册平台数据资源'"
      ok-text="保存"
      cancel-text="取消"
      :confirm-loading="resSaving"
      width="560px"
      @ok="saveResource"
    >
      <a-form layout="vertical">
        <a-row :gutter="12">
          <a-col :span="14">
            <a-form-item label="资源名称" required>
              <a-input v-model:value="resForm.name" placeholder="例如：专题资料目录 / 归档清单 CSV" />
            </a-form-item>
          </a-col>
          <a-col :span="10">
            <a-form-item label="资源类型" required>
              <a-select v-model:value="resForm.resourceType" @change="onResTypeChange">
                <a-select-option value="DB_TABLE">数据库表 (DB_TABLE)</a-select-option>
                <a-select-option value="DATA_FILE">数据文件 (DATA_FILE)</a-select-option>
                <a-select-option value="TABLE_OUTPUT">表输出 (TABLE_OUTPUT)</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>

        <template v-if="resForm.resourceType === 'DATA_FILE'">
          <a-form-item label="关联平台数据文件（支持 CSV / Excel / JSON 预览与统计）" required>
            <a-select
              v-model:value="resForm.fileId"
              show-search
              :filter-option="filterSelectOption"
              placeholder="从非结构化文件库选择数据文件"
            >
              <a-select-option v-for="f in dataFiles" :key="f.id" :value="f.id">
                {{ f.name }} ({{ f.file_type || 'FILE' }})
              </a-select-option>
            </a-select>
          </a-form-item>
        </template>

        <template v-else>
          <a-row :gutter="12">
            <a-col :span="12">
              <a-form-item label="所属数据源" required>
                <a-select v-model:value="resForm.datasourceId" placeholder="选择数据源" @change="loadTablesForDs">
                  <a-select-option v-for="ds in datasources" :key="ds.id" :value="ds.id">
                    {{ ds.name }} ({{ ds.ds_type }})
                  </a-select-option>
                </a-select>
              </a-form-item>
            </a-col>
            <a-col :span="12">
              <a-form-item label="数据表名" required>
                <a-auto-complete
                  v-model:value="resForm.tableName"
                  :options="dsTableOptions"
                  placeholder="选择或输入数据表名"
                  :filter-option="filterAutoComplete"
                />
              </a-form-item>
            </a-col>
          </a-row>
        </template>

        <a-row :gutter="12">
          <a-col :span="10">
            <a-form-item label="资产敏感分级">
              <a-select v-model:value="resForm.sensitivity">
                <a-select-option value="L1">L1 公开</a-select-option>
                <a-select-option value="L2">L2 内部</a-select-option>
                <a-select-option value="L3">L3 敏感</a-select-option>
                <a-select-option value="L4">L4 机密</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="14">
            <a-form-item label="资源说明">
              <a-input v-model:value="resForm.description" placeholder="业务口径、来源说明或更新周期" />
            </a-form-item>
          </a-col>
        </a-row>
      </a-form>
    </a-modal>

    <!-- ==================== API 封装与可视化参数配置弹窗 ==================== -->
    <a-modal
      v-model:open="apiModalOpen"
      :title="editingApiId ? '编辑数据服务 API' : '新建数据服务 API'"
      ok-text="保存配置"
      cancel-text="取消"
      :confirm-loading="apiSaving"
      width="920px"
      @ok="saveApi"
    >
      <a-form layout="vertical">
        <a-row :gutter="12">
          <a-col :span="7">
            <a-form-item label="服务编码 (路径标识)" required>
              <a-input v-model:value="apiForm.serviceCode" :disabled="!!editingApiId" placeholder="catalog_query" class="mono-text" />
            </a-form-item>
          </a-col>
          <a-col :span="7">
            <a-form-item label="服务名称" required>
              <a-input v-model:value="apiForm.name" placeholder="专题目录查询服务" />
            </a-form-item>
          </a-col>
          <a-col :span="5">
            <a-form-item label="服务分类">
              <a-input v-model:value="apiForm.category" placeholder="业务服务" />
            </a-form-item>
          </a-col>
          <a-col :span="5">
            <a-form-item label="请求方式">
              <a-select v-model:value="apiForm.httpMethod">
                <a-select-option value="GET">GET</a-select-option>
                <a-select-option value="POST">POST</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>

        <a-row :gutter="12">
          <a-col :span="10">
            <a-form-item label="绑定本地数据资源" required>
              <a-select
                v-model:value="apiForm.resourceId"
                show-search
                :filter-option="filterSelectOption"
                placeholder="选择已建档的数据资源"
                @change="onApiResourceChange"
              >
                <a-select-option v-for="r in tableResources" :key="r.id" :value="r.id">
                  {{ r.name }} ({{ r.table_name }})
                </a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="7">
            <a-form-item label="封装模式">
              <a-radio-group v-model:value="apiForm.apiMode" style="width: 100%">
                <a-radio-button value="WIZARD">向导单表</a-radio-button>
                <a-radio-button value="SQL">SQL 模板</a-radio-button>
              </a-radio-group>
            </a-form-item>
          </a-col>
          <a-col :span="7">
            <a-form-item label="鉴权模式">
              <a-select v-model:value="apiForm.authMode">
                <a-select-option value="NONE">NONE (公开免签)</a-select-option>
                <a-select-option value="APP_KEY">APP_KEY (密钥)</a-select-option>
                <a-select-option value="APP_SIGN">APP_SIGN (HMAC 防重放)</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>

        <a-form-item v-if="apiForm.apiMode === 'SQL'" label="只读 SQL 模板" required>
          <div class="editor-shell">
            <div class="editor-shell-bar">
              <span class="mono-text">SQL · 支持 #{param} 预编译绑定与 /*[ AND col = #{param} ]*/ 可选条件块</span>
              <span class="dc-badge tone-violet">READ-ONLY</span>
            </div>
            <a-textarea
              v-model:value="apiForm.sqlTemplate"
              :rows="4"
              class="editor-textarea mono-text"
              placeholder="输入只读 SELECT 语句，可通过参数引用已登记的资源字段"
            />
          </div>
        </a-form-item>

        <a-row :gutter="12">
          <a-col :span="6"><a-form-item label="QPS 限流"><a-input-number v-model:value="apiForm.qpsLimit" :min="1" :max="5000" style="width: 100%" /></a-form-item></a-col>
          <a-col :span="6"><a-form-item label="结果缓存(秒)"><a-input-number v-model:value="apiForm.cacheTtlSec" :min="0" :max="86400" style="width: 100%" /></a-form-item></a-col>
          <a-col :span="6"><a-form-item label="查询超时(秒)"><a-input-number v-model:value="apiForm.timeoutSec" :min="1" :max="120" style="width: 100%" /></a-form-item></a-col>
          <a-col :span="6"><a-form-item label="单页上限"><a-input-number v-model:value="apiForm.maxPageSize" :min="10" :max="5000" style="width: 100%" /></a-form-item></a-col>
        </a-row>

        <!-- 可视化参数 / 返回字段 / 请求头 / 脱敏配置子 Tabs -->
        <a-tabs v-model:activeKey="apiFormSubTab" size="small" class="api-config-tabs">
          <a-tab-pane key="params" :tab="`请求参数 (${apiForm.reqParams.length})`">
            <div class="param-builder-bar">
              <span class="cell-sub-text">直接映射数据表字段，支持多值、必填、自定义操作符与默认值</span>
              <a-space :size="6">
                <a-button size="small" :disabled="!apiResourceCols.length" @click="importParamsFromColumns">
                  从资源字段一键导入
                </a-button>
                <a-button size="small" type="primary" ghost @click="addReqParamRow">
                  <template #icon><PlusOutlined /></template>
                  添加参数
                </a-button>
              </a-space>
            </div>
            <div class="param-rows-wrap">
              <div v-if="apiForm.reqParams.length" class="param-grid-head">
                <span>参数名</span>
                <span>映射字段</span>
                <span>类型</span>
                <span>操作符</span>
                <span style="text-align: center">多值</span>
                <span style="text-align: center">必填</span>
                <span>默认值</span>
                <span />
              </div>
              <div v-for="(p, idx) in apiForm.reqParams" :key="idx" class="param-grid-row">
                <a-input v-model:value="p.name" size="small" placeholder="param" class="mono-text" />
                <a-auto-complete
                  v-model:value="p.field"
                  size="small"
                  :options="apiResourceColOptions"
                  placeholder="数据列名"
                  :filter-option="filterAutoComplete"
                />
                <a-select v-model:value="p.dataType" size="small">
                  <a-select-option value="STRING">STRING</a-select-option>
                  <a-select-option value="NUMBER">NUMBER</a-select-option>
                  <a-select-option value="DATE">DATE</a-select-option>
                  <a-select-option value="BOOLEAN">BOOLEAN</a-select-option>
                </a-select>
                <a-select v-model:value="p.op" size="small">
                  <a-select-option value="EQ">等于 (=)</a-select-option>
                  <a-select-option value="NE">不等 (!=)</a-select-option>
                  <a-select-option value="GT">大于 (&gt;)</a-select-option>
                  <a-select-option value="GTE">大于等于 (&gt;=)</a-select-option>
                  <a-select-option value="LT">小于 (&lt;)</a-select-option>
                  <a-select-option value="LTE">小于等于 (&lt;=)</a-select-option>
                  <a-select-option value="LIKE">模糊包含</a-select-option>
                  <a-select-option value="PREFIX_LIKE">前缀匹配</a-select-option>
                  <a-select-option value="IN">集合 (IN)</a-select-option>
                  <a-select-option value="BETWEEN">范围 (BETWEEN)</a-select-option>
                </a-select>
                <div style="text-align: center">
                  <a-switch v-model:checked="p.multiValue" size="small" @change="(v: boolean) => { if (v && p.op === 'EQ') p.op = 'IN' }" />
                </div>
                <div style="text-align: center">
                  <a-switch v-model:checked="p.required" size="small" />
                </div>
                <a-input v-model:value="p.defaultVal" size="small" placeholder="可选默认值" />
                <button type="button" class="row-action danger" title="移除参数" @click="apiForm.reqParams.splice(idx, 1)">删</button>
              </div>
              <div v-if="!apiForm.reqParams.length" class="param-empty-hint">
                暂未定义请求参数（无参时默认支持分页查询 <code>page</code> / <code>pageSize</code>）
              </div>
            </div>
          </a-tab-pane>

          <a-tab-pane key="resp" :tab="`返回参数 (${apiForm.respFields.length || '全部'})`">
            <div class="param-builder-bar">
              <span class="cell-sub-text">选择接口返回的数据字段，留空则默认返回数据资源全部字段</span>
              <a-space :size="6">
                <a-button size="small" :disabled="!apiResourceCols.length" @click="apiForm.respFields = apiResourceCols.map((c) => c.column_name)">全选</a-button>
                <a-button size="small" @click="apiForm.respFields = []">清空（返回全部）</a-button>
              </a-space>
            </div>
            <a-select
              v-model:value="apiForm.respFields"
              mode="tags"
              style="width: 100%"
              placeholder="选择或输入返回字段名（留空默认返回全部字段）"
              :options="apiResourceColOptions"
            />
          </a-tab-pane>

          <a-tab-pane key="headers" :tab="`请求头 (${apiForm.headers.length})`">
            <div class="param-builder-bar">
              <span class="cell-sub-text">定义接口调用约定的自定义请求头（将同步体现在文档与门户说明中）</span>
              <a-button size="small" type="primary" ghost @click="apiForm.headers.push({ name: '', value: '', required: false, description: '' })">
                <template #icon><PlusOutlined /></template>
                添加请求头
              </a-button>
            </div>
            <div class="param-rows-wrap">
              <div v-for="(h, idx) in apiForm.headers" :key="idx" class="header-grid-row">
                <a-input v-model:value="h.name" size="small" placeholder="Header 名称，如 X-Tenant-Id" class="mono-text" />
                <a-input v-model:value="h.value" size="small" placeholder="示例值 / 默认值" class="mono-text" />
                <a-input v-model:value="h.description" size="small" placeholder="用途说明" />
                <a-checkbox v-model:checked="h.required">必填</a-checkbox>
                <button type="button" class="row-action danger" @click="apiForm.headers.splice(idx, 1)">删</button>
              </div>
              <div v-if="!apiForm.headers.length" class="param-empty-hint">
                未配置额外请求头（鉴权头 <code>X-App-Key</code> / <code>X-Signature</code> 由网关自动管理）
              </div>
            </div>
          </a-tab-pane>

          <a-tab-pane key="masking" :tab="`动态脱敏 (${apiForm.masking.length})`">
            <div class="param-builder-bar">
              <span class="cell-sub-text">针对接口响应中的敏感字段动态执行掩码或哈希脱敏（优先于资源默认策略）</span>
              <a-button size="small" type="primary" ghost @click="apiForm.masking.push({ field: '', strategy: 'PHONE' })">
                <template #icon><PlusOutlined /></template>
                添加脱敏规则
              </a-button>
            </div>
            <div class="param-rows-wrap">
              <div v-for="(m, idx) in apiForm.masking" :key="idx" class="mask-grid-row">
                <a-auto-complete
                  v-model:value="m.field"
                  size="small"
                  :options="apiResourceColOptions"
                  placeholder="脱敏字段名"
                  :filter-option="filterAutoComplete"
                />
                <a-select v-model:value="m.strategy" size="small">
                  <a-select-option value="PHONE">PHONE · 手机号掩码</a-select-option>
                  <a-select-option value="ID_CARD">ID_CARD · 身份证掩码</a-select-option>
                  <a-select-option value="EMAIL">EMAIL · 邮箱掩码</a-select-option>
                  <a-select-option value="NAME">NAME · 姓名掩码</a-select-option>
                  <a-select-option value="BANK_CARD">BANK_CARD · 银行卡掩码</a-select-option>
                  <a-select-option value="HASH_SHA256">HASH_SHA256 · SHA256 摘要</a-select-option>
                  <a-select-option value="FIXED">FIXED · 固定替换</a-select-option>
                  <a-select-option value="NULLIFY">NULLIFY · 整列置空</a-select-option>
                </a-select>
                <button type="button" class="row-action danger" @click="apiForm.masking.splice(idx, 1)">删</button>
              </div>
              <div v-if="!apiForm.masking.length" class="param-empty-hint">
                暂未配置接口级动态脱敏规则（仍自动继承数据资源字典中配置的默认脱敏策略）
              </div>
            </div>
          </a-tab-pane>
        </a-tabs>
      </a-form>
    </a-modal>

    <!-- ==================== 上传接口文档弹窗 ==================== -->
    <a-modal
      v-model:open="docModalOpen"
      :title="`上传接口文档 - ${docTarget?.name || ''}`"
      ok-text="上传并绑定"
      cancel-text="取消"
      :confirm-loading="docUploading"
      width="500px"
      @ok="submitApiDocUpload"
    >
      <div v-if="docTarget?.doc_file_id" class="existing-doc-bar">
        <span>当前已绑定文档：<strong>{{ docTarget.doc_file_name || `文件 #${docTarget.doc_file_id}` }}</strong></span>
        <button type="button" class="row-action primary" @click="downloadApiDoc(docTarget.doc_file_id)">下载查看</button>
      </div>
      <a-upload-dragger
        :file-list="docFileList"
        :before-upload="beforeDocUpload"
        :max-count="1"
        @remove="() => { docFileList = [] }"
      >
        <p class="ant-upload-drag-icon"><InboxOutlined /></p>
        <p class="ant-upload-text">点击或拖拽接口说明文档到此处</p>
        <p class="ant-upload-hint">支持 PDF、Word (.docx)、Markdown (.md)、OpenAPI YAML/JSON 等格式</p>
      </a-upload-dragger>
    </a-modal>

    <!-- ==================== API 调试弹窗 ==================== -->
    <a-modal v-model:open="debugModalOpen" :title="`接口在线试调 - ${debugTarget?.name || ''}`" :footer="null" width="820px">
      <div v-if="debugTarget" class="debug-endpoint-banner">
        <span class="dc-badge" :class="httpMethodTone(debugTarget.http_method)">
          {{ (debugTarget.http_method || 'GET').toUpperCase() }}
        </span>
        <span class="dc-code-chip">/open-api/{{ debugTarget.service_code }}</span>
        <span class="dc-badge tone-violet">{{ debugTarget.auth_mode || 'NONE' }}</span>
        <div style="margin-left: auto; display: flex; align-items: center; gap: 10px">
          <a-checkbox v-model:checked="debugMask">启用脱敏</a-checkbox>
          <a-button type="primary" size="small" :loading="debugRunning" @click="runApiDebug">执行调试</a-button>
        </div>
      </div>

      <!-- 动态表单参数输入（从 req_params_json 自动生成） -->
      <div v-if="debugParamDefs.length" class="debug-param-form">
        <a-row :gutter="[10, 8]">
          <a-col v-for="p in debugParamDefs" :key="p.name" :span="12">
            <div class="debug-param-item">
              <label class="debug-param-label">
                <span class="mono-text">{{ p.name }}</span>
                <span class="dc-badge tone-slate" style="font-size: 10px; height: 17px; padding: 0 5px">{{ p.op || 'EQ' }}</span>
                <span v-if="p.required" style="color: #f87171">*</span>
              </label>
              <a-input
                v-model:value="debugParamValues[p.name]"
                size="small"
                :placeholder="p.multiValue ? '多值以英文逗号分隔' : (p.defaultVal ? `默认: ${p.defaultVal}` : `映射列 ${p.field || p.name}`)"
                @press-enter="runApiDebug"
              />
            </div>
          </a-col>
        </a-row>
      </div>

      <div class="debug-controls">
        <a-input-number v-model:value="debugPage" :min="1" size="small" addon-before="页码" style="width: 118px" />
        <a-input-number v-model:value="debugPageSize" :min="1" :max="500" size="small" addon-before="条数" style="width: 126px" />
        <a-input
          v-model:value="debugQueryStr"
          size="small"
          placeholder="附加 Query 参数，如 extraKey=val1&k2=val2"
          class="mono-text"
          style="flex: 1"
          @press-enter="runApiDebug"
        />
      </div>

      <div class="code-panel">
        <div class="code-panel-bar">
          <span class="mono-text">Response · application/json</span>
          <button
            v-if="debugRespText"
            type="button"
            class="row-action primary"
            aria-label="复制调试响应"
            @click="copyText(debugRespText, '已复制调试响应')"
          >
            复制响应
          </button>
        </div>
        <pre class="code-box">{{ debugRespText || '等待执行调试请求…' }}</pre>
      </div>
    </a-modal>

    <!-- ==================== API 版本抽屉 ==================== -->
    <a-drawer v-model:open="versionDrawerOpen" :title="`版本历史与回滚 - ${versionTarget?.name || ''}`" width="540px">
      <a-table :dataSource="apiVersions" :columns="versionCols" rowKey="id" size="small" :pagination="false">
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'version_no'">
            <span class="dc-badge tone-blue tabular-num">v{{ record.version_no }}</span>
          </template>
          <template v-else-if="column.key === 'published_at'">
            <span class="mono-text tabular-num muted-num">{{ catalogTime(record.published_at) }}</span>
          </template>
          <template v-else-if="column.key === 'actions'">
            <a-popconfirm :title="`确认回滚至 v${record.version_no} 并重新发布？`" ok-text="确认回滚" cancel-text="取消" @confirm="rollbackVersion(record.version_no)">
              <button type="button" class="row-action primary">回滚此版本</button>
            </a-popconfirm>
          </template>
        </template>
      </a-table>
    </a-drawer>

    <!-- ==================== 新建 / 编辑数据产品弹窗 ==================== -->
    <a-modal
      v-model:open="prodModalOpen"
      :title="editingProdId ? '编辑数据产品' : '发布数据产品'"
      ok-text="保存"
      cancel-text="取消"
      :confirm-loading="prodSaving"
      width="620px"
      @ok="saveProduct"
    >
      <a-form layout="vertical">
        <a-form-item label="产品名称" required>
          <a-input v-model:value="prodForm.name" placeholder="例如：专题资料归档清单" />
        </a-form-item>
        <a-form-item label="产品描述">
          <a-textarea v-model:value="prodForm.description" :rows="2" placeholder="说明面向的业务场景、数据范围与交付方式" />
        </a-form-item>
        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="交付服务类型">
              <a-select v-model:value="prodForm.deliveryType">
                <a-select-option value="API">API 服务</a-select-option>
                <a-select-option value="QUERY">数据查询</a-select-option>
                <a-select-option value="DOWNLOAD">文件下载</a-select-option>
                <a-select-option value="PUSH">数据推送</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="访问策略">
              <a-select v-model:value="prodForm.accessPolicy">
                <a-select-option value="PUBLIC">公开直用</a-select-option>
                <a-select-option value="APPROVAL">需审批订阅</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>
        <a-form-item label="SLA 服务承诺">
          <a-input v-model:value="prodForm.slaDesc" placeholder="例如：T+1 更新 / 99.5% 可用性" />
        </a-form-item>
        <a-form-item label="组合封装数据服务（可多选）">
          <a-select v-model:value="prodForm.serviceIds" mode="multiple" placeholder="选择一个或多个数据服务 API">
            <a-select-option v-for="a in apis" :key="a.id" :value="a.id">
              {{ a.name }} (/open-api/{{ a.service_code }})
            </a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="多维标签分类（可多选）">
          <a-select v-model:value="prodForm.tagIds" mode="multiple" placeholder="按业务领域、数据类型、使用场景等维度打标">
            <a-select-opt-group v-for="grp in groupedTags" :key="grp.dimension" :label="grp.label">
              <a-select-option v-for="t in grp.items" :key="t.id" :value="t.id">{{ t.name }}</a-select-option>
            </a-select-opt-group>
          </a-select>
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- ==================== 编辑标签弹窗 ==================== -->
    <a-modal
      v-model:open="editTagModalOpen"
      title="编辑多维标签"
      ok-text="保存修改"
      cancel-text="取消"
      :confirm-loading="tagSaving"
      width="420px"
      @ok="submitEditTag"
    >
      <a-form layout="vertical">
        <a-form-item label="所属维度" required>
          <a-auto-complete
            v-model:value="editTagForm.dimension"
            :options="dimensionOptions"
            placeholder="DOMAIN / DATA_TYPE / SCENE 或自定义维度"
          />
        </a-form-item>
        <a-form-item label="标签名称" required>
          <a-input v-model:value="editTagForm.name" />
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- ==================== 新建 / 编辑定时推送任务弹窗 ==================== -->
    <a-modal
      v-model:open="pushModalOpen"
      :title="editingPushId ? '编辑定时推送任务' : '新建 Quartz 定时增量推送任务'"
      ok-text="保存任务"
      cancel-text="取消"
      :confirm-loading="pushSaving"
      width="620px"
      @ok="savePushJob"
    >
      <a-form layout="vertical">
        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="任务名称" required>
              <a-input v-model:value="pushForm.name" placeholder="例如：定时同步资料发布记录" />
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="关联数据产品" required>
              <a-select v-model:value="pushForm.productId" placeholder="选择已绑定服务的数据产品">
                <a-select-option v-for="p in products" :key="p.id" :value="p.id">{{ p.name }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>
        <a-row :gutter="12">
          <a-col :span="8">
            <a-form-item label="目标通道">
              <a-select v-model:value="pushForm.targetType">
                <a-select-option value="WEBHOOK">Webhook</a-select-option>
                <a-select-option value="KAFKA">Kafka Topic</a-select-option>
                <a-select-option value="DB_TABLE">关系型目标表</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="8">
            <a-form-item label="同步模式">
              <a-select v-model:value="pushForm.syncMode">
                <a-select-option value="FULL">全量推送</a-select-option>
                <a-select-option value="INCREMENTAL">增量水位线</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="8">
            <a-form-item label="水位字段" :extra="pushForm.syncMode === 'INCREMENTAL' ? '来源表须有主键，水位字段不能有空值。更换字段后将重新推送。' : undefined">
              <a-input v-model:value="pushForm.watermarkCol" :disabled="pushForm.syncMode !== 'INCREMENTAL'" placeholder="id / updated_at" class="mono-text" />
            </a-form-item>
          </a-col>
        </a-row>
        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="调度方式">
              <a-select v-model:value="pushForm.scheduleType">
                <a-select-option value="MANUAL">仅手工触发</a-select-option>
                <a-select-option value="CRON">Quartz Cron 定时</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="Cron 表达式">
              <a-input v-model:value="pushForm.cronExpr" :disabled="pushForm.scheduleType !== 'CRON'" placeholder="0 0/10 * * * ?" class="mono-text" />
            </a-form-item>
          </a-col>
        </a-row>

        <template v-if="pushForm.targetType === 'WEBHOOK'">
          <a-row :gutter="12">
            <a-col :span="15">
              <a-form-item label="Webhook URL" required>
                <a-input v-model:value="pushForm.webhookUrl" placeholder="http://127.0.0.1:9000/hook" class="mono-text" />
              </a-form-item>
            </a-col>
            <a-col :span="9">
              <a-form-item label="HMAC 签名密钥（可选）">
                <a-input-password v-model:value="pushForm.webhookSecret" placeholder="留空不签名" />
              </a-form-item>
            </a-col>
          </a-row>
        </template>

        <a-form-item v-if="pushForm.targetType === 'KAFKA'" label="Kafka Topic" required>
          <a-input v-model:value="pushForm.topic" placeholder="dc-product-push" class="mono-text" />
        </a-form-item>

        <template v-if="pushForm.targetType === 'DB_TABLE'">
          <a-row :gutter="12">
            <a-col :span="12">
              <a-form-item label="目标数据源" required>
                <a-select v-model:value="pushForm.targetDatasourceId" placeholder="选择目标数据库" @change="loadPushTargetTables">
                  <a-select-option v-for="ds in datasources" :key="ds.id" :value="ds.id">
                    {{ ds.name }} ({{ ds.ds_type }})
                  </a-select-option>
                </a-select>
              </a-form-item>
            </a-col>
            <a-col :span="12">
              <a-form-item label="目标数据表名" required>
                <a-auto-complete
                  v-model:value="pushForm.targetTableName"
                  :options="pushTargetTableOptions"
                  placeholder="选择或输入目标表名"
                  :filter-option="filterAutoComplete"
                />
              </a-form-item>
            </a-col>
          </a-row>
        </template>

        <a-checkbox v-model:checked="pushForm.enabled">保存后启用定时调度</a-checkbox>
      </a-form>
    </a-modal>

    <!-- ==================== 推送日志抽屉 ==================== -->
    <a-drawer v-model:open="pushLogOpen" title="数据推送执行日志" width="min(880px,100vw)">
      <a-table :dataSource="pushLogs" :loading="loadingPushLogs" :columns="pushLogCols" :scroll="{ x: 720 }" rowKey="id" size="small" :pagination="{ pageSize: 10, hideOnSinglePage: true }">
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'execution'">
            <div v-if="record.job_name">{{ record.job_name }}</div>
            <span class="tabular-num">{{ new Date(record.executed_at).toLocaleString('zh-CN', { hour12: false }) }}</span>
          </template>
          <template v-else-if="column.key === 'status'">
            <span class="glow-pill" :class="record.status === 'SUCCESS' ? 'ok' : 'danger'">
              {{ record.failed_batch ? '第 ' + record.failed_batch + ' 批失败' : record.status === 'SUCCESS' ? '完成' : '失败' }}
            </span>
          </template>
          <template v-else-if="column.key === 'record_count'">
            <strong class="tabular-num">{{ Number(record.record_count || 0).toLocaleString() }}</strong> 条
          </template>
          <template v-else-if="column.key === 'detail'">
            <div v-if="record.error_message" class="push-error">{{ record.error_message }}</div>
            <span v-if="record.new_watermark != null && record.new_watermark === record.prev_watermark">水位 {{ record.new_watermark }}</span>
            <span v-else-if="record.new_watermark != null">水位从 {{ record.prev_watermark ?? '起点' }} 至 {{ record.new_watermark }}</span>
            <span v-else-if="!record.error_message">耗时 {{ record.duration_ms }} ms</span>
          </template>
        </template>
      </a-table>
    </a-drawer>

    <!-- ==================== 审批弹窗 ==================== -->
    <a-modal
      v-model:open="reviewModalOpen"
      :title="reviewForm.action === 'APPROVE' ? '审批通过订阅申请' : '驳回订阅申请'"
      ok-text="确认提交"
      cancel-text="取消"
      :confirm-loading="reviewSaving"
      @ok="submitReview"
    >
      <a-form layout="vertical">
        <template v-if="reviewForm.action === 'APPROVE'">
          <a-row :gutter="12">
            <a-col :span="8"><a-form-item label="授予 QPS"><a-input-number v-model:value="reviewForm.qpsLimit" :min="1" style="width: 100%" /></a-form-item></a-col>
            <a-col :span="8"><a-form-item label="授予日配额"><a-input-number v-model:value="reviewForm.dailyQuota" :min="10" style="width: 100%" /></a-form-item></a-col>
            <a-col :span="8"><a-form-item label="有效期(天)"><a-input-number v-model:value="reviewForm.validDays" :min="1" style="width: 100%" /></a-form-item></a-col>
          </a-row>
        </template>
        <a-form-item label="审批意见"><a-textarea v-model:value="reviewForm.comment" :rows="2" /></a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, watch, nextTick, onMounted, onUnmounted } from 'vue'
import { message } from 'ant-design-vue'
import * as echarts from 'echarts'
import {
  DatabaseOutlined,
  ApiOutlined,
  RocketOutlined,
  AuditOutlined,
  LineChartOutlined,
  ApartmentOutlined,
  ScanOutlined,
  PlusOutlined,
  ReloadOutlined,
  CopyOutlined,
  FileTextOutlined,
  UploadOutlined,
  InboxOutlined,
  EditOutlined,
  SendOutlined
} from '@ant-design/icons-vue'
import http from '../api/http'
import { canReview } from '../api/session'
import { catalogTime, countProductsByTag } from '../components/service/catalogDisplay'
import LineageGraphPanel from '../components/service/LineageGraphPanel.vue'
import ServiceMonitorPanel from '../components/service/ServiceMonitorPanel.vue'
import ResourceProfilePanel from '../components/service/ResourceProfilePanel.vue'
import FieldSemanticModal from '../components/service/FieldSemanticModal.vue'
import SemanticMetricDrawer from '../components/service/SemanticMetricDrawer.vue'
import { usePageAdapter } from '../assistant/usePageAdapter'

// ==================== Top-level State ====================
const activeTab = ref('resources')
const govView = ref<'monitor' | 'push' | 'approvals'>('monitor')

const resources = ref<any[]>([])
const apis = ref<any[]>([])
const products = ref<any[]>([])
const tags = ref<any[]>([])
const datasources = ref<any[]>([])
const dataFiles = ref<any[]>([])
const pushJobs = ref<any[]>([])
const pushLogs = ref<any[]>([])
const subscriptions = ref<any[]>([])
const pendingSubCount = ref(0)
const subFilter = ref('PENDING')

const monitorPanelRef = ref<any>(null)
const profilePanelRef = ref<any>(null)

// ==================== Resource Overview Charts ====================
const resTypeChartRef = ref<HTMLElement | null>(null)
const resSensChartRef = ref<HTMLElement | null>(null)
let resTypeChart: echarts.ECharts | null = null
let resSensChart: echarts.ECharts | null = null

const resourceTypeCounts = computed(() => {
  const cnt = { DB_TABLE: 0, DATA_FILE: 0, TABLE_OUTPUT: 0 }
  for (const r of resources.value) {
    const t = String(r.resource_type || 'DB_TABLE').toUpperCase()
    if (t === 'DATA_FILE') cnt.DATA_FILE++
    else if (t === 'TABLE_OUTPUT') cnt.TABLE_OUTPUT++
    else cnt.DB_TABLE++
  }
  return cnt
})

const highSensitivityCount = computed(() =>
  resources.value.filter((r) => r.sensitivity === 'L3' || r.sensitivity === 'L4').length
)
const publishedApiCount = computed(() => apis.value.filter((a) => (a.status || 'PUBLISHED') === 'PUBLISHED').length)
const documentedApiCount = computed(() => apis.value.filter((a) => Boolean(a.doc_file_id)).length)
const publishedProductCount = computed(() => products.value.filter((p) => Boolean(p.published)).length)

const darkTooltip = {
  backgroundColor: '#1c1e23',
  borderColor: '#2e313b',
  borderWidth: 1,
  textStyle: { color: '#e9eff8', fontSize: 12 }
}

const renderResourceCharts = () => {
  if (activeTab.value !== 'resources') return
  // Chart 1: Resource Type Donut
  if (resTypeChartRef.value) {
    resTypeChart?.dispose()
    resTypeChart = echarts.init(resTypeChartRef.value)
    const c = resourceTypeCounts.value
    const pieData = [
      { name: '数据库表', value: c.DB_TABLE, key: 'DB_TABLE', itemStyle: { color: '#6aa1ff' } },
      { name: '数据文件', value: c.DATA_FILE, key: 'DATA_FILE', itemStyle: { color: '#2dd4bf' } },
      { name: '表输出', value: c.TABLE_OUTPUT, key: 'TABLE_OUTPUT', itemStyle: { color: '#a78bfa' } }
    ]
    resTypeChart.setOption({
      backgroundColor: 'transparent',
      tooltip: { trigger: 'item', ...darkTooltip, formatter: '{b}: {c} 项 ({d}%)' },
      legend: {
        orient: 'vertical',
        right: 12,
        top: 'middle',
        textStyle: { color: '#c4d2e8', fontSize: 12 },
        itemWidth: 10,
        itemHeight: 10
      },
      series: [
        {
          type: 'pie',
          radius: ['52%', '76%'],
          center: ['36%', '50%'],
          avoidLabelOverlap: true,
          label: {
            show: true,
            position: 'center',
            formatter: () => `{num|${resources.value.length}}\n{lbl|资源总数}`,
            rich: {
              num: { fontSize: 18, fontWeight: 700, color: '#f1f5f9', lineHeight: 22 },
              lbl: { fontSize: 11, color: '#8ea3c2', lineHeight: 16 }
            }
          },
          labelLine: { show: false },
          data: pieData
        }
      ]
    })
    resTypeChart.on('click', (params: any) => {
      const k = params?.data?.key
      if (k) {
        resTypeFilter.value = resTypeFilter.value === k ? 'ALL' : k
      }
    })
  }

  // Chart 2: Sensitivity Level Bar
  if (resSensChartRef.value) {
    resSensChart?.dispose()
    resSensChart = echarts.init(resSensChartRef.value)
    const levels = ['L1', 'L2', 'L3', 'L4']
    const labels = ['L1 公开', 'L2 内部', 'L3 敏感', 'L4 机密']
    const colors = ['#64748b', '#38bdf8', '#f59e0b', '#f87171']
    const counts = levels.map((lv) => resources.value.filter((r) => (r.sensitivity || 'L1') === lv).length)
    resSensChart.setOption({
      backgroundColor: 'transparent',
      tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' }, ...darkTooltip },
      grid: { left: 64, right: 24, top: 14, bottom: 24 },
      xAxis: {
        type: 'value',
        minInterval: 1,
        axisLabel: { color: '#8ea3c2', fontSize: 11 },
        splitLine: { lineStyle: { color: '#272932', type: 'dashed' } }
      },
      yAxis: {
        type: 'category',
        data: labels,
        axisLabel: { color: '#c4d2e8', fontSize: 11.5 },
        axisLine: { lineStyle: { color: '#2a2d36' } }
      },
      series: [
        {
          type: 'bar',
          barMaxWidth: 16,
          data: counts.map((v, i) => ({
            value: v,
            itemStyle: { color: colors[i], borderRadius: [0, 4, 4, 0] }
          })),
          label: { show: true, position: 'right', color: '#c4d2e8', fontSize: 11 }
        }
      ]
    })
  }
}

const handleResize = () => {
  resTypeChart?.resize()
  resSensChart?.resize()
  monitorPanelRef.value?.resize?.()
  profilePanelRef.value?.resize?.()
}

// ==================== Helpers ====================
const resTypeLabel = (t?: string) =>
  ({ DB_TABLE: '数据库表', DATA_FILE: '数据文件', TABLE_OUTPUT: '表输出' }[String(t || 'DB_TABLE').toUpperCase()] || t || '数据库表')
const resTypeTone = (t?: string) =>
  ({ DB_TABLE: 'tone-blue', DATA_FILE: 'tone-emerald', TABLE_OUTPUT: 'tone-violet' }[String(t || 'DB_TABLE').toUpperCase()] || 'tone-blue')
const dimLabel = (d: string) => ({ DOMAIN: '业务领域', DATA_TYPE: '数据类型', SCENE: '使用场景' }[d] || d)
const dimTone = (d: string) => ({ DOMAIN: 'tone-blue', DATA_TYPE: 'tone-cyan', SCENE: 'tone-violet' }[d] || 'tone-emerald')
const deliveryLabel = (t: string) => ({ API: 'API 服务', QUERY: '数据查询', DOWNLOAD: '文件下载', PUSH: '数据推送' }[t] || t)
const deliveryTone = (t: string) => ({ API: 'tone-blue', QUERY: 'tone-cyan', DOWNLOAD: 'tone-emerald', PUSH: 'tone-violet' }[t] || 'tone-slate')
const sensTone = (s: string) => ({ L4: 'tone-rose', L3: 'tone-amber', L2: 'tone-cyan', L1: 'tone-slate' }[s] || 'tone-slate')
const apiStatusTone = (s: string) => ({ PUBLISHED: 'ok', DRAFT: 'muted', DEPRECATED: 'warn', OFFLINE: 'danger' }[s] || 'ok')
const apiStatusLabel = (s: string) => ({ PUBLISHED: '已发布', DRAFT: '草稿', DEPRECATED: '已弃用', OFFLINE: '已下线' }[s] || s || '已发布')
const subStatusTone = (s: string) => ({ APPROVED: 'ok', PENDING: 'warn', REJECTED: 'danger', REVOKED: 'muted' }[s] || 'info')
const subStatusLabel = (s: string) => ({ APPROVED: '已通过', PENDING: '待审批', REJECTED: '已驳回', REVOKED: '已吊销' }[s] || s)
const pushTargetLabel = (t: string) => ({ WEBHOOK: 'Webhook', KAFKA: 'Kafka', DB_TABLE: '关系型目标表' }[t] || t)
const truncateText = (s: string, max: number) => (s.length > max ? s.slice(0, max) + '…' : s)

const httpMethodTone = (method?: string) => {
  const m = String(method || 'GET').toUpperCase()
  if (m === 'POST') return 'tone-blue'
  if (m === 'PUT' || m === 'PATCH') return 'tone-amber'
  if (m === 'DELETE') return 'tone-rose'
  return 'tone-emerald'
}

const filterSelectOption = (input: string, option: any) =>
  String(option?.children?.[0]?.children || option?.label || option?.value || '').toLowerCase().includes(input.toLowerCase())

const filterAutoComplete = (input: string, option: any) =>
  String(option?.value || '').toLowerCase().includes(input.toLowerCase())

const copyText = async (text: string, okMsg = '已复制到剪贴板') => {
  try {
    await navigator.clipboard.writeText(text)
    message.success(okMsg)
  } catch {
    const ta = document.createElement('textarea')
    ta.value = text
    ta.style.position = 'fixed'
    ta.style.opacity = '0'
    document.body.appendChild(ta)
    ta.select()
    document.execCommand('copy')
    document.body.removeChild(ta)
    message.success(okMsg)
  }
}

const safeParseArray = (val: any): any[] => {
  if (val?.type === 'jsonb') val = val.value
  if (Array.isArray(val)) return val
  if (typeof val === 'string' && val.trim()) {
    try {
      const parsed = JSON.parse(val)
      return Array.isArray(parsed) ? parsed : []
    } catch {
      return []
    }
  }
  return []
}

const safeParseObject = (val: any): Record<string, any> => {
  if (val?.type === 'jsonb') val = val.value
  if (val && typeof val === 'object' && !Array.isArray(val)) return val
  if (typeof val === 'string' && val.trim()) {
    try {
      const parsed = JSON.parse(val)
      return parsed && typeof parsed === 'object' ? parsed : {}
    } catch {
      return {}
    }
  }
  return {}
}

// ==================== Filters & Computed Lists ====================
const resTypeFilter = ref('ALL')
const resKeyword = ref('')
const resTypeFilterOptions = computed(() => [
  { label: `全部 (${resources.value.length})`, value: 'ALL' },
  { label: `数据库表 (${resourceTypeCounts.value.DB_TABLE})`, value: 'DB_TABLE' },
  { label: `数据文件 (${resourceTypeCounts.value.DATA_FILE})`, value: 'DATA_FILE' },
  { label: `表输出 (${resourceTypeCounts.value.TABLE_OUTPUT})`, value: 'TABLE_OUTPUT' }
])

const filteredResources = computed(() => {
  const kw = resKeyword.value.trim().toLowerCase()
  return resources.value.filter((r) => {
    const t = String(r.resource_type || 'DB_TABLE').toUpperCase()
    if (resTypeFilter.value !== 'ALL' && t !== resTypeFilter.value) return false
    if (kw) {
      const hay = `${r.name || ''} ${r.table_name || ''} ${r.file_name || ''} ${r.datasource_name || ''} ${r.description || ''}`.toLowerCase()
      if (!hay.includes(kw)) return false
    }
    return true
  })
})

const tableResources = computed(() =>
  resources.value.filter((r) => String(r.resource_type || 'DB_TABLE').toUpperCase() !== 'DATA_FILE')
)

const apiKeyword = ref('')
const apiCategoryFilter = ref<string | undefined>(undefined)
const apiStatusFilter = ref<string | undefined>(undefined)
const apiCategories = computed(() =>
  Array.from(new Set(apis.value.map((a) => a.category).filter(Boolean))) as string[]
)
const filteredApis = computed(() => {
  const kw = apiKeyword.value.trim().toLowerCase()
  return apis.value.filter((a) => {
    if (apiCategoryFilter.value && a.category !== apiCategoryFilter.value) return false
    if (apiStatusFilter.value && (a.status || 'PUBLISHED') !== apiStatusFilter.value) return false
    if (kw) {
      const hay = `${a.name || ''} ${a.service_code || ''} ${a.category || ''} ${a.resource_name || ''}`.toLowerCase()
      if (!hay.includes(kw)) return false
    }
    return true
  })
})

const prodDeliveryFilter = ref('ALL')
const filteredProducts = computed(() => {
  if (prodDeliveryFilter.value === 'ALL') return products.value
  return products.value.filter((p) => p.delivery_type === prodDeliveryFilter.value)
})

const presetDims = ['DOMAIN', 'DATA_TYPE', 'SCENE']
const customDimensions = computed(() =>
  Array.from(new Set(tags.value.map((t) => t.dimension).filter((d) => d && !presetDims.includes(d)))) as string[]
)
const dimensionOptions = computed(() => [
  { value: 'DOMAIN', label: 'DOMAIN (业务领域)' },
  { value: 'DATA_TYPE', label: 'DATA_TYPE (数据类型)' },
  { value: 'SCENE', label: 'SCENE (使用场景)' },
  ...customDimensions.value.map((d) => ({ value: d, label: d }))
])
const tagProductCounts = computed(() => countProductsByTag(products.value))
const groupedTags = computed(() => {
  const map = new Map<string, any[]>()
  for (const t of tags.value) {
    const dim = t.dimension || 'DOMAIN'
    if (!map.has(dim)) map.set(dim, [])
    map.get(dim)!.push(t)
  }
  const orderedDims = [
    ...presetDims.filter((d) => map.has(d)),
    ...Array.from(map.keys()).filter((d) => !presetDims.includes(d))
  ]
  return orderedDims.map((dimension) => ({ dimension, label: dimLabel(dimension), items: map.get(dimension) || [] }))
})

const govViewOptions = computed(() => [
  { label: '调用监控与统计', value: 'monitor' },
  { label: `定时推送任务 (${pushJobs.value.length})`, value: 'push' },
  { label: `订阅审批中心 (${pendingSubCount.value} 待审)`, value: 'approvals' }
])
const govViewHint = computed(() => {
  if (govView.value === 'push') return '面向数据产品的 Quartz 定时增量同步通道'
  if (govView.value === 'approvals') return '消费者应用对需审批数据产品的订阅授权管理'
  return 'API 调用次数、分类占比、排行趋势、耗时分布与明细日志审计'
})

// ==================== Table Column Definitions ====================
const resCols = [
  { title: 'ID', key: 'id', width: 68 },
  { title: '资源名称', key: 'name' },
  { title: '类型 / 分级', key: 'resource_type', width: 175 },
  { title: '数据来源定位', key: 'locator', width: 280 },
  { title: '操作', key: 'actions', width: 290, align: 'right' as const }
]
const apiCols = [
  { title: '服务名称 / 分类', key: 'name', width: 195 },
  { title: '网关端点', key: 'endpoint' },
  { title: '模式 / 鉴权', key: 'mode', width: 170 },
  { title: '接口文档', key: 'doc', width: 145 },
  { title: '状态 / 版本', key: 'status', width: 142 },
  { title: '限流 / 缓存', key: 'qps', width: 140 },
  { title: '操作', key: 'actions', width: 320, align: 'right' as const }
]
const prodCols = [
  { title: '产品名称 / 编码', key: 'name' },
  { title: '交付类型', key: 'delivery_type', width: 96 },
  { title: '标签', key: 'tags', width: 145 },
  { title: '策略', key: 'access_policy', width: 76 },
  { title: '状态', key: 'status', width: 88 },
  { title: '操作', key: 'actions', width: 142, align: 'right' as const }
]
const pushJobCols = [
  { title: '任务名', dataIndex: 'name' },
  { title: '数据产品', dataIndex: 'product_name' },
  { title: '目标通道', key: 'target_type', width: 120 },
  { title: '同步模式', key: 'sync_mode', width: 165 },
  { title: '当前水位', key: 'watermark_val', width: 115 },
  { title: '调度', key: 'cron_expr', width: 145 },
  { title: '启停', key: 'enabled', width: 72 },
  { title: '操作', key: 'actions', width: 215, align: 'right' as const }
]
const approvalCols = [
  { title: '数据产品', dataIndex: 'product_name' },
  { title: '消费应用', dataIndex: 'app_name', width: 150 },
  { title: '申请人', dataIndex: 'applicant_name', width: 100 },
  { title: '申请用途', dataIndex: 'apply_reason', ellipsis: true },
  { title: '申请额度', key: 'quota', width: 185 },
  { title: '状态', key: 'status', width: 105 },
  { title: '操作', key: 'actions', width: 145, align: 'right' as const }
]
const dictEditCols = [
  { title: '物理列名', key: 'column_name', width: 150 },
  { title: '数据类型', key: 'data_type', width: 112 },
  { title: '业务中文名', key: 'cn_name', width: 150 },
  { title: '敏感分级', key: 'sensitivity', width: 112 },
  { title: '默认脱敏策略', key: 'default_mask_rule', width: 146 },
  { title: '业务说明', key: 'description' },
  { title: '语义 / 关联', key: 'semantics', width: 210 }
]
const versionCols = [
  { title: '版本号', key: 'version_no', width: 84 },
  { title: '发布说明', dataIndex: 'change_note' },
  { title: '发布时间', key: 'published_at', width: 165 },
  { title: '操作', key: 'actions', width: 110, align: 'right' as const }
]
const loadingPushLogs = ref(false)
const pushLogCols = [
  { title: '执行时间', key: 'execution', width: 180 },
  { title: '状态', key: 'status', width: 138 },
  { title: '已确认总数', key: 'record_count', width: 118, align: 'right' },
  { title: '执行详情', key: 'detail' }
]

// ==================== Base Loaders ====================
const loadBase = async () => {
  const [rs, ap, pr, tg, ds, fl] = await Promise.all([
    http.get('/service/resources'),
    http.get('/service/apis'),
    http.get('/service/products'),
    http.get('/service/tags'),
    http.get('/datasources', { params: { category: 'DB' } }),
    http.get('/files').catch(() => [])
  ])
  resources.value = (rs as any[])
  apis.value = (ap as any[])
  products.value = (pr as any[])
  tags.value = (tg as any[])
  datasources.value = ds as any
  dataFiles.value = Array.isArray(fl) ? fl : []
  nextTick(renderResourceCharts)
}

const loadPushJobs = async () => {
  pushJobs.value = ((await http.get('/service/push-jobs')) as any[])
}

const loadSubscriptions = async () => {
  const list = (await http.get('/service/subscriptions', { params: { status: subFilter.value } })) as any[]
  subscriptions.value = list
  if (subFilter.value === 'PENDING') {
    pendingSubCount.value = subscriptions.value.length
  } else {
    const pend = (await http.get('/service/subscriptions', { params: { status: 'PENDING' } }).catch(() => [])) as any[]
    pendingSubCount.value = pend.length
  }
}

// ==================== Tab 1: Scan / Dict / Lineage / Preview & Profile / Resource CRUD ====================
const scanModalOpen = ref(false)
const scanLoading = ref(false)
const scanForm = reactive({ datasourceId: undefined as number | undefined, tablePrefix: '' })
const openScanModal = () => {
  if (!scanForm.datasourceId && datasources.value.length) {
    scanForm.datasourceId = datasources.value[0].id
  }
  scanModalOpen.value = true
}
const runScanDatasource = async () => {
  if (!scanForm.datasourceId) {
    message.warning('请选择要扫描的数据源')
    return
  }
  scanLoading.value = true
  try {
    const res: any = await http.post('/service/resources/scan', scanForm)
    const fkMsg = res.importedForeignKeys ? `、自动导入 ${res.importedForeignKeys} 条物理外键` : ''
    message.success(`扫描完成：同步 ${res.scannedTables} 张表、${res.syncedColumns} 个字段${fkMsg}`)
    scanModalOpen.value = false
    loadBase()
  } finally {
    scanLoading.value = false
  }
}

const dictDrawerOpen = ref(false)
const dictSaving = ref(false)
const dictDirty = ref(false)
const dictTarget = ref<any>(null)
const dictRows = ref<any[]>([])
const fieldSemModalOpen = ref(false)
const fieldSemTarget = ref<any>(null)
const metricDrawerOpen = ref(false)

const sameDatasourceResources = computed(() => {
  const dsId = dictTarget.value?.datasource_id
  if (!dsId) return resources.value
  return resources.value.filter((r) => Number(r.datasource_id) === Number(dsId))
})

const semanticSummaryLabel = (rec: any) => {
  const mode = String(rec?.value_source_type || 'NONE').toUpperCase()
  if (mode === 'FOREIGN_KEY' && rec?.foreign_key?.targetTable) {
    return `→ ${rec.foreign_key.targetTable}.${rec.foreign_key.targetColumn}`
  }
  if (mode === 'MANUAL' && Array.isArray(rec?.enum_values) && rec.enum_values.length > 0) {
    return `枚举 (${rec.enum_values.length}项)`
  }
  if (Array.isArray(rec?.synonyms) && rec.synonyms.length > 0) {
    return `同义词 (${rec.synonyms.length})`
  }
  return '未设置'
}

const semanticSummaryTone = (rec: any) => {
  const label = semanticSummaryLabel(rec)
  return label === '未设置' ? 'var(--text-muted)' : 'var(--color-info)'
}

const semanticSummaryTooltip = (rec: any) => {
  const parts: string[] = []
  if (Array.isArray(rec?.synonyms) && rec.synonyms.length) {
    parts.push(`同义词：${rec.synonyms.join('、')}`)
  }
  const mode = String(rec?.value_source_type || 'NONE').toUpperCase()
  if (mode === 'FOREIGN_KEY' && rec?.foreign_key?.targetTable) {
    const labelCol = rec.foreign_key.targetLabelColumn ? `（展示列: ${rec.foreign_key.targetLabelColumn}）` : ''
    parts.push(`关联：${rec.foreign_key.targetTable}.${rec.foreign_key.targetColumn}${labelCol}`)
  } else if (mode === 'MANUAL' && Array.isArray(rec?.enum_values) && rec.enum_values.length) {
    parts.push(
      `枚举：${rec.enum_values
        .slice(0, 5)
        .map((e: any) => `${e.code}=${e.label || ''}`)
        .join('，')}`,
    )
  }
  return parts.join(' | ') || '点击配置字段同义词、枚举值或外键表关联'
}

const openFieldSemanticModal = (rec: any) => {
  fieldSemTarget.value = rec
  fieldSemModalOpen.value = true
}

const applyFieldSemantics = (patch: Record<string, any>) => {
  if (!fieldSemTarget.value) return
  Object.assign(fieldSemTarget.value, patch)
  dictDirty.value = true
}

const openColumnDict = async (rec: any) => {
  dictTarget.value = rec
  dictDrawerOpen.value = true
  dictDirty.value = false
  dictRows.value = []
  const columns = (await http.get(`/service/resources/${rec.id}/columns`)) as any[]
  rec.dictionary_count = columns.length
  if (dictTarget.value?.id === rec.id) dictRows.value = columns
}
const saveColumnDict = async () => {
  if (!dictTarget.value) return
  dictSaving.value = true
  try {
    await http.put(`/service/resources/${dictTarget.value.id}/columns`, dictRows.value)
    message.success('字段业务字典、语义关联与脱敏策略已保存')
    dictDirty.value = false
    dictDrawerOpen.value = false
    loadBase()
  } finally {
    dictSaving.value = false
  }
}

const lineageDrawerOpen = ref(false)
const lineageTitle = ref('数据血缘图谱')
const lineageFocus = reactive({ nodeType: undefined as string | undefined, nodeId: undefined as number | undefined })
const openFullLineage = () => {
  lineageTitle.value = '全平台数据资产血缘图谱'
  lineageFocus.nodeType = undefined
  lineageFocus.nodeId = undefined
  lineageDrawerOpen.value = true
}
const openResourceLineage = (rec: any) => {
  lineageTitle.value = `资产血缘图谱 - ${rec.name}`
  lineageFocus.nodeType = 'RESOURCE'
  lineageFocus.nodeId = rec.id
  lineageDrawerOpen.value = true
}

// Resource Preview (server-side pagination & filtering) + Field Profile
const resPreviewOpen = ref(false)
const previewTab = ref<'sample' | 'profile'>('sample')
const currentRes = ref<any>(null)
const sampleRows = ref<any[]>([])
const sampleTotal = ref(0)
const samplePage = ref(1)
const samplePageSize = ref(20)
const sampleLoading = ref(false)
const sampleFilter = reactive({ column: undefined as string | undefined, op: 'LIKE', value: '' })
const sampleFieldOptions = ref<string[]>([])

const profileData = ref<any>(null)
const profileLoading = ref(false)
const profileLoadedForId = ref<number | null>(null)

const sampleCols = computed(() => {
  const keys = sampleRows.value.length ? Object.keys(sampleRows.value[0]) : sampleFieldOptions.value
  return keys.map((k) => ({ title: k, dataIndex: k, ellipsis: true, width: 150 }))
})

const fetchSamplePage = async () => {
  if (!currentRes.value) return
  sampleLoading.value = true
  try {
    const payload: any = {
      tableName: currentRes.value.table_name || '',
      page: samplePage.value,
      size: samplePageSize.value
    }
    if (sampleFilter.column && sampleFilter.value.trim()) {
      payload.filterColumn = sampleFilter.column
      payload.filterOp = sampleFilter.op
      payload.filterValue = sampleFilter.value.trim()
    }
    const pv: any = await http.post(`/service/resources/${currentRes.value.id}/preview`, payload)
    sampleRows.value = pv.records || []
    sampleTotal.value = Number(pv.total || 0)
    if (!sampleFieldOptions.value.length && sampleRows.value.length) {
      sampleFieldOptions.value = Object.keys(sampleRows.value[0])
    }
  } finally {
    sampleLoading.value = false
  }
}

const loadResourceProfile = async (force = false) => {
  if (!currentRes.value) return
  if (!force && profileLoadedForId.value === currentRes.value.id && profileData.value) {
    nextTick(() => profilePanelRef.value?.resize?.())
    return
  }
  profileLoading.value = true
  try {
    profileData.value = await http.get(`/service/resources/${currentRes.value.id}/profile`)
    profileLoadedForId.value = currentRes.value.id
    if (!sampleFieldOptions.value.length && profileData.value?.columns?.length) {
      sampleFieldOptions.value = profileData.value.columns.map((c: any) => c.column)
    }
    nextTick(() => profilePanelRef.value?.resize?.())
  } finally {
    profileLoading.value = false
  }
}

const openResourcePreview = async (rec: any) => {
  currentRes.value = rec
  previewTab.value = 'sample'
  samplePage.value = 1
  samplePageSize.value = 20
  sampleFilter.column = undefined
  sampleFilter.op = 'LIKE'
  sampleFilter.value = ''
  sampleFieldOptions.value = []
  profileData.value = null
  profileLoadedForId.value = null
  resPreviewOpen.value = true
  await fetchSamplePage()
}

const searchSampleData = () => {
  samplePage.value = 1
  fetchSamplePage()
}

const resetSampleFilter = () => {
  sampleFilter.column = undefined
  sampleFilter.op = 'LIKE'
  sampleFilter.value = ''
  samplePage.value = 1
  fetchSamplePage()
}

const onSampleTableChange = (pag: any) => {
  samplePage.value = pag.current || 1
  samplePageSize.value = pag.pageSize || 20
  fetchSamplePage()
}

const onPreviewTabChange = (k: string) => {
  if (k === 'profile') {
    loadResourceProfile(false)
  }
}

// Resource Create & Edit
const resModalOpen = ref(false)
const resSaving = ref(false)
const editingResId = ref<number | null>(null)
const dsTables = ref<string[]>([])
const dsTableOptions = computed(() => dsTables.value.map((t) => ({ value: t })))
const resForm = reactive({
  name: '',
  resourceType: 'DB_TABLE',
  datasourceId: undefined as number | undefined,
  tableName: '',
  fileId: undefined as number | undefined,
  sensitivity: 'L1',
  description: ''
})

const loadTablesForDs = async (dsId?: number) => {
  if (!dsId) {
    dsTables.value = []
    return
  }
  try {
    dsTables.value = ((await http.get(`/datasources/${dsId}/tables`)) as string[])
  } catch {
    dsTables.value = []
  }
}

const onResTypeChange = (t: string) => {
  if (t !== 'DATA_FILE' && !resForm.datasourceId && datasources.value.length) {
    resForm.datasourceId = datasources.value[0].id
    loadTablesForDs(resForm.datasourceId)
  }
}

const openCreateResource = () => {
  editingResId.value = null
  const defaultDs = datasources.value[0]?.id
  Object.assign(resForm, {
    name: '',
    resourceType: 'DB_TABLE',
    datasourceId: defaultDs,
    tableName: '',
    fileId: dataFiles.value[0]?.id,
    sensitivity: 'L1',
    description: ''
  })
  if (defaultDs) loadTablesForDs(defaultDs)
  resModalOpen.value = true
}

const openEditResource = (rec: any) => {
  editingResId.value = rec.id
  Object.assign(resForm, {
    name: rec.name || '',
    resourceType: rec.resource_type || 'DB_TABLE',
    datasourceId: rec.datasource_id || datasources.value[0]?.id,
    tableName: rec.table_name || '',
    fileId: rec.file_id || undefined,
    sensitivity: rec.sensitivity || 'L1',
    description: rec.description || ''
  })
  if (resForm.resourceType !== 'DATA_FILE' && resForm.datasourceId) {
    loadTablesForDs(resForm.datasourceId)
  }
  resModalOpen.value = true
}

const saveResource = async () => {
  if (!resForm.name.trim()) {
    message.warning('请输入资源名称')
    return
  }
  if (resForm.resourceType === 'DATA_FILE' && !resForm.fileId) {
    message.warning('请选择关联的数据文件')
    return
  }
  if (resForm.resourceType !== 'DATA_FILE' && (!resForm.datasourceId || !resForm.tableName.trim())) {
    message.warning('请选择数据源并填写数据表名')
    return
  }
  resSaving.value = true
  try {
    const payload = {
      name: resForm.name.trim(),
      resourceType: resForm.resourceType,
      datasourceId: resForm.resourceType === 'DATA_FILE' ? null : resForm.datasourceId,
      tableName: resForm.resourceType === 'DATA_FILE' ? null : resForm.tableName.trim(),
      fileId: resForm.resourceType === 'DATA_FILE' ? resForm.fileId : null,
      sensitivity: resForm.sensitivity,
      description: resForm.description
    }
    if (editingResId.value) {
      await http.put(`/service/resources/${editingResId.value}`, payload)
      message.success('数据资源已更新')
    } else {
      await http.post('/service/resources', payload)
      message.success('数据资源已注册')
    }
    resModalOpen.value = false
    loadBase()
  } finally {
    resSaving.value = false
  }
}

const deleteResource = async (id: number) => {
  await http.delete(`/service/resources/${id}`)
  message.success('数据资源已删除')
  loadBase()
}

// ==================== Tab 2: API CRUD / Visual Params / Doc Upload / Debug ====================
const apiModalOpen = ref(false)
const apiSaving = ref(false)
const apiFormSubTab = ref('params')
const editingApiId = ref<number | null>(null)
const apiResourceCols = ref<any[]>([])
const apiResourceColOptions = computed(() =>
  apiResourceCols.value.map((c) => ({
    value: c.column_name,
    label: c.cn_name ? `${c.column_name} (${c.cn_name})` : c.column_name
  }))
)

const apiForm = reactive({
  serviceCode: '',
  name: '',
  category: '业务服务',
  httpMethod: 'GET',
  resourceId: undefined as number | undefined,
  apiMode: 'WIZARD',
  authMode: 'NONE',
  sqlTemplate: '',
  qpsLimit: 50,
  cacheTtlSec: 0,
  timeoutSec: 30,
  maxPageSize: 1000,
  reqParams: [] as any[],
  respFields: [] as string[],
  headers: [] as any[],
  masking: [] as any[]
})

const loadApiResourceColumns = async (resId?: number) => {
  if (!resId) {
    apiResourceCols.value = []
    return
  }
  try {
    const cols = (await http.get(`/service/resources/${resId}/columns`)) as any[]
    apiResourceCols.value = Array.isArray(cols) ? cols : []
  } catch {
    apiResourceCols.value = []
  }
}

const onApiResourceChange = (resId: number) => {
  loadApiResourceColumns(resId)
}

const addReqParamRow = () => {
  apiForm.reqParams.push({
    name: '',
    field: apiResourceCols.value[0]?.column_name || '',
    dataType: 'STRING',
    op: 'EQ',
    multiValue: false,
    required: false,
    defaultVal: ''
  })
}

const importParamsFromColumns = () => {
  const existing = new Set(apiForm.reqParams.map((p) => p.field))
  let added = 0
  for (const c of apiResourceCols.value.slice(0, 6)) {
    if (existing.has(c.column_name)) continue
    const dt = String(c.data_type || '').toUpperCase()
    const dataType = dt.includes('INT') || dt.includes('NUM') || dt.includes('DEC') || dt.includes('FLOAT') || dt.includes('DOUBLE')
      ? 'NUMBER'
      : dt.includes('DATE') || dt.includes('TIME')
        ? 'DATE'
        : dt.includes('BOOL')
          ? 'BOOLEAN'
          : 'STRING'
    apiForm.reqParams.push({
      name: c.column_name,
      field: c.column_name,
      dataType,
      op: dataType === 'STRING' ? 'LIKE' : 'EQ',
      multiValue: false,
      required: false,
      defaultVal: ''
    })
    added++
  }
  message.success(added ? `已从资源表导入 ${added} 个常用查询参数` : '资源字段已全部导入')
}

const openCreateApi = () => {
  editingApiId.value = null
  apiFormSubTab.value = 'params'
  const firstResId = tableResources.value[0]?.id
  Object.assign(apiForm, {
    serviceCode: '',
    name: '',
    category: '业务服务',
    httpMethod: 'GET',
    resourceId: firstResId,
    apiMode: 'WIZARD',
    authMode: 'NONE',
    sqlTemplate: '',
    qpsLimit: 50,
    cacheTtlSec: 0,
    timeoutSec: 30,
    maxPageSize: 1000,
    reqParams: [],
    respFields: [],
    headers: [],
    masking: []
  })
  if (firstResId) loadApiResourceColumns(firstResId)
  apiModalOpen.value = true
}

const openEditApi = (rec: any) => {
  editingApiId.value = rec.id
  apiFormSubTab.value = 'params'
  const rawParams = safeParseArray(rec.req_params_json).map((p: any) => ({
    name: p.name || '',
    field: p.field || p.name || '',
    dataType: p.dataType || 'STRING',
    op: p.op || 'EQ',
    multiValue: Boolean(p.multiValue),
    required: Boolean(p.required),
    defaultVal: p.defaultVal ?? ''
  }))
  const rawHeaders = safeParseArray(rec.headers_json).map((h: any) => ({
    name: h.name || h.key || '',
    value: h.value ?? '',
    required: Boolean(h.required),
    description: h.description || ''
  }))
  const rawMasking = safeParseArray(rec.masking_json).map((m: any) => ({
    field: m.field || '',
    strategy: m.strategy || 'PHONE'
  }))
  const rawResp = safeParseArray(rec.resp_fields_json).map((x: any) => (typeof x === 'string' ? x : x?.field || x?.name)).filter(Boolean)

  Object.assign(apiForm, {
    serviceCode: rec.service_code,
    name: rec.name,
    category: rec.category || '业务服务',
    httpMethod: (rec.http_method || 'GET').toUpperCase(),
    resourceId: rec.resource_id,
    apiMode: rec.api_mode || 'WIZARD',
    authMode: rec.auth_mode || 'NONE',
    sqlTemplate: rec.sql_template || '',
    qpsLimit: rec.qps_limit ?? 50,
    cacheTtlSec: rec.cache_ttl_sec ?? 0,
    timeoutSec: rec.timeout_sec ?? 30,
    maxPageSize: rec.max_page_size ?? 1000,
    reqParams: rawParams,
    respFields: rawResp,
    headers: rawHeaders,
    masking: rawMasking
  })
  if (rec.resource_id) loadApiResourceColumns(rec.resource_id)
  apiModalOpen.value = true
}

const saveApi = async () => {
  if (!apiForm.serviceCode.trim() || !apiForm.name.trim()) {
    message.warning('请填写服务编码与服务名称')
    return
  }
  if (!apiForm.resourceId) {
    message.warning('请选择关联的数据资源')
    return
  }
  apiSaving.value = true
  try {
    const cleanParams = apiForm.reqParams
      .filter((p) => p.name && p.name.trim())
      .map((p) => ({
        name: p.name.trim(),
        field: (p.field || p.name).trim(),
        dataType: p.dataType || 'STRING',
        op: p.op || 'EQ',
        multiValue: Boolean(p.multiValue),
        required: Boolean(p.required),
        defaultVal: p.defaultVal ?? ''
      }))
    const cleanHeaders = apiForm.headers
      .filter((h) => h.name && h.name.trim())
      .map((h) => ({
        name: h.name.trim(),
        value: h.value ?? '',
        required: Boolean(h.required),
        description: h.description || ''
      }))
    const cleanMasking = apiForm.masking
      .filter((m) => m.field && m.field.trim())
      .map((m) => ({ field: m.field.trim(), strategy: m.strategy || 'PHONE' }))

    const payload = {
      serviceCode: apiForm.serviceCode.trim(),
      name: apiForm.name.trim(),
      category: apiForm.category || '业务服务',
      httpMethod: apiForm.httpMethod || 'GET',
      resourceId: apiForm.resourceId,
      apiMode: apiForm.apiMode,
      authMode: apiForm.authMode,
      sqlTemplate: apiForm.sqlTemplate,
      qpsLimit: apiForm.qpsLimit,
      cacheTtlSec: apiForm.cacheTtlSec,
      timeoutSec: apiForm.timeoutSec,
      maxPageSize: apiForm.maxPageSize,
      reqParams: cleanParams,
      respFields: apiForm.respFields,
      headers: cleanHeaders,
      masking: cleanMasking
    }
    if (editingApiId.value) {
      await http.put(`/service/apis/${editingApiId.value}`, payload)
      message.success('API 配置已保存')
    } else {
      await http.post('/service/apis', payload)
      message.success('API 服务已创建')
    }
    apiModalOpen.value = false
    loadBase()
  } finally {
    apiSaving.value = false
  }
}

const publishApi = async (id: number) => {
  const res: any = await http.post(`/service/apis/${id}/publish`, { changeNote: '工作台手动发布' })
  message.success(`已发布至版本 v${res.version}`)
  loadBase()
}
const offlineApi = async (id: number) => {
  await http.post(`/service/apis/${id}/offline`)
  message.success('服务已下线')
  loadBase()
}
const deleteApi = async (id: number) => {
  await http.delete(`/service/apis/${id}`)
  message.success('API 服务已删除')
  loadBase()
}
const clearCache = async (id: number) => {
  const res: any = await http.delete(`/service/apis/${id}/cache`)
  message.success(`已清理 ${res.removed} 条缓存`)
}

// Upload API Doc
const docModalOpen = ref(false)
const docUploading = ref(false)
const docTarget = ref<any>(null)
const docFileList = ref<any[]>([])

const openDocUpload = (rec: any) => {
  docTarget.value = rec
  docFileList.value = []
  docModalOpen.value = true
}
const beforeDocUpload = (file: any) => {
  docFileList.value = [file]
  return false
}
const submitApiDocUpload = async () => {
  if (!docTarget.value || !docFileList.value.length) {
    message.warning('请先选择要上传的接口文档文件')
    return
  }
  docUploading.value = true
  try {
    const fd = new FormData()
    const rawFile = docFileList.value[0].originFileObj || docFileList.value[0]
    fd.append('file', rawFile)
    await http.post(`/service/apis/${docTarget.value.id}/doc`, fd, {
      headers: { 'Content-Type': 'multipart/form-data' }
    })
    message.success('接口文档上传并绑定成功')
    docModalOpen.value = false
    loadBase()
  } finally {
    docUploading.value = false
  }
}
const downloadApiDoc = (fileId: number) => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/files/${fileId}/download?token=${encodeURIComponent(token)}`, '_blank')
}

// API Debug (dynamic form + raw query string)
const debugModalOpen = ref(false)
const debugRunning = ref(false)
const debugTarget = ref<any>(null)
const debugParamDefs = ref<any[]>([])
const debugParamValues = reactive<Record<string, string>>({})
const debugPage = ref(1)
const debugPageSize = ref(10)
const debugQueryStr = ref('')
const debugMask = ref(true)
const debugRespText = ref('')

const openApiDebug = (rec: any) => {
  debugTarget.value = rec
  debugParamDefs.value = safeParseArray(rec.req_params_json)
  for (const k of Object.keys(debugParamValues)) delete debugParamValues[k]
  for (const p of debugParamDefs.value) {
    debugParamValues[p.name] = p.defaultVal !== undefined && p.defaultVal !== null ? String(p.defaultVal) : ''
  }
  debugPage.value = 1
  debugPageSize.value = 10
  debugQueryStr.value = ''
  debugRespText.value = ''
  debugModalOpen.value = true
  runApiDebug()
}

const runApiDebug = async () => {
  if (!debugTarget.value) return
  debugRunning.value = true
  try {
    const params: Record<string, string> = {
      page: String(debugPage.value || 1),
      pageSize: String(debugPageSize.value || 10)
    }
    for (const p of debugParamDefs.value) {
      const val = debugParamValues[p.name]
      if (val !== undefined && String(val).trim() !== '') {
        params[p.name] = String(val).trim()
      }
    }
    for (const pair of debugQueryStr.value.split('&').filter(Boolean)) {
      const idx = pair.indexOf('=')
      const k = idx >= 0 ? pair.slice(0, idx) : pair
      const v = idx >= 0 ? pair.slice(idx + 1) : ''
      if (k) params[decodeURIComponent(k)] = decodeURIComponent(v)
    }
    const res = await http.post(`/service/apis/${debugTarget.value.id}/debug`, { params, applyMasking: debugMask.value })
    debugRespText.value = JSON.stringify(res, null, 2)
  } finally {
    debugRunning.value = false
  }
}

// Versions
const versionDrawerOpen = ref(false)
const versionTarget = ref<any>(null)
const apiVersions = ref<any[]>([])
const openVersions = async (rec: any) => {
  versionTarget.value = rec
  versionDrawerOpen.value = true
  apiVersions.value = (await http.get(`/service/apis/${rec.id}/versions`)) as any
}
const rollbackVersion = async (ver: number) => {
  if (!versionTarget.value) return
  const res: any = await http.post(`/service/apis/${versionTarget.value.id}/rollback/${ver}`)
  message.success(`已回滚并发布新版本 v${res.version}`)
  openVersions(versionTarget.value)
  loadBase()
}

// ==================== Tab 3: Products & Multi-Dimensional Tags ====================
const tagSaving = ref(false)
const newTag = reactive({ dimensionMode: 'DOMAIN', customDimension: '', name: '' })
const addTag = async () => {
  const dimension = newTag.dimensionMode === '__CUSTOM__' ? newTag.customDimension.trim() : newTag.dimensionMode
  if (!dimension) {
    message.warning('请输入自定义维度名称')
    return
  }
  if (!newTag.name.trim()) {
    message.warning('请输入标签名称')
    return
  }
  tagSaving.value = true
  try {
    await http.post('/service/tags', { dimension, name: newTag.name.trim() })
    message.success('标签已添加')
    newTag.name = ''
    if (newTag.dimensionMode === '__CUSTOM__') {
      newTag.dimensionMode = dimension
      newTag.customDimension = ''
    }
    loadBase()
  } finally {
    tagSaving.value = false
  }
}

const editTagModalOpen = ref(false)
const editingTagId = ref<number | null>(null)
const editTagForm = reactive({ dimension: 'DOMAIN', name: '' })
const openEditTag = (t: any) => {
  editingTagId.value = t.id
  editTagForm.dimension = t.dimension || 'DOMAIN'
  editTagForm.name = t.name || ''
  editTagModalOpen.value = true
}
const submitEditTag = async () => {
  if (!editingTagId.value || !editTagForm.dimension.trim() || !editTagForm.name.trim()) {
    message.warning('请填写完整的维度与标签名')
    return
  }
  tagSaving.value = true
  try {
    await http.put(`/service/tags/${editingTagId.value}`, {
      dimension: editTagForm.dimension.trim(),
      name: editTagForm.name.trim()
    })
    message.success('标签已更新')
    editTagModalOpen.value = false
    loadBase()
  } finally {
    tagSaving.value = false
  }
}
const removeTag = async (id: number) => {
  await http.delete(`/service/tags/${id}`)
  message.success('标签已删除')
  loadBase()
}

const prodModalOpen = ref(false)
const prodSaving = ref(false)
const editingProdId = ref<number | null>(null)
const prodForm = reactive({
  name: '',
  description: '',
  deliveryType: 'API',
  accessPolicy: 'PUBLIC',
  slaDesc: 'T+1 更新 / 99.5% 可用性',
  serviceIds: [] as number[],
  tagIds: [] as number[],
  published: true
})

const openCreateProduct = () => {
  editingProdId.value = null
  Object.assign(prodForm, {
    name: '',
    description: '',
    deliveryType: 'API',
    accessPolicy: 'PUBLIC',
    slaDesc: 'T+1 更新 / 99.5% 可用性',
    serviceIds: [],
    tagIds: [],
    published: true
  })
  prodModalOpen.value = true
}

const openEditProduct = (rec: any) => {
  editingProdId.value = rec.id
  Object.assign(prodForm, {
    name: rec.name || '',
    description: rec.description || '',
    deliveryType: rec.delivery_type || 'API',
    accessPolicy: rec.access_policy || 'PUBLIC',
    slaDesc: rec.sla_desc || 'T+1 更新 / 99.5% 可用性',
    serviceIds: Array.isArray(rec.serviceIds) ? [...rec.serviceIds] : [],
    tagIds: Array.isArray(rec.tags) ? rec.tags.map((t: any) => t.id) : [],
    published: Boolean(rec.published)
  })
  prodModalOpen.value = true
}

const saveProduct = async () => {
  if (!prodForm.name.trim()) {
    message.warning('请输入产品名称')
    return
  }
  prodSaving.value = true
  try {
    if (editingProdId.value) {
      await http.put(`/service/products/${editingProdId.value}`, {
        name: prodForm.name.trim(),
        description: prodForm.description,
        deliveryType: prodForm.deliveryType,
        accessPolicy: prodForm.accessPolicy,
        slaDesc: prodForm.slaDesc,
        serviceIds: prodForm.serviceIds,
        tagIds: prodForm.tagIds
      })
      message.success('数据产品已更新')
    } else {
      await http.post('/service/products', {
        ...prodForm,
        name: prodForm.name.trim()
      })
      message.success('数据产品已发布')
    }
    prodModalOpen.value = false
    loadBase()
  } finally {
    prodSaving.value = false
  }
}

const toggleProductStatus = async (rec: any) => {
  await http.put(`/service/products/${rec.id}`, { status: rec.published ? 'OFFLINE' : 'PUBLISHED' })
  message.success(rec.published ? '已下架' : '已上架')
  loadBase()
}
const deleteProduct = async (id: number) => {
  await http.delete(`/service/products/${id}`)
  message.success('数据产品已删除')
  loadBase()
}

// ==================== Tab 4: Push Jobs & Approvals ====================
const pushModalOpen = ref(false)
const pushSaving = ref(false)
const pushLogOpen = ref(false)
const editingPushId = ref<number | null>(null)
const pushTargetTables = ref<string[]>([])
const pushTargetTableOptions = computed(() => pushTargetTables.value.map((t) => ({ value: t })))

const pushForm = reactive({
  name: '',
  productId: undefined as number | undefined,
  targetType: 'WEBHOOK',
  syncMode: 'FULL',
  watermarkCol: '',
  scheduleType: 'MANUAL',
  cronExpr: '',
  webhookUrl: '',
  webhookSecret: '',
  topic: 'dc-product-push',
  targetDatasourceId: undefined as number | undefined,
  targetTableName: '',
  enabled: false
})

const loadPushTargetTables = async (dsId?: number) => {
  if (!dsId) {
    pushTargetTables.value = []
    return
  }
  try {
    pushTargetTables.value = (await http.get(`/datasources/${dsId}/tables`)) as any
  } catch {
    pushTargetTables.value = []
  }
}

const openCreatePushJob = () => {
  editingPushId.value = null
  const defaultDs = datasources.value[0]?.id
  Object.assign(pushForm, {
    name: '',
    productId: products.value[0]?.id,
    targetType: 'WEBHOOK',
    syncMode: 'FULL',
    watermarkCol: '',
    scheduleType: 'MANUAL',
    cronExpr: '',
    webhookUrl: '',
    webhookSecret: '',
    topic: 'dc-product-push',
    targetDatasourceId: defaultDs,
    targetTableName: '',
    enabled: false
  })
  if (defaultDs) loadPushTargetTables(defaultDs)
  pushModalOpen.value = true
}

const openEditPushJob = (rec: any) => {
  editingPushId.value = rec.id
  const cfg = safeParseObject(rec.target_cfg_json)
  Object.assign(pushForm, {
    name: rec.name || '',
    productId: rec.product_id,
    targetType: rec.target_type || 'WEBHOOK',
    syncMode: rec.sync_mode || 'FULL',
    watermarkCol: rec.watermark_col || '',
    scheduleType: rec.schedule_type || 'MANUAL',
    cronExpr: rec.cron_expr || '',
    webhookUrl: cfg.webhookUrl || '',
    webhookSecret: cfg.secret || '',
    topic: cfg.topic || 'dc-product-push',
    targetDatasourceId: cfg.datasourceId ? Number(cfg.datasourceId) : datasources.value[0]?.id,
    targetTableName: cfg.tableName || '',
    enabled: Boolean(rec.enabled)
  })
  if (pushForm.targetDatasourceId) loadPushTargetTables(pushForm.targetDatasourceId)
  pushModalOpen.value = true
}

const buildPushTargetCfg = () => {
  if (pushForm.targetType === 'WEBHOOK') {
    const cfg: any = { webhookUrl: pushForm.webhookUrl.trim() }
    if (pushForm.webhookSecret.trim()) cfg.secret = pushForm.webhookSecret.trim()
    return cfg
  }
  if (pushForm.targetType === 'DB_TABLE') {
    return { datasourceId: pushForm.targetDatasourceId, tableName: pushForm.targetTableName.trim() }
  }
  return { topic: pushForm.topic.trim() || 'dc-product-push' }
}

const savePushJob = async () => {
  if (!pushForm.name.trim() || !pushForm.productId) {
    message.warning('请填写任务名称并选择数据产品')
    return
  }
  if (pushForm.targetType === 'WEBHOOK' && !pushForm.webhookUrl.trim()) {
    message.warning('请填写 Webhook URL')
    return
  }
  if (pushForm.targetType === 'DB_TABLE' && (!pushForm.targetDatasourceId || !pushForm.targetTableName.trim())) {
    message.warning('请选择目标数据源与目标表名')
    return
  }
  pushSaving.value = true
  try {
    const payload = {
      name: pushForm.name.trim(),
      productId: pushForm.productId,
      targetType: pushForm.targetType,
      syncMode: pushForm.syncMode,
      watermarkCol: pushForm.watermarkCol,
      scheduleType: pushForm.scheduleType,
      cronExpr: pushForm.cronExpr,
      enabled: pushForm.enabled,
      targetCfg: buildPushTargetCfg()
    }
    if (editingPushId.value) {
      await http.put(`/service/push-jobs/${editingPushId.value}`, payload)
      message.success('推送任务已更新')
    } else {
      await http.post('/service/push-jobs', payload)
      message.success('推送任务已创建')
    }
    pushModalOpen.value = false
    loadPushJobs()
  } finally {
    pushSaving.value = false
  }
}

const togglePushJobEnabled = async (rec: any, enabled: boolean) => {
  await http.put(`/service/push-jobs/${rec.id}`, {
    name: rec.name,
    productId: rec.product_id,
    targetType: rec.target_type,
    syncMode: rec.sync_mode,
    watermarkCol: rec.watermark_col,
    scheduleType: rec.schedule_type,
    cronExpr: rec.cron_expr,
    targetCfg: safeParseObject(rec.target_cfg_json),
    enabled
  })
  message.success(enabled ? '推送调度已启用' : '推送调度已停用')
  loadPushJobs()
}

const pushing = reactive(new Set<number>())
const triggerPushJob = async (id: number) => {
  pushing.add(id)
  try {
    const res: any = await http.post(`/service/push-jobs/${id}/trigger`, {}, { timeout: 0 })
    message.success(`推送完成，共 ${res.batchCount} 批，已确认 ${res.recordCount.toLocaleString()} 条`)
  } catch {
    await openPushLogs(id)
  } finally {
    pushing.delete(id)
    loadPushJobs()
  }
}
const deletePushJob = async (id: number) => {
  await http.delete(`/service/push-jobs/${id}`)
  message.success('推送任务已删除')
  loadPushJobs()
}
const openPushLogs = async (jobId?: number) => {
  pushLogOpen.value = true
  loadingPushLogs.value = true
  pushLogs.value = []
  try {
    pushLogs.value = (await http.get('/service/push-logs', { params: jobId ? { jobId } : {} })) as any
  } finally { loadingPushLogs.value = false }
}

// Approvals
const reviewModalOpen = ref(false)
const reviewSaving = ref(false)
const reviewTarget = ref<any>(null)
const reviewForm = reactive({ action: 'APPROVE', qpsLimit: 20, dailyQuota: 10000, validDays: 90, comment: '' })
const openReviewModal = (rec: any, action: string) => {
  reviewTarget.value = rec
  reviewForm.action = action
  reviewForm.qpsLimit = rec.qps_limit || 20
  reviewForm.dailyQuota = rec.daily_quota || 10000
  reviewForm.validDays = 90
  reviewForm.comment = ''
  reviewModalOpen.value = true
}
const submitReview = async () => {
  if (!reviewTarget.value) return
  reviewSaving.value = true
  try {
    await http.post(`/service/subscriptions/${reviewTarget.value.id}/review`, reviewForm)
    message.success(reviewForm.action === 'APPROVE' ? '已批准并生效授权' : '已驳回申请')
    reviewModalOpen.value = false
    loadSubscriptions()
  } finally {
    reviewSaving.value = false
  }
}
const quickRevoke = async (id: number) => {
  await http.post(`/service/subscriptions/${id}/review`, { action: 'REVOKE', comment: '管理员吊销授权' })
  message.success('授权已吊销')
  loadSubscriptions()
}

// ==================== Tab Navigation ====================
const onTabChange = (k: string) => {
  if (k === 'resources') nextTick(renderResourceCharts)
  if (k === 'governance') {
    loadPushJobs()
    loadSubscriptions()
    if (govView.value === 'monitor') {
      nextTick(() => {
        monitorPanelRef.value?.refresh?.()
        monitorPanelRef.value?.resize?.()
      })
    }
  }
}

const onGovViewChange = (v: any) => {
  if (v === 'push') loadPushJobs()
  if (v === 'approvals') loadSubscriptions()
  if (v === 'monitor') {
    nextTick(() => monitorPanelRef.value?.resize?.())
  }
}

watch(resources, () => {
  if (activeTab.value === 'resources') nextTick(renderResourceCharts)
})

onMounted(async () => {
  window.addEventListener('resize', handleResize)
  await Promise.all([loadBase(), loadPushJobs(), loadSubscriptions()])
})

const servicePageRevision = ref(1)
usePageAdapter({
  routeKey: 'service.dev',
  targetRef: () => `service.dev:${activeTab.value}`,
  revision: () => servicePageRevision.value,
  capabilities: ['get_context', 'get_selection', 'open_dialog', 'highlight', 'show_result'],
  getContext: () => ({
    activeTab: activeTab.value,
    govView: govView.value,
    resourceCount: resources.value.length,
    apiCount: apis.value.length,
    productCount: products.value.length,
    pendingSubCount: pendingSubCount.value
  }),
  onCommand: async (action, args) => {
    if (action === 'open_dialog' || action === 'highlight') {
      if (args?.tab) {
        activeTab.value = String(args.tab)
        servicePageRevision.value++
        return { activeTab: activeTab.value }
      }
    }
    if (action === 'show_result') {
      if (args?.message || args?.title) message.info(String(args.message || args.title))
      return { shown: true }
    }
    return { status: 'unsupported' }
  }
})

onUnmounted(() => {
  window.removeEventListener('resize', handleResize)
  resTypeChart?.dispose()
  resSensChart?.dispose()
})
</script>

<style scoped>
.push-error { color: var(--color-error, #fca5a5); overflow-wrap: anywhere; }
.service-dev-shell {
  min-height: calc(100vh - var(--header-height, 60px));
  background: var(--color-surface-1);
}

.service-dev-workspace {
  min-height: calc(100vh - var(--header-height, 60px) - 52px);
}

.tab-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.tab-count {
  font-size: 11px;
  padding: 0 6px;
  height: 18px;
  line-height: 18px;
  border-radius: 999px;
  background: var(--color-border);
  color: var(--color-info);
}

.tab-count.warn-count {
  background: rgba(245, 158, 11, 0.2);
  color: #fbbf24;
}

.toolbar-left-group {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.toolbar-hint {
  font-size: 12.5px;
  color: var(--text-muted);
}

/* Resource Overview Charts */
.resource-overview-strip {
  padding: 14px 18px 4px;
}

.overview-chart-card {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  background: var(--color-surface-1);
  padding: 12px 14px 8px;
}

.overview-chart-box {
  height: 156px;
  width: 100%;
}

.dev-table-wrap {
  padding: 0 4px 12px;
}

.cell-primary-title {
  font-weight: 600;
  color: var(--text-primary);
}

.cell-sub-text {
  font-size: 12px;
  color: var(--text-muted);
}

.muted-num {
  font-size: 12.5px;
  color: var(--text-secondary);
}

.locator-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.locator-icon {
  color: #2dd4bf;
  font-size: 13px;
}

.endpoint-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
}

.doc-cell {
  display: inline-flex;
  align-items: center;
}

.status-ver-cell {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.ver-tag {
  font-size: 11.5px;
  color: var(--text-muted);
}

.action-group {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 4px;
  flex-wrap: wrap;
}

.icon-copy-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  border-radius: 5px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-2);
  color: var(--text-muted);
  cursor: pointer;
  flex-shrink: 0;
  transition: color 0.15s ease, border-color 0.15s ease, background 0.15s ease;
}

.icon-copy-btn:hover {
  color: #ffffff;
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.2);
}

/* Products & Multi-dim Tags */
.products-section-wrap {
  padding: 18px 20px 24px;
}

.panel-box {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  background: var(--color-surface-1);
  overflow: hidden;
}

.mini-tag-list {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}

.tag-panel {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  background: var(--color-surface-1);
  padding: 12px;
  min-height: 280px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.tag-add-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.tag-dim-groups {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.tag-dim-group {
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
}

.tag-dim-group-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 8px;
}

.tag-dim-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
}

.tag-cloud {
  display: flex;
  flex-wrap: wrap;
  gap: 7px;
  align-content: flex-start;
}

.tag-chip-item {
  height: 24px;
  padding: 0 6px 0 8px;
  gap: 5px;
}

.tag-icon-btn {
  background: transparent;
  border: none;
  color: currentColor;
  opacity: 0.72;
  cursor: pointer;
  padding: 0 2px;
  font-size: 11px;
  line-height: 1;
  display: inline-flex;
  align-items: center;
}

.tag-icon-btn.danger {
  font-size: 14px;
}

.tag-icon-btn:hover {
  opacity: 1;
}

/* Governance Subbar */
.gov-subbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
  padding: 12px 18px;
  border-bottom: 1px solid var(--color-border);
  background: var(--color-surface-1);
}

.gov-pane-body {
  min-height: 360px;
}

/* Drawer & Modal */
.drawer-title-bar {
  display: inline-flex;
  align-items: center;
  gap: 10px;
}

.drawer-sub-tabs {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  overflow: hidden;
  background: var(--color-surface-1);
}

.preview-pane-body {
  padding: 14px 16px;
}

.sample-filter-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 12px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
}

.editor-shell {
  border: 1px solid var(--color-border);
  border-radius: 8px;
  overflow: hidden;
  background: var(--color-surface-0);
}

.editor-shell-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 6px 10px;
  background: var(--color-surface-2);
  border-bottom: 1px solid var(--color-border);
  font-size: 11.5px;
  color: var(--text-muted);
}

.editor-textarea {
  background: var(--color-surface-0) !important;
  border: none !important;
  border-radius: 0 !important;
  color: #dbeafe !important;
  font-size: 12.5px;
  line-height: 1.55;
  box-shadow: none !important;
}

/* Visual Parameter Builder */
.api-config-tabs {
  border: 1px solid var(--color-border);
  border-radius: 8px;
  padding: 8px 12px 12px;
  background: var(--color-surface-1);
}

.param-builder-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
}

.param-rows-wrap {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.param-grid-head {
  display: grid;
  grid-template-columns: 115px 135px 96px 132px 44px 44px 1fr 42px;
  gap: 6px;
  font-size: 11.5px;
  color: var(--text-muted);
  padding: 0 2px;
}

.param-grid-row {
  display: grid;
  grid-template-columns: 115px 135px 96px 132px 44px 44px 1fr 42px;
  gap: 6px;
  align-items: center;
}

.header-grid-row {
  display: grid;
  grid-template-columns: 180px 180px 1fr 64px 42px;
  gap: 6px;
  align-items: center;
}

.mask-grid-row {
  display: grid;
  grid-template-columns: 1fr 220px 42px;
  gap: 8px;
  align-items: center;
}

.param-empty-hint {
  text-align: center;
  padding: 16px 8px;
  font-size: 12px;
  color: var(--text-muted);
  border: 1px dashed var(--color-border);
  border-radius: 6px;
}

.existing-doc-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 12px;
  margin-bottom: 12px;
  border-radius: 8px;
  background: rgba(22, 93, 255, 0.12);
  border: 1px solid var(--color-border-strong);
  font-size: 12.5px;
  color: var(--text-primary);
}

/* Debug Modal */
.debug-endpoint-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 8px 12px;
  margin-bottom: 12px;
  border-radius: 8px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
}

.debug-param-form {
  padding: 10px 12px;
  margin-bottom: 10px;
  border-radius: 8px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
}

.debug-param-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.debug-param-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-secondary);
}

.debug-controls {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.code-panel {
  border: 1px solid var(--color-border);
  border-radius: 8px;
  overflow: hidden;
  background: var(--color-surface-0);
}

.code-panel-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 6px 12px;
  background: var(--color-surface-2);
  border-bottom: 1px solid var(--color-border);
  font-size: 11.5px;
  color: var(--text-muted);
}

.code-box {
  background: var(--color-surface-0);
  color: #cfe0ff;
  border: none;
  padding: 12px 14px;
  max-height: 360px;
  overflow: auto;
  font-size: 12px;
  line-height: 1.55;
  margin: 0;
}
</style>
