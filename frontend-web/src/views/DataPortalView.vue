<template>
  <div class="portal-shell">
    <!-- 52px 紧凑单条门户指标带 -->
    <div class="telemetry-strip">
      <div class="telemetry-group">
        <div class="telemetry-item">
          <span class="telemetry-label">已发布产品</span>
          <span class="telemetry-value tabular-num">{{ portalProducts.length }}</span>
          <span class="telemetry-sub tabular-num">
            公开 {{ publicProductCount }} · 审批 {{ approvalProductCount }}
          </span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item">
          <span class="telemetry-label">我的应用</span>
          <span class="telemetry-value tabular-num">{{ myApps.length }}</span>
          <span class="telemetry-sub">AppKey</span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item">
          <span class="telemetry-label">我的订阅</span>
          <span class="telemetry-value tabular-num">{{ mySubs.length }}</span>
          <span class="telemetry-sub tabular-num">已生效 {{ activeSubCount }}</span>
        </div>
        <span class="telemetry-divider" />
        <div class="telemetry-item">
          <span class="telemetry-label">导出与收藏</span>
          <span class="telemetry-value tabular-num">{{ readyExportCount }} / {{ myFavs.length }}</span>
          <span class="telemetry-sub">可下载 / 已收藏</span>
        </div>
      </div>
      <span class="glow-pill info" style="height: 22px">
        <span class="dot" /> SM4 加密密钥 · HMAC-SHA256 签名
      </span>
    </div>

    <div class="workspace-frame portal-workspace">
      <a-tabs v-model:activeKey="activeTab" class="dc-workspace-tabs" @change="onTabChange">
        <!-- ==================== Tab 1: 数据产品门户 ==================== -->
        <a-tab-pane key="market">
          <template #tab>
            <span class="tab-label">
              <AppstoreOutlined />
              <span>数据产品门户</span>
              <span class="tab-count tabular-num">{{ portalProducts.length }}</span>
            </span>
          </template>

          <!-- 紧凑交付形态横向分布条（点击联动筛选） -->
          <div class="delivery-dist-bar">
            <div class="dist-bar-label">
              <span class="dist-title">服务交付形态分布</span>
              <span class="dist-hint">点击色块快速切换筛选</span>
            </div>
            <div class="dist-bar-track" role="group" aria-label="按服务类型分布筛选">
              <button
                v-for="seg in deliveryDistribution"
                :key="seg.type"
                type="button"
                class="dist-seg"
                :class="[`seg-${seg.tone}`, { active: deliveryFilter === seg.type, zero: seg.count === 0 }]"
                :style="{ flexGrow: Math.max(seg.count, 0.35) }"
                :aria-pressed="deliveryFilter === seg.type"
                :title="`${seg.label}：${seg.count} 项 (${seg.pct}%)`"
                @click="toggleDeliveryFilter(seg.type)"
              >
                <span class="dist-seg-dot" />
                <span class="dist-seg-name">{{ seg.label }}</span>
                <span class="dist-seg-count mono-text tabular-num">{{ seg.count }}</span>
              </button>
            </div>
          </div>

          <div class="workspace-toolbar portal-toolbar">
            <div class="portal-toolbar-left">
              <a-input-search
                v-model:value="portalKw"
                placeholder="按产品名称、编码或描述搜索…"
                class="portal-search-input"
                allow-clear
              />
              <a-select v-model:value="sortBy" style="width: 124px" aria-label="排序方式">
                <a-select-option value="latest">最新发布</a-select-option>
                <a-select-option value="subs">最多订阅</a-select-option>
                <a-select-option value="views">最高浏览</a-select-option>
              </a-select>
              <a-button v-if="hasActiveFilter" @click="resetPortalFilter">重置筛选</a-button>
            </div>
            <div class="portal-toolbar-right">
              <span class="catalog-count-hint">
                共匹配 <strong class="tabular-num">{{ filteredPortalProducts.length }}</strong> 项数据产品
              </span>
              <a-button
                v-if="aiStore.capabilities.enabled && aiStore.capabilities.features.dataQuery"
                type="primary"
                data-testid="portal-ai-find-data"
                @click="openCatalogSearchFromPage(portalKw)"
              >
                AI 找数据
              </a-button>
              <a-button @click="loadPortalProducts">
                <template #icon><ReloadOutlined /></template>
                刷新
              </a-button>
            </div>
          </div>

          <div class="portal-split">
            <aside class="portal-facets" aria-label="多维筛选">
              <div class="facet-header">
                <span>多维标签与属性筛选</span>
                <button
                  v-if="hasActiveFilter"
                  type="button"
                  class="row-action primary"
                  style="font-size: 11.5px"
                  @click="resetPortalFilter"
                >清空</button>
              </div>

              <div class="facet-group">
                <div class="facet-group-title">服务交付类型</div>
                <div class="facet-chips" role="group" aria-label="按交付方式筛选">
                  <button
                    v-for="opt in deliveryOptions"
                    :key="opt.value"
                    type="button"
                    class="facet-chip"
                    :class="{ active: deliveryFilter === opt.value }"
                    :aria-pressed="deliveryFilter === opt.value"
                    @click="deliveryFilter = opt.value"
                  >{{ opt.label }}</button>
                </div>
              </div>

              <div class="facet-group">
                <div class="facet-group-title">访问策略</div>
                <div class="facet-chips" role="group" aria-label="按访问策略筛选">
                  <button
                    v-for="opt in accessOptions"
                    :key="opt.value"
                    type="button"
                    class="facet-chip"
                    :class="{ active: accessFilter === opt.value }"
                    :aria-pressed="accessFilter === opt.value"
                    @click="accessFilter = opt.value"
                  >{{ opt.label }}</button>
                </div>
              </div>

              <div v-for="grp in groupedTags" :key="grp.dimension" class="facet-group">
                <div class="facet-group-title">{{ grp.label }}</div>
                <div class="facet-chips">
                  <button
                    v-for="t in grp.items"
                    :key="t.id"
                    type="button"
                    class="facet-chip"
                    :class="{ active: selectedTagIds.includes(t.id) }"
                    :aria-pressed="selectedTagIds.includes(t.id)"
                    @click="toggleTag(t.id, !selectedTagIds.includes(t.id))"
                  >{{ t.name }} ({{ tagProductCounts.get(t.id) || 0 }})</button>
                </div>
              </div>
            </aside>

            <section class="portal-catalog">
              <!-- 已选标签速览条 -->
              <div v-if="selectedTagObjects.length" class="active-tags-strip">
                <span class="active-tags-label">已选标签：</span>
                <span v-for="t in selectedTagObjects" :key="t.id" class="dc-badge tone-blue active-tag-pill">
                  <span>{{ dimLabel(t.dimension) }} · {{ t.name }}</span>
                  <button type="button" class="pill-close-btn" :aria-label="`移除 ${t.name}`" @click="toggleTag(t.id, false)">×</button>
                </span>
              </div>

              <div v-if="filteredPortalProducts.length" class="catalog-grid">
                <article
                  v-for="p in filteredPortalProducts"
                  :key="p.id"
                  class="product-card"
                  @click="openProductDetail(p.id)"
                >
                  <div class="product-card-body">
                    <div class="product-card-head">
                      <div class="product-title-wrap">
                        <span
                          class="dc-glyph"
                          :class="`tone-${deliveryMeta(p.delivery_type).tone}`"
                          aria-hidden="true"
                        >
                          <component :is="deliveryMeta(p.delivery_type).icon" />
                        </span>
                        <div class="product-title-text">
                          <h3 class="product-card-title" :title="p.name">{{ p.name }}</h3>
                          <div class="product-code-row">
                            <span class="dc-code-chip product-code-chip" :title="p.product_code || deliveryHint(p.delivery_type)">
                              {{ p.product_code || deliveryHint(p.delivery_type) }}
                            </span>
                          </div>
                        </div>
                      </div>
                      <div class="product-head-badges">
                        <span class="dc-badge" :class="`tone-${deliveryMeta(p.delivery_type).tone}`">
                          {{ deliveryLabel(p.delivery_type) }}
                        </span>
                        <span class="dc-badge" :class="p.access_policy === 'APPROVAL' ? 'tone-amber' : 'tone-emerald'">
                          {{ p.access_policy === 'APPROVAL' ? '需审批' : '公开' }}
                        </span>
                      </div>
                    </div>

                    <p class="product-card-desc">
                      {{ p.description || '标准化治理后的数据服务产品，支持按需检索、订阅与消费。' }}
                    </p>

                    <dl v-for="svc in p.catalogServices" :key="svc.id" class="catalog-facts">
                      <dt>来源资料</dt><dd>{{ svc.resource_name }}</dd>
                      <dt>关联接口</dt><dd>{{ svc.service_name }}</dd>
                      <dt>字段字典</dt><dd>{{ svc.dictionary_count }} 个已登记字段</dd>
                      <dt>最近发布</dt>
                      <dd>{{ svc.version_no == null ? '暂无版本记录' : `v${svc.version_no} · ${catalogTime(svc.published_at)}` }}</dd>
                    </dl>
                    <div class="product-meta-strip">
                      <span class="meta-item" :title="p.sla_desc || 'T+1 更新 / 99.5% 可用性'">
                        <ClockCircleOutlined class="meta-icon" />
                        <span class="meta-truncate">{{ p.sla_desc || 'T+1 更新 / 99.5%' }}</span>
                      </span>
                      <span class="meta-stats tabular-num">
                        浏览 {{ p.view_count || 0 }} · 订阅 {{ p.subscribe_count || 0 }}
                      </span>
                    </div>

                    <div class="product-quality-row">
                      <button
                        v-if="p.qualitySummary?.monitored"
                        type="button"
                        class="dq-health-badge"
                        :class="qualityBadgeClass(p.qualitySummary.grade)"
                        @click.stop="goQualityReport(p.qualitySummary)"
                      >
                        <span class="dq-health-dot" aria-hidden="true" />
                        <span class="tabular-num">质量 {{ p.qualitySummary.latestScore }} 分</span>
                        <span v-if="p.qualitySummary.openErrors > 0" class="dq-health-open tabular-num">
                          · {{ p.qualitySummary.openErrors }} 待整改
                        </span>
                      </button>
                      <span v-else class="dq-health-badge unmonitored">暂无质检报告</span>

                      <div class="product-card-tags">
                        <span v-for="t in (p.tags || []).slice(0, 2)" :key="t.id" class="quiet-chip">{{ t.name }}</span>
                        <span v-if="(p.tags || []).length > 2" class="quiet-chip">+{{ p.tags.length - 2 }}</span>
                      </div>
                    </div>
                  </div>

                  <div class="product-card-foot" @click.stop>
                    <span class="protocol-hint">{{ deliveryHint(p.delivery_type) }}</span>
                    <div class="card-action-group">
                      <button v-if="p.serviceIds?.length" type="button" class="row-action" @click="openProductDetail(p.id, 'dict')">字段字典</button>
                      <button
                        v-if="p.delivery_type === 'QUERY'"
                        type="button"
                        class="row-action"
                        @click="openProductDetail(p.id, 'query')"
                      >
                        在线查询
                      </button>
                      <button type="button" class="row-action" @click="openSubscribeModal(p)">申请订阅</button>
                      <button type="button" class="row-action primary" @click="openProductDetail(p.id)">查看详情</button>
                    </div>
                  </div>
                </article>
              </div>

              <div v-else class="dc-empty portal-empty">
                <div class="dc-empty-icon">
                  <SearchOutlined v-if="hasActiveFilter" />
                  <DatabaseOutlined v-else />
                </div>
                <div class="dc-empty-title">
                  {{ hasActiveFilter ? '没有匹配当前筛选条件的数据产品' : '暂无已发布的数据产品' }}
                </div>
                <div class="dc-empty-desc">
                  {{
                    hasActiveFilter
                      ? '请尝试调整交付类型、访问策略、业务标签或清空搜索关键词。'
                      : '可在「数据服务开发 → 产品与标签发布」中组合服务并上架数据产品。'
                  }}
                </div>
                <a-button v-if="hasActiveFilter" style="margin-top: 8px" @click="resetPortalFilter">清空全部筛选</a-button>
              </div>
            </section>
          </div>
        </a-tab-pane>

        <!-- ==================== Tab 2: 个人工作台 ==================== -->
        <a-tab-pane key="workbench">
          <template #tab>
            <span class="tab-label">
              <UserOutlined />
              <span>个人工作台</span>
              <span class="tab-count tabular-num">{{ myApps.length + mySubs.length + myExports.length + myFavs.length }}</span>
            </span>
          </template>

          <!-- 内聚子视图切换条 -->
          <div class="workbench-subbar">
            <a-segmented
              v-model:value="wbView"
              :options="wbViewOptions"
              @change="onWbViewChange"
            />
            <span class="toolbar-hint">{{ wbViewHint }}</span>
          </div>

          <!-- 子视图 A: 我的应用 -->
          <div v-show="wbView === 'apps'">
            <div class="workspace-toolbar" style="border-top: none">
              <span class="toolbar-hint">应用密钥采用 SM4 加密存储，支持 X-App-Key 与 HMAC-SHA256 签名调用</span>
              <a-space :size="8">
                <a-button size="small" @click="loadMyApps">
                  <template #icon><ReloadOutlined /></template>
                  刷新
                </a-button>
                <a-button size="small" type="primary" @click="appModalOpen = true">
                  <template #icon><PlusOutlined /></template>
                  创建新应用
                </a-button>
              </a-space>
            </div>

            <div class="portal-table-wrap">
              <a-table :dataSource="myApps" :columns="appCols" rowKey="id" size="middle" :pagination="false">
                <template #emptyText>
                  <div class="dc-empty">
                    <div class="dc-empty-icon"><KeyOutlined /></div>
                    <div class="dc-empty-title">尚未创建消费应用</div>
                    <div class="dc-empty-desc">创建消费应用以获取 AppKey 与 AppSecret，用于订阅数据产品与网关鉴权调用。</div>
                    <a-button type="primary" style="margin-top: 8px" @click="appModalOpen = true">创建首个应用</a-button>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'name'">
                    <div class="cell-primary-title">{{ record.name }}</div>
                    <div v-if="record.description" class="cell-sub-text">{{ record.description }}</div>
                  </template>
                  <template v-else-if="column.key === 'app_key'">
                    <div class="code-copy-inline">
                      <span class="dc-code-chip" :title="record.app_key">{{ record.app_key }}</span>
                      <button
                        type="button"
                        class="icon-copy-btn"
                        title="复制 AppKey"
                        aria-label="复制 AppKey"
                        @click="copyText(record.app_key, '已复制 AppKey')"
                      >
                        <CopyOutlined />
                      </button>
                    </div>
                  </template>
                  <template v-else-if="column.key === 'status'">
                    <span class="glow-pill" :class="record.status === 'ACTIVE' ? 'ok' : 'danger'">
                      <span class="dot" />{{ record.status === 'ACTIVE' ? '已启用' : record.status }}
                    </span>
                  </template>
                  <template v-else-if="column.key === 'quota'">
                    <span class="mono-text tabular-num quota-text">
                      {{ record.default_qps_limit }} QPS / {{ record.default_daily_quota }} 次/日
                    </span>
                  </template>
                  <template v-else-if="column.key === 'actions'">
                    <div class="action-group">
                      <button type="button" class="row-action primary" @click="revealSecret(record.id)">查看密钥</button>
                      <a-popconfirm title="轮换后旧 AppSecret 立即失效，确认？" ok-text="确认轮换" cancel-text="取消" @confirm="rotateSecret(record.id)">
                        <button type="button" class="row-action">轮换密钥</button>
                      </a-popconfirm>
                      <a-popconfirm title="确认删除该应用？" ok-text="删除" cancel-text="取消" @confirm="deleteApp(record.id)">
                        <button type="button" class="row-action danger">删除</button>
                      </a-popconfirm>
                    </div>
                  </template>
                </template>
              </a-table>
            </div>
          </div>

          <!-- 子视图 B: 我的订阅 -->
          <div v-show="wbView === 'subs'">
            <div class="workspace-toolbar" style="border-top: none">
              <span class="toolbar-hint">查看已申请的数据产品订阅状态、实时日配额消耗及授权有效期</span>
              <a-button size="small" @click="loadMySubs">
                <template #icon><ReloadOutlined /></template>
                刷新订阅
              </a-button>
            </div>

            <div class="portal-table-wrap">
              <a-table
                :dataSource="mySubs"
                :columns="subCols"
                rowKey="id"
                size="middle"
                :pagination="{ pageSize: 10, hideOnSinglePage: true }"
              >
                <template #emptyText>
                  <div class="dc-empty">
                    <div class="dc-empty-icon"><SafetyCertificateOutlined /></div>
                    <div class="dc-empty-title">暂无产品订阅记录</div>
                    <div class="dc-empty-desc">前往「数据产品门户」浏览开放资产并提交订阅申请。</div>
                    <a-button type="primary" style="margin-top: 8px" @click="activeTab = 'market'">前往产品门户</a-button>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'status'">
                    <span class="glow-pill" :class="subStatusTone(record.status)">
                      <span class="dot" />{{ subStatusLabel(record.status) }}
                    </span>
                  </template>
                  <template v-else-if="column.key === 'usage'">
                    <div class="usage-cell">
                      <div class="usage-meta mono-text tabular-num">
                        <span>{{ record.todayUsed || 0 }} / {{ record.daily_quota }}</span>
                        <span class="usage-qps">{{ record.qps_limit }} QPS</span>
                      </div>
                      <a-progress
                        :percent="Math.min(100, Math.round(((record.todayUsed || 0) * 100) / Math.max(1, record.daily_quota)))"
                        size="small"
                        :show-info="false"
                        stroke-color="#689fff"
                        trail-color="rgba(38, 63, 102, 0.55)"
                      />
                    </div>
                  </template>
                  <template v-else-if="column.key === 'expires_at'">
                    <span class="mono-text tabular-num time-cell">{{ formatTime(record.expires_at) || '—' }}</span>
                  </template>
                </template>
              </a-table>
            </div>
          </div>

          <!-- 子视图 C: 异步导出 -->
          <div v-show="wbView === 'exports'">
            <div class="workspace-toolbar" style="border-top: none">
              <span class="toolbar-hint">大体积数据产品通过 MinIO 异步持久化导出，完成后支持直接下载</span>
              <a-button size="small" @click="loadMyExports">
                <template #icon><ReloadOutlined /></template>
                刷新导出状态
              </a-button>
            </div>

            <div class="portal-table-wrap">
              <a-table
                :dataSource="myExports"
                :columns="exportCols"
                rowKey="id"
                size="middle"
                :pagination="{ pageSize: 10, hideOnSinglePage: true }"
              >
                <template #emptyText>
                  <div class="dc-empty">
                    <div class="dc-empty-icon"><CloudDownloadOutlined /></div>
                    <div class="dc-empty-title">暂无异步导出任务</div>
                    <div class="dc-empty-desc">在产品详情抽屉的「多格式导出」中提交异步导出任务后，可在此追踪状态并下载。</div>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'id'">
                    <span class="mono-text tabular-num">#{{ record.id }}</span>
                  </template>
                  <template v-else-if="column.key === 'format'">
                    <span class="dc-badge tone-cyan">{{ record.format }}</span>
                  </template>
                  <template v-else-if="column.key === 'status'">
                    <span class="glow-pill" :class="exportStatusTone(record.status)">
                      <span class="dot" />{{ exportStatusLabel(record.status) }}
                    </span>
                  </template>
                  <template v-else-if="column.key === 'total_rows'">
                    <span class="mono-text tabular-num">{{ record.total_rows ?? '—' }}</span>
                  </template>
                  <template v-else-if="column.key === 'file_name'">
                    <span v-if="record.file_name" class="dc-code-chip" :title="record.file_name">{{ record.file_name }}</span>
                    <span v-else class="cell-sub-text">—</span>
                  </template>
                  <template v-else-if="column.key === 'actions'">
                    <button
                      v-if="record.status === 'SUCCESS'"
                      type="button"
                      class="row-action primary"
                      @click="downloadExportJob(record.id)"
                    >
                      下载文件
                    </button>
                    <span v-else class="cell-sub-text">{{ record.error_message || '处理中…' }}</span>
                  </template>
                </template>
              </a-table>
            </div>
          </div>

          <!-- 子视图 D: 我的收藏 -->
          <div v-show="wbView === 'favs'">
            <div class="workspace-toolbar" style="border-top: none">
              <span class="toolbar-hint">快速访问已收藏的常用数据产品与接口文档</span>
              <a-button size="small" @click="loadMyFavs">
                <template #icon><ReloadOutlined /></template>
                刷新
              </a-button>
            </div>

            <div class="portal-table-wrap">
              <a-table :dataSource="myFavs" :columns="favCols" rowKey="id" size="middle" :pagination="false">
                <template #emptyText>
                  <div class="dc-empty">
                    <div class="dc-empty-icon"><StarOutlined /></div>
                    <div class="dc-empty-title">暂无收藏产品</div>
                    <div class="dc-empty-desc">在数据产品详情页点击右上角「收藏」即可将其固定到此处。</div>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'delivery_type'">
                    <span class="dc-badge" :class="`tone-${deliveryMeta(record.delivery_type).tone}`">
                      {{ deliveryLabel(record.delivery_type) }}
                    </span>
                  </template>
                  <template v-else-if="column.key === 'actions'">
                    <div class="action-group">
                      <button type="button" class="row-action primary" @click="openProductDetail(record.id)">打开详情</button>
                      <button type="button" class="row-action" @click="toggleFavorite(record.id)">取消收藏</button>
                    </div>
                  </template>
                </template>
              </a-table>
            </div>
          </div>
        </a-tab-pane>
      </a-tabs>
    </div>

    <!-- ==================== 产品详情与在线服务工作台抽屉 ==================== -->
    <a-drawer v-model:open="detailOpen" width="84%" class="portal-detail-drawer">
      <template #title>
        <div v-if="detailProduct" class="drawer-title-bar">
          <span class="dc-glyph sm" :class="`tone-${deliveryMeta(detailProduct.delivery_type).tone}`" aria-hidden="true">
            <component :is="deliveryMeta(detailProduct.delivery_type).icon" />
          </span>
          <span class="drawer-title-name">{{ detailProduct.name }}</span>
          <span class="dc-badge" :class="`tone-${deliveryMeta(detailProduct.delivery_type).tone}`">
            {{ deliveryLabel(detailProduct.delivery_type) }}
          </span>
          <span class="dc-badge" :class="detailProduct.access_policy === 'APPROVAL' ? 'tone-amber' : 'tone-emerald'">
            {{ detailProduct.access_policy === 'APPROVAL' ? '需审批订阅' : '公开直用' }}
          </span>
        </div>
        <span v-else>数据产品详情</span>
      </template>

      <template #extra>
        <a-space :size="8">
          <a-button
            v-if="detailProduct && aiStore.capabilities.enabled && aiStore.capabilities.features.dataQuery"
            size="small"
            data-testid="portal-ai-ask-product"
            @click="detailOpen = false; openCatalogAggregateFromPage({ productId: detailProduct.id, productName: detailProduct.name })"
          >
            问这个产品
          </a-button>
          <a-button size="small" @click="detailProduct && toggleFavorite(detailProduct.id)">
            <template #icon>
              <StarFilled v-if="detailProduct?.favorited" style="color: #fbbf24" />
              <StarOutlined v-else />
            </template>
            {{ detailProduct?.favorited ? '已收藏' : '收藏' }}
          </a-button>
          <a-button size="small" type="primary" @click="detailProduct && openSubscribeModal(detailProduct)">申请订阅</a-button>
          <a-dropdown>
            <a-button size="small">
              <template #icon><DownloadOutlined /></template>
              多格式导出
            </a-button>
            <template #overlay>
              <a-menu @click="({ key }: any) => triggerExport(key)">
                <a-menu-item key="SYNC_CSV">同步下载 CSV</a-menu-item>
                <a-menu-item key="SYNC_EXCEL">同步下载 Excel (.xlsx)</a-menu-item>
                <a-menu-item key="SYNC_JSON">同步下载 JSON</a-menu-item>
                <a-menu-divider />
                <a-menu-item key="ASYNC_CSV">异步大文件导出 CSV (MinIO)</a-menu-item>
                <a-menu-item key="ASYNC_EXCEL">异步大文件导出 Excel (MinIO)</a-menu-item>
                <a-menu-item key="ASYNC_JSON">异步大文件导出 JSON (MinIO)</a-menu-item>
              </a-menu>
            </template>
          </a-dropdown>
        </a-space>
      </template>

      <template v-if="detailProduct">
        <a-descriptions bordered size="small" :column="3" style="margin-bottom: 16px">
          <a-descriptions-item label="产品编码">
            <div class="code-copy-inline">
              <span class="dc-code-chip">{{ detailProduct.product_code || '—' }}</span>
              <button
                v-if="detailProduct.product_code"
                type="button"
                class="icon-copy-btn"
                title="复制产品编码"
                aria-label="复制产品编码"
                @click="copyText(detailProduct.product_code, '已复制产品编码')"
              >
                <CopyOutlined />
              </button>
            </div>
          </a-descriptions-item>
          <a-descriptions-item label="交付方式">
            <span class="dc-badge" :class="`tone-${deliveryMeta(detailProduct.delivery_type).tone}`">
              {{ deliveryLabel(detailProduct.delivery_type) }}
            </span>
          </a-descriptions-item>
          <a-descriptions-item label="访问策略">
            <span class="dc-badge" :class="detailProduct.access_policy === 'APPROVAL' ? 'tone-amber' : 'tone-emerald'">
              {{ detailProduct.access_policy === 'APPROVAL' ? '需审批订阅' : '公开直用' }}
            </span>
          </a-descriptions-item>
          <a-descriptions-item label="SLA 承诺">{{ detailProduct.sla_desc || 'T+1 更新 / 99.5% 可用性' }}</a-descriptions-item>
          <a-descriptions-item label="质量健康分">
            <span
              v-if="detailProduct.qualitySummary?.monitored"
              class="dq-health-badge"
              :class="qualityBadgeClass(detailProduct.qualitySummary.grade)"
            >
              <span class="dq-health-dot" aria-hidden="true" />
              <span class="tabular-num">{{ detailProduct.qualitySummary.latestScore }} 分 ({{ detailProduct.qualitySummary.grade }})</span>
            </span>
            <span v-else class="cell-sub-text">未纳入质检</span>
          </a-descriptions-item>
          <a-descriptions-item label="最近质检">{{ catalogTime(detailProduct.qualitySummary?.lastCheckedAt) }}</a-descriptions-item>
          <a-descriptions-item label="最近更新">{{ catalogTime(detailProduct.updated_at) }}</a-descriptions-item>
          <a-descriptions-item label="热度统计">
            <span class="mono-text tabular-num">
              浏览 {{ detailProduct.view_count || 0 }} / 订阅 {{ detailProduct.subscribe_count || 0 }}
            </span>
          </a-descriptions-item>
          <a-descriptions-item label="多维标签" :span="3">
            <div v-if="(detailProduct.tags || []).length" class="detail-tag-row">
              <span v-for="t in detailProduct.tags" :key="t.id" class="dc-badge" :class="dimTone(t.dimension)">
                {{ dimLabel(t.dimension) }} · {{ t.name }}
              </span>
            </div>
            <span v-else class="cell-sub-text">暂无标签</span>
          </a-descriptions-item>
          <a-descriptions-item label="产品描述" :span="3">{{ detailProduct.description || '—' }}</a-descriptions-item>
        </a-descriptions>

        <a-tabs v-model:activeKey="detailTab" class="dc-workspace-tabs drawer-sub-tabs" @change="onDetailTabChange">
          <!-- Tab A: 在线数据查询（表格化查询服务，面向 QUERY 产品及所有已绑服务产品） -->
          <a-tab-pane key="query" tab="在线数据查询">
            <div class="drawer-tab-body">
              <template v-if="(detailProduct.services || []).length">
                <div class="query-filter-panel">
                  <div class="query-filter-top">
                    <a-select
                      v-model:value="querySvcId"
                      size="small"
                      style="width: 280px"
                      aria-label="选择查询数据服务"
                      @change="onQuerySvcChange"
                    >
                      <a-select-option v-for="s in detailProduct.services" :key="s.id" :value="s.id">
                        {{ s.name }} (/open-api/{{ s.service_code }})
                      </a-select-option>
                    </a-select>
                    <a-space :size="8">
                      <a-button size="small" type="primary" :loading="queryLoading" @click="runTableQuery(1)">
                        <template #icon><SearchOutlined /></template>
                        查询数据
                      </a-button>
                      <a-button size="small" @click="resetTableQuery">重置条件</a-button>
                    </a-space>
                  </div>

                  <div v-if="activeQueryParamDefs.length" class="query-dynamic-params">
                    <div v-for="p in activeQueryParamDefs" :key="p.name" class="query-param-field">
                      <label class="query-param-label">
                        <span class="mono-text">{{ p.name }}</span>
                        <span class="dc-badge tone-slate" style="font-size: 10px; height: 16px; padding: 0 4px">{{ p.op || 'EQ' }}</span>
                        <span v-if="p.required" style="color: #f87171">*</span>
                      </label>
                      <a-input
                        v-model:value="queryParamValues[p.name]"
                        size="small"
                        :placeholder="p.multiValue ? '多值逗号分隔' : (p.defaultVal ? `默认: ${p.defaultVal}` : '输入筛选值')"
                        @press-enter="runTableQuery(1)"
                      />
                    </div>
                  </div>
                </div>

                <a-table
                  :dataSource="queryRows"
                  :columns="queryTableCols"
                  :loading="queryLoading"
                  size="small"
                  :scroll="{ x: 'max-content' }"
                  :pagination="{
                    current: queryPage,
                    pageSize: queryPageSize,
                    total: queryTotal,
                    showSizeChanger: true,
                    pageSizeOptions: ['10', '20', '50'],
                    showTotal: (t: number) => `共 ${t} 条（已应用脱敏）`
                  }"
                  @change="onQueryTableChange"
                >
                  <template #emptyText>
                    <div class="dc-empty" style="padding: 28px 12px">
                      <div class="dc-empty-title">暂无查询结果</div>
                      <div class="dc-empty-desc">点击上方「查询数据」即可在线分页检索该产品的脱敏数据。</div>
                    </div>
                  </template>
                </a-table>
              </template>
              <div v-else class="dc-empty">
                <div class="dc-empty-icon"><SearchOutlined /></div>
                <div class="dc-empty-title">该产品暂未绑定可查询的数据服务</div>
              </div>
            </div>
          </a-tab-pane>

          <!-- Tab B: 接口文档与代码示例 -->
          <a-tab-pane key="doc" tab="接口文档与代码示例">
            <div class="drawer-tab-body">
              <div v-for="svc in detailProduct.services || []" :key="svc.id" class="doc-block">
                <div class="doc-block-head">
                  <div class="doc-endpoint-row">
                    <span class="dc-badge" :class="httpMethodTone(svc.http_method)">
                      {{ (svc.http_method || 'GET').toUpperCase() }}
                    </span>
                    <strong class="doc-svc-name">{{ svc.name }}</strong>
                    <div class="code-copy-inline">
                      <span class="dc-code-chip">/open-api/{{ svc.service_code }}</span>
                      <button
                        type="button"
                        class="icon-copy-btn"
                        title="复制接口端点"
                        aria-label="复制接口端点"
                        @click="copyText(`/open-api/${svc.service_code}`, '已复制接口端点')"
                      >
                        <CopyOutlined />
                      </button>
                    </div>
                  </div>
                  <div class="doc-meta-badges">
                    <button
                      v-if="svc.doc_file_id"
                      type="button"
                      class="row-action primary"
                      @click="downloadApiDoc(svc.doc_file_id)"
                    >
                      <FileTextOutlined /> 下载附件文档：{{ svc.doc_file_name || '接口文档' }}
                    </button>
                    <span class="dc-badge tone-blue tabular-num">v{{ svc.current_version || 1 }}</span>
                    <span class="dc-badge tone-violet">{{ svc.auth_mode || 'NONE' }}</span>
                  </div>
                </div>

                <!-- 请求参数说明表 -->
                <div v-if="parseArray(svc.req_params_json).length" class="doc-sub-table">
                  <div class="doc-sub-title">请求参数定义</div>
                  <a-table
                    :dataSource="parseArray(svc.req_params_json)"
                    :columns="docParamCols"
                    size="small"
                    :pagination="false"
                    :rowKey="(r: any) => r.name"
                  >
                    <template #bodyCell="{ column, record }">
                      <template v-if="column.key === 'name'">
                        <span class="dc-code-chip">{{ record.name }}</span>
                      </template>
                      <template v-else-if="column.key === 'op'">
                        <span class="dc-badge tone-cyan">{{ record.op || 'EQ' }}</span>
                      </template>
                      <template v-else-if="column.key === 'flags'">
                        <a-space :size="4">
                          <span v-if="record.required" class="dc-badge tone-rose">必填</span>
                          <span v-else class="dc-badge tone-slate">可选</span>
                          <span v-if="record.multiValue" class="dc-badge tone-violet">多值</span>
                        </a-space>
                      </template>
                    </template>
                  </a-table>
                </div>

                <!-- 自定义请求头说明 -->
                <div v-if="parseArray(svc.headers_json).length" class="doc-sub-table">
                  <div class="doc-sub-title">请求头约定</div>
                  <a-table
                    :dataSource="parseArray(svc.headers_json)"
                    :columns="docHeaderCols"
                    size="small"
                    :pagination="false"
                    :rowKey="(r: any) => r.name || r.key"
                  />
                </div>

                <a-tabs size="small" v-if="svc.openapiDoc?.snippets" class="snippet-tabs">
                  <a-tab-pane key="curl" tab="cURL">
                    <div class="code-panel">
                      <div class="code-panel-bar">
                        <span class="mono-text">bash · cURL</span>
                        <button
                          type="button"
                          class="row-action primary"
                          aria-label="复制 cURL 代码"
                          @click="copyText(svc.openapiDoc.snippets.curl, '已复制 cURL 示例')"
                        >
                          复制代码
                        </button>
                      </div>
                      <pre class="code-box">{{ svc.openapiDoc.snippets.curl }}</pre>
                    </div>
                  </a-tab-pane>
                  <a-tab-pane key="python" tab="Python">
                    <div class="code-panel">
                      <div class="code-panel-bar">
                        <span class="mono-text">python · requests</span>
                        <button
                          type="button"
                          class="row-action primary"
                          aria-label="复制 Python 代码"
                          @click="copyText(svc.openapiDoc.snippets.python, '已复制 Python 示例')"
                        >
                          复制代码
                        </button>
                      </div>
                      <pre class="code-box">{{ svc.openapiDoc.snippets.python }}</pre>
                    </div>
                  </a-tab-pane>
                  <a-tab-pane key="java" tab="Java">
                    <div class="code-panel">
                      <div class="code-panel-bar">
                        <span class="mono-text">java · HttpClient</span>
                        <button
                          type="button"
                          class="row-action primary"
                          aria-label="复制 Java 代码"
                          @click="copyText(svc.openapiDoc.snippets.java, '已复制 Java 示例')"
                        >
                          复制代码
                        </button>
                      </div>
                      <pre class="code-box">{{ svc.openapiDoc.snippets.java }}</pre>
                    </div>
                  </a-tab-pane>
                  <a-tab-pane key="openapi" tab="OpenAPI 3.0 JSON">
                    <div class="code-panel">
                      <div class="code-panel-bar">
                        <span class="mono-text">application/json · OpenAPI 3.0</span>
                        <button
                          type="button"
                          class="row-action primary"
                          aria-label="复制 OpenAPI JSON"
                          @click="copyText(JSON.stringify(svc.openapiDoc.openapi, null, 2), '已复制 OpenAPI 规范')"
                        >
                          复制 JSON
                        </button>
                      </div>
                      <pre class="code-box">{{ JSON.stringify(svc.openapiDoc.openapi, null, 2) }}</pre>
                    </div>
                  </a-tab-pane>
                </a-tabs>
              </div>
              <div v-if="!(detailProduct.services || []).length" class="dc-empty">
                <div class="dc-empty-icon"><ApiOutlined /></div>
                <div class="dc-empty-title">该产品暂未绑定 API 服务</div>
                <div class="dc-empty-desc">可直接通过右上角「多格式导出」下载数据，或在服务开发台为其关联 API。</div>
              </div>
            </div>
          </a-tab-pane>

          <!-- Tab C: 字段数据字典（支持多服务切换） -->
          <a-tab-pane key="dict" tab="字段数据字典">
            <div class="drawer-tab-body">
              <div v-if="(detailProduct.services || []).length > 1" style="margin-bottom: 12px; display: flex; align-items: center; gap: 8px">
                <span class="cell-sub-text">查看服务字段：</span>
                <a-select v-model:value="dictSvcId" size="small" style="width: 260px" aria-label="切换字段字典服务">
                  <a-select-option v-for="s in detailProduct.services" :key="s.id" :value="s.id">
                    {{ s.name }} (/open-api/{{ s.service_code }})
                  </a-select-option>
                </a-select>
              </div>
              <a-table :dataSource="activeDictColumns" :columns="dictCols" size="small" :pagination="false">
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'column_name'">
                    <span class="mono-text" style="color: var(--text-primary)">{{ record.column_name || record.name }}</span>
                  </template>
                  <template v-else-if="column.key === 'data_type'">
                    <span class="dc-code-chip">{{ record.data_type || record.type || '—' }}</span>
                  </template>
                  <template v-else-if="column.key === 'sensitivity'">
                    <span class="dc-badge" :class="sensTone(record.sensitivity)">{{ record.sensitivity || 'L1' }}</span>
                  </template>
                  <template v-else-if="column.key === 'default_mask_rule'">
                    <span class="dc-badge" :class="record.default_mask_rule && record.default_mask_rule !== 'NONE' ? 'tone-violet' : 'tone-slate'">
                      {{ record.default_mask_rule || 'NONE' }}
                    </span>
                  </template>
                </template>
              </a-table>
            </div>
          </a-tab-pane>

          <a-tab-pane key="releases" tab="发布记录">
            <div class="drawer-tab-body">
              <a-table :dataSource="releaseRows" :columns="releaseCols" rowKey="id" size="small"
                :loading="releasesLoading" :pagination="{ pageSize: 10, hideOnSinglePage: true }" />
            </div>
          </a-tab-pane>

          <!-- Tab D: 数据血缘 -->
          <a-tab-pane key="lineage" tab="数据血缘">
            <div class="drawer-tab-body">
              <LineageGraphPanel nodeType="PRODUCT" :nodeId="detailProduct.id" />
            </div>
          </a-tab-pane>

          <!-- Tab E: 在线调试 -->
          <a-tab-pane key="debug" tab="API 在线调试">
            <div class="drawer-tab-body">
              <div v-if="(detailProduct.services || []).length">
                <div class="debug-bar">
                  <a-select v-model:value="debugApiId" style="width: 260px" size="small" aria-label="选择调试接口">
                    <a-select-option v-for="s in detailProduct.services" :key="s.id" :value="s.id">
                      {{ s.name }} (/open-api/{{ s.service_code }})
                    </a-select-option>
                  </a-select>
                  <a-input
                    v-model:value="debugQuery"
                    size="small"
                    placeholder="参数如 region=华东&page=1&pageSize=10"
                    class="mono-text"
                    style="flex: 1; min-width: 240px"
                    @press-enter="runInternalDebug"
                  />
                  <a-button type="primary" size="small" :loading="debugLoading" @click="runInternalDebug">
                    发送调试请求
                  </a-button>
                </div>

                <div v-if="debugSql" class="debug-sql-banner">
                  <span class="debug-sql-label">执行 SQL</span>
                  <code class="mono-text debug-sql-code">{{ debugSql }}</code>
                </div>

                <div class="code-panel">
                  <div class="code-panel-bar">
                    <span class="mono-text">JSON 响应预览（已启用脱敏）</span>
                    <button
                      v-if="debugOutput"
                      type="button"
                      class="row-action primary"
                      aria-label="复制调试响应"
                      @click="copyText(debugOutput, '已复制响应 JSON')"
                    >
                      复制响应
                    </button>
                  </div>
                  <pre class="code-box" style="max-height: 360px">{{ debugOutput || '点击「发送调试请求」查看脱敏后的标准分页返回结果' }}</pre>
                </div>
              </div>
              <div v-else class="dc-empty">
                <div class="dc-empty-icon"><ApiOutlined /></div>
                <div class="dc-empty-title">无可调试的数据服务</div>
                <div class="dc-empty-desc">该产品未关联开放 API 服务，暂不支持在线接口调试。</div>
              </div>
            </div>
          </a-tab-pane>
        </a-tabs>
      </template>
    </a-drawer>

    <!-- ==================== 创建应用弹窗 ==================== -->
    <a-modal v-model:open="appModalOpen" title="创建消费应用" ok-text="创建应用" cancel-text="取消" :confirm-loading="appSaving" @ok="createApp">
      <a-form layout="vertical">
        <a-form-item label="应用名称" required><a-input v-model:value="newApp.name" placeholder="例如：态势大屏消费端" /></a-form-item>
        <a-form-item label="应用描述"><a-textarea v-model:value="newApp.description" :rows="2" /></a-form-item>
        <a-row :gutter="12">
          <a-col :span="12"><a-form-item label="默认 QPS 上限"><a-input-number v-model:value="newApp.defaultQpsLimit" :min="1" :max="1000" style="width: 100%" /></a-form-item></a-col>
          <a-col :span="12"><a-form-item label="默认日配额"><a-input-number v-model:value="newApp.defaultDailyQuota" :min="10" :max="1000000" style="width: 100%" /></a-form-item></a-col>
        </a-row>
        <a-form-item label="IP 白名单（逗号分隔，留空不限制）"><a-input v-model:value="newApp.ipWhitelistText" placeholder="例如：127.0.0.1,10.0.0.8" class="mono-text" /></a-form-item>
      </a-form>
    </a-modal>

    <!-- ==================== 应用密钥查看/复制弹窗 ==================== -->
    <a-modal v-model:open="secretModalOpen" :title="secretModalTitle" :footer="null" width="520px">
      <div class="secret-panel">
        <div v-if="secretPayload.appKey" class="secret-row">
          <span class="secret-label">AppKey</span>
          <span class="dc-code-chip secret-val">{{ secretPayload.appKey }}</span>
          <a-button size="small" @click="copyText(secretPayload.appKey, '已复制 AppKey')">复制</a-button>
        </div>
        <div class="secret-row">
          <span class="secret-label">AppSecret</span>
          <span class="dc-code-chip secret-val">{{ secretPayload.appSecret }}</span>
          <a-button size="small" type="primary" @click="copyText(secretPayload.appSecret, '已复制 AppSecret')">复制</a-button>
        </div>
        <p class="cell-sub-text" style="margin: 8px 0 0">请妥善保管应用密钥，切勿直接暴露在客户端明文代码中。</p>
      </div>
    </a-modal>

    <!-- ==================== 申请订阅弹窗 ==================== -->
    <a-modal v-model:open="subModalOpen" :title="`申请订阅 - ${subTarget?.name || ''}`" ok-text="提交申请" cancel-text="取消" :confirm-loading="subSaving" @ok="submitSubscription">
      <a-form layout="vertical">
        <a-form-item label="选择消费应用" required>
          <a-select v-model:value="newSub.appId" placeholder="请选择应用（如无应用请先到「个人工作台 → 我的应用」创建）">
            <a-select-option v-for="a in myApps" :key="a.id" :value="a.id">{{ a.name }} ({{ a.app_key }})</a-select-option>
          </a-select>
        </a-form-item>
        <a-row :gutter="12">
          <a-col :span="8"><a-form-item label="申请 QPS"><a-input-number v-model:value="newSub.qpsLimit" :min="1" :max="500" style="width: 100%" /></a-form-item></a-col>
          <a-col :span="8"><a-form-item label="申请日配额"><a-input-number v-model:value="newSub.dailyQuota" :min="100" :max="1000000" style="width: 100%" /></a-form-item></a-col>
          <a-col :span="8"><a-form-item label="有效期(天)"><a-input-number v-model:value="newSub.validDays" :min="1" :max="3650" style="width: 100%" /></a-form-item></a-col>
        </a-row>
        <a-form-item label="申请用途说明"><a-textarea v-model:value="newSub.applyReason" :rows="2" placeholder="说明使用场景与预期调用频率" /></a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onUnmounted } from 'vue'
