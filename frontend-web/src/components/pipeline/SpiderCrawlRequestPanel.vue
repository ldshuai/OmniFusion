<template>
  <div class="req-panel">
    <!-- 顶部统一请求行：方法 + 目标 URL -->
    <div class="req-endpoint-card">
      <div class="req-field-head">
        <label :for="`spider-url-${nodeId}`" class="req-label">请求方法与目标地址</label>
        <span v-if="urlProtocolBadge" class="dc-badge req-proto-badge" :class="urlProtocolBadge.tone">
          {{ urlProtocolBadge.label }}
        </span>
      </div>
      <div class="req-endpoint-bar">
        <a-select
          :value="currentMethod"
          :default-open="false"
          aria-label="HTTP 请求方式"
          class="req-method-select"
          :class="`method-${currentMethod.toLowerCase()}`"
          @update:value="onMethodChange"
        >
          <a-select-option v-for="m in HTTP_METHODS" :key="m.value" :value="m.value">
            <span class="req-method-opt">
              <span class="req-method-dot" :style="{ background: m.color }" />
              <span>{{ m.value }}</span>
            </span>
          </a-select-option>
        </a-select>
        <a-input
          :id="`spider-url-${nodeId}`"
          v-model:value="params.url"
          class="req-url-input mono-text"
          placeholder="https://api.example.com/v1/items?p={{page}}"
          @change="emitChange"
        />
      </div>
      <p class="req-hint">支持 HTTP / HTTPS 协议及双花括号变量（如 <code>&#123;&#123;page&#125;&#125;</code>、<code>&#123;&#123;token&#125;&#125;</code>）。</p>
    </div>

    <!-- 四栏紧凑分段切换：Params / Headers / Cookies / Body -->
    <div class="req-subtabs" role="tablist" aria-label="HTTP 请求详细配置">
      <button
        v-for="tab in subTabs"
        :key="tab.key"
        type="button"
        role="tab"
        class="req-subtab"
        :class="{ active: activeSubTab === tab.key }"
        :aria-selected="activeSubTab === tab.key"
        @click="activeSubTab = tab.key"
      >
        <span>{{ tab.label }}</span>
        <span v-if="tab.badge" class="req-tab-badge tabular-num" :class="{ accent: tab.accent }">
          {{ tab.badge }}
        </span>
      </button>
    </div>

    <!-- 1. Query 参数设置 -->
    <section v-if="activeSubTab === 'params'" class="req-section" role="tabpanel" aria-label="Query 参数设置">
      <div class="req-sec-head">
        <span class="req-sec-title">URL 查询参数 (Query Params)</span>
        <span class="req-sec-sub">自动编码并附加到请求 URL</span>
      </div>

      <div v-if="queryRows.length" class="kv-table">
        <div class="kv-header" aria-hidden="true">
          <span class="kv-col-en">启用</span>
          <span class="kv-col-k">参数名</span>
          <span class="kv-col-v">参数值</span>
          <span class="kv-col-op" />
        </div>
        <div v-for="(row, idx) in queryRows" :key="row._uid" class="kv-row" :class="{ disabled: !row.enabled }">
          <a-checkbox
            v-model:checked="row.enabled"
            :aria-label="`启用参数 ${row.key || idx + 1}`"
            @change="syncQueryToParams"
          />
          <a-input
            v-model:value="row.key"
            size="small"
            class="mono-text"
            placeholder="参数名 (如 page)"
            :aria-label="`参数名 ${idx + 1}`"
            @change="syncQueryToParams"
          />
          <a-input
            v-model:value="row.value"
            size="small"
            class="mono-text"
            placeholder="值或 {{变量}}"
            :aria-label="`参数值 ${idx + 1}`"
            @change="syncQueryToParams"
          />
          <button
            type="button"
            class="kv-del-btn"
            :aria-label="`删除参数 ${row.key || idx + 1}`"
            title="删除"
            @click="removeRow(queryRows, idx, syncQueryToParams)"
          >
            <DeleteOutlined />
          </button>
        </div>
      </div>
      <div v-else class="kv-empty">暂未配置 Query 参数，可点击下方按钮逐项添加。</div>

      <button type="button" class="kv-add-btn" @click="addRow(queryRows, syncQueryToParams)">
        <PlusOutlined /> 添加 Query 参数
      </button>

      <div v-if="queryPreview" class="req-preview-strip">
        <span class="req-preview-label">查询串预览</span>
        <code class="mono-text">{{ queryPreview }}</code>
      </div>
    </section>

    <!-- 2. 请求头自定义 -->
    <section v-else-if="activeSubTab === 'headers'" class="req-section" role="tabpanel" aria-label="自定义请求头">
      <div class="req-ua-box">
        <label :for="`spider-ua-${nodeId}`" class="req-label">默认 User-Agent</label>
        <a-input
          :id="`spider-ua-${nodeId}`"
          v-model:value="userAgentModel"
          size="small"
          class="mono-text"
          :placeholder="defaultUserAgent"
        />
      </div>

      <div class="req-sec-head" style="margin-top: 12px">
        <span class="req-sec-title">自定义请求头 (Headers)</span>
        <span class="req-sec-sub">支持 <code>&#123;&#123;token&#125;&#125;</code> 动态鉴权</span>
      </div>

      <div class="req-presets" aria-label="常用请求头快捷插入">
        <button
          v-for="preset in HEADER_PRESETS"
          :key="preset.label"
          type="button"
          class="req-preset-chip"
          @click="applyHeaderPreset(preset.key, preset.value)"
        >
          + {{ preset.label }}
        </button>
      </div>

      <div v-if="headerRows.length" class="kv-table">
        <div class="kv-header" aria-hidden="true">
          <span class="kv-col-en">启用</span>
          <span class="kv-col-k">Header 名称</span>
          <span class="kv-col-v">Header 值</span>
          <span class="kv-col-op" />
        </div>
        <div v-for="(row, idx) in headerRows" :key="row._uid" class="kv-row" :class="{ disabled: !row.enabled }">
          <a-checkbox
            v-model:checked="row.enabled"
            :aria-label="`启用请求头 ${row.key || idx + 1}`"
            @change="syncHeadersToParams"
          />
          <a-input
            v-model:value="row.key"
            size="small"
            class="mono-text"
            placeholder="如 Authorization"
            :aria-label="`请求头名称 ${idx + 1}`"
            @change="syncHeadersToParams"
          />
          <a-input
            v-model:value="row.value"
            size="small"
            class="mono-text"
            placeholder="如 Bearer {{token}}"
            :aria-label="`请求头值 ${idx + 1}`"
            @change="syncHeadersToParams"
          />
          <button
            type="button"
            class="kv-del-btn"
            :aria-label="`删除请求头 ${row.key || idx + 1}`"
            title="删除"
            @click="removeRow(headerRows, idx, syncHeadersToParams)"
          >
            <DeleteOutlined />
          </button>
        </div>
      </div>
      <div v-else class="kv-empty">暂未添加自定义请求头，可点击上方快捷项或下方按钮添加。</div>

      <button type="button" class="kv-add-btn" @click="addRow(headerRows, syncHeadersToParams)">
        <PlusOutlined /> 添加自定义请求头
      </button>
    </section>

    <!-- 3. Cookie 管理 -->
    <section v-else-if="activeSubTab === 'cookies'" class="req-section" role="tabpanel" aria-label="Cookie 管理">
      <div class="req-session-bar">
        <div class="req-session-text">
          <span class="req-session-title">保持流程 Cookie 会话</span>
          <span class="req-session-desc">自动保存响应 Set-Cookie，并在同流程后续爬取节点间持续携带</span>
        </div>
        <a-switch
          :checked="persistCookiesChecked"
          size="small"
          aria-label="保持流程 Cookie 会话"
          @change="onPersistCookiesChange"
        />
      </div>

      <div class="req-cookie-import">
        <label :for="`cookie-paste-${nodeId}`" class="req-sec-sub">快捷粘贴 Cookie 字符串导入</label>
        <div class="req-import-row">
          <a-input
            :id="`cookie-paste-${nodeId}`"
            v-model:value="cookiePasteText"
            size="small"
            class="mono-text"
            placeholder="例如: session_id=abc123; lang=zh-CN"
            @pressEnter="importCookieString"
          />
          <a-button size="small" @click="importCookieString">解析导入</a-button>
        </div>
      </div>

      <div v-if="cookieRows.length" class="kv-table">
        <div class="kv-header" aria-hidden="true">
          <span class="kv-col-en">启用</span>
          <span class="kv-col-k">Cookie 名</span>
          <span class="kv-col-v">Cookie 值</span>
          <span class="kv-col-op" />
        </div>
        <div v-for="(row, idx) in cookieRows" :key="row._uid" class="kv-row" :class="{ disabled: !row.enabled }">
          <a-checkbox
            v-model:checked="row.enabled"
            :aria-label="`启用 Cookie ${row.key || idx + 1}`"
            @change="syncCookiesToParams"
          />
          <a-input
            v-model:value="row.key"
            size="small"
            class="mono-text"
            placeholder="Cookie 名称"
            :aria-label="`Cookie 名称 ${idx + 1}`"
            @change="syncCookiesToParams"
          />
          <a-input
            v-model:value="row.value"
            size="small"
            class="mono-text"
            placeholder="值或 {{变量}}"
            :aria-label="`Cookie 值 ${idx + 1}`"
            @change="syncCookiesToParams"
          />
          <button
            type="button"
            class="kv-del-btn"
            :aria-label="`删除 Cookie ${row.key || idx + 1}`"
            title="删除"
            @click="removeRow(cookieRows, idx, syncCookiesToParams)"
          >
            <DeleteOutlined />
          </button>
        </div>
      </div>
      <div v-else class="kv-empty">暂未手动配置 Cookie（若已开启会话保持，将自动携带前置登录响应的 Cookie）。</div>

      <button type="button" class="kv-add-btn" @click="addRow(cookieRows, syncCookiesToParams)">
        <PlusOutlined /> 添加 Cookie 项
      </button>
    </section>

    <!-- 4. 请求体多样化配置 -->
    <section v-else class="req-section" role="tabpanel" aria-label="请求体配置">
      <div class="req-sec-head">
        <span class="req-sec-title">请求体格式 (Body)</span>
      </div>

      <div class="req-body-modes" role="radiogroup" aria-label="请求体格式类型">
        <button
          v-for="bm in BODY_MODES"
          :key="bm.value"
          type="button"
          role="radio"
          class="req-mode-pill"
          :class="{ active: currentBodyType === bm.value }"
          :aria-checked="currentBodyType === bm.value"
          @click="setBodyType(bm.value)"
        >
          {{ bm.label }}
        </button>
      </div>

      <div v-if="currentBodyType === 'NONE'" class="kv-empty">
        当前请求不携带请求体（适用于 GET / HEAD / DELETE 等无体请求）。
      </div>

      <!-- JSON 模式 -->
      <div v-else-if="currentBodyType === 'JSON'" class="req-body-editor">
        <div class="req-body-toolbar">
          <span class="req-sec-sub">自动附带 <code>Content-Type: application/json</code></span>
          <button type="button" class="req-mini-action" @click="formatJsonBody">格式化 JSON</button>
        </div>
        <a-textarea
          v-model:value="params.body"
          :auto-size="{ minRows: 4, maxRows: 10 }"
          class="parameter-code"
          spellcheck="false"
          aria-label="JSON 请求体内容"
          placeholder='{"page": "{{page}}", "keyword": "船舶"}'
          @change="emitChange"
        />
        <div v-if="jsonBodyError" class="req-inline-err">{{ jsonBodyError }}</div>
      </div>

      <!-- form-data / x-www-form-urlencoded 键值对模式 -->
      <div v-else-if="currentBodyType === 'FORM_DATA' || currentBodyType === 'FORM_URLENCODED'" class="req-body-editor">
        <div class="req-body-toolbar">
          <span class="req-sec-sub">
            {{ currentBodyType === 'FORM_DATA' ? '以 multipart/form-data 多部分表单发送' : '以 application/x-www-form-urlencoded 编码发送' }}
          </span>
        </div>

        <div v-if="formRows.length" class="kv-table">
          <div class="kv-header" aria-hidden="true">
            <span class="kv-col-en">启用</span>
            <span class="kv-col-k">字段名</span>
            <span class="kv-col-v">字段值</span>
            <span class="kv-col-op" />
          </div>
          <div v-for="(row, idx) in formRows" :key="row._uid" class="kv-row" :class="{ disabled: !row.enabled }">
            <a-checkbox
              v-model:checked="row.enabled"
              :aria-label="`启用表单字段 ${row.key || idx + 1}`"
              @change="syncFormToParams"
            />
            <a-input
              v-model:value="row.key"
              size="small"
              class="mono-text"
              placeholder="字段名"
              :aria-label="`表单字段名 ${idx + 1}`"
              @change="syncFormToParams"
            />
            <a-input
              v-model:value="row.value"
              size="small"
              class="mono-text"
              placeholder="字段值或 {{变量}}"
              :aria-label="`表单字段值 ${idx + 1}`"
              @change="syncFormToParams"
            />
            <button
              type="button"
              class="kv-del-btn"
              :aria-label="`删除表单字段 ${row.key || idx + 1}`"
              title="删除"
              @click="removeRow(formRows, idx, syncFormToParams)"
            >
              <DeleteOutlined />
            </button>
          </div>
        </div>
        <div v-else class="kv-empty">暂未配置表单字段，点击下方按钮添加键值对。</div>

        <button type="button" class="kv-add-btn" @click="addRow(formRows, syncFormToParams)">
          <PlusOutlined /> 添加表单字段
        </button>
      </div>

      <!-- raw 自定义文本模式 -->
      <div v-else class="req-body-editor">
        <div class="req-raw-ct-row">
          <label :for="`raw-ct-${nodeId}`" class="req-sec-sub">文本类型</label>
          <a-select
            :id="`raw-ct-${nodeId}`"
            :value="params.rawContentType || 'text/plain; charset=utf-8'"
            size="small"
            style="width: 210px"
            @update:value="onRawCtChange"
          >
            <a-select-option value="text/plain; charset=utf-8">Text (text/plain)</a-select-option>
            <a-select-option value="application/xml; charset=utf-8">XML (application/xml)</a-select-option>
            <a-select-option value="text/html; charset=utf-8">HTML (text/html)</a-select-option>
            <a-select-option value="application/javascript; charset=utf-8">JavaScript</a-select-option>
          </a-select>
        </div>
        <a-textarea
          v-model:value="params.body"
          :auto-size="{ minRows: 4, maxRows: 10 }"
          class="parameter-code"
          spellcheck="false"
          aria-label="Raw 请求体内容"
          placeholder="输入原始请求体文本、XML 或自定义报文，支持 {{变量}}"
          @change="emitChange"
        />
      </div>
    </section>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch } from 'vue'
