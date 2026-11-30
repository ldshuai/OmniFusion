// Built-in catalogue examples remain available to other modules and API clients.
const orderProductNames = new Set(['订单开放查询 API 产品', '订单数据一键打包下载', '订单数据流推送产品'])
export const orderSampleServiceCode = 'orders_query'

export function visibleProduct(row: { name?: string; product_name?: string; product_code?: string }) {
  return Boolean(row.product_code) || !orderProductNames.has(row.product_name ?? row.name ?? '')
}

export function visibleTag(tag: { dimension: string; name: string }) {
  return !(tag.dimension === 'DOMAIN' && tag.name === '订单交易')
}

export function visibleLineageNode(node: { type: string; label: string; subtitle: string }) {
  switch (node.type) {
    case 'PRODUCT': return !orderProductNames.has(node.label)
    case 'RESOURCE': return node.subtitle !== 'demo_orders' || node.label !== '示例订单业务表'
    case 'API': return node.subtitle !== '/open-api/' + orderSampleServiceCode
    case 'TABLE': return node.label !== 'demo_orders'
    case 'ETL': return node.label !== '订单清洗脱敏与地区汇总（示例）'
    default: return true
  }
}

export function catalogTime(value?: string) {
  if (!value) return '—'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN', { hour12: false })
}

export function countProductsByTag(products: { tags?: { id: number }[] }[]) {
  const counts = new Map<number, number>()
  for (const product of products) {
    for (const tag of product.tags || []) counts.set(tag.id, (counts.get(tag.id) || 0) + 1)
  }
  return counts
}