import { aiStore, openCatalogAggregateFromPage, openCatalogSearchFromPage } from '../stores/aiAssistant'
import { useRouter } from 'vue-router'
import { message } from 'ant-design-vue'
import {
  AppstoreOutlined,
  ApiOutlined,
  SearchOutlined,
  CloudDownloadOutlined,
  SendOutlined,
  DatabaseOutlined,
  KeyOutlined,
  SafetyCertificateOutlined,
  StarOutlined,
  StarFilled,
  CopyOutlined,
  ReloadOutlined,
  PlusOutlined,
  DownloadOutlined,
  ClockCircleOutlined,
  UserOutlined,
  FileTextOutlined
} from '@ant-design/icons-vue'
import http from '../api/http'
import { catalogTime, countProductsByTag } from '../components/service/catalogDisplay'
import LineageGraphPanel from '../components/service/LineageGraphPanel.vue'
import { usePageAdapter } from '../assistant/usePageAdapter'

const router = useRouter()
const activeTab = ref<'market' | 'workbench'>('market')
const wbView = ref<'apps' | 'subs' | 'exports' | 'favs'>('apps')

const portalKw = ref('')
const deliveryFilter = ref('ALL')
const accessFilter = ref('ALL')
const sortBy = ref('latest')
const selectedTagIds = ref<number[]>([])
const tags = ref<any[]>([])
const portalProducts = ref<any[]>([])

