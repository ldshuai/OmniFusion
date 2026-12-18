<template>
  <aside
    v-if="aiStore.capabilities.enabled && aiStore.sidebarOpen"
    class="omni-ai-rail"
    data-testid="ai-assistant-sidebar"
    :aria-label="title" @keydown.esc.stop="closeAiSidebar"
  >
    <!-- 顶栏 -->
    <header class="rail-header">
      <div class="rail-title-group">
        <span class="rail-brand-mark" aria-hidden="true">
          <component :is="info.icon" />
        </span>
        <div class="rail-title-text">
          <h2>{{ title }}</h2>
          <span class="rail-status-pill" :class="aiStore.running ? 'is-running' : 'is-ready'">
            <span class="status-dot" />
            {{ aiStore.running ? '正在处理' : aiStore.sessionLoading ? '正在恢复会话' : '仅当前标签页' }}
          </span>
        </div>
      </div>

      <div class="rail-header-actions">
        <button
          type="button"
          class="rail-icon-btn"
          title="清空当前会话"
          aria-label="清空当前会话"
          :disabled="aiStore.running || !aiStore.messages.length"
          @click="handleClear"
        >
          <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <polyline points="3 6 5 6 21 6" />
            <path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6" />
            <path d="M10 11v6" />
            <path d="M14 11v6" />
          </svg>
          <span>清空</span>
        </button>
        <button
          type="button"
          class="rail-icon-btn"
          title="收起助手侧栏"
          aria-label="收起助手侧栏"
          @click="closeAiSidebar"
        >
          <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <line x1="18" y1="6" x2="6" y2="18" />
            <line x1="6" y1="6" x2="18" y2="18" />
          </svg>
        </button>
      </div>
    </header>

    <!-- 当前对象上下文条 -->
    <div class="rail-context-bar">
      <div class="context-info">
        <span class="context-label">当前对象</span>
        <span class="context-value" :title="aiStore.currentContext.label">
          {{ aiStore.currentContext.ref ? aiStore.currentContext.label : info.scope }}
        </span>
      </div>
      <button
        v-if="aiStore.currentContext.ref"
        type="button"
        class="context-clear-btn"
        :disabled="aiStore.running"
        @click="clearAiContextTarget"
      >
        解除
      </button>
    </div>

    <div v-if="aiStore.domain === 'etl' && aiStore.currentContext.kind === 'etl'" class="graph-context">
      <span>{{ aiStore.etlCanvas.nodeCount }} 个节点，{{ aiStore.etlCanvas.edgeCount }} 条连线</span>
      <span v-if="aiStore.etlCanvas.dirty" class="unsaved">未保存</span>
      <span v-if="aiStore.etlCanvas.selection" class="current-node">选中 {{ aiStore.etlCanvas.selection }}</span>
    </div>
    <!-- 运维失败汇总快捷筛选条（S1-F3） -->
    <section v-if="aiStore.domain === 'ops' && aiStore.capabilities.features.opsDiagnosis" class="rail-ops-bar" aria-label="失败任务汇总筛选">
      <div class="ops-bar-row">
        <select v-model="summaryRange" class="ops-select" aria-label="统计时段">
          <option value="1h">近 1 小时</option>
          <option value="24h">近 24 小时</option>
          <option value="7d">近 7 天</option>
        </select>
        <select v-model="summaryTaskType" class="ops-select" aria-label="任务类型">
          <option value="">全部类型</option>
          <option value="ETL">离线 ETL</option>
          <option value="SPIDER">爬虫采集</option>
          <option value="QUALITY">数据质量</option>
        </select>
        <button
          type="button"
          class="ops-run-btn"
          :disabled="aiStore.running"
          @click="runFailureSummary"
        >
          失败汇总
        </button>
      </div>
    </section>

    <!-- 消息列表区 -->
    <div ref="scrollContainer" class="rail-messages" role="log" aria-live="polite">
      <div v-if="!aiStore.messages.length && !aiStore.sessionLoading" class="rail-empty">
        <h3>{{ info.heading }}</h3>
        <p>{{ info.guide }}</p>
        <div class="task-actions" v-if="aiStore.domain === 'etl' && aiStore.capabilities.features.etlDraft && aiStore.etlCanvas.active">
          <button v-for="example in examples" :key="example" @click="fillExample(example)">
            <BranchesOutlined /> <span>{{ example }}</span><ArrowDownOutlined />
          </button>
        </div>
        <div class="task-actions" v-else-if="aiStore.domain === 'quality'">
          <button @click="showSection('profiler')"><RadarChartOutlined /> <span>选择数据表，分析字段画像</span><RightOutlined /></button>
          <button @click="showSection('plans')"><FileSearchOutlined /> <span>选择质检报告，查看变化</span><RightOutlined /></button>
        </div>
        <div class="task-actions" v-else-if="aiStore.domain === 'query'">
          <button @click="openCatalogSearchFromPage()"><SearchOutlined /> <span>查找所有已授权产品</span><RightOutlined /></button>
        </div>
      </div>

      <article
        v-for="msg in aiStore.messages"
        :key="msg.id"
        class="msg-item"
        :class="msg.role === 'user' ? 'is-user' : 'is-assistant'"
      >
        <div class="msg-meta">
          <span class="msg-role">{{ msg.role === 'user' ? '我' : title }}</span>
          <span v-if="msg.contextLabel && msg.role === 'user'" class="msg-ctx-chip">{{ msg.contextLabel }}</span>
        </div>

        <div v-if="msg.progressText && msg.status === 'streaming'" class="msg-progress">
          <span class="spinner-dot" aria-hidden="true" />
          <span>{{ msg.progressText }}</span>
        </div>

        <!-- 严格纯文本渲染，禁止 v-html / 未过滤富文本 -->
        <div v-if="msg.content" class="msg-body">{{ msg.content }}</div>

        <!-- 结构化事实、运维指标、告警与可点击证据来源 -->
        <div v-if="msg.structuredResult" class="msg-structured">
          <!-- 汇总或实例关键计数 -->
          <div
            v-if="msg.structuredResult.opsDetail && msg.structuredResult.opsDetail.tool === 'ops.failureSummary'"
            class="ops-kpi-row tabular-num"
          >
            <div class="ops-kpi">
              <span class="kpi-label">失败实例数</span>
              <strong class="kpi-val danger">{{ msg.structuredResult.opsDetail.totalFailedInstances }}</strong>
            </div>
            <div class="ops-kpi">
              <span class="kpi-label">失败节点数</span>
              <strong class="kpi-val">{{ msg.structuredResult.opsDetail.totalFailedNodes }}</strong>
            </div>
          </div>

          <div
            v-if="msg.structuredResult.opsDetail && msg.structuredResult.opsDetail.tool === 'ops.instance'"
            class="ops-kpi-row tabular-num"
          >
            <div class="ops-kpi">
              <span class="kpi-label">失败节点</span>
              <strong class="kpi-val danger">{{ msg.structuredResult.opsDetail.failedNodeCount }}</strong>
            </div>
            <div class="ops-kpi">
              <span class="kpi-label">下游未执行</span>
              <strong class="kpi-val warn">{{ msg.structuredResult.opsDetail.downstreamUnexecutedCount }}</strong>
            </div>
          </div>

          <!-- S2-F1: 质量报告同口径对比卡片 -->
          <div v-if="msg.structuredResult.qualityCompare" class="quality-compare-card tabular-num">
            <div class="qc-head">
              <span class="qc-period">
                {{ msg.structuredResult.qualityCompare.baselineExecutedAt ? `${msg.structuredResult.qualityCompare.baselineExecutedAt} → ${msg.structuredResult.qualityCompare.currentExecutedAt}` : `当期：${msg.structuredResult.qualityCompare.currentExecutedAt}` }}
              </span>
              <span class="qc-badge" :class="msg.structuredResult.qualityCompare.comparable ? 'is-ok' : 'is-warn'">
                {{ msg.structuredResult.qualityCompare.comparable ? '同口径可比' : '不可直接比较' }}
              </span>
            </div>

            <div v-if="msg.structuredResult.qualityCompare.incomparableReasons?.length" class="warning-box">
              <div v-for="(reason, idx) in msg.structuredResult.qualityCompare.incomparableReasons" :key="idx">
                {{ reason }}
              </div>
            </div>

            <div v-if="msg.structuredResult.qualityCompare.ruleDiffs?.length" class="qc-rule-list">
              <div v-for="(rd, idx) in msg.structuredResult.qualityCompare.ruleDiffs" :key="idx" class="qc-rule-row">
                <div class="qc-rule-name">{{ rd.ruleName }} <span class="qc-col">{{ rd.tableName }}{{ rd.columnName ? '.' + rd.columnName : '' }}</span></div>
                <div class="qc-rule-metrics">
                  <span v-if="rd.baselineTotalRows != null">
                    {{ rd.baselineErrorRows }}/{{ rd.baselineTotalRows }} → {{ rd.currentErrorRows }}/{{ rd.currentTotalRows }}
                  </span>
                  <span v-else>{{ rd.currentErrorRows }}/{{ rd.currentTotalRows }}</span>
                  <strong v-if="rd.deltaErrorRows != null" :class="rd.deltaErrorRows > 0 ? 'text-danger' : 'text-ok'">
                    {{ rd.deltaErrorRows >= 0 ? '+' : '' }}{{ rd.deltaErrorRows }} 条（{{ rd.deltaErrorRatePctPoints >= 0 ? '+' : '' }}{{ rd.deltaErrorRatePctPoints }} 个百分点）
                  </strong>
                </div>
              </div>
            </div>
          </div>

          <!-- S2-F2: 质量规则草稿卡片（确认后仅填入新建抽屉，不覆盖已有规则、不自动试跑或保存） -->
          <div v-if="msg.structuredResult.draft?.drafts?.length" class="quality-drafts-block">
            <div class="sources-title">规则草稿（确认后仅填入「新建规则」抽屉，需人工试跑与保存）</div>
            <div
              v-for="d in msg.structuredResult.draft.drafts"
              :key="d.draftId"
              class="draft-card"
              :class="{ 'is-dismissed': dismissedDraftIds.has(d.draftId) }"
            >
              <div class="draft-head">
                <strong>{{ d.name }}</strong>
                <span class="draft-kind-tag" :class="d.suggestionKind === 'BUSINESS_STANDARD_HINT' ? 'is-std' : 'is-prof'">
                  {{ d.suggestionKind === 'BUSINESS_STANDARD_HINT' ? '业务标准提示' : '画像统计建议' }}
                </span>
              </div>
              <div class="draft-meta tabular-num">
                <span>类型：{{ d.ruleType }}</span>
                <span>级别：{{ d.severity }}</span>
                <span>通过率下限：{{ d.mostly }}</span>
                <span>告警阈值：{{ d.alertThreshold }}{{ d.alertThresholdUnit || '%' }}</span>
              </div>
              <div v-if="d.basis" class="draft-basis">依据：{{ d.basis }}</div>
              <div v-if="d.warnings?.length" class="draft-warn">{{ d.warnings.join('；') }}</div>
              <div v-if="!dismissedDraftIds.has(d.draftId)" class="draft-actions">
                <button
                  type="button"
                  class="draft-apply-btn"
                  :disabled="applyingDraftId === d.draftId || !aiStore.qualityPageActive"
                  :title="!aiStore.qualityPageActive ? '离开数据质量页后不可应用未保存草稿' : ''"
                  @click="handleApplyQualityDraft(msg.structuredResult.draft, d)"
                >
                  {{ !aiStore.qualityPageActive ? '已离开质量页 · 不可应用' : (applyingDraftId === d.draftId ? '校验中...' : '确认填入新建抽屉') }}
                </button>
                <button
                  type="button"
                  class="draft-cancel-btn"
                  @click="dismissDraft(d.draftId)"
                >
                  取消
                </button>
              </div>
              <div v-else class="draft-dismissed-note">已忽略此草稿（原表单未改动）</div>
            </div>
          </div>

          <!-- S3-F1: 授权数据产品检索候选列表 -->
          <div v-if="msg.structuredResult.catalogSearch?.items?.length" class="catalog-search-block">
            <div class="sources-title">已授权数据产品（共 {{ msg.structuredResult.catalogSearch.total }} 项）</div>
            <div
              v-for="prod in msg.structuredResult.catalogSearch.items"
              :key="prod.productId"
              class="catalog-prod-card"
            >
              <div class="draft-head">
                <strong>{{ prod.name }}</strong>
                <span class="draft-kind-tag is-prof">{{ prod.productCode || '#' + prod.productId }}</span>
              </div>
              <div class="draft-meta">
                <span v-if="prod.metrics?.length">指标：{{ prod.metrics.map((m: any) => m.label).join(' / ') }}</span>
                <span v-if="prod.dimensions?.length">维度：{{ prod.dimensions.map((d: any) => d.label).join(' / ') }}</span>
              </div>
              <div class="draft-actions">
                <button
                  type="button"
                  class="draft-apply-btn"
                  :disabled="aiStore.running"
                  @click="openCatalogAggregateFromPage({
                    productId: prod.productId,
                    productName: prod.name,
                    metric: prod.metrics?.[0]?.key || '',
                    groupBy: prod.dimensions?.[0]?.key || ''
                  })"
                >
                  统计此产品
                </button>
              </div>
            </div>
          </div>

          <!-- S3-F1 / S3-F2: 单产品受控统计表格 + ECharts 柱状图 + 可移除筛选条件 -->
          <div v-if="msg.structuredResult.catalogAggregate" class="catalog-agg-block tabular-num">
            <!-- 指标歧义选择 -->
            <div v-if="msg.structuredResult.catalogAggregate.status === 'METRIC_AMBIGUOUS'" class="sources-block">
              <div class="sources-title">请选择要统计的指标：</div>
              <div class="sources-list">
                <button
                  v-for="m in msg.structuredResult.catalogAggregate.candidateMetrics || []"
                  :key="m.key"
                  type="button"
                  class="source-chip"
                  :disabled="aiStore.running"
                  @click="openCatalogAggregateFromPage({
                    productId: msg.structuredResult.catalogAggregate.productId,
                    productName: msg.structuredResult.catalogAggregate.productName,
                    metric: m.key
                  })"
                >
                  {{ m.label }} ({{ m.unit }})
                </button>
              </div>
            </div>

            <template v-else-if="msg.structuredResult.catalogAggregate.status === 'OK'">
              <div class="agg-scope-strip">
                <span>口径：{{ msg.structuredResult.catalogAggregate.metricLabel }}（{{ msg.structuredResult.catalogAggregate.aggFn }}）</span>
                <span>空值：{{ msg.structuredResult.catalogAggregate.nullPolicyText }}</span>
                <span>最小组阈值：{{ msg.structuredResult.catalogAggregate.minGroupThreshold }}</span>
                <span>时间：{{ msg.structuredResult.catalogAggregate.statTime }}</span>
              </div>

              <!-- 可移除筛选条件 -->
              <div v-if="msg.structuredResult.catalogAggregate.filtersApplied?.length" class="agg-filters-row">
                <span class="sources-title" style="margin: 0">已应用筛选：</span>
                <button
                  v-for="(flt, idx) in msg.structuredResult.catalogAggregate.filtersApplied"
                  :key="idx"
                  type="button"
                  class="filter-remove-chip"
                  :disabled="aiStore.running"
                  @click="removeCatalogFilter(msg.structuredResult.catalogAggregate, idx)"
                >
                  {{ flt.label }} {{ flt.op }} {{ flt.value }} ×
                </button>
              </div>

              <!-- 同一份结果的表格 -->
              <table v-if="msg.structuredResult.catalogAggregate.groups?.length" class="agg-table">
                <thead>
                  <tr>
                    <th>{{ msg.structuredResult.catalogAggregate.groupByLabel || '分组' }}</th>
                    <th style="text-align: right">{{ msg.structuredResult.catalogAggregate.metricLabel }} ({{ msg.structuredResult.catalogAggregate.unit }})</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(g, idx) in msg.structuredResult.catalogAggregate.groups" :key="idx">
                    <td>{{ g.label }}</td>
                    <td style="text-align: right; font-weight: 600">{{ g.value }}</td>
                  </tr>
                  <tr v-if="!msg.structuredResult.catalogAggregate.totalSuppressed && msg.structuredResult.catalogAggregate.total != null" class="agg-total-row">
                    <td>合计</td>
                    <td style="text-align: right">{{ msg.structuredResult.catalogAggregate.total }}</td>
                  </tr>
                </tbody>
              </table>

              <!-- 同一份结果的 ECharts 柱状图（侧栏关闭时自动 dispose） -->
              <AiBarChart
                v-if="msg.structuredResult.chart && msg.structuredResult.chart.categories?.length"
                :title="msg.structuredResult.chart.title"
                :categories="msg.structuredResult.chart.categories"
                :values="msg.structuredResult.chart.values"
                :unit="msg.structuredResult.chart.unit"
              />
            </template>
          </div>

          <!-- S4-F1 / S4-F2 / S4-F3: 离线 ETL 草稿差异、校验结果、资源绑定与确认/撤销 -->
          <div v-if="msg.structuredResult.etlDraft" class="etl-draft-card tabular-num">
            <div class="etl-draft-head">
              <div class="etl-draft-badges">
                <span class="etl-ver-tag">{{ msg.structuredResult.etlDraft.catalogVersion || 'etl-draft-v1' }}</span>
                <span v-if="msg.structuredResult.etlDraft.effectiveEngine" class="etl-engine-tag">
                  引擎：{{ msg.structuredResult.etlDraft.effectiveEngine }}
                </span>
              </div>
              <span
                class="etl-status-pill"
                :class="etlDraftStatusClass(msg.structuredResult.etlDraft, msg.id)"
              >
                {{ etlDraftStatusText(msg.structuredResult.etlDraft, msg.id) }}
              </span>
            </div>

            <div v-if="msg.structuredResult.etlDraft.routeReason" class="etl-route-note">
              {{ msg.structuredResult.etlDraft.routeReason }}
            </div>

            <div v-if="msg.structuredResult.etlDraft.formalOnly" class="etl-formal-banner" role="status">
              {{ msg.structuredResult.etlDraft.formalOnlyHint || '当前流程仅支持正式运行，无法本地预运行，已保留原配置。' }}
            </div>

            <!-- 空白画布缺少绑定时，引导用户选择已有数据源与表（禁止 AI 猜测） -->
            <div v-if="msg.structuredResult.etlDraft.needsBindings" class="etl-binding-box">
              <div class="etl-binding-title">请指定现有数据源与表名后重新生成：</div>
              <div class="etl-binding-grid">
                <label class="etl-field">
                  <span>源数据源 ID</span>
                  <input v-model.number="etlBindings.sourceDatasourceId" type="number" min="1" placeholder="如 1" />
                </label>
                <label class="etl-field">
                  <span>源表名</span>
                  <input v-model="etlBindings.sourceTable" type="text" placeholder="如 src_table" />
                </label>
                <label class="etl-field">
                  <span>目标数据源 ID</span>
                  <input v-model.number="etlBindings.targetDatasourceId" type="number" min="1" placeholder="如 1" />
                </label>
                <label class="etl-field">
                  <span>目标表名</span>
                  <input v-model="etlBindings.targetTable" type="text" placeholder="如 dst_table" />
                </label>
              </div>
              <button
                type="button"
                class="etl-apply-btn"
                :disabled="aiStore.running || !etlBindings.sourceDatasourceId || !etlBindings.sourceTable || !etlBindings.targetDatasourceId || !etlBindings.targetTable"
                @click="resubmitEtlWithBindings(msg)"
              >
                使用所选绑定重新生成草稿
              </button>
            </div>

            <!-- 逐项差异账本（敏感值已由后端掩码） -->
            <div v-if="hasEtlDiff(msg.structuredResult.etlDraft.diff)" class="etl-diff-ledger">
              <div
                v-for="node in msg.structuredResult.etlDraft.diff?.addedNodes || []"
                :key="'add-' + node.nodeId"
                class="etl-diff-row diff-add"
              >
                <span class="diff-sign">+</span>
                <div class="diff-body">
                  <strong>新增节点：{{ node.label }}</strong>
                  <code>{{ node.operatorKey }} ({{ node.nodeId }})</code>
                  <div v-if="node.params && Object.keys(node.params).length" class="diff-params">
                    <span v-for="(val, key) in node.params" :key="String(key)">{{ key }}={{ val }}</span>
                  </div>
                </div>
              </div>

              <div
                v-for="node in msg.structuredResult.etlDraft.diff?.updatedNodes || []"
                :key="'upd-' + node.nodeId"
                class="etl-diff-row diff-mod"
              >
                <span class="diff-sign">~</span>
                <div class="diff-body">
                  <strong>修改节点：{{ node.labelAfter || node.labelBefore }}</strong>
                  <code>{{ node.operatorKey }} ({{ node.nodeId }})</code>
                  <div v-for="(ch, cIdx) in node.paramChanges || []" :key="cIdx" class="diff-param-change">
                    <code>{{ ch.field }}</code>：
                    <span class="val-before">{{ ch.before ?? '空' }}</span>
                    <span class="val-arrow">→</span>
                    <span class="val-after">{{ ch.after ?? '空' }}</span>
                  </div>
                </div>
              </div>

              <div
                v-for="node in msg.structuredResult.etlDraft.diff?.removedNodes || []"
                :key="'rem-' + node.nodeId"
                class="etl-diff-row diff-del"
              >
                <span class="diff-sign">-</span>
                <div class="diff-body">
                  <strong>删除节点：{{ node.label }}</strong>
                  <code>{{ node.operatorKey }} ({{ node.nodeId }})</code>
                </div>
              </div>

              <div
                v-for="edge in msg.structuredResult.etlDraft.diff?.addedEdges || []"
                :key="'eadd-' + edge.edgeId"
                class="etl-diff-row diff-add"
              >
                <span class="diff-sign">+</span>
                <div class="diff-body">
                  <span>新增连线：<code>{{ edge.source }}</code> → <code>{{ edge.target }}</code></span>
                </div>
              </div>

              <div
                v-for="edge in msg.structuredResult.etlDraft.diff?.removedEdges || []"
                :key="'erem-' + edge.edgeId"
                class="etl-diff-row diff-del"
              >
                <span class="diff-sign">-</span>
                <div class="diff-body">
                  <span>删除连线：<code>{{ edge.source }}</code> → <code>{{ edge.target }}</code></span>
                </div>
              </div>
            </div>

            <!-- 校验与策略错误 -->
            <div
              v-if="(msg.structuredResult.etlDraft.proposalErrors?.length || msg.structuredResult.etlDraft.graphErrors?.length || msg.structuredResult.etlDraft.nodeErrors?.length)"
              class="etl-err-list"
            >
              <div v-for="(err, idx) in msg.structuredResult.etlDraft.proposalErrors || []" :key="'pe-' + idx" class="etl-err-line">{{ err }}</div>
              <div v-for="(err, idx) in msg.structuredResult.etlDraft.graphErrors || []" :key="'ge-' + idx" class="etl-err-line">{{ err }}</div>
              <div v-for="(err, idx) in msg.structuredResult.etlDraft.nodeErrors || []" :key="'ne-' + idx" class="etl-err-line">
                {{ err.nodeLabel || err.nodeId }} [{{ err.field }}]：{{ err.message }}
              </div>
            </div>

            <!-- 确认应用 / 撤销动作（严禁自动保存、预跑或执行） -->
            <div class="etl-draft-actions">
              <button
                v-if="!appliedEtlDraftMsgIds.has(msg.id)"
                type="button"
                class="etl-apply-btn"
                :disabled="!canApplyEtlDraft(msg.structuredResult.etlDraft) || applyingEtlDraftId === msg.id"
                @click="handleApplyEtlDraft(msg.id, msg.structuredResult.etlDraft)"
              >
                {{ applyingEtlDraftId === msg.id ? '正在核对基线并应用...' : '确认应用到画布' }}
              </button>
              <button
                v-else
                type="button"
                class="etl-undo-btn"
                @click="handleUndoEtlDraft(msg.id)"
              >
                撤销本次 AI 修改
              </button>
              <span class="etl-safe-hint">仅更新画布内存，不自动保存或执行</span>
            </div>
          </div>

          <ul v-if="msg.structuredResult.facts?.length" class="fact-list">
            <li v-for="(fact, idx) in msg.structuredResult.facts" :key="idx">{{ fact }}</li>
          </ul>

          <div v-if="msg.structuredResult.warnings?.length" class="warning-box">
            <div v-for="(warn, idx) in msg.structuredResult.warnings" :key="idx" class="warning-line">
              {{ warn }}
            </div>
          </div>

          <div v-if="msg.structuredResult.sources?.length" class="sources-block">
            <div class="sources-title">查看依据</div>
            <div class="sources-list">
              <button
                v-for="(src, idx) in msg.structuredResult.sources"
                :key="idx"
                type="button"
                class="source-chip tabular-num"
                @click="openEvidenceSource(src)"
              >
                <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" />
                  <polyline points="14 2 14 8 20 8" />
                </svg>
                <span>{{ src.label }}</span>
              </button>
            </div>
          </div>
        </div>

        <!-- 错误与手动重试 -->
        <div v-if="msg.status === 'error'" class="msg-error-box">
          <div class="error-text">
            <strong>{{ msg.errorCode || 'ERROR' }}</strong>
            <span>{{ msg.errorMessage || '请求未能完成' }}</span>
          </div>
          <button type="button" class="retry-btn" :disabled="aiStore.running" @click="retryLastAiRequest">
            重试
          </button>
        </div>

        <div v-if="msg.status === 'cancelled'" class="msg-cancelled-tag">已停止生成</div>
      </article>
    </div>

    <!-- 全局错误横幅 -->
    <div v-if="aiStore.lastError" class="rail-error-banner" role="alert">
      <span>{{ aiStore.lastError }}</span>
      <button type="button" class="banner-close" aria-label="关闭提示" @click="aiStore.lastError = ''">×</button>
    </div>

    <!-- 底部输入区（明确禁用文件上传与附件） -->
    <footer class="rail-composer">
      <details class="limits">
        <summary>能力与限制</summary>
        <p>{{ info.limit }}。独立智能体与长期记忆尚未接入。请勿粘贴原始日志、业务明细或密钥。</p>
      </details>
      <button v-if="aiStore.domain === 'etl' && !aiStore.currentContext.ref && aiStore.etlCanvas.active && aiStore.capabilities.features.etlDraft"
        class="context-clear-btn" @click="attachCanvas">关联当前画布</button>
      <textarea
        ref="composer"
        v-model="draftQuestion"
        class="composer-input"
        rows="2"
        :placeholder="placeholder"
        :disabled="aiStore.running || !canAsk"
        :aria-label="placeholder"
        @keydown.enter.exact="submitOnEnter"
      />
      <div class="composer-footer">
        <span class="composer-hint">Enter 发送，Shift + Enter 换行</span>
        <div class="composer-actions">
          <button
            v-if="aiStore.running"
            type="button"
            class="btn-stop"
            @click="stopCurrentAiRun"
          >
            停止
          </button>
          <button
            v-else
            type="button"
            class="btn-send"
            :disabled="!draftQuestion.trim() || !canAsk"
            @click="handleSubmit"
          >
            发送
          </button>
        </div>
      </div>
    </footer>
  </aside>
