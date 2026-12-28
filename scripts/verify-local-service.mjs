import { strict as assert } from 'node:assert'
import { mkdirSync, writeFileSync } from 'node:fs'
import { setTimeout as wait } from 'node:timers/promises'

// Explicit opt-in. Run only against a separate demo test database.
const port = Number(process.env.SERVICE_TEST_PORT)
assert(Number.isInteger(port) && port > 0 && port < 65536 && port !== 8080 && port !== 18980
  && process.env.TEST_AGENT_QWEN === 'live', '请指定独立测试库端口 SERVICE_TEST_PORT 和 TEST_AGENT_QWEN=live')
const dir = '.tools/service-check-' + Date.now()
mkdirSync(dir, { recursive:true })
const project_id = 'project-demo'
const save = (name, value) => writeFileSync(dir+'/'+name+'.json', JSON.stringify(value,null,2))
async function api(path, body) {
  const response = await fetch('http://127.0.0.1:'+port+'/api/v1'+path, {
    method:body ? 'POST':'GET', redirect:'error', signal:AbortSignal.timeout(75000),
    headers:{ 'Content-Type':'application/json', 'Idempotency-Key':crypto.randomUUID(),
      Authorization:'Basic '+Buffer.from('admin:'+(process.env.DEMO_PASSWORD || 'Demo2026!')).toString('base64') },
    body:body && JSON.stringify(body),
  })
  if (!response.ok) throw Error(path+' HTTP '+response.status)
  return path.endsWith('/html') ? response.text() : response.json()
}
console.log(dir)
const pair = await api('/agents/local-service-pair',{project_id})
assert.equal(pair.dataset_id,'dataset-demo-v1')
const agents = await Promise.all([pair.A,pair.B].map(a => api('/agents/'+a.id)))
const behavior = ({name,id,series_id,created_at,created_by,system_prompt,config_hash,...fields})=>fields
assert.deepEqual(behavior(agents[0]),behavior(agents[1]))
assert.notEqual(agents[0].system_prompt,agents[1].system_prompt)
await api('/agents/'+pair.A.id+'/health')
const sample = []
for (const a of agents) {
  const trial = await api('/agents/'+a.id+'/test',{input:'能帮我看看 demo-022 的包裹寄出了吗？'})
  assert.equal(trial.source,'LOCAL_QWEN')
  assert.equal(trial.trace.find(s=>s.name==='query_order')?.args.order_id,'DEMO-022')
  assert(trial.output.trim())
  sample.push(trial)
}
assert.equal(sample[0].context_hash,sample[1].context_hash)
save('sample',sample)
const ids = []
for (const a of agents) {
  const run = await api('/runs',{project_id,dataset_id:pair.dataset_id,agent_id:a.id,
    name:a.name+' · 第三阶段验收',max_requests:25,max_retries:0})
  console.log(a.name,run.id)
  ids.push(run.id)
  save('ids',ids)
}
for (const id of ids) {
  let run
  do {
    await wait(1500)
    run = await api('/runs/'+id)
  } while (['QUEUED','RUNNING'].includes(run.status))
  save(id,run)
  console.log(id,run.metrics)
}
const params = {baseline_run_id:ids[0],candidate_run_id:ids[1]}
const comparison = await api('/comparisons?'+new URLSearchParams(params))
save('comparison',comparison)
const {improved,regressed,unchanged,incomparable,paired,delta} = comparison
console.log({improved,regressed,unchanged,incomparable,paired,delta})
assert.equal(comparison.rows.length,25)
for (const {baseline:a,candidate:b} of comparison.rows) {
  for (const result of [a,b]) {
    assert.equal(result.source,'LOCAL_QWEN')
    assert.equal(result.attempts.length,1)
    assert.equal(result.status,'SUCCEEDED',result.id+' '+result.error_code)
    assert(result.output.trim() && result.trace_complete && result.context_hash)
    if (result.case.checks.manual) assert.equal(result.score.state,'UNKNOWN')
    if (result.case.checks.tool) {
      const tools = result.trace.filter(s=>s.type==='tool')
      assert.equal(tools.length,1)
      assert.equal(tools[0].status,'OK')
      assert.equal(tools[0].name,'query_order')
      assert.deepEqual(tools[0].args,result.case.checks.tool_args)
    }
  }
  assert.equal(a.context_hash,b.context_hash)
}
const report = await api('/reports',{...params,mode:'redacted'})
const html = await api('/reports/'+report.id+'/html')
for (const a of agents) assert(!html.includes(a.system_prompt) && !html.includes(a.knowledge_text))
assert(!html.includes('MOCK-2201') && !html.includes('127.0.0.1'))
writeFileSync(dir+'/redacted.html',html)
console.log('脱敏报告',report.id)
