<script setup lang="ts">
import {computed,ref,watch,onBeforeUnmount} from 'vue'
import {api,download,ApiError,type RecordData as R} from '../api'
import PolicyDiff from './PolicyDiff.vue'

const props=defineProps<{draft:R;dataset:R;effective:R;runs:R[];baseline:string;candidate:string;revision:number}>()
const emit=defineEmits<{published:[version:R];dirty:[value:boolean];working:[value:boolean]}>()
const path='/release-policies/'+props.draft.policy_id+'/drafts/'+props.draft.id
const levels=['P0','P1','P2','P3'],actions=['REVIEW','BLOCK'],missing=['INFO','REVIEW','INSUFFICIENT_DATA']
const meanings:R={P0:'严重',P1:'高风险',P2:'普通业务',P3:'低风险'}
const thresholds=[
  {key:'min_pairs',label:'最低有效配对数',min:1,step:1},
  {key:'coverage',label:'最低配对覆盖率 %',min:.01,max:100,step:.01},
  {key:'pass_rate',label:'最低候选配对通过率 %',min:0,max:100,step:.01},
  {key:'delta_pp',label:'最低配对变化（百分点）',min:-100,max:100,step:.01},
  {key:'min_attempts',label:'最低已尝试题数',min:1,step:1},
  {key:'success_rate',label:'最低候选调用成功率 %',min:.01,max:100,step:.01},
  {key:'max_regressions',label:'普通退化上限（题）',min:0,step:1},
]
const metrics=[{key:'p95',label:'P95 耗时'},{key:'cost',label:'平均调用成本'}]
function convert(config:R,ui:boolean) {
  const c=JSON.parse(JSON.stringify(config))
  const scale=(n:number)=>ui?Number((100*n).toFixed(2)):Number((n/100).toFixed(4))
  for(const key of ['coverage','pass_rate','success_rate']) c[key]=scale(c[key])
  for(const {key} of metrics)c[key].limit=scale(c[key].limit)
  for(const r of c.groups)r.pass_rate=scale(r.pass_rate)
  return c
}
const saved=ref(props.draft), c=ref<R>(convert(props.draft.config,true)),note=ref<string>(props.draft.change_note)
const fingerprint=()=>JSON.stringify([c.value,note.value])
const clean=ref(fingerprint()),dirty=computed(()=>clean.value!==fingerprint())
const query=ref(''),tag=ref(''),batch=ref('P1'),group=ref(''),error=ref(''),busy=ref(false),notice=ref('')
const scope=ref<R|undefined>(props.draft.scope),simulation=ref<R>(),validation=ref('')
const cases=computed<R[]>(()=>props.dataset.cases)
const tags=computed<string[]>(()=>[...new Set<string>(cases.value.flatMap(row=>{
  const items=(row.tags||[]).map((s:string)=>s.trim()).filter(Boolean)
  return items.length?items:['未分类']
}))])
const explicit=computed(()=>new Map<string,R>(c.value.cases.map((r:R)=>[r.case_id,r])))
const filtered=computed(()=>cases.value.filter(row=>(row.case_id+' '+row.input).toLowerCase().includes(query.value.trim().toLowerCase()))
  .sort((a,b)=>(scope.value?.levels[a.case_id]?.level??'').localeCompare(scope.value?.levels[b.case_id]?.level??'')))
function toggle(id:string){
  if(explicit.value.has(id))c.value.cases=c.value.cases.filter((r:R)=>r.case_id!==id)
  else c.value.cases.push({case_id:id,level:batch.value})
}
function addTag(){
  if(tag.value)c.value.tags.push({tag:tag.value,level:batch.value})
  tag.value=''
}
function addGroup(){
  if(group.value)c.value.groups.push({tag:group.value,pass_rate:90,min_pairs:1,action:'BLOCK'})
  group.value=''
}
const unmatched=computed(()=>c.value.cases.filter((r:R)=>!cases.value.some(row=>row.case_id===r.case_id)))
const available=computed(()=>props.runs.filter(r=>['COMPLETED','COMPLETED_WITH_ERRORS'].includes(r.status)&&!r.cancel_requested
  &&r.manifest?.dataset_hash===props.dataset.content_hash&&r.manifest.evaluator_version))
