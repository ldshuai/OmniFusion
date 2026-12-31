<template>
  <div class="canvas-shell" :class="{ 'ai-docked': aiStore.sidebarOpen }">
    <!-- ==================== 极简顶部控制条 ==================== -->
    <div class="canvas-topbar">
      <div class="topbar-group">
        <a-tooltip title="返回任务列表">
          <a-button type="text" class="topbar-back-btn" aria-label="返回任务列表" @click="goBack">
            <template #icon><ArrowLeftOutlined /></template>
          </a-button>
        </a-tooltip>
        <span class="dc-badge" :class="`tone-${modeInfo.tone}`">{{ modeInfo.label }}</span>
        <a-input
          v-model:value="taskName"
          :bordered="false"
          class="inline-title-input"
          placeholder="输入任务名称..."
          @change="dirty = true"
        />
        <span v-if="dirty" class="dirty-dot" title="存在未保存改动">● 未保存</span>
        <span v-if="mode === 'realtime'" class="glow-pill" :class="rtStatus === 'RUNNING' ? 'ok' : 'muted'">
          <span class="dot" />
          {{ rtStatus === 'RUNNING' ? '运行中' : rtStatus === 'STOPPING' ? '停止中' : rtStatus === 'STOPPED' ? '已停止' : '状态待核实' }}
        </span>
      </div>

      <div class="topbar-group">
        <!-- 离线批主动作 -->
        <template v-if="mode === 'etl'">
          <a-select
            v-model:value="engineMode"
            size="small"
            style="width: 138px"
            aria-label="执行引擎"
            :disabled="running"
            @change="dirty = true"
          >
            <a-select-option value="AUTO">自动路由</a-select-option>
            <a-select-option value="FLINK">Flink 批引擎</a-select-option>
            <a-select-option value="LOCAL">本地轻量引擎</a-select-option>
          </a-select>
          <a-button size="small" @click="runEtlPreview" :loading="running">
            <template #icon><EyeOutlined /></template>
            预运行
          </a-button>
          <a-button
            v-if="aiStore.capabilities.enabled && aiStore.capabilities.features.etlDraft"
            size="small"
            class="ai-draft-trigger-btn"
            @click="openEtlAiDraft"
          >
            AI 草稿
          </a-button>
          <a-button
            v-if="aiStore.capabilities.enabled && aiStore.capabilities.features.etlDraft && aiStore.etlCanvas.lastUndoUnit"
            size="small"
            class="ai-undo-trigger-btn"
            @click="triggerUndoEtlAi"
          >
            撤销 AI 修改
          </a-button>
          <a-button size="small" type="primary" ghost @click="runEtlFull" :loading="running">
            <template #icon><PlayCircleOutlined /></template>
            立即运行
          </a-button>
          <a-tooltip title="定时调度配置">
            <a-button size="small" aria-label="定时调度配置" @click="scheduleOpen = true">
              <template #icon><ClockCircleOutlined /></template>
            </a-button>
          </a-tooltip>
        </template>

        <!-- 实时流主动作 -->
        <template v-else-if="mode === 'realtime'">
          <a-button size="small" @click="openRtTest">
            <template #icon><ExperimentOutlined /></template>
            试跑调试
          </a-button>
          <a-button v-if="rtStatus === 'STOPPED'" size="small" type="primary" ghost @click="startRtJob" :loading="running">
            <template #icon><PlayCircleOutlined /></template>
            启动
          </a-button>
          <a-button v-else-if="rtStatus === 'RUNNING' && rtExecutionId" size="small" danger @click="stopRtJob" :loading="running">
            <template #icon><PauseCircleOutlined /></template>
            停止
          </a-button>
        </template>

        <!-- 爬虫主动作 -->
        <template v-else>
          <a-button size="small" @click="debugSpider" :loading="running">
            <template #icon><BugOutlined /></template>
            调试
          </a-button>
          <a-button size="small" type="primary" ghost @click="runSpider" :loading="running">
            <template #icon><PlayCircleOutlined /></template>
            运行
          </a-button>
          <a-tooltip title="定时调度配置">
            <a-button size="small" aria-label="定时调度配置" @click="scheduleOpen = true">
              <template #icon><ClockCircleOutlined /></template>
            </a-button>
          </a-tooltip>
        </template>

        <span class="topbar-divider" aria-hidden="true" />

        <a-button size="small" type="primary" @click="saveTask" :loading="saving">
          <template #icon><SaveOutlined /></template>
          保存
        </a-button>
      </div>
    </div>

    <!-- ==================== Vue Flow 纯净主画布舞台 ==================== -->
    <div
      ref="stageRef"
      class="canvas-stage"
      :class="{ 'inspector-open': !aiStore.sidebarOpen && (selectedNode || selectedEdge) }"
      @dragover.prevent
      @drop="onCanvasDrop"
    >
      <VueFlow
        v-model:nodes="vfNodes"
        v-model:edges="vfEdges"
        :default-viewport="{ x: 0, y: 0, zoom: 0.95 }"
        :min-zoom="0.35"
        :max-zoom="2"
        :delete-key-code="null"
        fit-view-on-init
        @node-click="onNodeClick"
        @edge-click="onEdgeClick"
        @pane-click="onPaneClick"
        @node-drag-stop="dirty = true"
        @pane-context-menu="onPaneContextMenu"
        @node-context-menu="onNodeContextMenu"
      >
        <Background variant="dots" :gap="18" :size="1.15" pattern-color="#2c2e38" />

        <template #node-pipeline="nodeProps">
          <PipelineNode v-bind="nodeProps" />
        </template>

        <template #edge-pipeline="edgeProps">
          <PipelineEdge v-bind="edgeProps" />
        </template>

        <MiniMap
          v-if="minimapOpen && !drawerOpen"
          position="bottom-right"
          :node-color="minimapNodeColor"
          mask-color="rgba(15, 16, 18, 0.72)"
          pannable
          zoomable
          class="pf-minimap"
        />
      </VueFlow>

      <!-- 轻提示浮标 -->
      <transition name="fade-slide-up">
        <div v-if="canvasNotice" class="canvas-notice">{{ canvasNotice }}</div>
      </transition>

      <!-- 左侧居中竖向悬浮图标轨（对齐 ontology_v1-master 经典三区布局） -->
      <div class="canvas-rail" role="toolbar" aria-label="画布工具栏">
        <a-tooltip :title="paletteOpen ? '收起算子库' : '添加节点 (支持拖拽 / 续接 / 连线插点)'" placement="right">
          <button
            type="button"
            class="rail-btn"
            :class="{ active: paletteOpen }"
            :aria-label="paletteOpen ? '收起算子库' : '打开算子库'"
            @click="toggleRootPalette"
          >
            <PlusOutlined v-if="!paletteOpen" />
            <CloseOutlined v-else />
          </button>
        </a-tooltip>

        <div class="rail-divider" />

        <a-tooltip title="Dagre 自动布局" placement="right">
          <button type="button" class="rail-btn" aria-label="自动布局" @click="autoLayout"><PartitionOutlined /></button>
        </a-tooltip>
        <a-tooltip title="居中适配画布" placement="right">
          <button type="button" class="rail-btn" aria-label="居中适配画布" @click="fitCanvas"><CompressOutlined /></button>
        </a-tooltip>
        <a-tooltip :title="minimapOpen ? '隐藏缩略图' : '显示缩略图'" placement="right">
          <button
            type="button"
            class="rail-btn"
            :class="{ active: minimapOpen }"
            :aria-label="minimapOpen ? '隐藏缩略图' : '显示缩略图'"
            @click="minimapOpen = !minimapOpen"
          >
            <CompassOutlined />
          </button>
        </a-tooltip>

        <div class="rail-divider" />

        <a-tooltip v-if="mode !== 'spider'" title="参数与拓扑检查" placement="right">
          <a-badge :count="validationErrors.length" :offset="[-4, 4]" size="small">
            <button
              type="button"
              class="rail-btn"
              :class="{ active: drawerOpen && drawerTab === 'validate' }"
              aria-label="参数与拓扑检查"
              @click="runValidate"
            >
              <CheckCircleOutlined />
            </button>
          </a-badge>
        </a-tooltip>

        <a-tooltip :title="mode === 'spider' ? '提取结果预览' : '节点数据预览'" placement="right">
          <button
            type="button"
            class="rail-btn"
            :class="{ active: drawerOpen && drawerTab === 'preview' }"
            :aria-label="mode === 'spider' ? '提取结果预览' : '节点数据预览'"
            @click="toggleDrawer('preview')"
          >
            <TableOutlined />
          </button>
        </a-tooltip>

        <a-tooltip :title="mode === 'realtime' ? '实时监控与日志流' : '运行实例与日志'" placement="right">
          <a-badge :dot="mode === 'realtime' && rtStatus === 'RUNNING'" :offset="[-4, 4]">
            <button
              type="button"
              class="rail-btn"
              :class="{ active: drawerOpen && drawerTab === 'logs' }"
              :aria-label="mode === 'realtime' ? '实时监控与日志流' : '运行实例与日志'"
              @click="toggleDrawer('logs')"
            >
              <CodeOutlined />
            </button>
          </a-badge>
        </a-tooltip>
      </div>

      <!-- 左下角独立缩放胶囊（对齐 ontology_v1-master） -->
      <div class="canvas-zoom" :style="{ bottom: drawerOpen ? (drawerHeight + 14) + 'px' : '14px' }">
        <a-tooltip title="缩小"><button type="button" aria-label="缩小画布" @click="zoomOut()"><MinusOutlined /></button></a-tooltip>
        <button type="button" class="zoom-value tabular-num" title="重置 100%" aria-label="重置缩放为 100%" @click="resetZoom">{{ zoomPercent }}%</button>
        <a-tooltip title="放大"><button type="button" aria-label="放大画布" @click="zoomIn()"><PlusOutlined /></button></a-tooltip>
      </div>

      <!-- 左侧 / 锚定浮层算子库卡片 -->
      <transition name="fade-slide-left">
        <div v-if="paletteOpen" class="float-palette" :style="paletteStyle">
          <div class="float-header">
            <div style="display: flex; align-items: center; gap: 6px; min-width: 0">
              <span class="float-title">{{ paletteHeading }}</span>
            </div>
            <a-space :size="2">
              <a-tooltip :title="palettePinned ? '取消钉住（添加后自动收起）' : '钉住面板（连续添加节点）'">
                <a-button
                  type="text"
                  size="small"
                  :aria-label="palettePinned ? '取消钉住算子库' : '钉住算子库'"
                  :style="{ color: palettePinned ? 'var(--color-secondary)' : 'var(--text-muted)' }"
                  @click="palettePinned = !palettePinned"
                >
                  <template #icon><PushpinOutlined /></template>
                </a-button>
              </a-tooltip>
              <a-button type="text" size="small" aria-label="关闭算子库" @click="closePalette">
                <template #icon><CloseOutlined /></template>
              </a-button>
            </a-space>
          </div>

          <div style="padding: 8px 10px; border-bottom: 1px solid var(--border-hairline)">
            <a-input-search v-model:value="opKeyword" placeholder="搜索节点或算子..." size="small" allowClear />
          </div>

          <div class="palette-body">
            <!-- ETL / Realtime 分组算子 -->
            <template v-if="mode !== 'spider'">
              <p v-if="opKeyword.trim() && !filteredOperatorGroups.length" class="palette-empty" role="status">未找到匹配的算子，请换个名称搜索。</p>
              <a-collapse v-model:activeKey="activeCats" ghost size="small">
                <a-collapse-panel
                  v-for="grp in filteredOperatorGroups"
                  :key="grp.category"
                  :header="`${grp.label} (${grp.operators.length})`"
                >
                  <div class="op-list">
                    <div
                      v-for="op in grp.operators"
                      :key="op.operatorKey"
                      class="op-item"
                      role="button"
                      tabindex="0"
                      @keydown.enter.prevent="pickOpFromPalette(op)"
                      @keydown.space.prevent="pickOpFromPalette(op)"
                      draggable="true"
                      @dragstart="onDragStart($event, op)"
                      @click="pickOpFromPalette(op)"
                      :title="op.description"
                    >
                      <span class="op-dot" :style="{ background: catColor(op.category) }" />
                      <span class="op-name">{{ op.name }}</span>
                      <PlusOutlined style="font-size: 10px; color: var(--text-muted)" />
                    </div>
                  </div>
                </a-collapse-panel>
              </a-collapse>
            </template>

            <!-- Spider 9 类流程节点 -->
            <template v-else>
              <div class="op-list" style="padding: 8px 10px">
                <div
                  v-for="nt in filteredSpiderNodes"
                  :key="nt.type"
                  class="op-item"
                  draggable="true"
                  @dragstart="onDragStart($event, nt)"
                  @click="pickOpFromPalette(nt)"
                >
                  <span class="op-dot" :style="{ background: nt.color }" />
                  <span class="op-name">{{ nt.label }}</span>
                  <PlusOutlined style="font-size: 10px; color: var(--text-muted)" />
                </div>
              </div>
            </template>
          </div>
        </div>
      </transition>

      <!-- 画布 / 节点右键快捷菜单 -->
      <div
        v-if="contextMenu"
        class="pf-context-menu"
        :style="{ left: contextMenu.x + 'px', top: contextMenu.y + 'px' }"
        @click.stop
      >
        <template v-if="contextMenu.nodeId">
          <button type="button" class="ctx-item" @click="openPaletteAfterNode(contextMenu.nodeId!)">
            <PlusOutlined /> 在下游续接节点
          </button>
          <button type="button" class="ctx-item" @click="duplicateNode(contextMenu.nodeId!); contextMenu = null">
            <CopyOutlined /> 复制节点 (Ctrl+D)
          </button>
          <div class="ctx-sep" />
          <button type="button" class="ctx-item danger" @click="removeNode(contextMenu.nodeId!); contextMenu = null">
            <DeleteOutlined /> 删除节点
          </button>
        </template>
        <template v-else>
          <button type="button" class="ctx-item" @click="openPaletteAtContext">
            <PlusOutlined /> 在此处添加节点
          </button>
          <button v-if="clipboard" type="button" class="ctx-item" @click="pasteClipboard">
            <CopyOutlined /> 粘贴节点 (Ctrl+V)
          </button>
          <div class="ctx-sep" />
          <button type="button" class="ctx-item" @click="autoLayout(); contextMenu = null">
            <PartitionOutlined /> Dagre 自动整理布局
          </button>
          <button type="button" class="ctx-item" @click="fitCanvas(); contextMenu = null">
            <CompressOutlined /> 居中适配画布
          </button>
        </template>
      </div>

      <!-- 右侧浮层节点/连线属性抽屉（默认隐藏，点击元素滑出） -->
      <Teleport defer to="#canvas-inspector-slot" :disabled="!aiStore.sidebarOpen">
      <transition name="fade-slide-right">
        <aside v-if="selectedNode || selectedEdge" class="float-inspector" :class="{ docked: aiStore.sidebarOpen }" aria-label="节点与连线属性" @keydown="onInspectorKeyDown">
          <header class="inspector-header">
            <span class="inspector-heading"><SlidersOutlined aria-hidden="true" />{{ selectedEdge ? '连线条件配置' : '节点属性' }}</span>
            <div class="inspector-actions">
              <a-popconfirm title="删除选中项？" description="关联的连线也会一并移除。" ok-text="删除" cancel-text="取消" @confirm="deleteSelected">
                <a-button type="text" danger aria-label="删除选中项"><template #icon><DeleteOutlined /></template></a-button>
              </a-popconfirm>
              <a-button type="text" aria-label="关闭属性面板" @click="clearSelection"><template #icon><CloseOutlined /></template></a-button>
            </div>
          </header>

          <div :key="selectedNode?.id || selectedEdge?.id" class="inspector-body">
            <section class="inspector-overview">
              <div class="inspector-node-kind">
                <span class="inspector-node-icon"><component :is="inspectorIcon" aria-hidden="true" /></span>
                <div><span class="inspector-category">{{ inspectorCategory }}</span><h2>{{ inspectorTitle }}</h2></div>
              </div>
              <p class="inspector-description">{{ inspectorDescription }}</p>
              <div v-if="mode === 'etl' && selectedOpDef?.supportedEngines?.length" class="operator-engines">
                <span>通用引擎</span>
                <strong>{{ selectedOpDef.supportedEngines.join(' / ') }}</strong>
                <span v-if="selectedOpDef.operatorKey === 'spatial_join'">本地可采样预览</span>
                <span v-else-if="!selectedOpDef.supportsPreview" class="formal-only">仅正式运行</span>
              </div>
              <div v-if="selectedNode" class="inspector-ports">
                <span><span class="port-dot" aria-hidden="true" />上游 <b>{{ nodeConnections.upstream.length }}</b></span>
                <span><span class="port-dot output" aria-hidden="true" />下游 <b>{{ nodeConnections.downstream.length }}</b></span>
                <span v-if="selectedNode.data.hasValidationError" class="inspector-error-status"><ExclamationCircleOutlined aria-hidden="true" />配置待检查</span>
              </div>
            </section>

            <div v-if="mode === 'realtime' && selectedStreamStats" class="stream-inspection tabular-num">
              <b>{{ selectedStreamStats.scope }}</b>
              <span>输入 {{ selectedStreamStats.inRows }}</span><span>输出 {{ selectedStreamStats.outRows }}</span>
              <span>异常 {{ selectedStreamStats.errorCount }}</span>
              <p v-if="selectedStreamStats.error">最近错误 · {{ selectedStreamStats.error }}</p>
            </div>
            <section v-if="selectedNode" class="parameter-section node-basics">
              <div class="parameter-section-heading"><span>基本信息</span><span class="parameter-optional">画布显示名称</span></div>
              <a-form layout="vertical">
                <a-form-item label="节点名称" :html-for="`node-name-${selectedNode.id}`">
                  <a-input :id="`node-name-${selectedNode.id}`" v-model:value="selectedNode.data.label" placeholder="为节点设置易于识别的名称" @change="dirty = true" />
                </a-form-item>
              </a-form>
            </section>

            <!-- ETL 与实时流共用元数据驱动的参数编辑器 -->
            <NodeParameterFields
              v-if="selectedNode && mode !== 'spider'"
              :key="selectedNode.id"
              :node="selectedNode"
              :definition="selectedOpDef"
              :field-errors="validationErrors.filter(e => e.nodeId === selectedNode?.id)"
              :datasources="datasources"
              :files="fileResources"
              :resources="registeredResources"
              @change="dirty = true"
              @stream-select="onStreamDsSelect"
            />

            <!-- ========== Spider 节点专属表单 ========== -->
            <template v-else-if="selectedNode && mode === 'spider'">
              <a-form :key="selectedNode.id" :model="selectedNode.data.params" name="spider-params" layout="vertical" class="spider-parameter-form">
                <div class="parameter-section-heading"><span>{{ spiderSectionTitle }}</span><span v-if="selectedNode.data.type === 'CRAWL'" class="parameter-optional">请求与提取分开配置</span></div>
                <a-tabs v-if="selectedNode.data.type === 'CRAWL'" :key="selectedNode.id" size="small" class="spider-config-tabs">
                  <a-tab-pane key="req" tab="请求">
                    <SpiderCrawlRequestPanel
                      :node-id="selectedNode.id"
                      :params="selectedNode.data.params"
                      :default-user-agent="DEFAULT_SPIDER_USER_AGENT"
                      @change="dirty = true"
                    />
                  </a-tab-pane>
                  <a-tab-pane key="ext" tab="提取">
                    <div v-if="!selectedNode.data.params.extractors?.length" class="parameter-empty">
                      <AimOutlined aria-hidden="true" /><strong>还没有提取规则</strong><p>添加规则，将响应中的内容保存为后续节点可用的变量。</p>
                    </div>
                    <section v-for="(ext, idx) in selectedNode.data.params.extractors || []" :key="`${selectedNode.id}-${idx}`" class="extractor-rule">
                      <div class="extractor-heading"><strong>提取规则 {{ Number(idx) + 1 }}</strong><a-button type="text" danger :aria-label="`删除提取规则 ${Number(idx) + 1}`" @click="selectedNode.data.params.extractors.splice(idx, 1); dirty = true"><template #icon><DeleteOutlined /></template></a-button></div>
                      <div class="parameter-two-columns">
                        <a-form-item label="保存为变量" :html-for="`extractor-name-${idx}`"><a-input :id="`extractor-name-${idx}`" v-model:value="ext.name" placeholder="如 titles" @change="dirty = true" /></a-form-item>
                        <a-form-item label="提取方式" :html-for="`extractor-mode-${idx}`">
                          <a-select :default-open="false" :id="`extractor-mode-${idx}`" v-model:value="ext.mode" @change="dirty = true">
                            <a-select-option value="CSS">CSS 选择器</a-select-option><a-select-option value="XPATH">XPath</a-select-option><a-select-option value="TABLE">表格逻辑列</a-select-option><a-select-option value="JSONPATH">JSONPath</a-select-option><a-select-option value="REGEX">正则表达式</a-select-option>
                          </a-select>
                        </a-form-item>
                      </div>
                      <a-form-item label="提取表达式" :html-for="`extractor-expr-${idx}`"><a-textarea :id="`extractor-expr-${idx}`" v-model:value="ext.expr" :auto-size="{ minRows: 2, maxRows: 6 }" :placeholder="extractorPlaceholder(ext.mode)" class="parameter-code" spellcheck="false" @change="dirty = true" /></a-form-item>
                      <a-checkbox v-model:checked="ext.multiple" @change="dirty = true">提取全部匹配结果为列表</a-checkbox>
                    </section>
                    <a-button type="dashed" block class="add-extractor-button" @click="addSpiderExtractor"><template #icon><PlusOutlined /></template>添加提取规则</a-button>
                  </a-tab-pane>
                  <a-tab-pane key="opt" tab="高级设置">
                    <a-form-item label="代理地址 (可选)" name="proxy">
                      <a-input v-model:value="selectedNode.data.params.proxy" placeholder="http://127.0.0.1:7890" @change="dirty = true" />
                    </a-form-item>
                    <a-row :gutter="8">
                      <a-col :span="12"><a-form-item label="请求间隔（毫秒）" name="delayMs"><a-input-number v-model:value="selectedNode.data.params.delayMs" :min="0" style="width:100%" @change="dirty = true" /></a-form-item></a-col>
                      <a-col :span="12"><a-form-item label="请求超时（秒）" name="timeoutSec"><a-input-number v-model:value="selectedNode.data.params.timeoutSec" :min="1" style="width:100%" @change="dirty = true" /></a-form-item></a-col>
                    </a-row>
                    <a-form-item label="自动重试次数" name="retries"><a-input-number v-model:value="selectedNode.data.params.retries" :min="0" :precision="0" style="width:100%" @change="dirty = true" /></a-form-item>
                    <a-space direction="vertical">
                      <a-checkbox v-model:checked="selectedNode.data.params.dedupUrl" @change="dirty = true">URL 自动去重</a-checkbox>
                      <a-checkbox v-model:checked="selectedNode.data.params.verifyTls" @change="dirty = true">TLS 证书验证</a-checkbox>
                    </a-space>
                  </a-tab-pane>
                </a-tabs>

                <template v-else-if="selectedNode.data.type === 'LOOP'">
                  <a-form-item label="循环模式" name="mode">
                    <a-select :default-open="false" v-model:value="selectedNode.data.params.mode" @change="dirty = true">
                      <a-select-option value="RANGE">数字区间 (RANGE)</a-select-option>
                      <a-select-option value="LIST">列表遍历 (LIST)</a-select-option>
                    </a-select>
                  </a-form-item>
                  <a-form-item label="迭代变量名" name="varName"><a-input v-model:value="selectedNode.data.params.varName" @change="dirty = true" /></a-form-item>
                  <template v-if="selectedNode.data.params.mode !== 'LIST'">
                    <a-row :gutter="8">
                      <a-col :span="12"><a-form-item label="起始" name="start"><a-input-number v-model:value="selectedNode.data.params.start" style="width:100%" @change="dirty = true" /></a-form-item></a-col>
                      <a-col :span="12"><a-form-item label="结束" name="end"><a-input-number v-model:value="selectedNode.data.params.end" style="width:100%" @change="dirty = true" /></a-form-item></a-col>
                    </a-row>
                  </template>
                  <a-form-item v-else label="待遍历列表变量" name="listVar"><a-input v-model:value="selectedNode.data.params.listVar" @change="dirty = true" /></a-form-item>
                </template>

                <template v-else-if="selectedNode.data.type === 'SQL'">
                  <a-form-item label="目标数据源" name="datasourceId">
                    <a-select :default-open="false" v-model:value="selectedNode.data.params.datasourceId" @change="dirty = true">
                      <a-select-option v-for="ds in dbDatasources" :key="ds.id" :value="ds.id">{{ ds.name }}</a-select-option>
                    </a-select>
                  </a-form-item>
                  <a-form-item label="批量遍历变量(可选)" name="iterateVar"><a-input v-model:value="selectedNode.data.params.iterateVar" placeholder="如 titles，SQL 中可用 {{item}}" @change="dirty = true" /></a-form-item>
                  <a-form-item label="SQL 语句" name="sql"><a-textarea v-model:value="selectedNode.data.params.sql" :auto-size="{ minRows: 7, maxRows: 18 }" class="parameter-code" spellcheck="false" @change="dirty = true" /></a-form-item>
                  <a-form-item label="查询结果变量" name="resultVar" :extra="sqlResultHint">
                    <a-input v-model:value="selectedNode.data.params.resultVar" placeholder="例如 rows" allow-clear @change="dirty = true" />
                  </a-form-item>
                </template>

                <template v-else-if="selectedNode.data.type === 'OSS_OUTPUT'">
                  <a-form-item label="操作类型" name="action">
                    <a-select :default-open="false" v-model:value="selectedNode.data.params.action" @change="dirty = true">
                      <a-select-option value="UPLOAD">上传文件</a-select-option>
                      <a-select-option value="DELETE">删除文件</a-select-option>
                    </a-select>
                  </a-form-item>
                  <a-form-item label="存储桶" name="bucket" extra="填写目标对象存储中已有的存储桶名称。"><a-input v-model:value="selectedNode.data.params.bucket" placeholder="datacollect-files" @change="dirty = true" /></a-form-item>
                  <a-form-item label="对象路径 (Object Key)" name="objectKey"><a-input v-model:value="selectedNode.data.params.objectKey" placeholder="spider/page_{{page}}.html" @change="dirty = true" /></a-form-item>
                  <template v-if="selectedNode.data.params.action !== 'DELETE'">
                    <a-form-item label="上传内容" name="contentMode" :extra="rawUpload
                      ? '原样保存最近一次 HTTP 请求的响应正文，适用于图片、压缩包等附件。'
                      : '将模板中的变量替换后，以 UTF-8 文本上传。'">
                      <a-radio-group :value="rawUpload ? 'RAW' : 'TEMPLATE'" aria-label="上传内容" button-style="solid"
                        @change="selectedNode.data.params.contentMode = $event.target.value; dirty = true">
                        <a-radio-button value="TEMPLATE">文本模板</a-radio-button>
                        <a-radio-button value="RAW">原始响应</a-radio-button>
                      </a-radio-group>
                    </a-form-item>
                    <a-form-item v-if="!rawUpload" label="内容模板" name="content">
                      <a-textarea v-model:value="selectedNode.data.params.content" :rows="3" placeholder="{{last_response}}" @change="dirty = true" />
                    </a-form-item>
                  </template>
                </template>

                <template v-else-if="selectedNode.data.type === 'SUB_FLOW'">
                  <a-form-item label="引用子流程" name="subFlowId">
                    <a-select :default-open="false" v-model:value="selectedNode.data.params.subFlowId" @change="dirty = true">
                      <a-select-option v-for="f in spiderFlowList" :key="f.id" :value="f.id">{{ f.name }}</a-select-option>
                    </a-select>
                  </a-form-item>
                </template>

                <template v-else-if="selectedNode.data.type === 'VARIABLE'">
                  <a-form-item label="变量定义（JSON 对象）" html-for="spider-variable-json" :validate-status="variableJsonError ? 'error' : undefined" :help="variableJsonError || '使用键值对定义变量，后续请求和 SQL 可引用这些变量。'">
                    <a-textarea id="spider-variable-json" v-model:value="varJsonStr" :auto-size="{ minRows: 8, maxRows: 18 }" class="parameter-code" spellcheck="false" :aria-invalid="Boolean(variableJsonError)" aria-describedby="variable-json-feedback" @change="applyVarJson" />
                    <span id="variable-json-feedback" class="sr-only" aria-live="polite">{{ variableJsonError }}</span>
                  </a-form-item>
                </template>
                <template v-else-if="selectedNode.data.type === 'OUTPUT'">
                  <a-form-item label="输出变量" name="fields" extra="多个变量用英文逗号分隔；留空时输出全部变量（不含原始响应）。">
                    <a-input v-model:value="selectedNode.data.params.fields" placeholder="如 titles, links, page" @change="dirty = true" />
                  </a-form-item>
                </template>
                <div v-else class="parameter-empty"><CheckCircleOutlined aria-hidden="true" /><strong>此节点无需额外参数</strong><p>{{ selectedNode.data.type === 'START' ? '连接下游节点，作为爬虫流程的执行入口。' : '连接上游节点，结束当前流程。' }}</p></div>
              </a-form>
            </template>

            <!-- ========== Spider 连线条件配置 ========== -->
            <template v-else-if="selectedEdge">
              <a-form :model="selectedEdge.data" name="edge-params" layout="vertical">
                <a-form-item label="循环分支" name="branch" extra="仅用于循环节点的出边，其他连线可留空。">
                  <a-select :default-open="false" v-model:value="selectedEdge.data.branch" allowClear @change="onEdgeBranchChange">
                    <a-select-option value="BODY">BODY (循环体)</a-select-option>
                    <a-select-option value="DONE">DONE (循环结束)</a-select-option>
                  </a-select>
                </a-form-item>
                <a-form-item label="条件流转表达式（可选）" name="condition" extra="留空时直接流转；填写表达式时，仅在条件满足后执行。">
                  <a-input v-model:value="selectedEdge.data.condition" placeholder="{{len(titles) > 0}}" @change="dirty = true" />
                </a-form-item>
              </a-form>
            </template>
            <details v-if="selectedNode" class="node-connections">
              <summary>连接关系 <span class="parameter-count">{{ nodeConnections.upstream.length + nodeConnections.downstream.length }} 条</span></summary>
              <div v-for="direction in (['upstream', 'downstream'] as const)" :key="direction" class="connection-group">
                <h3>{{ direction === 'upstream' ? '上游输入' : '下游输出' }}</h3>
                <p v-if="!nodeConnections[direction].length">{{ direction === 'upstream' ? '暂无上游连接' : '暂无下游连接' }}</p>
                <button v-for="(connection, index) in nodeConnections[direction]" :key="connection.edgeId" type="button" class="connection-node" @click="focusNode(connection.id)">
                  <span><b v-if="mode === 'etl' && direction === 'upstream' && selectedOpDef?.inPorts === 2 && index < 2" class="input-side">{{ index === 0 ? '左输入' : '右输入' }}</b>{{ connection.label }}</span><span v-if="connection.branch" class="connection-branch">{{ connection.branch }}</span><RightOutlined aria-hidden="true" />
                </button>
              </div>
            </details>
          </div>
          <footer class="inspector-footer">
            <span class="inspector-save-status" role="status"><span :class="{ pending: dirty }" aria-hidden="true" />{{ dirty ? '有改动待保存' : '画布已保存' }}</span>
            <a-button type="primary" :loading="saving" @click="saveTask"><template #icon><SaveOutlined /></template>保存画布</a-button>
          </footer>
        </aside>
      </transition>
      </Teleport>

      <!-- 底部按需滑出观测抽屉（默认收起） -->
      <transition name="fade-slide-up">
        <div v-if="drawerOpen" class="float-bottom-drawer" :style="{ height: drawerHeight + 'px' }">
          <div class="drawer-bar">
            <a-space :size="12">
              <a-segmented
                v-model:value="drawerTab"
                size="small"
                :options="drawerTabOptions"
              />
            </a-space>
            <a-space :size="4">
              <a-tooltip :title="drawerHeight > 260 ? '恢复默认高度' : '展开更高视图'">
                <a-button
                  type="text"
                  size="small"
                  :aria-label="drawerHeight > 260 ? '恢复默认高度' : '展开更高视图'"
                  @click="drawerHeight = drawerHeight > 260 ? 240 : 380"
                >
                  <template #icon><FullscreenOutlined v-if="drawerHeight <= 260" /><FullscreenExitOutlined v-else /></template>
                </a-button>
              </a-tooltip>
              <a-tooltip title="收起面板">
                <a-button type="text" size="small" aria-label="收起观测面板" @click="drawerOpen = false">
                  <template #icon><DownOutlined /></template>
                </a-button>
              </a-tooltip>
            </a-space>
          </div>

          <div class="drawer-content">
            <div v-if="routeReason && drawerTab === 'validate'" class="route-summary" role="status">
              <strong v-if="effectiveEngine">{{ engineMode === 'AUTO' ? '自动选择' : '指定引擎' }} · {{ effectiveEngine }}</strong>
              <strong v-else>引擎不兼容</strong>
              <span>{{ routeReason }}</span>
              <span v-if="blueGreenContext && Object.keys(blueGreenContext).length">
                已保留蓝绿配置{{ blueGreenContext.esAlias ? '，发布别名 ' + blueGreenContext.esAlias : '' }}
              </span>
              <span v-if="validationPassed" :class="{ 'formal-only': previewErrors.length }">
                {{ previewErrors.length ? '可正式运行 · 无法预运行' : '可正式运行 · 可本地预运行' }}
              </span>
            </div>
            <!-- Tab: 节点数据预览 -->
            <template v-if="drawerTab === 'preview'">
              <template v-if="mode !== 'spider'">
                <div v-if="etlFeedback" class="run-feedback" :class="etlFeedback.level" role="status">{{ etlFeedback.text }}</div>
                <div v-if="activePreviewNode">
                  <div class="node-counts tabular-num" role="status" aria-atomic="true">
                    <b>{{ activePreviewNode.nodeLabel }}</b>
                    <template v-if="nodeMetrics.leftRows != null">
                      <strong>{{ nodeMetrics.joinType }}{{ nodeMetrics.oneToOne ? ' 一对一' : '' }}</strong>
                      <span>左侧采样 {{ nodeMetrics.leftRows }} 行，右侧采样 {{ nodeMetrics.rightRows }} 行（每侧最多 {{ nodeMetrics.sampleLimit }} 行）</span>
                      <span>输出 {{ activePreviewNode.outRows }} 行</span>
                    </template>
                    <template v-else-if="nodeMetrics.score != null">
                      <span>评分 <strong :class="{ 'gate-alert': !nodeMetrics.passed }">{{ nodeMetrics.score.toFixed(2) }}</strong> / 阈值 {{ nodeMetrics.threshold }}</span>
                      <span :class="{ 'gate-alert': !nodeMetrics.passed }">{{ gateOutcome }}</span>
                      <span v-if="nodeMetrics.critical">严重规则未通过</span>
                      <span>放行 {{ activePreviewNode.outRows.toLocaleString() }} 行</span>
                      <span>隔离 {{ nodeMetrics.quarantined.toLocaleString() }} 行</span>
                    </template>
                    <template v-else>
                      <span>输入 {{ activePreviewNode.inRows?.toLocaleString() }} 行</span>
                      <span>输出 {{ activePreviewNode.outRows?.toLocaleString() }} 行</span>
                    </template>
                    <span>{{ activePreviewNode.durationMs }} ms</span>
                  </div>
                  <div v-if="activePreviewNode.error && !etlFeedback?.nodeId" class="preview-error-strip">
                    <ExclamationCircleOutlined />
                    <span>错误：{{ activePreviewNode.error }}</span>
                  </div>
                  <p v-if="mode === 'realtime' && !activePreviewNode.outRows && !activePreviewNode.error" class="stream-empty">
                    {{ activePreviewNode.status === 'SKIPPED' ? '本次试跑没有记录到达该节点。' : '该节点未输出记录，请核对样例和处理条件。' }}
                  </p>
                  <a-table
                    v-else-if="!activePreviewNode.error || activePreviewNode.outRows"
                    :dataSource="activePreviewNode.previewRows"
                    :columns="previewColumns"
                    size="small"
                    :pagination="false"
                    :scroll="{ x: 'max-content', y: drawerHeight - 105 }"
                  />
                </div>
                <a-empty
                  v-else-if="!etlFeedback"
                  :description="mode === 'etl' ? '点击顶部「预运行」后，选中画布任意节点查看数据输出' : '点击顶部「试跑调试」执行本地试跑后，选中画布任意节点查看该步数据变化'"
                  :imageStyle="{ height: '38px' }"
                  style="margin-top: 24px"
                />
              </template>
              <template v-else>
                <pre v-if="spiderOutputs.length" class="json-preview-box">{{ JSON.stringify(spiderOutputs, null, 2) }}</pre>
                <a-empty v-else description="点击顶部「调试」或「运行」查看爬虫提取结果" :imageStyle="{ height: '38px' }" style="margin-top: 24px" />
              </template>
            </template>

            <!-- Tab: 参数检查 -->
            <template v-else-if="drawerTab === 'validate'">
              <a-alert v-if="validationPassed && !routeReason" type="success" show-icon message="参数与 DAG 拓扑检查全部通过！" />
              <div v-else-if="validationErrors.length || previewErrors.length" class="validation-list">
                <button
                  v-for="(item, idx) in validationErrors.length ? validationErrors : previewErrors"
                  :key="idx"
                  type="button"
                  class="validation-item"
                  :disabled="!item.nodeId"
                  :class="{ 'preview-only': validationPassed }"
                  @click="focusNode(item.nodeId)"
                >
                  <span class="dc-badge" :class="validationPassed ? 'tone-amber' : 'tone-rose'">{{ item.nodeLabel || '图结构' }}</span>
                  <span class="validation-msg">{{ item.message }}</span>
                  <RightOutlined v-if="item.nodeId" class="validation-arrow" aria-hidden="true" />
                </button>
              </div>
              <a-empty v-else-if="!validationPassed" description="点击左侧校验图标执行参数与环路检查" :imageStyle="{ height: '38px' }" style="margin-top: 24px" />
            </template>

            <!-- Tab: 运行日志 / 实时监控 -->
            <template v-else-if="drawerTab === 'logs'">
              <template v-if="mode === 'realtime'">
                <div class="rt-monitor-layout">
                  <div class="rt-monitor-side">
                    <div class="rt-metrics-grid">
                      <div class="rt-metric-card">
                        <span class="rt-metric-label">接入</span>
                        <span class="rt-metric-val tabular-num">{{ rtMetrics.inCount || 0 }}</span>
                      </div>
                      <div class="rt-metric-card">
                        <span class="rt-metric-label">输出</span>
                        <span class="rt-metric-val ok tabular-num">{{ rtMetrics.outCount || 0 }}</span>
                      </div>
                      <div class="rt-metric-card">
                        <span class="rt-metric-label">异常</span>
                        <span class="rt-metric-val err tabular-num">{{ rtMetrics.errCount || 0 }}</span>
                      </div>
                    </div>
                    <div class="rt-last-msg mono-text tabular-num">
                      最近消息：{{ rtMetrics.lastMessageAt ? rtMetrics.lastMessageAt.slice(0, 19).replace('T', ' ') : '—' }}
                    </div>
                  </div>
                  <div class="terminal-log-box">
                    <div v-for="(line, idx) in rtMetrics.recentLogs || []" :key="idx">{{ line }}</div>
                    <div v-if="!(rtMetrics.recentLogs || []).length" style="color: var(--color-faint)">等待实时消息流入...</div>
                  </div>
                </div>
              </template>

              <template v-else>
                <div v-if="mode === 'spider' && spiderLogs.length" style="margin-bottom: 10px">
                  <div class="terminal-log-box" style="max-height: 110px">
                    <div v-for="(lg, idx) in spiderLogs" :key="idx" :style="{ color: lg.status === 'FAILED' ? '#f87171' : '#86efac' }">
                      [{{ lg.operatorKey }}] {{ lg.nodeName }} -> {{ lg.log }} ({{ lg.durationMs }}ms)
                    </div>
                  </div>
                </div>
                <div style="margin-bottom: 6px; display: flex; justify-content: space-between; align-items: center">
                  <a-button size="small" @click="loadInstances">刷新运行实例</a-button>
                  <span style="font-size: 11.5px; color: var(--text-muted)" class="tabular-num">共 {{ instances.length }} 条实例</span>
                </div>
                <a-table :dataSource="instances" :columns="instColumns" rowKey="id" size="small" :pagination="false" :scroll="{ y: drawerHeight - 135 }">
                  <template #bodyCell="{ column, record }">
                    <template v-if="column.key === 'status'">
                      <span class="glow-pill" :class="record.status === 'SUCCESS' ? 'ok' : record.status === 'FAILED' ? 'danger' : 'info'">
                        <span class="dot" />
                        {{ record.status }}
                      </span>
                    </template>
                    <template v-else-if="column.key === 'actions'">
                      <a-space :size="4">
                        <button type="button" class="row-action primary" @click="viewInstanceLogs(record.id)">节点日志</button>
                        <button type="button" class="row-action" @click="rerunInstance(record.id)">重跑</button>
                      </a-space>
                    </template>
                  </template>
                </a-table>
              </template>
            </template>
          </div>
        </div>
      </transition>
    </div>

    <!-- ==================== 实时流试跑调试弹窗 ==================== -->
    <a-modal v-model:open="rtTestOpen" title="实时流试跑与推流调试" :footer="null" width="600px">
      <a-form layout="vertical" @submit.prevent>
        <a-form-item label="消息入口" html-for="rt-source" :extra="simSource ? '只沿此入口的下游连线试跑，不写入目标端。' : '请先添加或选择一个实时来源。'">
          <a-select id="rt-source" v-model:value="simSourceId" placeholder="选择本次试跑的来源" :options="sourceOptions" />
        </a-form-item>
        <a-form-item label="样例消息（JSON 对象）" html-for="rt-sample" :validate-status="simError ? 'error' : undefined" :help="simError">
          <a-textarea id="rt-sample" v-model:value="simJson" :rows="7" style="font-family: var(--font-mono)" @change="simError = ''" />
        </a-form-item>
      </a-form>
      <div class="rt-debug-actions">
        <a-button v-if="simSource?.data.operatorKey === 'rt_kafka_source'" :disabled="simLoading" @click="sendToRealKafka">发送到真实 Kafka 主题</a-button>
        <a-space>
          <a-button :disabled="simLoading" @click="rtTestOpen = false">取消</a-button>
          <a-button type="primary" :disabled="!simSource" @click="runRtLocalTrace" :loading="simLoading">本地试跑</a-button>
        </a-space>
      </div>
    </a-modal>

    <!-- ==================== 可视化调度策略配置弹窗（离线批 & 爬虫） ==================== -->
    <ScheduleConfigModal
      v-model:open="scheduleOpen"
      :task-name="taskName"
      :mode="mode === 'spider' ? 'spider' : 'etl'"
      :schedule-type="scheduleForm.scheduleType"
      :schedule-expr="scheduleForm.scheduleExpr"
      :enabled="scheduleForm.enabled"
      :saving="scheduleSaving"
      @save="saveSchedule"
    />

    <!-- 节点详细日志弹窗 -->
    <a-modal v-model:open="logsModalOpen" :footer="null" width="840px">
      <template #title>
        <div style="display: flex; align-items: center; gap: 10px; padding-right: 28px">
          <span>节点运行状态与详细日志</span>
          <a-tag v-if="currentLogInstId" color="blue" style="margin: 0">实例 #{{ currentLogInstId }}</a-tag>
          <a-button
            v-if="currentLogInstId && aiStore.capabilities.enabled && aiStore.capabilities.features.opsDiagnosis"
            type="primary"
            size="small"
            style="margin-left: auto"
            data-testid="canvas-ai-diagnose-instance"
            @click="diagnoseCurrentCanvasInstance"
          >
            AI 诊断此实例
          </a-button>
        </div>
      </template>
      <a-table :dataSource="instanceLogs" :columns="logCols" rowKey="id" size="small" :pagination="false">
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'status'">
            <span class="glow-pill" :class="record.status === 'SUCCESS' ? 'ok' : record.status === 'RUNNING' ? 'info' : 'danger'">
              <span class="dot" />
              {{ record.status }}
            </span>
          </template>
          <template v-else-if="column.key === 'log_text'">
            <NodeLogDetail :error="record.error_detail" :log="record.log_text" />
          </template>
        </template>
      </a-table>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import NodeLogDetail from '../components/pipeline/NodeLogDetail.vue'
