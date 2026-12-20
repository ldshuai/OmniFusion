<template>
  <div class="dq-shell">
    <div class="workspace-frame dq-workspace">
      <a-tabs v-model:activeKey="activeTab" @change="onTabChange" class="dc-workspace-tabs dq-tabs">
        <template #rightExtra>
          <a-space v-if="activeTab === 'dashboard'" :size="8">
            <a-segmented
              v-model:value="dashDays"
              size="small"
              :options="[
                { label: '近 7 天', value: 7 },
                { label: '近 30 天', value: 30 },
                { label: '全部', value: 0 }
              ]"
              @change="loadDashboardOnly"
            />
            <a-button size="small" @click="loadAll" :loading="loading">
              <template #icon><ReloadOutlined /></template>
              刷新
            </a-button>
            <a-button size="small" type="primary" @click="quickRunFirstPlan" :loading="running" :disabled="!plans.length">
              <template #icon><PlayCircleOutlined /></template>
              立即执行质检
            </a-button>
          </a-space>
          <a-space v-else-if="activeTab === 'rules'" :size="8">
            <a-button size="small" @click="openModelModal()">新建质量模型</a-button>
            <a-button size="small" type="primary" @click="openRuleDrawer()">
              <template #icon><PlusOutlined /></template>
              新建质量规则
            </a-button>
          </a-space>
          <a-space v-else-if="activeTab === 'plans'" :size="8">
            <a-button size="small" @click="loadAll" :loading="loading">刷新</a-button>
            <a-button size="small" type="primary" @click="openPlanDrawer()">
              <template #icon><PlusOutlined /></template>
              新建质量方案
            </a-button>
          </a-space>
          <a-space v-else-if="activeTab === 'remediate'" :size="8">
            <a-button size="small" @click="loadErrors" :loading="loading">刷新</a-button>
            <a-button size="small" @click="exportErrors">
              <template #icon><DownloadOutlined /></template>
              导出异常 Excel
            </a-button>
          </a-space>
          <a-space v-else-if="activeTab === 'alerts'" :size="8">
            <a-button
              v-if="alertsSubTab === 'messages'"
              size="small"
              :disabled="!unreadAlertCount"
              @click="markAllAlertsRead"
            >全部标为已读</a-button>
            <a-button size="small" type="primary" @click="openChannelModal()">
              <template #icon><PlusOutlined /></template>
              新增告警通道
            </a-button>
          </a-space>
        </template>

        <!-- ==================== Tab 1: 质量监控大盘（纯图表全局监控） ==================== -->
        <a-tab-pane key="dashboard" tab="质量监控大盘">
          <div ref="dashRootRef" class="dq-tab-body">
            <!-- 顶部综合健康态势带（主评分环 + 5 项全局监控遥测指标） -->
            <section class="dq-command-strip" v-if="dash" aria-label="质量健康总览">
              <div class="dq-hero-score">
                <div class="dq-ring-wrap" :aria-label="`综合质量评分 ${dash.avgScore} 分`">
                  <svg viewBox="0 0 92 92" class="dq-ring-svg" aria-hidden="true">
                    <circle cx="46" cy="46" r="38" fill="none" stroke="#1c3152" stroke-width="7.5" />
                    <circle
                      cx="46" cy="46" r="38"
                      fill="none"
                      :stroke="scoreColor(dash.avgScore)"
                      stroke-width="7.5"
                      stroke-linecap="round"
                      :stroke-dasharray="RING_CIRCUMFERENCE"
                      :stroke-dashoffset="scoreRingOffset"
                      class="dq-ring-progress"
                    />
                  </svg>
                  <div class="dq-ring-center">
                    <span class="dq-ring-num tabular-num" :style="{ color: scoreColor(dash.avgScore) }">{{ dash.avgScore }}</span>
                    <span class="dq-ring-unit">综合评分</span>
                  </div>
                </div>
                <div class="dq-hero-meta">
                  <div class="dq-hero-title-row">
                    <h2 class="dq-hero-title">全局数据质量监控态势</h2>
                    <span class="glow-pill" :class="scoreBadgeClass(dash.avgScore)">
                      <span class="dot" />
                      {{ dash.avgScore >= 95 ? '达标 (≥95分)' : (dash.avgScore >= 80 ? '低于基线' : '存在风险') }}
                    </span>
                  </div>
                  <p class="dq-hero-desc">
                    覆盖 {{ dash.planCount }} 套质量方案、{{ dash.ruleCount }} 条规则与 {{ dash.modelCount ?? models.length }} 个输出模型，累计扫描 {{ formatCompactNum(dash.totalScannedRows || 0) }} 行数据。
                  </p>
                </div>
              </div>

              <div class="dq-kpi-divider" aria-hidden="true" />

              <div class="dq-kpi-grid dq-kpi-grid-5">
                <div class="dq-kpi-cell">
                  <span class="dq-kpi-label">质检任务 / 方案</span>
                  <strong class="dq-kpi-val tabular-num">{{ dash.reportCount }} <span class="dq-kpi-sep">/</span> {{ dash.planCount }}</strong>
                  <span class="dq-kpi-sub">窗口内执行报告数</span>
                </div>
                <div class="dq-kpi-cell">
                  <span class="dq-kpi-label">模型 / 质量规则</span>
                  <strong class="dq-kpi-val tabular-num">{{ dash.modelCount ?? models.length }} <span class="dq-kpi-sep">/</span> {{ dash.ruleCount }}</strong>
                  <span class="dq-kpi-sub">空值/值域/正则/邮箱等 23 类</span>
                </div>
                <button type="button" class="dq-kpi-cell dq-kpi-clickable" @click="activeTab = 'remediate'">
                  <span class="dq-kpi-label">待整改异常</span>
                  <strong class="dq-kpi-val tabular-num" :style="{ color: dash.openErrors > 0 ? 'var(--status-danger)' : 'var(--status-ok)' }">
                    {{ dash.openErrors }}
                  </strong>
                  <span class="dq-kpi-sub tabular-num">已整改 {{ dash.fixedErrors || 0 }} 条 · 点击前往</span>
                </button>
                <button type="button" class="dq-kpi-cell dq-kpi-clickable" @click="jumpToUnreadAlerts">
                  <span class="dq-kpi-label">未读预警消息</span>
                  <strong class="dq-kpi-val tabular-num" :style="{ color: Number(dash.unreadAlerts || 0) > 0 ? 'var(--status-warn)' : 'var(--status-ok)' }">
                    {{ dash.unreadAlerts ?? 0 }}
                  </strong>
                  <span class="dq-kpi-sub tabular-num">累计预警 {{ dash.totalAlerts ?? 0 }} 条 · 查看详情</span>
                </button>
                <div class="dq-kpi-cell dq-kpi-progress-cell">
                  <div class="dq-kpi-label-row">
                    <span class="dq-kpi-label">异常整改闭环率</span>
                    <strong class="tabular-num" style="color: var(--status-ok); font-size: 13px">{{ dash.fixRate ?? 100 }}%</strong>
                  </div>
                  <div class="dq-fix-bar" role="progressbar" :aria-valuenow="dash.fixRate ?? 100" aria-valuemin="0" aria-valuemax="100">
                    <div class="dq-fix-bar-fill" :style="{ width: `${Math.min(100, dash.fixRate ?? 100)}%` }" />
                  </div>
                  <span class="dq-kpi-sub">支持单条及批量回写源表</span>
                </div>
              </div>
            </section>

            <!-- 6 组多维交互监控图表矩阵（非对称 3 行排版） -->
            <section class="dq-charts-suite" aria-label="质量多维监控图表">
              <!-- Row 1 (15 : 9)：评分与任务数量双轴趋势 + 方案分布与触发构成 -->
              <a-row :gutter="[14, 14]">
                <a-col :xs="24" :lg="15">
                  <div class="dq-panel dq-chart-card">
                    <div class="dc-section-head dq-panel-head-tight">
                      <span class="dc-section-title">质量评分与任务数量趋势</span>
                      <span class="dq-panel-hint">柱状：日任务执行数 · 曲线：综合均分（虚线 95 分警戒线）</span>
                    </div>
                    <div ref="scoreChartRef" class="dq-chart-canvas dq-chart-lg" />
                  </div>
                </a-col>
                <a-col :xs="24" :lg="9">
                  <div class="dq-panel dq-chart-card">
                    <div class="dc-section-head dq-panel-head-tight">
                      <span class="dc-section-title" style="white-space: nowrap; flex-shrink: 0">方案执行分布</span>
                      <div class="dq-trigger-chips">
                        <span v-for="tr in (dash?.triggerDistribution || [])" :key="tr.trigger_type" class="dc-badge tone-cyan tabular-num">
                          {{ triggerLabel(tr.trigger_type) }} {{ tr.count }}
                        </span>
                      </div>
                    </div>
                    <div ref="planChartRef" class="dq-chart-canvas dq-chart-lg" />
                  </div>
                </a-col>
              </a-row>

              <!-- Row 2 (12 : 12)：按规则的质检数据趋势 + 按数据表的质检数据趋势 -->
              <a-row :gutter="[14, 14]">
                <a-col :xs="24" :lg="12">
                  <div class="dq-panel dq-chart-card">
                    <div class="dc-section-head dq-panel-head-tight">
                      <span class="dc-section-title">按规则的质检数据趋势</span>
                      <span class="dq-panel-hint">Top 5 高频规则随时间检出异常行数变化</span>
                    </div>
                    <div ref="ruleTrendChartRef" class="dq-chart-canvas dq-chart-md" />
                  </div>
                </a-col>
                <a-col :xs="24" :lg="12">
                  <div class="dq-panel dq-chart-card">
                    <div class="dc-section-head dq-panel-head-tight">
                      <span class="dc-section-title">按数据表的质检数据趋势</span>
                      <span class="dq-panel-hint">Top 5 数据表随时间检出异常行数变化</span>
                    </div>
                    <div ref="tableTrendChartRef" class="dq-chart-canvas dq-chart-md" />
                  </div>
                </a-col>
              </a-row>

              <!-- Row 3 (13 : 11)：数据表整改闭环堆叠图 + 六维质量健康雷达 -->
              <a-row :gutter="[14, 14]">
                <a-col :xs="24" :lg="13">
                  <div class="dq-panel dq-chart-card">
                    <div class="dc-section-head dq-panel-head-tight">
                      <span class="dc-section-title">数据表异常与整改闭环分布</span>
                      <span class="dq-panel-hint">点击任意表柱条可直达「异常数据整改」定位该表</span>
                    </div>
                    <div ref="tableChartRef" class="dq-chart-canvas dq-chart-md" />
                  </div>
                </a-col>
                <a-col :xs="24" :lg="11">
                  <div class="dq-panel dq-chart-card">
                    <div class="dc-section-head dq-panel-head-tight">
                      <span class="dc-section-title">六维数据质量健康雷达</span>
                      <span class="dq-panel-hint">完整性 · 有效性 · 唯一性 · 一致性 · 及时性 · 准确性</span>
                    </div>
                    <div ref="radarChartRef" class="dq-chart-canvas dq-chart-md" />
                  </div>
                </a-col>
              </a-row>
            </section>
          </div>
        </a-tab-pane>

        <!-- ==================== Tab 2: 模型与规则库（规则库 + 质量模型 + 智能画像） ==================== -->
        <a-tab-pane key="rules" tab="模型与规则库">
          <div class="dq-tab-body">
            <div class="dq-subtab-bar">
              <a-segmented
                v-model:value="rulesSubTab"
                :options="[
                  { label: `质量规则库 (${rules.length})`, value: 'rules' },
                  { label: `质量模型配置 (${models.length})`, value: 'models' },
                  { label: '智能画像推荐', value: 'profiler' }
                ]"
              />
              <span class="dq-panel-hint">
                {{ rulesSubTab === 'rules'
                  ? '覆盖空值检查、值域检查、正则匹配、邮箱校验、唯一性及历史漂移等 23 类规则，支持规则级告警阈值'
                  : rulesSubTab === 'models'
                    ? '配置数据质量模型及质检汇总结果的输出数据源与目标表（默认 PostgreSQL）'
                    : '选择数据源与数据表自动剖析字段空值率/唯一率/格式特征，一键推荐规则并生成质量方案' }}
              </span>
            </div>

            <!-- 子视图 A：质量规则库 -->
            <div v-if="rulesSubTab === 'rules'" class="dq-panel">
              <div class="dq-rule-toolbar">
                <a-segmented
                  v-model:value="ruleCatFilter"
                  size="small"
                  :options="[
                    { label: `全部 (${rules.length})`, value: 'ALL' },
                    { label: '基础行级', value: 'BASIC' },
                    { label: '跨列与表级', value: 'CROSS_COLUMN' },
                    { label: 'Schema 结构', value: 'SCHEMA' },
                    { label: '统计与时效', value: 'STAT' },
                    { label: '历史漂移', value: 'DRIFT' }
                  ]"
                />
                <span class="dq-panel-hint">支持规则级错误率告警阈值、mostly 容错基线与实时下推试跑</span>
              </div>

              <a-table :dataSource="filteredRules" :columns="ruleCols" rowKey="id" size="small" :pagination="{ pageSize: 10, hideOnSinglePage: true }">
                <template #emptyText>
                  <div class="dc-empty" style="padding: 32px 16px">
                    <div class="dc-empty-title">当前分类暂无质量规则</div>
                    <div class="dc-empty-desc">点击右上角「新建质量规则」配置断言条件与告警阈值。</div>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'rule_type'">
                    <div class="dq-rule-type-cell">
                      <span class="dc-badge" :class="`tone-${ruleDimensionMeta(record.rule_type).tone}`">
                        {{ ruleDimensionMeta(record.rule_type).label }}
                      </span>
                      <span class="dq-rule-type-name">{{ ruleTypeName(record.rule_type) }}</span>
                      <span class="mono-text dq-type-sub">{{ record.rule_type }}</span>
                    </div>
                  </template>
                  <template v-else-if="column.key === 'severity'">
                    <span class="dc-badge" :class="severityTone(record.severity)">{{ record.severity || 'WARN' }}</span>
                  </template>
                  <template v-else-if="column.key === 'mostly'">
                    <span class="mono-text tabular-num">{{ Math.round(((record.mostly ?? 1) * 1000)) / 10 }}%</span>
                  </template>
                  <template v-else-if="column.key === 'config_preview'">
                    <code class="dc-code-chip dq-cfg-preview">{{ formatConfigSummary(record.config) }}</code>
                  </template>
                  <template v-else-if="column.key === 'actions'">
                    <div class="dq-row-actions">
                      <button type="button" class="row-action primary" @click="openRuleDrawer(record)">编辑 / 试跑</button>
                      <a-popconfirm title="确认删除该规则？" @confirm="deleteRule(record.id)">
                        <button type="button" class="row-action danger">删除</button>
                      </a-popconfirm>
                    </div>
                  </template>
                </template>
              </a-table>
            </div>

            <!-- 子视图 B：质量模型配置 -->
            <div v-else-if="rulesSubTab === 'models'" class="dq-panel">
              <div class="dc-section-head">
                <div>
                  <span class="dc-section-title">
                    数据质量模型（质检结果输出数据源配置）
                    <span class="dc-section-sub tabular-num">共 {{ filteredModels.length }} 个模型</span>
                  </span>
                  <p class="dq-sub-desc">质量方案关联模型后，每次检测完成均自动将综合评分、扫描行数与异常统计写入所选输出数据源的目标表。</p>
                </div>
                <a-button size="small" type="primary" @click="openModelModal()">
                  <template #icon><PlusOutlined /></template>
                  新建质量模型
                </a-button>
              </div>

              <div class="dq-rule-toolbar">
                <a-segmented
                  v-model:value="modelDomainFilter"
                  size="small"
                  :options="[
                    { label: `全部 (${models.length})`, value: 'ALL' },
                    { label: '测绘地理', value: '测绘地理' },
                    { label: '气象水文', value: '气象水文' },
                    { label: '电磁频谱', value: '电磁频谱' },
                    { label: '导航视频', value: '导航视频' },
                    { label: '过航专题', value: '过航专题' },
                    { label: '平台治理', value: '平台治理' }
                  ]"
                />
                <span class="dq-panel-hint">已统一默认指向可落库 PostgreSQL 数据源，点击关联方案数可跳转查看</span>
              </div>

              <a-table :dataSource="filteredModels" :columns="modelCols" rowKey="id" size="small" :pagination="{ pageSize: 10, hideOnSinglePage: true }">
                <template #emptyText>
                  <div class="dc-empty" style="padding: 28px 16px">
                    <div class="dc-empty-title">当前专题暂无质量模型</div>
                    <div class="dc-empty-desc">点击右上角「新建质量模型」配置质检结果的输出数据源与归档表名。</div>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'name'">
                    <div class="dq-model-name-cell">
                      <span class="dc-badge" :class="`tone-${modelDomainMeta(record.name).tone}`">
                        {{ modelDomainMeta(record.name).label }}
                      </span>
                      <span class="dq-model-title" :title="record.name">{{ stripBracketPrefix(record.name) }}</span>
                    </div>
                  </template>
                  <template v-else-if="column.key === 'output_ds'">
                    <div v-if="record.output_datasource_name" class="dq-model-ds-cell">
                      <span class="dq-model-ds-name">{{ record.output_datasource_name }}</span>
                      <span v-if="record.output_ds_type" class="dc-badge tone-cyan" style="height: 18px; font-size: 10px; padding: 0 5px">
                        {{ record.output_ds_type }}
                      </span>
                    </div>
                    <span v-else class="dq-panel-hint">未配置</span>
                  </template>
                  <template v-else-if="column.key === 'output_table'">
                    <code v-if="record.output_table" class="dc-code-chip">{{ record.output_table }}</code>
                    <span v-else class="dq-panel-hint">—</span>
                  </template>
                  <template v-else-if="column.key === 'plan_count'">
                    <button
                      v-if="Number(record.plan_count || 0) > 0"
                      type="button"
                      class="dq-model-plan-chip tabular-num"
                      title="点击前往「方案与任务调度」查看关联方案"
                      @click="activeTab = 'plans'"
                    >
                      {{ record.plan_count }} 个方案
                    </button>
                    <span v-else class="dq-panel-hint">暂未绑定</span>
                  </template>
                  <template v-else-if="column.key === 'actions'">
                    <div class="dq-row-actions">
                      <button type="button" class="row-action primary" @click="openModelModal(record)">编辑</button>
                      <a-popconfirm title="确认删除该质量模型？" @confirm="deleteModel(record.id)">
                        <button type="button" class="row-action danger">删除</button>
                      </a-popconfirm>
                    </div>
                  </template>
                </template>
              </a-table>
            </div>

            <!-- 子视图 C：智能数据画像与一键生成 -->
            <div v-else>
              <div class="dq-profiler-bar">
                <a-form layout="inline" style="flex-wrap: wrap; gap: 10px">
                  <a-form-item label="目标数据源">
                    <a-select v-model:value="profForm.datasourceId" style="width: 230px" placeholder="默认选 PostgreSQL" @change="onProfilerDsChange">
                      <a-select-opt-group v-for="grp in groupedDatasources" :key="grp.key" :label="grp.label">
                        <a-select-option v-for="ds in grp.items" :key="ds.id" :value="ds.id">
                          {{ ds.name }} ({{ ds.ds_type }})
                        </a-select-option>
                      </a-select-opt-group>
                    </a-select>
                  </a-form-item>
                  <a-form-item label="目标数据表">
                    <a-select v-model:value="profForm.tableName" style="width: 240px" show-search placeholder="选择数据表" :loading="profTablesLoading">
                      <a-select-option v-for="t in profTables" :key="t" :value="t">{{ t }}</a-select-option>
                    </a-select>
                  </a-form-item>
                  <a-form-item>
                    <a-button type="primary" :loading="profAnalyzing" @click="runProfiler">
                      <template #icon><RadarChartOutlined /></template>
                      开始智能画像
                    </a-button>
                  </a-form-item>
                </a-form>
              </div>

              <template v-if="profResult">
                <div class="dq-prof-summary">
                  <div class="dq-prof-stat"><span>数据源</span><strong>{{ profResult.datasourceName }} ({{ profResult.dsType }})</strong></div>
                  <div class="dq-prof-stat"><span>目标表</span><strong class="mono-text">{{ profResult.tableName }}</strong></div>
                  <div class="dq-prof-stat"><span>识别主键</span><strong class="mono-text">{{ profResult.pkColumn }}</strong></div>
                  <div class="dq-prof-stat"><span>总行数</span><strong class="tabular-num">{{ profResult.rowCount }}</strong></div>
                  <div class="dq-prof-stat"><span>字段数</span><strong class="tabular-num">{{ profResult.columnCount }}</strong></div>
                  <div class="dq-prof-stat"><span>推荐规则</span><strong class="tabular-num" style="color: var(--color-secondary)">{{ profResult.recommendations.length }} 条</strong></div>
                </div>

                <a-row :gutter="[14, 14]">
                  <a-col :xs="24" :xl="11">
                    <div class="dq-panel">
                      <div class="dc-section-head dq-panel-head-tight">
                        <span class="dc-section-title">字段统计画像</span>
                        <span class="dq-panel-hint">空值率 / 唯一率 / 自动识别模式</span>
                        <a-button
                          v-if="profResult && aiStore.capabilities.enabled && aiStore.capabilities.features.qualityGovernance"
                          type="primary"
                          size="small"
                          style="margin-left: auto"
                          data-testid="dq-ai-suggest-rules"
                          @click="triggerAiRuleSuggest()"
                        >
                          AI 生成规则草稿
                        </a-button>
                      </div>
                      <a-table :dataSource="profResult.columns" :columns="profColCols" rowKey="column" size="small" :pagination="false" :scroll="{ y: 360 }">
                        <template #bodyCell="{ column, record }">
                          <template v-if="column.key === 'column'">
                            <span class="mono-text">{{ record.column }}</span>
                            <span v-if="record.isPrimaryKey" class="dc-badge tone-amber" style="margin-left: 6px; height: 18px; font-size: 10px; padding: 0 5px">PK</span>
                          </template>
                          <template v-else-if="column.key === 'nullRate'">
                            <span class="mono-text tabular-num" :style="{ color: record.nullRate > 0 ? 'var(--status-warn)' : 'var(--status-ok)' }">
                              {{ (record.nullRate * 100).toFixed(1) }}%
                            </span>
                          </template>
                          <template v-else-if="column.key === 'distinctRatio'">
                            <span class="mono-text tabular-num">{{ (record.distinctRatio * 100).toFixed(1) }}%</span>
                          </template>
                          <template v-else-if="column.key === 'pattern'">
                            <span v-if="record.inferredPattern" class="dc-badge tone-cyan">{{ record.inferredPattern }}</span>
                            <span v-else class="dq-panel-hint">—</span>
                          </template>
                        </template>
                      </a-table>
                    </div>
                  </a-col>

                  <a-col :xs="24" :xl="13">
                    <div class="dq-panel">
                      <div class="dc-section-head dq-panel-head-tight">
                        <span class="dc-section-title">推荐质量规则（勾选后一键生成方案）</span>
                        <a-space :size="8">
                          <a-input v-model:value="profPlanName" size="small" placeholder="输入方案名称" style="width: 200px" />
                          <a-button size="small" type="primary" :loading="profApplying" :disabled="!selectedRecKeys.length" @click="applyProfiler">
                            应用选中 ({{ selectedRecKeys.length }})
                          </a-button>
                        </a-space>
                      </div>
                      <a-table
                        :dataSource="profResult.recommendations"
                        :columns="profRecCols"
                        rowKey="key"
                        size="small"
                        :row-selection="profRecSelection"
                        :pagination="false"
                        :scroll="{ y: 360 }"
                      >
                        <template #bodyCell="{ column, record }">
                          <template v-if="column.key === 'ruleType'">
                            <span class="dc-badge" :class="`tone-${ruleDimensionMeta(record.ruleType).tone}`">
                              {{ ruleTypeName(record.ruleType) }}
                            </span>
                          </template>
                          <template v-else-if="column.key === 'severity'">
                            <span class="dc-badge" :class="severityTone(record.severity)">{{ record.severity }}</span>
                          </template>
                        </template>
                      </a-table>
                    </div>
                  </a-col>
                </a-row>
              </template>
              <div v-else class="dc-empty" style="margin-top: 28px">
                <div class="dc-empty-icon"><RadarChartOutlined /></div>
                <div class="dc-empty-title">智能数据画像待启动</div>
                <div class="dc-empty-desc">已默认选中 PostgreSQL 数据源，选择目标数据表后点击「开始智能画像」，即可自动分析列特征并推荐规则。</div>
              </div>
            </div>
          </div>
        </a-tab-pane>

        <!-- ==================== Tab 3: 方案与任务调度（多表方案 + 定时策略 + 质量报告） ==================== -->
        <a-tab-pane key="plans" tab="方案与任务调度">
          <div class="dq-tab-body">
            <div class="dq-panel" style="margin-bottom: 16px">
              <div class="dc-section-head">
                <div>
                  <span class="dc-section-title">质量检测方案与定时任务策略</span>
                  <p class="dq-sub-desc">单方案支持跨越多个数据源、多张数据表与多类质量规则并汇总生成统一报告，支持 Cron / 周期定时自动巡检与评分告警线。</p>
                </div>
                <span class="dc-section-sub tabular-num">共 {{ plans.length }} 个方案</span>
              </div>

              <a-table :dataSource="plans" :columns="planCols" rowKey="id" size="small" :pagination="false">
                <template #emptyText>
                  <div class="dc-empty" style="padding: 32px 16px">
                    <div class="dc-empty-title">暂无质量检测方案</div>
                    <div class="dc-empty-desc">点击右上角「新建质量方案」或通过「模型与规则库 → 智能画像推荐」一键生成。</div>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'items_count'">
                    <span class="tabular-num">{{ (record.items || []).length }} 项</span>
                  </template>
                  <template v-else-if="column.key === 'last_score'">
                    <span v-if="record.last_score != null" class="glow-pill tabular-num" :class="scoreBadgeClass(record.last_score)">
                      <span class="dot" /> {{ record.last_score }} 分
                    </span>
                    <span v-else class="dq-panel-hint">未执行</span>
                  </template>
                  <template v-else-if="column.key === 'schedule'">
                    <div class="dq-sched-stack">
                      <template v-if="record.schedule_type && record.schedule_type !== 'MANUAL'">
                        <a-tooltip :title="`点击调整调度策略 · ${record.schedule_type}: ${record.schedule_expr || ''}`">
                          <button type="button" class="dq-sched-trigger" @click="openSchedule(record)">
                            <span class="glow-pill" :class="record.enabled ? 'info' : 'muted'">
                              <span class="dot" />
                              {{ record.enabled ? '定时' : '已暂停' }} · {{ formatScheduleSummary(record.schedule_type, record.schedule_expr) }}
                            </span>
                          </button>
                        </a-tooltip>
                        <span v-if="record.schedule_expr" class="dc-code-chip dq-sched-expr tabular-num" :title="record.schedule_expr">
                          {{ record.schedule_expr }}
                        </span>
                      </template>
                      <a-tooltip v-else title="点击配置定时调度策略">
                        <button type="button" class="dq-sched-trigger" @click="openSchedule(record)">
                          <span class="glow-pill muted">手动触发</span>
                        </button>
                      </a-tooltip>
                    </div>
                  </template>
                  <template v-else-if="column.key === 'actions'">
                    <div class="dq-row-actions">
                      <button type="button" class="row-action primary" :disabled="running" @click="runPlan(record.id)">立即检测</button>
                      <button type="button" class="row-action" @click="openPlanDrawer(record)">编辑</button>
                      <button type="button" class="row-action" @click="openSchedule(record)">调度</button>
                      <a-popconfirm title="确认删除该质量方案？" @confirm="deletePlan(record.id)">
                        <button type="button" class="row-action danger">删除</button>
                      </a-popconfirm>
                    </div>
                  </template>
                </template>
              </a-table>
            </div>

            <div class="dq-panel">
              <div class="dc-section-head">
                <span class="dc-section-title">质量检测汇总报告</span>
                <span class="dq-panel-hint">单方案跨多表多规则执行后统一成单 · 点击「查看明细」下钻单表与单规则评估</span>
              </div>

              <a-table :dataSource="reports" :columns="reportCols" rowKey="id" size="small" :pagination="{ pageSize: 8, hideOnSinglePage: true }">
                <template #emptyText>
                  <div class="dc-empty" style="padding: 32px 16px">
                    <div class="dc-empty-title">暂无质检执行报告</div>
                    <div class="dc-empty-desc">执行任意质量方案后，历史得分与耗时明细将归档于此。</div>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'total_score'">
                    <span class="glow-pill tabular-num" :class="scoreBadgeClass(record.total_score)">
                      <span class="dot" /> {{ record.total_score }} 分
                    </span>
                  </template>
                  <template v-else-if="column.key === 'trigger_type'">
                    <span class="dc-badge tone-cyan">{{ triggerLabel(record.trigger_type) }}</span>
                  </template>
                  <template v-else-if="column.key === 'duration_ms'">
                    <span class="mono-text tabular-num">{{ record.duration_ms ?? 0 }} ms</span>
                  </template>
                  <template v-else-if="column.key === 'executed_at'">
                    <span class="mono-text tabular-num" style="font-size: 12px; color: var(--text-muted); white-space: nowrap">{{ formatTime(record.executed_at) }}</span>
                  </template>
                  <template v-else-if="column.key === 'actions'">
                    <div class="dq-row-actions" style="white-space: nowrap">
                      <button type="button" class="row-action primary" @click="openReportDetail(record.id)">查看明细</button>
                      <button type="button" class="row-action" @click="jumpToReportErrors(record.id)">定位异常</button>
                    </div>
                  </template>
                </template>
              </a-table>
            </div>
          </div>
        </a-tab-pane>

        <!-- ==================== Tab 4: 异常数据整改（独立专注的闭环整改工作台） ==================== -->
        <a-tab-pane key="remediate">
          <template #tab>
            <span class="dq-tab-label">
              <span>异常数据整改</span>
              <span v-if="openErrorCount > 0" class="dq-tab-badge danger tabular-num">{{ openErrorCount }}</span>
            </span>
          </template>
          <div class="dq-tab-body">
            <!-- 整改闭环紧凑指标条 -->
            <div class="dq-prof-summary dq-rem-summary">
              <div class="dq-prof-stat">
                <span>待整改异常</span>
                <strong class="mono-text tabular-num" :style="{ color: openErrorCount > 0 ? 'var(--status-danger)' : 'var(--status-ok)' }">{{ openErrorCount }} 条</strong>
              </div>
              <div class="dq-prof-stat">
                <span>已完成回写</span>
                <strong class="mono-text tabular-num" style="color: var(--status-ok)">{{ fixedErrorCount }} 条</strong>
              </div>
              <div class="dq-prof-stat">
                <span>整改闭环率</span>
                <strong class="mono-text tabular-num" style="color: #7dd3fc">{{ dash?.fixRate ?? 100 }}%</strong>
              </div>
              <div class="dq-prof-stat">
                <span>整改机制</span>
                <strong>规则预校验 + 参数化安全回写源表</strong>
              </div>
            </div>

            <section class="dq-remediate-panel" aria-label="异常数据在线整改">
              <div class="dq-remediate-bar">
                <div class="dq-remediate-left">
                  <span class="dc-section-title">异常数据整改清单</span>
                  <a-segmented
                    v-model:value="errorStatusFilter"
                    size="small"
                    :options="[
                      { label: `待整改 (${openErrorCount})`, value: 'OPEN' },
                      { label: `已整改 (${fixedErrorCount})`, value: 'FIXED' },
                      { label: `全部 (${errors.length})`, value: 'ALL' }
                    ]"
                  />
                  <span v-if="tableFilter" class="dc-badge tone-blue">
                    筛选表：{{ tableFilter }}
                    <button type="button" class="dq-chip-close" aria-label="清除表筛选" title="清除表筛选" @click="clearTableFilter">×</button>
                  </span>
                  <span v-if="reportFilterId" class="dc-badge tone-cyan tabular-num">
                    筛选报告 #{{ reportFilterId }}
                    <button type="button" class="dq-chip-close" aria-label="清除报告筛选" title="清除报告筛选" @click="clearReportFilter">×</button>
                  </span>
                </div>
                <div class="dq-remediate-right">
                  <a-space v-if="selectedErrorIds.length > 0" :size="8">
                    <span class="dq-selection-hint tabular-num">已选 {{ selectedErrorIds.length }} 条</span>
                    <a-button size="small" type="primary" @click="batchFixOpen = true">批量回写修正</a-button>
                  </a-space>
                  <span v-else class="dq-panel-hint">点击「整行」对照全部字段快照与实时值，支持行内修正并复检</span>
                </div>
              </div>

              <a-table
                :dataSource="filteredErrors"
                :columns="errCols"
                rowKey="id"
                size="small"
                :row-selection="errorRowSelection"
                :scroll="{ x: 1020 }"
                :pagination="{ pageSize: 10, hideOnSinglePage: true, showTotal: (t: number) => `共 ${t} 条异常记录` }"
              >
                <template #emptyText>
                  <div class="dc-empty">
                    <div class="dc-empty-icon"><CheckCircleOutlined /></div>
                    <div class="dc-empty-title">当前筛选条件下无异常记录</div>
                    <div class="dc-empty-desc">所有数据均符合质检规则，或可切换状态筛选查看已整改历史记录。</div>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'target'">
                    <span class="dc-code-chip">
                      {{ record.table_name }}<span v-if="record.column_name" class="dq-col-chip">.{{ record.column_name }}</span>
                    </span>
                  </template>
                  <template v-else-if="column.key === 'rule'">
                    <div class="dq-rule-cell">
                      <span>{{ record.rule_name || '规则 #' + record.rule_id }}</span>
                      <span class="dc-badge" :class="severityTone(record.severity)">{{ record.severity || 'WARN' }}</span>
                    </div>
                  </template>
                  <template v-else-if="column.key === 'bad_value'">
                    <code class="dq-bad-code">{{ record.bad_value }}</code>
                  </template>
                  <template v-else-if="column.key === 'fix_status'">
                    <span class="glow-pill" :class="record.fix_status === 'FIXED' ? 'ok' : 'danger'">
                      <span class="dot" /> {{ record.fix_status === 'FIXED' ? '已回写' : '待整改' }}
                    </span>
                  </template>
                  <template v-else-if="column.key === 'fix_action'">
                    <div v-if="record.fix_status === 'OPEN'" class="dq-inline-fix">
                      <button
                        type="button"
                        class="row-action"
                        aria-label="查看整行完整数据"
                        title="查看本条数据全部字段（快照与源表实时值）作为整改依据"
                        @click="openRowDetail(record.id)"
                      >
                        <EyeOutlined /> 整行
                      </button>
                      <a-input
                        v-model:value="fixInputs[record.id]"
                        size="small"
                        placeholder="输入合规修正值"
                        class="dq-fix-input"
                        @pressEnter="doFix(record.id)"
                      />
                      <a-button size="small" type="primary" @click="doFix(record.id)">确认回写</a-button>
                      <button
                        type="button"
                        class="row-action primary"
                        title="回查源表当前值验证是否已修复"
                        @click="doRecheck(record.id)"
                      >
                        复检
                      </button>
                    </div>
                    <div v-else class="dq-fixed-summary">
                      <button
                        type="button"
                        class="row-action"
                        aria-label="查看整行完整数据"
                        title="查看本条数据完整字段"
                        @click="openRowDetail(record.id)"
                      >
                        <EyeOutlined /> 整行
                      </button>
                      <span class="dq-fixed-val">已回写 <code class="mono-text">{{ record.fixed_value }}</code></span>
                      <button type="button" class="row-action primary" @click="doRecheck(record.id)">复检</button>
                    </div>
                  </template>
                </template>
              </a-table>
            </section>
          </div>
        </a-tab-pane>

        <!-- ==================== Tab 5: 质量预警中心（平台预警消息详情 + 告警通道） ==================== -->
        <a-tab-pane key="alerts">
          <template #tab>
            <span class="dq-tab-label">
              <span>质量预警中心</span>
              <span v-if="unreadAlertCount > 0" class="dq-tab-badge warn tabular-num">{{ unreadAlertCount }}</span>
            </span>
          </template>
          <div class="dq-tab-body">
            <div class="dq-subtab-bar">
              <a-segmented
                v-model:value="alertsSubTab"
                :options="[
                  { label: `预警消息记录 (${qualityAlerts.length})`, value: 'messages' },
                  { label: `外部告警通道 (${alertChannels.length})`, value: 'channels' }
                ]"
              />
              <span class="dq-panel-hint">
                {{ alertsSubTab === 'messages'
                  ? '当质量规则错误率或质量方案综合评分触及告警阈值时自动生成预警，点击可查看完整触发详情与关联报告'
                  : '预警除推送至本平台预警中心与实时消息弹窗外，还可同步分发至 Webhook、钉钉、飞书与邮件网关' }}
              </span>
            </div>

            <!-- 子视图 A：平台预警消息列表 -->
            <div v-if="alertsSubTab === 'messages'" class="dq-panel">
              <div class="dq-rule-toolbar">
                <a-segmented
                  v-model:value="alertStatusFilter"
                  size="small"
                  :options="[
                    { label: `全部预警 (${qualityAlerts.length})`, value: 'ALL' },
                    { label: `未读 (${unreadAlertCount})`, value: 'UNREAD' },
                    { label: `已读 (${qualityAlerts.length - unreadAlertCount})`, value: 'READ' }
                  ]"
                />
                <a-button size="small" @click="loadQualityAlerts">刷新预警</a-button>
              </div>

              <a-table :dataSource="filteredQualityAlerts" :columns="alertMsgCols" rowKey="id" size="small" :pagination="{ pageSize: 10, hideOnSinglePage: true }">
                <template #emptyText>
                  <div class="dc-empty" style="padding: 36px 16px">
                    <div class="dc-empty-icon"><CheckCircleOutlined /></div>
                    <div class="dc-empty-title">暂无质量预警消息</div>
                    <div class="dc-empty-desc">当任意规则错误率超过告警阈值或方案评分低于告警线时，预警详情将实时记录在此。</div>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'title'">
                    <div class="dq-alert-title-cell">
                      <span v-if="!record.is_read" class="dq-unread-dot" title="未读预警" />
                      <span class="dc-badge tone-amber">{{ record.level || 'WARN' }}</span>
                      <button type="button" class="dq-alert-title-link" @click="openAlertDetail(record)">
                        {{ record.title }}
                      </button>
                    </div>
                  </template>
                  <template v-else-if="column.key === 'score'">
                    <span v-if="record.total_score != null" class="glow-pill tabular-num" :class="scoreBadgeClass(record.total_score)">
                      <span class="dot" /> {{ record.total_score }} 分
                      <span v-if="record.score_threshold != null" style="opacity: 0.72">/ 阈值 {{ record.score_threshold }}</span>
                    </span>
                    <span v-else class="dq-panel-hint">—</span>
                  </template>
                  <template v-else-if="column.key === 'is_read'">
                    <span class="glow-pill" :class="record.is_read ? 'muted' : 'warn'">
                      <span class="dot" /> {{ record.is_read ? '已读' : '未读' }}
                    </span>
                  </template>
                  <template v-else-if="column.key === 'created_at'">
                    <span class="mono-text tabular-num" style="font-size: 12px; color: var(--text-muted)">{{ formatTime(record.created_at) }}</span>
                  </template>
                  <template v-else-if="column.key === 'actions'">
                    <div class="dq-row-actions">
                      <button type="button" class="row-action primary" @click="openAlertDetail(record)">预警详情</button>
                      <button v-if="record.report_id" type="button" class="row-action" @click="openReportDetail(record.report_id)">关联报告</button>
                      <button v-if="!record.is_read" type="button" class="row-action" @click="markAlertRead(record.id)">标为已读</button>
                    </div>
                  </template>
                </template>
              </a-table>
            </div>

            <!-- 子视图 B：外部告警通道 -->
            <div v-else class="dq-panel">
              <div class="dc-section-head">
                <div>
                  <span class="dc-section-title">外部告警通知通道</span>
                  <p class="dq-sub-desc">质量方案默认推送至平台预警中心与实时消息弹窗，可在此扩展 Webhook、钉钉、飞书与邮件网关。</p>
                </div>
                <span class="dc-section-sub tabular-num">共 {{ alertChannels.length }} 条通道</span>
              </div>
              <a-table :dataSource="alertChannels" :columns="channelCols" rowKey="id" size="small" :pagination="false">
                <template #emptyText>
                  <div class="dc-empty" style="padding: 32px 16px">
                    <div class="dc-empty-title">暂无外部告警通道</div>
                    <div class="dc-empty-desc">点击右上角「新增告警通道」接入 Webhook、钉钉、飞书或邮件告警。</div>
                  </div>
                </template>
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'channel_type'">
                    <span class="dc-badge tone-cyan">{{ record.channel_type }}</span>
                  </template>
                  <template v-else-if="column.key === 'enabled'">
                    <span class="glow-pill" :class="record.enabled ? 'ok' : 'muted'">
                      <span class="dot" /> {{ record.enabled ? '已启用' : '已停用' }}
                    </span>
                  </template>
                  <template v-else-if="column.key === 'actions'">
                    <div class="dq-row-actions">
                      <button type="button" class="row-action primary" @click="testChannel(record.id)">测试连通</button>
                      <button type="button" class="row-action" @click="openChannelModal(record)">编辑</button>
                      <a-popconfirm title="确认删除该告警通道？" @confirm="deleteChannel(record.id)">
                        <button type="button" class="row-action danger">删除</button>
                      </a-popconfirm>
                    </div>
                  </template>
                </template>
              </a-table>
            </div>
          </div>
        </a-tab-pane>
      </a-tabs>
    </div>

    <!-- ==================== 抽屉 0: 异常记录整行完整数据与整改依据 ==================== -->
    <a-drawer
      v-model:open="rowDetailOpen"
      :title="rowDetail ? `完整数据与整改依据 — ${rowDetail.error.table_name} (${rowDetail.error.pk_column}=${rowDetail.error.pk_value})` : '完整数据与整改依据'"
      width="780"
    >
      <a-spin :spinning="rowDetailLoading">
        <template v-if="rowDetail">
          <div class="dq-prof-summary" style="margin-bottom: 12px">
            <div class="dq-prof-stat"><span>数据源</span><strong>{{ rowDetail.error.datasource_name || ('#' + rowDetail.error.datasource_id) }}</strong></div>
            <div class="dq-prof-stat"><span>数据表</span><strong class="mono-text">{{ rowDetail.error.table_name }}</strong></div>
            <div class="dq-prof-stat"><span>主键值</span><strong class="mono-text">{{ rowDetail.error.pk_column }} = {{ rowDetail.error.pk_value }}</strong></div>
            <div class="dq-prof-stat"><span>违规字段</span><strong class="mono-text" style="color: #fca5a5">{{ rowDetail.error.column_name || '-' }}</strong></div>
            <div class="dq-prof-stat">
              <span>整改状态</span>
              <span class="glow-pill" :class="rowDetail.error.fix_status === 'FIXED' ? 'ok' : 'danger'" style="width: fit-content">
                <span class="dot" /> {{ rowDetail.error.fix_status === 'FIXED' ? '已回写' : '待整改' }}
              </span>
            </div>
          </div>

          <div class="dq-row-rule-banner">
            <div class="dq-rule-type-cell">
              <strong>违规规则：{{ rowDetail.error.rule_name || ('规则 #' + rowDetail.error.rule_id) }}</strong>
              <span class="dc-badge" :class="severityTone(rowDetail.error.severity)">
                {{ rowDetail.error.severity || 'WARN' }}
              </span>
              <span class="mono-text dq-type-sub">{{ rowDetail.error.rule_type }}</span>
            </div>
            <div class="dq-field-help" style="margin-top: 4px">
              {{ rowDetail.error.rule_description || '对照下方该记录全部字段内容确认正确业务值后回写。' }}
              <span v-if="rowDetail.error.rule_config && Object.keys(rowDetail.error.rule_config).length">
                · 规则参数：<code class="mono-text">{{ formatConfigSummary(rowDetail.error.rule_config) }}</code>
              </span>
            </div>
          </div>

          <a-alert
            v-if="!rowDetail.liveLoaded && rowDetail.liveError"
            type="warning"
            show-icon
            :message="rowDetail.liveError"
            style="margin-bottom: 12px"
          />

          <div class="dq-panel" style="margin-bottom: 14px">
            <div class="dq-panel-head">
              <span class="dq-panel-title">本条记录全部字段（共 {{ (rowDetail.fields || []).length }} 列）</span>
              <a-space :size="8">
                <span class="dq-panel-hint">违规字段与主键已置顶高亮</span>
                <a-button size="small" @click="copyRowJson">复制整行 JSON</a-button>
              </a-space>
            </div>
            <a-table
              :dataSource="rowDetail.fields || []"
              :columns="rowFieldCols"
              rowKey="name"
              size="small"
              :pagination="false"
              :scroll="{ y: 360 }"
              :rowClassName="(rec: any) => rec.isErrorColumn ? 'dq-err-field-row' : (rec.isPkColumn ? 'dq-pk-field-row' : '')"
            >
              <template #bodyCell="{ column, record }">
                <template v-if="column.key === 'field'">
                  <div class="dq-field-name-cell">
                    <span class="mono-text" :style="{ fontWeight: record.isErrorColumn || record.isPkColumn ? 600 : 400 }">{{ record.name }}</span>
                    <span v-if="record.isErrorColumn" class="dc-badge tone-rose" style="height: 18px; font-size: 10px; padding: 0 5px">违规字段</span>
                    <span v-if="record.isPkColumn" class="dc-badge tone-amber" style="height: 18px; font-size: 10px; padding: 0 5px">PK</span>
                  </div>
                  <div v-if="record.type || record.remarks" class="dq-field-meta-sub">
                    <span v-if="record.type" class="mono-text">{{ record.type }}</span>
                    <span v-if="record.remarks"> · {{ record.remarks }}</span>
                  </div>
                </template>
                <template v-else-if="column.key === 'snapshot'">
                  <code v-if="record.isErrorColumn" class="dq-bad-code">{{ formatCellVal(record.snapshotValue) }}</code>
                  <span v-else class="mono-text dq-val-text">{{ formatCellVal(record.snapshotValue) }}</span>
                </template>
                <template v-else-if="column.key === 'live'">
                  <template v-if="rowDetail.liveLoaded">
                    <span class="mono-text dq-val-text" :style="{ color: record.changed ? '#4ade80' : undefined }">
                      {{ formatCellVal(record.liveValue) }}
                    </span>
                    <span v-if="record.changed" class="dc-badge tone-emerald" style="margin-left: 6px; height: 18px; font-size: 10px; padding: 0 5px">已变更</span>
                  </template>
                  <span v-else class="dq-panel-hint">—</span>
                </template>
              </template>
            </a-table>
          </div>

          <!-- 抽屉内直接整改回写区 -->
          <div v-if="rowDetail.error.fix_status === 'OPEN' && rowDetail.error.column_name" class="dq-dynamic-cfg" style="margin-bottom: 0">
            <div class="dq-dynamic-title">依据整行信息直接回写修正（{{ rowDetail.error.column_name }}）</div>
            <a-row :gutter="10" align="middle">
              <a-col :span="9">
                <a-input v-model:value="rowFixForm.newValue" placeholder="输入合规修正值" @pressEnter="doRowDrawerFix" />
              </a-col>
              <a-col :span="9">
                <a-input v-model:value="rowFixForm.fixComment" placeholder="整改依据/备注（可选）" />
              </a-col>
              <a-col :span="6">
                <a-button type="primary" block :loading="rowFixSubmitting" @click="doRowDrawerFix">确认回写源表</a-button>
              </a-col>
            </a-row>
            <div style="margin-top: 8px">
              <a-checkbox v-model:checked="rowFixForm.forceOverride">跳过规则预校验强制回写</a-checkbox>
            </div>
          </div>
          <div v-else-if="rowDetail.error.fix_status === 'FIXED'" class="dq-test-result ok" style="margin-top: 0">
            已完成整改回写：新值 <code class="mono-text">{{ rowDetail.error.fixed_value }}</code>
            <span v-if="rowDetail.error.fix_comment"> · 备注：{{ rowDetail.error.fix_comment }}</span>
          </div>
        </template>
      </a-spin>
    </a-drawer>

    <!-- ==================== 抽屉 1: 报告明细下钻 ==================== -->
    <a-drawer v-model:open="reportDetailOpen" :title="reportDetail ? `质量报告 #${reportDetail.id} — ${reportDetail.plan_name}` : '质量报告详情'" width="860">
      <template v-if="reportDetail && aiStore.capabilities.enabled && aiStore.capabilities.features.qualityGovernance" #extra>
        <a-button
          type="primary"
          size="small"
          data-testid="dq-ai-compare-report"
          @click="triggerAiReportCompare"
        >
          AI 解读报告变化
        </a-button>
      </template>
      <template v-if="reportDetail">
        <div class="dq-prof-summary" style="margin-bottom: 14px">
          <div class="dq-prof-stat"><span>综合评分</span><strong class="tabular-num" :style="{ color: scoreColor(reportDetail.total_score) }">{{ reportDetail.total_score }} 分</strong></div>
          <div class="dq-prof-stat"><span>触发方式</span><strong>{{ triggerLabel(reportDetail.trigger_type) }}</strong></div>
          <div class="dq-prof-stat"><span>检测总行数</span><strong class="tabular-num">{{ reportDetail.total_rows }}</strong></div>
          <div class="dq-prof-stat"><span>总异常行数</span><strong class="tabular-num" style="color: var(--status-danger)">{{ reportDetail.error_rows }}</strong></div>
          <div class="dq-prof-stat"><span>下推耗时</span><strong class="tabular-num">{{ reportDetail.duration_ms ?? 0 }} ms</strong></div>
        </div>
        <a-table :dataSource="reportDetail.details || []" :columns="reportDetailCols" size="small" :pagination="false" :rowKey="(_r: any, i: number) => i">
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'target'">
              <span class="mono-text">{{ record.tableName }}</span><span v-if="record.columnName" class="mono-text dq-col-chip">.{{ record.columnName }}</span>
            </template>
            <template v-else-if="column.key === 'passRate'">
              <span class="glow-pill tabular-num" :class="record.passed === false ? 'danger' : 'ok'">
                <span class="dot" /> {{ record.passRate }}%
              </span>
            </template>
            <template v-else-if="column.key === 'errors'">
              <span class="tabular-num">{{ record.errorRows }}</span>
              <span v-if="record.sampledErrorRows != null && record.errorRows > record.sampledErrorRows" class="dq-panel-hint"> (采样 {{ record.sampledErrorRows }})</span>
            </template>
          </template>
        </a-table>
      </template>
    </a-drawer>

    <!-- ==================== 抽屉 2: 新建/编辑规则 + 动态参数 + 实时试跑 ==================== -->
    <a-drawer v-model:open="ruleDrawerOpen" :title="ruleForm.id ? '编辑质量规则' : '新建质量规则'" width="620">
      <a-form layout="vertical">
        <a-row :gutter="12">
          <a-col :span="14">
            <a-form-item label="规则名称" required>
              <a-input v-model:value="ruleForm.name" placeholder="请输入规则名称，例如：数值区间合理性检查" />
            </a-form-item>
          </a-col>
          <a-col :span="10">
            <a-form-item label="严重度">
              <a-select v-model:value="ruleForm.severity">
                <a-select-option value="CRITICAL">CRITICAL（严重/可阻断门禁）</a-select-option>
                <a-select-option value="WARN">WARN（一般警告）</a-select-option>
                <a-select-option value="INFO">INFO（关注提示）</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>

        <a-form-item label="断言类型（23 类关系型下推规则）" required>
          <a-select v-model:value="ruleForm.ruleType" show-search @change="onRuleTypeChange">
            <a-select-opt-group v-for="grp in catalogGrouped" :key="grp.category" :label="grp.label">
              <a-select-option v-for="item in grp.items" :key="item.ruleType" :value="item.ruleType">
                {{ item.name }} ({{ item.ruleType }})
              </a-select-option>
            </a-select-opt-group>
          </a-select>
          <div v-if="currentRuleMeta" class="dq-field-help">{{ currentRuleMeta.description }}</div>
        </a-form-item>

        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="最低通过率容错 (mostly)">
              <a-input-number v-model:value="ruleForm.mostly" :min="0" :max="1" :step="0.01" style="width: 100%" />
              <div class="dq-field-help">1.0 表示 100% 严格通过；0.98 表示允许 2% 异常容错</div>
            </a-form-item>
          </a-col>
          <a-col :span="12">
            <a-form-item label="错误率告警阈值 (%)">
              <a-input-number v-model:value="ruleForm.alertThreshold" :min="0" :max="100" :step="0.5" style="width: 100%" />
            </a-form-item>
          </a-col>
        </a-row>

        <!-- 动态参数区 -->
        <div v-if="currentRuleMeta && currentRuleMeta.params.length" class="dq-dynamic-cfg">
          <div class="dq-dynamic-title">规则专属参数配置</div>
          <a-form-item v-for="ps in currentRuleMeta.params" :key="ps.key" :label="ps.label" :required="ps.required">
            <a-switch v-if="ps.type === 'boolean'" v-model:checked="ruleForm.config[ps.key]" />
            <a-input-number v-else-if="ps.type === 'number'" v-model:value="ruleForm.config[ps.key]" :placeholder="ps.placeholder" style="width: 100%" />
            <a-select v-else-if="ps.type === 'select'" v-model:value="ruleForm.config[ps.key]">
              <a-select-option v-for="opt in ps.options" :key="opt" :value="opt">{{ opt }}</a-select-option>
            </a-select>
            <a-select v-else-if="ps.type === 'tags'" v-model:value="ruleForm.config[ps.key]" mode="tags" :placeholder="ps.placeholder" style="width: 100%" />
            <a-textarea v-else-if="ps.type === 'sql'" v-model:value="ruleForm.config[ps.key]" :rows="4" :placeholder="ps.placeholder" class="mono-text" />
            <a-input v-else v-model:value="ruleForm.config[ps.key]" :placeholder="ps.placeholder" />
          </a-form-item>
        </div>

        <a-form-item label="规则说明">
          <a-input v-model:value="ruleForm.description" placeholder="说明该规则对应的业务口径（可选）" />
        </a-form-item>

        <!-- 实时试跑面板 -->
        <div class="dq-test-box">
          <div class="dq-dynamic-title">实时下推试跑验证（不写入正式报告）</div>
          <a-row :gutter="8" style="margin-bottom: 8px">
            <a-col :span="8">
              <a-select v-model:value="testTarget.datasourceId" size="small" placeholder="默认选 PostgreSQL" style="width: 100%" @change="onTestDsChange">
                <a-select-opt-group v-for="grp in groupedDatasources" :key="grp.key" :label="grp.label">
                  <a-select-option v-for="ds in grp.items" :key="ds.id" :value="ds.id">{{ ds.name }} ({{ ds.ds_type }})</a-select-option>
                </a-select-opt-group>
              </a-select>
            </a-col>
            <a-col :span="8">
              <a-select v-model:value="testTarget.tableName" size="small" show-search placeholder="选择表" style="width: 100%" @change="onTestTableChange">
                <a-select-option v-for="t in testTables" :key="t" :value="t">{{ t }}</a-select-option>
              </a-select>
            </a-col>
            <a-col :span="8">
              <a-select v-model:value="testTarget.columnName" size="small" allow-clear show-search placeholder="校验字段" style="width: 100%">
                <a-select-option v-for="c in testColumns" :key="c.name" :value="c.name">{{ c.name }}</a-select-option>
              </a-select>
            </a-col>
          </a-row>
          <a-button size="small" :loading="testingRule" @click="runRuleTest">试跑验证</a-button>
          <div v-if="testResult" class="dq-test-result" :class="testResult.passed ? 'ok' : 'danger'">
            <strong>{{ testResult.passed ? '通过' : '未通过' }}</strong> · 通过率 {{ testResult.passRate }}% · 检测 {{ testResult.totalRows }} 行 / 异常 {{ testResult.errorRows }} 行 · {{ testResult.durationMs }} ms
            <div style="margin-top: 4px; opacity: 0.9">{{ testResult.message }}</div>
          </div>
        </div>
      </a-form>

      <template #footer>
        <a-space>
          <a-button @click="ruleDrawerOpen = false">取消</a-button>
          <a-button type="primary" @click="saveRule">保存规则</a-button>
        </a-space>
      </template>
    </a-drawer>

    <!-- ==================== 抽屉 3: 新建/编辑质量方案向导 ==================== -->
    <a-drawer v-model:open="planDrawerOpen" :title="planForm.id ? '编辑质量方案' : '新建质量方案'" width="780">
      <a-form layout="vertical">
        <a-row :gutter="12">
          <a-col :span="12">
            <a-form-item label="方案名称" required><a-input v-model:value="planForm.name" placeholder="请输入方案名称，例如：核心数据表日巡检方案" /></a-form-item>
          </a-col>
          <a-col :span="6">
            <a-form-item label="关联质量模型">
              <a-select v-model:value="planForm.modelId" allow-clear placeholder="可选外部输出">
                <a-select-option v-for="m in models" :key="m.id" :value="m.id">{{ m.name }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="6">
            <a-form-item label="评分告警线"><a-input-number v-model:value="planForm.scoreThreshold" :min="0" :max="100" style="width: 100%" /></a-form-item>
          </a-col>
        </a-row>

        <a-row :gutter="12">
          <a-col :span="8">
            <a-form-item label="检测范围策略">
              <a-select v-model:value="planForm.scope.mode">
                <a-select-option value="ALL">全表扫描（SQL 下推）</a-select-option>
                <a-select-option value="TIME_WINDOW">时间增量窗口</a-select-option>
                <a-select-option value="CUSTOM_WHERE">自定义 WHERE 过滤</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="8" v-if="planForm.scope.mode === 'TIME_WINDOW'">
            <a-form-item label="时间字段名"><a-input v-model:value="planForm.scope.timeColumn" placeholder="如 created_at" /></a-form-item>
          </a-col>
          <a-col :span="8" v-if="planForm.scope.mode === 'TIME_WINDOW'">
            <a-form-item label="回溯小时数"><a-input-number v-model:value="planForm.scope.windowHours" :min="1" style="width: 100%" /></a-form-item>
          </a-col>
          <a-col :span="16" v-if="planForm.scope.mode === 'CUSTOM_WHERE'">
            <a-form-item label="WHERE 过滤表达式"><a-input v-model:value="planForm.scope.whereClause" placeholder="如 status <> 'TEST'" /></a-form-item>
          </a-col>
        </a-row>

        <a-row :gutter="12">
          <a-col :span="8">
            <a-form-item label="单规则异常采样上限"><a-input-number v-model:value="planForm.sampleLimit" :min="10" :max="1000" style="width: 100%" /></a-form-item>
          </a-col>
          <a-col :span="16">
            <a-form-item label="外部告警通知通道">
              <a-select v-model:value="planForm.alertChannelIds" mode="multiple" placeholder="可选：默认已推送站内消息中心">
                <a-select-option v-for="ch in alertChannels" :key="ch.id" :value="ch.id">{{ ch.name }} ({{ ch.channel_type }})</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
        </a-row>

        <div class="dq-dynamic-cfg" :aria-busy="planMetaLoading">
          <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 10px">
            <div style="display: flex; align-items: center; gap: 8px">
              <span class="dq-dynamic-title" style="margin: 0">质检检查项列表（支持跨库、跨表、多规则加权）</span>
              <span v-if="planMetaLoading" class="dq-plan-meta-hint">正在同步表与字段元数据…</span>
            </div>
            <a-button size="small" type="dashed" @click="addPlanItem">+ 添加检查项</a-button>
          </div>
          <div v-if="planForm.items.length" class="dq-plan-item-head" aria-hidden="true">
            <span style="width: 135px">数据源</span>
            <span style="width: 135px">数据表</span>
            <span style="width: 120px">检测字段</span>
            <span style="width: 72px">主键列</span>
            <span style="flex: 1; min-width: 140px">质检规则</span>
            <span style="width: 64px">权重</span>
            <span style="width: 28px; text-align: center">操作</span>
          </div>
          <div v-for="(it, idx) in planForm.items" :key="idx" class="dq-plan-item-row">
            <a-select
              v-model:value="it.datasourceId"
              size="small"
              placeholder="默认 PostgreSQL"
              aria-label="数据源"
              style="width: 142px"
              @change="onPlanItemDsChange(it)"
            >
              <a-select-opt-group v-for="grp in groupedDatasources" :key="grp.key" :label="grp.label">
                <a-select-option v-for="ds in grp.items" :key="ds.id" :value="ds.id">{{ ds.name }}</a-select-option>
              </a-select-opt-group>
            </a-select>
            <a-select
              v-model:value="it.tableName"
              size="small"
              show-search
              placeholder="表名"
              aria-label="数据表"
              style="width: 135px"
              @change="onPlanItemTableChange(it)"
            >
              <a-select-option v-for="t in (dsTablesCache[it.datasourceId] || [])" :key="t" :value="t">{{ t }}</a-select-option>
            </a-select>
            <a-select
              v-model:value="it.columnName"
              size="small"
              allow-clear
              show-search
              placeholder="字段(表级可空)"
              aria-label="检测字段"
              style="width: 120px"
            >
              <a-select-option v-for="c in (tableColsCache[`${it.datasourceId}:${it.tableName}`] || [])" :key="c.name" :value="c.name">{{ c.name }}</a-select-option>
            </a-select>
            <a-input v-model:value="it.pkColumn" size="small" placeholder="id" aria-label="主键列" style="width: 72px" />
            <a-select
              v-model:value="it.ruleId"
              size="small"
              show-search
              placeholder="选择规则"
              aria-label="质检规则"
              style="flex: 1; min-width: 140px"
            >
              <a-select-option v-for="r in rules" :key="r.id" :value="r.id">{{ r.name }} ({{ r.rule_type }})</a-select-option>
            </a-select>
            <a-input-number v-model:value="it.weight" size="small" :min="1" :max="100" aria-label="权重" style="width: 64px" />
            <button type="button" class="row-action danger" aria-label="删除检查项" title="删除检查项" @click="planForm.items.splice(idx, 1)">删</button>
          </div>
        </div>
      </a-form>

      <template #footer>
        <a-space>
          <a-button @click="planDrawerOpen = false">取消</a-button>
          <a-button type="primary" :loading="planSaving" @click="savePlan">保存方案</a-button>
        </a-space>
      </template>
    </a-drawer>

    <!-- ==================== 弹窗：批量回写修正 ==================== -->
    <a-modal v-model:open="batchFixOpen" title="批量在线回写修正" @ok="doBatchFix" okText="确认批量回写" cancelText="取消">
      <a-form layout="vertical">
        <a-form-item :label="`将为选中的 ${selectedErrorIds.length} 条异常记录统一回写新值`" required>
          <a-input v-model:value="batchFixForm.newValue" placeholder="输入合规修正值" />
        </a-form-item>
        <a-form-item label="整改说明">
          <a-input v-model:value="batchFixForm.fixComment" placeholder="如：按业务工单批量补齐默认手机号" />
        </a-form-item>
        <a-form-item>
          <a-checkbox v-model:checked="batchFixForm.forceOverride">跳过规则预校验强制回写（谨慎使用）</a-checkbox>
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- ==================== 弹窗：可视化定时调度策略（与数据采集与整编保持统一） ==================== -->
    <ScheduleConfigModal
      v-model:open="schedOpen"
      :task-name="schedTarget?.name"
      mode="quality"
      :schedule-type="schedForm.scheduleType"
      :schedule-expr="schedForm.scheduleExpr"
      :enabled="schedForm.enabled"
      :saving="schedSaving"
      @save="saveSchedule"
    />

    <!-- ==================== 弹窗：质量模型 ==================== -->
    <a-modal v-model:open="modelModalOpen" :title="modelForm.id ? '编辑质量模型' : '新建质量模型'" @ok="saveModel" okText="保存模型" cancelText="取消">
      <a-form layout="vertical">
        <a-form-item label="模型名称" required><a-input v-model:value="modelForm.name" placeholder="请输入质量模型名称" /></a-form-item>
        <a-form-item label="质检结果输出数据源（支持关系型 / 数仓 / 检索引擎）">
          <a-select v-model:value="modelForm.outputDatasourceId" allow-clear placeholder="默认选 PostgreSQL">
            <a-select-opt-group v-for="grp in groupedDatasources" :key="grp.key" :label="grp.label">
              <a-select-option v-for="ds in grp.items" :key="ds.id" :value="ds.id">{{ ds.name }} ({{ ds.ds_type }})</a-select-option>
            </a-select-opt-group>
          </a-select>
        </a-form-item>
        <a-form-item label="结果输出表名"><a-input v-model:value="modelForm.outputTable" placeholder="dq_quality_result_export" /></a-form-item>
        <a-form-item label="模型描述"><a-input v-model:value="modelForm.description" placeholder="说明该模型面向的质量主题及结果归档用途（可选）" /></a-form-item>
      </a-form>
    </a-modal>

    <!-- ==================== 抽屉 4: 质量预警详情下钻 ==================== -->
    <a-drawer
      v-model:open="alertDetailOpen"
      :title="alertDetail ? `质量预警详情 #${alertDetail.id}` : '质量预警详情'"
      width="760"
    >
      <a-spin :spinning="alertDetailLoading">
        <template v-if="alertDetail">
          <div class="dq-alert-hero">
            <div class="dq-alert-hero-top">
              <span class="dc-badge tone-amber">{{ alertDetail.level || 'WARN' }}</span>
              <span class="glow-pill" :class="alertDetail.is_read ? 'muted' : 'warn'">
                <span class="dot" /> {{ alertDetail.is_read ? '已读' : '未读预警' }}
              </span>
              <span class="mono-text tabular-num" style="margin-left: auto; font-size: 12px; color: var(--text-muted)">
                {{ formatTime(alertDetail.created_at) }}
              </span>
            </div>
            <div class="dq-alert-hero-title">{{ alertDetail.title }}</div>
            <div class="dq-prof-summary" style="margin: 10px 0 0">
              <div class="dq-prof-stat"><span>关联质量方案</span><strong>{{ alertDetail.plan_name || '—' }}</strong></div>
              <div class="dq-prof-stat">
                <span>综合评分 / 告警线</span>
                <strong class="mono-text tabular-num" :style="{ color: scoreColor(alertDetail.total_score ?? 100) }">
                  {{ alertDetail.total_score ?? '—' }} / {{ alertDetail.score_threshold ?? '—' }} 分
                </strong>
              </div>
              <div class="dq-prof-stat"><span>触发方式</span><strong>{{ triggerLabel(alertDetail.trigger_type) }}</strong></div>
              <div class="dq-prof-stat">
                <span>检出异常 / 总扫描</span>
                <strong class="mono-text tabular-num" style="color: var(--status-danger)">
                  {{ alertDetail.error_rows ?? 0 }} / {{ alertDetail.total_rows ?? 0 }} 行
                </strong>
              </div>
            </div>
          </div>

          <div class="dq-row-rule-banner" style="margin-top: 14px">
            <div style="font-weight: 600; margin-bottom: 6px; color: #fde68a">触发告警原因</div>
            <ul class="dq-alert-reason-list">
              <li v-for="(reason, idx) in (alertDetail.triggerReasons || [])" :key="idx">{{ reason }}</li>
              <li v-if="!(alertDetail.triggerReasons || []).length">{{ alertDetail.content || '触发规则或方案质量阈值告警' }}</li>
            </ul>
          </div>

          <div v-if="(alertDetail.reportDetails || []).length" class="dq-panel" style="margin-top: 14px">
            <div class="dc-section-head dq-panel-head-tight">
              <span class="dc-section-title">关联报告检查项明细</span>
              <span class="dq-panel-hint">共 {{ alertDetail.reportDetails.length }} 项</span>
            </div>
            <a-table
              :dataSource="alertDetail.reportDetails"
              :columns="reportDetailCols"
              size="small"
              :pagination="false"
              :rowKey="(_r: any, i: number) => i"
            >
              <template #bodyCell="{ column, record }">
                <template v-if="column.key === 'target'">
                  <span class="mono-text">{{ record.tableName }}</span><span v-if="record.columnName" class="mono-text dq-col-chip">.{{ record.columnName }}</span>
                </template>
                <template v-else-if="column.key === 'passRate'">
                  <span class="glow-pill tabular-num" :class="record.passed === false ? 'danger' : 'ok'">
                    <span class="dot" /> {{ record.passRate }}%
                  </span>
                </template>
                <template v-else-if="column.key === 'errors'">
                  <span class="tabular-num">{{ record.errorRows }}</span>
                </template>
              </template>
            </a-table>
          </div>

          <div class="dq-alert-drawer-foot">
            <a-space :size="10">
              <a-button v-if="alertDetail.report_id" type="primary" @click="jumpFromAlertToErrors(alertDetail.report_id)">
                前往异常整改
              </a-button>
              <a-button v-if="alertDetail.report_id" @click="openReportDetail(alertDetail.report_id)">
                查看完整报告 #{{ alertDetail.report_id }}
              </a-button>
              <a-button v-if="!alertDetail.is_read" @click="markAlertRead(alertDetail.id)">
                标记已读
              </a-button>
            </a-space>
          </div>
        </template>
      </a-spin>
    </a-drawer>

    <!-- ==================== 弹窗：外部告警通道 ==================== -->
    <a-modal v-model:open="channelModalOpen" :title="channelForm.id ? '编辑告警通道' : '新增告警通道'" @ok="saveChannel" okText="保存通道" cancelText="取消">
      <a-form layout="vertical">
        <a-form-item label="通道名称" required><a-input v-model:value="channelForm.name" placeholder="如：数据运维钉钉群" /></a-form-item>
        <a-form-item label="通道类型">
          <a-select v-model:value="channelForm.channelType">
            <a-select-option value="WEBHOOK">通用 Webhook (POST JSON)</a-select-option>
            <a-select-option value="DINGTALK">钉钉机器人</a-select-option>
            <a-select-option value="FEISHU">飞书机器人</a-select-option>
            <a-select-option value="EMAIL">邮件告警网关</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="目标 Webhook / 网关 URL" required><a-input v-model:value="channelForm.config.url" placeholder="https://..." /></a-form-item>
        <a-form-item label="签名密钥 / Token（可选）"><a-input v-model:value="channelForm.config.secret" /></a-form-item>
        <a-form-item label="启用"><a-switch v-model:checked="channelForm.enabled" /></a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, nextTick, onMounted, onUnmounted } from 'vue'
