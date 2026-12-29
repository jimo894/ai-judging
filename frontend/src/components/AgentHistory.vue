<script setup lang="ts">
import VerificationStatus from './VerificationStatus.vue'
import {computed, ref, watch} from 'vue'
import {api,type RecordData as R} from '../api'
import AgentDiff from './AgentDiff.vue'
const props=defineProps<{versions:R[]; role:string; initial:R}>()
const emit=defineEmits<{test:[agent:R];copy:[agent:R];saved:[agent:R]}>()
const selected=ref<string>(props.initial.id), compare=ref<string>(props.initial.id)
const current=computed(()=>props.versions.find(a=>a.id===selected.value) || props.initial)
const left=ref<R>(), right=ref<R>()
const error=ref(''), loading=ref(false), saving=ref(false), note=ref('')
const admin=computed(()=>props.role==='ADMIN')
watch([selected,compare],async ([id,other],_,cleanup)=>{
  let valid=true
  cleanup(()=>{valid=false})
  error.value=''
  note.value=''
  left.value=right.value=undefined
  if(!admin.value)return
  loading.value=true
  try {
    const a=api('/agents/'+id)
    const [detail,base]=await Promise.all([a,other===id?a:api('/agents/'+other)])
    if(valid){left.value=base;right.value=detail}
  }catch(e){if(valid)error.value=(e as Error).message}
  finally{if(valid) loading.value=false}
},{immediate:true})
async function restore(){
  if(saving.value)return
  saving.value=true
  error.value=''
  try {
    emit('saved',await api('/agents','POST',{project_id:props.initial.project_id,parent_id:props.initial.id,
      restore_from_id:selected.value,change_note:note.value}))
  }catch(e){error.value=(e as Error).message}
  finally{saving.value=false}
}
</script>
<template>
  <div class="eyebrow">SNAPSHOT HISTORY</div><h2>版本历史 · {{initial.name}}</h2>
  <div class="form-row">
    <label>查看版本<select v-model="selected" :disabled="saving">
      <option v-for="a in versions" :key="a.id" :value="a.id">v{{a.version}} · {{a.name}} · {{new Date(a.created_at).toLocaleString()}}</option>
    </select></label>
    <label v-if="admin">对比基准<select v-model="compare" :disabled="saving">
      <option v-for="a in versions" :key="a.id" :value="a.id">v{{a.version}} · {{a.name}}</option>
    </select></label>
  </div>
  <VerificationStatus :agent="current"/>
  <p>系列 {{current.series_id}} · 快照 {{current.id}} · 父版本 {{current.parent_id || '无'}}<br>
    {{current.created_by || '历史配置，创建人未记录'}} · {{new Date(current.created_at).toLocaleString()}} · {{right?.change_note}}
    <br v-if="right?.restore_from_id || right?.copied_from_id"/>{{right?.restore_from_id ? "恢复自 "+right.restore_from_id : right?.copied_from_id ? "复制自 "+right.copied_from_id : ""}}
    <br>配置摘要 {{current.config_hash}}</p>
  <div class="actions">
    <button v-if="admin || role==='DEVELOPER'" class="button secondary" :disabled="saving" @click="emit('test',current)">试问此版本</button>
    <button v-if="admin" class="button secondary" :disabled="saving" @click="emit('copy',current)">复制为新 Agent</button>
  </div>
  <p v-if="loading" role="status">正在读取版本…</p>
  <div v-if="error" class="error-box" role="alert">{{error}}</div>
  <template v-if="left && right && admin">
    <form v-if="current.version < initial.version" @submit.prevent="restore" class="form-row">
      <label>恢复说明<input v-model.trim="note" required maxlength="500" :disabled="saving"/></label>
      <button class="button primary" :disabled="saving">{{saving?'正在恢复…':'恢复 v'+current.version+' 为 v'+(initial.version+1)}}</button>
    </form>
    <AgentDiff :left="left" :right="right"/>
  </template>
</template>
<style scoped>
p {font-size:12px;line-height:1.8;color:#506589;margin:10px 0}
.actions {display:flex;flex-wrap:wrap;gap:12px;margin:14px 0}
select {text-overflow:ellipsis}
</style>
