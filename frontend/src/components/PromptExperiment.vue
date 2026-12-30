<script setup lang="ts">
import { computed, ref, watch, onUnmounted } from 'vue'
import { GitCompareArrows, Play, RefreshCw } from 'lucide-vue-next'
import { api, type RecordData as R } from '../api'

const props = defineProps<{agents:R[]; runs:R[]; project:string; role:string}>()
const emit = defineEmits<{refresh:[]; compare:[a:string,b:string]; run:[id:string]; saved:[agent:R]}>()
const canRun = computed(()=>['ADMIN','DEVELOPER'].includes(props.role))
const sides = ['baseline','candidate'] as const
const options = computed(()=>props.agents.filter(a=>a.template==='CUSTOMER_SERVICE_V1' && a.adapter==='LOCAL_QWEN'))
const preset = (label:string)=>'agent-local-service-'+label+'-v1'
const selected = ref({baseline:'',candidate:''})
const readyPair = computed(()=>options.value.some(a=>a.id===selected.value.baseline) && options.value.some(a=>a.id===selected.value.candidate))
const plan = ref<R>(), error = ref(''), working = ref(false), checking = ref(false), active = ref('')
let revision = 0
let key = ''
let disposed = false
onUnmounted(()=>{disposed=true; revision++})
watch(()=>options.value.map(a=>a.id).join(','),()=>{
  for (const [i,side] of sides.entries()) {
    if (!selected.value[side]) {
      const id = preset(i===0?'A':'B')
      if (options.value.some(a=>a.id===id)) selected.value[side]=id
      else if (options.value.length>=2) selected.value[side]=options.value[i]!.id
    }
  }
},{immediate:true})
const body = computed(()=>({project_id:props.project,dataset_id:'dataset-demo-v1',
  baseline_agent_id:selected.value.baseline,candidate_agent_id:selected.value.candidate}))
async function preview() {
  const ticket=++revision
  plan.value=undefined
  error.value=''
  checking.value=false
  if(!canRun.value || !readyPair.value) return
  checking.value=true
  try {
    const result=await api('/experiments/prompt-ab/preview','POST',body.value)
    if(ticket===revision) plan.value=result
  } catch(e) { if(ticket===revision) error.value=(e as Error).message }
  finally { if(ticket===revision) checking.value=false }
}
watch([body,readyPair,canRun],()=>{key='';void preview()},{immediate:true})
const history = computed(()=>{
  const byId = new Map<string,R>()
  for(const run of props.runs) {
    const link=run.manifest?.experiment
    if(!link || link.mode==='REPEAT') continue
    const group=byId.get(link.id) || {id:link.id,mode:link.mode,created:run.created_at}
    group[link.side]=run
    byId.set(group.id,group)
  }
  return [...byId.values()].filter(p=>p.A && p.B)
})
const current = computed(()=>history.value.find(x=>x.id===active.value) || history.value[0])
const running = (r:R)=>['QUEUED','RUNNING'].includes(r.status)
const inFlight = computed(()=>history.value.some(p=>running(p.A)||running(p.B)))
const labels:Record<string,string>={temperature:'温度',top_p:'top_p',max_tokens:'输出上限',timeout_seconds:'超时',
  knowledge_version:'手册',knowledge_id:'手册版本',knowledge_hash:'手册内容',tool_version:'订单版本',orders_hash:'订单数据',
  identical_prompt:'两份提示词相同',input_price:'输入单价',output_price:'输出单价',currency:'币种',price_version:'价格版本'}
