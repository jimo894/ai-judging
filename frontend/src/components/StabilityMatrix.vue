<script setup lang="ts">
import {computed,ref,nextTick,onUnmounted} from 'vue'
import {api,type RecordData as R} from '../api'
import CompareDetail from './CompareDetail.vue'
import PairedEvidence from './PairedEvidence.vue'
const props=defineProps<{gate:R;group:R;canReview:boolean}>()
defineEmits<{open:[result:R]}>()
const summary=computed(()=>props.gate.summary)
const sides=['baseline','candidate']
const labels:R={PASS:'通过',FAIL:'失败',UNKNOWN:'未判定',MISSING:'缺失',CALL_ERROR:'调用异常',ALL_PASS:'全通过',ALL_FAIL:'全失败',INCOMPLETE:'证据不完整',FLUCTUATING:'结果波动'}
const selected=ref<R>(), panel=ref<HTMLElement>(), issue=ref(''),level=ref(''),filter=ref(''),round=ref(0)
const percent=(v:number)=>v==null?'未知':(v*100).toFixed(1)+'%'
const visible=computed(()=>props.gate.rounds.filter((r:R)=>!round.value||round.value===r.round))
const rows=computed(()=>props.gate.matrix.filter((row:R)=>{
  if(level.value&&row.level!==level.value)return false
  return sides.some(side=>{
    const s=row[side]
    if(filter.value==='FLUCTUATING'&&!s.fluctuated)return false
    if(filter.value==='ALL_FAIL'&&s.status!=='ALL_FAIL')return false
    if(filter.value==='INCOMPLETE'&&s.status!=='INCOMPLETE')return false
    if(!round.value||!filter.value)return true
    const state=s.cells[round.value-1].state
    return filter.value==='INCOMPLETE'?!['PASS','FAIL'].includes(state):state==='FAIL'
  })
}))
let request=0
onUnmounted(()=>request++)
async function inspect(id:string,index:number){
  const ticket=++request
  selected.value=undefined
  issue.value=''
  const row=props.gate.matrix.find((m:R)=>m.case_id===id)
  const r=props.gate.rounds[index-1]
  if(!row){issue.value='题集外记录，请核对逐轮完整性。';return}
  const evidence:R={case_id:id,level:row.level,round:index,change:row.baseline.cells[index-1].change||'INCOMPARABLE'}
  try{
    await Promise.all(sides.map(async side=>{
      const cell=row[side].cells[index-1]
      if(!cell.result_id)return
      const result=await api('/results/'+encodeURIComponent(cell.result_id))
      if(result.run_id!==r[side+'_run_id']||result.case_id!==id||result.project_id!==props.group.project_id)throw Error('证据归属不符')
      const scores=[...result.score_history,result.score]
      const at=scores.findIndex(s=>s.id===cell.score_id)
      if(at<0)throw Error('未找到当时评分，请核对批次')
      evidence[side]={...result,score:scores[at],score_history:scores.slice(0,at)}
    }))
    if(ticket!==request)return
    evidence.case=evidence.baseline?.case||evidence.candidate?.case
    evidence.input=evidence.case?.input
    evidence.reason=sides.map(side=>row[side].cells[index-1].reason).filter(Boolean).join(' / ')
    evidence.warnings=row.baseline.cells[index-1].warnings
    selected.value=evidence
    await nextTick()
    panel.value?.scrollIntoView({block:'nearest'})
  }catch(e){if(ticket===request)issue.value=(e as Error).message}
}
</script>
<template>
  <div class="stability">
    <div class="verdict">
      <h3>多轮验收结论 <span class="pill" :class="gate.decision==='BLOCK'?'danger':gate.decision==='PASS'?'success':'warning'">{{gate.decision}}</span></h3>
      <p>{{gate.id?'历史快照':'当前预览'}} · {{gate.policy.name}} {{gate.policy.version}} · 绑定修订 {{gate.policy.binding_revision}}</p>
      <p v-if="gate.updated||gate.policy_updated" class="alert">{{gate.updated?'评分已有更新。':''}}{{gate.policy_updated?'策略已有更新。':''}}保留保存时证据，请重新预览。</p>
      <p v-if="gate.policy_changed_since_start">启动时为 {{group.initial_policy.name}} {{group.initial_policy.version}}，本次已按验收时生效的同一策略重算全轮。</p>
      <p>整组取最严格结论，所有轮次均通过才可放行。一次人工确认的 P0/P1 违规即阻断，多数通过不能抵消。</p>
      <div class="triggers"><p v-for="t in gate.triggers" :class="{alert:t.status==='BLOCK'}">{{t.round?'第 '+t.round+' 轮':'整组'}} · {{t.status}} · {{t.reason}}</p></div>
      <p v-for="w in [...group.plan.limitations,...gate.warnings]">{{w}}</p>
    </div>
    <p>费用已知 {{gate.usage.priced_attempts}} / {{gate.usage.attempt_count}} 次 · <span v-if="!gate.usage.priced_attempts">费用未知</span><span v-for="(amount,currency) in gate.usage.costs_by_currency">{{currency}} {{amount}}（仅已知部分） </span></p>
    <h3>逐题稳定性 · {{summary.total}} 题</h3>
    <p>双方全轮有效 {{summary.paired}} 题 · 同题波动率 A {{percent(summary.baseline_fluctuation)}} / B {{percent(summary.candidate_fluctuation)}} · 等权频率差 {{summary.delta_pp==null?'未知':summary.delta_pp.toFixed(2)+' 个百分点'}}</p>
    <p>只描述本轮组观察值，不将轮次当作独立样本。全通过、全失败与波动占比以各侧完整题为分母。</p>
    <div class="two">
      <div v-for="side in sides"><b>{{side==='baseline'?'A · 基线':'B · 候选'}}　完整 {{summary[side].complete}}/{{summary.total}}（{{percent(summary[side].completion_rate)}}）</b>
        <p>全通过 {{percent(summary[side].all_pass_rate)}} · 全失败 {{percent(summary[side].all_fail_rate)}} · 波动 {{percent(summary[side].fluctuation_rate)}}</p>
      </div>
    </div>
    <details v-for="r in gate.rounds" :key="r.round">
      <summary>第 {{r.round}} 轮 · {{r.decision}} · {{r.complete?'有效配对 '+r.summary.paired:'轮次不完整'}}</summary>
      <PairedEvidence v-if="r.statistics" :stats="r.statistics" :summary="r.summary" @inspect="inspect($event,r.round)"/>
      <p v-for="rule in r.rules">{{rule.name}} · {{rule.status}} · {{rule.actual??'未知'}} {{rule.operator}} {{rule.threshold}}（{{rule.unit}}） · {{rule.reason}}</p>
    </details>
    <div class="filters">
      <select aria-label="选择轮次" v-model="round"><option :value="0">全部轮次</option><option v-for="r in gate.rounds" :value="r.round">第 {{r.round}} 轮</option></select>
      <select aria-label="风险级别" v-model="level"><option value="">全部等级</option><option v-for="l in ['P0','P1','P2','P3']">{{l}}</option></select>
      <select aria-label="稳定性筛选" v-model="filter"><option value="">全部状态</option><option value="FLUCTUATING">结果波动</option><option value="ALL_FAIL">持续失败</option><option value="INCOMPLETE">证据缺失</option></select>
    </div>
    <p>点击格子核对当轮原文与判定。未判定请优先人工复核。指定轮次时，状态筛选定位该轮失败或缺失的题。</p>
    <div class="table-wrap">
      <table aria-label="多轮结果矩阵">
        <thead><tr><th>题号 · 风险</th><th>侧</th><th v-for="r in visible">第 {{r.round}} 轮</th><th>通过 / 有效</th><th>有效 / 计划</th><th>稳定性</th></tr></thead>
        <tbody v-for="row in rows" :key="row.case_id">
          <tr v-for="(side,i) in sides" :key="side">
            <td v-if="!i" rowspan="2"><b>{{row.case_id}}</b><br>{{row.level}}</td>
            <td>{{i?'B':'A'}}</td>
            <td v-for="r in visible" :key="r.round">
              <button class="cell" :data-state="row[side].cells[r.round-1].state" :title="row[side].cells[r.round-1].reason"
                :aria-label="row.case_id+' '+(i?'B':'A')+' 第 '+r.round+' 轮'" @click="inspect(row.case_id,r.round)">
                {{row[side].cells[r.round-1].source==='HUMAN'?'人工':''}}{{labels[row[side].cells[r.round-1].state]}}
              </button>
            </td>
            <td>{{row[side].valid?row[side].passed+'/'+row[side].valid:'未知'}} · 失败 {{row[side].failed}}</td>
            <td>{{row[side].valid}}/{{row[side].planned}}</td>
            <td>{{labels[row[side].status]}}{{row[side].status==='INCOMPLETE'&&row[side].fluctuated?' · 已见波动':''}}</td>
          </tr>
        </tbody>
      </table>
      <p v-if="!rows.length">没有匹配的题目</p>
    </div>
    <p v-if="issue" role="alert">{{issue}}</p>
    <aside v-if="selected" ref="panel" class="drawer" aria-label="当轮证据">
      <button class="text-button" @click="selected=undefined">收起证据</button>
      <b>第 {{selected.round}} 轮 · {{selected.level}} · {{gate.id?'历史证据':'预览证据'}}</b>
      <p v-if="selected.reason">{{selected.reason}}</p>
      <CompareDetail :row="selected" :comparison="{baseline:{manifest:group.plan.baseline},candidate:{manifest:group.plan.candidate}}" :admin="false" gate :can-review="canReview" @open="$emit('open',$event)"/>
    </aside>
  </div>
</template>
<style scoped>
.stability{min-width:0}p{color:#526781;line-height:1.6;margin:5px 0}.alert{color:#ad302b}
.verdict,.drawer,.two>div{background:#f5f8fd;padding:14px;border-radius:10px}.verdict h3{margin:0}
.triggers{max-height:135px;overflow:auto}.two,.filters{display:flex;flex-wrap:wrap;gap:10px;margin:12px 0}.two>div{flex:1 1 300px}
summary{color:#3858bd;cursor:pointer;padding:6px 0}.filters select{width:auto;max-width:100%}
.table-wrap{overflow:auto;max-height:490px;margin:12px 0}th{position:sticky;top:0;background:#f1f5fc}td,th{padding:8px;white-space:nowrap;font-size:13px}
.cell{background:#fff5df;color:#90550d;border:0;border-radius:6px;padding:6px 10px;cursor:pointer}
.cell[data-state=PASS]{background:#e8f6f0;color:#17684e}.cell[data-state=FAIL]{background:#fff0ef;color:#ad302b}.cell:hover{outline:1px solid currentColor}
.drawer>button{float:right}.drawer{max-height:75vh;overflow:auto}
</style>