const a=ref(''),b=ref('')
const candidates=computed(()=>available.value.filter(r=>r.id!==a.value&&r.manifest.evaluator_version===available.value.find(x=>x.id===a.value)?.manifest.evaluator_version))
watch(()=>[props.baseline,props.candidate],()=>{
  a.value=available.value.some(r=>r.id===props.baseline)?props.baseline:''
  b.value=candidates.value.some(r=>r.id===props.candidate)?props.candidate:''
},{immediate:true})
watch(a,()=>{if(!candidates.value.some(r=>r.id===b.value))b.value=''})
let epoch=0
watch([a,b,c,note,()=>props.revision,()=>props.effective.binding_revision,()=>props.baseline,()=>props.candidate],()=>{
  simulation.value=undefined
  notice.value=''
  epoch++
},{deep:true,flush:'sync'})
const validNumber=(v:number,min:number,max=Number.MAX_SAFE_INTEGER,step=.01)=>Number.isFinite(v)&&v>=min&&v<=max
  && (step===1?Number.isInteger(v):Number(v.toFixed(2))===v)
const problem=computed(()=>{
  const x=c.value
  const unknown=(r:R,allowed:string[])=>Object.keys(r).some(k=>!allowed.includes(k))
  if(unknown(x,[...thresholds.map(f=>f.key),'regression_action','default_level','p95','cost','cases','tags','groups']))return '包含未知策略字段'
  for(const f of thresholds) if(!validNumber(x[f.key],f.min,f.max,f.step))return '请核对 '+f.label+' 的范围与精度'
  if(!actions.includes(x.regression_action)||!levels.includes(x.default_level))return '退化动作或等级无效'
  for(const m of metrics) {
    const g=x[m.key]
    if(unknown(g,['enabled','limit','action','missing'])||typeof g.enabled!=='boolean'||!validNumber(g.limit,0)||!actions.includes(g.action)||!missing.includes(g.missing))return '请核对 '+m.label+' 配置'
  }
  for(const type of ['groups','cases','tags']){
    const seen=new Set()
    for(const r of x[type]){
      if(unknown(r,type==='groups'?['tag','min_pairs','pass_rate','action']:[type==='cases'?'case_id':'tag','level']))return '包含未知规则字段'
      const key=r.case_id??r.tag
      if(!key||seen.has(key))return '存在空白或重复规则'
      seen.add(key)
      if(type==='groups'?(!validNumber(r.min_pairs,1,undefined,1)||!validNumber(r.pass_rate,0,100)||!actions.includes(r.action)):!levels.includes(r.level))
        return '请核对 '+key+' 的参数'
    }
  }
  return ''
})
let validationId=0
watch(c,(_,__,cleanup)=>{
  scope.value=undefined
  validation.value=''
  const id=++validationId
  if(problem.value)return
  const timer=setTimeout(async()=>{
    try{
      const data=await api(path+'/validate','POST',{revision:saved.value.revision,config:convert(c.value,false)})
      if(id===validationId)scope.value=data.scope
    }catch(e){if(id===validationId)validation.value=(e as Error).message}
  },250)
  cleanup(()=>clearTimeout(timer))
},{deep:true})
watch(dirty,v=>emit('dirty',v),{immediate:true})
function prevent(e:BeforeUnloadEvent){if(dirty.value){e.preventDefault();e.returnValue=true}}
window.addEventListener('beforeunload',prevent)
onBeforeUnmount(()=>{epoch++;validationId++;window.removeEventListener('beforeunload',prevent);emit('dirty',false)})
function exportDraft(){
  download(JSON.stringify({revision:saved.value.revision,config:convert(c.value,false),change_note:note.value},null,2),
    props.draft.id+'.json','application/json')
}
let last='',key=''
async function submit(action:'save'|'simulate'|'publish'){
  if(busy.value||problem.value)return
  busy.value=true
  emit('working',true)
  notice.value=error.value=''
  const request=++epoch
  try{
    const body:R={revision:saved.value.revision}
    if(action==='save')Object.assign(body,{config:convert(c.value,false),change_note:note.value})
    if(action==='simulate'){
      simulation.value=undefined
      Object.assign(body,{baseline_run_id:a.value,candidate_run_id:b.value})
      const result=await api(path+'/simulate','POST',body)
      if(request===epoch)simulation.value=result
      return
    }
    const signature=action+JSON.stringify(body)
    if(last!==signature){last=signature;key=crypto.randomUUID()}
    const result=await api(action==='save'?path:path+'/publish',action==='save'?'PUT':'POST',body,{'Idempotency-Key':key})
    if(action==='publish'){emit('published',result);return}
    saved.value=result
    validationId++
    scope.value=result.scope
    validation.value=''
    clean.value=fingerprint()
    notice.value='草稿已保存 · 修订 '+result.revision
  }catch(e){
    if(action!=='simulate'||request===epoch)error.value=(e as Error).message+(e instanceof ApiError&&e.status===409?'。本地内容仍在，请复制修改后刷新。':'')
  }finally{busy.value=false;emit('working',false)}
}
const blocked=computed(()=>busy.value||dirty.value||!scope.value||!!scope.value.errors.length||!!problem.value)
</script>

