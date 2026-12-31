// Run with the development server: CHAT_URL=http://127.0.0.1:5173 node tests/assistant-page.cjs
// Fixture traffic is fulfilled in Chrome. No backend calls, model requests, or saved workflow edits.
const { chromium } = require('playwright-core')
const assert = require('node:assert/strict')

;(async () => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome' })
  const page = await browser.newPage({
    baseURL: process.env.CHAT_URL || 'http://127.0.0.1:5173',
    viewport: { width: 1680, height: 940 },
  })
  const errors = []
  page.setDefaultTimeout(10000)
  page.on('pageerror', (error) => errors.push(error.message))
  const chip = page.locator('.entry .page-chip')
  const panel = page.locator('.inspector')
  const open = () => page.getByLabel('会话面板', { exact: true }).click()
  const close = () => page.getByLabel('关闭会话面板').click()
  const expectText = async (locator, text) => locator.filter({ hasText: text }).waitFor()
  const fixture = {
    '/files': [{ id: 993, name: '平台延迟.csv' }],
    '/datasources': [{ id: 30, name: '治理库', dsType: 'MYSQL' }],
    '/auth/me': { userId: 1, roles: ['WORKSPACE'] },
    '/ai/v2/models': { items: [{ modelId: 'fixture', displayName: '测试模型' }] },
    '/ai/v2/conversations': { items: [], nextCursor: '' },
    '/ai/v2/projects': { items: [] },
    '/ai/v2/files': { fileRef: 'demo', resourceRef: 'file:991', status: 'ready' },
    '/etl/operators': [
      { category: 'transform', operators: [{ operatorKey: 'transform', name: '字段转换', params: [] }] },
    ],
    '/etl/pipelines/74': { name: '旧版客户清洗', dag: { nodes: [], edges: [] } },
    '/etl/pipelines/75': {
      name: '客户数据清洗',
      dag: {
        nodes: [{ id: 'field', label: '字段转换', operatorKey: 'transform', position: { x: 80, y: 140 } }],
        edges: [],
      },
    },
  }
  const csv = Buffer.from('地区,人数\n成都,17\n')
  const submissions = []
  const acceptRetry = Promise.withResolvers()
  const releasePlatform = Promise.withResolvers()
  let holdUpload = false
  const releaseUpload = Promise.withResolvers()
  await page.route('**://*/api/**', async (route) => {
    const path = new URL(route.request().url()).pathname.slice(4)
    if (path.endsWith('/panel-capabilities')) return route.fulfill({ status: 404 })
    if (path === '/ai/v2/files' && route.request().headers()['content-type']?.includes('application/json')) {
      await releasePlatform.promise
      return route.fulfill({ json: { data: { fileRef: 'platform', resourceRef: 'file:993' } } })
    }
    if (path === '/ai/v2/files' && holdUpload) {
      await releaseUpload.promise
      return route.fulfill({ json: { data: { fileRef: 'late', resourceRef: 'file:992' } } })
    }
    if (path === '/ai/v2/conversations/demo/messages') {
      const targets = [74, 75].map((id) => ({
        kind: 'resource_ref',
        resourceType: 'etl_pipeline',
        id: String(id),
        label: '清洗流程 ' + id,
      }))
      targets.push(
        { kind: 'resource_ref', resourceType: 'datasource', id: '30', label: '治理库' },
        { kind: 'resource_ref', resourceType: 'etl_pipeline', id: '76', label: '已移除流程', stale: true },
      )
      return route.fulfill({
        json: {
          data: { items: [{ id: 'past', role: 'user', ordinal: 1, body: '之前的流程', artifacts: targets }] },
        },
      })
    }
    if (path === '/ai/v2/conversations' && route.request().method() === 'POST') {
      return route.fulfill({ json: { data: { id: 'demo', title: '核对客户分布' } } })
    }
    if (path === '/ai/v2/conversations/demo/runs') {
      submissions.push(route.request().postDataJSON())
      if (submissions.length === 2) return route.fulfill({ status: 410, json: { message: '附件引用已过期' } })
      if (submissions.length === 3) return route.fulfill({ status: 403, json: { message: '附件引用不存在或无权使用' } })
      if (submissions.length === 4) await acceptRetry.promise
      return submissions.length === 1
        ? route.fulfill({ status: 503, json: { message: '模拟提交失败' } })
        : route.fulfill({ json: { data: { runId: 'demo-run' } } })
    }
    if (path.endsWith('/commands') || path.endsWith('/events'))
      return route.fulfill({ contentType: 'text/event-stream', body: '' })
    if (path === '/files/991/download') return route.fulfill({ contentType: 'text/csv', body: csv })
    if (path === '/ai/v2/pages')
      return route.fulfill({ json: { pageRef: 'test-' + route.request().postDataJSON().routeKey } })
    return route.fulfill({ json: { code: 0, data: fixture[path] ?? [] } })
  })
  try {
    await page.goto('/assistant')
    await open()
    assert.equal(await chip.count(), 0)
    assert.doesNotMatch(await panel.innerText(), /assistant\.home|关联当前页面/)
    await close()
    await page
      .locator('.entry input[type=file]')
      .setInputFiles({ name: '客户分布.csv', mimeType: 'text/csv', buffer: csv })
    await page.getByRole('button', { name: '客户分布.csv' }).click()
    await panel.getByText('成都', { exact: true }).waitFor()
    await close()
    await page.getByLabel('移除附件').click()
    assert.doesNotMatch(await page.locator('.entry').innerText(), /客户分布/)
    await page.locator('.entry textarea').fill('@')
    await page.locator('.rp-row-main').click()
    await page.locator('.rp-done').click()
    await page.getByLabel('查看引用 治理库').click()
    await page.locator('.draft-preview').waitFor()
    await page.getByLabel('移除引用 治理库').click()
    assert.doesNotMatch(await page.locator('.entry').innerText(), /治理库/)
    console.log('PASS assistant home and draft attachment/resource preview and removal')

    const input = page.locator('.entry textarea')
    await input.fill('@')
    await page.locator('.rp-row-main').click()
    await page.locator('.rp-done').click()
    await page
      .locator('.entry input[type=file]')
      .setInputFiles({ name: '客户分布.csv', mimeType: 'text/csv', buffer: csv })
    await page.getByLabel('移除附件').waitFor()
    await input.fill('核对客户分布')
    await page.getByLabel('发送', { exact: true }).click()
    await expectText(page.locator('.notice'), '发送失败')
    for (const reason of ['附件引用已过期', '附件不存在或无权使用']) {
      await page.getByLabel('发送', { exact: true }).click()
      await expectText(page.locator('.notice'), reason)
    }
    assert.equal(await input.inputValue(), '核对客户分布')
    await expectText(page.locator('.chips'), '客户分布.csv')
    await expectText(page.locator('.chips'), '治理库')
    await page.getByLabel('发送', { exact: true }).click()
    await page.getByLabel('正在启动').waitFor()
    holdUpload = true
    await page
      .locator('.entry input[type=file]')
      .setInputFiles({ name: '迟到的附件.csv', mimeType: 'text/csv', buffer: csv })
    await expectText(page.locator('.chips'), '迟到的附件')
    acceptRetry.resolve()
    await page.getByLabel('停止生成').waitFor()
    assert.equal(await input.inputValue(), '')
    assert.doesNotMatch(await page.locator('.chips').innerText(), /治理库|客户分布/)
    assert.deepEqual(
      submissions.map((item) => item.fileRefs),
      [['demo'], ['demo'], ['demo'], ['demo']],
    )
    assert.deepEqual(
      submissions.map((item) => item.resourceRefs[0].label),
      ['治理库', '治理库', '治理库', '治理库'],
    )
    await open()
    await expectText(panel, '治理库')
    await expectText(panel, '客户分布.csv')
    console.log('PASS submission failure retains the draft and successful retry moves references into history')

    await close()
    await expectText(page.locator('.chips'), '迟到的附件')
    await page.locator('.start').click()
    await input.fill('另一段会话')
    assert.doesNotMatch(await page.locator('.chips').innerText(), /迟到的附件/)
    assert.ok(await page.getByLabel('发送', { exact: true }).isEnabled())
    releaseUpload.resolve()
    await page.locator('.historyrow>button').filter({ hasText: '核对客户分布' }).first().click()
    await page.locator('.chips button').filter({ hasText: '迟到的附件.csv' }).waitFor()
    console.log('PASS a pending upload belongs only to its original conversation')

    assert.ok(await page.locator('.res-pill').filter({ hasText: '已移除流程' }).isDisabled())
    const resource = page.locator('.res-pill').filter({ hasText: '治理库' })
    await resource.click()
    await expectText(panel, 'MYSQL')
    assert.equal(new URL(page.url()).pathname, '/assistant')
    await close()
    await page.locator('.res-pill:focus').waitFor()
    assert.ok(await resource.evaluate((el) => el === document.activeElement))
    console.log('PASS direct historical resource details, stale target and focus restoration')

    await page.getByLabel('添加附件或资源').click()
    await page.getByText('选择平台文件', { exact: true }).click()
    const registered = page.waitForResponse('**/ai/v2/files')
    await Promise.all([
      page.waitForRequest('**/ai/v2/files'),
      page.locator('.rp-row.kind-file .rp-row-main').click(),
    ])
    await page.locator('.resource-picker-modal:visible .ant-modal-close').click()
    await page.locator('.start').click()
    releasePlatform.resolve()
    await registered
    await page.evaluate(() => new Promise((done) => requestAnimationFrame(() => requestAnimationFrame(done))))
    assert.doesNotMatch(await page.locator('.chips').innerText(), /平台延迟/)
    await page.locator('.historyrow>button').filter({ hasText: '核对客户分布' }).first().click()
    await expectText(page.locator('.chips'), '平台延迟.csv')
    console.log('PASS a delayed platform file registration returns to its original draft')

    await page.goto('/pipelines/etl/74')
    await page.getByTestId('ai-header-trigger').click()
    await expectText(chip, '旧版客户清洗')
    await open()
    const jump = (id) =>
      panel
        .locator('.ov-line')
        .filter({ hasText: '清洗流程 ' + id })
        .getByText('打开画布')
        .click()
    await jump(75)
    await page.waitForURL('**/pipelines/etl/75')
    await page.waitForFunction(
      () => document.querySelector('.inline-title-input')?.value === '客户数据清洗',
      undefined,
      { timeout: 3500 },
    )
    await expectText(chip, '客户数据清洗')
    await chip.click()
    assert.equal(await chip.getAttribute('aria-pressed'), 'false')
    await open()
    const toggle = panel.getByLabel('关联当前页面')
    assert.equal(await toggle.isChecked(), false)
    await toggle.check()
    assert.equal(await chip.getAttribute('aria-pressed'), 'true')
    await expectText(panel, '客户数据清洗')
    await page.locator('.vue-flow__node').first().click()
    await expectText(panel, '已选中“字段转换”')
    await page.locator('#node-name-field').fill('提取手机号')
    await page.locator('.inline-title-input').fill('客户手机号清洗')
    for (const target of [chip, panel]) {
      await expectText(target, '客户手机号清洗')
      await expectText(target, '已选中“提取手机号”')
      assert.doesNotMatch(await target.innerText(), /etl:75/)
    }
    await page.locator('.vue-flow__pane').click({ position: { x: 64, y: 128 } })
    for (const target of [chip, panel]) assert.doesNotMatch(await target.innerText(), /已选中/)
    await close()
    await open()
    await expectText(panel, '客户手机号清洗')
    await panel.getByRole('button', { name: '展开全部' }).click()
    await jump(74)
    await page.getByRole('button', { name: '留在当前流程' }).click()
    assert.ok(page.url().endsWith('/pipelines/etl/75'))
    assert.equal(await page.locator('.inline-title-input').inputValue(), '客户手机号清洗')
    if (!(await panel.isVisible())) await open()
    console.log('PASS canvas replacement loads its own graph, cancelling a switch preserves edits')
    await page.locator('.app-workspace .ant-menu-item').filter({ hasText: '数据源管理' }).first().click()
    for (const target of [chip, panel]) {
      await expectText(target, '数据源管理')
      assert.doesNotMatch(await target.innerText(), /客户手机号清洗/)
    }
    assert.deepEqual(errors, [])
    console.log('PASS compact canvas association, selection, edits, deselection and reopen')

    const restore = Promise.withResolvers()
    await page.route('**/api/ai/v2/models', async (route) => {
      await restore.promise
      await route.fallback()
    }, { times: 1 })
    await page.goto('/assistant')
    await open()
    restore.resolve()
    await expectText(panel, '清洗流程 75')
    console.log('PASS overview opened before session restoration stays visible')
  } catch (error) {
    console.error(errors, (await page.locator('body').innerText()).slice(-1200))
    throw error
  } finally {
    await browser.close()
  }
})()