import { message } from 'ant-design-vue'
import { PlusOutlined, DeleteOutlined } from '@ant-design/icons-vue'

interface KvRow {
  _uid: string
  key: string
  value: string
  enabled: boolean
}

const props = withDefaults(
  defineProps<{
    nodeId: string
    params: Record<string, any>
    defaultUserAgent?: string
  }>(),
  {
    defaultUserAgent: 'DataCollectSpider/1.0'
  }
)

const emit = defineEmits<{ change: [] }>()

const HTTP_METHODS = [
  { value: 'GET', color: '#689fff' },
  { value: 'POST', color: '#4ade80' },
  { value: 'PUT', color: '#fbbf24' },
  { value: 'PATCH', color: '#c4b5fd' },
  { value: 'DELETE', color: '#f87171' },
  { value: 'HEAD', color: '#7dd3fc' },
  { value: 'OPTIONS', color: '#94a3b8' }
] as const

const BODY_MODES = [
  { value: 'NONE', label: '无' },
  { value: 'JSON', label: 'JSON' },
  { value: 'FORM_DATA', label: 'form-data' },
  { value: 'FORM_URLENCODED', label: 'urlencoded' },
  { value: 'RAW', label: 'raw' }
] as const

const HEADER_PRESETS = [
  { label: 'Bearer 鉴权', key: 'Authorization', value: 'Bearer {{token}}' },
  { label: 'Accept JSON', key: 'Accept', value: 'application/json' },
  { label: 'Referer', key: 'Referer', value: 'https://example.com/' },
  { label: 'X-API-Key', key: 'X-API-Key', value: '{{api_key}}' }
]