const myApps = ref<any[]>([])
const mySubs = ref<any[]>([])
const myFavs = ref<any[]>([])
const myExports = ref<any[]>([])

const dimLabel = (d: string) => ({ DOMAIN: '业务领域', DATA_TYPE: '数据类型', SCENE: '使用场景' }[d] || d)
const dimTone = (d: string) => ({ DOMAIN: 'tone-blue', DATA_TYPE: 'tone-cyan', SCENE: 'tone-violet' }[d] || 'tone-emerald')
const deliveryLabel = (t: string) => ({ API: 'API 服务', QUERY: '数据查询', DOWNLOAD: '文件下载', PUSH: '数据推送' }[t] || t)
const deliveryHint = (t: string) => ({ API: 'REST Open-API', QUERY: '结构化在线查询', DOWNLOAD: '多格式数据导出', PUSH: '事件/定时增量推送' }[t] || t)
const qualityBadgeClass = (grade: string) => ({ HEALTHY: 'ok', WARN: 'warn', RISK: 'danger' }[grade] || 'warn')
const subStatusLabel = (s: string) => ({ APPROVED: '已通过', PENDING: '待审批', REJECTED: '已驳回', REVOKED: '已吊销', EXPIRED: '已过期' }[s] || s)
const subStatusTone = (s: string) => ({ APPROVED: 'ok', PENDING: 'warn', REJECTED: 'danger', REVOKED: 'muted', EXPIRED: 'muted' }[s] || 'info')
const exportStatusTone = (s: string) => ({ SUCCESS: 'ok', FAILED: 'danger', RUNNING: 'info', PENDING: 'warn' }[s] || 'info')
const exportStatusLabel = (s: string) => ({ SUCCESS: '已完成', FAILED: '失败', RUNNING: '导出中', PENDING: '排队中' }[s] || s)
const sensTone = (s: string) => ({ L4: 'tone-rose', L3: 'tone-amber', L2: 'tone-blue', L1: 'tone-slate' }[s] || 'tone-slate')
const formatTime = (value: any) => (value ? String(value).replace('T', ' ').slice(0, 19) : '')

