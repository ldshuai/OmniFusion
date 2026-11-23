<template>
  <div class="manage-page">
    <div class="top-bar">
      <a-space>
        <a-select v-model:value="currentOntId" style="width: 240px" placeholder="选择本体空间" @change="loadAll">
          <a-select-option v-for="o in ontologies" :key="o.id" :value="o.id">
            {{ o.name }} ({{ o.code }})
          </a-select-option>
        </a-select>
        <a-button @click="loadAll">刷新数据</a-button>
      </a-space>
      <span class="ont-desc" v-if="overview?.ontology">{{ overview.ontology.description }}</span>
    </div>

    <div class="main-card">
      <a-tabs v-model:activeKey="activeTab">
        <!-- 1. 动态本体总览 -->
        <a-tab-pane key="overview" tab="本体总览">
          <div class="kpi-grid" v-if="overview?.summary">
            <div class="kpi-card">
              <div class="kpi-label">对象类型 / 实例</div>
              <div class="kpi-val tabular-nums">{{ overview.summary.objectTypeCount }} / {{ overview.summary.objectInstanceCount }}</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-label">关系类型 / 实例</div>
              <div class="kpi-val tabular-nums">{{ overview.summary.linkTypeCount }} / {{ overview.summary.linkInstanceCount }}</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-label">业务标签种类</div>
              <div class="kpi-val tabular-nums">{{ overview.summary.tagCount }}</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-label">公共属性 / 映射任务</div>
              <div class="kpi-val tabular-nums">{{ overview.summary.sharedPropertyCount }} / {{ overview.summary.mappingCount }}</div>
            </div>
            <div class="kpi-card">
              <div class="kpi-label">函数 / 动作 / 状态模型</div>
              <div class="kpi-val tabular-nums">{{ overview.summary.functionCount }} / {{ overview.summary.actionCount }} / {{ overview.summary.stateModelCount }}</div>
            </div>
          </div>

          <a-row :gutter="16" style="margin-top: 16px">
            <a-col :span="10">
              <a-card size="small" title="对象类型实例统计">
                <a-table :dataSource="overview?.objectStats || []" :columns="objStatCols" rowKey="id" size="small" :pagination="false">
                  <template #bodyCell="{ column, record }">
                    <template v-if="column.key === 'name'">
                      <span class="dot" :style="{ background: record.color }"></span>
                      <a @click="jumpToObjArchive(record.id)">{{ record.display_name }}</a>
                    </template>
                  </template>
                </a-table>
              </a-card>
            </a-col>
            <a-col :span="8">
              <a-card size="small" title="关系类型实例统计">
                <a-table :dataSource="overview?.linkStats || []" :columns="linkStatCols" rowKey="id" size="small" :pagination="false">
                  <template #bodyCell="{ column, record }">
                    <template v-if="column.key === 'name'">
                      <a @click="jumpToLinkArchive(record.id)">{{ record.display_name }}</a>
                    </template>
                  </template>
                </a-table>
              </a-card>
            </a-col>
            <a-col :span="6">
              <a-card size="small" title="对象标签分布 Top 20">
                <div v-if="(overview?.tagStats || []).length" class="tag-cloud">
                  <a-tag v-for="t in overview.tagStats" :key="t.tag" color="blue" style="margin: 4px">
                    {{ t.tag }} ({{ t.cnt }})
                  </a-tag>
                </div>
                <a-empty v-else description="暂无标签数据" :image-style="{ height: '48px' }" />
              </a-card>
            </a-col>
          </a-row>
        </a-tab-pane>

        <!-- 2. 对象类型档案 -->
        <a-tab-pane key="obj-archive" tab="对象类型档案">
          <div class="split-view">
            <div class="side-list">
              <a-input-search v-model:value="objTypeKeyword" placeholder="检索对象类型" size="small" style="margin-bottom:8px" />
              <div
                v-for="ot in filteredObjTypes"
                :key="ot.id"
                class="side-item"
                :class="{ active: selectedObjTypeId === ot.id }"
                @click="loadObjArchive(ot.id)"
              >
                <span class="dot" :style="{ background: ot.color }"></span>
                <span>{{ ot.display_name }}</span>
                <span class="muted">({{ ot.api_name }})</span>
              </div>
            </div>
            <div class="archive-body" v-if="objArchive">
              <a-descriptions bordered size="small" :column="3" title="对象类型基本信息">
                <a-descriptions-item label="中文名称">{{ objArchive.basic.display_name }}</a-descriptions-item>
                <a-descriptions-item label="英文 API 名">{{ objArchive.basic.api_name }}</a-descriptions-item>
                <a-descriptions-item label="类别">{{ objArchive.basic.category }}</a-descriptions-item>
                <a-descriptions-item label="主键属性">{{ objArchive.basic.pk_property }}</a-descriptions-item>
                <a-descriptions-item label="显示名称属性">{{ objArchive.basic.title_property }}</a-descriptions-item>
                <a-descriptions-item label="当前实例数">{{ objArchive.basic.instanceCount }}</a-descriptions-item>
              </a-descriptions>

              <a-tabs size="small" style="margin-top: 12px">
                <a-tab-pane key="props" :tab="`属性 (${objArchive.basic.properties?.length || 0})`">
                  <a-table :dataSource="objArchive.basic.properties || []" :columns="propCols" rowKey="apiName" size="small" :pagination="false" />
                </a-tab-pane>
                <a-tab-pane key="cond" tab="条件格式化图标">
                  <div style="margin-bottom:8px;display:flex;justify-content:space-between">
                    <span class="muted">满足条件时自动覆盖对象展示图标与颜色</span>
                    <a-space>
                      <a-button size="small" @click="condIconsDraft.push({ field: '', op: '>=', value: '', icon: 'warning', color: '#DC2626', label: '' })">+ 添加规则</a-button>
                      <a-button size="small" type="primary" @click="saveCondIcons">保存图标规则</a-button>
                    </a-space>
                  </div>
                  <div v-for="(r, idx) in condIconsDraft" :key="idx" class="inline-row">
                    <a-select v-model:value="r.field" style="width:130px" placeholder="属性">
                      <a-select-option v-for="p in objArchive.basic.properties || []" :key="p.apiName" :value="p.apiName">{{ p.apiName }}</a-select-option>
                    </a-select>
                    <a-select v-model:value="r.op" style="width:85px">
                      <a-select-option value="==">==</a-select-option>
                      <a-select-option value=">=">&gt;=</a-select-option>
                      <a-select-option value="<=">&lt;=</a-select-option>
                      <a-select-option value="contains">包含</a-select-option>
                    </a-select>
                    <a-input v-model:value="r.value" style="width:110px" placeholder="阈值" />
                    <a-input v-model:value="r.icon" style="width:110px" placeholder="图标名" />
                    <input type="color" v-model="r.color" style="width:32px;height:28px;border:none" />
                    <a-input v-model:value="r.label" style="width:110px" placeholder="徽标文本" />
                    <a-button type="link" danger size="small" @click="condIconsDraft.splice(idx, 1)">删</a-button>
                  </div>
                </a-tab-pane>
                <a-tab-pane key="sm" :tab="`状态模型 (${objArchive.stateModels?.length || 0})`">
                  <a-table :dataSource="objArchive.stateModels || []" :columns="smCols" rowKey="id" size="small" :pagination="false" />
                </a-tab-pane>
                <a-tab-pane key="act" :tab="`动作类型 (${objArchive.actionTypes?.length || 0})`">
                  <a-table :dataSource="objArchive.actionTypes || []" :columns="actSimpleCols" rowKey="id" size="small" :pagination="false" />
                </a-tab-pane>
                <a-tab-pane key="link" :tab="`关系类型 (${objArchive.linkTypes?.length || 0})`">
                  <a-table :dataSource="objArchive.linkTypes || []" :columns="relLinkCols" rowKey="id" size="small" :pagination="false" />
                </a-tab-pane>
                <a-tab-pane key="ds" :tab="`数据源 (${objArchive.dataSources?.length || 0})`">
                  <a-table :dataSource="objArchive.dataSources || []" :columns="dsSourceCols" rowKey="mapping_id" size="small" :pagination="false" />
                </a-tab-pane>
                <a-tab-pane key="logs" :tab="`数据更新日志 (${objArchive.syncLogs?.length || 0})`">
                  <a-table :dataSource="objArchive.syncLogs || []" :columns="syncLogCols" rowKey="id" size="small" :pagination="{ pageSize: 8 }" />
                </a-tab-pane>
              </a-tabs>
            </div>
          </div>
        </a-tab-pane>

        <!-- 3. 关系类型档案 -->
        <a-tab-pane key="link-archive" tab="关系类型档案">
          <div class="split-view">
            <div class="side-list">
              <a-input-search v-model:value="linkTypeKeyword" placeholder="检索关系类型" size="small" style="margin-bottom:8px" />
              <div
                v-for="lt in filteredLinkTypes"
                :key="lt.id"
                class="side-item"
                :class="{ active: selectedLinkTypeId === lt.id }"
                @click="loadLinkArchive(lt.id)"
              >
                <span>{{ lt.display_name }}</span>
                <span class="muted">({{ lt.api_name }})</span>
              </div>
            </div>
            <div class="archive-body" v-if="linkArchive">
              <a-descriptions bordered size="small" :column="3" title="关系类型基本信息">
                <a-descriptions-item label="中文名称">{{ linkArchive.basic.display_name }}</a-descriptions-item>
                <a-descriptions-item label="英文 API 名">{{ linkArchive.basic.api_name }}</a-descriptions-item>
                <a-descriptions-item label="方向">{{ linkArchive.basic.direction }}</a-descriptions-item>
                <a-descriptions-item label="源对象类型">{{ linkArchive.basic.source_name }}</a-descriptions-item>
                <a-descriptions-item label="目标对象类型">{{ linkArchive.basic.target_name }}</a-descriptions-item>
                <a-descriptions-item label="关系实例数">{{ linkArchive.basic.instanceCount }}</a-descriptions-item>
              </a-descriptions>
              <a-tabs size="small" style="margin-top: 12px">
                <a-tab-pane key="props" tab="关系属性">
                  <a-table :dataSource="linkArchive.basic.properties || []" :columns="propCols" rowKey="apiName" size="small" :pagination="false" />
                </a-tab-pane>
                <a-tab-pane key="ds" tab="映射数据源">
                  <a-table :dataSource="linkArchive.dataSources || []" :columns="dsSourceCols" rowKey="mapping_id" size="small" :pagination="false" />
                </a-tab-pane>
                <a-tab-pane key="logs" tab="数据更新日志">
                  <a-table :dataSource="linkArchive.syncLogs || []" :columns="syncLogCols" rowKey="id" size="small" :pagination="{ pageSize: 8 }" />
                </a-tab-pane>
              </a-tabs>
            </div>
          </div>
        </a-tab-pane>

        <!-- 4. 对象与关系数据浏览 -->
        <a-tab-pane key="instances" tab="对象与关系数据">
          <div class="filter-bar">
            <a-radio-group v-model:value="instanceMode" button-style="solid" size="small" @change="loadInstances">
              <a-radio-button value="OBJECT">对象实例</a-radio-button>
              <a-radio-button value="LINK">关系实例</a-radio-button>
            </a-radio-group>
            <a-select v-if="instanceMode === 'OBJECT'" v-model:value="instFilter.objectTypeId" allow-clear placeholder="筛选对象类型" style="width:160px" size="small" @change="loadInstances">
              <a-select-option v-for="ot in objectTypes" :key="ot.id" :value="ot.id">{{ ot.display_name }}</a-select-option>
            </a-select>
            <a-select v-else v-model:value="instFilter.linkTypeId" allow-clear placeholder="筛选关系类型" style="width:160px" size="small" @change="loadInstances">
              <a-select-option v-for="lt in linkTypes" :key="lt.id" :value="lt.id">{{ lt.display_name }}</a-select-option>
            </a-select>
            <a-input-search v-model:value="instFilter.keyword" placeholder="关键词全文检索" style="width:200px" size="small" @search="loadInstances" />
            <template v-if="instanceMode === 'OBJECT'">
              <a-input v-model:value="instFilter.propKey" placeholder="属性名(如 status)" style="width:130px" size="small" />
              <a-input v-model:value="instFilter.propVal" placeholder="属性值" style="width:130px" size="small" @pressEnter="loadInstances" />
              <a-button size="small" type="primary" @click="loadInstances">筛选</a-button>
            </template>
          </div>

          <a-table v-if="instanceMode === 'OBJECT'" :dataSource="objectInstances" :columns="objInstCols" rowKey="id" size="small" :pagination="{ pageSize: 12 }">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'title'">
                <span class="cond-badge" :style="{ background: record.resolvedColor }">{{ record.resolvedIcon }}</span>
                <span style="font-weight:500">{{ record.title }}</span>
                <a-tag v-if="record.resolvedLabel" :color="record.resolvedColor" style="margin-left:6px">{{ record.resolvedLabel }}</a-tag>
              </template>
              <template v-if="column.key === 'tags'">
                <a-tag v-for="t in record.tags || []" :key="t" color="blue">{{ t }}</a-tag>
              </template>
              <template v-if="column.key === 'props'">
                <span class="mono-small">{{ JSON.stringify(record.props) }}</span>
              </template>
            </template>
          </a-table>

          <a-table v-else :dataSource="linkInstances" :columns="linkInstCols" rowKey="id" size="small" :pagination="{ pageSize: 12 }">
            <template #bodyCell="{ column, record }">
              <template v-if="column.key === 'props'">
                <span class="mono-small">{{ JSON.stringify(record.props) }}</span>
              </template>
            </template>
          </a-table>
        </a-tab-pane>

        <!-- 5. 全量属性与公共属性 -->
        <a-tab-pane key="properties" tab="属性与公共属性">
          <a-row :gutter="16">
            <a-col :span="14">
              <div class="section-head">
                <span>全本体对象属性全量检索 ({{ allProperties.length }})</span>
                <a-input-search v-model:value="propKeyword" placeholder="检索属性中英文名/类型/对象" style="width:240px" size="small" @search="loadAllProperties" />
              </div>
              <a-table :dataSource="allProperties" :columns="allPropCols" rowKey="key" size="small" :pagination="{ pageSize: 10 }" />
            </a-col>
            <a-col :span="10">
              <div class="section-head">
                <span>公共属性列表与引用统计 ({{ sharedProps.length }})</span>
                <a-input-search v-model:value="spKeyword" placeholder="检索公共属性" style="width:180px" size="small" @search="loadSharedProps" />
              </div>
              <a-table :dataSource="sharedProps" :columns="spCols" rowKey="id" size="small" :pagination="{ pageSize: 10 }">
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'refCount'">
                    <a-tag color="geekblue">{{ record.refCount }} 处引用</a-tag>
                  </template>
                  <template v-if="column.key === 'bound'">
                    <a-tag v-for="b in record.boundProperties || []" :key="b">{{ b }}</a-tag>
                  </template>
                </template>
              </a-table>
            </a-col>
          </a-row>
        </a-tab-pane>

        <!-- 6. Python 本体函数 -->
        <a-tab-pane key="functions" tab="Python 本体函数">
          <div class="split-view">
            <div class="side-list" style="width:260px">
              <div style="display:flex;gap:6px;margin-bottom:8px">
                <a-input-search v-model:value="fnKeyword" placeholder="检索函数" size="small" @search="loadFunctions" />
                <a-button type="primary" size="small" @click="newFunction">+新建</a-button>
              </div>
              <div
                v-for="fn in functions"
                :key="fn.id"
                class="side-item"
                :class="{ active: fnForm.id === fn.id }"
                @click="selectFunction(fn)"
              >
                <div style="flex:1">
                  <div style="font-weight:500">{{ fn.name }}</div>
                  <div class="muted mono-small">{{ fn.code }}</div>
                </div>
                <a-tag :color="fn.published ? 'green' : 'default'" size="small">{{ fn.published ? '已发布' : '草稿' }}</a-tag>
              </div>
            </div>

            <div class="archive-body">
              <a-form layout="inline" style="margin-bottom:10px">
                <a-form-item label="函数标识"><a-input v-model:value="fnForm.code" style="width:170px" /></a-form-item>
                <a-form-item label="中文名"><a-input v-model:value="fnForm.name" style="width:160px" /></a-form-item>
                <a-form-item label="发布 MCP"><a-switch v-model:checked="fnForm.mcpEnabled" /></a-form-item>
                <a-form-item>
                  <a-space>
                    <a-button @click="parseFunctionCode">AST 解析与合规校验</a-button>
                    <a-button type="primary" @click="saveFunction">保存函数</a-button>
                    <a-button v-if="fnForm.id" @click="togglePublishFn">{{ fnForm.published ? '取消发布' : '发布函数' }}</a-button>
                    <a-button v-if="fnForm.id" style="background:#0D9488;color:#fff" @click="openExecFnModal">执行测试</a-button>
                    <a-popconfirm v-if="fnForm.id" title="确认删除函数？" @confirm="deleteFunction(fnForm.id)">
                      <a-button danger>删除</a-button>
                    </a-popconfirm>
                  </a-space>
                </a-form-item>
              </a-form>

              <a-textarea v-model:value="fnForm.codeBody" :rows="11" class="code-editor" placeholder="输入 Python 函数定义..." />

              <div v-if="fnParseResult" class="parse-panel">
                <a-alert
                  :type="fnParseResult.valid ? 'success' : 'error'"
                  :message="fnParseResult.valid ? `AST 合规校验通过：${fnParseResult.function_name}(...) -> ${fnParseResult.return_type}` : '合规校验未通过'"
                  :description="(fnParseResult.errors || []).concat(fnParseResult.warnings || []).join('；')"
                  show-icon
                  style="margin-bottom:8px"
                />
                <a-table :dataSource="fnParseResult.params || []" :columns="fnParamCols" rowKey="name" size="small" :pagination="false" />
              </div>
            </div>
          </div>
        </a-tab-pane>

        <!-- 7. 动作类型与状态模型 -->
        <a-tab-pane key="actions-states" tab="动作类型与状态模型">
          <a-row :gutter="16">
            <a-col :span="13">
              <div class="section-head">
                <span>动作类型 ({{ actions.length }})</span>
                <a-button type="primary" size="small" @click="openActionModal(null)">+ 新建动作类型</a-button>
              </div>
              <a-table :dataSource="actions" :columns="actionCols" rowKey="id" size="small" :pagination="{ pageSize: 8 }">
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'ops'">
                    <a-tag v-for="(r, i) in record.rules || []" :key="i" color="blue">{{ r.op }}</a-tag>
                  </template>
                  <template v-if="column.key === 'action'">
                    <a-space>
                      <a-button type="link" size="small" @click="openExecActionModal(record)">执行</a-button>
                      <a-button type="link" size="small" @click="openActionModal(record)">编辑</a-button>
                      <a-popconfirm title="确认删除？" @confirm="deleteAction(record.id)">
                        <a-button type="link" danger size="small">删</a-button>
                      </a-popconfirm>
                    </a-space>
                  </template>
                </template>
              </a-table>
            </a-col>

            <a-col :span="11">
              <div class="section-head">
                <span>状态模型 ({{ stateModels.length }})</span>
                <a-space>
                  <a-input-search v-model:value="smKeyword" placeholder="检索状态模型" size="small" style="width:150px" @search="loadStateModels" />
                  <a-button type="primary" size="small" @click="openSmModal(null)">+ 新建状态模型</a-button>
                </a-space>
              </div>
              <a-table :dataSource="stateModels" :columns="smListCols" rowKey="id" size="small" :pagination="{ pageSize: 8 }">
                <template #bodyCell="{ column, record }">
                  <template v-if="column.key === 'states'">
                    <a-tag v-for="s in record.states || []" :key="s.code" :color="s.color">{{ s.label || s.code }}</a-tag>
                  </template>
                  <template v-if="column.key === 'action'">
                    <a-space>
                      <a-button type="link" size="small" @click="openSmModal(record)">编辑</a-button>
                      <a-popconfirm title="确认删除？" @confirm="deleteStateModel(record.id)">
                        <a-button type="link" danger size="small">删</a-button>
                      </a-popconfirm>
                    </a-space>
                  </template>
                </template>
              </a-table>
            </a-col>
          </a-row>
        </a-tab-pane>
      </a-tabs>
    </div>

    <!-- 函数执行弹窗 -->
    <a-modal v-model:open="execFnVisible" :title="`执行本体函数: ${fnForm.name}`" @ok="runFunction" ok-text="运行">
      <a-form layout="vertical">
        <a-form-item label="输入参数 JSON">
          <a-textarea v-model:value="execFnArgsJson" :rows="5" class="code-editor" />
        </a-form-item>
        <a-form-item v-if="execFnOutput" label="执行结果">
          <pre class="result-pre">{{ JSON.stringify(execFnOutput, null, 2) }}</pre>
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 动作编辑弹窗 -->
    <a-modal v-model:open="actionModalVisible" title="动作类型规则配置" width="700" @ok="saveAction">
      <a-form layout="vertical">
        <a-row :gutter="12">
          <a-col :span="8"><a-form-item label="动作编码"><a-input v-model:value="actionForm.code" /></a-form-item></a-col>
          <a-col :span="10"><a-form-item label="动作名称"><a-input v-model:value="actionForm.name" /></a-form-item></a-col>
          <a-col :span="6"><a-form-item label="发布 MCP"><a-switch v-model:checked="actionForm.mcpEnabled" /></a-form-item></a-col>
        </a-row>
        <a-form-item label="业务描述"><a-input v-model:value="actionForm.description" /></a-form-item>
        <a-form-item label="输入参数定义 (JSON 数组)">
          <a-textarea v-model:value="actionForm.paramsJson" :rows="3" class="code-editor" />
        </a-form-item>
        <a-form-item label="动作规则列表 (JSON 数组，支持 CREATE_OBJECT/UPDATE_OBJECT/UPSERT_OBJECT/DELETE_OBJECT/CREATE_LINK/DELETE_LINK)">
          <a-textarea v-model:value="actionForm.rulesJson" :rows="7" class="code-editor" />
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 动作执行弹窗 -->
    <a-modal v-model:open="execActionVisible" :title="`执行动作: ${execActionTarget?.name || ''}`" @ok="runAction" ok-text="提交执行">
      <a-form layout="vertical">
        <a-form-item label="调用参数 JSON">
          <a-textarea v-model:value="execActionParamsJson" :rows="5" class="code-editor" />
        </a-form-item>
        <a-form-item v-if="execActionOutput" label="执行回执">
          <pre class="result-pre">{{ JSON.stringify(execActionOutput, null, 2) }}</pre>
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 状态模型编辑弹窗 -->
    <a-modal v-model:open="smModalVisible" title="本体状态模型配置" width="660" @ok="saveStateModel">
      <a-form layout="vertical">
        <a-row :gutter="12">
          <a-col :span="8">
            <a-form-item label="所属对象类型">
              <a-select v-model:value="smForm.objectTypeId">
                <a-select-option v-for="ot in objectTypes" :key="ot.id" :value="ot.id">{{ ot.display_name }}</a-select-option>
              </a-select>
            </a-form-item>
          </a-col>
          <a-col :span="8"><a-form-item label="状态模型名称"><a-input v-model:value="smForm.name" /></a-form-item></a-col>
          <a-col :span="8"><a-form-item label="状态属性名"><a-input v-model:value="smForm.stateProperty" placeholder="如 status" /></a-form-item></a-col>
        </a-row>
        <a-form-item label="状态节点列表 (JSON)">
          <a-textarea v-model:value="smForm.statesJson" :rows="4" class="code-editor" />
        </a-form-item>
        <a-form-item label="合法状态流转边 (JSON)">
          <a-textarea v-model:value="smForm.transitionsJson" :rows="4" class="code-editor" />
        </a-form-item>
      </a-form>
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { message } from 'ant-design-vue'
import http from '../api/http'