</template>

<script setup lang="ts">
import { computed, ref, watch, nextTick } from 'vue'
import { BranchesOutlined, ArrowDownOutlined, FileSearchOutlined, RightOutlined, SearchOutlined, RadarChartOutlined, PartitionOutlined, AuditOutlined, BarChartOutlined, AlertOutlined } from '@ant-design/icons-vue'
import AiBarChart from './AiBarChart.vue'
import {
  aiStore, assistantTitles, openCatalogSearchFromPage, openEtlDraftFromCanvas,
  applyQualityRuleDraftToDrawer,
  clearAiContextTarget,
  clearCurrentAiSession,
  closeAiSidebar,
  confirmApplyEtlDraftToCanvas,
  openCatalogAggregateFromPage,
  openEvidenceSource,
  requestEtlDraftFromCanvas,
  retryLastAiRequest,
  sendAiRequest,
  stopCurrentAiRun,
  undoLastEtlAiApplyOnCanvas
} from '../stores/aiAssistant'

function removeCatalogFilter(agg: any, removeIndex: number) {
  const remaining = (agg.filtersApplied || [])
    .filter((_: any, i: number) => i !== removeIndex)
    .map((f: any) => ({ field: f.field, op: f.op, value: f.value }))
  openCatalogAggregateFromPage({
    productId: agg.productId,
    productName: agg.productName,
    metric: agg.metricKey,
    groupBy: agg.groupByKey,
    filters: remaining
  })
}

