<script setup lang="ts">
import { computed } from 'vue'
import type { RecordData as R } from '../api'
const props = defineProps<{left:R; right:R}>()
const labels:Record<string,string> = {
  region:'部署区域',user_id:'测试用户',bot_id:'智能体 ID',input_variable:'问题输入变量',inputs:'固定变量',
  output_path:'回答路径',request_map:'请求映射',response_map:'响应映射',limit_field:'输出限制字段',sampling:'发送采样参数',
  template:'业务模板',orders_hash:'订单数据摘要',
  name:'名称',adapter:'接入方式',model:'请求模型',variant:'模拟版本',endpoint:'接口地址',secret_ref:'密钥引用',
  system_prompt:'系统提示词',temperature:'温度',top_p:'top_p',max_tokens:'输出上限',context_limit:'上下文上限',
  timeout_seconds:'超时（秒）',idempotent:'幂等',capability:'观测能力',knowledge_id:'手册快照',knowledge_hash:'手册摘要',
  knowledge_text:'手册全文',knowledge_version:'外部知识库版本',knowledge_source:'版本来源',tool_version:'工具版本',
  input_price:'输入单价',output_price:'输出单价',currency:'币种',price_version:'价格版本',
}
const same = computed(()=>props.left.id===props.right.id)
const keys = computed(()=>Object.keys(labels).filter(k=>same.value ? props.left[k]!=null : JSON.stringify(props.left[k])!==JSON.stringify(props.right[k])))
const show = (value:unknown) => value == null || value === '' ? '未设置' : typeof value === 'boolean' ? (value ? '是':'否') : typeof value==='object' ? JSON.stringify(value,null,2) : String(value)
</script>
<template>
  <h3>{{same?'配置详情':'配置差异 · '+keys.length+' 项'}}</h3>
  <p v-if="!keys.length">两版配置内容相同。</p>
  <div v-for="key in keys" :key="key" class="pair" :class="{same}">
    <b>{{labels[key]}}</b>
    <div v-if="!same"><small>v{{left.version}}</small>{{show(left[key])}}</div>
    <div><small>v{{right.version}}</small>{{show(right[key])}}</div>
  </div>
</template>
<style scoped>
.pair {display:grid;grid-template-columns:110px 1fr 1fr;gap:10px;line-height:1.65;font-size:13px;margin-top:10px;white-space:pre-wrap}
.pair.same {grid-template-columns:110px 1fr}
.pair div {background:#f1f6ff;padding:10px;border-radius:8px;min-width:0}
.pair:not(.same) div:first-of-type {background:#fff4ea}
small {display:block;color:#526680}
@media(max-width:640px){.pair,.pair.same{grid-template-columns:1fr}}
</style>