const ontologies = ref<any[]>([])
const currentOntId = ref<number>()
const activeTab = ref('overview')

const overview = ref<any>(null)
const objectTypes = ref<any[]>([])
const linkTypes = ref<any[]>([])

const objTypeKeyword = ref('')
const selectedObjTypeId = ref<number>()
const objArchive = ref<any>(null)
const condIconsDraft = ref<any[]>([])

const linkTypeKeyword = ref('')
const selectedLinkTypeId = ref<number>()
const linkArchive = ref<any>(null)

const instanceMode = ref<'OBJECT' | 'LINK'>('OBJECT')
const instFilter = reactive({ objectTypeId: undefined as any, linkTypeId: undefined as any, keyword: '', propKey: '', propVal: '' })
const objectInstances = ref<any[]>([])
const linkInstances = ref<any[]>([])

const propKeyword = ref('')
const allProperties = ref<any[]>([])
const spKeyword = ref('')
const sharedProps = ref<any[]>([])

const fnKeyword = ref('')
const functions = ref<any[]>([])
const fnForm = reactive<any>({ id: null, code: '', name: '', description: '', codeBody: '', published: false, mcpEnabled: true })
const fnParseResult = ref<any>(null)
const execFnVisible = ref(false)
const execFnArgsJson = ref('{}')
const execFnOutput = ref<any>(null)