import {
  aiStore,
  openQualityReportCompareFromPage,
  openQualityRuleSuggestFromPage
} from '../stores/aiAssistant'
import { useRoute, useRouter } from 'vue-router'
import * as echarts from 'echarts'
import { message } from 'ant-design-vue'
import {
  ReloadOutlined,
  DownloadOutlined,
  PlayCircleOutlined,
  PlusOutlined,
  CheckCircleOutlined,
  ExclamationCircleOutlined,
  RadarChartOutlined,
  EyeOutlined
} from '@ant-design/icons-vue'
import http from '../api/http'
import ScheduleConfigModal from '../components/pipeline/ScheduleConfigModal.vue'
import { formatScheduleSummary } from '../components/pipeline/scheduleUtils'
import { usePageAdapter } from '../assistant/usePageAdapter'

const route = useRoute()
const router = useRouter()

const activeTab = ref('dashboard')
const dashDays = ref<number>(30)
const rulesSubTab = ref<'rules' | 'models' | 'profiler'>('rules')
const alertsSubTab = ref<'messages' | 'channels'>('messages')
const alertStatusFilter = ref<'ALL' | 'UNREAD' | 'READ'>('ALL')

const loading = ref(false)
const running = ref(false)
const dash = ref<any>(null)
const plans = ref<any[]>([])
const reports = ref<any[]>([])
const errors = ref<any[]>([])
const models = ref<any[]>([])
const rules = ref<any[]>([])
const ruleCatalog = ref<any[]>([])
const alertChannels = ref<any[]>([])
const qualityAlerts = ref<any[]>([])
const datasources = ref<any[]>([])