const httpMethodTone = (method?: string) => {
  const m = String(method || 'GET').toUpperCase()
  if (m === 'POST') return 'tone-blue'
  if (m === 'PUT' || m === 'PATCH') return 'tone-amber'
  if (m === 'DELETE') return 'tone-rose'
  return 'tone-emerald'
}

const parseArray = (val: any): any[] => {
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

function deliveryMeta(type: string) {
  switch (type) {
    case 'API':
      return { tone: 'blue', icon: ApiOutlined }
    case 'QUERY':
      return { tone: 'cyan', icon: SearchOutlined }
    case 'DOWNLOAD':
      return { tone: 'emerald', icon: CloudDownloadOutlined }
    case 'PUSH':
      return { tone: 'violet', icon: SendOutlined }
    default:
      return { tone: 'slate', icon: DatabaseOutlined }
  }
}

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

const deliveryOptions = [
  { label: '全部', value: 'ALL' },
  { label: 'API 服务', value: 'API' },
  { label: '数据查询', value: 'QUERY' },
  { label: '文件下载', value: 'DOWNLOAD' },
  { label: '数据推送', value: 'PUSH' }
]
const accessOptions = [
  { label: '全部', value: 'ALL' },
  { label: '公开直用', value: 'PUBLIC' },
  { label: '需审批', value: 'APPROVAL' }
]

const deliveryDistribution = computed(() => {
  const types = [
    { type: 'API', label: 'API 服务', tone: 'blue' },
    { type: 'QUERY', label: '数据查询', tone: 'cyan' },
    { type: 'DOWNLOAD', label: '文件下载', tone: 'emerald' },
    { type: 'PUSH', label: '数据推送', tone: 'violet' }
  ]
  const total = Math.max(1, portalProducts.value.length)
  return types.map((item) => {
    const count = portalProducts.value.filter((p) => p.delivery_type === item.type).length
    return { ...item, count, pct: Math.round((count * 100) / total) }
  })
})

const toggleDeliveryFilter = (type: string) => {
  deliveryFilter.value = deliveryFilter.value === type ? 'ALL' : type
}

const publicProductCount = computed(() => portalProducts.value.filter((p) => (p.access_policy || 'PUBLIC') !== 'APPROVAL').length)
const approvalProductCount = computed(() => portalProducts.value.filter((p) => p.access_policy === 'APPROVAL').length)
const activeSubCount = computed(() => mySubs.value.filter((s) => s.status === 'APPROVED').length)
const readyExportCount = computed(() => myExports.value.filter((e) => e.status === 'SUCCESS').length)
const hasActiveFilter = computed(() => Boolean(selectedTagIds.value.length || deliveryFilter.value !== 'ALL' || accessFilter.value !== 'ALL' || portalKw.value.trim()))

const tagProductCounts = computed(() => countProductsByTag(portalProducts.value))
const groupedTags = computed(() => {
  const order = ['DOMAIN', 'DATA_TYPE', 'SCENE']
  const map = new Map<string, any[]>()
  for (const t of tags.value) {
    const dim = t.dimension || 'OTHER'
    if (!map.has(dim)) map.set(dim, [])
    map.get(dim)!.push(t)
  }
  const dims = [...order.filter((d) => map.has(d)), ...Array.from(map.keys()).filter((d) => !order.includes(d))]
  return dims.map((dimension) => ({ dimension, label: dimLabel(dimension), items: map.get(dimension) || [] }))
})

const selectedTagObjects = computed(() => tags.value.filter((t) => selectedTagIds.value.includes(t.id)))

const filteredPortalProducts = computed(() => {
  const keyword = portalKw.value.trim().toLowerCase()
  let list = portalProducts.value.filter((p) => {
    if (keyword && ![p.name, p.product_code, p.description].some(v => String(v || '').toLowerCase().includes(keyword))) return false
    if (!selectedTagIds.value.every(id => p.tags.some((t: any) => t.id === id))) return false
    if (deliveryFilter.value !== 'ALL' && p.delivery_type !== deliveryFilter.value) return false
    if (accessFilter.value !== 'ALL' && (p.access_policy || 'PUBLIC') !== accessFilter.value) return false
    return true
  })
  if (sortBy.value === 'subs') list = [...list].sort((a, b) => (b.subscribe_count || 0) - (a.subscribe_count || 0))
  else if (sortBy.value === 'views') list = [...list].sort((a, b) => (b.view_count || 0) - (a.view_count || 0))
  return list
})

const wbViewOptions = computed(() => [
  { label: `我的应用 (${myApps.value.length})`, value: 'apps' },
  { label: `我的订阅 (${mySubs.value.length})`, value: 'subs' },
  { label: `异步导出 (${myExports.value.length})`, value: 'exports' },
  { label: `我的收藏 (${myFavs.value.length})`, value: 'favs' }
])
const wbViewHint = computed(() => {
  if (wbView.value === 'subs') return '跟踪数据产品订阅审批进度与每日调用配额消耗'
  if (wbView.value === 'exports') return '查看大体积异步导出任务进度并下载文件'
  if (wbView.value === 'favs') return '收藏的常用数据产品快捷入口'
  return '管理消费端 AppKey / AppSecret 凭证与 IP 白名单'
})

// ==================== Table Columns ====================
const appCols = [
  { title: '应用名称', key: 'name' },
  { title: 'AppKey', key: 'app_key', width: 280 },
  { title: '状态', key: 'status', width: 110 },
  { title: '默认额度', key: 'quota', width: 190 },
  { title: '操作', key: 'actions', width: 220, align: 'right' as const }
]
const subCols = [
  { title: '数据产品', dataIndex: 'product_name' },
  { title: '消费应用', dataIndex: 'app_name', width: 160 },
  { title: '状态', key: 'status', width: 110 },
  { title: '配额使用', key: 'usage', width: 210 },
  { title: '审批意见', dataIndex: 'review_comment', ellipsis: true },
  { title: '过期时间', key: 'expires_at', width: 175 }
]
const favCols = [
  { title: '产品名称', dataIndex: 'name' },
  { title: '交付类型', key: 'delivery_type', width: 120 },
  { title: '描述', dataIndex: 'description', ellipsis: true },
  { title: '操作', key: 'actions', width: 180, align: 'right' as const }
]
const exportCols = [
  { title: '任务 ID', key: 'id', width: 90 },
  { title: '产品名称', dataIndex: 'product_name' },
  { title: '格式', key: 'format', width: 90 },
  { title: '状态', key: 'status', width: 110 },
  { title: '行数', key: 'total_rows', width: 100 },
  { title: '文件名', key: 'file_name' },
  { title: '操作', key: 'actions', width: 140, align: 'right' as const }
]
const dictCols = [
  { title: '字段名', key: 'column_name', width: 170 },
  { title: '类型', key: 'data_type', width: 130 },
  { title: '中文名', dataIndex: 'cn_name', customRender: ({ text }: any) => text || '—', width: 140 },
  { title: '敏感级别', key: 'sensitivity', width: 100 },
  { title: '默认脱敏', key: 'default_mask_rule', width: 130 },
  { title: '说明', dataIndex: 'description', customRender: ({ record }: any) => record.description || record.remarks || '—' }
]
const docParamCols = [
  { title: '参数名', key: 'name', width: 140 },
  { title: '映射字段', dataIndex: 'field', width: 140 },
  { title: '类型', dataIndex: 'dataType', customRender: ({ text }: any) => text || 'STRING', width: 95 },
  { title: '操作符', key: 'op', width: 105 },
  { title: '约束', key: 'flags', width: 120 },
  { title: '默认值', dataIndex: 'defaultVal', customRender: ({ text }: any) => text || '—' }
]
const docHeaderCols = [
  { title: 'Header 名称', dataIndex: 'name', width: 180 },
  { title: '示例值', dataIndex: 'value', width: 180 },
  { title: '必填', dataIndex: 'required', customRender: ({ text }: any) => (text ? '是' : '否'), width: 70 },
  { title: '说明', dataIndex: 'description', customRender: ({ text }: any) => text || '—' }
]

// ==================== Actions & Loaders ====================
const goQualityReport = (qs: any) => {
  router.push({ name: 'quality', query: { table: qs.tableName, reportId: qs.latestReportId ? String(qs.latestReportId) : undefined } })
}

const toggleTag = (id: number, checked: boolean) => {
  if (checked) selectedTagIds.value.push(id)
  else selectedTagIds.value = selectedTagIds.value.filter((x) => x !== id)
}

const resetPortalFilter = () => {
  portalKw.value = ''
  deliveryFilter.value = 'ALL'
  accessFilter.value = 'ALL'
  selectedTagIds.value = []
}

const loadPortalProducts = async () => {
  const list = (await http.get('/service/products', { params: { onlyPublished: true } })) as any[]
  portalProducts.value = list
}

const loadMyApps = async () => {
  const apps = (await http.get('/service/apps')) as any[]
  myApps.value = apps
}
const loadMySubs = async () => { mySubs.value = ((await http.get('/service/subscriptions/mine')) as any[]) }
const loadMyFavs = async () => { myFavs.value = ((await http.get('/service/favorites/mine')) as any[]) }
const loadMyExports = async () => { myExports.value = ((await http.get('/service/exports/mine')) as any[]) }

// ==================== Product Detail Drawer (Online Query / Docs / Dict / Debug) ====================
const detailOpen = ref(false)
const detailTab = ref('doc')
const detailProduct = ref<any>(null)

// Online Table Query state
const querySvcId = ref<number | undefined>(undefined)
const queryParamValues = reactive<Record<string, string>>({})
const queryRows = ref<any[]>([])
const queryTotal = ref(0)
const queryPage = ref(1)
const queryPageSize = ref(10)
const queryLoading = ref(false)

const activeQueryService = computed(() =>
  (detailProduct.value?.services || []).find((s: any) => s.id === querySvcId.value)
)
const activeQueryParamDefs = computed(() => parseArray(activeQueryService.value?.req_params_json))
const queryTableCols = computed(() =>
  queryRows.value.length
    ? Object.keys(queryRows.value[0]).map((k) => ({ title: k, dataIndex: k, ellipsis: true, width: 150 }))
    : []
)

const initQueryParamsForSvc = () => {
  for (const k of Object.keys(queryParamValues)) delete queryParamValues[k]
  for (const p of activeQueryParamDefs.value) {
    queryParamValues[p.name] = p.defaultVal !== undefined && p.defaultVal !== null ? String(p.defaultVal) : ''
  }
}

const runTableQuery = async (page = 1) => {
  if (!querySvcId.value) return
  queryPage.value = page
  queryLoading.value = true
  try {
    const params: Record<string, string> = {
      page: String(queryPage.value),
      pageSize: String(queryPageSize.value)
    }
    for (const p of activeQueryParamDefs.value) {
      const v = queryParamValues[p.name]
      if (v !== undefined && String(v).trim() !== '') {
        params[p.name] = String(v).trim()
      }
    }
    const res: any = await http.post(`/service/apis/${querySvcId.value}/debug`, { params, applyMasking: true })
    queryRows.value = res.records || []
    queryTotal.value = Number(res.total || 0)
  } finally {
    queryLoading.value = false
  }
}

const resetTableQuery = () => {
  initQueryParamsForSvc()
  runTableQuery(1)
}

const onQuerySvcChange = () => {
  initQueryParamsForSvc()
  runTableQuery(1)
}

const onQueryTableChange = (pag: any) => {
  queryPageSize.value = pag.pageSize || 10
  runTableQuery(pag.current || 1)
}

// Dict multi-service switcher
const dictSvcId = ref<number | undefined>(undefined)
const activeDictColumns = computed(() => {
  if (!detailProduct.value) return []
  const map = detailProduct.value.serviceColumnsMap
  if (map && dictSvcId.value && Array.isArray(map[String(dictSvcId.value)])) {
    return map[String(dictSvcId.value)]
  }
  return detailProduct.value.columns || []
})

const releaseRows = ref<any[]>([])
const releasesLoading = ref(false)
const releaseCols = [
  { title: '关联接口', dataIndex: 'service_name' },
  { title: '版本', dataIndex: 'version_no', customRender: ({ text }: any) => `v${text}` },
  { title: '发布时间', dataIndex: 'published_at', customRender: ({ text }: any) => catalogTime(text) },
  { title: '发布说明', dataIndex: 'change_note' }
]
const loadReleaseHistory = async () => {
  const product = detailProduct.value
  if (!product) return
  releasesLoading.value = true
  try {
    const histories = await Promise.all(product.services.map(async (svc: any) => {
      const versions = (await http.get(`/service/apis/${svc.id}/versions`)) as any[]
      return versions.map(v => ({ ...v, service_name: svc.name }))
    }))
    if (detailProduct.value === product) {
      releaseRows.value = histories.flat().sort((a, b) => Date.parse(b.published_at) - Date.parse(a.published_at))
    }
  } finally {
    if (detailProduct.value === product) releasesLoading.value = false
  }
}

// Debug tab
const debugApiId = ref<number | undefined>(undefined)
const debugQuery = ref('')
const debugSql = ref('')
const debugOutput = ref('')
const debugLoading = ref(false)

const openProductDetail = async (id: number, preferTab?: string) => {
  detailProduct.value = (await http.get(`/service/products/${id}`)) as any
  releaseRows.value = []
  releasesLoading.value = false
  const firstSvcId = detailProduct.value?.services?.[0]?.id
  querySvcId.value = firstSvcId
  dictSvcId.value = firstSvcId
  debugApiId.value = firstSvcId
  debugQuery.value = ''
  debugSql.value = ''
  debugOutput.value = ''
  queryRows.value = []
  queryTotal.value = 0
  initQueryParamsForSvc()

  if (preferTab) {
    detailTab.value = preferTab
  } else {
    detailTab.value = detailProduct.value?.delivery_type === 'QUERY' && firstSvcId ? 'query' : 'doc'
  }
  detailOpen.value = true
  if (detailTab.value === 'query' && firstSvcId) {
    runTableQuery(1)
  }
}

const onDetailTabChange = (k: string) => {
  if (k === 'releases') loadReleaseHistory()
  if (k === 'query' && querySvcId.value && !queryRows.value.length) {
    runTableQuery(1)
  }
}

const runInternalDebug = async () => {
  if (!debugApiId.value) return
  debugLoading.value = true
  try {
    const params: Record<string, string> = {}
    if (debugQuery.value.trim()) {
      for (const pair of debugQuery.value.trim().split('&').filter(Boolean)) {
        const idx = pair.indexOf('=')
        const k = idx >= 0 ? pair.slice(0, idx) : pair
        const v = idx >= 0 ? pair.slice(idx + 1) : ''
        if (k) params[decodeURIComponent(k)] = decodeURIComponent(v)
      }
    }
    const res: any = await http.post(`/service/apis/${debugApiId.value}/debug`, { params, applyMasking: true })
    debugSql.value = res.executedSql || ''
    debugOutput.value = JSON.stringify(res, null, 2)
  } finally {
    debugLoading.value = false
  }
}

const downloadApiDoc = (fileId: number) => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/files/${fileId}/download?token=${encodeURIComponent(token)}`, '_blank')
}

const toggleFavorite = async (productId: number) => {
  const res: any = await http.post(`/service/products/${productId}/favorite`)
  message.success(res.favorited ? '已加入收藏' : '已取消收藏')
  if (detailProduct.value && detailProduct.value.id === productId) {
    detailProduct.value.favorited = res.favorited
  }
  loadMyFavs()
}

const triggerExport = async (key: string) => {
  if (!detailProduct.value) return
  const pid = detailProduct.value.id
  const [mode, fmt] = key.split('_')
  if (mode === 'SYNC') {
    const token = localStorage.getItem('dc_token') || ''
    window.open(`/api/service/products/${pid}/download?format=${fmt}&token=${encodeURIComponent(token)}`, '_blank')
  } else {
    await http.post(`/service/products/${pid}/export`, { format: fmt, params: {} })
    message.success('异步导出任务已提交，完成后可在「个人工作台 → 异步导出」下载')
    loadMyExports()
  }
}

const downloadExportJob = (jobId: number) => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/service/exports/${jobId}/download?token=${encodeURIComponent(token)}`, '_blank')
}