import { etlResult } from '../components/pipeline/etlResult'
import {
  aiStore,
  openEtlDraftFromCanvas,
  openInstanceDiagnosisFromPage,
  syncEtlCanvasState,
  undoLastEtlAiApplyOnCanvas
} from '../stores/aiAssistant'
import { aiV2State } from '../stores/aiV2Store'
import { notifyPageRevision, registerPageAdapter, setLocalPageRevision, unregisterPageAdapter, type RouteKey } from '../assistant/PageRegistry'
import { ref, type Ref, reactive, computed, watch, provide, onMounted, onUnmounted } from 'vue'
import { onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router'
import { VueFlow, useVueFlow, MarkerType, Position, type Node, type Edge, type Connection } from '@vue-flow/core'
import { Background } from '@vue-flow/background'
import { MiniMap } from '@vue-flow/minimap'
import dagre from '@dagrejs/dagre'
import '@vue-flow/core/dist/style.css'
import '@vue-flow/core/dist/theme-default.css'
import '@vue-flow/minimap/dist/style.css'
import { message, Modal } from 'ant-design-vue'
import {
  ArrowLeftOutlined, PlusOutlined, MinusOutlined, CloseOutlined, PushpinOutlined,
  DeleteOutlined, CopyOutlined, SaveOutlined, PlayCircleOutlined, PauseCircleOutlined,
  EyeOutlined, ExperimentOutlined, BugOutlined, ClockCircleOutlined, CompressOutlined,
  PartitionOutlined, CompassOutlined, CheckCircleOutlined, TableOutlined, CodeOutlined,
  DownOutlined, FullscreenOutlined, FullscreenExitOutlined, SlidersOutlined,
  DatabaseOutlined, ApiOutlined, BranchesOutlined, AimOutlined, RightOutlined, ExclamationCircleOutlined
} from '@ant-design/icons-vue'
import PipelineNode from '../components/pipeline/PipelineNode.vue'
import NodeParameterFields from '../components/pipeline/NodeParameterFields.vue'
import SpiderCrawlRequestPanel from '../components/pipeline/SpiderCrawlRequestPanel.vue'
import PipelineEdge from '../components/pipeline/PipelineEdge.vue'
import ScheduleConfigModal from '../components/pipeline/ScheduleConfigModal.vue'
import { PipelineCanvasActionsKey } from '../components/pipeline/pipelineCanvasActions'
import http from '../api/http'

type Mode = 'etl' | 'realtime' | 'spider'

const NODE_WIDTH = 224
const NODE_HEIGHT = 86
const DEFAULT_SPIDER_USER_AGENT = 'DataCollectSpider/1.0'

const route = useRoute()
const router = useRouter()

const mode = computed<Mode>(() => {
  const m = String(route.params.mode || 'etl')
  return m === 'realtime' || m === 'spider' ? m : 'etl'
})
const taskId = computed<number>(() => Number(route.params.id))

const modeInfo = computed(() => ({
  etl: { label: '离线整编', color: 'blue', tone: 'blue' },
  realtime: { label: '实时流', color: 'purple', tone: 'emerald' },
  spider: { label: '网络爬虫', color: 'orange', tone: 'amber' }
}[mode.value]))

const stageRef = ref<HTMLElement | null>(null)
let pollTimer: number | null = null
let noticeTimer: number | null = null

const vfNodes: Ref<Node[]> = ref([])
const vfEdges: Ref<Edge[]> = ref([])

const {
  onConnect,
  getSelectedNodes,
  onNodesInitialized,
  fitView,
  zoomIn,
  zoomOut,
  zoomTo,
  viewport,
  setCenter,
  screenToFlowCoordinate
} = useVueFlow()

let pendingInitialFit = false
onNodesInitialized(() => {
  if (!pendingInitialFit || !vfNodes.value.length) return
  pendingInitialFit = false
  requestAnimationFrame(() => {
    void fitView({ duration: 220, padding: 0.24, maxZoom: 0.95, minZoom: 0.45 })
  })
})

const zoomPercent = computed(() => Math.round((viewport.value?.zoom || 1) * 100))

const taskName = ref('加载中...')
const taskDesc = ref('')
const etlVersion = ref('1.0')
const jobMode = ref<string>()
const blueGreenContext = ref<Record<string, unknown>>()
const engineMode = ref<'AUTO' | 'FLINK' | 'LOCAL'>('AUTO')
const dirty = ref(false)
const saving = ref(false)
const running = ref(false)
const canvasNotice = ref('')

// Floating panels state
const paletteOpen = ref(false)
const palettePinned = ref(false)
const paletteAnchor = ref<{ x: number; y: number } | null>(null)
const pendingAfterNodeId = ref<string | null>(null)
const pendingAfterBranch = ref<string | undefined>(undefined)
const pendingInsertEdgeId = ref<string | null>(null)
const pendingContextFlowPos = ref<{ x: number; y: number } | null>(null)

const opKeyword = ref('')
const activeCats = ref<string[]>([])
const drawerOpen = ref(false)
const drawerTab = ref<'preview' | 'validate' | 'logs'>('preview')
const drawerHeight = ref(240)
const minimapOpen = ref(true)

const contextMenu = ref<{ x: number; y: number; nodeId?: string } | null>(null)
const clipboard: Ref<{ nodes: Node[]; edges: Edge[] } | null> = ref(null)

// Selection
const selectedNodeId = ref<string | null>(null)
const selectedEdgeId = ref<string | null>(null)
const varJsonStr = ref('{}')

// Metadata & resources
const operatorGroups = ref<any[]>([])
const datasources = ref<any[]>([])
const fileResources = ref<any[]>([])
const registeredResources = ref<any[]>([])
const spiderFlowList = ref<any[]>([])

const spiderNodeTypes = [
  { type: 'START', label: '开始节点', color: '#0d9488' },
  { type: 'VARIABLE', label: '变量定义', color: '#722ed1' },
  { type: 'CRAWL', label: 'HTTP 爬取', color: '#0f4c81' },
  { type: 'LOOP', label: '循环节点', color: '#d97706' },
  { type: 'SUB_FLOW', label: '子流程嵌套', color: '#0891b2' },
  { type: 'SQL', label: '执行 SQL', color: '#2563eb' },
  { type: 'OSS_OUTPUT', label: 'OSS 对象存储', color: '#db2777' },
  { type: 'OUTPUT', label: '结果输出', color: '#16a34a' },
  { type: 'END', label: '等待结束', color: '#64748b' }
]

const STREAM_TYPES = new Set(['KAFKA', 'RABBITMQ', 'WEBSOCKET'])
const dbDatasources = computed(() => datasources.value.filter((d) => !STREAM_TYPES.has(String(d.ds_type || '').toUpperCase())))

const onStreamDsSelect = (type: string, nodeData: any) => {
  dirty.value = true
  const ds = datasources.value.find((d) => d.id === nodeData.params.datasourceId)
  if (!ds) return
  if (type === 'KAFKA') {
    nodeData.params.bootstrapServers = ds.host?.includes(':') ? ds.host : `${ds.host}:${ds.port || 9092}`
    if (ds.database_name && !nodeData.params.topic) nodeData.params.topic = ds.database_name
  } else if (type === 'RABBITMQ') {
    nodeData.params.host = ds.host
    nodeData.params.port = ds.port || 5672
    if (ds.username) nodeData.params.username = ds.username
    if (ds.database_name && !nodeData.params.queue) nodeData.params.queue = ds.database_name
  } else if (type === 'WEBSOCKET') {
    nodeData.params.url = ds.host?.startsWith('ws') ? ds.host : `ws://${ds.host}:${ds.port || 8080}${ds.database_name || ''}`
  }
}

// Run / preview / validation / logs
const etlFeedback = ref<ReturnType<typeof etlResult>>()
const runResultsMap = reactive<Record<string, any>>({})
const effectiveEngine = ref('')
const routeReason = ref('')
const previewErrors = ref<{ nodeId: string, nodeLabel: string, message: string }[]>([])
const validationPassed = ref(false)
const validationErrors = ref<any[]>([])
const instances = ref<any[]>([])
const logsModalOpen = ref(false)
const instanceLogs = ref<any[]>([])
const currentLogInstId = ref<number | null>(null)

// Realtime specifics
const rtStatus = ref('UNKNOWN')
const rtExecutionId = ref<string>()
const rtMetrics = ref<any>({ inCount: 0, outCount: 0, errCount: 0, recentLogs: [] })
const rtTestOpen = ref(false)
const simLoading = ref(false)
const simSourceId = ref<string>()
const simError = ref('')
const rtSources = computed(() => vfNodes.value.filter(n => n.data.operatorKey?.endsWith('_source')))
const sourceOptions = computed(() => rtSources.value.map(n => ({
  value: n.id, label: n.data.label + ' · ' + (n.data.params.topic || n.data.params.queue || n.id)
})))
const simSource = computed(() => rtSources.value.find(n => n.id === simSourceId.value))
const openRtTest = () => {
  const selected = rtSources.value.find(n => n.id === selectedNodeId.value)
  simSourceId.value = selected?.id ?? (rtSources.value.length === 1 ? rtSources.value[0].id : undefined)
  simError.value = ''
  rtTestOpen.value = true
}
const checkSample = () => {
  try {
    const sample = JSON.parse(simJson.value)
    if (sample && typeof sample === 'object' && !Array.isArray(sample)) return true
  } catch { /* 留在弹窗内修正 */ }
  simError.value = '请输入一个 JSON 对象，例如 {"v": 7}。'
  document.getElementById('rt-sample')?.focus()
  return false
}
const simJson = ref(JSON.stringify({
  v: 7,
  device: 'sensor-01',
  phone: '13812345678',
  status: 'OK',
  metrics: { temp: 26.5, humidity: 58 },
  extra_tag: 'zone-A'
}, null, 2))

// Spider specifics
const spiderLogs = ref<any[]>([])
const spiderOutputs = ref<any[]>([])

// Schedule modal
const scheduleOpen = ref(false)
const scheduleSaving = ref(false)
const scheduleForm = reactive({ scheduleType: 'MANUAL', scheduleExpr: '', enabled: false })

const paletteHeading = computed(() => {
  if (pendingInsertEdgeId.value) return '选择要插入的节点'
  if (pendingAfterNodeId.value) return pendingAfterBranch.value ? `在 ${pendingAfterBranch.value} 后添加` : '在下游续接节点'
  return mode.value === 'spider' ? '爬虫节点库' : '算子库'
})

const paletteStyle = computed(() => {
  if (!paletteAnchor.value) return { left: '16px', top: '66px' }
  return { left: `${paletteAnchor.value.x}px`, top: `${paletteAnchor.value.y}px` }
})

const drawerTabOptions = computed(() => {
  if (mode.value === 'spider') {
    return [
      { label: `提取结果 (${spiderOutputs.value.length})`, value: 'preview' },
      { label: '运行日志与实例', value: 'logs' }
    ]
  }
  return [
    { label: '节点数据预览', value: 'preview' },
    { label: `参数检查 (${validationErrors.value.length || previewErrors.value.length})`, value: 'validate' },
    { label: mode.value === 'realtime' ? '实时监控与日志' : '运行实例与日志', value: 'logs' }
  ]
})

const operatorIndex = computed(() => {
  const m: Record<string, any> = {}
  for (const g of operatorGroups.value) {
    for (const op of g.operators) m[op.operatorKey] = op
  }
  return m
})

const filteredOperatorGroups = computed(() => {
  const kw = opKeyword.value.trim().toLowerCase()
  if (!kw) return operatorGroups.value
  return operatorGroups.value
    .map((g) => ({
      ...g,
      operators: g.operators.filter((o: any) =>
        o.name.toLowerCase().includes(kw) || o.operatorKey.toLowerCase().includes(kw) || (o.description || '').toLowerCase().includes(kw)
      )
    }))
    .filter((g) => g.operators.length > 0)
})

watch(paletteOpen, (open) => {
  if (open) {
    opKeyword.value = ''
    activeCats.value = []
  }
})

watch(opKeyword, (kw) => {
  activeCats.value = kw.trim() ? filteredOperatorGroups.value.map((g) => g.category) : []
})

const filteredSpiderNodes = computed(() => {
  const kw = opKeyword.value.trim().toLowerCase()
  if (!kw) return spiderNodeTypes
  return spiderNodeTypes.filter((n) => n.label.toLowerCase().includes(kw) || n.type.toLowerCase().includes(kw))
})

const selectedNode = computed(() => (selectedNodeId.value ? vfNodes.value.find((n) => n.id === selectedNodeId.value) || null : null))
const selectedEdge = computed(() => (selectedEdgeId.value ? vfEdges.value.find((e) => e.id === selectedEdgeId.value) || null : null))
const selectedOpDef = computed(() => {
  const op = selectedNode.value && mode.value !== 'spider' ? operatorIndex.value[selectedNode.value.data.operatorKey] : null
  if (mode.value === 'realtime' && op?.operatorKey === 'clean_add_col') {
    const expression = selectedNode.value?.data.params.valueMode === 'EXPRESSION'
    return { ...op, paramSchema: op.paramSchema.map((field: any) =>
      expression && field.name === 'expr' ? { ...field, label: '数值表达式', placeholder: '例如 metrics.temp * 1.8 + 32' } : field) }
  }
  if (op?.operatorKey === 'quality_gate') {
    const params = selectedNode.value?.data.params || {}
    const source = params.planId ? '优先执行方案，忽略内联规则。' : '可选择已有方案或填写内联规则。'
    const hint = params.failAction === 'QUARANTINE' ? '逐行隔离异常数据。留空隔离目标时仅统计，不写库。'
      : params.failAction === 'WARN' ? '未达标时记录告警，全部放行。' : '未达标时整批阻断，等于阈值可通过。'
    return { ...op, description: source + hint, paramSchema: op.paramSchema.filter((field: any) =>
      !field.name.startsWith('quarantine') || params.failAction === 'QUARANTINE') }
  }
  if (op?.operatorKey === 'spatial_join') {
    return { ...op, description: '预运行左右各取最多 500 行。正式运行由 Flink 执行，未匹配的一侧以空值补齐。' }
  }
  if (op?.operatorKey === 'pivot' && engineMode.value === 'FLINK') {
    return { ...op, paramSchema: op.paramSchema.map((field: any) =>
      field.name === 'pivotValues' ? { ...field, required: true } : field) }
  }
  if (op?.operatorKey !== 'es_output') return op
  const staged = jobMode.value === 'STAGED_ZERO_CODE' || !!Object.keys(blueGreenContext.value || {}).length
    || vfNodes.value.some(n => n.data.operatorKey === 'pg_sql_script')
  const hidden = new Set(['aliasName'])
  if (!staged) {
    hidden.add('recreateIndex')
    hidden.add('refreshIntervalAfter')
    if (engineMode.value === 'LOCAL') hidden.add('indexSettingsJson')
  }
  // 旧配置仍可见，便于用户清除不适用的参数。
  const params = selectedNode.value?.data.params || {}
  return {
    ...op,
    description: staged ? op.description : '按文档 ID 分批写入索引。重建与刷新设置仅适用于分阶段流程。',
    paramSchema: op.paramSchema.filter((f: any) => !hidden.has(f.name) || params[f.name])
      .map((f: any) => hidden.has(f.name) ? { ...f, label: f.label + '（当前模式不支持，请清除）' } : f)
  }
})

const spiderDescriptions: Record<string, string> = {
  START: '流程的执行入口，从这里连接并组织采集步骤。',
  VARIABLE: '定义流程变量，供后续请求、循环与输出节点引用。',
  CRAWL: '发送 HTTP 请求，并从响应内容中提取数据。',
  LOOP: '按数字区间或列表重复执行循环体，完成后进入结束分支。',
  SUB_FLOW: '调用已有爬虫流程，将可复用的采集步骤串入当前流程。',
  SQL: '在指定数据源中执行 SQL，可引用流程变量或逐条处理列表。',
  OSS_OUTPUT: '将采集内容写入对象存储，或删除指定路径的对象。',
  OUTPUT: '将选定变量整理为一条结果记录，供调试和运行结果查看。',
  END: '结束当前采集流程，无需配置执行参数。'
}
const inspectorTitle = computed(() => selectedEdge.value ? '条件流转' : mode.value === 'spider'
  ? spiderNodeTypes.find(n => n.type === selectedNode.value?.data.type)?.label || selectedNode.value?.data.type
  : selectedOpDef.value?.name || selectedNode.value?.data.operatorKey)
const inspectorCategory = computed(() => selectedEdge.value ? '流程连线' : mode.value === 'spider' ? '网络爬虫' : selectedOpDef.value?.categoryLabel || modeInfo.value.label)
const inspectorDescription = computed(() => selectedEdge.value ? '设置循环分支与流转条件，控制后续节点的执行路径。' : mode.value === 'spider'
  ? spiderDescriptions[selectedNode.value?.data.type] || '配置当前节点的执行参数。'
  : selectedOpDef.value?.description || '配置当前节点的执行参数。')
const inspectorIcon = computed(() => selectedEdge.value ? BranchesOutlined : mode.value === 'spider' ? ApiOutlined
  : selectedOpDef.value?.category === 'IO' || selectedOpDef.value?.category === 'RT_SOURCE' ? DatabaseOutlined : SlidersOutlined)
const rawUpload = computed(() => selectedNode.value?.data.params?.contentMode === 'RAW')
const sqlResultHint = computed(() => {
  const name = selectedNode.value?.data.params?.resultVar?.trim()
  return name
    ? `列表循环的“待遍历列表变量”填 ${name}。查询为空时循环 0 次。写入语句仅统计影响行数。`
    : '留空只统计行数。填写变量名后，列表循环可逐条读取查询结果。'
})
const spiderSectionTitle = computed(() => ({ CRAWL: '采集配置', LOOP: '循环规则', SQL: '数据库执行', OSS_OUTPUT: '存储配置', SUB_FLOW: '子流程引用', VARIABLE: '流程变量', OUTPUT: '结果配置' }[selectedNode.value?.data.type] || '执行设置'))
const nodeConnections = computed(() => {
  const id = selectedNode.value?.id
  const collect = (upstream: boolean) => vfEdges.value
    .filter(e => upstream ? e.target === id : e.source === id)
    .map(e => {
      const nodeId = upstream ? e.source : e.target
      return { edgeId: e.id, id: nodeId, label: vfNodes.value.find(n => n.id === nodeId)?.data.label || nodeId, branch: e.data?.branch }
    })
  return { upstream: collect(true), downstream: collect(false) }
})
const extractorPlaceholder = (mode: string) => ({ TABLE: '如 table.wikitable | 2 | text，列号从1开始，可选 text、href、label', CSS: '如 .news-title::text', XPATH: '如 //h1/text()', JSONPATH: '如 $.data.items[*].title', REGEX: '如 <title>(.*?)</title>' }[mode] || '填写提取表达式')

// Keep unfinished JSON drafts with their node so switching nodes never loses edits.
const variableDrafts = reactive<Record<string, string>>({})
const parseVariableJson = (text: string) => {
  const value = JSON.parse(text)
  if (!value || Array.isArray(value) || typeof value !== 'object') throw new Error('请输入 JSON 对象，例如 {"page": 1}。')
  return value
}
const variableJsonError = computed(() => {
  if (selectedNode.value?.data.type !== 'VARIABLE') return ''
  try { parseVariableJson(varJsonStr.value); return '' } catch { return '请输入有效的 JSON 对象，例如 {"page": 1}；检查引号、逗号与括号。' }
})
watch(selectedNodeId, () => {
  if (selectedNode.value?.data.type === 'VARIABLE') {
    varJsonStr.value = variableDrafts[selectedNode.value.id] ?? JSON.stringify(selectedNode.value.data.params?.vars || {}, null, 2)
  }
})
const checkVariableDrafts = () => {
  const invalid = vfNodes.value.find(n => {
    if (n.data.type !== 'VARIABLE' || variableDrafts[n.id] === undefined) return false
    try { parseVariableJson(variableDrafts[n.id]); return false } catch { return true }
  })
  if (!invalid) return true
  selectedEdgeId.value = null
  selectedNodeId.value = invalid.id
  message.error(`“${invalid.data.label}”的变量 JSON 格式有误，请修正后保存或运行`)
  return false
}
const onInspectorKeyDown = (event: KeyboardEvent) => {
  event.stopPropagation()
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 's') {
    event.preventDefault()
    void saveTask()
  } else if (event.key === 'Escape' && !document.querySelector('.ant-select-dropdown:not(.ant-select-dropdown-hidden), .ant-popover:not(.ant-popover-hidden)')) {
    clearSelection()
  }
}


