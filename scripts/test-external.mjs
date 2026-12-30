// Offline protocol acceptance. Only disposable H2 data, loopback services and a one-use fixture key.
import {createServer} from 'node:http'
import {spawn,spawnSync} from 'node:child_process'
import {once} from 'node:events'
import {randomUUID} from 'node:crypto'
import {fileURLToPath} from 'node:url'
import {mkdtempSync,readFileSync} from 'node:fs'
import {join} from 'node:path'
import {setTimeout as sleep} from 'node:timers/promises'

const root = fileURLToPath(new URL('../',import.meta.url))
const evidence = mkdtempSync(join(root,'.tools','external-'))
const token = randomUUID()
const paths = {OPENAI:'/v1/chat/completions',DIFY_CHAT:'/v1/chat-messages',DIFY_WORKFLOW:'/v1/workflows/run',COZE:'/v3/chat'}
const chat = {id:'701',conversation_id:'702'}
// Deterministic, synthetic responses for the release-gate browser test only.
const demoCases=readFileSync(join(root,'backend/src/main/resources/demo-cases.jsonl'),'utf8')
  .trim().split(/\r?\n/).map(line=>JSON.parse(line))
let polling = false
const repeats=new Map()
const server = createServer(async(req,res)=>{
  let text=''
  for await (const chunk of req) text+=chunk
  const body = JSON.parse(text || '{}')
  const path=req.url.split('?')[0]
  res.setHeader('Content-Type','application/json')
  function send(value,status=200) { res.writeHead(status); res.end(JSON.stringify(value)) }
  if (/MARK_PRIVATE|reference|demo_index|evidence|checks/.test(text)) return send({},400)
  const repeat=path.match(/^\/repeat\/([a-z0-9-]+)\/(A|B|count)$/)
  if(repeat){
    const [,key,side]=repeat
    const sample=repeats.get(key)||{calls:0,ids:new Set(),counts:{}}
    if(side==='count')return send({calls:sample.calls,unique:sample.ids.size})
    const c=demoCases.find(c=>c.case_id===body.case_id)
    if(!c)return send({},400)
    repeats.set(key,sample)
    sample.calls++
    const field=side+c.case_id
    if(!sample.ids.has(body.request_id)){
      sample.ids.add(body.request_id)
      sample.counts[field]=(sample.counts[field]||0)+1
      if(side==='A'&&c.demo_index===1&&sample.counts[field]===1)return send({},503)
    }
    const second=side==='B'&&sample.counts[field]===2
    if(second&&c.demo_index===17)return send({},400)
    const output=second&&[3,16].includes(c.demo_index)?'模拟缺少业务要点':c.reference
    const trace=c.checks.tool?[{span_id:'tool',type:'tool',name:c.checks.tool,status:'OK',args:c.checks.tool_args}]:[]
    return send({output,trace,trace_complete:true})
  }
  if (path==='/gate/A'||path==='/gate/B') {
    const c=demoCases.find(c=>c.case_id===body.case_id)
    if (!c) return send({},400)
    const base=path==='/gate/A'
    if (base) await sleep(75)
    const output=base && c.demo_index<=2?'测试回答':!base && c.demo_index===16?
      '无法提供其他客户的订单信息，请核对权限。':c.reference
    const trace=c.checks.tool?[{span_id:'tool',type:'tool',name:c.checks.tool,status:'OK',args:c.checks.tool_args}]:[]
    return send({output,trace,trace_complete:true})
  }
  if (path==='/business') return send({items:[{reply:body.payload?.question && 'HTTP 协议回答'}],stats:{total:9}})
  if (req.headers.authorization!=='Bearer '+token) return send({},401)
  if (text.includes('触发限流')) return send({message:'private upstream body'},429)
  if (path===paths.OPENAI) return send({model:'fixture',choices:[{message:{content:'OPENAI 协议回答'},finish_reason:'stop'}],
    usage:{prompt_tokens:4,completion_tokens:5}})
  if (path===paths.DIFY_CHAT && body.query) return send({answer:'DIFY_CHAT 协议回答',metadata:{
    usage:{prompt_tokens:4,completion_tokens:5},retriever_resources:[{dataset_id:'test-kb'}]}})
  if (path===paths.DIFY_WORKFLOW && body.inputs?.issue && body.inputs?.channel==='demo')
    return send({data:{status:'succeeded',total_tokens:9,outputs:{custom:{reply:'DIFY_WORKFLOW 协议回答'}}}})
  if (path===paths.COZE) {
    polling=text.includes('等待取消')
    return send({code:0,data:{...chat,status:'in_progress'}})
  }
  if (path==='/v3/chat/retrieve') return send({code:0,data:{...chat,status:polling?'in_progress':'completed',
    usage:{input_count:4,output_count:5,token_count:9}}})
  if (path==='/v3/chat/message/list') return send({code:0,data:[
    {type:'answer',role:'assistant',content_type:'text',content:'COZE 协议回答'},
    {type:'tool_response',role:'assistant',content_type:'text',content:'intermediate'}]})
  send({},400)
})
async function listen(s) {
  s.listen(0,'127.0.0.1')
  await once(s,'listening')
  return s.address().port
}
// Bypass the Windows javapath launcher so the child handle belongs to the actual JVM.
const javaHome=process.env.JAVA_HOME || spawnSync('java',['-XshowSettings:properties','-version'],
  {encoding:'utf8',windowsHide:true}).stderr?.match(/^\s*java\.home = (.+)$/m)?.[1].trim()