const actions = ref<any[]>([])
const actionModalVisible = ref(false)
const actionForm = reactive<any>({ id: null, code: '', name: '', description: '', mcpEnabled: true, paramsJson: '[]', rulesJson: '[]' })
const execActionVisible = ref(false)
const execActionTarget = ref<any>(null)
const execActionParamsJson = ref('{}')
const execActionOutput = ref<any>(null)

const smKeyword = ref('')
const stateModels = ref<any[]>([])
const smModalVisible = ref(false)
const smForm = reactive<any>({ id: null, objectTypeId: null, name: '', stateProperty: 'status', statesJson: '[]', transitionsJson: '[]' })

const filteredObjTypes = computed(() =>
  objectTypes.value.filter(o => !objTypeKeyword.value || (o.display_name + o.api_name).toLowerCase().includes(objTypeKeyword.value.toLowerCase()))
)
const filteredLinkTypes = computed(() =>
  linkTypes.value.filter(l => !linkTypeKeyword.value || (l.display_name + l.api_name).toLowerCase().includes(linkTypeKeyword.value.toLowerCase()))
)

const objStatCols = [
  { title: '对象类型', key: 'name' },
  { title: '类别', dataIndex: 'category', width: 90 },
  { title: '实例数', dataIndex: 'instance_count', width: 85 }
]
const linkStatCols = [
  { title: '关系类型', key: 'name' },
  { title: '方向', dataIndex: 'direction', width: 95 },
  { title: '实例数', dataIndex: 'instance_count', width: 85 }
]
const propCols = [
  { title: '英文属性名', dataIndex: 'apiName' },
  { title: '中文显示名', dataIndex: 'displayName' },
  { title: '类型', dataIndex: 'dataType', width: 110 }
]
const smCols = [
  { title: '名称', dataIndex: 'name' },
  { title: '状态属性', dataIndex: 'state_property' }
]
const actSimpleCols = [
  { title: '动作编码', dataIndex: 'code' },
  { title: '动作名称', dataIndex: 'name' },
  { title: '描述', dataIndex: 'description' }
]
const relLinkCols = [
  { title: '关系名', dataIndex: 'display_name' },
  { title: '源对象', dataIndex: 'source_name' },
  { title: '目标对象', dataIndex: 'target_name' },
  { title: '方向', dataIndex: 'direction' }
]
const dsSourceCols = [
  { title: '映射任务', dataIndex: 'mapping_name' },
  { title: '数据源', dataIndex: 'datasource_name' },
  { title: '源表', dataIndex: 'source_table' },
  { title: '融合策略', dataIndex: 'import_policy' }
]
const syncLogCols = [
  { title: '来源', dataIndex: 'change_source', width: 90 },
  { title: '状态', dataIndex: 'status', width: 85 },
  { title: '新增', dataIndex: 'created_rows', width: 65 },
  { title: '更新', dataIndex: 'updated_rows', width: 65 },
  { title: '跳过', dataIndex: 'skipped_rows', width: 65 },
  { title: '时间', dataIndex: 'started_at' }
]
const objInstCols = [
  { title: '对象类型', dataIndex: 'type_display_name', width: 110 },
  { title: '主键', dataIndex: 'pk_value', width: 130 },
  { title: '标题与条件图标', key: 'title', width: 240 },
  { title: '标签', key: 'tags', width: 160 },
  { title: '属性数据', key: 'props' }
]
const linkInstCols = [
  { title: '关系类型', dataIndex: 'link_display_name', width: 130 },
  { title: '关系主键', dataIndex: 'pk_value', width: 140 },
  { title: '源对象', dataIndex: 'source_title', width: 150 },
  { title: '目标对象', dataIndex: 'target_title', width: 150 },
  { title: '属性', key: 'props' }
]
const allPropCols = [
  { title: '所属对象', dataIndex: 'objectTypeName', width: 110 },
  { title: '属性英文名', dataIndex: 'apiName', width: 120 },
  { title: '属性中文名', dataIndex: 'displayName', width: 120 },
  { title: '数据类型', dataIndex: 'dataType', width: 95 },
  { title: '绑定公共属性', dataIndex: 'sharedPropertyLabel' }
]
const spCols = [
  { title: '英文名', dataIndex: 'api_name', width: 115 },
  { title: '中文名', dataIndex: 'display_name', width: 110 },
  { title: '引用统计', key: 'refCount', width: 95 },
  { title: '绑定对象属性', key: 'bound' }
]
const fnParamCols = [
  { title: '参数名', dataIndex: 'name', width: 130 },
  { title: '类型', dataIndex: 'type', width: 100 },
  { title: '必填', dataIndex: 'required', width: 70, customRender: ({ text }: any) => (text ? '是' : '否') },
  { title: '默认值', dataIndex: 'default', width: 100 },
  { title: '业务描述', dataIndex: 'description' }
]
const actionCols = [
  { title: '编码', dataIndex: 'code', width: 140 },
  { title: '动作名称', dataIndex: 'name', width: 130 },
  { title: '包含规则', key: 'ops' },
  { title: '操作', key: 'action', width: 145 }
]
const smListCols = [
  { title: '对象类型', dataIndex: 'object_type_name', width: 100 },
  { title: '状态模型', dataIndex: 'name', width: 130 },
  { title: '状态集', key: 'states' },
  { title: '操作', key: 'action', width: 100 }
]

