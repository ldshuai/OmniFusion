// Opt-in. Creates a private conversation and makes three real model calls.
// FOLLOW_UP_CLARIFICATION=true selects the four-call, two-question scenario instead.
// Run only against an isolated shared-workspace instance with Follow-up enabled.
const assert = require('node:assert/strict')
const { randomUUID } = require('node:crypto')
const { setTimeout: delay } = require('node:timers/promises')

async function main() {
  const origin = process.env.FOLLOW_UP_LIVE_URL
  assert.ok(origin && process.env.FOLLOW_UP_MODEL, 'Set FOLLOW_UP_LIVE_URL and FOLLOW_UP_MODEL')
  const api = new URL('/api/ai/v2/', origin)
  async function request(path, body, expected = 200) {
    const response = await fetch(new URL(path, api), {
      method: body ? 'POST' : 'GET',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(20000)
    })
    assert.equal(response.status, expected, path)
    return (await response.json()).data
  }
  const caps = await request('panel-capabilities')
  assert.ok(caps.followUp && caps.followUpIdleStart)
  const conversation = await request('conversations', {
    title: 'Follow-up 联调 ' + randomUUID(), modelId: process.env.FOLLOW_UP_MODEL
  }, 201)
  const path = 'conversations/' + conversation.id
  console.log('conversation', conversation.id)
  const message = (text, target) => ({
    clientMessageId: randomUUID(), text, page: { withoutMemory: true },
    ...(target ? { whenBusy: 'followUp', whenIdle: 'start', expectedRunId: target, onAbort: 'keep' } : {})
  })
  async function completed(input) {
    for (let i = 0; i < 120; i++) {
      const entry = await request(path + '/submissions?clientMessageId=' + input.clientMessageId)
      assert.notEqual(entry.status, 'unanswered', entry.reasonCode)
      if (entry.status === 'done') {
        assert.ok(entry.answerMessageId && entry.runId)
        return entry
      }
      await delay(1000)
    }
    throw Error('Check the original submission before retrying ' + input.clientMessageId)
  }
  const submit = input => request(path + '/runs', input, 202)
  if (process.env.FOLLOW_UP_CLARIFICATION === 'true') {
    for (const invalid of [{ whenBusy: 'reject' }, { whenIdle: 'start' }, { onAbort: 'keep' },
      { expectedInboxRevision: 1 }, { whenBusy: 'followUp', whenIdle: 'reject', appendToQueue: true }]) {
      const result = await request(path + '/runs', { ...message('不应被受理'), ...invalid }, 400)
      assert.equal(result.reasonCode, 'INVALID_REQUEST')
    }
    const inbox = () => request(path + '/inbox')
    assert.ok(!(await inbox()).activeRunId)
    const ask = question => '请使用 ask_clarification 工具提问“' + question + '”并等待我回复，不执行数据操作。'
    const first = message(ask('选择月份还是年份？'))
    const r1 = await submit(first)
    const queued = message('仅回复数字 56，不要使用工具。', r1.runId)
    assert.equal((await submit(queued)).admission, 'queued')
    await completed(first)
    assert.equal((await inbox()).pendingReplyRunId, r1.runId)
    const rejected = await request(path + '/runs', message('不能代答', r1.runId), 409)
    assert.equal(rejected.reasonCode, 'INTERACTION_REQUIRED')
    const reply = { ...message('选择月份。' + ask('选择一月还是二月？')), replyToRunId: r1.runId }
    const r2 = await submit(reply)
    await completed(reply)
    // Allow at least one scheduled read of the new thread checkpoint.
    await delay(13000)
    const current = await inbox()
    assert.equal(current.pendingReplyRunId, r2.runId)
    assert.equal(current.total, 1)
    const stale = await request(path + '/runs', { ...message('已过期'), replyToRunId: r1.runId }, 409)
    assert.equal(stale.reasonCode, 'RUN_CHANGED')
    const r3 = await submit({ ...message('一月。确认完成，请只回复确认完成，不要再使用工具。'), replyToRunId: r2.runId })
    const next = await completed(queued)
    const end = await inbox()
    assert.ok(!end.pendingReplyRunId && !end.total)
    assert.equal(new Set([r1.runId, r2.runId, r3.runId, next.runId]).size, 4)
    console.log('PASS clarification', r1.runId, r2.runId, r3.runId, next.runId)
    return
  }
  const first = await submit(message('请列举十条简短的数据质量规则。禁止调用工具。'))
  const follow = message('只回复数字 2，不调用工具。', first.runId)
  const queued = await submit(follow)
  assert.equal(queued.admission, 'queued')
  assert.equal((await submit(follow)).entryId, queued.entryId)
  await request(path + '/runs', { ...follow, text: '不同内容' }, 409)
  const second = await completed(follow)
  const late = message('只回复数字 3，不调用工具。', second.runId)
  const started = await submit(late)
  assert.equal(started.admission, 'started')
  const third = await completed(late)
  assert.equal(started.runId, third.runId)
  assert.equal(new Set([first.runId, second.runId, third.runId]).size, 3)
  assert.equal((await request(path + '/inbox')).items.length, 0)
  console.log('PASS', first.runId, second.runId, third.runId)
}
main().catch(error => { console.error(error); process.exitCode = 1 })