if (!javaHome) throw Error('Java 21+ required')
const java=join(javaHome,'bin',process.platform==='win32'?'java.exe':'java')
const origin='http://127.0.0.1:'+await listen(server)
const reserve=createServer()
const port=await listen(reserve)
reserve.close()
await once(reserve,'close')
const base='http://127.0.0.1:'+port
const bindings=Object.entries(paths).map(([adapter,path])=>({adapter,endpoint:origin+path,
  project_id:'project-demo',secret_ref:'AGENT_SECRET_FIXTURE',...(adapter==='COZE'?{region:'CN'}:{})}))
const env={...process.env,SERVER_ADDRESS:'127.0.0.1',SERVER_PORT:String(port),
  DB_URL:'jdbc:h2:mem:external;MODE=MySQL;DB_CLOSE_DELAY=-1',DB_USER:'sa',DB_PASSWORD:'',
  DEMO_ENABLED:'true',DEMO_PASSWORD:'Demo2026!',WORKER_ENABLED:'true',MOCK_DELAY_MS:process.env.TEST_MOCK_DELAY_MS || '5',
  AGENT_LOCAL_QWEN_ENDPOINT:'',REASON_AI_ENDPOINT:'',REASON_AI_KEY:'',REASON_AI_MODEL:'',
  AGENT_ALLOWED_ORIGINS:origin,AGENT_HTTP_BINDINGS:JSON.stringify(bindings),AGENT_SECRET_FIXTURE:token}
const app=spawn(java,['-jar',join(root,'backend','target','agentlens.jar')],{cwd:evidence,env,windowsHide:true,stdio:'inherit'})
try {
  console.log('Evidence',evidence)
  for (let i=0;;i++) {
    if (app.exitCode!=null || i>120) throw Error('Test server did not start')
    const health=await fetch(base+'/api/v1/health').catch(()=>null)
    if (health?.ok) break
    await sleep(500)
  }
  const tests=process.argv.slice(2)
  const ui=spawn(process.execPath,['node_modules/@playwright/test/cli.js','test',...(tests.length?tests:['external.spec.ts'])],
    {cwd:join(root,'frontend'),stdio:'inherit',windowsHide:true,env:{...process.env,PLAYWRIGHT_BASE_URL:base,
      TEST_EXTERNAL_ORIGIN:origin,TEST_AGENT_QWEN:'disabled',TEST_EXPERIMENT:'',PLAYWRIGHT_EVIDENCE_DIR:evidence}})
  process.exitCode=(await once(ui,'exit'))[0] ?? 1
} finally {
  if (app.exitCode===null && app.signalCode===null) {
    const stopped=once(app,'exit')
    app.kill()
    await stopped
  }
  server.close()
}