async function init() {
  const res = await http.get('/ontology/ontologies')
  ontologies.value = res || []
  if (ontologies.value.length > 0) {
    currentOntId.value = ontologies.value[0].id
    await loadAll()
  }
}

async function loadAll() {
  if (!currentOntId.value) return
  const [ovRes, modelRes] = await Promise.all([
    http.get(`/ontology/manage/${currentOntId.value}/overview`),
    http.get(`/ontology/ontologies/${currentOntId.value}/model`)
  ])
  overview.value = ovRes
  objectTypes.value = modelRes?.objectTypes || []
  linkTypes.value = modelRes?.linkTypes || []
  if (objectTypes.value.length > 0) await loadObjArchive(objectTypes.value[0].id)
  if (linkTypes.value.length > 0) await loadLinkArchive(linkTypes.value[0].id)
  await Promise.all([loadInstances(), loadAllProperties(), loadSharedProps(), loadFunctions(), loadActions(), loadStateModels()])
}

async function loadObjArchive(id: number) {
  selectedObjTypeId.value = id
  const res = await http.get(`/ontology/manage/object-types/${id}/archive`)
  objArchive.value = res
  condIconsDraft.value = JSON.parse(JSON.stringify(objArchive.value?.basic?.condIcons || []))
}

async function loadLinkArchive(id: number) {
  selectedLinkTypeId.value = id
  const res = await http.get(`/ontology/manage/link-types/${id}/archive`)
  linkArchive.value = res
}

