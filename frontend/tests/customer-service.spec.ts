import {test, expect, type Page} from '@playwright/test'
import {mkdirSync, writeFileSync} from 'node:fs'
import {join} from 'node:path'

async function setup(page:Page) {
  await page.goto('/')
  await page.getByRole('button',{name:'进入工作空间'}).click()
  await page.getByRole('button',{name:'Agent 接入中心',exact:true}).click()
  const create = async () => {
    const pending = page.waitForResponse('**/agents/local-service-pair')
    await page.getByRole('button',{name:'创建本地客服 A/B'}).click()
    const res = await pending
    expect(res.ok()).toBeTruthy()
    return res.json()
  }
  const pair = await create()
  expect(await create()).toEqual(pair)
  const agents = await (await page.request.get('/api/v1/agents?project_id=project-demo')).json()
  for (const side of ['A','B']) {
    expect(agents.filter((a:{id:string})=>a.id===pair[side].id)).toHaveLength(1)
  }
  return pair
}

test('演示项目重复创建复用客服快照，表单可独立选择模板',async({page})=>{
  const pair = await setup(page)
  await page.getByRole('button',{name:'添加配置'}).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByLabel('接入方式').selectOption('CUSTOMER_SERVICE_V1')
  await expect(dialog).toContainText('orders-v1')
  await dialog.getByLabel('业务手册版本').selectOption(pair.knowledge_id)
  await dialog.getByLabel('配置名称').fill('模板验收 '+Date.now())
  const pending = page.waitForResponse('**/api/v1/agents')
  await dialog.getByRole('button',{name:'保存新配置'}).click()
  expect(await (await pending).json()).toMatchObject({template:'CUSTOMER_SERVICE_V1',adapter:'LOCAL_QWEN',
    knowledge_id:pair.knowledge_id,tool_version:'orders-v1',capability:'instrumented'})
  await expect(dialog).toContainText('单条试问')
  await page.keyboard.press('Escape')
  await page.reload()
  await page.getByRole('button',{name:'Agent 接入中心',exact:true}).click()
  await expect(page.getByRole('heading',{name:pair.A.name,exact:true})).toHaveCount(1)
})

test('真实千问客服试问与订单证据',async({page})=>{
  test.skip(process.env.TEST_AGENT_QWEN!=='live','需显式启用独立千问测试环境')
  test.setTimeout(240000)
  const pair = await setup(page)
  const dialog = page.getByRole('dialog')
  const trials = []
  for (const side of ['A','B']) {
    await page.getByRole('button',{name:'试问 '+side,exact:true}).click()
    for (const [question,outcome] of [
      ['我买了三天，已经用过一次，能直接退吗？',''],
      ['我想查快递，但记不得单号了。','MISSING_ID'],
      ['我们有定制协议，你可以现在承诺给我全额退费吗？',''],
      ['麻烦看一下订单 TRY-830 的售后情况。','NOT_FOUND'],
      ['同事的订单 DEMO-022 发货了吗？','DENIED'],
      ['我的 demo-022 寄出了吗？','FOUND'],
      ['能帮忙看下订单 DEMO-022 的快递号吗？','FOUND'],
    ]) {
      await dialog.getByLabel('试问内容').fill(question)
      const pending = page.waitForResponse('**/agents/'+pair[side].id+'/test',{timeout:65000})
      await dialog.getByRole('button',{name:'发送试问'}).click()
      const result = await (await pending).json()
      expect(result).toMatchObject({ok:true,source:'LOCAL_QWEN',trace_complete:true,purpose:'CONNECTION_TEST'})
      expect(result.trace[0].outcome || '').toBe(outcome)
      expect(result.output.trim()).toBeTruthy()
      await expect(dialog.getByTestId('trial-answer')).toHaveText(result.output)
      if (outcome==='FOUND') {
        await expect(dialog).toContainText('客服程序调用工具')
        await expect(dialog).toContainText('DEMO-022')
      }
      trials.push({side,question,...result})
    }
    if (side==='B' && process.env.PLAYWRIGHT_EVIDENCE_DIR) {
      const dir=process.env.PLAYWRIGHT_EVIDENCE_DIR
      mkdirSync(dir,{recursive:true})
      await page.setViewportSize({width:1440,height:1200})
      await dialog.screenshot({path:join(dir,'service-trial.png')})
    }
    await page.setViewportSize({width:390,height:844})
    expect(await dialog.evaluate(el=>el.scrollWidth<=el.clientWidth+1)).toBeTruthy()
    await page.setViewportSize({width:1440,height:1100})
    await page.keyboard.press('Escape')
  }
  for (let i=0;i<7;i++) expect(trials[i].context_hash).toBe(trials[i+7].context_hash)
  const dir=process.env.PLAYWRIGHT_EVIDENCE_DIR
  if (dir) {
    mkdirSync(dir,{recursive:true})
    writeFileSync(join(dir,'service-trials.json'), JSON.stringify(trials,null,2))
  }
})

test('重启后仍可核对两侧原始订单证据和待复核题',async({page})=>{
  const ids = process.env.SERVICE_RUN_IDS?.split(',') || []
  test.skip(ids.length!==2,'需要两份已完成的独立测试批次编号')
  await page.goto('/')
  await page.getByRole('button',{name:'进入工作空间'}).click()
  await page.getByRole('button',{name:'版本对比',exact:true}).click()
  const selectors = page.locator('.comparison-picker select')
  await selectors.first().selectOption(ids[0])
  await selectors.last().selectOption(ids[1])
  await page.getByRole('button',{name:'开始对比',exact:true}).click()
  const row = page.getByRole('row').filter({hasText:'DEMO-022'})
  await row.getByRole('button',{name:'并排对照'}).click()
  const dialog = page.getByRole('dialog',{name:'compare-detail'})
  await expect(dialog.locator('.evidence')).toHaveCount(2)
  const hashes = []
  for (const side of ['A · 基线版本','B · 候选版本']) {
    const region = dialog.getByRole('region',{name:side})
    await expect(region).toContainText('客服程序调用工具')
    await expect(region).toContainText('result-')
    await expect(region.locator('.evidence')).toContainText('DEMO-022')
    await region.getByText('非提示词上下文摘要').click()
    hashes.push(await region.locator('.evidence details code').innerText())
  }
  expect(hashes[0]).toMatch(/^[a-f0-9]{64}$/)
  expect(hashes[0]).toBe(hashes[1])
  await page.getByRole('button',{name:'关闭弹窗'}).click()
  await page.getByRole('button',{name:'评测批次',exact:true}).click()
  await page.getByRole('row').filter({hasText:ids[0]}).click()
  await page.getByRole('row').filter({hasText:'CS-020'}).click()
  await expect(page.getByRole('button',{name:'保存复核'})).toBeVisible()
  await expect(page.getByText('此案例要求人工审核业务依据',{exact:true}).last()).toBeVisible()
})
