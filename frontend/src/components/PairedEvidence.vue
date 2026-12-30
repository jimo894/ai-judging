<script setup lang="ts">
import {computed,ref} from 'vue'
import type {RecordData as R} from '../api'
const props=defineProps<{stats:R;summary:R}>()
defineEmits<{inspect:[id:string]}>()
const labels:R={BOTH_PASS:'双方通过',IMPROVED:'改善',REGRESSED:'退化',BOTH_FAIL:'双方失败'}
const explanations:R={INSUFFICIENT_DATA:'样本、覆盖率或配对证据不足，仅展示观察值',NO_OBSERVED_CHANGE:'本次未观察到判定变化',IMPROVEMENT:'本题集上观察到显著改善',REGRESSION:'本题集上观察到显著退化',INCONCLUSIVE:'现有数据不足以确认改善或退化'}
const selected=ref('')
const cells=computed(()=>props.stats.table[selected.value]||[])
const signed=(v:number)=>v==null?'未知':(v>0?'+':'')+v.toFixed(2)
</script>
<template>
  <section class="paired" aria-label="评测可信度">
    <div>
      <h3>配对差异 · {{stats.n}} / {{summary.total}} 题</h3>
      <p>A 通过 {{summary.baseline_pass}}/{{stats.n}} · B 通过 {{summary.candidate_pass}}/{{stats.n}}</p>
      <div class="grid">
        <button v-for="key in ['BOTH_PASS','REGRESSED','IMPROVED','BOTH_FAIL']" :key="key" :aria-pressed="selected===key"
          :disabled="!stats.table[key].length" @click="selected=selected===key?'':key">{{labels[key]}} <b>{{stats.table[key].length}}</b></button>
      </div>
      <div v-if="cells.length" class="ids"><button class="text-button" v-for="id in cells" :key="id" @click="$emit('inspect',id)">{{id}}</button></div>
      <p v-if="stats.n">净变化 {{stats.net>0?'+':''}}{{stats.net}} 题 · {{signed(stats.delta_pp)}} 个百分点</p>
      <p v-else>无有效配对，变化未知</p>
      <p v-for="x in stats.excluded" :key="x.case_id"><button class="text-button" @click="$emit('inspect',x.case_id)">{{x.case_id}}</button> 未计入 · {{x.reason}}</p>
    </div>
    <div>
      <h3>评测可信度 · {{explanations[stats.status]}}</h3>
      <p>双侧 McNemar 精确检验 · p = <b>{{stats.p_value==null?'未知':stats.p_value<.001?stats.p_value.toExponential(2):stats.p_value.toFixed(3)}}</b>（α = {{stats.thresholds.alpha}}）</p>
      <p>配对 Bootstrap 百分位 95% 区间</p>
      <b>{{stats.interval.reason||signed(stats.interval.low_pp)+' 至 '+signed(stats.interval.high_pp)+' 个百分点'}}</b>
      <p>最低 {{stats.thresholds.min_pairs}} 对 · 覆盖率 {{summary.total?Number((100*stats.n/summary.total).toFixed(2))+'%':'未知'}}（要求 ≥ {{Number((stats.thresholds.coverage*100).toFixed(2))}}%） · 统计结论不参与放行</p>
      <small v-for="note in stats.limitations" :key="note">{{note}}</small>
    </div>
  </section>
</template>
<style scoped>
.paired{display:grid;grid-template-columns:minmax(220px,2fr) minmax(0,3fr);gap:20px;margin:16px 0;font-size:13px}
h3{font-size:15px;margin:0 0 8px}p,small{display:block;line-height:1.55;margin:4px 0;color:#526781}small{font-size:12px}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:5px;margin:8px 0}
.grid button{color:#324969;background:#f3f6fb;border:1px solid #dfe7f3;border-radius:7px;text-align:left;padding:8px;cursor:pointer}
.grid b{float:right}.grid button[aria-pressed=true]{border-color:#3858bd;color:#3858bd}.ids{max-height:100px;overflow:auto;display:flex;flex-wrap:wrap;gap:6px}
@media(max-width:780px){.paired{grid-template-columns:1fr}}
</style>