const activePreviewNode = computed(() => {
  if (selectedNodeId.value && runResultsMap[selectedNodeId.value]) {
    return runResultsMap[selectedNodeId.value]
  }
  const keys = Object.keys(runResultsMap)
  return keys.length > 0 ? runResultsMap[keys[keys.length - 1]] : null
})

const selectedStreamStats = computed(() => selectedNode.value?.data.streamStats)
watch([rtMetrics, drawerTab, () => Object.values(runResultsMap), () => vfNodes.value.map(n => n.id)], () => {
  if (mode.value !== 'realtime') return
  for (const node of vfNodes.value) {
    const preview = drawerTab.value === 'preview' && runResultsMap[node.id]
    node.data.streamStats = preview ? { ...preview, scope: '试跑' }
      : rtMetrics.value.nodes?.[node.id] ? { ...rtMetrics.value.nodes[node.id], scope: rtStatus.value === 'RUNNING' ? '运行' : '上次' } : null
  }
  const stats = new Map(vfNodes.value.map(node => [node.id, node.data.streamStats]))
  for (const edge of vfEdges.value) {
    const target = stats.get(edge.target)
    edge.data.status = stats.get(edge.source)?.outRows && target?.inRows
      ? target.errorCount ? 'FAILED' : 'SUCCESS'
      : ''
  }
}, { flush: 'post' })
const nodeMetrics = computed(() => activePreviewNode.value?.metrics || {})
const gateOutcome = computed(() => {
  const { action, passed } = nodeMetrics.value
  if (action === 'QUARANTINE') return passed ? '达标，按行隔离' : '未达标，按行隔离'
  if (action === 'WARN') return passed ? '告警策略，达标放行' : '告警放行'
  return passed ? '阻断策略，达标放行' : '整批阻断'
})
const previewColumns = computed(() =>
  (activePreviewNode.value?.columns || []).map((c: string) => ({ title: c, dataIndex: c, ellipsis: true, width: 140 }))
)