const domain = computed(() => aiStore.domain || 'etl')
const title = computed(() => assistantTitles[domain.value])
const info = computed(() => ({
  etl: { icon: PartitionOutlined, scope: '算子目录', heading: '想怎样处理这批数据？',
    guide: aiStore.capabilities.features.etlDraft ? '描述希望得到的结果。先核对节点和连线差异，确认后再应用到未保存的画布。' : '当前仅支持查询算子目录。',
    limit: '实时叠加候选节点暂不可用' },
  quality: { icon: AuditOutlined, scope: '质量工作台', heading: '从一份报告或字段画像开始',
    guide: '在报告中点击“AI 解读报告变化”，或完成画像后选择“AI 生成规则草稿”。',
    limit: '整套方案生成和自动整改暂不可用' },
  query: { icon: BarChartOutlined, scope: '授权产品目录', heading: '想了解哪一类数据？',
    guide: '输入产品关键词，或在产品详情中点击“问这个产品”，查看可用指标和统计结果。',
    limit: '仅支持已授权产品，跨产品统计暂不可用' },
  ops: { icon: AlertOutlined, scope: '任务运行记录', heading: '从失败记录定位问题',
    guide: '选择时段和任务类型，点击“失败汇总”。也可以在运行日志中选择“AI 诊断此实例”。',
    limit: '昨日成功与今日失败的双实例对比暂不可用' }
})[domain.value])
const composer = ref<HTMLTextAreaElement>()
const examples = computed(() => aiStore.etlCanvas.nodeCount
  ? ['在输出前去除重复记录，保留原有字段', '在当前流程中增加空值过滤步骤']
  : ['读取数据表，清洗后写入目标表', '按地区分组，统计每个地区的记录数'])