let uidSeq = 1
const nextUid = () => `kv_${Date.now().toString(36)}_${uidSeq++}`

const activeSubTab = ref<'params' | 'headers' | 'cookies' | 'body'>('params')
const queryRows = ref<KvRow[]>([])
const headerRows = ref<KvRow[]>([])
const cookieRows = ref<KvRow[]>([])
const formRows = ref<KvRow[]>([])
const cookiePasteText = ref('')

const emitChange = () => emit('change')

const toRows = (raw: any, excludeLowerKey?: string): KvRow[] => {
  if (!raw) return []
  let parsed = raw
  if (typeof raw === 'string') {
    const trimmed = raw.trim()
    if (!trimmed) return []
    try {
      parsed = JSON.parse(trimmed)
    } catch {
      return []
    }
  }
  if (Array.isArray(parsed)) {
    return parsed
      .filter((x) => x && typeof x === 'object')
      .filter((x) => !excludeLowerKey || String(x.key || '').toLowerCase() !== excludeLowerKey)
      .map((x) => ({
        _uid: nextUid(),
        key: String(x.key ?? ''),
        value: String(x.value ?? ''),
        enabled: x.enabled !== false
      }))
  }
  if (typeof parsed === 'object') {
    return Object.entries(parsed)
      .filter(([k]) => !excludeLowerKey || k.toLowerCase() !== excludeLowerKey)
      .map(([k, v]) => ({
        _uid: nextUid(),
        key: String(k),
        value: v == null ? '' : String(v),
        enabled: true
      }))
  }
  return []
}