// ==================== Apps & Secret Modal ====================
const appModalOpen = ref(false)
const appSaving = ref(false)
const secretModalOpen = ref(false)
const secretModalTitle = ref('应用密钥信息')
const secretPayload = reactive({ appKey: '', appSecret: '' })
const newApp = reactive({ name: '', description: '', defaultQpsLimit: 20, defaultDailyQuota: 10000, ipWhitelistText: '' })

const showSecretModal = (title: string, appKey: string, appSecret: string) => {
  secretModalTitle.value = title
  secretPayload.appKey = appKey
  secretPayload.appSecret = appSecret
  secretModalOpen.value = true
}

const createApp = async () => {
  if (!newApp.name.trim()) {
    message.warning('请输入应用名称')
    return
  }
  appSaving.value = true
  try {
    const ipWhitelist = newApp.ipWhitelistText.split(',').map((s) => s.trim()).filter(Boolean)
    const res: any = await http.post('/service/apps', {
      name: newApp.name.trim(),
      description: newApp.description,
      defaultQpsLimit: newApp.defaultQpsLimit,
      defaultDailyQuota: newApp.defaultDailyQuota,
      ipWhitelist
    })
    appModalOpen.value = false
    newApp.name = ''
    newApp.description = ''
    newApp.ipWhitelistText = ''
    showSecretModal('应用创建成功，请妥善保存密钥', res.appKey || '', res.appSecret || '')
    loadMyApps()
  } finally {
    appSaving.value = false
  }
}

