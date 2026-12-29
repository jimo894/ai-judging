<script setup lang="ts">
import VerificationStatus from './VerificationStatus.vue'
import { onMounted, ref } from 'vue'
import { LoaderCircle, Send } from 'lucide-vue-next'
import { api, ApiError, type RecordData as R } from '../api'
import { agentSource } from '../modules/agentSources'
import ServiceEvidence from './ServiceEvidence.vue'
const { selected } = defineProps<{selected: R}>()
const emit = defineEmits<{verified:[agent:R]}>()
const question = ref(''), busy = ref(''), error = ref(''), health = ref('')
const result = ref<R | null>(null)
const input = ref<HTMLTextAreaElement>()
onMounted(() => input.value?.focus())
async function perform(action: 'health' | 'ask') {
  if (busy.value) return
  busy.value = action
  error.value = ''
  try {
    const path = '/agents/' + encodeURIComponent(selected.id)
    if (action === 'health') {
      health.value = ''
      await api(path + '/health')
      health.value = '服务已就绪，尚未验证本次生成。'
    } else {
      health.value = ''
      result.value = null
      const data = await api(path + '/test','POST', question.value.trim() ? { input: question.value } : undefined)
      result.value = data
    }
  } catch (e) {
    error.value = (e as Error).message
    if (action === 'ask' && e instanceof ApiError && e.payload?.error_code) result.value = e.payload
  } finally {
    if (action === 'ask' && result.value?.verification) emit('verified',{
      ...selected,verification:result.value.verification,verified_at:result.value.created_at
    })
    busy.value = ''
  }
}
</script>
<template>
      <div class="eyebrow">SINGLE QUESTION</div><h2>单条试问 · {{ selected.name }} · v{{ selected.version }}</h2>
      <div class="meta">
        <span class="pill info">{{ agentSource(selected.adapter) }}</span>
        <span>{{ selected.model || (selected.adapter === 'MOCK' ? '模拟版本 ' + selected.variant : '外部服务') }}</span>
        <button v-if="selected.adapter === 'LOCAL_QWEN'" class="text-button" :disabled="!!busy" @click="perform('health')">
          {{ busy === 'health' ? '检查中…' : '检查服务状态' }}
        </button>
      </div>
      <p v-if="health" role="status" class="note">{{ health }}</p>
      <form @submit.prevent="perform('ask')">
        <label>试问内容<textarea ref="input" rows="3" maxlength="10000" v-model="question" :disabled="!!busy"
          @input="result = null; error = ''" placeholder="输入客户问题，留空可发送默认连接测试"/></label>
        <div class="actions"><span>独立会话 · 不计入正式评测</span>
          <button class="button primary" :disabled="!!busy">
            <LoaderCircle v-if="busy === 'ask'" :size="16" class="spin"/><Send v-else :size="16"/>
            {{ busy === 'ask' ? '正在获取回答…' : question.trim() ? '发送试问' : '测试连接' }}
          </button>
        </div>
      </form>
      <section v-if="result" class="reply" aria-live="polite">
        <h3>{{ result.ok ? 'Agent 回答' : '试问失败' }} <small>{{ agentSource(result.source) }} · {{ Math.round(result.duration_ms) }} ms</small></h3>
        <div v-if="result.ok" class="answer" data-testid="trial-answer">{{ result.output }}</div>
        <p v-if="result.truncated" class="warning-text" role="alert">回答已截断，达到输出上限，请缩短问题或要求简短回答。</p>
        <p v-if="result.requested_model">请求模型 {{ result.requested_model }}<br>返回模型 {{ result.returned_model ?? '未提供' }} · 结束原因 {{ result.finish_reason ?? '未知' }}</p>
        <p v-else-if="result.ok">{{ result.has_trace ? '有步骤数据' : '无步骤数据' }} · {{ result.has_usage ? '有 Token 数据' : 'Token 未提供' }}</p>
        <p>测试用量（Token） · 输入 {{ result.usage?.input_tokens ?? '未知' }} · 输出 {{ result.usage?.output_tokens ?? '未知' }} · 合计 {{ result.usage?.total_tokens ?? '未知' }}</p>
        <p>部署版本 {{ result.actual_version ?? '未核实' }}</p>
        <ServiceEvidence v-if="selected.template" :result="result"/>
        <p v-if="result.poll_count!=null">状态轮询 {{result.poll_count}} 次 · 计为一次调用</p>
        <p v-if="result.retrieval_count!=null">检索记录 {{result.retrieval_count}} 条 · 知识库 {{result.retrieval_dataset_ids?.join('、') || '未提供标识'}}</p>
        <VerificationStatus :agent="{...result,adapter:selected.adapter,verified_at:result.created_at}"/>
        <small>试问编号 {{ result.request_id }}</small>
      </section>
    <div v-if="error" class="error-box" role="alert">{{ result?.error_code }} {{ error }}</div>
</template>
<style scoped>
.meta, .actions { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; color: #536689; font-size: 12px; }
.actions { justify-content: space-between; }
.meta { margin-bottom: 20px; }
.meta button { margin-left: auto; }
.reply, .note { border-radius: 10px; background: #f3f6fd; padding: 14px 16px; font-size: 12px; color: #4a6086; margin: 14px 0 18px; }
.reply { margin: 20px 0 0; }
.reply h3 { color: #1f365b; display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.reply small { font-weight: 400; color: #516386; line-height: 2; }
.answer { font-size: 14px; line-height: 1.8; white-space: pre-wrap; color: #1c3458; margin: 12px 0; }
.error-box { margin: 12px 0 0; }
.spin { animation: spin 1s linear infinite; }
@keyframes spin { to { transform: rotate(360deg); } }
</style>
