<template>
  <div class="form-workbench-shell">
    <!-- ==================== 52px 紧凑遥测指标带 ==================== -->
    <div class="telemetry-strip workbench-telemetry">
      <div class="telemetry-group">
        <div class="telemetry-item">
          <span class="telemetry-label">表单模板</span>
          <span class="telemetry-value tabular-num">{{ templates.length }}</span>
          <span class="telemetry-sub">{{ currentTplId ? '已载入模板' : '新建草稿' }}</span>
        </div>
        <span class="telemetry-divider" aria-hidden="true" />
        <div class="telemetry-item">
          <span class="telemetry-label">当前画布字段</span>
          <span class="telemetry-value tabular-num">{{ tplSchema.fields.length }}</span>
          <span class="telemetry-sub tabular-num">必填 {{ requiredFieldCount }} · 规则 {{ tplSchema.logicRules.length }}</span>
        </div>
        <span class="telemetry-divider" aria-hidden="true" />
        <div class="telemetry-item" style="align-items: center">
          <span class="telemetry-label">落库模式</span>
          <span class="glow-pill info" style="height: 20px">
            <span class="dot" /> {{ tplForm.mode === 'DATASOURCE' ? '库表映射' : '手动建模' }}
          </span>
          <span v-if="tplForm.targetTable" class="dc-code-chip" style="max-width: 180px">{{ tplForm.targetTable }}</span>
        </div>
      </div>
      <span v-if="activeTab === 'designer'" class="nav-right-hint">
        快捷键：Ctrl+S 保存 · Ctrl+D 复制 · Delete 删除
      </span>
      <span v-else class="nav-right-hint">
        支持在线填报、离线 HTML 回传与 Excel / CSV 批量校验导入
      </span>
    </div>

    <!-- ==================== 统一沉浸式工作台子页签栏 ==================== -->
    <a-tabs
      :activeKey="activeTab"
      class="dc-workspace-tabs workbench-nav-tabs"
      @change="(k: any) => switchTab(String(k))"
    >
      <a-tab-pane v-for="tab in workbenchTabs" :key="tab.key">
        <template #tab>
          <span class="wb-tab-label">
            <span>{{ tab.label }}</span>
            <span v-if="tab.key === 'designer'" class="nav-tab-count tabular-num">{{ tplSchema.fields.length }}</span>
          </span>
        </template>
      </a-tab-pane>
    </a-tabs>

    <!-- ==================== Tab 1: 全画布模板设计器 ==================== -->
    <div v-if="activeTab === 'designer'" class="designer-shell">
      <!-- 极简顶部控制条（对齐数据采集与整编） -->
      <div class="designer-topbar">
        <div class="topbar-group">
          <!-- 合并后的「模板原地命名 + 下拉切换器」组合控件 -->
          <div ref="tplComboRef" class="tpl-combo-anchor">
            <div class="tpl-combo-box" :class="{ 'is-draft': !currentTplId, 'is-open': tplMenuOpen }">
              <span v-if="!currentTplId" class="draft-pill">草稿</span>
              <input
                ref="tplNameInputRef"
                v-model="tplForm.name"
                type="text"
                class="inline-title-input"
                placeholder="输入模板名称..."
                @input="markDirty"
                @keydown.enter.prevent="($event.target as HTMLInputElement)?.blur()"
              />
              <span class="combo-sep" />
              <button
                type="button"
                class="combo-dropdown-btn"
                title="切换已有模板或新建模板"
                aria-label="切换已有模板"
                @click.stop="toggleTplMenu"
              >
                <DownOutlined :class="{ rotated: tplMenuOpen }" />
              </button>
            </div>

            <transition name="fade-slide-up">
              <div v-if="tplMenuOpen" class="tpl-switcher-dropdown" @click.stop>
                <div class="tpl-switcher-panel">
                  <div class="tpl-switcher-search">
                    <a-input
                      v-model:value="tplSearch"
                      size="small"
                      placeholder="搜索已有模板或表名..."
                      allow-clear
                    >
                      <template #prefix><SearchOutlined style="color: var(--text-muted)" /></template>
                    </a-input>
                  </div>
                  <div class="tpl-switcher-list">
                    <div
                      v-for="t in filteredTemplates"
                      :key="t.id"
                      class="tpl-switcher-item"
                      :class="{ active: t.id === currentTplId }"
                      @click="requestSwitchTemplate(t.id)"
                    >
                      <div class="tpl-item-main">
                        <span class="tpl-item-name">
                          <span class="dc-badge" :class="`tone-${domainTone(t.name)}`" style="margin-right: 6px; height: 18px; font-size: 10.5px; padding: 0 6px">{{ detectDomain(t.name).label }}</span>{{ stripDomainPrefix(t.name) }}
                        </span>
                        <span class="tpl-item-table mono-text">{{ t.target_table || '未绑定表' }}</span>
                      </div>
                      <div class="tpl-item-right">
                        <span class="tpl-mode-tag">{{ t.mode === 'DATASOURCE' ? '库表' : '手动' }}</span>
                        <CheckOutlined v-if="t.id === currentTplId" class="tpl-active-check" />
                      </div>
                    </div>
                    <div v-if="!filteredTemplates.length" class="tpl-switcher-empty">暂无匹配的模板</div>
                  </div>
                  <div class="tpl-switcher-foot">
                    <a-button type="dashed" block size="small" @click="requestNewTemplate">
                      <template #icon><PlusOutlined /></template>
                      新建空白模板
                    </a-button>
                  </div>
                </div>
              </div>
            </transition>
          </div>

          <span v-if="dirty" class="dirty-dot" title="存在未保存改动">● 未保存</span>

          <!-- 落库表与数据源收纳胶囊 -->
          <a-popover
            v-model:open="tablePopoverOpen"
            trigger="click"
            placement="bottomLeft"
            :arrow="false"
            overlayClassName="form-studio-popover"
          >
            <template #content>
              <div class="table-config-panel">
                <div class="table-config-head">
                  <span class="table-config-title">存储与表结构配置</span>
                  <a-segmented
                    v-model:value="tplForm.mode"
                    size="small"
                    :options="[
                      { label: '手动设计', value: 'MANUAL' },
                      { label: '数据源模式', value: 'DATASOURCE' }
                    ]"
                    @change="onModeChange"
                  />
                </div>

                <template v-if="tplForm.mode === 'MANUAL'">
                  <div class="config-field">
                    <label class="config-label">落库目标表名</label>
                    <a-input
                      v-model:value="tplForm.targetTable"
                      size="small"
                      placeholder="例如：form_custom_data"
                      class="mono-text"
                      allow-clear
                      @change="markDirty"
                    />
                    <div class="config-hint">审核通过或批量导入的数据将自动写入该表</div>
                  </div>
                </template>

                <template v-else>
                  <div class="config-field">
                    <label class="config-label">数据源</label>
                    <a-select
                      v-model:value="tplForm.datasourceId"
                      size="small"
                      style="width: 100%"
                      placeholder="选择数据库数据源"
                      @change="onDatasourceChange"
                    >
                      <a-select-option v-for="ds in datasources" :key="ds.id" :value="ds.id">
                        {{ ds.name }}
                      </a-select-option>
                    </a-select>
                  </div>
                  <div class="config-field">
                    <label class="config-label">目标数据表</label>
                    <a-select
                      v-model:value="tplForm.targetTable"
                      size="small"
                      style="width: 100%"
                      show-search
                      placeholder="选择数据表"
                      @change="markDirty"
                    >
                      <a-select-option v-for="tb in dsTables" :key="tb" :value="tb">{{ tb }}</a-select-option>
                    </a-select>
                  </div>
                  <a-button
                    type="primary"
                    size="small"
                    block
                    :disabled="!tplForm.datasourceId || !tplForm.targetTable"
                    @click="genFromDatasource"
                  >
                    <template #icon><ThunderboltOutlined /></template>
                    读取表结构并生成字段
                  </a-button>
                </template>
              </div>
            </template>

            <button type="button" class="table-meta-trigger" :class="{ active: tablePopoverOpen }">
              <DatabaseOutlined v-if="tplForm.mode === 'DATASOURCE'" class="meta-icon" />
              <TableOutlined v-else class="meta-icon" />
              <span class="meta-table-name mono-text">{{ tplForm.targetTable || '未设置落库表' }}</span>
              <span class="meta-mode-chip">{{ tplForm.mode === 'DATASOURCE' ? '数据源' : '手动' }}</span>
              <DownOutlined class="meta-caret" />
            </button>
          </a-popover>
        </div>

        <div class="topbar-group">
          <a-button size="small" @click="openPreview" :disabled="!tplSchema.fields.length">
            <template #icon><EyeOutlined /></template>
            预览
          </a-button>

          <a-dropdown :disabled="!currentTplId">
            <a-button size="small" :disabled="!currentTplId">
              <template #icon><DownloadOutlined /></template>
              导出
              <DownOutlined style="font-size: 10px" />
            </a-button>
            <template #overlay>
              <a-menu>
                <a-menu-item key="excel" @click="exportExcel">导出 Excel 模板 (.xlsx)</a-menu-item>
                <a-menu-item key="html" @click="exportHtml">导出离线填报包 (.html)</a-menu-item>
              </a-menu>
            </template>
          </a-dropdown>

          <a-button size="small" type="primary" @click="saveTemplate" :loading="savingTpl">
            <template #icon><SaveOutlined /></template>
            保存模板
          </a-button>
        </div>
      </div>

      <!-- ==================== 100% 宽度点阵画布舞台 ==================== -->
      <div class="designer-stage">
        <!-- 轻提示浮标 -->
        <transition name="fade-slide-up">
          <div v-if="canvasNotice" class="canvas-notice">{{ canvasNotice }}</div>
        </transition>

        <!-- 左侧居中竖向悬浮图标轨（对齐 PipelineCanvasView） -->
        <div class="canvas-rail" role="toolbar" aria-label="画布快捷工具">
          <a-tooltip :title="paletteOpen ? '收起组件库' : '打开表单组件库（点击或拖拽添加）'" placement="right">
            <button
              type="button"
              class="rail-btn"
              :class="{ active: paletteOpen }"
              :aria-label="paletteOpen ? '收起组件库' : '打开表单组件库'"
              :aria-pressed="paletteOpen"
              @click="paletteOpen = !paletteOpen"
            >
              <PlusOutlined v-if="!paletteOpen" />
              <CloseOutlined v-else />
            </button>
          </a-tooltip>

          <div class="rail-divider" aria-hidden="true" />

          <a-tooltip :title="`切换画布列数（当前 ${gridColumns} 列）`" placement="right">
            <button
              type="button"
              class="rail-btn rail-col-btn"
              :aria-label="`切换画布列数，当前 ${gridColumns} 列`"
              @click="cycleColumns"
            >
              <span class="tabular-num">{{ gridColumns }}列</span>
            </button>
          </a-tooltip>

          <a-tooltip title="跨字段逻辑校验规则" placement="right">
            <a-badge :count="tplSchema.logicRules.length" :offset="[-4, 4]" size="small">
              <button
                type="button"
                class="rail-btn"
                :class="{ active: inspectorOpen && inspectorTab === 'rules' }"
                aria-label="跨字段逻辑校验规则"
                @click="toggleRulesInspector"
              >
                <BranchesOutlined />
              </button>
            </a-badge>
          </a-tooltip>

          <a-tooltip title="表单填报预览与模拟校验" placement="right">
            <button
              type="button"
              class="rail-btn"
              :disabled="!tplSchema.fields.length"
              aria-label="表单填报预览与模拟校验"
              @click="openPreview"
            >
              <EyeOutlined />
            </button>
          </a-tooltip>

          <div class="rail-divider" aria-hidden="true" />

          <a-tooltip title="清空画布全部字段" placement="right">
            <button
              type="button"
              class="rail-btn danger"
              :disabled="!tplSchema.fields.length"
              aria-label="清空画布全部字段"
              @click="confirmClearFields"
            >
              <DeleteOutlined />
            </button>
          </a-tooltip>
        </div>

        <!-- 左侧悬浮组件库卡片（默认收起，支持钉住与拖拽添加） -->
        <transition name="fade-slide-left">
          <div v-if="paletteOpen" class="float-palette">
            <div class="float-header">
              <div class="float-title-wrap">
                <AppstoreOutlined style="color: var(--color-secondary)" />
                <span class="float-title">表单组件库</span>
              </div>
              <a-space :size="2">
                <a-tooltip :title="palettePinned ? '已钉住（点击取消，添加后自动收起）' : '钉住面板（连续添加组件）'">
                  <a-button
                    type="text"
                    size="small"
                    :aria-label="palettePinned ? '取消钉住组件库' : '钉住组件库'"
                    :style="{ color: palettePinned ? 'var(--color-secondary)' : 'var(--text-muted)' }"
                    @click="palettePinned = !palettePinned"
                  >
                    <template #icon><PushpinOutlined /></template>
                  </a-button>
                </a-tooltip>
                <a-button type="text" size="small" aria-label="收起组件库" title="收起组件库" @click="paletteOpen = false">
                  <template #icon><CloseOutlined /></template>
                </a-button>
              </a-space>
            </div>

            <div class="palette-search">
              <a-input
                v-model:value="widgetKeyword"
                size="small"
                placeholder="搜索组件类型..."
                allow-clear
              >
                <template #prefix><SearchOutlined style="color: var(--text-muted)" /></template>
              </a-input>
            </div>

            <div class="palette-body">
              <div v-if="filteredBasicWidgets.length" class="palette-section">
                <div class="palette-section-title">基础组件 ({{ filteredBasicWidgets.length }})</div>
                <div class="palette-list">
                  <div
                    v-for="w in filteredBasicWidgets"
                    :key="w.widget"
                    class="palette-item"
                    draggable="true"
                    :title="w.desc"
                    @dragstart="onPaletteDragStart($event, w)"
                    @dragend="resetDragState"
                    @click="addFieldFromPalette(w)"
                  >
                    <span class="palette-dot" :style="{ background: w.color, boxShadow: `0 0 8px ${w.color}66` }" />
                    <div class="palette-item-text">
                      <span class="palette-item-name">{{ w.label }}</span>
                      <span class="palette-item-desc">{{ w.desc }}</span>
                    </div>
                    <PlusOutlined class="palette-plus" />
                  </div>
                </div>
              </div>

              <div v-if="filteredAdvWidgets.length" class="palette-section">
                <div class="palette-section-title">高级组件 ({{ filteredAdvWidgets.length }})</div>
                <div class="palette-list">
                  <div
                    v-for="w in filteredAdvWidgets"
                    :key="w.widget"
                    class="palette-item"
                    draggable="true"
                    :title="w.desc"
                    @dragstart="onPaletteDragStart($event, w)"
                    @dragend="resetDragState"
                    @click="addFieldFromPalette(w)"
                  >
                    <span class="palette-dot" :style="{ background: w.color, boxShadow: `0 0 8px ${w.color}66` }" />
                    <div class="palette-item-text">
                      <span class="palette-item-name">{{ w.label }}</span>
                      <span class="palette-item-desc">{{ w.desc }}</span>
                    </div>
                    <PlusOutlined class="palette-plus" />
                  </div>
                </div>
              </div>

              <div v-if="!filteredBasicWidgets.length && !filteredAdvWidgets.length" class="palette-empty">
                未找到匹配的组件
              </div>
            </div>

            <div class="palette-foot-tip">支持点击插入或直接拖拽到画布指定位置</div>
          </div>
        </transition>

        <!-- 中央主滚动画布（自适应平滑避让左右浮层） -->
        <div
          class="designer-scroll-area"
          :class="{
            'pad-left-open': paletteOpen,
            'pad-right-open': inspectorOpen
          }"
          @click="onCanvasBackdropClick"
          @dragover.prevent="onCanvasAreaDragOver"
          @drop.prevent="onCanvasTailDrop"
        >
          <div class="form-sheet-container">
            <!-- 画布顶部轻状态条 -->
            <div class="sheet-bar" @click.stop>
              <div class="sheet-stats">
                <span class="sheet-stat-item">
                  <strong class="tabular-num">{{ tplSchema.fields.length }}</strong> 个字段
                </span>
                <span class="sheet-stat-dot" />
                <span class="sheet-stat-item">
                  <strong class="tabular-num">{{ requiredFieldCount }}</strong> 个必填
                </span>
                <span class="sheet-stat-dot" />
                <span class="sheet-stat-item">
                  <strong class="tabular-num">{{ tplSchema.logicRules.length }}</strong> 条规则
                </span>
                <span v-if="tplSchema.fields.length" class="sheet-hint">· 拖拽卡片可调整顺序，点击编辑属性</span>
              </div>

              <div class="sheet-col-switcher">
                <button
                  v-for="col in [1, 2, 3]"
                  :key="col"
                  type="button"
                  class="col-pill"
                  :class="{ active: gridColumns === col }"
                  @click="setColumns(col)"
                >
                  {{ col }}列
                </button>
              </div>
            </div>

            <!-- 字段网格 -->
            <div
              v-if="tplSchema.fields.length"
              class="fields-grid"
              :style="{ '--form-cols': String(gridColumns) }"
            >
              <FormFieldCard
                v-for="(f, idx) in tplSchema.fields"
                :key="`${f.key || 'f'}_${idx}`"
                :field="f"
                :index="idx"
                :selected="selectedFieldIdx === idx && inspectorOpen && inspectorTab === 'field'"
                :is-first="idx === 0"
                :is-last="idx === tplSchema.fields.length - 1"
                :dragging="dragSource?.type === 'canvas' && dragSource.index === idx"
                :drop-position="dropTarget?.index === idx ? dropTarget.position : null"
                :linked-rule-count="fieldRuleCountMap[f.key] || 0"
                :has-duplicate-key="(fieldKeyCountMap[f.key] || 0) > 1"
                @select="selectField(idx)"
                @toggle-required="toggleFieldRequired(idx)"
                @toggle-span="toggleFieldSpan(idx)"
                @move-up="moveField(idx, idx - 1)"
                @move-down="moveField(idx, idx + 1)"
                @duplicate="duplicateField(idx)"
                @remove="removeField(idx)"
                @drag-start="onCardDragStart($event, idx)"
                @drag-end="resetDragState"
                @drag-over="onCardDragOver"
                @drag-leave="onCardDragLeave(idx)"
                @drop-on="onCardDrop"
              />
            </div>

            <!-- 拖拽时的尾部追加落点 -->
            <div
              v-if="tplSchema.fields.length && dragSource"
              class="drop-tail-zone"
              :class="{ active: dropOnTail }"
              @dragover.prevent.stop="onTailDragOver"
              @dragleave="dropOnTail = false"
              @drop.prevent.stop="onCanvasTailDrop"
            >
              <PlusOutlined />
              <span>释放到此处，添加到表单末尾</span>
            </div>

            <!-- 空态引导 -->
            <div
              v-else-if="!tplSchema.fields.length"
              class="studio-empty"
              :class="{ 'is-drag-over': Boolean(dragSource) }"
              @click.stop
              @dragover.prevent.stop="dropOnTail = true"
              @dragleave="dropOnTail = false"
              @drop.prevent.stop="onCanvasTailDrop"
            >
              <div class="empty-icon-wrap">
                <FormOutlined />
              </div>
              <div class="empty-title">当前模板还没有表单字段</div>
              <div class="empty-desc">打开左侧组件库点击或拖拽组件到画布，或从已有数据库表一键导入结构</div>
              <a-space :size="10" style="margin-top: 16px">
                <a-button type="primary" size="small" @click="paletteOpen = true">
                  <template #icon><PlusOutlined /></template>
                  打开组件库添加字段
                </a-button>
                <a-button size="small" @click="openDatasourceImport">
                  <template #icon><DatabaseOutlined /></template>
                  从数据源导入表结构
                </a-button>
              </a-space>
            </div>
          </div>
        </div>

        <!-- 右侧悬浮属性 / 逻辑规则抽屉（默认隐藏，选中字段或点规则按钮滑出） -->
        <transition name="fade-slide-right">
          <div v-if="inspectorOpen" class="float-inspector" @click.stop>
            <div class="float-header">
              <a-segmented
                v-model:value="inspectorTab"
                size="small"
                :options="[
                  { label: '字段属性', value: 'field' },
                  { label: `逻辑规则 (${tplSchema.logicRules.length})`, value: 'rules' }
                ]"
              />
              <a-button type="text" size="small" aria-label="收起属性抽屉" title="收起抽屉 (Esc)" @click="closeInspector">
                <template #icon><CloseOutlined /></template>
              </a-button>
            </div>

            <div class="inspector-body">
              <!-- 字段属性面板 -->
              <template v-if="inspectorTab === 'field'">
                <template v-if="activeField">
                  <div class="inspector-field-banner">
                    <div class="banner-left">
                      <span
                        class="banner-dot"
                        :style="{ background: getWidgetMeta(activeField.widget).color }"
                      />
                      <span class="banner-type">{{ getWidgetMeta(activeField.widget).label }}</span>
                      <span class="banner-idx tabular-num">#{{ selectedFieldIdx + 1 }}</span>
                    </div>
                    <a-space :size="2">
                      <a-tooltip title="复制当前字段 (Ctrl+D)">
                        <a-button type="text" size="small" aria-label="复制当前字段" @click="duplicateField(selectedFieldIdx)">
                          <template #icon><CopyOutlined /></template>
                        </a-button>
                      </a-tooltip>
                      <a-tooltip title="删除当前字段 (Delete)">
                        <a-button type="text" size="small" danger aria-label="删除当前字段" @click="removeField(selectedFieldIdx)">
                          <template #icon><DeleteOutlined /></template>
                        </a-button>
                      </a-tooltip>
                    </a-space>
                  </div>

                  <a-form layout="vertical" size="small" class="inspector-form">
                    <a-form-item label="显示标签">
                      <a-input v-model:value="activeField.label" placeholder="如：监测站点名称" @change="markDirty" />
                    </a-form-item>

                    <a-form-item
                      label="字段标识 (Key)"
                      :validate-status="(fieldKeyCountMap[activeField.key] || 0) > 1 ? 'error' : undefined"
                      :help="(fieldKeyCountMap[activeField.key] || 0) > 1 ? '字段 Key 与其他字段重复，请修改' : undefined"
                    >
                      <a-input v-model:value="activeField.key" class="mono-text" placeholder="英文下划线标识" @change="markDirty" />
                    </a-form-item>

                    <a-row :gutter="10">
                      <a-col :span="13">
                        <a-form-item label="控件类型">
                          <a-select v-model:value="activeField.widget" @change="onFieldWidgetChange">
                            <a-select-option v-for="w in FORM_WIDGETS" :key="w.widget" :value="w.widget">
                              {{ w.label }}
                            </a-select-option>
                          </a-select>
                        </a-form-item>
                      </a-col>
                      <a-col :span="11">
                        <a-form-item label="必填校验">
                          <div class="switch-row">
                            <a-switch v-model:checked="activeField.required" size="small" @change="markDirty" />
                            <span class="switch-text">{{ activeField.required ? '必填项' : '选填' }}</span>
                          </div>
                        </a-form-item>
                      </a-col>
                    </a-row>

                    <a-form-item label="画布布局宽度">
                      <a-segmented
                        :value="activeField.span === 'full' ? 'full' : 'auto'"
                        block
                        size="small"
                        :options="[
                          { label: '跟随列数 (单列)', value: 'auto' },
                          { label: '独占整行 (跨列)', value: 'full' }
                        ]"
                        @change="(v: any) => { activeField.span = v; markDirty() }"
                      />
                    </a-form-item>

                    <a-form-item label="占位提示文案">
                      <a-input
                        v-model:value="activeField.placeholder"
                        :placeholder="getWidgetMeta(activeField.widget).defaultPlaceholder"
                        allow-clear
                        @change="markDirty"
                      />
                    </a-form-item>

                    <!-- 数字范围 -->
                    <a-row :gutter="8" v-if="activeField.widget === 'NUMBER'">
                      <a-col :span="12">
                        <a-form-item label="最小值">
                          <a-input-number v-model:value="activeField.min" style="width: 100%" @change="markDirty" />
                        </a-form-item>
                      </a-col>
                      <a-col :span="12">
                        <a-form-item label="最大值">
                          <a-input-number v-model:value="activeField.max" style="width: 100%" @change="markDirty" />
                        </a-form-item>
                      </a-col>
                    </a-row>

                    <!-- 下拉 / 多选 选项列表编辑器 -->
                    <a-form-item v-if="activeField.widget === 'SELECT' || activeField.widget === 'CHECKBOX'" label="可选项列表">
                      <div class="options-editor">
                        <div
                          v-for="(_, oIdx) in (activeField.options || [])"
                          :key="oIdx"
                          class="option-row"
                        >
                          <a-input
                            v-model:value="activeField.options![oIdx]"
                            size="small"
                            placeholder="选项名称"
                            @change="markDirty"
                          />
                          <button
                            type="button"
                            class="row-action danger"
                            title="删除选项"
                            @click="removeFieldOption(oIdx)"
                          >
                            <CloseOutlined />
                          </button>
                        </div>
                        <div class="option-add-row">
                          <a-input
                            v-model:value="newOptionText"
                            size="small"
                            placeholder="输入新选项，回车添加"
                            @keydown.enter.prevent="appendFieldOption"
                          />
                          <a-button size="small" @click="appendFieldOption">添加</a-button>
                        </div>
                      </div>
                    </a-form-item>

                    <!-- 正则校验 + 常用快捷预设 -->
                    <a-form-item label="正则格式校验（可选）">
                      <a-input
                        v-model:value="activeField.pattern"
                        placeholder="例如: ^\d{11}$"
                        class="mono-text"
                        allow-clear
                        @change="markDirty"
                      />
                      <div class="regex-presets">
                        <button
                          v-for="preset in regexPresets"
                          :key="preset.label"
                          type="button"
                          class="preset-chip"
                          @click="applyRegexPreset(preset.pattern)"
                        >
                          {{ preset.label }}
                        </button>
                      </div>
                    </a-form-item>
                  </a-form>
                </template>
                <a-empty v-else description="点击画布中的字段卡片编辑属性" :imageStyle="{ height: '40px' }" style="margin-top: 56px" />
              </template>

              <!-- 跨字段逻辑规则面板 -->
              <template v-else>
                <div class="rules-head">
                  <span class="rules-sub">支持字段比较表达式（>=, <=, >, <, ==, !=）</span>
                  <a-button size="small" type="primary" ghost @click="addLogicRule">
                    <template #icon><PlusOutlined /></template>
                    添加规则
                  </a-button>
                </div>

                <!-- 快捷插入当前模板字段 Key -->
                <div v-if="tplSchema.fields.length && tplSchema.logicRules.length" class="rule-helper-box">
                  <div class="helper-title">点击插入字段 Key 到当前聚焦规则：</div>
                  <div class="helper-chips">
                    <button
                      v-for="(f, i) in tplSchema.fields"
                      :key="f.key + i"
                      type="button"
                      class="preset-chip mono-text"
                      @click="insertTokenIntoRule(f.key)"
                    >
                      {{ f.key }}
                    </button>
                  </div>
                  <div class="helper-chips" style="margin-top: 5px">
                    <button
                      v-for="op in ['>=', '<=', '>', '<', '==', '!=']"
                      :key="op"
                      type="button"
                      class="preset-chip op mono-text"
                      @click="insertTokenIntoRule(` ${op} `)"
                    >
                      {{ op }}
                    </button>
                  </div>
                </div>

                <div v-if="tplSchema.logicRules.length" class="rules-list">
                  <div
                    v-for="(r, i) in tplSchema.logicRules"
                    :key="i"
                    class="rule-card"
                    :class="{ active: activeRuleIdx === i }"
                    @click="activeRuleIdx = i"
                  >
                    <div class="rule-card-head">
                      <span class="rule-idx">规则 #{{ i + 1 }}</span>
                      <button type="button" class="row-action danger" style="font-size: 11px" @click.stop="removeLogicRule(i)">移除</button>
                    </div>
                    <a-input
                      v-model:value="r.expr"
                      size="small"
                      placeholder="表达式如 end_date >= start_date"
                      class="mono-text"
                      style="margin-bottom: 6px"
                      @focus="activeRuleIdx = i"
                      @change="markDirty"
                    />
                    <a-input
                      v-model:value="r.message"
                      size="small"
                      placeholder="校验失败提示文案"
                      @focus="activeRuleIdx = i"
                      @change="markDirty"
                    />
                  </div>
                </div>
                <a-empty v-else description="暂无跨字段逻辑规则" :imageStyle="{ height: '38px' }" style="margin-top: 44px" />
              </template>
            </div>
          </div>
        </transition>
      </div>
    </div>

    <!-- ==================== Tab 2: 填报任务与在线/离线提交 ==================== -->
    <div v-else-if="activeTab === 'tasks'" class="workbench-tab-body workbench-tab-flush">
      <div class="workspace-frame">
        <div class="workspace-toolbar">
          <div class="wb-filter-pills" role="group" aria-label="按业务专题筛选任务">
            <button
              v-for="d in domainFilterOptions"
              :key="d"
              type="button"
              class="wb-filter-pill"
              :class="{ active: taskDomainFilter === d }"
              :aria-pressed="taskDomainFilter === d"
              @click="taskDomainFilter = d"
            >
              {{ d }}
            </button>
          </div>
          <a-space :size="8" wrap>
            <a-segmented
              v-model:value="taskStatusFilter"
              size="small"
              :options="[
                { label: '全部状态', value: 'ALL' },
                { label: '进行中', value: 'OPEN' },
                { label: '已归档', value: 'ARCHIVED' }
              ]"
            />
            <a-button @click="loadTasks">刷新</a-button>
            <a-button type="primary" @click="taskModalOpen = true">
              <template #icon><PlusOutlined /></template>
              下发新填报任务
            </a-button>
          </a-space>
        </div>

        <a-table :dataSource="filteredTasks" :columns="taskCols" rowKey="id" size="middle" :scroll="{ x: 1120 }" :pagination="{ pageSize: 12, hideOnSinglePage: true }">
          <template #emptyText>
            <div class="dc-empty">
              <div class="dc-empty-icon"><FormOutlined /></div>
              <div class="dc-empty-title">暂无填报任务</div>
              <div class="dc-empty-desc">
                {{ taskDomainFilter === '全部' ? '点击右上角「下发新填报任务」，即可向填报员分发在线表单或接收 Excel / 离线数据包。' : `当前「${taskDomainFilter}」专题下暂无任务，可切换其他专题或下发新任务。` }}
              </div>
            </div>
          </template>
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'title'">
              <a-tooltip :title="record.title" placement="topLeft">
                <div class="wb-title-cell">
                  <span class="dc-badge" :class="`tone-${domainTone(record.title || record.template_name)}`">
                    {{ detectDomain(record.title || record.template_name).label }}
                  </span>
                  <span class="wb-title-text">{{ stripDomainPrefix(record.title) }}</span>
                </div>
              </a-tooltip>
            </template>
            <template v-else-if="column.key === 'status'">
              <span class="glow-pill" :class="record.status === 'ARCHIVED' ? 'muted' : 'ok'">
                <span class="dot" /> {{ record.status === 'ARCHIVED' ? '已归档' : '进行中' }}
              </span>
            </template>
            <template v-else-if="column.key === 'import_summary'">
              <div class="task-assoc-cell">
                <button
                  v-if="Number(record.import_job_count || 0) > 0"
                  type="button"
                  class="task-import-chip tabular-num"
                  :class="`is-${importJobStatusMeta(record.latest_import_status).pill}`"
                  title="点击查看该任务的导入成功/失败历史记录"
                  @click="openTaskHistoryDrawer(record)"
                >
                  <span class="task-import-dot" />
                  <span class="task-import-status">{{ importJobStatusMeta(record.latest_import_status).label }}</span>
                  <span class="task-import-sep">·</span>
                  <span class="task-import-ok">成 {{ record.import_success_rows || 0 }}</span>
                  <span v-if="Number(record.import_failed_rows || 0) > 0" class="task-import-fail">败 {{ record.import_failed_rows }}</span>
                </button>
                <button
                  v-if="Number(record.pending_audit_count || 0) > 0"
                  type="button"
                  class="task-pending-chip tabular-num"
                  title="点击前往「填报记录审核」处理该任务的待审批次"
                  @click="jumpToTaskAudit(record)"
                >
                  待审 {{ record.pending_audit_count }} 批
                </button>
                <span
                  v-if="Number(record.import_job_count || 0) === 0 && Number(record.pending_audit_count || 0) === 0"
                  class="wb-muted-text"
                >暂无入库记录</span>
              </div>
            </template>
            <template v-else-if="column.dataIndex === 'deadline'">
              <span class="mono-text tabular-num wb-time-text" :title="formatTaskTime(record.deadline)">{{ formatShortTime(record.deadline) }}</span>
            </template>
            <template v-else-if="column.key === 'actions'">
              <div class="wb-row-actions compact-actions">
                <button
                  type="button"
                  class="row-action primary"
                  :disabled="record.status === 'ARCHIVED'"
                  @click="openOnlineFill(record)"
                >在线填报</button>
                <a-upload
                  :customRequest="(opt: any) => uploadTaskExcel(record, opt)"
                  :showUploadList="false"
                  :disabled="record.status === 'ARCHIVED' || importingTaskId === record.id"
                  accept=".xlsx,.xls,.csv"
                >
                  <button
                    type="button"
                    class="row-action"
                    title="上传 Excel / CSV 表格文件（.xlsx / .xls / .csv）"
                    :disabled="record.status === 'ARCHIVED' || importingTaskId === record.id"
                  >{{ importingTaskId === record.id ? '解析中…' : '上传表格' }}</button>
                </a-upload>
                <a-upload
                  :customRequest="(opt: any) => uploadOfflinePackage(record, opt)"
                  :showUploadList="false"
                  :disabled="record.status === 'ARCHIVED'"
                  accept=".json"
                >
                  <button
                    type="button"
                    class="row-action"
                    title="上传离线 HTML 导出的 JSON 数据包（.json）"
                    :disabled="record.status === 'ARCHIVED'"
                  >上传离线包</button>
                </a-upload>
                <button
                  type="button"
                  class="row-action history-trigger-btn tabular-num"
                  @click="openTaskHistoryDrawer(record)"
                >
                  <span>导入历史</span>
                  <span
                    v-if="Number(record.import_job_count || 0) > 0"
                    class="history-count-pill"
                    :class="{
                      'has-err': Number(record.import_failed_rows || 0) > 0,
                      'all-ok': Number(record.import_failed_rows || 0) === 0
                    }"
                  >
                    {{ record.import_job_count }}
                  </span>
                </button>
                <a-popconfirm
                  v-if="record.status !== 'ARCHIVED'"
                  title="确认归档该任务？归档后表示已完成，将不再接收新的在线或离线提交。"
                  ok-text="确认归档"
                  cancel-text="取消"
                  @confirm="archiveTask(record.id)"
                >
                  <button type="button" class="row-action">归档</button>
                </a-popconfirm>
                <button
                  v-else
                  type="button"
                  class="row-action"
                  @click="reopenTask(record.id)"
                >恢复</button>
              </div>
            </template>
          </template>
        </a-table>
      </div>
    </div>

    <!-- ==================== Tab 3: 填报记录审核 ==================== -->
    <div v-else-if="activeTab === 'audit'" class="workbench-tab-body">
      <div class="wb-surface-panel">
        <div class="dc-section-head">
          <div class="audit-head-left">
            <span class="dc-section-title">
              填报记录审核列表
              <span class="dc-section-sub tabular-num">共 {{ filteredSubmissions.length }} 批</span>
            </span>
            <span v-if="auditTaskFilterId" class="audit-task-filter-chip">
              <span>已按任务筛选：{{ stripDomainPrefix(auditTaskFilterTitle) }}</span>
              <button type="button" class="audit-filter-clear" aria-label="清除任务筛选" @click="clearAuditTaskFilter">×</button>
            </span>
          </div>
          <a-space :size="8" wrap>
            <a-segmented
              v-model:value="auditStatusFilter"
              size="small"
              :options="[
                { label: '全部状态', value: 'ALL' },
                { label: '待审核', value: 'PENDING_REVIEW' },
                { label: '已入库', value: 'APPROVED' },
                { label: '部分入库', value: 'PARTIAL_APPROVED' },
                { label: '入库失败', value: 'IMPORT_FAILED' },
                { label: '已驳回', value: 'REJECTED' }
              ]"
            />
            <a-button size="small" @click="loadSubmissions">刷新</a-button>
          </a-space>
        </div>

        <div class="wb-filter-pills compact" style="margin-bottom: 12px" role="group" aria-label="按业务专题筛选审核记录">
          <button
            v-for="d in domainFilterOptions"
            :key="d"
            type="button"
            class="wb-filter-pill"
            :class="{ active: subDomainFilter === d }"
            :aria-pressed="subDomainFilter === d"
            @click="subDomainFilter = d"
          >
            {{ d }}
          </button>
        </div>

        <a-table
          :dataSource="filteredSubmissions"
          :columns="subCols"
          rowKey="id"
          size="small"
          :scroll="{ x: 1096 }"
          :pagination="{ pageSize: 12, hideOnSinglePage: true }"
        >
          <template #emptyText>
            <div class="dc-empty">
              <div class="dc-empty-icon"><CheckOutlined /></div>
              <div class="dc-empty-title">暂无待审或已审批次记录</div>
              <div class="dc-empty-desc">在「填报任务与在线/离线提交」中执行在线填报、上传表格或离线包后，将按提交批次进入此处审核入库。</div>
            </div>
          </template>
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'task_title'">
              <a-tooltip :title="`${record.task_title}（模板：${record.template_name || '—'}）`" placement="topLeft">
                <div class="wb-title-cell audit-task-cell">
                  <span class="dc-badge" :class="`tone-${domainTone(record.task_title || record.template_name)}`">
                    {{ detectDomain(record.task_title || record.template_name).label }}
                  </span>
                  <span class="wb-title-text">{{ stripDomainPrefix(record.task_title) }}</span>
                </div>
              </a-tooltip>
            </template>
            <template v-else-if="column.key === 'source_batch'">
              <a-tooltip :title="record.source_file_name || submitModeLabel(record.submit_mode)" placement="topLeft">
                <div class="audit-source-cell">
                  <span class="dc-badge" :class="submitModeTone(record.submit_mode)">
                    {{ submitModeLabel(record.submit_mode) }}
                  </span>
                  <span class="audit-batch-name">{{ record.source_file_name || defaultBatchLabel(record) }}</span>
                </div>
              </a-tooltip>
            </template>
            <template v-else-if="column.key === 'record_count'">
              <div class="audit-count-cell tabular-num">
                <span class="audit-count-total">共 <strong>{{ record.record_count || 1 }}</strong> 条</span>
                <button
                  v-if="Number(record.precheck_error_count || 0) > 0 && record.audit_status === 'PENDING_REVIEW'"
                  type="button"
                  class="audit-precheck-chip"
                  title="上传预检发现疑似异常数据行，点击查看明细"
                  @click="openSubmissionDetail(record, true)"
                >
                  预检异常 {{ record.precheck_error_count }}
                </button>
              </div>
            </template>
            <template v-else-if="column.key === 'submitted_at'">
              <span class="mono-text tabular-num wb-time-text" :title="formatTaskTime(record.submitted_at)">{{ formatShortTime(record.submitted_at) }}</span>
            </template>
            <template v-else-if="column.key === 'audit_status'">
              <div
                v-if="getRowProgress(record) && (record.audit_status === 'IMPORTING' || getRowProgress(record)?.status === 'RUNNING')"
                class="inline-import-progress"
                role="progressbar"
                aria-valuemin="0"
                aria-valuemax="100"
                :aria-valuenow="getRowProgress(record)?.percent ?? 0"
                aria-label="数据导入进度"
              >
                <div class="inline-prog-head">
                  <span class="inline-prog-label">
                    <span class="inline-prog-pulse" />
                    入库中
                  </span>
                  <span class="mono-text tabular-num inline-prog-pct">
                    {{ getRowProgress(record)?.percent ?? 0 }}%
                    <span class="inline-prog-ratio">({{ getRowProgress(record)?.processed ?? 0 }}/{{ getRowProgress(record)?.total ?? (record.record_count || 1) }})</span>
                  </span>
                </div>
                <div class="inline-prog-track">
                  <div
                    class="inline-prog-fill is-running"
                    :style="{ width: `${Math.max(6, getRowProgress(record)?.percent ?? 0)}%` }"
                  />
                </div>
                <div class="inline-prog-meta mono-text tabular-num" role="status" aria-live="polite">
                  <span class="prog-ok">成 {{ getRowProgress(record)?.success ?? 0 }}</span>
                  <span class="prog-sep">/</span>
                  <span :class="Number(getRowProgress(record)?.failed || 0) > 0 ? 'prog-fail' : 'prog-muted'">败 {{ getRowProgress(record)?.failed ?? 0 }}</span>
                </div>
              </div>
              <div v-else-if="isTerminalImportStatus(record.audit_status)" class="inline-import-done">
                <div class="inline-done-top">
                  <span class="glow-pill" :class="auditStatusMeta(record.audit_status).pill">
                    <span class="dot" /> {{ auditStatusMeta(record.audit_status).label }}
                  </span>
                  <span v-if="hasImportStats(record)" class="mono-text tabular-num inline-done-counts">
                    <span class="prog-ok">{{ resolvedImportSuccess(record) }}</span>
                    <span class="prog-sep">/</span>
                    <span :class="resolvedImportFailed(record) > 0 ? 'prog-fail' : 'prog-muted'">{{ resolvedImportFailed(record) }}</span>
                  </span>
                </div>
                <div v-if="hasImportStats(record)" class="inline-prog-track compact">
                  <div
                    class="inline-prog-fill is-ok"
                    :style="{ width: `${importSuccessPct(record)}%` }"
                  />
                  <div
                    v-if="resolvedImportFailed(record) > 0"
                    class="inline-prog-fill is-fail"
                    :style="{ width: `${100 - importSuccessPct(record)}%` }"
                  />
                </div>
              </div>
              <span v-else class="glow-pill" :class="auditStatusMeta(record.audit_status).pill">
                <span class="dot" /> {{ auditStatusMeta(record.audit_status).label }}
              </span>
            </template>
            <template v-else-if="column.key === 'actions'">
              <div class="wb-row-actions">
                <button type="button" class="row-action" @click="openSubmissionDetail(record)">查看数据</button>
                <template v-if="record.audit_status === 'PENDING_REVIEW' && canReview(record.reviewer_id)">
                  <button
                    type="button"
                    class="row-action primary"
                    :disabled="submittingAuditId === record.id"
                    @click="doAudit(record.id, true)"
                  >通过并入库</button>
                  <button
                    type="button"
                    class="row-action danger"
                    :disabled="submittingAuditId === record.id"
                    @click="doAudit(record.id, false)"
                  >驳回</button>
                </template>
                <template v-else-if="record.audit_status === 'IMPORTING'">
                  <button type="button" class="row-action" disabled>入库中…</button>
                </template>
                <template v-else-if="record.import_job_id">
                  <button
                    type="button"
                    class="row-action"
                    :class="resolvedImportFailed(record) > 0 ? 'warn' : ''"
                    @click="openLinkedImportHistory(record)"
                  >
                    {{ resolvedImportFailed(record) > 0 ? `查看异常 (${resolvedImportFailed(record)})` : '导入历史' }}
                  </button>
                </template>
              </div>
            </template>
          </template>
        </a-table>
      </div>
    </div>

    <!-- ==================== Tab 4: 多周期统计分析（全图表化遥测视图） ==================== -->
    <div v-else-if="activeTab === 'stats'" class="workbench-tab-body workbench-tab-flush">
      <div ref="statsRootRef" class="workspace-frame stats-dashboard-frame">
        <div class="workspace-toolbar">
          <div class="stats-toolbar-left">
            <a-segmented v-model:value="granularity" :options="[
              { label: '按日', value: 'day' }, { label: '按周', value: 'week' },
              { label: '按月', value: 'month' }, { label: '按季', value: 'quarter' }, { label: '按年', value: 'year' }
            ]" @change="loadStats" />
            <span v-if="statsData" class="stats-toolbar-caption tabular-num">
              统计维度：{{ granularityLabel(granularity) }} · 覆盖 {{ (statsData.domainQuality || []).length }} 个业务专题
            </span>
          </div>
          <a-button :loading="statsLoading" @click="loadStats">刷新统计</a-button>
        </div>

        <div class="wb-stats-content" v-if="statsData">
          <!-- 统一紧凑遥测指标带 -->
          <div class="stats-telemetry-strip">
            <div class="stats-metric-cell">
              <span class="stats-metric-label">累计提交批次</span>
              <div class="stats-metric-row">
                <span class="stats-metric-val mono-text tabular-num">{{ statsData.totalSubmissions ?? 0 }}</span>
                <button
                  v-if="Number(statsData.pendingCount || 0) > 0"
                  type="button"
                  class="task-pending-chip tabular-num"
                  title="前往「填报记录审核」处理待审批次"
                  @click="jumpToPendingAuditFromStats"
                >
                  待审 {{ statsData.pendingCount }} 批
                </button>
              </div>
              <span class="stats-metric-sub">含在线填报、表格上传与离线数据包</span>
            </div>

            <span class="stats-metric-divider" aria-hidden="true" />

            <div class="stats-metric-cell">
              <span class="stats-metric-label">累计提报数据条</span>
              <div class="stats-metric-row">
                <span class="stats-metric-val mono-text tabular-num" style="color: #7dd3fc">{{ statsData.totalRecords ?? 0 }}</span>
                <span class="stats-metric-unit">条</span>
              </div>
              <span class="stats-metric-sub">所有批次解析聚合后的业务数据总规模</span>
            </div>

            <span class="stats-metric-divider" aria-hidden="true" />

            <div class="stats-metric-cell">
              <span class="stats-metric-label">累计成功入库 / 异常拦截</span>
              <div class="stats-metric-row mono-text tabular-num">
                <span class="stats-metric-val" style="color: var(--status-ok)">{{ statsData.totalImportedRows ?? 0 }}</span>
                <span class="stats-metric-slash">/</span>
                <span class="stats-metric-val-sm" :style="{ color: Number(statsData.totalFailedRows || 0) > 0 ? 'var(--status-danger)' : 'var(--text-muted)' }">
                  {{ statsData.totalFailedRows ?? 0 }}
                </span>
              </div>
              <span class="stats-metric-sub">已通过校验写库行数与异常隔离行数</span>
            </div>

            <span class="stats-metric-divider" aria-hidden="true" />

            <div class="stats-metric-cell stats-metric-rate">
              <div class="stats-rate-head">
                <span class="stats-metric-label">入库校验综合通过率</span>
                <span class="stats-rate-pct mono-text tabular-num">{{ Number(statsData.importPassRate ?? 100).toFixed(1) }}%</span>
              </div>
              <div class="inline-prog-track stats-rate-track">
                <div
                  class="inline-prog-fill is-ok"
                  :style="{ width: `${Math.min(100, Math.max(0, Number(statsData.importPassRate ?? 100)))}%` }"
                />
                <div
                  v-if="Number(statsData.importPassRate ?? 100) < 100"
                  class="inline-prog-fill is-fail"
                  :style="{ width: `${Math.max(0, 100 - Number(statsData.importPassRate ?? 100))}%` }"
                />
              </div>
              <span class="stats-metric-sub">基于全部历史入库批次成功与失败行计算</span>
            </div>
          </div>

          <!-- 第一行：非对称核心主图（15 : 9） -->
          <a-row :gutter="[14, 14]">
            <a-col :xs="24" :lg="15">
              <div class="wb-surface-panel stats-chart-card">
                <div class="dc-section-head">
                  <span class="dc-section-title">
                    多周期提报趋势与数据量走势
                    <span class="dc-badge tone-blue">{{ granularityLabel(granularity) }}</span>
                  </span>
                  <span class="dc-section-sub">柱状为数据条数 · 折线为提交批次与均值基线</span>
                </div>
                <div ref="trendChartRef" class="stats-chart-canvas stats-chart-hero" />
              </div>
            </a-col>
            <a-col :xs="24" :lg="9">
              <div class="wb-surface-panel stats-chart-card">
                <div class="dc-section-head">
                  <span class="dc-section-title">审核与入库终态分布</span>
                  <span class="dc-section-sub">按批次状态实时占比</span>
                </div>
                <div ref="statusChartRef" class="stats-chart-canvas stats-chart-hero" />
              </div>
            </a-col>
          </a-row>

          <!-- 第二行：三栏诊断图表组（8 : 8 : 8） -->
          <a-row :gutter="[14, 14]">
            <a-col :xs="24" :lg="8">
              <div class="wb-surface-panel stats-chart-card">
                <div class="dc-section-head">
                  <span class="dc-section-title">提报渠道方式构成</span>
                  <span class="dc-section-sub">内圈批次 · 外圈数据条</span>
                </div>
                <div ref="modeChartRef" class="stats-chart-canvas stats-chart-sub" />
              </div>
            </a-col>
            <a-col :xs="24" :lg="8">
              <div class="wb-surface-panel stats-chart-card">
                <div class="dc-section-head">
                  <span class="dc-section-title">业务专题入库质量对比</span>
                  <span class="dc-section-sub">成功入库行 vs 校验异常行</span>
                </div>
                <div ref="domainChartRef" class="stats-chart-canvas stats-chart-sub" />
              </div>
            </a-col>
            <a-col :xs="24" :lg="8">
              <div class="wb-surface-panel stats-chart-card">
                <div class="dc-section-head">
                  <span class="dc-section-title">填报任务活跃度 TOP 8</span>
                  <span class="dc-section-sub">按累计提报与入库规模降序</span>
                </div>
                <div ref="taskRankChartRef" class="stats-chart-canvas stats-chart-sub" />
              </div>
            </a-col>
          </a-row>
        </div>

        <div v-else class="dc-empty">
          <div class="dc-empty-icon"><AppstoreOutlined /></div>
          <div class="dc-empty-title">正在载入填报统计图表</div>
          <div class="dc-empty-desc">点击右上角「刷新统计」获取多周期填报趋势、状态占比与业务专题质量分析。</div>
        </div>
      </div>
    </div>

    <!-- ==================== 表单设计预览与模拟校验弹窗 ==================== -->
    <a-modal
      v-model:open="previewModalOpen"
      :title="`表单预览 · ${tplForm.name || '未命名模板'}`"
      width="780px"
    >
      <template #footer>
        <a-space>
          <a-button @click="resetPreviewData">重置输入</a-button>
          <a-button type="primary" @click="runPreviewValidation">模拟校验</a-button>
          <a-button @click="previewModalOpen = false">关闭</a-button>
        </a-space>
      </template>
      <div class="preview-meta-bar">
        <span>落库表：<code class="mono-text">{{ tplForm.targetTable || '未配置' }}</code></span>
        <span>布局：{{ gridColumns }} 列 · 共 {{ tplSchema.fields.length }} 个字段</span>
      </div>
      <a-alert
        v-if="previewErrors.length"
        type="error"
        show-icon
        style="margin-bottom: 14px"
        :message="`发现 ${previewErrors.length} 项校验未通过`"
      >
        <template #description>
          <ul style="margin: 4px 0 0; padding-left: 18px">
            <li v-for="(err, idx) in previewErrors" :key="idx">{{ err }}</li>
          </ul>
        </template>
      </a-alert>
      <a-form layout="vertical">
        <div class="preview-form-grid" :style="{ '--preview-cols': String(gridColumns) }">
          <div
            v-for="(f, idx) in tplSchema.fields"
            :key="f.key + idx"
            :style="f.span === 'full' ? { gridColumn: '1 / -1' } : undefined"
          >
            <a-form-item :label="f.label || f.key" :required="f.required">
              <a-select
                v-if="f.widget === 'SELECT'"
                v-model:value="previewData[f.key]"
                :placeholder="f.placeholder || `请选择${f.label}`"
                allow-clear
              >
                <a-select-option v-for="o in f.options || []" :key="o" :value="o">{{ o }}</a-select-option>
              </a-select>
              <a-checkbox-group
                v-else-if="f.widget === 'CHECKBOX'"
                v-model:value="previewData[f.key]"
                :options="f.options?.length ? f.options : ['选项一', '选项二']"
              />
              <a-input-number
                v-else-if="f.widget === 'NUMBER'"
                v-model:value="previewData[f.key]"
                :min="f.min"
                :max="f.max"
                :placeholder="f.placeholder || '请输入数值'"
                style="width: 100%"
              />
              <a-textarea
                v-else-if="f.widget === 'RICHTEXT' || f.widget === 'SUB_TABLE'"
                v-model:value="previewData[f.key]"
                :rows="3"
                :placeholder="f.placeholder || getWidgetMeta(f.widget).defaultPlaceholder"
              />
              <a-input
                v-else
                v-model:value="previewData[f.key]"
                :type="f.widget === 'DATE' ? 'date' : 'text'"
                :placeholder="f.placeholder || getWidgetMeta(f.widget).defaultPlaceholder"
              />
            </a-form-item>
          </div>
        </div>
      </a-form>
    </a-modal>

    <!-- 下发任务弹窗 -->
    <a-modal v-model:open="taskModalOpen" title="下发填报任务" @ok="createTask">
      <a-form layout="vertical">
        <a-form-item label="任务标题" required><a-input v-model:value="newTask.title" /></a-form-item>
        <a-form-item label="关联模板" required>
          <a-select v-model:value="newTask.templateId">
            <a-select-option v-for="t in templates" :key="t.id" :value="t.id">{{ t.name }}</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item label="截止时间 (ISO)"><a-input v-model:value="newTask.deadline" placeholder="2026-11-30T23:59:59Z" /></a-form-item>
      </a-form>
    </a-modal>

    <!-- 在线填报弹窗（同步尊重列数 / 整行跨列 / 占位提示 / 多选） -->
    <a-modal v-model:open="fillModalOpen" :title="`在线数据填报 - ${fillTask?.title || ''}`" @ok="submitOnline" width="720px">
      <a-form layout="vertical">
        <div
          class="preview-form-grid"
          :style="{ '--preview-cols': String(fillSchema.layout?.columns || 2) }"
        >
          <div
            v-for="f in fillSchema.fields || []"
            :key="f.key"
            :style="f.span === 'full' ? { gridColumn: '1 / -1' } : undefined"
          >
            <a-form-item :label="f.label" :required="f.required">
              <a-select
                v-if="f.widget === 'SELECT'"
                v-model:value="fillData[f.key]"
                :placeholder="f.placeholder || `请选择${f.label}`"
                allow-clear
              >
                <a-select-option v-for="o in f.options || []" :key="o" :value="o">{{ o }}</a-select-option>
              </a-select>
              <a-checkbox-group
                v-else-if="f.widget === 'CHECKBOX'"
                v-model:value="fillData[f.key]"
                :options="f.options?.length ? f.options : ['选项一', '选项二']"
              />
              <a-input-number
                v-else-if="f.widget === 'NUMBER'"
                v-model:value="fillData[f.key]"
                :min="f.min"
                :max="f.max"
                :placeholder="f.placeholder || ''"
                style="width: 100%"
              />
              <a-textarea
                v-else-if="f.widget === 'RICHTEXT' || f.widget === 'SUB_TABLE'"
                v-model:value="fillData[f.key]"
                :rows="2"
                :placeholder="f.placeholder || ''"
              />
              <a-input
                v-else
                v-model:value="fillData[f.key]"
                :type="f.widget === 'DATE' ? 'date' : 'text'"
                :placeholder="f.placeholder || (f.widget === 'GEO_POINT' ? '116.4074,39.9042' : '')"
              />
            </a-form-item>
          </div>
        </div>
      </a-form>
    </a-modal>

    <!-- 任务专属：导入历史与异常回溯抽屉 -->
    <a-drawer
      v-model:open="historyDrawerOpen"
      title="任务导入历史与异常回溯"
      width="880px"
    >
      <div v-if="historyTask" class="task-history-drawer">
        <!-- 任务上下文头卡 -->
        <div class="task-history-hero">
          <div class="task-history-hero-info">
            <div class="wb-title-cell">
              <span class="dc-badge" :class="`tone-${domainTone(historyTask.title || historyTask.template_name)}`">
                {{ detectDomain(historyTask.title || historyTask.template_name).label }}
              </span>
              <span class="task-history-hero-title">{{ stripDomainPrefix(historyTask.title) }}</span>
              <span class="glow-pill" :class="historyTask.status === 'ARCHIVED' ? 'muted' : 'ok'" style="height: 20px">
                <span class="dot" /> {{ historyTask.status === 'ARCHIVED' ? '已归档' : '进行中' }}
              </span>
            </div>
            <div class="task-history-hero-sub">
              关联模板：<span>{{ historyTask.template_name }}</span>
              <template v-if="Number(historyTask.pending_audit_count || 0) > 0">
                <span style="margin: 0 6px; color: var(--color-faint)">·</span>
                <button type="button" class="drawer-inline-link" @click="jumpToTaskAuditFromHistory">
                  另有 {{ historyTask.pending_audit_count }} 个待审批次，前往审核
                </button>
              </template>
            </div>
          </div>
          <a-space :size="8">
            <a-button size="small" :loading="historyLoading" @click="loadImportJobs(historyTask.id)">刷新</a-button>
            <a-upload
              v-if="historyTask.status !== 'ARCHIVED'"
              :customRequest="(opt: any) => uploadTaskExcel(historyTask, opt)"
              :showUploadList="false"
              :disabled="importingTaskId === historyTask.id"
              accept=".xlsx,.xls,.csv"
            >
              <a-button size="small" type="primary" :loading="importingTaskId === historyTask.id">
                上传表格 (.xlsx)
              </a-button>
            </a-upload>
          </a-space>
        </div>

        <!-- 汇总指标条 -->
        <div class="task-history-summary">
          <div class="history-kpi-box">
            <span class="history-kpi-label">入库批次</span>
            <span class="history-kpi-val mono-text tabular-num">{{ importJobs.length }}</span>
          </div>
          <div class="history-kpi-box">
            <span class="history-kpi-label">累计成功行</span>
            <span class="history-kpi-val mono-text tabular-num" style="color: var(--status-ok)">{{ historyTotalSuccess }}</span>
          </div>
          <div class="history-kpi-box">
            <span class="history-kpi-label">累计失败行</span>
            <span class="history-kpi-val mono-text tabular-num" :style="{ color: historyTotalFailed > 0 ? 'var(--status-danger)' : 'var(--text-muted)' }">
              {{ historyTotalFailed }}
            </span>
          </div>
        </div>

        <!-- 导入批次表 -->
        <div class="dc-section-head">
          <span class="dc-section-title">关联入库历史记录</span>
          <span class="dc-section-sub">覆盖在线填报、表格上传与离线包审核入库结果 · 点击「异常」查看明细</span>
        </div>

        <a-table
          :dataSource="importJobs"
          :columns="importJobCols"
          rowKey="id"
          size="small"
          :loading="historyLoading"
          :pagination="{ pageSize: 6, hideOnSinglePage: true }"
          :rowClassName="(rec: any) => (rec.id === currentErrJobId ? 'is-selected-job-row' : '')"
        >
          <template #emptyText>
            <div class="dc-empty" style="padding: 32px 16px">
              <div class="dc-empty-title">该任务暂无导入历史记录</div>
              <div class="dc-empty-desc">提交在线填报、表格或离线包并在「填报记录审核」点击「通过并入库」后，成功与失败记录将自动关联展示在此。</div>
            </div>
          </template>
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'source_mode'">
              <span class="dc-badge" :class="submitModeTone(record.resolved_source_mode || record.source_mode)">
                {{ submitModeLabel(record.resolved_source_mode || record.source_mode) }}
              </span>
            </template>
            <template v-else-if="column.key === 'status'">
              <span class="glow-pill" :class="importJobStatusMeta(record.status).pill">
                <span class="dot" /> {{ importJobStatusMeta(record.status).label }}
              </span>
            </template>
            <template v-else-if="column.key === 'counts'">
              <span class="mono-text tabular-num">
                <strong style="color: var(--status-ok)">{{ record.success_rows }}</strong>
                <span style="color: var(--color-faint); margin: 0 3px">/</span>
                <strong :style="{ color: record.failed_rows > 0 ? 'var(--status-danger)' : 'var(--text-muted)' }">{{ record.failed_rows }}</strong>
              </span>
            </template>
            <template v-else-if="column.key === 'created_at'">
              <span class="mono-text tabular-num wb-time-text">{{ formatTaskTime(record.created_at) }}</span>
            </template>
            <template v-else-if="column.key === 'actions'">
              <div class="wb-row-actions">
                <button
                  type="button"
                  class="row-action primary tabular-num"
                  @click="selectErrorJob(record)"
                >
                  {{ currentErrJobId === record.id ? '已选中异常' : `异常 (${record.failed_rows})` }}
                </button>
                <button
                  type="button"
                  class="row-action"
                  :disabled="!record.failed_rows"
                  @click="exportImportErrors(record.id)"
                >
                  导出 Excel
                </button>
              </div>
            </template>
          </template>
        </a-table>

        <!-- 抽屉内联异常行回溯区 -->
        <div v-if="currentErrJobId" class="task-error-panel">
          <div class="dc-section-head">
            <span class="dc-section-title">
              异常行回溯明细
              <span class="dc-code-chip">{{ currentErrJobFile || `批次 #${currentErrJobId}` }}</span>
            </span>
            <a-space :size="8">
              <a-input-search
                v-model:value="errKeyword"
                size="small"
                placeholder="按异常原因筛选..."
                style="width: 210px"
                allow-clear
                @search="reloadImportErrors"
              />
              <a-button size="small" :disabled="!importErrors.length" @click="exportImportErrors(currentErrJobId)">
                导出异常 Excel
              </a-button>
            </a-space>
          </div>
          <a-table
            :dataSource="importErrors"
            :columns="errCols"
            rowKey="id"
            size="small"
            :pagination="{ pageSize: 8, hideOnSinglePage: true }"
          >
            <template #emptyText>
              <div class="dc-empty" style="padding: 24px 16px">
                <div class="dc-empty-title">该批次无异常数据</div>
              </div>
            </template>
            <template #bodyCell="{ column, record }">
              <template v-if="column.dataIndex === 'row_no'">
                <span class="dc-badge tone-amber tabular-num">第 {{ record.row_no }} 行</span>
              </template>
              <template v-else-if="column.dataIndex === 'error_reason'">
                <span style="color: #fca5a5">{{ record.error_reason }}</span>
              </template>
            </template>
          </a-table>
        </div>
      </div>
    </a-drawer>

    <!-- 填报数据审核详情抽屉（支持单条明细 & 批次表格预览 + 同步实时入库进度） -->
    <a-drawer
      v-model:open="detailDrawerOpen"
      :title="`填报批次审核详情 #${detailSubmission?.id || ''}`"
      width="780px"
    >
      <a-spin :spinning="detailLoading">
        <div v-if="detailSubmission" class="audit-detail-body">
          <!-- 顶部身份与上下文卡片 -->
          <div class="audit-hero-card">
            <div class="audit-hero-badges">
              <span class="dc-badge" :class="`tone-${domainTone(detailSubmission.task_title || detailSubmission.template_name)}`">
                {{ detectDomain(detailSubmission.task_title || detailSubmission.template_name).label }}
              </span>
              <span class="dc-badge" :class="submitModeTone(detailSubmission.submit_mode)">
                {{ submitModeLabel(detailSubmission.submit_mode) }}
              </span>
              <span class="dc-badge tone-slate tabular-num">
                共 {{ detailSubmission.record_count || detailRecords.length || 1 }} 条
              </span>
              <span
                v-if="Number(detailSubmission.precheck_error_count || 0) > 0 && detailSubmission.audit_status === 'PENDING_REVIEW'"
                class="dc-badge tone-amber tabular-num"
              >
                预检异常 {{ detailSubmission.precheck_error_count }} 条
              </span>
              <span class="glow-pill" :class="auditStatusMeta(detailSubmission.audit_status).pill" style="margin-left: auto">
                <span class="dot" /> {{ auditStatusMeta(detailSubmission.audit_status).label }}
              </span>
            </div>

            <div class="audit-hero-title">{{ stripDomainPrefix(detailSubmission.task_title) }}</div>

            <div class="audit-hero-grid">
              <div class="audit-hero-kv">
                <span class="audit-kv-label">批次 / 来源文件</span>
                <span class="audit-kv-val" :title="detailSubmission.source_file_name || defaultBatchLabel(detailSubmission)">
                  {{ detailSubmission.source_file_name || defaultBatchLabel(detailSubmission) }}
                </span>
              </div>
              <div class="audit-hero-kv">
                <span class="audit-kv-label">关联模板</span>
                <span class="audit-kv-val" :title="detailSubmission.template_name">{{ detailSubmission.template_name || '—' }}</span>
              </div>
              <div class="audit-hero-kv">
                <span class="audit-kv-label">填报人 / 提交时间</span>
                <span class="audit-kv-val mono-text tabular-num">
                  {{ detailSubmission.submitted_by_name || `用户#${detailSubmission.submitted_by}` }} · {{ formatTaskTime(detailSubmission.submitted_at) }}
                </span>
              </div>
            </div>

            <div v-if="detailSubmission.audit_comment" class="audit-comment-banner" :class="detailSubmission.audit_status === 'REJECTED' || detailSubmission.audit_status === 'IMPORT_FAILED' ? 'is-reject' : 'is-pass'">
              <span class="audit-comment-tag">审核意见</span>
              <span>{{ detailSubmission.audit_comment }}</span>
            </div>
          </div>

          <!-- 同步实时导入进度卡片（点击「通过并入库」后实时推进，完成后保留终态汇总） -->
          <div
            v-if="detailProgressInfo"
            class="drawer-import-progress-card"
            :class="`is-${detailProgressInfo.tone}`"
            role="progressbar"
            aria-valuemin="0"
            aria-valuemax="100"
            :aria-valuenow="detailProgressInfo.percent"
            aria-label="批次导入进度"
          >
            <div class="drawer-prog-head">
              <div class="drawer-prog-title">
                <span v-if="detailProgressInfo.running" class="inline-prog-pulse" />
                <span>{{ detailProgressInfo.title }}</span>
                <span v-if="detailProgressInfo.durationMs > 0 && !detailProgressInfo.running" class="drawer-prog-dur mono-text tabular-num">
                  耗时 {{ detailProgressInfo.durationMs }} ms
                </span>
              </div>
              <span class="mono-text tabular-num drawer-prog-pct">
                {{ detailProgressInfo.percent }}%
                <span class="inline-prog-ratio">({{ detailProgressInfo.processed }} / {{ detailProgressInfo.total }})</span>
              </span>
            </div>

            <div class="inline-prog-track drawer-track">
              <div
                v-if="detailProgressInfo.running"
                class="inline-prog-fill is-running"
                :style="{ width: `${Math.max(6, detailProgressInfo.percent)}%` }"
              />
              <template v-else>
                <div
                  class="inline-prog-fill is-ok"
                  :style="{ width: `${detailProgressInfo.successPct}%` }"
                />
                <div
                  v-if="detailProgressInfo.failed > 0"
                  class="inline-prog-fill is-fail"
                  :style="{ width: `${100 - detailProgressInfo.successPct}%` }"
                />
              </template>
            </div>

            <div class="drawer-prog-foot">
              <div class="drawer-prog-metrics mono-text tabular-num" role="status" aria-live="polite">
                <span>总计 <strong>{{ detailProgressInfo.total }}</strong> 条</span>
                <span class="prog-ok">成功 <strong>{{ detailProgressInfo.success }}</strong> 条</span>
                <span :class="detailProgressInfo.failed > 0 ? 'prog-fail' : 'prog-muted'">
                  失败 <strong>{{ detailProgressInfo.failed }}</strong> 条
                </span>
              </div>
              <div v-if="!detailProgressInfo.running && detailProgressInfo.jobId" class="wb-row-actions">
                <button
                  type="button"
                  class="row-action"
                  :class="detailProgressInfo.failed > 0 ? 'warn' : 'primary'"
                  @click="openLinkedImportHistory(detailSubmission)"
                >
                  {{ detailProgressInfo.failed > 0 ? `查看异常明细 (${detailProgressInfo.failed})` : '查看任务导入历史' }}
                </button>
                <button
                  v-if="detailProgressInfo.failed > 0"
                  type="button"
                  class="row-action"
                  @click="exportImportErrors(detailProgressInfo.jobId)"
                >
                  导出异常 Excel
                </button>
              </div>
            </div>
          </div>

          <!-- 多条批次数据预览表格 -->
          <template v-if="detailRecords.length > 1">
            <div class="dc-section-head" style="margin-top: 18px">
              <span class="dc-section-title">
                批次数据明细
                <span class="dc-badge tone-blue tabular-num">共 {{ detailRecords.length }} 行</span>
                <span v-if="detailPrecheckErrorMap.size > 0" class="dc-badge tone-amber tabular-num">
                  预检异常 {{ detailPrecheckErrorMap.size }} 行
                </span>
              </span>
              <a-space :size="8">
                <button
                  v-if="detailPrecheckErrorMap.size > 0"
                  type="button"
                  class="row-action"
                  :class="{ primary: detailOnlyErrors }"
                  @click="detailOnlyErrors = !detailOnlyErrors"
                >
                  {{ detailOnlyErrors ? '显示全部行' : `仅看异常行 (${detailPrecheckErrorMap.size})` }}
                </button>
                <button type="button" class="row-action" @click="copySubmissionJson">复制 JSON</button>
              </a-space>
            </div>

            <a-table
              :dataSource="detailBatchTableRows"
              :columns="detailBatchColumns"
              rowKey="__rowIdx"
              size="small"
              :scroll="{ x: 680 }"
              :pagination="{ pageSize: 8, hideOnSinglePage: true }"
              :rowClassName="(rec: any) => (rec.__precheckErr ? 'is-precheck-error-row' : '')"
            >
              <template #bodyCell="{ column, record }">
                <template v-if="column.key === '__rowNo'">
                  <span class="mono-text tabular-num wb-muted-text">#{{ record.__rowNo }}</span>
                </template>
                <template v-else-if="column.key === '__precheck'">
                  <a-tooltip v-if="record.__precheckErr" :title="record.__precheckErr" placement="topLeft">
                    <span class="batch-err-pill">{{ record.__precheckErr }}</span>
                  </a-tooltip>
                  <span v-else class="batch-ok-pill">通过</span>
                </template>
              </template>
            </a-table>
          </template>

          <!-- 单条数据字段明细 -->
          <template v-else>
            <a-alert
              v-if="detailPrecheckErrorList.length > 0 && detailSubmission.audit_status === 'PENDING_REVIEW'"
              type="warning"
              show-icon
              style="margin-top: 14px"
              message="上传预检提示：该条记录存在校验异常，点击「通过并入库」时将被拦截并记入导入失败历史"
              :description="detailPrecheckErrorList.map((e: any) => e.reason).join('；')"
            />

            <div class="dc-section-head" style="margin-top: 18px">
              <span class="dc-section-title">
                填报字段明细
                <span class="dc-badge tone-blue tabular-num">已填 {{ detailFilledCount }} / {{ detailFields.length }} 项</span>
                <span v-if="detailMissingRequiredCount > 0" class="dc-badge tone-rose tabular-num">
                  缺必填 {{ detailMissingRequiredCount }} 项
                </span>
              </span>
              <button type="button" class="row-action primary" @click="copySubmissionJson">复制 JSON</button>
            </div>

            <div v-if="detailFields.length" class="audit-field-list">
              <div
                v-for="field in detailFields"
                :key="field.key"
                class="audit-field-row"
                :class="{ 'is-missing': field.isMissingRequired }"
              >
                <div class="audit-field-meta">
                  <div class="audit-field-label">
                    <span v-if="field.required" class="audit-req-star" aria-label="必填">*</span>
                    <span>{{ field.label }}</span>
                  </div>
                  <span class="audit-field-key mono-text">{{ field.key }}</span>
                </div>

                <div class="audit-field-content">
                  <span v-if="field.isEmpty" class="audit-field-val empty">
                    {{ field.isMissingRequired ? '必填项未填写' : '未填写' }}
                  </span>
                  <span v-else-if="field.widget === 'NUMBER'" class="audit-val-number mono-text tabular-num">
                    {{ field.displayValue }}
                  </span>
                  <span v-else-if="field.widget === 'DATE'" class="dc-code-chip tabular-num">
                    {{ field.displayValue }}
                  </span>
                  <span v-else-if="field.widget === 'GEO_POINT'" class="dc-code-chip geo tabular-num">
                    {{ field.displayValue }}
                  </span>
                  <span v-else-if="field.widget === 'SELECT' || field.widget === 'RADIO'" class="dc-badge tone-cyan">
                    {{ field.displayValue }}
                  </span>
                  <div v-else-if="field.isLongText" class="audit-val-long">
                    {{ field.displayValue }}
                  </div>
                  <span v-else class="audit-field-val">
                    {{ field.displayValue }}
                  </span>
                </div>
              </div>
            </div>

            <div v-else class="dc-empty" style="padding: 28px 16px">
              <div class="dc-empty-title">暂无可展示的填报字段</div>
            </div>
          </template>

          <a-collapse ghost style="margin-top: 14px">
            <a-collapse-panel key="raw" header="查看原始提交 JSON（前 20 条）">
              <pre class="audit-raw-json">{{ detailRawJsonPreview }}</pre>
            </a-collapse-panel>
          </a-collapse>

          <!-- 待审核操作区 -->
          <div v-if="detailSubmission.audit_status === 'PENDING_REVIEW' && !canReview(detailSubmission.reviewer_id)" class="audit-detail-actions">
            仅{{ detailSubmission.reviewer_id ? '任务指定审核人、' : '' }}管理员或数据审核员可审核。
          </div>
          <div v-else-if="detailSubmission.audit_status === 'PENDING_REVIEW'" class="audit-detail-actions">
            <div class="audit-quick-chips">
              <span class="audit-quick-label">快捷意见</span>
              <button
                v-for="tip in ['数据核对无误，同意整批入库', '部分数值异常请复核', '信息不完整请补填后重提']"
                :key="tip"
                type="button"
                class="audit-quick-chip"
                @click="auditCommentInput = tip"
              >
                {{ tip }}
              </button>
            </div>
            <a-input
              v-model:value="auditCommentInput"
              placeholder="可选填写审核意见（通过或驳回原因）"
              style="margin-bottom: 12px"
            />
            <div class="audit-action-btns">
              <a-button
                type="primary"
                :loading="submittingAuditId === detailSubmission.id"
                @click="doAudit(detailSubmission.id, true, auditCommentInput)"
              >通过并入库</a-button>
              <a-button
                danger
                :disabled="submittingAuditId === detailSubmission.id"
                @click="doAudit(detailSubmission.id, false, auditCommentInput)"
              >驳回</a-button>
            </div>
          </div>
        </div>
      </a-spin>
    </a-drawer>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, onUnmounted, nextTick } from 'vue'
