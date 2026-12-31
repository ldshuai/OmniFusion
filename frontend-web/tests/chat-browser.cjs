// Run against a local shared workspace. No external model requests or business writes by default.
const { chromium } = require('playwright-core')
const assert = require('node:assert/strict')
;(async () => {
  const url = process.env.CHAT_URL || 'http://127.0.0.1:18080'
  const browser = await chromium.launch({
    executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome',
    headless: true,
  })
  const page = await browser.newPage({ viewport: { width: 1366, height: 850 } })
  page.setDefaultTimeout(12000)
  const errors = []
  page.on('pageerror', (e) => errors.push(e.message))
  const first = (selector) => page.locator(selector).first()
  const click = (selector) => first(selector).click()
  const input = first('.entry textarea')
  const snap = async (name) => {
    if (process.env.SHOTS) await page.screenshot({ path: process.env.SHOTS + '/' + name + '.png' })
  }
  try {
    await page.goto(url + '/assistant', { waitUntil: 'domcontentloaded' })
    await first('.start').waitFor()
    await first('.model:not(:text("暂不可用"))').or(first('.entrybar .ant-select')).first().waitFor()
    await snap('welcome')
    await click('.suggest')
    assert.match(await input.inputValue(), /ETL/)
    await input.fill('')
    await input.press('/')
    const skill = first('.choices > button:has(b)')
    await skill.hover()
    const checkSkillColors = async () => {
      const colors = await skill.evaluate(el => [
        getComputedStyle(el).backgroundColor,
        getComputedStyle(el.querySelector('b')).color,
        getComputedStyle(el.querySelector('small')).color,
      ])
      assert.deepEqual(colors, ['rgba(255, 255, 255, 0.08)', 'rgb(237, 237, 239)', 'rgb(161, 161, 170)'])
    }
    await checkSkillColors()
    await snap('skill-hover')
    await page.mouse.move(1, 1)
    await first('.resource-modal input').press('Tab')
    await skill.locator('b').waitFor()
    assert.ok(await skill.evaluate(el => el.matches(':focus-visible') && getComputedStyle(el).outlineStyle === 'solid'))
    await checkSkillColors()
    await snap('skill-focus')
    await page.keyboard.press('Escape')
    await skill.waitFor({ state: 'hidden' })
    console.log('PASS slash skill hover and keyboard focus')
    await click('.entrybar .add')
    await click('.ant-dropdown:visible .ant-dropdown-menu-item:has-text("可用工具")')
    await skill.hover()
    await checkSkillColors()
    await page.keyboard.press('Escape')
    await skill.waitFor({ state: 'hidden' })
    await click('.entrybar .subtle')
    await first('.choices button').waitFor()
    assert.ok((await page.locator('.choices button').count()) > 0)
    await click('.choices button')
    await click('.chips button[aria-label^="移除"]')
    await input.fill('')
    await input.press('@')
    await first('.rp-row-main').waitFor()
    const resource = first('.rp-row-main')
    await resource.hover()
    await page.waitForFunction(() => getComputedStyle(document.querySelector('.rp-row')).backgroundColor === 'rgba(148, 163, 184, 0.1)')
    const tableLink = first('.rp-drill')
    await tableLink.hover()
    await page.waitForFunction(() => getComputedStyle(document.querySelector('.rp-drill')).color === 'rgb(56, 189, 248)', null, { timeout: 2000 })
    await resource.click()
    await click('.rp-done')
    await click('.chips button[aria-label^="移除"]')
    console.log('PASS suggestions, skill picker, resource picker')
    // Browser-only fixtures keep the shared file library and run history unchanged.
    const csv = Buffer.from('city,count\n成都,17\n')
    await page.route('**/api/ai/v2/files', route => route.fulfill({
      json: { code: 0, data: { fileRef: 'test', resourceRef: 'file:999999999', status: 'ready' } },
    }))
    await page.route('**/api/files/999999999/download', route => route.fulfill({ contentType: 'text/csv', body: csv }))
    await first('.entry input[type=file]').setInputFiles({ name: 'preview.csv', mimeType: 'text/csv', buffer: csv })
    await click('.chips span>button:has-text("preview.csv")')
    await first('.inspector td:has-text("成都")').waitFor()
    const [download] = await Promise.all([page.waitForEvent('download'), click('.inspector button:has-text("下载文件")')])
    assert.deepEqual(await require('node:fs/promises').readFile(await download.path()), csv)
    await click('[aria-label="关闭会话面板"]')
    await click('.chips span>button:last-child')
    console.log('PASS CSV preview and download (fixture)')
    if (await page.locator('.historyrow:not([class*="proj-"])').count()) {
      // A new conversation can be empty after a rejected or cancelled first submission.
      // Select an actual answered conversation before asserting the prose survives reload.
      const history = await (await page.request.get(url + '/api/ai/v2/conversations')).json()
      let answered
      for (const row of history.data.items.filter(c => !c.projectId && !c.archived)) {
        const button = page.getByRole('button', { name: row.title, exact: true })
        if (await button.count() !== 1) continue
        const messages = await (await page.request.get(url + '/api/ai/v2/conversations/' + row.id + '/messages')).json()
        if (messages.data.items.some(m => m.role === 'assistant' && m.body?.trim())) {
          answered = button
          break
        }
      }
      assert.ok(answered, 'Draft isolation needs a uniquely titled conversation with an assistant answer')
      await input.fill('独立草稿')
      await answered.click()
      await first('.prose').waitFor()
      await page.reload({ waitUntil: 'domcontentloaded' })
      await first('.prose').waitFor()
      await click('.start')
      await input.fill('独立草稿')
      await answered.click()
      await first('.prose').waitFor()
      await click('.start')
      assert.equal(await input.inputValue(), '独立草稿')
      console.log('PASS reload and draft isolation')
    }
    let facts = [
      { id: 'a', content: '数据质量报告按月汇总，优先展示缺失率与重复率。', category: '偏好' },
      { id: 'b', content: '业务时间统一使用北京时间。', category: '约定' },
    ]
    await page.route('**/api/ai/v2/memory**', route => {
      const req = route.request()
      const id = req.url().split('/').pop()
      if (req.method() === 'PATCH') facts.find(f => f.id === id).content = req.postDataJSON().text
      if (req.method() === 'DELETE') facts = id === 'memory' ? [] : facts.filter(f => f.id !== id)
      return route.fulfill({ json: { code: 0, data: { supported: true, enabled: true, facts } } })
    })
    await click('.railfoot button:has-text("记忆设置")')
    await first('.memory-fact').waitFor()
    assert.equal(await page.locator('.memory-fact').count(), 2)
    assert.ok((await first('.stage').boundingBox()).width < 900)
    await input.fill('面板打开时可以继续输入')
    await input.fill('')
    await snap('memory')
    await click('.memory-switch')
    assert.equal(await first('.memory-switch').getAttribute('aria-checked'), 'false')
    await click('.memory-switch')
    await first('.memory-body input').fill('数据质量')
    await click('.memory-fact button:has-text("编辑")')
    await first('.memory-fact textarea').fill('数据质量按周汇总')
    await click('.panel-tabs button:has-text("会话总览")')
    await first('[aria-label="会话总览"]:visible').waitFor()
    await click('.panel-tabs button:has-text("记忆设置")')
    assert.equal(await first('.memory-fact textarea').inputValue(), '数据质量按周汇总')
    assert.equal(await first('.memory-body input').inputValue(), '数据质量')
    await click('.memory-fact button:has-text("保存")')
    await first('.memory-fact p:has-text("数据质量按周汇总")').waitFor()
    await click('.memory-fact button:has-text("删除")')
    await click('.memory-confirm .danger')
    await first('.memory-status:has-text("没有匹配")').waitFor()
    await click('.memory-status button')
    await click('.memory-heading button')
    await click('.memory-confirm .danger')
    await first('.memory-status:has-text("暂无长期记忆")').waitFor()
    await click('[aria-label="关闭记忆设置"]')
    await click('.railfoot a[href="/datasources"]')
    await click('.ai-header-trigger')
    await first('.compact .entry textarea').waitFor()
    assert.equal(new URL(page.url()).pathname, '/datasources')
    await snap('sidebar')
    await click('[title="完整会话"]')
    await first('.govern:not(.compact) .entry').waitFor()
    console.log('PASS memory settings, business navigation, sidebar')
    if (process.env.CHAT_LIVE === '1') {
      await click('.start')
      await input.fill('当前离线 ETL 有哪些可用算子？按类别列出。')
      await click('.send')
      await first('.assistant .actions').waitFor({ timeout: 120000 })
      await click('.summary')
      await click('.result')
      await first('.detailbody details').waitFor()
      assert.equal(await page.locator('.detailbody details').count(), 9)
      assert.equal(await page.locator('.detailbody details p').count(), 83)
      await click('.detailbody summary')
      await snap('operators')
      await click('[aria-label="关闭会话面板"]')
      await page.reload({ waitUntil: 'domcontentloaded' })
      await first('.result').waitFor()
      await click('[title="从这里创建分支"]')
      await page.locator('.topline b').filter({ hasText: '分支 ·' }).waitFor()
      console.log('PASS live ETL 83/83, turn history, native branch')
    }
    await click('.start')
    if (await page.locator('.historyrow:not([class*="proj-"])').count()) {
      const failure = { kind: 'tool.result', data: { tool: 'fixture', status: 'failed' } }
      const search = { kind: 'tool.result', data: { tool: 'tool_search', status: 'ok',
        data: { items: ['datasource_list'], count: 1 } } }
      const read = { kind: 'tool.result', data: { tool: 'read_file', status: 'ok', data: '读取内容 <b>示例</b>' } }
      const old = { kind: 'tool.result', data: { tool: 'ls', status: 'ok', data: { summary: '工具已返回结果' } } }
      const artifact = { kind: 'artifact', data: {
        nodes: [{ id: 'a', label: '读取' }, { id: 'b', label: '输出' }],
        edges: [{ source: 'a', target: 'b' }],
      } }
      await page.route('**/conversations/*/messages?*', route => route.fulfill({
        json: { code: 0, data: { items: [
          { id: 'q', ordinal: 1, role: 'user', body: '测试', turn: { state: 'failed', events: [failure, failure, search, read, old, artifact] } },
          { id: 'a', ordinal: 2, role: 'assistant', body: '流程预览' },
        ] } },
      }))
      await click('.historyrow:not([class*="proj-"])>button')
      await click('.summary')
      assert.equal(await page.locator('.activity .notice').count(), 1)
      await first('.timeline button:has-text("× 2")').waitFor()
      await click('.timeline button:has-text("查找可用工具")')
      assert.deepEqual(JSON.parse(await first('.detailbody pre').innerText()), search.data.data)
      await click('.timeline button:has-text("读取技能说明")')
      assert.equal(await first('.detailbody pre').innerText(), read.data.data)
      await click('.timeline button:has-text("查看文件目录")')
      await first('.detailbody p:has-text("未保存工具返回的原文")').waitFor()
      await click('.result')
      await first('.flow svg').waitFor()
      assert.ok(await first('.flow svg polyline').evaluate(line => line.getTotalLength() > 0))
      await snap('flow')
      assert.equal(await page.locator('.flow svg rect').count(), 2)
      await click('[aria-label="关闭会话面板"]')
      await click('.start')
      console.log('PASS error aggregation and historical DAG (fixture)')
    }
    await page.setViewportSize({ width: 390, height: 844 })
    await page.reload({ waitUntil: 'domcontentloaded' })
    await input.waitFor()
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 390)
    await snap('mobile')
    await click('[aria-label="展开会话列表"]')
    await click('.railfoot button:has-text("记忆设置")')
    await first('.memory-status').waitFor()
    assert.equal((await first('.inspector').boundingBox()).width, 390)
    await snap('mobile-memory')
    await click('[aria-label="关闭记忆设置"]')
    await page.setViewportSize({ width: 1366, height: 850 })
    await first('[aria-label="收起会话列表"]').waitFor()
    await click('.start')
    await page.route('**/api/ai/v2/conversations', route => route.request().method() === 'POST'
      ? route.fulfill({ json: { code: 0, data: { id: 'draft-fixture', title: '草稿测试' } } })
      : route.continue())
    let activeRun = null
    await page.route('**/conversations/draft-fixture/runs', route => {
      activeRun = { runId: 'tools-fixture', state: 'running', lastSeq: 0, partialBody: '' }
      return route.fulfill({ status: 202, json: { code: 0, data: {
        admission: 'started', status: 'placed', runId: activeRun.runId,
        eventsUrl: '/api/ai/v2/runs/tools-fixture/events', reused: false,
      } } })
    })
    await page.route('**/conversations/draft-fixture/messages*', route => route.fulfill({
      json: { code: 0, data: { activeRun, inboxRevision: activeRun ? 2 : 1,
        items: activeRun ? [{ id: 'q', ordinal: 1, role: 'user', body: '测试首次提问' }] : [] } },
    }))
    await page.route('**/conversations/draft-fixture/inbox*', route => route.fulfill({
      json: { code: 0, data: { items: [], activeRunId: activeRun?.runId, inboxRevision: activeRun ? 2 : 1 } },
    }))
    await page.route('**/api/ai/v2/runs/tools-fixture/events', route => route.fulfill({
      contentType: 'text/event-stream',
      body: [
        'id: 1', 'event: tool.started', 'data: {"tool":"read_file"}', '',
        'id: 2', 'event: tool.result', 'data: {"tool":"read_file","status":"ok","data":"技能文件正文"}', '', '',
      ].join('\n'),
    }))
    await click('.railfoot button:has-text("记忆设置")')
    await click('.memory-switch')
    await input.fill('测试首次提问')
    const run = page.waitForRequest('**/api/ai/v2/conversations/draft-fixture/runs')
    await input.press('Enter')
    assert.equal((await run).postDataJSON().page.withoutMemory, true)
    await first('.memory-switch').waitFor()
    await click('.activity .summary')
    await click('.timeline button:has-text("读取技能说明")')
    await first('.detailbody pre:has-text("技能文件正文")').waitFor()
    console.log('PASS live tool detail (fixture)')
    assert.deepEqual(errors, [])
    console.log('PASS mobile')
  } finally {
    await browser.close()
  }
})().catch((e) => {
  console.error(e.message)
  process.exitCode = 1
})