const errorStatusFilter = ref<'ALL' | 'OPEN' | 'FIXED'>('ALL')
const tableFilter = ref<string>('')
const reportFilterId = ref<number | null>(null)
const ruleCatFilter = ref<string>('ALL')
const modelDomainFilter = ref<string>('ALL')
const fixInputs = reactive<Record<number, string>>({})
const selectedErrorIds = ref<number[]>([])

const stripBracketPrefix = (text?: string) => (text || '').replace(/^【[^】]+】\s*/, '')
const modelDomainMeta = (name?: string) => {
  const s = name || ''
  if (s.includes('测绘地理')) return { label: '测绘地理', group: '测绘地理', tone: 'emerald' }
  if (s.includes('气象水文')) return { label: '气象水文', group: '气象水文', tone: 'cyan' }
  if (s.includes('电磁频谱')) return { label: '电磁频谱', group: '电磁频谱', tone: 'violet' }
  if (s.includes('导航视频')) return { label: '导航视频', group: '导航视频', tone: 'amber' }
  if (s.includes('过航')) return { label: '过航专题', group: '过航专题', tone: 'blue' }
  if (s.includes('实时流')) return { label: '实时流', group: '平台治理', tone: 'cyan' }
  if (s.includes('多源融合')) return { label: '多源融合', group: '平台治理', tone: 'violet' }
  if (s.includes('三维态势')) return { label: '三维态势', group: '平台治理', tone: 'emerald' }
  if (s.includes('数据服务')) return { label: '数据服务', group: '平台治理', tone: 'blue' }
  return { label: '综合治理', group: '平台治理', tone: 'slate' }
}
const filteredModels = computed(() => {
  if (modelDomainFilter.value === 'ALL') return models.value
  return models.value.filter((m) => modelDomainMeta(m.name).group === modelDomainFilter.value)
})

