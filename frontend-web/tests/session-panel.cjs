// Run with CHAT_URL pointing to Vite. All API responses are isolated browser fixtures.
const { chromium } = require('playwright-core')
const assert = require('node:assert/strict')
const url = process.env.CHAT_URL || 'http://127.0.0.1:5173'
const conversation = (id) => ({ id, title: '会话' + id, updatedAt: new Date().toISOString() })
const plan = (id, goal) => ({
  id,
  goal,
  revision: 3,
  state: 'failed',
  canContinue: true,
  continueBlockedReason: null,
  steps: ['succeeded', 'failed', 'pending', 'unknown', 'cancelled'].map((state, i) => ({
    id: String(i),
    stepKey: 'k' + i,
    state,
    intent: { title: '清洗步骤' + i },
    dependsOn: i === 2 ? ['k1'] : [],
    lastError: i === 1 ? { message: '缺少主键' } : {},
    resultSummary: i === 0 ? { rows: [{ count: 42 }] } : {},
  })),
})
const older = {
  id: 'early',
  ordinal: 1,
  role: 'user',
  body: '早期请求',
  artifacts: [{ kind: 'resource_ref', resourceType: 'table', parentId: '2', id: '1', label: 'customer_info' }],
}
const items = Array.from({ length: 100 }, (_, i) => ({
  id: 'm' + i,
  role: i % 2 ? 'assistant' : 'user',
  ordinal: i + 2,
  body: '消息 ' + i,
}))
items[99].artifacts = Array.from({ length: 5 }, (_, i) => ({
  name: '客户清洗检查脚本' + i + '.sql',
  sql: 'SELECT ' + i,
  artifactId: 'f' + i,
}))
const legacy = { id: 'legacy', goal: '兼容旧版计划', state: 'failed', revision: 1, steps: [] }
const fullPage = items.map((m, i) => ({ ...m, ordinal: i + 1 }))
const longName = '客户数据治理工作区'.repeat(9) + '.xlsx'
fullPage[0] = {
  ...fullPage[0],
  artifacts: [
    { kind: 'attachment', name: longName },
    { kind: 'resource_ref', resourceType: 'table', id: '1', label: 'customer_order_'.repeat(10) },
  ],
}
const example = {
  id: 'demo',
  ordinal: 1,
  role: 'user',
  body: '请创建清洗流程',
  artifacts: [{ kind: 'attachment', name: '历史文件' }],
  turn: {
    operations: [{ id: 'op-create', tool: 'etl_create_pipeline', state: 'succeeded', instanceRef: 'task:17' }],
    events: [
      {
        kind: 'tool.result',
        data: {
          operationId: 'op-create',
          tool: 'omni_platform_etl_create_pipeline',
          data: { id: 75, name: '客户清洗流程' },
        },
      },
    ],
  },
}
let sent = 0,
  resumed = false
const delayHistory = Promise.withResolvers()
const bound = plan('new', '正在治理客户表')
let recent = plan('old', '历史质量计划')
let run = { runId: 'r1', state: 'running', lastSeq: 1, planId: null }
let cancels = 0,
  resumes = 0,
  pages = 0,
  failCancel = false,
  failRead = false