function attachCanvas() {
  openEtlDraftFromCanvas({ canvasId: aiStore.etlCanvas.canvasId, taskName: aiStore.etlCanvas.taskName })
}
function fillExample(value: string) {
  attachCanvas()
  draftQuestion.value = value
  nextTick(() => composer.value?.focus())
}
function showSection(section: string) {
  window.dispatchEvent(new CustomEvent('omni:quality-section', { detail: section }))
  if (window.matchMedia('(max-width: 900px)').matches) closeAiSidebar()
}
const canAsk = computed(() => !aiStore.sessionLoading && (
  !!aiStore.followUp || domain.value === 'query' ||
  (domain.value === 'etl' && (aiStore.currentContext.kind === 'etl' ? aiStore.etlCanvas.active && aiStore.capabilities.features.etlDraft : aiStore.capabilities.features.etlCatalog))
))
const placeholder = computed(() => {
  if (aiStore.sessionLoading) return '正在连接…'
  if (domain.value === 'query' && aiStore.currentContext.kind !== 'data_product') return '输入数据产品关键词'
  if (aiStore.followUp) return '继续询问当前对象…'
  if (domain.value === 'quality') return '请先从报告或画像发起分析'
  if (domain.value === 'ops') return '请先汇总失败记录或选择一个实例'
  return aiStore.currentContext.kind === 'etl' ? '描述要生成或调整的流程…' : '询问可用算子…'
})
const draftQuestion = ref('')
const summaryRange = ref<'1h' | '24h' | '7d'>('24h')
const summaryTaskType = ref('')
const scrollContainer = ref<HTMLElement | null>(null)
const dismissedDraftIds = ref<Set<string>>(new Set())
const applyingDraftId = ref('')
const appliedEtlDraftMsgIds = ref<Set<string>>(new Set())
const applyingEtlDraftId = ref('')
const etlBindings = ref<{
  sourceDatasourceId: number | undefined
  sourceTable: string
  targetDatasourceId: number | undefined
  targetTable: string
}>({
  sourceDatasourceId: undefined,
  sourceTable: '',
  targetDatasourceId: undefined,
  targetTable: ''
})