const rowsToActiveMap = (rows: KvRow[]): Record<string, string> => {
  const obj: Record<string, string> = {}
  for (const r of rows) {
    const k = r.key.trim()
    if (r.enabled && k) obj[k] = r.value
  }
  return obj
}

const rowsToStorageList = (rows: KvRow[]) =>
  rows.map(({ key, value, enabled }) => ({ key, value, enabled }))

const hydrateRows = () => {
  queryRows.value = toRows(props.params.queryParamRows || props.params.queryParams)
  headerRows.value = toRows(props.params.headerRows || props.params.headers, 'user-agent')
  cookieRows.value = toRows(props.params.cookieRows || props.params.cookies)
  formRows.value = toRows(
    props.params.formFields ||
      (props.params.bodyType === 'FORM_DATA' || props.params.bodyType === 'FORM_URLENCODED' ? props.params.body : null)
  )
}

watch(() => props.nodeId, () => {
  hydrateRows()
  cookiePasteText.value = ''
}, { immediate: true })

const currentMethod = computed(() => String(props.params.method || 'GET').toUpperCase())
const currentBodyType = computed(() => String(props.params.bodyType || 'NONE').toUpperCase())
const persistCookiesChecked = computed(() => props.params.persistCookies !== false)

const urlProtocolBadge = computed(() => {
  const u = String(props.params.url || '').trim().toLowerCase()
  if (u.startsWith('https://')) return { label: 'HTTPS', tone: 'tone-emerald' }
  if (u.startsWith('http://')) return { label: 'HTTP', tone: 'tone-blue' }
  return null
})

