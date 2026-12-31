// CHAT_URL=http://127.0.0.1:5178 node tests/run-control.cjs
const { chromium } = require('playwright-core')
const assert = require('node:assert/strict')
const url = process.env.CHAT_URL || 'http://127.0.0.1:5173'
const plan = { id: 'p', goal: '治理客户表', state: 'failed', steps: [], canContinue: true, revision: 1 }
const items = Array.from({ length: 100 }, (_, i) => ({
  id: 'm' + i, role: i % 2 ? 'assistant' : 'user', ordinal: i + 2, body: '消息 ' + i,
}))
const older = { id: 'old', role: 'user', ordinal: 1, body: '最早的提问' }
const statusRead = Promise.withResolvers()
let activeRun = null
let resumes = 0
let cancels = 0
let waiting = false
let failSnapshot = false

;(async () => {
  const streams = []
  const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome' })
  try {
    const page = await browser.newPage({ viewport: { width: 1400, height: 820 } })
    page.setDefaultTimeout(8000)
    const errors = []
    page.on('pageerror', (e) => errors.push(e.message))
    const panel = page.locator('.inspector')
    const button = name => page.getByRole('button', { name, exact: true })
    await page.route(url + '/api/**', async (route) => {
      const request = route.request()
      const u = new URL(request.url())
      const p = u.pathname
      const ok = data => route.fulfill({ json: { code: 0, data } })
      if (p.endsWith('/panel-capabilities')) return route.fulfill({ status: 404 })
      if (p.endsWith('/auth/me')) return ok({ roles: ['WORKSPACE'], userId: 1 })
      if (p.endsWith('/models')) return ok({ items: [{ modelId: 'test', displayName: '测试模型' }] })
      if (p.endsWith('/tools')) return ok([])
      if (p.endsWith('/conversations')) return ok({ items: [{ id: 'A', title: '治理记录', updatedAt: new Date().toISOString() }] })
      if (p.endsWith('/events')) {
        streams.push(route)
        return
      }
      if (p.endsWith('/plans/bound')) return ok({ ...plan, id: 'bound', goal: '新绑定的地址标准化' })
      if (p.endsWith('/messages')) {
        if (u.searchParams.has('before')) return ok({ items: [older, older] })
        if (waiting) await statusRead.promise
        if (failSnapshot) return route.fulfill({ status: 503, json: { message: '读取失败' } })
        return ok({ items, plan, activeRun })
      }
      if (p.endsWith('/continue')) {
        resumes++
        activeRun = { runId: 'r' + resumes, state: 'running', planId: plan.id, lastSeq: 5 }
        failSnapshot = resumes === 2
        return ok({ runId: activeRun.runId })
      }
      if (p.endsWith('/cancel')) {
        cancels++
        if (cancels === 1) return ok({ runId: 'r1', state: 'unrecognized' })
        activeRun = null
        waiting = true
        return ok({ runId: 'r1', state: 'done' })
      }
      return ok({ items: [] })
    })
    await page.goto(url + '/assistant', { waitUntil: 'domcontentloaded' })
    await page.locator('.historyrow>button').filter({ hasText: '治理记录' }).first().click({ timeout: 30000 })
    await button('会话面板').click()
    await panel.getByText(/加载更早消息/).first().click()
    const old = page.locator('.column > article').filter({ hasText: older.body })
    await old.first().waitFor()
    const [events] = await Promise.all([page.waitForRequest('**/runs/r1/events'), button('继续执行').click()])
    assert.equal(events.headers()['last-event-id'], '5')
    assert.equal(await old.count(), 1)
    activeRun.planId = 'bound'
    await page.locator('.entry .stop').click()
    const dialog = page.locator('.ant-modal:visible')
    await dialog.getByText(/新绑定的地址标准化/).waitFor()
    const confirm = dialog.locator('button.ant-btn-dangerous')
    await Promise.all([page.waitForRequest('**/runs/r1/events'), confirm.click()])
    await dialog.getByText(/暂时无法确认/).waitFor()
    await confirm.click()
    await panel.getByText('正在更新计划').waitFor()
    assert.ok(await button('继续执行').isDisabled())
    assert.equal(cancels, 2)
    await page.getByText('本轮运行已结束').waitFor()
    statusRead.resolve()
    await panel.getByText('正在更新计划').waitFor({ state: 'hidden' })
    assert.equal(await old.count(), 1)
    await Promise.all([page.waitForRequest('**/runs/r2/events'), button('继续执行').click()])
    await panel.getByText('计划状态未同步，请刷新').waitFor()
    assert.equal(await old.count(), 1)
    assert.equal(resumes, 2)
    assert.deepEqual(errors, [])
    console.log('PASS paged history retained, changed goal, invalid cancellation, natural completion, reconciliation lock and SSE fallback')
  } finally {
    // Playwright may forward unresolved routes to the real server during teardown.
    await Promise.allSettled(streams.map(stream => stream.abort()))
    await browser.close()
  }
})()