function hasEtlDiff(diff: any): boolean {
  if (!diff) return false
  return Boolean(
    diff.addedNodes?.length ||
    diff.updatedNodes?.length ||
    diff.removedNodes?.length ||
    diff.addedEdges?.length ||
    diff.removedEdges?.length
  )
}

function isEtlDraftStale(draft: any): boolean {
  if (!draft) return true
  if (draft.staleAfterReload) return true
  if (!aiStore.etlCanvas.active || aiStore.etlCanvas.mode !== 'etl') return true
  if (draft.contextRef && aiStore.etlCanvas.canvasId && draft.contextRef !== aiStore.etlCanvas.canvasId) return true
  return Number(draft.baseRevision ?? -1) !== aiStore.etlCanvas.revision
}

function canApplyEtlDraft(draft: any): boolean {
  return Boolean(draft?.applyAllowed && draft?.proposedDag && !isEtlDraftStale(draft))
}

function etlDraftStatusText(draft: any, msgId: string): string {
  if (appliedEtlDraftMsgIds.value.has(msgId)) return '已应用到画布'
  if (draft?.staleAfterReload) return '刷新后已失效'
  if (draft?.needsBindings) return '待选择绑定'
  if (!draft?.applyAllowed) return '校验未通过'
  if (isEtlDraftStale(draft)) return '画布已变更 · 草稿失效'
  return '校验通过 · 可应用'
}

function etlDraftStatusClass(draft: any, msgId: string): string {
  if (appliedEtlDraftMsgIds.value.has(msgId)) return 'is-applied'
  if (draft?.needsBindings || isEtlDraftStale(draft) || draft?.staleAfterReload) return 'is-stale'
  return draft?.applyAllowed ? 'is-valid' : 'is-invalid'
}

async function handleApplyEtlDraft(msgId: string, draft: any) {
  applyingEtlDraftId.value = msgId
  aiStore.lastError = ''
  try {
    await confirmApplyEtlDraftToCanvas(draft)
    const next = new Set(appliedEtlDraftMsgIds.value)
    next.add(msgId)
    appliedEtlDraftMsgIds.value = next
  } catch (e: any) {
    aiStore.lastError = e?.message || '应用 ETL 草稿失败'
  } finally {
    applyingEtlDraftId.value = ''
  }
}

function handleUndoEtlDraft(msgId: string) {
  aiStore.lastError = ''
  const res = undoLastEtlAiApplyOnCanvas()
  if (!res.ok) {
    aiStore.lastError = res.message
    return
  }
  const next = new Set(appliedEtlDraftMsgIds.value)
  next.delete(msgId)
  appliedEtlDraftMsgIds.value = next
}

async function resubmitEtlWithBindings(msg: any) {
  const idx = aiStore.messages.findIndex((m) => m.id === msg.id)
  const prevUser = idx > 0 ? aiStore.messages[idx - 1] : null
  const question = prevUser?.role === 'user' ? prevUser.content : '基于所选绑定生成离线 ETL 流程'
  try {
    await requestEtlDraftFromCanvas(question, { ...etlBindings.value })
  } catch (e: any) {
    aiStore.lastError = e?.message || '重新生成草稿失败'
  }
}

function dismissDraft(draftId: string) {
  const next = new Set(dismissedDraftIds.value)
  next.add(draftId)
  dismissedDraftIds.value = next
}

async function handleApplyQualityDraft(draftEnvelope: any, draftItem: any) {
  applyingDraftId.value = draftItem.draftId
  aiStore.lastError = ''
  try {
    await applyQualityRuleDraftToDrawer({
      profileRef: draftEnvelope.profileRef,
      catalogVersion: draftEnvelope.catalogVersion,
      draft: draftItem
    })
  } catch (e: any) {
    aiStore.lastError = e?.message || '草稿校验未通过，已阻断填入'
  } finally {
    applyingDraftId.value = ''
  }
}

