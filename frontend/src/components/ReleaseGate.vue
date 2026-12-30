<script setup lang="ts">
import { computed, ref, watch, nextTick } from 'vue'
import { ShieldCheck, History } from 'lucide-vue-next'
import { api, ApiError, type RecordData as R } from '../api'
import PolicyManager from './PolicyManager.vue'
import PolicyDiff from './PolicyDiff.vue'
import CompareDetail from './CompareDetail.vue'
import PairedEvidence from './PairedEvidence.vue'
import RepeatExperiments from './RepeatExperiments.vue'

const props=defineProps<{project:string;baseline:string;candidate:string;role:string;revision:number;datasets:R[];runs:R[];agents:R[]}>()
const emit=defineEmits<{open:[result:R];supplement:[run:R];select:[a:string,b:string];refresh:[]}>()
const repeat=ref(false), repeatPanel=ref<HTMLElement>()
async function planRepeat(){
  repeat.value=true
  await nextTick()
  repeatPanel.value?.scrollIntoView({block:'start'})
}
const writable=computed(()=>['ADMIN','DEVELOPER'].includes(props.role))
const canReview=computed(()=>['ADMIN','REVIEWER'].includes(props.role))
const valid=computed(()=>props.baseline && props.candidate && props.baseline!==props.candidate)
const gate=ref<R|null>(null), records=ref<R[]|null>(null), selected=ref<R|null>(null)
const busy=ref(''), error=ref(''), evidence=ref<HTMLElement>(), historyOpen=ref(false)
const pair=computed(()=>({baseline_run_id:props.baseline,candidate_run_id:props.candidate}))
const samePair=computed(()=>gate.value?.baseline_run_id===props.baseline && gate.value?.candidate_run_id===props.candidate)
const status:R={DISABLED:'已停用',PASS:'通过',BLOCK:'阻断',REVIEW:'需复核',INSUFFICIENT_DATA:'数据不足',INFO:'提示'}
const tones:R={DISABLED:'neutral',PASS:'success',BLOCK:'danger',REVIEW:'warning',INSUFFICIENT_DATA:'warning',INFO:'neutral'}
const fmt=(v:number|null,unit:string)=>v==null?'—':unit==='ratio'?Number((v*100).toFixed(2))+'%':Number(v.toFixed(2))+' '+(unit==='百分点'?'个百分点':unit)
const priority=['BLOCK','INSUFFICIENT_DATA','REVIEW','INFO','DISABLED','PASS']
const rules=computed(()=>(gate.value?.rules??[]).slice().sort((a:R,b:R)=>priority.indexOf(a.status)-priority.indexOf(b.status)))
const byCase=computed(()=>new Map<string,R>((gate.value?.rows??[]).map((r:R)=>[r.case_id,r])))
const byRisk=computed(()=>[...byCase.value.values()].sort((a,b)=>(a.level??'').localeCompare(b.level??'')))
const gaps=computed(()=>[...new Set([...byCase.value.values()].filter(r=>r.change==='INCOMPARABLE').map(r=>r.reason))])
const when=(v:string)=>new Date(v).toLocaleString('zh-CN',{hour12:false})
const path='/release-gates'
let key='', epoch=0
const manager=ref(false),dirty=ref(false),policy=ref<R>(),policyError=ref(''),refresh=ref(0)
defineExpose({canLeave:()=>!dirty.value||window.confirm('验收策略草稿有未保存的修改，确认放弃并离开？')})
const published=computed(()=>props.datasets.filter(d=>d.status==='PUBLISHED'))
const dataset=computed(()=>{
  const id=props.runs.find(r=>r.id===(props.baseline||props.candidate))?.dataset_id
  return id?published.value.find(d=>d.id===id):published.value[0]
})
const title=(p?:R)=>p?(p.name||'示例策略')+' '+(typeof p.version==='number'?'v':'')+p.version:''
watch([()=>dataset.value?.id,refresh],async([id],_,cleanup)=>{
  let valid=true
  cleanup(()=>valid=false)
  policy.value=undefined
  policyError.value=''
  if(!id)return
  try{
    const result=await api('/release-policies/effective?project_id='+encodeURIComponent(props.project)+'&dataset_id='+encodeURIComponent(id))
    if(valid)policy.value=result
  }catch(e){if(valid)policyError.value=(e as Error).message}
},{immediate:true})
watch(pair,()=>{
  epoch++
  gate.value=selected.value=null
  busy.value=error.value=''
  historyOpen.value=false
})
function activated(){
  refresh.value++
  if(gate.value?.id&&!busy.value)load(gate.value.id)
  else if(gate.value)error.value='策略已切换，请重新预览。'
}
async function request(label:string, work:()=>Promise<R|R[]>, apply:(data:any)=>void) {
  if(busy.value) return
  busy.value=label
  error.value=''
  const current=++epoch
  try {
    const data=await work()
    if(current===epoch) apply(data)
  } catch(e) {
    if(current!==epoch) return
    if(e instanceof ApiError && (e.code==='PREVIEW_STALE'||e.status===403)) {
      gate.value=null
      records.value=null
      refresh.value++
    }
    error.value=(e as Error).message
  } finally { if(current===epoch) busy.value='' }
}
function show(data:R) {
  gate.value=data
  if(!data.id)refresh.value++
  historyOpen.value=false
  selected.value=null
}
function preview() {
  if(busy.value) return
  gate.value=null
  key=crypto.randomUUID()
  request('正在计算验收结果',()=>api(path+'/preview','POST',pair.value),show)
}
function save() {
  const body={...pair.value,preview_token:gate.value?.preview_token}
  request('正在保存',()=>api(path,'POST',body,{'Idempotency-Key':key}),show)
}
function history() {
  historyOpen.value=!historyOpen.value
  if(!historyOpen.value) return
  records.value=null
  request('正在读取历史',()=>api(path+'?project_id='+encodeURIComponent(props.project)),data=>records.value=data)
}
function load(id:string) {
  request('正在读取快照',()=>api(path+'/'+id),show)
}
watch(()=>props.revision,()=>{
  epoch++
  busy.value=''
  historyOpen.value=false
  if(gate.value?.id) load(gate.value.id)
  else if(gate.value) {
    gate.value=null
    error.value='评分已更新，请重新预览。'
  }
})
async function inspect(id:string) {
  selected.value=byCase.value.get(id)??null
  await nextTick()
  evidence.value?.scrollIntoView({block:'nearest'})
}
</script>