const state:Record<string,string>={RUNNING:'运行中',QUEUED:'排队中',CANCELLED:'已取消',COMPLETED:'已完成',COMPLETED_WITH_ERRORS:'含异常'}
const version = (a:R)=>a.name+' · v'+a.version+' · '+a.id
const ordinary = computed(()=>plan.value?.mode==='VERSION_AB')
const lines = computed(()=>{
  const a:string[]=plan.value?.baseline_prompt?.split(/\r?\n/) || []
  const b:string[]=plan.value?.candidate_prompt?.split(/\r?\n/) || []
  return Array.from({length:Math.max(a.length,b.length)},(_,i)=>({a:a[i],b:b[i],changed:a[i]!==b[i]}))
})
async function perform(fn:()=>Promise<void>) {
  if(working.value)return
  working.value=true
  error.value=''
  try { await fn() }
  catch(e){if(!disposed)error.value=(e as Error).message}
  finally{if(!disposed)working.value=false}
}
function prepare() {
  void perform(async()=>{
    const pair=await api('/agents/local-service-pair','POST',{project_id:props.project})
    if(disposed)return
    emit('saved',pair.A)
    emit('saved',pair.B)
    selected.value={baseline:pair.A.id,candidate:pair.B.id}
  })
}
function start() {
  if(!plan.value?.ready || inFlight.value) return
  void perform(async()=>{
    key ||= crypto.randomUUID()
    const exp=await api('/experiments/'+(ordinary.value?'version-ab':'prompt-ab'),'POST',body.value,{'Idempotency-Key':key})
    if(disposed)return
    active.value=exp.id
    emit('refresh')
  })
}
// Keep the same key across a failed response or a second click until a run pair has actually been observed.
watch(history,groups=>{if(groups.some(g=>g.id===active.value))key=''})
function cancel(run:R) {
  void perform(async()=>{
    await api('/runs/'+run.id+'/cancel','POST')
    if(!disposed) emit('refresh')
  })
}
</script>
<template>
  <section class="panel experiment" aria-label="本地千问提示词实验">
    <header>
      <GitCompareArrows :size="21" class="accent"/>
      <div class="intro">
        <h2>本地千问 · 提示词对比</h2>
        <p>25 道模拟客服题 · 每题每侧 1 次，预计 50 次真实生成 · 独立会话，不自动重试</p>
      </div>
      <template v-if="canRun && readyPair">
        <span class="pill" :class="plan?.ready?'success':'warning'">{{checking?'检查中':plan?.ready?'模型就绪':'暂不可用'}}</span>
        <button class="icon-button" aria-label="重新检查实验条件" :disabled="working||checking" @click="preview"><RefreshCw :size="16"/></button>
        <button class="button primary" :disabled="working||!plan?.ready||inFlight" @click="start">
          <Play :size="14"/>{{inFlight?'实验运行中':ordinary?'运行普通版本对比':'运行提示词对比'}}
        </button>
      </template>
      <button v-else-if="role==='ADMIN'" class="button primary" :disabled="working" @click="prepare">准备预设客服 A/B</button>
    </header>
    <p v-if="canRun&&!readyPair&&!options.length">需先由项目管理员创建两份本地客服快照。准备配置不会调用模型。</p>
    <p v-if="error" role="alert">{{error}}</p>
    <p v-if="plan && !plan.ready" role="status">{{plan.error_code}} · {{plan.message}}</p>
    <template v-if="canRun && options.length">
      <div class="pick">
        <label v-for="(side,i) in sides" :key="side">{{i?'候选 B':'基线 A'}}
          <select v-model="selected[side]" :disabled="working">
            <option value="">选择本地客服快照</option>
            <option v-for="a in options" :key="a.id" :value="a.id">{{version(a)}}</option>
          </select>
        </label>
      </div>
      <template v-if="plan">
        <p v-if="ordinary" class="notice">仅支持普通版本对比。{{plan.differences.map((k:string)=>labels[k]||k).join('、')}}{{plan.differences.includes('identical_prompt')?'':'不同'}}，无法单独评估提示词的影响。</p>
        <p v-else class="common">共同条件 · {{plan.baseline.model}}　温度 {{plan.baseline.temperature}}　top_p {{plan.baseline.top_p}}　上限 {{plan.baseline.max_tokens}} Token　超时 {{plan.baseline.timeout_seconds}} 秒　{{plan.baseline.knowledge_version}} / {{plan.baseline.tool_version}}</p>
        <details>
          <summary>逐行查看提示词差异与实验条件</summary>
          <div v-if="lines.length" class="diff">
            <b>基线 A</b><b>候选 B</b>
            <template v-for="(line,i) in lines" :key="i">
              <div :class="{removed:line.changed && line.a}"><small>{{i+1}}</small>{{line.a??'—'}}</div>
              <div :class="{added:line.changed && line.b}"><small>{{i+1}}</small>{{line.b??'—'}}</div>
            </template>
          </div>
          <p v-else>自定义提示词正文仅项目管理员可查看。</p>
          <p>dataset-demo-v1 · {{plan.evaluator_version}} · 题集摘要 {{plan.dataset_hash}}</p>
          <p>同一台本地千问串行生成 · 每侧最多 {{plan.max_requests}} 次 · 非流式 · 模型别名无法核实部署版本</p>
          <div class="conditions"><p v-for="(side,i) in sides" :key="side">{{i?'B':'A'}} · {{plan[side].knowledge_version}} / {{plan[side].tool_version}} · {{plan[side].context_mode}}<br>
            温度 {{plan[side].temperature}} · top_p {{plan[side].top_p}} · {{plan[side].max_tokens}} Token · {{plan[side].timeout_seconds}} 秒<br>
            每百万 Token 输入 {{plan[side].input_price??'未知'}} / 输出 {{plan[side].output_price??'未知'}} {{plan[side].currency}}，未计硬件和电费</p></div>
        </details>
      </template>
    </template>
    <section v-if="current" class="history" aria-label="实验进度">
      <header>
        <select aria-label="历史实验" :value="current.id" @change="active=($event.target as HTMLSelectElement).value">
          <option v-for="h in history" :key="h.id" :value="h.id">{{h.mode==='PROMPT_AB'?'提示词实验':'普通版本对比'}} · {{new Date(h.created).toLocaleString('zh-CN')}} · {{h.id}}</option>
        </select>
        <button v-if="!running(current.A)&&!running(current.B)" class="button dark" @click="emit('compare',current.A.id,current.B.id)">查看逐题对比</button>
      </header>
      <div v-for="side in ['A','B']" :key="side" class="progress-line">
        <button class="text-button" @click="emit('run',current[side].id)">{{side}} · {{current[side].id}}</button>
        <progress max="25" :value="current[side].metrics.done"/>
        <span>{{state[current[side].status]}} {{current[side].metrics.done}}/25 · 成功 {{current[side].metrics.success}} · 异常 {{current[side].metrics.call_errors}}</span>
        <button v-if="canRun&&running(current[side])" class="text-button" :disabled="working||current[side].cancel_requested" @click="cancel(current[side])">{{current[side].cancel_requested?'取消中':'取消 '+side}}</button>
      </div>
    </section>
    <p v-else-if="!canRun">暂无历史实验。管理员或开发者可以启动评测。</p>
  </section>