import * as echarts from 'echarts'
import { message, Modal } from 'ant-design-vue'
import {
  PlusOutlined,
  CloseOutlined,
  PushpinOutlined,
  DeleteOutlined,
  CopyOutlined,
  EyeOutlined,
  SaveOutlined,
  DownOutlined,
  DatabaseOutlined,
  TableOutlined,
  BranchesOutlined,
  SearchOutlined,
  DownloadOutlined,
  AppstoreOutlined,
  ThunderboltOutlined,
  FormOutlined,
  CheckOutlined
} from '@ant-design/icons-vue'
import http from '../api/http'
import { canReview } from '../api/session'
import { usePageAdapter } from '../assistant/usePageAdapter'
import FormFieldCard from '../components/form/FormFieldCard.vue'
import {
  FORM_WIDGETS,
  BASIC_WIDGETS,
  ADVANCED_WIDGETS,
  getWidgetMeta,
  type WidgetMeta,
  type FormFieldSchema,
  type FormLogicRule
} from '../components/form/formWidgets'

const workbenchTabs = [
  { key: 'designer', label: '模板设计器' },
  { key: 'tasks', label: '填报任务与在线/离线提交' },
  { key: 'audit', label: '填报记录审核' },
  { key: 'stats', label: '填报统计分析' }
]