<template>
  <section class="panel gates" aria-label="上线验收">
    <div class="gate-head">
      <div><h2><ShieldCheck :size="19"/>上线验收</h2>
        <p v-if="dataset&&policy">{{dataset.name}} · {{title(policy)}} · 必测 {{Object.keys(policy.critical_cases).length}} 题</p>
        <p v-if="policy?.reason||policyError" class="warning-text">{{policy?.reason||policyError}}</p>
        <p v-if="!dataset">请先发布题集。</p>
      </div>
      <div class="button-group">
        <button class="button secondary" @click="repeat=!repeat">{{repeat?'收起多轮评测':'多轮评测'}}</button>
        <button class="button secondary" @click="manager=!manager">{{manager?'收起策略':role==='ADMIN'?'管理策略':'策略版本'}}{{dirty?' · 未保存':''}}</button>
        <button class="button secondary" :disabled="!!busy" @click="history"><History :size="15"/>{{historyOpen?'收起历史':'验收历史'}}</button>
        <button v-if="writable" class="button secondary" :disabled="!!busy||!valid" @click="preview">预览验收</button>
        <button v-if="writable&&gate&&!gate.id" class="button primary" :disabled="!!busy" @click="save">保存结论</button>
      </div>
    </div>
    <div ref="repeatPanel" v-if="repeat">
      <RepeatExperiments :project="project" :datasets="published" :agents="agents" :writable="writable" :can-review="canReview"
        :a="gate?.baseline||runs.find(r=>r.id===baseline)" :b="gate?.candidate||runs.find(r=>r.id===candidate)"
        :revision="revision" :policy-revision="refresh" @open="emit('open',$event)" @refresh="emit('refresh')"/>
    </div>
    <PolicyDiff v-if="policy&&!manager&&!repeat" :right="policy"/>
    <PolicyManager v-if="manager||dirty" v-show="manager" :project="project" :admin="role==='ADMIN'" :datasets="published"
      :runs="runs" :initial="dataset?.id||''" :baseline="baseline" :candidate="candidate" :revision="revision" @activated="activated" @dirty="dirty=$event"/>
    <p v-if="!writable">你可以查看本项目的验收历史。预览与保存需要管理员或开发者权限。</p>
    <p v-else-if="!valid">请选择两个不同的已完成批次。</p>
    <p v-if="busy" role="status">{{busy}}…</p>
    <p v-if="error" role="alert" class="warning-text">{{error}}</p>
    <div v-if="historyOpen&&records" class="history">
      <p v-if="!records.length">本项目暂无验收记录。</p>
      <button v-for="r in records" :key="r.id" :disabled="!!busy" @click="load(r.id)">
        <span class="pill" :class="tones[r.decision]">{{status[r.decision]}}</span>
        <span>{{when(r.created_at)}} · {{r.actor}}</span>
        <span>{{r.baseline_run_id}} → {{r.candidate_run_id}}</span>
        <span>{{title(r.policy)}}</span><b v-if="r.policy_updated">策略已有更新</b>
        <b v-if="r.updated">评分已有更新</b>
      </button>
    </div>
    <template v-if="gate">
      <div class="gate-head outcome" aria-live="polite">
        <div>
          <span class="pill" :class="tones[gate.decision]">{{status[gate.decision]}} · {{gate.decision}}</span>
          <b v-if="gate.id">历史快照 · {{gate.actor}} · {{when(gate.created_at)}}</b>
          <b v-else>当前预览 · 尚未保存</b>
          <p>{{gate.baseline.name}}（{{gate.baseline_run_id}}）→ {{gate.candidate.name}}（{{gate.candidate_run_id}}）</p>
          <p>单轮业务验收 · {{gate.dataset.name}} · {{title(gate.policy)}} · 仅评估风险，不执行部署</p>
          <p v-if="gate.summary.paired&&gate.policy?.config">候选通过 {{gate.summary.candidate_pass}}/{{gate.summary.paired}}（{{fmt(gate.summary.candidate_rate,'ratio')}}） · 策略要求 ≥ {{fmt(gate.policy.config.pass_rate,'ratio')}}</p>
          <p v-for="rule in rules.filter((r:R)=>['critical_review','critical_failure'].includes(r.id)&&r.case_ids.length)" :key="rule.id">
            {{rule.name}} · <button class="text-button" v-for="id in rule.case_ids" :key="id" @click="inspect(id)">{{id}}</button>
          </p>
          <p v-if="gate.policy_updated" class="warning-text">策略已有更新，以下为历史版本和当时的判断依据。</p>
          <p v-if="gate.updated" class="warning-text">评分已有更新，以下保留保存时的结论与证据。请重新验收。</p>
        </div>
        <button v-if="!samePair" class="text-button" @click="emit('select',gate.baseline_run_id,gate.candidate_run_id)">切换到这两个批次</button>
        <div v-if="writable&&gate.summary.incomparable" class="button-group">
          <button class="text-button" @click="emit('supplement',gate.baseline)">补测 A</button>
          <button class="text-button" @click="emit('supplement',gate.candidate)">补测 B</button>
        </div>
      </div>
      <PairedEvidence v-if="gate.statistics" :key="gate.preview_token" :stats="gate.statistics" :summary="gate.summary" @inspect="inspect"/>
      <p v-else>评测可信度 · 历史记录未保存此项</p>
      <p>重复评测 · 单轮记录无法估计跨轮稳定性。<button class="text-button" @click="planRepeat">{{writable?'规划多轮评测':'查看多轮评测'}}</button></p>
      <PolicyDiff v-if="gate.policy?.config" :right="gate.policy"/>
      <div class="figures">
        <div><small>有效配对</small><strong>{{gate.summary.paired}}/{{gate.summary.total}}</strong></div>
        <div><small>候选配对通过率</small><strong>{{fmt(gate.summary.candidate_rate,'ratio')}}</strong></div>
        <div><small>相对基线</small><strong>{{gate.summary.delta_pp>0?'+':''}}{{fmt(gate.summary.delta_pp,'百分点')}}</strong></div>
        <div><small>候选未尝试</small><strong>{{gate.summary.unattempted}} 题</strong></div>
      </div>
      <p>原始评分 A {{gate.original.baseline_pass}}/{{gate.original.paired}}（{{fmt(gate.original.baseline_rate,'ratio')}}），B {{gate.original.candidate_pass}}/{{gate.original.paired}}（{{fmt(gate.original.candidate_rate,'ratio')}}）。验收时 A {{gate.summary.baseline_pass}}/{{gate.summary.paired}}，B {{gate.summary.candidate_pass}}/{{gate.summary.paired}}。</p>
      <p v-if="gaps.length" class="warning-text">不可比 {{gate.summary.incomparable}} 题 · {{gaps.slice(0,3).join('，')}}。点击关联案例核对详情。</p>
      <div class="table-wrap">
        <table aria-label="上线验收规则"><thead><tr><th>规则</th><th>实际值 / 要求</th><th>判断依据与建议</th><th>关联案例</th></tr></thead>
          <tbody><tr v-for="r in rules" :key="r.id">
            <td><span class="pill" :class="tones[r.status]">{{status[r.status]}}</span><strong>{{r.name}}</strong></td>
            <td>{{fmt(r.actual,r.unit)}} / {{r.operator}} {{fmt(r.threshold,r.unit)}}
              <small v-if="r.baseline">A {{r.baseline.value??'—'}} {{r.baseline.unit}} → B {{r.candidate.value??'—'}} {{r.candidate.unit}}</small>
              <small v-else>{{r.numerator}} / {{r.denominator}}</small>
            </td>
            <td>{{r.reason}}<small v-if="r.status!=='PASS'">{{r.action}}</small></td>
            <td><div v-if="r.case_ids.length" class="cases">
              <template v-for="id in r.case_ids" :key="id">
                <button v-if="byCase.has(id)" class="text-button" :class="{p0:byCase.get(id)?.level==='P0'}" @click="inspect(id)">{{id}} {{byCase.get(id)?.level}}</button>
                <span v-else>{{id}} · 题集外</span>
              </template>
            </div><span v-else>—</span></td>
          </tr></tbody>
        </table>
      </div>
      <div v-if="selected" ref="evidence" class="evidence">
        <div class="gate-head">
          <strong>{{gate.id?'历史证据':'预览证据'}} · 并排对照 {{selected.critical||''}}</strong>
          <button class="text-button" @click="selected=null">收起证据</button>
        </div>
        <p v-if="selected.level">{{selected.level}} · {{selected.sources?.join(' / ')}}</p>
        <p v-if="selected.reason&&selected.change!=='INCOMPARABLE'">{{selected.reason}}</p>
        <template v-for="side in ['baseline','candidate']" :key="side">
          <p v-for="r in selected[side+'_records']" :key="r.id">{{side==='baseline'?'A':'B'}} 重复记录 · {{r.id}} · {{r.output}} · {{r.score?.reason}} · {{r.score?.reviewer||r.score?.source}}</p>
        </template>
        <CompareDetail :row="selected" :comparison="gate" :admin="false" gate :can-review="canReview" @open="emit('open',$event)"/>
      </div>
      <details v-if="gate.policy?.scope">
        <summary>全部案例 · 风险等级与命中依据</summary>
        <p v-for="r in byRisk" :key="r.case_id">
          <button class="text-button" :class="{p0:r.level==='P0'}" @click="inspect(r.case_id)">{{r.level}} · {{r.case_id}}</button>
          {{r.input}} · {{r.sources.join(' / ')}}
        </p>
      </details>
      <details>
        <summary>查看业务标签统计与评分版本</summary>
        <p>{{gate.dataset.name}} · {{gate.baseline.manifest.evaluator_version}} · 多标签分别计数，每题在全局只计一次。</p>
        <div class="table-wrap">
          <table aria-label="验收标签统计"><thead><tr><th>业务标签</th><th>A 通过</th><th>B 通过</th><th>共同判定</th><th>退化</th><th>持续失败</th><th>不可比</th></tr></thead>
            <tbody><tr v-for="t in gate.tags" :key="t.tag"><td>{{t.tag}}</td><td>{{t.baseline_pass}}</td><td>{{t.candidate_pass}}</td><td>{{t.paired}}</td><td>{{t.regressed}}</td><td>{{t.both_fail}}</td><td>{{t.incomparable}}</td></tr></tbody>
          </table>
        </div>
      </details>
    </template>
  </section>
