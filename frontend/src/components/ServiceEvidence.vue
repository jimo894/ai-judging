<script setup lang="ts">
import type { RecordData as R } from '../api'
defineProps<{result:R}>()
const outcomes:Record<string,string> = {
  FOUND:'已授权 · 查到订单',NOT_FOUND:'未找到订单',DENIED:'无权查询',
  MISSING_ID:'缺少订单编号，未调用工具',MULTIPLE_IDS:'单号不唯一，未调用工具',UNAVAILABLE:'订单数据不可用',
}
</script>
<template>
  <section class="evidence">
    <strong>模拟业务数据 · {{ result.trace_complete ? '程序链路完整' : '链路不完整' }}</strong>
    <p v-if="result.trace?.[0]?.outcome">{{outcomes[result.trace[0].outcome]}}</p>
    <ol>
      <li v-for="s in result.trace" :key="s.span_id" :class="{child:s.parent_span_id}">
        <b>{{s.name}}</b> · {{s.source}}<br>
        <span :class="{'warning-text':s.status!=='OK'}">{{s.status}}</span> · {{s.duration_ms.toFixed(2)}} ms
        <span v-if="s.tool_version"> · {{ s.tool_version }}</span>
        <code v-if="s.args">{{JSON.stringify(s.args)}}</code>
      </li>
    </ol>
    <details v-if="result.context_hash">
      <summary>非提示词上下文摘要</summary>
      <code>{{ result.context_hash }}</code>
      <p>摘要覆盖手册、本次查询上下文和用户原话，可按同题核对。</p>
    </details>
  </section>
</template>
<style scoped>
.evidence {font-size:12px;line-height:1.65;overflow-wrap:anywhere;margin:14px 0;color:#415779}
ol {list-style:none;padding:0;margin:8px 0}
li {padding:5px 10px;border-left:2px solid #7599df}
.child {margin-left:14px;border-color:#c2d0e8}
code {display:block;white-space:pre-wrap;overflow-wrap:anywhere}
summary {cursor:pointer}
</style>