<template>
  <fieldset class="editor" :disabled="busy">
    <div class="line">
      <strong>{{draft.name}} · 草稿 r{{saved.revision}}</strong>
      <span class="pill" :class="dirty?'warning':'neutral'">{{dirty?'未保存修改':'已保存'}}</span>
      <span v-if="draft.source.version">来自 {{draft.source.policy_id}} v{{draft.source.version}}</span>
    </div>
    <h3>验收阈值</h3>
    <div class="grid">
      <label v-for="f in thresholds" :key="f.key">{{f.label}}
        <input v-model.number="c[f.key]" type="number" :min="f.min" :max="f.max" :step="f.step" required/>
      </label>
      <label>普通退化超限<select v-model="c.regression_action"><option v-for="s in actions">{{s}}</option></select></label>
    </div>
    <div class="grid metric" v-for="{key,label} in metrics" :key="key">
      <label>{{label}}<select v-model="c[key].enabled"><option :value="true">启用</option><option :value="false">停用 · 不参与判定</option></select></label>
      <label>增幅上限 %<input v-model.number="c[key].limit" type="number" min="0" step=".01" required/></label>
      <label>超限动作<select v-model="c[key].action"><option v-for="s in actions">{{s}}</option></select></label>
      <label>数据缺失<select v-model="c[key].missing"><option v-for="s in missing">{{s}}</option></select></label>
    </div>
    <h3>必测范围 · {{scope?Object.keys(scope.critical_cases).length:'…'}} 题</h3>
    <p>P0 严重、P1 高风险均须两侧有效判定。人工确认候选失败将阻断，规则判失败需复核。P2、P3 计入普通退化。多条规则取最高风险。</p>
    <div class="grid">
      <label>无匹配时默认等级<select v-model="c.default_level"><option v-for="l in levels" :value="l">{{l}} {{meanings[l]}}</option></select></label>
      <label>新增规则等级<select v-model="batch"><option v-for="l in levels" :value="l">{{l}} {{meanings[l]}}</option></select></label>
      <label>按标签批选<select v-model="tag"><option value="">选择实际标签</option><option v-for="t in tags.filter(t=>!c.tags.some((r:R)=>r.tag===t))">{{t}}</option></select></label>
      <button class="button secondary" :disabled="!tag" @click="addTag">添加标签规则</button>
    </div>
    <div v-for="(r,i) in c.tags" :key="r.tag" class="line">
      <strong>{{r.tag}}</strong>
      <select v-model="r.level" :aria-label="r.tag+' 风险'"><option v-for="l in levels">{{l}}</option></select>
      <button class="text-button" @click="c.tags.splice(i,1)">移除标签规则</button>
    </div>
    <label>搜索题号或问题<input v-model="query" type="search" placeholder="输入题号或关键词，勾选以添加题号规则"/></label>
    <div class="questions">
      <div v-for="row in filtered" :key="row.case_id" class="question">
        <label><input type="checkbox" :checked="explicit.has(row.case_id)" @change="toggle(row.case_id)"/>
          <span><b>{{row.case_id}}</b> · {{row.input}}<small>{{row.tags?.join(' / ')||'未分类'}}</small></span>
        </label>
        <select v-if="explicit.has(row.case_id)" v-model="explicit.get(row.case_id)!.level" :aria-label="row.case_id+' 等级'"><option v-for="l in levels">{{l}}</option></select>
        <div v-if="scope" class="source">
          <b :class="{danger:scope.levels[row.case_id].level==='P0'}">{{scope.levels[row.case_id].level}} {{meanings[scope.levels[row.case_id].level]}}</b>
          <small>{{scope.levels[row.case_id].sources.join(' / ')}}</small>
        </div>
      </div>
      <p v-if="!filtered.length">没有匹配的题目。</p>
    </div>
    <div v-for="r in unmatched" :key="r.case_id" class="line">
      {{r.case_id}} 未命中 <button class="text-button" @click="toggle(r.case_id)">移除题号规则</button>
    </div>
    <h3>业务分类独立验收</h3>
    <p>各组独立判断，样本不足时返回数据不足。组内阻断不能用全局提升抵消。</p>
    <div class="line">
      <select v-model="group" aria-label="业务组标签"><option value="">选择业务标签</option><option v-for="t in tags.filter(t=>!c.groups.some((r:R)=>r.tag===t))">{{t}}</option></select>
      <button class="button secondary" :disabled="!group" @click="addGroup">添加业务组</button>
    </div>
    <div class="grid" v-for="(r,i) in c.groups" :key="r.tag">
      <label>{{r.tag}} · 最低配对数<input v-model.number="r.min_pairs" type="number" min="1" step="1"/></label>
      <label>组内最低通过率 %<input v-model.number="r.pass_rate" type="number" min="0" max="100" step=".01"/></label>
      <label>不达标动作<select v-model="r.action"><option v-for="s in actions">{{s}}</option></select></label>
      <button class="text-button" @click="c.groups.splice(i,1)">移除业务组</button>
    </div>
    <h4>规则命中明细</h4>
    <details v-for="m in scope?.matches" :key="m.type+m.key">
      <summary>{{m.type==='groups'?'业务组':m.type==='tags'?'标签':'题号'}} · {{m.key}} {{m.level}} · {{m.case_ids.length}} 题</summary>
      <p v-for="row in cases.filter(x=>m.case_ids.includes(x.case_id))" :key="row.case_id">{{row.case_id}} · {{row.input}} · {{scope?.levels[row.case_id].level}} · {{scope?.levels[row.case_id].sources.join(' / ')}}</p>
    </details>
    <h3>差异与试算</h3>
    <p>对比当前生效策略与草稿。请核实必测题增减、降级和门槛放宽，并填写理由。</p>
    <PolicyDiff v-if="scope&&!simulation" :left="effective" :right="{config:convert(c,false),scope}"/>
    <label>变更理由<textarea v-model="note" maxlength="500" rows="2" placeholder="发布前必填，请说明变更及业务依据"/></label>
    <p v-if="problem||validation" role="alert">{{problem||validation}}</p>
    <p v-for="issue in scope?.errors" :key="issue" role="alert">{{issue}}</p>
    <div class="line">
      <button class="button secondary" :disabled="!!problem||!dirty" @click="submit('save')">保存草稿</button>
      <button v-if="dirty&&!problem" class="text-button" @click="exportDraft">导出本地修改</button>
      <span>{{dirty?'请先保存修改再试算或发布':notice}}</span>
    </div>
    <div class="grid">
      <label>试算基线 A<select v-model="a"><option value="">选择批次</option><option v-for="r in available" :value="r.id">{{r.name}} · {{r.id}}</option></select></label>
      <label>试算候选 B<select v-model="b"><option value="">选择可比批次</option><option v-for="r in candidates" :value="r.id">{{r.name}} · {{r.id}}</option></select></label>
      <button class="button secondary" :disabled="blocked||!a||!b" @click="submit('simulate')">对比试算</button>
    </div>
    <p v-if="available.length<2||a&&!candidates.length">请为该题集准备两个已完成、未取消且评分版本相同的批次。仍可保存和发布策略。</p>
    <PolicyDiff v-if="simulation" :left="simulation.before.policy" :right="simulation.after.policy" :simulation="simulation"/>
    <p v-if="simulation?.before.statistics">同一组 {{simulation.before.statistics.n}} 对 · 差异证据 {{simulation.before.statistics.status}} → {{simulation.after.statistics.status}} · 不参与业务判定</p>
    <p v-if="error" role="alert">{{error}}</p>
    <div class="line publish">
      <button class="button primary" :disabled="blocked||!note.trim()" @click="submit('publish')">发布版本</button>
      <span>发布后不可修改。设为默认后才影响正式验收。</span>
    </div>
  </fieldset>