const instColumns = [
  { title: '实例ID', dataIndex: 'id', width: 75 },
  { title: '触发', dataIndex: 'trigger_type', width: 95 },
  { title: '状态', key: 'status', width: 85 },
  { title: '输入 / 输出（行）', customRender: ({ record }: any) => `${record.input_rows ?? 0} / ${record.output_rows ?? 0}`, width: 142 },
  { title: '开始时间', dataIndex: 'started_at', width: 185 },
  { title: '错误信息', dataIndex: 'error_message', ellipsis: true },
  { title: '操作', key: 'actions', width: 155 }
]

const logCols = [
  { title: '节点名', dataIndex: 'node_name', width: 150 },
  { title: '算子', dataIndex: 'operator_key', width: 110 },
  { title: '状态', key: 'status', width: 85 },
  { title: '输入 / 输出（行）', customRender: ({ record }: any) => `${record.in_rows ?? "—"} / ${record.out_rows ?? "—"}`, width: 142 },
  { title: '详细日志', key: 'log_text' }
]

const catColor = (cat?: string) => ({
  IO: '#0f4c81', TRANSFORM: '#722ed1', AGGREGATE: '#0891b2', CLEAN: '#16a34a',
  DATETIME: '#d97706', SECURITY: '#db2777', NUMBER: '#2563eb', SCRIPT: '#ca8a04',
  RT_SOURCE: '#0f4c81', RT_PROCESS: '#722ed1', RT_SHARED: '#db2777', RT_SINK: '#0d9488'
}[cat || ''] || '#0f4c81')

const minimapNodeColor = (node: any) => node?.data?.color || '#0f4c81'

const flashNotice = (text: string) => {
  canvasNotice.value = text
  if (noticeTimer) clearTimeout(noticeTimer)
  noticeTimer = window.setTimeout(() => { canvasNotice.value = '' }, 2400)
}

// ==================== 节点 / 连线工厂 ====================
const buildVfNode = (id: string, keyOrType: string, label: string, x: number, y: number, params: Record<string, any>): Node => {
  if (mode.value === 'spider') {
    const meta = spiderNodeTypes.find((t) => t.type === keyOrType)
    return {
      id,
      type: 'pipeline',
      position: { x, y },
      sourcePosition: Position.Right,
      targetPosition: Position.Left,
      data: {
        mode: 'spider',
        type: keyOrType,
        label,
        kindLabel: meta?.label || keyOrType,
        color: meta?.color || '#0f4c81',
        inPorts: keyOrType === 'START' ? 0 : 1,
        outPorts: keyOrType === 'END' ? 0 : 1,
        params: { ...params },
        runResult: null,
        hasValidationError: false
      }
    }
  }
  const def = operatorIndex.value[keyOrType]
  return {
    id,
    type: 'pipeline',
    position: { x, y },
    sourcePosition: Position.Right,
    targetPosition: Position.Left,
    data: {
      mode: mode.value,
      operatorKey: keyOrType,
      category: def?.category || '',
      label,
      kindLabel: def?.categoryLabel || '未知算子',
      unavailable: !def,
      description: def?.description || '',
      color: catColor(def?.category),
      inPorts: def ? def.inPorts : 1,
      outPorts: def ? def.outPorts : 1,
      params: mode.value === 'realtime' && keyOrType === 'clean_add_col'
        ? { valueMode: 'CONSTANT', ...params } : { ...params },
      runResult: null,
      hasValidationError: false
    }
  }
}

const buildVfEdge = (
  id: string,
  source: string,
  target: string,
  opts?: { sourceHandle?: string; targetHandle?: string; branch?: string; condition?: string }
): Edge => {
  const branch = opts?.branch || (opts?.sourceHandle === 'BODY' || opts?.sourceHandle === 'DONE' ? opts.sourceHandle : '')
  const sourceHandle = opts?.sourceHandle || (branch === 'BODY' || branch === 'DONE' ? branch : 'out')
  return {
    id,
    type: 'pipeline',
    source,
    target,
    sourceHandle,
    targetHandle: opts?.targetHandle || 'in',
    markerEnd: MarkerType.ArrowClosed,
    data: {
      mode: mode.value,
      branch,
      condition: opts?.condition || '',
      status: ''
    }
  }
}

const defaultParamsForItem = (item: any): Record<string, any> => {
  if (mode.value === 'spider') {
    if (item.type === 'CRAWL') {
      return {
        method: 'GET',
        url: '',
        userAgent: DEFAULT_SPIDER_USER_AGENT,
        queryParams: {},
        headers: {},
        cookies: {},
        persistCookies: true,
        bodyType: 'NONE',
        body: '',
        delayMs: 100,
        timeoutSec: 15,
        retries: 1,
        dedupUrl: true,
        verifyTls: true,
        extractors: []
      }
    }
    if (item.type === 'LOOP') return { mode: 'RANGE', varName: 'page', start: 1, end: 3 }
    if (item.type === 'SQL') return { resultVar: 'rows' }
    if (item.type === 'OSS_OUTPUT') return { contentMode: 'TEMPLATE', action: 'UPLOAD', bucket: 'datacollect-files', objectKey: 'spider/out.html', content: '{{last_response}}' }
    return {}
  }
  const defaults: Record<string, any> = {}
  for (const f of item.paramSchema || []) {
    if (f.defaultValue !== null && f.defaultValue !== undefined) defaults[f.name] = f.defaultValue
  }
  return defaults
}

const genNodeId = () => `${mode.value === 'spider' ? 'sp' : mode.value === 'realtime' ? 'rt' : 'n'}_${Date.now().toString(36)}_${Math.floor(Math.random() * 1000)}`
const genEdgeId = () => `e_${Date.now().toString(36)}_${Math.floor(Math.random() * 1000)}`