const revealSecret = async (id: number) => {
  const res: any = await http.get(`/service/apps/${id}/secret`)
  showSecretModal('应用密钥信息', res.appKey || '', res.appSecret || '')
}
const rotateSecret = async (id: number) => {
  const res: any = await http.post(`/service/apps/${id}/rotate-secret`)
  showSecretModal('密钥已轮换（旧密钥立即失效）', res.appKey || '', res.appSecret || '')
}
const deleteApp = async (id: number) => {
  await http.delete(`/service/apps/${id}`)
  message.success('应用已删除')
  loadMyApps()
}

// ==================== Subscription ====================
const subModalOpen = ref(false)
const subSaving = ref(false)
const subTarget = ref<any>(null)
const newSub = reactive({ appId: undefined as number | undefined, qpsLimit: 20, dailyQuota: 10000, validDays: 90, applyReason: '' })
const openSubscribeModal = async (prod: any) => {
  if (!myApps.value.length) await loadMyApps()
  subTarget.value = prod
  newSub.appId = myApps.value[0]?.id
  newSub.applyReason = ''
  subModalOpen.value = true
}
const submitSubscription = async () => {
  if (!subTarget.value || !newSub.appId) {
    message.warning('请先选择消费应用')
    return
  }
  subSaving.value = true
  try {
    const res: any = await http.post('/service/subscriptions', {
      productId: subTarget.value.id,
      appId: newSub.appId,
      qpsLimit: newSub.qpsLimit,
      dailyQuota: newSub.dailyQuota,
      validDays: newSub.validDays,
      applyReason: newSub.applyReason
    })
    subModalOpen.value = false
    message.success(res.autoApproved ? '公开产品已自动授权生效' : '订阅申请已提交，等待审核员审批')
    loadMySubs()
    loadPortalProducts()
  } finally {
    subSaving.value = false
  }
}

