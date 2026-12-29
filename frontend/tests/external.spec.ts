import {test,expect} from '@playwright/test'
import {join} from 'node:path'
import {writeFileSync} from 'node:fs'

test('外部接入配置、试问、评测、复测与取消均使用本机协议服务',async({page})=>{
  const origin=process.env.TEST_EXTERNAL_ORIGIN
  test.skip(!origin,'通过 scripts/test-external.mjs 启动独立本机服务')
  test.setTimeout(150000)
  const evidence=process.env.PLAYWRIGHT_EVIDENCE_DIR!
  await page.goto('/')
  await page.getByRole('button',{name:'进入工作空间'}).click()
  const center=page.getByRole('button',{name:'Agent 接入中心',exact:true})
  await center.click()
  const dialog=page.getByRole('dialog')
  const get=async(path:string)=>(await page.request.get('/api/v1'+path)).json()
  async function post(path:string,data?:unknown){
    const csrf=await get('/auth/csrf')
    const res=await page.request.post('/api/v1'+path,{data,headers:{[csrf.header_name]:csrf.token,'Idempotency-Key':crypto.randomUUID()}})
    expect(res.ok(),path+' '+res.status()).toBeTruthy()
    return res.json()
  }
  const project_id='project-demo'
  async function dataset(input:string) {
    const ds=await post('/datasets/import',{project_id,name:'协议测试',jsonl:JSON.stringify({
      case_id:'external-1',input,reference:'MARK_PRIVATE',checks:{manual:true}})})
    await post('/datasets/'+ds.id+'/publish')
    return ds.id
  }
  const dataset_id=await dataset('协议问题')
  const failure=await post('/failure-cases',{project_id,title:'协议测试',input:'复测问题',actual_answer:'MARK_PRIVATE',
    reference_answer:'MARK_PRIVATE',pass_criteria:'MARK_PRIVATE'})
  const records: {adapter:string;agent:string;run:string;result:string;single:string;batch:string;
    source:string;status:string;output:string;total_tokens:number;duration_ms:number;poll_count?:number;attempts:number}[]=[]
  for (const adapter of ['OPENAI','DIFY_CHAT','DIFY_WORKFLOW','COZE','HTTP']) {
    await page.getByRole('button',{name:'添加配置'}).click()
    await dialog.getByLabel('接入方式').selectOption(adapter)
    await dialog.getByLabel('配置名称').fill('协议 '+adapter)
    if (adapter==='HTTP') {
      await dialog.getByLabel('接口地址').fill(origin+'/business')
      await dialog.getByLabel('请求映射').fill('{"input":"payload.question"}')
      await dialog.getByLabel('响应映射').fill('{"output":"items.0.reply","total_tokens":"stats.total"}')
    } else {
      if (adapter==='COZE') {
        await dialog.getByLabel('部署区域').selectOption('GLOBAL')
        await expect(dialog.getByRole('status')).toContainText('未配置')
        await dialog.getByLabel('部署区域').selectOption('CN')
        await dialog.getByLabel('智能体 ID').fill('123')
      }
      await dialog.getByLabel('获准服务地址').selectOption({index:1})
      await dialog.getByLabel('服务端密钥引用').selectOption('AGENT_SECRET_FIXTURE')
      if (adapter==='OPENAI') await dialog.getByLabel('模型 ID').fill('fixture-private-model')
      else await dialog.getByLabel('测试用户标识').fill('fixture-user')
      if (adapter==='DIFY_WORKFLOW') {
        await dialog.getByLabel('问题输入变量').fill('issue')
        await dialog.getByLabel('固定业务变量').fill('{"channel":"demo"}')
        await dialog.getByLabel('回答路径').fill('custom.reply')
        await page.setViewportSize({width:390,height:844})
        expect(await dialog.evaluate(el=>el.scrollWidth<=el.clientWidth+1)).toBeTruthy()
        await page.screenshot({path:join(evidence,'workflow.png')})
        await page.setViewportSize({width:1440,height:1000})
      }
    }
    const saved=page.waitForResponse(r=>r.url().endsWith('/agents') && r.request().method()==='POST')
    await dialog.getByRole('button',{name:'保存新配置'}).click()
    const agent=await (await saved).json()
    expect(agent.adapter).toBe(adapter)
    const trial=async(input:string)=>{
      await dialog.getByLabel('试问内容').fill(input)
      await dialog.getByRole('button',{name:'发送试问'}).click()
    }
    if (adapter==='OPENAI') {
      await trial('触发限流')
      await expect(dialog).toContainText('连接异常')
      await expect(dialog).not.toContainText('private upstream body')
    }
    await trial('独立问题')
    await expect(dialog.getByTestId('trial-answer')).toHaveText(adapter+' 协议回答')
    await expect(dialog).toContainText('协议测试通过')
    await expect(dialog).not.toContainText('真实连接成功')
    if (adapter==='COZE') await page.screenshot({path:join(evidence,'coze.png')})
    await page.keyboard.press('Escape')
    const run=await post('/runs',{project_id,agent_id:agent.id,dataset_id,max_requests:1,max_retries:0})
    const detail=()=>get('/runs/'+run.id)
    await expect.poll(async()=>(await detail()).metrics.done,{timeout:15000}).toBe(1)
    const result=(await detail()).results[0]
    expect(result).toMatchObject({status:'SUCCEEDED',output:adapter+' 协议回答',usage:{total_tokens:9}})
    expect(result.attempts).toHaveLength(1)
    expect((await get('/results/'+result.id)).output).toBe(result.output)
    expect(result.attempts[0].usage.total_tokens).toBe(9)
    if (adapter==='COZE') expect(result.attempts[0].poll_count).toBe(1)
    if (adapter==='DIFY_CHAT') expect(result.retrieval_dataset_ids).toEqual(['test-kb'])
    const url='/failure-cases/'+failure.id+'/retest-calls'
    const single=await post(url,{agent_id:agent.id,case_updated_at:failure.updated_at})
    const batch=await post('/failure-cases/retest-batches',{project_id,agent_id:agent.id,request_id:crypto.randomUUID(),
      cases:[{id:failure.id,case_updated_at:failure.updated_at}]})
    for (const id of [single.id,batch.call_ids[0]]) {
      await expect.poll(async()=>(await get(url+'/'+id)).status,{timeout:15000}).toBe('SUCCEEDED')
      expect((await get(url+'/'+id)).actual_output).toBe(result.output)
    }
    records.push({adapter,agent:agent.id,run:run.id,result:result.id,single:single.id,batch:batch.id,
      source:result.source,status:result.status,output:result.output,total_tokens:result.usage.total_tokens,
      duration_ms:result.duration_ms,poll_count:result.poll_count,attempts:result.attempts.length})
  }
  await page.reload()
  await center.click()
  for (const {adapter} of records) {
    const card=page.locator('.agent-card').filter({has:page.getByRole('heading',{name:'协议 '+adapter,exact:true})})
    await expect(card.locator('.verification')).toContainText('协议测试通过')
    await expect(card.locator('.verification')).toContainText('v1')
  }
  await page.screenshot({path:join(evidence,'cards.png'),fullPage:true})
  const summary=JSON.stringify(await get('/agents?project_id='+project_id))
  for (const term of ['fixture-user','AGENT_SECRET_FIXTURE',origin!]) expect(summary).not.toContain(term)
  const compare=await get('/comparisons?baseline_run_id='+records[0].run+'&candidate_run_id='+records[1].run)
  expect(compare).toMatchObject({paired:0,incomparable:1,delta:null})
  const report=await post('/reports',{baseline_run_id:records[0].run,candidate_run_id:records[1].run,mode:'redacted'})
  const html=await (await page.request.get('/api/v1/reports/'+report.id+'/html')).text()
  expect(html).toContain('暂无可比样本')
  for (const term of ['fixture-private-model','MARK_PRIVATE','AGENT_SECRET_FIXTURE',origin!]) expect(html).not.toContain(term)
  writeFileSync(join(evidence,'redacted.html'),html)
  const run=await post('/runs',{project_id,agent_id:records[3].agent,dataset_id:await dataset('等待取消')})
  await expect.poll(async()=>(await get('/runs/'+run.id)).request_count).toBe(1)
  await page.waitForTimeout(600)
  await post('/runs/'+run.id+'/cancel')
  await expect.poll(async()=>(await get('/runs/'+run.id)).status).toBe('CANCELLED')
  expect((await get('/runs/'+run.id)).results[0]).toMatchObject({status:'CANCELLED',error_code:'USER_CANCELLED'})
  const pair=await post('/agents/local-service-pair',{project_id})
  await page.getByRole('button',{name:'添加配置'}).click()
  await dialog.getByLabel('接入方式').selectOption('CUSTOMER_SERVICE_V1')
  await dialog.getByLabel('客服底层模型服务').selectOption('OPENAI')
  await dialog.getByLabel('获准服务地址').selectOption({index:1})
  await dialog.getByLabel('服务端密钥引用').selectOption('AGENT_SECRET_FIXTURE')
  await dialog.getByLabel('配置名称').fill('外部客服模板')
  await dialog.getByLabel('模型 ID').fill('fixture')
  await dialog.getByLabel('业务手册版本').selectOption(pair.knowledge_id)
  await dialog.getByRole('button',{name:'保存新配置'}).click()
  await dialog.getByLabel('试问内容').fill('查一下订单 DEMO-022')
  await dialog.getByRole('button',{name:'发送试问'}).click()
  await expect(dialog).toContainText('程序链路完整')
  await expect(dialog).toContainText('query_order')
  await expect(dialog).toContainText('OPENAI 协议回答')
  await page.keyboard.press('Escape')
  const workflowCard=page.locator('.agent-card').filter({hasText:'协议 DIFY_WORKFLOW'})
  await workflowCard.getByText('发布新版本').click()
  await expect(dialog.getByLabel('回答路径')).toHaveValue('custom.reply')
  await expect(dialog.getByLabel('固定业务变量')).toHaveValue(/channel/)
  await dialog.getByLabel('变更说明').fill('修订测试变量')
  await dialog.getByLabel('问题输入变量').fill('another')
  await dialog.getByRole('button',{name:'发布新版本'}).click()
  await expect(dialog).toContainText('单条试问')
  await page.keyboard.press('Escape')
  await expect(workflowCard).toContainText('尚未试问')
  await expect(workflowCard).toContainText('v2')
  const old=await get('/runs/'+records[2].run)
  expect(old.manifest.agent_id).toBe(records[2].agent)
  expect(old.manifest.agent_version).toBe(1)
  const csrf=await get('/auth/csrf')
  const bad=await page.request.post('/api/v1/agents',{headers:{[csrf.header_name]:csrf.token},data:{
    project_id,name:'blocked',adapter:'HTTP',endpoint:origin+'/business',request_map:{reference:'q'}}})
  expect(bad.status()).toBe(400)
  await page.getByRole('button',{name:'退出登录'}).click()
  await page.getByLabel('账号',{exact:true}).fill('developer')
  await page.getByRole('button',{name:'进入工作空间'}).click()
  await expect(center).toBeVisible()
  expect((await page.request.get('/api/v1/agent-endpoints?project_id='+project_id)).status()).toBe(403)
  const dev=await post('/agents/'+records[0].agent+'/test',{input:'开发者试问'})
  expect(dev.verification).toBe('PROTOCOL')
  writeFileSync(join(evidence,'protocol.json'),JSON.stringify({source:'LOOPBACK_PROTOCOL_FIXTURES',dataset_id,records,cancelled:run.id,report:report.id,
    paired:compare.paired,incomparable:compare.incomparable,delta:compare.delta},null,2))
})