// ==================== Vue Flow 事件与交互 ====================
onConnect((conn: Connection) => {
  if (!conn.source || !conn.target || conn.source === conn.target) return
  const exists = vfEdges.value.some(
    (e) => e.source === conn.source && e.target === conn.target && (e.sourceHandle || 'out') === (conn.sourceHandle || 'out')
  )
  if (exists) return
  vfEdges.value = [
    ...vfEdges.value,
    buildVfEdge(genEdgeId(), conn.source, conn.target, {
      sourceHandle: conn.sourceHandle || 'out',
      targetHandle: conn.targetHandle || 'in'
    })
  ]
  dirty.value = true
})

const onNodeClick = ({ node }: any) => {
  contextMenu.value = null
  selectedEdgeId.value = null
  selectedNodeId.value = node.id
}

const onEdgeClick = ({ edge }: any) => {
  contextMenu.value = null
  selectedNodeId.value = null
  selectedEdgeId.value = mode.value === 'spider' ? edge.id : null
}

const onPaneClick = () => {
  contextMenu.value = null
  clearSelection()
  if (!palettePinned.value) closePalette()
}

const clearSelection = () => {
  selectedNodeId.value = null
  selectedEdgeId.value = null
}

const onPaneContextMenu = (ev: MouseEvent) => {
  ev.preventDefault()
  const rect = stageRef.value?.getBoundingClientRect()
  if (!rect) return
  contextMenu.value = { x: ev.clientX - rect.left, y: ev.clientY - rect.top }
  pendingContextFlowPos.value = screenToFlowCoordinate({ x: ev.clientX, y: ev.clientY })
}

const onNodeContextMenu = ({ event, node }: any) => {
  event.preventDefault()
  const rect = stageRef.value?.getBoundingClientRect()
  if (!rect) return
  selectedNodeId.value = node.id
  selectedEdgeId.value = null
  contextMenu.value = { x: event.clientX - rect.left, y: event.clientY - rect.top, nodeId: node.id }
}

// ==================== 锚定浮层算子库 / 续接 / 连线插点 ====================
const clampAnchor = (x: number, y: number) => {
  const w = stageRef.value?.clientWidth || 900
  const h = stageRef.value?.clientHeight || 600
  return {
    x: Math.max(16, Math.min(x, w - 280)),
    y: Math.max(16, Math.min(y, Math.max(16, h - 420)))
  }
}

const toggleRootPalette = () => {
  if (paletteOpen.value) {
    closePalette()
  } else {
    pendingAfterNodeId.value = null
    pendingAfterBranch.value = undefined
    pendingInsertEdgeId.value = null
    pendingContextFlowPos.value = null
    paletteAnchor.value = { x: 64, y: 16 }
    paletteOpen.value = true
    contextMenu.value = null
  }
}

const closePalette = () => {
  paletteOpen.value = false
  pendingAfterNodeId.value = null
  pendingAfterBranch.value = undefined
  pendingInsertEdgeId.value = null
  pendingContextFlowPos.value = null
}

const openPaletteAfterNode = (nodeId: string, branch?: string) => {
  contextMenu.value = null
  pendingAfterNodeId.value = nodeId
  pendingAfterBranch.value = branch
  pendingInsertEdgeId.value = null
  const stage = stageRef.value
  const el = stage?.querySelector(`[data-id="${CSS.escape(nodeId)}"]`) as HTMLElement | null
  if (stage && el) {
    const sRect = stage.getBoundingClientRect()
    const nRect = el.getBoundingClientRect()
    paletteAnchor.value = clampAnchor(nRect.right - sRect.left + 16, nRect.top - sRect.top)
  } else {
    paletteAnchor.value = { x: 68, y: 66 }
  }
  paletteOpen.value = true
}

const openPaletteForEdge = (edgeId: string) => {
  contextMenu.value = null
  pendingInsertEdgeId.value = edgeId
  pendingAfterNodeId.value = null
  pendingAfterBranch.value = undefined
  const stage = stageRef.value
  const el = stage?.querySelector(`.vue-flow__edge[data-id="${CSS.escape(edgeId)}"]`) as HTMLElement | null
  if (stage && el) {
    const sRect = stage.getBoundingClientRect()
    const eRect = el.getBoundingClientRect()
    paletteAnchor.value = clampAnchor(eRect.left + eRect.width / 2 - sRect.left - 120, eRect.top + eRect.height / 2 - sRect.top - 40)
  } else {
    paletteAnchor.value = { x: 68, y: 66 }
  }
  paletteOpen.value = true
}

const openPaletteAtContext = () => {
  const m = contextMenu.value
  pendingAfterNodeId.value = null
  pendingAfterBranch.value = undefined
  pendingInsertEdgeId.value = null
  paletteAnchor.value = m ? clampAnchor(m.x, m.y) : { x: 16, y: 66 }
  contextMenu.value = null
  paletteOpen.value = true
}

const pickOpFromPalette = (item: any) => {
  const id = genNodeId()
  const keyOrType = mode.value === 'spider' ? item.type : item.operatorKey
  const label = mode.value === 'spider' ? item.label : item.name
  const params = defaultParamsForItem(item)

  // 场景 1：在连线中间插入节点
  if (pendingInsertEdgeId.value) {
    const edge = vfEdges.value.find((e) => e.id === pendingInsertEdgeId.value)
    if (edge) {
      const src = vfNodes.value.find((n) => n.id === edge.source)
      const tgt = vfNodes.value.find((n) => n.id === edge.target)
      const x = src && tgt ? (src.position.x + tgt.position.x) / 2 : 240
      const y = src && tgt ? (src.position.y + tgt.position.y) / 2 : 160
      const newNode = buildVfNode(id, keyOrType, label, x, y, params)
      vfNodes.value = [...vfNodes.value, newNode]
      vfEdges.value = [
        ...vfEdges.value.filter((e) => e.id !== edge.id),
        buildVfEdge(genEdgeId(), edge.source, id, {
          sourceHandle: edge.sourceHandle || 'out',
          branch: edge.data?.branch,
          condition: edge.data?.condition
        }),
        buildVfEdge(genEdgeId(), id, edge.target)
      ]
      selectedNodeId.value = id
      dirty.value = true
      closePalette()
      requestAnimationFrame(() => revealNode(id))
      return
    }
  }

  // 场景 2：在某节点（或某分支）下游直接续接
  if (pendingAfterNodeId.value) {
    const src = vfNodes.value.find((n) => n.id === pendingAfterNodeId.value)
    const x = src ? src.position.x + 290 : 120
    const yOffset = pendingAfterBranch.value === 'DONE' ? 95 : pendingAfterBranch.value === 'BODY' ? -45 : 0
    const y = src ? src.position.y + yOffset : 140
    const newNode = buildVfNode(id, keyOrType, label, x, y, params)
    vfNodes.value = [...vfNodes.value, newNode]
    if (src) {
      vfEdges.value = [
        ...vfEdges.value,
        buildVfEdge(genEdgeId(), src.id, id, {
          sourceHandle: pendingAfterBranch.value || 'out',
          branch: pendingAfterBranch.value
        })
      ]
    }
    selectedNodeId.value = id
    dirty.value = true
    if (!palettePinned.value) closePalette()
    else {
      pendingAfterNodeId.value = id
      pendingAfterBranch.value = undefined
    }
    requestAnimationFrame(() => revealNode(id))
    return
  }

  // 场景 3：普通位置 / 右键位置新增
  const count = vfNodes.value.length
  const pos = pendingContextFlowPos.value || {
    x: 100 + (count % 4) * 270,
    y: 110 + Math.floor(count / 4) * 125
  }
  const newNode = buildVfNode(id, keyOrType, label, pos.x, pos.y, params)
  vfNodes.value = [...vfNodes.value, newNode]
  selectedNodeId.value = id
  dirty.value = true
  if (!palettePinned.value) closePalette()
  requestAnimationFrame(() => revealNode(id))
}

let draggingItem: any = null
const onDragStart = (_e: DragEvent, item: any) => { draggingItem = item }
const onCanvasDrop = (e: DragEvent) => {
  if (!draggingItem) return
  const pt = screenToFlowCoordinate({ x: e.clientX, y: e.clientY })
  const id = genNodeId()
  const keyOrType = mode.value === 'spider' ? draggingItem.type : draggingItem.operatorKey
  const label = mode.value === 'spider' ? draggingItem.label : draggingItem.name
  const newNode = buildVfNode(id, keyOrType, label, pt.x - NODE_WIDTH / 2, pt.y - NODE_HEIGHT / 2, defaultParamsForItem(draggingItem))
  vfNodes.value = [...vfNodes.value, newNode]
  selectedNodeId.value = id
  dirty.value = true
  draggingItem = null
  if (!palettePinned.value) closePalette()
}

// ==================== 复制 / 粘贴 / 删除 ====================
const duplicateNode = (nodeId: string) => {
  const src = vfNodes.value.find((n) => n.id === nodeId)
  if (!src) return
  const newId = genNodeId()
  const copy: Node = {
    ...JSON.parse(JSON.stringify(src)),
    id: newId,
    selected: false,
    position: { x: src.position.x + 48, y: src.position.y + 48 }
  }
  copy.data.label = `${copy.data.label} (副本)`
  copy.data.runResult = null
  vfNodes.value = [...vfNodes.value, copy]
  selectedNodeId.value = newId
  dirty.value = true
  flashNotice('已复制节点')
}

const removeNode = (nodeId: string) => {
  vfNodes.value = vfNodes.value.filter((n) => n.id !== nodeId)
  vfEdges.value = vfEdges.value.filter((e) => e.source !== nodeId && e.target !== nodeId)
  if (selectedNodeId.value === nodeId) selectedNodeId.value = null
  dirty.value = true
}

const deleteSelected = () => {
  if (selectedNodeId.value) {
    removeNode(selectedNodeId.value)
  } else if (selectedEdgeId.value) {
    vfEdges.value = vfEdges.value.filter((e) => e.id !== selectedEdgeId.value)
    selectedEdgeId.value = null
    dirty.value = true
  }
}

const copySelection = () => {
  const selection = new Set(getSelectedNodes.value.map(node => node.id))
  if (!selection.size && selectedNodeId.value) selection.add(selectedNodeId.value)
  const selNodes = vfNodes.value.filter(node => selection.has(node.id))
  if (!selNodes.length) return
  const ids = new Set(selNodes.map((n) => n.id))
  const selEdges = vfEdges.value.filter((e) => ids.has(e.source) && ids.has(e.target))
  clipboard.value = {
    nodes: JSON.parse(JSON.stringify(selNodes)),
    edges: JSON.parse(JSON.stringify(selEdges))
  }
  flashNotice(`已复制 ${selNodes.length} 个节点`)
}

const pasteClipboard = () => {
  if (!clipboard.value?.nodes.length) return
  const idMap = new Map<string, string>()
  const newNodes = clipboard.value.nodes.map((n) => {
    const nid = genNodeId()
    idMap.set(n.id, nid)
    const cloned = JSON.parse(JSON.stringify(n))
    cloned.id = nid
    cloned.selected = false
    cloned.position = { x: n.position.x + 56, y: n.position.y + 56 }
    cloned.data.runResult = null
    return cloned
  })
  const newEdges = clipboard.value.edges
    .filter((e) => idMap.has(e.source) && idMap.has(e.target))
    .map((e) => buildVfEdge(genEdgeId(), idMap.get(e.source)!, idMap.get(e.target)!, {
      sourceHandle: e.sourceHandle || 'out',
      branch: e.data?.branch,
      condition: e.data?.condition
    }))
  vfNodes.value = [...vfNodes.value, ...newNodes]
  vfEdges.value = [...vfEdges.value, ...newEdges]
  selectedNodeId.value = newNodes[0]?.id || null
  contextMenu.value = null
  dirty.value = true
  flashNotice(`已粘贴 ${newNodes.length} 个节点`)
}

provide(PipelineCanvasActionsKey, {
  addAfter: openPaletteAfterNode,
  insertOnEdge: openPaletteForEdge,
  duplicateNode,
  removeNode,
  inspectPreview: (nodeId: string) => {
    selectedNodeId.value = nodeId
    drawerTab.value = 'preview'
    drawerOpen.value = true
  }
})

// ==================== Dagre 布局与视口控制 ====================
const nodeBoxHeight = (node: Node) =>
  node.data?.mode === 'spider' && node.data?.type === 'LOOP' ? 148 : NODE_HEIGHT

const hasOverlappingNodes = () => {
  const minGapX = 44
  const minGapY = 24
  for (let i = 0; i < vfNodes.value.length; i++) {
    for (let j = i + 1; j < vfNodes.value.length; j++) {
      const a = vfNodes.value[i]
      const b = vfNodes.value[j]
      const overlapX = Math.abs(a.position.x - b.position.x) < NODE_WIDTH + minGapX
      const overlapY = Math.abs(a.position.y - b.position.y) < Math.max(nodeBoxHeight(a), nodeBoxHeight(b)) + minGapY
      if (overlapX && overlapY) return true
    }
  }
  return false
}

const applyDagrePositions = (markDirty = true) => {
  if (!vfNodes.value.length) return
  const g = new dagre.graphlib.Graph()
  g.setDefaultEdgeLabel(() => ({}))
  g.setGraph({ rankdir: 'LR', nodesep: 64, ranksep: 100, marginx: 80, marginy: 64 })

  for (const node of vfNodes.value) {
    g.setNode(node.id, { width: NODE_WIDTH, height: nodeBoxHeight(node) })
  }
  for (const edge of vfEdges.value) {
    g.setEdge(edge.source, edge.target)
  }
  dagre.layout(g)

  vfNodes.value = vfNodes.value.map((node) => {
    const pt = g.node(node.id)
    if (!pt) return node
    const h = nodeBoxHeight(node)
    return { ...node, position: { x: Math.round(pt.x - NODE_WIDTH / 2), y: Math.round(pt.y - h / 2) } }
  })
  if (markDirty) dirty.value = true
}

const autoLayout = () => {
  if (!vfNodes.value.length) return
  initialLayout.clear()
  applyDagrePositions(true)
  requestAnimationFrame(() => fitView({ duration: 220, padding: 0.24, maxZoom: 0.95, minZoom: 0.45 }))
}

const fitCanvas = () => {
  if (hasOverlappingNodes()) {
    flashNotice('检测到节点重叠或过密，已使用 Dagre 自动整理')
    autoLayout()
    return
  }
  void fitView({ duration: 200, padding: 0.24, maxZoom: 0.95, minZoom: 0.45 })
}

const resetZoom = () => { void zoomTo(1, { duration: 150 }) }

const revealNode = (nodeId: string | null) => {
  if (!nodeId) return
  const n = vfNodes.value.find((item) => item.id === nodeId)
  if (!n) return
  void setCenter(n.position.x + NODE_WIDTH / 2, n.position.y + NODE_HEIGHT / 2, {
    zoom: viewport.value?.zoom || 0.95,
    duration: window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 200
  })
}

// 面板改变可用宽度时只调整视口。fitCanvas 可能重排节点，不可在此调用。
let stageObserver: ResizeObserver | undefined
let frame = 0
onMounted(() => {
  if (!stageRef.value) return
  let width = stageRef.value.clientWidth
  stageObserver = new ResizeObserver(([entry]) => {
    const next = entry.contentRect.width
    const resized = Math.abs(next - width) > 1
    width = next
    if (!resized || !next || !vfNodes.value.length) return
    cancelAnimationFrame(frame)
    frame = requestAnimationFrame(() => {
      if (selectedNodeId.value) revealNode(selectedNodeId.value)
      else void fitView({ duration: 0, padding: 0.18, maxZoom: 0.95, minZoom: 0.35 })
    })
  })
  stageObserver.observe(stageRef.value)
})
onUnmounted(() => {
  stageObserver?.disconnect()
  cancelAnimationFrame(frame)
})

const onEdgeBranchChange = () => {
  if (!selectedEdge.value) return
  const b = selectedEdge.value.data?.branch || ''
  selectedEdge.value.sourceHandle = b === 'BODY' || b === 'DONE' ? b : 'out'
  dirty.value = true
}

const addSpiderExtractor = () => {
  if (!selectedNode.value) return
  if (!Array.isArray(selectedNode.value.data.params.extractors)) selectedNode.value.data.params.extractors = []
  const names = new Set(selectedNode.value.data.params.extractors.map((e: any) => e.name))
  let name = 'items'
  let suffix = 2
  while (names.has(name)) name = `items_${suffix++}`
  selectedNode.value.data.params.extractors.push({ name, mode: 'CSS', expr: '', multiple: true })
  dirty.value = true
}

const spiderUserAgent = computed({
  get: () => {
    const params = selectedNode.value?.data.params || {}
    if (params.userAgent) return params.userAgent
    let headers = params.headers || {}
    if (typeof headers === 'string') {
      try { headers = JSON.parse(headers) } catch { headers = {} }
    }
    const existing = Object.entries(headers || {}).find(([key]) => key.toLowerCase() === 'user-agent')
    return existing?.[1] || DEFAULT_SPIDER_USER_AGENT
  },
  set: (value: string) => {
    if (!selectedNode.value) return
    selectedNode.value.data.params.userAgent = value
    dirty.value = true
  }
})

const applyVarJson = () => {
  if (!selectedNode.value) return
  variableDrafts[selectedNode.value.id] = varJsonStr.value
  dirty.value = true
  try {
    selectedNode.value.data.params.vars = parseVariableJson(varJsonStr.value)
  } catch {
    // Keep invalid drafts visible; saving and running explain how to correct them.
  }
}

