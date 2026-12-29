<script setup lang="ts">
import type { RecordData } from '../api'
defineProps<{agent: RecordData}>()
const labels: Record<string,string> = {PROTOCOL:'协议测试通过', CONNECTED:'真实连接成功', ERROR:'连接异常'}
</script>
<template>
  <div class="verification" :class="agent.verification">
    <strong>{{labels[agent.verification] || '尚未试问'}}</strong> · v{{agent.version}}
    <span v-if="agent.verified_at"> · {{new Date(agent.verified_at).toLocaleString()}}</span>
    <div v-if="agent.verification==='PROTOCOL' && agent.adapter!=='MOCK'">真实服务尚未联调确认</div>
  </div>
</template>
<style scoped>
.verification{font-size:12px;line-height:1.7;color:#566987;margin:10px 0;overflow-wrap:anywhere}
.ERROR strong{color:#ac2c30}.CONNECTED strong{color:#087254}.PROTOCOL strong{color:#295aa9}
</style>
