<script setup lang="ts">
import { computed } from 'vue'
import { agentSource } from '../modules/agentSources'
import RunAgentSnapshot from './RunAgentSnapshot.vue'
import ServiceEvidence from './ServiceEvidence.vue'
import type { RecordData as R } from '../api'

const props = defineProps<{ row: R; comparison:R|null; admin:boolean; gate?:boolean; canReview?:boolean }>()
const emit=defineEmits<{open:[result:R]}>()
const sides = computed(() => [
  { key: 'baseline', label: 'A · 基线版本', result: props.row.baseline },
  { key: 'candidate', label: 'B · 候选版本', result: props.row.candidate }
])
const businessCase = computed(() => props.row.case || props.row.baseline?.case || {})
const tags = computed(() => Array.isArray(businessCase.value.tags) && businessCase.value.tags.length ? businessCase.value.tags : ['未分类'])
const changes: Record<string, string> = { IMPROVED: '改善', REGRESSED: '退化', UNCHANGED: '维持', INCOMPARABLE: '不可比' }
const states: Record<string, string> = { SUCCEEDED: '调用成功', CALL_ERROR: '调用错误', PLATFORM_ERROR: '平台错误', NEEDS_REVIEW: '中断待核对', CANCELLED: '已取消', PENDING: '待执行', RUNNING: '执行中', UNKNOWN: '无法判断', ERROR: '评分异常' }
function verdict(result: R) {
  if (result.score?.state === 'SCORED' && typeof result.score.passed === 'boolean') return result.score.passed ? '通过' : '失败'
  return states[result.score?.state] || '待评'
}
function verdictClass(result: R) {
  if (result.score?.state === 'SCORED' && typeof result.score.passed === 'boolean') return result.score.passed ? 'success' : 'danger'
  return 'warning'
}
function text(value: unknown, missing: string) {
  if (value === null || value === undefined) return missing
  if (value === '') return '（空回答）'
  return typeof value === 'string' ? value : JSON.stringify(value, null, 2)
}
</script>