const activeTab = ref('designer')
const inspectorOpen = ref(false)
const inspectorTab = ref<'field' | 'rules'>('field')
const paletteOpen = ref(false)
const palettePinned = ref(true)
const tplMenuOpen = ref(false)
const tablePopoverOpen = ref(false)
const tplSearch = ref('')
const widgetKeyword = ref('')

const templates = ref<any[]>([])
const datasources = ref<any[]>([])
const dsTables = ref<string[]>([])
const currentTplId = ref<number | undefined>(undefined)
const savingTpl = ref(false)
const dirty = ref(false)
const tplComboRef = ref<HTMLElement | null>(null)
const tplNameInputRef = ref<HTMLInputElement | null>(null)

const toggleTplMenu = () => {
  tablePopoverOpen.value = false
  tplMenuOpen.value = !tplMenuOpen.value
}

const onWindowMouseDown = (e: PointerEvent) => {
  if (tplMenuOpen.value && tplComboRef.value && !tplComboRef.value.contains(e.target as Node)) {
    tplMenuOpen.value = false
  }
}

const tplForm = reactive({
  name: '新建填报模板',
  mode: 'MANUAL',
  datasourceId: 1,
  targetTable: 'form_custom_data'
})
const tplSchema = reactive<{
  version: string
  layout: { columns: number }
  fields: FormFieldSchema[]
  logicRules: FormLogicRule[]
}>({
  version: '1.0',
  layout: { columns: 2 },
  fields: [],
  logicRules: []
})