watch(
  () => [aiStore.messages.length, aiStore.messages[aiStore.messages.length - 1]?.content],
  async () => {
    await nextTick()
    if (scrollContainer.value) {
      scrollContainer.value.scrollTop = scrollContainer.value.scrollHeight
    }
  }
)

function formatShanghaiDateTime(date: Date): string {
  const parts = new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false
  }).formatToParts(date)
  const get = (t: string) => parts.find((p) => p.type === t)?.value || '00'
  return `${get('year')}-${get('month')}-${get('day')} ${get('hour')}:${get('minute')}:${get('second')}`
}

async function runFailureSummary() {
  const now = new Date()
  const hours = summaryRange.value === '1h' ? 1 : summaryRange.value === '24h' ? 24 : 168
  const fromDate = new Date(now.getTime() - hours * 3600 * 1000)
  const fromStr = formatShanghaiDateTime(fromDate)
  const toStr = formatShanghaiDateTime(now)
  const typeLabel = summaryTaskType.value || '全部'

  await sendAiRequest({
    intent: 'ops.failureSummary',
    question: `汇总 ${summaryRange.value === '1h' ? '近 1 小时' : summaryRange.value === '24h' ? '近 24 小时' : '近 7 天'}（${typeLabel}任务）的失败任务实例与错误分布。`,
    params: {
      from: fromStr,
      to: toStr,
      taskType: summaryTaskType.value || undefined,
      page: 1,
      size: 20
    },
    contextOverride: {
      kind: 'ops',
      ref: `summary:${summaryRange.value}:${summaryTaskType.value || 'ALL'}`,
      label: `失败汇总 · ${summaryRange.value} · ${typeLabel}`
    }
  })
}

function submitOnEnter(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  void handleSubmit()
}

async function handleSubmit() {
  const q = draftQuestion.value.trim()
  if (!q || aiStore.running || !canAsk.value) return
  draftQuestion.value = ''

  if (
    aiStore.currentContext.kind === 'etl' &&
    aiStore.etlCanvas.active &&
    aiStore.capabilities.features.etlDraft
  ) {
    try {
      await requestEtlDraftFromCanvas(q, { ...etlBindings.value })
    } catch (e: any) {
      aiStore.lastError = e?.message || '生成离线 ETL 草稿失败'
    }
    return
  }

  if (domain.value === 'query' && aiStore.currentContext.kind !== 'data_product') {
    await openCatalogSearchFromPage(q)
  } else if (aiStore.followUp) {
    await sendAiRequest({ ...aiStore.followUp, question: q })
  } else if (domain.value === 'etl') {
    await sendAiRequest({ intent: 'chat', question: q })
  }
}

async function handleClear() {
  if (!window.confirm('清空当前助手的对话？此操作无法撤销。')) return
  draftQuestion.value = ''
  await clearCurrentAiSession()
}
</script>

<style scoped>
.omni-ai-rail {
  --ai-surface: var(--color-surface-1);
  --ai-surface-subtle: var(--color-surface-2);
  --ai-border: var(--color-border);
  --ai-ink: var(--color-foreground);
  --ai-ink-muted: #a9bedb;
  --ai-accent: #8ab9ff;
  --ai-accent-soft: #172f54;
  --ai-danger: #ff969f;
  --ai-danger-soft: #402335;
  --ai-warn: #fbbf24;
  --ai-warn-soft: #392e20;

  --ai-button: #245cd6;
  flex: 1 1 auto;
  min-height: 0;
  min-width: 0;
  width: var(--dock-width);
  border: 1px solid var(--color-border-strong);
  border-radius: 10px;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  background: var(--ai-surface);

  color: var(--ai-ink);
  font-family: 'Noto Sans SC', 'PingFang SC', 'Microsoft YaHei', system-ui, sans-serif;
  z-index: 40;
}

@media (max-height: 650px) and (max-width: 1299px) {
  .omni-ai-rail { min-height: 360px; }
}
.omni-ai-rail :focus-visible { outline: 2px solid var(--ai-accent); outline-offset: 2px; }
.omni-ai-rail > :not(.rail-messages) { flex-shrink: 0; }
.omni-ai-rail button:disabled { opacity: .55; cursor: not-allowed; }

.tabular-num {
  font-variant-numeric: tabular-nums;
}

.rail-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 14px;
  border-bottom: 1px solid var(--ai-border);
  background: var(--ai-surface);
}

.rail-title-group {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.rail-brand-mark {
  width: 28px;
  height: 28px;
  border-radius: 6px;
  background: var(--ai-button);
  color: #ffffff;
  display: grid;
  place-items: center;
  flex-shrink: 0;
}

.rail-title-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.rail-title-text h2 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  line-height: 1.2;
  color: var(--ai-ink);
}

.rail-status-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12px;
  color: var(--ai-ink-muted);
}

.status-dot {
  width: 6px;
  height: 6px;
  border-radius: 999px;
  background: #10b981;
}

.rail-status-pill.is-running .status-dot {
  background: var(--ai-button);
  animation: ai-pulse 1.2s ease-in-out infinite;
}

.rail-header-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.rail-icon-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-height: 32px;
  padding: 0 9px;
  border: 1px solid var(--ai-border);
  border-radius: 6px;
  background: var(--ai-surface);
  color: var(--ai-ink-muted);
  font-size: 12px;
  cursor: pointer;
  transition: background 0.16s ease, color 0.16s ease, border-color 0.16s ease;
}

.rail-icon-btn:hover:not(:disabled) {
  background: var(--ai-surface-subtle);
  color: var(--ai-ink);
  border-color: #355585;
}

.rail-icon-btn:focus-visible,
.ops-run-btn:focus-visible,
.source-chip:focus-visible,
.btn-send:focus-visible,
.btn-stop:focus-visible,
.retry-btn:focus-visible {
  outline: 2px solid var(--ai-accent);
  outline-offset: 2px;
}

.rail-context-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 14px;
  background: var(--ai-accent-soft);
  border-bottom: 1px solid #213e68;
  font-size: 12px;
}

