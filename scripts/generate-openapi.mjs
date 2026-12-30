import { writeFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
const policies='/release-policies', drafts=policies+'/{id}/drafts', draft=drafts+'/{draftId}', version=policies+'/{id}/versions/{version}'
const repeat='/repeat-experiments', group=repeat+'/{id}'
const routes=[
 ['post',repeat+'/plan','只读核验多轮计划与预算'],['post',repeat,'确认启动多轮实验'],['get',repeat,'项目多轮实验摘要'],
 ['get',group,'实验和逐轮批次进度'],['post',group+'/cancel','取消实验及在途批次'],
 ['post',group+'/preview','按生效策略预览全轮验收'],['post',group+'/gates','保存多轮验收快照'],
 ['get',group+'/gates','多轮验收历史'],['get',group+'/gates/{gateId}','历史评分引用和稳定性矩阵'],
 ['get',policies+'/templates','策略示例模板'],['get',policies,'项目策略列表'],['get',policies+'/effective','当前生效策略'],
 ['post',policies,'新建策略或复制已发布版本'],['get',policies+'/{id}','策略详情与发布历史'],['post',drafts,'恢复为新草稿'],
 ['put',draft,'按修订号保存草稿'],['post',draft+'/validate','只读校验与范围解析'],['post',draft+'/simulate','只读对比试算'],
 ['post',draft+'/publish','发布不可变版本'],['get',version,'读取发布快照'],['post',version+'/activate','切换默认策略'],
 ['post','/release-gates/preview','只读预览上线验收'],['post','/release-gates','保存验收快照'],['get','/release-gates','项目验收历史'],['get','/release-gates/{id}','验收快照详情'],
 ['get','/health','健康检查'],['get','/me','当前账号'],['get','/projects','项目列表'],['post','/projects','创建项目'],['post','/projects/{id}/members','项目成员权限'],
 ['get','/datasets','数据集列表'],['post','/datasets/import','导入 JSONL 草稿'],['post','/datasets/{id}/publish','发布不可变版本'],['get','/agents','Agent 列表'],['post','/agents','创建 Agent 快照'],['post','/agents/{id}/test','连接测试'],
 ['get','/runs','运行列表'],['post','/runs','创建运行'],['get','/runs/{id}','运行详情'],['post','/runs/{id}/cancel','取消运行'],['get','/results/{id}','案例详情'],['post','/results/{id}/reviews','人工复核'],['get','/comparisons','版本配对比较'],['post','/traces/batch','接收步骤'],['get','/reports','报告列表'],['post','/reports','创建报告快照'],['get','/reports/{id}/html','下载离线 HTML'],['get','/audit','审计列表']
]
const text={type:'string',minLength:1}, positive={type:'integer',minimum:1}, count={type:'integer',minimum:0}
const ratio={type:'number',minimum:0,maximum:1,multipleOf:.0001}, nonzero={...ratio,exclusiveMinimum:true}
const level={type:'string',enum:['P0','P1','P2','P3']}, action={type:'string',enum:['REVIEW','BLOCK']}
const object=(properties,required=Object.keys(properties))=>({type:'object',additionalProperties:false,properties,required})
const rows=props=>({type:'array',items:object(props),uniqueItems:true})
const growth=object({enabled:{type:'boolean'},limit:{type:'number',minimum:0,multipleOf:.0001},action,
 missing:{type:'string',enum:['INFO','REVIEW','INSUFFICIENT_DATA']}})
const policyConfig=object({min_pairs:positive,coverage:nonzero,pass_rate:ratio,
 delta_pp:{type:'number',minimum:-100,maximum:100,multipleOf:.01},min_attempts:positive,success_rate:nonzero,
 max_regressions:count,regression_action:action,p95:growth,cost:growth,default_level:level,
 cases:rows({case_id:text,level}),tags:rows({tag:text,level}),groups:rows({tag:text,min_pairs:positive,pass_rate:ratio,action})})
const config={$ref:'#/components/schemas/ReleasePolicyConfig'},revision=positive
const base={project_id:text,dataset_id:text,name:{...text,maxLength:100}}
const bodies={
 [policies]:{oneOf:[object({...base,template:{type:'string',enum:['standard','strict','service','cost','performance']}}),
  object({...base,source_id:text,source_version:positive})]},
 [drafts]:object({source_version:positive}),
 [draft]:object({revision,config,change_note:{type:'string',maxLength:500}},['revision','config']),
 [draft+'/validate']:object({revision,config},['revision']),
 [draft+'/simulate']:object({revision,baseline_run_id:text,candidate_run_id:text}),
 [draft+'/publish']:object({revision}),
 [version+'/activate']:object({binding_revision:count})
}
const snapshots={project_id:text,dataset_id:text,baseline_agent_id:text,candidate_agent_id:text}
const plan={...snapshots,rounds:{type:'integer',enum:[3,5],default:3},max_requests:{...count,maximum:20000},max_retries:{...count,maximum:1,default:0}}
const statistics=object({version:text,method:text,n:count,net:{type:'integer'},delta_pp:{type:'number',nullable:true},
 p_value:{type:'number',minimum:0,maximum:1,nullable:true},table:object(Object.fromEntries(['BOTH_PASS','REGRESSED','IMPROVED','BOTH_FAIL'].map(k=>[k,{type:'array',items:text}]))),
 excluded:rows({case_id:text,reason:text}),thresholds:{type:'object'},interval:{type:'object'},limitations:{type:'array',items:text},
 sufficient:{type:'boolean'},status:{type:'string',enum:['INSUFFICIENT_DATA','NO_OBSERVED_CHANGE','IMPROVEMENT','REGRESSION','INCONCLUSIVE']}})
const paths={}
for(const [method,path,summary]of routes){
 const op={summary,operationId:method+'_'+path.replaceAll(/[^a-zA-Z0-9]/g,'_'),responses:{[method==='post'&&path==='/runs'?'202':'200']:{description:'成功'},'400':{description:'格式或字段错误'},'401':{description:'未认证'},'403':{description:'无项目权限'},'409':{description:'状态或幂等冲突'},'422':{description:'不可比较或连接失败'}},parameters:[]}
 if(path.includes('{id}'))op.parameters.push({name:'id',in:'path',required:true,schema:{type:'string'}})
 if(method==='get'&&['/datasets','/agents','/runs','/reports','/audit','/release-gates'].includes(path))op.parameters.push({name:'project_id',in:'query',required:true,schema:{type:'string'}})
 if(path==='/comparisons')for(const name of ['baseline_run_id','candidate_run_id'])op.parameters.push({name,in:'query',required:true,schema:{type:'string'}})
 if(method==='post'&&['/runs','/release-gates'].includes(path))op.parameters.push({name:'Idempotency-Key',in:'header',required:true,schema:{type:'string',maxLength:100}})
 if(path==='/health')op.security=[]
 if(path.startsWith('/release-gates')&&(method==='post'||path.endsWith('/{id}')))
   op.responses['200'].content={'application/json':{schema:{type:'object',properties:{statistics}}}}
 if(method==='post'&&!/\/(publish|test|cancel)$/.test(path))op.requestBody={required:true,content:{'application/json':{schema:{type:'object',description:'字段定义见 API与数据契约.md'}}}}
 if(method==='post'&&path.startsWith('/release-gates')){
   const required=['baseline_run_id','candidate_run_id']
   if(path==='/release-gates')required.push('preview_token')
   op.requestBody.content['application/json'].schema={type:'object',required,properties:Object.fromEntries(required.map(k=>[k,{type:'string'}]))}
 }
 if(path.startsWith(repeat)){
   if(path.includes('{gateId}'))op.parameters.push({name:'gateId',in:'path',required:true,schema:text})
   if(method==='get'&&path===repeat)op.parameters.push({name:'project_id',in:'query',required:true,schema:text})
   if(method==='post'){
     if(path===repeat){op.responses['202']=op.responses['200'];delete op.responses['200']}
     if(!/\/(plan|preview)$/.test(path))op.parameters.push({name:'Idempotency-Key',in:'header',required:true,schema:{...text,maxLength:100}})
     const schema=path===repeat?object({...plan,plan_token:text},[...Object.keys(snapshots),'plan_token']):
       path.endsWith('/plan')?object(plan,Object.keys(snapshots)):path.endsWith('/gates')?object({preview_token:text}):{type:'object',additionalProperties:false}
     op.requestBody={required:!/(cancel|preview)$/.test(path),content:{'application/json':{schema}}}
   }
 }
 if(path.startsWith(policies)){
   for(const name of ['draftId','version'])if(path.includes('{'+name+'}'))op.parameters.push({name,in:'path',required:true,schema:name==='version'?positive:text})
   if(method==='get'&&[policies,policies+'/effective'].includes(path)){
     op.parameters.push({name:'project_id',in:'query',required:true,schema:text})
     if(path.endsWith('/effective'))op.parameters.push({name:'dataset_id',in:'query',required:true,schema:text})
   }
   if(method!=='get'){
     if(!/\/(validate|simulate)$/.test(path))op.parameters.push({name:'Idempotency-Key',in:'header',required:true,schema:{...text,maxLength:100}})
     op.requestBody={required:true,content:{'application/json':{schema:bodies[path]}}}
   }
 }
 if(path.endsWith('/html'))op.responses['200'].content={'text/html':{schema:{type:'string'}}}
 paths[path]??={};paths[path][method]=op
}
const spec={openapi:'3.0.3',info:{title:'AgentLens Demo API',version:'0.1.0',description:'单实例演示平台；请求与响应详细业务字段见同目录 API与数据契约.md。列表暂不分页。'},servers:[{url:'http://127.0.0.1:8080/api/v1'}],security:[{basicAuth:[]}],components:{schemas:{ReleasePolicyConfig:policyConfig},securitySchemes:{basicAuth:{type:'http',scheme:'basic'}}},paths}
writeFileSync(fileURLToPath(new URL('../contracts/openapi.json',import.meta.url)),JSON.stringify(spec,null,2)+'\n')
console.log('Generated OpenAPI route contract')