const selectedFieldIdx = ref<number>(-1)
const activeRuleIdx = ref<number>(0)
const newOptionText = ref('')

// 画布轻提示浮标
const canvasNotice = ref('')
let noticeTimer: number | null = null
const showNotice = (text: string) => {
  canvasNotice.value = text
  if (noticeTimer) window.clearTimeout(noticeTimer)
  noticeTimer = window.setTimeout(() => {
    canvasNotice.value = ''
  }, 2100)
}

const markDirty = () => {
  dirty.value = true
}

const gridColumns = computed(() => {
  const c = Number(tplSchema.layout?.columns)
  return c === 1 || c === 2 || c === 3 ? c : 2
})

const setColumns = (cols: number) => {
  tplSchema.layout.columns = cols
  markDirty()
  showNotice(`已切换为 ${cols} 列布局`)
}

const cycleColumns = () => {
  const next = gridColumns.value === 2 ? 3 : gridColumns.value === 3 ? 1 : 2
  setColumns(next)
}

const activeField = computed<FormFieldSchema | null>(() =>
  selectedFieldIdx.value >= 0 ? tplSchema.fields[selectedFieldIdx.value] || null : null
)

const requiredFieldCount = computed(() => tplSchema.fields.filter((f) => f.required).length)

const fieldKeyCountMap = computed<Record<string, number>>(() => {
  const map: Record<string, number> = {}
  for (const f of tplSchema.fields) {
    const k = (f.key || '').trim()
    if (!k) continue
    map[k] = (map[k] || 0) + 1
  }
  return map
})

const fieldRuleCountMap = computed<Record<string, number>>(() => {
  const map: Record<string, number> = {}
  for (const f of tplSchema.fields) {
    const k = (f.key || '').trim()
    if (!k) continue
    const regex = new RegExp(`\\b${k.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\b`)
    let cnt = 0
    for (const r of tplSchema.logicRules) {
      if (r.expr && regex.test(r.expr)) cnt += 1
    }
    map[k] = cnt
  }
  return map
})

const filteredTemplates = computed(() => {
  const kw = tplSearch.value.trim().toLowerCase()
  if (!kw) return templates.value
  return templates.value.filter(
    (t) =>
      String(t.name || '').toLowerCase().includes(kw) ||
      String(t.target_table || '').toLowerCase().includes(kw)
  )
})

const filteredBasicWidgets = computed(() => {
  const kw = widgetKeyword.value.trim().toLowerCase()
  if (!kw) return BASIC_WIDGETS
  return BASIC_WIDGETS.filter(
    (w) => w.label.toLowerCase().includes(kw) || w.widget.toLowerCase().includes(kw) || w.desc.toLowerCase().includes(kw)
  )
})

const filteredAdvWidgets = computed(() => {
  const kw = widgetKeyword.value.trim().toLowerCase()
  if (!kw) return ADVANCED_WIDGETS
  return ADVANCED_WIDGETS.filter(
    (w) => w.label.toLowerCase().includes(kw) || w.widget.toLowerCase().includes(kw) || w.desc.toLowerCase().includes(kw)
  )
})

const regexPresets = [
  { label: '手机号', pattern: '^1[3-9]\\d{9}$' },
  { label: '邮箱', pattern: '^[\\w.-]+@[\\w.-]+\\.\\w+$' },
  { label: '纯数字', pattern: '^\\d+$' },
  { label: '身份证', pattern: '^\\d{17}[\\dXx]$' }
]

const generateUniqueKey = (base = 'field') => {
  const existing = new Set(tplSchema.fields.map((f) => f.key))
  let idx = tplSchema.fields.length + 1
  let candidate = `${base}_${idx}`
  while (existing.has(candidate)) {
    idx += 1
    candidate = `${base}_${idx}`
  }
  return candidate
}

const createFieldFromWidget = (w: WidgetMeta): FormFieldSchema => {
  const field: FormFieldSchema = {
    key: generateUniqueKey(w.widget.toLowerCase()),
    label: w.label,
    widget: w.widget,
    required: false,
    span: w.defaultSpan || 'auto'
  }
  if (w.defaultOptions?.length) {
    field.options = [...w.defaultOptions]
  }
  return field
}

const selectField = (idx: number) => {
  selectedFieldIdx.value = idx
  inspectorTab.value = 'field'
  inspectorOpen.value = true
}

const closeInspector = () => {
  inspectorOpen.value = false
  selectedFieldIdx.value = -1
}

const toggleRulesInspector = () => {
  if (inspectorOpen.value && inspectorTab.value === 'rules') {
    inspectorOpen.value = false
  } else {
    inspectorTab.value = 'rules'
    inspectorOpen.value = true
  }
}

const onCanvasBackdropClick = () => {
  inspectorOpen.value = false
  selectedFieldIdx.value = -1
  if (!palettePinned.value) {
    paletteOpen.value = false
  }
}

const addFieldFromPalette = (w: WidgetMeta, insertAt?: number) => {
  const newField = createFieldFromWidget(w)
  let targetIdx: number
  if (typeof insertAt === 'number' && insertAt >= 0 && insertAt <= tplSchema.fields.length) {
    tplSchema.fields.splice(insertAt, 0, newField)
    targetIdx = insertAt
  } else if (selectedFieldIdx.value >= 0 && selectedFieldIdx.value < tplSchema.fields.length) {
    targetIdx = selectedFieldIdx.value + 1
    tplSchema.fields.splice(targetIdx, 0, newField)
  } else {
    tplSchema.fields.push(newField)
    targetIdx = tplSchema.fields.length - 1
  }
  selectedFieldIdx.value = targetIdx
  inspectorTab.value = 'field'
  inspectorOpen.value = true
  markDirty()
  showNotice(`已添加「${w.label}」`)
  if (!palettePinned.value) {
    paletteOpen.value = false
  }
}

const toggleFieldRequired = (idx: number) => {
  const f = tplSchema.fields[idx]
  if (!f) return
  f.required = !f.required
  markDirty()
}

const toggleFieldSpan = (idx: number) => {
  const f = tplSchema.fields[idx]
  if (!f) return
  f.span = f.span === 'full' ? 'auto' : 'full'
  markDirty()
  showNotice(f.span === 'full' ? `「${f.label}」已切换为整行跨列` : `「${f.label}」已恢复单列宽度`)
}

const moveField = (fromIdx: number, toIdx: number) => {
  if (toIdx < 0 || toIdx >= tplSchema.fields.length || fromIdx === toIdx) return
  const [moved] = tplSchema.fields.splice(fromIdx, 1)
  tplSchema.fields.splice(toIdx, 0, moved)
  if (selectedFieldIdx.value === fromIdx) {
    selectedFieldIdx.value = toIdx
  }
  markDirty()
}

const duplicateField = (idx: number) => {
  const src = tplSchema.fields[idx]
  if (!src) return
  const copy: FormFieldSchema = JSON.parse(JSON.stringify(src))
  copy.key = generateUniqueKey(`${src.key}_copy`.replace(/_copy_\d+$/, '_copy'))
  copy.label = `${src.label} 副本`
  tplSchema.fields.splice(idx + 1, 0, copy)
  selectedFieldIdx.value = idx + 1
  inspectorTab.value = 'field'
  inspectorOpen.value = true
  markDirty()
  showNotice(`已复制「${src.label}」`)
}

const removeField = (idx: number) => {
  const target = tplSchema.fields[idx]
  if (!target) return
  tplSchema.fields.splice(idx, 1)
  if (selectedFieldIdx.value === idx) {
    if (tplSchema.fields.length === 0) {
      selectedFieldIdx.value = -1
      inspectorOpen.value = false
    } else {
      selectedFieldIdx.value = Math.min(idx, tplSchema.fields.length - 1)
    }
  } else if (selectedFieldIdx.value > idx) {
    selectedFieldIdx.value -= 1
  }
  markDirty()
  showNotice(`已移除「${target.label}」`)
}

const confirmClearFields = () => {
  Modal.confirm({
    title: '确认清空全部字段？',
    content: `当前模板共有 ${tplSchema.fields.length} 个字段，清空后未保存前仍可重新加载模板恢复。`,
    okText: '确认清空',
    okType: 'danger',
    cancelText: '取消',
    onOk: () => {
      tplSchema.fields = []
      selectedFieldIdx.value = -1
      inspectorOpen.value = false
      markDirty()
      showNotice('已清空画布字段')
    }
  })
}

const onFieldWidgetChange = (nextWidget: string) => {
  if (!activeField.value) return
  if ((nextWidget === 'SELECT' || nextWidget === 'CHECKBOX') && (!activeField.value.options || !activeField.value.options.length)) {
    activeField.value.options = ['选项一', '选项二', '选项三']
  }
  markDirty()
}

const appendFieldOption = () => {
  if (!activeField.value) return
  const text = newOptionText.value.trim()
  if (!text) return
  if (!Array.isArray(activeField.value.options)) {
    activeField.value.options = []
  }
  activeField.value.options.push(text)
  newOptionText.value = ''
  markDirty()
}

const removeFieldOption = (oIdx: number) => {
  if (!activeField.value?.options) return
  activeField.value.options.splice(oIdx, 1)
  markDirty()
}

const applyRegexPreset = (pattern: string) => {
  if (!activeField.value) return
  activeField.value.pattern = pattern
  markDirty()
}

const addLogicRule = () => {
  const defaultExpr =
    tplSchema.fields.length >= 2
      ? `${tplSchema.fields[1].key} >= ${tplSchema.fields[0].key}`
      : 'end_date >= start_date'
  tplSchema.logicRules.push({ expr: defaultExpr, message: '请核对字段间的逻辑关系' })
  activeRuleIdx.value = tplSchema.logicRules.length - 1
  markDirty()
}

const removeLogicRule = (i: number) => {
  tplSchema.logicRules.splice(i, 1)
  if (activeRuleIdx.value >= tplSchema.logicRules.length) {
    activeRuleIdx.value = Math.max(0, tplSchema.logicRules.length - 1)
  }
  markDirty()
}

const insertTokenIntoRule = (token: string) => {
  const rule = tplSchema.logicRules[activeRuleIdx.value] || tplSchema.logicRules[0]
  if (!rule) return
  rule.expr = `${rule.expr || ''}${token}`
  markDirty()
}

// ==================== 拖拽添加 & 画布内拖拽排序 ====================
const dragSource = ref<{ type: 'palette'; widget: WidgetMeta } | { type: 'canvas'; index: number } | null>(null)
const dropTarget = ref<{ index: number; position: 'before' | 'after' } | null>(null)
const dropOnTail = ref(false)

const resetDragState = () => {
  dragSource.value = null
  dropTarget.value = null
  dropOnTail.value = false
}

const onPaletteDragStart = (e: DragEvent, w: WidgetMeta) => {
  dragSource.value = { type: 'palette', widget: w }
  if (e.dataTransfer) {
    e.dataTransfer.effectAllowed = 'copy'
    e.dataTransfer.setData('text/plain', w.widget)
  }
}

const onCardDragStart = (e: DragEvent, index: number) => {
  dragSource.value = { type: 'canvas', index }
  if (e.dataTransfer) {
    e.dataTransfer.effectAllowed = 'move'
    e.dataTransfer.setData('text/plain', String(index))
  }
}

const onCardDragOver = (payload: { index: number; position: 'before' | 'after' }) => {
  if (!dragSource.value) return
  if (dragSource.value.type === 'canvas' && dragSource.value.index === payload.index) {
    dropTarget.value = null
    return
  }
  dropOnTail.value = false
  dropTarget.value = payload
}

const onCardDragLeave = (idx: number) => {
  if (dropTarget.value?.index === idx) {
    dropTarget.value = null
  }
}

const onCardDrop = (payload: { index: number; position: 'before' | 'after' }) => {
  const src = dragSource.value
  if (!src) return
  let insertIdx = payload.position === 'before' ? payload.index : payload.index + 1

  if (src.type === 'palette') {
    addFieldFromPalette(src.widget, insertIdx)
  } else {
    const fromIdx = src.index
    if (fromIdx !== insertIdx && fromIdx + 1 !== insertIdx) {
      const [moved] = tplSchema.fields.splice(fromIdx, 1)
      if (fromIdx < insertIdx) insertIdx -= 1
      tplSchema.fields.splice(insertIdx, 0, moved)
      selectedFieldIdx.value = insertIdx
      markDirty()
      showNotice(`已调整「${moved.label}」位置`)
    }
  }
  resetDragState()
}

const onCanvasAreaDragOver = () => {
  if (!dragSource.value) return
}

const onTailDragOver = () => {
  if (!dragSource.value) return
  dropTarget.value = null
  dropOnTail.value = true
}

const onCanvasTailDrop = () => {
  const src = dragSource.value
  if (!src) return
  if (src.type === 'palette') {
    addFieldFromPalette(src.widget, tplSchema.fields.length)
  } else {
    const fromIdx = src.index
    if (fromIdx !== tplSchema.fields.length - 1) {
      const [moved] = tplSchema.fields.splice(fromIdx, 1)
      tplSchema.fields.push(moved)
      selectedFieldIdx.value = tplSchema.fields.length - 1
      markDirty()
      showNotice(`已将「${moved.label}」移至末尾`)
    }
  }
  resetDragState()
}

// ==================== 模板加载 / 切换 / 新建 / 保存 ====================
const loadTemplates = async () => {
  templates.value = (await http.get('/form/templates')) as any
}

const loadTemplate = async (id: number) => {
  const rec: any = await http.get(`/form/templates/${id}`)
  currentTplId.value = rec.id
  tplForm.name = rec.name || ''
  tplForm.mode = rec.mode || 'MANUAL'
  tplForm.datasourceId = rec.datasource_id || datasources.value[0]?.id || 1
  tplForm.targetTable = rec.target_table || ''
  tplSchema.layout = { columns: rec.schema?.layout?.columns || 2 }
  tplSchema.fields = Array.isArray(rec.schema?.fields) ? rec.schema.fields : []
  tplSchema.logicRules = Array.isArray(rec.schema?.logicRules) ? rec.schema.logicRules : []
  selectedFieldIdx.value = -1
  inspectorOpen.value = false
  dirty.value = false
  tplMenuOpen.value = false
  if (tplForm.mode === 'DATASOURCE') {
    loadDsTables()
  }
}

const requestSwitchTemplate = (id: number) => {
  if (id === currentTplId.value) {
    tplMenuOpen.value = false
    return
  }
  tplMenuOpen.value = false
  if (dirty.value) {
    Modal.confirm({
      title: '当前模板有未保存改动',
      content: '切换模板前是否先保存当前改动？',
      okText: '保存并切换',
      cancelText: '放弃改动',
      onOk: async () => {
        const ok = await saveTemplate()
        if (ok) await loadTemplate(id)
      },
      onCancel: async () => {
        await loadTemplate(id)
      }
    })
  } else {
    loadTemplate(id)
  }
}

const createBlankDraft = () => {
  currentTplId.value = undefined
  tplForm.name = ''
  tplForm.mode = 'MANUAL'
  tplForm.targetTable = 'form_custom_data'
  tplSchema.layout = { columns: 2 }
  tplSchema.fields = []
  tplSchema.logicRules = []
  selectedFieldIdx.value = -1
  inspectorOpen.value = false
  dirty.value = false
  tplMenuOpen.value = false
  nextTick(() => {
    tplNameInputRef.value?.focus()
  })
}

const requestNewTemplate = () => {
  tplMenuOpen.value = false
  if (dirty.value) {
    Modal.confirm({
      title: '当前模板有未保存改动',
      content: '新建模板前是否先保存当前改动？',
      okText: '保存并新建',
      cancelText: '放弃改动',
      onOk: async () => {
        const ok = await saveTemplate()
        if (ok) createBlankDraft()
      },
      onCancel: () => {
        createBlankDraft()
      }
    })
  } else {
    createBlankDraft()
  }
}

const saveTemplate = async (): Promise<boolean> => {
  const trimmedName = (tplForm.name || '').trim()
  if (!trimmedName) {
    message.warning('请在左上角输入模板名称')
    tplNameInputRef.value?.focus()
    return false
  }
  tplForm.name = trimmedName
  savingTpl.value = true
  try {
    const payload = {
      ...tplForm,
      schema: {
        version: '1.0',
        layout: { columns: gridColumns.value },
        fields: tplSchema.fields,
        logicRules: tplSchema.logicRules
      }
    }
    if (currentTplId.value) {
      await http.put(`/form/templates/${currentTplId.value}`, payload)
    } else {
      const res: any = await http.post('/form/templates', payload)
      currentTplId.value = res.id
    }
    dirty.value = false
    message.success('模板已保存')
    loadTemplates()
    return true
  } finally {
    savingTpl.value = false
  }
}

const loadDsTables = async () => {
  dsTables.value = []
  if (tplForm.datasourceId) {
    dsTables.value = (await http.get(`/datasources/${tplForm.datasourceId}/tables`)) as any
    if (tplForm.mode === 'DATASOURCE' && (!tplForm.targetTable || !dsTables.value.includes(tplForm.targetTable))) {
      tplForm.targetTable = dsTables.value[0] || ''
    }
  }
}

const onDatasourceChange = () => {
  markDirty()
  loadDsTables()
}

const onModeChange = () => {
  markDirty()
  if (tplForm.mode === 'DATASOURCE') {
    if (!dsTables.value.length) {
      loadDsTables()
    } else if (!dsTables.value.includes(tplForm.targetTable)) {
      tplForm.targetTable = dsTables.value[0] || ''
    }
  }
}