const userAgentModel = computed({
  get: () => {
    const ua = props.params.userAgent
    if (ua !== undefined && ua !== null) return String(ua)
    return props.defaultUserAgent
  },
  set: (val: string) => {
    props.params.userAgent = val
    emitChange()
  }
})

const syncQueryToParams = () => {
  props.params.queryParamRows = rowsToStorageList(queryRows.value)
  props.params.queryParams = rowsToActiveMap(queryRows.value)
  emitChange()
}

const syncHeadersToParams = () => {
  props.params.headerRows = rowsToStorageList(headerRows.value)
  props.params.headers = rowsToActiveMap(headerRows.value)
  emitChange()
}

const syncCookiesToParams = () => {
  props.params.cookieRows = rowsToStorageList(cookieRows.value)
  props.params.cookies = rowsToActiveMap(cookieRows.value)
  emitChange()
}

const syncFormToParams = () => {
  props.params.formFields = rowsToStorageList(formRows.value)
  props.params.body = JSON.stringify(rowsToActiveMap(formRows.value), null, 2)
  emitChange()
}

const addRow = (target: KvRow[], sync: () => void) => {
  target.push({ _uid: nextUid(), key: '', value: '', enabled: true })
  sync()
}

const removeRow = (target: KvRow[], idx: number, sync: () => void) => {
  target.splice(idx, 1)
  sync()
}

