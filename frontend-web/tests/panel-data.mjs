// Run with Node >= 22.18: node --test tests/panel-data.mjs
import { test } from 'node:test'
import assert from 'node:assert/strict'
import {
  panelData,
  productType,
  completedSteps,
  stateText,
  businessTarget,
  fileDetail,
  instanceId,
  filePath,
  legacySummary,
} from '../src/assistant/chat/panelData.ts'

const user = (ordinal, artifacts, turn) => ({ role: 'user', id: 'u' + ordinal, ordinal, artifacts, turn })
const assistant = (ordinal, artifacts) => ({ role: 'assistant', id: 'a' + ordinal, ordinal, artifacts })
const result = (tool, data, operationId, status = 'ok') => ({
  kind: 'tool.result',
  data: { tool: 'omni_platform_' + tool, data, operationId, status },
})

test('deduplication and recency respect message role, table parent and submission state', () => {
  const table = { kind: 'resource_ref', resourceType: 'table', parentId: '11', id: 'customer', label: 'a.customer' }
  const file = { fileRef: 'user-1', name: '客户.csv' }
  const data = panelData([
    user(1, [table, file]),
    user(3, [{ ...table, parentId: '12', label: 'b.customer' }]),
    user(5, [
      { ...table, stale: true },
      { fileRef: 'user-1', resourceRef: 'file:1' },
    ]),
    { ...user(7, [{ ...table, parentId: '13' }, { fileRef: 'draft' }]), pending: true },
  ])
  assert.equal(data.products.length, 0)
  assert.equal(data.resources.length, 2)
  assert.equal(data.resources[0].stale, true)
  assert.equal(data.resources[1].label, 'b.customer')
  assert.equal(data.files.length, 1)
  assert.equal(data.files[0].name, '客户.csv')
  assert.equal(filePath(data.files[0]), '/api/files/1/download')
})

test('events and messages use all file aliases, preserve versions, and never deduplicate by name', () => {
  const gis = { artifactId: 'map', name: '地图.svg', kind: 'gis' }
  const sql = { artifactId: 'sql', name: '结果.csv', kind: 'sql' }
  const platform = { resourceRef: 'file:8', version: 1, name: '统计.csv' }
  const data = panelData([
    user(1, [], { events: [gis, sql, platform].map((data) => ({ kind: 'artifact', data })) }),
    assistant(2, [gis, sql, platform, { ...platform, version: 2 }]),
    assistant(3, [
      { name: '脚本', sql: 'select 1' },
      { name: '脚本', sql: 'select 2' },
    ]),
  ])
  assert.equal(data.products.length, 6)
  assert.equal(fileDetail(data.products[0]).code, 'select 2')
  assert.equal(data.products[2].version, 2)
  assert.equal(fileDetail(data.products[4]).file.artifactId, 'sql')
  assert.equal(fileDetail(data.products[5]).file.artifactId, 'map')
})

test('only reusable outputs enter products, operation summaries use the durable state', () => {
  const data = panelData([
    user(1, [], {
      events: [
        result('etl_list_operators', { items: [] }),
        result('etl_get_pipeline', { id: 1, name: '查询' }),
        result('etl_create_pipeline', { id: 2, name: '清洗', summary: '成功' }, 'create'),
        result('etl_run_pipeline', { summary: '工具已返回结果' }, 'run'),
        result('quality_create_plan', { id: 4 }, 'failed', 'failed'),
      ],
      operations: [{ id: 'run', state: 'unknown', instanceRef: 'task:9', tool: 'etl_run_pipeline' }],
    }),
  ])
  assert.equal(data.operations.length, 3)
  assert.equal(data.operations[1].status, 'unknown')
  assert.equal(data.operations[1].data, undefined)
  assert.equal(instanceId(data.operations[1].receipt.instanceRef), 9)
  assert.equal(data.products.length, 1)
  assert.equal(data.products[0].name, '清洗')
  assert.equal(businessTarget(data.products[0]).path, '/pipelines/etl/2')
  assert.equal(legacySummary({ summary: '工具已返回结果', id: 1 }), false)
})

test('navigation and downloads are restricted to recognized concrete targets', () => {
  assert.equal(businessTarget({ kind: 'etl_pipeline', id: '../untrusted' }), undefined)
  assert.equal(filePath({ downloadUrl: 'https://external.invalid/download' }), undefined)
  assert.equal(filePath({ downloadUrl: '/api/files/10/delete' }), undefined)
  assert.equal(
    filePath({ downloadUrl: '/api/quality/reports/10/errors/export' }),
    '/api/quality/errors/export?reportId=10',
  )
  assert.equal(instanceId('stream:11'), undefined)
})