function jumpToObjArchive(id: number) {
  activeTab.value = 'obj-archive'
  loadObjArchive(id)
}
function jumpToLinkArchive(id: number) {
  activeTab.value = 'link-archive'
  loadLinkArchive(id)
}

async function saveCondIcons() {
  if (!selectedObjTypeId.value) return
  await http.put(`/ontology/manage/object-types/${selectedObjTypeId.value}/cond-icons`, condIconsDraft.value)
  message.success('条件格式化图标规则已保存')
  await loadInstances()
}

async function loadInstances() {
  if (!currentOntId.value) return
  if (instanceMode.value === 'OBJECT') {
    const res = await http.get(`/ontology/manage/${currentOntId.value}/objects`, {
      params: {
        objectTypeId: instFilter.objectTypeId,
        keyword: instFilter.keyword,
        propKey: instFilter.propKey,
        propVal: instFilter.propVal,
        page: 1,
        pageSize: 50
      }
    })
    objectInstances.value = res?.records || []
  } else {
    const res = await http.get(`/ontology/manage/${currentOntId.value}/links`, {
      params: { linkTypeId: instFilter.linkTypeId, keyword: instFilter.keyword, page: 1, pageSize: 50 }
    })
    linkInstances.value = res?.records || []
  }
}

async function loadAllProperties() {
  const res = await http.get(`/ontology/manage/${currentOntId.value}/properties`, { params: { keyword: propKeyword.value } })
  allProperties.value = (res || []).map((r: any, idx: number) => ({ ...r, key: `${r.objectTypeId}-${r.apiName}-${idx}` }))
}