const openDatasourceImport = () => {
  tplForm.mode = 'DATASOURCE'
  onModeChange()
  tablePopoverOpen.value = true
}

const genFromDatasource = async () => {
  const schema: any = await http.post('/form/templates/from-datasource', {
    datasourceId: tplForm.datasourceId,
    tableName: tplForm.targetTable
  })
  tplSchema.fields = schema.fields || []
  selectedFieldIdx.value = -1
  inspectorOpen.value = false
  tablePopoverOpen.value = false
  markDirty()
  message.success(`已从表 ${tplForm.targetTable} 自动生成 ${tplSchema.fields.length} 个字段`)
}

const exportExcel = () => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/form/templates/${currentTplId.value}/export-excel?token=${encodeURIComponent(token)}`, '_blank')
}
const exportHtml = () => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/form/templates/${currentTplId.value}/export-html?token=${encodeURIComponent(token)}`, '_blank')
}

// ==================== 表单预览与客户端模拟校验 ====================
const previewModalOpen = ref(false)
const previewData = reactive<Record<string, any>>({})
const previewErrors = ref<string[]>([])

const resetPreviewData = () => {
  Object.keys(previewData).forEach((k) => delete previewData[k])
  previewErrors.value = []
}

const openPreview = () => {
  resetPreviewData()
  previewModalOpen.value = true
}

const runPreviewValidation = () => {
  const errs: string[] = []
  for (const f of tplSchema.fields) {
    const val = previewData[f.key]
    const empty =
      val === undefined ||
      val === null ||
      (Array.isArray(val) ? val.length === 0 : String(val).trim() === '')
    if (f.required && empty) {
      errs.push(`[${f.label || f.key}] 为必填项`)
      continue
    }
    if (empty) continue
    const sVal = Array.isArray(val) ? val.join(',') : String(val).trim()
    if (f.widget === 'NUMBER') {
      const n = Number(sVal)
      if (Number.isNaN(n)) errs.push(`[${f.label}] 必须为合法数字`)
      else {
        if (f.min !== undefined && f.min !== null && n < f.min) errs.push(`[${f.label}] 不能小于 ${f.min}`)
        if (f.max !== undefined && f.max !== null && n > f.max) errs.push(`[${f.label}] 不能大于 ${f.max}`)
      }
    }
    if (f.widget === 'GEO_POINT' && !/^-?\d+(\.\d+)?\s*,\s*-?\d+(\.\d+)?$/.test(sVal)) {
      errs.push(`[${f.label}] 经纬度格式应为 "经度,纬度"`)
    }
    if (f.pattern) {
      try {
        if (!new RegExp(f.pattern).test(sVal)) errs.push(`[${f.label}] 不符合正则校验规则`)
      } catch {
        errs.push(`[${f.label}] 配置的正则表达式语法无效`)
      }
    }
  }
  for (const r of tplSchema.logicRules) {
    const m = (r.expr || '').trim().match(/^([a-zA-Z0-9_]+)\s*(>=|<=|>|<|==|!=)\s*([a-zA-Z0-9_.-]+)$/)
    if (!m) continue
    const [, lk, op, rt] = m
    const lv = previewData[lk]
    const rv = rt in previewData ? previewData[rt] : rt
    if (lv === undefined || lv === null || lv === '' || rv === undefined || rv === null || rv === '') continue
    const a = Number(lv)
    const b = Number(rv)
    const cmp = !Number.isNaN(a) && !Number.isNaN(b) ? a - b : String(lv).localeCompare(String(rv))
    const pass =
      op === '>=' ? cmp >= 0 :
      op === '<=' ? cmp <= 0 :
      op === '>' ? cmp > 0 :
      op === '<' ? cmp < 0 :
      op === '==' ? cmp === 0 : cmp !== 0
    if (!pass) errs.push(r.message || `逻辑校验未通过: ${r.expr}`)
  }
  previewErrors.value = errs
  if (!errs.length) {
    message.success('模拟校验全部通过')
  }
}

// ==================== 全局键盘快捷键（仅在设计器 Tab 生效） ====================
const onKeyDown = (e: KeyboardEvent) => {
  if (activeTab.value !== 'designer') return

  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 's') {
    e.preventDefault()
    void saveTemplate()
    return
  }

  const tag = (document.activeElement?.tagName || '').toLowerCase()
  const isTyping = tag === 'input' || tag === 'textarea' || tag === 'select'
  if (isTyping) return

  if (e.key === 'Escape') {
    tplMenuOpen.value = false
    tablePopoverOpen.value = false
    closeInspector()
    if (!palettePinned.value) paletteOpen.value = false
  } else if ((e.key === 'Delete' || e.key === 'Backspace') && selectedFieldIdx.value >= 0) {
    e.preventDefault()
    removeField(selectedFieldIdx.value)
  } else if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'd' && selectedFieldIdx.value >= 0) {
    e.preventDefault()
    duplicateField(selectedFieldIdx.value)
  }
}

// ==================== 主题识别与筛选 ====================
const domainFilterOptions = ['全部', '测绘地理', '气象水文', '电磁频谱', '导航视频', '其他']
const taskDomainFilter = ref('全部')
const subDomainFilter = ref('全部')

const detectDomain = (text?: string) => {
  const s = text || ''
  if (s.includes('测绘地理') || s.includes('控制点') || s.includes('岸线')) return { label: '测绘地理', color: 'green' }
  if (s.includes('气象水文') || s.includes('风浪') || s.includes('潮位') || s.includes('海流')) return { label: '气象水文', color: 'cyan' }
  if (s.includes('电磁频谱') || s.includes('辐射源') || s.includes('频段')) return { label: '电磁频谱', color: 'purple' }
  if (s.includes('导航视频') || s.includes('北斗') || s.includes('GNSS') || s.includes('航拍') || s.includes('视频')) return { label: '导航视频', color: 'gold' }
  if (s.includes('过航')) return { label: '过航专题', color: 'blue' }
  return { label: '通用监测', color: 'default' }
}

const domainTone = (text?: string) => {
  const c = detectDomain(text).color
  if (c === 'green') return 'emerald'
  if (c === 'cyan') return 'cyan'
  if (c === 'purple') return 'violet'
  if (c === 'gold') return 'amber'
  if (c === 'blue') return 'blue'
  return 'slate'
}

const auditStatusMeta = (status?: string) => {
  const s = String(status || '').toUpperCase()
  if (s === 'APPROVED') return { label: '已入库', pill: 'ok' }
  if (s === 'PARTIAL_APPROVED') return { label: '部分入库', pill: 'warn' }
  if (s === 'IMPORT_FAILED') return { label: '入库失败', pill: 'danger' }
  if (s === 'IMPORTING') return { label: '入库中', pill: 'info' }
  if (s === 'REJECTED') return { label: '已驳回', pill: 'danger' }
  if (s === 'PENDING_REVIEW') return { label: '待审核', pill: 'warn' }
  return { label: status || '未知', pill: 'muted' }
}

const submitModeLabel = (mode?: string) => {
  const m = String(mode || '').toUpperCase()
  if (m === 'EXCEL_IMPORT') return '表格上传'
  if (m === 'OFFLINE_HTML' || m === 'OFFLINE') return '离线包'
  if (m === 'ONLINE') return '在线填报'
  return mode || '在线填报'
}

const submitModeTone = (mode?: string) => {
  const m = String(mode || '').toUpperCase()
  if (m === 'EXCEL_IMPORT') return 'tone-violet'
  if (m === 'OFFLINE_HTML' || m === 'OFFLINE') return 'tone-cyan'
  return 'tone-blue'
}

const defaultBatchLabel = (rec: any) => {
  const m = String(rec?.submit_mode || '').toUpperCase()
  if (m === 'EXCEL_IMPORT') return `表格批次 #${rec?.id || ''}`
  if (m === 'OFFLINE_HTML' || m === 'OFFLINE') return `离线数据包 #${rec?.id || ''}`
  return `在线填报 #${rec?.id || ''}`
}

const granularityLabel = (g?: string) => {
  const map: Record<string, string> = { day: '按日', week: '按周', month: '按月', quarter: '按季', year: '按年' }
  return map[g || 'day'] || g || '按日'
}

const stripDomainPrefix = (text?: string) => (text || '').replace(/^【[^】]+】\s*/, '')

const matchDomainFilter = (filter: string, text?: string) => {
  if (filter === '全部') return true
  const label = detectDomain(text).label
  if (filter === '其他') return !['测绘地理', '气象水文', '电磁频谱', '导航视频'].includes(label)
  return label === filter
}

// ==================== Tab 2: Tasks & Online/Offline Submit ====================
const tasks = ref<any[]>([])
const taskStatusFilter = ref<'ALL' | 'OPEN' | 'ARCHIVED'>('ALL')
const importingTaskId = ref<number | null>(null)
const filteredTasks = computed(() =>
  tasks.value.filter((t) => {
    const domainOk = matchDomainFilter(taskDomainFilter.value, t.title || t.template_name)
    if (!domainOk) return false
    if (taskStatusFilter.value === 'ALL') return true
    const st = String(t.status || 'OPEN').toUpperCase()
    return taskStatusFilter.value === 'ARCHIVED' ? st === 'ARCHIVED' : st !== 'ARCHIVED'
  })
)
const taskModalOpen = ref(false)
const newTask = reactive({ title: '', templateId: undefined as number | undefined, deadline: '2026-12-31T23:59:59Z' })
const taskCols = [
  { title: 'ID', dataIndex: 'id', width: 48 },
  { title: '任务标题', key: 'title', dataIndex: 'title', ellipsis: true },
  { title: '关联模板', dataIndex: 'template_name', width: 130, ellipsis: true },
  { title: '状态', key: 'status', width: 82 },
  { title: '入库与审核关联', key: 'import_summary', width: 190 },
  { title: '截止时间', dataIndex: 'deadline', width: 128 },
  { title: '操作', key: 'actions', width: 376 }
]
const formatTaskTime = (v: any) => (v ? String(v).replace('T', ' ').slice(0, 19) : '—')
const formatShortTime = (v: any) => (v ? String(v).replace('T', ' ').slice(0, 16) : '—')
const loadTasks = async () => { tasks.value = (await http.get('/form/tasks')) as any }
const createTask = async () => {
  await http.post('/form/tasks', { ...newTask, assigneeIds: [1], reviewerId: 1 })
  message.success('填报任务已下发')
  taskModalOpen.value = false
  loadTasks()
}
const archiveTask = async (taskId: number) => {
  await http.post(`/form/tasks/${taskId}/archive`)
  message.success('任务已归档')
  loadTasks()
}
const reopenTask = async (taskId: number) => {
  await http.post(`/form/tasks/${taskId}/reopen`)
  message.success('任务已恢复为进行中')
  loadTasks()
}

const fillModalOpen = ref(false)
const fillTask = ref<any>(null)
const fillSchema = ref<any>({ fields: [] })
const fillData = reactive<Record<string, any>>({})
const openOnlineFill = async (task: any) => {
  fillTask.value = task
  const tpl: any = await http.get(`/form/templates/${task.template_id}`)
  fillSchema.value = tpl.schema || { fields: [] }
  Object.keys(fillData).forEach((k) => delete fillData[k])
  fillModalOpen.value = true
}
const submitOnline = async () => {
  const payloadData: Record<string, any> = {}
  for (const [k, v] of Object.entries(fillData)) {
    payloadData[k] = Array.isArray(v) ? v.join(',') : v
  }
  const res: any = await http.post('/form/submissions', {
    taskId: fillTask.value.id,
    submitMode: 'ONLINE',
    fileName: '在线单条填报',
    data: payloadData
  })
  const errCnt = Number(res?.precheckErrorCount || 0)
  if (errCnt > 0) {
    message.warning(`在线填报已生成审核记录（预检发现 ${errCnt} 项异常），请前往「填报记录审核」核验`)
  } else {
    message.success('在线填报已生成审核记录，请前往「填报记录审核」通过并入库')
  }
  fillModalOpen.value = false
  loadTasks()
}
const uploadOfflinePackage = async (task: any, opt: any) => {
  try {
    const fileName = opt.file?.name || '离线数据包.json'
    const text = await opt.file.text()
    const pkg = JSON.parse(text)
    let res: any
    if (Array.isArray(pkg.records) && pkg.records.length > 0) {
      res = await http.post('/form/submissions/batch', {
        taskId: task.id,
        submitMode: 'OFFLINE_HTML',
        fileName,
        records: pkg.records
      })
    } else if (Array.isArray(pkg) && pkg.length > 0) {
      res = await http.post('/form/submissions/batch', {
        taskId: task.id,
        submitMode: 'OFFLINE_HTML',
        fileName,
        records: pkg
      })
    } else {
      res = await http.post('/form/submissions', {
        taskId: task.id,
        submitMode: 'OFFLINE_HTML',
        fileName,
        data: pkg.data || pkg
      })
    }
    const cnt = Number(res?.recordCount || res?.count || 1)
    const errCnt = Number(res?.precheckErrorCount || 0)
    if (errCnt > 0) {
      message.warning(`离线包已解析（共 ${cnt} 条，预检异常 ${errCnt} 条），已生成 1 条待审核记录`)
    } else {
      message.success(`离线包已解析（共 ${cnt} 条），已生成 1 条待审核记录`)
    }
    await loadTasks()
    opt.onSuccess?.()
  } catch (e) {
    opt.onError?.(e)
  }
}

const historyDrawerOpen = ref(false)
const historyTask = ref<any>(null)
const historyLoading = ref(false)
const importJobs = ref<any[]>([])
const currentErrJobId = ref<number>(0)
const currentErrJobFile = ref('')
const errKeyword = ref('')
const importErrors = ref<any[]>([])

const historyTotalSuccess = computed(() => importJobs.value.reduce((s, j) => s + Number(j.success_rows || 0), 0))
const historyTotalFailed = computed(() => importJobs.value.reduce((s, j) => s + Number(j.failed_rows || 0), 0))

const importJobStatusMeta = (status: string) => {
  const s = String(status || '').toUpperCase()
  if (s === 'SUCCESS') return { label: '全部成功', pill: 'ok' }
  if (s === 'PARTIAL' || s === 'PARTIAL_SUCCESS') return { label: '部分异常', pill: 'warn' }
  if (s === 'RUNNING') return { label: '导入中', pill: 'info' }
  return { label: '导入失败', pill: 'danger' }
}

const importJobCols = [
  { title: 'ID', dataIndex: 'id', width: 52 },
  { title: '来源方式', key: 'source_mode', width: 92 },
  { title: '批次 / 文件名称', dataIndex: 'file_name', ellipsis: true },
  { title: '状态', key: 'status', width: 98 },
  { title: '成功 / 失败', key: 'counts', width: 96 },
  { title: '入库时间', key: 'created_at', width: 148 },
  { title: '操作', key: 'actions', width: 176 }
]

const loadImportJobs = async (taskId?: number) => {
  const tid = taskId ?? historyTask.value?.id
  historyLoading.value = true
  try {
    importJobs.value = (await http.get('/form/import-jobs', { params: tid ? { taskId: tid } : {} })) as any
  } finally {
    historyLoading.value = false
  }
}

const selectErrorJob = async (job: any) => {
  currentErrJobId.value = job.id
  currentErrJobFile.value = job.file_name || ''
  errKeyword.value = ''
  await reloadImportErrors()
}

const openTaskHistoryDrawer = async (task: any, focusJobId?: number) => {
  historyTask.value = task
  currentErrJobId.value = 0
  currentErrJobFile.value = ''
  importErrors.value = []
  historyDrawerOpen.value = true
  await loadImportJobs(task.id)
  const targetJob =
    (focusJobId ? importJobs.value.find((j) => Number(j.id) === Number(focusJobId)) : null) ||
    importJobs.value.find((j) => Number(j.failed_rows || 0) > 0) ||
    importJobs.value[0]
  if (targetJob) {
    await selectErrorJob(targetJob)
  }
}

const uploadTaskExcel = async (task: any, opt: any) => {
  importingTaskId.value = task.id
  const fd = new FormData()
  fd.append('templateId', String(task.template_id))
  fd.append('taskId', String(task.id))
  fd.append('importMode', 'CLASSIFIED')
  fd.append('file', opt.file)
  try {
    const res: any = await http.post('/form/import', fd, { headers: { 'Content-Type': 'multipart/form-data' } })
    const total = Number(res?.totalRows || 0)
    const preErr = Number(res?.precheckErrorCount || 0)
    if (preErr > 0) {
      message.warning(`表格已解析（共 ${total} 条，预检异常 ${preErr} 条），已生成 1 条待审核记录`)
    } else {
      message.success(`表格已解析（共 ${total} 条），已生成 1 条待审核记录`)
    }
    await loadTasks()
    if (historyTask.value?.id === task.id) {
      const fresh = tasks.value.find((t) => t.id === task.id)
      if (fresh) historyTask.value = fresh
    }
    opt.onSuccess?.()
  } catch (e) {
    opt.onError?.(e)
  } finally {
    importingTaskId.value = null
  }
}

// ==================== Tab 3: Batch Submission Audit & Live Import Progress ====================
interface ImportProgressState {
  submissionId: number
  jobId?: number | null
  taskId?: number
  status: string
  auditStatus: string
  total: number
  processed: number
  success: number
  failed: number
  percent: number
  durationMs: number
}

const submissions = ref<any[]>([])
const auditStatusFilter = ref<'ALL' | 'PENDING_REVIEW' | 'APPROVED' | 'PARTIAL_APPROVED' | 'IMPORT_FAILED' | 'REJECTED'>('ALL')
const auditTaskFilterId = ref<number | null>(null)
const auditTaskFilterTitle = ref('')
const submittingAuditId = ref<number | null>(null)
const importProgressBySubId = reactive<Record<number, ImportProgressState>>({})
const progressPollTimers = new Map<number, number>()

const filteredSubmissions = computed(() =>
  submissions.value.filter((s) => {
    if (auditTaskFilterId.value && Number(s.task_id) !== Number(auditTaskFilterId.value)) {
      return false
    }
    const domainOk = matchDomainFilter(subDomainFilter.value, s.task_title || s.template_name)
    if (!domainOk) return false
    if (auditStatusFilter.value === 'ALL') return true
    return s.audit_status === auditStatusFilter.value
  })
)

const subCols = [
  { title: 'ID', dataIndex: 'id', width: 48 },
  { title: '所属任务', key: 'task_title', dataIndex: 'task_title', width: 176, ellipsis: true },
  { title: '来源与批次', key: 'source_batch', width: 172, ellipsis: true },
  { title: '数据规模', key: 'record_count', width: 96 },
  { title: '填报人', dataIndex: 'submitted_by_name', width: 96, ellipsis: true },
  { title: '提交时间', key: 'submitted_at', width: 132 },
  { title: '审核状态 / 入库进度', key: 'audit_status', width: 176 },
  { title: '操作', key: 'actions', width: 200, fixed: 'right' as const }
]

const jumpToTaskAudit = async (task: any) => {
  auditTaskFilterId.value = task.id
  auditTaskFilterTitle.value = task.title || ''
  subDomainFilter.value = '全部'
  auditStatusFilter.value = 'PENDING_REVIEW'
  activeTab.value = 'audit'
  await loadSubmissions()
}

const jumpToTaskAuditFromHistory = async () => {
  if (!historyTask.value) return
  const task = historyTask.value
  historyDrawerOpen.value = false
  await jumpToTaskAudit(task)
}

const clearAuditTaskFilter = () => {
  auditTaskFilterId.value = null
  auditTaskFilterTitle.value = ''
}

const openLinkedImportHistory = async (subRec: any) => {
  if (!subRec) return
  if (!tasks.value.length) {
    await loadTasks()
  }
  const matchedTask =
    tasks.value.find((t) => Number(t.id) === Number(subRec.task_id)) || {
      id: subRec.task_id,
      title: subRec.task_title || `任务 #${subRec.task_id}`,
      template_id: subRec.template_id,
      template_name: subRec.template_name || '—',
      status: 'OPEN',
      pending_audit_count: 0
    }
  await openTaskHistoryDrawer(matchedTask, subRec.import_job_id || undefined)
}

const isTerminalImportStatus = (status?: string) => {
  const s = String(status || '').toUpperCase()
  return s === 'APPROVED' || s === 'PARTIAL_APPROVED' || s === 'IMPORT_FAILED'
}

const getRowProgress = (rec: any): ImportProgressState | null => {
  if (!rec) return null
  return importProgressBySubId[rec.id] || null
}

const hasImportStats = (rec: any) => {
  const prog = getRowProgress(rec)
  if (prog && prog.total > 0) return true
  return Boolean(rec?.import_job_id) && Number(rec?.import_total_rows || 0) > 0
}

const resolvedImportTotal = (rec: any) => {
  const prog = getRowProgress(rec)
  if (prog && prog.total > 0) return prog.total
  return Number(rec?.import_total_rows || rec?.record_count || 0)
}

const resolvedImportSuccess = (rec: any) => {
  const prog = getRowProgress(rec)
  if (prog && prog.total > 0) return prog.success
  return Number(rec?.import_success_rows || 0)
}

const resolvedImportFailed = (rec: any) => {
  const prog = getRowProgress(rec)
  if (prog && prog.total > 0) return prog.failed
  return Number(rec?.import_failed_rows || 0)
}

const importSuccessPct = (rec: any) => {
  const total = resolvedImportTotal(rec)
  if (total <= 0) return 100
  return Math.round((resolvedImportSuccess(rec) * 100) / total)
}

const stopProgressPoll = (subId: number) => {
  const timer = progressPollTimers.get(subId)
  if (timer) {
    window.clearInterval(timer)
    progressPollTimers.delete(subId)
  }
}

const applyProgressSnapshot = (snap: any) => {
  const subId = Number(snap?.submissionId)
  if (!subId) return
  const prev = importProgressBySubId[subId]
  const next: ImportProgressState = {
    submissionId: subId,
    jobId: snap.jobId ?? prev?.jobId ?? null,
    taskId: snap.taskId ?? prev?.taskId,
    status: String(snap.status || 'RUNNING').toUpperCase(),
    auditStatus: String(snap.auditStatus || 'IMPORTING').toUpperCase(),
    total: Number(snap.total ?? prev?.total ?? 0),
    processed: Number(snap.processed ?? prev?.processed ?? 0),
    success: Number(snap.success ?? prev?.success ?? 0),
    failed: Number(snap.failed ?? prev?.failed ?? 0),
    percent: Number(snap.percent ?? prev?.percent ?? 0),
    durationMs: Number(snap.durationMs ?? prev?.durationMs ?? 0)
  }
  const wasRunning = !prev || prev.status === 'RUNNING' || prev.auditStatus === 'IMPORTING'
  importProgressBySubId[subId] = next

  // 同步刷新列表行和详情抽屉中的状态字段
  const row = submissions.value.find((s) => Number(s.id) === subId)
  if (row) {
    row.audit_status = next.auditStatus
    if (next.jobId) row.import_job_id = next.jobId
    row.import_status = next.status
    row.import_total_rows = next.total
    row.import_processed_rows = next.processed
    row.import_success_rows = next.success
    row.import_failed_rows = next.failed
    row.import_duration_ms = next.durationMs
  }
  if (detailSubmission.value && Number(detailSubmission.value.id) === subId) {
    detailSubmission.value.audit_status = next.auditStatus
    if (next.jobId) detailSubmission.value.import_job_id = next.jobId
    detailSubmission.value.import_status = next.status
    detailSubmission.value.import_total_rows = next.total
    detailSubmission.value.import_processed_rows = next.processed
    detailSubmission.value.import_success_rows = next.success
    detailSubmission.value.import_failed_rows = next.failed
    detailSubmission.value.import_duration_ms = next.durationMs
  }

  const isDone = next.status !== 'RUNNING' && next.auditStatus !== 'IMPORTING'
  if (isDone) {
    stopProgressPoll(subId)
    if (wasRunning) {
      if (next.auditStatus === 'APPROVED') {
        message.success(`批次 #${subId} 已全部入库（成功 ${next.success} 条）`)
      } else if (next.auditStatus === 'PARTIAL_APPROVED') {
        message.warning(`批次 #${subId} 部分入库：成功 ${next.success} 条，失败 ${next.failed} 条，已关联任务导入历史`)
      } else if (next.auditStatus === 'IMPORT_FAILED') {
        message.error(`批次 #${subId} 入库失败（失败 ${next.failed} 条），请查看异常明细`)
      }
      // 同步刷新任务列表与已打开的任务历史抽屉
      void loadTasks()
      if (historyDrawerOpen.value && historyTask.value && Number(historyTask.value.id) === Number(next.taskId)) {
        void loadImportJobs(historyTask.value.id)
      }
    }
  }
}