;(async () => {
  const streams = []
  const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome' })
  const page = await browser.newPage({ viewport: { width: 1400, height: 820 } })
  const errors = []
  page.on('pageerror', (e) => errors.push(e.message))
  page.setDefaultTimeout(6500)
  const button = (name) => page.getByRole('button', { name, exact: true })
  const panel = page.locator('.inspector')
  const show = async (id) => {
    await page
      .locator('.historyrow>button')
      .filter({ hasText: '会话' + id })
      .first()
      .click()
    await button('会话面板').click()
  }
  const dialog = page.locator('.ant-modal:visible')
  const ok = (r, data) => r.fulfill({ json: { code: 0, data } })
  const fail = (r, status) => r.fulfill({ status, json: { message: '状态已变化，请刷新' } })
  await page.route(url + '/api/**', (r) => {
    const u = new URL(r.request().url()),
      p = u.pathname
    if (p.endsWith('/panel-capabilities')) return r.fulfill({ status: 404 })
    if (p.endsWith('/auth/me')) return ok(r, { roles: ['WORKSPACE'], userId: 1 })
    if (p.endsWith('/models')) return ok(r, { items: [{ modelId: 'test', displayName: '测试模型' }] })
    if (p.endsWith('/tools')) return ok(r, [])
    if (p.endsWith('/conversations'))
      return ok(r, { items: ['A', 'B', 'C', 'D', 'E', 'F'].map(conversation), nextCursor: '' })
    if (p.endsWith('/memory')) return ok(r, { supported: true, facts: [] })
    if (p.endsWith('/events')) {
      streams.push(r)
      return
    }
    if (p.endsWith('/E/messages')) {
      if (u.searchParams.has('before')) return delayHistory.promise.then(() => ok(r, { items: [older] }))
      return ok(r, { items, plan: legacy, activeRun: { runId: 'legacy-run', state: 'running', lastSeq: 2 } })
    }
    if (p.endsWith('/F/messages'))
      return ok(r, {
        items: [{ id: 'request', role: 'user', ordinal: 1, body: '执行清洗计划' }],
        plan: { ...bound, state: resumed ? 'running' : 'failed', steps: bound.steps.slice(0, 2) },
        activeRun: resumed ? { runId: 'resumed', planId: 'new', state: 'running', lastSeq: 4 } : null,
      })
    if (p.endsWith('/D/messages'))
      return ok(r, { items: u.searchParams.has('before') ? [] : fullPage, plan: legacy })
    if (p.endsWith('/plans/legacy')) return ok(r, legacy)
    if (p.endsWith('/C/messages')) return ok(r, { items: [example], plan: { ...recent, steps: [] } })
    if (p.endsWith('/A/runs')) {
      sent++
      if (sent === 1) return fail(r, 503)
      return ok(r, { runId: 'sent' })
    }
    if (p.endsWith('/download')) return fail(r, Number(p.split('/').at(-2)))
    if (p.endsWith('/B/messages')) return ok(r, { items: [], activeRun: null, plan: null })
    if (p.endsWith('/A/messages')) {
      if (failRead) {
        failRead = false
        return fail(r, 503)
      }
      if (u.searchParams.has('before')) {
        pages++
        if (pages === 1) return fail(r, 503)
        return ok(r, { items: [older], plan: null, activeRun: null })
      }
      return ok(r, {
        activeRun: run,
        plan: recent,
        items: items.slice(-Number(u.searchParams.get('limit') || 100)),
      })
    }
    if (p.endsWith('/plans/new')) return ok(r, bound)
    if (p.endsWith('/plans/old')) return ok(r, recent)
    if (p.endsWith('/cancel')) {
      cancels++
      if (failCancel) return fail(r, 503)
      run = null
      return ok(r, { runId: 'r1', state: 'cancelled' })
    }
    if (p.endsWith('/new/continue')) {
      resumed = true
      return ok(r, { runId: 'resumed' })
    }
    if (p.endsWith('/continue')) {
      resumes++
      recent = { ...recent, revision: 4, canContinue: false, continueBlockedReason: '存在结果待确认的操作' }
      return fail(r, 409)
    }
    return ok(r, { items: [], total: 0 })
  })
  try {
    await page.goto(url + '/assistant', { waitUntil: 'domcontentloaded' })
    await page.locator('.start').waitFor({ timeout: 30000 })
    await show('E')
    await page.locator('.entry .stop').click()
    await dialog.getByText(/如果停止时/).waitFor()
    await dialog.getByText('继续运行').press('Enter')
    const late = page.waitForResponse((r) => r.url().includes('E/messages?') && r.url().includes('before='))
    await button('加载更早消息').click()
    await show('B')
    await panel.getByText('暂无会话内容').waitFor()
    delayHistory.resolve()
    await late
    await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve))))
    assert.doesNotMatch(await panel.innerText(), /customer_info|兼容旧版计划/)
    await show('F')
    await panel.getByText('查看结果', { exact: true }).click()
    await panel.getByRole('cell', { name: '42' }).waitFor()
    await panel.getByText('返回总览').press('Enter')
    const [subscription] = await Promise.all([
      page.waitForRequest('**/runs/resumed/events'),
      button('继续执行').click(),
    ])
    assert.equal(subscription.headers()['last-event-id'], '4')
    await panel.getByText('停止并取消计划').waitFor()
    console.log('PASS missing binding, late page discarded, step result and successful resume from event cursor')
    await show('D')
    await panel.getByText('暂时无法确认计划状态，请稍后刷新').waitFor()
    assert.ok(await button('继续执行').isDisabled())
    await button('加载更早消息').click()
    await button('加载更早消息').waitFor({ state: 'hidden' })
    assert.equal(await page.locator('.column > article').count(), 100)
    await page.setViewportSize({ width: 360, height: 800 })
    await page.emulateMedia({ reducedMotion: 'reduce' })
    await panel.getByText(longName, { exact: false }).first().waitFor()
    const styles = await panel.evaluate((el) => {
      const body = el.querySelector('.detailbody')
      const fg = getComputedStyle(el.querySelector('.ov-meta'))
      return {
        fits: body.scrollWidth <= body.clientWidth,
        motion: parseFloat(getComputedStyle(body.querySelector('button')).transitionDuration),
        foreground: fg.color,
        background: getComputedStyle(el).backgroundColor,
        lang: el.closest('[lang]').lang,
      }
    })
    assert.ok(styles.fits && styles.motion < 0.001 && styles.lang === 'zh-Hans')
    const luminance = (rgb) =>
      rgb
        .match(/\d+/g)
        .map((n) => n / 255)
        .map((n) => (n <= 0.04045 ? n / 12.92 : ((n + 0.055) / 1.055) ** 2.4))
        .reduce((sum, n, i) => sum + n * [0.2126, 0.7152, 0.0722][i], 0)
    const ratio = (luminance(styles.foreground) + 0.05) / (luminance(styles.background) + 0.05)
    assert.ok(ratio >= 4.5)
    const cdp = await page.context().newCDPSession(page)
    await cdp.send('DOM.enable')
    await cdp.send('CSS.enable')
    const { root } = await cdp.send('DOM.getDocument')
    const { nodeId } = await cdp.send('DOM.querySelector', { nodeId: root.nodeId, selector: '.panel-tabs button' })
    const { fonts } = await cdp.send('CSS.getPlatformFontsForNode', { nodeId })
    assert.ok(fonts.some((f) => f.glyphCount > 0))
    console.log(
      'PASS legacy fields, exact page, long names, reduced motion, contrast',
      ratio.toFixed(2),
      fonts.map((f) => f.familyName),
    )
    await page.setViewportSize({ width: 1400, height: 820 })
    await page.emulateMedia({ reducedMotion: 'no-preference' })
    await show('A')
    await panel.getByText('历史质量计划').waitFor()
    assert.equal(await panel.getByText('停止并取消计划').count(), 0)
    await page.locator('.entry .stop').click()
    await dialog.getByText('确认停止').waitFor()
    await page.waitForFunction(() => document.activeElement?.textContent.includes('继续运行'))
    run.planId = 'new'
    await dialog.getByText('确认停止').evaluate((el) => {
      el.click()
      el.click()
    })
    await dialog.getByText(/已变化/).waitFor()
    assert.equal(cancels, 0)
    await dialog.getByText('继续运行').click()
    await panel.getByText('刷新', { exact: true }).click()
    await panel.getByText(bound.goal).waitFor()
    await panel.getByText('停止并取消计划').click()
    await dialog.getByText(/尚未执行/).waitFor()
    run = null
    await dialog.locator('button.ant-btn-dangerous').click()
    await dialog.waitFor({ state: 'hidden' })
    assert.equal(cancels, 0)
    console.log('PASS historical vs bound plan, both stop entries, safe focus, late binding and natural finish')
    run = { runId: 'r1', state: 'running', lastSeq: 1, planId: 'new' }
    await show('A')
    await panel.getByText(bound.goal).waitFor()
    await page.locator('.entry .stop').click()
    await dialog.waitFor()
    await page.locator('.historyrow>button').filter({ hasText: '会话B' }).first().dispatchEvent('click')
    await dialog.waitFor({ state: 'hidden' })
    assert.equal(cancels, 0)
    await button('会话面板').click()
    await panel.getByText('暂无会话内容').waitFor()
    assert.doesNotMatch(await panel.innerText(), /assistant.home|历史质量计划|正在治理客户表/)
    await show('A')
    await panel.getByText(bound.goal).waitFor()
    await page.locator('.entry .stop').click()
    await dialog.waitFor()
    failRead = true
    await dialog.locator('button.ant-btn-dangerous').click()
    await dialog.getByText(/暂时无法确认/).waitFor()
    assert.equal(cancels, 0)
    failCancel = true
    const failedCancel = page.waitForResponse('**/cancel')
    await dialog.locator('button.ant-btn-dangerous').click()
    await failedCancel
    failCancel = false
    await dialog.locator('button.ant-btn-dangerous').click()
    await dialog.waitFor({ state: 'hidden' })
    assert.equal(cancels, 2)
    console.log('PASS session switch, empty state, failed recheck and cancel retry')
    await panel.getByText(recent.goal).waitFor()
    await button('继续执行').click()
    await panel.getByText('存在结果待确认的操作').waitFor()
    assert.equal(resumes, 1)
    assert.ok(await button('继续执行').isDisabled())
    assert.match(await panel.innerText(), /缺少主键/)
    assert.match(await panel.innerText(), /等待“清洗步骤1”完成/)
    assert.match(await panel.innerText(), /已完成 1\/5/)
    console.log('PASS 409 refresh, blocked reason, dependencies and progress')
    await panel
      .getByText(/加载更早消息/)
      .first()
      .click()
    await panel.getByText(/重试/).first().waitFor()
    await button('加载更早消息').click()
    await panel.getByText('customer_info', { exact: false }).first().waitFor()
    assert.equal(pages, 2)
    await panel.getByText('再次引用').first().click()
    assert.equal(await page.locator('.draft-resource').count(), 1)
    assert.ok(await panel.getByText('已引用', { exact: true }).isDisabled())
    await panel.getByText('展开全部', { exact: true }).first().click()
    const lastProduct = panel.getByText('查看代码').last()
    await lastProduct.scrollIntoViewIfNeeded()
    const position = await panel.locator('.detailbody').evaluate((el) => el.scrollTop)
    await lastProduct.click()
    await panel.getByText('返回总览').press('Enter')
    assert.equal(await panel.getByText('查看代码').count(), 5)
    assert.equal(await panel.locator('.detailbody').evaluate((el) => el.scrollTop), position)
    assert.equal(await page.evaluate(() => document.activeElement.textContent.trim()), '查看代码')
    await page.getByRole('tab', { name: '会话总览' }).press('ArrowRight')
    await page.getByRole('switch', { name: '使用长期记忆' }).click()
    await page.getByRole('tab', { name: '记忆设置' }).press('ArrowLeft')
    assert.ok(await panel.getByText('查看代码').first().isVisible())
    const grab = panel.locator('.resize')
    const box = await grab.boundingBox()
    await page.mouse.move(box.x + 2, box.y + 20)
    await page.mouse.down()
    await page.mouse.move(box.x - 60, box.y + 20)
    await page.mouse.up()
    assert.ok((await panel.boundingBox()).width > 420)
    if (process.env.SHOTS) await panel.screenshot({ path: process.env.SHOTS + '/panel-overview.png' })
    await page.locator('.assistant .subtle').filter({ hasText: '客户清洗检查脚本4.sql' }).click()
    assert.equal(await panel.getByLabel('代码编辑器').inputValue(), 'SELECT 4')
    await panel.getByText('返回总览').press('Enter')
    assert.equal(await page.evaluate(() => document.activeElement.textContent.trim()), '会话总览')
    await page.locator('.assistant .subtle').filter({ hasText: '客户清洗检查脚本4.sql' }).click()
    await page.getByRole('tab', { name: '会话总览' }).press('Enter')
    await panel.getByText('返回总览').waitFor({ state: 'hidden' })
    const input = page.getByLabel('消息输入')
    await input.fill('核对客户数据')
    await input.press('Enter')
    await page.getByText(/发送失败，输入已保留/).waitFor()
    assert.equal(await input.inputValue(), '核对客户数据')
    assert.equal(await page.locator('.draft-resource').count(), 1)
    await input.press('Enter')
    await page.locator('.entry .stop:enabled').waitFor()
    assert.equal(await input.inputValue(), '')
    assert.equal(await page.locator('.draft-resource').count(), 0)
    await panel.getByText('再次引用').waitFor()
    console.log('PASS draft retained on failure and cleared on success, chat detail return, resizing')
    console.log('PASS 101 messages, retry, re-reference, expanded list, restore focus and keyboard tabs')
    await button('切换全屏').click()
    await page.locator('.govern.wide .stage[inert]').waitFor()
    await page.keyboard.press('Tab')
    assert.ok(await panel.evaluate((el) => el.contains(document.activeElement)))
    await button('切换全屏').click()
    await page.setViewportSize({ width: 390, height: 844 })
    await page.emulateMedia({ reducedMotion: 'reduce' })
    await page.locator('.stage[inert]').waitFor()
    await page.locator('.govern .shade').waitFor({ state: 'hidden' })
    await button('切换全屏').click()
    await page.locator('.govern.wide').waitFor()
    await button('切换全屏').click()
    assert.ok(
      await panel.evaluate(
        (el) => el.scrollWidth <= el.clientWidth && el.querySelector('.detailbody').scrollWidth <= el.clientWidth,
      ),
    )
    await page.setViewportSize({ width: 1400, height: 820 })
    await page.locator('.stage:not([inert])').waitFor()
    await show('C')
    await panel.getByText('等待生成步骤').waitFor()
    await panel.getByText('缺少可访问的文件引用').waitFor()
    await panel.getByText('打开画布').waitFor()
    await panel.getByText('操作记录').press('Enter')
    await panel.getByText('查看回执').click()
    await panel.getByText('操作编号 op-create').waitFor()
    await Promise.all([
      page.waitForRequest('**/tasks/instances/17/logs'),
      panel.getByRole('button', { name: '查看实例' }).click(),
    ])
    assert.equal(new URL(page.url()).pathname, '/pipelines')
    console.log('PASS zero steps, missing attachment reference, created entity, receipt and instance #17')
    assert.deepEqual(errors, [])
    console.log('PASS full screen and narrow screen')
  } catch (e) {
    console.error(errors, (await page.locator('body').innerText()).slice(-850))
    await page.screenshot({ path: '/tmp/session-panel-error.png' })
    throw e
  } finally {
    // Playwright may forward unresolved routes to the real server during teardown.
    await Promise.allSettled(streams.map(stream => stream.abort()))
    await browser.close()
  }
})().catch((e) => {
  console.error(e)
  process.exitCode = 1
})
