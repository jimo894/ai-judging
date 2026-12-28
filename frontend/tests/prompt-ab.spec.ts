import {test,expect,type Page} from '@playwright/test'
import {join} from 'node:path'
import {mkdirSync} from 'node:fs'

const evidence=process.env.PLAYWRIGHT_EVIDENCE_DIR
const exp=process.env.TEST_EXPERIMENT
const live=process.env.TEST_AGENT_QWEN==='live'
async function login(page:Page) {
  await page.goto('/')
  await page.getByRole('button',{name:'进入工作空间'}).click()
  const panel=page.getByRole('region',{name:'本地千问提示词实验'})
  await expect(panel).toBeVisible()
  return panel
}

test('实验入口区分模拟、离线与其他行为参数差异',async({page})=>{
  const agent=(label:string)=>({id:'agent-local-service-'+label+'-v1',name:'预设 '+label,version:1,template:'CUSTOMER_SERVICE_V1',adapter:'LOCAL_QWEN'})
  await page.route('**/api/v1/agents?*',route=>route.fulfill({json:[agent('A'),agent('B')]}))
  await page.route('**/api/v1/runs?*',route=>route.fulfill({json:[]}))
  const preview={mode:'PROMPT_AB',ready:false,baseline:{},candidate:{},message:'本地模型离线',error_code:'OFFLINE'}
  let online=false
  await page.route('**/experiments/prompt-ab/preview',route=>route.fulfill({json:online?
    {...preview,ready:true,mode:'VERSION_AB',differences:['temperature']} :preview}))
  const panel=await login(page)
  await expect(page.getByRole('button',{name:'运行 A/B 演示'})).toBeVisible()
  await expect(panel).toContainText('本地模型离线')
  await expect(panel.getByRole('button',{name:'运行提示词对比'})).toBeDisabled()
  online=true
  await panel.getByRole('button',{name:'重新检查实验条件'}).click()
  await expect(panel).toContainText('温度不同')
  await expect(panel.getByRole('button',{name:'运行提示词对比'})).toHaveCount(0)
  await expect(panel.getByRole('button',{name:'运行普通版本对比'})).toBeEnabled()
})

test('真实历史实验按题追溯、人工入口、退化收录与脱敏报告',async({page})=>{
  test.skip(!exp||!live,'须由独立千问验收脚本指定实验')
  const panel=await login(page)
  const errors:string[]=[]
  page.on('pageerror',e=>errors.push(e.message))
  await panel.getByLabel('历史实验').selectOption(exp!)
  await panel.getByText('逐行查看提示词差异与实验条件').click()
  await expect(panel).toContainText('只输出发给客户')
  await expect(panel).toContainText('模型就绪')
  if(evidence) {
    mkdirSync(join(evidence,'screenshots'),{recursive:true})
    await page.screenshot({path:join(evidence,'screenshots','experiment.png'),fullPage:true})
  }
  await page.setViewportSize({width:390,height:844})
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBeTruthy()
  await page.setViewportSize({width:1440,height:1000})
  const pending=page.waitForResponse(r=>r.url().includes('/comparisons?')&&r.ok())
  await panel.getByRole('button',{name:'查看逐题对比'}).click()
  const c=await (await pending).json()
  expect(c.experiment_id).toBe(exp)
  const metrics=page.getByRole('table',{name:'两侧调用与计量'})
  await expect(metrics).toContainText(String(c.baseline_metrics.total_tokens))
  await expect(metrics).toContainText(String(c.candidate_metrics.total_tokens))
  if(evidence) await page.screenshot({path:join(evidence,'screenshots','comparison.png')})
  for(const [label,num] of [['持续通过',c.both_pass],['持续失败',c.both_fail],['不可比',c.incomparable]]) {
    await page.getByRole('button',{name:label,exact:true}).click()
    await expect(page.getByRole('button',{name:'并排对照'})).toHaveCount(num)
  }
  await page.getByRole('row').filter({hasText:'CS-020'}).getByText('并排对照').click()
  const dialog=page.getByRole('dialog')
  await dialog.getByText('查看结果与复核历史').first().click()
  await expect(dialog.getByText('保存复核')).toBeVisible()
  await dialog.getByText('返回并排对照').click()
  await dialog.getByText('当时的配置').first().click()
  await expect(dialog).toContainText(c.baseline.manifest.prompt_hash)
  await dialog.getByRole('button',{name:'关闭弹窗'}).click()
  await page.getByRole('button',{name:'生成验收报告'}).click()
  await page.getByRole('button',{name:'生成并预览'}).click()
  const report=page.frameLocator('iframe').locator('body')
  await expect(report).toContainText(exp!)
  await expect(report).toContainText('脱敏演示模式')
  await expect(report).not.toContainText(c.rows[0].baseline.output)
  await dialog.getByRole('button',{name:'关闭弹窗'}).click()
  await page.getByRole('button',{name:'版本对比',exact:true}).click()
  await page.getByRole('button',{name:'退化',exact:true}).click()
  if(c.regressed) {
    await page.getByRole('button',{name:'加入回归库'}).first().click()
    await page.getByRole('button',{name:/已收录 · 查看案例/}).first().click()
    await expect(page.getByRole('heading',{name:'失败案例库'}).first()).toBeVisible()
  }
  expect(errors).toEqual([])
})

test('双击提交仅创建一对，刷新后可以分别取消',async({page})=>{
  test.skip(!exp||!live,'仅在独立测试库创建额外的取消样本')
  const panel=await login(page)
  const response=page.waitForResponse(r=>r.url().endsWith('/experiments/prompt-ab')&&r.status()===202)
  await panel.getByRole('button',{name:'运行提示词对比'}).dblclick()
  const created=await (await response).json()
  await page.reload()
  await expect(panel.getByLabel('历史实验')).toHaveValue(created.id)
  await panel.getByRole('button',{name:'取消 B'}).click()
  await panel.getByRole('button',{name:'取消 A'}).click()
  await expect(panel.getByText('查看逐题对比')).toBeVisible({timeout:30000})
  await expect(panel.getByText(/已取消 25\/25/)).toHaveCount(2)
  const runs=await (await page.request.get('/api/v1/runs?project_id=project-demo')).json()
  expect(runs.filter((r:any)=>r.manifest.experiment?.id===created.id)).toHaveLength(2)
  await panel.getByText('查看逐题对比').click()
  await expect(page.getByText('暂无可比样本',{exact:true})).toBeVisible()
})