test('only successful steps count, unknown states use a safe label', () => {
  assert.equal(completedSteps({ steps: [] }), 0)
  const steps = ['succeeded', 'failed', 'cancelled', 'done', 'completed', 'accepted', 'unknown'].map((state) => ({
    state,
  }))
  assert.equal(completedSteps({ steps }), 3)
  assert.equal(stateText('planned'), '待执行')
  assert.equal(stateText('unknown'), '结果待确认')
  assert.equal(stateText('new-state'), '状态待更新')
})

test('publication arrays, events and assistant files merge while preserving incomplete metadata', () => {
  const gis = { kind: 'gis', artifactId: 'map', name: '地图.svg', sizeBytes: 8192 }
  const sql = { kind: 'sql', artifactId: 'csv', name: '检查.csv' }
  const resource = { kind: 'resource_ref', resourceType: 'table', id: 'users', parentId: '7' }
  const data = panelData([
    user(4, [resource]),
    assistant(3, [{ artifactId: 'map' }]),
    user(1, [{ ...resource, label: '客户表' }], {
      events: [
        result('sql_publish_outputs', { artifacts: [sql], count: 1 }),
        result('sandbox_publish_outputs', { artifacts: [gis] }),
        { kind: 'artifact', data: { ...gis, mimeType: 'image/svg+xml' } },
        result('query', { artifacts: [{ kind: 'sql', artifactId: 'read-only' }] }),
      ],
    }),
  ])
  assert.equal(data.resources[0].label, '客户表')
  assert.equal(data.products.length, 2)
  assert.equal(data.products[0].ordinal, 3)
  assert.equal(data.products[0].sizeBytes, 8192)
  assert.equal(data.products[0].mimeType, 'image/svg+xml')
  assert.equal(data.products[1].name, '检查.csv')
})

test('controller routes resolve concrete exports, reports and error files stay separate', () => {
  const data = panelData([
    user(1, [], {
      events: [
        result('quality_run_plan', { reportId: 11, planName: '客户质量检查' }),
        result('quality_export_errors', { reportId: 11, downloadUrl: '/api/quality/reports/11/errors/export' }),
        result('form_export_excel', { templateId: 7, downloadUrl: '/api/form/templates/7/export/excel' }),
        result('form_create_task', { id: 7, title: '每周填报' }),
        result('service_export_call_logs', { sizeBytes: 500, downloadUrl: '/api/service/monitor/call-logs/export' }),
      ],
    }),
  ])
  assert.equal(data.products.length, 5)
  assert.equal(filePath(data.products[0]), undefined)
  assert.equal(data.products[1].name, '每周填报')
  assert.equal(filePath(data.products[2]), '/api/form/templates/7/export-excel')
  assert.equal(filePath(data.products[3]), '/api/quality/errors/export?reportId=11')
  assert.equal(businessTarget(data.products[4]).path, '/quality?reportId=11')
  assert.equal(data.products[4].name, '客户质量检查')
})

test('duplicate tool events do not override durable failures or create phantom deliverables', () => {
  const event = result('etl_create_pipeline', { id: 4 }, 'failed')
  const data = panelData([
    user(1, [], {
      events: [event, event],
      operations: [{ id: 'failed', state: 'failed', tool: 'etl_create_pipeline' }],
    }),
  ])
  assert.equal(data.products.length, 0)
  assert.equal(data.operations.length, 1)
  assert.equal(data.operations[0].status, 'failed')
  assert.equal(data.operations[0].destination, undefined)
})

test('missing tool events retain their original position within a turn', () => {
  const data = panelData([
    user(1, [], {
      events: [result('etl_create_pipeline', { id: 10 }, 'middle')],
      operations: ['early', 'middle', 'late'].map((id) => ({ id, tool: 'etl_create_pipeline', state: 'succeeded' })),
    }),
  ])
  assert.deepEqual(data.operations.map((op) => op.operationId), ['late', 'middle', 'early'])
})

test('uploaded and generated attachments stay in separate sections with distinct labels', () => {
  const file = { kind: 'attachment', resourceRef: 'file:18', name: '清洗.csv' }
  const data = panelData([user(1, [file]), assistant(2, [file])])
  assert.equal(data.files.length, 1)
  assert.equal(data.products.length, 1)
  assert.equal(productType(data.products[0]), '生成文件')
})