// ==================== 数据源分组（对应数据源管理：关系型 / 湖仓数仓 / 检索引擎）与默认 PostgreSQL ====================
const groupedDatasources = computed(() => {
  const rel: any[] = []
  const wh: any[] = []
  const search: any[] = []
  for (const ds of datasources.value) {
    const t = String(ds.ds_type || '').toUpperCase()
    if (['POSTGRESQL', 'MYSQL', 'ORACLE', 'DAMENG'].includes(t)) rel.push(ds)
    else if (['HIVE', 'ICEBERG', 'TRINO'].includes(t)) wh.push(ds)
    else search.push(ds)
  }
  const groups: Array<{ key: string; label: string; items: any[] }> = []
  if (rel.length) groups.push({ key: 'rel', label: '关系型数据库', items: rel })
  if (wh.length) groups.push({ key: 'wh', label: '湖仓与数仓', items: wh })
  if (search.length) groups.push({ key: 'search', label: '检索引擎', items: search })
  return groups
})

const defaultPgDatasourceId = computed<number | undefined>(() => {
  const pgs = datasources.value.filter((d) => String(d.ds_type || '').toUpperCase() === 'POSTGRESQL')
  if (pgs.length) {
    const primary =
      pgs.find((d) => Number(d.id) === 1 || String(d.name || '').includes('平台主库')) ||
      pgs.find((d) => String(d.host || '').toLowerCase() === 'postgres') ||
      pgs[0]
    return primary.id
  }
  return datasources.value[0]?.id
})