</template>
<style scoped>
.experiment{padding:20px 23px;font-size:12px;color:#485977;line-height:1.65;overflow-wrap:anywhere}
header,.progress-line{display:flex;align-items:center;flex-wrap:wrap;gap:12px}
.accent{color:#4765ce}.intro{flex:1;min-width:200px}h2{font-size:16px;color:#192c4b;margin:0}
p{margin:7px 0 0}.intro p{margin:3px 0;color:#60708b}p[role],.notice{color:#9a4803;background:#fff7ed;padding:8px 12px;border-radius:7px}
.pick,.conditions,.diff{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:14px;margin:14px 0 10px}
label{display:flex;align-items:center;gap:10px;font-size:12px;white-space:nowrap;min-width:0}
select{font-size:12px;min-width:0;max-width:100%;flex:1;padding:9px}
summary{cursor:pointer;color:#3858bd;margin-top:8px;font-weight:600}
.diff{gap:3px;line-height:1.8}.diff div,.diff b{padding:7px 10px;white-space:pre-wrap;background:#f4f7fb}
.diff small{margin-right:10px;color:#60708b}.diff .removed{background:#fff1e5}.diff .added{background:#e7f7ef}
.history{margin-top:15px;padding-top:14px;border-top:1px solid #e1e8f2}.history select{max-width:min(440px,100%)}
.history header{justify-content:space-between}.progress-line{margin-top:8px}.progress-line progress{flex:1;min-width:64px;accent-color:#4466cf;height:10px}
@media(max-width:730px){.experiment{padding:15px}.pick,.conditions,.diff{grid-template-columns:1fr;gap:6px}.diff b{display:none}.diff div:nth-child(odd):before{content:'A · '}.diff div:nth-child(even):before{content:'B · '}.intro,.history select{flex-basis:100%}.progress-line{gap:4px}.progress-line span{flex-basis:78%}}
</style>