async function loadSharedProps() {
  const res = await http.get(`/ontology/manage/${currentOntId.value}/shared-properties`, { params: { keyword: spKeyword.value } })
  sharedProps.value = res || []
}

async function loadFunctions() {
  const res = await http.get(`/ontology/manage/${currentOntId.value}/functions`, { params: { keyword: fnKeyword.value } })
  functions.value = res || []
  if (functions.value.length > 0 && !fnForm.id) selectFunction(functions.value[0])
}

function selectFunction(fn: any) {
  fnForm.id = fn.id
  fnForm.code = fn.code
  fnForm.name = fn.name
  fnForm.description = fn.description
  fnForm.codeBody = fn.code_body
  fnForm.published = Boolean(fn.published)
  fnForm.mcpEnabled = Boolean(fn.mcp_enabled)
  fnParseResult.value = { valid: true, function_name: fn.code, return_type: fn.return_type, params: fn.params || [], errors: [], warnings: [] }
}

function newFunction() {
  fnForm.id = null
  fnForm.code = 'my_custom_func'
  fnForm.name = '新建本体函数'
  fnForm.description = ''
  fnForm.published = false
  fnForm.mcpEnabled = true
  fnForm.codeBody = `def my_custom_func(value: float, factor: float = 1.0) -> dict:\n    """自定义指标计算函数\n\n    Args:\n        value: 原始指标值\n        factor: 权重系数\n    """\n    return {"score": round(value * factor, 2)}\n`
  fnParseResult.value = null
}