const applyHeaderPreset = (key: string, value: string) => {
  const hit = headerRows.value.find((r) => r.key.trim().toLowerCase() === key.toLowerCase())
  if (hit) {
    hit.enabled = true
    if (!hit.value.trim()) hit.value = value
  } else {
    headerRows.value.push({ _uid: nextUid(), key, value, enabled: true })
  }
  syncHeadersToParams()
}

const importCookieString = () => {
  const text = cookiePasteText.value.trim().replace(/^cookie:\s*/i, '')
  if (!text) {
    message.info('请先粘贴 Cookie 字符串，如 sid=123; lang=zh')
    return
  }
  let imported = 0
  for (const part of text.split(';')) {
    const eq = part.indexOf('=')
    if (eq <= 0) continue
    const k = part.slice(0, eq).trim()
    const v = part.slice(eq + 1).trim()
    if (!k) continue
    const existing = cookieRows.value.find((r) => r.key.trim() === k)
    if (existing) {
      existing.value = v
      existing.enabled = true
    } else {
      cookieRows.value.push({ _uid: nextUid(), key: k, value: v, enabled: true })
    }
    imported += 1
  }
  if (!imported) {
    message.warning('未识别到有效的键值对，请使用 key=value; key2=value2 格式')
    return
  }
  cookiePasteText.value = ''
  syncCookiesToParams()
  message.success(`已导入 ${imported} 项 Cookie`)
}

const onMethodChange = (val: string) => {
  props.params.method = val
  emitChange()
}

const onPersistCookiesChange = (checked: boolean) => {
  props.params.persistCookies = Boolean(checked)
  emitChange()
}

const setBodyType = (val: string) => {
  props.params.bodyType = val
  if ((val === 'FORM_DATA' || val === 'FORM_URLENCODED') && !formRows.value.length && props.params.body) {
    formRows.value = toRows(props.params.body)
  }
  if (val === 'RAW' && !props.params.rawContentType) {
    props.params.rawContentType = 'text/plain; charset=utf-8'
  }
  emitChange()
}

const onRawCtChange = (val: string) => {
  props.params.rawContentType = val
  emitChange()
}

const jsonBodyError = computed(() => {
  if (currentBodyType.value !== 'JSON') return ''
  const raw = String(props.params.body || '').trim()
  if (!raw) return ''
  // 允许 {{var}} 模板占位符参与语法检查
  const sanitized = raw.replace(/"\{\{[^}]+\}\}"/g, '"__var__"').replace(/\{\{[^}]+\}\}/g, '0')
  try {
    JSON.parse(sanitized)
    return ''
  } catch {
    return 'JSON 格式有误，请检查引号、逗号或大括号（支持 {{变量}} 占位符）。'
  }
})

const formatJsonBody = () => {
  const raw = String(props.params.body || '').trim()
  if (!raw) return
  try {
    props.params.body = JSON.stringify(JSON.parse(raw), null, 2)
    emitChange()
  } catch {
    message.warning('当前内容包含模板变量或非法 JSON，暂无法自动格式化')
  }
}

const activeQueryCount = computed(() => queryRows.value.filter((r) => r.enabled && r.key.trim()).length)
const activeHeaderCount = computed(() => headerRows.value.filter((r) => r.enabled && r.key.trim()).length)
const activeCookieCount = computed(() => cookieRows.value.filter((r) => r.enabled && r.key.trim()).length)
const activeFormCount = computed(() => formRows.value.filter((r) => r.enabled && r.key.trim()).length)

const queryPreview = computed(() => {
  const parts = queryRows.value
    .filter((r) => r.enabled && r.key.trim())
    .map((r) => `${r.key.trim()}=${r.value}`)
  return parts.length ? `?${parts.join('&')}` : ''
})

