import { expect, test, type Page } from '@playwright/test'
import { mkdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

const mode = process.env.TEST_AGENT_QWEN
const model = 'qwen2.5-1.5b-instruct'
const evidence = process.env.PLAYWRIGHT_EVIDENCE_DIR || '../.tools/phase1-evidence'

async function enter(page: Page, user = 'admin') {
  await page.goto('/')
  await page.getByLabel('账号',{exact:true}).fill(user)
  await page.getByRole('button',{name:'进入工作空间'}).click()
  await page.getByRole('button',{name:'Agent 接入中心',exact:true}).click()
}

async function configure(page: Page) {
  const name = '离线客服 ' + Date.now()
  await page.getByRole('button',{name:'添加配置'}).click()
  const form = page.getByRole('dialog',{name:'添加配置'})
  await form.getByLabel('接入方式').selectOption('LOCAL_QWEN')
  await form.getByLabel('本机模型').selectOption(model)
  await expect(form.getByLabel('接口地址')).toHaveCount(0)
  await form.getByLabel('配置名称').fill(name)
  const created = page.waitForResponse(r => r.url().endsWith('/agents') && r.request().method() === 'POST')
  await form.getByRole('button',{name:'保存新配置'}).click()
  const agent = await (await created).json()
  expect(agent).toMatchObject({name,model,adapter:'LOCAL_QWEN'})
  await expect(page.getByRole('dialog',{name:'单条试问'})).toContainText(name)
  return agent
}

test('评审者可看接入配置，无创建或试问入口', async ({page}) => {
  await enter(page,'reviewer')
  await expect(page.locator('.agent-card').first()).toBeVisible()
  await expect(page.getByRole('button',{name:/添加配置|测试连接与试问/})).toHaveCount(0)
})

test('切换项目后丢弃旧试问结果并清空表单', async ({page}) => {
  await enter(page)
  const csrf = await (await page.request.get('/api/v1/auth/csrf')).json()
  const project = await (await page.request.post('/api/v1/projects', {
    data: {name:'隔离试问 ' + Date.now()}, headers: {[csrf.header_name]:csrf.token},
  })).json()
  await page.reload()
  await page.getByRole('button',{name:'Agent 接入中心',exact:true}).click()
  const card = page.locator('.agent-card').filter({hasText:'模拟 Agent'}).first()
  await card.getByRole('button',{name:'测试连接与试问'}).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByLabel('试问内容').fill('上一项目的输入')
  let resume!: () => void
  const gate = new Promise<void>(resolve => { resume = resolve })
  await page.route('**/agents/*/test', async route => {
    const reply = await route.fetch()
    await gate
    await route.fulfill({response:reply})
  })
  const started = page.waitForRequest('**/agents/*/test')
  await dialog.getByRole('button',{name:'发送试问'}).click()
  await started
  await page.keyboard.press('Escape')
  await page.getByLabel('选择项目').selectOption(project.id)
  await expect(page.getByText('当前项目还没有 Agent')).toBeVisible()
  await page.getByRole('button',{name:'添加配置'}).click()
  const returned = page.waitForResponse('**/agents/*/test')
  resume()
  await returned
  await expect(dialog.getByLabel('配置名称')).toHaveValue('')
  await expect(page.getByTestId('trial-answer')).toHaveCount(0)
  await page.keyboard.press('Escape')
  await page.getByLabel('选择项目').selectOption('project-demo')
  await card.getByRole('button',{name:'测试连接与试问'}).click()
  await expect(dialog.getByLabel('试问内容')).toHaveValue('')
  await expect(page.getByTestId('trial-answer')).toHaveCount(0)
})

test('本地千问服务异常时保留输入且没有模拟回答', async ({page}) => {
  test.skip(!['offline','disabled'].includes(mode || ''), '显式指定不可用的测试服务')
  await enter(page)
  await configure(page)
  const dialog = page.getByRole('dialog',{name:'单条试问'})
  const question = '我的退货申请有进展吗？'
  await dialog.getByLabel('试问内容').fill(question)
  await dialog.getByRole('button',{name:'发送试问'}).click()
  await expect(dialog.getByRole('alert')).toContainText(mode === 'offline' ? 'OFFLINE' : 'LOCAL_DISABLED', {timeout:15000})
  await expect(dialog.getByLabel('试问内容')).toHaveValue(question)
  await expect(dialog.getByTestId('trial-answer')).toHaveCount(0)
  await page.screenshot({path:join(evidence,mode + '.png')})
})

test('本地千问真实生成、独立计量、正式评测与两种复测', async ({page}) => {
  test.skip(mode !== 'live','仅对显式指定的本地千问测试库执行')
  test.setTimeout(180000)
  const project_id = 'project-demo'
  await enter(page)
  const agent = await configure(page)
  const dialog = page.getByRole('dialog',{name:'单条试问'})
  const get = async (path: string) => (await page.request.get('/api/v1' + path)).json()
  const post = async (path: string, data?: unknown) => {
    const csrf = await get('/auth/csrf')
    const response = await page.request.post('/api/v1' + path, {data,
      headers:{[csrf.header_name]:csrf.token,'Idempotency-Key':crypto.randomUUID()}})
    expect(response.ok(),path + ' ' + response.status()).toBeTruthy()
    return response.json()
  }
  const runs = () => get('/runs?project_id=' + project_id)
  const initial = await runs()
  await dialog.getByRole('button',{name:'检查服务状态'}).click()
  await expect(dialog).toContainText('服务已就绪')
  await expect(dialog.getByTestId('trial-answer')).toHaveCount(0)
  const trials = []
  const questions = ['我想查快递，但记不得单号了。','我收到了破损的包裹，联系客服时需要准备什么？']
  for (const question of questions) {
    await dialog.getByLabel('试问内容').fill(question)
    const reply = page.waitForResponse(r => r.url().endsWith('/agents/' + agent.id + '/test'), {timeout:65000})
    await dialog.getByRole('button',{name:'发送试问'}).click()
    const result = await (await reply).json()
    expect(result).toMatchObject({ok:true,source:'LOCAL_QWEN',requested_model:model,purpose:'CONNECTION_TEST'})
    expect(result.output.trim().length).toBeGreaterThan(0)
    expect(result.usage.total_tokens).toBeGreaterThan(0)
    await expect(dialog.getByTestId('trial-answer')).toHaveText(result.output)
    await expect(dialog).toContainText('测试用量')
    trials.push({question,...result})
  }
  expect(trials[0].output).not.toEqual(trials[1].output)
  expect(await runs()).toHaveLength(initial.length)
  mkdirSync(evidence,{recursive:true})
  await page.screenshot({path:join(evidence,'live.png')})
  await page.setViewportSize({width:390,height:844})
  expect(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBeTruthy()
  await page.screenshot({path:join(evidence,'mobile.png')})
  await page.keyboard.press('Escape')
  await page.reload()
  await page.getByRole('button',{name:'Agent 接入中心',exact:true}).click()
  await expect(page.getByRole('heading',{name:agent.name})).toBeVisible()

  const sample = {case_id:'PHASE1-ONE',input:'订单送错了，我该怎么联系商家？',checks:{manual:true}}
  const ds = await post('/datasets/import',{project_id,name:'接入验收单题',jsonl:JSON.stringify(sample)})
  await post('/datasets/'+ds.id+'/publish')
  const run = await post('/runs',{project_id,agent_id:agent.id,dataset_id:ds.id,max_requests:1,max_retries:0})
  await expect.poll(async () => (await get('/runs/'+run.id)).metrics.done,{timeout:45000}).toBe(1)
  const completed = await get('/runs/'+run.id)
  const result = completed.results[0]
  expect(result).toMatchObject({source:'LOCAL_QWEN',status:'SUCCEEDED',requested_model:model,score:{state:'UNKNOWN'}})
  expect(result.attempts).toHaveLength(1)
  const record = await post('/failure-cases',{project_id,title:'接入验收', input:sample.input,
    actual_answer:'旧回答',reference_answer:'联系商家核对订单',pass_criteria:'给出联系途径'})
  const base = '/failure-cases/'+record.id
  const item = {id:record.id,case_updated_at:record.updated_at}
  const single = await post(base+'/retest-calls',{agent_id:agent.id,case_updated_at:record.updated_at})
  const batch = await post('/failure-cases/retest-batches',{project_id,agent_id:agent.id,request_id:crypto.randomUUID(),cases:[item]})
  const calls = []
  for (const id of [single.id,batch.call_ids[0]]) {
    const url = base+'/retest-calls/'+id
    await expect.poll(async () => (await get(url)).status,{timeout:65000}).toBe('SUCCEEDED')
    const call = await get(url)
    expect(call).toMatchObject({source:'LOCAL_QWEN',purpose:'RETEST',requested_model:model})
    expect(call.actual_output.trim().length).toBeGreaterThan(0)
    expect(call.actual_version).toBeUndefined()
    calls.push(call)
  }
  expect(await get(base+'/retests')).toHaveLength(0)
  writeFileSync(join(evidence,'live.json'), JSON.stringify({trials,completed,batch:batch.id,calls},null,2))
})
