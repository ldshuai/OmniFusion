import type { MessageItem, PlanDetail, ResourceRef } from '../../api/aiV2'

export const resourceTypes = {
  datasource: '数据源',
  table: '数据表',
  etl_pipeline: 'ETL 流程',
  quality_plan: '质量方案',
}

const states: Record<string, string> = {
  planned: '待执行',
  pending: '待执行',
  accepted: '已提交',
  running: '执行中',
  succeeded: '已完成',
  done: '已完成',
  completed: '已完成',
  ok: '已完成',
  success: '已完成',
  failed: '执行失败',
  cancelled: '已取消',
  canceled: '已取消',
  unknown: '结果待确认',
  invalid: '参数无效',
  denied: '无权执行',
  stale: '已失效',
}
export const stateText = (state: string) =>
  Object.prototype.hasOwnProperty.call(states, state) ? states[state] : '状态待更新'
export const succeeded = (state: string) => ['succeeded', 'completed', 'done'].includes(state)
export const completedSteps = (plan: PlanDetail) => plan.steps.filter((step) => succeeded(step.state)).length

export const resourceKey = (r: ResourceRef) => JSON.stringify([r.kind, r.parentId || '', r.id])
export function legacySummary(data: any) {
  return (
    !!data &&
    Object.keys(data).length === 1 &&
    ['工具已返回结果', '工具未能完成，请检查参数与权限'].includes(data.summary)
  )
}

type Item = Record<string, any>
const entityTools: Record<string, string> = {
  etl_create_pipeline: 'etl_pipeline',
  quality_create_plan: 'quality_plan',
  quality_create_rule: 'quality_rule',
  quality_create_model: 'quality_model',
  quality_create_alert_channel: 'quality_channel',
  form_create_template: 'form_template',
  form_create_task: 'form_task',
  service_create_api: 'service_api',
  service_create_app: 'service_app',
  service_create_resource: 'service_resource',
  service_create_alert_rule: 'service_rule',
  portal_create_product: 'portal_product',
  portal_create_tag: 'portal_tag',
  portal_create_push_job: 'portal_push',
  datasource_create: 'datasource',
  realtime_create: 'realtime',
  spider_create: 'spider',
}
const productTypes: Record<string, string> = {
  ...resourceTypes,
  gis: 'GIS 成果',
  sql: 'SQL 分析成果',
  realtime: '实时流程',
  spider: '采集流程',
  report: '质量报告',
  quality_errors: '质量错误清单',
  quality_rule: '质量规则',
  quality_model: '质量模型',
  quality_channel: '质量告警渠道',
  form_template: '填报模板',
  form_task: '填报任务',
  service_api: '数据服务',
  service_app: '服务应用',
  service_resource: '服务资源',
  service_rule: '服务告警规则',
  portal_product: '数据产品',
  portal_tag: '产品标签',
  portal_push: '推送任务',
  service_export: '调用日志导出',
  product_export: '数据产品导出',
  attachment: '生成文件',
  script: '脚本',
}

export function filePath(item: Item) {
  const platformId = /^file:(\d+)$/.exec(item.resourceRef || '')?.[1]
  if (platformId) return '/api/files/' + platformId + '/download'
  // Only known same-origin read endpoints may receive the session token.
  const path = item.downloadUrl
  if (typeof path !== 'string') return
  // The tool's historical URLs differ from FormController and QualityController.
  const quality = /^\/api\/quality\/reports\/(\d+)\/errors\/export$/.exec(path)
  if (quality) return '/api/quality/errors/export?reportId=' + quality[1]
  const form = /^\/api\/form\/templates\/(\d+)\/export\/(excel|html)$/.exec(path)
  if (form) return '/api/form/templates/' + form[1] + '/export-' + form[2]
  if (/^\/api\/(?:files\/\d+\/download|form\/templates\/\d+\/export-(?:excel|html)|form\/import-jobs\/\d+\/errors\/export|quality\/errors\/export\?reportId=\d+|service\/exports\/\d+\/download)$/.test(path))
    return path
}
export function generated(item: Item) {
  return !!(item.artifactId && (item.kind === 'gis' || item.kind === 'sql'))
}
export function fileDetail(item: Item) {
  if (generated(item) || filePath(item) || item.kind === 'attachment') return { file: item }
  return { data: item, code: item.code || item.sql || item.script }
}
export function productType(item: Item) {
  if (Object.prototype.hasOwnProperty.call(productTypes, item.kind)) return productTypes[item.kind]
  return item.sql ? 'SQL 脚本' : item.script ? '脚本' : filePath(item) ? '生成文件' : '会话产物'
}

