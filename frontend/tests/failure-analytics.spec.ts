import { test, expect, type Page } from '@playwright/test'

async function setup(page: Page) {
  await page.goto('/')
  await page.getByLabel('账号', { exact: true }).fill('admin')
  await page.getByLabel('密码', { exact: true }).fill('Demo2026!')
  await page.getByRole('button', { name: '进入工作空间' }).click()
  await expect(page.getByLabel('选择项目')).toBeVisible()
  const csrf = await (await page.request.get('/api/v1/auth/csrf')).json()
  async function write(path: string, data: object, method = 'POST') {
    const response = await page.request.fetch('/api/v1' + path, {
      method, data, headers: { [csrf.header_name]: csrf.token, 'Idempotency-Key': crypto.randomUUID() },
    })
    expect(response.ok(), await response.text()).toBeTruthy()
    return response.json()
  }
  const { id: project_id } = await write('/projects', { name: '案例看板验收 ' + Date.now() })
  const input = '购买后多久可以申请退款？'
  const reference_answer = '购买后 7 天内且未使用，可以申请退款。'
  const create = (title: string, pass_criteria = '包含期限和使用条件') => write('/failure-cases', {
    project_id, title, input, actual_answer: '购买后 30 天内均可申请。', reference_answer, pass_criteria,
  })
  async function openLibrary() {
    await page.reload()
    await page.getByLabel('选择项目').selectOption(project_id)
    await page.getByRole('button', { name: '失败案例库', exact: true }).click()
    await expect(page.getByRole('tab', { name: '案例列表' })).toHaveAttribute('aria-selected', 'true')
    await page.getByRole('tab', { name: '分析看板' }).click()
  }
  return { project_id, input, reference_answer, write, create, openLibrary }
}

test('真实收录与复测的六条样例逐卡核对，详情返回保留条件，切换项目清空', async ({ page }, testInfo) => {
  const { project_id, input, reference_answer, write, create, openLibrary } = await setup(page)
  const ds = await write('/datasets/import', { project_id, name: '退款规则',
    jsonl: JSON.stringify({ case_id: 'CS-001', input, reference: reference_answer, checks: { contains: ['7 天', '未使用'] } }) })
  await write('/datasets/' + ds.id + '/publish', {})
  const agent = await write('/agents', { project_id, name: '模拟 A', adapter: 'MOCK', variant: 'A' })
  const run = await write('/runs', { project_id, agent_id: agent.id, dataset_id: ds.id })
  const result = async () => (await (await page.request.get('/api/v1/runs/' + run.id)).json()).results[0]
  await expect.poll(async () => (await result()).score.passed, { timeout: 20000 }).toBe(false)
  await write('/failure-cases/from-result', { result_id: (await result()).id })
  await create('退款标准待补充', '')
  await create('首次复测排队中')
  const pass = await create('退款期限与条件均正确')
  const fail = await create('再次复测遗漏使用条件')
  const changed = await create('退款期限标准已更新', '包含期限')
  const retest = (item: typeof pass, verdict: 'PASS' | 'FAIL') => write('/failure-cases/' + item.id + '/retests', {
    case_updated_at: item.updated_at, verdict, actual_output: verdict === 'PASS' ? reference_answer : '7 天内可申请。',
    reason: verdict === 'PASS' ? '回答符合要求' : '遗漏未使用条件',
  })
  await retest(pass, 'PASS')
  await retest(fail, 'PASS')
  await retest(fail, 'FAIL')
  await retest(changed, 'PASS')
  await write('/failure-cases/' + changed.id, { reference_answer, pass_criteria: '同时核对未使用条件' }, 'PUT')

  const detailReads: string[] = []
  page.on('request', req => {
    const path = new URL(req.url()).pathname
    if (/\/failure-cases\/failure_case-/.test(path)) detailReads.push(path)
  })
  await openLibrary()
  const table = page.getByRole('table', { name: '看板案例明细' })
  const cards = page.getByRole('group', { name: '按指标查看案例' })
  const card = (name: string) => cards.getByRole('button', { name: new RegExp(name) })
  await expect(card('案例总数').locator('strong')).toHaveText('6')
  await expect(table.locator('tbody tr')).toHaveCount(6)
  await expect(page.getByRole('region', { name: '来源分布' })).toContainText('83.3%')
  await expect(page.getByRole('region', { name: '新增案例趋势' })).toContainText('6 条')
  await page.screenshot({ path: testInfo.outputPath('analytics.png'), fullPage: true })
  const desktop = page.viewportSize()!
  await page.setViewportSize({ width: 390, height: 844 })
  await expect(table.getByText('依据已变化')).toBeVisible()
  expect(await table.evaluate(node => node.scrollWidth <= node.parentElement!.clientWidth)).toBe(true)
  await page.screenshot({ path: testInfo.outputPath('analytics-mobile.png'), fullPage: true })
  await page.setViewportSize(desktop)
  for (const [label, title] of Object.entries({
    '待确认': input, '缺少通过标准': '退款标准待补充', '可复测但未测': '首次复测排队中',
    '最近通过': pass.title, '最近失败': fail.title, '依据已变化': changed.title,
  })) {
    await expect(card(label).locator('strong')).toHaveText('1')
    await card(label).click()
    await expect(table.locator('tbody tr')).toHaveCount(1)
    await expect(table).toContainText(title)
  }
  await expect(table).toContainText('原判通过')
  await card('案例总数').click()
  await expect(table.locator('tbody tr')).toHaveCount(6)
  expect(detailReads).toHaveLength(0)
  await table.getByRole('row').filter({ hasText: changed.title }).getByRole('button', { name: '查看详情' }).click()
  await expect(page.getByRole('region', { name: '手动复测' })).toContainText('依据已变化，本次判定仅供历史参考')
  await page.getByRole('button', { name: '返回看板' }).click()
  await page.getByRole('region', { name: '来源分布' }).getByRole('button', { name: /评测结果导入/ }).click()
  await expect(table.locator('tbody tr')).toHaveCount(1)
  await expect(table).toContainText(input)
  await page.getByRole('button', { name: '重置筛选', exact: true }).click()
  const day = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date(fail.created_at))
  await page.getByRole('button', { name: day + ' 新增 6 条' }).click()
  await expect(page.getByLabel('创建开始日期')).toHaveValue(day)
  await expect(page.getByLabel('创建结束日期')).toHaveValue(day)
  await page.getByRole('button', { name: '重置筛选', exact: true }).click()
  await page.getByLabel('创建开始日期').fill(day)
  await page.getByLabel('创建结束日期').fill(day)
  await page.getByLabel('案例来源').selectOption('MANUAL')
  await page.getByLabel('确认状态').selectOption('CONFIRMED')
  await page.getByRole('button', { name: '近 30 天' }).click()
  await expect(card('案例总数').locator('strong')).toHaveText('5')
  await card('最近失败').click()
  await expect(table.locator('tbody tr')).toHaveCount(1)
  await table.getByRole('button', { name: '查看详情' }).click()
  await expect(page.getByRole('region', { name: '案例详情' })).toContainText(fail.id)
  await expect(page.getByText('通过后再次失败')).toBeVisible()
  await page.getByRole('button', { name: '返回看板' }).click()
  await expect(card('最近失败')).toHaveAttribute('aria-pressed', 'true')
  await expect(page.getByLabel('创建开始日期')).toHaveValue(day)
  await expect(page.getByLabel('创建结束日期')).toHaveValue(day)
  await expect(page.getByLabel('案例来源')).toHaveValue('MANUAL')
  await expect(page.getByLabel('确认状态')).toHaveValue('CONFIRMED')
  await expect(page.getByRole('button', { name: '近 30 天' })).toHaveAttribute('aria-pressed', 'true')
  await expect(table.locator('tbody tr')).toHaveCount(1)
  await page.getByRole('button', { name: '项目概览' }).click()
  await page.getByRole('button', { name: '失败案例库' }).click()
  await page.getByRole('tab', { name: '分析看板' }).click()
  await expect(card('最近失败')).toHaveAttribute('aria-pressed', 'true')
  await table.getByRole('button', { name: '查看详情' }).click()
  await expect(page.getByRole('region', { name: '案例详情' })).toBeVisible()
  await page.getByLabel('选择项目').selectOption('project-demo')
  await expect(page.getByRole('region', { name: '案例详情' })).toHaveCount(0)
  await page.getByRole('tab', { name: '分析看板' }).click()
  await expect(card('案例总数')).toHaveAttribute('aria-pressed', 'true')
  await expect(page.getByLabel('案例来源')).toHaveValue('')
  await expect(page.getByLabel('确认状态')).toHaveValue('')
  await expect(page.getByLabel('创建开始日期')).toHaveValue('')
})