const formatCompactNum = (n: number) => {
  const num = Number(n || 0)
  if (num >= 10000) return `${(num / 10000).toFixed(1)}万`
  return num.toLocaleString()
}
const formatTime = (v: any) => (v ? String(v).replace('T', ' ').slice(0, 19) : '—')

const unreadAlertCount = computed(() => qualityAlerts.value.filter((a) => !a.is_read).length)
const filteredQualityAlerts = computed(() => {
  if (alertStatusFilter.value === 'UNREAD') return qualityAlerts.value.filter((a) => !a.is_read)
  if (alertStatusFilter.value === 'READ') return qualityAlerts.value.filter((a) => Boolean(a.is_read))
  return qualityAlerts.value
})

const RING_CIRCUMFERENCE = 2 * Math.PI * 38
const scoreRingOffset = computed(() => {
  const score = Math.max(0, Math.min(100, Number(dash.value?.avgScore ?? 0)))
  return RING_CIRCUMFERENCE * (1 - score / 100)
})

const scoreColor = (s: number) => (s >= 95 ? '#4ade80' : s >= 80 ? '#fbbf24' : '#f87171')
const scoreBadgeClass = (s: number) => (s >= 95 ? 'ok' : s >= 80 ? 'warn' : 'danger')
const triggerLabel = (t: string) => ({ MANUAL: '手动执行', SCHEDULE: '定时巡检', ETL_GATE: 'ETL 门禁' }[t] || t || '手动')
const severityTone = (sev?: string) => {
  const s = (sev || 'WARN').toUpperCase()
  if (s === 'CRITICAL') return 'tone-rose'
  if (s === 'INFO') return 'tone-blue'
  return 'tone-amber'
}
const ruleDimensionMeta = (rt?: string) => {
  const t = (rt || '').toUpperCase()
  if (t.includes('NULL') || t.includes('EMPTY') || t.includes('COMPLET')) return { label: '完整性', tone: 'blue' }
  if (t.includes('UNIQUE') || t.includes('DUPLICATE') || t.includes('PK')) return { label: '唯一性', tone: 'violet' }
  if (t.includes('FRESH') || t.includes('TIME') || t.includes('DELAY') || t.includes('LAG')) return { label: '及时性', tone: 'cyan' }
  if (t.includes('REGEX') || t.includes('RANGE') || t.includes('BETWEEN') || t.includes('IN_SET') || t.includes('ENUM') || t.includes('FORMAT') || t.includes('LENGTH') || t.includes('TYPE')) {
    return { label: '有效性', tone: 'emerald' }
  }
  if (t.includes('CROSS') || t.includes('FOREIGN') || t.includes('REF') || t.includes('COMPARE') || t.includes('DRIFT') || t.includes('SCHEMA') || t.includes('COLUMN_COUNT')) {
    return { label: '一致性', tone: 'amber' }
  }
  return { label: '准确性', tone: 'rose' }
}

const openErrorCount = computed(() => errors.value.filter((e) => e.fix_status === 'OPEN').length)
const fixedErrorCount = computed(() => errors.value.filter((e) => e.fix_status === 'FIXED').length)
const filteredErrors = computed(() => {
  if (errorStatusFilter.value === 'ALL') return errors.value
  return errors.value.filter((e) => e.fix_status === errorStatusFilter.value)
})

const catalogMap = computed(() => {
  const m: Record<string, any> = {}
  for (const c of ruleCatalog.value) m[c.ruleType] = c
  return m
})

const catalogGrouped = computed(() => {
  const groups: Record<string, { category: string; label: string; items: any[] }> = {}
  for (const item of ruleCatalog.value) {
    if (!groups[item.category]) groups[item.category] = { category: item.category, label: item.categoryLabel, items: [] }
    groups[item.category].items.push(item)
  }
  return Object.values(groups)
})

const ruleTypeName = (rt: string) => catalogMap.value[rt]?.name || rt
const filteredRules = computed(() => {
  if (ruleCatFilter.value === 'ALL') return rules.value
  return rules.value.filter((r) => catalogMap.value[r.rule_type]?.category === ruleCatFilter.value)
})

const errorRowSelection = computed(() => ({
  selectedRowKeys: selectedErrorIds.value,
  onChange: (keys: any[]) => { selectedErrorIds.value = keys as number[] },
  getCheckboxProps: (record: any) => ({ disabled: record.fix_status === 'FIXED' })
}))

// ==================== 6 组监控图表实例与防抖 ResizeObserver ====================
const dashRootRef = ref<HTMLElement>()
const scoreChartRef = ref<HTMLElement>()
const planChartRef = ref<HTMLElement>()
const ruleTrendChartRef = ref<HTMLElement>()
const tableTrendChartRef = ref<HTMLElement>()
const tableChartRef = ref<HTMLElement>()
const radarChartRef = ref<HTMLElement>()

let dqCharts: echarts.ECharts[] = []
let dqResizeObserver: ResizeObserver | null = null
let dqResizeRaf: number | null = null

const tooltipStyle = {
  backgroundColor: 'rgba(11, 22, 48, 0.96)',
  borderColor: '#355585',
  borderWidth: 1,
  textStyle: { color: '#e9eff8', fontSize: 12 },
  extraCssText: 'box-shadow: 0 10px 26px rgba(0, 0, 0, 0.45); border-radius: 8px;'
}

const trendPalette = ['#689fff', '#38bdf8', '#fbbf24', '#a78bfa', '#f87171']

const disposeCharts = () => {
  for (const c of dqCharts) {
    try { c.dispose() } catch { /* ignore */ }
  }
  dqCharts = []
  if (dqResizeObserver) {
    dqResizeObserver.disconnect()
    dqResizeObserver = null
  }
  if (dqResizeRaf !== null) {
    window.cancelAnimationFrame(dqResizeRaf)
    dqResizeRaf = null
  }
}

const renderCharts = () => {
  disposeCharts()
  if (!dash.value || activeTab.value !== 'dashboard') return

  // 1. 质量评分与任务数量趋势（双轴：任务执行数柱状 + 综合评分平滑面积 + 95 分警戒线）
  if (scoreChartRef.value) {
    const c = echarts.init(scoreChartRef.value)
    const rows = dash.value.scoreTaskTrend || []
    c.setOption({
      backgroundColor: 'transparent',
      legend: {
        top: 0,
        left: 'center',
        itemWidth: 12,
        itemHeight: 8,
        itemGap: 18,
        textStyle: { color: '#8ea3c2', fontSize: 11 }
      },
      grid: { top: 38, right: 44, bottom: 26, left: 42 },
      tooltip: {
        trigger: 'axis',
        axisPointer: { type: 'shadow', shadowStyle: { color: 'rgba(104, 159, 255, 0.08)' } },
        ...tooltipStyle
      },
      xAxis: {
        type: 'category',
        data: rows.map((t: any) => t.date),
        axisLine: { lineStyle: { color: '#263f66' } },
        axisTick: { show: false },
        axisLabel: { color: '#8ea3c2', fontSize: 11 }
      },
      yAxis: [
        {
          type: 'value',
          name: '任务数',
          minInterval: 1,
          nameTextStyle: { color: '#7286a8', fontSize: 10 },
          splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.45)', type: 'dashed' } },
          axisLabel: { color: '#8ea3c2', fontSize: 11 }
        },
        {
          type: 'value',
          name: '评分',
          min: 60,
          max: 100,
          nameTextStyle: { color: '#7286a8', fontSize: 10 },
          splitLine: { show: false },
          axisLabel: { color: '#7dd3fc', fontSize: 11 }
        }
      ],
      series: [
        {
          name: '任务执行数',
          type: 'bar',
          yAxisIndex: 0,
          barMaxWidth: 20,
          itemStyle: {
            borderRadius: [4, 4, 0, 0],
            color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
              { offset: 0, color: '#689fff' },
              { offset: 1, color: 'rgba(22, 93, 255, 0.28)' }
            ])
          },
          data: rows.map((t: any) => Number(t.run_count || 0))
        },
        {
          name: '综合均分',
          type: 'line',
          yAxisIndex: 1,
          smooth: 0.35,
          symbol: 'circle',
          symbolSize: 6,
          itemStyle: { color: '#38bdf8', borderColor: '#0c1830', borderWidth: 1.5 },
          lineStyle: { width: 2.4, color: '#38bdf8' },
          areaStyle: {
            color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
              { offset: 0, color: 'rgba(56, 189, 248, 0.24)' },
              { offset: 1, color: 'rgba(56, 189, 248, 0.01)' }
            ])
          },
          markLine: {
            silent: true,
            symbol: 'none',
            lineStyle: { type: 'dashed', color: '#fbbf24', width: 1.2 },
            label: { color: '#fde68a', fontSize: 10, formatter: '95 分基线', position: 'insideEndTop' },
            data: [{ yAxis: 95 }]
          },
          data: rows.map((t: any) => Number(t.avg_score || 0))
        }
      ]
    })
    dqCharts.push(c)
  }

  // 2. 任务执行情况与方案分布（柱状：执行次数 / 折线：平均分）
  if (planChartRef.value) {
    const c = echarts.init(planChartRef.value)
    const pd = dash.value.planDistribution || []
    c.setOption({
      backgroundColor: 'transparent',
      legend: {
        top: 0,
        left: 'center',
        itemWidth: 10,
        itemHeight: 8,
        itemGap: 16,
        textStyle: { color: '#8ea3c2', fontSize: 11 }
      },
      grid: { top: 36, right: 40, bottom: 38, left: 38 },
      tooltip: {
        trigger: 'axis',
        ...tooltipStyle,
        formatter: (params: any[]) => {
          if (!params?.length) return ''
          const p = pd[params[0].dataIndex]
          return `<div style="font-weight:600;color:#93c5fd;margin-bottom:4px">${p?.plan_name || ''}</div>` +
            `<div>执行次数：<strong style="font-family:var(--font-mono)">${p?.run_count ?? 0}</strong> 次</div>` +
            `<div>平均评分：<strong style="color:#4ade80;font-family:var(--font-mono)">${p?.avg_score ?? 0}</strong> 分</div>` +
            `<div>调度模式：${p?.schedule_type && p.schedule_type !== 'MANUAL' ? (p.enabled ? '定时运行中' : '定时已暂停') : '手动触发'}</div>`
        }
      },
      xAxis: {
        type: 'category',
        data: pd.map((p: any) => {
          const nm = String(p.plan_name || '')
          return nm.length > 7 ? `${nm.slice(0, 7)}…` : nm
        }),
        axisLine: { lineStyle: { color: '#263f66' } },
        axisTick: { show: false },
        axisLabel: { color: '#c8d6e5', fontSize: 10.5, interval: 0, rotate: pd.length > 4 ? 14 : 0 }
      },
      yAxis: [
        {
          type: 'value',
          name: '次数',
          minInterval: 1,
          nameTextStyle: { color: '#7286a8', fontSize: 10 },
          splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.45)', type: 'dashed' } },
          axisLabel: { color: '#8ea3c2', fontSize: 11 }
        },
        {
          type: 'value',
          name: '均分',
          min: 0,
          max: 100,
          nameTextStyle: { color: '#7286a8', fontSize: 10 },
          splitLine: { show: false },
          axisLabel: { color: '#4ade80', fontSize: 11 }
        }
      ],
      series: [
        {
          name: '执行次数',
          type: 'bar',
          barMaxWidth: 20,
          itemStyle: { color: '#3b78ff', borderRadius: [4, 4, 0, 0] },
          data: pd.map((p: any) => Number(p.run_count || 0))
        },
        {
          name: '平均评分',
          type: 'line',
          yAxisIndex: 1,
          smooth: 0.3,
          symbolSize: 6,
          itemStyle: { color: '#4ade80' },
          lineStyle: { width: 2.2, color: '#4ade80' },
          data: pd.map((p: any) => Number(p.avg_score || 0))
        }
      ]
    })
    dqCharts.push(c)
  }

  // 3. 按规则的质检数据趋势（多曲线平滑折线图）
  if (ruleTrendChartRef.value) {
    const c = echarts.init(ruleTrendChartRef.value)
    const rt = dash.value.ruleTrend || { dates: [], series: [] }
    const series = (rt.series || []).map((s: any, i: number) => ({
      name: s.name,
      type: 'line',
      smooth: 0.35,
      symbol: 'circle',
      symbolSize: 5,
      itemStyle: { color: trendPalette[i % trendPalette.length] },
      lineStyle: { width: 2, color: trendPalette[i % trendPalette.length] },
      data: s.data || []
    }))
    c.setOption({
      backgroundColor: 'transparent',
      legend: {
        bottom: 0,
        left: 'center',
        type: 'scroll',
        itemWidth: 10,
        itemHeight: 8,
        pageIconColor: '#93c5fd',
        pageTextStyle: { color: '#8ea3c2', fontSize: 10 },
        textStyle: { color: '#8ea3c2', fontSize: 11 }
      },
      grid: { top: 28, right: 20, bottom: 44, left: 42 },
      tooltip: { trigger: 'axis', ...tooltipStyle },
      xAxis: {
        type: 'category',
        data: rt.dates || [],
        axisLine: { lineStyle: { color: '#263f66' } },
        axisTick: { show: false },
        axisLabel: { color: '#8ea3c2', fontSize: 11 }
      },
      yAxis: {
        type: 'value',
        name: '异常行',
        minInterval: 1,
        nameTextStyle: { color: '#7286a8', fontSize: 10 },
        splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.45)', type: 'dashed' } },
        axisLabel: { color: '#8ea3c2', fontSize: 11 }
      },
      series
    })
    dqCharts.push(c)
  }

  // 4. 按数据表的质检数据趋势（多曲线平滑折线图）
  if (tableTrendChartRef.value) {
    const c = echarts.init(tableTrendChartRef.value)
    const tt = dash.value.tableTrend || { dates: [], series: [] }
    const series = (tt.series || []).map((s: any, i: number) => ({
      name: s.name,
      type: 'line',
      smooth: 0.35,
      symbol: 'diamond',
      symbolSize: 6,
      itemStyle: { color: trendPalette[(i + 1) % trendPalette.length] },
      lineStyle: { width: 2, color: trendPalette[(i + 1) % trendPalette.length] },
      data: s.data || []
    }))
    c.setOption({
      backgroundColor: 'transparent',
      legend: {
        bottom: 0,
        left: 'center',
        type: 'scroll',
        itemWidth: 10,
        itemHeight: 8,
        pageIconColor: '#93c5fd',
        pageTextStyle: { color: '#8ea3c2', fontSize: 10 },
        textStyle: { color: '#8ea3c2', fontSize: 11 }
      },
      grid: { top: 28, right: 20, bottom: 44, left: 42 },
      tooltip: { trigger: 'axis', ...tooltipStyle },
      xAxis: {
        type: 'category',
        data: tt.dates || [],
        axisLine: { lineStyle: { color: '#263f66' } },
        axisTick: { show: false },
        axisLabel: { color: '#8ea3c2', fontSize: 11 }
      },
      yAxis: {
        type: 'value',
        name: '异常行',
        minInterval: 1,
        nameTextStyle: { color: '#7286a8', fontSize: 10 },
        splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.45)', type: 'dashed' } },
        axisLabel: { color: '#8ea3c2', fontSize: 11 }
      },
      series
    })
    dqCharts.push(c)
  }

  // 5. 数据表异常与整改闭环分布（水平堆叠条形图，点击直达该表整改）
  if (tableChartRef.value) {
    const c = echarts.init(tableChartRef.value)
    const byTable = (dash.value.byTable || []).slice().reverse()
    c.setOption({
      backgroundColor: 'transparent',
      legend: { top: 0, left: 'center', textStyle: { color: '#8ea3c2', fontSize: 11 }, itemWidth: 10, itemHeight: 10 },
      grid: { top: 32, right: 24, bottom: 22, left: 152 },
      tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' }, ...tooltipStyle },
      xAxis: {
        type: 'value',
        minInterval: 1,
        splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.45)', type: 'dashed' } },
        axisLabel: { color: '#8ea3c2', fontSize: 11 }
      },
      yAxis: {
        type: 'category',
        data: byTable.map((t: any) => t.table_name),
        axisLine: { lineStyle: { color: '#263f66' } },
        axisTick: { show: false },
        axisLabel: { color: '#c8d6e5', fontSize: 11 }
      },
      series: [
        { name: '已整改', type: 'bar', stack: 'err', barMaxWidth: 15, itemStyle: { color: '#4ade80' }, data: byTable.map((t: any) => Number(t.fixed_count || 0)) },
        { name: '待整改', type: 'bar', stack: 'err', barMaxWidth: 15, itemStyle: { color: '#f87171', borderRadius: [0, 4, 4, 0] }, data: byTable.map((t: any) => Number(t.open_count ?? ((t.error_count || 0) - (t.fixed_count || 0)))) }
      ]
    })
    c.on('click', (params: any) => {
      if (params?.name) {
        tableFilter.value = String(params.name)
        activeTab.value = 'remediate'
        loadErrors()
      }
    })
    dqCharts.push(c)
  }

  // 6. 六维数据质量健康雷达图
  if (radarChartRef.value) {
    const c = echarts.init(radarChartRef.value)
    const dims = dash.value.dimensionScores || [
      { dimension: '完整性', score: 100 }, { dimension: '有效性', score: 100 },
      { dimension: '唯一性', score: 100 }, { dimension: '一致性', score: 100 },
      { dimension: '及时性', score: 100 }, { dimension: '准确性', score: 100 }
    ]
    c.setOption({
      backgroundColor: 'transparent',
      tooltip: {
        trigger: 'item',
        ...tooltipStyle,
        formatter: () => {
          const rows = dims.map((d: any) =>
            `<div style="display:flex;justify-content:space-between;gap:14px"><span>${d.dimension}</span><strong style="font-family:var(--font-mono);color:#7dd3fc">${d.score}%</strong></div>`
          )
          return `<div style="font-weight:600;color:#93c5fd;margin-bottom:4px">六维质量健康得分</div>${rows.join('')}`
        }
      },
      radar: {
        radius: '66%',
        center: ['50%', '53%'],
        indicator: dims.map((d: any) => ({ name: `${d.dimension} ${d.score}%`, max: 100 })),
        axisName: { color: '#c8d6e5', fontSize: 11 },
        splitNumber: 4,
        splitLine: { lineStyle: { color: 'rgba(104, 159, 255, 0.18)' } },
        splitArea: { areaStyle: { color: ['rgba(22, 93, 255, 0.03)', 'rgba(22, 93, 255, 0.07)'] } },
        axisLine: { lineStyle: { color: 'rgba(104, 159, 255, 0.25)' } }
      },
      series: [{
        type: 'radar',
        data: [{
          value: dims.map((d: any) => Number(d.score ?? 100)),
          name: '质量通过率',
          symbol: 'circle',
          symbolSize: 5,
          itemStyle: { color: '#4ade80' },
          lineStyle: { width: 2.2, color: '#4ade80' },
          areaStyle: { color: 'rgba(74, 222, 128, 0.22)' }
        }]
      }]
    })
    dqCharts.push(c)
  }

  if (dashRootRef.value && typeof ResizeObserver !== 'undefined') {
    dqResizeObserver = new ResizeObserver(() => {
      if (dqResizeRaf !== null) window.cancelAnimationFrame(dqResizeRaf)
      dqResizeRaf = window.requestAnimationFrame(() => {
        dqCharts.forEach((inst) => inst.resize())
      })
    })
    dqResizeObserver.observe(dashRootRef.value)
  }
}