async function parseFunctionCode() {
  const res = await http.post('/ontology/manage/functions/parse', { code: fnForm.codeBody })
  fnParseResult.value = res
  if (fnParseResult.value.valid) {
    if (!fnForm.code) fnForm.code = fnParseResult.value.function_name
    message.success('AST 解析与合规性校验通过')
  } else {
    message.error('存在合规性错误，请检查下方提示')
  }
}

async function saveFunction() {
  const res = await http.post(`/ontology/manage/${currentOntId.value}/functions`, {
    id: fnForm.id,
    code: fnForm.code,
    name: fnForm.name,
    description: fnForm.description,
    codeBody: fnForm.codeBody,
    published: fnForm.published,
    mcpEnabled: fnForm.mcpEnabled
  })
  fnParseResult.value = res.parsed
  fnForm.id = res.id
  message.success('本体函数保存成功')
  await loadFunctions()
}

async function togglePublishFn() {
  await http.put(`/ontology/manage/functions/${fnForm.id}/publish`, { published: !fnForm.published })
  fnForm.published = !fnForm.published
  message.success(fnForm.published ? '函数已发布' : '函数已取消发布')
  await loadFunctions()
}

async function deleteFunction(id: number) {
  await http.delete(`/ontology/manage/functions/${id}`)
  fnForm.id = null
  message.success('函数已删除')
  await loadFunctions()
}

function openExecFnModal() {
  const sample: Record<string, any> = {}
  for (const p of fnParseResult.value?.params || []) {
    sample[p.name] = p.default !== null && p.default !== undefined ? p.default : (p.type === 'float' || p.type === 'int' ? 1000 : 'test')
  }
  execFnArgsJson.value = JSON.stringify(sample, null, 2)
  execFnOutput.value = null
  execFnVisible.value = true
}

async function runFunction() {
  const args = JSON.parse(execFnArgsJson.value || '{}')
  const res = await http.post(`/ontology/manage/functions/${fnForm.id}/execute`, args)
  execFnOutput.value = res
  message.success('函数执行成功')
}

async function loadActions() {
  const res = await http.get(`/ontology/manage/${currentOntId.value}/actions`)
  actions.value = res || []
}

function openActionModal(act: any) {
  if (act) {
    actionForm.id = act.id
    actionForm.code = act.code
    actionForm.name = act.name
    actionForm.description = act.description
    actionForm.mcpEnabled = Boolean(act.mcp_enabled)
    actionForm.paramsJson = JSON.stringify(act.params || [], null, 2)
    actionForm.rulesJson = JSON.stringify(act.rules || [], null, 2)
  } else {
    actionForm.id = null
    actionForm.code = 'upsert_entity_action'
    actionForm.name = '新建动作类型'
    actionForm.description = ''
    actionForm.mcpEnabled = true
    actionForm.paramsJson = JSON.stringify([{ name: 'pk', type: 'STRING', description: '对象主键', required: true }], null, 2)
    actionForm.rulesJson = JSON.stringify([{ op: 'UPSERT_OBJECT', objectTypeId: objectTypes.value[0]?.id || 1, pkExpr: '{{pk}}', titleExpr: '{{pk}}', props: {} }], null, 2)
  }
  actionModalVisible.value = true
}

