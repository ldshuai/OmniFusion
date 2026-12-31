// Exercise browser races without changing the connected workspace.
const { chromium } = require('playwright-core')
const assert = require('node:assert/strict')
const url = process.env.CHAT_URL || 'http://127.0.0.1:5173'
const request = Promise.withResolvers()
const received = Promise.withResolvers()
let activeRun = { runId: 'r1', state: 'running', planId: null, partialBody: '分析中', lastSeq: 2 }
let cap = { inboxVersion: 1, followUp: true, followUpIdleStart: true, guardedStop: true }
let queue = []
let revision = 1
let snapshotIdleStart = true
const submits = [], commands = [], errors = []
;(async () => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome' })
  try {
    const page = await browser.newPage({ viewport: { width: 1300, height: 860 } })
    page.setDefaultTimeout(10000)
    page.on('pageerror', e => errors.push(e.message))
    await page.route(url + '/api/**', async route => {
      const req = route.request()
      const p = new URL(req.url()).pathname
      const ok = data => route.fulfill({ json: { code: 0, data } })
      if (p.endsWith('/panel-capabilities')) return ok(cap)
      if (p.endsWith('/auth/me')) return ok({ roles: ['WORKSPACE'], userId: 1 })
      if (p.endsWith('/models')) return ok({ items: [{ modelId: 'test', displayName: '测试模型' }] })
      if (p.endsWith('/tools')) return ok([])
      if (p.endsWith('/conversations')) return ok({ items: [{ id: 'A', title: '治理记录', updatedAt: new Date().toISOString() }] })
      if (p.endsWith('/events')) return
      if (p.endsWith('/messages')) return ok({
        items: [{ id: 'first', role: 'user', ordinal: 1, body: '分析质量' }], activeRun, inboxRevision: revision,
      })
      if (p.endsWith('/inbox')) return ok({
        items: queue, activeRunId: activeRun?.runId, inboxRevision: revision, state: activeRun ? 'waiting' : 'held',
        reasonCode: activeRun ? 'RUN_ACTIVE' : 'RUN_FAILED', followUp: cap.followUp, canDrain: !activeRun,
        headId: queue[0]?.entryId, blockerIds: ['original'], followUpIdleStart: snapshotIdleStart,
      })
      if (p.endsWith('/runs')) {
        const body = req.postDataJSON()
        submits.push(body)
        if (submits.length === 1) {
          received.resolve()
          await request.promise
        }
        if (body.text === '冲突') return route.fulfill({ status: 409, json: { data: { reasonCode: 'RUN_CHANGED' } } })
        if (body.text === '提交前断线' && submits.at(-2)?.text !== body.text) return route.abort()
        queue.push({ entryId: 'e' + revision++, revision: 1, text: body.text, payload: body })
        if (body.text === '丢失回执') return route.abort()
        return ok({ admission: 'queued', status: 'queued' })
      }
      if (p.endsWith('/submissions')) {
        if (new URL(req.url()).searchParams.get('clientMessageId') === 'missing-after-refresh' || submits.at(-1)?.text === '提交前断线')
          return route.fulfill({ status: 404, json: { code: 404, message: '未找到该提交' } })
        assert.equal(new URL(req.url()).searchParams.get('clientMessageId'), submits.at(-1).clientMessageId)
        return ok({ admission: 'queued', status: 'queued' })
      }
      if (p.includes('/inbox/')) {
        const body = req.postDataJSON()
        commands.push(body)
        if (req.method() === 'PATCH') {
          const entry = queue.at(-1)
          entry.revision++
          entry.text = body.payload.text
        } else if (p.endsWith('/withdraw')) queue.pop()
        else if (p.endsWith('/clear')) queue = []
        else if (p.endsWith('/drain')) {
          queue.shift()
          activeRun = { runId: 'r2', state: 'running', planId: null, partialBody: '已恢复', lastSeq: 7 }
        }
        revision++
        return ok({ status: 'accepted', requestId: body.requestId })
      }
      return ok({ items: [] })
    })
    const btn = name => page.getByRole('button', { name, exact: true })
    const editor = page.getByLabel('消息输入', { exact: true })
    const line = page.locator('.queue li')
    const confirm = () => page.locator('.ant-modal:visible .ant-btn-primary').click()
    await page.goto(url + '/assistant', { waitUntil: 'domcontentloaded' })
    await page.locator('.historyrow>button').filter({ hasText: '治理记录' }).first().click({ timeout: 30000 })
    await btn('完成后继续').waitFor()
    await editor.fill('生成报告')
    await editor.press('Alt+Enter')
    assert.equal(submits.length, 0)
    await editor.press('Enter')
    await received.promise
    await editor.fill('第二条草稿')
    request.resolve()
    await line.filter({ hasText: '生成报告' }).waitFor()
    assert.equal(await editor.inputValue(), '第二条草稿')
    assert.equal(submits[0].expectedRunId, 'r1')
    assert.equal(submits[0].whenBusy, 'followUp')
    assert.equal(submits[0].whenIdle, 'start')
    assert.equal(submits[0].onAbort, 'keep')
    assert.equal(await page.locator('article').filter({ hasText: '生成报告' }).count(), 0)
    await editor.press('Alt+ArrowUp')
    await page.getByLabel('编辑待办内容').fill('修改报告')
    await confirm()
    await line.filter({ hasText: '修改报告' }).waitFor()
    assert.equal(commands[0].expectedRevision, 1)
    assert.equal(await editor.inputValue(), '第二条草稿')
    await editor.fill('冲突')
    await editor.press('Control+Enter')
    await page.getByText('当前回答已切换，请确认后再发送。').waitFor()
    assert.equal(await editor.inputValue(), '冲突')
    await editor.fill('丢失回执')
    await btn('完成后继续').click()
    await page.getByText('尚未确认受理结果，请按原提交编号核查。').waitFor()
    assert.equal(await btn('重试原请求').count(), 0)
    await btn('核查结果').click()
    await line.filter({ hasText: '丢失回执' }).waitFor()
    await btn('核查结果').waitFor({ state: 'hidden' })
    assert.equal(await editor.inputValue(), '')
    assert.equal(submits.length, 3)
    await btn('撤回待办 2').click()
    await confirm()
    await line.nth(1).waitFor({ state: 'hidden' })
    activeRun = null
    revision++
    await page.evaluate(() => window.dispatchEvent(new Event('online')))
    await btn('执行下一条').waitFor()
    await btn('追加到队尾').waitFor()
    await editor.fill('追加问题')
    await editor.press('Enter')
    await line.nth(1).waitFor()
    assert.equal(submits.at(-1).expectedInboxRevision, revision - 1)
    assert.equal(submits.at(-1).appendToQueue, true)
    assert.equal(submits.at(-1).expectedRunId, undefined)
    await btn('执行下一条').click()
    const [sse] = await Promise.all([page.waitForRequest('**/runs/r2/events'), confirm()])
    assert.deepEqual(commands.at(-1).acknowledgedBlockerIds, ['original'])
    assert.equal(sse.headers()['last-event-id'], '7')
    await btn('清空').click()
    await confirm()
    await line.first().waitFor({ state: 'hidden' })
    assert.equal(commands.at(-1).entryIds.length, 1)
    await page.evaluate(() => sessionStorage.setItem('ai-inbox:1:A', JSON.stringify({ id: 'missing-after-refresh', kind: 'submit' })))
    await page.reload()
    await page.locator('.historyrow>button').filter({ hasText: '治理记录' }).first().click()
    await btn('核查结果').click()
    await btn('结束核查，不重发').click()
    await page.getByText(/已结束本地核查.*missing-after-refresh/).waitFor()
    assert.equal(submits.length, 4)
    snapshotIdleStart = undefined
    await page.evaluate(() => window.dispatchEvent(new Event('online')))
    await page.getByText('本轮结束后需重新发送').waitFor()
    await editor.fill('提交前断线')
    await btn('完成后继续').click()
    await btn('核查结果').click()
    await btn('重试原请求').click()
    await line.filter({ hasText: '提交前断线' }).waitFor()
    assert.equal(submits[4].whenIdle, 'reject')
    assert.deepEqual(submits[4], submits[5])
    await btn('编辑待办 1').click()
    const edit = page.getByLabel('编辑待办内容')
    await edit.waitFor()
    queue[0] = { entryId: queue[0].entryId, revision: 1, redacted: true, text: '权限已变化' }
    await page.evaluate(() => window.dispatchEvent(new Event('online')))
    await line.filter({ hasText: '权限已变化' }).waitFor()
    await edit.waitFor({ state: 'hidden' })
    assert.equal(await btn('编辑待办 1').isDisabled(), true)
    cap = { guardedStop: true }
    await page.evaluate(() => window.dispatchEvent(new Event('focus')))
    await btn('完成后继续').waitFor({ state: 'hidden' })
    await editor.fill('旧版本')
    await editor.press('Enter')
    assert.equal(await editor.inputValue(), '旧版本')
    assert.equal(submits.length, 6)
    assert.deepEqual(errors, [])
    console.log('Follow-up browser contract passed')
  } finally { await browser.close() }
})().catch(e => { console.error(e); process.exitCode = 1 })