const onTabChange = (k: string) => {
  if (k === 'market') loadPortalProducts()
  if (k === 'workbench') {
    loadMyApps()
    loadMySubs()
    loadMyExports()
    loadMyFavs()
  }
}

const onWbViewChange = (v: any) => {
  if (v === 'apps') loadMyApps()
  if (v === 'subs') loadMySubs()
  if (v === 'exports') loadMyExports()
  if (v === 'favs') loadMyFavs()
}

const onAiOpenDataProduct = (evt: Event) => {
  const detail = (evt as CustomEvent).detail
  const id = Number(detail?.productId)
  if (!Number.isSafeInteger(id) || id <= 0) return
  // 请求失败由 HTTP 拦截器提示。
  void openProductDetail(id).catch(() => {})
}

onMounted(async () => {
  window.addEventListener('omni:ai-open-data-product', onAiOpenDataProduct)
  tags.value = ((await http.get('/service/tags')) as any[])
  await Promise.all([loadPortalProducts(), loadMyApps(), loadMySubs(), loadMyExports(), loadMyFavs()])
})

const portalPageRevision = ref(1)
usePageAdapter({
  routeKey: 'portal.product',
  targetRef: () => `portal:${activeTab.value}`,
  revision: () => portalPageRevision.value,
  capabilities: ['get_context', 'get_selection', 'open_dialog', 'highlight', 'show_result'],
  getContext: () => ({
    activeTab: activeTab.value,
    wbView: wbView.value,
    keyword: portalKw.value,
    selectedTagIds: selectedTagIds.value,
    productCount: portalProducts.value.length
  }),
  onCommand: async (action, args) => {
    if (action === 'open_dialog') {
      const productId = Number(args?.productId)
      if (!Number.isSafeInteger(productId) || productId <= 0) throw new Error('无效的数据产品编号')
      await openProductDetail(productId)
      return { opened: 'product-detail', productId }
    }
    if (action === 'highlight' && args?.keyword !== undefined) {
      portalKw.value = String(args.keyword)
      portalPageRevision.value++
      await loadPortalProducts()
      return { keyword: portalKw.value }
    }
    if (action === 'show_result') {
      if (args?.message || args?.title) message.info(String(args.message || args.title))
      return { shown: true }
    }
    return { status: 'unsupported' }
  }
})

onUnmounted(() => {
  window.removeEventListener('omni:ai-open-data-product', onAiOpenDataProduct)
})
</script>

<style scoped>
.catalog-facts {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  gap: 3px 10px;
  margin: 0;
  font-size: 12px;
}
.catalog-facts dt { color: var(--text-secondary); }
.catalog-facts dd { margin: 0; overflow-wrap: anywhere; }

.portal-shell {
  min-height: calc(100vh - var(--header-height, 60px));
  background: var(--color-surface-1);
}

.portal-workspace {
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
  background: rgba(104, 159, 255, 0.14);
  color: var(--color-info);
}

