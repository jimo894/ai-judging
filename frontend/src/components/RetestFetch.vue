<script setup lang="ts">
import { computed, onUnmounted, ref } from 'vue'
import { agentSource } from '../modules/agentSources'
import ServiceEvidence from './ServiceEvidence.vue'
import { Check, LoaderCircle, Play } from 'lucide-vue-next'
import { api, ApiError, type RecordData } from '../api'
import type { Answer, VerificationTarget } from '../modules/failureTracking'

type Call = {
  id: string; status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'CALL_ERROR'
  created_at: string; started_at?: string; finished_at?: string; duration_ms?: number
  truncated?: boolean; advice?: string; template?: string
  actual_output?: string; actual_version?: string; error_code?: string; agent_name: string; source: string
}
const props = defineProps<{ agents: RecordData[]; caseId: string; version: string; blocked: boolean; target: VerificationTarget | null }>()
const emit = defineEmits<{
  running: [active: boolean]; answer: [call: Answer | null]; stale: []
}>()
const agent = ref(props.target?.target_agent_id || ''), task = ref<Call | null>(null), running = ref(false), message = ref('')
const path = '/failure-cases/' + encodeURIComponent(props.caseId) + '/retest-calls'
const pending = computed(() => task.value?.status === 'QUEUED' || task.value?.status === 'RUNNING')
const received = computed(() => task.value?.status === 'SUCCEEDED')
const elapsed = ref(0)
const clock = (value: string) => new Date(value).toLocaleTimeString('zh-CN', {hour12: false})
const errors: Record<string, string> = {
  TIMEOUT: 'Agent 响应超时', INTERRUPTED: '服务中断，请先核对原调用', EMPTY_OUTPUT: 'Agent 未返回有效回答',
  OUTPUT_TOO_LONG: '回答超过 10000 字，无法完整录入', INVALID_RESPONSE: '返回格式不符合要求',
  CONNECTION_OR_PROTOCOL_ERROR: '请检查 Agent 连接和返回格式', RESPONSE_TOO_LARGE: 'Agent 返回内容过大',
}
let disposed = false, timer: number | undefined
onUnmounted(() => { disposed = true; window.clearInterval(timer) })
async function fetchAnswer() {
  if (running.value || !agent.value || props.blocked || received.value) return
  running.value = true; emit('running', true); message.value = ''
  const start = performance.now()
  elapsed.value = 0
  timer = window.setInterval(() => { elapsed.value = Math.floor((performance.now() - start) / 1000) }, 500)
  try {
    if (!pending.value) {
      task.value = null
      task.value = await api(path, 'POST', { agent_id: agent.value, case_updated_at: props.version, ...props.target })
    }
    while (!disposed && pending.value) {
      if (elapsed.value >= 90) throw new Error('等待时间较长，可以继续查询原调用。')
      await new Promise(resolve => setTimeout(resolve, 350))
      if (!disposed) task.value = await api(path + '/' + encodeURIComponent(task.value!.id))
    }
    if (disposed || !task.value) return
    const call = task.value
    if (call.status === 'SUCCEEDED' && call.actual_output) emit('answer', { id: call.id, actual_output: call.actual_output, actual_version: call.actual_version })
    else {
      const code = call.error_code ?? ''
      const reason = errors[code] || call.advice || '未收到回答'
      message.value = ['获取失败', code, reason, '未新增复测记录。'].filter(Boolean).join(' ')
    }
  } catch (e) {
    message.value = (e as Error).message
    if (e instanceof ApiError && e.status === 409) emit('stale')
  } finally {
    window.clearInterval(timer)
    running.value = false; emit('running', false)
  }
}
function reset() {
  task.value = null; message.value = ''; emit('answer', null)
}
</script>

<template>
  <section class="fetch-box" aria-label="自动获取回答">
    <div class="controls" v-if="agents.length">
      <label>复测 Agent
        <select v-model="agent" :disabled="!!target || running || pending || received" @change="task = null; message = ''">
          <option disabled value="">选择本项目的 Agent</option>
          <option v-for="a in agents" :key="a.id" :value="a.id">{{ a.name }} · {{ agentSource(a.adapter) }} · v{{ a.version }} · {{ a.id }}</option>
        </select>
      </label>
      <button v-if="!received" type="button" class="button primary" :disabled="!agent || running || blocked" @click="fetchAnswer">
        <LoaderCircle v-if="running" :size="15" class="spin"/><Play v-else :size="15"/>
        {{ running ? '正在获取…' : pending ? '继续查询' : task?.status === 'CALL_ERROR' ? '重新获取' : '自动获取回答' }}
      </button>
      <button v-else type="button" class="button secondary" @click="reset">清空回答和判断</button>
    </div>
    <p v-else>当前项目还没有 Agent。可先手动录入，或请管理员在「Agent 接入中心」中添加。</p>
    <p v-if="agents.length && !task && !running">{{ blocked ? '请先清空已填写的内容，再自动获取回答。' : '将使用案例原始输入调用一次所选 Agent。模拟 Agent 仅用于演示。' }}</p>
    <div role="status" aria-live="polite">
      <p v-if="running">{{ !task ? '正在提交请求' : task.status === 'QUEUED' ? '已排队，等待执行' : '正在调用 Agent' }} · 已等待 {{ elapsed }} 秒</p>
      <ol v-if="task" class="steps" aria-label="调用过程">
        <li><Check :size="14"/>已提交 {{ clock(task.created_at) }}</li>
        <li v-if="task.started_at"><Check :size="14"/>开始调用 {{ clock(task.started_at) }}</li>
        <li v-if="task.finished_at" :class="{failed: !received}">{{ received ? '已收到回答' : '调用失败' }} · {{ task.duration_ms ?? '—' }} ms</li>
      </ol>
      <p v-if="received">{{agentSource(task?.source)}} · 回答已填入下方，请人工判断并保存。</p>
      <details v-if="task?.template"><summary>查看客服调用链路</summary><ServiceEvidence :result="task"/></details>
      <p v-if="task?.truncated" class="warning-text">回答已截断，请核对原文。</p>
    </div>
    <p v-if="message" class="error-box" role="alert">{{ message }}</p>
  </section>
</template>

<style scoped>
.fetch-box { background: #f5f7fc; border: 1px solid #e2e8f4; border-radius: 10px; padding: 16px; font-size: 12px; color: #516384; }
.controls, .steps, .steps li { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.controls { align-items: end; }
.controls label { flex: 1 1 230px; min-width: 0; margin: 0; }
.controls select { height: 39px; }
.steps { padding: 0; margin: 14px 0 0; color: #24644e; list-style: none; }
.steps li { gap: 5px; }
.steps li + li::before { content: '›'; margin-right: 5px; color: #8796af; }
.failed { color: #b23846; }
p { line-height: 1.65; margin-top: 10px; }
.spin { animation: spin 1s linear infinite; }
@keyframes spin { to { transform: rotate(360deg); } }
</style>
