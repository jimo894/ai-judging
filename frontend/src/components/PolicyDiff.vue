<script setup lang="ts">
import {computed} from 'vue'
import type {RecordData as R} from '../api'
const props=defineProps<{left?:R;right:R;simulation?:R}>()
const names:R={min_pairs:'最低有效配对数',coverage:'最低配对覆盖率',pass_rate:'最低通过率',delta_pp:'最低变化（百分点）',
  min_attempts:'最低已尝试题数',success_rate:'最低调用成功率',max_regressions:'普通退化上限',regression_action:'退化动作',
  default_level:'默认等级',limit:'增幅上限',enabled:'启用',action:'超限动作',missing:'缺失动作',level:'等级'}
const pct=(v:number)=>Number((v*100).toFixed(2))+'%'
function fields(p?:R) {
  const out=new Map<string,{value:any;label:string;key:string}>()
  function add(prefix:string,key:string,value:any) {
    out.set(JSON.stringify([prefix,key]),{key,value,label:prefix+(names[key]||key)})
  }
  for(const [k,v] of Object.entries(p?.config??{}) as [string,any][]) {
    if(Array.isArray(v)) for(const r of v) {
      const prefix=({cases:'题号 ',tags:'标签 ',groups:'业务组 '} as R)[k]+(r.case_id??r.tag)+' · '
      for(const [field,value] of Object.entries(r)) if(!['case_id','tag'].includes(field))add(prefix,field,value)
    }
    else if(typeof v==='object') for(const [field,value] of Object.entries(v))add(k==='p95'?'P95 · ':'成本 · ',field,value)
    else add('',k,v)
  }
  return out
}
function display(item?:R) {
  if(!item)return '—'
  if(typeof item.value==='boolean')return item.value?'启用':'停用'
  return ['coverage','pass_rate','success_rate','limit'].includes(item.key)?pct(item.value):item.value
}
const changes=computed(()=>{
  const a=fields(props.left),b=fields(props.right)
  const rows=[]
  for(const k of new Set([...a.keys(),...b.keys()])) {
    const x=a.get(k),y=b.get(k)
    if(x?.value===y?.value)continue
    let warning=''
    if(x&&!y&&x.label.startsWith('业务组 '))warning='停用'
    if(x&&y) {
      if(typeof x.value==='number'&&(['limit','max_regressions'].includes(x.key)?x.value<y.value:x.value>y.value))warning='门槛放宽'
      if(x.key==='enabled'&&!y.value)warning='停用'
      if(['BLOCK','INSUFFICIENT_DATA','REVIEW'].includes(x.value)&&['INFO','REVIEW'].includes(y.value))warning='动作放宽'
    }
    rows.push({label:(x??y)!.label,old:display(x),next:display(y),warning})
  }
  const old=props.left?.scope?.levels??{}, current=props.right.scope?.levels??{}
  for(const [id,r] of Object.entries(current) as [string,R][]) {
    const before=old[id]?.level,after=r.level
    if(before===after||(!before&&after>'P1'))continue
    const warning=!before||before>'P1'&&after<='P1'?'新增必测':before<='P1'&&after>'P1'?'移出必测':before<after?'降级':'升级'
    rows.push({label:id+' · 最终等级',old:before||'—',next:after,warning})
  }
  return rows
})
const rules=computed(()=>{
  if(!props.simulation)return []
  const {before,after}=props.simulation
  const ids=new Set<string>([...before.rules,...after.rules].map(r=>r.id))
  return [...ids].map(id=>{
    const a=before.rules.find((r:R)=>r.id===id),b=after.rules.find((r:R)=>r.id===id)
    return {a,b,rule:b??a,ids:[...new Set([...(a?.case_ids??[]),...(b?.case_ids??[])])]}
  }).filter(({a,b})=>JSON.stringify(a)!==JSON.stringify(b))
})
const fmt=(r:R,v:number|null)=>v==null?'—':r.unit==='ratio'?pct(v):v+' '+r.unit
function gap(r:R) {
  if(r.unit!=='ratio'||r.actual==null||r.operator!=='>='||r.actual>=r.threshold)return ''
  return '低于新门槛 '+Number(((r.threshold-r.actual)*100).toFixed(4))+' 个百分点'
}
</script>
<template>
  <div v-if="simulation" class="simulation" aria-live="polite">
    <strong>试算 · 不写入验收历史</strong>
    <p>生效版 {{left?.name}} {{left?.example?left.version:'v'+left?.version}} · 草稿 {{right.name}} r{{right.revision}}</p>
    <div class="sides"><b>当前生效 · {{simulation.before.decision}}</b><b>草稿 · {{simulation.after.decision}}</b></div>
    <p v-if="!rules.length">两侧规则结果相同。</p>
    <div v-for="{a,b,rule,ids} in rules" :key="rule.id" class="rule">
      <strong>{{rule.name}}</strong> · 实际 {{fmt(rule,rule.actual)}}
      <div class="sides"><span v-for="(r,i) in [a,b]" :key="i">{{r?r.operator+' '+fmt(r,r.threshold)+' · '+r.status:'未配置'}}</span></div>
      <b v-if="b">{{gap(b)}}</b>
      <p>{{rule.reason}}</p>
      <p v-if="ids.length">关联案例 {{ids.join('、')}}</p>
    </div>
  </div>
  <details v-if="right.config" :open="!!left" class="diff">
    <summary>{{left?'配置差异':'查看规则'}} · {{changes.length}} 项</summary>
    <div v-for="(r,i) in changes" :key="i" class="change">
      <span>{{r.label}} <b>{{r.warning}}</b></span><span v-if="left">{{r.old}} → </span><strong>{{r.next}}</strong>
    </div>
  </details>
</template>
<style scoped>
.diff,.simulation{font-size:13px;line-height:1.6;margin:12px 0}
summary{cursor:pointer;color:#3858bd;font-weight:600}
.change{display:grid;grid-template-columns:2fr 1fr 1fr;gap:8px;padding:7px 0;border-bottom:1px solid var(--line)}
.change b,.rule b{color:#a44b0d}
.simulation{padding:16px;background:#f1f6ff;border-radius:10px}
.sides{display:grid;grid-template-columns:1fr 1fr;gap:10px;margin:8px 0}
.sides>*{background:white;border-radius:6px;padding:10px}
.rule{border-top:1px solid #d4dff2;padding-top:10px;margin-top:10px}
@media(max-width:600px){.sides,.change{display:flex;flex-wrap:wrap}.change span:first-child{width:100%}}
</style>
