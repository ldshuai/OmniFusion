import { fileDetail } from './panelData'
export { completedSteps } from './panelData'
import { aiV2State as s } from '../../stores/aiV2Store'
import { message } from 'ant-design-vue'
export const domains: Record<string, string> = {
  etl: '离线 ETL',
  query: '数据查询',
  quality: '数据质量',
  ops: '任务运维',
  service: '数据服务',
  file: '文件管理',
  form: '填报',
  source: '数据源',
  collection: '数据采集',
  realtime: '实时整编',
  lineage: '血缘分析',
  coordination: '任务协调',
  page: '页面联动',
}
export const examples: Record<string, string[]> = {
  etl: [
    '当前离线 ETL 有哪些可用算子？按类别列出。',
    '设计一个按站号和时间去重的流程，先生成草稿。',
    '哪些算子支持 Flink？',
    '如何配置增量同步？',
  ],
  query: ['列出已登记的数据源及类型。', '可访问的数据产品有哪些？', '如何查看一张表的字段结构？'],
  quality: ['如何检查字段完整性？', '列出已有的数据质量规则。', '如何对比质量报告？'],
  ops: ['最近有哪些失败的任务实例？', '如何定位失败节点？', '列出正在运行的任务。'],
  service: ['列出已发布的数据服务。', '如何生成接口文档？', '如何查看服务调用情况？'],
}
export function clean(v: any) {
  return String(v ?? '')
    .replace(/Bearer\s+\S+|(?:password|secret|token|api[_-]?key|密码)["']?\s*[:=]\s*["']?[^\s,}]+/gi, '[已隐藏]')
    .replace(/https?:\/\/[^\s"']+\/(?:mcp|internal)\S*/g, '[内部接口]')
}
export function title(t: string) {
  const key = String(t || '').replace(/^omni_platform_/, '')
  return (
    (
      {
        tool_search: '查找可用工具',
        read_file: '读取技能说明',
        ls: '查看文件目录',
        artifact: '会话产物',
        etl_list_operators: '查询离线 ETL 算子目录',
        etl_create_pipeline: '创建 ETL 流程',
        etl_run_pipeline: '运行 ETL 流程',
        quality_create_plan: '创建质量方案',
        quality_run_plan: '执行质量检查',
        quality_export_errors: '导出质量错误清单',
        form_export_excel: '导出 Excel 模板',
        form_export_html: '导出离线填报模板',
        sql_publish_outputs: '发布 SQL 分析成果',
        sandbox_publish_outputs: '发布 GIS 成果',
        realtime_create: '创建实时流程',
        spider_create: '创建采集流程',
        datasource_create: '创建数据源',
      } as any
    )[key] ||
    s.tools.find((x) => x.name === key)?.description.split(/[。；]/)[0] ||
    '调用业务工具'
  )
}
export async function copy(text: string) {
  try {
    await navigator.clipboard.writeText(text)
    message.success('已复制')
  } catch {
    message.warning('浏览器未允许复制，请手动选择文本')
  }
}
export function steps(turn: any) {
  const list: any[] = []
  for (const event of turn?.events || []) {
    if (!event.data) continue
    if (event.kind === 'artifact') {
      const a = event.data
      list.push({ tool: 'artifact', status: 'ok', ...fileDetail(a) })
      continue
    }
    const d = event.data,
      tool = d.tool || 'tool'
    if (event.kind === 'tool.started') list.push({ tool, status: 'running' })
    if (event.kind === 'tool.result') {
      const step = list.find((x) => x.tool === tool && x.status === 'running') || { tool }
      if (!list.includes(step)) list.push(step)
      Object.assign(step, {
        status: d.receipt?.state || d.status || 'ok',
        data: d.data,
        operationId: d.operationId || d.receipt?.id || d.receipt?.operationId,
        receipt: d.receipt,
      })
    }
  }
  for (const op of turn?.operations || []) {
    const step = list.find((x) => x.operationId === op.id)
    if (step) Object.assign(step, { receipt: op, status: op.state || step.status })
    else
      list.push({
        tool: op.tool,
        status: op.state === 'succeeded' ? 'ok' : op.state,
        operationId: op.id,
        receipt: op,
      })
  }
  return list
}
export function asTable(data: any): any[] {
  if (Array.isArray(data)) return data
  for (const k of [
    'rows',
    'items',
    'records',
    'list',
    'results',
    'columns',
    'steps',
    'nodes',
    'dataSources',
    'tasks',
    'rules',
    'datasets',
  ])
    if (Array.isArray(data?.[k])) return data[k]
  return []
}
export function formatTokens(count: number) {
  const n = Number(count) || 0
  if (n < 10_000) return n.toLocaleString()
  return `${(n / 1000).toFixed(1)}K`
}
export function tokenUsage(turn: any): { inputTokens: number; outputTokens: number; totalTokens: number } | null {
  const u = turn?.tokenUsage
  if (!u || typeof u !== 'object') return null
  const inputTokens = Number(u.inputTokens ?? u.input_tokens ?? 0)
  const outputTokens = Number(u.outputTokens ?? u.output_tokens ?? 0)
  const totalTokens = Number(u.totalTokens ?? u.total_tokens ?? inputTokens + outputTokens)
  if (!inputTokens && !outputTokens && !totalTokens) return null
  return { inputTokens, outputTokens, totalTokens }
}
export function download(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = name
  a.click()
  setTimeout(() => URL.revokeObjectURL(url), 10000)
}
