import { test, expect, type Page } from '@playwright/test'

const panel = (page: Page) => page.getByRole('region', { name: '修复跟踪', exact: true })
const button = (page: Page, name: string) => panel(page).getByRole('button', { name, exact: true })
const select = (page: Page, name: string) => panel(page).getByRole('combobox', { name, exact: true })
const table = (page: Page) => page.getByRole('table', { name: '修复跟踪列表' })
const row = (page: Page, title: string) => table(page).getByRole('row').filter({ hasText: title })
const timeline = (page: Page) => panel(page).getByRole('list', { name: '跟踪时间线' })

async function login(page: Page, user: string) {
  await page.goto('/')
  await page.getByLabel('账号', { exact: true }).fill(user)
  await page.getByLabel('密码', { exact: true }).fill('Demo2026!')
  await page.getByRole('button', { name: '进入工作空间' }).click()
  await expect(page.getByLabel('选择项目')).toBeVisible()
}

async function setup(page: Page) {
  await login(page, 'admin')
  const csrf = await (await page.request.get('/api/v1/auth/csrf')).json()
  async function write(path: string, data: object) {
    const response = await page.request.post('/api/v1' + path, { data, headers: { [csrf.header_name]: csrf.token } })
    expect(response.ok(), await response.text()).toBeTruthy()
    return response.json()
  }
  const { id: project } = await write('/projects', { name: '客服回归 · 修复跟踪验收' })
  for (const [username, role] of Object.entries({ developer: 'DEVELOPER', reviewer: 'REVIEWER', outsider: 'VIEWER' })) {
    await write('/projects/' + project + '/members', { username, role })
  }
  const { id: agent } = await write('/agents', { project_id: project, name: '客服助手 B', adapter: 'MOCK', variant: 'B' })
  const create = (title: string, criteria = '说明期限及使用条件') => write('/failure-cases', {
    project_id: project, title, input: '购买后多久可以申请退款？', actual_answer: '可以随时退款。',
    reference_answer: '购买后 7 天内且未使用。', pass_criteria: criteria,
  })
  const record = await create('遗漏退款的使用条件')
  const blocked = await create('退款期限回答不完整', '')
  await page.reload()
  return { project, agent, record, blocked, write }
}

async function openTracking(page: Page, project: string) {
  await page.getByLabel('选择项目').selectOption(project)
  await page.getByRole('button', { name: '失败案例库', exact: true }).click()
  await expect(page.getByRole('tab', { name: '案例列表' })).toHaveAttribute('aria-selected', 'true')
  await page.getByRole('tab', { name: '修复跟踪' }).click()
  await expect(table(page)).toBeVisible()
}

async function openCase(page: Page, title: string) {
  await row(page, title).getByRole('button', { name: '查看详情' }).click()
  await expect(page.getByRole('region', { name: '案例详情' })).toContainText(title)
  await expect(panel(page).getByRole('term').filter({ hasText: '负责人' })).toBeVisible()
}

async function setPriority(page: Page, priority: string) {
  await button(page, '设置优先级').click()
  await select(page, '优先级').selectOption(priority)
  await button(page, '保存优先级').click()
  await expect(timeline(page).getByRole('listitem').first()).toContainText(priority)
}

async function fillFix(page: Page, agent: string) {
  await button(page, '提交修复').click()
  await select(page, '目标 Agent').selectOption(agent)
  await panel(page).getByLabel('目标版本', { exact: true }).fill('B-1.2.0')
  await panel(page).getByLabel('修复说明', { exact: true }).fill('补充未使用条件，保留 7 天期限。')
}

test('分派、优先级、确认分类及修复时间线刷新后可核对，筛选和原始案例保持独立', async ({ page }, testInfo) => {
  const { project, agent, record, blocked } = await setup(page)
  await openTracking(page, project)
  const initial = row(page, record.title)
  for (const value of ['未分配', '未分类', '待定', '待处理']) await expect(initial).toContainText(value)
  await openCase(page, record.title)
  await button(page, '分派负责人').click()
  await select(page, '负责人').selectOption('developer')
  await button(page, '保存分派').click()
  await expect(timeline(page)).toContainText('未分配 → developer')
  await setPriority(page, 'P0')
  await expect(panel(page).getByText('待处理', { exact: true })).toBeVisible()
  await button(page, '确认分类').click()
  await select(page, '主类型').selectOption('MISSING_CONDITION')
  await button(page, '保存分类').click()
  await button(page, '开始处理').click()
  await fillFix(page, agent)
  await button(page, '确认提交修复').click()
  await expect(panel(page).getByText('待验证', { exact: true })).toBeVisible()
  await page.reload()
  await openTracking(page, project)
  await expect(table(page).locator('tbody tr').first()).toContainText(record.title)
  for (const value of ['developer', '条件遗漏', 'P0', '待验证', '客服助手 B', 'B-1.2.0', '未复测']) {
    await expect(row(page, record.title)).toContainText(value)
  }
  await page.screenshot({ path: testInfo.outputPath('tracking-list.png') })
  const selector = select(page, '修复进度')
  await selector.selectOption('VERIFIED')
  await expect(panel(page)).toContainText('该进度下暂无案例')
  await selector.selectOption('PENDING_VERIFICATION')
  await expect(table(page).locator('tbody tr')).toHaveCount(1)
  await openCase(page, record.title)
  const events = timeline(page).getByRole('listitem')
  await expect(events).toHaveCount(5)
  await expect(events.first()).toContainText('修复中 → 待验证')
  await expect(events.first()).toContainText('补充未使用条件，保留 7 天期限。')
  await expect(events.nth(2)).toContainText('未分类 → 条件遗漏')
  await expect(events.nth(3)).toContainText('待定 → P0')
  await expect(events.last()).toContainText('admin')
  await panel(page).screenshot({ path: testInfo.outputPath('tracking-detail.png') })
  const oldRound = (await (await page.request.get('/api/v1/failure-cases/' + record.id + '/tracking')).json()).tracking.round_id
  await button(page, '重新提交修复').click()
  await panel(page).getByLabel('目标版本', { exact: true }).fill('B-1.2.1')
  await button(page, '确认提交修复').click()
  await expect(events).toHaveCount(6)
  await expect(events.first()).toContainText('B-1.2.0 → B-1.2.1')
  const updated = await (await page.request.get('/api/v1/failure-cases/' + record.id + '/tracking')).json()
  expect(updated.tracking.round_id).not.toBe(oldRound)
  expect(await (await page.request.get('/api/v1/failure-cases/' + record.id)).json()).toEqual(record)
  await page.getByRole('button', { name: '返回修复跟踪' }).click()
  await expect(selector).toHaveValue('PENDING_VERIFICATION')
  await selector.selectOption('PENDING')
  await openCase(page, blocked.title)
  await button(page, '开始处理').click()
  await select(page, '负责人').selectOption('developer')
  await button(page, '确认开始').click()
  await expect(button(page, '提交修复')).toBeDisabled()
  await expect(panel(page)).toContainText('补充通过标准')
  await page.getByRole('button', { name: '返回修复跟踪' }).click()
  await expect(panel(page)).toContainText('该进度下暂无案例')
  await page.getByRole('tab', { name: '分析看板' }).click()
  const analytics = page.getByRole('table', { name: '看板案例明细' })
  await expect(analytics.getByRole('row').filter({ hasText: record.title })).toContainText('待验证')
  await expect(analytics.getByRole('row').filter({ hasText: blocked.title })).toContainText('修复中')
})