const bodyBadge = computed(() => {
  if (currentBodyType.value === 'NONE') return ''
  if (currentBodyType.value === 'JSON') return 'JSON'
  if (currentBodyType.value === 'FORM_DATA') return activeFormCount.value ? `FD·${activeFormCount.value}` : 'FD'
  if (currentBodyType.value === 'FORM_URLENCODED') return activeFormCount.value ? `URL·${activeFormCount.value}` : 'URL'
  return 'RAW'
})

const subTabs = computed(() => [
  { key: 'params' as const, label: '参数', badge: activeQueryCount.value ? String(activeQueryCount.value) : '', accent: activeQueryCount.value > 0 },
  { key: 'headers' as const, label: '请求头', badge: activeHeaderCount.value ? String(activeHeaderCount.value) : '', accent: activeHeaderCount.value > 0 },
  { key: 'cookies' as const, label: 'Cookie', badge: activeCookieCount.value ? String(activeCookieCount.value) : '', accent: activeCookieCount.value > 0 },
  { key: 'body' as const, label: '请求体', badge: bodyBadge.value, accent: currentBodyType.value !== 'NONE' }
])
</script>

<style scoped>
.req-panel {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.req-endpoint-card {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.req-field-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.req-label {
  font-size: 13px;
  font-weight: 500;
  color: var(--text-secondary);
}

.req-proto-badge {
  height: 20px;
  font-size: 10.5px;
  padding: 0 7px;
}

.req-endpoint-bar {
  display: flex;
  align-items: stretch;
  gap: 6px;
}

.req-method-select {
  width: 106px;
  flex-shrink: 0;
}

.req-method-opt {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
}

.req-method-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  flex-shrink: 0;
}

.req-url-input {
  flex: 1;
  min-width: 0;
}

.req-hint {
  margin: 0;
  font-size: 12px;
  line-height: 1.55;
  color: var(--text-muted);
}

.req-hint code,
.req-sec-sub code {
  padding: 1px 4px;
  border-radius: 4px;
  background: rgba(22, 93, 255, 0.14);
  color: #93c5fd;
  font-size: 11px;
}

/* 四栏紧凑分段切换 */
.req-subtabs {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 4px;
  padding: 4px;
  border-radius: 8px;
  background: rgba(10, 18, 36, 0.85);
  border: 1px solid var(--color-border);
}

.req-subtab {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  height: 32px;
  padding: 0 6px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--text-muted);
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  transition: color 0.14s ease, background 0.14s ease, border-color 0.14s ease;
  white-space: nowrap;
}

.req-subtab:hover {
  color: var(--text-primary);
  background: rgba(104, 159, 255, 0.08);
}

.req-subtab.active {
  color: #ffffff;
  background: rgba(22, 93, 255, 0.22);
  border-color: rgba(104, 159, 255, 0.42);
  font-weight: 600;
}

.req-tab-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 18px;
  height: 16px;
  padding: 0 4px;
  border-radius: 999px;
  font-size: 10px;
  font-weight: 600;
  background: rgba(142, 163, 194, 0.18);
  color: var(--text-secondary);
}

.req-tab-badge.accent {
  background: rgba(74, 222, 128, 0.18);
  color: #6ee7b7;
}

/* 分区容器 */
.req-section {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px;
  border-radius: 8px;
  background: rgba(17, 31, 58, 0.62);
  border: 1px solid var(--color-border);
}

.req-sec-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.req-sec-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.req-sec-sub {
  font-size: 11.5px;
  color: var(--text-muted);
}

.req-ua-box {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-bottom: 10px;
  border-bottom: 1px solid rgba(38, 63, 102, 0.65);
}