</template>

<style scoped>
.gates{margin-bottom:20px;padding:20px 24px;overflow-wrap:anywhere}
.gate-head,.gate-head h2,.history button,.cases{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
.gate-head{justify-content:space-between}
.gate-head h2{margin:0;font-size:17px}
.gate-head svg,summary{color:#3858bd}
.gates p,.gates small{display:block;color:#556780;font-size:13px;line-height:1.6;margin:5px 0 0}
.gates .warning-text,.history b{color:#a44b0d}
.history button{background:white;border:0;border-top:1px solid #e4e9f1;padding:12px 0;width:100%;cursor:pointer;text-align:left;color:inherit}
.outcome,.evidence{background:#f5f8fd;margin:16px 0;padding:16px;border-radius:10px;font-size:13px}
.outcome b,td strong{margin-left:8px}
.figures{display:grid;grid-template-columns:repeat(4,1fr);gap:12px;margin:12px 0}
.figures strong{font-size:22px;font-variant-numeric:tabular-nums}
.gates table{margin-top:12px;min-width:780px}
.gates td{font-size:13px;white-space:normal;padding:12px 10px;line-height:1.55}
.gates td:first-child{min-width:190px}
.gates td:nth-child(2){min-width:160px}
.cases{max-height:64px;overflow:auto;min-width:90px;max-width:220px;gap:5px 10px}
.gates .p0{color:#b13429;font-weight:700}
.cases button{font-size:12px;overflow-wrap:anywhere}
summary{margin-top:16px;cursor:pointer;font-size:14px}
@media(max-width:760px){.gates{padding:14px}.figures{grid-template-columns:1fr 1fr}.figures strong{font-size:17px}.button-group{flex-wrap:wrap}}
</style>