// ==================== 表格列定义 ====================
const errCols = [
  { title: 'ID', dataIndex: 'id', width: 54 },
  { title: '表与字段', key: 'target', width: 195 },
  { title: '主键值', dataIndex: 'pk_value', width: 70 },
  { title: '违规规则', key: 'rule', width: 190 },
  { title: '当前异常值', key: 'bad_value', width: 115 },
  { title: '状态', key: 'fix_status', width: 86 },
  { title: '在线整改回写与复检', key: 'fix_action', width: 392 }
]
const rowFieldCols = [
  { title: '字段名称与说明', key: 'field', width: 220 },
  { title: '质检时快照值', key: 'snapshot', width: 245 },
  { title: '源表当前实时值', key: 'live' }
]
const planCols = [
  { title: 'ID', dataIndex: 'id', width: 55 },
  { title: '方案名称', dataIndex: 'name' },
  { title: '关联模型', dataIndex: 'model_name', width: 150 },
  { title: '检查项', key: 'items_count', width: 76 },
  { title: '告警线', dataIndex: 'score_threshold', width: 78 },
  { title: '最近得分', key: 'last_score', width: 96 },
  { title: '调度策略', key: 'schedule', width: 205 },
  { title: '操作', key: 'actions', width: 235 }
]
const reportCols = [
  { title: '报告ID', dataIndex: 'id', width: 74 },
  { title: '质量方案', dataIndex: 'plan_name', ellipsis: true },
  { title: '触发来源', key: 'trigger_type', width: 100 },
  { title: '综合评分', key: 'total_score', width: 96 },
  { title: '检测行数', dataIndex: 'total_rows', width: 88 },
  { title: '异常行数', dataIndex: 'error_rows', width: 88 },
  { title: '耗时', key: 'duration_ms', width: 86 },
  { title: '执行时间', key: 'executed_at', width: 158 },
  { title: '操作', key: 'actions', width: 158 }
]
const reportDetailCols = [
  { title: '表与字段', key: 'target', width: 165 },
  { title: '规则名称', dataIndex: 'ruleName', width: 150 },
  { title: '类型', dataIndex: 'ruleType', width: 125 },
  { title: '通过率', key: 'passRate', width: 88 },
  { title: '异常行', key: 'errors', width: 105 },
  { title: '评估说明', dataIndex: 'message' }
]
const ruleCols = [
  { title: '规则名称', dataIndex: 'name', width: 170 },
  { title: '断言类型', key: 'rule_type', width: 215 },
  { title: '严重度', key: 'severity', width: 90 },
  { title: '容错基线', key: 'mostly', width: 88 },
  { title: '告警阈值(%)', dataIndex: 'alert_threshold', width: 100 },
  { title: '参数摘要', key: 'config_preview' },
  { title: '操作', key: 'actions', width: 160 }
]
const modelCols = [
  { title: '模型名称', key: 'name', width: 270, ellipsis: true },
  { title: '输出数据源', key: 'output_ds', width: 230 },
  { title: '结果输出表', key: 'output_table', width: 200 },
  { title: '关联方案', key: 'plan_count', width: 104 },
  { title: '说明', dataIndex: 'description', ellipsis: true },
  { title: '操作', key: 'actions', width: 122 }
]
const profColCols = [
  { title: '字段', key: 'column', width: 130 },
  { title: '类型', dataIndex: 'type', width: 90 },
  { title: '空值率', key: 'nullRate', width: 72 },
  { title: '唯一率', key: 'distinctRatio', width: 72 },
  { title: '识别模式', key: 'pattern', width: 95 }
]
const profRecCols = [
  { title: '规则名称', dataIndex: 'name', width: 150 },
  { title: '类型', key: 'ruleType', width: 115 },
  { title: '严重度', key: 'severity', width: 82 },
  { title: '推荐依据', dataIndex: 'reason' }
]
const channelCols = [
  { title: '通道名称', dataIndex: 'name' },
  { title: '类型', key: 'channel_type', width: 120 },
  { title: '状态', key: 'enabled', width: 95 },
  { title: '创建时间', dataIndex: 'created_at', width: 190 },
  { title: '操作', key: 'actions', width: 195 }
]
const alertMsgCols = [
  { title: '预警标题', key: 'title', ellipsis: true },
  { title: '关联质量方案', dataIndex: 'plan_name', width: 200, ellipsis: true },
  { title: '评分 / 告警线', key: 'score', width: 175 },
  { title: '异常行数', dataIndex: 'error_rows', width: 88 },
  { title: '状态', key: 'is_read', width: 82 },
  { title: '触发时间', key: 'created_at', width: 158 },
  { title: '操作', key: 'actions', width: 210 }
]

// ==================== 数据加载 ====================
const loadErrors = async () => {
  const params: any = {}
  if (tableFilter.value) params.tableName = tableFilter.value
  if (reportFilterId.value) params.reportId = reportFilterId.value
  errors.value = (await http.get('/quality/errors', { params })) as any
}

const loadQualityAlerts = async () => {
  qualityAlerts.value = (await http.get('/quality/alerts')) as any
}

const loadDashboardOnly = async () => {
  const params = dashDays.value > 0 ? { days: dashDays.value } : {}
  dash.value = await http.get('/quality/dashboard', { params })
  await nextTick()
  renderCharts()
}

const loadAll = async () => {
  loading.value = true
  try {
    const dashParams = dashDays.value > 0 ? { days: dashDays.value } : {}
    const [d, pl, rp, md, rl, cat, ch, al, ds] = await Promise.all([
      http.get('/quality/dashboard', { params: dashParams }),
      http.get('/quality/plans'),
      http.get('/quality/reports', { params: tableFilter.value ? { tableName: tableFilter.value } : {} }),
      http.get('/quality/models'),
      http.get('/quality/rules'),
      http.get('/quality/rule-catalog'),
      http.get('/quality/alert-channels'),
      http.get('/quality/alerts'),
      http.get('/datasources', { params: { category: 'DB' } })
    ])
    dash.value = d
    plans.value = pl as any
    reports.value = rp as any
    models.value = md as any
    rules.value = rl as any
    ruleCatalog.value = cat as any
    alertChannels.value = ch as any
    qualityAlerts.value = al as any
    // 对齐【数据源管理】中的关系型、湖仓数仓、检索引擎全部数据源（排除实时流通道）
    datasources.value = (ds as any[]) || []

    // 默认选中 PostgreSQL 并预加载画像表清单
    if (!profForm.datasourceId && defaultPgDatasourceId.value) {
      profForm.datasourceId = defaultPgDatasourceId.value
      void onProfilerDsChange(defaultPgDatasourceId.value)
    }
    await loadErrors()
    await nextTick()
    if (activeTab.value === 'dashboard') {
      renderCharts()
    }
  } finally {
    loading.value = false
  }
}

const clearTableFilter = () => {
  tableFilter.value = ''
  router.replace({ query: {} })
  loadAll()
}
const clearReportFilter = () => {
  reportFilterId.value = null
  loadErrors()
}

// ==================== 执行、整改与复检 ====================
const runPlan = async (planId: number) => {
  running.value = true
  try {
    const res: any = await http.post(`/quality/plans/${planId}/run`)
    if (res.alerts?.length) message.warning(`质检完成（评分 ${res.totalScore}，耗时 ${res.durationMs}ms），触发 ${res.alerts.length} 条预警`)
    else message.success(`质检完成，综合评分 ${res.totalScore} 分（耗时 ${res.durationMs}ms）`)
    await loadAll()
  } finally { running.value = false }
}
const quickRunFirstPlan = () => { if (plans.value.length) runPlan(plans.value[0].id) }

const doFix = async (errId: number) => {
  const val = fixInputs[errId]
  if (!val || !val.trim()) { message.warning('请输入修正后的字段值'); return }
  await http.post(`/quality/errors/${errId}/fix`, { newValue: val.trim(), forceOverride: false })
  message.success('预校验通过，已参数化回写源表并标记为已整改')
  delete fixInputs[errId]
  await loadAll()
}

const doRecheck = async (errId: number) => {
  const res: any = await http.post(`/quality/errors/${errId}/recheck`)
  if (res.passed) message.success(`复检通过（当前源表值：${res.currentValue}）`)
  else message.warning(`复检未通过（当前源表值：${res.currentValue}）：${res.reason}`)
  await loadAll()
}

const batchFixOpen = ref(false)
const batchFixForm = reactive({ newValue: '', fixComment: '', forceOverride: false })
const doBatchFix = async () => {
  if (!batchFixForm.newValue.trim()) { message.warning('请输入统一修正值'); return }
  const res: any = await http.post('/quality/errors/batch-fix', {
    errorIds: selectedErrorIds.value,
    newValue: batchFixForm.newValue.trim(),
    fixComment: batchFixForm.fixComment,
    forceOverride: batchFixForm.forceOverride
  })
  if (res.failedCount > 0) {
    message.warning(`批量回写完成：成功 ${res.successCount} 条，预校验拦截 ${res.failedCount} 条`)
  } else {
    message.success(`已批量回写 ${res.successCount} 条记录`)
  }
  batchFixOpen.value = false
  selectedErrorIds.value = []
  batchFixForm.newValue = ''
  batchFixForm.fixComment = ''
  await loadAll()
}

const exportErrors = () => {
  const token = localStorage.getItem('dc_token') || ''
  const qs = reportFilterId.value ? `&reportId=${reportFilterId.value}` : ''
  window.open(`/api/quality/errors/export?token=${encodeURIComponent(token)}${qs}`, '_blank')
}

// ==================== 异常记录整行详情抽屉 ====================
const rowDetailOpen = ref(false)
const rowDetailLoading = ref(false)
const rowDetail = ref<any>(null)
const rowFixSubmitting = ref(false)
const rowFixForm = reactive({ newValue: '', fixComment: '', forceOverride: false })

const openRowDetail = async (errorId: number) => {
  rowDetailOpen.value = true
  rowDetailLoading.value = true
  rowDetail.value = null
  rowFixForm.newValue = fixInputs[errorId] || ''
  rowFixForm.fixComment = ''
  rowFixForm.forceOverride = false
  try {
    rowDetail.value = await http.get(`/quality/errors/${errorId}/row`)
  } finally {
    rowDetailLoading.value = false
  }
}

const formatCellVal = (v: any) => {
  if (v === null || v === undefined) return 'NULL'
  if (v === '') return '(空字符串)'
  if (typeof v === 'object') return JSON.stringify(v)
  return String(v)
}

const copyRowJson = async () => {
  if (!rowDetail.value) return
  const payload = rowDetail.value.liveLoaded ? rowDetail.value.liveRow : rowDetail.value.snapshotRow
  try {
    await navigator.clipboard.writeText(JSON.stringify(payload, null, 2))
    message.success('已复制完整行 JSON')
  } catch {
    message.info('当前浏览器环境不支持自动剪贴板复制')
  }
}

const doRowDrawerFix = async () => {
  if (!rowDetail.value) return
  const errId = rowDetail.value.error.id
  if (!rowFixForm.newValue.trim()) { message.warning('请输入修正后的字段值'); return }
  rowFixSubmitting.value = true
  try {
    await http.post(`/quality/errors/${errId}/fix`, {
      newValue: rowFixForm.newValue.trim(),
      fixComment: rowFixForm.fixComment.trim(),
      forceOverride: rowFixForm.forceOverride
    })
    message.success('预校验通过，已回写源表并更新整行视图')
    delete fixInputs[errId]
    await Promise.all([openRowDetail(errId), loadAll()])
  } finally {
    rowFixSubmitting.value = false
  }
}

// ==================== 报告详情抽屉 ====================
const reportDetailOpen = ref(false)
const reportDetail = ref<any>(null)
const openReportDetail = async (id: number) => {
  reportDetail.value = await http.get(`/quality/reports/${id}`)
  reportDetailOpen.value = true
}
const jumpToReportErrors = async (id: number) => {
  reportFilterId.value = id
  activeTab.value = 'remediate'
  await loadErrors()
}

// ==================== 质量预警详情抽屉与已读状态 ====================
const alertDetailOpen = ref(false)
const alertDetailLoading = ref(false)
const alertDetail = ref<any>(null)

const openAlertDetail = async (rec: any) => {
  alertDetailOpen.value = true
  alertDetailLoading.value = true
  alertDetail.value = null
  try {
    alertDetail.value = await http.get(`/quality/alerts/${rec.id}`)
    if (!rec.is_read) {
      await http.post(`/quality/alerts/${rec.id}/read`)
      rec.is_read = true
      if (alertDetail.value) alertDetail.value.is_read = true
      if (dash.value && Number(dash.value.unreadAlerts || 0) > 0) {
        dash.value.unreadAlerts = Number(dash.value.unreadAlerts) - 1
      }
    }
  } finally {
    alertDetailLoading.value = false
  }
}

