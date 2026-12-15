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
