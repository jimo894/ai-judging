<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { Sparkles } from 'lucide-vue-next'
import { api, ApiError } from '../api'

export type Suggestion = {
  id: string; model: string; verdict: 'PASS' | 'FAIL' | 'REVIEW'; reason: string; created_at: string
}
const props = defineProps<{
  caseId: string; version: string; output: string; callId?: string; roundId?: string; canAdopt: boolean
}>()
const suggestion = defineModel<Suggestion | null>({required: true})
const running = defineModel<boolean>('running', {required: true})
const emit = defineEmits<{adopt: []; stale: [message: string]}>()
const base = '/failure-cases/' + encodeURIComponent(props.caseId)
const available = ref(false), error = ref('')
onMounted(async () => {
  try { available.value = (await api(base + '/reason-assistant')).mode === 'AI' }
  catch { error.value = '无法检查分析服务，可以继续手动判断。' }
})
watch(() => [props.output, props.callId, props.version], () => { error.value = '' })
async function analyze() {
  if (running.value || !props.output.trim()) return
  running.value = true; error.value = ''
  try {
    suggestion.value = await api(base + '/retest-suggestions', 'POST', {
      actual_output: props.output, case_updated_at: props.version, call_id: props.callId, round_id: props.roundId
    })
  } catch (e) {
    if (e instanceof ApiError && e.code === 'CASE_CHANGED') emit('stale', e.message)
    else error.value = (e as Error).message
  } finally { running.value = false }
}
</script>

<template>
  <section v-if="available || error" class="advice" aria-label="AI 辅助判断" :aria-busy="running">
    <div class="advice-head">
      <strong><Sparkles :size="16" />AI 辅助判断</strong>
      <span v-if="suggestion" class="pill info">{{ suggestion.model }}</span>
      <button v-else-if="available" class="button secondary" type="button" :disabled="running || !output.trim()" @click="analyze">
        {{ running ? '分析中…' : 'AI 辅助判断' }}
      </button>
    </div>
    <p v-if="running" role="status">正在对照通过标准、参考答案和本次实际输出…</p>
    <template v-else-if="suggestion">
      <p><b>建议：{{ suggestion.verdict === 'PASS' ? '通过' : suggestion.verdict === 'FAIL' ? '失败' : '待核实' }}</b></p>
      <p class="basis">{{ suggestion.reason }}</p>
      <p>请核对依据。保存复测时将同时保留 AI 原建议和你的最终判断。</p>
      <button v-if="suggestion.verdict !== 'REVIEW' && canAdopt" type="button" class="button secondary" @click="emit('adopt')">填入建议</button>
      <p v-else-if="suggestion.verdict === 'REVIEW'">请人工核实后，在下方选择通过或失败。</p>
    </template>
    <p v-else-if="available">{{ output.trim() ? '按通过标准核对语义，允许同义表达。生成建议不会保存复测。' : '先填写本次实际输出，或获取 Agent 回答。' }}</p>
    <p v-if="error" role="alert" class="error-box">{{ error }}</p>
  </section>
</template>

<style scoped>
.advice { margin: 16px 0; background: #f6f8ff; padding: 16px; border: 1px solid #dfe6fa; border-radius: 10px; }
.advice-head, strong { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; color: #344f9b; }
.advice-head { justify-content: space-between; }
p { font-size: 13px; line-height: 1.65; color: #516384; margin: 8px 0; }
.basis { white-space: pre-wrap; overflow-wrap: anywhere; color: #233459; }
.error-box { color: #b23846; }
</style>