const startProgressPoll = (subId: number) => {
  if (progressPollTimers.has(subId)) return
  const tick = async () => {
    try {
      const snap: any = await http.get(`/form/submissions/${subId}/import-progress`)
      applyProgressSnapshot(snap)
    } catch {
      stopProgressPoll(subId)
    }
  }
  const timer = window.setInterval(tick, 280)
  progressPollTimers.set(subId, timer)
}

const onWsImportProgress = (evt: Event) => {
  const detail = (evt as CustomEvent).detail
  if (detail && detail.submissionId) {
    applyProgressSnapshot(detail)
  }
}

const loadSubmissions = async () => {
  submissions.value = (await http.get('/form/submissions')) as any
  for (const s of submissions.value) {
    if (s.audit_status === 'IMPORTING') {
      importProgressBySubId[s.id] = {
        submissionId: s.id,
        jobId: s.import_job_id,
        taskId: s.task_id,
        status: 'RUNNING',
        auditStatus: 'IMPORTING',
        total: Number(s.import_total_rows || s.record_count || 1),
        processed: Number(s.import_processed_rows || 0),
        success: Number(s.import_success_rows || 0),
        failed: Number(s.import_failed_rows || 0),
        percent: Number(s.import_percent || 0),
        durationMs: Number(s.import_duration_ms || 0)
      }
      startProgressPoll(s.id)
    }
  }
}

const detailDrawerOpen = ref(false)
const detailLoading = ref(false)
const detailSubmission = ref<any>(null)
const detailOnlyErrors = ref(false)
const auditCommentInput = ref('')

const parseJsonPayload = (raw: any): any => {
  if (!raw) return null
  if (typeof raw === 'string') {
    try { return JSON.parse(raw) } catch { return null }
  }
  // 兼容 PostgreSQL JDBC PGobject 序列化形态 { type: 'jsonb', value: '{...}', null: false }
  if (typeof raw === 'object' && typeof raw.value === 'string' && ('type' in raw)) {
    try { return JSON.parse(raw.value) } catch { return null }
  }
  return raw
}

const parseSubmissionRecords = (rec: any): Record<string, any>[] => {
  if (!rec) return []
  const parsed = parseJsonPayload(rec.data_json)
  if (Array.isArray(parsed)) {
    return parsed.filter((item) => item && typeof item === 'object')
  }
  if (parsed && typeof parsed === 'object') {
    if (Array.isArray(parsed.records)) {
      return parsed.records.filter((item: any) => item && typeof item === 'object')
    }
    return [parsed]
  }
  return []
}

const parseSubmissionData = (rec: any): Record<string, any> => {
  const list = parseSubmissionRecords(rec)
  return list.length > 0 ? list[0] : {}
}

const parseSubmissionSchema = (rec: any): any[] => {
  if (!rec) return []
  const fromRec = parseJsonPayload(rec.template_schema_json)
  if (Array.isArray(fromRec?.fields)) return fromRec.fields
  const tpl = templates.value.find((t) => t.id === rec.template_id)
  const fromTpl = parseJsonPayload(tpl?.schema_json)
  if (Array.isArray(fromTpl?.fields)) return fromTpl.fields
  return []
}

const detailRecords = computed(() => parseSubmissionRecords(detailSubmission.value))

const detailPrecheckErrorList = computed<Array<{ rowIndex: number; rowNo: number; reason: string }>>(() => {
  const parsed = parseJsonPayload(detailSubmission.value?.precheck_errors_json)
  return Array.isArray(parsed) ? parsed : []
})

const detailPrecheckErrorMap = computed(() => {
  const map = new Map<number, string>()
  for (const item of detailPrecheckErrorList.value) {
    if (typeof item?.rowIndex === 'number') {
      map.set(item.rowIndex, String(item.reason || '校验未通过'))
    }
  }
  return map
})

const detailBatchColumns = computed(() => {
  const schemaFields = parseSubmissionSchema(detailSubmission.value)
  const sampleRow = detailRecords.value[0] || {}
  const fieldCols = schemaFields.length
    ? schemaFields.slice(0, 5).map((f: any) => ({
        title: f.label || f.key,
        dataIndex: f.key,
        key: f.key,
        ellipsis: true,
        width: 120
      }))
    : Object.keys(sampleRow).slice(0, 5).map((k) => ({
        title: k,
        dataIndex: k,
        key: k,
        ellipsis: true,
        width: 120
      }))
  return [
    { title: '行', key: '__rowNo', width: 56 },
    ...fieldCols,
    { title: '预检状态', key: '__precheck', width: 170, fixed: 'right' as const }
  ]
})

const detailBatchTableRows = computed(() => {
  const offset = String(detailSubmission.value?.submit_mode || '').toUpperCase() === 'EXCEL_IMPORT' ? 2 : 1
  const errMap = detailPrecheckErrorMap.value
  const all = detailRecords.value.map((row, idx) => {
    const flat: Record<string, any> = {
      __rowIdx: idx,
      __rowNo: idx + offset,
      __precheckErr: errMap.get(idx) || ''
    }
    for (const [k, v] of Object.entries(row)) {
      flat[k] = Array.isArray(v) ? v.join(', ') : (v === null || v === undefined ? '' : String(v))
    }
    return flat
  })
  return detailOnlyErrors.value ? all.filter((r) => Boolean(r.__precheckErr)) : all
})

const detailProgressInfo = computed(() => {
  const rec = detailSubmission.value
  if (!rec) return null
  const prog = getRowProgress(rec)
  const running = rec.audit_status === 'IMPORTING' || prog?.status === 'RUNNING'
  const hasJob = Boolean(prog || rec.import_job_id)
  if (!running && !hasJob) return null

  const total = prog?.total ?? Number(rec.import_total_rows || rec.record_count || 1)
  const processed = prog?.processed ?? (running ? 0 : total)
  const success = prog?.success ?? Number(rec.import_success_rows || 0)
  const failed = prog?.failed ?? Number(rec.import_failed_rows || 0)
  const percent = prog?.percent ?? (running ? 0 : 100)
  const durationMs = prog?.durationMs ?? Number(rec.import_duration_ms || 0)
  const jobId = prog?.jobId ?? rec.import_job_id ?? null
  const successPct = total > 0 ? Math.round((success * 100) / total) : 100

  let title = '正在校验并写入目标数据表…'
  let tone = 'running'
  if (!running) {
    if (failed === 0) {
      title = '入库完成：全部数据校验通过并写入目标表'
      tone = 'ok'
    } else if (success > 0) {
      title = '部分入库完成：合法行已入库，异常行已记入任务导入历史'
      tone = 'warn'
    } else {
      title = '入库失败：全部数据未通过校验或写入异常，已记入任务导入历史'
      tone = 'danger'
    }
  }
  return { running, total, processed, success, failed, percent, durationMs, jobId, successPct, title, tone }
})

const detailFields = computed(() => {
  const rec = detailSubmission.value
  if (!rec) return []
  const data = parseSubmissionData(rec)
  const fields = parseSubmissionSchema(rec)
  const seen = new Set<string>()
  const formatVal = (v: any) => {
    if (v === null || v === undefined) return ''
    if (Array.isArray(v)) return v.join(', ')
    if (typeof v === 'object') return JSON.stringify(v)
    return String(v)
  }
  const rows: Array<{
    key: string
    label: string
    widget: string
    required: boolean
    value: any
    displayValue: string
    isEmpty: boolean
    isMissingRequired: boolean
    isLongText: boolean
  }> = []
  for (const f of fields) {
    const k = String(f.key || '')
    if (!k) continue
    seen.add(k)
    const val = data[k]
    const displayValue = formatVal(val)
    const isEmpty = displayValue.trim() === ''
    const required = Boolean(f.required)
    const widget = String(f.widget || 'INPUT').toUpperCase()
    rows.push({
      key: k,
      label: f.label || k,
      widget,
      required,
      value: val,
      displayValue,
      isEmpty,
      isMissingRequired: required && isEmpty,
      isLongText: widget === 'RICHTEXT' || widget === 'TEXTAREA' || widget === 'SUB_TABLE' || displayValue.length > 42
    })
  }
  for (const [k, val] of Object.entries(data)) {
    if (!seen.has(k)) {
      const displayValue = formatVal(val)
      const isEmpty = displayValue.trim() === ''
      rows.push({
        key: k,
        label: k,
        widget: 'INPUT',
        required: false,
        value: val,
        displayValue,
        isEmpty,
        isMissingRequired: false,
        isLongText: displayValue.length > 42
      })
    }
  }
  return rows
})

const detailFilledCount = computed(() => detailFields.value.filter((f) => !f.isEmpty).length)
const detailMissingRequiredCount = computed(() => detailFields.value.filter((f) => f.isMissingRequired).length)
const detailRawJsonPreview = computed(() => {
  const recs = detailRecords.value
  if (recs.length <= 1) {
    return JSON.stringify(recs[0] || {}, null, 2)
  }
  return JSON.stringify(recs.slice(0, 20), null, 2)
})

const copySubmissionJson = async () => {
  if (!detailSubmission.value) return
  try {
    const payload = detailRecords.value.length > 1 ? detailRecords.value : parseSubmissionData(detailSubmission.value)
    await navigator.clipboard.writeText(JSON.stringify(payload, null, 2))
    message.success('已复制批次数据 JSON')
  } catch {
    message.warning('当前环境不支持剪贴板复制')
  }
}

const openSubmissionDetail = async (rec: any, onlyErrors = false) => {
  detailSubmission.value = { ...rec }
  detailOnlyErrors.value = onlyErrors
  auditCommentInput.value = ''
  detailDrawerOpen.value = true
  detailLoading.value = true
  try {
    const full: any = await http.get(`/form/submissions/${rec.id}`)
    detailSubmission.value = full
    if (full?.liveProgress) {
      applyProgressSnapshot(full.liveProgress)
    }
  } finally {
    detailLoading.value = false
  }
}

const doAudit = async (id: number, approve: boolean, customComment?: string) => {
  const comment = (customComment && customComment.trim()) || (approve ? '审核通过并整批入库' : '请核对后重新提交')
  submittingAuditId.value = id
  try {
    const res: any = await http.post(`/form/submissions/${id}/audit`, { approve, comment })
    if (!approve) {
      message.success('已驳回该提交批次')
      if (detailSubmission.value?.id === id) {
        detailSubmission.value.audit_status = 'REJECTED'
        detailSubmission.value.audit_comment = comment
      }
      await Promise.all([loadSubmissions(), loadTasks()])
      return
    }
    // 通过并入库：立即进入实时进度跟踪（行内 + 详情抽屉同步推进）
    if (res && res.submissionId) {
      applyProgressSnapshot(res)
      if (res.status === 'RUNNING' || res.auditStatus === 'IMPORTING') {
        startProgressPoll(id)
      }
    } else {
      startProgressPoll(id)
    }
    if (detailSubmission.value?.id === id) {
      detailSubmission.value.audit_comment = comment
    }
  } finally {
    submittingAuditId.value = null
  }
}

const errCols = [
  { title: '行号', dataIndex: 'row_no', width: 88 },
  { title: '异常原因', dataIndex: 'error_reason' },
  { title: '原始行数据', dataIndex: 'raw_row_json', ellipsis: true }
]
const reloadImportErrors = async () => {
  if (!currentErrJobId.value) return
  importErrors.value = (await http.get(`/form/import-jobs/${currentErrJobId.value}/errors`, { params: { keyword: errKeyword.value } })) as any
}
const exportImportErrors = (jobId: number) => {
  const token = localStorage.getItem('dc_token') || ''
  window.open(`/api/form/import-jobs/${jobId}/errors/export?token=${encodeURIComponent(token)}`, '_blank')
}

// ==================== Tab 4: Rich ECharts Visual Analytics ====================
const granularity = ref('day')
const statsData = ref<any>(null)
const statsLoading = ref(false)
const statsRootRef = ref<HTMLElement | null>(null)
const trendChartRef = ref<HTMLElement | null>(null)
const statusChartRef = ref<HTMLElement | null>(null)
const modeChartRef = ref<HTMLElement | null>(null)
const domainChartRef = ref<HTMLElement | null>(null)
const taskRankChartRef = ref<HTMLElement | null>(null)

let statsCharts: echarts.ECharts[] = []
let statsResizeObserver: ResizeObserver | null = null
let statsResizeRaf: number | null = null

const darkChartTooltip = {
  backgroundColor: 'rgba(11, 22, 48, 0.96)',
  borderColor: '#355585',
  borderWidth: 1,
  textStyle: { color: '#e9eff8', fontSize: 12 },
  extraCssText: 'box-shadow: 0 10px 28px rgba(0, 0, 0, 0.45); border-radius: 8px;'
}

const disposeStatsCharts = () => {
  for (const c of statsCharts) {
    try { c.dispose() } catch { /* ignore */ }
  }
  statsCharts = []
  if (statsResizeObserver) {
    statsResizeObserver.disconnect()
    statsResizeObserver = null
  }
  if (statsResizeRaf !== null) {
    window.cancelAnimationFrame(statsResizeRaf)
    statsResizeRaf = null
  }
}

const statsStatusColor = (status?: string) => {
  const s = String(status || '').toUpperCase()
  if (s === 'APPROVED') return '#4ade80'
  if (s === 'PENDING_REVIEW') return '#fbbf24'
  if (s === 'PARTIAL_APPROVED') return '#f59e0b'
  if (s === 'IMPORT_FAILED') return '#f87171'
  if (s === 'REJECTED') return '#fb7185'
  if (s === 'IMPORTING') return '#689fff'
  return '#8ea3c2'
}

const statsModeColor = (mode?: string) => {
  const m = String(mode || '').toUpperCase()
  if (m === 'EXCEL_IMPORT') return '#a78bfa'
  if (m === 'OFFLINE_HTML' || m === 'OFFLINE') return '#38bdf8'
  return '#689fff'
}

const renderStatsCharts = () => {
  disposeStatsCharts()
  if (activeTab.value !== 'stats' || !statsData.value) return

  // 1. 多周期提报趋势与数据量走势（双轴：柱状数据条 + 平滑面积提交批次 + 均值基线）
  if (trendChartRef.value) {
    const c = echarts.init(trendChartRef.value)
    const rows = statsData.value.trend || []
    const periods = rows.map((r: any) => String(r.period || '').slice(5))
    const fullPeriods = rows.map((r: any) => String(r.period || ''))
    const batches = rows.map((r: any) => Number(r.count || 0))
    const records = rows.map((r: any) => Number(r.records || r.count || 0))

    c.setOption({
      backgroundColor: 'transparent',
      tooltip: {
        trigger: 'axis',
        axisPointer: { type: 'shadow', shadowStyle: { color: 'rgba(104, 159, 255, 0.08)' } },
        ...darkChartTooltip,
        formatter: (params: any[]) => {
          if (!params?.length) return ''
          const idx = params[0].dataIndex
          const title = fullPeriods[idx] || params[0].axisValue
          const lines = params.map((p) =>
            `<div style="display:flex;justify-content:space-between;gap:16px;margin-top:4px">` +
            `<span>${p.marker}${p.seriesName}</span><strong style="font-family:var(--font-mono)">${p.value}</strong></div>`
          )
          return `<div style="font-weight:600;margin-bottom:4px;color:#93c5fd">${title}</div>${lines.join('')}`
        }
      },
      legend: {
        top: 0,
        left: 'center',
        itemWidth: 12,
        itemHeight: 8,
        itemGap: 18,
        textStyle: { color: '#8ea3c2', fontSize: 11 }
      },
      grid: { left: 46, right: 44, top: 38, bottom: 26 },
      xAxis: {
        type: 'category',
        data: periods,
        axisLine: { lineStyle: { color: '#263f66' } },
        axisTick: { show: false },
        axisLabel: { color: '#8ea3c2', fontSize: 11 }
      },
      yAxis: [
        {
          type: 'value',
          name: '数据条',
          nameTextStyle: { color: '#7286a8', fontSize: 10, padding: [0, 20, 0, 0] },
          axisLabel: { color: '#8ea3c2', fontSize: 11 },
          splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.45)', type: 'dashed' } }
        },
        {
          type: 'value',
          name: '批次数',
          nameTextStyle: { color: '#7286a8', fontSize: 10, padding: [0, 0, 0, 20] },
          axisLabel: { color: '#7dd3fc', fontSize: 11 },
          splitLine: { show: false }
        }
      ],
      series: [
        {
          name: '提报数据条',
          type: 'bar',
          yAxisIndex: 0,
          barMaxWidth: 22,
          data: records,
          itemStyle: {
            borderRadius: [4, 4, 0, 0],
            color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
              { offset: 0, color: '#689fff' },
              { offset: 1, color: 'rgba(22, 93, 255, 0.35)' }
            ])
          }
        },
        {
          name: '提交批次数',
          type: 'line',
          yAxisIndex: 1,
          smooth: 0.35,
          symbol: 'circle',
          symbolSize: 6,
          data: batches,
          itemStyle: { color: '#38bdf8', borderColor: '#0c1830', borderWidth: 1.5 },
          lineStyle: { width: 2.2, color: '#38bdf8' },
          areaStyle: {
            color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
              { offset: 0, color: 'rgba(56, 189, 248, 0.22)' },
              { offset: 1, color: 'rgba(56, 189, 248, 0.01)' }
            ])
          },
          markLine: batches.length > 1 ? {
            silent: true,
            symbol: 'none',
            lineStyle: { color: '#fbbf24', type: 'dashed', width: 1.2, opacity: 0.75 },
            label: { color: '#fde68a', fontSize: 10, formatter: '均值 {c} 批', position: 'insideEndTop' },
            data: [{ type: 'average', name: '平均批次' }]
          } : undefined
        }
      ]
    })
    statsCharts.push(c)
  }

  // 2. 审核与入库终态分布（精准环形图 + 居中总批次读数）
  if (statusChartRef.value) {
    const c = echarts.init(statusChartRef.value)
    const rows = statsData.value.statusDistribution || []
    const totalBatches = rows.reduce((acc: number, r: any) => acc + Number(r.count || 0), 0)
    const pieData = rows.map((r: any) => ({
      name: auditStatusMeta(r.status).label,
      value: Number(r.count || 0),
      records: Number(r.records || 0),
      itemStyle: { color: statsStatusColor(r.status) }
    }))

    c.setOption({
      backgroundColor: 'transparent',
      tooltip: {
        trigger: 'item',
        ...darkChartTooltip,
        formatter: (p: any) =>
          `<div style="font-weight:600;margin-bottom:3px">${p.marker}${p.name}</div>` +
          `<div>批次：<strong style="font-family:var(--font-mono)">${p.value}</strong> 批（${p.percent}%）</div>` +
          `<div>数据规模：<strong style="font-family:var(--font-mono)">${p.data?.records ?? 0}</strong> 条</div>`
      },
      legend: {
        bottom: 2,
        left: 'center',
        itemWidth: 10,
        itemHeight: 10,
        itemGap: 12,
        textStyle: { color: '#c8d6e5', fontSize: 11 }
      },
      title: {
        text: String(totalBatches),
        subtext: '总审核批次',
        left: 'center',
        top: '36%',
        textStyle: { color: '#e9eff8', fontSize: 26, fontWeight: 700, fontFamily: 'var(--font-mono)' },
        subtextStyle: { color: '#8ea3c2', fontSize: 11 }
      },
      series: [{
        type: 'pie',
        radius: ['52%', '74%'],
        center: ['50%', '44%'],
        padAngle: 2,
        itemStyle: { borderColor: '#111f3a', borderWidth: 2, borderRadius: 4 },
        label: {
          show: true,
          color: '#c8d6e5',
          fontSize: 11,
          formatter: '{b}\n{d}%'
        },
        labelLine: { length: 10, length2: 8, lineStyle: { color: '#355585' } },
        data: pieData
      }]
    })
    statsCharts.push(c)
  }

  // 3. 提报渠道方式构成（双层嵌套环图：内圈批次数 · 外圈数据条数）
  if (modeChartRef.value) {
    const c = echarts.init(modeChartRef.value)
    const rows = statsData.value.modeDistribution || []
    const innerData = rows.map((r: any) => ({
      name: submitModeLabel(r.mode),
      value: Number(r.count || 0),
      itemStyle: { color: statsModeColor(r.mode) }
    }))
    const outerData = rows.map((r: any) => ({
      name: submitModeLabel(r.mode),
      value: Number(r.records || 0),
      itemStyle: { color: statsModeColor(r.mode) }
    }))

    c.setOption({
      backgroundColor: 'transparent',
      tooltip: {
        trigger: 'item',
        ...darkChartTooltip,
        formatter: (p: any) =>
          `<div style="font-weight:600;margin-bottom:3px">${p.seriesName}</div>` +
          `<div>${p.marker}${p.name}：<strong style="font-family:var(--font-mono)">${p.value}</strong>（${p.percent}%）</div>`
      },
      legend: {
        bottom: 2,
        left: 'center',
        itemWidth: 10,
        itemHeight: 10,
        textStyle: { color: '#c8d6e5', fontSize: 11 }
      },
      series: [
        {
          name: '按提交批次数',
          type: 'pie',
          radius: ['20%', '39%'],
          center: ['50%', '43%'],
          itemStyle: { borderColor: '#111f3a', borderWidth: 2 },
          label: { show: false },
          data: innerData
        },
        {
          name: '按提报数据条数',
          type: 'pie',
          radius: ['48%', '66%'],
          center: ['50%', '43%'],
          padAngle: 2,
          itemStyle: { borderColor: '#111f3a', borderWidth: 2, borderRadius: 4 },
          label: {
            color: '#c8d6e5',
            fontSize: 11,
            lineHeight: 14,
            formatter: '{b}\n{d}%'
          },
          labelLine: { length: 6, length2: 6, lineStyle: { color: '#355585' } },
          data: outerData
        }
      ]
    })
    statsCharts.push(c)
  }

  // 4. 业务专题入库质量对比（堆叠柱状：成功入库行 + 异常拦截行，叠加待审/提报规模折线）
  if (domainChartRef.value) {
    const c = echarts.init(domainChartRef.value)
    const rows = statsData.value.domainQuality || []
    c.setOption({
      backgroundColor: 'transparent',
      tooltip: {
        trigger: 'axis',
        axisPointer: { type: 'shadow', shadowStyle: { color: 'rgba(104, 159, 255, 0.08)' } },
        ...darkChartTooltip
      },
      legend: {
        top: 0,
        right: 4,
        itemWidth: 10,
        itemHeight: 8,
        textStyle: { color: '#8ea3c2', fontSize: 11 }
      },
      grid: { left: 40, right: 16, top: 34, bottom: 34 },
      xAxis: {
        type: 'category',
        data: rows.map((r: any) => r.domain),
        axisLine: { lineStyle: { color: '#263f66' } },
        axisTick: { show: false },
        axisLabel: { color: '#c8d6e5', fontSize: 11, interval: 0, rotate: rows.length > 5 ? 16 : 0 }
      },
      yAxis: {
        type: 'value',
        axisLabel: { color: '#8ea3c2', fontSize: 11 },
        splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.45)', type: 'dashed' } }
      },
      series: [
        {
          name: '入库成功行',
          type: 'bar',
          stack: 'quality',
          barMaxWidth: 22,
          data: rows.map((r: any) => Number(r.success_rows || 0)),
          itemStyle: {
            color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
              { offset: 0, color: '#4ade80' },
              { offset: 1, color: 'rgba(34, 197, 94, 0.45)' }
            ])
          }
        },
        {
          name: '异常拦截行',
          type: 'bar',
          stack: 'quality',
          barMaxWidth: 22,
          data: rows.map((r: any) => Number(r.failed_rows || 0)),
          itemStyle: { color: '#f87171', borderRadius: [3, 3, 0, 0] }
        },
        {
          name: '提报数据条',
          type: 'line',
          smooth: 0.3,
          symbol: 'diamond',
          symbolSize: 7,
          data: rows.map((r: any) => Number(r.submitted_records || 0)),
          itemStyle: { color: '#689fff' },
          lineStyle: { width: 2, type: 'solid', color: '#689fff' }
        }
      ]
    })
    statsCharts.push(c)
  }

  // 5. 填报任务活跃度 TOP 8（水平渐变条形图 + 尾部直接数值标签，替代原表格排名）
  if (taskRankChartRef.value) {
    const c = echarts.init(taskRankChartRef.value)
    const rows = (statsData.value.taskRanking || []).slice().reverse()
    const labels = rows.map((r: any) => {
      const clean = stripDomainPrefix(r.task_title || `任务#${r.task_id}`)
      return clean.length > 11 ? `${clean.slice(0, 11)}…` : clean
    })
    const totals = rows.map((r: any) => Number(r.records || 0) + Number(r.success_rows || 0))

    c.setOption({
      backgroundColor: 'transparent',
      tooltip: {
        trigger: 'axis',
        axisPointer: { type: 'shadow', shadowStyle: { color: 'rgba(104, 159, 255, 0.08)' } },
        ...darkChartTooltip,
        formatter: (params: any[]) => {
          if (!params?.length) return ''
          const r = rows[params[0].dataIndex]
          return `<div style="font-weight:600;color:#93c5fd;margin-bottom:4px">${r.task_title}</div>` +
            `<div>提交批次：<strong style="font-family:var(--font-mono)">${r.batches}</strong> 批</div>` +
            `<div>提报数据：<strong style="font-family:var(--font-mono)">${r.records}</strong> 条</div>` +
            `<div>已入库：<strong style="color:#4ade80;font-family:var(--font-mono)">${r.success_rows}</strong> 条 · ` +
            `异常：<strong style="color:#f87171;font-family:var(--font-mono)">${r.failed_rows}</strong> 条</div>`
        }
      },
      grid: { left: 122, right: 44, top: 12, bottom: 20 },
      xAxis: {
        type: 'value',
        axisLabel: { color: '#8ea3c2', fontSize: 10 },
        splitLine: { lineStyle: { color: 'rgba(38, 63, 102, 0.45)', type: 'dashed' } }
      },
      yAxis: {
        type: 'category',
        data: labels,
        axisLine: { lineStyle: { color: '#263f66' } },
        axisTick: { show: false },
        axisLabel: { color: '#c8d6e5', fontSize: 11 }
      },
      series: [{
        name: '累计数据规模',
        type: 'bar',
        barMaxWidth: 14,
        data: totals,
        label: {
          show: true,
          position: 'right',
          color: '#e9eff8',
          fontSize: 11,
          fontFamily: 'var(--font-mono)',
          formatter: '{c}'
        },
        itemStyle: {
          borderRadius: [0, 4, 4, 0],
          color: new echarts.graphic.LinearGradient(0, 0, 1, 0, [
            { offset: 0, color: 'rgba(22, 93, 255, 0.5)' },
            { offset: 1, color: '#38bdf8' }
          ])
        }
      }]
    })
    statsCharts.push(c)
  }

  // 防抖 ResizeObserver 适配容器尺寸变化，避免 ResizeObserver loop 警告
  if (statsRootRef.value && typeof ResizeObserver !== 'undefined') {
    statsResizeObserver = new ResizeObserver(() => {
      if (statsResizeRaf !== null) window.cancelAnimationFrame(statsResizeRaf)
      statsResizeRaf = window.requestAnimationFrame(() => {
        statsCharts.forEach((inst) => inst.resize())
      })
    })
    statsResizeObserver.observe(statsRootRef.value)
  }
}