.req-presets {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.req-preset-chip {
  height: 24px;
  padding: 0 8px;
  border-radius: 5px;
  border: 1px solid rgba(104, 159, 255, 0.28);
  background: rgba(22, 93, 255, 0.1);
  color: #93c5fd;
  font-size: 11.5px;
  cursor: pointer;
  transition: background 0.14s ease, border-color 0.14s ease;
}

.req-preset-chip:hover {
  background: rgba(22, 93, 255, 0.22);
  border-color: var(--color-secondary);
  color: #ffffff;
}

/* 键值对表格 */
.kv-table {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.kv-header {
  display: grid;
  grid-template-columns: 28px minmax(0, 0.92fr) minmax(0, 1.15fr) 26px;
  gap: 6px;
  padding: 0 2px;
  font-size: 11px;
  font-weight: 500;
  color: var(--text-muted);
}

.kv-row {
  display: grid;
  grid-template-columns: 28px minmax(0, 0.92fr) minmax(0, 1.15fr) 26px;
  align-items: center;
  gap: 6px;
}

.kv-row.disabled {
  opacity: 0.55;
}

.kv-row :deep(.ant-input) {
  min-height: 30px !important;
  font-size: 12px !important;
  padding: 3px 8px !important;
}

.kv-del-btn {
  width: 26px;
  height: 28px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: 1px solid transparent;
  border-radius: 5px;
  background: transparent;
  color: var(--text-muted);
  cursor: pointer;
  transition: color 0.14s ease, background 0.14s ease;
}

.kv-del-btn:hover {
  color: #fca5a5;
  background: rgba(248, 113, 113, 0.14);
}

.kv-empty {
  padding: 12px 10px;
  border-radius: 6px;
  background: rgba(10, 18, 36, 0.55);
  border: 1px dashed rgba(38, 63, 102, 0.85);
  font-size: 12px;
  color: var(--text-muted);
  text-align: center;
  line-height: 1.55;
}

.kv-add-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  width: 100%;
  height: 32px;
  border-radius: 6px;
  border: 1px dashed rgba(104, 159, 255, 0.42);
  background: rgba(22, 93, 255, 0.08);
  color: #93c5fd;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: background 0.14s ease, border-color 0.14s ease, color 0.14s ease;
}

.kv-add-btn:hover {
  background: rgba(22, 93, 255, 0.18);
  border-color: var(--color-secondary);
  color: #ffffff;
}

.req-preview-strip {
  display: flex;
  flex-direction: column;
  gap: 3px;
  padding: 8px 10px;
  border-radius: 6px;
  background: rgba(10, 18, 36, 0.78);
  border: 1px solid rgba(38, 63, 102, 0.7);
}

.req-preview-label {
  font-size: 10.5px;
  color: var(--text-muted);
}

.req-preview-strip code {
  font-size: 11.5px;
  color: #7dd3fc;
  word-break: break-all;
}

/* Cookie 会话与快速导入 */
.req-session-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 9px 10px;
  border-radius: 6px;
  background: rgba(10, 18, 36, 0.65);
  border: 1px solid rgba(38, 63, 102, 0.78);
}

.req-session-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.req-session-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
}

.req-session-desc {
  font-size: 11px;
  color: var(--text-muted);
  line-height: 1.45;
}

.req-cookie-import {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.req-import-row {
  display: flex;
  gap: 6px;
  align-items: center;
}

.req-import-row :deep(.ant-input) {
  min-height: 30px !important;
  font-size: 12px !important;
}

/* 请求体模式切换 */
.req-body-modes {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.req-mode-pill {
  height: 28px;
  padding: 0 10px;
  border-radius: 6px;
  border: 1px solid var(--color-border);
  background: rgba(10, 18, 36, 0.72);
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  transition: border-color 0.14s ease, background 0.14s ease, color 0.14s ease;
}

.req-mode-pill:hover {
  border-color: var(--color-border-strong);
  color: #ffffff;
}

.req-mode-pill.active {
  border-color: var(--color-secondary);
  background: rgba(22, 93, 255, 0.22);
  color: #ffffff;
  font-weight: 600;
}

.req-body-editor {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.req-body-toolbar,
.req-raw-ct-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.req-mini-action {
  border: none;
  background: transparent;
  padding: 2px 6px;
  border-radius: 4px;
  font-size: 11.5px;
  color: var(--color-info);
  cursor: pointer;
}

.req-mini-action:hover {
  background: rgba(22, 93, 255, 0.16);
  color: #ffffff;
}

.req-inline-err {
  font-size: 11.5px;
  color: #fca5a5;
  padding: 6px 8px;
  border-radius: 6px;
  background: rgba(248, 113, 113, 0.1);
  border: 1px solid rgba(248, 113, 113, 0.28);
}
</style>