export function businessTarget(item: Item) {
  const report = item.reportId || (item.kind === 'report' && item.id)
  if (/^[1-9]\d*$/.test(report)) return { label: '查看报告', path: '/quality?reportId=' + report }
  const mode = item.kind === 'etl_pipeline' ? 'etl' : item.kind
  if (['etl', 'spider', 'realtime'].includes(mode) && /^[1-9]\d*$/.test(item.id)) {
    return { label: '打开画布', path: '/pipelines/' + mode + '/' + item.id }
  }
}
export function instanceId(ref?: string) {
  const id = Number(/^task:([1-9]\d*)$/.exec(ref || '')?.[1])
  return Number.isSafeInteger(id) ? id : undefined
}

// A file event can carry a resourceRef and a later message only its artifactId.
// Index every confirmed alias; never use a file name as identity.
function collection() {
  const aliases = new Map<string, string>()
  const entries = new Map<string, Item>()
  function add(raw: Item, message: MessageItem, source: string) {
    const kind = raw.kind || raw.resourceType
    const version = raw.version ?? raw.revision ?? ''
    const ids = [
      raw.artifactId && 'artifact:' + raw.artifactId,
      raw.resourceRef && 'resource:' + raw.resourceRef,
      raw.fileRef && 'file:' + raw.fileRef,
      kind && kind !== 'attachment' && raw.id && 'entity:' + kind + ':' + raw.id,
    ]
      .filter(Boolean)
      .map((id) => JSON.stringify([id, version]))
    const matches = ids.map((id) => aliases.get(id)).filter((id): id is string => !!id)
    const key = matches[0] || message.id + ':' + source
    let merged: Item = {}
    for (const match of new Set(matches)) {
      merged = { ...merged, ...entries.get(match) }
      entries.delete(match)
      if (match !== key) for (const [id, target] of aliases) if (target === match) aliases.set(id, key)
    }
    for (const alias of ids) aliases.set(alias, key)
    for (const [name, value] of Object.entries(raw)) {
      if (value != null && value !== '') merged[name] = value
    }
    merged.kind = kind || merged.kind
    merged.name = raw.name || raw.fileName || raw.entityName || raw.title || raw.planName || merged.name
    entries.set(key, {
      ...merged,
      key,
      ordinal: message.ordinal,
      time: raw.createdAt || message.createdAt || merged.time,
    })
  }
  return { add, newest: () => Array.from(entries.values()).reverse() }
}

export function productFromTool(tool: string, data: Item) {
  if (!data || legacySummary(data) || typeof data !== 'object' || Array.isArray(data)) return
  const entity = Object.prototype.hasOwnProperty.call(entityTools, tool) && entityTools[tool]
  if (entity && (data.id || data.pipelineId || data.planId)) {
    return { ...data, kind: entity, id: data.id ?? data.pipelineId ?? data.planId }
  }
  if (tool === 'quality_export_errors' && data.reportId && filePath(data)) {
    return { ...data, kind: 'quality_errors' }
  }
  if (tool === 'quality_run_plan' && data.reportId) {
    return { ...data, kind: 'report', id: data.reportId }
  }
  // These tools omit the original filters. Replaying their URLs could fetch a different dataset.
  if (tool === 'service_export_call_logs' && data.downloadUrl && data.sizeBytes != null)
    return { ...data, kind: 'service_export' }
  if (tool === 'portal_download_product' && data.productId && data.fileName && data.downloadUrl)
    return { ...data, kind: 'product_export' }
  if (
    /(^|_)(export|publish|download|generate|save|create|upload)(_|$)/.test(tool) &&
    (filePath(data) || generated(data) || data.sql || data.script || data.artifactId)
  )
    return data
}

