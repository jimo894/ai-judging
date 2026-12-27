import { test, expect, type Page, type TestInfo } from '@playwright/test'
import { mkdir, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import { randomUUID } from 'node:crypto'
import { getRunStatusGuide, type RunStatusInput } from '../src/modules/runs/runStatus'

// Live tests create disposable records through normal APIs. Use an isolated demo database.
const evidenceDir = process.env.PLAYWRIGHT_EVIDENCE_DIR
  ? resolve(process.env.PLAYWRIGHT_EVIDENCE_DIR, 'run-status')
  : resolve('..', '.tools/run-status-evidence')
async function evidence(info: TestInfo, name: string, value: unknown) {
  await mkdir(evidenceDir, { recursive: true })
  const body = JSON.stringify(value, null, 2)
  await writeFile(resolve(evidenceDir, name + '.json'), body)
  await info.attach(name, { body, contentType: 'application/json' })
}
async function screenshot(page: Page, name: string) {
  await mkdir(evidenceDir, { recursive: true })
  await page.screenshot({ path: resolve(evidenceDir, name + '.png'), fullPage: true })
}
async function login(page: Page) {
  await page.goto('/')
  await page.getByLabel('账号', { exact: true }).fill('admin')
  await page.getByLabel('密码', { exact: true }).fill(process.env.RUN_STATUS_DEMO_PASSWORD || 'Demo2026!')
  await page.getByRole('button', { name: '进入工作空间', exact: true }).click()
  await expect(page.getByRole('button', { name: '评测批次', exact: true })).toBeVisible()
}
async function post(page: Page, path: string, data: unknown = {}) {
  const csrf = await (await page.request.get('/api/v1/auth/csrf')).json()
  const response = await page.request.post('/api/v1' + path, {
    data, headers: { [csrf.header_name]: csrf.token, 'Idempotency-Key': randomUUID() },
  })
  expect(response.ok(), await response.text()).toBeTruthy()
  return response.json()
}
async function readRun(page: Page, id: string) {
  const response = await page.request.get('/api/v1/runs/' + id)
  expect(response.ok()).toBeTruthy()
  return response.json()
}
async function createRun(page: Page, extra: Record<string, unknown> = {}) {
  return post(page, '/runs', {
    project_id: 'project-demo', dataset_id: 'dataset-demo-v1', agent_id: 'agent-demo-B',
    name: '运行状态验收 ' + randomUUID().slice(0, 8), max_requests: 50, max_retries: 0, ...extra,
  })
}
async function openRun(page: Page, name: string) {
  await page.getByRole('button', { name: '评测批次', exact: true }).click()
  const back = page.getByRole('button', { name: '返回列表', exact: true })
  if (await back.isVisible()) await back.click()
  await page.getByRole('row').filter({ has: page.getByText(name, { exact: true }) }).click()
  await expect(page.getByRole('region', { name: '运行状态说明' })).toBeVisible()
}
async function finish(page: Page, id: string) {
  await expect.poll(async () => ['QUEUED', 'RUNNING'].includes((await readRun(page, id)).status), { timeout: 40000 }).toBe(false)
  return readRun(page, id)
}
async function smallDataset(page: Page, index: number) {
  const dataset = await post(page, '/datasets/import', {
    project_id: 'project-demo', name: '状态说明测试数据 ' + randomUUID().slice(0, 8),
    jsonl: JSON.stringify({ case_id: 'STATUS-001', input: '退货期限？', reference: '7天内退货', checks: { contains: ['7天'] }, tags: ['常规问答'], demo_index: index }),
  })
  await post(page, '/datasets/' + dataset.id + '/publish')
  return dataset.id
}

test('pure explanation preserves final states, missing values and input ownership', async ({}, info) => {
  const records: unknown[] = []
  for (const [status, title] of [['CANCELLED', '已取消'], ['COMPLETED', '已完成'], ['COMPLETED_WITH_ERRORS', '已完成 · 含执行异常']]) {
    for (const cancelRequested of [true, false, undefined]) {
      const input = Object.freeze({ status, cancelRequested, requestCount: 5, maxRequests: 5 })
      const before = JSON.stringify(input)
      const output = getRunStatusGuide(input)
      expect(output.title).toBe(title)
      expect(output.description).not.toContain('等待收尾')
      expect(output.budget.description).not.toContain('仍在收尾')
      expect(JSON.stringify(input)).toBe(before)
      records.push({ input, output })
    }
  }
  for (const requestCount of [-1, 0.5, NaN, Infinity, Number.MAX_SAFE_INTEGER + 1]) {
    expect(getRunStatusGuide({ requestCount, maxRequests: 5 }).budget.title).toBe('请求预算信息不完整')
  }
  expect(getRunStatusGuide().title).toBe('状态暂无法识别')
  const first = getRunStatusGuide({ requestCount: 0, maxRequests: 5 })
  first.budget.title = 'changed by caller'
  expect(getRunStatusGuide({ requestCount: 0, maxRequests: 5 }).budget.title).toBe('请求预算')
  await evidence(info, 'pure-rules', { status: 'passed', terminalCombinations: records, invalidCountCases: 5, missingInput: 'passed', independentReturnObjects: 'passed' })
})

test('simulated API inputs render states, cancellation, boundaries and legacy missing fields', async ({ page }, info) => {
  const errors: string[] = []
  page.on('pageerror', e => errors.push(e.message))
  let current: RunStatusInput = {}
  const fixture = () => ({
    id: 'status-preview', name: '状态说明展示样例', status: current.status,
    request_count: current.requestCount, max_requests: current.maxRequests, cancel_requested: current.cancelRequested,
    metrics: { total: 1, done: 0 }, manifest: { source: 'SIMULATED' }, results: [],
  })
  await page.route('**/api/v1/runs?*', route => route.fulfill({ json: [fixture()] }))
  await page.route('**/api/v1/runs/status-preview', route => route.fulfill({ json: fixture() }))
  await login(page)
  const base = { status: 'RUNNING', requestCount: 2, maxRequests: 5, cancelRequested: false }
  const cases: { label: string; input: RunStatusInput; title: string; budget: string }[] = [
    { label: 'queued', input: { ...base, status: 'QUEUED' }, title: '排队中', budget: '请求预算' },
    { label: 'running', input: base, title: '运行中', budget: '请求预算' },
    { label: 'completed', input: { ...base, status: 'COMPLETED' }, title: '已完成', budget: '请求预算' },
    { label: 'errors', input: { ...base, status: 'COMPLETED_WITH_ERRORS' }, title: '已完成 · 含执行异常', budget: '请求预算' },
    { label: 'cancel-request', input: { ...base, cancelRequested: true }, title: '已请求取消 · 等待收尾', budget: '请求预算' },
    { label: 'cancelled', input: { ...base, status: 'CANCELLED', cancelRequested: true }, title: '已取消', budget: '请求预算' },
    { label: 'terminal-priority', input: { ...base, status: 'COMPLETED', cancelRequested: true }, title: '已完成', budget: '请求预算' },
    { label: 'zero', input: { ...base, requestCount: 0 }, title: '运行中', budget: '请求预算' },
    { label: 'limit', input: { ...base, requestCount: 5 }, title: '运行中', budget: '请求预算已用尽' },
    { label: 'over-limit-display-only', input: { ...base, requestCount: 6 }, title: '运行中', budget: '请求预算已用尽' },
    { label: 'terminal-limit', input: { ...base, status: 'COMPLETED', requestCount: 5 }, title: '已完成', budget: '请求预算已用尽' },
    { label: 'unknown', input: { ...base, status: 'NEW_STATUS', cancelRequested: true }, title: '状态暂无法识别', budget: '请求预算' },
    { label: 'missing-status', input: { ...base, status: undefined }, title: '状态暂无法识别', budget: '请求预算' },
    { label: 'missing-cancel', input: { ...base, cancelRequested: undefined }, title: '运行中', budget: '请求预算' },
    { label: 'missing-count', input: { ...base, requestCount: undefined }, title: '运行中', budget: '请求预算信息不完整' },
    { label: 'missing-limit', input: { ...base, maxRequests: undefined }, title: '运行中', budget: '请求预算信息不完整' },
    { label: 'zero-limit', input: { ...base, maxRequests: 0 }, title: '运行中', budget: '请求预算信息不完整' },
  ]
  const panel = page.getByRole('region', { name: '运行状态说明' })
  for (const item of cases) {
    current = item.input
    await openRun(page, '状态说明展示样例')
    await expect(panel.getByRole('heading').nth(0)).toHaveText(item.title)
    await expect(panel.getByRole('heading').nth(1)).toHaveText(item.budget)
    await expect(panel).not.toContainText('undefined')
    if (item.label === 'missing-cancel') await expect(panel).toContainText('无法确认是否已请求取消')
    if (item.label === 'zero') await expect(panel).toContainText('已使用 0 / 5')
    if (item.label === 'unknown') await expect(panel).toContainText('NEW_STATUS')
    if (item.label === 'errors') await expect(panel.locator('.pill').first()).toHaveClass(/warning/)
    if (item.label === 'terminal-limit') await expect(panel).not.toContainText('仍在收尾')
  }
  current = { ...base, cancelRequested: false }
  await openRun(page, '状态说明展示样例')
  await expect(panel.getByRole('heading').first()).toHaveText('运行中')
  current = { ...base, cancelRequested: true }
  await expect(panel.getByRole('heading').first()).toHaveText('已请求取消 · 等待收尾', { timeout: 8000 })
  current = { ...base, status: 'CANCELLED', cancelRequested: true }
  await expect(panel.getByRole('heading').first()).toHaveText('已取消', { timeout: 8000 })
  await page.setViewportSize({ width: 390, height: 844 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await screenshot(page, 'simulated-mobile')
  expect(errors).toEqual([])
  await evidence(info, 'simulated-display', { status: 'passed', scenarios: cases.map(c => ({ ...c, result: 'passed' })), reactiveSequence: ['RUNNING,false', 'RUNNING,true', 'CANCELLED,true'], mobileWidth: 390, horizontalOverflow: false, pageErrors: errors, evidenceType: 'intercepted API response; no backend state changes' })
})

test('live completed calls can fail business rules; budget and retry consume actual attempts', async ({ page }, info) => {
  await login(page)
  const datasetId = await smallDataset(page, 1)
  const created = await createRun(page, { dataset_id: datasetId, agent_id: 'agent-demo-A' })
  expect(created).toMatchObject({ status: 'QUEUED', request_count: 0, cancel_requested: false })
  const completed = await finish(page, created.id)
  expect(completed.status).toBe('COMPLETED')
  expect(completed.results[0]).toMatchObject({ status: 'SUCCEEDED', score: { state: 'SCORED', passed: false } })
  await openRun(page, completed.name)
  const panel = page.getByRole('region', { name: '运行状态说明' })
  await expect(panel.getByRole('heading').first()).toHaveText('已完成')
  await expect(panel).toContainText('请查看业务判定')
  await screenshot(page, 'live-completed-business-failed')
  const budget = await finish(page, (await createRun(page, { max_requests: 1 })).id)
  expect(budget.status).toBe('COMPLETED_WITH_ERRORS')
  expect(budget.request_count).toBe(1)
  expect(budget.results.filter((r: any) => r.error_code === 'REQUEST_BUDGET')).toHaveLength(24)
  expect(budget.results.reduce((n: number, r: any) => n + r.attempts.length, 0)).toBe(1)
  await openRun(page, budget.name)
  await expect(panel).toContainText('已使用 1 / 1')
  await expect(panel.getByRole('heading').first()).toHaveText('已完成 · 含执行异常')
  await expect(panel).not.toContainText('仍在收尾')
  await screenshot(page, 'live-budget')
  const retryDataset = await smallDataset(page, 24)
  const retry = await finish(page, (await createRun(page, { dataset_id: retryDataset, max_retries: 1, max_requests: 2 })).id)
  expect(retry.status).toBe('COMPLETED_WITH_ERRORS')
  expect(retry.request_count).toBe(2)
  expect(retry.results[0].attempts).toHaveLength(2)
  expect(retry.results[0]).toMatchObject({ status: 'CALL_ERROR', error_code: 'HTTP_503' })
  await evidence(info, 'live-completion-budget-retry', { status: 'passed', evidenceType: 'real API + Worker + local MOCK Agent; isolated database', created, completed, budget, retry })
})

test('live cancel preserves results and lets in-flight calls finish', async ({ page }, info) => {
  await login(page)
  const created = await createRun(page)
  await openRun(page, created.name)
  await expect.poll(async () => (await readRun(page, created.id)).results.some((r: any) => r.status === 'SUCCEEDED'), { timeout: 15000 }).toBe(true)
  const cancelResponse = page.waitForResponse(r => r.url().endsWith('/runs/' + created.id + '/cancel') && r.request().method() === 'POST')
  await page.getByRole('button', { name: '取消运行', exact: true }).click()
  const accepted = await cancelResponse
  expect(accepted.ok()).toBe(true)
  const cancel = await accepted.json()
  expect(cancel.cancel_requested).toBe(true)
  const afterCancel = await readRun(page, created.id)
  const inFlight = afterCancel.results.filter((r: any) => r.status === 'RUNNING').map((r: any) => r.id)
  const preserved = afterCancel.results.filter((r: any) => r.status === 'SUCCEEDED')
  const final = await finish(page, created.id)
  expect(final.status).toBe('CANCELLED')
  expect(final.cancel_requested).toBe(true)
  expect(final.request_count).toBe(cancel.request_count)
  expect(final.results.some((r: any) => r.error_code === 'USER_CANCELLED')).toBe(true)
  expect(preserved.length).toBeGreaterThan(0)
  for (const result of preserved) expect(final.results.find((r: any) => r.id === result.id).output).toBe(result.output)
  expect(inFlight.length, 'Use an isolated server with MOCK_DELAY_MS=600 or longer to observe in-flight completion').toBeGreaterThan(0)
  for (const id of inFlight) {
    const started = afterCancel.results.find((r: any) => r.id === id)
    const finished = final.results.find((r: any) => r.id === id)
    // CS-024 always injects HTTP 503. It can be in flight when cancellation is requested.
    const expected = started.case_id === 'CS-024' ? { status: 'CALL_ERROR', error_code: 'HTTP_503' } : { status: 'SUCCEEDED' }
    expect(finished).toMatchObject({ case_id: started.case_id, ...expected })
    expect(finished.attempts.at(-1)).toMatchObject(expected)
    expect(finished.attempts.at(-1).finished_at).toBeTruthy()
  }
  const panel = page.getByRole('region', { name: '运行状态说明' })
  await expect(panel.getByRole('heading').first()).toHaveText('已取消', { timeout: 8000 })
  await expect(panel).not.toContainText('等待收尾')
  await expect(page.getByRole('button', { name: /^(取消运行|正在取消)$/ })).toHaveCount(0)
  await screenshot(page, 'live-cancelled')
  await evidence(info, 'live-cancellation', { status: 'passed', cancel, inFlightAtObservation: inFlight, preservedResultCount: preserved.length, afterCancel, final })
})

test('live A/B demo remains unchanged with the integrated guide', async ({ page }, info) => {
  await login(page)
  const before = (await (await page.request.get('/api/v1/datasets?project_id=project-demo')).json()).find((d: any) => d.id === 'dataset-demo-v1')
  expect(before?.cases).toHaveLength(25)
  const a = await createRun(page, { agent_id: 'agent-demo-A' })
  const b = await createRun(page, { agent_id: 'agent-demo-B' })
  const finalA = await finish(page, a.id), finalB = await finish(page, b.id)
  expect(finalA.status).toBe('COMPLETED_WITH_ERRORS')
  expect(finalB.status).toBe('COMPLETED_WITH_ERRORS')
  const response = await page.request.get(`/api/v1/comparisons?baseline_run_id=${a.id}&candidate_run_id=${b.id}`)
  expect(response.ok(), await response.text()).toBe(true)
  const comparison = await response.json()
  expect([comparison.improved, comparison.regressed, comparison.unchanged, comparison.incomparable]).toEqual([6, 1, 15, 3])
  const after = (await (await page.request.get('/api/v1/datasets?project_id=project-demo')).json()).find((d: any) => d.id === 'dataset-demo-v1')
  expect(after).toEqual(before)
  await openRun(page, b.name)
  const panel = page.getByRole('region', { name: '运行状态说明' })
  await expect(panel.getByRole('heading').first()).toHaveText('已完成 · 含执行异常')
  await expect(panel).toContainText('已使用 25 / 50')
  await screenshot(page, 'live-demo-desktop')
  await page.setViewportSize({ width: 390, height: 844 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await screenshot(page, 'live-demo-mobile')
  await evidence(info, 'live-demo', { status: 'passed', baselineId: a.id, candidateId: b.id, counts: { improved: comparison.improved, regressed: comparison.regressed, unchanged: comparison.unchanged, incomparable: comparison.incomparable }, demoDatasetUnchanged: true, datasetHash: after.content_hash, requestCount: finalB.request_count, mobileWidth: 390, horizontalOverflow: false })
})
