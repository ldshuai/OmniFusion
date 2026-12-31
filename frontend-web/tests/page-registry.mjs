// Run with node tests/page-registry.mjs. No backend or browser session required.
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { reactive } from 'vue'
import { createServer } from 'vite'

test('page association follows registered views and reactive canvas selection without polling', async (t) => {
  const server = await createServer({
    configFile: false,
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  })
  t.after(() => server.close())
  const globals = {
    window: { addEventListener() {} },
    localStorage: { getItem: () => null },
    sessionStorage: { getItem: () => 'test-tab' },
    BroadcastChannel: undefined,
  }
  for (const [name, value] of Object.entries(globals)) {
    const original = Object.getOwnPropertyDescriptor(globalThis, name)
    Object.defineProperty(globalThis, name, { configurable: true, value })
    t.after(() => (original ? Object.defineProperty(globalThis, name, original) : delete globalThis[name]))
  }

  const http = (await server.ssrLoadModule('/src/api/http.ts')).default
  const pages = await server.ssrLoadModule('/src/assistant/PageRegistry.ts')
  const {
    activePageDisplay: display,
    getActivePageDescriptor: descriptor,
    unregisterPageAdapter: unregister,
  } = pages
  const mutations = []
  const delayed = Promise.withResolvers()
  const pending = Promise.withResolvers()
  http.post = async (_, data) => {
    if (data.targetRef === 'slow') {
      pending.resolve()
      return delayed.promise
    }
    return { pageRef: 'registered-' + data.targetRef }
  }
  http.delete = async (path) => mutations.push(path)
  const oldFetch = globalThis.fetch
  globalThis.fetch = async () => new Response('')
  t.after(() => {
    globalThis.fetch = oldFetch
  })

  const canvas = reactive({ name: '客户清洗', selectedNodeId: '', selectedNodeLabel: '' })
  const mount = (routeKey, targetRef = routeKey) =>
    pages.registerPageAdapter({
      routeKey,
      targetRef,
      revision: 1,
      capabilities: [],
      getContext: () => canvas,
    })

  assert.equal(display.value, undefined)
  await mount('assistant.home')
  assert.equal(display.value, undefined)
  for (const [route, label] of Object.entries({
    'source.list': '数据源管理',
    'file.browser': '文件管理',
    'pipeline.hub': '采集与整编',
    'form.workbench': '数据填报',
    'quality.dashboard': '数据质量',
    'service.dev': '数据服务',
    'portal.product': '数据产品',
  })) {
    await mount(route)
    assert.deepEqual(display.value, { name: label, selection: '' })
  }
  for (const route of ['etl.canvas', 'realtime.canvas', 'spider.canvas']) {
    await mount(route)
    canvas.name = '客户清洗'
    assert.deepEqual(display.value, { name: '客户清洗', selection: '' })
    canvas.selectedNodeId = 'n:123'
    assert.equal(display.value.selection, '已选中节点')
    canvas.selectedNodeLabel = '字段转换'
    assert.equal(display.value.selection, '已选中“字段转换”')
    canvas.name = '订单清洗'
    canvas.selectedNodeLabel = '筛选'
    assert.deepEqual(display.value, { name: '订单清洗', selection: '已选中“筛选”' })
    assert.deepEqual(descriptor().selection, ['n:123'])
    assert.equal(descriptor().revision, 1)
    assert.ok(!('selectedNodeLabel' in descriptor()) && !('name' in descriptor()))
    canvas.selectedNodeId = ''
    canvas.selectedNodeLabel = ''
    assert.equal(display.value.selection, '')
    pages.setLocalPageRevision(2, 'next')
    assert.equal(descriptor().targetRef, 'next')
    assert.equal(descriptor().revision, 2)
  }

  const slow = mount('etl.canvas', 'slow')
  await pending.promise
  assert.equal(display.value, undefined)
  await mount('source.list')
  await unregister('etl.canvas')
  delayed.resolve({ pageRef: 'late-ref' })
  await slow
  assert.ok(mutations.includes('/ai/v2/pages/late-ref'))
  assert.equal(display.value.name, '数据源管理')
  await unregister('source.list')
  assert.equal(display.value, undefined)
  assert.equal(descriptor(), undefined)
})
