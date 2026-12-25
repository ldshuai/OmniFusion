// Run against a production build, with all HTTP and SSE responses local to this test.
const { chromium } = require('playwright-core')
const assert = require('node:assert/strict')
const path = require('node:path')
const web = process.env.GIS_WEB_DIST || path.resolve(__dirname, '../dist')
const png = require('node:fs').readFileSync(path.resolve(__dirname, '../../docs/evidence/gis-sandbox/phase-2-map.png'))
const files = [
  ['sites.gpkg', 'application/geopackage+sqlite3', Buffer.from('sample')],
  ['map.png', 'image/png', png],
  ['map.pdf', 'application/pdf', Buffer.from('%PDF-1.4\n%%EOF')],
]
const artifacts = files.map(([name, mimeType, bytes], index) => ({
  kind: 'gis', jobId: 'job1', artifactId: String(index), name, mimeType, sizeBytes: bytes.length,
}))
;(async () => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/google-chrome', headless: true })
  const page = await browser.newPage({ viewport: { width: 1300, height: 1200 } })
  page.setDefaultTimeout(10000)
  let delivered = false
  const cursors = []
  const errors = []
  page.on('pageerror', e => errors.push(e.message))
  await page.addInitScript(() => {
    localStorage.setItem('dc_token', 'test')
    localStorage.setItem('dc_user', JSON.stringify({ id: 1, username: 'test', roles: ['ADMIN'] }))
    sessionStorage.setItem('omni_ai_active_conv', 'one')
  })
  await page.route('**/*', async route => {
    const request = route.request()
    const url = new URL(request.url())
    const p = url.pathname
    if (url.hostname !== 'gis.test') return route.abort()
    if (!p.startsWith('/api/')) return route.fulfill({path:path.join(web,p === '/assistant' ? 'index.html' : p)})
    const ok = data => route.fulfill({ json: { code: 0, data } })
    if (p.endsWith('/auth/me')) return ok({userId:1,roles:['ADMIN']})
    if (p.endsWith('/models')) return ok({items:[{modelId:'local',displayName:'local'}]})
    if (p.endsWith('/conversations')) return ok({items:['one','two'].map(id=>({id,title:id,modelId:'local',updatedAt:new Date().toISOString()}))})
    if (p.endsWith('/messages')) {
      const first = p.includes('/one/')
      const items = [{id:'m1',ordinal:1,role:'user',body:first?'转换矢量数据':'第二个会话'}]
      if (first && delivered) items.push({id:'m2',ordinal:2,role:'assistant',body:'计算完成',artifacts})
      return ok({items,jobCursor:first?(delivered?4:1):undefined,jobs:first?[{jobId:'job1',execution_state:delivered?'succeeded':'running',delivery_state:delivered?'delivered':'pending_resume'}]:[]})
    }
    if (p.endsWith('/job-events')) {
      const cursor = request.headers()['last-event-id']
      cursors.push(cursor)
      let body = ': heartbeat\n\n'
      if (cursor === '1') body = 'id: 2\nevent: gis.job.completed\ndata: {"jobId":"job1","execution_state":"succeeded","delivery_state":"pending_resume"}\n\n'
      if (cursor === '2') {
        delivered = true
        body = 'id: 3\nevent: gis.job.resumed\ndata: {"jobId":"job1","execution_state":"succeeded","delivery_state":"resuming","resumeRunId":"resume"}\n\nid: 4\nevent: gis.job.delivered\ndata: {"jobId":"job1","execution_state":"succeeded","delivery_state":"delivered"}\n\n'
      }
      return route.fulfill({ contentType:'text/event-stream', body })
    }
    if (p.endsWith('/runs/resume/events')) return route.fulfill({contentType:'text/event-stream',body:'id: 1\nevent: run.done\ndata: {}\n\n'})
    if (p.endsWith('/download')) {
      assert.equal(request.headers().authorization, 'Bearer test')
      const [name, contentType, body] = files[Number(p.split('/').at(-2))]
      return route.fulfill({contentType,body,headers:{'Content-Disposition':'attachment; filename="'+name+'"'}})
    }
    return ok([])
  })
  try {
    await page.goto('http://gis.test/assistant')
    await page.getByText('计算完成，待发布').first().waitFor()
    assert.equal(await page.locator('.gis-file').count(),0)
    await page.locator('.gis-file').first().waitFor()
    assert.deepEqual(cursors.slice(0,2),['1','2'])
    assert.equal(await page.locator('.gis-file').count(),3)
    assert.equal(await page.locator('.gis-job').count(),0)
    await page.reload()
    await page.locator('.gis-file').first().waitFor()
    await page.locator('.gis-file img.thumb').evaluate(img => img.decode())
    if (process.env.GIS_SCREENSHOTS) {
      await page.screenshot({path:path.join(process.env.GIS_SCREENSHOTS, 'phase-7-history.png')})
    }
    const download=page.waitForEvent('download')
    await page.locator('.gis-file').first().getByText('下载').click()
    assert.equal((await download).suggestedFilename(),'sites.gpkg')
    for (const [index,selector] of [[1,'img'],[2,'iframe']]) {
      await page.locator('.gis-file').nth(index).getByRole('button', {name:index === 1 ? '查看大图' : '预览'}).click()
      await page.locator('.ant-modal '+selector+'[src^="blob:"]').waitFor()
      await page.locator('.ant-modal-close:visible').click()
      await page.locator('.ant-modal:visible').waitFor({state:'hidden'})
    }
    await page.locator('button[title="two"]').first().click()
    await page.getByText('第二个会话').waitFor()
    assert.equal(await page.locator('.gis-file').count(),0)
    const count=cursors.length
    await page.waitForTimeout(1300)
    assert.equal(cursors.length,count)
    assert.deepEqual(errors,[])
    console.log('GIS chat replay, history, download, preview and switching passed')
  } catch(e) {
    console.error(errors, cursors, (await page.locator('body').innerText()).slice(0,400))
    throw e
  } finally { await browser.close() }
})().catch(e=>{console.error(e);process.exitCode=1})