const markAlertRead = async (alertId: number) => {
  await http.post(`/quality/alerts/${alertId}/read`)
  const target = qualityAlerts.value.find((a) => a.id === alertId)
  if (target) target.is_read = true
  if (alertDetail.value?.id === alertId) alertDetail.value.is_read = true
  await loadDashboardOnly()
  message.success('已标记为已读')
}

const markAllAlertsRead = async () => {
  await http.post('/quality/alerts/read-all')
  qualityAlerts.value.forEach((a) => { a.is_read = true })
  if (alertDetail.value) alertDetail.value.is_read = true
  if (dash.value) dash.value.unreadAlerts = 0
  message.success('全部质量预警已标为已读')
}

const jumpToUnreadAlerts = () => {
  alertsSubTab.value = 'messages'
  alertStatusFilter.value = 'UNREAD'
  activeTab.value = 'alerts'
}

const jumpFromAlertToErrors = async (reportId: number) => {
  alertDetailOpen.value = false
  await jumpToReportErrors(reportId)
}

// ==================== 规则动态抽屉与试跑 ====================
const ruleDrawerOpen = ref(false)
const ruleForm = reactive<any>({ id: null, name: '', ruleType: 'NOT_NULL', severity: 'WARN', mostly: 1.0, alertThreshold: 5.0, description: '', config: {} })
const currentRuleMeta = computed(() => catalogMap.value[ruleForm.ruleType])

const applyDefaultConfig = (ruleType: string) => {
  const meta = catalogMap.value[ruleType]
  const cfg: Record<string, any> = {}
  if (meta?.params) {
    for (const p of meta.params) {
      cfg[p.key] = Array.isArray(p.defaultValue) ? [...p.defaultValue] : p.defaultValue
    }
  }
  ruleForm.config = cfg
}

const onRuleTypeChange = (rt: string) => {
  applyDefaultConfig(rt)
  testResult.value = null
}

const openRuleDrawer = (rec?: any) => {
  testResult.value = null
  if (rec) {
    ruleForm.id = rec.id
    ruleForm.name = rec.name
    ruleForm.ruleType = rec.rule_type
    ruleForm.severity = rec.severity || 'WARN'
    ruleForm.mostly = rec.mostly ?? 1.0
    ruleForm.alertThreshold = rec.alert_threshold ?? 5.0
    ruleForm.description = rec.description || ''
    ruleForm.config = { ...(rec.config || {}) }
  } else {
    ruleForm.id = null
    ruleForm.name = ''
    ruleForm.ruleType = 'NOT_NULL'
    ruleForm.severity = 'WARN'
    ruleForm.mostly = 1.0
    ruleForm.alertThreshold = 5.0
    ruleForm.description = ''
    applyDefaultConfig('NOT_NULL')
  }
  if (!testTarget.datasourceId && defaultPgDatasourceId.value) {
    testTarget.datasourceId = defaultPgDatasourceId.value
    void onTestDsChange(defaultPgDatasourceId.value)
  }
  ruleDrawerOpen.value = true
}

const saveRule = async () => {
  if (!ruleForm.name.trim()) { message.warning('请输入规则名称'); return }
  const payload = {
    name: ruleForm.name.trim(),
    ruleType: ruleForm.ruleType,
    severity: ruleForm.severity,
    mostly: ruleForm.mostly,
    alertThreshold: ruleForm.alertThreshold,
    description: ruleForm.description,
    config: ruleForm.config
  }
  if (ruleForm.id) await http.put(`/quality/rules/${ruleForm.id}`, payload)
  else await http.post('/quality/rules', payload)
  message.success('规则已保存')
  ruleDrawerOpen.value = false
  await loadAll()
}

const deleteRule = async (id: number) => {
  await http.delete(`/quality/rules/${id}`)
  message.success('规则已删除')
  await loadAll()
}

const testTarget = reactive<any>({ datasourceId: undefined, tableName: undefined, columnName: undefined })
const testTables = ref<string[]>([])
const testColumns = ref<any[]>([])
const testingRule = ref(false)
const testResult = ref<any>(null)

const onTestDsChange = async (dsId: number) => {
  testTarget.tableName = undefined
  testTarget.columnName = undefined
  testTables.value = (await http.get(`/datasources/${dsId}/tables`)) as any
}
const onTestTableChange = async (tbl: string) => {
  testTarget.columnName = undefined
  if (!testTarget.datasourceId || !tbl) return
  try {
    testColumns.value = (await http.get(`/datasources/${testTarget.datasourceId}/tables/${encodeURIComponent(tbl)}/schema`)) as any
  } catch {
    testColumns.value = []
  }
}
const runRuleTest = async () => {
  if (!testTarget.datasourceId || !testTarget.tableName) { message.warning('请先选择试跑数据源与数据表'); return }
  testingRule.value = true
  try {
    testResult.value = await http.post('/quality/rules/test', {
      datasourceId: testTarget.datasourceId,
      tableName: testTarget.tableName,
      columnName: testTarget.columnName || '',
      ruleType: ruleForm.ruleType,
      mostly: ruleForm.mostly,
      config: ruleForm.config
    })
  } finally { testingRule.value = false }
}

const formatConfigSummary = (cfg: any) => {
  if (!cfg || !Object.keys(cfg).length) return '{}'
  const s = JSON.stringify(cfg)
  return s.length > 68 ? s.slice(0, 68) + '…' : s
}

// ==================== 质量方案向导 ====================
const planDrawerOpen = ref(false)
const planSaving = ref(false)
const planMetaLoading = ref(false)
const planForm = reactive<any>({
  id: null, name: '', modelId: undefined, scoreThreshold: 95, sampleLimit: 200,
  alertChannelIds: [], scope: { mode: 'ALL', timeColumn: '', windowHours: 24, whereClause: '' }, items: []
})
const dsTablesCache = reactive<Record<number, string[]>>({})
const tableColsCache = reactive<Record<string, any[]>>({})

const loadTablesForDs = async (dsId: number) => {
  if (!dsId || dsTablesCache[dsId]) return
  try {
    dsTablesCache[dsId] = (await http.get(`/datasources/${dsId}/tables`)) as any
  } catch {
    // 单个数据源异常时保持可编辑，允许用户移除或切换数据源
  }
}
const loadColsForTable = async (dsId: number, tbl: string) => {
  if (!dsId || !tbl) return
  const k = `${dsId}:${tbl}`
  if (tableColsCache[k]) return
  try {
    tableColsCache[k] = (await http.get(`/datasources/${dsId}/tables/${encodeURIComponent(tbl)}/schema`)) as any
  } catch {
    // 单表元数据拉取失败不阻断方案编辑
  }
}

const onPlanItemDsChange = (it: any) => {
  it.tableName = ''
  it.columnName = ''
  if (it.datasourceId) loadTablesForDs(it.datasourceId)
}

const onPlanItemTableChange = (it: any) => {
  it.columnName = ''
  if (it.datasourceId && it.tableName) loadColsForTable(it.datasourceId, it.tableName)
}

const preloadPlanMeta = async (items: any[]) => {
  const dsIds = new Set<number>()
  const tablePairs = new Map<string, { dsId: number; tbl: string }>()
  for (const it of items) {
    if (it.datasourceId) dsIds.add(it.datasourceId)
    if (it.datasourceId && it.tableName) {
      tablePairs.set(`${it.datasourceId}:${it.tableName}`, { dsId: it.datasourceId, tbl: it.tableName })
    }
  }
  if (!dsIds.size && !tablePairs.size) return
  planMetaLoading.value = true
  try {
    await Promise.allSettled([
      ...Array.from(dsIds).map((id) => loadTablesForDs(id)),
      ...Array.from(tablePairs.values()).map(({ dsId, tbl }) => loadColsForTable(dsId, tbl))
    ])
  } finally {
    planMetaLoading.value = false
  }
}

const addPlanItem = () => {
  const defaultDs = defaultPgDatasourceId.value
  planForm.items.push({ datasourceId: defaultDs, tableName: '', pkColumn: 'id', columnName: '', ruleId: rules.value[0]?.id, weight: 20 })
  if (defaultDs) loadTablesForDs(defaultDs)
}

const openPlanDrawer = (rec?: any) => {
  if (rec) {
    planForm.id = rec.id
    planForm.name = rec.name
    planForm.modelId = rec.model_id ?? undefined
    planForm.scoreThreshold = rec.score_threshold ?? 95
    planForm.sampleLimit = rec.sample_limit ?? 200
    planForm.alertChannelIds = [...(rec.alertChannelIds || [])]
    planForm.scope = { mode: 'ALL', timeColumn: '', windowHours: 24, whereClause: '', ...(rec.scope || {}) }
    planForm.items = (rec.items || []).map((x: any) => ({ ...x }))
    planDrawerOpen.value = true
    preloadPlanMeta(planForm.items)
  } else {
    planForm.id = null
    planForm.name = ''
    planForm.modelId = models.value[0]?.id
    planForm.scoreThreshold = 95
    planForm.sampleLimit = 200
    planForm.alertChannelIds = []
    planForm.scope = { mode: 'ALL', timeColumn: '', windowHours: 24, whereClause: '' }
    planForm.items = []
    addPlanItem()
    planDrawerOpen.value = true
  }
}

const savePlan = async () => {
  if (!planForm.name.trim()) { message.warning('请输入方案名称'); return }
  if (!planForm.items.length) { message.warning('请至少配置一项质检规则'); return }
  const payload = {
    name: planForm.name.trim(),
    modelId: planForm.modelId,
    scoreThreshold: planForm.scoreThreshold,
    sampleLimit: planForm.sampleLimit,
    alertChannelIds: planForm.alertChannelIds,
    scope: planForm.scope,
    items: planForm.items
  }
  planSaving.value = true
  try {
    if (planForm.id) await http.put(`/quality/plans/${planForm.id}`, payload)
    else await http.post('/quality/plans', payload)
    message.success('质量方案已保存')
    planDrawerOpen.value = false
    await loadAll()
  } finally {
    planSaving.value = false
  }
}

const deletePlan = async (id: number) => {
  await http.delete(`/quality/plans/${id}`)
  message.success('质量方案已删除')
  await loadAll()
}

// ==================== 调度、模型与告警通道 ====================
const schedOpen = ref(false)
const schedSaving = ref(false)
const schedTarget = ref<any>(null)
const schedForm = reactive({ scheduleType: 'MANUAL', scheduleExpr: '', enabled: false })
const openSchedule = (rec: any) => {
  schedTarget.value = rec
  schedForm.scheduleType = rec.schedule_type || 'MANUAL'
  schedForm.scheduleExpr = rec.schedule_expr || ''
  schedForm.enabled = Boolean(rec.enabled)
  schedOpen.value = true
}
const saveSchedule = async (payload: { scheduleType: string; scheduleExpr: string; enabled: boolean }) => {
  if (!schedTarget.value) return
  schedForm.scheduleType = payload.scheduleType
  schedForm.scheduleExpr = payload.scheduleExpr
  schedForm.enabled = payload.enabled
  schedSaving.value = true
  try {
    await http.post(`/quality/plans/${schedTarget.value.id}/schedule`, payload)
    message.success('调度策略已更新')
    schedOpen.value = false
    await loadAll()
  } finally {
    schedSaving.value = false
  }
}

const modelModalOpen = ref(false)
const modelForm = reactive<any>({ id: null, name: '', outputDatasourceId: undefined, outputTable: 'dq_quality_result_export', description: '' })
const openModelModal = (rec?: any) => {
  if (rec) {
    modelForm.id = rec.id; modelForm.name = rec.name; modelForm.outputDatasourceId = rec.output_datasource_id
    modelForm.outputTable = rec.output_table; modelForm.description = rec.description || ''
  } else {
    modelForm.id = null; modelForm.name = ''; modelForm.outputDatasourceId = defaultPgDatasourceId.value
    modelForm.outputTable = 'dq_quality_result_export'; modelForm.description = ''
  }
  modelModalOpen.value = true
}
const saveModel = async () => {
  if (!modelForm.name.trim()) { message.warning('请输入模型名称'); return }
  if (modelForm.id) await http.put(`/quality/models/${modelForm.id}`, modelForm)
  else await http.post('/quality/models', modelForm)
  message.success('质量模型已保存')
  modelModalOpen.value = false
  await loadAll()
}
const deleteModel = async (id: number) => {
  await http.delete(`/quality/models/${id}`)
  message.success('质量模型已删除')
  await loadAll()
}

const channelModalOpen = ref(false)
const channelForm = reactive<any>({ id: null, name: '', channelType: 'WEBHOOK', enabled: true, config: { url: '', secret: '' } })
const openChannelModal = (rec?: any) => {
  if (rec) {
    const cfg = typeof rec.config_json === 'string' ? JSON.parse(rec.config_json || '{}') : (rec.config_json || {})
    channelForm.id = rec.id; channelForm.name = rec.name; channelForm.channelType = rec.channel_type
    channelForm.enabled = Boolean(rec.enabled); channelForm.config = { url: cfg.url || '', secret: cfg.secret || '' }
  } else {
    channelForm.id = null; channelForm.name = ''; channelForm.channelType = 'WEBHOOK'; channelForm.enabled = true
    channelForm.config = { url: '', secret: '' }
  }
  channelModalOpen.value = true
}
const saveChannel = async () => {
  if (!channelForm.name.trim()) { message.warning('请输入通道名称'); return }
  if (channelForm.id) await http.put(`/quality/alert-channels/${channelForm.id}`, channelForm)
  else await http.post('/quality/alert-channels', channelForm)
  message.success('告警通道已保存')
  channelModalOpen.value = false
  await loadAll()
}
const deleteChannel = async (id: number) => {
  await http.delete(`/quality/alert-channels/${id}`)
  message.success('告警通道已删除')
  await loadAll()
}
const testChannel = async (id: number) => {
  const res: any = await http.post(`/quality/alert-channels/${id}/test`)
  if (res.success) message.success('测试告警发送成功')
  else message.warning(`测试发送失败：${res.message || res.statusCode}`)
}

// ==================== 阶段二：智能数据画像 ====================
const profForm = reactive<any>({ datasourceId: undefined, tableName: undefined })
const profTables = ref<string[]>([])
const profTablesLoading = ref(false)
const profAnalyzing = ref(false)
const profApplying = ref(false)
const profResult = ref<any>(null)

const profPlanName = ref('')
const selectedRecKeys = ref<string[]>([])

const profRecSelection = computed(() => ({
  selectedRowKeys: selectedRecKeys.value,
  onChange: (keys: any[]) => { selectedRecKeys.value = keys as string[] }
}))

const onProfilerDsChange = async (dsId: number) => {
  profForm.tableName = undefined
  profTablesLoading.value = true
  try {
    profTables.value = (await http.get(`/datasources/${dsId}/tables`)) as any
  } finally { profTablesLoading.value = false }
}

const runProfiler = async () => {
  if (!profForm.datasourceId || !profForm.tableName) { message.warning('请选择关系型数据源与目标表'); return }
  profAnalyzing.value = true
  try {
    const res: any = await http.post('/quality/profiler/analyze', { datasourceId: profForm.datasourceId, tableName: profForm.tableName })
    profResult.value = res
    profPlanName.value = `${res.tableName} 智能质检方案`
    selectedRecKeys.value = (res.recommendations || []).map((r: any) => r.key)
    message.success(`画像分析完成，共推荐 ${selectedRecKeys.value.length} 条质量规则`)
  } finally { profAnalyzing.value = false }
}

const applyProfiler = async () => {
  if (!profResult.value || !selectedRecKeys.value.length) return
  profApplying.value = true
  try {
    const recs = profResult.value.recommendations.filter((r: any) => selectedRecKeys.value.includes(r.key))
    const res: any = await http.post('/quality/profiler/apply', {
      datasourceId: profResult.value.datasourceId,
      tableName: profResult.value.tableName,
      pkColumn: profResult.value.pkColumn,
      planName: profPlanName.value || `${profResult.value.tableName} 智能质检方案`,
      recommendations: recs
    })
    message.success(`已创建 ${res.createdRuleCount} 条规则并生成方案「${res.planName}」`)
    activeTab.value = 'plans'
    await loadAll()
  } finally { profApplying.value = false }
}

// ==================== 生命周期 ====================
const onTabChange = async (k: any) => {
  const key = String(k)
  if (key !== 'dashboard') {
    disposeCharts()
  }
  await nextTick()
  if (key === 'dashboard') {
    renderCharts()
  } else if (key === 'alerts') {
    void loadQualityAlerts()
  } else if (key === 'remediate') {
    void loadErrors()
  }
}

const showQualitySection = (event: Event) => {
  const profiler = (event as CustomEvent).detail === 'profiler'
  if (profiler) rulesSubTab.value = 'profiler'
  activeTab.value = profiler ? 'rules' : 'plans'
  onTabChange(activeTab.value)
}

const triggerAiReportCompare = () => {
  if (!reportDetail.value?.id) return
  reportDetailOpen.value = false
  openQualityReportCompareFromPage({
    reportId: Number(reportDetail.value.id),
    planName: reportDetail.value.plan_name
  })
}

const triggerAiRuleSuggest = (fieldName?: string) => {
  if (!profResult.value) {
    message.warning('请先完成字段画像分析后再发起规则建议')
    return
  }
  openQualityRuleSuggestFromPage({
    datasourceId: profResult.value.datasourceId ?? profForm.datasourceId,
    tableName: profResult.value.tableName,
    fieldName
  })
}

const onAiOpenQualityReport = (evt: Event) => {
  const detail = (evt as CustomEvent).detail
  if (!detail?.reportId) return
  openReportDetail(Number(detail.reportId))
}

const onAiOpenQualityErrors = (evt: Event) => {
  const detail = (evt as CustomEvent).detail
  if (!detail?.reportId) return
  reportDetailOpen.value = false
  jumpToReportErrors(Number(detail.reportId))
}

