<template>
  <div class="detailbody" lang="zh-Hans" tabindex="-1">
    <SessionOverview v-if="value.panel" @inspect="emit('inspect', $event)" @go="go" @instance="openInstance" />
    <template v-else>
      <header class="detail-heading">
        <button @click="emit('inspect', { panel: true })"><ArrowLeftOutlined /> 返回总览</button>
        <h2>{{ value.name || value.file?.name || value.data?.name || (value.tool ? title(value.tool) : '产物详情') }}</h2>
      </header>
      <small v-if="value.status">{{ stateText(value.status) }}</small>
      <template v-if="value.operationId">
        <h3>{{ data && !legacySummary ? '操作回执' : '操作摘要' }}</h3>
        <p>操作编号 {{ value.operationId }}</p>
        <p v-if="value.receipt?.target">目标 {{ clean(value.receipt.target) }}</p>
        <button v-if="instance" class="subtle" @click="openInstance(instance)">查看实例</button>
        <small v-if="!data || legacySummary">仅保留操作摘要，暂无完整回执。</small>
      </template>
      <p v-if="['service_export', 'product_export'].includes(data?.kind)">记录中缺少原始筛选条件，请在业务页面按原条件重新导出。</p>
      <p v-if="value.resource" role="status">{{ resourceStatus }}</p>
      <p v-if="value.status === 'running'">工具执行中…</p>
      <p v-else-if="legacySummary">{{ data.summary }}。这条历史记录未保存工具返回的原文。</p>
      <template v-else-if="nativeTool">
        <pre v-if="data != null && data !== ''">{{ display(data) }}</pre>
        <p v-else>工具未返回内容。</p>
      </template>
      <template v-else>
        <template v-if="value.file"
          ><p>{{ fileStatus }}</p>
          <img v-if="preview === 'image'" :src="url" alt="图片预览" style="max-width: 100%" />
          <iframe
            v-if="preview === 'pdf'"
            :src="url"
            title="PDF 预览"
            style="width: 100%; height: 60vh; border: none"
          />
          <a-button v-if="fileBlob" @click="download(fileBlob, filename)">下载文件</a-button>
        </template>
        <template v-if="isSqlResult">
          <SqlResultVisualizer :result="data" :compact="false" allow-fill @fill="emit('fill', $event)" />
        </template>
        <template v-else>
          <template v-if="code">
            <textarea class="codeedit" v-model="source" aria-label="代码编辑器" spellcheck="false" />
            <a-button @click="copy(source)">复制</a-button>
            <a-button @click="emit('fill', source)">填入输入框</a-button>
          </template>
          <FlowPreview v-if="Array.isArray(data?.nodes) && data.nodes.length && Array.isArray(data.edges)" :nodes="data.nodes" :edges="data.edges" />
          <template v-if="data?.categories">
            <h3>{{ data.categoryCount }} 个类别 · {{ data.totalCount }} 个算子</h3>
            <details v-for="cat in data.categories" :key="cat.category">
              <summary>{{ cat.label }} · {{ cat.count }}</summary>
              <p v-for="op in cat.operators" :key="op.key">
                {{ op.name }} <small>{{ op.key }} · {{ op.engines?.join(' / ') }}</small>
              </p>
            </details>
          </template>
          <template v-else-if="rows.length">
            <div class="scrolltable">
              <table>
                <thead>
                  <tr>
                    <th v-if="isSource">定位</th>
                    <th v-for="col in columns" :key="col">{{ col }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(row, i) in rows.slice(0, 200)" :key="i">
                    <td v-if="isSource">
                      <button v-if="row.id" @click="emit('inspect', { name: row.name, resource: { kind: 'datasource', id: row.id } })">
                        打开
                      </button>
                    </td>
                    <td v-for="col in columns" :key="col">{{ display(row[col]) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <small v-if="rows.length > 200">已预览前 200 行</small>
          </template>
          <template v-if="data?.nodes?.length">
            <h3>流程连接</h3>
            <p v-for="(edge, i) in data.edges" :key="i">
              {{ edge.source || edge.from }} → {{ edge.target || edge.to }}
            </p>
          </template>
          <div v-for="[label, pct] in metrics" :key="label">
            <p>{{ label }} · {{ pct }}%</p>
            <progress :value="Number(pct)" max="100" />
          </div>
          <pre v-if="!rows.length && !data?.categories && !code && data">{{ display(data) }}</pre>
        </template>
        <p v-if="!data && !value.file && !value.resource && !value.operationId && !code">{{ value.summary || '当前没有更多详情' }}</p>
        <button v-if="destination" class="suggest" @click="go(destination.path)">
          {{ destination.label }} <ArrowRightOutlined />
        </button>
      </template>
      <a-button v-if="(!legacySummary && data != null && data !== '') || value.receipt" @click="saveJson">导出结果 JSON</a-button>
    </template>
  </div>
</template>
<script setup lang="ts">
import { ref, computed, nextTick, onUnmounted } from 'vue'
import { useRouter } from 'vue-router'
import { ArrowRightOutlined, ArrowLeftOutlined } from '@ant-design/icons-vue'
import { message } from 'ant-design-vue'
import { aiV2State as s } from '../../stores/aiV2Store'
import { openAiSidebar } from '../../stores/aiAssistant'
import { fetchGisArtifact, type ResourceRef } from '../../api/aiV2'
import http from '../../api/http'
import FlowPreview from './FlowPreview.vue'
import SessionOverview from './SessionOverview.vue'
import SqlResultVisualizer from '../../components/SqlResultVisualizer.vue'
import { clean, title, download, copy, asTable } from './helpers'
import { businessTarget, filePath, generated, instanceId, legacySummary as isLegacy, productFromTool, stateText } from './panelData'

const props = defineProps<{ value: any }>()
const emit = defineEmits(['close', 'fill', 'inspect'])
const router = useRouter()
async function go(path: string) {
  const sameQualityPage = router.currentRoute.value.path === '/quality'
  try {
    await router.push(path)
  } catch {
    message.warning('暂时无法打开该页面')
    return false
  }
  if (router.currentRoute.value.fullPath !== path) return false
  emit('close')
  await nextTick()
  const report = /^\/quality\?reportId=(\d+)$/.exec(path)
  if (sameQualityPage && report) window.dispatchEvent(new CustomEvent('omni:ai-open-quality-report', {
    detail: { reportId: Number(report[1]) },
  }))
  await openAiSidebar()
  return true
}
async function openInstance(id: number) {
  if (!await go('/pipelines')) return
  const detail = { instanceId: id, handled: false }
  window.dispatchEvent(new CustomEvent('omni:ai-open-instance-logs', { detail }))
  if (!detail.handled) message.warning('暂时无法打开该实例')
}
const data = props.value.data
const instance = props.value.instance || instanceId(props.value.receipt?.instanceRef) || instanceId(data?.instanceRef)
const nativeTool = !props.value.operationId && props.value.tool && props.value.tool !== 'artifact' && !props.value.tool.startsWith('omni_platform_')
const legacySummary = isLegacy(data)
const isSource = /datasource|source_list/.test(props.value.tool || '')
const product = productFromTool(String(props.value.tool || '').replace(/^omni_platform_/, ''), data)
const destination = props.value.operationId && !['ok', 'succeeded', 'success', 'done', 'completed'].includes(props.value.status)
  ? undefined
  : props.value.destination || (data && businessTarget(product || data))
function display(v: any) {
  return typeof v === 'object' ? formatJson(v) : clean(v)
}
function formatJson(v: unknown) {
  return JSON.stringify(v, (_, item) => typeof item === 'string' ? clean(item) : item, 2)
}
function saveJson() {
  download(new Blob([formatJson(props.value.receipt ? { receipt: props.value.receipt, data } : data)], { type: 'application/json' }), '治理结果.json')
}
const isSqlResult = computed(
  () => Boolean(data && typeof data === 'object' && !Array.isArray(data) && (data.executedSql || data.snapshotId) && Array.isArray(data.rows)),
)
const source = ref(props.value.code || data?.executedSql || data?.sql || data?.script || ''),
  code = ref(!!source.value)
const rows = ref<any[]>(asTable(data).map((v) => (v && typeof v === 'object' ? v : { 值: v })))
const columns = computed(() => [...new Set(rows.value.slice(0, 200).flatMap((r) => Object.keys(r)))])
const metrics = Object.entries(typeof data === 'object' && data ? data : {})
  .filter(([k, v]) => /率|rate|percent/i.test(k) && typeof v === 'number' && v >= 0 && v <= 100)
  .map(([k, v]) => [k, Number(v) <= 1 ? Number(v) * 100 : Number(v)])
const preview = ref(''),
  url = ref(''),
  fileStatus = ref('读取文件…'),
  filename = ref(''),
  fileBlob = ref<Blob>()
const lifecycle = new AbortController()
const resourceStatus = ref('正在读取资源')
async function loadResource(resource: ResourceRef) {
  if (resource.kind === 'etl_pipeline') throw Error()
  const id = resource.kind === 'table' ? resource.parentId : resource.id
  if (!/^[1-9]\d*$/.test(String(id))) throw Error()
  if (resource.kind === 'table') {
    if (['.', '..'].includes(resource.id)) throw Error()
    const table = encodeURIComponent(resource.id)
    const schema: any = await http.get('/datasources/' + id + '/tables/' + table + '/schema', { signal: lifecycle.signal })
    rows.value = asTable(schema)
  } else {
    const source = resource.kind === 'datasource'
    const result = await http.get(source ? '/datasources' : '/quality/plans', { signal: lifecycle.signal })
    const item = asTable(result).find((r: any) => String(r.id) === String(id))
    if (!item) throw Error()
    rows.value = [source
      ? { 名称: item.name || item.dsName, 类型: item.dsType || item.ds_type, 数据库: item.databaseName || item.database_name }
      : { 方案名称: item.name || item.planName, 目标表: item.tableName || item.targetTable, 说明: item.description }]
  }
  resourceStatus.value = rows.value.length ? (resource.kind === 'table' ? '数据表结构' : '') : '暂无可用信息'
}

function accessError(status?: number) {
  if (status === 403) return '无权访问此文件'
  if (status === 404) return '文件不存在或已删除'
  if (status === 410) return '文件已过期'
  return '暂时无法访问此文件'
}
async function load() {
  const a = props.value.file
  const path = filePath(a)
  let blob: Blob
  filename.value = a.name || a.fileName || ''
  if (generated(a)) {
    blob = await fetchGisArtifact(s.activeId, a)
  } else if (path) {
    const token = localStorage.getItem('dc_token')
    const res = await fetch(path, {
      headers: token ? { Authorization: 'Bearer ' + token } : {},
      signal: lifecycle.signal,
    })
    if (!res.ok) {
      fileStatus.value = accessError(res.status)
      return
    }
    blob = await res.blob()
    if (!filename.value) {
      const disposition = res.headers.get('content-disposition') || ''
      const encoded = disposition.match(/filename\*=UTF-8''([^;]+)/i)?.[1]
      filename.value = disposition.match(/filename="?([^";]+)/i)?.[1] || '会话文件'
      if (encoded) {
        try { filename.value = decodeURIComponent(encoded) } catch { /* Keep the fallback filename. */ }
      }
    }
  } else {
    fileStatus.value = '缺少可访问的文件引用'
    return
  }
  if (lifecycle.signal.aborted) return
  fileBlob.value = blob
  fileStatus.value = filename.value
  if (blob.size > 20 * 1024 * 1024) {
    fileStatus.value += ' · 文件超过 20 MB，请下载查看'
    return
  }
  const ext = filename.value.split('.').pop()?.toLowerCase()
  if (['png', 'jpg', 'jpeg', 'gif', 'webp', 'svg', 'pdf'].includes(ext!)) {
    preview.value = ext === 'pdf' ? 'pdf' : 'image'
    url.value = URL.createObjectURL(blob.slice(0, blob.size, ext === 'pdf' ? 'application/pdf' : blob.type))
  } else if (ext === 'xlsx' || ext === 'csv') {
    const [head, ...rest] =
      ext === 'xlsx'
        ? await (await import('read-excel-file')).default(blob)
        : ((await import('papaparse')).default.parse(await blob.text(), { preview: 201, skipEmptyLines: true })
            .data as any[][])
    rows.value = rest
      .slice(0, 200)
      .map((row) => Object.fromEntries(head.map((k: any, i: number) => [String(k), row[i]])))
    fileStatus.value += ext === 'xlsx' ? ' · 首个工作表，最多预览 200 行' : ' · 最多预览 200 行'
  } else if (['json', 'geojson', 'py', 'sql', 'txt', 'md', 'xml', 'yaml', 'yml', 'log'].includes(ext!)) {
    source.value = await blob.slice(0, 200000).text()
    code.value = true
    if (blob.size > 200000) fileStatus.value += ' · 仅预览前 200 KB'
  } else fileStatus.value += ' · 暂不支持内嵌预览'
}
if (props.value.file) load().catch((error) => {
  fileStatus.value = fileBlob.value ? '无法预览此文件，请下载查看' : accessError(error?.status)
})
if (props.value.resource) loadResource(props.value.resource).catch(() => (resourceStatus.value = '暂时无法访问此资源'))
onUnmounted(() => {
  lifecycle.abort()
  if (url.value) URL.revokeObjectURL(url.value)
})
</script>