const loadStats = async () => {
  statsLoading.value = true
  try {
    statsData.value = await http.get('/form/stats', { params: { granularity: granularity.value } })
    await nextTick()
    renderStatsCharts()
  } finally {
    statsLoading.value = false
  }
}

const jumpToPendingAuditFromStats = async () => {
  disposeStatsCharts()
  auditTaskFilterId.value = null
  auditTaskFilterTitle.value = ''
  subDomainFilter.value = '全部'
  auditStatusFilter.value = 'PENDING_REVIEW'
  activeTab.value = 'audit'
  await loadSubmissions()
}

const switchTab = (k: string) => {
  if (activeTab.value === 'stats' && k !== 'stats') {
    disposeStatsCharts()
  }
  activeTab.value = k
  if (k === 'tasks') loadTasks()
  if (k === 'audit') loadSubmissions()
  if (k === 'stats') loadStats()
}

onMounted(async () => {
  window.addEventListener('keydown', onKeyDown)
  window.addEventListener('dc:form-import-progress', onWsImportProgress)
  document.addEventListener('pointerdown', onWindowMouseDown, true)
  datasources.value = (await http.get('/datasources', { params: { category: 'DB' } })) as any
  await loadTemplates()
  if (templates.value.length > 0) {
    currentTplId.value = templates.value[0].id
    newTask.templateId = templates.value[0].id
    await loadTemplate(templates.value[0].id)
  }
  loadDsTables()
})

const formPageRevision = ref(1)
usePageAdapter({
  routeKey: 'form.workbench',
  targetRef: () => `form:${activeTab.value}`,
  revision: () => formPageRevision.value,
  capabilities: ['get_context', 'get_selection', 'open_dialog', 'highlight', 'show_result'],
  getContext: () => ({
    activeTab: activeTab.value,
    inspectorOpen: inspectorOpen.value
  }),
  onCommand: async (action, args) => {
    if (action === 'open_dialog' || action === 'highlight') {
      if (args?.tab && ['designer', 'tasks', 'audit', 'stats'].includes(String(args.tab))) {
        activeTab.value = String(args.tab)
        formPageRevision.value++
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
  disposeStatsCharts()
  window.removeEventListener('keydown', onKeyDown)
  window.removeEventListener('dc:form-import-progress', onWsImportProgress)
  document.removeEventListener('pointerdown', onWindowMouseDown, true)
  if (noticeTimer) window.clearTimeout(noticeTimer)
  for (const timer of progressPollTimers.values()) {
    window.clearInterval(timer)
  }
  progressPollTimers.clear()
})
</script>

<style scoped>
/* ==================== 全视口工作面壳体（去外侧圆角边框，横竖线贴边分隔） ==================== */
.form-workbench-shell {
  display: flex;
  flex-direction: column;
  height: calc(100vh - var(--header-height, 60px));
  background: var(--color-background);
  border: none;
  border-radius: 0;
  overflow: hidden;
  box-shadow: none;
}

/* 顶部紧凑遥测带与沉浸式工作台子页签栏 */
.workbench-telemetry {
  flex-shrink: 0;
}

.workbench-nav-tabs {
  flex-shrink: 0;
}

.workbench-nav-tabs :deep(.ant-tabs-content-holder) {
  display: none;
}

.wb-tab-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.nav-tab-count {
  font-size: 10.5px;
  padding: 0 6px;
  line-height: 17px;
  border-radius: 999px;
  background: rgba(22, 93, 255, 0.22);
  color: #93c5fd;
  border: 1px solid rgba(104, 159, 255, 0.28);
}

.nav-right-hint {
  font-size: 11.5px;
  color: var(--color-faint);
  white-space: nowrap;
}

@media (max-width: 1120px) {
  .nav-right-hint {
    display: none;
  }
}

.workbench-tab-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 16px 20px;
  background: var(--color-surface-1);
}

.workbench-tab-flush {
  padding: 0;
}

/* 专题筛选胶囊（对齐 FileManageView 精致克制风格） */
.wb-filter-pills {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.wb-filter-pill {
  height: 28px;
  padding: 0 11px;
  border-radius: 999px;
  border: 1px solid var(--color-border);
  background: rgba(17, 31, 58, 0.72);
  color: var(--text-muted);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: color 0.15s ease, background 0.15s ease, border-color 0.15s ease;
}

.wb-filter-pills.compact .wb-filter-pill {
  height: 24px;
  padding: 0 9px;
  font-size: 11.5px;
}

.wb-filter-pill:hover {
  color: var(--text-primary);
  border-color: var(--color-border-strong);
  background: var(--color-surface-3);
}

.wb-filter-pill.active {
  color: #ffffff;
  border-color: rgba(104, 159, 255, 0.55);
  background: rgba(22, 93, 255, 0.26);
}

.wb-title-cell {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.wb-title-text {
  color: var(--text-primary);
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wb-time-text {
  font-size: 12px;
  color: var(--text-muted);
  white-space: nowrap;
}

.wb-row-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}

.wb-row-actions.compact-actions {
  gap: 5px;
}

.wb-row-actions.compact-actions .row-action {
  padding: 0 7px;
}

.wb-muted-text {
  font-size: 12px;
  color: var(--text-muted);
}

.wb-surface-panel {
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-md);
  padding: 14px 16px;
}

.wb-import-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.wb-import-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.wb-import-result {
  padding: 10px 12px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
  border-radius: 8px;
}

.wb-import-metrics {
  font-size: 12px;
  color: var(--text-secondary);
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-top: 6px;
}

.wb-stats-content {
  padding: 16px 20px;
}

.wb-stats-kpi {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) minmax(0, 2fr);
  gap: 12px;
  margin-bottom: 16px;
}

@media (max-width: 980px) {
  .wb-stats-kpi {
    grid-template-columns: 1fr;
  }
}

.wb-status-pills {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin: 4px 0 2px;
}

/* ==================== Tab 1: 模板设计器全画布 ==================== */
.designer-shell {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  position: relative;
}

.designer-topbar {
  height: 48px;
  padding: 0 14px;
  border-bottom: 1px solid rgba(104, 159, 255, 0.16);
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  background: rgba(10, 18, 34, 0.9);
  backdrop-filter: blur(10px);
  z-index: 35;
  flex-shrink: 0;
  position: relative;
}

.topbar-group {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

/* 左上角一体化「模板名称编辑 + 下拉切换」组合控件 */
.tpl-combo-anchor {
  position: relative;
  display: inline-flex;
  align-items: center;
  flex-shrink: 0;
}

.tpl-combo-box {
  display: inline-flex;
  align-items: center;
  width: 300px;
  height: 32px;
  padding: 0 2px 0 8px;
  border-radius: 8px;
  background: rgba(17, 31, 58, 0.78);
  border: 1px solid rgba(104, 159, 255, 0.22);
  transition: border-color 0.15s ease, box-shadow 0.15s ease, background 0.15s ease;
}

.tpl-combo-box:hover,
.tpl-combo-box.is-open {
  border-color: rgba(104, 159, 255, 0.42);
  background: rgba(20, 38, 70, 0.88);
}

.tpl-combo-box:focus-within,
.tpl-combo-box.is-open {
  border-color: var(--color-secondary);
  box-shadow: 0 0 0 3px rgba(22, 93, 255, 0.18);
}

.tpl-switcher-dropdown {
  position: absolute;
  top: calc(100% + 6px);
  left: 0;
  width: 100%;
  z-index: 60;
  padding: 10px;
  border-radius: 12px;
  background: rgba(12, 24, 48, 0.98);
  border: 1px solid rgba(104, 159, 255, 0.28);
  box-shadow: 0 18px 44px rgba(2, 6, 18, 0.62);
  backdrop-filter: blur(14px);
}

.draft-pill {
  font-size: 10.5px;
  font-weight: 600;
  padding: 1px 6px;
  margin-right: 6px;
  border-radius: 4px;
  color: #7fb0ff;
  background: rgba(22, 93, 255, 0.22);
  border: 1px solid rgba(104, 159, 255, 0.34);
  white-space: nowrap;
}

.inline-title-input {
  flex: 1;
  min-width: 0;
  border: none;
  outline: none;
  background: transparent;
  font-size: 13.5px;
  font-weight: 600;
  color: #edf2ff;
  padding: 0 4px;
}

.inline-title-input::placeholder {
  color: var(--color-faint);
  font-weight: 400;
}

.combo-sep {
  width: 1px;
  height: 16px;
  background: rgba(104, 159, 255, 0.2);
  margin: 0 2px;
}

.combo-dropdown-btn {
  width: 26px;
  height: 26px;
  border: none;
  border-radius: 6px;
  background: transparent;
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  cursor: pointer;
  transition: background 0.14s ease, color 0.14s ease;
}

.combo-dropdown-btn:hover {
  background: rgba(104, 159, 255, 0.16);
  color: #ffffff;
}

.combo-dropdown-btn :deep(.anticon) {
  transition: transform 0.16s ease;
}
.combo-dropdown-btn :deep(.anticon.rotated) {
  transform: rotate(180deg);
}

.dirty-dot {
  font-size: 11px;
  color: var(--color-warning);
  font-weight: 500;
  white-space: nowrap;
}

/* 顶栏落库表 / 数据源收纳胶囊 */
.table-meta-trigger {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 30px;
  padding: 0 10px;
  border-radius: 8px;
  border: 1px solid rgba(104, 159, 255, 0.2);
  background: rgba(12, 24, 48, 0.8);
  color: var(--text-secondary);
  font-size: 12px;
  cursor: pointer;
  max-width: 260px;
  transition: border-color 0.15s ease, background 0.15s ease, color 0.15s ease;
}

.table-meta-trigger:hover,
.table-meta-trigger.active {
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.16);
  color: #edf2ff;
}

.meta-icon {
  color: var(--color-secondary);
  font-size: 12.5px;
  flex-shrink: 0;
}

.meta-table-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 11.5px;
}

.meta-mode-chip {
  font-size: 10px;
  padding: 0 5px;
  line-height: 16px;
  border-radius: 4px;
  color: #93c5fd;
  background: rgba(22, 93, 255, 0.2);
  flex-shrink: 0;
}

.meta-caret {
  font-size: 10px;
  color: var(--text-muted);
  flex-shrink: 0;
}

/* Popover 内容面板 */
.tpl-switcher-panel {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.tpl-switcher-list {
  max-height: 260px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.tpl-switcher-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid transparent;
  background: rgba(12, 24, 48, 0.55);
  cursor: pointer;
  transition: background 0.12s ease, border-color 0.12s ease;
}

.tpl-switcher-item:hover {
  background: rgba(22, 93, 255, 0.14);
  border-color: rgba(104, 159, 255, 0.28);
}

.tpl-switcher-item.active {
  background: rgba(22, 93, 255, 0.2);
  border-color: rgba(104, 159, 255, 0.45);
}

.tpl-item-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  flex: 1;
}

.tpl-item-name {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tpl-item-table {
  font-size: 11px;
  color: var(--color-faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tpl-item-right {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.tpl-mode-tag {
  font-size: 10px;
  padding: 1px 6px;
  border-radius: 4px;
  color: var(--text-muted);
  background: rgba(142, 163, 194, 0.12);
}

.tpl-active-check {
  color: var(--color-secondary);
  font-size: 12px;
}

.tpl-switcher-empty {
  text-align: center;
  padding: 20px 8px;
  font-size: 12px;
  color: var(--text-muted);
}

.tpl-switcher-foot {
  padding-top: 6px;
  border-top: 1px solid var(--color-border);
}

.table-config-panel {
  width: 330px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.table-config-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.table-config-title {
  font-size: 12.5px;
  font-weight: 600;
  color: #edf2ff;
}

.config-field {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.config-label {
  font-size: 11.5px;
  color: var(--text-secondary);
  font-weight: 500;
}

.config-hint {
  font-size: 11px;
  color: var(--color-faint);
}

/* ==================== 100% 宽度点阵画布舞台 ==================== */
.designer-stage {
  flex: 1;
  min-height: 0;
  position: relative;
  overflow: hidden;
  background-color: var(--color-background);
  background-image:
    radial-gradient(circle at 48% 34%, rgba(22, 93, 255, 0.08), transparent 46%),
    radial-gradient(rgba(104, 159, 255, 0.17) 1.1px, transparent 1.1px);
  background-size: 100% 100%, 20px 20px;
}

.canvas-notice {
  position: absolute;
  top: 14px;
  left: 50%;
  transform: translateX(-50%);
  background: rgba(12, 24, 48, 0.94);
  border: 1px solid rgba(104, 159, 255, 0.3);
  color: var(--color-info);
  font-size: 11.5px;
  padding: 5px 14px;
  border-radius: 999px;
  z-index: 30;
  pointer-events: none;
  box-shadow: 0 8px 24px rgba(2, 6, 18, 0.4);
  backdrop-filter: blur(10px);
}

/* 左侧居中悬浮图标轨（对齐 PipelineCanvasView） */
.canvas-rail {
  position: absolute;
  left: 14px;
  top: 50%;
  transform: translateY(-50%);
  z-index: 22;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 5px;
  padding: 6px 5px;
  border: 1px solid rgba(104, 159, 255, 0.2);
  border-radius: 12px;
  background: rgba(12, 24, 48, 0.92);
  box-shadow: 0 12px 32px rgba(2, 6, 18, 0.44);
  backdrop-filter: blur(12px);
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
  transition: background 0.15s ease, color 0.15s ease, border-color 0.15s ease;
}

.rail-btn:hover:not(:disabled) {
  background: rgba(104, 159, 255, 0.14);
  color: #ffffff;
}

.rail-btn:disabled {
  opacity: 0.36;
  cursor: not-allowed;
}

.rail-btn.active {
  border-color: rgba(104, 159, 255, 0.38);
  background: rgba(22, 93, 255, 0.24);
  color: #cfe0ff;
}

.rail-btn.danger:hover:not(:disabled) {
  background: rgba(248, 113, 113, 0.15);
  color: #fca5a5;
}

.rail-col-btn {
  font-size: 11px;
  font-weight: 600;
}

.rail-divider {
  width: 20px;
  height: 1px;
  margin: 2px 0;
  background: var(--color-border);
}

/* 左侧悬浮组件库 */
.float-palette {
  position: absolute;
  left: 62px;
  top: 14px;
  bottom: 14px;
  width: 256px;
  background: rgba(17, 31, 58, 0.97);
  backdrop-filter: blur(14px);
  border: 1px solid var(--color-border-strong);
  border-radius: 12px;
  box-shadow: 0 18px 44px rgba(2, 6, 18, 0.58);
  display: flex;
  flex-direction: column;
  z-index: 24;
  overflow: hidden;
}

.float-header {
  padding: 10px 12px;
  border-bottom: 1px solid var(--color-border);
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.float-title-wrap {
  display: flex;
  align-items: center;
  gap: 7px;
}

.float-title {
  font-weight: 600;
  font-size: 13px;
  color: #edf2ff;
}

.palette-search {
  padding: 8px 10px;
  border-bottom: 1px solid rgba(38, 63, 102, 0.7);
}

.palette-body {
  flex: 1;
  overflow-y: auto;
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.palette-section-title {
  font-size: 11px;
  font-weight: 600;
  color: var(--color-faint);
  letter-spacing: 0.04em;
  margin-bottom: 7px;
}

.palette-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.palette-item {
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 8px 10px;
  border-radius: 8px;
  background: rgba(17, 31, 58, 0.84);
  border: 1px solid var(--color-border);
  cursor: grab;
  transition: border-color 0.14s ease, background 0.14s ease, transform 0.14s ease;
}

.palette-item:hover {
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.16);
  transform: translateX(2px);
}

.palette-item:active {
  cursor: grabbing;
}

.palette-dot {
  width: 8px;
  height: 8px;
  border-radius: 3px;
  flex-shrink: 0;
}

.palette-item-text {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.palette-item-name {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--text-primary);
}

.palette-item-desc {
  font-size: 10.5px;
  color: var(--color-faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.palette-plus {
  font-size: 11px;
  color: var(--text-muted);
  opacity: 0.6;
}

.palette-item:hover .palette-plus {
  opacity: 1;
  color: #93c5fd;
}

.palette-empty {
  text-align: center;
  padding: 28px 8px;
  font-size: 12px;
  color: var(--text-muted);
}

.palette-foot-tip {
  padding: 8px 12px;
  font-size: 11px;
  color: var(--color-faint);
  text-align: center;
  border-top: 1px solid rgba(38, 63, 102, 0.7);
  background: rgba(10, 18, 34, 0.65);
}

/* ==================== 中央主画布（带平滑安全避让） ==================== */
.designer-scroll-area {
  width: 100%;
  height: 100%;
  overflow-y: auto;
  padding: 22px 48px 56px 72px;
  transition: padding-left 0.22s cubic-bezier(0.22, 1, 0.36, 1), padding-right 0.22s cubic-bezier(0.22, 1, 0.36, 1);
}

.designer-scroll-area.pad-left-open {
  padding-left: 332px;
}

.designer-scroll-area.pad-right-open {
  padding-right: 366px;
}

@media (max-width: 1180px) {
  .designer-scroll-area.pad-left-open {
    padding-left: 72px;
  }
  .designer-scroll-area.pad-right-open {
    padding-right: 48px;
  }
}

.form-sheet-container {
  max-width: 1060px;
  margin: 0 auto;
}

.sheet-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 14px;
  padding: 6px 12px;
  border-radius: 10px;
  background: rgba(12, 24, 48, 0.74);
  border: 1px solid rgba(104, 159, 255, 0.16);
  backdrop-filter: blur(8px);
}

.sheet-stats {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 12px;
  color: var(--text-muted);
}

.sheet-stat-item strong {
  color: #edf2ff;
  font-weight: 600;
}

.sheet-stat-dot {
  width: 3px;
  height: 3px;
  border-radius: 50%;
  background: var(--color-border-strong);
}

.sheet-hint {
  color: var(--color-faint);
  font-size: 11.5px;
}

.sheet-col-switcher {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px;
  border-radius: 7px;
  background: rgba(7, 16, 33, 0.65);
  border: 1px solid rgba(104, 159, 255, 0.16);
}

.col-pill {
  border: none;
  background: transparent;
  color: var(--text-muted);
  font-size: 11px;
  font-weight: 500;
  padding: 2px 9px;
  border-radius: 5px;
  cursor: pointer;
  transition: background 0.14s ease, color 0.14s ease;
}

.col-pill:hover {
  color: #edf2ff;
}

.col-pill.active {
  background: rgba(22, 93, 255, 0.28);
  color: #cfe0ff;
}

.fields-grid {
  display: grid;
  grid-template-columns: repeat(var(--form-cols, 2), minmax(0, 1fr));
  gap: 18px 14px;
  align-items: stretch;
}

@media (max-width: 760px) {
  .fields-grid {
    grid-template-columns: 1fr;
  }
}

.drop-tail-zone {
  margin-top: 14px;
  height: 52px;
  border-radius: 10px;
  border: 1.5px dashed rgba(104, 159, 255, 0.36);
  background: rgba(22, 93, 255, 0.06);
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  font-size: 12px;
  color: var(--color-info);
  transition: background 0.14s ease, border-color 0.14s ease;
}

.drop-tail-zone.active {
  border-color: #689fff;
  background: rgba(22, 93, 255, 0.18);
  color: #ffffff;
}

/* 空态画布引导 */
.studio-empty {
  border: 1.5px dashed rgba(104, 159, 255, 0.32);
  border-radius: 14px;
  padding: 64px 24px;
  text-align: center;
  background: rgba(12, 24, 48, 0.62);
  backdrop-filter: blur(8px);
  transition: border-color 0.16s ease, background 0.16s ease;
}

.studio-empty.is-drag-over {
  border-color: #689fff;
  background: rgba(22, 93, 255, 0.14);
}

.empty-icon-wrap {
  width: 48px;
  height: 48px;
  margin: 0 auto 14px;
  border-radius: 12px;
  display: grid;
  place-items: center;
  font-size: 22px;
  color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.15);
  border: 1px solid rgba(104, 159, 255, 0.28);
}

.empty-title {
  font-size: 14.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.empty-desc {
  font-size: 12.5px;
  color: var(--text-muted);
  margin-top: 6px;
}

/* ==================== 右侧悬浮属性 / 规则抽屉 ==================== */
.float-inspector {
  position: absolute;
  right: 14px;
  top: 14px;
  bottom: 14px;
  width: 336px;
  background: rgba(17, 31, 58, 0.97);
  backdrop-filter: blur(14px);
  border: 1px solid var(--color-border-strong);
  border-radius: 12px;
  box-shadow: 0 18px 44px rgba(2, 6, 18, 0.58);
  display: flex;
  flex-direction: column;
  z-index: 24;
  overflow: hidden;
}

.inspector-body {
  flex: 1;
  overflow-y: auto;
  padding: 12px 14px;
}

.inspector-field-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 7px 10px;
  margin-bottom: 12px;
  border-radius: 8px;
  background: rgba(7, 16, 33, 0.55);
  border: 1px solid rgba(104, 159, 255, 0.14);
}

.banner-left {
  display: inline-flex;
  align-items: center;
  gap: 7px;
}

.banner-dot {
  width: 8px;
  height: 8px;
  border-radius: 3px;
}

.banner-type {
  font-size: 12px;
  font-weight: 600;
  color: #edf2ff;
}

.banner-idx {
  font-size: 11px;
  color: var(--color-faint);
}

.inspector-form :deep(.ant-form-item) {
  margin-bottom: 12px;
}

.switch-row {
  display: flex;
  align-items: center;
  gap: 8px;
  height: 24px;
}

.switch-text {
  font-size: 12px;
  color: var(--text-secondary);
}

.options-editor {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px;
  border-radius: 8px;
  background: rgba(7, 16, 33, 0.5);
  border: 1px solid rgba(104, 159, 255, 0.14);
}

.option-row,
.option-add-row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.regex-presets {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  margin-top: 6px;
}

.preset-chip {
  border: 1px solid rgba(104, 159, 255, 0.2);
  background: rgba(17, 31, 58, 0.8);
  color: var(--text-muted);
  font-size: 10.5px;
  padding: 1px 7px;
  border-radius: 5px;
  cursor: pointer;
  transition: border-color 0.12s ease, color 0.12s ease, background 0.12s ease;
}

.preset-chip:hover {
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.2);
  color: #edf2ff;
}

.preset-chip.op {
  color: #93c5fd;
  font-weight: 600;
}

/* 逻辑规则面板 */
.rules-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 10px;
}

.rules-sub {
  font-size: 11px;
  color: var(--text-muted);
}

.rule-helper-box {
  padding: 8px 10px;
  margin-bottom: 10px;
  border-radius: 8px;
  background: rgba(7, 16, 33, 0.55);
  border: 1px solid rgba(104, 159, 255, 0.14);
}

.helper-title {
  font-size: 10.5px;
  color: var(--color-faint);
  margin-bottom: 6px;
}

.helper-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.rules-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.rule-card {
  padding: 10px;
  border-radius: 8px;
  background: var(--color-surface-2);
  border: 1px solid var(--color-border);
  transition: border-color 0.14s ease;
}

.rule-card.active {
  border-color: var(--color-secondary);
}

.rule-card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 6px;
}

.rule-idx {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-muted);
}

/* 预览弹窗表单网格 */
.preview-meta-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 8px 12px;
  margin-bottom: 14px;
  border-radius: 8px;
  background: rgba(7, 16, 33, 0.55);
  border: 1px solid rgba(104, 159, 255, 0.16);
  font-size: 12px;
  color: var(--text-muted);
}

.preview-form-grid {
  display: grid;
  grid-template-columns: repeat(var(--preview-cols, 2), minmax(0, 1fr));
  gap: 0 14px;
}

/* 过渡动效 */
.fade-slide-left-enter-active, .fade-slide-left-leave-active,
.fade-slide-right-enter-active, .fade-slide-right-leave-active,
.fade-slide-up-enter-active, .fade-slide-up-leave-active {
  transition: opacity 0.16s ease, transform 0.16s ease;
}
.fade-slide-left-enter-from, .fade-slide-left-leave-to { opacity: 0; transform: translateX(-10px); }
.fade-slide-right-enter-from, .fade-slide-right-leave-to { opacity: 0; transform: translateX(10px); }
.fade-slide-up-enter-from, .fade-slide-up-leave-to { opacity: 0; transform: translateY(-8px); }

/* 审核摘要与详情抽屉 */
.sub-preview-btn {
  max-width: 100%;
  background: rgba(17, 31, 58, 0.72);
  border: 1px solid rgba(38, 63, 102, 0.75);
  border-radius: 6px;
  padding: 3px 9px;
  color: var(--text-secondary);
  font-size: 12px;
  text-align: left;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  transition: border-color 0.14s ease, color 0.14s ease, background 0.14s ease;
}
.sub-preview-btn:hover {
  border-color: var(--color-secondary);
  color: #ffffff;
  background: rgba(22, 93, 255, 0.14);
}
.sub-preview-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 280px;
}

.audit-detail-body {
  display: flex;
  flex-direction: column;
}
.audit-hero-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 14px 16px;
  border-radius: 10px;
  background: linear-gradient(180deg, rgba(17, 31, 58, 0.88), rgba(12, 24, 48, 0.96));
  border: 1px solid var(--color-border);
}
.audit-hero-badges {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 7px;
}
.audit-hero-title {
  font-size: 15px;
  font-weight: 600;
  color: var(--text-primary);
  line-height: 1.4;
}
.audit-hero-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
  padding-top: 10px;
  border-top: 1px solid rgba(38, 63, 102, 0.55);
}
.audit-hero-kv {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}
.audit-kv-label {
  font-size: 11px;
  color: var(--text-muted);
}
.audit-kv-val {
  font-size: 12.5px;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.audit-comment-banner {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 7px;
  font-size: 12.5px;
}
.audit-comment-banner.is-pass {
  background: rgba(74, 222, 128, 0.1);
  border: 1px solid rgba(74, 222, 128, 0.28);
  color: #bbf7d0;
}
.audit-comment-banner.is-reject {
  background: rgba(248, 113, 113, 0.1);
  border: 1px solid rgba(248, 113, 113, 0.3);
  color: #fecaca;
}
.audit-comment-tag {
  font-size: 11px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 4px;
  background: rgba(255, 255, 255, 0.08);
  flex-shrink: 0;
}

.audit-field-list {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--color-border);
  border-radius: 10px;
  overflow: hidden;
  background: var(--color-surface-1);
}
.audit-field-row {
  display: grid;
  grid-template-columns: 200px minmax(0, 1fr);
  gap: 14px;
  align-items: start;
  padding: 11px 14px;
  border-bottom: 1px solid rgba(38, 63, 102, 0.48);
  transition: background 0.14s ease;
}
.audit-field-row:last-child {
  border-bottom: none;
}
.audit-field-row:hover {
  background: rgba(104, 159, 255, 0.05);
}
.audit-field-row.is-missing {
  background: rgba(248, 113, 113, 0.07);
}
.audit-field-meta {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.audit-field-label {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-secondary);
  line-height: 1.35;
}
.audit-req-star {
  color: #f87171;
  margin-right: 4px;
  font-weight: 700;
}
.audit-field-key {
  font-size: 11px;
  color: var(--color-faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.audit-field-content {
  min-width: 0;
  display: flex;
  align-items: center;
  min-height: 24px;
}
.audit-field-val {
  font-size: 13.5px;
  color: var(--text-primary);
  word-break: break-word;
  line-height: 1.45;
}
.audit-field-val.empty {
  font-size: 12.5px;
  color: var(--color-faint);
  font-style: italic;
}
.audit-field-row.is-missing .audit-field-val.empty {
  color: #fca5a5;
  font-style: normal;
  font-weight: 500;
}
.audit-val-number {
  font-size: 14.5px;
  font-weight: 600;
  color: #93c5fd;
}
.dc-code-chip.geo {
  color: #7dd3fc;
  background: rgba(56, 189, 248, 0.12);
  border-color: rgba(56, 189, 248, 0.28);
}
.audit-val-long {
  width: 100%;
  font-size: 13px;
  color: var(--text-primary);
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
  padding: 8px 10px;
  border-radius: 6px;
  background: rgba(7, 16, 33, 0.65);
  border: 1px solid rgba(38, 63, 102, 0.5);
}
.audit-raw-json {
  margin: 0;
  padding: 12px;
  border-radius: 7px;
  background: #071021;
  border: 1px solid var(--color-border);
  color: #cfe0ff;
  font-size: 12px;
  line-height: 1.55;
  max-height: 260px;
  overflow: auto;
}
.audit-detail-actions {
  margin-top: 18px;
  padding: 14px;
  border-radius: 10px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
}
.audit-quick-chips {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 10px;
}
.audit-quick-label {
  font-size: 11.5px;
  color: var(--text-muted);
  margin-right: 2px;
}
.audit-quick-chip {
  height: 24px;
  padding: 0 9px;
  border-radius: 999px;
  border: 1px solid var(--color-border);
  background: var(--color-surface-2);
  color: var(--text-secondary);
  font-size: 11.5px;
  cursor: pointer;
  transition: border-color 0.14s ease, color 0.14s ease, background 0.14s ease;
}
.audit-quick-chip:hover {
  border-color: var(--color-secondary);
  color: #ffffff;
  background: rgba(22, 93, 255, 0.18);
}
.audit-action-btns {
  display: flex;
  align-items: center;
  gap: 10px;
}

/* 任务绑定：导入历史按钮与抽屉 */
.history-trigger-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
.history-count-pill {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 17px;
  height: 17px;
  padding: 0 5px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  color: #93c5fd;
  background: rgba(22, 93, 255, 0.22);
  border: 1px solid rgba(104, 159, 255, 0.36);
}
.history-count-pill.has-err {
  color: #fde68a;
  background: rgba(251, 191, 36, 0.16);
  border-color: rgba(251, 191, 36, 0.38);
}

.task-history-drawer {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.task-history-hero {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 12px;
  padding: 12px 14px;
  border-radius: 10px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
}
.task-history-hero-info {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}
.task-history-hero-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}
.task-history-hero-sub {
  font-size: 12px;
  color: var(--text-muted);
}
.task-history-hero-sub span {
  color: var(--text-secondary);
}

.task-history-summary {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}
.history-kpi-box {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 10px 14px;
  border-radius: 8px;
  background: var(--color-surface-1);
  border: 1px solid var(--color-border);
}
.history-kpi-label {
  font-size: 11.5px;
  color: var(--text-muted);
}
.history-kpi-val {
  font-size: 20px;
  font-weight: 700;
  color: var(--text-primary);
  line-height: 1.15;
}

.task-error-panel {
  margin-top: 6px;
  padding-top: 14px;
  border-top: 1px solid var(--color-border);
}
:deep(.is-selected-job-row > td) {
  background: rgba(22, 93, 255, 0.1) !important;
}

.history-count-pill.all-ok {
  color: #86efac;
  background: rgba(74, 222, 128, 0.14);
  border-color: rgba(74, 222, 128, 0.34);
}

/* Tab 2：任务行关联入库与待审摘要 */
.task-assoc-cell {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
  min-width: 0;
}
.task-import-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 23px;
  padding: 0 8px;
  border-radius: 999px;
  border: 1px solid var(--color-border);
  background: rgba(17, 31, 58, 0.8);
  color: var(--text-secondary);
  font-size: 11.5px;
  line-height: 1;
  white-space: nowrap;
  cursor: pointer;
  transition: border-color 0.14s ease, background 0.14s ease, color 0.14s ease;
}
.task-import-chip:hover {
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.18);
  color: #ffffff;
}
.task-import-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  flex-shrink: 0;
  background: var(--text-muted);
}
.task-import-chip.is-ok .task-import-dot { background: var(--status-ok); }
.task-import-chip.is-warn .task-import-dot { background: var(--status-warn); }
.task-import-chip.is-danger .task-import-dot { background: var(--status-danger); }
.task-import-chip.is-info .task-import-dot { background: var(--color-secondary); }
.task-import-status { font-weight: 500; color: var(--text-primary); }
.task-import-sep { color: var(--color-faint); }
.task-import-ok { color: var(--status-ok); font-weight: 600; }
.task-import-fail { color: var(--status-danger); font-weight: 600; }