/* Compact Horizontal Delivery Distribution Bar */
.delivery-dist-bar {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  padding: 10px 18px;
  background: rgba(10, 18, 36, 0.72);
  border-bottom: 1px solid var(--color-border);
}

.dist-bar-label {
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-shrink: 0;
}

.dist-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.dist-hint {
  font-size: 11.5px;
  color: var(--text-muted);
}

.dist-bar-track {
  flex: 1;
  min-width: 280px;
  display: flex;
  gap: 6px;
}

.dist-seg {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 28px;
  padding: 0 10px;
  border-radius: 6px;
  border: 1px solid transparent;
  font-size: 12px;
  color: var(--text-primary);
  cursor: pointer;
  white-space: nowrap;
  transition: border-color 0.15s ease, transform 0.12s ease, opacity 0.15s ease;
}

.dist-seg.zero {
  opacity: 0.55;
}

.dist-seg.seg-blue {
  background: rgba(22, 93, 255, 0.18);
  border-color: rgba(104, 159, 255, 0.28);
}
.dist-seg.seg-blue .dist-seg-dot { background: #689fff; }

.dist-seg.seg-cyan {
  background: rgba(6, 182, 212, 0.16);
  border-color: rgba(56, 189, 248, 0.28);
}
.dist-seg.seg-cyan .dist-seg-dot { background: #38bdf8; }

.dist-seg.seg-emerald {
  background: rgba(16, 185, 129, 0.16);
  border-color: rgba(52, 211, 153, 0.28);
}
.dist-seg.seg-emerald .dist-seg-dot { background: #34d399; }

.dist-seg.seg-violet {
  background: rgba(139, 92, 246, 0.18);
  border-color: rgba(167, 139, 250, 0.3);
}
.dist-seg.seg-violet .dist-seg-dot { background: #a78bfa; }

.dist-seg:hover {
  border-color: var(--color-secondary);
}

.dist-seg.active {
  border-color: #93c5fd;
  box-shadow: 0 0 0 1px rgba(147, 197, 253, 0.45);
  opacity: 1;
}

.dist-seg-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
}

.dist-seg-count {
  font-weight: 600;
  font-size: 12px;
}

/* Workbench Subbar */
.workbench-subbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
  padding: 12px 18px;
  border-bottom: 1px solid var(--color-border);
  background: rgba(10, 18, 36, 0.6);
}

.portal-toolbar {
  background: rgba(12, 24, 48, 0.92);
}

.portal-toolbar-left,
.portal-toolbar-right {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.portal-search-input {
  width: 260px;
}

.catalog-count-hint,
.toolbar-hint {
  font-size: 12.5px;
  color: var(--text-muted);
}

.catalog-count-hint strong {
  color: var(--text-primary);
}

.portal-split {
  display: grid;
  grid-template-columns: 236px minmax(0, 1fr);
  min-height: calc(100vh - 250px);
  background: var(--color-surface-1);
}

@media (max-width: 960px) {
  .portal-split {
    grid-template-columns: 1fr;
  }
}

.portal-facets {
  padding: 16px 18px;
  background: rgba(10, 18, 36, 0.72);
  border-right: 1px solid var(--color-border);
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.facet-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
  padding-bottom: 10px;
  border-bottom: 1px solid rgba(38, 63, 102, 0.6);
}

.facet-group {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.facet-group-title {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--color-faint);
}

.facet-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.facet-chip {
  padding: 4px 10px;
  border-radius: 6px;
  font-size: 12px;
  color: var(--text-secondary);
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease, color 0.15s ease;
}

.facet-chip:hover {
  border-color: var(--color-border-strong);
  color: var(--text-primary);
}

.facet-chip.active {
  background: rgba(22, 93, 255, 0.22);
  border-color: var(--color-secondary);
  color: #dbeafe;
  font-weight: 500;
}

.portal-catalog {
  padding: 18px 20px;
  background: rgba(10, 16, 34, 0.48);
}

.active-tags-strip {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 14px;
}

.active-tags-label {
  font-size: 12px;
  color: var(--text-muted);
}

.active-tag-pill {
  gap: 6px;
}

.pill-close-btn {
  border: none;
  background: transparent;
  color: currentColor;
  cursor: pointer;
  padding: 0 2px;
  font-size: 13px;
  line-height: 1;
}

.catalog-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(320px, 1fr));
  gap: 14px;
}

.product-card {
  background: linear-gradient(180deg, rgba(17, 31, 58, 0.94), rgba(12, 24, 48, 0.96));
  border: 1px solid var(--color-border);
  border-radius: 10px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  cursor: pointer;
  transition: border-color 0.16s ease, background 0.16s ease;
  overflow: hidden;
}

.product-card:hover {
  border-color: rgba(104, 159, 255, 0.65);
  background: linear-gradient(180deg, rgba(23, 41, 75, 0.94), rgba(14, 28, 56, 0.98));
}

.product-card-body {
  padding: 15px 16px 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.product-card-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 10px;
}

.product-title-wrap {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  min-width: 0;
  flex: 1;
}

.product-title-text {
  min-width: 0;
  flex: 1;
}

.product-card-title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
  line-height: 1.35;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.product-code-row {
  margin-top: 5px;
}

.product-code-chip {
  font-size: 11px;
  padding: 1px 7px;
}

.product-head-badges {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-shrink: 0;
}

.product-card-desc {
  margin: 0;
  font-size: 12.5px;
  color: var(--text-muted);
  line-height: 1.55;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  min-height: 38px;
}

.product-meta-strip {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  border-radius: 6px;
  background: rgba(10, 18, 36, 0.65);
  border: 1px solid rgba(38, 63, 102, 0.55);
  font-size: 11.5px;
  color: var(--text-muted);
}

.meta-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
}

.meta-icon {
  color: var(--color-faint);
  flex-shrink: 0;
}

.meta-truncate {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.meta-stats {
  flex-shrink: 0;
  color: var(--text-secondary);
}

.product-quality-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.product-card-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.quiet-chip {
  font-size: 11px;
  color: var(--text-muted);
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
  padding: 1px 7px;
  border-radius: 5px;
}

.product-card-foot {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  padding: 10px 16px;
  background: rgba(10, 18, 36, 0.55);
  border-top: 1px solid rgba(38, 63, 102, 0.65);
}

.protocol-hint {
  font-size: 11.5px;
  color: var(--color-faint);
}

.card-action-group,
.action-group {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.dq-health-badge {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  cursor: pointer;
}

.dq-health-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}

.dq-health-badge.ok {
  color: #4ade80;
  background: rgba(74, 222, 128, 0.12);
  border: 1px solid rgba(74, 222, 128, 0.3);
}

.dq-health-badge.warn {
  color: #fbbf24;
  background: rgba(251, 191, 36, 0.12);
  border: 1px solid rgba(251, 191, 36, 0.3);
}

.dq-health-badge.danger {
  color: #f87171;
  background: rgba(248, 113, 113, 0.12);
  border: 1px solid rgba(248, 113, 113, 0.3);
}

.dq-health-badge.unmonitored {
  color: var(--text-muted);
  background: rgba(142, 163, 194, 0.1);
  border: 1px dashed var(--color-border);
  font-weight: 500;
  cursor: default;
}

.dq-health-open {
  color: #fca5a5;
}

.portal-empty {
  margin-top: 40px;
}

.portal-table-wrap {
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

.code-copy-inline {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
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

.quota-text,
.time-cell {
  font-size: 12.5px;
  color: var(--text-secondary);
}

.usage-cell {
  min-width: 165px;
}

.usage-meta {
  display: flex;
  justify-content: space-between;
  font-size: 11.5px;
  color: var(--text-secondary);
  margin-bottom: 2px;
}

.usage-qps {
  color: var(--color-faint);
}

/* Detail Drawer */
.drawer-title-bar {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.drawer-title-name {
  font-weight: 600;
  color: var(--text-primary);
}

.detail-tag-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.drawer-sub-tabs {
  border: 1px solid var(--color-border);
  border-radius: 10px;
  overflow: hidden;
  background: var(--color-surface-1);
}

.drawer-tab-body {
  padding: 16px;
}

/* Online Table Query Panel */
.query-filter-panel {
  padding: 12px 14px;
  margin-bottom: 12px;
  border-radius: 8px;
  background: rgba(10, 18, 36, 0.65);
  border: 1px solid var(--color-border);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.query-filter-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
}

.query-dynamic-params {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(200px, 1fr));
  gap: 10px;
}

.query-param-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.query-param-label {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: var(--text-secondary);
}

.doc-block {
  padding: 14px 16px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  border-radius: 10px;
  margin-bottom: 14px;
}

.doc-block-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 12px;
}

.doc-endpoint-row {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.doc-svc-name {
  color: var(--text-primary);
  font-size: 13.5px;
}

.doc-meta-badges {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.doc-sub-table {
  margin-bottom: 12px;
}

.doc-sub-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
  margin-bottom: 6px;
}

.debug-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.debug-sql-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  margin-bottom: 12px;
  border-radius: 8px;
  background: rgba(10, 18, 36, 0.72);
  border: 1px solid var(--color-border);
  font-size: 12px;
}

.debug-sql-label {
  color: var(--color-info);
  font-weight: 600;
  flex-shrink: 0;
}

.debug-sql-code {
  color: #cbd5e1;
  word-break: break-all;
}

.code-panel {
  border: 1px solid var(--color-border);
  border-radius: 8px;
  overflow: hidden;
  background: #071021;
}

.code-panel-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 6px 12px;
  background: rgba(17, 31, 58, 0.85);
  border-bottom: 1px solid var(--color-border);
  font-size: 11.5px;
  color: var(--text-muted);
}

.code-box {
  background: #071021;
  color: #cfe0ff;
  border: none;
  padding: 12px 14px;
  max-height: 360px;
  overflow: auto;
  font-size: 12px;
  line-height: 1.55;
  margin: 0;
}

/* Secret Reveal Modal */
.secret-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding-top: 6px;
}

.secret-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.secret-label {
  width: 74px;
  font-size: 12.5px;
  color: var(--text-muted);
  flex-shrink: 0;
}

.secret-val {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
}
</style>