<template>
  <div class="compare-detail">
    <small class="mono">{{row.case_id || '未提供编号'}}</small>
    <h2>{{row.input || '未提供业务问题'}}</h2>
    <div class="detail-badges"><span class="pill" :class="row.change==='REGRESSED'?'danger':row.change==='IMPROVED'?'success':row.change==='INCOMPARABLE'?'warning':'neutral'">{{changes[row.change] || '未知变化'}}</span><span v-for="(tag,index) in tags" :key="index" class="pill neutral">{{tag}}</span></div>
    <p v-if="row.change==='INCOMPARABLE'" class="info-callout">不可比原因：{{row.reason || '至少一版尚未完成有效判定'}}。请结合两侧的执行状态和评分理由查看。</p>
    <p v-if="row.warnings?.length" class="warning-text">{{row.warnings.join('、')}}。不能将差异全部归因于提示词。</p>
    <div class="answer-columns">
      <section v-for="side in sides" :key="side.key" :aria-label="side.label" class="answer-column">
        <h3>{{side.label}}</h3>
        <template v-if="side.result">
          <span class="pill" :class="verdictClass(side.result)">{{verdict(side.result)}}</span>
          <h4>Agent 回答</h4><div class="answer-box" data-testid="agent-output">{{text(side.result.output,'未取得回答')}}</div>
          <p v-if="side.result.truncated" class="warning-text">回答已截断</p>
          <small>{{ agentSource(side.result.source) }} {{ side.result.returned_model }}</small>
          <h4>评分理由</h4><p class="score-reason" :class="{'danger':side.key==='candidate' && row.change==='REGRESSED'}" data-testid="score-reason">{{side.result.score?.reason || '未提供评分理由'}}</p>
          <dl><dt>执行状态</dt><dd>{{states[side.result.status] || side.result.status || '未知'}}<small v-if="side.result.error_code"> · {{side.result.error_code}}</small></dd>
            <dt>耗时</dt><dd>{{typeof side.result.duration_ms==='number'?`${Math.round(side.result.duration_ms)} ms`:'未知'}}</dd>
            <dt>输入 Token</dt><dd>{{side.result.usage?.input_tokens ?? '未知'}}</dd>
            <dt>输出 Token</dt><dd>{{side.result.usage?.output_tokens ?? '未知'}}</dd>
            <dt>总 Token</dt><dd>{{side.result.usage?.total_tokens ?? '未知'}}</dd>
            <dt>判定来源</dt><dd>{{side.result.score?.source==='HUMAN'?'人工复核 · '+side.result.score.reviewer:'规则评分'}} · {{side.result.score?.evaluator_version}}</dd>
            <dt>部署版本</dt><dd>{{side.result.actual_version??'未核实'}}</dd>
            <dt>结果编号</dt><dd>{{side.result.id}}</dd>
          </dl>
          <template v-if="gate">
            <details><summary>调用尝试 · {{side.result.attempts?.length||0}} 次</summary>
              <p v-for="(attempt,i) in side.result.attempts" :key="i">第 {{Number(i)+1}} 次 · {{attempt.started_at}} · {{attempt.status}} {{attempt.error_code}} · {{attempt.duration_ms?.toFixed(1)??'—'}} ms · {{attempt.cost??'费用未知'}} {{attempt.currency}}</p>
            </details>
            <small>评分 {{side.result.score?.id}} · {{side.result.score?.created_at}}</small>
            <p v-for="s in side.result.score_history" :key="s.id">{{s.source==='HUMAN'?s.reviewer:'规则原判'}} · {{s.passed==null?'未知':s.passed?'通过':'失败'}} · {{s.reason}} · {{s.id}}</p>
          </template>
          <button v-if="side.result.id" class="text-button" @click="emit('open',side.result)">{{gate?(canReview?'打开当前结果与复核':'查看当前结果'):'查看结果与复核历史'}}</button>
          <details v-if="comparison?.[side.key]?.manifest">
            <summary>当时的配置</summary>
            <RunAgentSnapshot v-if="admin && comparison[side.key].agent_id" :id="comparison[side.key].agent_id"/>
            <pre>{{JSON.stringify(comparison[side.key].manifest,null,2)}}</pre>
          </details>
          <ServiceEvidence v-if="side.result.template==='CUSTOMER_SERVICE_V1'" :result="side.result"/>
        </template>
        <p v-else class="empty-state">{{side.key==='candidate'?'候选版本无此案例':'基线版本无此案例'}}</p>
      </section>
    </div>
    <section class="reference-section"><h3>参考答案</h3><div class="reference-box">{{text(businessCase.reference,'未提供参考答案')}}</div><h3>检查规则</h3><pre>{{JSON.stringify(businessCase.checks || {},null,2)}}</pre></section>
  </div>
</template>

<style scoped>
summary{cursor:pointer;font-size:12px;color:#3858bd;margin-top:8px}.compare-detail h2{line-height:1.6;overflow-wrap:anywhere}.answer-columns{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,1fr);margin:20px 0}.answer-column{min-width:0;padding:0 22px 0 0}.answer-column+ .answer-column{border-left:1px solid #e2e8f0;padding:0 0 0 22px}.answer-column h3{margin-top:0}.answer-box,.score-reason,.reference-box{white-space:pre-wrap;overflow-wrap:anywhere}.score-reason{line-height:1.8}.score-reason.danger{background:#fff1f2;color:#b42338;border-left:3px solid #e35d6a;padding:12px;border-radius:5px}dl{display:grid;grid-template-columns:auto 1fr;gap:10px 16px;font-size:12px}dt{color:#7c8ea9}dd{margin:0;overflow-wrap:anywhere}.reference-section{border-top:1px solid #e2e8f0;padding-top:12px}pre{white-space:pre-wrap;overflow-wrap:anywhere}.empty-state{padding:24px 8px}@media(max-width:600px){.answer-column{padding-right:10px}.answer-column+ .answer-column{padding-left:10px}dl{grid-template-columns:1fr;gap:6px}.answer-column h3{font-size:13px}}
</style>