.context-info {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.context-label {
  color: var(--ai-accent);
  font-weight: 600;
  flex-shrink: 0;
}

.context-value {
  color: var(--ai-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.context-clear-btn {
  border: none;
  background: transparent;
  color: var(--ai-accent);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  flex-shrink: 0;
  padding: 2px 6px;
  border-radius: 4px;
}

.context-clear-btn:hover {
  background: rgba(29, 78, 216, 0.1);
}

.rail-ops-bar {
  padding: 8px 14px;
  border-bottom: 1px solid var(--ai-border);
  background: var(--ai-surface-subtle);
}

.ops-bar-row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.ops-select {
  flex: 1;
  min-width: 0;
  height: 32px;
  padding: 0 8px;
  border: 1px solid var(--ai-border);
  border-radius: 6px;
  background: var(--ai-surface-subtle);
  color: var(--ai-ink);
  font-size: 12px;
}

.ops-run-btn {
  height: 32px;
  padding: 0 12px;
  border: 1px solid var(--ai-accent);
  border-radius: 6px;
  background: var(--ai-button);
  color: #ffffff;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  transition: background 0.16s ease;
}

.ops-run-btn:hover:not(:disabled) {
  background: #1e40af;
}

.ops-run-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.rail-messages {
  min-height: 0;
  overflow-wrap: anywhere;
  overscroll-behavior: contain;
  flex: 1;
  overflow-y: auto;
  padding: 14px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.rail-empty {
  padding: 12px 2px;
  color: var(--ai-ink-muted);
}
.rail-empty h3 { margin: 0 0 8px; font-size: 16px; color: var(--ai-ink); }
.rail-empty p { margin: 0; line-height: 1.8; font-size: 14px; }
.task-actions { margin-top: 16px; border-block: 1px solid var(--ai-border); }
.task-actions button {
  width: 100%; display: flex; align-items: center; gap: 10px; min-height: 48px;
  background: transparent; color: var(--ai-accent); border: none; cursor: pointer;
  font: inherit; font-size: 13px; padding: 10px 4px; text-align: left;
}
.task-actions button + button { border-top: 1px solid var(--ai-border); }
.task-actions button:hover { background: var(--ai-accent-soft); }
.task-actions button span:nth-child(2) { flex: 1; color: var(--ai-ink); }
.limits { color: var(--ai-ink-muted); font-size: 12px; margin-bottom: 8px; }
.limits summary { width: fit-content; cursor: pointer; }
.limits p { margin: 6px 0; line-height: 1.65; max-height: 80px; overflow-y: auto; }
.rail-brand-mark { background: var(--ai-accent-soft); color: var(--ai-accent); font-size: 18px; width: 34px; height: 34px; }
.rail-title-text h2 { font-size: 16px; }
.rail-header { background: var(--ai-surface-subtle); }
.rail-context-bar { border-left: 3px solid var(--ai-accent); }
.graph-context { display: flex; gap: 8px; font-size: 12px; padding: 8px 14px; color: var(--ai-ink-muted); border-bottom: 1px solid var(--ai-border); }
.unsaved { color: var(--ai-warn); }
.current-node { flex: 1; color: var(--ai-accent); text-align: right; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.omni-ai-rail { container-type: size; }
@container (max-height: 545px) {
  .rail-header { padding: 6px 10px; }
  .rail-empty { padding: 0; }
  .rail-empty p { font-size: 13px; line-height: 1.5; }
  .rail-messages { padding: 10px; }
  .task-actions { margin-top: 8px; }
  .rail-composer.rail-composer { padding: 5px 10px; }
  .rail-composer .composer-input { height: 38px; }
  .rail-composer .composer-footer { margin-top: 2px; }
}
@media (pointer:coarse) {
  .omni-ai-rail button, .omni-ai-rail select { min-height: 44px; }
}
.msg-item {
  padding: 10px 0;
  flex: none;
  min-width: 0;
}

.msg-item.is-user {
  background: var(--ai-accent-soft);
  border-radius: 10px 10px 2px 10px;
  padding: 10px 12px;
  margin-left: 18px;
}

.msg-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
}

.msg-role {
  font-size: 12px;
  font-weight: 600;
  color: var(--ai-ink-muted);
}

.msg-ctx-chip {
  font-size: 12px;
  color: var(--ai-accent);
  background: var(--ai-accent-soft);
  padding: 1px 6px;
  border-radius: 4px;
  max-width: 240px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.msg-progress {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--ai-accent);
  padding: 4px 0;
}

.spinner-dot {
  width: 8px;
  height: 8px;
  border-radius: 999px;
  background: var(--ai-button);
  animation: ai-pulse 1s ease-in-out infinite;
}

.msg-body {
  font-size: 13.5px;
  line-height: 1.6;
  color: var(--ai-ink);
  white-space: pre-wrap;
  word-break: break-word;
}

.msg-structured {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px dashed var(--ai-border);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.ops-kpi-row {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}

.ops-kpi {
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--ai-surface-subtle);
  border: 1px solid var(--ai-border);
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.kpi-label {
  font-size: 12px;
  color: var(--ai-ink-muted);
}

.kpi-val {
  font-size: 18px;
  font-weight: 700;
  color: var(--ai-ink);
}

.kpi-val.danger {
  color: var(--ai-danger);
}

.kpi-val.warn {
  color: var(--ai-warn);
}

.fact-list {
  margin: 0;
  padding-left: 16px;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--ai-ink-muted);
}

.warning-box {
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--ai-warn-soft);
  border: 1px solid #805827;
  color: var(--ai-warn);
  font-size: 12px;
  line-height: 1.5;
}

.sources-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--ai-ink-muted);
  margin-bottom: 6px;
}

.sources-list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.source-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 5px 9px;
  border: 1px solid #355585;
  border-radius: 6px;
  background: var(--ai-accent-soft);
  color: var(--ai-accent);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  text-align: left;
  transition: background 0.16s ease, border-color 0.16s ease;
}

.source-chip:hover {
  background: #213e68;
  border-color: var(--ai-accent);
}

.quality-compare-card {
  border: 1px solid var(--ai-border);
  border-radius: 6px;
  padding: 8px 10px;
  background: var(--ai-surface-subtle);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.qc-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-size: 12px;
}

.qc-period {
  color: var(--ai-ink-muted);
}

.qc-badge {
  padding: 2px 6px;
  border-radius: 4px;
  font-weight: 600;
  font-size: 12px;
  white-space: nowrap;
}

.qc-badge.is-ok {
  background: #133837;
  color: #70dfad;
}

.qc-badge.is-warn {
  background: var(--ai-warn-soft);
  color: var(--ai-warn);
}

.qc-rule-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.qc-rule-row {
  padding: 6px 8px;
  border-radius: 5px;
  background: var(--ai-surface-subtle);
  border: 1px solid var(--ai-border);
  font-size: 12px;
}

.qc-rule-name {
  font-weight: 600;
  color: var(--ai-ink);
  margin-bottom: 2px;
}

.qc-col {
  font-weight: 400;
  color: var(--ai-ink-muted);
  font-size: 12px;
}

.qc-rule-metrics {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-size: 12px;
  color: var(--ai-ink-muted);
}

.text-danger { color: var(--ai-danger); }
.text-ok { color: #70dfad; }

.quality-drafts-block {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.draft-card {
  border: 1px solid #355585;
  border-radius: 6px;
  padding: 9px 10px;
  background: var(--ai-surface-subtle);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.draft-card.is-dismissed {
  opacity: 0.6;
}

.draft-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-size: 12.5px;
}

.draft-kind-tag {
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 12px;
  font-weight: 500;
  white-space: nowrap;
}

.draft-kind-tag.is-prof {
  background: var(--ai-accent-soft);
  color: var(--ai-accent);
}

.draft-kind-tag.is-std {
  background: #402335;
  color: var(--ai-danger);
}

.draft-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12px;
  color: var(--ai-ink-muted);
}

.draft-basis {
  font-size: 12px;
  color: var(--ai-ink);
  line-height: 1.5;
}

.draft-warn {
  font-size: 12px;
  color: var(--ai-warn);
  line-height: 1.45;
}

.draft-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 2px;
}