const onAiQueryQualityTarget = (evt: Event) => {
  const detail = (evt as CustomEvent).detail
  if (!detail) return
  detail.mounted = true
  if (!profResult.value) return
  detail.datasourceId = profForm.datasourceId ?? profResult.value.datasourceId
  detail.tableName = profForm.tableName ?? profResult.value.tableName
}

const onAiApplyQualityRuleDraft = (evt: Event) => {
  const detail = (evt as CustomEvent).detail
  const draft = detail?.draft
  if (!draft) return
  // 已有未保存表单或编辑已有规则时拒绝覆盖，保护原表单
  if (ruleDrawerOpen.value && (ruleForm.id !== null || String(ruleForm.name || '').trim() !== '')) {
    detail.blockedReason = '规则抽屉中存在未保存或编辑中的表单，已保护原表单不被覆盖，请先保存或关闭后再应用草稿。'
    message.warning(detail.blockedReason)
    return
  }
  // 严格新建模式：先初始化默认参数，再填充白名单建议字段，避免 onRuleTypeChange 冲掉建议
  openRuleDrawer()
  ruleForm.id = null
  ruleForm.ruleType = draft.ruleType
  applyDefaultConfig(draft.ruleType)
  ruleForm.name = draft.name || ''
  ruleForm.severity = draft.severity || 'WARN'
  ruleForm.mostly = draft.mostly ?? 1.0
  ruleForm.alertThreshold = draft.alertThreshold ?? 5.0
  ruleForm.description = draft.description || ''
  ruleForm.config = { ...ruleForm.config, ...(draft.config || {}) }
  if (detail.datasourceId) testTarget.datasourceId = detail.datasourceId
  if (detail.tableName) testTarget.tableName = detail.tableName
  if (draft.fieldName) testTarget.columnName = draft.fieldName
  message.info('已将规则草稿填入新建抽屉，请人工核对后手动试跑与保存。')
}

onMounted(async () => {
  window.addEventListener('omni:quality-section', showQualitySection)
  aiStore.qualityPageActive = true
  window.addEventListener('omni:ai-open-quality-report', onAiOpenQualityReport)
  window.addEventListener('omni:ai-open-quality-errors', onAiOpenQualityErrors)
  window.addEventListener('omni:ai-query-quality-target', onAiQueryQualityTarget)
  window.addEventListener('omni:ai-apply-quality-rule-draft', onAiApplyQualityRuleDraft)
  if (typeof route.query.table === 'string' && route.query.table) {
    tableFilter.value = route.query.table
    activeTab.value = 'remediate'
  }
  await loadAll()
  if (typeof route.query.reportId === 'string' && route.query.reportId) {
    const rid = Number(route.query.reportId)
    if (!Number.isNaN(rid) && rid > 0) openReportDetail(rid)
  }
})

const qualityPageRevision = ref(1)
usePageAdapter({
  routeKey: 'quality.dashboard',
  targetRef: () => `quality:${activeTab.value}`,
  revision: () => qualityPageRevision.value,
  capabilities: ['get_context', 'get_selection', 'open_dialog', 'highlight', 'show_result'],
  getContext: () => ({
    activeTab: activeTab.value,
    rulesSubTab: rulesSubTab.value,
    planCount: plans.value.length,
    reportCount: reports.value.length,
    errorCount: errors.value.length,
    ruleCount: rules.value.length
  }),
  onCommand: async (action, args) => {
    if (action === 'open_dialog' || action === 'highlight') {
      if (args?.reportId) {
        window.dispatchEvent(new CustomEvent('omni:ai-open-quality-report', { detail: { reportId: Number(args.reportId) } }))
        return { opened: 'quality-report', reportId: Number(args.reportId) }
      }
      if (args?.section) {
        window.dispatchEvent(new CustomEvent('omni:quality-section', { detail: String(args.section) }))
        qualityPageRevision.value++
        return { section: args.section }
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
  window.removeEventListener('omni:quality-section', showQualitySection)
  aiStore.qualityPageActive = false
  window.removeEventListener('omni:ai-open-quality-report', onAiOpenQualityReport)
  window.removeEventListener('omni:ai-open-quality-errors', onAiOpenQualityErrors)
  window.removeEventListener('omni:ai-query-quality-target', onAiQueryQualityTarget)
  window.removeEventListener('omni:ai-apply-quality-rule-draft', onAiApplyQualityRuleDraft)
  disposeCharts()
})
</script>

<style scoped>
.dq-workspace {
  min-height: calc(100vh - var(--header-height, 60px));
}

.dq-tab-body {
  padding: 16px 20px 24px;
}

.dq-panel-head-tight {
  padding-bottom: 8px;
  margin-bottom: 10px;
}

.dq-chip-close {
  border: none;
  background: transparent;
  color: inherit;
  cursor: pointer;
  padding: 0 2px;
  margin-left: 2px;
  font-size: 13px;
  line-height: 1;
  opacity: 0.78;
}
.dq-chip-close:hover {
  opacity: 1;
}

.dq-fix-input {
  width: 148px;
}

.dq-row-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.dq-rule-type-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.dq-rule-type-name {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--text-primary);
}

/* 顶部统一态势带：一条深海军蓝指挥带 + 细分隔线，避免零碎重复卡片 */
.dq-command-strip {
  display: flex;
  align-items: center;
  gap: 20px;
  padding: 16px 20px;
  margin-bottom: 14px;
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-md);
  background: linear-gradient(135deg, rgba(17, 31, 58, 0.96), rgba(11, 22, 46, 0.96));
  flex-wrap: wrap;
}

.dq-hero-score {
  display: flex;
  align-items: center;
  gap: 16px;
  min-width: 300px;
  flex: 1.15;
}

.dq-ring-wrap {
  position: relative;
  width: 92px;
  height: 92px;
  flex-shrink: 0;
}

.dq-ring-svg {
  width: 100%;
  height: 100%;
  transform: rotate(-90deg);
}

.dq-ring-progress {
  transition: stroke-dashoffset 0.55s cubic-bezier(0.22, 1, 0.36, 1);
}

@media (prefers-reduced-motion: reduce) {
  .dq-ring-progress {
    transition: none;
  }
}

.dq-ring-center {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
}

.dq-ring-num {
  font-size: 22px;
  font-weight: 700;
  line-height: 1.05;
}

.dq-ring-unit {
  font-size: 10.5px;
  color: var(--text-muted);
  margin-top: 2px;
}

.dq-hero-meta {
  min-width: 0;
}

.dq-hero-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 6px;
}

.dq-hero-title {
  margin: 0;
  font-size: 15.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.dq-hero-desc {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--text-secondary);
  max-width: 56ch;
}

.dq-kpi-divider {
  width: 1px;
  align-self: stretch;
  background: var(--border-hairline);
}

.dq-kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(120px, 1fr));
  gap: 14px;
  flex: 1.45;
  min-width: 440px;
}

.dq-kpi-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.dq-kpi-label-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.dq-kpi-label {
  font-size: 12px;
  color: var(--text-muted);
}

.dq-kpi-val {
  font-size: 22px;
  font-weight: 700;
  color: var(--text-primary);
  line-height: 1.15;
}

.dq-kpi-sep {
  font-weight: 400;
  color: var(--text-muted);
  font-size: 15px;
}

.dq-kpi-sub {
  font-size: 11.5px;
  color: var(--color-faint);
}

.dq-fix-bar {
  height: 7px;
  border-radius: 999px;
  background: #1c3152;
  overflow: hidden;
  margin: 5px 0 3px;
}

.dq-fix-bar-fill {
  height: 100%;
  border-radius: 999px;
  background: linear-gradient(90deg, #22c55e, #4ade80);
  transition: width 0.4s ease;
}

/* 2x2 图表矩阵 */
.dq-chart-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
  margin-bottom: 14px;
}

.dq-panel {
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-md);
  padding: 13px 15px;
  background: var(--color-surface-2);
}

.dq-panel-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  margin-bottom: 8px;
}

.dq-panel-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.dq-panel-hint {
  font-size: 11.5px;
  color: var(--text-muted);
}

.dq-chart-canvas {
  height: 205px;
  width: 100%;
}

/* 异常整改工作台 */
.dq-remediate-panel {
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-md);
  background: var(--color-surface-2);
  overflow: hidden;
}

.dq-remediate-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 11px 15px;
  border-bottom: 1px solid var(--border-hairline);
}

.dq-remediate-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.dq-section-title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}

.dq-selection-hint {
  font-size: 12px;
  color: var(--color-secondary);
  font-weight: 600;
}

.dq-table-cell {
  color: var(--text-primary);
  font-size: 12.5px;
}

.dq-col-chip {
  color: var(--color-secondary);
  font-size: 12px;
}

.dq-rule-cell {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.dq-bad-code {
  color: #fca5a5;
  background: rgba(248, 113, 113, 0.14);
  border: 1px solid rgba(248, 113, 113, 0.3);
  padding: 2px 7px;
  border-radius: 5px;
  font-size: 12px;
}

.dq-inline-fix {
  display: flex;
  align-items: center;
  gap: 6px;
}

.dq-fixed-summary {
  display: flex;
  align-items: center;
  gap: 8px;
}

.dq-fixed-val {
  color: var(--status-ok);
  font-size: 12px;
}

/* 语义徽章（图标/文字+柔和底色，不只依赖颜色） */
.dq-status-badge,
.dq-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 600;
  line-height: 1.4;
  white-space: nowrap;
}

.dq-status-badge.ok,
.dq-pill.ok {
  color: #4ade80;
  background: rgba(74, 222, 128, 0.14);
  border: 1px solid rgba(74, 222, 128, 0.3);
}

.dq-status-badge.warn,
.dq-pill.warn {
  color: #fbbf24;
  background: rgba(251, 191, 36, 0.14);
  border: 1px solid rgba(251, 191, 36, 0.3);
}

.dq-status-badge.danger,
.dq-pill.danger {
  color: #f87171;
  background: rgba(248, 113, 113, 0.14);
  border: 1px solid rgba(248, 113, 113, 0.3);
}

.dq-pill.muted {
  color: var(--text-muted);
  background: rgba(142, 163, 194, 0.12);
  border: 1px solid var(--border-hairline);
}

.dq-sev-dot {
  display: inline-block;
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 10.5px;
  font-weight: 600;
}
.sev-critical { color: #fca5a5; background: rgba(248, 113, 113, 0.18); }
.sev-warn { color: #fde68a; background: rgba(251, 191, 36, 0.16); }
.sev-info { color: #93c5fd; background: rgba(104, 159, 255, 0.16); }

/* 方案、规则、画像辅助布局 */
.dq-sub-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-end;
  gap: 12px;
  margin-bottom: 10px;
}

.dq-sub-desc {
  margin: 3px 0 0;
  font-size: 12px;
  color: var(--text-muted);
}

.dq-rule-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 12px;
}

.dq-type-sub {
  margin-left: 6px;
  font-size: 11px;
  color: var(--text-muted);
}

.dq-cfg-preview {
  font-size: 11.5px;
  color: var(--text-secondary);
}

.dq-dynamic-cfg,
.dq-test-box {
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-sm);
  padding: 12px 14px;
  background: rgba(12, 24, 48, 0.72);
  margin-bottom: 14px;
}

.dq-dynamic-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--color-secondary);
  margin-bottom: 10px;
}

.dq-field-help {
  margin-top: 4px;
  font-size: 11.5px;
  color: var(--text-muted);
}

.dq-test-result {
  margin-top: 10px;
  padding: 8px 10px;
  border-radius: 6px;
  font-size: 12px;
}
.dq-test-result.ok { background: rgba(74, 222, 128, 0.12); border: 1px solid rgba(74, 222, 128, 0.3); color: #86efac; }
.dq-test-result.danger { background: rgba(248, 113, 113, 0.12); border: 1px solid rgba(248, 113, 113, 0.3); color: #fca5a5; }

.dq-plan-meta-hint {
  font-size: 11.5px;
  color: var(--color-info);
}

.dq-plan-item-head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 6px;
  font-size: 11.5px;
  font-weight: 500;
  color: var(--text-muted);
}

.dq-plan-item-row {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 8px;
}

.dq-sched-stack {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
}

.dq-sched-trigger {
  border: none;
  background: transparent;
  padding: 0;
  cursor: pointer;
  display: inline-flex;
  border-radius: 999px;
  transition: filter 0.14s ease;
}

.dq-sched-trigger:hover {
  filter: brightness(1.12);
}

.dq-sched-expr {
  font-size: 11px;
  padding: 1px 6px;
}

.dq-profiler-bar {
  padding: 12px 15px;
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-md);
  background: var(--color-surface-2);
  margin-bottom: 14px;
}

.dq-prof-summary {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(130px, 1fr));
  gap: 10px;
  padding: 12px 16px;
  border: 1px solid var(--border-hairline);
  border-radius: var(--radius-md);
  background: rgba(17, 31, 58, 0.88);
  margin-bottom: 14px;
}

.dq-prof-stat {
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.dq-prof-stat span { font-size: 11.5px; color: var(--text-muted); }
.dq-prof-stat strong { font-size: 14px; color: var(--text-primary); }

.dq-row-rule-banner {
  padding: 10px 14px;
  border-radius: var(--radius-sm);
  border: 1px solid rgba(248, 113, 113, 0.28);
  background: rgba(248, 113, 113, 0.08);
  margin-bottom: 12px;
  font-size: 13px;
  color: var(--text-primary);
}

.dq-field-name-cell {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.dq-field-meta-sub {
  font-size: 11px;
  color: var(--text-muted);
  margin-top: 2px;
}

.dq-val-text {
  font-size: 12px;
  color: var(--text-primary);
  word-break: break-all;
}

:deep(.dq-err-field-row td) {
  background: rgba(248, 113, 113, 0.1) !important;
}

:deep(.dq-pk-field-row td) {
  background: rgba(251, 191, 36, 0.07) !important;
}

/* 5 阶段闭环重规划：扩展指标带、6 图矩阵、子视图切换与预警中心 */
.dq-kpi-grid-5 {
  grid-template-columns: repeat(5, minmax(0, 1fr)) !important;
  gap: 10px !important;
}

.dq-kpi-clickable {
  text-align: left;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  padding: 6px 8px;
  margin: -6px -8px;
  cursor: pointer;
  transition: background 0.14s ease, border-color 0.14s ease;
}
.dq-kpi-clickable:hover {
  background: rgba(104, 159, 255, 0.08);
  border-color: rgba(104, 159, 255, 0.28);
}

.dq-charts-suite {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.dq-chart-card {
  height: 100%;
  display: flex;
  flex-direction: column;
}

.dq-chart-lg {
  height: 268px !important;
}

.dq-chart-md {
  height: 248px !important;
}

.dq-trigger-chips {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
}

.dq-subtab-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 14px;
  padding: 10px 14px;
  border-radius: var(--radius-md);
  background: rgba(17, 31, 58, 0.72);
  border: 1px solid var(--border-hairline);
}

.dq-tab-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.dq-tab-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 17px;
  height: 17px;
  padding: 0 5px;
  border-radius: 999px;
  font-size: 10.5px;
  font-weight: 600;
  line-height: 1;
}
.dq-tab-badge.danger {
  color: #fecaca;
  background: rgba(248, 113, 113, 0.22);
  border: 1px solid rgba(248, 113, 113, 0.42);
}
.dq-tab-badge.warn {
  color: #fde68a;
  background: rgba(251, 191, 36, 0.2);
  border: 1px solid rgba(251, 191, 36, 0.42);
}

.dq-rem-summary {
  margin-bottom: 14px;
}

.dq-alert-title-cell {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
  max-width: 100%;
}

.dq-unread-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #fbbf24;
  flex-shrink: 0;
  box-shadow: 0 0 6px rgba(251, 191, 36, 0.75);
}

.dq-alert-title-link {
  border: none;
  background: transparent;
  padding: 0;
  color: var(--text-primary);
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  text-align: left;
  transition: color 0.14s ease;
}
.dq-alert-title-link:hover {
  color: #93c5fd;
  text-decoration: underline;
  text-underline-offset: 2px;
}

.dq-alert-hero {
  padding: 14px 16px;
  border-radius: var(--radius-md);
  background: linear-gradient(180deg, rgba(17, 31, 58, 0.9), rgba(12, 24, 48, 0.96));
  border: 1px solid var(--border-hairline);
}
.dq-alert-hero-top {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}
.dq-alert-hero-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--text-primary);
  line-height: 1.4;
}
.dq-alert-reason-list {
  margin: 0;
  padding-left: 18px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12.5px;
  color: #fecaca;
}
.dq-alert-drawer-foot {
  margin-top: 16px;
  padding-top: 14px;
  border-top: 1px solid var(--border-hairline);
  display: flex;
  justify-content: flex-end;
}

.dq-model-name-cell {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  max-width: 256px;
}
.dq-model-title {
  color: var(--text-primary);
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.dq-model-ds-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}
.dq-model-ds-name {
  font-size: 12.5px;
  color: var(--text-secondary);
}
.dq-model-plan-chip {
  display: inline-flex;
  align-items: center;
  height: 22px;
  padding: 0 8px;
  border-radius: 999px;
  border: 1px solid rgba(104, 159, 255, 0.36);
  background: rgba(22, 93, 255, 0.16);
  color: #93c5fd;
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  transition: background 0.14s ease, border-color 0.14s ease, color 0.14s ease;
}
.dq-model-plan-chip:hover {
  background: rgba(22, 93, 255, 0.28);
  border-color: rgba(104, 159, 255, 0.65);
  color: #ffffff;
}

@media (max-width: 1280px) {
  .dq-kpi-grid-5 {
    grid-template-columns: repeat(3, minmax(0, 1fr)) !important;
  }
}

@media (max-width: 1100px) {
  .dq-kpi-divider { display: none; }
  .dq-kpi-grid, .dq-kpi-grid-5 { grid-template-columns: repeat(2, minmax(0, 1fr)) !important; min-width: 0; width: 100%; }
  .dq-chart-grid { grid-template-columns: 1fr; }
}
</style>