export function panelData(messages: (MessageItem & { pending?: boolean })[]) {
  const refs = new Map<string, ResourceRef>()
  const files = collection(),
    products = collection()
  const operations = new Map<string, Item>()
  for (const m of [...messages].sort((a, b) => a.ordinal - b.ordinal)) {
    if (m.pending) continue
    for (const [i, artifact] of (m.artifacts || []).entries()) {
      if (!artifact) continue
      if (m.role === 'user') {
        if (artifact.kind === 'resource_ref') {
          if (!Object.prototype.hasOwnProperty.call(resourceTypes, artifact.resourceType) || !artifact.id) continue
          const ref: ResourceRef = {
            kind: artifact.resourceType,
            id: String(artifact.id),
            label: artifact.label || resourceTypes[artifact.resourceType],
            parentId: artifact.parentId ? String(artifact.parentId) : undefined,
            stale: artifact.stale,
          }
          if (!artifact.label) ref.label = refs.get(resourceKey(ref))?.label || ref.label
          refs.delete(resourceKey(ref))
          refs.set(resourceKey(ref), ref)
        } else if (artifact.fileRef || artifact.resourceRef || artifact.kind === 'attachment' || artifact.name) {
          files.add({ ...artifact, kind: 'attachment' }, m, 'file' + i)
        }
      } else if (m.role === 'assistant' && artifact.kind !== 'resource_ref' && !legacySummary(artifact)) {
        products.add(artifact, m, 'artifact' + i)
      }
    }
    // Events attach to the original user message. The persisted operation owns the latest state.
    const receipts = new Map<string, Item>()
    for (const op of m.turn?.operations || []) if (op.id) receipts.set(op.id, op)
    const addOperation = (id: string, op: Item | undefined, result?: Item) => {
      const data = legacySummary(result?.data) ? undefined : result?.data
      const prev = operations.get(id)
      const tool = op?.tool || result?.tool || prev?.tool || 'tool'
      const key = String(tool).replace(/^omni_platform_/, '')
      const status = op?.state || result?.status || prev?.status || 'ok'
      const target = data && ['ok', 'success', 'succeeded', 'done', 'completed'].includes(status) && productFromTool(key, data)
      const destination = target && businessTarget(target)
      operations.delete(id)
      operations.set(id, {
        ...prev,
        operationId: id,
        tool,
        receipt: op || prev?.receipt,
        status,
        data: data ?? prev?.data,
        ordinal: m.ordinal,
        time: op?.createdAt || m.createdAt,
        destination: destination || prev?.destination,
        instance: instanceId(op?.instanceRef) || instanceId(data?.instanceRef) || prev?.instance,
      })
    }
    // Receipts are ordered by creation. Insert missing tool events before the next matching receipt.
    const receiptOrder = [...receipts.keys()]
    let cursor = 0
    const positions = new Map(receiptOrder.map((id, i) => [id, i]))
    function insertMissing(end: number) {
      while (cursor < end) {
        const id = receiptOrder[cursor++]
        addOperation(id, receipts.get(id))
      }
    }
    for (const [i, e] of (m.turn?.events || []).entries()) {
      const result = e.data
      if (!result) continue
      if (e.kind === 'artifact' && !legacySummary(result)) products.add(result, m, 'event' + i)
      if (e.kind !== 'tool.result') continue
      const tool = String(result.tool || '').replace(/^omni_platform_/, '')
      const id = result.operationId || result.receipt?.id || result.receipt?.operationId
      const receipt = receipts.get(id) || result.receipt
      if (id) {
        const index = positions.get(id)
        if (index != null && index >= cursor) {
          insertMissing(index)
          cursor++
        }
        addOperation(id, receipt, result)
      }
      if (['ok', 'success', 'succeeded', 'done', 'completed'].includes(receipt?.state || result.status || 'ok')) {
        if (['sql_publish_outputs', 'sandbox_publish_outputs'].includes(tool) && Array.isArray(result.data?.artifacts)) {
          for (const [j, artifact] of result.data.artifacts.entries()) {
            if (artifact && generated(artifact)) products.add(artifact, m, 'published' + i + ':' + j)
          }
        }
        const item = productFromTool(tool, result.data)
        if (item) products.add(item, m, 'tool' + i)
      }
    }
    insertMissing(receiptOrder.length)
  }
  return {
    resources: Array.from(refs.values()).reverse(),
    files: files.newest(),
    products: products.newest(),
    operations: Array.from(operations.values()).reverse(),
  }
}