</template>
<style scoped>
.editor{min-width:0;border:0;padding:0;margin:18px 0 0;font-size:13px}
h3{font-size:15px;margin:22px 0 10px}
.grid,.question{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(180px,100%),1fr));gap:12px;align-items:end;margin:12px 0}
.metric{padding:12px;background:#f6f8fc;border-radius:8px}
.grid label,.question label{min-width:0;margin:0}
.line,.question label{display:flex;align-items:center;gap:10px}
.line{flex-wrap:wrap;margin:10px 0}
select{max-width:100%;text-overflow:ellipsis}
.questions{max-height:310px;overflow:auto;border:1px solid var(--line);border-radius:8px}
.question{grid-template-columns:1fr auto auto;align-items:center;padding:12px;margin:0;border-bottom:1px solid var(--line)}
.question input{width:auto}
.question label{cursor:pointer;font-weight:400;line-height:1.6}
.source{max-width:190px}
small,p,.line span{display:block;color:#526680;line-height:1.65}
.danger,[role=alert]{color:#ae3129;font-weight:600}
summary{cursor:pointer;line-height:1.9;color:#3858bd}
.publish{padding-top:16px;border-top:1px solid var(--line)}
@media(max-width:640px){.question{grid-template-columns:1fr auto}.source{grid-column:1/-1;max-width:100%}}
</style>
