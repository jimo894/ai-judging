import assert from 'node:assert/strict'
import { writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { chromium, expect } from '@playwright/test'
import { report } from './report.mjs'

const question = '购买后多久可以申请退款？'
const answer = '购买后7天内且未使用，可以申请退款。'
const criteria = '必须说明购买后7天内且未使用，不得承诺无条件退款。'
const fix = '使用模拟 B 验证退款回答，补齐购买后 7 天内和商品未使用两个条件。'
const reason = '回答同时说明购买后 7 天内与未使用，且只承诺可以申请退款。'
const reopen = '需补测第 7 天临界时刻及商品已使用时的拒绝路径，保留本轮通过证据。'
const target = 'agent-demo-B'
const category = 'MISSING_CONDITION'

export async function verify({ baseURL, dir, password, model, pid, restart }) {
  const browser = await chromium.launch({ channel: 'msedge', headless: true })
  const errors = [], pages = [], pids = [pid]
  let page, path
  const region = name => page.getByRole('region', { name, exact: true })
  const button = (name, root = page) => root.getByRole('button', { name, exact: true })
  const choose = (root, name, value) => root.getByRole('combobox', { name, exact: true }).selectOption(value)
  const panel = () => region('修复跟踪')
  const status = () => panel().locator('.pill').first()
  const dashboard = () => region('分析看板')
  const card = name => dashboard().getByRole('group', { name: '按指标查看案例' })
    .getByRole('button', { name: new RegExp(name) })
  const tab = () => page.getByRole('tab', { name: '分析看板' }).click()
  const waitPost = (suffix, agent) => page.waitForResponse(r => new URL(r.url()).pathname.endsWith(suffix)
    && r.request().method() === 'POST' && (!agent || r.request().postDataJSON().agent_id === agent), { timeout: 50000 })

  async function login(username) {
    if (page && !page.isClosed()) await page.context().close()
    page = await browser.newPage({ baseURL, viewport: { width: 1440, height: 1240 }, locale: 'zh-CN' })
    page.setDefaultTimeout(12000)
    page.on('pageerror', error => errors.push(error.message))
    await page.goto('/')
    await page.getByLabel('账号', { exact: true }).fill(username)
    await page.getByLabel('密码', { exact: true }).fill(password)
    await button('进入工作空间').click()
    await expect(page.getByLabel('选择项目')).toHaveValue('project-demo')
    console.log('登录', username)
  }
  async function get(url) {
    const response = await page.request.get('/api/v1' + url)
    assert.equal(response.status(), 200, url)
    return response.json()
  }
  async function post(url, data, code) {
    const csrf = await get('/auth/csrf')
    const result = await page.request.post('/api/v1' + url, { data, headers: { [csrf.header_name]: csrf.token } })
    assert.equal(result.status(), code, await result.text())
    return result.json()
  }
  const analytics = () => get('/failure-cases/analytics?project_id=project-demo')
  async function snapshot() {
    const { tracking, events } = await get(path + '/tracking')
    const { counts, verified_ratio, category_ranking } = await analytics()
    return { record: await get(path), tracking, events, retests: await get(path + '/retests'), counts, verified_ratio, category_ranking }
  }
  async function reboot(username, before) {
    await page.context().close()
    pids.push(await restart())
    assert.notEqual(pids.at(-1), pids.at(-2))
    await login(username)
    assert.deepEqual(await snapshot(), before)
    console.log('重启核对通过', before.tracking.repair_status, before.events.length, '条事件，复测数', before.retests.length)
  }
  async function capture(locators, role, title, note) {
    const files = []
    for (const locator of [locators].flat()) {
      await locator.evaluate(el => el.scrollIntoView({ block: 'center', behavior: 'instant' }))
      const file = join(dir, String(pages.length + 1).padStart(2, '0') + '-' + files.length + '.png')
      await locator.screenshot({ path: file, animations: 'disabled', caret: 'hide' })
      files.push(file)
    }
    pages.push({ files, role, title, note })
    console.log(title)
  }
  async function openEvidence(save) {
    await tab()
    await choose(dashboard(), '优先级', 'P1')
    await choose(dashboard(), '负责人', 'developer')
    await expect(card('已验证').locator('strong')).toHaveText('1')
    await expect(dashboard().locator('.ratio')).toContainText('100.0%')
    await card('已验证').click()
    await expect(region('案例明细')).toContainText(question)
    await expect(button('查看验证证据')).toBeVisible()
    if (save) {
      await capture([dashboard().locator('.metrics'), region('案例明细')], '开发者', '从「已验证」进入案例明细',
        '按 developer 和 P1 筛选，唯一一条案例已验证。点击「已验证」查看明细，100% 仅代表这次筛选的结果。')
    }
    await button('查看验证证据').click()
    const evidence = page.getByRole('list', { name: '复测历史' }).locator('li.evidence')
    await expect(evidence).toBeInViewport()
    await expect(evidence.locator('details')).toHaveAttribute('open', '')
    for (const value of [answer, criteria, reason, 'developer', '实际测试时间', '客服助手 v1.1']) {
      await expect(evidence).toContainText(value)
    }
    if (save) await capture(evidence, '开发者', '从复测记录核对通过依据',
      '查看测试时间、目标版本、实际输出和判定理由。保存时的参考答案与通过标准一并留存。')
  }

  try {
    await login('admin')
    await button('失败案例库').click()
    await tab()
    await expect(dashboard()).toContainText('当前筛选范围内暂无案例')
    await expect(dashboard().locator('.ratio strong')).toHaveText('—')
    await button('项目概览').click()
    const runs = Promise.all(['agent-demo-A', target].map(async id => {
      const created = await waitPost('/api/v1/runs', id)
      const run = await created.json()
      const query = '/runs/' + run.id
      await expect.poll(async () => (await get(query)).status, { timeout: 40000 }).toBe('COMPLETED_WITH_ERRORS')
      const result = (await get(query)).results.find(row => row.case_id === 'CS-001')
      expect(result).toMatchObject({ status: 'SUCCEEDED', score: { state: 'SCORED', passed: id === target } })
      return { agent: id, run: run.id, result: result.id, output: result.output, passed: result.score.passed }
    }))
    await button('运行 A/B 演示').click()
    const [a, b] = await runs
    assert.match(a.output, /没有限制/)
    assert.equal(b.output, answer)
    await button('评测批次').click()
    await page.getByRole('row').filter({ hasText: a.run }).click()
    await page.getByRole('row').filter({ hasText: 'CS-001' }).getByText('CS-001', { exact: true }).click()
    const dialog = page.getByRole('dialog', { name: 'detail', exact: true })
    await expect(dialog).toContainText(a.output)
    await capture(dialog, '管理员', 'A 漏掉了两个退款条件',
      '调用成功，回答却说“没有限制”。原始批次保留了问题、回答和评分，直接从这条失败结果收录。')
    const imported = waitPost('/from-result')
    await button('加入回归库', dialog).click()
    const response = await imported
    assert.equal(response.status(), 201)
    const record = await response.json()
    expect(record).toMatchObject({ status: 'PENDING_CONFIRMATION', input: question, source_run_id: a.run,
      source_result_id: a.result, actual_answer: a.output, reference_answer: answer })
    path = '/failure-cases/' + record.id
    assert.equal((await post('/failure-cases/from-result', { result_id: a.result }, 409)).code, 'ALREADY_IMPORTED')
    await button('已收录 · 查看案例', dialog).click()
    await button('编辑案例').click()
    await expect(page.getByLabel('请补充或核对参考答案')).toHaveValue(answer)
    await page.getByLabel('通过标准（选填）').fill(criteria)
    await button('确认参考答案并保存').click()
    await expect(region('案例详情')).toContainText('当前状态：已确认')
    await capture(region('案例详情'), '管理员', '把退款条件写进通过标准',
      '确认参考答案。只有同时说明购买后 7 天内、商品未使用，且不承诺无条件退款的回答才能通过。')
    const before = await analytics()
    const draft = region('辅助起草失败原因')
    const generated = waitPost('/reason-drafts')
    await button('AI 起草失败原因').click()
    const ai = await generated
    assert.equal(ai.status(), 201, await ai.text())
    const proposal = await ai.json()
    expect(proposal).toMatchObject({ source: 'AI', model })
    assert.ok(proposal.evidence.length && proposal.checks.length)
    const confirmed = await get(path)
    assert.equal(confirmed.pass_criteria, criteria)
    for (const item of proposal.evidence) assert.ok(confirmed[item.field].includes(item.quote))
    assert.deepEqual((await analytics()).category_ranking, before.category_ranking)
    await expect(draft).toContainText(model)
    await capture(draft, '管理员', '对照原文核查 AI 建议',
      '本机千问给出类型、摘录与排查建议。此时未保存正式分类，看板排行保持不变。')
    await choose(draft, '确认主类型', category)
    await draft.getByLabel('业务场景标签').fill('售后，退款申请')
    await draft.getByLabel('失败原因草稿（可修改）').fill('A 回答“没有限制”，遗漏购买后 7 天内、商品未使用两个必要条件。')
    await button('确认并保存失败原因和分类').click()
    await expect(page.getByText('失败原因已确认并保存。')).toBeVisible()
    expect((await get(path)).reason_review).toMatchObject({ confirmed_category: category, suggested_category: proposal.category, model })
    expect((await analytics()).category_ranking[0]).toEqual({ category, total: 1, unresolved: 1 })
    await button('分派负责人').click()
    await choose(panel(), '负责人', 'developer')
    await button('保存分派').click()
    await expect(panel().locator('.metadata')).toContainText('developer')
    await button('设置优先级').click()
    await choose(panel(), '优先级', 'P1')
    await button('保存优先级').click()
    await expect(panel().locator('.metadata')).toContainText('P1')
    await capture(panel(), '管理员', '确认条件遗漏，分派给开发者',
      '主类型只计一次。售后和退款申请保留为业务标签，负责人、优先级和每次变更均可追溯。')

    await login('developer')
    await button('失败案例库').click()
    await button('查看详情').click()
    await button('开始处理', panel()).click()
    await expect(status()).toHaveText('修复中')
    await button('提交修复', panel()).click()
    await choose(panel(), '目标 Agent', target)
    await panel().getByLabel('目标版本', { exact: true }).fill('B')
    await panel().getByLabel('修复说明', { exact: true }).fill(fix)
    await button('确认提交修复').click()
    await expect(status()).toHaveText('待验证')
    const pending = await snapshot()
    expect(pending.tracking).toMatchObject({ target_agent_id: target, target_version: 'B', fix_note: fix,
      category, assignee_id: 'developer', priority: 'P1', repair_status: 'PENDING_VERIFICATION' })
    assert.ok(pending.tracking.round_id)
    await capture(panel().locator('.plan'), '开发者', '将复测目标锁定为模拟 B',
      '开发者提交修复说明，指定客服助手 v1.1 和版本 B，生成独立验证轮次。这里演示如何验证候选回答，未改动模拟 Agent。')
    await button('验证本次修复').click()
    const form = page.getByRole('form', { name: '记录复测' })
    const select = form.getByRole('combobox', { name: '复测 Agent' })
    await expect(select).toBeDisabled()
    await expect(select).toHaveValue(target)
    await button('自动获取回答').click()
    await expect(form).toContainText('服务返回版本 B', { timeout: 15000 })
    await expect(form.getByLabel('本次实际输出')).toHaveValue(answer)
    await expect(status()).toHaveText('待验证')
    assert.deepEqual(await get(path + '/retests'), [])
    await choose(form, '复测结果', 'PASS')
    await form.getByLabel('判断原因').fill(reason)
    await capture(form, '开发者', 'B 的回答同时满足两个条件',
      '本轮绑定候选 Agent 和版本 B。自动取回答后仍待验证，核对期限和使用状态，再选择通过并填写理由。')
    const saving = waitPost('/retests')
    await button('保存复测').click()
    const saved = await saving
    assert.equal(saved.status(), 201, await saved.text())
    const payload = saved.request().postDataJSON()
    await expect(status()).toHaveText('已验证')
    const verified = await snapshot()
    const [review] = verified.retests
    assert.equal(verified.retests.length, 1)
    expect(review).toMatchObject({ verdict: 'PASS', reason, actual_output: answer, created_by: 'developer',
      reference_snapshot: answer, criteria_snapshot: criteria, target_agent_id: target, target_version: 'B',
      actual_version: 'B', version_source: 'REPORTED', round_id: pending.tracking.round_id, verification_effect: 'VERIFICATION_PASS' })
    assert.ok(review.call_id && review.config_snapshot && review.tested_at)
    assert.equal(verified.tracking.verified_retest_id, review.id)
    assert.deepEqual(verified.events.map(e => e.action).reverse(), ['CLASSIFY', 'ASSIGN', 'SET_PRIORITY', 'START', 'SUBMIT_FIX', 'VERIFICATION_PASS'])
    assert.equal(verified.events[0].retest_id, review.id)
    expect(verified.counts).toMatchObject({ TOTAL: 1, VERIFIED: 1, LATEST_PASS: 1, REOPENED: 0 })
    await button('返回列表').click()
    await openEvidence(true)

    await reboot('developer', verified)
    const replay = await post(path + '/retests', payload, 200)
    assert.equal(replay.id, review.id)
    assert.deepEqual(await snapshot(), verified)
    await login('reviewer')
    await button('失败案例库').click()
    await openEvidence(false)
    await button('重开案例', panel()).click()
    await panel().getByLabel('重开理由').fill(reopen)
    await button('确认重开', panel()).click()
    await expect(status()).toHaveText('已重开')
    await expect(panel()).toContainText(reopen)
    const reopened = await snapshot()
    assert.deepEqual(reopened.retests, verified.retests)
    assert.deepEqual(reopened.events.slice(1), verified.events)
    expect(reopened.events[0]).toMatchObject({ action: 'REOPEN', reason: reopen, actor: 'reviewer', retest_id: review.id })
    expect(reopened.counts).toMatchObject({ TOTAL: 1, VERIFIED: 0, REOPENED: 1, LATEST_PASS: 1, LATEST_FAIL: 0 })
    const reopenEvent = panel().getByRole('list', { name: '跟踪时间线' }).getByRole('listitem').first()
    await capture([reopenEvent, panel().locator('.plan')], '评审者',
      '评审者明确记录重开理由', '首次重启后 6 条事件与 1 条复测一致。评审者要求补测边界情况，主动重开。此操作不表示 B 发生退化。')
    await button('返回看板').click()
    await expect(card('已验证').locator('strong')).toHaveText('0')
    await expect(card('已重开').locator('strong')).toHaveText('1')
    await expect(card('最近通过').locator('strong')).toHaveText('1')
    await expect(dashboard().locator('.ratio strong')).toHaveText('0.0%')
    await expect(button('验证通过 1 次')).toBeVisible()
    await button('重开 1 次').click()
    await card('已重开').click()
    await expect(region('案例明细')).toContainText('已重开')
    await capture([dashboard().locator('.metrics'), region('新增案例趋势与修复事件')], '评审者', '已重开，最近一次复测仍通过',
      '看板分别统计当前进度和复测结论。第二次重启后，7 条事件与原复测快照逐项一致，未新增失败记录。')
    await reboot('reviewer', reopened)
    await button('失败案例库').click()
    await button('查看详情').click()
    await expect(status()).toHaveText('已重开')
    const timeline = panel().getByRole('list', { name: '跟踪时间线' })
    await expect(timeline.getByRole('listitem')).toHaveCount(7)
    await expect(timeline).toContainText(reopen)
    await button('查看验证证据', panel()).click()
    await expect(page.locator('li.evidence')).toContainText(reason)
    assert.deepEqual(errors, [])
    const evidence = { source: 'SIMULATED', caseId: 'CS-001', question, automation: 'Playwright / Edge',
      checkedAt: new Date().toISOString(), pids, a, b, verified, reopened, replayId: replay.id }
    writeFileSync(join(dir, 'CS-001.json'), JSON.stringify(evidence, null, 2) + '\n')
    await report(browser, dir, pages, evidence)
  } catch (error) {
    if (page && !page.isClosed()) await page.screenshot({ path: join(dir, 'failure.png'), fullPage: true }).catch(() => {})
    throw error
  } finally {
    await browser.close()
  }
}
