<template>
  <div class="detailbody">
    <h2>{{ value.panel ? '任务与上下文' : value.file?.name || (value.tool ? title(value.tool) : '产物详情') }}</h2>
    <template v-if="value.panel">
      <h3>任务计划</h3>
      <template v-if="s.activePlan">
        <b>{{ s.activePlan.goal }}</b>
        <p v-for="step in s.activePlan.steps" :key="step.id">
          {{ step.intent?.title || step.stepKey }} · {{ step.state }} <small>{{ step.instanceRef }}</small>
        </p>
        <a-button @click="refresh">刷新</a-button>
        <a-button v-if="s.runState === 'running'" @click="stopV2Run">停止生成</a-button>
        <a-button v-else-if="!['succeeded', 'cancelled'].includes(s.activePlan.state)" @click="resume"
          >继续执行</a-button
        >
      </template>
      <p v-else>当前会话暂无多步骤计划</p>
      <h3>当前上下文</h3>
      <label
        ><input type="checkbox" v-model="s.pageEnabled" /> 关联页面 · {{ page?.targetRef || '当前页面' }}</label
      >
      <p v-for="(r, i) in s.refs" :key="r.kind + ':' + (r.parentId || '') + ':' + r.id">
        {{ r.label }} <button @click="s.refs.splice(i, 1)">移除</button>
      </p>
      <p v-for="a in s.draftFiles" :key="a.fileRef">{{ a.name || a.resourceRef }}</p>
      <button class="subtle" @click="emit('refs')">＋ 引用资源</button>
      <h3>前往业务页面</h3>
      <button class="suggest" v-for="(path, label) in pages" :key="label" @click="go(path)">
        {{ label }} <ArrowRightOutlined />
      </button>
      <h3>本次会话的产物</h3>
      <button v-for="(a, i) in outputs" :key="i" class="suggest" @click="emit('inspect', a)">
        {{ title(a.tool) }}<RightOutlined />
      </button>
      <p v-if="!outputs.length">暂无可预览的业务结果</p>
    </template>
    <template v-else>
      <small v-if="value.tool">{{ value.tool }} · {{ value.status }}</small>
      <p v-if="value.operationId">操作回执 {{ value.operationId }}</p>
      <p v-if="value.receipt">{{ value.receipt.target }} {{ value.receipt.instanceRef }}</p>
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
                    <button v-if="row.id" @click="go('/datasources?id=' + encodeURIComponent(row.id))">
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
        <p v-if="!data && !value.file && !code">{{ value.summary || '当前没有更多详情' }}</p>
        <button v-if="destination" class="suggest" @click="go(destination)">
          打开业务页面 <ArrowRightOutlined />
        </button>
      </template>
      <a-button v-if="!legacySummary && data != null && data !== ''" @click="saveJson">导出结果 JSON</a-button>
    </template>
  </div>
</template>
<script setup lang="ts">
import { ref, computed, onUnmounted } from 'vue'
import { useRouter } from 'vue-router'
import {
  ArrowRightOutlined,
  RightOutlined,
} from '@ant-design/icons-vue'
import { aiV2State as s, selectV2Conversation, stopV2Run } from '../../stores/aiV2Store'
import { openAiSidebar } from '../../stores/aiAssistant'
import { getActivePageDescriptor } from '../PageRegistry'
import { getPlan, continuePlan } from '../../api/aiV2'
import FlowPreview from './FlowPreview.vue'
import { clean, title, download, copy, asTable, steps } from './helpers'
const props = defineProps<{ value: any }>()
const emit = defineEmits(['close', 'fill', 'refs', 'inspect'])
const router = useRouter(),
  page = getActivePageDescriptor()
const pages = {
  数据源: '/datasources',
  文件管理: '/files',
  采集与整编: '/pipelines',
  数据质量: '/quality',
  数据服务: '/service-dev',
  数据产品: '/portal',
}
async function go(path: string) {
  emit('close')
  await router.push(path)
  await openAiSidebar()
}
const outputs = computed(() =>
  s.messages
    .flatMap((m) => steps(m.turn))
    .filter((a) => a.tool === 'artifact' || a.operationId || (a.tool.startsWith('omni_platform_') && a.data && !a.data.summary)),
)
async function refresh() {
  const id = s.activePlan?.id
  if (id) {
    const p = await getPlan(id)
    if (s.activePlan?.id === id) s.activePlan = p
  }
}
async function resume() {
  const p = s.activePlan!,
    id = s.activeId
  await continuePlan(p.id, {
    conversationId: id,
    revision: p.revision,
    page: s.pageEnabled ? getActivePageDescriptor() : undefined,
  })
  if (s.activeId === id) await selectV2Conversation(id)
}
const data = props.value.data
const nativeTool = props.value.tool && props.value.tool !== 'artifact' && !props.value.tool.startsWith('omni_platform_')
const legacySummary = data?.summary && Object.keys(data).length === 1 &&
  ['工具已返回结果', '工具未能完成，请检查参数与权限'].includes(data.summary)
const isSource = /datasource|source_list/.test(props.value.tool || '')
const destination = isSource
  ? '/datasources'
  : (
      {
        source: '/datasources',
        etl: '/pipelines',
        quality: '/quality',
        service: '/service-dev',
        file: '/files',
        query: '/portal',
        ops: '/pipelines',
      } as any
    )[props.value.tool?.replace(/^omni_platform_/, '').split('_')[0]]
function display(v: any) {
  return typeof v === 'object' ? formatJson(v) : clean(v)
}
function formatJson(v: unknown) {
  return JSON.stringify(v, (_, item) => typeof item === 'string' ? clean(item) : item, 2)
}
function saveJson() {
  download(new Blob([formatJson(data)], { type: 'application/json' }), '治理结果.json')
}
const source = ref(props.value.code || data?.sql || data?.script || ''),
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
async function load() {
  const a = props.value.file
  const id = /^file:(\d+)$/.exec(a.resourceRef || '')?.[1]
  if (!id) {
    fileStatus.value = '历史记录没有保留可访问的文件引用'
    return
  }
  const token = localStorage.getItem('dc_token')
  const res = await fetch('/api/files/' + id + '/download', {
    headers: token ? { Authorization: 'Bearer ' + token } : {},
  })
  if (!res.ok) throw Error()
  const blob = await res.blob()
  filename.value =
    a.name ||
    decodeURIComponent(
      res.headers.get('content-disposition')?.match(/filename\*=UTF-8''([^;]+)/i)?.[1] || '文件-' + id,
    )
  fileBlob.value = blob
  fileStatus.value = filename.value
  if (blob.size > 20 * 1024 * 1024) return
  const ext = filename.value.split('.').pop()?.toLowerCase()
  if (['png', 'jpg', 'jpeg', 'gif', 'webp', 'pdf'].includes(ext!)) {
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
    fileStatus.value += ' · 首个工作表，最多预览 200 行'
  } else if (['json', 'geojson', 'py', 'sql', 'txt', 'md', 'xml', 'yaml', 'yml', 'log'].includes(ext!)) {
    source.value = await blob.slice(0, 200000).text()
    code.value = true
    if (blob.size > 200000) fileStatus.value += ' · 仅预览前 200 KB'
  } else fileStatus.value += ' · 暂不支持内嵌预览'
}
if (props.value.file) load().catch(() => (fileStatus.value = '无法预览此文件，请检查文件格式和访问权限'))
onUnmounted(() => URL.revokeObjectURL(url.value))
</script>