test('空状态、分页、筛选和请求重试', async ({ page }) => {
  const { create, openLibrary } = await setup(page)
  await openLibrary()
  await expect(page.getByText('当前筛选范围内暂无案例')).toBeVisible()
  await expect(page.getByRole('region', { name: '来源分布' }).getByText('—')).toHaveCount(2)
  for (let i = 1; i <= 11; i++) await create('分页案例 ' + i)
  await page.getByRole('button', { name: '刷新看板' }).click()
  const table = page.getByRole('table', { name: '看板案例明细' })
  await expect(table.locator('tbody tr')).toHaveCount(10)
  await page.getByRole('button', { name: '下一页' }).click()
  await expect(table.locator('tbody tr')).toHaveCount(1)
  await table.getByRole('button', { name: '查看详情' }).click()
  await page.getByRole('button', { name: '返回看板' }).click()
  await expect(page.getByText('第 2 / 2 页')).toBeVisible()
  await page.getByLabel('确认状态').selectOption('PENDING_CONFIRMATION')
  await expect(page.getByText('当前筛选范围内暂无案例')).toBeVisible()
  await page.route('**/failure-cases/analytics/cases?*', route =>
    route.fulfill({ status: 500, json: { message: '测试明细错误' } }), { times: 1 })
  await page.getByRole('button', { name: '重置筛选', exact: true }).click()
  await expect(page.getByRole('alert')).toContainText('测试明细错误')
  await page.getByRole('button', { name: '重试', exact: true }).click()
  await expect(page.getByText('第 1 / 2 页')).toBeVisible()
  await page.setViewportSize({ width: 390, height: 844 })
  await expect(page.getByRole('button', { name: '刷新看板' })).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
  await page.getByRole('button', { name: /可复测但未测/ }).click()
  await expect(table.locator('tbody tr')).toHaveCount(10)
  const firstAction = table.getByRole('button', { name: '查看详情' }).first()
  await expect(firstAction).toBeInViewport({ ratio: 1 })
  await firstAction.click()
  await expect(page.getByRole('button', { name: '返回看板' })).toBeInViewport()
})
