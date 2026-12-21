// Fixture responses intercept page commands and all workflow saves.
const assert = require('node:assert/strict')
const { chromium } = require('playwright-core')
const base = process.env.TEST_URL || 'http://127.0.0.1:18080'
;(async () => {
  const browser = await chromium.launch({
    executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome',
  })
  try {
    const page = await browser.newPage({ viewport: { width: 1560, height: 920 } })
    page.setDefaultTimeout(10000)
    const errors = []
    page.on('pageerror', (e) => errors.push(e.message))
    const ok = (route, data) => route.fulfill({ json: { code: 0, data } })
    const acks = []
    await page.route('**/api/ai/v2/pages**', (route) => {
      const req = route.request()
      if (req.url().endsWith('/commands')) {
        const events = [11, 12, -1].map(
          (productId) =>
            'event: page.command\ndata: ' +
            JSON.stringify({ commandId: String(productId), action: 'open_dialog', args: { productId } }) +
            '\n\n',
        )
        return route.fulfill({ contentType: 'text/event-stream', body: events.join('') })
      }
      if (req.url().endsWith('/acks')) acks.push(req.postDataJSON())
      return ok(route, { pageRef: 'fixture' })
    })
    await page.route('**/api/service/products/*', (route) => {
      const id = Number(route.request().url().split('/').pop())
      if (!Number.isInteger(id)) return route.fallback()
      if (id === 12) return route.fulfill({ json: { code: 404, message: '产品不存在' } })
      return ok(route, { id, name: '测试产品' + id, services: [], delivery_type: 'FILE' })
    })
    const responses = ['11', '12', '-1'].map((id) =>
      page.waitForResponse((r) => r.url().endsWith('/acks') && r.request().postDataJSON().commandId === id),
    )
    await page.goto(base + '/portal', { waitUntil: 'domcontentloaded' })
    const title = page.locator('.drawer-title-name')
    await title.filter({ hasText: '测试产品11' }).waitFor()
    await Promise.all(responses)
    for (const [commandId, status] of [
      ['11', 'applied'],
      ['12', 'failed'],
      ['-1', 'failed'],
    ])
      assert.ok(
        acks.some((a) => a.commandId === commandId && a.status === status),
        JSON.stringify(acks),
      )
    await page.evaluate(() =>
      window.dispatchEvent(new CustomEvent('omni:ai-open-data-product', { detail: { productId: 13 } })),
    )
    await title.filter({ hasText: '测试产品13' }).waitFor()
    console.log('PASS portal command, failed requests, invalid ID and legacy event')
    await page.unroute('**/api/ai/v2/pages**')
    for (const [mode, path] of [
      ['etl', 'etl/pipelines'],
      ['realtime', 'realtime/jobs'],
      ['spider', 'spider/flows'],
    ]) {
      const url = base + '/api/' + path + '/999999999'
      const nodes = ['a', 'b', 'c'].map((id, i) => ({
        id,
        label: '节点' + id,
        type: ['START', 'REQUEST', 'END'][i],
        operatorKey: mode === 'etl' ? ['table_input', 'clean_add_col', 'table_output'][i] : 'clean_add_col',
        position: { x: 100 + i * 360, y: 160 },
        params: i === 1 ? { valueMode: 'EXPRESSION' } : {},
      }))
      const graph = {
        nodes,
        edges: [
          { id: 'ab', source: 'a', target: 'b' },
          { id: 'bc', source: 'b', target: 'c' },
        ],
      }
      const saved = []
      await page.route(url, (route) => {
        if (route.request().method() === 'PUT') saved.push(route.request().postDataJSON())
        return ok(route, { name: '测试', dag: graph, flow: graph })
      })
      await page.goto(base + '/pipelines/' + mode + '/999999999', { waitUntil: 'domcontentloaded' })
      const node = (id) => page.locator('.vue-flow__node[data-id="' + id + '"]')
      await node('a').waitFor()
      if (mode === 'etl') {
        await node('a').click()
        await node('b').click({ modifiers: ['Control'] })
        await page.getByText('节点b', { exact: true }).first().waitFor()
        await page.keyboard.press('Control+c')
        await page.getByText('已复制 2 个节点').waitFor()
        await page.keyboard.press('Control+v')
        await page.getByText('已粘贴 2 个节点').waitFor()
      }
      const response = page.waitForResponse((r) => r.url() === url && r.request().method() === 'PUT')
      await page.keyboard.press('Control+s')
      await response
      const data = saved[0].dag || saved[0].flow
      if (mode === 'etl') {
        assert.equal(data.nodes.length, 5)
        assert.equal(data.edges.length, 3)
        assert.equal(new Set(data.nodes.map((n) => n.id)).size, 5)
        assert.equal(data.edges[2].source, data.nodes[3].id)
        assert.equal(data.edges[2].target, data.nodes[4].id)
      }
      assert.equal(data.nodes[0].params.valueMode, mode === 'realtime' ? 'CONSTANT' : undefined)
      assert.equal(data.nodes[1].params.valueMode, 'EXPRESSION')
      console.log('PASS', mode)
    }
    assert.deepEqual(errors, [])
  } finally {
    await browser.close()
  }
})().catch((e) => {
  console.error(e)
  process.exitCode = 1
})