// ==================== 序列化与后端数据互转 ====================
// 老流程可能只在打开时自动伸展布局。仅改名时保留原坐标和未指定的端口。
type CanvasPosition = { x: number; y: number }
const initialLayout = new Map<string, { saved: CanvasPosition | null; shown: CanvasPosition }>()
const initialPorts = new Map<string, { sourcePort: string | null; targetPort: string | null }>()
const positionForSave = (n: Node) => {
  const initial = initialLayout.get(n.id)
  if (initial && initial.shown.x === n.position.x && initial.shown.y === n.position.y) return initial.saved
  return { x: Math.round(n.position.x), y: Math.round(n.position.y) }
}
const serializeGraph = () => {
  if (mode.value === 'spider') {
    return {
      version: '1.0',
      nodes: vfNodes.value.map((n) => ({
        id: n.id,
        type: n.data.type,
        label: n.data.label,
        position: { x: Math.round(n.position.x), y: Math.round(n.position.y) },
        params: n.data.params || {}
      })),
      edges: vfEdges.value.map((e) => ({
        id: e.id,
        source: e.source,
        target: e.target,
        branch: e.data?.branch || '',
        condition: e.data?.condition || ''
      }))
    }
  }
  return {
    version: mode.value === 'etl' ? etlVersion.value : '1.0',
    ...(mode.value === 'etl' ? { engineMode: engineMode.value, jobMode: jobMode.value, blueGreenContext: blueGreenContext.value } : {}),
    nodes: vfNodes.value.map((n) => ({
      id: n.id,
      operatorKey: n.data.operatorKey,
      label: n.data.label,
      position: positionForSave(n),
      params: n.data.params || {}
    })),
    edges: vfEdges.value.map((e) => ({
      id: e.id,
      source: e.source,
      target: e.target,
      ...(initialPorts.get(e.id) || { sourcePort: 'out', targetPort: 'in' })
    }))
  }
}

const renderGraph = (data: any) => {
  etlFeedback.value = undefined
  Object.keys(runResultsMap).forEach((k) => delete runResultsMap[k])
  clearSelection()

  vfNodes.value = (data?.nodes || []).map((n: any) =>
    buildVfNode(
      n.id,
      mode.value === 'spider' ? n.type : n.operatorKey,
      n.label,
      n.position?.x ?? 90,
      n.position?.y ?? 140,
      n.params || {}
    )
  )

  vfEdges.value = (data?.edges || []).map((e: any) =>
    buildVfEdge(e.id || genEdgeId(), e.source, e.target, {
      sourceHandle: e.branch === 'BODY' || e.branch === 'DONE' ? e.branch : 'out',
      branch: e.branch || '',
      condition: e.condition || ''
    })
  )

  // 若旧数据节点坐标重叠或间距过密（例如旧版小节点示例流程），加载时自动以 Dagre 舒展排布
  if (vfNodes.value.length > 1 && hasOverlappingNodes()) {
    applyDagrePositions(false)
  }

  initialLayout.clear()
  initialPorts.clear()
  if (mode.value === 'etl') {
    vfNodes.value.forEach((node, index) => {
      initialLayout.set(node.id, { saved: data.nodes[index].position, shown: { ...node.position } })
    })
    for (const edge of data?.edges || []) {
      initialPorts.set(edge.id, { sourcePort: edge.sourcePort, targetPort: edge.targetPort })
    }
  }

  pendingInitialFit = true
  setTimeout(() => {
    if (pendingInitialFit) {
      pendingInitialFit = false
      void fitView({ duration: 220, padding: 0.24, maxZoom: 0.95, minZoom: 0.45 })
    }
  }, 220)
}

const toggleDrawer = (tab: 'preview' | 'validate' | 'logs') => {
  if (drawerOpen.value && drawerTab.value === tab) {
    drawerOpen.value = false
  } else {
    drawerTab.value = tab
    drawerOpen.value = true
    if (tab === 'logs' && mode.value !== 'realtime') loadInstances()
  }
}

// ==================== 校验 / 运行 / 调试 ====================
const applyNodeTraces = (res: any) => {
  Object.keys(runResultsMap).forEach((k) => delete runResultsMap[k])
  for (const nr of res.nodes || []) {
    runResultsMap[nr.nodeId] = nr
  }
  vfNodes.value.forEach((n) => {
    n.data.runResult = runResultsMap[n.id] || null
    n.data.hasValidationError = false
  })
  if (mode.value !== 'realtime') vfEdges.value.forEach((e) => {
    e.data.status = runResultsMap[e.target]?.status || ''
  })
  drawerTab.value = 'preview'
  drawerOpen.value = true
}

const applyValidation = (res: any) => {
  effectiveEngine.value = res.effectiveEngine || ''
  routeReason.value = res.routeReason || ''
  previewErrors.value = res.previewErrors || []
  validationPassed.value = res.valid
  validationErrors.value = [
    ...(res.graphErrors || []).map((m: string) => ({ nodeId: null, nodeLabel: '图结构', message: m })),
    ...(res.nodeErrors || [])
  ]
  const errSet = new Set((res.nodeErrors || []).map((e: any) => e.nodeId))
  vfNodes.value.forEach((n) => {
    n.data.hasValidationError = errSet.has(n.id)
  })
}

watch([engineMode, () => vfNodes.value.map(n => [n.id, n.data.params, n.data.label]),
  () => vfEdges.value.map(e => [e.source, e.target])], () => {
  if (mode.value === 'realtime') {
    Object.keys(runResultsMap).forEach(k => delete runResultsMap[k])
    for (const n of vfNodes.value) n.data.runResult = null
    for (const e of vfEdges.value) e.data.status = ''
  }
  if (mode.value !== 'spider' && (validationPassed.value || validationErrors.value.length)) {
    applyValidation({ valid: false })
  }
  if (!suppressAiRevisionBump && mode.value === 'etl') {
    bumpAiCanvasRevision()
  }
}, { deep: true })

// ==================== S4 离线 ETL AI 草稿基线、原子应用与撤销 ====================
const aiCanvasRevision = ref(1)
let suppressAiRevisionBump = false

const currentCanvasId = () => `etl:${taskId.value || 'new'}`

const pushAiCanvasSync = () => {
  syncEtlCanvasState({
    active: mode.value === 'etl',
    mode: mode.value,
    canvasId: currentCanvasId(),
    taskName: taskName.value,
    revision: aiCanvasRevision.value,
    dirty: dirty.value
  })
}

// 仅用于当前侧栏展示，不新增对外传输字段。
watch([() => vfNodes.value.length, () => vfEdges.value.length, inspectorTitle], ([nodes, edges, title]) => {
  aiStore.etlCanvas.nodeCount = nodes
  aiStore.etlCanvas.edgeCount = edges
  aiStore.etlCanvas.selection = title || ''
}, { immediate: true })

const bumpAiCanvasRevision = () => {
  aiCanvasRevision.value += 1
  pushAiCanvasSync()
}

watch(taskName, () => {
  if (!suppressAiRevisionBump && mode.value === 'etl') {
    bumpAiCanvasRevision()
  }
})

const openEtlAiDraft = () => {
  if (mode.value !== 'etl') return
  pushAiCanvasSync()
  openEtlDraftFromCanvas({ canvasId: currentCanvasId(), taskName: taskName.value })
}

const triggerUndoEtlAi = () => {
  const res = undoLastEtlAiApplyOnCanvas()
  if (res.ok) {
    message.success(res.message)
  } else {
    message.warning(res.message)
  }
}

const onQueryEtlSnapshot = (evt: Event) => {
  const detail = (evt as CustomEvent).detail
  if (!detail || mode.value !== 'etl') return
  detail.canvasId = currentCanvasId()
  detail.mode = mode.value
  detail.revision = aiCanvasRevision.value
  detail.dirty = dirty.value
  detail.selectedNodeId = selectedNodeId.value
  detail.dag = JSON.parse(JSON.stringify(serializeGraph()))
}

const onApplyEtlDraft = (evt: Event) => {
  const detail = (evt as CustomEvent).detail
  if (!detail || mode.value !== 'etl' || !detail.proposedDag) return
  const backupSnapshot = JSON.parse(JSON.stringify(serializeGraph()))
  const backupDirty = dirty.value
  const backupSelected = selectedNodeId.value
  suppressAiRevisionBump = true
  try {
    renderGraph(detail.proposedDag)
    if (backupSelected && vfNodes.value.some((n) => n.id === backupSelected)) {
      selectedNodeId.value = backupSelected
    }
    dirty.value = true
    aiCanvasRevision.value += 1
    detail.appliedRevision = aiCanvasRevision.value
    pushAiCanvasSync()
  } catch (e: any) {
    // 失败时原子恢复原画布与脏状态
    try {
      renderGraph(backupSnapshot)
      selectedNodeId.value = backupSelected
      dirty.value = backupDirty
    } catch {
      // ignore
    }
    detail.error = e?.message || '应用 AI 草稿失败，已原子恢复原画布'
  } finally {
    setTimeout(() => {
      suppressAiRevisionBump = false
    }, 0)
  }
}

const onUndoEtlDraft = (evt: Event) => {
  const detail = (evt as CustomEvent).detail
  if (!detail || mode.value !== 'etl' || !detail.beforeSnapshot) return
  suppressAiRevisionBump = true
  try {
    renderGraph(detail.beforeSnapshot)
    if (detail.beforeSelectedNodeId && vfNodes.value.some((n) => n.id === detail.beforeSelectedNodeId)) {
      selectedNodeId.value = detail.beforeSelectedNodeId
    }
    dirty.value = Boolean(detail.beforeDirty)
    aiCanvasRevision.value += 1
    pushAiCanvasSync()
  } catch (e: any) {
    detail.error = e?.message || '撤销 AI 修改失败'
  } finally {
    setTimeout(() => {
      suppressAiRevisionBump = false
    }, 0)
  }
}

const revealChecks = () => {
  drawerTab.value = 'validate'
  drawerOpen.value = true
  const issue = validationErrors.value.find(e => e.nodeId) || previewErrors.value[0]
  if (issue) focusNode(issue.nodeId)
}

const runValidate = async () => {
  if (mode.value === 'spider') return
  const url = mode.value === 'etl' ? '/etl/validate' : '/realtime/validate'
  applyValidation(await http.post(url, serializeGraph()))
  revealChecks()
}

const unknownNode = computed(() => mode.value === 'etl'
  ? vfNodes.value.find(n => !operatorIndex.value[n.data.operatorKey]) : undefined)

const saveTask = async () => {
  if (unknownNode.value) {
    const node = unknownNode.value
    focusNode(node.id)
    message.error(`「${node.data.label}」的算子 ${node.data.operatorKey} 不可用，未覆盖原流程。请替换或移除该节点。`)
    return false
  }
  if (!checkVariableDrafts()) return false
  saving.value = true
  try {
    const data = serializeGraph()
    if (mode.value === 'etl') {
      await http.put(`/etl/pipelines/${taskId.value}`, { name: taskName.value, description: taskDesc.value, dag: data, engineMode: engineMode.value })
    } else if (mode.value === 'realtime') {
      await http.put(`/realtime/jobs/${taskId.value}`, { name: taskName.value, dag: data })
    } else {
      await http.put(`/spider/flows/${taskId.value}`, { name: taskName.value, description: taskDesc.value, flow: data })
    }
    dirty.value = false
    void notifyPageRevision(Math.max(1, aiCanvasRevision.value), `${mode.value}:${taskId.value}`, { immediate: true })
    if (!running.value) message.success('已保存')
    return true
  } finally {
    saving.value = false
  }
}

const showEtlResult = (res: any, preview = false) => {
  const result = etlResult(res, preview)
  etlFeedback.value = result
  const blocked = res.validation && (!res.validation.valid || (preview && res.validation.previewErrors?.length))
  applyNodeTraces(blocked ? { nodes: [] } : res)
  if (res.validation) {
    applyValidation(res.validation)
    if (blocked) {
      revealChecks()
      return
    }
  }
  if (result.nodeId) focusNode(result.nodeId)
  if (result.level === 'info') {
    drawerTab.value = 'logs'
    message.info(result.text)
  }
}

const runEtlPreview = async () => {
  running.value = true
  try {
    const res: any = await http.post('/etl/preview', serializeGraph())
    showEtlResult(res, true)
  } finally { running.value = false }
}

const runEtlFull = async () => {
  running.value = true
  try {
    applyValidation(await http.post('/etl/validate', serializeGraph()))
    if (!validationPassed.value) {
      revealChecks()
      return
    }
    if (!(await saveTask())) return
    const res: any = await http.post(`/etl/pipelines/${taskId.value}/run`, null, { timeout: 0 })
    showEtlResult(res)
    loadInstances()
  } finally { running.value = false }
}

const refreshRtMetrics = async () => {
  if (mode.value !== 'realtime') return
  try {
    const rec: any = await http.get(`/realtime/jobs/${taskId.value}`)
    rtStatus.value = rec.status
    rtExecutionId.value = rec.executionId
    rtMetrics.value = rec.liveMetrics || rtMetrics.value
  } catch { /* ignore */ }
}

const startRtJob = async () => {
  running.value = true
  try {
    if (!(await validateStream()) || !(await saveTask())) return
    await http.post(`/realtime/jobs/${taskId.value}/start`)
    message.success('实时流作业已启动')
    drawerTab.value = 'logs'
    drawerOpen.value = true
    await refreshRtMetrics()
  } finally { running.value = false }
}

const stopRtJob = async () => {
  running.value = true
  try {
    await http.post(`/realtime/jobs/${taskId.value}/stop`, { executionId: rtExecutionId.value })
    message.success('已请求停止，等待执行节点确认')
    await refreshRtMetrics()
  } finally { running.value = false }
}

const validateStream = async () => {
  applyValidation(await http.post('/realtime/validate', serializeGraph()))
  if (!validationPassed.value) {
    rtTestOpen.value = false
    revealChecks()
    return false
  }
  return true
}

const runRtLocalTrace = async () => {
  if (!checkSample()) return
  simLoading.value = true
  try {
    if (!(await validateStream())) return
    const res: any = await http.post('/realtime/preview', {
      sourceNodeId: simSourceId.value,
      dag: serializeGraph(),
      jsonMessage: simJson.value
    })
    rtTestOpen.value = false
    applyNodeTraces(res)
    if (res.success) message.success(`逐节点试跑完成（${res.totalDurationMs} ms），点击任意节点查看中间数据`)
    else {
      const failed = res.nodes.find((n: any) => n.status === 'FAILED')
      if (failed) focusNode(failed.nodeId)
      message.error(res.errorMessage || '试跑失败')
    }
  } finally { simLoading.value = false }
}

const sendToRealKafka = async () => {
  if (!checkSample()) return
  simLoading.value = true
  try {
    if (!(await validateStream()) || !(await saveTask())) return
    const res: any = await http.post(`/realtime/jobs/${taskId.value}/simulate`, {
      jsonMessage: simJson.value,
      sourceNodeId: simSourceId.value,
      sendViaKafka: true
    })
    rtTestOpen.value = false
    drawerTab.value = 'logs'
    drawerOpen.value = true
    message.success(`已推送至 Kafka Topic: ${res.topic || ''}`)
    setTimeout(refreshRtMetrics, 1000)
  } finally { simLoading.value = false }
}

const debugSpider = async () => {
  if (!checkVariableDrafts()) return
  running.value = true
  try {
    const res: any = await http.post('/spider/debug', serializeGraph())
    spiderLogs.value = res.logs || []
    spiderOutputs.value = res.outputs || []
    drawerTab.value = 'preview'
    drawerOpen.value = true
    if (res.success) message.success(`调试成功，提取 ${spiderOutputs.value.length} 条记录`)
    else message.error(res.error || '调试失败')
  } finally { running.value = false }
}

const runSpider = async () => {
  running.value = true
  try {
    if (!(await saveTask())) return
    const res: any = await http.post(`/spider/flows/${taskId.value}/run`)
    spiderLogs.value = res.logs || []
    spiderOutputs.value = res.outputs || []
    drawerTab.value = 'preview'
    drawerOpen.value = true
    loadInstances()
    if (res.success) message.success(`运行完成（实例 #${res.instanceId}），提取 ${spiderOutputs.value.length} 条`)
    else message.error(res.error || '运行失败')
  } finally { running.value = false }
}

const saveSchedule = async (payload: { scheduleType: string; scheduleExpr: string; enabled: boolean }) => {
  scheduleForm.scheduleType = payload.scheduleType
  scheduleForm.scheduleExpr = payload.scheduleExpr
  scheduleForm.enabled = payload.enabled
  scheduleSaving.value = true
  try {
    const url = mode.value === 'etl' ? `/etl/pipelines/${taskId.value}/schedule` : `/spider/flows/${taskId.value}/schedule`
    await http.post(url, payload)
    message.success('调度策略已更新')
    scheduleOpen.value = false
  } finally {
    scheduleSaving.value = false
  }
}

const loadInstances = async () => {
  if (mode.value === 'realtime') return
  const taskType = mode.value === 'etl' ? 'ETL' : 'SPIDER'
  instances.value = (await http.get('/tasks/instances', { params: { taskType, taskId: taskId.value } })) as any
}

const viewInstanceLogs = async (instId: number) => {
  currentLogInstId.value = instId
  instanceLogs.value = (await http.get(`/tasks/instances/${instId}/logs`)) as any
  logsModalOpen.value = true
}

const diagnoseCurrentCanvasInstance = () => {
  if (!currentLogInstId.value) return
  logsModalOpen.value = false
  openInstanceDiagnosisFromPage({
    instanceId: currentLogInstId.value,
    taskId: taskId.value,
    taskType: mode.value === 'spider' ? 'SPIDER' : 'ETL',
    taskName: taskName.value
  })
}

const onCanvasAiOpenInstanceLogs = (evt: Event) => {
  const detail = (evt as CustomEvent).detail
  if (!detail?.instanceId) return
  detail.handled = true
  viewInstanceLogs(Number(detail.instanceId))
}

const rerunInstance = async (instId: number) => {
  running.value = true
  try {
    const res: any = await http.post(`/tasks/instances/${instId}/rerun`, null, { timeout: 0 })
    if (mode.value === 'etl') showEtlResult(res)
    else {
      spiderLogs.value = res.logs || []
      spiderOutputs.value = res.outputs || []
    }
    loadInstances()
    if (mode.value === 'spider') res.success ? message.success('重跑完成') : message.error(res.error || '重跑失败')
  } finally { running.value = false }
}

const focusNode = (nodeId: string | null) => {
  if (!nodeId) return
  selectedEdgeId.value = null
  selectedNodeId.value = nodeId
  revealNode(nodeId)
}

// Switching between canvas IDs reuses the route record, but replaces the graph.
onBeforeRouteUpdate((to, from) => {
  if (to.path === from.path || !dirty.value) return true
  return new Promise<boolean>(resolve => {
    Modal.confirm({
      title: '切换流程会丢失未保存的改动',
      content: '如需保留改动，请先留在当前流程并保存。',
      okText: '放弃改动并切换',
      okType: 'danger',
      cancelText: '留在当前流程',
      autoFocusButton: 'cancel',
      onOk: () => resolve(true),
      onCancel: () => resolve(false)
    })
  })
})

