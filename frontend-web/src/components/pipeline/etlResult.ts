type NodeResult = {
  nodeId: string
  nodeLabel: string
  operatorKey: string
  status: string
  error?: string
  outRows: number
}

export function etlResult(run: {
  nodes?: NodeResult[]
  success: boolean
  status: string
  errorMessage?: string
  instanceId?: number
}, preview = false) {
  const nodes = run.nodes ?? []
  const failed = nodes.find(n => n.status === 'FAILED' || n.error)
  const action = preview ? '预运行' : '执行'
  if (failed || run.status === 'FAILED' || !run.success) {
    const reason = failed?.error || run.errorMessage || '请查看运行实例与日志'
    return { level: 'error' as const, nodeId: failed?.nodeId,
      text: failed ? `${failed.nodeLabel} 失败，${reason}` : `${action}失败，${reason}` }
  }
  if (run.status === 'RUNNING') {
    return { level: 'info' as const, text: `实例 #${run.instanceId} 运行中，可在运行实例中查看进度` }
  }
  if (run.status !== 'SUCCESS' || !nodes.length || nodes.some(n => n.status !== 'SUCCESS')) {
    return { level: 'warning' as const, text: '尚未确认全部节点成功，请查看节点日志' }
  }
  const total = (suffix: string) => nodes.filter(n => n.operatorKey.endsWith(suffix))
    .reduce((sum, n) => sum + n.outRows, 0).toLocaleString()
  const written = preview ? '未写入目标端' : `写入 ${total('_output')} 行`
  return { level: 'success' as const, text: `${action}完成，读取 ${total('_input')} 行，${written}` }
}