async function saveAction() {
  await http.post(`/ontology/manage/${currentOntId.value}/actions`, {
    id: actionForm.id,
    code: actionForm.code,
    name: actionForm.name,
    description: actionForm.description,
    mcpEnabled: actionForm.mcpEnabled,
    params: JSON.parse(actionForm.paramsJson || '[]'),
    rules: JSON.parse(actionForm.rulesJson || '[]')
  })
  message.success('动作类型已保存')
  actionModalVisible.value = false
  await loadActions()
}

async function deleteAction(id: number) {
  await http.delete(`/ontology/manage/actions/${id}`)
  message.success('已删除动作类型')
  await loadActions()
}

function openExecActionModal(act: any) {
  execActionTarget.value = act
  const sample: Record<string, any> = {}
  for (const p of act.params || []) sample[p.name] = ''
  execActionParamsJson.value = JSON.stringify(sample, null, 2)
  execActionOutput.value = null
  execActionVisible.value = true
}

async function runAction() {
  const params = JSON.parse(execActionParamsJson.value || '{}')
  const res = await http.post(`/ontology/manage/actions/${execActionTarget.value.id}/execute`, params)
  execActionOutput.value = res
  message.success('动作执行成功')
  await loadInstances()
}

async function loadStateModels() {
  const res = await http.get(`/ontology/manage/${currentOntId.value}/state-models`, { params: { keyword: smKeyword.value } })
  stateModels.value = res || []
}

function openSmModal(sm: any) {
  if (sm) {
    smForm.id = sm.id
    smForm.objectTypeId = sm.object_type_id
    smForm.name = sm.name
    smForm.stateProperty = sm.state_property
    smForm.statesJson = JSON.stringify(sm.states || [], null, 2)
    smForm.transitionsJson = JSON.stringify(sm.transitions || [], null, 2)
  } else {
    smForm.id = null
    smForm.objectTypeId = objectTypes.value[0]?.id || null
    smForm.name = '新建状态模型'
    smForm.stateProperty = 'status'
    smForm.statesJson = JSON.stringify([{ code: 'INIT', label: '初始', color: '#0F4C81' }, { code: 'DONE', label: '完成', color: '#0D9488' }], null, 2)
    smForm.transitionsJson = JSON.stringify([{ from: 'INIT', to: 'DONE', label: '流转完成' }], null, 2)
  }
  smModalVisible.value = true
}

async function saveStateModel() {
  await http.post(`/ontology/manage/${currentOntId.value}/state-models`, {
    id: smForm.id,
    objectTypeId: smForm.objectTypeId,
    name: smForm.name,
    stateProperty: smForm.stateProperty,
    states: JSON.parse(smForm.statesJson || '[]'),
    transitions: JSON.parse(smForm.transitionsJson || '[]')
  })
  message.success('状态模型已保存')
  smModalVisible.value = false
  await loadStateModels()
}

async function deleteStateModel(id: number) {
  await http.delete(`/ontology/manage/state-models/${id}`)
  message.success('已删除状态模型')
  await loadStateModels()
}

onMounted(init)
</script>

<style scoped>
.manage-page { display: flex; flex-direction: column; gap: 12px; }
.top-bar { display: flex; justify-content: space-between; align-items: center; background: #fff; padding: 10px 16px; border: 1px solid #E2E8F0; border-radius: 8px; }
.ont-desc { color: #64748B; font-size: 13px; }
.main-card { background: #fff; border: 1px solid #E2E8F0; border-radius: 8px; padding: 8px 16px 16px; min-height: calc(100vh - 180px); }
.kpi-grid { display: grid; grid-template-columns: repeat(5, 1fr); gap: 12px; }
.kpi-card { background: #F8FAFC; border: 1px solid #E2E8F0; border-radius: 8px; padding: 14px 16px; }
.kpi-label { font-size: 12px; color: #64748B; margin-bottom: 6px; }
.kpi-val { font-size: 22px; font-weight: 700; color: #0F172A; }
.tabular-nums { font-variant-numeric: tabular-nums; }
.dot { display: inline-block; width: 8px; height: 8px; border-radius: 50%; margin-right: 6px; }
.split-view { display: flex; gap: 14px; min-height: 520px; }
.side-list { width: 220px; border-right: 1px solid #E2E8F0; padding-right: 12px; display: flex; flex-direction: column; gap: 6px; }
.side-item { display: flex; align-items: center; padding: 8px 10px; border-radius: 6px; cursor: pointer; border: 1px solid transparent; font-size: 13px; }
.side-item:hover { background: #F8FAFC; }
.side-item.active { background: #EFF6FF; border-color: #0F4C81; color: #0F4C81; font-weight: 500; }
.archive-body { flex: 1; min-width: 0; }
.muted { color: #64748B; font-size: 12px; margin-left: 4px; }
.inline-row { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; }
.filter-bar { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; flex-wrap: wrap; }
.cond-badge { display: inline-block; padding: 1px 6px; border-radius: 4px; color: #fff; font-size: 11px; margin-right: 6px; }
.mono-small { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; color: #334155; }
.section-head { display: flex; justify-content: space-between; align-items: center; font-weight: 600; margin-bottom: 10px; color: #0F172A; }
.code-editor { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 13px; }
.parse-panel { margin-top: 12px; }
.result-pre { background: #0F172A; color: #E2E8F0; padding: 10px 12px; border-radius: 6px; font-size: 12px; max-height: 220px; overflow: auto; }
.tag-cloud { display: flex; flex-wrap: wrap; }
</style>