test('两个窗口冲突返回 409，刷新跟踪保留修复表单和已保存的优先级', async ({ page }, testInfo) => {
  const { project, record, agent, write } = await setup(page)
  await write('/failure-cases/' + record.id + '/tracking/actions', { revision: 0, action: 'START', assignee_id: 'developer' })
  await openTracking(page, project)
  await openCase(page, record.title)
  const second = await page.context().newPage()
  await second.goto('/')
  await openTracking(second, project)
  await openCase(second, record.title)
  await fillFix(second, agent)
  const retest = page.getByRole('region', { name: '手动复测' })
  await retest.getByRole('button', { name: '记录复测' }).click()
  await retest.getByLabel('本次实际输出').fill('购买后 7 天内且未使用。')
  await retest.getByRole('combobox', { name: '复测结果' }).selectOption('PASS')
  await retest.getByLabel('判断原因').fill('两个条件均满足')
  await setPriority(page, 'P1')
  const conflict = second.waitForResponse(r => r.url().includes('/tracking/actions') && r.request().method() === 'POST')
  await button(second, '确认提交修复').click()
  expect((await conflict).status()).toBe(409)
  await expect(panel(second).getByRole('alert')).toContainText('其他成员已更新')
  await expect(button(second, '确认提交修复')).toBeDisabled()
  await panel(second).screenshot({ path: testInfo.outputPath('tracking-conflict.png') })
  await button(second, '加载最新进度并保留填写').click()
  await expect(timeline(second)).toContainText('待定 → P1')
  await expect(panel(second).getByLabel('目标版本', { exact: true })).toHaveValue('B-1.2.0')
  await expect(select(second, '目标 Agent')).toHaveValue(agent)
  await expect(panel(second).getByLabel('修复说明', { exact: true })).toHaveValue('补充未使用条件，保留 7 天期限。')
  await button(second, '确认提交修复').click()
  await expect(timeline(second).getByRole('listitem')).toHaveCount(3)
  await button(page, '刷新进度').click()
  await expect(panel(page).getByText('待验证', { exact: true })).toBeVisible()
  await expect(panel(page).getByText('P1', { exact: true })).toBeVisible()
  await expect(retest.getByLabel('判断原因')).toHaveValue('两个条件均满足')
  await retest.getByRole('button', { name: '保存复测' }).click()
  await expect(retest).toContainText('最近复测：通过')
  await button(page, '刷新进度').click()
  await expect(panel(page).getByText('待验证', { exact: true })).toBeVisible()
  await expect(timeline(page).getByRole('listitem')).toHaveCount(3)
  await second.close()
})

test('评审者只能确认分类，查看者只读，移动端能直接打开详情', async ({ page, browser }, testInfo) => {
  const { project, record } = await setup(page)
  for (const user of ['reviewer', 'outsider']) {
    const other = await browser.newPage({ viewport: { width: 390, height: 844 } })
    try {
      await login(other, user)
      await openTracking(other, project)
      expect(await other.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
      await openCase(other, record.title)
      await expect(button(other, '分派负责人')).toHaveCount(0)
      await expect(button(other, '开始处理')).toHaveCount(0)
      if (user === 'reviewer') {
        await button(other, '确认分类').click()
        await select(other, '主类型').selectOption('MISSING_CONDITION')
        await button(other, '保存分类').click()
        await expect(other.getByRole('button', { name: '记录复测' })).toBeEnabled()
      } else {
        await expect(button(other, '确认分类')).toHaveCount(0)
        await expect(other.getByRole('button', { name: '记录复测' })).toHaveCount(0)
      }
      await expect(timeline(other)).toContainText('reviewer')
      await expect(timeline(other)).toContainText('条件遗漏')
      if (user === 'outsider') await panel(other).screenshot({ path: testInfo.outputPath('tracking-viewer.png') })
    } finally { await other.close() }
  }
})