.draft-apply-btn {
  height: 30px;
  padding: 0 12px;
  border-radius: 5px;
  border: 1px solid var(--ai-accent);
  background: var(--ai-button);
  color: #ffffff;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}

.draft-apply-btn:hover:not(:disabled) {
  background: #1e40af;
}

.draft-cancel-btn {
  height: 30px;
  padding: 0 10px;
  border-radius: 5px;
  border: 1px solid var(--ai-border);
  background: var(--ai-surface-subtle);
  color: var(--ai-ink-muted);
  font-size: 12px;
  cursor: pointer;
}

.draft-dismissed-note {
  font-size: 12px;
  color: var(--ai-ink-muted);
}

.catalog-search-block,
.catalog-agg-block {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.catalog-prod-card {
  border: 1px solid var(--ai-border);
  border-radius: 6px;
  padding: 8px 10px;
  background: var(--ai-surface-subtle);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.agg-scope-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 10px;
  font-size: 12px;
  color: var(--ai-ink-muted);
  padding: 6px 8px;
  border-radius: 5px;
  background: var(--ai-surface-subtle);
  border: 1px solid var(--ai-border);
}

.agg-filters-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.filter-remove-chip {
  padding: 2px 8px;
  border-radius: 999px;
  border: 1px solid #355585;
  background: var(--ai-accent-soft);
  color: var(--ai-accent);
  font-size: 12px;
  cursor: pointer;
}

.agg-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
  background: var(--ai-surface-subtle);
  border: 1px solid var(--ai-border);
  border-radius: 6px;
  overflow: hidden;
}

.agg-table th,
.agg-table td {
  padding: 6px 8px;
  border-bottom: 1px solid var(--ai-border);
  text-align: left;
}

.agg-table th {
  background: var(--ai-surface-subtle);
  color: var(--ai-ink-muted);
  font-weight: 600;
}

.agg-total-row td {
  background: var(--ai-accent-soft);
  font-weight: 600;
  color: var(--ai-accent);
}

.msg-error-box {
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--ai-danger-soft);
  border: 1px solid #7f3c4a;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.error-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 12px;
  color: var(--ai-danger);
}

.retry-btn {
  padding: 4px 10px;
  border: 1px solid var(--ai-danger);
  border-radius: 5px;
  background: var(--ai-surface-subtle);
  color: var(--ai-danger);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  flex-shrink: 0;
}

.retry-btn:hover:not(:disabled) {
  background: #bb303b;
  color: #ffffff;
}

.msg-cancelled-tag {
  margin-top: 6px;
  font-size: 12px;
  color: var(--ai-ink-muted);
}

.rail-error-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 14px;
  background: var(--ai-danger-soft);
  border-top: 1px solid #7f3c4a;
  color: var(--ai-danger);
  font-size: 12px;
}

.banner-close {
  border: none;
  background: transparent;
  color: var(--ai-danger);
  font-size: 16px;
  cursor: pointer;
  line-height: 1;
}

.rail-composer {
  padding: 10px 14px 12px;
  border-top: 1px solid var(--ai-border);
  background: var(--ai-surface);
}

.composer-input {
  width: 100%;
  box-sizing: border-box;
  resize: none;
  padding: 8px 10px;
  border: 1px solid var(--ai-border);
  border-radius: 6px;
  font-size: 13px;
  line-height: 1.5;
  color: var(--ai-ink);
  background: var(--ai-surface-subtle);
  font-family: inherit;
}

.composer-input:focus {
  outline: none;
  border-color: var(--ai-accent);
  background: var(--ai-surface-subtle);
}

.composer-footer {
  margin-top: 8px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.composer-hint {
  font-size: 12px;
  color: var(--ai-ink-muted);
}

.btn-send,
.btn-stop {
  min-width: 68px;
  height: 36px;
  padding: 0 14px;
  border-radius: 6px;
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  border: none;
}

.btn-send {
  background: var(--ai-button);
  color: #ffffff;
}

.btn-send:hover:not(:disabled) {
  background: #1e40af;
}

.btn-send:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.btn-stop {
  background: #bb303b;
  color: #ffffff;
}

.btn-stop:hover {
  background: #b91c1c;
}

@keyframes ai-pulse {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.35; }
}

@media (prefers-reduced-motion: reduce) {
  .rail-status-pill.is-running .status-dot,
  .spinner-dot {
    animation: none;
  }
}

/* S4 离线 ETL 草稿差异账本与撤销控件 */
.etl-draft-card {
  margin-top: 8px;
  border: 1px solid var(--ai-border);
  border-radius: 10px;
  background: var(--ai-surface);
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.etl-draft-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.etl-draft-badges {
  display: flex;
  align-items: center;
  gap: 6px;
}

.etl-ver-tag,
.etl-engine-tag {
  font-size: 12px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--ai-surface-subtle);
  color: var(--ai-ink-muted);
  border: 1px solid var(--ai-border);
}

.etl-engine-tag {
  background: var(--ai-accent-soft);
  color: var(--ai-accent);
  border-color: #355585;
}

.etl-status-pill {
  font-size: 12px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 999px;
}

.etl-status-pill.is-valid {
  background: #133837;
  color: #70dfad;
}

.etl-status-pill.is-applied {
  background: var(--ai-accent-soft);
  color: var(--ai-accent);
}

.etl-status-pill.is-stale {
  background: #392e20;
  color: #fbbf24;
}

.etl-status-pill.is-invalid {
  background: var(--ai-danger-soft);
  color: var(--ai-danger);
}

.etl-route-note {
  font-size: 12px;
  color: var(--ai-ink-muted);
}

.etl-formal-banner {
  font-size: 12px;
  line-height: 1.5;
  padding: 8px 10px;
  border-radius: 8px;
  background: #392e20;
  border: 1px solid #81551b;
  color: #fcd36c;
}

.etl-binding-box {
  background: var(--ai-surface-subtle);
  border: 1px solid var(--ai-border);
  border-radius: 8px;
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.etl-binding-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--ai-ink);
}

.etl-binding-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
}

.etl-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--ai-ink-muted);
}

.etl-field input {
  border: 1px solid var(--ai-border);
  border-radius: 6px;
  padding: 5px 8px;
  font-size: 12px;
  color: var(--ai-ink);
  background: var(--ai-surface-subtle);
}

.etl-diff-ledger {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.etl-diff-row {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 7px 9px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.45;
}

.etl-diff-row.diff-add {
  background: #133837;
  border: 1px solid #286558;
  color: #70dfad;
}

.etl-diff-row.diff-mod {
  background: #392e20;
  border: 1px solid #805827;
  color: #fcd36c;
}

.etl-diff-row.diff-del {
  background: #402335;
  border: 1px solid #7f3c4a;
  color: #ff969f;
}

.diff-sign {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-weight: 700;
  width: 14px;
  flex-shrink: 0;
  text-align: center;
}

.diff-body {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.diff-body code {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  background: rgba(15, 23, 42, 0.06);
  padding: 1px 4px;
  border-radius: 4px;
}

.diff-params {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 12px;
  opacity: 0.9;
}

.diff-param-change {
  font-size: 12px;
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}

.val-before {
  text-decoration: line-through;
  opacity: 0.75;
}

.val-after {
  font-weight: 600;
}

.etl-err-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--ai-danger-soft);
  border: 1px solid #7f3c4a;
  color: var(--ai-danger);
  font-size: 12px;
}

.etl-draft-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding-top: 4px;
  border-top: 1px solid var(--ai-border);
}

.etl-apply-btn,
.etl-undo-btn {
  border: none;
  border-radius: 7px;
  padding: 6px 12px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.etl-apply-btn {
  background: var(--ai-button);
  color: #ffffff;
}

.etl-apply-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.etl-undo-btn {
  background: #392e20;
  color: #fbbf24;
  border: 1px solid #81551b;
}

.etl-safe-hint {
  font-size: 12px;
  color: var(--ai-ink-muted);
}
</style>