const goBack = () => {
  if (dirty.value) {
    Modal.confirm({
      title: '画布存在未保存的改动',
      content: '是否先保存再返回任务列表？',
      okText: '保存并返回',
      cancelText: '直接返回',
      onOk: async () => {
        if (!(await saveTask())) return
        router.push({ name: 'pipelines', query: { mode: mode.value } })
      },
      onCancel: () => {
        router.push({ name: 'pipelines', query: { mode: mode.value } })
      }
    })
  } else {
    router.push({ name: 'pipelines', query: { mode: mode.value } })
  }
}

const onKeyDown = (e: KeyboardEvent) => {
  const tag = (document.activeElement?.tagName || '').toLowerCase()
  const isTyping = tag === 'input' || tag === 'textarea' || tag === 'select' || (document.activeElement as HTMLElement)?.isContentEditable
  if ((e.target as HTMLElement)?.closest('.omni-ai-rail, .float-inspector, .ant-select-dropdown, .ant-popover, .ant-modal-wrap')) return
  if (isTyping) return

  if (e.key === 'Delete' || e.key === 'Backspace') {
    if (selectedNodeId.value || selectedEdgeId.value) {
      e.preventDefault()
      deleteSelected()
    }
  } else if (e.key === 'Escape') {
    contextMenu.value = null
    clearSelection()
    if (!palettePinned.value) closePalette()
  } else if (e.ctrlKey || e.metaKey) {
    const k = e.key.toLowerCase()
    if (k === 'c') { e.preventDefault(); copySelection() }
    else if (k === 'v') { e.preventDefault(); pasteClipboard() }
    else if (k === 'd' && selectedNodeId.value) { e.preventDefault(); duplicateNode(selectedNodeId.value) }
    else if (k === 's') { e.preventDefault(); void saveTask() }
  }
}

const REALTIME_ETL_CATEGORY_BUCKETS: Array<{ category: string; label: string; keys: string[] }> = [
  {
    category: 'IO',
    label: '数据输入输出',
    keys: [
      'rt_kafka_source',
      'rt_rabbitmq_source',
      'rt_ws_source',
      'rt_dynamic_table_sink',
      'rt_table_sink',
      'rt_kafka_sink',
      'rt_rabbitmq_sink',
      'rt_ws_sink'
    ]
  },
  {
    category: 'TRANSFORM',
    label: '数据转换',
    keys: ['rt_filter', 'rt_json_split', 'rt_json_extract', 'rt_json_flatten', 'case_convert', 'regex_replace']
  },
  {
    category: 'CLEAN',
    label: '数据清洗',
    keys: ['clean_fill', 'clean_replace', 'clean_transform', 'clean_add_col', 'clean_drop_col']
  },
  {
    category: 'SECURITY',
    label: '数据安全',
    keys: ['sec_mask', 'sec_md5', 'sec_base64', 'sec_hex', 'sec_sm4']
  }
]

const REALTIME_HIDDEN_LEGACY_KEYS = new Set(['rt_ontology_track_sink'])

const normalizeRealtimeOperatorGroups = (rawGroups: any[]): any[] => {
  const opByKey = new Map<string, any>()
  const rawOrder: any[] = []
  for (const grp of rawGroups || []) {
    for (const op of grp.operators || []) {
      if (REALTIME_HIDDEN_LEGACY_KEYS.has(op.operatorKey)) continue
      opByKey.set(op.operatorKey, op)
      rawOrder.push(op)
    }
  }
  const used = new Set<string>()
  const groups: any[] = []

  for (const bucket of REALTIME_ETL_CATEGORY_BUCKETS) {
    const ops: any[] = []
    for (const key of bucket.keys) {
      const op = opByKey.get(key)
      if (op) {
        used.add(key)
        ops.push({ ...op, category: bucket.category, categoryLabel: bucket.label })
      }
    }
    if (ops.length) {
      groups.push({ category: bucket.category, label: bucket.label, operators: ops })
    }
  }

  // 兜底保留未映射的新增实时算子
  const extras = new Map<string, any>()
  for (const op of rawOrder) {
    if (used.has(op.operatorKey)) continue
    const cat = op.category || 'OTHER'
    const label = op.categoryLabel || '其他算子'
    if (!extras.has(cat)) extras.set(cat, { category: cat, label, operators: [] })
    extras.get(cat).operators.push(op)
  }
  return [...groups, ...extras.values()]
}

let canvasDisposed = false
const canvasPageSubscriptions: Array<() => void> = []
let mountedCanvasRoute: RouteKey | undefined
onMounted(async () => {
  window.addEventListener('keydown', onKeyDown)

  const [ds, fls] = await Promise.all([http.get('/datasources'), http.get('/files')])
  if (canvasDisposed) return
  datasources.value = ds as any
  fileResources.value = fls as any

  if (mode.value === 'etl') {
    const [groups, resources] = await Promise.all([
      http.get('/etl/operators'), http.get('/service/resources').catch(() => [])
    ])
    if (canvasDisposed) return
    operatorGroups.value = groups as any
    registeredResources.value = resources as any
    activeCats.value = []
    const rec: any = await http.get(`/etl/pipelines/${taskId.value}`)
    if (canvasDisposed) return
    taskName.value = rec.name
    taskDesc.value = rec.description || ''
    engineMode.value = (rec.engine_mode || rec.dag?.engineMode || 'AUTO') as 'AUTO' | 'FLINK' | 'LOCAL'
    scheduleForm.scheduleType = rec.schedule_type || 'MANUAL'
    scheduleForm.scheduleExpr = rec.schedule_expr || ''
    scheduleForm.enabled = Boolean(rec.enabled)
    etlVersion.value = rec.dag?.version ?? '1.0'
    jobMode.value = rec.dag?.jobMode
    blueGreenContext.value = rec.dag?.blueGreenContext
    renderGraph(rec.dag)
    if (unknownNode.value) {
      focusNode(unknownNode.value.id)
      await runValidate()
    }
    if (canvasDisposed) return
    loadInstances()
  } else if (mode.value === 'realtime') {
    const rawRtOps = (await http.get('/realtime/operators')) as any
    if (canvasDisposed) return
    operatorGroups.value = normalizeRealtimeOperatorGroups(rawRtOps)
    activeCats.value = []
    const rec: any = await http.get(`/realtime/jobs/${taskId.value}`)
    if (canvasDisposed) return
    taskName.value = rec.name
    rtStatus.value = rec.status
    rtExecutionId.value = rec.executionId
    rtMetrics.value = rec.liveMetrics || { inCount: 0, outCount: 0, errCount: 0, recentLogs: [] }
    renderGraph(rec.dag)
    pollTimer = window.setInterval(refreshRtMetrics, 3000)
  } else {
    spiderFlowList.value = (await http.get('/spider/flows')) as any
    if (canvasDisposed) return
    const rec: any = await http.get(`/spider/flows/${taskId.value}`)
    if (canvasDisposed) return
    taskName.value = rec.name
    taskDesc.value = rec.description || ''
    engineMode.value = (rec.engine_mode || 'AUTO') as 'AUTO' | 'FLINK' | 'LOCAL'
    scheduleForm.scheduleType = rec.schedule_type || 'MANUAL'
    scheduleForm.scheduleExpr = rec.schedule_expr || ''
    scheduleForm.enabled = Boolean(rec.enabled)
    renderGraph(rec.flow)
    loadInstances()
  }
  dirty.value = false
  pushAiCanvasSync()
  const mountCanvasAdapter = () => {
    const canvasRouteKey: RouteKey = mode.value === 'realtime' ? 'realtime.canvas' : mode.value === 'spider' ? 'spider.canvas' : 'etl.canvas'
    mountedCanvasRoute = canvasRouteKey
    void registerPageAdapter({
      routeKey: canvasRouteKey,
      targetRef: `${mode.value}:${taskId.value}`,
      revision: Math.max(1, aiCanvasRevision.value),
      priority: 'view',
      capabilities: ['get_context', 'get_selection', 'get_canvas_state', 'get_form_state', 'focus_node', 'highlight', 'apply_draft', 'open_dialog', 'show_result'],
      getContext: () => ({
        mode: mode.value,
        id: taskId.value,
        name: taskName.value,
        engineMode: engineMode.value,
        nodeCount: vfNodes.value.length,
        edgeCount: vfEdges.value.length,
        dirty: dirty.value,
        revision: Math.max(1, aiCanvasRevision.value),
        selectedNodeId: selectedNodeId.value || null,
        selectedNodeLabel: selectedNode.value?.data?.label || null
      }),
      onCommand: async (action, args) => {
        if (action === 'get_selection') {
          const node = selectedNodeId.value ? vfNodes.value.find(n => n.id === selectedNodeId.value) : null
          return {
            selection: node ? [{ id: node.id, label: node.data?.label, operatorKey: node.data?.operatorKey || node.data?.type }] : []
          }
        }
        if (action === 'get_canvas_state') {
          const revision = aiCanvasRevision.value
          const snapshot: any = mode.value === 'etl'
            ? await http.post('/ai/v2/canvas-snapshots', serializeGraph())
            : null
          if (revision !== aiCanvasRevision.value) return { status: 'stale' }
          return {
            ...(snapshot ? { dagRef: snapshot.dagRef } : {}),
            nodes: vfNodes.value.slice(0, 60).map(n => ({ id: n.id, params: n.id === selectedNodeId.value ? n.data?.params : undefined, label: n.data?.label, operatorKey: n.data?.operatorKey || n.data?.type })),
            edges: vfEdges.value.slice(0, 100).map(e => ({ source: e.source, target: e.target })),
            dirty: dirty.value
          }
        }
        if (action === 'get_form_state') {
          const node = selectedNodeId.value ? vfNodes.value.find(n => n.id === selectedNodeId.value) : null
          return {
            form: {
              name: taskName.value,
              description: taskDesc.value,
              engineMode: engineMode.value,
              selectedNodeId: selectedNodeId.value || null,
              selectedNodeConfig: node?.data?.params || {}
            }
          }
        }
        if (action === 'focus_node' || action === 'highlight') {
          const nid = String(args?.nodeId || args?.targetId || String(args?.targetRef || '').replace(/^node:/, ''))
          const exists = vfNodes.value.find(n => n.id === nid)
          if (!exists) return { status: 'failed', message: `未找到节点: ${nid}` }
          selectedNodeId.value = nid
          void fitView({ nodes: [nid], duration: 240, padding: 0.4, maxZoom: 1.0 })
          return { selection: [nid] }
        }
        if (action === 'apply_draft') {
          const beforeSnapshot = JSON.parse(JSON.stringify(serializeGraph()))
          const beforeDirty = dirty.value
          const beforeSelectedNodeId = selectedNodeId.value
          const draftPayload = args?.draftPayload || args?.draft || {}
          if (draftPayload.name) taskName.value = String(draftPayload.name)
          if (draftPayload.description !== undefined) taskDesc.value = String(draftPayload.description)
          if (draftPayload.engineMode) engineMode.value = String(draftPayload.engineMode) as any
          if (Array.isArray(draftPayload.nodes) && Array.isArray(draftPayload.edges)) {
            renderGraph({ nodes: draftPayload.nodes, edges: draftPayload.edges })
          }
          dirty.value = true
          aiCanvasRevision.value++
          if (mode.value === 'etl' && Array.isArray(draftPayload.nodes) && Array.isArray(draftPayload.edges)) {
            pushAiCanvasSync()
            aiStore.etlCanvas.lastUndoUnit = {
              undoId: String(args.draftRef), canvasId: currentCanvasId(), appliedRevision: aiCanvasRevision.value,
              beforeSnapshot, beforeDirty, beforeSelectedNodeId
            }
          }
          void notifyPageRevision(aiCanvasRevision.value, `${mode.value}:${taskId.value}`, { immediate: true })
          return { applied: true, persisted: false, revision: aiCanvasRevision.value }
        }
        if (action === 'open_dialog' && args?.panel === 'schedule' && mode.value !== 'realtime') {
          scheduleOpen.value = true
          return { shown: true, panel: 'schedule' }
        }
        if (action === 'show_result') {
          const match = /^task:(\d+)$/.exec(String(args?.resultRef || ''))
          if (match && mode.value !== 'realtime') {
            await loadInstances()
            const id = Number(match[1])
            if (!instances.value.some((row: any) => Number(row.id) === id)) return { status: 'stale' }
            await viewInstanceLogs(id)
            return { shown: true, instanceId: id }
          }
        }
        return { status: 'unsupported' }
      }
    })
  }
  mountCanvasAdapter()
  // These watches are created after asynchronous initialization, outside the setup scope.
  canvasPageSubscriptions.push(watch(aiCanvasRevision, (rev) => {
    const safeRev = Math.max(1, rev)
    const targetRef = `${mode.value}:${taskId.value}`
    setLocalPageRevision(safeRev, targetRef)
    if (aiStore.sidebarOpen || aiV2State.runState === 'running') {
      void notifyPageRevision(safeRev, targetRef)
    }
  }))
  canvasPageSubscriptions.push(watch(() => aiStore.sidebarOpen, (open) => {
    if (open) {
      void notifyPageRevision(Math.max(1, aiCanvasRevision.value), `${mode.value}:${taskId.value}`, { immediate: true })
    }
  }))
  window.addEventListener('omni:ai-open-instance-logs', onCanvasAiOpenInstanceLogs)
  window.addEventListener('omni:ai-query-etl-snapshot', onQueryEtlSnapshot)
  window.addEventListener('omni:ai-apply-etl-draft', onApplyEtlDraft)
  window.addEventListener('omni:ai-undo-etl-draft', onUndoEtlDraft)
})

onUnmounted(() => {
  window.removeEventListener('omni:ai-open-instance-logs', onCanvasAiOpenInstanceLogs)
  window.removeEventListener('omni:ai-query-etl-snapshot', onQueryEtlSnapshot)
  window.removeEventListener('omni:ai-apply-etl-draft', onApplyEtlDraft)
  window.removeEventListener('omni:ai-undo-etl-draft', onUndoEtlDraft)
  canvasDisposed = true
  for (const stop of canvasPageSubscriptions) stop()
  if (mountedCanvasRoute) void unregisterPageAdapter(mountedCanvasRoute)
  syncEtlCanvasState({ active: false, mode: '', canvasId: '', revision: 0, dirty: false })
  if (pollTimer) clearInterval(pollTimer)
  if (noticeTimer) clearTimeout(noticeTimer)
  window.removeEventListener('keydown', onKeyDown)
})
</script>

<style scoped>
.canvas-shell {
  display: flex;
  flex-direction: column;
  height: calc(100vh - var(--header-height, 56px));
  background: var(--color-background);
  border: none;
  border-radius: 0;
  overflow: hidden;
  position: relative;
  box-shadow: none;
}

.canvas-topbar {
  height: 48px;
  padding: 0 16px;
  border-bottom: 1px solid var(--color-border);
  display: flex;
  justify-content: space-between;
  align-items: center;
  background: var(--color-surface-1);
  z-index: 15;
}

.topbar-group {
  display: flex;
  align-items: center;
  gap: 8px;
}

.topbar-back-btn {
  padding: 4px 8px;
  color: var(--text-secondary);
}

.topbar-back-btn:hover {
  color: var(--text-primary);
}

.topbar-divider {
  width: 1px;
  height: 18px;
  background: var(--color-border);
  margin: 0 2px;
}

.inline-title-input {
  width: 240px;
  font-weight: 600;
  font-size: 14px;
  color: var(--text-primary);
  padding: 2px 8px;
  border-radius: 6px;
}

.inline-title-input:hover,
.inline-title-input:focus {
  background: var(--color-surface-2);
}

.dirty-dot {
  font-size: 11px;
  color: var(--color-warning);
  font-weight: 500;
  padding: 2px 8px;
  border-radius: 6px;
  background: rgba(229, 160, 13, 0.1);
  border: 1px solid rgba(229, 160, 13, 0.24);
}

.canvas-stage {
  flex: 1;
  position: relative;
  background: var(--color-background);
  min-height: 0;
  overflow: hidden;
}

:deep(.vue-flow__edge:hover) .pf-edge-insert {
  opacity: 1 !important;
  transform: scale(1) !important;
}

:deep(.pf-minimap) {
  right: 0;
  bottom: 0;
  width: 164px;
  height: 102px;
  border: 1px solid var(--color-border-strong);
  border-radius: 10px;
  background: var(--color-surface-0);
  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.45);
}

.canvas-notice {
  position: absolute;
  top: 14px;
  left: 50%;
  transform: translateX(-50%);
  background: var(--color-surface-2);
  border: 1px solid var(--color-border-strong);
  color: var(--text-primary);
  font-size: 12px;
  padding: 6px 14px;
  border-radius: 8px;
  z-index: 30;
  pointer-events: none;
  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.45);
}

/* 左侧居中竖向图标轨 */
.canvas-rail {
  position: absolute;
  left: 14px;
  top: 50%;
  transform: translateY(-50%);
  z-index: 20;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  padding: 6px;
  border: 1px solid var(--color-border-strong);
  border-radius: 12px;
  background: var(--color-surface-1);
  box-shadow: 0 12px 32px rgba(0, 0, 0, 0.45);
}

.rail-btn {
  width: 34px;
  height: 34px;
  display: grid;
  place-items: center;
  padding: 0;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: var(--text-muted);
  font-size: 15px;
  cursor: pointer;
  transition: background-color 150ms var(--ease-out), color 150ms var(--ease-out), border-color 150ms var(--ease-out);
}

.rail-btn:hover {
  background: var(--color-surface-3);
  color: var(--text-primary);
}

.rail-btn.active {
  border-color: var(--color-border-strong);
  background: var(--color-surface-3);
  color: var(--color-secondary);
}

.rail-divider {
  width: 20px;
  height: 1px;
  margin: 2px 0;
  background: var(--color-border);
}

/* 左下角缩放控件 */
.canvas-zoom {
  position: absolute;
  left: 14px;
  z-index: 22;
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 4px;
  border: 1px solid var(--color-border-strong);
  border-radius: 8px;
  background: var(--color-surface-1);
  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.45);
  transition: bottom 180ms var(--ease-out);
}

