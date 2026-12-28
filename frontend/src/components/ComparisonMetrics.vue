<script setup lang="ts">
import {computed} from 'vue'
import type {RecordData as R} from '../api'
const props=defineProps<{comparison:R}>()
const sides=['baseline','candidate'] as const
const pct=(v:unknown)=>typeof v==='number'?(v*100).toFixed(1)+'%':'未知'
const latency=(v:unknown)=>typeof v==='number'?Math.round(v)+' ms':'未知'
const tokens=(m:R,k:string)=> (m[k]??'未知')+' ('+(m[k+'_samples']??'—')+'/'+(m.attempt_count??'—')+')'
const amount=(m:R)=>{
  const items=Object.entries(m.costs_by_currency||{})
  if (items.length) return items.map(([c,v])=>c+' '+v).join(' / ')
  return m.known_cost==null?'未知':m.currency+' '+m.known_cost
}
const revisions=computed(()=>props.comparison.rows.flatMap((r:R)=>sides.flatMap((s,i)=>{
  const res=r[s]
  return [...(res?.score_history||[]),res?.score].filter(x=>x?.source==='HUMAN')
    .map(score=>({score,case_id:r.case_id,side:i?'B':'A'}))
})))
</script>
<template>
  <section class="panel summary-panel">
    <div class="heading">
      <h2>{{comparison.mode==='PROMPT_AB'?'本地千问 · 提示词对比':'普通版本对比'}} <small>{{comparison.experiment_id}}</small></h2>
      <span>维持 {{comparison.unchanged}} · 持续通过 {{comparison.both_pass??'—'}} · 持续失败 {{comparison.both_fail??'—'}}</span>
    </div>
    <p>配对差值（百分点）= 100 ×（改善 − 退化）/ 共同判定数。关键词检查可能漏掉同义表述。</p>
    <p v-if="comparison.experiment_id">本地千问真实生成 · 模拟业务数据 · 客服程序调用只读订单工具 · 规则评分与人工复核。模型别名无法核实部署版本。</p>
    <p v-if="comparison.flagged_cases?.length" class="notice">请核对 {{comparison.flagged_cases.join('、')}} 的逐题标记，不能将变化全部归因于提示词。</p>
    <div class="table-wrap">
      <table aria-label="两侧调用与计量">
        <thead><tr><th>批次</th><th>调用成功率</th><th>判定覆盖率</th><th>业务通过率</th><th>已知 Token（输入 / 输出 / 总量）</th><th>已知费用 / 覆盖率</th><th>成功耗时 P50 / P95</th></tr></thead>
        <tbody>
          <tr v-for="(side,i) in sides" :key="side">
            <template v-for="m in [comparison[side+'_metrics']]" :key="side">
              <td><b>{{i?'B':'A'}} · {{comparison[side]?.manifest?.agent_name}}</b><small class="cell-sub">{{comparison[side]?.id}}</small></td>
              <td>{{pct(m.reliability)}}<small class="cell-sub">{{m.success??'—'}} / {{m.attempted??'—'}} 题</small></td>
              <td>{{pct(m.coverage)}}<small class="cell-sub">{{m.pass==null?'—':m.pass+m.fail}} / {{m.total??'—'}} 题</small></td>
              <td>{{pct(m.pass_rate)}}<small class="cell-sub">通过 {{m.pass??'—'}} · 失败 {{m.fail??'—'}}</small></td>
              <td><div v-for="(field,j) in ['input_tokens','output_tokens','total_tokens']" :key="field">{{['入','出','总'][j]}} {{tokens(m,field)}}</div></td>
              <td>{{amount(m)}}<small class="cell-sub">{{pct(m.cost_coverage)}} · {{m.priced_attempts??'—'}} / {{m.attempt_count??'—'}} 次</small></td>
              <td>{{latency(m.p50_ms)}} / {{latency(m.p95_ms)}}<small class="cell-sub">{{m.latency_samples??'—'}} 次成功请求</small></td>
            </template>
          </tr>
        </tbody>
      </table>
    </div>
    <p>Token 括号内为有记录的尝试数 / 全部尝试数。按每次尝试统计，缺失值不按零计算。<template v-if="comparison.experiment_id">本地 API 调用费按快照单价计算，未计硬件和电费。</template></p>
    <details v-if="revisions.length">
      <summary>人工修订记录（{{revisions.length}}）</summary>
      <p v-for="r in revisions" :key="r.score.id">{{r.case_id}} · {{r.side}} · {{r.score.reviewer}} · {{new Date(r.score.created_at).toLocaleString('zh-CN')}} · {{r.score.passed==null?'未判定':r.score.passed?'通过':'失败'}} · {{r.score.reason}}</p>
    </details>
    <details v-if="comparison.baseline?.manifest">
      <summary>两侧运行条件与版本</summary>
      <div class="manifests"><pre v-for="side in sides" :key="side">{{JSON.stringify(comparison[side].manifest,null,2)}}</pre></div>
    </details>
  </section>
</template>
<style scoped>
.summary-panel{padding:18px 20px;font-size:12px;line-height:1.65;color:#485977;overflow-wrap:anywhere}
.heading{display:flex;align-items:center;flex-wrap:wrap;justify-content:space-between;gap:8px}h2{font-size:16px;margin:0;color:#192c4b}small{font-weight:400;color:#667994}
p{margin:6px 0}.notice{color:#a34706}.table-wrap{margin:12px 0}table{min-width:840px}th,td{padding:10px;white-space:normal;font-size:12px;line-height:1.65}
summary{color:#3858bd;cursor:pointer;margin-top:10px}.manifests{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px}pre{white-space:pre-wrap;overflow-wrap:anywhere}
@media(max-width:660px){.manifests{grid-template-columns:1fr}.summary-panel{padding:14px}}
</style>
