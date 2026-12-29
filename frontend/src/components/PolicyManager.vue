<script setup lang="ts">
import {computed,ref,watch,onBeforeUnmount} from 'vue'
import {api,type RecordData as R} from '../api'
import PolicyEditor from './PolicyEditor.vue'
import PolicyDiff from './PolicyDiff.vue'
const props=defineProps<{project:string;admin:boolean;datasets:R[];runs:R[];initial:string;baseline:string;candidate:string;revision:number}>()
const emit=defineEmits<{activated:[];dirty:[value:boolean]}>()
const root='/release-policies',q='?project_id='+encodeURIComponent(props.project)
const templates=ref<R[]>([]),families=ref<R[]>([]),family=ref<R>(),effective=ref<R>()
const datasetId=ref(props.initial),template=ref('standard'),name=ref(''),copyName=ref('')
const selected=ref(0),compare=ref(0),busy=ref(false),working=ref(false),dirty=ref(false),error=ref(''),message=ref('')
const dataset=computed(()=>props.datasets.find(d=>d.id===datasetId.value))
const items=computed(()=>families.value.filter(f=>f.dataset_hash===dataset.value?.content_hash))
const current=computed(()=>family.value?.versions.find((v:R)=>v.version===selected.value))
const left=computed(()=>family.value?.versions.find((v:R)=>v.version===compare.value))
const active=computed(()=>effective.value?.id===current.value?.id)
const label=(p:R)=>p.name+' '+(p.example?p.version:'v'+p.version)
const hint=computed(()=>templates.value.find(x=>x.id===template.value)?.hint)
watch(dirty,v=>emit('dirty',v))
const locked=computed(()=>busy.value||working.value)
let epoch=0,signature='',key=''
onBeforeUnmount(()=>{epoch++;emit('dirty',false)})
async function action(work:(id:number)=>Promise<void>){
  if(locked.value)return
  const id=++epoch
  busy.value=true
  error.value=message.value=''
  try{await work(id)}catch(e){if(epoch===id)error.value=(e as Error).message}
  finally{if(epoch===id)busy.value=false}
}
async function refresh(id:number,familyId?:string,version?:number){
  const [list,activePolicy,examples]=await Promise.all([api(root+q),api(root+'/effective'+q+'&dataset_id='+encodeURIComponent(datasetId.value)),
    props.admin?api(root+'/templates'):[]])
  if(id!==epoch)return
  templates.value=examples
  families.value=list
  effective.value=activePolicy
  const target=familyId||activePolicy.policy_id||items.value[0]?.id
  const data=target?await api(root+'/'+target):undefined
  if(id!==epoch)return
  family.value=data
  selected.value=version||data?.latest||0
  compare.value=data?.versions[1]?.version||selected.value
  copyName.value=data?data.name+' · 副本':''
  dirty.value=false
}
function reload(){
  if(dirty.value&&!window.confirm('重新加载将丢弃本地未保存修改，确认继续？'))return
  const target=family.value?.id
  action(id=>refresh(id,target))
}
function change(e:Event,isDataset=false){
  const el=e.target as HTMLSelectElement
  if(dirty.value&&!window.confirm('离开会丢失未保存的编辑，确认放弃？')){
    el.value=isDataset?datasetId.value:family.value!.id
    return
  }
  const target=el.value
  if(isDataset){datasetId.value=target;effective.value=undefined}
  family.value=undefined
  action(id=>refresh(id,isDataset?undefined:target))
}
function mutate(path:string,body:R){
  const sig=path+JSON.stringify(body)
  if(sig!==signature){signature=sig;key=crypto.randomUUID()}
  return api(root+path,'POST',body,{'Idempotency-Key':key}).then(r=>{signature='';return r})
}
function create(copy=false){
  action(async id=>{
    const base={project_id:props.project,dataset_id:datasetId.value}
    const draft=await mutate('',copy?{...base,name:copyName.value,source_id:family.value!.id,source_version:selected.value}:
      {...base,name:name.value,template:template.value})
    name.value=''
    await refresh(id,draft.policy_id)
    message.value='草稿已创建，请核对阈值和必测范围。'
  })
}
function restore(){
  action(async id=>{
    const draft=await mutate('/'+family.value!.id+'/drafts',{source_version:selected.value})
    await refresh(id,draft.policy_id)
    message.value='已从历史版本生成可编辑草稿，原版本保持不变。'
  })
}
function activate(){
  action(async id=>{
    const v=current.value
    const result=await mutate('/'+v.policy_id+'/versions/'+v.version+'/activate',{binding_revision:effective.value!.binding_revision})
    if(id!==epoch)return
    effective.value=result
    emit('activated')
    message.value=label(result)+' 已生效，未保存的验收请重新预览。'
  })
}
function published(v:R){
  working.value=false
  action(async id=>{
    await refresh(id,v.policy_id,v.version)
    message.value=label(v)+' 已发布，默认策略未改变。'
  })
}
watch(()=>props.datasets.length,()=>{
  if(!dataset.value&&props.datasets.length){datasetId.value=props.datasets[0].id}
  if(dataset.value&&!effective.value)action(id=>refresh(id))
},{immediate:true})
</script>
<template>
  <section aria-label="项目验收策略" class="manager">
    <header><h3>项目验收策略</h3>
      <button class="text-button" :disabled="locked||!dataset" @click="reload">刷新策略</button>
    </header>
    <p v-if="!datasets.length">请先在评测数据集发布题集。无需创建批次即可管理策略。</p>
    <fieldset v-else :disabled="locked">
      <div class="grid">
        <label>已发布题集<select :value="datasetId" @change="change($event,true)"><option v-for="d in datasets" :value="d.id">{{d.name}} · {{d.id}}</option></select></label>
        <label>策略列表<select :value="family?.id||''" @change="change($event)" :disabled="!items.length">
          <option v-if="!items.length" value="">此题集暂无项目策略</option>
          <option v-for="f in items" :value="f.id">{{f.name}} · {{f.latest?'最新 v'+f.latest:'未发布'}} {{f.draft_id?'· 有草稿':''}} · {{f.id}}</option>
        </select></label>
      </div>
      <div v-if="effective&&dataset" class="active">
        <strong>当前生效 · {{label(effective)}}</strong> · 必测 {{Object.keys(effective.critical_cases).length}} / {{dataset.cases.length}} 题
        <p>{{effective.reason}} 适用于本项目内容哈希相同的题集 · {{dataset.content_hash.slice(0,16)}} · 绑定修订 {{effective.binding_revision}}</p>
        <p v-if="effective.activated_at">{{effective.activated_by}} · {{new Date(effective.activated_at).toLocaleString()}} 启用</p>
        <PolicyDiff :right="effective"/>
      </div>
      <details v-if="admin" :open="!family" class="new">
        <summary>从示例模板新建策略</summary>
        <div class="grid">
          <label>策略名称<input v-model.trim="name" maxlength="100" placeholder="例如 客服发布标准"/></label>
          <label>示例模板<select v-model="template"><option v-for="t in templates" :value="t.id">{{t.name}}</option></select></label>
          <button class="button secondary" :disabled="!name||dirty" @click="create()">创建草稿</button>
        </div>
        <p>{{hint}}。模板数值仅作示例。</p>
      </details>
      <p v-else>当前角色可查看已发布版本。草稿、试算和默认切换需要管理员权限。</p>
      <p v-if="message" role="status" class="notice">{{message}}</p>
      <p v-if="busy">正在读取策略…</p>
      <p v-if="error" role="alert">{{error}}</p>
      <template v-if="family&&dataset&&effective">
        <h3>基本信息 · {{family.name}}</h3>
        <p>{{family.id}} · 原题集 {{family.dataset_id}} · {{family.latest?'最新发布 v'+family.latest:'尚未发布'}} · {{family.created_by}} 创建</p>
        <PolicyEditor v-if="admin&&family.draft" :key="family.draft.id+':'+family.draft.revision" :draft="family.draft" :dataset="dataset" :effective="effective"
          :runs="runs" :baseline="baseline" :candidate="candidate" :revision="revision" @dirty="dirty=$event" @working="working=$event" @published="published"/>
        <section v-if="current" class="versions" aria-label="版本历史">
          <h3>版本历史</h3>
          <div class="grid">
            <label>对比基准<select v-model="compare"><option v-for="v in family.versions" :value="v.version">v{{v.version}} · {{v.change_note}}</option></select></label>
            <label>查看版本<select v-model="selected"><option v-for="v in family.versions" :value="v.version">v{{v.version}} · {{v.change_note}}</option></select></label>
          </div>
          <strong>v{{selected}} · {{active?'当前生效':'未启用'}} · {{current.change_note}}</strong>
          <p>{{current.actor}} 于 {{new Date(current.created_at).toLocaleString()}} 发布 · 来源 {{current.source.template||current.source.policy_id+' v'+current.source.version}} · 验收引用 {{current.references}} 次</p>
          <p>配置哈希 {{current.config_hash}}</p>
          <PolicyDiff :left="compare===selected?undefined:left" :right="current"/>
          <details v-if="!active"><summary>与当前生效策略比较</summary><PolicyDiff :left="effective" :right="current"/></details>
          <div v-if="admin" class="grid">
            <button class="button primary" :disabled="active||dirty" @click="activate">设为默认</button>
            <button class="button secondary" :disabled="!!family.draft" @click="restore">恢复为新草稿</button>
            <label>独立策略名称<input v-model.trim="copyName" maxlength="100"/></label>
            <button class="button secondary" :disabled="dirty||!copyName" @click="create(true)">复制为新策略</button>
          </div>
          <p v-if="family.draft">当前策略已有草稿，发布后可再恢复历史版本。也可复制为独立策略。</p>
        </section>
      </template>
    </fieldset>
  </section>
</template>
<style scoped>
.manager{margin:16px 0;padding:18px;border:1px solid #dce3f0;border-radius:10px;font-size:13px}
fieldset{border:0;padding:0;min-width:0;margin:0}
header{display:flex;align-items:center;justify-content:space-between}
h3{font-size:16px;margin:12px 0}
p{color:#526680;line-height:1.65;margin:5px 0}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(200px,100%),1fr));align-items:end;gap:12px;margin:12px 0}
label{min-width:0;margin:0}
select{text-overflow:ellipsis}
summary{cursor:pointer;color:#3858bd;font-weight:600}
.active,.notice{background:#f3f7ff;padding:14px;border-radius:8px}
.active strong,.notice{color:#28499c}
.new,.versions{margin:18px 0;padding:16px 0;border-block:1px solid var(--line)}
[role=alert]{color:#ac401e}
@media(max-width:640px){.manager{padding:10px}}
</style>