.canvas-zoom button {
  width: 28px;
  height: 28px;
  display: grid;
  place-items: center;
  padding: 0;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--text-muted);
  font-size: 13px;
  cursor: pointer;
}

.canvas-zoom button:hover {
  background: var(--color-surface-3);
  color: var(--text-primary);
}

.canvas-zoom .zoom-value {
  width: auto;
  min-width: 42px;
  padding: 0 4px;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--text-secondary);
}

.float-palette {
  position: absolute;
  width: 272px;
  max-height: calc(100% - 88px);
  background: var(--color-surface-1);
  border: 1px solid var(--color-border-strong);
  border-radius: 12px;
  box-shadow: 0 16px 40px rgba(0, 0, 0, 0.5);
  display: flex;
  flex-direction: column;
  z-index: 24;
  overflow: hidden;
}

.pf-context-menu {
  position: absolute;
  min-width: 176px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border-strong);
  border-radius: 10px;
  padding: 4px;
  box-shadow: 0 16px 40px rgba(0, 0, 0, 0.5);
  z-index: 35;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.ctx-item {
  border: none;
  background: transparent;
  padding: 7px 10px;
  border-radius: 6px;
  font-size: 12.5px;
  color: var(--text-secondary);
  text-align: left;
  cursor: pointer;
  display: flex;
  align-items: center;
  gap: 8px;
}

.ctx-item:hover {
  background: var(--color-surface-3);
  color: var(--text-primary);
}

.ctx-item.danger {
  color: #e57376;
}
.ctx-item.danger:hover {
  background: rgba(229, 72, 77, 0.12);
  color: var(--color-destructive);
}

.ctx-sep {
  height: 1px;
  background: var(--color-border);
  margin: 4px;
}

.float-inspector {
  position: absolute;
  right: 14px;
  top: 14px;
  bottom: 14px;
  width: min(424px, calc(100% - 28px));
  max-height: calc(100% - 28px);
  min-height: 144px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border-strong);
  border-radius: 12px;
  box-shadow: 0 16px 40px rgba(0, 0, 0, 0.5);
  display: flex;
  flex-direction: column;
  z-index: 27;
  overflow: hidden;
}

.float-header {
  padding: 10px 12px;
  border-bottom: 1px solid var(--color-border);
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.float-title {
  font-weight: 600;
  font-size: 13px;
  color: var(--text-primary);
}

.palette-body {
  flex: 1;
  overflow-y: auto;
  padding: 4px 6px 12px;
}

.inspector-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: 58px;
  padding: 8px 12px 8px 20px;
  border-bottom: 1px solid var(--color-border);
  flex-shrink: 0;
}

.inspector-heading, .inspector-actions { display: flex; align-items: center; gap: 8px; }
.inspector-heading { font-size: 14px; font-weight: 600; color: var(--text-primary); }
.inspector-heading > .anticon { color: var(--color-secondary); }
.inspector-actions { gap: 2px; }
.inspector-actions :deep(.ant-btn) { width: 36px; height: 36px; }

.inspector-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
  padding: 20px;
}

.inspector-node-kind { display: flex; align-items: center; gap: 12px; }
.inspector-node-kind > div { min-width: 0; }
.inspector-node-icon {
  width: 44px;
  height: 44px;
  flex-shrink: 0;
  display: grid;
  place-items: center;
  border: 1px solid var(--color-border-strong);
  border-radius: 10px;
  background: var(--color-surface-3);
  color: var(--color-secondary);
  font-size: 21px;
}
.inspector-category { display: block; font-size: 12px; line-height: 1.5; color: var(--text-muted); }
.inspector-node-kind h2 { margin: 2px 0 0; font-size: 19px; line-height: 1.4; font-weight: 600; overflow-wrap: anywhere; }
.inspector-description { margin: 14px 0; color: var(--text-secondary); font-size: 13px; line-height: 1.7; overflow-wrap: anywhere; }
.inspector-ports { display: flex; align-items: center; flex-wrap: wrap; gap: 10px 20px; font-size: 12px; color: var(--text-muted); }
.inspector-ports > span { display: inline-flex; align-items: center; gap: 6px; }
.inspector-ports b { font-weight: 600; color: var(--text-secondary); font-variant-numeric: tabular-nums; }
.port-dot { width: 7px; height: 7px; border: 1px solid var(--color-secondary); border-radius: 50%; }
.port-dot.output { background: var(--color-secondary); }
.inspector-ports .inspector-error-status { color: var(--status-warn); }

.float-inspector :deep(.parameter-section), .spider-parameter-form, .node-connections {
  border-top: 1px solid var(--color-border);
  margin-top: 24px;
  padding-top: 20px;
}
.float-inspector :deep(.parameter-section-heading) {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px 12px;
  margin-bottom: 16px;
  color: var(--text-primary);
  font-size: 14px;
  line-height: 1.5;
  font-weight: 600;
}
.float-inspector :deep(.parameter-count), .parameter-optional { color: var(--text-muted); font-size: 12px; font-weight: 400; }
.float-inspector :deep(.ant-form-item) { margin-bottom: 18px; }
.float-inspector :deep(.ant-form-item:last-child) { margin-bottom: 0; }
.float-inspector :deep(.ant-form-item-label) { padding-bottom: 7px; }
.float-inspector :deep(.ant-form-item-label > label) { color: var(--text-secondary); font-size: 13px; height: auto; line-height: 1.5; }
.float-inspector :deep(.ant-input), .float-inspector :deep(.ant-input-affix-wrapper), .float-inspector :deep(.ant-input-number), .float-inspector :deep(.ant-select-selector) {
  background: var(--color-surface-2);
  border-color: var(--color-border-strong);
  border-radius: var(--radius-sm);
  font-size: 14px;
}
.float-inspector :deep(.ant-input:not(textarea)), .float-inspector :deep(.ant-input-affix-wrapper), .float-inspector :deep(.ant-input-number), .float-inspector :deep(.ant-select-single .ant-select-selector) { min-height: 38px; }
.float-inspector :deep(.ant-input-affix-wrapper .ant-input) { min-height: auto; }
.float-inspector :deep(.ant-input-number-input) { height: 36px; }
.float-inspector :deep(.ant-input-number) { width: 100%; }
.float-inspector :deep(.ant-select-single) { height: 38px; }
.float-inspector :deep(.ant-select-single .ant-select-selection-item), .float-inspector :deep(.ant-select-single .ant-select-selection-placeholder) { line-height: 36px; }
.float-inspector :deep(.ant-input::placeholder), .float-inspector :deep(.ant-select-selection-placeholder) { color: var(--text-muted); }
.float-inspector :deep(.ant-form-item-extra), .float-inspector :deep(.ant-form-item-explain) { margin-top: 6px; font-size: 12px; line-height: 1.65; }
.float-inspector :deep(.ant-form-item-extra) { color: var(--text-muted); }
.float-inspector :deep(.parameter-code) { font-family: var(--font-mono); font-size: 13px; line-height: 1.75; padding: 10px 12px; tab-size: 2; }
.float-inspector :deep(.parameter-switch) { display: flex; align-items: center; gap: 10px; min-height: 38px; font-size: 13px; color: var(--text-muted); }
.float-inspector :deep(.advanced-section > summary), .node-connections > summary { cursor: pointer; min-height: 32px; color: var(--text-secondary); font-size: 13px; }
.float-inspector :deep(.advanced-section > summary) { display: list-item; }
.float-inspector :deep(.advanced-section > summary .parameter-count) { float: right; }
.float-inspector :deep(.advanced-section:not([open]) > summary) { margin-bottom: 0; }
.float-inspector :deep(.parameter-empty) { padding: 20px 14px; text-align: center; background: var(--color-surface-2); border-radius: 8px; color: var(--text-secondary); }
.float-inspector :deep(.parameter-empty > .anticon) { display: block; margin-bottom: 12px; font-size: 24px; color: var(--color-secondary); }
.float-inspector :deep(.parameter-empty strong) { display: block; font-size: 13px; font-weight: 500; }
.float-inspector :deep(.parameter-empty p) { margin: 6px auto 0; max-width: 30em; font-size: 12px; line-height: 1.7; color: var(--text-muted); }

.spider-config-tabs :deep(.ant-tabs-nav) { margin-bottom: 20px; }
.spider-config-tabs :deep(.ant-tabs-tab) { padding: 2px 0 12px; font-size: 13px; }
.parameter-two-columns { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 12px; }
.parameter-two-columns :deep(.ant-form-item) { margin-bottom: 18px !important; }
.extractor-rule { padding: 0 14px 16px; margin-bottom: 14px; background: var(--color-surface-2); border: 1px solid var(--color-border); border-radius: 8px; }
.extractor-heading { display: flex; align-items: center; justify-content: space-between; padding: 8px 0; margin-bottom: 6px; }
.extractor-heading strong { font-size: 13px; font-weight: 500; }
.extractor-rule :deep(.ant-checkbox-wrapper) { font-size: 12px; margin-top: 12px; }
.add-extractor-button { min-height: 40px; margin-top: 6px; color: var(--color-secondary); }
.node-connections > summary .parameter-count { float: right; }
.connection-group { margin-top: 14px; }
.connection-group h3 { font-size: 12px; font-weight: 500; color: var(--text-muted); margin: 0 0 8px; }
.connection-group p { margin: 0; color: var(--text-muted); font-size: 12px; }
.connection-node { display: flex; align-items: center; gap: 10px; width: 100%; min-height: 40px; padding: 8px 10px; margin-top: 6px; background: var(--color-surface-2); border: 1px solid var(--color-border); border-radius: 6px; text-align: left; font: inherit; font-size: 13px; color: var(--text-secondary); cursor: pointer; }
.connection-node > span:first-child { flex: 1; overflow-wrap: anywhere; min-width: 0; }
.input-side { color: var(--color-info); font-weight: 500; margin-right: 10px; }
.connection-node:focus-visible { outline: 2px solid var(--color-info); outline-offset: 2px; }
.connection-node:hover { border-color: var(--color-secondary); color: var(--text-primary); }
.connection-branch { font-size: 12px; color: var(--text-muted); }
.inspector-footer { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 14px 20px; border-top: 1px solid var(--color-border); background: var(--color-surface-2); flex-shrink: 0; }
.inspector-footer :deep(.ant-btn) { height: 38px; }
.inspector-save-status { display: flex; align-items: center; gap: 7px; color: var(--text-muted); font-size: 12px; }
.inspector-save-status > span { width: 6px; height: 6px; border-radius: 50%; background: var(--status-ok); }
.inspector-save-status > span.pending { background: var(--status-warn); }
.float-inspector :deep(:focus-visible) { outline: 2px solid var(--color-ring); outline-offset: 3px; }
.sr-only { position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap; border: 0; }

@media (min-width: 1000px) {
  .inspector-open .float-bottom-drawer { right: 452px; }
}

@media (max-width: 760px) {
  .float-inspector { position: fixed; top: 64px; bottom: 8px; left: 8px; right: 8px; width: auto; max-height: calc(100dvh - 72px); z-index: 100; }
  .inspector-body { padding: 16px; }
  .inspector-header { padding-left: 16px; }
  .inspector-actions :deep(.ant-btn), .inspector-footer :deep(.ant-btn) { height: 44px; min-width: 44px; }
  .inspector-footer { padding: 10px 16px; }
  .parameter-two-columns { grid-template-columns: minmax(0, 1fr); gap: 0; }
}

@media (prefers-reduced-motion: reduce) {
  .fade-slide-right-enter-active, .fade-slide-right-leave-active { transition: none; }
  .float-inspector :deep(*) { scroll-behavior: auto; transition-duration: 0.01ms !important; animation-duration: 0.01ms !important; }
}

.op-list {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.op-item {
  padding: 8px 10px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  border-radius: 8px;
  cursor: pointer;
  font-size: 12.5px;
  display: flex;
  align-items: center;
  gap: 8px;
  transition: border-color 150ms var(--ease-out), background-color 150ms var(--ease-out);
}

.op-item:hover {
  border-color: var(--color-border-strong);
  background: var(--color-surface-3);
}

.op-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
}

.op-name {
  flex: 1;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.float-bottom-drawer {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  background: var(--color-surface-1);
  border-top: 1px solid var(--color-border-strong);
  box-shadow: 0 -8px 28px rgba(0, 0, 0, 0.45);
  display: flex;
  flex-direction: column;
  z-index: 26;
  transition: height 180ms var(--ease-out);
}

.palette-empty { color: var(--text-secondary); padding: 12px; font-size: 13px; }
.op-item:focus-visible { outline: 2px solid var(--color-ring); outline-offset: -2px; }
.drawer-bar {
  height: 42px;
  padding: 0 16px;
  border-bottom: 1px solid var(--color-border);
  display: flex;
  justify-content: space-between;
  align-items: center;
  background: var(--color-surface-2);
}

.drawer-content {
  flex: 1;
  overflow: auto;
  padding: 12px 16px;
}

.terminal-log-box {
  flex: 1;
  overflow-y: auto;
  background: var(--color-surface-0);
  border: 1px solid var(--color-border);
  color: var(--text-secondary);
  border-radius: 8px;
  padding: 10px 12px;
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 1.55;
}

.json-preview-box {
  margin: 0;
  background: var(--color-surface-0);
  border: 1px solid var(--color-border);
  color: var(--text-primary);
  border-radius: 8px;
  padding: 10px 12px;
  font-family: var(--font-mono);
  font-size: 12px;
  max-height: 100%;
  overflow: auto;
}

.run-feedback { font-size: 14px; line-height: 1.6; color: var(--color-info); overflow-wrap: anywhere; white-space: pre-wrap; }
.run-feedback.error { color: var(--color-destructive); }
.run-feedback.success { color: var(--color-success); }
.run-feedback.warning { color: var(--color-warning); }
.node-counts { display: flex; flex-wrap: wrap; gap: 4px 16px; align-items: baseline; padding-block: 6px; font-size: 13px; color: var(--text-secondary); }
.node-counts strong { color: var(--color-info); font-weight: 600; }
.node-counts .gate-alert { color: var(--color-warning); font-weight: 600; }
.node-counts b { color: var(--text-primary); overflow-wrap: anywhere; }

.preview-error-strip {
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 6px 10px;
  margin-bottom: 8px;
  border-radius: 7px;
  background: rgba(248, 113, 113, 0.12);
  border: 1px solid rgba(248, 113, 113, 0.3);
  color: #fca5a5;
  font-size: 12px;
}

.operator-engines, .route-summary {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 4px 12px;
  margin-bottom: 10px;
  color: var(--text-secondary);
  font-size: 13px;
  line-height: 1.65;
}
.operator-engines strong, .route-summary strong { color: #91baff; font-weight: 600; }
.formal-only, .preview-only .dc-badge { color: #fbbf24; }
.validation-item:focus-visible { outline: 2px solid #91baff; outline-offset: -2px; }
.validation-item:disabled { cursor: default; }
.validation-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.validation-item {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  border-radius: 8px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-2);
  color: var(--text-secondary);
  font-size: 12.5px;
  text-align: left;
  cursor: pointer;
  transition: border-color 150ms var(--ease-out), background-color 150ms var(--ease-out);
}

.validation-item:hover {
  border-color: rgba(229, 72, 77, 0.45);
  background: rgba(229, 72, 77, 0.08);
  color: var(--text-primary);
}

.validation-msg {
  flex: 1;
  min-width: 0;
}

.validation-arrow {
  font-size: 11px;
  color: var(--text-muted);
}

.rt-debug-actions, .stream-inspection {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 16px;
}
.rt-debug-actions > :last-child { margin-inline-start: auto; }
.stream-inspection, .stream-empty { padding-block: 10px; font-size: 13px; color: var(--text-secondary); }
.stream-inspection b { color: var(--color-info); }
.stream-inspection p { flex-basis: 100%; margin: 0; color: var(--color-destructive); overflow-wrap: anywhere; }
.rt-monitor-layout {
  display: flex;
  gap: 14px;
  height: 100%;
}

.rt-monitor-side {
  width: 268px;
  flex-shrink: 0;
  border-right: 1px solid var(--color-border);
  padding-right: 14px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 10px;
}

.rt-metrics-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}

.rt-metric-card {
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.rt-metric-label {
  font-size: 11px;
  color: var(--text-muted);
}

.rt-metric-val {
  font-size: 18px;
  font-weight: 700;
  line-height: 1.1;
  color: var(--text-primary);
}

.rt-metric-val.ok {
  color: var(--status-ok);
}

.rt-metric-val.err {
  color: var(--status-danger);
}

.rt-last-msg {
  font-size: 11.5px;
  color: var(--text-muted);
}



.fade-slide-left-enter-active, .fade-slide-left-leave-active,
.fade-slide-right-enter-active, .fade-slide-right-leave-active,
.fade-slide-up-enter-active, .fade-slide-up-leave-active {
  transition: opacity 0.16s ease, transform 0.16s ease;
}
.fade-slide-left-enter-from, .fade-slide-left-leave-to { opacity: 0; transform: translateX(-10px); }
.fade-slide-right-enter-from, .fade-slide-right-leave-to { opacity: 0; transform: translateX(10px); }
.fade-slide-up-enter-from, .fade-slide-up-leave-to { opacity: 0; transform: translateY(14px); }

.float-inspector.docked {
  position: relative;
  inset: auto;
  width: 100%;
  height: 100%;
  min-height: 0;
  max-height: none;
  border: 1px solid var(--color-border-strong);
  border-radius: 10px;
  box-shadow: none;
}
.docked .inspector-header { background: var(--color-surface-2); }
.docked .inspector-body { padding: 14px; overscroll-behavior: contain; }
.docked .parameter-two-columns { grid-template-columns: minmax(0, 1fr); }
.ai-docked .canvas-topbar {
  flex: none;
  height: auto;
  min-height: 48px;
  gap: 6px;
  padding: 8px 12px;
  flex-wrap: wrap;
}
.ai-docked .topbar-group { flex-wrap: wrap; min-width: 0; gap: 6px; }
.ai-docked .inline-title-input { width: clamp(140px, 24vw, 420px); }
@media (max-width: 1299px) {
  .docked .inspector-footer { padding-block: 5px; }
  .docked .inspector-header { min-height: 40px; }
}
</style>
