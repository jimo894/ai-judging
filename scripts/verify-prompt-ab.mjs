// Run from repository root after building. No daily DB, remote URLs or existing processes.
import { strict as assert } from 'node:assert'
import { spawn, spawnSync } from 'node:child_process'
import { copyFileSync, mkdtempSync, openSync, writeFileSync, closeSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { createServer } from 'node:net'
import { setTimeout as wait } from 'node:timers/promises'
import { once } from 'node:events'

assert.equal(process.env.TEST_AGENT_QWEN,'live','真实测试需要显式设置 TEST_AGENT_QWEN=live')
const dir = mkdtempSync('.tools/prompt-ab-')
console.log('验收目录',dir)
const save = (file,value) => writeFileSync(join(dir,file),typeof value==='string'?value:JSON.stringify(value,null,2))
copyFileSync('backend/target/agentlens.jar',join(dir,'app.jar'))
const home = process.env.JAVA_HOME || spawnSync('java',['-XshowSettings:properties','-version'],{windowsHide:true,encoding:'utf8',timeout:10000})
  .stderr.match(/^\s*java.home = (.+)$/m)?.[1].trim()
assert(home,'未找到 Java')
async function freePort(port=0) {
  const server=createServer()
  server.listen(port,'127.0.0.1')
  await once(server,'listening')
  const actual=server.address().port
  await new Promise(done=>server.close(done))
  return actual
}
const port = await freePort()
const base = 'http://127.0.0.1:'+port
const local = 'http://127.0.0.1:'+await freePort(18980)
const project_id = 'project-demo'
const model = 'qwen2.5-1.5b-instruct'
const password = 'Demo2026!'
const env = {...process.env,DB_URL:'jdbc:h2:file:./'+dir+'/test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE;WRITE_DELAY=0',
  AGENT_LOCAL_QWEN_ENDPOINT:local+'/v1/chat/completions', REASON_AI_ENDPOINT:local+'/v1/chat/completions',
  REASON_AI_MODEL:model, REASON_AI_KEY:'',SERVER_ADDRESS:'127.0.0.1',DEMO_PASSWORD:password,
  DEMO_ENABLED:'true',WORKER_ENABLED:'true',MOCK_DELAY_MS:'35'}
const children=new Set()
function launch(name,exe,args,cwd='.',config=env) {
  const log=openSync(join(dir,name+'.log'),'a')
  const child=spawn(exe,args,{env:config,cwd,stdio:['ignore',log,log],windowsHide:true})
  closeSync(log)
  children.add(child)
  child.once('exit',()=>children.delete(child))
  return child
}
process.on('exit',()=>{for(const child of children)child.kill()})
async function stop(child) {
  if (!children.has(child)) return
  const exit=once(child,'exit')
  child.kill()
  await exit
}
async function ready(process,url) {
  for (let i=0;i<120;i++) {
    assert.equal(process.exitCode,null,'服务意外退出，检查验收目录日志')
    const r=await fetch(url+'/health',{signal:AbortSignal.timeout(1800)}).catch(()=>null)
    if(r?.ok && ['ok','UP'].includes((await r.json()).status)) return
    await wait(500)
  }
  throw Error('服务未就绪 '+url)
}
async function startApp() {
  const app=launch('app',join(home,'bin','java.exe'),['-Djava.io.tmpdir='+resolve(dir),'-jar',join(dir,'app.jar'),'--server.port='+port,'--spring.datasource.url='+env.DB_URL])
  await ready(app,base+'/api/v1')
  return app
}
async function api(path,body,key=crypto.randomUUID()) {
  const r=await fetch(base+'/api/v1'+path,{method:body?'POST':'GET',redirect:'error',signal:AbortSignal.timeout(80000),
    headers:{Authorization:'Basic '+Buffer.from('admin:'+password).toString('base64'),'Content-Type':'application/json','Idempotency-Key':key},
    body:body && JSON.stringify(body)})
  if (!r.ok) throw Error(path+' HTTP '+r.status+' '+(await r.json()).code)
  return path.endsWith('/html')?r.text():r.json()
}
async function finished(id) {
  for(let i=0;i<360;i++) {
    const run=await api('/runs/'+id)
    if(!['RUNNING','QUEUED'].includes(run.status)) return run
    if(i%8===0)console.log(id,run.metrics.done,run.metrics.success)
    await wait(1000)
  }
  throw Error('等待批次超时 '+id)
}
try {
  const engine=launch('engine',resolve('.tools/reason-ai/runtime/llama-server.exe'),['-m',model+'-q4_k_m.gguf',
    '--host','127.0.0.1','--port','18980','--alias',model,'-ngl','99','-c','8192','-np','1','--no-context-shift','--temp','0','--no-webui'],'.tools/reason-ai',process.env)
  await ready(engine,local)
  let app=await startApp()
  const pair=await api('/agents/local-service-pair',{project_id})
  const body={project_id,dataset_id:pair.dataset_id,baseline_agent_id:pair.A.id,candidate_agent_id:pair.B.id}
  const preview=await api('/experiments/prompt-ab/preview',body)
  assert(preview.ready,preview.message)
  assert.equal(preview.mode,'PROMPT_AB')
  assert.notEqual(preview.baseline_prompt,preview.candidate_prompt)
  const sample=[]
  for(const a of [pair.A,pair.B]) {
    const answer=await api('/agents/'+a.id+'/test',{input:'麻烦帮我看看 demo-022 寄出去没有？'})
    assert(answer.output.trim() && answer.source==='LOCAL_QWEN' && answer.purpose==='CONNECTION_TEST')
    assert.equal(answer.trace.find(s=>s.name==='query_order')?.args.order_id,'DEMO-022')
    sample.push(answer)
  }
  save('sample.json',sample)
  assert.equal(sample[0].context_hash,sample[1].context_hash)
  console.log('两侧小样本试问通过')
  if(process.argv.includes('--sample-only')) process.exitCode=0
  else {
    const key=crypto.randomUUID()
    const exp=await api('/experiments/prompt-ab',body,key)
    save('experiment.json',exp)
    console.log(exp)
    assert.deepEqual(await api('/experiments/prompt-ab',body,key),exp)
    assert.equal((await api('/runs?project_id='+project_id)).length,2)
    const {baseline_run_id,candidate_run_id}=exp
    const params={baseline_run_id,candidate_run_id}
    for(const id of Object.values(params)) console.log((await finished(id)).metrics)
    const path='/comparisons?'+new URLSearchParams(params)
    const c=await api(path)
    save('comparison.json',c)
    assert.equal(c.experiment_id,exp.id)
    assert.equal(c.mode,'PROMPT_AB')
    assert.equal(c.rows.length,25)
    assert.equal(c.improved+c.regressed+c.unchanged+c.incomparable,25)
    assert.equal(c.paired,25-c.incomparable)
    assert.equal(c.delta,c.paired?(c.improved-c.regressed)/c.paired:null)
    const ids=new Set(),errors=[]
    for(const row of c.rows) {
      for(const r of [row.baseline,row.candidate]) {
        ids.add(r.id)
        assert.equal(r.case_id,row.case_id)
        assert.equal(r.attempts.length,1)
        assert.equal(r.attempts[0].purpose,'EVALUATION')
        assert.equal(r.source,'LOCAL_QWEN')
        if(r.status!=='SUCCEEDED') { errors.push([r.id,r.error_code]); continue }
        assert(r.output.trim() && r.context_hash && r.trace_complete)
        assert.equal(r.trace.filter(s=>s.type==='model' && s.status==='OK').length,1)
        if (r.case.checks.manual) assert.equal(r.score.state,'UNKNOWN')
        if (r.case.checks.tool) {
          const steps=r.trace.filter(s=>s.type==='tool')
          assert.equal(steps.length,1)
          assert.equal(steps[0].name,'query_order')
          assert.equal(steps[0].status,'OK')
          assert.deepEqual(steps[0].args,r.case.checks.tool_args)
        }
      }
    }
    assert.equal(ids.size,50)
    console.log('配对',c.paired,c.improved,c.regressed,c.unchanged,c.incomparable,c.delta,c.flagged_cases,errors)
    const report=await api('/reports',{...params,mode:'redacted'})
    const html=await api('/reports/'+report.id+'/html')
    for(const text of [preview.baseline_prompt,preview.candidate_prompt,'127.0.0.1','MOCK-2201','secret_ref',
      ...c.rows.flatMap(r=>[r.input,r.baseline.output,r.candidate.output])].filter(Boolean)) assert(!html.includes(text))
    save('redacted.html',html)
    save('report.json',report)
    console.log('报告',report.id)
    let browserExit=0
    if(process.argv.includes('--browser')) {
      const runner=launch('browser',process.execPath,['node_modules/@playwright/test/cli.js','test','tests/prompt-ab.spec.ts',
        'tests/demo.spec.ts','tests/regression.spec.ts','tests/customer-service.spec.ts','--timeout=110000'],'frontend',
        {...env,TEMP:resolve(dir),TMP:resolve(dir),PLAYWRIGHT_BASE_URL:base,PLAYWRIGHT_EVIDENCE_DIR:resolve(dir),TEST_EXPERIMENT:exp.id,SERVICE_RUN_IDS:Object.values(params).join(',')})
      browserExit=(await once(runner,'exit'))[0]
    }
    await stop(app)
    app=await startApp()
    assert.deepEqual(await api('/experiments/prompt-ab',body,key),exp)
    assert.deepEqual(await api(path),c)
    assert.equal(await api('/reports/'+report.id+'/html'),html)
    console.log('重启后幂等、评分和报告一致')
    assert.equal(browserExit,0,'浏览器验证失败，请查看 browser.log')
    assert.equal(errors.length,0,'部分真实调用失败，详见 comparison.json')
  }
} finally {
  await Promise.all([...children].map(stop))
}