.task-pending-chip {
  display: inline-flex;
  align-items: center;
  height: 22px;
  padding: 0 7px;
  border-radius: 999px;
  border: 1px solid rgba(251, 191, 36, 0.36);
  background: rgba(251, 191, 36, 0.12);
  color: #fde68a;
  font-size: 11px;
  font-weight: 500;
  white-space: nowrap;
  cursor: pointer;
  transition: background 0.14s ease, border-color 0.14s ease;
}
.task-pending-chip:hover {
  background: rgba(251, 191, 36, 0.22);
  border-color: rgba(251, 191, 36, 0.6);
}

.drawer-inline-link {
  padding: 0;
  border: none;
  background: transparent;
  color: #93c5fd;
  font-size: 12px;
  cursor: pointer;
  text-decoration: underline;
  text-underline-offset: 2px;
}
.drawer-inline-link:hover {
  color: #ffffff;
}

/* Tab 3：紧凑所属任务列、批次来源、预检芯片与行内实时进度条 */
.audit-head-left {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
}
.audit-task-filter-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 24px;
  padding: 0 8px 0 10px;
  border-radius: 999px;
  background: rgba(22, 93, 255, 0.2);
  border: 1px solid rgba(104, 159, 255, 0.45);
  color: #dbeafe;
  font-size: 11.5px;
}
.audit-filter-clear {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  border-radius: 50%;
  border: none;
  background: rgba(255, 255, 255, 0.12);
  color: #ffffff;
  font-size: 12px;
  line-height: 1;
  cursor: pointer;
}
.audit-filter-clear:hover {
  background: rgba(255, 255, 255, 0.24);
}

.audit-task-cell {
  max-width: 162px;
  width: 100%;
}
.audit-source-cell {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 158px;
  min-width: 0;
}
.audit-batch-name {
  font-size: 12px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}

.audit-count-cell {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
}
.audit-count-total {
  font-size: 12px;
  color: var(--text-secondary);
  white-space: nowrap;
}
.audit-count-total strong {
  color: var(--text-primary);
  font-weight: 600;
}
.audit-precheck-chip {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 6px;
  border-radius: 999px;
  border: 1px solid rgba(251, 191, 36, 0.4);
  background: rgba(251, 191, 36, 0.14);
  color: #fde68a;
  font-size: 11px;
  font-weight: 500;
  white-space: nowrap;
  cursor: pointer;
  transition: background 0.14s ease, border-color 0.14s ease;
}
.audit-precheck-chip:hover {
  background: rgba(251, 191, 36, 0.24);
  border-color: rgba(251, 191, 36, 0.65);
}

/* 行内实时导入进度轨道 */
.inline-import-progress {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 148px;
  max-width: 164px;
}
.inline-prog-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-size: 11.5px;
}
.inline-prog-label {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: #93c5fd;
  font-weight: 600;
}
.inline-prog-pulse {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #689fff;
  box-shadow: 0 0 0 0 rgba(104, 159, 255, 0.7);
  animation: dc-import-pulse 1.3s ease-out infinite;
}
@keyframes dc-import-pulse {
  0% { box-shadow: 0 0 0 0 rgba(104, 159, 255, 0.68); }
  70% { box-shadow: 0 0 0 6px rgba(104, 159, 255, 0); }
  100% { box-shadow: 0 0 0 0 rgba(104, 159, 255, 0); }
}
.inline-prog-pct {
  color: var(--text-primary);
  font-weight: 600;
  font-size: 11.5px;
}
.inline-prog-ratio {
  color: var(--text-muted);
  font-weight: 400;
  margin-left: 3px;
}
.inline-prog-track {
  position: relative;
  display: flex;
  width: 100%;
  height: 6px;
  border-radius: 999px;
  background: rgba(10, 16, 34, 0.85);
  border: 1px solid rgba(53, 85, 133, 0.6);
  overflow: hidden;
}
.inline-prog-track.compact {
  height: 4px;
  border: none;
  background: rgba(10, 16, 34, 0.75);
}
.inline-prog-track.drawer-track {
  height: 8px;
}
.inline-prog-fill {
  height: 100%;
  transition: width 0.24s cubic-bezier(0.22, 1, 0.36, 1);
}
.inline-prog-fill.is-running {
  background: linear-gradient(90deg, #165dff, #689fff 60%, #93c5fd);
  background-size: 200% 100%;
  animation: dc-import-sweep 1.2s linear infinite;
}
@keyframes dc-import-sweep {
  0% { background-position: 100% 0; }
  100% { background-position: -100% 0; }
}
.inline-prog-fill.is-ok {
  background: linear-gradient(90deg, #22c55e, #4ade80);
}
.inline-prog-fill.is-fail {
  background: linear-gradient(90deg, #ef4444, #f87171);
}
.inline-prog-meta {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 11px;
}
.prog-ok { color: var(--status-ok); }
.prog-fail { color: var(--status-danger); }
.prog-muted { color: var(--text-muted); }
.prog-sep { color: var(--color-faint); }

.inline-import-done {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 150px;
  max-width: 200px;
}
.inline-done-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.inline-done-counts {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 11.5px;
  font-weight: 600;
}

/* 详情抽屉同步进度卡片 */
.drawer-import-progress-card {
  margin-top: 14px;
  padding: 13px 15px;
  border-radius: 10px;
  background: rgba(12, 24, 48, 0.92);
  border: 1px solid var(--color-border);
  display: flex;
  flex-direction: column;
  gap: 9px;
}
.drawer-import-progress-card.is-running {
  border-color: rgba(104, 159, 255, 0.55);
  background: linear-gradient(180deg, rgba(22, 93, 255, 0.14), rgba(12, 24, 48, 0.96));
}
.drawer-import-progress-card.is-ok {
  border-color: rgba(74, 222, 128, 0.35);
  background: linear-gradient(180deg, rgba(74, 222, 128, 0.08), rgba(12, 24, 48, 0.96));
}
.drawer-import-progress-card.is-warn {
  border-color: rgba(251, 191, 36, 0.38);
  background: linear-gradient(180deg, rgba(251, 191, 36, 0.09), rgba(12, 24, 48, 0.96));
}
.drawer-import-progress-card.is-danger {
  border-color: rgba(248, 113, 113, 0.4);
  background: linear-gradient(180deg, rgba(248, 113, 113, 0.1), rgba(12, 24, 48, 0.96));
}
.drawer-prog-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.drawer-prog-title {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-primary);
}
.drawer-prog-dur {
  font-size: 11px;
  font-weight: 400;
  color: var(--text-muted);
  padding: 1px 6px;
  border-radius: 4px;
  background: rgba(255, 255, 255, 0.06);
}
.drawer-prog-pct {
  font-size: 13px;
  font-weight: 700;
  color: var(--text-primary);
}
.drawer-prog-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
}
.drawer-prog-metrics {
  display: inline-flex;
  align-items: center;
  gap: 14px;
  font-size: 12px;
  color: var(--text-secondary);
}

/* 批次数据预览表预检标识 */
.batch-ok-pill {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 7px;
  border-radius: 999px;
  font-size: 11px;
  color: #86efac;
  background: rgba(74, 222, 128, 0.12);
  border: 1px solid rgba(74, 222, 128, 0.28);
}
.batch-err-pill {
  display: inline-block;
  max-width: 156px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  padding: 1px 7px;
  border-radius: 6px;
  font-size: 11px;
  color: #fecaca;
  background: rgba(248, 113, 113, 0.14);
  border: 1px solid rgba(248, 113, 113, 0.34);
}
:deep(.is-precheck-error-row > td) {
  background: rgba(248, 113, 113, 0.06) !important;
}
:deep(.is-precheck-error-row > td.ant-table-cell-fix-left),
:deep(.is-precheck-error-row > td.ant-table-cell-fix-right) {
  background: #221d32 !important;
}
:deep(.is-precheck-error-row:hover > td.ant-table-cell-fix-left),
:deep(.is-precheck-error-row:hover > td.ant-table-cell-fix-right) {
  background: #29233c !important;
}

.row-action.warn {
  color: #fde68a;
  border-color: rgba(251, 191, 36, 0.38);
  background: rgba(251, 191, 36, 0.12);
}
.row-action.warn:hover {
  color: #ffffff;
  border-color: rgba(251, 191, 36, 0.65);
  background: rgba(251, 191, 36, 0.24);
}

/* ==================== Tab 4：全图表化填报统计分析 ==================== */
.stats-dashboard-frame {
  display: flex;
  flex-direction: column;
  gap: 0;
}
.stats-toolbar-left {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}
.stats-toolbar-caption {
  font-size: 12px;
  color: var(--text-muted);
}

.stats-telemetry-strip {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 1px minmax(0, 1fr) 1px minmax(0, 1fr) 1px minmax(0, 1.15fr);
  align-items: stretch;
  gap: 0;
  margin-bottom: 14px;
  padding: 14px 18px;
  border-radius: var(--radius-md);
  background: linear-gradient(180deg, rgba(17, 31, 58, 0.92), rgba(12, 24, 48, 0.96));
  border: 1px solid var(--color-border);
}
.stats-metric-cell {
  display: flex;
  flex-direction: column;
  justify-content: center;
  gap: 5px;
  padding: 0 16px;
  min-width: 0;
}
.stats-metric-cell:first-child {
  padding-left: 2px;
}
.stats-metric-cell:last-child {
  padding-right: 2px;
}
.stats-metric-divider {
  width: 1px;
  background: rgba(53, 85, 133, 0.48);
  margin: 4px 0;
}
.stats-metric-label {
  font-size: 11.5px;
  font-weight: 500;
  color: var(--text-muted);
}
.stats-metric-row {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 8px;
}
.stats-metric-val {
  font-size: 26px;
  font-weight: 700;
  line-height: 1.15;
  color: var(--text-primary);
}
.stats-metric-val-sm {
  font-size: 20px;
  font-weight: 700;
  line-height: 1.15;
}
.stats-metric-unit {
  font-size: 12px;
  color: var(--text-muted);
}
.stats-metric-slash {
  font-size: 16px;
  color: var(--color-faint);
}
.stats-metric-sub {
  font-size: 11px;
  color: var(--color-faint);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.stats-rate-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}
.stats-rate-pct {
  font-size: 22px;
  font-weight: 700;
  color: var(--status-ok);
  line-height: 1.1;
}
.stats-rate-track {
  height: 7px;
  margin: 4px 0 2px;
}

.stats-chart-card {
  display: flex;
  flex-direction: column;
  height: 100%;
  padding: 14px 16px 12px;
}
.stats-chart-canvas {
  width: 100%;
  min-height: 240px;
}
.stats-chart-hero {
  height: 278px;
}
.stats-chart-sub {
  height: 256px;
}

@media (max-width: 1120px) {
  .stats-telemetry-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 14px;
  }
  .stats-metric-divider {
    display: none;
  }
  .stats-metric-cell {
    padding: 0;
  }
}

@media (prefers-reduced-motion: reduce) {
  .inline-prog-pulse,
  .inline-prog-fill.is-running {
    animation: none;
  }
  .inline-prog-fill {
    transition: none;
  }
}
</style>
