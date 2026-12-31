// CHAT_URL=http://127.0.0.1:5173 node tests/panel-control.cjs
// Isolate UI races and failure modes without sending platform commands.
const { chromium } = require('playwright-core')
const assert = require('node:assert/strict')
const url = process.env.CHAT_URL || 'http://127.0.0.1:5173'
const caps = { guardedStop: true, planCancel: true, instanceStop: ['stream'], panelItemsVersion: 0 }
const base = {
  id: 'p', conversationId: 'A', goal: '核查客户信息', revision: 3, state: 'running',
  canContinue: false, continueBlockedReason: '运行尚未结束', steps: [],
  control: { canCancel: true, boundRun: { runId: 'r', conversationId: 'A', title: '会话A' } },
}
const run = { runId: 'r', state: 'running', planId: 'p', lastSeq: 0 }
const stopped = { runId: 'r', state: 'cancelled', planId: 'p', planState: 'cancelled', revision: 4, upstreamState: 'pending' }
const step = {
  id: 's', stepKey: 'step1', state: 'accepted', intent: { title: '实时客户清洗' },
  operationId: 'op', instanceRef: 'stream:8', executionId: 'execution-22',
  stopControl: { allowed: true, supported: true },
}

;(async () => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome' })
  const page = await browser.newPage({ viewport: { width: 1400, height: 850 } })
  page.setDefaultTimeout(6000)
  const streams = [], errors = [], writes = [], lookups = []
  page.on('pageerror', (e) => errors.push(e.message))
  const panel = page.locator('.inspector')
  const dialog = page.locator('.ant-modal:visible')
  const danger = dialog.locator('button.ant-btn-dangerous')
  const button = name => page.getByRole('button', { name, exact: true })
  const action = name => panel.getByRole('button', { name, exact: true })
  const open = async () => {
    await page.goto(url + '/assistant', { waitUntil: 'domcontentloaded' })
    await page.locator('.historyrow>button').filter({ hasText: '会话A' }).first().click({ timeout: 30000 })
    await button('会话面板').click()
    await panel.getByText('核查客户信息').first().waitFor()
  }
  const confirm = async label => {
    await page.waitForFunction(label => document.activeElement?.textContent.includes(label), label)
    await danger.evaluate(el => { el.click(); el.click() })
  }
  let plan, activeRun, capability, write, lookup, refreshedB = 0
  try {
    await page.route(url + '/api/**', async route => {
      const r = route.request(), path = decodeURIComponent(new URL(r.url()).pathname)
      const ok = data => route.fulfill({ json: { code: 0, data } })
      const fail = status => route.fulfill({ status, json: { message: '已冲突，请刷新' } })
      if (path.endsWith('/auth/me')) return ok({ roles: ['WORKSPACE'], userId: 1 })
      if (path.endsWith('/panel-capabilities')) return typeof capability === 'number' ? fail(capability) : ok(capability)
      if (path.endsWith('/models')) return ok({ items: [{ modelId: 'test', displayName: '测试模型' }] })
      if (path.endsWith('/tools')) return ok([])
      if (path.endsWith('/conversations')) return ok({ items: ['A', 'B'].map(id => ({ id, title: '会话' + id, updatedAt: new Date().toISOString() })) })
      if (path.endsWith('/events')) { streams.push(route); return }
      if (path.endsWith('/plans/p')) return ok(plan)
      if (path.endsWith('/messages')) {
        if (path.endsWith('/B/messages')) refreshedB++
        return ok({ items: [{ id: 'm', role: 'user', ordinal: 1, body: '执行' }], activeRun, plan })
      }
      if (path.includes('/control-requests/')) {
        lookups.push(path.split('/').at(-1))
        return lookup ? ok(lookup) : fail(404)
      }
      if (r.method() === 'POST' && /\/(stop|cancel)$/.test(path)) {
        const body = r.postDataJSON()
        writes.push({ path, body })
        assert.match(body.requestId, /^[a-f0-9-]{36}$/)
        return write({ body, ok, fail, route })
      }
      return ok({ items: [] })
    })
    capability = 503
    plan = base
    activeRun = { ...run, planId: undefined }
    await open()
    await page.getByText(/无法确认操作权限/).waitFor()
    assert.equal(await action('取消计划').count(), 0)
    capability = { guardedStop: 1 }
    await Promise.all([page.waitForResponse('**/panel-capabilities'), button('重试').click()])
    assert.ok(await page.locator('.entry .stop').isDisabled())
    capability = caps
    await button('重试').click()
    await button('刷新运行').waitFor()
    assert.equal(await page.locator('.entry .stop').count(), 0)
    assert.equal(await action('取消计划').count(), 0)
    activeRun.planId = null
    await button('刷新运行').click()
    await button('停止生成').click()
    await dialog.getByText(/仅停止本轮/).waitFor()
    activeRun = run
    await confirm('继续运行')
    await dialog.getByText(/已变化/).waitFor()
    assert.equal(writes.length, 0)
    write = ({ fail }) => fail(409)
    await confirm('继续运行')
    await page.getByText('已冲突，请刷新').waitFor()
    assert.equal(writes.length, 1)
    assert.equal(writes[0].path, '/api/ai/v2/runs/r/stop')
    assert.deepEqual(writes[0].body, { conversationId: 'A', expectedPlanId: 'p', expectedPlanRevision: 3, requestId: writes[0].body.requestId })
    assert.equal(await action('取消计划').count(), 0)
    console.log('PASS failed/invalid capability, unknown binding, late binding, safe double confirmation and 409 without downgrade')

    plan = { ...base, state: 'succeeded', control: { ...base.control, canCancel: false } }
    await action('刷新').click()
    await action('仅停止剩余回答').click()
    await dialog.getByText(/不会改变计划状态/).waitFor()
    write = ({ route }) => route.abort()
    await confirm('继续运行')
    await page.getByText(/操作结果待确认/).waitFor()
    assert.equal(writes.length, 2)
    assert.deepEqual(lookups, [writes[1].body.requestId])
    await open()
    lookup = { ...stopped, planState: 'succeeded', upstreamState: 'acknowledged' }
    activeRun = null
    await button('查询操作结果').click()
    await page.locator('.entry').getByText('已停止生成').waitFor()
    assert.equal(writes.length, 2)
    assert.equal(lookups.at(-1), writes[1].body.requestId)
    console.log('PASS terminal plan answer-only stop, lost response and original UUID lookup after remount')

    plan = { ...base, control: { canCancel: true, boundRun: { runId: 'rB', conversationId: 'B', title: '会话B' } } }
    activeRun = { ...run, runId: 'unrelated', planId: null }
    await open()
    await action('取消计划').click()
    await dialog.getByText(/同时停止会话 会话B 中的回答/).waitFor()
    write = ({ ok }) => {
      plan = { ...plan, state: 'cancelled', revision: 4, control: { canCancel: false, boundRun: null }, steps: [
        step, { ...step, id: 's2', stepKey: 's2', intent: {}, executionId: null },
        { ...step, id: 's3', stepKey: 's3', intent: {}, instanceRef: 'task:4', stopControl: { supported: false, reason: '不支持停止采集任务' } },
      ] }
      return ok({ ...stopped, runId: 'rB', upstreamState: 'not_required' })
    }
    await confirm('保留计划')
    await page.getByText(/已停止绑定的回答/).waitFor()
    await action('停止任务').waitFor()
    assert.equal(writes.length, 3)
    assert.equal(writes[2].path, '/api/ai/v2/plans/p/cancel')
    assert.deepEqual(writes[2].body, { revision: 3, expectedRunId: 'rB', expectedRunConversationId: 'B', requestId: writes[2].body.requestId })
    assert.ok(refreshedB)
    assert.ok(await button('停止生成').isVisible())
    assert.equal(await action('停止任务').count(), 1)
    await panel.getByText(/缺少可验证/).waitFor()
    await panel.getByText(/不支持停止采集/).waitFor()
    console.log('PASS independent cancellation names target conversation, refreshes both, preserves unrelated run and live steps')

    await action('停止任务').click()
    await dialog.getByText(/执行批次 execution-22/).waitFor()
    plan.steps[0] = { ...step, executionId: 'execution-23' }
    await confirm('保留任务')
    await page.getByText(/批次已变化/).waitFor()
    assert.equal(writes.length, 3)
    await action('停止任务').click()
    write = ({ body, ok }) => {
      const result = { executionId: body.executionId, requestId: body.requestId, stopState: 'requested', message: '已受理' }
      plan.steps[0].stopControl = { ...result, allowed: false, supported: true }
      return ok(result)
    }
    await confirm('保留任务')
    await panel.getByText(/等待确认/).waitFor()
    assert.equal(writes.length, 4)
    assert.equal(writes[3].path, '/api/ai/v2/instances/stream:8/stop')
    assert.deepEqual(writes[3].body, { stepId: 's', executionId: 'execution-23', operationId: 'op', requestId: writes[3].body.requestId })
    assert.equal(await action('停止任务').count(), 0)
    lookup = { executionId: 'execution-23', requestId: writes[3].body.requestId, stopState: 'stopped' }
    Object.assign(plan.steps[0], { state: 'cancelled', stopControl: { ...lookup, allowed: false, supported: true } })
    await button('查询操作结果').click()
    await panel.getByText(/任务已提前停止/).waitFor()
    assert.equal(await button('查询操作结果').count(), 0)
    console.log('PASS changed execution rejected, one batch stop, pending intent lock and early termination')

    write = ({ ok }) => {
      activeRun = null
      return ok({ runId: 'unrelated', state: 'done', planId: null, planState: null, revision: null, upstreamState: 'not_required' })
    }
    await button('停止生成').click()
    await confirm('继续运行')
    await page.locator('.entry').getByText(/本轮运行已结束/).waitFor()
    assert.equal(writes.length, 5)
    assert.deepEqual(writes[4].body, { conversationId: 'A', expectedPlanId: null, expectedPlanRevision: null, requestId: writes[4].body.requestId })
    assert.equal(new Set(writes.map(w => w.body.requestId)).size, 5)
    assert.deepEqual(errors, [])
    console.log('PASS explicit null preconditions, natural completion and no duplicate writes')
  } catch (error) {
    console.error(errors, writes, await page.locator('body').innerText().catch(() => ''))
    throw error
  } finally {
    await Promise.allSettled(streams.map(stream => stream.abort()))
    await browser.close()
  }
})()
