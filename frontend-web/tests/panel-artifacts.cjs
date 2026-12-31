// Run against Vite. Browser fixtures exercise file handling without backend writes.
const { chromium } = require('playwright-core')
const assert = require('node:assert/strict')
const url = process.env.CHAT_URL || 'http://127.0.0.1:5173'
const csv = Buffer.from('字段,缺失数量\n手机,7\n')
const report = {
  kind: 'sql',
  artifactId: 'sql-1',
  name: '缺失统计.csv',
  mimeType: 'text/csv',
  sizeBytes: csv.length,
}
const plan = {
  id: 'p1', revision: 1, goal: '检验客户数据', state: 'failed', canContinue: false,
  steps: [
    {
      id: 'check', stepKey: 'check', state: 'failed', intent: { tool: 'quality_run_plan' },
      lastError: { code: 'BIZ_400', safeMessage: '检查字段为空', message: '内部异常信息' },
    },
    {
      id: 'query', stepKey: 'query', state: 'succeeded', intent: { title: '查询数量' },
      operationId: 'op-count', operationState: 'succeeded',
      resultSummary: { requestId: 'req-1', status: 'ok', data: { rows: [{ count: 82 }] } },
    },
  ],
}
const etl = 'omni_platform_etl_create_pipeline'
const files = [403, 404, 410].map((code) => ({
  name: '文件' + code + '.csv',
  kind: 'attachment',
  resourceRef: 'file:' + code,
}))
const turn = {
  events: [
    { kind: 'tool.result', data: {
      tool: 'omni_platform_sandbox_publish_outputs',
      data: { artifacts: [{ kind: 'gis', name: '区域.svg', artifactId: 'gis-1', mimeType: 'image/svg+xml', sizeBytes: 32 }] },
    } },
    { kind: 'artifact', data: report },
    { kind: 'tool.result', data: { tool: 'omni_platform_form_export_html',
      data: { templateId: 7, downloadUrl: '/api/form/templates/7/export/html' } } },
    {
      kind: 'tool.result',
      data: { tool: etl, operationId: 'abc', data: { id: 17, name: '客户清洗', summary: '已创建' } },
    },
    { kind: 'tool.result', data: { tool: 'omni_platform_etl_list_operators', data: { categories: [] } } },
  ],
  operations: [{ id: 'abc', tool: etl, state: 'succeeded', target: '客户清洗' }],
}
const items = [
  { id: 'u', role: 'user', ordinal: 1, body: '检查手机号', artifacts: files, turn },
  { id: 'a', role: 'assistant', ordinal: 2, body: '已完成统计', artifacts: [report] },
]

;(async () => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome' })
  const page = await browser.newPage({ viewport: { width: 1440, height: 900 } })
  const errors = []
  page.on('pageerror', (error) => errors.push(error.message))
  page.setDefaultTimeout(10000)
  const ok = (r, data) => r.fulfill({ json: { code: 0, data } })
  const panel = page.locator('.inspector')
  const overview = panel.locator('.overview')
  const back = () => panel.getByText('返回总览').click()
  await page.route(url + '/api/**', (r) => {
    const path = new URL(r.request().url()).pathname
    if (path.endsWith('/panel-capabilities')) return r.fulfill({ status: 404 })
    if (path.endsWith('/auth/me')) return ok(r, { roles: ['WORKSPACE'], userId: 1 })
    if (path.endsWith('/conversations'))
      return ok(r, { items: [{ id: 'test', title: '附件样本', updatedAt: new Date().toISOString() }] })
    if (path.endsWith('/messages')) return ok(r, { items, plan })
    if (path.endsWith('/models')) return ok(r, { items: [{ modelId: 'x', displayName: '模型' }] })
    if (path.endsWith('/tools')) return ok(r, [])
    if (path.endsWith('/templates/7/export-html'))
      return r.fulfill({ headers: { 'Content-Disposition': 'attachment; filename="offline_form_7.html"' }, body: 'template' })
    if (path.endsWith('/gis-1/download')) return r.fulfill({ status: 410 })
    if (path.endsWith('/sql-1/download'))
      return r.fulfill({ headers: { 'Content-Disposition': 'attachment' }, contentType: 'text/csv', body: csv })
    if (path.includes('/files/')) return r.fulfill({ status: Number(path.split('/')[3]) })
    return ok(r, { items: [] })
  })
  try {
    await page.goto(url + '/assistant', { waitUntil: 'domcontentloaded' })
    await page.locator('.historyrow>button').filter({ hasText: '附件样本' }).first().click()
    await page.getByLabel('会话面板', { exact: true }).click()
    await overview.getByText('缺失统计.csv').waitFor()
    assert.equal(await overview.getByText('缺失统计.csv').count(), 1)
    assert.doesNotMatch(await overview.innerText(), /算子目录|omni_platform/)
    for (const [i, text] of ['文件已过期', '文件不存在或已删除', '无权访问此文件'].entries()) {
      await overview.getByText('预览').nth(i).click()
      await panel.getByText(text).waitFor()
      await back()
    }
    await overview.getByText('检查字段为空').waitFor()
    assert.doesNotMatch(await overview.innerText(), /内部异常信息/)
    await overview.getByText('查看结果').click()
    await panel.getByRole('cell', { name: '82' }).waitFor()
    await back()
    await overview.getByText('预览').last().click()
    await panel.getByText(/offline_form_7.html/).waitFor()
    const [form] = await Promise.all([page.waitForEvent('download'), panel.getByText('下载文件').click()])
    assert.equal(form.suggestedFilename(), 'offline_form_7.html')
    await back()
    await overview.locator('.ov-line').filter({ hasText: '缺失统计.csv' }).getByText('预览').click()
    await panel.getByText('手机', { exact: true }).waitFor()
    const [download] = await Promise.all([page.waitForEvent('download'), panel.getByText('下载文件').click()])
    assert.deepEqual(await require('node:fs/promises').readFile(await download.path()), csv)
    await back()
    await overview.getByText('展开全部').click()
    await overview.locator('.ov-line').filter({ hasText: '区域.svg' }).getByText('预览').click()
    await panel.getByText('文件已过期').waitFor()
    await back()
    await overview.getByText('操作记录', { exact: true }).click()
    await overview.getByText('查看回执').click()
    await panel.getByText('操作编号 abc').waitFor()
    await back()
    assert.ok(await overview.getByText('查看回执').isVisible())
    await overview.getByText('打开画布').first().click()
    await page.waitForURL('**/pipelines/etl/17')
    assert.deepEqual(errors, [])
    console.log(
      'PASS safe step errors, result envelopes, form export, expired GIS artifact, status-specific file errors, deduplicated SQL preview and download, ETL operation receipt and target',
    )
  } finally {
    await browser.close()
  }
})().catch((error) => {
  console.error(error)
  process.exitCode = 1
})
