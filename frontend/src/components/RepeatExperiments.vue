<script setup lang="ts">
import {computed,ref,onUnmounted,watch,onMounted} from 'vue'
import {api,ApiError,type RecordData as R} from '../api'
import StabilityMatrix from './StabilityMatrix.vue'
const props=defineProps<{project:string;datasets:R[];agents:R[];a?:R;b?:R;writable:boolean;canReview:boolean;revision:number;policyRevision:number}>()
const emit=defineEmits<{open:[result:R];refresh:[]}>()
const path='/repeat-experiments'
const finished=(r?:R)=>r&&['COMPLETED','COMPLETED_WITH_ERRORS'].includes(r.status)&&!r.cancel_requested
const prefill=computed(()=>finished(props.a)&&finished(props.b)&&props.a?.id!==props.b?.id&&props.a?.manifest.dataset_hash===props.b?.manifest.dataset_hash)
const form=ref({dataset_id:props.datasets[0]?.id||'',baseline_agent_id:props.agents[0]?.id||'',candidate_agent_id:props.agents[1]?.id||'',rounds:3,max_retries:0,max_requests:150})
function fill(){
  if(!prefill.value)return
  Object.assign(form.value,{dataset_id:props.a!.dataset_id,baseline_agent_id:props.a!.agent_id,candidate_agent_id:props.b!.agent_id})
}
fill()
const budget=computed(()=>2*(props.datasets.find(x=>x.id===form.value.dataset_id)?.cases?.length||0)*form.value.rounds*(1+form.value.max_retries))
watch(budget,n=>form.value.max_requests=n,{immediate:true})
const plan=ref<R>(), group=ref<R>(), gate=ref<R>(), history=ref<R[]>([]), groups=ref<R[]>([])
const error=ref(''), busy=ref(false),notice=ref('')
let epoch=0, startKey='', saveKey='', timer:number|undefined
const labels:R={RUNNING:'运行中',COMPLETED:'已完成',COMPLETED_WITH_ERRORS:'完成 · 含异常',FAILED:'异常中止',CANCELLED:'已取消',QUEUED:'排队中'}
const date=(value:string)=>new Date(value).toLocaleString('zh-CN',{hour12:false})
const headers=(key:string)=>({'Idempotency-Key':key})
const base=()=>path+'/'+group.value!.id
const listing=()=>api(path+'?project_id='+encodeURIComponent(props.project))
const active=computed(()=>group.value?.status==='RUNNING'||group.value?.runs.some((r:R)=>['RUNNING','QUEUED'].includes(r.status)))
const completed=computed(()=>!active.value&&group.value)
watch(form,()=>{plan.value=undefined;error.value=''}, {deep:true})
onUnmounted(()=>{epoch++;window.clearTimeout(timer)})
function poll(){
  window.clearTimeout(timer)
  if(!active.value)return
  const version=epoch
  timer=window.setTimeout(async()=>{
    try{
      const data=await api(base())
      if(version!==epoch)return
      group.value=data
      if(!active.value){
        const item=groups.value.find(x=>x.id===data.id)
        if(item)item.status=data.status
        if(gate.value&&!gate.value.id)gate.value=undefined
        emit('refresh')
      }
    }catch(e){if(version===epoch)error.value=(e as Error).message}
    if(version===epoch)poll()
  },1200)
}
async function work(request:()=>Promise<any>,apply:(data:any)=>void){
  const n=++epoch
  window.clearTimeout(timer)
  busy.value=true
  error.value=notice.value=''
  try{
    const value=await request()
    if(n===epoch)apply(value)
  }catch(e){
    if(n===epoch){
      error.value=(e as Error).message
      if(e instanceof ApiError&&e.code==='PREVIEW_STALE')gate.value=undefined
      if(e instanceof ApiError&&e.code==='PLAN_CHANGED')plan.value=undefined
    }
  }finally{if(n===epoch){busy.value=false;poll()}}
}
function choose(id:string){
  gate.value=undefined
  history.value=[]
  group.value=undefined
  if(id)work(()=>Promise.all([api(path+'/'+id),api(path+'/'+id+'/gates')]),([g,h])=>{group.value=g;history.value=h})
}
onMounted(()=>work(listing,list=>{groups.value=list;if(list.length)choose(list[0].id)}))
const input=()=>({project_id:props.project,...form.value})
function calculate(){
  plan.value=undefined
  work(()=>api(path+'/plan','POST',input()),p=>{plan.value=p;startKey=crypto.randomUUID()})
}
function start(){
  work(()=>api(path,'POST',{...input(),plan_token:plan.value!.plan_token},headers(startKey)),data=>{
    plan.value=gate.value=undefined
    group.value=data
    history.value=[]
    groups.value.unshift({...data,dataset_name:data.plan.dataset_name,rounds:data.plan.rounds})
    emit('refresh')
  })
}
function cancel(){
  work(()=>api(base()+'/cancel','POST',{},headers(crypto.randomUUID())),data=>{
    group.value=data
    const row=groups.value.find(g=>g.id===data.id)
    if(row)row.status=data.status
    gate.value=undefined
    emit('refresh')
  })
}
function preview(){
  gate.value=undefined
  work(()=>api(base()+'/preview','POST',{}),data=>{gate.value=data;saveKey=crypto.randomUUID()})
}
function save(){
  work(()=>api(base()+'/gates','POST',{preview_token:gate.value!.preview_token},headers(saveKey)),data=>{
    gate.value=data
    history.value.unshift(data)
  })
}
function load(id:string){
  work(()=>api(base()+'/gates/'+id),data=>gate.value=data)
}
watch(()=>[props.revision,props.policyRevision],()=>{
  if(!group.value)return
  const previous=gate.value
  work(()=>Promise.all([api(base()+'/gates'),previous?.id?api(base()+'/gates/'+previous.id):null]),([list,snapshot])=>{
    history.value=list
    gate.value=snapshot
    if(previous&&!snapshot)notice.value='评分或策略已有更新，请重新预览多轮验收。'
  })
})
</script>
<template>
  <section aria-label="多轮评测" class="repeat">
    <h3>多轮评测</h3>
    <fieldset v-if="writable" :disabled="busy">
      <div class="bar"><span>每轮新建 A、B 两个批次，只预填历史配置。</span>
        <button v-if="prefill" class="text-button" @click="fill">从当前批次对预填</button>
      </div>
      <div class="inputs">
        <label>已发布题集<select v-model="form.dataset_id"><option v-for="d in datasets" :value="d.id">{{d.name}} · {{d.cases.length}} 题</option></select></label>
        <label v-for="side in (['baseline_agent_id','candidate_agent_id'] as const)" :key="side">{{side==='baseline_agent_id'?'基线 A 配置':'候选 B 配置'}}
          <select v-model="form[side]"><option v-for="a in agents" :key="a.id" :value="a.id">{{a.name}} · v{{a.version}} · {{a.adapter}} · {{a.id}}</option></select>
        </label>
        <label>计划轮数<select v-model="form.rounds"><option :value="3">3 轮</option><option :value="5">5 轮</option></select></label>
        <label>单题最大重试<select v-model="form.max_retries"><option :value="0">不重试</option><option :value="1">1 次（仅幂等）</option></select></label>
        <label>总尝试预算<input type="number" v-model.number="form.max_requests" min="0" max="20000"></label>
      </div>
      <button class="button secondary" :disabled="!form.dataset_id||!form.baseline_agent_id||!form.candidate_agent_id" @click="calculate">核算计划</button>
      <div v-if="plan" class="plan">
        <strong>{{plan.cases}} 题 × {{plan.rounds}} 轮 × 2 侧 · 基础 {{plan.base_calls}} 次 · 含重试上限 {{plan.attempt_limit}} 次</strong>
        <p>{{plan.baseline.agent_name}} v{{plan.baseline.agent_version}} → {{plan.candidate.agent_name}} v{{plan.candidate.agent_version}} · {{plan.cost_estimate}}</p>
        <p v-for="note in plan.limitations">{{note}}</p>
        <p v-if="!plan.ready" class="warn">预算不足，请核对后重新规划。</p>
        <button class="button primary" :disabled="!plan.ready" @click="start">确认启动多轮评测</button>
      </div>
    </fieldset>
    <p v-if="error" role="alert" class="warn">{{error}}</p>
    <p v-if="notice" class="warn">{{notice}}</p>
    <div class="bar">
      <label>实验历史<select :disabled="busy" :value="group?.id" @change="choose(($event.target as HTMLSelectElement).value)">
        <option v-if="!groups.length" value="">暂无多轮实验</option>
        <option v-for="g in groups" :key="g.id" :value="g.id">{{date(g.created_at)}} · {{g.dataset_name}} · {{g.rounds}} 轮 · {{labels[g.status]}} · {{g.id}}</option>
      </select></label>
      <button class="text-button" :disabled="busy" @click="work(listing,list=>{groups=list;choose(group?.id||list[0]?.id)})">刷新实验</button>
    </div>
    <template v-if="group">
      <div class="bar">
        <strong data-testid="repeat-progress">{{labels[group.status]}} · 已完成 {{group.finished_runs}}/{{2*group.plan.rounds}} 批 · 已尝试 {{group.attempts}}/{{group.plan.max_requests}} 次</strong>
        <button v-if="writable&&group.status==='RUNNING'" class="button secondary" :disabled="busy" @click="cancel">取消实验</button>
      </div>
      <p v-if="group.reason" class="warn">{{group.reason}}</p>
      <p>{{group.plan.dataset_name}} · {{group.plan.baseline.agent_name}} v{{group.plan.baseline.agent_version}} → {{group.plan.candidate.agent_name}} v{{group.plan.candidate.agent_version}} · {{group.plan.cost_estimate}}</p>
      <details><summary>批次进度、顺序与配置快照</summary>
        <p v-for="r in group.runs" :key="r.id">{{r.name}} · {{r.id}} · {{labels[r.status]}} · {{r.request_count}} 次 · {{r.started_at||'等待启动'}}</p>
        <pre>{{JSON.stringify(group.plan,null,2)}}</pre>
      </details>
      <div class="bar" v-if="writable">
        <button class="button secondary" :disabled="busy" @click="preview">{{active?'查看部分证据':'预览多轮验收'}}</button>
        <button class="button primary" v-if="gate&&!gate.id&&completed" :disabled="busy" @click="save">保存多轮结论</button>
      </div>
      <div class="bar"><b>多轮验收历史</b><span v-if="!history.length">暂无快照</span>
        <button v-for="h in history" :key="h.id" :disabled="busy" class="text-button" @click="load(h.id)">{{date(h.created_at)}} · {{h.actor}} · {{h.decision}} {{h.updated?'评分已有更新':''}} {{h.policy_updated?'策略已有更新':''}}</button>
      </div>
      <StabilityMatrix v-if="gate" :key="gate.id||gate.preview_token" :gate="gate" :group="group" :can-review="canReview" @open="emit('open',$event)"/>
    </template>
  </section>
</template>
<style scoped>
.repeat{font-size:13px;min-width:0;margin:18px 0;border-block:1px solid #dfe6f2;padding:0 0 15px}
fieldset{padding:0;border:0;min-width:0;margin:0}.inputs{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:12px;margin:12px 0}
.bar{display:flex;gap:12px;align-items:center;flex-wrap:wrap;margin:14px 0}
.bar label{flex:1 1 260px}label{display:grid;gap:6px;min-width:0}input,select{width:100%;min-width:0}
p,summary,.bar span{color:#536781;line-height:1.6;margin:5px 0}.warn{color:#a44b0d}
summary{cursor:pointer;color:#3858bd}pre{white-space:pre-wrap;max-height:270px;overflow:auto}
.plan{background:#f3f6fb;border-radius:10px;padding:15px;margin-top:12px}
@media(max-width:760px){.inputs{grid-template-columns:1fr}}
</style>
